package com.backend.backend.transaction.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;

import com.backend.backend.auth.model.Role;
import com.backend.backend.auth.model.User;
import com.backend.backend.auth.security.SecurityIntegrationTestBase;
import com.backend.backend.transaction.Transaction;
import com.backend.backend.transaction.TransactionRepository;
import com.backend.backend.transaction.TransactionService;
import com.backend.backend.transaction.TransactionStatus;
import com.backend.backend.transaction.TransactionType;
import com.backend.backend.transaction.customexception.ExceedPendingException;
import com.backend.backend.transaction.customexception.InvalidTransactionException;
import com.backend.backend.transaction.customexception.NotEnoughAmountException;
import com.backend.backend.transaction.customexception.TransactionRecordError;
import com.backend.backend.transaction.idempotency.IdempotencyHashUtil;
import com.backend.backend.transaction.idempotency.TransactionIdempotencyService;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyConflictException;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyKeyDuplicateException;

public class TransactionIdempotencyConcurrencyTest extends SecurityIntegrationTestBase {

    private static final String EMAIL_A = "idem-a@gmail.com";
    private static final String EMAIL_B = "idem-b@gmail.com";

    @Autowired
    private TransactionIdempotencyService idempotencyService;

    @Autowired
    private TransactionService transactionService;

    @Autowired
    private TransactionRepository transactionRepository;

    private User userA;
    private User userB;
    private String walletA;
    private String walletB;

    @BeforeEach
    void seedUsersAndWallets() {
        createUser(EMAIL_A, PASSWORD, Role.USER, 1, 1);
        createUser(EMAIL_B, PASSWORD, Role.USER, 1, 1);

        String userIdA = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", String.class, EMAIL_A);
        String userIdB = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", String.class, EMAIL_B);

        walletA = UUID.randomUUID().toString();
        walletB = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO wallets (id, user_id, balance, status, pending) VALUES (?, ?, 500000, 'ACTIVE', 0)",
                walletA, userIdA);
        jdbc.update("INSERT INTO wallets (id, user_id, balance, status, pending) VALUES (?, ?, 500000, 'ACTIVE', 0)",
                walletB, userIdB);

        userA = User.builder().id(userIdA).email(EMAIL_A).build();
        userB = User.builder().id(userIdB).email(EMAIL_B).build();
    }

    private BigDecimal balanceOf(String walletId) {
        return jdbc.queryForObject("SELECT balance FROM wallets WHERE id = ?", BigDecimal.class, walletId);
    }

    private int pendingOf(String walletId) {
        return jdbc.queryForObject("SELECT pending FROM wallets WHERE id = ?", Integer.class, walletId);
    }

    private int txCountOf(String walletId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM transactions WHERE source_wallet_id = ?",
                Integer.class, walletId);
    }

    private int countPending(String walletId) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions WHERE source_wallet_id = ? AND status = 'PENDING'",
                Integer.class, walletId);
    }

    private String statusOf(String referenceId) {
        return jdbc.queryForObject("SELECT status FROM transactions WHERE reference_id = ?",
                String.class, referenceId);
    }

    private int idemKeyCountOf(String userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM idempotency_keys WHERE user_id = ?",
                Integer.class, userId);
    }

    private String redisIdemKey(String userId, String key) {
        return "transaction:idem:" + userId + ":" + key;
    }

    private Transaction seedPendingTransfer(String src, String dst, BigDecimal amount, int ageMinutes) {
        String refId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO transactions (reference_id, type, status, source_wallet_id, "
                + "destination_wallet_id, amount, description, created_at) "
                + "VALUES (?, 'TRANSFER', 'PENDING', ?, ?, ?, 'seed', NOW() - INTERVAL ? MINUTE)",
                refId, src, dst, amount, ageMinutes);
        jdbc.update("UPDATE wallets SET pending = pending + 1 WHERE id = ?", src);
        return Transaction.builder()
                .referenceId(refId)
                .type(TransactionType.TRANSFER)
                .status(TransactionStatus.PENDING)
                .sourceWalletId(src)
                .destinationWalletId(dst)
                .amount(amount)
                .description("seed")
                .build();
    }

    private record Outcome<T>(T value, Throwable error) {
        boolean ok() {
            return error == null;
        }
    }

    private static <T> List<Outcome<T>> runTasks(List<Callable<T>> tasks) throws Exception {
        int n = tasks.size();
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch ready = new CountDownLatch(n);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Outcome<T>>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return new Outcome<>(task.call(), null);
                    } catch (Throwable t) {
                        return new Outcome<>(null, t);
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            List<Outcome<T>> results = new ArrayList<>();
            for (Future<Outcome<T>> f : futures) {
                results.add(f.get(90, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("Race L1+L2: 10 luồng gọi createPendingWithIdempotency cùng Idempotency-Key => đúng 1 giao dịch, pending = 1")
    void concurrent_sameUserSameKey_createsExactlyOneTransaction() throws Exception {
        String key = "race-key-" + UUID.randomUUID();

        List<Outcome<Transaction>> results = runConcurrently(10, () -> {
            try {
                Transaction tx = idempotencyService.createPendingWithIdempotency(
                        userA, key, TransactionType.TOP_UP, null, new BigDecimal("100000"), "race");
                return new Outcome<>(tx, null);
            } catch (Throwable t) {
                return new Outcome<>(null, t);
            }
        });

        Set<String> refIds = new HashSet<>();
        for (Outcome<Transaction> outcome : results) {
            if (outcome.ok()) {
                refIds.add(outcome.value().getReferenceId());
            } else {
                assertThat(outcome.error()).isInstanceOf(IdempotencyConflictException.class);
            }
        }

        assertThat(refIds).hasSize(1);
        assertThat(txCountOf(walletA)).isEqualTo(1);
        assertThat(idemKeyCountOf(userA.getId())).isEqualTo(1);
        assertThat(pendingOf(walletA)).isEqualTo(1);
    }

    @Test
    @DisplayName("Race MySQL L2 (khi Redis miss/chết): 10 luồng ghi thẳng transactionRecordWithIdempotency cùng key => đúng 1 thắng, 9 rollback sạch")
    void concurrent_mysqlL2Only_sameKey_exactlyOneWinsAndNineRollback() throws Exception {
        String key = "mysql-race-" + UUID.randomUUID();
        String hash = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TOP_UP, walletA, walletA, new BigDecimal("100000"), "mysql race");

        List<Outcome<String>> results = runConcurrently(10, () -> {
            String refId = UUID.randomUUID().toString();
            Transaction tx = Transaction.builder()
                    .referenceId(refId)
                    .type(TransactionType.TOP_UP)
                    .status(TransactionStatus.PENDING)
                    .sourceWalletId(walletA)
                    .destinationWalletId(walletA)
                    .amount(new BigDecimal("100000"))
                    .description("mysql race")
                    .build();
            try {
                transactionService.transactionRecordWithIdempotency(tx, userA.getId(), key, hash, 30);
                return new Outcome<>(refId, null);
            } catch (Throwable t) {
                return new Outcome<>(null, t);
            }
        });

        long okCount = results.stream().filter(Outcome::ok).count();
        long dupCount = results.stream()
                .filter(o -> o.error() instanceof IdempotencyKeyDuplicateException)
                .count();

        assertThat(okCount).isEqualTo(1);
        assertThat(dupCount).isEqualTo(9);
        assertThat(txCountOf(walletA)).isEqualTo(1);
        assertThat(idemKeyCountOf(userA.getId())).isEqualTo(1);
        assertThat(pendingOf(walletA)).isEqualTo(1);
    }

    @Test
    @DisplayName("Race khác user: User A và User B gửi đồng thời cùng 1 Idempotency-Key => cả 2 đều tạo giao dịch độc lập")
    void concurrent_differentUsersSameKey_bothSucceedIndependently() throws Exception {
        String sharedKey = "shared-key-" + UUID.randomUUID();

        List<User> users = List.of(userA, userB);
        List<Outcome<Transaction>> results = new ArrayList<>();

        var pool = Executors.newFixedThreadPool(2);
        var ready = new CountDownLatch(2);
        var go = new CountDownLatch(1);
        try {
            List<Future<Outcome<Transaction>>> futures = new ArrayList<>();
            for (User u : users) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        return new Outcome<>(idempotencyService.createPendingWithIdempotency(
                                u, sharedKey, TransactionType.TOP_UP, null, new BigDecimal("50000"), "cross user"),
                                null);
                    } catch (Throwable t) {
                        return new Outcome<>(null, t);
                    }
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (var f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(results).allMatch(Outcome::ok);
        assertThat(results.get(0).value().getReferenceId())
                .isNotEqualTo(results.get(1).value().getReferenceId());
        assertThat(pendingOf(walletA)).isEqualTo(1);
        assertThat(pendingOf(walletB)).isEqualTo(1);
    }

    @Test
    @DisplayName("R1->R2 (Redis miss, ví đã đầy 5/5 pending): R2 trùng payload vẫn replay R1 (không dính 429) và ghi bù DONE lên Redis")
    void r1MarkDoneFailed_r2SamePayloadWhenPendingFull_replaysR1AndBackfillsRedis() {
        for (int i = 0; i < 4; i++) {
            idempotencyService.createPendingWithIdempotency(
                    userA, "fill-" + i, TransactionType.TOP_UP, null, new BigDecimal("10000"), "fill");
        }

        String r1Key = "r1-fifth-slot";
        Transaction r1 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TOP_UP, null, new BigDecimal("200000"), "fifth");
        assertThat(pendingOf(walletA)).isEqualTo(5);

        // Giả lập R1 markDone bị lỗi -> key không có trên Redis
        redis.delete(redisIdemKey(userA.getId(), r1Key));
        assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), r1Key))).isNull();

        // R2 retry cùng key, cùng payload dù ví đang 5/5 pending -> không bị ExceedPendingException
        Transaction r2 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TOP_UP, null, new BigDecimal("200000"), "fifth");

        assertThat(r2.getReferenceId()).isEqualTo(r1.getReferenceId());
        assertThat(pendingOf(walletA)).isEqualTo(5);
        assertThat(txCountOf(walletA)).isEqualTo(5);

        // Redis đã được ghi bù DONE cho R1
        String cached = redis.opsForValue().get(redisIdemKey(userA.getId(), r1Key));
        assertThat(cached).startsWith("DONE|").endsWith("|" + r1.getReferenceId());
    }

    @Test
    @DisplayName("R1->R2 (Redis miss, R2 khác payload): ném 409 và ghi bù DONE của R1 lên Redis để R3 chặn ngay trên L1")
    void r1MarkDoneFailed_r2DifferentPayload_throwsConflictAndBackfillsR1OnRedis() {
        String r1Key = "r1-mismatch-backfill";
        Transaction r1 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TOP_UP, null, new BigDecimal("100000"), "goc");

        // Giả lập R1 markDone bị lỗi -> Redis trống
        redis.delete(redisIdemKey(userA.getId(), r1Key));
        assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), r1Key))).isNull();

        // R2 gửi cùng key nhưng khác số tiền -> 409
        assertThatThrownBy(() -> idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TOP_UP, null, new BigDecimal("999000"), "goc"))
                .isInstanceOf(IdempotencyConflictException.class);

        // Redis phải đã được ghi bù đúng hash_R1 và ref_R1 (không bị xóa trống)
        String expectedR1Hash = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TOP_UP, walletA, walletA, new BigDecimal("100000"), "goc");
        String cached = redis.opsForValue().get(redisIdemKey(userA.getId(), r1Key));
        assertThat(cached).isEqualTo("DONE|" + expectedR1Hash + "|" + r1.getReferenceId());

        // R3 retry đúng payload của R1 -> nhận lại đúng giao dịch R1, không tạo bản ghi mới
        Transaction r3 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TOP_UP, null, new BigDecimal("100000"), "goc");
        assertThat(r3.getReferenceId()).isEqualTo(r1.getReferenceId());
        assertThat(txCountOf(walletA)).isEqualTo(1);
        assertThat(pendingOf(walletA)).isEqualTo(1);
    }

    @Test
    @DisplayName("R1->R2 rút tiền (Redis miss, số dư giảm sau R1): R2 trùng payload vẫn replay R1 thay vì báo không đủ tiền")
    void r1WithdrawMarkDoneFailed_balanceDroppedBeforeR2_replaysR1InsteadOfNotEnoughAmount() {
        String r1Key = "r1-withdraw-replay";
        Transaction r1 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.WITHDRAW, null, new BigDecimal("400000"), "rut");

        // Giả lập R1 markDone lỗi + số dư ví giảm xuống dưới 400k trước khi R2 retry
        redis.delete(redisIdemKey(userA.getId(), r1Key));
        jdbc.update("UPDATE wallets SET balance = 50000 WHERE id = ?", walletA);

        Transaction r2 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.WITHDRAW, null, new BigDecimal("400000"), "rut");

        assertThat(r2.getReferenceId()).isEqualTo(r1.getReferenceId());
        assertThat(txCountOf(walletA)).isEqualTo(1);
        assertThat(pendingOf(walletA)).isEqualTo(1);
        assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), r1Key)))
                .startsWith("DONE|")
                .endsWith("|" + r1.getReferenceId());
    }

    @Test
    @DisplayName("TRANSFER Race L1+L2: 10 luồng tạo TRANSFER cùng Idempotency-Key => đúng 1 giao dịch, pending ví nguồn = 1")
    void concurrent_transferSameKey_createsExactlyOneTransaction() throws Exception {
        String key = "transfer-same-key-" + UUID.randomUUID();

        List<Outcome<Transaction>> results = runConcurrently(10, () -> {
            try {
                Transaction tx = idempotencyService.createPendingWithIdempotency(
                        userA, key, TransactionType.TRANSFER, walletB, new BigDecimal("100000"), "transfer race");
                return new Outcome<>(tx, null);
            } catch (Throwable t) {
                return new Outcome<>(null, t);
            }
        });

        Set<String> refIds = new HashSet<>();
        for (Outcome<Transaction> outcome : results) {
            if (outcome.ok()) {
                refIds.add(outcome.value().getReferenceId());
            } else {
                assertThat(outcome.error()).isInstanceOf(IdempotencyConflictException.class);
            }
        }

        assertThat(refIds).hasSize(1);
        assertThat(txCountOf(walletA)).isEqualTo(1);
        assertThat(txCountOf(walletB)).isZero();
        assertThat(idemKeyCountOf(userA.getId())).isEqualTo(1);
        assertThat(pendingOf(walletA)).isEqualTo(1);
        assertThat(pendingOf(walletB)).isZero();
    }

    @RepeatedTest(10)
    @DisplayName("TRANSFER hai chiều A<->B đồng thời (createPendingWithIdempotency): không deadlock, đúng 5/ví thành công, Redis nhả khóa sạch khi 429")
    void concurrent_bidirectionalTransfers_createPending_noDeadlock() throws Exception {
        List<Callable<Transaction>> tasks = new ArrayList<>();
        List<String> keysA = new ArrayList<>();
        List<String> keysB = new ArrayList<>();

        for (int i = 0; i < 10; i++) {
            String keyA = "ab-" + UUID.randomUUID();
            String keyB = "ba-" + UUID.randomUUID();
            keysA.add(keyA);
            keysB.add(keyB);
            tasks.add(() -> idempotencyService.createPendingWithIdempotency(
                    userA, keyA, TransactionType.TRANSFER, walletB, new BigDecimal("20000"), "ab"));
            tasks.add(() -> idempotencyService.createPendingWithIdempotency(
                    userB, keyB, TransactionType.TRANSFER, walletA, new BigDecimal("20000"), "ba"));
        }

        List<Outcome<Transaction>> results = runTasks(tasks);

        assertThat(results.stream().filter(o -> !o.ok())
                .map(Outcome::error)
                .filter(e -> e instanceof PessimisticLockingFailureException || e instanceof TransactionRecordError))
                .as("chuyển tiền hai chiều không được deadlock hay lỗi khóa DB")
                .isEmpty();

        long okA = 0;
        long exceedA = 0;
        long okB = 0;
        long exceedB = 0;
        for (int i = 0; i < 10; i++) {
            Outcome<Transaction> resA = results.get(i * 2);
            if (resA.ok()) {
                okA++;
            } else {
                assertThat(resA.error()).isInstanceOf(ExceedPendingException.class);
                assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), keysA.get(i)))).isNull();
                exceedA++;
            }

            Outcome<Transaction> resB = results.get(i * 2 + 1);
            if (resB.ok()) {
                okB++;
            } else {
                assertThat(resB.error()).isInstanceOf(ExceedPendingException.class);
                assertThat(redis.opsForValue().get(redisIdemKey(userB.getId(), keysB.get(i)))).isNull();
                exceedB++;
            }
        }

        assertThat(okA).isEqualTo(5);
        assertThat(exceedA).isEqualTo(5);
        assertThat(okB).isEqualTo(5);
        assertThat(exceedB).isEqualTo(5);
        assertThat(pendingOf(walletA)).isEqualTo(5);
        assertThat(pendingOf(walletB)).isEqualTo(5);
        assertThat(txCountOf(walletA)).isEqualTo(5);
        assertThat(txCountOf(walletB)).isEqualTo(5);
    }

    @RepeatedTest(10)
    @DisplayName("TRANSFER hai chiều A<->B đồng thời (MySQL L2 trực tiếp): không deadlock khi 20 luồng đâm thẳng lockWalletsForTransfer")
    void concurrent_bidirectionalTransfers_mysqlL2Only_noDeadlock() throws Exception {
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> {
                String refId = UUID.randomUUID().toString();
                Transaction tx = Transaction.builder()
                        .referenceId(refId)
                        .type(TransactionType.TRANSFER)
                        .status(TransactionStatus.PENDING)
                        .sourceWalletId(walletA)
                        .destinationWalletId(walletB)
                        .amount(new BigDecimal("20000"))
                        .description("l2-ab")
                        .build();
                String hash = IdempotencyHashUtil.computeRequestHash(
                        TransactionType.TRANSFER, walletA, walletB, new BigDecimal("20000"), "l2-ab");
                transactionService.transactionRecordWithIdempotency(
                        tx, userA.getId(), "l2-ab-" + UUID.randomUUID(), hash, 30);
                return refId;
            });
            tasks.add(() -> {
                String refId = UUID.randomUUID().toString();
                Transaction tx = Transaction.builder()
                        .referenceId(refId)
                        .type(TransactionType.TRANSFER)
                        .status(TransactionStatus.PENDING)
                        .sourceWalletId(walletB)
                        .destinationWalletId(walletA)
                        .amount(new BigDecimal("20000"))
                        .description("l2-ba")
                        .build();
                String hash = IdempotencyHashUtil.computeRequestHash(
                        TransactionType.TRANSFER, walletB, walletA, new BigDecimal("20000"), "l2-ba");
                transactionService.transactionRecordWithIdempotency(
                        tx, userB.getId(), "l2-ba-" + UUID.randomUUID(), hash, 30);
                return refId;
            });
        }

        List<Outcome<String>> results = runTasks(tasks);

        assertThat(results.stream().filter(o -> !o.ok())
                .map(Outcome::error)
                .filter(e -> e instanceof PessimisticLockingFailureException || e instanceof TransactionRecordError))
                .as("MySQL L2 hai chiều A<->B không được xảy ra deadlock")
                .isEmpty();

        long okCount = results.stream().filter(Outcome::ok).count();
        long exceedCount = results.stream().filter(o -> o.error() instanceof ExceedPendingException).count();
        assertThat(okCount).isEqualTo(10);
        assertThat(exceedCount).isEqualTo(10);
        assertThat(pendingOf(walletA)).isEqualTo(5);
        assertThat(pendingOf(walletB)).isEqualTo(5);
    }

    @RepeatedTest(10)
    @DisplayName("Race tạo TRANSFER hai chiều song song với execute(TRANSFER) hai chiều => không deadlock, bảo toàn tiền và pending")
    void concurrent_createTransfer_vs_executeBidirectional_noDeadlockAndConsistent() throws Exception {
        List<Transaction> seeded = List.of(
                seedPendingTransfer(walletA, walletB, new BigDecimal("50000"), 0),
                seedPendingTransfer(walletA, walletB, new BigDecimal("50000"), 0),
                seedPendingTransfer(walletB, walletA, new BigDecimal("30000"), 0),
                seedPendingTransfer(walletB, walletA, new BigDecimal("30000"), 0));

        List<Callable<String>> tasks = new ArrayList<>();
        for (Transaction tx : seeded) {
            tasks.add(() -> {
                transactionService.execute(tx);
                return tx.getReferenceId();
            });
        }
        for (int i = 0; i < 2; i++) {
            tasks.add(() -> idempotencyService.createPendingWithIdempotency(
                    userA, "create-ab-" + UUID.randomUUID(), TransactionType.TRANSFER, walletB,
                    new BigDecimal("40000"), "race-exec-ab").getReferenceId());
            tasks.add(() -> idempotencyService.createPendingWithIdempotency(
                    userB, "create-ba-" + UUID.randomUUID(), TransactionType.TRANSFER, walletA,
                    new BigDecimal("40000"), "race-exec-ba").getReferenceId());
        }

        List<Outcome<String>> results = runTasks(tasks);

        assertThat(results).allSatisfy(outcome -> assertThat(outcome.error()).isNull());
        for (Transaction tx : seeded) {
            assertThat(statusOf(tx.getReferenceId())).isEqualTo("SUCCESS");
        }
        assertThat(balanceOf(walletA)).isEqualByComparingTo("460000");
        assertThat(balanceOf(walletB)).isEqualByComparingTo("540000");
        assertThat(balanceOf(walletA).add(balanceOf(walletB))).isEqualByComparingTo("1000000");
        assertThat(pendingOf(walletA)).isEqualTo(2).isEqualTo(countPending(walletA));
        assertThat(pendingOf(walletB)).isEqualTo(2).isEqualTo(countPending(walletB));
    }

    @RepeatedTest(15)
    @DisplayName("Race createTransfer vs execute làm tụt số dư => từ chối nếu hết tiền và nhả khóa Redis IN_PROGRESS ngay")
    void concurrent_createTransfer_vs_executeDrainingBalance_neverCreatesInvalidPendingAndReleasesRedisLock()
            throws Exception {
        jdbc.update("UPDATE wallets SET balance = 100000 WHERE id = ?", walletA);
        Transaction drainTx = seedPendingTransfer(walletA, walletB, new BigDecimal("90000"), 0);
        String key = "drain-race-" + UUID.randomUUID();

        List<Outcome<Object>> results = runTasks(List.of(
                () -> {
                    transactionService.execute(drainTx);
                    return "EXECUTED";
                },
                () -> idempotencyService.createPendingWithIdempotency(
                        userA, key, TransactionType.TRANSFER, walletB, new BigDecimal("50000"), "race drain")));

        assertThat(results.get(0).ok()).isTrue();
        assertThat(balanceOf(walletA)).isEqualByComparingTo("10000");
        assertThat(balanceOf(walletB)).isEqualByComparingTo("590000");

        Outcome<Object> createOutcome = results.get(1);
        if (createOutcome.ok()) {
            assertThat(txCountOf(walletA)).isEqualTo(2);
            assertThat(pendingOf(walletA)).isEqualTo(1);
        } else {
            assertThat(createOutcome.error()).isInstanceOf(NotEnoughAmountException.class);
            assertThat(txCountOf(walletA)).isEqualTo(1);
            assertThat(pendingOf(walletA)).isZero();
            assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), key))).isNull();

            // Khóa Redis đã nhả nên user có thể thử lại ngay với số tiền hợp lệ bằng chính key đó
            Transaction retried = idempotencyService.createPendingWithIdempotency(
                    userA, key, TransactionType.TRANSFER, walletB, new BigDecimal("10000"), "retry valid");
            assertThat(retried.getAmount()).isEqualByComparingTo("10000");
            assertThat(pendingOf(walletA)).isEqualTo(1);
        }
    }

    @RepeatedTest(15)
    @DisplayName("Race createTransfer vs khóa ví đích (LOCKED) => nếu chạy sau thì từ chối, không để lại pending và nhả Redis lock")
    void concurrent_createTransfer_vs_lockDestinationWallet_neverLeavesStalePendingAndReleasesRedisLock()
            throws Exception {
        String key = "lock-dest-" + UUID.randomUUID();

        List<Outcome<Object>> results = runTasks(List.of(
                () -> jdbc.update("UPDATE wallets SET status = 'LOCKED' WHERE id = ?", walletB),
                () -> idempotencyService.createPendingWithIdempotency(
                        userA, key, TransactionType.TRANSFER, walletB, new BigDecimal("50000"), "race lock")));

        assertThat(results.get(0).ok()).isTrue();
        Outcome<Object> createOutcome = results.get(1);
        if (createOutcome.ok()) {
            assertThat(txCountOf(walletA)).isEqualTo(1);
            assertThat(pendingOf(walletA)).isEqualTo(1);
        } else {
            assertThat(createOutcome.error()).isInstanceOf(InvalidTransactionException.class);
            assertThat(txCountOf(walletA)).isZero();
            assertThat(pendingOf(walletA)).isZero();
            assertThat(idemKeyCountOf(userA.getId())).isZero();
            assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), key))).isNull();
        }
    }

    @RepeatedTest(10)
    @DisplayName("Race createPendingWithIdempotency(TRANSFER A<->B) vs expirePending => mọi lỗi khóa đều bọc TransactionRecordError, nhả Redis lock và pending khớp DB")
    void concurrent_createTransfer_vs_expirePending_noUnhandledErrorsAndPendingConsistent() throws Exception {
        for (int i = 0; i < 5; i++) {
            seedPendingTransfer(walletA, walletB, new BigDecimal("10000"), 31);
            seedPendingTransfer(walletB, walletA, new BigDecimal("10000"), 31);
        }

        List<Callable<Object>> tasks = new ArrayList<>();
        List<String> keysA = new ArrayList<>();
        List<String> keysB = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            String keyA = "exp-create-ab-" + UUID.randomUUID();
            String keyB = "exp-create-ba-" + UUID.randomUUID();
            keysA.add(keyA);
            keysB.add(keyB);
            tasks.add(() -> idempotencyService.createPendingWithIdempotency(
                    userA, keyA, TransactionType.TRANSFER, walletB, new BigDecimal("10000"), "exp-ab"));
            tasks.add(() -> idempotencyService.createPendingWithIdempotency(
                    userB, keyB, TransactionType.TRANSFER, walletA, new BigDecimal("10000"), "exp-ba"));
        }
        tasks.add(() -> transactionRepository.expirePending(30));
        tasks.add(() -> transactionRepository.expirePending(30));

        List<Outcome<Object>> results = runTasks(tasks);

        for (int i = 0; i < 3; i++) {
            Outcome<Object> outA = results.get(i * 2);
            if (!outA.ok()) {
                assertThat(outA.error()).isInstanceOfAny(ExceedPendingException.class, TransactionRecordError.class);
                assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), keysA.get(i)))).isNull();
            }
            Outcome<Object> outB = results.get(i * 2 + 1);
            if (!outB.ok()) {
                assertThat(outB.error()).isInstanceOfAny(ExceedPendingException.class, TransactionRecordError.class);
                assertThat(redis.opsForValue().get(redisIdemKey(userB.getId(), keysB.get(i)))).isNull();
            }
        }
        for (int i = 6; i < 8; i++) {
            Outcome<Object> expOut = results.get(i);
            if (!expOut.ok()) {
                assertThat(expOut.error()).isInstanceOf(PessimisticLockingFailureException.class);
            }
        }

        assertThat(pendingOf(walletA)).isEqualTo(countPending(walletA)).isBetween(0, 5);
        assertThat(pendingOf(walletB)).isEqualTo(countPending(walletB)).isBetween(0, 5);
    }

    @Test
    @DisplayName("R1->R2 chuyển tiền (Redis miss, ví đích bị LOCKED sau R1): R2 trùng payload vẫn replay R1 và ghi bù DONE lên Redis")
    void r1TransferMarkDoneFailed_destLockedBeforeR2_replaysR1InsteadOfInvalidTransaction() {
        String r1Key = "r1-transfer-replay";
        Transaction r1 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TRANSFER, walletB, new BigDecimal("150000"), "chuyen");

        // Giả lập R1 markDone lỗi + ví đích bị LOCKED trước khi R2 retry
        redis.delete(redisIdemKey(userA.getId(), r1Key));
        jdbc.update("UPDATE wallets SET status = 'LOCKED' WHERE id = ?", walletB);

        Transaction r2 = idempotencyService.createPendingWithIdempotency(
                userA, r1Key, TransactionType.TRANSFER, walletB, new BigDecimal("150000"), "chuyen");

        assertThat(r2.getReferenceId()).isEqualTo(r1.getReferenceId());
        assertThat(txCountOf(walletA)).isEqualTo(1);
        assertThat(pendingOf(walletA)).isEqualTo(1);
        assertThat(redis.opsForValue().get(redisIdemKey(userA.getId(), r1Key)))
                .startsWith("DONE|")
                .endsWith("|" + r1.getReferenceId());
    }
}

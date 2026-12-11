package com.backend.backend.transaction.concurrency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import com.backend.backend.transaction.MySqlIntegrationTestBase;
import com.backend.backend.transaction.Transaction;
import com.backend.backend.transaction.TransactionRepository;
import com.backend.backend.transaction.TransactionService;
import com.backend.backend.transaction.TransactionStatus;
import com.backend.backend.transaction.TransactionType;
import com.backend.backend.transaction.customexception.TransactionError;
import com.backend.backend.transaction.customexception.TransactionRecordError;
import com.backend.backend.transaction.idempotency.IdempotencyKeyRepository;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyKeyDuplicateException;
import com.zaxxer.hikari.HikariDataSource;

@SpringJUnitConfig(TransactionAtomicityTest.Config.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
public class TransactionAtomicityTest extends MySqlIntegrationTestBase {

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @Import({ TransactionRepository.class, IdempotencyKeyRepository.class, TransactionService.class })
    static class Config {

        @Bean(destroyMethod = "close")
        HikariDataSource dataSource() {
            return newDataSource(10, 10, 30000);
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }

        @Bean
        PlatformTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }
    }

    @Autowired
    private TransactionService transactionService;

    @MockitoSpyBean
    private TransactionRepository transactionRepository;

    @MockitoSpyBean
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @BeforeEach
    void resetState() {
        reset(transactionRepository, idempotencyKeyRepository);
    }

    private String createWalletWithId(String walletId, String balance, int pending) {
        String email = walletId + "-" + UUID.randomUUID() + "@test.com";
        jdbc.update("INSERT INTO users (email, password) VALUES (?, ?)", email, "hash");
        String userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", String.class, email);
        jdbc.update("INSERT INTO wallets (id, user_id, balance, status, pending) VALUES (?, ?, ?, 'ACTIVE', ?)",
                walletId, userId, new BigDecimal(balance), pending);
        return userId;
    }

    private Transaction seedPendingTransfer(String sourceId, String destId, String amount) {
        String ref = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO transactions (reference_id, type, status, source_wallet_id, "
                + "destination_wallet_id, amount, description) VALUES (?, 'TRANSFER', 'PENDING', ?, ?, ?, 'test')",
                ref, sourceId, destId, new BigDecimal(amount));
        return Transaction.builder()
                .referenceId(ref)
                .type(TransactionType.TRANSFER)
                .status(TransactionStatus.PENDING)
                .sourceWalletId(sourceId)
                .destinationWalletId(destId)
                .amount(new BigDecimal(amount))
                .description("test")
                .build();
    }

    @ParameterizedTest(name = "nguồn={0}, đích={1}")
    @CsvSource({ "wallet-a, wallet-b", "wallet-b, wallet-a" })
    @DisplayName("TRANSFER: nguồn hết tiền lúc execute => rollback sạch (kể cả chiều credit chạy trước debit)")
    void execute_transferSourceBecameInsufficient_rollsBackEverything(String sourceId, String destId) {
        createWalletWithId(sourceId, "1000", 1);
        createWalletWithId(destId, "0", 0);
        Transaction tx = seedPendingTransfer(sourceId, destId, "800");

        jdbc.update("UPDATE wallets SET balance = 100 WHERE id = ?", sourceId);

        assertThatThrownBy(() -> transactionService.execute(tx))
                .isInstanceOf(TransactionError.class);

        assertThat(balanceOf(destId)).isEqualByComparingTo("0");
        assertThat(balanceOf(sourceId)).isEqualByComparingTo("100");
        assertThat(statusOf(tx.getReferenceId())).isEqualTo("PENDING");
        assertThat(pendingOf(sourceId)).isEqualTo(1);
    }

    @ParameterizedTest(name = "nguồn={0}, đích={1}")
    @CsvSource({ "wallet-a, wallet-b", "wallet-b, wallet-a" })
    @DisplayName("TRANSFER: ví đích bị LOCKED lúc execute => rollback sạch (kể cả chiều debit chạy trước credit)")
    void execute_transferDestinationBecameLocked_rollsBackEverything(String sourceId, String destId) {
        createWalletWithId(sourceId, "1000", 1);
        createWalletWithId(destId, "0", 0);
        Transaction tx = seedPendingTransfer(sourceId, destId, "800");

        jdbc.update("UPDATE wallets SET status = 'LOCKED' WHERE id = ?", destId);

        assertThatThrownBy(() -> transactionService.execute(tx))
                .isInstanceOf(TransactionError.class);

        assertThat(balanceOf(sourceId)).isEqualByComparingTo("1000");
        assertThat(balanceOf(destId)).isEqualByComparingTo("0");
        assertThat(statusOf(tx.getReferenceId())).isEqualTo("PENDING");
        assertThat(pendingOf(sourceId)).isEqualTo(1);
    }

    @Test
    @DisplayName("TRANSFER: lỗi DB ngay tại decreasePending (sau khi đã cộng/trừ tiền) => rollback toàn bộ số dư và status")
    void execute_whenDecreasePendingThrowsDbError_rollsBackMoneyAndStatus() {
        createWalletWithId("wallet-a", "1000", 1);
        createWalletWithId("wallet-b", "500", 0);
        Transaction tx = seedPendingTransfer("wallet-a", "wallet-b", "400");

        doThrow(new DataAccessResourceFailureException("simulated DB drop"))
                .when(transactionRepository).decreasePending(anyString());

        assertThatThrownBy(() -> transactionService.execute(tx))
                .isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(balanceOf("wallet-a")).isEqualByComparingTo("1000");
        assertThat(balanceOf("wallet-b")).isEqualByComparingTo("500");
        assertThat(statusOf(tx.getReferenceId())).isEqualTo("PENDING");
        assertThat(pendingOf("wallet-a")).isEqualTo(1);
    }

    @Test
    @DisplayName("transactionRecord: INSERT lỗi DB sau khi đã increasePending => rollback bộ đếm pending về 0")
    void transactionRecord_whenInsertFails_rollsBackPendingIncrement() {
        createWalletWithId("wallet-a", "1000", 0);
        Transaction tx = Transaction.builder()
                .referenceId(UUID.randomUUID().toString())
                .type(TransactionType.TOP_UP)
                .status(TransactionStatus.PENDING)
                .sourceWalletId("wallet-a")
                .destinationWalletId("wallet-a")
                .amount(new BigDecimal("500"))
                .description("test")
                .build();

        doThrow(new DataAccessResourceFailureException("insert failed"))
                .when(transactionRepository).transactionRecord(tx);

        assertThatThrownBy(() -> transactionService.transactionRecord(tx))
                .isInstanceOf(TransactionRecordError.class);

        assertThat(pendingOf("wallet-a")).isZero();
    }

    @Test
    @DisplayName("transactionRecordWithIdempotency: lỗi MySQL tại bước insert idempotency_keys => rollback cả transactions lẫn pending")
    void transactionRecordWithIdempotency_whenIdemInsertFails_rollsBackTransactionAndPending() {
        String userId = createWalletWithId("wallet-a", "1000", 0);
        String refId = UUID.randomUUID().toString();
        String hash = "a".repeat(64);
        Transaction tx = Transaction.builder()
                .referenceId(refId)
                .type(TransactionType.TOP_UP)
                .status(TransactionStatus.PENDING)
                .sourceWalletId("wallet-a")
                .destinationWalletId("wallet-a")
                .amount(new BigDecimal("500"))
                .description("test")
                .build();

        doThrow(new DataAccessResourceFailureException("simulated MySQL drop on idempotency_keys"))
                .when(idempotencyKeyRepository).insert(userId, "idem-fail-1", hash, refId, 30);

        assertThatThrownBy(() -> transactionService.transactionRecordWithIdempotency(
                tx, userId, "idem-fail-1", hash, 30))
                .isInstanceOf(TransactionRecordError.class);

        assertThat(pendingOf("wallet-a")).isZero();
        Integer txCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions WHERE reference_id = ?", Integer.class, refId);
        assertThat(txCount).isZero();
    }

    @Test
    @DisplayName("transactionRecordWithIdempotency: trùng PK idempotency_keys lúc race => ném IdempotencyKeyDuplicateException và rollback sạch transactions + pending")
    void transactionRecordWithIdempotency_whenIdemInsertDuplicates_rollsBackTransactionAndPending() {
        String userId = createWalletWithId("wallet-a", "1000", 0);
        String refId = UUID.randomUUID().toString();
        String hash = "b".repeat(64);
        Transaction tx = Transaction.builder()
                .referenceId(refId)
                .type(TransactionType.TOP_UP)
                .status(TransactionStatus.PENDING)
                .sourceWalletId("wallet-a")
                .destinationWalletId("wallet-a")
                .amount(new BigDecimal("500"))
                .description("test")
                .build();

        doThrow(new DuplicateKeyException("duplicate PK on race"))
                .when(idempotencyKeyRepository).insert(userId, "idem-dup-1", hash, refId, 30);

        assertThatThrownBy(() -> transactionService.transactionRecordWithIdempotency(
                tx, userId, "idem-dup-1", hash, 30))
                .isInstanceOf(IdempotencyKeyDuplicateException.class);

        assertThat(pendingOf("wallet-a")).isZero();
        Integer txCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transactions WHERE reference_id = ?", Integer.class, refId);
        assertThat(txCount).isZero();
    }
}
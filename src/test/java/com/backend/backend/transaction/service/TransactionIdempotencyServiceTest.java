package com.backend.backend.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import com.backend.backend.auth.model.User;
import com.backend.backend.transaction.Transaction;
import com.backend.backend.transaction.TransactionService;
import com.backend.backend.transaction.TransactionStatus;
import com.backend.backend.transaction.TransactionType;
import com.backend.backend.transaction.customexception.ExceedPendingException;
import com.backend.backend.transaction.customexception.TransactionRecordError;
import com.backend.backend.transaction.dto.TransactionRequest;
import com.backend.backend.transaction.idempotency.IdempotencyHashUtil;
import com.backend.backend.transaction.idempotency.IdempotencyKey;
import com.backend.backend.transaction.idempotency.IdempotencyKeyRepository;
import com.backend.backend.transaction.idempotency.IdempotencyRedisStore;
import com.backend.backend.transaction.idempotency.IdempotencyRedisStore.AcquireResult;
import com.backend.backend.transaction.idempotency.IdempotencyRedisStore.AcquireStatus;
import com.backend.backend.transaction.idempotency.TransactionIdempotencyService;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyConflictException;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyKeyDuplicateException;
import com.backend.backend.transaction.idempotency.customexception.InvalidIdempotencyKeyException;
import com.backend.backend.wallet.Wallet;
import com.backend.backend.wallet.WalletService;

@ExtendWith(MockitoExtension.class)
class TransactionIdempotencyServiceTest {

    private static final String USER_ID = "user-1";
    private static final String EMAIL = "an@gmail.com";
    private static final String WALLET_ID = "wallet-1";
    private static final String KEY = "idem-001";
    private static final BigDecimal AMOUNT = new BigDecimal("500000");
    private static final String DESC = "Nap tien";

    @Mock
    private IdempotencyRedisStore redisStore;
    @Mock
    private IdempotencyKeyRepository idempotencyKeyRepository;
    @Mock
    private TransactionService transactionService;
    @Mock
    private WalletService walletService;

    private TransactionIdempotencyService service;
    private User user;
    private Wallet wallet;
    private String expectedHash;

    @BeforeEach
    void setUp() {
        service = new TransactionIdempotencyService(
                redisStore, idempotencyKeyRepository, transactionService, walletService);
        ReflectionTestUtils.setField(service, "dbTtlMinutes", 30);

        user = User.builder().id(USER_ID).email(EMAIL).build();
        wallet = new Wallet();
        wallet.setId(WALLET_ID);
        expectedHash = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TOP_UP, WALLET_ID, WALLET_ID, AMOUNT, DESC);
    }

    private void stubWallet() {
        when(walletService.getWalletDetails(EMAIL)).thenReturn(wallet);
    }

    private Transaction sampleTx(String refId) {
        return Transaction.builder()
                .referenceId(refId)
                .type(TransactionType.TOP_UP)
                .status(TransactionStatus.PENDING)
                .sourceWalletId(WALLET_ID)
                .destinationWalletId(WALLET_ID)
                .amount(AMOUNT)
                .description(DESC)
                .build();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = { "   ", "\t\n" })
    @DisplayName("Key null hoặc trống => ném InvalidIdempotencyKeyException và không chạm Redis/DB")
    void createPending_blankKey_throwsInvalidAndTouchesNothing(String rawKey) {
        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, rawKey, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(InvalidIdempotencyKeyException.class);

        verifyNoInteractions(walletService, redisStore, idempotencyKeyRepository, transactionService);
    }

    @Test
    @DisplayName("Key vượt quá 100 ký tự => ném InvalidIdempotencyKeyException")
    void createPending_keyTooLong_throwsInvalid() {
        String tooLong = "k".repeat(101);

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, tooLong, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(InvalidIdempotencyKeyException.class);

        verifyNoInteractions(walletService, redisStore, idempotencyKeyRepository, transactionService);
    }

    @Test
    @DisplayName("Redis L1 HIT_DONE => trả giao dịch cũ ngay, không ghi MySQL")
    void createPending_redisHitDone_replaysWithoutDbWrite() {
        stubWallet();
        Transaction existingTx = sampleTx("ref-old");
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.HIT_DONE, "ref-old"));
        when(transactionService.findTransactionByRefId("ref-old")).thenReturn(existingTx);

        Transaction result = service.createPendingWithIdempotency(
                user, "  " + KEY + "  ", TransactionType.TOP_UP, null, AMOUNT, DESC);

        assertThat(result).isSameAs(existingTx);
        verify(transactionService, never()).transactionRecordWithIdempotency(any(), any(), any(), any(), anyInt());
        verify(redisStore, never()).markDone(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Redis L1 CONFLICT_IN_PROGRESS hoặc CONFLICT_PAYLOAD_MISMATCH => ném 409 IdempotencyConflictException")
    void createPending_redisConflicts_throwConflict() {
        stubWallet();
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.CONFLICT_IN_PROGRESS, null));

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(IdempotencyConflictException.class);

        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.CONFLICT_PAYLOAD_MISMATCH, null));

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(IdempotencyConflictException.class);

        verifyNoInteractions(transactionService);
    }

    @Test
    @DisplayName("Redis L1 lỗi (REDIS_UNAVAILABLE) => fail-open đi xuống MySQL L2 và vẫn tạo giao dịch thành công")
    void createPending_redisUnavailable_fallsBackToMysqlSuccessfully() {
        stubWallet();
        Transaction built = sampleTx("ref-new");
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.REDIS_UNAVAILABLE, null));
        when(transactionService.toTransaction(any(TransactionRequest.class))).thenReturn(built);
        when(transactionService.findTransactionByRefId(anyString())).thenReturn(built);

        Transaction result = service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC);

        assertThat(result).isSameAs(built);
        verify(transactionService).transactionRecordWithIdempotency(
                eq(built), eq(USER_ID), eq(KEY), eq(expectedHash), eq(30));
        verify(redisStore).markDone(eq(USER_ID), eq(KEY), eq(expectedHash), anyString());
    }

    @Test
    @DisplayName("MySQL lỗi sau khi đã giữ khóa Redis (ACQUIRED) => nhả khóa IN_PROGRESS ngay để user thử lại")
    void createPending_mysqlFailsAfterRedisAcquired_releasesInProgressLock() {
        stubWallet();
        Transaction built = sampleTx("ref-new");
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.ACQUIRED, null));
        when(transactionService.toTransaction(any(TransactionRequest.class))).thenReturn(built);
        doThrow(new TransactionRecordError("MySQL connection lost"))
                .when(transactionService).transactionRecordWithIdempotency(any(), any(), any(), any(), anyInt());

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(TransactionRecordError.class);

        verify(redisStore).releaseInProgress(USER_ID, KEY, expectedHash);
        verify(redisStore, never()).markDone(any(), any(), any(), any());
    }

    @Test
    @DisplayName("MySQL lỗi khi Redis vốn đã REDIS_UNAVAILABLE => không gọi releaseInProgress vì chưa giữ khóa")
    void createPending_mysqlFailsWhenRedisUnavailable_doesNotReleaseLock() {
        stubWallet();
        Transaction built = sampleTx("ref-new");
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.REDIS_UNAVAILABLE, null));
        when(transactionService.toTransaction(any(TransactionRequest.class))).thenReturn(built);
        doThrow(new ExceedPendingException("Vượt pending"))
                .when(transactionService).transactionRecordWithIdempotency(any(), any(), any(), any(), anyInt());

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(ExceedPendingException.class);

        verify(redisStore, never()).releaseInProgress(any(), any(), any());
    }

    @Test
    @DisplayName("Kịch bản R1->R2 cùng payload (sau khi R1 lỗi markDone): MySQL L2 bắt trùng => ghi bù markDone lên Redis và trả giao dịch R1")
    void createPending_r2SamePayloadAfterRedisMiss_backfillsRedisAndReplaysR1() {
        stubWallet();
        Transaction built = sampleTx("ref-r2");
        Transaction r1Tx = sampleTx("ref-r1");
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.ACQUIRED, null));
        when(transactionService.toTransaction(any(TransactionRequest.class))).thenReturn(built);
        doThrow(new IdempotencyKeyDuplicateException("Trùng Idempotency-Key"))
                .when(transactionService).transactionRecordWithIdempotency(any(), any(), any(), any(), anyInt());
        when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, KEY))
                .thenReturn(Optional.of(IdempotencyKey.builder()
                        .userId(USER_ID)
                        .idempotencyKey(KEY)
                        .requestHash(expectedHash)
                        .transactionReferenceId("ref-r1")
                        .build()));
        when(transactionService.findTransactionByRefId("ref-r1")).thenReturn(r1Tx);

        Transaction result = service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC);

        assertThat(result).isSameAs(r1Tx);
        verify(redisStore).markDone(USER_ID, KEY, expectedHash, "ref-r1");
        verify(redisStore, never()).releaseInProgress(any(), any(), any());
    }

    @Test
    @DisplayName("Kịch bản R1->R2 khác payload (sau khi R1 lỗi markDone): MySQL L2 bắt trùng => ghi bù markDone của R1 lên Redis và ném 409")
    void createPending_r2DifferentPayloadAfterRedisMiss_backfillsR1IntoRedisAndThrowsConflict() {
        stubWallet();
        BigDecimal r2Amount = new BigDecimal("999000");
        String r2Hash = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TOP_UP, WALLET_ID, WALLET_ID, r2Amount, DESC);
        Transaction builtR2 = sampleTx("ref-r2");

        when(redisStore.tryAcquire(USER_ID, KEY, r2Hash))
                .thenReturn(new AcquireResult(AcquireStatus.ACQUIRED, null));
        when(transactionService.toTransaction(any(TransactionRequest.class))).thenReturn(builtR2);
        doThrow(new IdempotencyKeyDuplicateException("Trùng Idempotency-Key"))
                .when(transactionService).transactionRecordWithIdempotency(any(), any(), any(), any(), anyInt());
        when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, KEY))
                .thenReturn(Optional.of(IdempotencyKey.builder()
                        .userId(USER_ID)
                        .idempotencyKey(KEY)
                        .requestHash(expectedHash) // hash gốc của R1
                        .transactionReferenceId("ref-r1")
                        .build()));

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, r2Amount, DESC))
                .isInstanceOf(IdempotencyConflictException.class);

        // Phải ghi bù đúng hash_R1 và ref_R1 lên Redis, không để Redis trống
        verify(redisStore).markDone(USER_ID, KEY, expectedHash, "ref-r1");
        verify(redisStore, never()).releaseInProgress(any(), any(), any());
    }

    @Test
    @DisplayName("MySQL báo trùng nhưng bản ghi vừa bị dọn mất khi tra lại => nhả khóa Redis và ném 409")
    void createPending_mysqlDuplicateButVanishedOnLookup_releasesLockAndThrowsConflict() {
        stubWallet();
        Transaction built = sampleTx("ref-r2");
        when(redisStore.tryAcquire(USER_ID, KEY, expectedHash))
                .thenReturn(new AcquireResult(AcquireStatus.ACQUIRED, null));
        when(transactionService.toTransaction(any(TransactionRequest.class))).thenReturn(built);
        doThrow(new IdempotencyKeyDuplicateException("Trùng Idempotency-Key"))
                .when(transactionService).transactionRecordWithIdempotency(any(), any(), any(), any(), anyInt());
        when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, KEY)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.createPendingWithIdempotency(
                user, KEY, TransactionType.TOP_UP, null, AMOUNT, DESC))
                .isInstanceOf(IdempotencyConflictException.class);

        verify(redisStore).releaseInProgress(USER_ID, KEY, expectedHash);
    }

    @Test
    @DisplayName("IdempotencyHashUtil: chuẩn hóa số 0 thập phân & khoảng trắng; chống va chạm ghép chuỗi")
    void hashUtil_normalizesAndAvoidsDelimiterCollision() {
        String h1 = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TRANSFER, "w1", "w2", new BigDecimal("1000"), "  ghi chu  ");
        String h2 = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TRANSFER, "w1", "w2", new BigDecimal("1000.00"), "ghi chu");
        assertThat(h1).hasSize(64).isEqualTo(h2);

        String c1 = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TRANSFER, "ab", "c", new BigDecimal("100"), "");
        String c2 = IdempotencyHashUtil.computeRequestHash(
                TransactionType.TRANSFER, "a", "bc", new BigDecimal("100"), "");
        assertThat(c1).isNotEqualTo(c2);
    }
}

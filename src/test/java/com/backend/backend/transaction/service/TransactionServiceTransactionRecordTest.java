package com.backend.backend.transaction.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import com.backend.backend.transaction.Transaction;
import com.backend.backend.transaction.TransactionRepository;
import com.backend.backend.transaction.TransactionRepository.LockedTransferWallets;
import com.backend.backend.transaction.TransactionRepository.WalletLockSnapshot;
import com.backend.backend.transaction.TransactionService;
import com.backend.backend.transaction.TransactionStatus;
import com.backend.backend.transaction.TransactionType;
import com.backend.backend.transaction.customexception.DuplicateTransactionException;
import com.backend.backend.transaction.customexception.ExceedPendingException;
import com.backend.backend.transaction.customexception.InvalidTransactionException;
import com.backend.backend.transaction.customexception.NotEnoughAmountException;
import com.backend.backend.transaction.customexception.TransactionRecordError;
import com.backend.backend.transaction.idempotency.IdempotencyKey;
import com.backend.backend.transaction.idempotency.IdempotencyKeyRepository;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyKeyDuplicateException;

@ExtendWith(MockitoExtension.class)
class TransactionServiceTransactionRecordTest {

        private static final String SOURCE = "wallet-source";
        private static final String DEST = "wallet-dest";
        private static final String REF_ID = "ref-123";
        private static final String USER_ID = "user-1";
        private static final String IDEM_KEY = "idem-123";
        private static final String REQUEST_HASH = "a".repeat(64);
        private static final int TTL_MINUTES = 30;

        @Mock
        private TransactionRepository transactionRepository;

        @Mock
        private IdempotencyKeyRepository idempotencyKeyRepository;

        @InjectMocks
        private TransactionService transactionService;

        private void recordWithIdem(Transaction tx) {
                transactionService.transactionRecordWithIdempotency(
                                tx, USER_ID, IDEM_KEY, REQUEST_HASH, TTL_MINUTES);
        }

        private static WalletLockSnapshot activeWallet(String id, String balance) {
                return new WalletLockSnapshot(id, "ACTIVE", new BigDecimal(balance));
        }

        private static WalletLockSnapshot lockedWallet(String id, String balance) {
                return new WalletLockSnapshot(id, "LOCKED", new BigDecimal(balance));
        }

        private static Transaction.TransactionBuilder baseTx() {
                return Transaction.builder()
                                .referenceId(REF_ID)
                                .status(TransactionStatus.PENDING)
                                .amount(new BigDecimal("100000"))
                                .description("test");
        }

        private static Transaction topUp() {
                return baseTx().type(TransactionType.TOP_UP)
                                .sourceWalletId(SOURCE).destinationWalletId(SOURCE).build();
        }

        private static Transaction withdraw() {
                return baseTx().type(TransactionType.WITHDRAW)
                                .sourceWalletId(SOURCE).destinationWalletId(SOURCE).build();
        }

        private static Transaction transfer() {
                return baseTx().type(TransactionType.TRANSFER)
                                .sourceWalletId(SOURCE).destinationWalletId(DEST).build();
        }

        private void stubTopUpSuccess(Transaction tx) {
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx)).thenReturn(true);
                when(idempotencyKeyRepository.insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES))
                                .thenReturn(true);
        }

        @Test
        void transactionRecordWithIdempotency_whenValidTopUp_shouldLockCheckAndRecord() {
                Transaction tx = topUp();
                stubTopUpSuccess(tx);

                assertThatCode(() -> recordWithIdem(tx)).doesNotThrowAnyException();

                verify(idempotencyKeyRepository).findByUserIdAndKey(USER_ID, IDEM_KEY);
                verify(transactionRepository).lockWalletForUpdate(SOURCE);
                verify(transactionRepository).increasePending(SOURCE);
                verify(transactionRepository).transactionRecord(tx);
                verify(idempotencyKeyRepository).insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES);
                verifyNoMoreInteractions(transactionRepository, idempotencyKeyRepository);
        }

        @Test
        void transactionRecordWithIdempotency_whenValidWithdraw_shouldLockCheckAndRecord() {
                Transaction tx = withdraw();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "100000")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx)).thenReturn(true);
                when(idempotencyKeyRepository.insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES))
                                .thenReturn(true);

                assertThatCode(() -> recordWithIdem(tx)).doesNotThrowAnyException();

                verify(idempotencyKeyRepository).findByUserIdAndKey(USER_ID, IDEM_KEY);
                verify(transactionRepository).lockWalletForUpdate(SOURCE);
                verify(transactionRepository).increasePending(SOURCE);
                verify(transactionRepository).transactionRecord(tx);
                verify(idempotencyKeyRepository).insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES);
                verifyNoMoreInteractions(transactionRepository, idempotencyKeyRepository);
        }

        @Test
        void transactionRecordWithIdempotency_whenValidTransfer_shouldLockBothWalletsAndRecord() {
                Transaction tx = transfer();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletsForTransfer(SOURCE, DEST))
                                .thenReturn(new LockedTransferWallets(
                                                activeWallet(SOURCE, "500000.0000"),
                                                activeWallet(DEST, "0.0000")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx)).thenReturn(true);
                when(idempotencyKeyRepository.insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES))
                                .thenReturn(true);

                assertThatCode(() -> recordWithIdem(tx)).doesNotThrowAnyException();

                verify(idempotencyKeyRepository).findByUserIdAndKey(USER_ID, IDEM_KEY);
                verify(transactionRepository).lockWalletsForTransfer(SOURCE, DEST);
                verify(transactionRepository).increasePending(SOURCE);
                verify(transactionRepository).transactionRecord(tx);
                verify(idempotencyKeyRepository).insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES);
                verifyNoMoreInteractions(transactionRepository, idempotencyKeyRepository);
        }

        @Test
        void transactionRecordWithIdempotency_whenAmountEqualsMaxAmount_shouldNotThrow() {
                Transaction tx = topUp();
                tx.setAmount(new BigDecimal("10000000000"));
                stubTopUpSuccess(tx);

                assertThatCode(() -> recordWithIdem(tx)).doesNotThrowAnyException();
        }

        @Test
        void transactionRecordWithIdempotency_whenAmountHasOnlyTrailingZeros_shouldNotThrow() {
                Transaction tx = topUp();
                tx.setAmount(new BigDecimal("100.00"));
                stubTopUpSuccess(tx);

                assertThatCode(() -> recordWithIdem(tx)).doesNotThrowAnyException();
        }

        @Test
        void transactionRecordWithIdempotency_whenAmountIsOne_shouldNotThrow() {
                Transaction tx = topUp();
                tx.setAmount(BigDecimal.ONE);
                stubTopUpSuccess(tx);

                assertThatCode(() -> recordWithIdem(tx)).doesNotThrowAnyException();
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("invalidTransactions")
        void transactionRecordWithIdempotency_whenParamsInvalid_shouldThrowAndNotTouchRepositories(
                        String caseName, Transaction tx, String expectedMessage) {

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(InvalidTransactionException.class)
                                .hasMessage(expectedMessage);

                verifyNoInteractions(transactionRepository, idempotencyKeyRepository);
        }

        static Stream<Arguments> invalidTransactions() {
                return Stream.of(
                                Arguments.of("amount = null",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(SOURCE).amount(null).build(),
                                                "Số tiền phải lớn hơn 0"),
                                Arguments.of("amount = 0",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(SOURCE).amount(BigDecimal.ZERO)
                                                                .build(),
                                                "Số tiền phải lớn hơn 0"),
                                Arguments.of("amount âm",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(SOURCE)
                                                                .amount(new BigDecimal("-1")).build(),
                                                "Số tiền phải lớn hơn 0"),
                                Arguments.of("amount có phần thập phân (10.5)",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(SOURCE)
                                                                .amount(new BigDecimal("10.5")).build(),
                                                "Số tiền không được chứa số thập phân"),
                                Arguments.of("amount vượt MAX_AMOUNT 1 đơn vị",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(SOURCE)
                                                                .amount(new BigDecimal("10000000001")).build(),
                                                "Số tiền vượt quá mức cho phép"),

                                Arguments.of("type = null",
                                                baseTx().type(null).sourceWalletId(SOURCE).destinationWalletId(SOURCE)
                                                                .build(),
                                                "Giao dịch phải phân biệt loại giao dịch"),
                                Arguments.of("sourceWalletId = null",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(null)
                                                                .destinationWalletId(null).build(),
                                                "Giao dịch phải có ví nguồn để xác định người thực hiện"),

                                Arguments.of("TOP_UP có ví nhận khác ví nguồn",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(DEST).build(),
                                                "Nạp/rút tiền phải có ví nguồn và ví nhận là cùng một ví"),
                                Arguments.of("TOP_UP không có ví nhận (null)",
                                                baseTx().type(TransactionType.TOP_UP).sourceWalletId(SOURCE)
                                                                .destinationWalletId(null).build(),
                                                "Nạp/rút tiền phải có ví nguồn và ví nhận là cùng một ví"),
                                Arguments.of("WITHDRAW có ví nhận khác ví nguồn",
                                                baseTx().type(TransactionType.WITHDRAW).sourceWalletId(SOURCE)
                                                                .destinationWalletId(DEST).build(),
                                                "Nạp/rút tiền phải có ví nguồn và ví nhận là cùng một ví"),

                                Arguments.of("TRANSFER không có ví nhận (null)",
                                                baseTx().type(TransactionType.TRANSFER).sourceWalletId(SOURCE)
                                                                .destinationWalletId(null).build(),
                                                "Chuyển tiền cần cả hai ví"),
                                Arguments.of("TRANSFER cho chính mình",
                                                baseTx().type(TransactionType.TRANSFER).sourceWalletId(SOURCE)
                                                                .destinationWalletId(SOURCE).build(),
                                                "Không thể chuyển cho chính mình"));
        }

        @Test
        void transactionRecordWithIdempotency_whenKeyAlreadyExists_shouldThrowDuplicateAndNotLockWallets() {
                Transaction tx = transfer();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY))
                                .thenReturn(Optional.of(IdempotencyKey.builder()
                                                .userId(USER_ID)
                                                .idempotencyKey(IDEM_KEY)
                                                .requestHash(REQUEST_HASH)
                                                .transactionReferenceId("old-ref")
                                                .build()));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(IdempotencyKeyDuplicateException.class)
                                .hasMessage("Trùng Idempotency-Key");

                verifyNoInteractions(transactionRepository);
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenTopUpWalletMissingOrLocked_shouldThrowInvalidTransaction() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE)).thenReturn(Optional.empty());

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(InvalidTransactionException.class)
                                .hasMessage("Ví không tồn tại hoặc không hoạt động");

                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(lockedWallet(SOURCE, "100000")));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(InvalidTransactionException.class)
                                .hasMessage("Ví không tồn tại hoặc không hoạt động");

                verify(transactionRepository, never()).increasePending(anyString());
                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenWithdrawInsufficientOrLocked_shouldThrowNotEnoughAmount() {
                Transaction tx = withdraw();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "99999")));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(NotEnoughAmountException.class)
                                .hasMessage("Số dư không đủ hoặc ví không hoạt động");

                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(lockedWallet(SOURCE, "500000")));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(NotEnoughAmountException.class)
                                .hasMessage("Số dư không đủ hoặc ví không hoạt động");

                verify(transactionRepository, never()).increasePending(anyString());
                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenTransferSourceInsufficientOrLocked_shouldThrowNotEnoughAmount() {
                Transaction tx = transfer();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletsForTransfer(SOURCE, DEST))
                                .thenReturn(new LockedTransferWallets(
                                                activeWallet(SOURCE, "50000"),
                                                activeWallet(DEST, "0")));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(NotEnoughAmountException.class)
                                .hasMessage("Số dư không đủ hoặc ví không hoạt động");

                when(transactionRepository.lockWalletsForTransfer(SOURCE, DEST))
                                .thenReturn(new LockedTransferWallets(
                                                lockedWallet(SOURCE, "500000"),
                                                activeWallet(DEST, "0")));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(NotEnoughAmountException.class);

                verify(transactionRepository, never()).increasePending(anyString());
                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenTransferDestinationMissingOrLocked_shouldThrowInvalidTransaction() {
                Transaction tx = transfer();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletsForTransfer(SOURCE, DEST))
                                .thenReturn(new LockedTransferWallets(activeWallet(SOURCE, "500000"), null));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(InvalidTransactionException.class)
                                .hasMessage("Ví nhận không tồn tại hoặc không hoạt động");

                when(transactionRepository.lockWalletsForTransfer(SOURCE, DEST))
                                .thenReturn(new LockedTransferWallets(
                                                activeWallet(SOURCE, "500000"),
                                                lockedWallet(DEST, "0")));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(InvalidTransactionException.class)
                                .hasMessage("Ví nhận không tồn tại hoặc không hoạt động");

                verify(transactionRepository, never()).increasePending(anyString());
                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenLockWalletThrowsDataAccessException_shouldWrapInTransactionRecordError() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenThrow(new CannotAcquireLockException("lock wait timeout"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(TransactionRecordError.class)
                                .hasMessage("Không thể ghi giao dịch, vui lòng thử lại sau");

                verify(transactionRepository, never()).increasePending(anyString());
                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenLockTransferThrowsDataAccessException_shouldWrapInTransactionRecordError() {
                Transaction tx = transfer();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletsForTransfer(SOURCE, DEST))
                                .thenThrow(new CannotAcquireLockException("deadlock on FOR UPDATE"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(TransactionRecordError.class)
                                .hasMessage("Không thể ghi giao dịch, vui lòng thử lại sau");

                verify(transactionRepository, never()).increasePending(anyString());
                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenIncreasePendingReturnsFalse_shouldThrowExceedPending() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(false);

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(ExceedPendingException.class)
                                .hasMessage("Vượt ngưỡng giao dịch được phép treo cho phép");

                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenInsertReturnsFalse_shouldThrowTransactionRecordError() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx)).thenReturn(false);

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(TransactionRecordError.class)
                                .hasMessage("Không thể ghi giao dịch, vui lòng thử lại sau");

                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenTransactionInsertDuplicateKey_shouldThrowDuplicateTransaction() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx))
                                .thenThrow(new DuplicateKeyException("duplicate reference_id"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(DuplicateTransactionException.class)
                                .hasMessageContaining(REF_ID);

                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenTransactionInsertDataIntegrityViolation_shouldThrowInvalidTransaction() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx))
                                .thenThrow(new DataIntegrityViolationException("FK violation"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(InvalidTransactionException.class)
                                .hasMessage("Dữ liệu giao dịch không hợp lệ hoặc ví không tồn tại");
        }

        @Test
        void transactionRecordWithIdempotency_whenTransactionInsertThrowsGenericDataAccessException_shouldThrowTransactionRecordError() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx))
                                .thenThrow(new DataAccessResourceFailureException("connection lost"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(TransactionRecordError.class)
                                .hasMessage("Không thể ghi giao dịch, vui lòng thử lại sau");
        }

        @Test
        void transactionRecordWithIdempotency_whenIncreasePendingThrowsDataAccessException_shouldThrowTransactionRecordError() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE))
                                .thenThrow(new DataAccessResourceFailureException("connection lost"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(TransactionRecordError.class);

                verify(transactionRepository, never()).transactionRecord(any());
                verify(idempotencyKeyRepository, never()).insert(anyString(), anyString(), anyString(), anyString(),
                                anyInt());
        }

        @Test
        void transactionRecordWithIdempotency_whenIdemInsertDuplicateKey_shouldThrowIdempotencyKeyDuplicate() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx)).thenReturn(true);
                when(idempotencyKeyRepository.insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES))
                                .thenThrow(new DuplicateKeyException("duplicate PK"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(IdempotencyKeyDuplicateException.class)
                                .hasMessage("Trùng Idempotency-Key");
        }

        @Test
        void transactionRecordWithIdempotency_whenIdemInsertThrowsGenericDataAccessException_shouldThrowTransactionRecordError() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx)).thenReturn(true);
                when(idempotencyKeyRepository.insert(USER_ID, IDEM_KEY, REQUEST_HASH, REF_ID, TTL_MINUTES))
                                .thenThrow(new DataAccessResourceFailureException("db drop"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(TransactionRecordError.class)
                                .hasMessage("Không thể ghi giao dịch, vui lòng thử lại sau");
        }

        @Test
        void transactionRecordWithIdempotency_whenUnexpectedRuntimeException_shouldPropagateUnchanged() {
                Transaction tx = topUp();
                when(idempotencyKeyRepository.findByUserIdAndKey(USER_ID, IDEM_KEY)).thenReturn(Optional.empty());
                when(transactionRepository.lockWalletForUpdate(SOURCE))
                                .thenReturn(Optional.of(activeWallet(SOURCE, "0")));
                when(transactionRepository.increasePending(SOURCE)).thenReturn(true);
                when(transactionRepository.transactionRecord(tx))
                                .thenThrow(new IllegalStateException("boom"));

                assertThatThrownBy(() -> recordWithIdem(tx))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessage("boom");
        }
}

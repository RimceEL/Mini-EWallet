package com.backend.backend.transaction.idempotency;

import java.math.BigDecimal;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.backend.backend.auth.model.User;
import com.backend.backend.transaction.Transaction;
import com.backend.backend.transaction.TransactionService;
import com.backend.backend.transaction.TransactionType;
import com.backend.backend.transaction.dto.TransactionRequest;
import com.backend.backend.transaction.idempotency.IdempotencyRedisStore.AcquireResult;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyConflictException;
import com.backend.backend.transaction.idempotency.customexception.IdempotencyKeyDuplicateException;
import com.backend.backend.transaction.idempotency.customexception.InvalidIdempotencyKeyException;
import com.backend.backend.wallet.WalletService;

import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class TransactionIdempotencyService {

    private static final int MAX_KEY_LENGTH = 100;

    private final IdempotencyRedisStore redisStore;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final TransactionService transactionService;
    private final WalletService walletService;

    @Value("${app.transaction.idempotency.db-ttl-minutes:30}")
    private int dbTtlMinutes;

    public Transaction createPendingWithIdempotency(
            User user,
            String rawIdempotencyKey,
            TransactionType type,
            String destinationWalletId,
            BigDecimal amount,
            String description) {

        String idempotencyKey = validateAndNormalizeKey(rawIdempotencyKey);
        String sourceWalletId = walletService.getWalletDetails(user.getEmail()).getId();
        String destWalletId = type == TransactionType.TRANSFER ? destinationWalletId : sourceWalletId;

        String requestHash = IdempotencyHashUtil.computeRequestHash(
                type, sourceWalletId, destWalletId, amount, description);

        // Bước 1: Lọc nhanh trên Redis L1 (30s IN_PROGRESS hoặc 30m DONE)
        AcquireResult acquire = redisStore.tryAcquire(user.getId(), idempotencyKey, requestHash);
        switch (acquire.status()) {
            case HIT_DONE -> {
                return transactionService.findTransactionByRefId(acquire.referenceId());
            }
            case CONFLICT_IN_PROGRESS -> throw new IdempotencyConflictException(
                    "Giao dịch với Idempotency-Key này đang được xử lý, vui lòng thử lại sau");
            case CONFLICT_PAYLOAD_MISMATCH -> throw new IdempotencyConflictException(
                    "Idempotency-Key đã được sử dụng cho một yêu cầu giao dịch khác");
            case ACQUIRED, REDIS_UNAVAILABLE -> {
                // Đi tiếp xuống MySQL L2
            }
        }

        // Bước 2: Ghi Transaction + IdempotencyKey nguyên tử trong MySQL
        String referenceId = UUID.randomUUID().toString();
        Transaction transaction = transactionService.toTransaction(
                new TransactionRequest(referenceId, type, sourceWalletId, destWalletId, amount, description));

        try {
            transactionService.transactionRecordWithIdempotency(
                    transaction, user.getId(), idempotencyKey, requestHash, dbTtlMinutes);

            // Bước 3a: DB đã commit -> cập nhật Redis sang DONE (best-effort)
            redisStore.markDone(user.getId(), idempotencyKey, requestHash, referenceId);
            return transactionService.findTransactionByRefId(referenceId);

        } catch (IdempotencyKeyDuplicateException dupEx) {
            // Bước 3b: MySQL L2 bắt trùng (khi Redis lỗi ghi / cache miss / race)
            return handleMySqlDuplicate(user.getId(), idempotencyKey, requestHash, acquire.isAcquired());

        } catch (RuntimeException ex) {
            // Bước 3c: Lỗi validate / không đủ tiền / vượt pending / lỗi DB -> nhả lock 30s
            // ngay
            if (acquire.isAcquired()) {
                redisStore.releaseInProgress(user.getId(), idempotencyKey, requestHash);
            }
            throw ex;
        }
    }

    private Transaction handleMySqlDuplicate(
            String userId, String idempotencyKey, String requestHash, boolean acquiredRedisLock) {

        IdempotencyKey existing = idempotencyKeyRepository.findByUserIdAndKey(userId, idempotencyKey)
                .orElseThrow(() -> {
                    if (acquiredRedisLock) {
                        redisStore.releaseInProgress(userId, idempotencyKey, requestHash);
                    }
                    return new IdempotencyConflictException(
                            "Không thể xác minh trạng thái Idempotency-Key, vui lòng thử lại");
                });

        if (!existing.getRequestHash().equals(requestHash)) {
            redisStore.markDone(
                    userId, idempotencyKey, existing.getRequestHash(), existing.getTransactionReferenceId());
            throw new IdempotencyConflictException(
                    "Idempotency-Key đã được sử dụng cho một yêu cầu giao dịch khác");
        }

        // Trùng payload -> ghi bù DONE lên Redis (best-effort) và trả lại giao dịch cũ
        redisStore.markDone(userId, idempotencyKey, requestHash, existing.getTransactionReferenceId());
        return transactionService.findTransactionByRefId(existing.getTransactionReferenceId());
    }

    private String validateAndNormalizeKey(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            throw new InvalidIdempotencyKeyException("Header Idempotency-Key không được để trống");
        }
        String trimmed = rawKey.trim();
        if (trimmed.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException(
                    "Header Idempotency-Key không được vượt quá " + MAX_KEY_LENGTH + " ký tự");
        }
        return trimmed;
    }

    @Scheduled(fixedDelay = 300_000) // dọn key hết hạn mỗi 5 phút
    public void cleanupExpiredIdempotencyKeys() {
        idempotencyKeyRepository.deleteExpiredBatch(500);
    }
}

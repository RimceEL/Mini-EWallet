package com.backend.backend.transaction.idempotency;

import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Component
@RequiredArgsConstructor
@Slf4j
public class IdempotencyRedisStore {

    private static final String KEY_PREFIX = "transaction:idem:";
    private static final String STATE_IN_PROGRESS = "IN_PROGRESS";
    private static final String STATE_DONE = "DONE";
    private static final String ACQUIRED_RESULT = "ACQUIRED";

    private static final DefaultRedisScript<String> ACQUIRE_SCRIPT = new DefaultRedisScript<>("""
            local existing = redis.call('GET', KEYS[1])
            if not existing then
                redis.call('SET', KEYS[1], ARGV[1], 'EX', ARGV[2])
                return 'ACQUIRED'
            end
            return existing
            """, String.class);

    private static final DefaultRedisScript<Long> COMPARE_AND_DELETE_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    @Value("${app.transaction.idempotency.in-progress-ttl-seconds:30}")
    private long inProgressTtlSeconds;

    @Value("${app.transaction.idempotency.done-ttl-minutes:30}")
    private long doneTtlMinutes;

    public enum AcquireStatus {
        /**
         * Key chưa tồn tại trong Redis, request này đã giữ khóa IN_PROGRESS và được đi
         * tiếp xuống DB để tạo giao dịch.
         */
        ACQUIRED,

        /**
         * Key đã xong với cùng payload: không tạo giao dịch mới, dùng referenceId để
         * trả lại giao dịch cũ.
         */
        HIT_DONE,

        /**
         * Cùng key, cùng payload nhưng request trước vẫn đang xử lý: trả 409 để client
         * chờ rồi retry.
         */
        CONFLICT_IN_PROGRESS,

        /** Cùng key nhưng payload khác request trước (client dùng sai key): trả 422. */
        CONFLICT_PAYLOAD_MISMATCH,

        /**
         * Redis lỗi hoặc không trả kết quả hợp lệ: bỏ qua Redis (fail-open), để MySQL
         * xử lý idempotency.
         */
        REDIS_UNAVAILABLE
    }

    public record AcquireResult(AcquireStatus status, String referenceId) {
        public boolean isAcquired() {
            return status == AcquireStatus.ACQUIRED;
        }
    }

    public AcquireResult tryAcquire(String userId, String idempotencyKey, String requestHash) {
        String redisKey = buildKey(userId, idempotencyKey);
        String inProgressValue = STATE_IN_PROGRESS + "|" + requestHash;

        try {
            String raw = redis.execute(
                    ACQUIRE_SCRIPT,
                    List.of(redisKey),
                    inProgressValue,
                    String.valueOf(inProgressTtlSeconds));

            if (raw == null) {
                return new AcquireResult(AcquireStatus.REDIS_UNAVAILABLE, null);
            }

            if (ACQUIRED_RESULT.equals(raw)) {
                return new AcquireResult(AcquireStatus.ACQUIRED, null);
            }

            String[] parts = raw.split("\\|", 3);
            String state = parts[0];
            String storedHash = parts.length > 1 ? parts[1] : "";

            if (!storedHash.equals(requestHash)) {
                return new AcquireResult(AcquireStatus.CONFLICT_PAYLOAD_MISMATCH, null);
            }

            if (STATE_DONE.equals(state) && parts.length == 3 && !parts[2].isBlank()) {
                return new AcquireResult(AcquireStatus.HIT_DONE, parts[2]);
            }

            return new AcquireResult(AcquireStatus.CONFLICT_IN_PROGRESS, null);
        } catch (RuntimeException e) {
            log.warn("Redis L1 idempotency error on tryAcquire (fail-open to MySQL), userId={}: {}",
                    userId, e.getMessage());
            return new AcquireResult(AcquireStatus.REDIS_UNAVAILABLE, null);
        }
    }

    public void markDone(String userId, String idempotencyKey, String requestHash, String referenceId) {
        String redisKey = buildKey(userId, idempotencyKey);
        String doneValue = STATE_DONE + "|" + requestHash + "|" + referenceId;
        try {
            redis.opsForValue().set(redisKey, doneValue, java.time.Duration.ofMinutes(doneTtlMinutes));
        } catch (RuntimeException e) {
            // Không rollback DB, không báo lỗi client: MySQL idempotency_keys đã giữ bản
            // ghi chốt cuối
            log.warn("Redis L1 idempotency error on markDone, userId={}, refId={}: {}",
                    userId, referenceId, e.getMessage());
        }
    }

    public void releaseInProgress(String userId, String idempotencyKey, String requestHash) {
        String redisKey = buildKey(userId, idempotencyKey);
        String expected = STATE_IN_PROGRESS + "|" + requestHash;
        try {
            redis.execute(COMPARE_AND_DELETE_SCRIPT, List.of(redisKey), expected);
        } catch (RuntimeException e) {
            log.warn("Redis L1 idempotency error on releaseInProgress, userId={}: {}",
                    userId, e.getMessage());
        }
    }

    private String buildKey(String userId, String idempotencyKey) {
        return KEY_PREFIX + userId + ":" + idempotencyKey;
    }
}

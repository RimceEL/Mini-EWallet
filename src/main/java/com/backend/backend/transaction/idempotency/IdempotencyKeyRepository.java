package com.backend.backend.transaction.idempotency;

import java.util.Optional;

import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

@Repository
@RequiredArgsConstructor
public class IdempotencyKeyRepository {

    private final JdbcTemplate jdbcTemplate;
    private static final RowMapper<IdempotencyKey> ROW_MAPPER = new BeanPropertyRowMapper<>(IdempotencyKey.class);

    public boolean insert(
            String userId,
            String idempotencyKey,
            String requestHash,
            String transactionReferenceId,
            int ttlMinutes) {
        String sql = """
                INSERT INTO idempotency_keys
                    (user_id, idempotency_key, request_hash, transaction_reference_id, expires_at)
                VALUES (?, ?, ?, ?, TIMESTAMPADD(MINUTE, ?, CURRENT_TIMESTAMP))
                """;
        return jdbcTemplate.update(sql,
                userId, idempotencyKey, requestHash, transactionReferenceId, ttlMinutes) > 0;
    }

    public Optional<IdempotencyKey> findByUserIdAndKey(String userId, String idempotencyKey) {
        String sql = """
                SELECT * FROM idempotency_keys
                WHERE user_id = ? AND idempotency_key = ?
                """;
        return jdbcTemplate.query(sql, ROW_MAPPER, userId, idempotencyKey).stream().findFirst();
    }

    public int deleteExpiredBatch(int limit) {
        String sql = """
                DELETE FROM idempotency_keys
                WHERE expires_at < CURRENT_TIMESTAMP
                LIMIT ?
                """;
        return jdbcTemplate.update(sql, limit);
    }
}

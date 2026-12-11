package com.backend.backend.transaction.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import com.backend.backend.transaction.MySqlIntegrationTestBase;
import com.backend.backend.transaction.idempotency.IdempotencyKey;
import com.backend.backend.transaction.idempotency.IdempotencyKeyRepository;
import com.zaxxer.hikari.HikariDataSource;

@SpringJUnitConfig(IdempotencyKeyRepositoryTest.Config.class)
public class IdempotencyKeyRepositoryTest extends MySqlIntegrationTestBase {

    @TestConfiguration(proxyBeanMethods = false)
    @Import(IdempotencyKeyRepository.class)
    static class Config {

        @Bean(destroyMethod = "close")
        HikariDataSource dataSource() {
            return newDataSource(5, 2, 15000);
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource dataSource) {
            return new JdbcTemplate(dataSource);
        }
    }

    @Autowired
    private IdempotencyKeyRepository repository;

    private record SeededUserAndTx(String userId, String walletId, String refId) {
    }

    private SeededUserAndTx seedUserWalletAndTx() {
        String email = "idem-" + UUID.randomUUID() + "@test.com";
        jdbc.update("INSERT INTO users (email, password) VALUES (?, ?)", email, "hash");
        String userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", String.class, email);
        String walletId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO wallets (id, user_id, balance, status, pending) VALUES (?, ?, 100000, 'ACTIVE', 1)",
                walletId, userId);
        String refId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO transactions (reference_id, type, status, source_wallet_id, destination_wallet_id, amount, description) "
                + "VALUES (?, 'TOP_UP', 'PENDING', ?, ?, ?, 'seed')",
                refId, walletId, walletId, new BigDecimal("50000"));
        return new SeededUserAndTx(userId, walletId, refId);
    }

    private String seedExtraTx(String walletId) {
        String refId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO transactions (reference_id, type, status, source_wallet_id, destination_wallet_id, amount, description) "
                + "VALUES (?, 'TOP_UP', 'PENDING', ?, ?, ?, 'seed-extra')",
                refId, walletId, walletId, new BigDecimal("50000"));
        return refId;
    }

    @Test
    @DisplayName("insert & findByUserIdAndKey: lưu đầy đủ các cột và expires_at lớn hơn created_at")
    void insertAndFind_persistsAllFieldsCorrectly() {
        SeededUserAndTx seeded = seedUserWalletAndTx();
        String hash = "a".repeat(64);

        boolean inserted = repository.insert(seeded.userId(), "key-001", hash, seeded.refId(), 30);

        assertThat(inserted).isTrue();
        Optional<IdempotencyKey> found = repository.findByUserIdAndKey(seeded.userId(), "key-001");
        assertThat(found).isPresent();
        assertThat(found.get().getUserId()).isEqualTo(seeded.userId());
        assertThat(found.get().getIdempotencyKey()).isEqualTo("key-001");
        assertThat(found.get().getRequestHash()).isEqualTo(hash);
        assertThat(found.get().getTransactionReferenceId()).isEqualTo(seeded.refId());
        assertThat(found.get().getCreatedAt()).isNotNull();
        assertThat(found.get().getExpiresAt()).isAfter(found.get().getCreatedAt());
    }

    @Test
    @DisplayName("Composite PK (user_id, idempotency_key): cùng user trùng key ném DuplicateKeyException; khác user dùng cùng key vẫn thành công")
    void compositePrimaryKey_scopesKeyPerUser() {
        SeededUserAndTx userA = seedUserWalletAndTx();
        SeededUserAndTx userB = seedUserWalletAndTx();
        String hash = "b".repeat(64);
        String sharedKey = "same-client-key";

        assertThat(repository.insert(userA.userId(), sharedKey, hash, userA.refId(), 30)).isTrue();

        String secondTxA = seedExtraTx(userA.walletId());
        assertThatThrownBy(() -> repository.insert(userA.userId(), sharedKey, hash, secondTxA, 30))
                .isInstanceOf(DuplicateKeyException.class);

        assertThat(repository.insert(userB.userId(), sharedKey, hash, userB.refId(), 30)).isTrue();
        assertThat(repository.findByUserIdAndKey(userA.userId(), sharedKey))
                .get().extracting(IdempotencyKey::getTransactionReferenceId).isEqualTo(userA.refId());
        assertThat(repository.findByUserIdAndKey(userB.userId(), sharedKey))
                .get().extracting(IdempotencyKey::getTransactionReferenceId).isEqualTo(userB.refId());
    }

    @Test
    @DisplayName("deleteExpiredBatch: chỉ xóa key đã hết hạn, giữ key còn hạn và tôn trọng tham số limit")
    void deleteExpiredBatch_deletesOnlyExpiredAndRespectsLimit() {
        SeededUserAndTx seeded = seedUserWalletAndTx();
        String hash = "c".repeat(64);

        for (int i = 1; i <= 3; i++) {
            String ref = seedExtraTx(seeded.walletId());
            repository.insert(seeded.userId(), "expired-" + i, hash, ref, 30);
            jdbc.update("UPDATE idempotency_keys SET created_at = NOW() - INTERVAL 40 MINUTE, "
                    + "expires_at = NOW() - INTERVAL 10 MINUTE WHERE user_id = ? AND idempotency_key = ?",
                    seeded.userId(), "expired-" + i);
        }
        repository.insert(seeded.userId(), "active-1", hash, seeded.refId(), 30);

        int firstBatch = repository.deleteExpiredBatch(2);
        assertThat(firstBatch).isEqualTo(2);

        int secondBatch = repository.deleteExpiredBatch(2);
        assertThat(secondBatch).isEqualTo(1);

        int thirdBatch = repository.deleteExpiredBatch(2);
        assertThat(thirdBatch).isZero();

        assertThat(repository.findByUserIdAndKey(seeded.userId(), "active-1")).isPresent();
    }

    @Test
    @DisplayName("V5 constraints: key rỗng và hash sai độ dài 64 ký tự bị MySQL CHECK (3819) từ chối; FK sai bị lỗi 1452")
    void schemaConstraints_enforcedByMysql() {
        SeededUserAndTx seeded = seedUserWalletAndTx();
        String validHash = "d".repeat(64);

        assertThatThrownBy(() -> repository.insert(seeded.userId(), "   ", validHash, seeded.refId(), 30))
                .isInstanceOf(UncategorizedSQLException.class)
                .satisfies(ex -> {
                    SQLException sqlEx = ((UncategorizedSQLException) ex).getSQLException();
                    assertThat((Object) sqlEx).isNotNull();
                    assertThat(sqlEx.getErrorCode()).isEqualTo(3819);
                    assertThat(sqlEx.getMessage()).contains("chk_idem_key_not_blank");
                });

        assertThatThrownBy(() -> repository.insert(seeded.userId(), "key-short-hash", "abc", seeded.refId(), 30))
                .isInstanceOf(UncategorizedSQLException.class)
                .satisfies(ex -> {
                    SQLException sqlEx = ((UncategorizedSQLException) ex).getSQLException();
                    assertThat((Object) sqlEx).isNotNull();
                    assertThat(sqlEx.getErrorCode()).isEqualTo(3819);
                    assertThat(sqlEx.getMessage()).contains("chk_idem_request_hash_len");
                });

        assertThatThrownBy(() -> repository.insert(seeded.userId(), "key-bad-ref", validHash, "non-existent-ref", 30))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}

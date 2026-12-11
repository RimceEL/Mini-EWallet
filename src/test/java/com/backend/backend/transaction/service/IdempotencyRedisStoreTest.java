package com.backend.backend.transaction.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import com.backend.backend.transaction.idempotency.IdempotencyRedisStore;
import com.backend.backend.transaction.idempotency.IdempotencyRedisStore.AcquireResult;
import com.backend.backend.transaction.idempotency.IdempotencyRedisStore.AcquireStatus;

@ExtendWith(MockitoExtension.class)
class IdempotencyRedisStoreTest {

    private static final String USER_ID = "user-1";
    private static final String KEY = "idem-key-1";
    private static final String HASH = "a".repeat(64);
    private static final String OTHER_HASH = "b".repeat(64);
    private static final String REF_ID = "ref-123";

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ValueOperations<String, String> valueOps;

    private IdempotencyRedisStore store;

    @BeforeEach
    void setUp() {
        store = new IdempotencyRedisStore(redis);
        ReflectionTestUtils.setField(store, "inProgressTtlSeconds", 30L);
        ReflectionTestUtils.setField(store, "doneTtlMinutes", 30L);
    }

    @Test
    @DisplayName("tryAcquire: key chưa tồn tại => ACQUIRED")
    void tryAcquire_whenAcquired_returnsAcquired() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn("ACQUIRED");

        AcquireResult res = store.tryAcquire(USER_ID, KEY, HASH);

        assertThat(res.status()).isEqualTo(AcquireStatus.ACQUIRED);
        assertThat(res.isAcquired()).isTrue();
        assertThat(res.referenceId()).isNull();
    }

    @Test
    @DisplayName("tryAcquire: key DONE cùng hash => HIT_DONE kèm referenceId cũ")
    void tryAcquire_whenDoneSameHash_returnsHitDone() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn("DONE|" + HASH + "|" + REF_ID);

        AcquireResult res = store.tryAcquire(USER_ID, KEY, HASH);

        assertThat(res.status()).isEqualTo(AcquireStatus.HIT_DONE);
        assertThat(res.referenceId()).isEqualTo(REF_ID);
    }

    @Test
    @DisplayName("tryAcquire: key IN_PROGRESS cùng hash => CONFLICT_IN_PROGRESS")
    void tryAcquire_whenInProgressSameHash_returnsConflictInProgress() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn("IN_PROGRESS|" + HASH);

        AcquireResult res = store.tryAcquire(USER_ID, KEY, HASH);

        assertThat(res.status()).isEqualTo(AcquireStatus.CONFLICT_IN_PROGRESS);
    }

    @Test
    @DisplayName("tryAcquire: key đã tồn tại nhưng khác hash => CONFLICT_PAYLOAD_MISMATCH")
    void tryAcquire_whenDifferentHash_returnsPayloadMismatch() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenReturn("DONE|" + OTHER_HASH + "|" + REF_ID);

        AcquireResult res = store.tryAcquire(USER_ID, KEY, HASH);

        assertThat(res.status()).isEqualTo(AcquireStatus.CONFLICT_PAYLOAD_MISMATCH);
    }

    @Test
    @DisplayName("tryAcquire: Redis lỗi kết nối => fail-open trả REDIS_UNAVAILABLE để đi tiếp xuống MySQL")
    void tryAcquire_whenRedisDown_failsOpenToRedisUnavailable() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Redis connection refused"));

        AcquireResult res = store.tryAcquire(USER_ID, KEY, HASH);

        assertThat(res.status()).isEqualTo(AcquireStatus.REDIS_UNAVAILABLE);
        assertThat(res.isAcquired()).isFalse();
    }

    @Test
    @DisplayName("tryAcquire: Lua script trả null => fail-open trả REDIS_UNAVAILABLE")
    void tryAcquire_whenRedisReturnsNull_failsOpenToRedisUnavailable() {
        when(redis.execute(any(RedisScript.class), anyList(), any(), any())).thenReturn(null);

        AcquireResult res = store.tryAcquire(USER_ID, KEY, HASH);

        assertThat(res.status()).isEqualTo(AcquireStatus.REDIS_UNAVAILABLE);
    }

    @Test
    @DisplayName("markDone: Redis lỗi kết nối => không ném exception ra ngoài (best-effort)")
    void markDone_whenRedisDown_doesNotThrow() {
        when(redis.opsForValue()).thenReturn(valueOps);
        doThrow(new RedisConnectionFailureException("Redis down on markDone"))
                .when(valueOps).set(anyString(), anyString(), any(Duration.class));

        assertThatCode(() -> store.markDone(USER_ID, KEY, HASH, REF_ID)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("releaseInProgress: Redis lỗi kết nối => không ném exception ra ngoài")
    void releaseInProgress_whenRedisDown_doesNotThrow() {
        when(redis.execute(any(RedisScript.class), anyList(), any()))
                .thenThrow(new RedisConnectionFailureException("Redis down on release"));

        assertThatCode(() -> store.releaseInProgress(USER_ID, KEY, HASH)).doesNotThrowAnyException();
    }
}

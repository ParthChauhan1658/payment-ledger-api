package com.paymentledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Runs against real Redis. */
@SpringBootTest
class IdempotencyLockTest {

    @Autowired
    IdempotencyLock lock;

    @Autowired
    StringRedisTemplate redis;

    final String key = UUID.randomUUID().toString();
    final String redisKey = IdempotencyLock.redisKey(key);

    @AfterEach
    void cleanUp() {
        redis.delete(redisKey);
    }

    @Test
    void holdsAnExpiringKeyOnlyWhileTheActionRuns() {
        String result = lock.whileLocked(key, () -> {
            assertThat(redis.getExpire(redisKey, TimeUnit.MILLISECONDS)).isBetween(1L, 10_000L);
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(redis.hasKey(redisKey)).isFalse();
    }

    @Test
    void refusesASecondHolderAndLeavesTheFirstOnesLockAlone() {
        lock.whileLocked(key, () -> {
            assertThatThrownBy(() -> lock.whileLocked(key, () -> "second"))
                    .isInstanceOf(RequestInProgressException.class);
            assertThat(redis.hasKey(redisKey)).isTrue();
            return "first";
        });
    }

    @Test
    void differentKeysDoNotBlockEachOther() {
        assertThat(lock.whileLocked(key,
                () -> lock.whileLocked(UUID.randomUUID().toString(), () -> "both"))).isEqualTo("both");
    }

    @Test
    void releasesWhenTheActionThrows() {
        assertThatThrownBy(() -> lock.whileLocked(key, () -> {
            throw new IllegalStateException("boom");
        })).hasMessage("boom");

        assertThat(redis.hasKey(redisKey)).isFalse();
    }

    @Test
    void doesNotDeleteALockThatSomeoneElseNowOwns() {
        lock.whileLocked(key, () -> {
            // As if ours had expired and another request had taken its place.
            redis.opsForValue().set(redisKey, "someone-else");
            return "late";
        });

        assertThat(redis.opsForValue().get(redisKey)).isEqualTo("someone-else");
    }
}

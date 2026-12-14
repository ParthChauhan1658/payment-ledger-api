package com.paymentledger.idempotency;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Short-lived Redis lock that turns away a duplicate request while the first is still in flight.
 *
 * <p>It only saves wasted work. Correctness rests on the database's unique constraint, so if Redis
 * cannot be reached the request goes ahead without a lock.
 */
@Component
public class IdempotencyLock {

    static final Duration TTL = Duration.ofSeconds(10);

    private static final Logger log = LoggerFactory.getLogger(IdempotencyLock.class);

    // Compare and delete in one step: a holder that outlived its TTL must not delete the next one's lock.
    private static final RedisScript<Long> RELEASE = RedisScript.of("""
            if redis.call('get', KEYS[1]) == ARGV[1] then
                return redis.call('del', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public IdempotencyLock(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static String redisKey(String idempotencyKey) {
        return "idempotency:" + idempotencyKey + ":lock";
    }

    /**
     * Runs {@code action} while holding the lock for {@code idempotencyKey}.
     *
     * @throws RequestInProgressException if someone else holds it
     */
    public <T> T whileLocked(String idempotencyKey, Supplier<T> action) {
        String redisKey = redisKey(idempotencyKey);
        String token = UUID.randomUUID().toString();
        acquire(redisKey, token);
        try {
            return action.get();
        } finally {
            // Attempted even if acquiring failed: the SET may have landed and only its reply been lost.
            release(redisKey, token);
        }
    }

    private void acquire(String redisKey, String token) {
        try {
            if (Boolean.FALSE.equals(redis.opsForValue().setIfAbsent(redisKey, token, TTL))) {
                throw new RequestInProgressException();
            }
        } catch (DataAccessException e) {
            log.warn("Redis unavailable, processing without the idempotency lock: {}", e.getMessage());
        }
    }

    /** Never throws: the action may already have committed, and its result must reach the client. */
    private void release(String redisKey, String token) {
        try {
            redis.execute(RELEASE, List.of(redisKey), token);
        } catch (DataAccessException e) {
            log.warn("Could not release an idempotency lock; it expires after {}: {}", TTL, e.getMessage());
        }
    }
}

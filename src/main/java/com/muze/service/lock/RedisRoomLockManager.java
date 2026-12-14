package com.muze.service.lock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Distributed per-room lock backed by Redis {@code SET NX PX} and an atomic Lua compare-and-delete unlock.
 * Unlock errors are logged and suppressed so a transient release failure never masks a committed mutation.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisRoomLockManager implements RoomLockManager {

    private static final Logger log = LoggerFactory.getLogger(RedisRoomLockManager.class);
    private static final String LOCK_PREFIX = "muze:lock:room:";
    private static final Duration LOCK_LEASE = Duration.ofSeconds(3);
    private static final long ACQUIRE_TIMEOUT_MS = 2000L;

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final StringRedisTemplate redisTemplate;

    public RedisRoomLockManager(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public <T> T withRoomLock(String roomId, Supplier<T> action) {
        String key = LOCK_PREFIX + roomId;
        String token = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + ACQUIRE_TIMEOUT_MS;
        long backoffMs = 5L;
        boolean acquired = false;

        while (System.currentTimeMillis() < deadline) {
            Boolean ok = redisTemplate.opsForValue().setIfAbsent(key, token, LOCK_LEASE);
            if (Boolean.TRUE.equals(ok)) {
                acquired = true;
                break;
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RoomLockTimeoutException("Interrupted while waiting for distributed room lock: " + roomId);
            }
            backoffMs = Math.min(backoffMs * 2, 50L);
        }

        if (!acquired) {
            throw new RoomLockTimeoutException("Room is busy; timed out acquiring lock for room: " + roomId);
        }

        try {
            return action.get();
        } finally {
            try {
                redisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), token);
            } catch (Exception ex) {
                log.warn("Failed to release Redis lock [{}] (will expire via lease TTL): {}", roomId, ex.getMessage());
            }
        }
    }
}

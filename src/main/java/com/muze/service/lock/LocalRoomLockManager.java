package com.muze.service.lock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Single-JVM per-room lock implementation using fair-free {@link ReentrantLock}s.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "false", matchIfMissing = true)
public class LocalRoomLockManager implements RoomLockManager {

    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    @Override
    public <T> T withRoomLock(String roomId, Supplier<T> action) {
        ReentrantLock lock = locks.computeIfAbsent(roomId, k -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}

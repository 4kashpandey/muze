package com.muze.service.lock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Single-JVM per-room lock implementation using bounded lock striping (O(1) memory).
 */
@Component
@Primary
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "false", matchIfMissing = true)
public class LocalRoomLockManager implements RoomLockManager {

    private static final int STRIPE_COUNT = 256;
    private final ReentrantLock[] stripes = new ReentrantLock[STRIPE_COUNT];

    public LocalRoomLockManager() {
        for (int i = 0; i < STRIPE_COUNT; i++) {
            stripes[i] = new ReentrantLock();
        }
    }

    @Override
    public <T> T withRoomLock(String roomId, Supplier<T> action) {
        int index = (roomId != null) ? Math.floorMod(roomId.hashCode(), STRIPE_COUNT) : 0;
        ReentrantLock lock = stripes[index];
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }
}

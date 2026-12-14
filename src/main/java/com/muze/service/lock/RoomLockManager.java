package com.muze.service.lock;

import java.util.function.Supplier;

/**
 * Per-room mutual exclusion abstraction for read-modify-write state transitions.
 * Backed by bounded local lock stripes in standalone mode and Redis NX locks in distributed mode.
 */
public interface RoomLockManager {

    <T> T withRoomLock(String roomId, Supplier<T> action);

    default void withRoomLock(String roomId, Runnable action) {
        withRoomLock(roomId, () -> {
            action.run();
            return null;
        });
    }
}

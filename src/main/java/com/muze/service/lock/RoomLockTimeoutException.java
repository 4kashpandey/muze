package com.muze.service.lock;

/**
 * Thrown when a distributed room lock cannot be acquired within the wait window.
 * Mapped to HTTP 503 Service Unavailable rather than a client 400 error.
 */
public class RoomLockTimeoutException extends RuntimeException {
    public RoomLockTimeoutException(String message) {
        super(message);
    }
}

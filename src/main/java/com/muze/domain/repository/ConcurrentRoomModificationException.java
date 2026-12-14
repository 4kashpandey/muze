package com.muze.domain.repository;

/**
 * Thrown when an optimistic CAS save in Redis detects that another node updated
 * the room snapshot concurrently after this caller read it (e.g., lock lease expiry).
 */
public class ConcurrentRoomModificationException extends RuntimeException {
    public ConcurrentRoomModificationException(String message) {
        super(message);
    }
}

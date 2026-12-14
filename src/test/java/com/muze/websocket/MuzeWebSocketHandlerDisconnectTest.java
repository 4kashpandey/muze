package com.muze.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.domain.model.Participant;
import com.muze.domain.model.ParticipantRole;
import com.muze.domain.repository.ConcurrentRoomModificationException;
import com.muze.service.ClockSyncService;
import com.muze.service.RoomService;
import com.muze.service.lock.RoomLockTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MuzeWebSocketHandlerDisconnectTest {

    private MuzeWebSocketHandler handler;

    @AfterEach
    void tearDown() {
        if (handler != null) {
            handler.shutdown();
        }
    }

    @Test
    @DisplayName("Failed disconnect cleanup is retained and reconciled when lock/CAS conflict resolves")
    void testDisconnectCleanupRetainedAndReconciledOnConflict() {
        RoomService roomService = mock(RoomService.class);
        SessionRegistry sessionRegistry = mock(SessionRegistry.class);
        WebSocketSession wsSession = mock(WebSocketSession.class);
        when(wsSession.getId()).thenReturn("sess_1");

        SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo(
                "sess_1", "ROOM1", "host_1", "Akash", wsSession
        );
        when(sessionRegistry.unregister("sess_1")).thenReturn(Optional.of(info));
        when(sessionRegistry.hasLocalUserInRoom("ROOM1", "host_1")).thenReturn(false);

        when(roomService.leaveRoomWithRetry("ROOM1", "host_1"))
                .thenThrow(new RoomLockTimeoutException("Busy lock"))
                .thenThrow(new ConcurrentRoomModificationException("CAS conflict"))
                .thenReturn(Optional.empty());
        when(roomService.getRoom("ROOM1")).thenReturn(Optional.empty());

        handler = new MuzeWebSocketHandler(
                new ObjectMapper(),
                roomService,
                new ClockSyncService(new SimpleMeterRegistry()),
                sessionRegistry
        );

        handler.afterConnectionClosed(wsSession, CloseStatus.NORMAL);
        assertEquals(1, handler.getPendingDisconnectCount(), "Failed cleanup must be retained for retry");

        // Second reconciliation still fails -> retained
        handler.reconcilePendingDisconnects();
        assertEquals(1, handler.getPendingDisconnectCount());

        // Third reconciliation succeeds -> removed and ROOM_CLOSED sent
        handler.reconcilePendingDisconnects();
        assertEquals(0, handler.getPendingDisconnectCount());
        verify(sessionRegistry).closeRoomSessions(eq("ROOM1"), anyString());
    }

    @Test
    @DisplayName("Reconciliation skips deferred disconnect if user already reconnected locally")
    void testReconcileSkipsCleanupIfUserReconnected() {
        RoomService roomService = mock(RoomService.class);
        SessionRegistry sessionRegistry = mock(SessionRegistry.class);
        WebSocketSession wsSession = mock(WebSocketSession.class);
        when(wsSession.getId()).thenReturn("sess_2");

        SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo(
                "sess_2", "ROOM2", "usr_1", "Sam", wsSession
        );
        when(sessionRegistry.unregister("sess_2")).thenReturn(Optional.of(info));
        when(roomService.leaveRoomWithRetry("ROOM2", "usr_1"))
                .thenThrow(new RoomLockTimeoutException("Busy"));

        handler = new MuzeWebSocketHandler(
                new ObjectMapper(),
                roomService,
                new ClockSyncService(new SimpleMeterRegistry()),
                sessionRegistry
        );

        handler.afterConnectionClosed(wsSession, CloseStatus.NORMAL);
        assertEquals(1, handler.getPendingDisconnectCount());

        // Simulate user reconnecting locally before delayed reconciliation executes
        when(sessionRegistry.hasLocalUserInRoom("ROOM2", "usr_1")).thenReturn(true);
        handler.reconcilePendingDisconnects();

        assertEquals(0, handler.getPendingDisconnectCount());
        verify(roomService, times(1)).leaveRoomWithRetry("ROOM2", "usr_1");
    }
}

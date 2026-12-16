package com.muze.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.domain.model.Participant;
import com.muze.domain.model.ParticipantRole;
import com.muze.domain.model.Room;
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
import java.util.*;
import java.util.concurrent.*;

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
                sessionRegistry,
                false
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
                sessionRegistry,
                false
        );

        handler.afterConnectionClosed(wsSession, CloseStatus.NORMAL);
        assertEquals(1, handler.getPendingDisconnectCount());

        // Simulate user reconnecting locally before delayed reconciliation executes
        when(sessionRegistry.hasLocalUserInRoom("ROOM2", "usr_1")).thenReturn(true);
        handler.reconcilePendingDisconnects();

        assertEquals(0, handler.getPendingDisconnectCount());
        verify(roomService, times(1)).leaveRoomWithRetry("ROOM2", "usr_1");
    }

    @Test
    @DisplayName("Pending disconnect cleanup stays queued if reconnect fails during joinRoom")
    void testPendingCleanupRetainedWhenReconnectFails() {
        RoomService roomService = mock(RoomService.class);
        SessionRegistry sessionRegistry = mock(SessionRegistry.class);

        WebSocketSession oldSession = mock(WebSocketSession.class);
        when(oldSession.getId()).thenReturn("sess_old");
        SessionRegistry.SessionInfo oldInfo = new SessionRegistry.SessionInfo(
                "sess_old", "ROOM3", "host_1", "Akash", oldSession
        );
        when(sessionRegistry.unregister("sess_old")).thenReturn(Optional.of(oldInfo));

        when(roomService.leaveRoomWithRetry("ROOM3", "host_1"))
                .thenThrow(new RoomLockTimeoutException("Busy during disconnect"))
                .thenReturn(Optional.empty());
        when(roomService.getRoom("ROOM3")).thenReturn(Optional.empty());
        when(roomService.joinRoom("ROOM3", "host_1", "Akash", false))
                .thenThrow(new RoomLockTimeoutException("Busy during reconnect"));

        WebSocketSession retrySession = mock(WebSocketSession.class);
        when(retrySession.getId()).thenReturn("sess_new");
        Map<String, Object> attrs = new HashMap<>();
        attrs.put(MuzeHandshakeInterceptor.ATTR_ROOM_ID, "ROOM3");
        attrs.put(MuzeHandshakeInterceptor.ATTR_USER_ID, "host_1");
        attrs.put(MuzeHandshakeInterceptor.ATTR_USERNAME, "Akash");
        attrs.put(MuzeHandshakeInterceptor.ATTR_IS_GUEST, false);
        when(retrySession.getAttributes()).thenReturn(attrs);

        handler = new MuzeWebSocketHandler(
                new ObjectMapper(),
                roomService,
                new ClockSyncService(new SimpleMeterRegistry()),
                sessionRegistry,
                false
        );

        handler.afterConnectionClosed(oldSession, CloseStatus.NORMAL);
        assertEquals(1, handler.getPendingDisconnectCount());

        // Reconnect attempt fails in joinRoom -> pending cleanup must NOT be removed
        handler.afterConnectionEstablished(retrySession);
        assertEquals(1, handler.getPendingDisconnectCount());
        verify(sessionRegistry, never()).register(eq(retrySession), anyString(), anyString(), anyString());

        // Reconciliation can now proceed cleanly when lock clears
        handler.reconcilePendingDisconnects();
        assertEquals(0, handler.getPendingDisconnectCount());
        verify(roomService, times(2)).leaveRoomWithRetry("ROOM3", "host_1");
    }

    @Test
    @DisplayName("Concurrent reconnect fences deferred disconnect reconciliation under participant lifecycle lock")
    void testDeferredCleanupFencedAgainstConcurrentReconnect() throws Exception {
        RoomService roomService = mock(RoomService.class);
        SessionRegistry realRegistry = new SessionRegistry(new ObjectMapper());
        List<String> lifecycleEvents = Collections.synchronizedList(new ArrayList<>());

        WebSocketSession oldSession = mock(WebSocketSession.class);
        when(oldSession.getId()).thenReturn("sess_4a");
        when(oldSession.isOpen()).thenReturn(true);

        WebSocketSession newSession = mock(WebSocketSession.class);
        when(newSession.getId()).thenReturn("sess_4b");
        when(newSession.isOpen()).thenReturn(true);
        Map<String, Object> attrs = new HashMap<>();
        attrs.put(MuzeHandshakeInterceptor.ATTR_ROOM_ID, "ROOM4");
        attrs.put(MuzeHandshakeInterceptor.ATTR_USER_ID, "host_1");
        attrs.put(MuzeHandshakeInterceptor.ATTR_USERNAME, "Akash");
        attrs.put(MuzeHandshakeInterceptor.ATTR_IS_GUEST, false);
        when(newSession.getAttributes()).thenReturn(attrs);

        Room room = new Room("ROOM4", "Live", "host_1", "Akash", null);
        when(roomService.getRoomOrThrow("ROOM4")).thenReturn(room);
        when(roomService.getRoom("ROOM4")).thenReturn(Optional.of(room));

        when(roomService.leaveRoomWithRetry("ROOM4", "host_1"))
                .thenThrow(new RoomLockTimeoutException("Busy"))
                .thenAnswer(inv -> {
                    lifecycleEvents.add("LEAVE");
                    return Optional.empty();
                });

        when(roomService.joinRoom("ROOM4", "host_1", "Akash", false))
                .thenAnswer(inv -> {
                    lifecycleEvents.add("JOIN");
                    return new Participant("host_1", "Akash", ParticipantRole.HOST, Instant.now(), System.currentTimeMillis());
                });

        handler = new MuzeWebSocketHandler(
                new ObjectMapper(),
                roomService,
                new ClockSyncService(new SimpleMeterRegistry()),
                realRegistry,
                false
        );

        realRegistry.register(oldSession, "ROOM4", "host_1", "Akash");
        handler.afterConnectionClosed(oldSession, CloseStatus.NORMAL);
        assertEquals(1, handler.getPendingDisconnectCount());

        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> reconnectFuture = pool.submit(() -> {
                startGate.await();
                handler.afterConnectionEstablished(newSession);
                return null;
            });
            Future<?> reconcileFuture = pool.submit(() -> {
                startGate.await();
                handler.reconcilePendingDisconnects();
                return null;
            });

            startGate.countDown();
            reconnectFuture.get(5, TimeUnit.SECONDS);
            reconcileFuture.get(5, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // Valid outcomes: either ["JOIN"] (reconcile fenced/skipped) or ["LEAVE", "JOIN"] (cleanup completed before rejoin).
        // Must NEVER produce ["JOIN", "LEAVE"] where stale cleanup evicts the newly connected session.
        assertNotEquals(List.of("JOIN", "LEAVE"), lifecycleEvents);
        assertTrue(realRegistry.hasLocalUserInRoom("ROOM4", "host_1"));
        assertEquals(0, handler.getPendingDisconnectCount());
    }

    @Test
    @DisplayName("Unexpected WebSocket drop preserves Host membership during grace window and cancels cleanup on reconnect")
    void testUnexpectedDisconnectUsesGracePeriodAndCancelsOnReconnect() {
        RoomService roomService = mock(RoomService.class);
        SessionRegistry sessionRegistry = mock(SessionRegistry.class);
        WebSocketSession oldSession = mock(WebSocketSession.class);
        when(oldSession.getId()).thenReturn("sess_drop");

        SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo(
                "sess_drop", "ROOM5", "host_1", "Akash", oldSession
        );
        when(sessionRegistry.unregister("sess_drop")).thenReturn(Optional.of(info));
        when(sessionRegistry.hasLocalUserInRoom("ROOM5", "host_1")).thenReturn(false);

        handler = new MuzeWebSocketHandler(
                new ObjectMapper(),
                roomService,
                new ClockSyncService(new SimpleMeterRegistry()),
                sessionRegistry,
                false,
                12_000L
        );

        // Non-1000 disconnect (e.g., proxy drop / network blip 1006)
        handler.afterConnectionClosed(oldSession, CloseStatus.NO_CLOSE_FRAME);

        // Must NOT remove host or delete room immediately; must retain pending cleanup inside grace window
        verify(roomService, never()).leaveRoomWithRetry(anyString(), anyString());
        assertEquals(1, handler.getPendingDisconnectCount());

        // Early reconciliation before grace expires must NOT remove host
        handler.reconcilePendingDisconnects();
        verify(roomService, never()).leaveRoomWithRetry(anyString(), anyString());
        assertEquals(1, handler.getPendingDisconnectCount());

        // Host auto-reconnects within grace -> pending cleanup is cancelled cleanly
        WebSocketSession reconnectSession = mock(WebSocketSession.class);
        when(reconnectSession.getId()).thenReturn("sess_reconnect");
        Map<String, Object> attrs = new HashMap<>();
        attrs.put(MuzeHandshakeInterceptor.ATTR_ROOM_ID, "ROOM5");
        attrs.put(MuzeHandshakeInterceptor.ATTR_USER_ID, "host_1");
        attrs.put(MuzeHandshakeInterceptor.ATTR_USERNAME, "Akash");
        attrs.put(MuzeHandshakeInterceptor.ATTR_IS_GUEST, false);
        when(reconnectSession.getAttributes()).thenReturn(attrs);
        when(roomService.getRoomOrThrow("ROOM5")).thenReturn(new Room("ROOM5", "Live", "host_1", "Akash", null));

        handler.afterConnectionEstablished(reconnectSession);
        assertEquals(0, handler.getPendingDisconnectCount());
        verify(roomService, never()).leaveRoomWithRetry(anyString(), anyString());
    }

    @Test
    @DisplayName("Unexpected WebSocket drop prunes host once grace period expires without reconnect")
    void testUnexpectedDisconnectCleansUpAfterGraceExpires() throws Exception {
        RoomService roomService = mock(RoomService.class);
        SessionRegistry sessionRegistry = mock(SessionRegistry.class);
        WebSocketSession wsSession = mock(WebSocketSession.class);
        when(wsSession.getId()).thenReturn("sess_expire");

        SessionRegistry.SessionInfo info = new SessionRegistry.SessionInfo(
                "sess_expire", "ROOM6", "host_1", "Akash", wsSession
        );
        when(sessionRegistry.unregister("sess_expire")).thenReturn(Optional.of(info));
        when(sessionRegistry.hasLocalUserInRoom("ROOM6", "host_1")).thenReturn(false);
        when(roomService.leaveRoomWithRetry("ROOM6", "host_1")).thenReturn(Optional.empty());
        when(roomService.getRoom("ROOM6")).thenReturn(Optional.empty());

        handler = new MuzeWebSocketHandler(
                new ObjectMapper(),
                roomService,
                new ClockSyncService(new SimpleMeterRegistry()),
                sessionRegistry,
                false,
                25L
        );

        handler.afterConnectionClosed(wsSession, CloseStatus.NO_CLOSE_FRAME);
        verify(roomService, never()).leaveRoomWithRetry(anyString(), anyString());
        assertEquals(1, handler.getPendingDisconnectCount());

        Thread.sleep(50L);
        handler.reconcilePendingDisconnects();

        assertEquals(0, handler.getPendingDisconnectCount());
        verify(roomService, times(1)).leaveRoomWithRetry("ROOM6", "host_1");
        verify(sessionRegistry).closeRoomSessions(eq("ROOM6"), anyString());
    }
}

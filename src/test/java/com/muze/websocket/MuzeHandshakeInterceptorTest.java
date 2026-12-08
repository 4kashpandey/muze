package com.muze.websocket;

import com.muze.domain.model.User;
import com.muze.domain.repository.InMemoryRoomRepository;
import com.muze.service.ClockSyncService;
import com.muze.service.RoomService;
import com.muze.service.audius.AudiusService;
import com.muze.service.security.JwtService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class MuzeHandshakeInterceptorTest {

    private RoomService roomService;
    private JwtService jwtService;
    private MuzeHandshakeInterceptor interceptor;
    private WebSocketHandler wsHandler;

    @BeforeEach
    void setUp() {
        InMemoryRoomRepository roomRepo = new InMemoryRoomRepository();
        AudiusService audiusService = mock(AudiusService.class);
        ClockSyncService clockSyncService = new ClockSyncService(new SimpleMeterRegistry());
        roomService = new RoomService(roomRepo, audiusService, clockSyncService, new SimpleMeterRegistry());
        jwtService = new JwtService("test-secret-key-must-be-at-least-32-bytes-long!", 24);
        interceptor = new MuzeHandshakeInterceptor(roomService, jwtService);
        wsHandler = mock(WebSocketHandler.class);
    }

    @Test
    @DisplayName("Private room rejects WebSocket handshake without valid passcode")
    void testPrivateRoomRejectsInvalidPasscode() {
        var room = roomService.createRoom("VIP Lounge", "host_1", "Akash", null, false, "secret99");

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("roomId", room.getRoomId());
        req.setParameter("passcode", "wrongpass");
        MockHttpServletResponse res = new MockHttpServletResponse();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                wsHandler,
                new HashMap<>()
        );

        assertFalse(allowed);
        assertEquals(HttpStatus.FORBIDDEN.value(), res.getStatus());
    }

    @Test
    @DisplayName("Private room allows WebSocket handshake when passcode matches")
    void testPrivateRoomAllowsValidPasscode() {
        var room = roomService.createRoom("VIP Lounge", "host_1", "Akash", null, false, "secret99");

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("roomId", room.getRoomId());
        req.setParameter("passcode", "secret99");
        MockHttpServletResponse res = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                wsHandler,
                attrs
        );

        assertTrue(allowed);
        assertEquals(true, attrs.get(MuzeHandshakeInterceptor.ATTR_IS_GUEST));
    }

    @Test
    @DisplayName("Missing or invalid JWT forces isGuest=true even if client sends isGuest=false")
    void testUnverifiedClientCannotSpoofNonGuest() {
        var room = roomService.createRoom("Public Lounge", "host_1", "Akash", null, true, null);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("roomId", room.getRoomId());
        req.setParameter("username", "Akash");
        req.setParameter("isGuest", "false");
        MockHttpServletResponse res = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                wsHandler,
                attrs
        );

        assertTrue(allowed);
        assertEquals(true, attrs.get(MuzeHandshakeInterceptor.ATTR_IS_GUEST));
    }

    @Test
    @DisplayName("Valid JWT marks user as verified non-guest and uses signed claims")
    void testValidJwtSetsVerifiedIdentity() {
        var room = roomService.createRoom("Public Lounge", "host_1", "Akash", null, true, null);

        User verifiedUser = new User("Sam", "sam@muze.io", "hash");
        UUID verifiedUuid = UUID.randomUUID();
        verifiedUser.setId(verifiedUuid);
        String jwt = jwtService.generateToken(verifiedUser);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("roomId", room.getRoomId());
        req.setParameter("username", "SpoofedName");
        req.setParameter("token", jwt);
        MockHttpServletResponse res = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                wsHandler,
                attrs
        );

        assertTrue(allowed);
        assertEquals(false, attrs.get(MuzeHandshakeInterceptor.ATTR_IS_GUEST));
        assertEquals("Sam", attrs.get(MuzeHandshakeInterceptor.ATTR_USERNAME));
        assertEquals(verifiedUuid.toString(), attrs.get(MuzeHandshakeInterceptor.ATTR_USER_ID));
    }

    @Test
    @DisplayName("Non-existent room returns 404 and rejects handshake")
    void testUnknownRoomRejected() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("roomId", "NOPE99");
        MockHttpServletResponse res = new MockHttpServletResponse();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                wsHandler,
                new HashMap<>()
        );

        assertFalse(allowed);
        assertEquals(HttpStatus.NOT_FOUND.value(), res.getStatus());
    }

    @Test
    @DisplayName("Guest cannot spoof host userId via query string to hijack or evict host")
    void testGuestCannotSpoofHostUserId() {
        var room = roomService.createRoom("Public Lounge", "host_1", "Akash", null, true, null);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setParameter("roomId", room.getRoomId());
        req.setParameter("userId", "host_1");
        req.setParameter("username", "Attacker");
        MockHttpServletResponse res = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean allowed = interceptor.beforeHandshake(
                new ServletServerHttpRequest(req),
                new ServletServerHttpResponse(res),
                wsHandler,
                attrs
        );

        assertTrue(allowed);
        assertEquals(true, attrs.get(MuzeHandshakeInterceptor.ATTR_IS_GUEST));
        String assignedUserId = (String) attrs.get(MuzeHandshakeInterceptor.ATTR_USER_ID);
        assertNotNull(assignedUserId);
        assertTrue(assignedUserId.startsWith("g_"));
        assertNotEquals("host_1", assignedUserId);

        // Joining with assigned guest ID must not displace host_1
        roomService.joinRoom(
                room.getRoomId(),
                assignedUserId,
                (String) attrs.get(MuzeHandshakeInterceptor.ATTR_USERNAME),
                true
        );
        assertEquals("host_1", room.getHostUserId());
        assertTrue(room.hasPlaybackAuthority("host_1"));
    }
}
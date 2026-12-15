package com.muze.web;

import com.muze.domain.repository.InMemoryRoomRepository;
import com.muze.service.ClockSyncService;
import com.muze.service.RoomService;
import com.muze.service.audius.AudiusService;
import com.muze.service.lock.RoomLockTimeoutException;
import com.muze.service.security.JwtAuthenticationFilter;
import com.muze.web.dto.CreateRoomRequest;
import com.muze.web.dto.RoomResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class RoomControllerTest {

    private RoomService roomService;
    private RoomController roomController;

    @BeforeEach
    void setUp() {
        roomService = new RoomService(
                new InMemoryRoomRepository(),
                mock(AudiusService.class),
                new ClockSyncService(new SimpleMeterRegistry()),
                new SimpleMeterRegistry()
        );
        roomController = new RoomController(roomService);
    }

    @Test
    @DisplayName("Authenticated creator uses signed JWT userId instead of client-supplied userId")
    void testAuthenticatedCreatorUsesSignedUserId() {
        var auth = new UsernamePasswordAuthenticationToken(
                "Akash", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.setAttribute(JwtAuthenticationFilter.ATTR_AUTHENTICATED_USER_ID, "jwt-uuid-123");

        CreateRoomRequest request = new CreateRoomRequest(
                "Late Night LoFi", "spoofed-client-id", "IgnoredName", null, true, null
        );

        ResponseEntity<Map<String, Object>> response = roomController.createRoom(request, auth, httpReq);

        assertEquals(HttpStatus.CREATED, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals("jwt-uuid-123", response.getBody().get("userId"));
        assertEquals("Akash", response.getBody().get("username"));

        String roomId = (String) response.getBody().get("roomId");
        var room = roomService.getRoomOrThrow(roomId);
        assertEquals("jwt-uuid-123", room.getHostUserId());
    }

    @Test
    @DisplayName("Private room creation rejects missing or blank passcode with 400 Bad Request")
    void testPrivateRoomRequiresPasscode() {
        var auth = new UsernamePasswordAuthenticationToken(
                "Akash", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );
        CreateRoomRequest blankPasscode = new CreateRoomRequest(
                "VIP", "usr_1", "Akash", null, false, "   "
        );

        ResponseEntity<Map<String, Object>> response = roomController.createRoom(
                blankPasscode, auth, new MockHttpServletRequest()
        );

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(roomService.getActiveRooms().isEmpty());
    }

    @Test
    @DisplayName("Unauthenticated room creation is rejected with 401 Unauthorized")
    void testUnauthenticatedCreateRoomRejected() {
        CreateRoomRequest request = new CreateRoomRequest(
                "Unauth Room", "spoofed_1", "SpoofedUser", null, true, null
        );

        ResponseEntity<Map<String, Object>> response = roomController.createRoom(
                request, null, new MockHttpServletRequest()
        );

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertTrue(roomService.getActiveRooms().isEmpty());
    }

    @Test
    @DisplayName("getRoom returns RoomResponse with accurate isPublic flag")
    void testGetRoomReturnsVisibilityFlag() {
        var privateRoom = roomService.createRoom("Secret Lounge", "usr_1", "Akash", null, false, "pass12");

        ResponseEntity<RoomResponse> response = roomController.getRoom(privateRoom.getRoomId());

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertFalse(response.getBody().isPublic());
    }

    @Test
    @DisplayName("Lock timeout maps to HTTP 503 and null exception messages never trigger NPE")
    void testLockTimeoutReturns503WithFallbackMessage() {
        ResponseEntity<Map<String, String>> response = roomController.handleLockTimeout(new RoomLockTimeoutException(null));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertNotNull(response.getBody().get("error"));
    }
}

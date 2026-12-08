package com.muze.websocket;

import com.muze.domain.model.Room;
import com.muze.service.RoomService;
import com.muze.service.security.JwtService;
import io.jsonwebtoken.Claims;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Component
public class MuzeHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR_ROOM_ID = "roomId";
    public static final String ATTR_USER_ID = "userId";
    public static final String ATTR_USERNAME = "username";
    public static final String ATTR_IS_GUEST = "isGuest";

    private final RoomService roomService;
    private final JwtService jwtService;

    public MuzeHandshakeInterceptor(RoomService roomService, JwtService jwtService) {
        this.roomService = roomService;
        this.jwtService = jwtService;
    }

    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Map<String, Object> attributes
    ) {
        if (request instanceof ServletServerHttpRequest servletRequest) {
            var req = servletRequest.getServletRequest();
            String rawRoomId = req.getParameter("roomId");
            if (rawRoomId == null || rawRoomId.isBlank()) {
                response.setStatusCode(HttpStatus.BAD_REQUEST);
                return false;
            }

            String roomId = rawRoomId.trim().toUpperCase();
            Optional<Room> roomOpt = roomService.getRoom(roomId);
            if (roomOpt.isEmpty()) {
                response.setStatusCode(HttpStatus.NOT_FOUND);
                return false;
            }

            Room room = roomOpt.get();
            String passcode = req.getParameter("passcode");
            if (!room.isPublic() && !room.verifyPasscode(passcode)) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }

            String username = req.getParameter("username");
            String token = req.getParameter("token");

            String userId;
            boolean isGuest;
            Optional<Claims> claimsOpt = jwtService.parseAndValidateToken(token);
            if (claimsOpt.isPresent()) {
                Claims claims = claimsOpt.get();
                isGuest = false;
                if (claims.getSubject() != null && !claims.getSubject().isBlank()) {
                    username = claims.getSubject();
                }
                String jwtUserId = claims.get("userId", String.class);
                userId = (jwtUserId != null && !jwtUserId.isBlank())
                        ? jwtUserId
                        : "usr_" + UUID.randomUUID().toString().substring(0, 8);
            } else {
                isGuest = true;
                // Never trust client-supplied ?userId= for unauthenticated guests
                userId = "g_" + UUID.randomUUID();
            }

            if (username == null || username.isBlank()) {
                username = "Guest-" + UUID.randomUUID().toString().substring(0, 4);
            }

            attributes.put(ATTR_ROOM_ID, roomId);
            attributes.put(ATTR_USER_ID, userId.trim());
            attributes.put(ATTR_USERNAME, username.trim());
            attributes.put(ATTR_IS_GUEST, isGuest);
        }
        return true;
    }

    @Override
    public void afterHandshake(
            ServerHttpRequest request,
            ServerHttpResponse response,
            WebSocketHandler wsHandler,
            Exception exception
    ) {
        // Handshake complete
    }
}
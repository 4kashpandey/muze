package com.muze.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.domain.model.TrackMetadata;
import com.muze.domain.model.User;
import com.muze.service.RoomService;
import com.muze.service.security.JwtService;
import com.muze.websocket.dto.MessageType;
import com.muze.websocket.dto.MuzeMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class MuzeWebSocketIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private RoomService roomService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private ObjectMapper objectMapper;

    private final StandardWebSocketClient wsClient = new StandardWebSocketClient();

    @Test
    @DisplayName("Connecting to /ws sends initial SYNC_STATE and responds to CLOCK_SYNC_REQUEST")
    void testInitialSyncAndClockProbeOverWebSocket() throws Exception {
        UUID hostId = UUID.randomUUID();
        User host = new User("WsHost", "wshost@muze.io", "hash");
        host.setId(hostId);
        String jwt = jwtService.generateToken(host);

        var room = roomService.createRoom("WS Test", hostId.toString(), "WsHost", null, true, null);
        String roomId = room.getRoomId();

        BlockingQueue<MuzeMessage> inbox = new LinkedBlockingQueue<>();
        WebSocketSession session = connectSession(
                "ws://localhost:" + port + "/ws?roomId=" + roomId + "&token=" + jwt,
                inbox
        );

        try {
            MuzeMessage initialSync = awaitMessage(inbox, MessageType.SYNC_STATE, m -> "PAUSED".equals(m.status()));
            assertNotNull(initialSync);
            assertEquals(roomId, initialSync.roomId());

            // Send Cristian's clock probe
            session.sendMessage(new TextMessage("{\"type\":\"CLOCK_SYNC_REQUEST\",\"clientTimestamp\":987654}"));

            MuzeMessage clockResp = awaitMessage(inbox, MessageType.CLOCK_SYNC_RESPONSE, m -> true);
            assertNotNull(clockResp);
            assertEquals(987654L, clockResp.clientTimestamp());
            assertNotNull(clockResp.serverTimestamp());
        } finally {
            session.close();
            roomService.leaveRoom(roomId, hostId.toString());
        }
    }

    @Test
    @DisplayName("Host COMMAND_PLAY broadcasts PLAYING SYNC_STATE to connected listener")
    void testHostPlayBroadcastsToListener() throws Exception {
        UUID hostId = UUID.randomUUID();
        User host = new User("LiveHost", "livehost@muze.io", "hash");
        host.setId(hostId);
        String hostJwt = jwtService.generateToken(host);

        var room = roomService.createRoom("Broadcast Room", hostId.toString(), "LiveHost", null, true, null);
        String roomId = room.getRoomId();
        roomService.executeSelectTrack(
                roomId,
                hostId.toString(),
                new TrackMetadata("t_1", "Test Song", "Artist", 120000L, null, "Pop", null, "https://cdn.example/t.mp3"),
                false
        );

        BlockingQueue<MuzeMessage> hostInbox = new LinkedBlockingQueue<>();
        BlockingQueue<MuzeMessage> listenerInbox = new LinkedBlockingQueue<>();

        WebSocketSession hostSession = connectSession(
                "ws://localhost:" + port + "/ws?roomId=" + roomId + "&token=" + hostJwt,
                hostInbox
        );
        WebSocketSession listenerSession = connectSession(
                "ws://localhost:" + port + "/ws?roomId=" + roomId + "&username=Guest-1234",
                listenerInbox
        );

        try {
            // Wait for initial sync on listener before issuing PLAY
            assertNotNull(awaitMessage(listenerInbox, MessageType.SYNC_STATE, m -> "PAUSED".equals(m.status())));

            hostSession.sendMessage(new TextMessage("{\"type\":\"COMMAND_PLAY\"}"));

            MuzeMessage listenerPlay = awaitMessage(listenerInbox, MessageType.SYNC_STATE, m -> "PLAYING".equals(m.status()));
            assertNotNull(listenerPlay, "Listener should receive PLAYING SYNC_STATE broadcast");
            assertEquals("Test Song", listenerPlay.trackTitle());
        } finally {
            listenerSession.close();
            hostSession.close();
            roomService.leaveRoom(roomId, hostId.toString());
        }
    }

    @Test
    @DisplayName("Private room rejects WebSocket upgrade when passcode is incorrect")
    void testPrivateRoomRejectsBadPasscodeOnRealHandshake() {
        var room = roomService.createRoom("Private WS", "host_priv", "PrivHost", null, false, "vip42");
        String roomId = room.getRoomId();

        try {
            assertThrows(ExecutionException.class, () ->
                    wsClient.execute(new TextWebSocketHandler(), "ws://localhost:" + port + "/ws?roomId=" + roomId + "&passcode=wrong")
                            .get(5, TimeUnit.SECONDS)
            );
        } finally {
            roomService.leaveRoom(roomId, "host_priv");
        }
    }

    private WebSocketSession connectSession(String uri, BlockingQueue<MuzeMessage> inbox) throws Exception {
        return wsClient.execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
                inbox.offer(objectMapper.readValue(message.getPayload(), MuzeMessage.class));
            }
        }, uri).get(5, TimeUnit.SECONDS);
    }

    private MuzeMessage awaitMessage(
            BlockingQueue<MuzeMessage> inbox,
            MessageType expectedType,
            Predicate<MuzeMessage> condition
    ) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            long remaining = Math.max(50, deadline - System.currentTimeMillis());
            MuzeMessage msg = inbox.poll(remaining, TimeUnit.MILLISECONDS);
            if (msg == null) {
                return null;
            }
            if (msg.type() == expectedType && condition.test(msg)) {
                return msg;
            }
        }
        return null;
    }
}
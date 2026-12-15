package com.muze.websocket.pubsub;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.websocket.SessionRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;

/**
 * Subscribes to Redis Pub/Sub room events and delivers frames to locally connected
 * WebSocket sessions registered in this instance's {@link SessionRegistry}.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisRoomEventSubscriber implements MessageListener {

    private static final Logger log = LoggerFactory.getLogger(RedisRoomEventSubscriber.class);

    private final SessionRegistry sessionRegistry;
    private final ObjectMapper objectMapper;

    public RedisRoomEventSubscriber(SessionRegistry sessionRegistry, ObjectMapper objectMapper) {
        this.sessionRegistry = sessionRegistry;
        this.objectMapper = objectMapper;
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        String raw = new String(message.getBody(), StandardCharsets.UTF_8);
        try {
            RoomBroadcastEvent event = objectMapper.readValue(raw, RoomBroadcastEvent.class);
            if (event.roomId() == null || event.payload() == null) {
                return;
            }
            sessionRegistry.broadcastToRoom(event.roomId(), event.payload());
            if (event.closeRoom()) {
                String reason = (event.closeReason() != null && !event.closeReason().isBlank())
                        ? event.closeReason()
                        : "Room closed";
                sessionRegistry.closeRoomSessions(event.roomId(), reason);
            }
        } catch (Exception e) {
            log.error("Failed to dispatch Redis Pub/Sub event: {}", e.getMessage());
        }
    }
}

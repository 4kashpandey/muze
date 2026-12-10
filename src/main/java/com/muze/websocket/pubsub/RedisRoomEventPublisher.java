package com.muze.websocket.pubsub;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muze.websocket.dto.MuzeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes room events onto Redis Pub/Sub channel {@code muze:room:events}
 * so all backend instances fan out frames to their locally connected clients.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisRoomEventPublisher implements RoomEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RedisRoomEventPublisher.class);
    public static final String ROOM_EVENTS_CHANNEL = "muze:room:events";

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RedisRoomEventPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void publishToRoom(String roomId, MuzeMessage message) {
        publishEvent(RoomBroadcastEvent.message(roomId, message));
    }

    @Override
    public void publishRoomClosed(String roomId, MuzeMessage closedMessage, String closeReason) {
        publishEvent(RoomBroadcastEvent.closed(roomId, closedMessage, closeReason));
    }

    private void publishEvent(RoomBroadcastEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            redisTemplate.convertAndSend(ROOM_EVENTS_CHANNEL, json);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize Redis Pub/Sub event for room [{}]: {}", event.roomId(), e.getMessage());
        }
    }
}

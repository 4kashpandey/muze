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
 * Publishes room events onto Redis Pub/Sub channel {@code muze:room:events}.
 * Retries transient connection errors briefly and suppresses delivery exceptions so an
 * already-committed room mutation is not reported to callers as failed.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "true")
public class RedisRoomEventPublisher implements RoomEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(RedisRoomEventPublisher.class);
    public static final String ROOM_EVENTS_CHANNEL = "muze:room:events";
    private static final int MAX_PUBLISH_ATTEMPTS = 2;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RedisRoomEventPublisher(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean publishToRoom(String roomId, MuzeMessage message) {
        return publishEvent(RoomBroadcastEvent.message(roomId, message));
    }

    @Override
    public boolean publishRoomClosed(String roomId, MuzeMessage closedMessage, String closeReason) {
        return publishEvent(RoomBroadcastEvent.closed(roomId, closedMessage, closeReason));
    }

    private boolean publishEvent(RoomBroadcastEvent event) {
        String json;
        try {
            json = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize Redis Pub/Sub event for room [{}]: {}", event.roomId(), e.getMessage());
            return false;
        }

        for (int attempt = 1; attempt <= MAX_PUBLISH_ATTEMPTS; attempt++) {
            try {
                redisTemplate.convertAndSend(ROOM_EVENTS_CHANNEL, json);
                return true;
            } catch (Exception e) {
                log.warn("Redis Pub/Sub publish attempt {}/{} failed for room [{}]: {}",
                        attempt, MAX_PUBLISH_ATTEMPTS, event.roomId(), e.getMessage());
                if (attempt < MAX_PUBLISH_ATTEMPTS) {
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
        }
        return false;
    }
}

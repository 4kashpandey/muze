package com.muze.websocket.pubsub;

import com.muze.websocket.SessionRegistry;
import com.muze.websocket.dto.MuzeMessage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Single-node {@link RoomEventPublisher} writing directly to local {@link SessionRegistry}.
 */
@Component
@ConditionalOnProperty(name = "muze.redis.enabled", havingValue = "false", matchIfMissing = true)
public class LocalRoomEventPublisher implements RoomEventPublisher {

    private final SessionRegistry sessionRegistry;

    public LocalRoomEventPublisher(SessionRegistry sessionRegistry) {
        this.sessionRegistry = sessionRegistry;
    }

    @Override
    public void publishToRoom(String roomId, MuzeMessage message) {
        sessionRegistry.broadcastToRoom(roomId, message);
    }

    @Override
    public void publishRoomClosed(String roomId, MuzeMessage closedMessage, String closeReason) {
        sessionRegistry.broadcastToRoom(roomId, closedMessage);
        sessionRegistry.closeRoomSessions(roomId, closeReason);
    }
}

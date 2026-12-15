package com.muze.websocket.pubsub;

import com.muze.websocket.dto.MuzeMessage;

/**
 * Publishes room-wide WebSocket updates either to local sessions directly
 * or across all backend nodes via Redis Pub/Sub.
 */
public interface RoomEventPublisher {

    boolean publishToRoom(String roomId, MuzeMessage message);

    boolean publishRoomClosed(String roomId, MuzeMessage closedMessage, String closeReason);
}

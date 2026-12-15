package com.muze.websocket.pubsub;

import com.muze.websocket.dto.MuzeMessage;

/**
 * Envelope published across Redis Pub/Sub so every backend node can broadcast
 * room state updates or close local sockets cleanly on ROOM_CLOSED.
 */
public record RoomBroadcastEvent(
        String roomId,
        MuzeMessage payload,
        boolean closeRoom,
        String closeReason
) {
    public static RoomBroadcastEvent message(String roomId, MuzeMessage payload) {
        return new RoomBroadcastEvent(roomId, payload, false, null);
    }

    public static RoomBroadcastEvent closed(String roomId, MuzeMessage payload, String closeReason) {
        return new RoomBroadcastEvent(roomId, payload, true, closeReason);
    }
}

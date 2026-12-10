package com.muze.domain.model;

import java.util.List;

/**
 * Serializable aggregate snapshot of {@link Room} used for distributed Redis persistence.
 * Stores epoch milliseconds rather than java.time.Instant so ObjectMapper instances without
 * JavaTimeModule serialize and deserialize deterministically.
 */
public record RoomSnapshot(
        String roomId,
        String name,
        long createdAtEpochMs,
        boolean isPublic,
        String passcode,
        String creatorUserId,
        String hostUserId,
        String currentTrackId,
        String currentTrackUrl,
        String currentTrackTitle,
        String currentTrackArtist,
        String currentTrackArtworkUrl,
        long currentTrackDurationMs,
        AnchorTimeline timeline,
        List<ParticipantSnapshot> participants,
        List<QueuedTrack> queue
) {
    public record ParticipantSnapshot(
            String userId,
            String username,
            ParticipantRole role,
            long joinedAtEpochMs,
            long lastHeartbeatMs,
            boolean isGuest
    ) {}
}

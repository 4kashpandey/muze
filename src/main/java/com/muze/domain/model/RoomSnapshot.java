package com.muze.domain.model;

import java.util.List;

/**
 * Plain JSON-friendly snapshot of {@link Room} used for Redis storage.
 * Stores hashed passcodes (never plaintext), exact nanosecond join timestamps,
 * and a monotonic version counter for safe concurrent saves.
 */
public record RoomSnapshot(
        String roomId,
        String name,
        long createdAtEpochMs,
        boolean isPublic,
        String passcodeHash,
        String creatorUserId,
        String hostUserId,
        long version,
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
            long joinedAtEpochSeconds,
            int joinedAtNanos,
            long lastHeartbeatMs,
            boolean isGuest
    ) {}
}

package com.muze.web.dto.playlist;

import com.muze.domain.model.PlaylistTrack;
import java.util.UUID;

public record PlaylistTrackDto(
        UUID id,
        int position,
        String trackId,
        String title,
        String artist,
        String artworkUrl,
        long durationMs,
        String streamUrl
) {
    public static PlaylistTrackDto fromEntity(PlaylistTrack entity) {
        return new PlaylistTrackDto(
                entity.getId(),
                entity.getPosition(),
                entity.getTrackId(),
                entity.getTitle(),
                entity.getArtist(),
                entity.getArtworkUrl(),
                entity.getDurationMs(),
                entity.getStreamUrl()
        );
    }
}

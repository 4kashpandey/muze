package com.muze.domain.model;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Persistent track entry inside a {@link Playlist}, snapshotting display metadata
 * and stream URL so playlists load and queue into live rooms without N+1 Audius lookups.
 */
@Entity
@Table(
        name = "playlist_tracks",
        indexes = {
                @Index(name = "idx_playlist_tracks_playlist_pos", columnList = "playlist_id, position")
        },
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_playlist_tracks_position", columnNames = {"playlist_id", "position"})
        }
)
public class PlaylistTrack {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", updatable = false, nullable = false)
    private UUID id;

    @Column(name = "playlist_id", nullable = false, updatable = false)
    private UUID playlistId;

    @Column(name = "position", nullable = false)
    private int position;

    @Column(name = "track_id", nullable = false, length = 100)
    private String trackId;

    @Column(name = "title", nullable = false, length = 255)
    private String title;

    @Column(name = "artist", nullable = false, length = 255)
    private String artist;

    @Column(name = "artwork_url", length = 1024)
    private String artworkUrl;

    @Column(name = "duration_ms", nullable = false)
    private long durationMs;

    @Column(name = "stream_url", nullable = false, length = 1024)
    private String streamUrl;

    @Column(name = "added_at", nullable = false, updatable = false)
    private Instant addedAt;

    public PlaylistTrack() {}

    public PlaylistTrack(
            UUID playlistId,
            int position,
            String trackId,
            String title,
            String artist,
            String artworkUrl,
            long durationMs,
            String streamUrl
    ) {
        this.playlistId = Objects.requireNonNull(playlistId, "playlistId cannot be null");
        this.position = position;
        this.trackId = Objects.requireNonNull(trackId, "trackId cannot be null");
        this.title = (title != null && !title.isBlank()) ? truncate(title.trim(), 255) : "Untitled Track";
        this.artist = (artist != null && !artist.isBlank()) ? truncate(artist.trim(), 255) : "Unknown Artist";
        this.artworkUrl = (artworkUrl != null && !artworkUrl.isBlank()) ? truncate(artworkUrl.trim(), 1024) : null;
        this.durationMs = durationMs > 0 ? durationMs : 180000L;
        this.streamUrl = Objects.requireNonNull(streamUrl, "streamUrl cannot be null");
    }

    @PrePersist
    protected void onCreate() {
        if (this.addedAt == null) {
            this.addedAt = Instant.now();
        }
    }

    public TrackMetadata toTrackMetadata() {
        return new TrackMetadata(
                trackId,
                title,
                artist,
                durationMs,
                null,
                "Audius",
                artworkUrl,
                streamUrl
        );
    }

    private static String truncate(String val, int maxLen) {
        return val.length() <= maxLen ? val : val.substring(0, maxLen);
    }

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getPlaylistId() {
        return playlistId;
    }

    public int getPosition() {
        return position;
    }

    public String getTrackId() {
        return trackId;
    }

    public String getTitle() {
        return title;
    }

    public String getArtist() {
        return artist;
    }

    public String getArtworkUrl() {
        return artworkUrl;
    }

    public long getDurationMs() {
        return durationMs;
    }

    public String getStreamUrl() {
        return streamUrl;
    }

    public Instant getAddedAt() {
        return addedAt;
    }
}

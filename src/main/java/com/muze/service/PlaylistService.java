package com.muze.service;

import com.muze.domain.model.Playlist;
import com.muze.domain.model.PlaylistTrack;
import com.muze.domain.model.TrackMetadata;
import com.muze.domain.repository.PlaylistRepository;
import com.muze.domain.repository.PlaylistTrackRepository;
import com.muze.domain.repository.UserRepository;
import com.muze.web.dto.playlist.AddPlaylistTrackRequest;
import com.muze.web.dto.playlist.PlaylistDetailDto;
import com.muze.web.dto.playlist.PlaylistSummaryDto;
import com.muze.web.dto.playlist.PlaylistTrackDto;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * Service managing persistent user playlists and ordered tracks.
 * Enforces strict ownership checks so users can only access or modify their own playlists.
 */
@Service
public class PlaylistService {

    public static final int MAX_PLAYLISTS_PER_USER = 20;
    public static final int MAX_TRACKS_PER_PLAYLIST = 100;

    private final PlaylistRepository playlistRepository;
    private final PlaylistTrackRepository playlistTrackRepository;
    private final UserRepository userRepository;

    public PlaylistService(
            PlaylistRepository playlistRepository,
            PlaylistTrackRepository playlistTrackRepository,
            UserRepository userRepository
    ) {
        this.playlistRepository = playlistRepository;
        this.playlistTrackRepository = playlistTrackRepository;
        this.userRepository = userRepository;
    }

    @Transactional
    public PlaylistSummaryDto createPlaylist(UUID ownerUserId, String name) {
        if (!userRepository.existsById(ownerUserId)) {
            throw new SecurityException("Authenticated user account no longer exists");
        }
        String trimmed = (name != null) ? name.trim() : "";
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Playlist name is required");
        }
        if (playlistRepository.countByUserId(ownerUserId) >= MAX_PLAYLISTS_PER_USER) {
            throw new IllegalStateException("Playlist limit reached (" + MAX_PLAYLISTS_PER_USER + " max per account)");
        }

        Playlist saved = playlistRepository.save(new Playlist(ownerUserId, trimmed));
        long updatedMs = saved.getUpdatedAt() != null ? saved.getUpdatedAt().toEpochMilli() : System.currentTimeMillis();
        return new PlaylistSummaryDto(saved.getId(), saved.getName(), 0L, updatedMs);
    }

    @Transactional(readOnly = true)
    public List<PlaylistSummaryDto> getUserPlaylists(UUID ownerUserId) {
        return playlistRepository.findByUserIdOrderByUpdatedAtDesc(ownerUserId).stream()
                .map(p -> new PlaylistSummaryDto(
                        p.getId(),
                        p.getName(),
                        playlistTrackRepository.countByPlaylistId(p.getId()),
                        p.getUpdatedAt().toEpochMilli()
                ))
                .toList();
    }

    @Transactional(readOnly = true)
    public PlaylistDetailDto getPlaylistDetail(UUID ownerUserId, UUID playlistId) {
        Playlist playlist = getOwnedPlaylistOrThrow(ownerUserId, playlistId);
        List<PlaylistTrackDto> tracks = playlistTrackRepository.findByPlaylistIdOrderByPositionAsc(playlistId).stream()
                .map(PlaylistTrackDto::fromEntity)
                .toList();
        return new PlaylistDetailDto(
                playlist.getId(),
                playlist.getName(),
                tracks,
                playlist.getUpdatedAt().toEpochMilli()
        );
    }

    @Transactional
    public PlaylistTrackDto addTrackToPlaylist(UUID ownerUserId, UUID playlistId, AddPlaylistTrackRequest req) {
        Playlist playlist = getOwnedPlaylistOrThrow(ownerUserId, playlistId);
        if (playlistTrackRepository.countByPlaylistId(playlistId) >= MAX_TRACKS_PER_PLAYLIST) {
            throw new IllegalStateException("Playlist track limit reached (" + MAX_TRACKS_PER_PLAYLIST + " tracks max)");
        }

        String safeStreamUrl = validateStreamUrl(req.streamUrl());
        String safeArtworkUrl = validateOptionalUrl(req.artworkUrl());

        int nextPosition = playlistTrackRepository.findMaxPositionByPlaylistId(playlistId) + 1;
        long duration = (req.durationMs() != null && req.durationMs() > 0) ? req.durationMs() : 180000L;

        PlaylistTrack track = new PlaylistTrack(
                playlistId,
                nextPosition,
                req.trackId().trim(),
                req.title(),
                req.artist(),
                safeArtworkUrl,
                duration,
                safeStreamUrl
        );

        PlaylistTrack saved = playlistTrackRepository.save(track);
        playlist.touchUpdatedAt();
        playlistRepository.save(playlist);
        return PlaylistTrackDto.fromEntity(saved);
    }

    @Transactional
    public void removeTrackFromPlaylist(UUID ownerUserId, UUID playlistId, UUID trackEntryId) {
        Playlist playlist = getOwnedPlaylistOrThrow(ownerUserId, playlistId);
        PlaylistTrack entry = playlistTrackRepository.findById(trackEntryId)
                .orElseThrow(() -> new NoSuchElementException("Playlist track not found"));

        if (!entry.getPlaylistId().equals(playlistId)) {
            throw new SecurityException("Track entry does not belong to this playlist");
        }

        playlistTrackRepository.delete(entry);
        playlist.touchUpdatedAt();
        playlistRepository.save(playlist);
    }

    @Transactional
    public void deletePlaylist(UUID ownerUserId, UUID playlistId) {
        Playlist playlist = getOwnedPlaylistOrThrow(ownerUserId, playlistId);
        playlistRepository.delete(playlist);
    }

    @Transactional(readOnly = true)
    public List<TrackMetadata> getTracksForRoomQueue(UUID ownerUserId, UUID playlistId) {
        getOwnedPlaylistOrThrow(ownerUserId, playlistId);
        return playlistTrackRepository.findByPlaylistIdOrderByPositionAsc(playlistId).stream()
                .map(PlaylistTrack::toTrackMetadata)
                .toList();
    }

    private Playlist getOwnedPlaylistOrThrow(UUID ownerUserId, UUID playlistId) {
        Playlist playlist = playlistRepository.findById(playlistId)
                .orElseThrow(() -> new NoSuchElementException("Playlist not found: " + playlistId));
        if (!playlist.getUserId().equals(ownerUserId)) {
            throw new SecurityException("You do not have permission to access this playlist");
        }
        return playlist;
    }

    private static String validateStreamUrl(String url) {
        String trimmed = url != null ? url.trim() : "";
        if (!(trimmed.startsWith("https://") || trimmed.startsWith("http://") || trimmed.startsWith("/"))) {
            throw new IllegalArgumentException("Invalid stream URL scheme");
        }
        return trimmed;
    }

    private static String validateOptionalUrl(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        String trimmed = url.trim();
        if (trimmed.startsWith("https://") || trimmed.startsWith("http://") || trimmed.startsWith("/")) {
            return trimmed;
        }
        return null;
    }
}

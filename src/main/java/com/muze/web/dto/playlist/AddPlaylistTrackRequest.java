package com.muze.web.dto.playlist;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record AddPlaylistTrackRequest(
        @NotBlank(message = "trackId is required")
        @Size(max = 100, message = "trackId is too long")
        String trackId,

        @NotBlank(message = "title is required")
        @Size(max = 255, message = "title is too long")
        String title,

        @Size(max = 255, message = "artist is too long")
        String artist,

        @Size(max = 1024, message = "artworkUrl is too long")
        String artworkUrl,

        Long durationMs,

        @NotBlank(message = "streamUrl is required")
        @Size(max = 1024, message = "streamUrl is too long")
        String streamUrl
) {}

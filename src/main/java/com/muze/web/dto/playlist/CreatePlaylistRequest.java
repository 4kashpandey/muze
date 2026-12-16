package com.muze.web.dto.playlist;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record CreatePlaylistRequest(
        @NotBlank(message = "Playlist name is required")
        @Size(max = 80, message = "Playlist name must be at most 80 characters")
        String name
) {}

package com.muze.web.dto.playlist;

import java.util.List;
import java.util.UUID;

public record PlaylistDetailDto(
        UUID id,
        String name,
        List<PlaylistTrackDto> tracks,
        long updatedAtEpochMs
) {}

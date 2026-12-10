package com.muze.web.dto.playlist;

import java.util.UUID;

public record PlaylistSummaryDto(
        UUID id,
        String name,
        long trackCount,
        long updatedAtEpochMs
) {}

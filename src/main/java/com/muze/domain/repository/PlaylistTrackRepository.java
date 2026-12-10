package com.muze.domain.repository;

import com.muze.domain.model.PlaylistTrack;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface PlaylistTrackRepository extends JpaRepository<PlaylistTrack, UUID> {

    List<PlaylistTrack> findByPlaylistIdOrderByPositionAsc(UUID playlistId);

    long countByPlaylistId(UUID playlistId);

    @Query("SELECT COALESCE(MAX(t.position), -1) FROM PlaylistTrack t WHERE t.playlistId = :playlistId")
    int findMaxPositionByPlaylistId(@Param("playlistId") UUID playlistId);
}

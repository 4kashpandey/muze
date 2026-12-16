-- Enforce strict unique ordering of tracks within each playlist
ALTER TABLE playlist_tracks
    ADD CONSTRAINT uq_playlist_tracks_position UNIQUE (playlist_id, position);

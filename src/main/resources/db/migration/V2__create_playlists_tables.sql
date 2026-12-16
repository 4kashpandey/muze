-- Personal user playlists and ordered playlist tracks
CREATE TABLE IF NOT EXISTS playlists (
    id UUID NOT NULL,
    user_id UUID NOT NULL,
    name VARCHAR(80) NOT NULL,
    created_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    updated_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_playlists PRIMARY KEY (id),
    CONSTRAINT fk_playlists_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_playlists_user_id ON playlists (user_id);

CREATE TABLE IF NOT EXISTS playlist_tracks (
    id UUID NOT NULL,
    playlist_id UUID NOT NULL,
    position INTEGER NOT NULL,
    track_id VARCHAR(100) NOT NULL,
    title VARCHAR(255) NOT NULL,
    artist VARCHAR(255) NOT NULL,
    artwork_url VARCHAR(1024),
    duration_ms BIGINT NOT NULL,
    stream_url VARCHAR(1024) NOT NULL,
    added_at TIMESTAMP(6) WITH TIME ZONE NOT NULL,
    CONSTRAINT pk_playlist_tracks PRIMARY KEY (id),
    CONSTRAINT fk_playlist_tracks_playlist FOREIGN KEY (playlist_id) REFERENCES playlists (id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_playlist_tracks_playlist_pos ON playlist_tracks (playlist_id, position);

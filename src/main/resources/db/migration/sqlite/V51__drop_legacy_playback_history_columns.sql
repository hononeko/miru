-- Star Schema Slice 3C (Contract): Rebuild playback_history as a narrow 19-column fact table
-- with NOT NULL dimension FKs after V50 backfilled all rows, dropping the 35 legacy denormalized
-- columns and 6 obsolete legacy/backfill indexes.
CREATE TABLE playback_history_v51 (
    id TEXT PRIMARY KEY,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    external_import_key TEXT UNIQUE,
    live_session_key TEXT,
    rating_key TEXT NOT NULL,
    view_offset_ms INTEGER NOT NULL,
    watched_duration_sec INTEGER NOT NULL,
    paused_duration_sec INTEGER NOT NULL DEFAULT 0,
    completion_percent REAL NOT NULL,
    is_watched INTEGER NOT NULL DEFAULT 0,
    bandwidth_kbps INTEGER,
    ip_address TEXT,
    location TEXT,
    device_dim_id INTEGER NOT NULL REFERENCES history_device_dim (id),
    stream_profile_dim_id INTEGER NOT NULL REFERENCES history_stream_profile_dim (id),
    media_dim_id INTEGER NOT NULL REFERENCES history_media_dim (id) ON DELETE CASCADE,
    started_at_ms INTEGER NOT NULL,
    stopped_at_ms INTEGER NOT NULL
);

INSERT INTO playback_history_v51 (
    id, server_id, user_id, external_import_key, live_session_key, rating_key,
    view_offset_ms, watched_duration_sec, paused_duration_sec, completion_percent,
    is_watched, bandwidth_kbps, ip_address, location,
    device_dim_id, stream_profile_dim_id, media_dim_id,
    started_at_ms, stopped_at_ms
)
SELECT
    id, server_id, user_id, external_import_key, live_session_key, rating_key,
    view_offset_ms, watched_duration_sec, paused_duration_sec, completion_percent,
    is_watched, bandwidth_kbps, ip_address, location,
    device_dim_id, stream_profile_dim_id, media_dim_id,
    started_at_ms, stopped_at_ms
FROM playback_history;

DROP TABLE playback_history;
ALTER TABLE playback_history_v51 RENAME TO playback_history;

CREATE INDEX idx_playback_history_user_stopped
    ON playback_history (user_id, stopped_at_ms DESC);

CREATE INDEX idx_playback_history_server_stopped
    ON playback_history (server_id, stopped_at_ms DESC);

CREATE INDEX idx_playback_history_stopped_at
    ON playback_history (stopped_at_ms DESC, id ASC);

CREATE INDEX idx_playback_history_server_rating_stopped
    ON playback_history (server_id, rating_key, stopped_at_ms DESC);

CREATE UNIQUE INDEX idx_playback_history_live_play
    ON playback_history (server_id, live_session_key, rating_key, started_at_ms)
    WHERE live_session_key IS NOT NULL;

CREATE INDEX idx_playback_history_stopped_rewatch
    ON playback_history (stopped_at_ms, server_id, user_id, rating_key, watched_duration_sec);

CREATE INDEX idx_playback_history_user_stopped_rewatch
    ON playback_history (user_id, stopped_at_ms, server_id, rating_key, watched_duration_sec);

CREATE INDEX idx_playback_history_rating_stopped_id
    ON playback_history (rating_key, stopped_at_ms DESC, id DESC);

CREATE INDEX idx_playback_history_watched_rewatch
    ON playback_history (stopped_at_ms, server_id, user_id, rating_key)
    WHERE is_watched = 1;

CREATE INDEX idx_playback_history_user_watched_rewatch
    ON playback_history (user_id, stopped_at_ms, server_id, rating_key)
    WHERE is_watched = 1;

CREATE INDEX idx_playback_history_stopped_dims
    ON playback_history (stopped_at_ms, server_id, user_id, device_dim_id, stream_profile_dim_id, watched_duration_sec);

CREATE INDEX idx_playback_history_device_stopped
    ON playback_history (device_dim_id, stopped_at_ms DESC);

CREATE INDEX idx_playback_history_profile_stopped
    ON playback_history (stream_profile_dim_id, stopped_at_ms DESC);

CREATE INDEX idx_playback_history_media_stopped
    ON playback_history (media_dim_id, stopped_at_ms DESC);

CREATE INDEX IF NOT EXISTS idx_history_media_dim_track
    ON history_media_dim (id)
    WHERE LOWER(media_type) = 'track';

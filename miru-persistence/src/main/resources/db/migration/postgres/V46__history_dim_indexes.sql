-- Covering index for client stats and transcode-cause analytics over compact integer dim keys,
-- plus partial filter indexes and an empty-when-complete missing-dim detection index.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_dims
    ON playback_history (stopped_at_ms, server_id, user_id, device_dim_id, stream_profile_dim_id, watched_duration_sec)
    WHERE device_dim_id IS NOT NULL AND stream_profile_dim_id IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_device_stopped
    ON playback_history (device_dim_id, stopped_at_ms DESC)
    WHERE device_dim_id IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_profile_stopped
    ON playback_history (stream_profile_dim_id, stopped_at_ms DESC)
    WHERE stream_profile_dim_id IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_missing_dims
    ON playback_history (id)
    WHERE device_dim_id IS NULL OR stream_profile_dim_id IS NULL;

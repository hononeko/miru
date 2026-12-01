-- Covering indexes for mostRewatched aggregation, rollup drift check, and top-media latest metadata lookups.

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_rewatch
    ON playback_history (stopped_at_ms, server_id, user_id, rating_key, watched_duration_sec);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_user_stopped_rewatch
    ON playback_history (user_id, stopped_at_ms, server_id, rating_key, watched_duration_sec);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_rating_stopped_id
    ON playback_history (rating_key, stopped_at_ms DESC, id DESC);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_episode_show_stopped
    ON playback_history (
        LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title))),
        stopped_at_ms DESC,
        id DESC
    )
    WHERE LOWER(media_type) = 'episode';

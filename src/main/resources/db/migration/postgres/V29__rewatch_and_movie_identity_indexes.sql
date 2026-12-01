-- Partial covering indexes for 2-stage Most Rewatched and functional index for unified movie metadata lookups.

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_watched_rewatch
    ON playback_history (stopped_at_ms, server_id, user_id, rating_key)
    WHERE is_watched = TRUE;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_user_watched_rewatch
    ON playback_history (user_id, stopped_at_ms, server_id, rating_key)
    WHERE is_watched = TRUE;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_movie_key_stopped
    ON playback_history (LOWER(TRIM(title)), COALESCE(year, 0), stopped_at_ms DESC, id DESC)
    WHERE LOWER(media_type) = 'movie';

-- Indexes on history_media_dim and playback_history.media_dim_id for fast media search,
-- rating-key/series/album/artist lookups, and empty-when-complete backfill detection.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_server_rating
    ON history_media_dim (server_id, rating_key);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_rating_key
    ON history_media_dim (rating_key);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_type_grandparent
    ON history_media_dim (media_type, LOWER(grandparent_title), server_id)
    WHERE grandparent_title IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_type_parent
    ON history_media_dim (media_type, LOWER(parent_title), server_id)
    WHERE parent_title IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_media_stopped
    ON playback_history (media_dim_id, stopped_at_ms DESC)
    WHERE media_dim_id IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_missing_media_dim
    ON playback_history (id)
    WHERE media_dim_id IS NULL;

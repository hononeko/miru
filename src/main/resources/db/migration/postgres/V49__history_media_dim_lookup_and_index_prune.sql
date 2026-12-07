-- Star Schema Slice 3A: Add compact lookup indexes on history_media_dim for show/movie/section
-- metadata resolution and prune strictly redundant/superseded indexes on playback_history (MRU-224).
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_episode_show_key
    ON history_media_dim (LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title))))
    WHERE LOWER(media_type) = 'episode';

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_movie_key
    ON history_media_dim (LOWER(TRIM(title)), COALESCE(year, 0))
    WHERE LOWER(media_type) = 'movie';

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_server_section
    ON history_media_dim (server_id, library_section_key)
    WHERE library_section_key IS NOT NULL;

DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_rating_key;
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_primary_transcode_cause;

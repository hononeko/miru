-- Indexes on media_items_cache to eliminate full table scans during unscoped
-- show/availability lookups and title-based target resolution fallbacks.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_items_cache_grandparent_key
    ON media_items_cache (grandparent_rating_key, server_id)
    WHERE grandparent_rating_key IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_items_cache_episode_gp_title
    ON media_items_cache (LOWER(TRIM(grandparent_title)), server_id)
    WHERE LOWER(media_type) = 'episode'
      AND grandparent_rating_key IS NOT NULL
      AND grandparent_title IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_items_cache_show_title
    ON media_items_cache (LOWER(TRIM(title)), server_id)
    WHERE LOWER(media_type) = 'show';

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_items_cache_movie_title
    ON media_items_cache (LOWER(TRIM(title)), server_id)
    WHERE LOWER(media_type) = 'movie';

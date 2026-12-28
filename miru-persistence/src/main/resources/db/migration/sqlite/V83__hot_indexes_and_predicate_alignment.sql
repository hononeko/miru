-- MRU-352: Add 4 verified hot/partial indexes and tighten the 5 nullable FK/mirror indexes
-- on media_requests_cache.
--
-- Notes:
--   - sqlite/V51 already rebuilt playback_history without redundant WHERE ... IS NOT NULL
--     predicates on the 4 NOT NULL dimension FK indexes, so no rebuild is needed on SQLite.
--   - history_media_dim V48 idx_history_media_dim_type_grandparent / idx_history_media_dim_type_parent
--     remain on (media_type, LOWER(...), server_id) because callers filter with exact
--     media_type = 'episode' / 'track' (lowercased on write by PlaybackWriteEnricher).
--   - media_items_cache grandparent indexes have distinct leading keys or partial predicates;
--     none is prefix-redundant.
--   - seerr_requests_cache's 5 legacy indexes remain untouched until MRU-339 retires that table.
--   - All 12 live playback_history indexes remain intact.

-- 1. Four verified hot/partial indexes
CREATE INDEX IF NOT EXISTS idx_media_items_cache_unsynced
    ON media_items_cache (server_id, section_key)
    WHERE metadata_synced_at_ms IS NULL;

CREATE INDEX IF NOT EXISTS idx_history_media_dim_lower_type_live_tv
    ON history_media_dim (id)
    WHERE LOWER(media_type) = 'live_tv';

CREATE INDEX IF NOT EXISTS idx_history_media_dim_unlinked_episode
    ON history_media_dim (id)
    WHERE media_entity_id IS NULL AND LOWER(media_type) = 'episode';

CREATE INDEX IF NOT EXISTS idx_active_sessions_rating_key
    ON active_sessions (rating_key);

-- 2. Tighten the 5 nullable FK/mirror indexes on media_requests_cache with partial predicates.
DROP INDEX IF EXISTS idx_media_requests_cache_media_entity;
CREATE INDEX idx_media_requests_cache_media_entity
    ON media_requests_cache (media_entity_id)
    WHERE media_entity_id IS NOT NULL;

DROP INDEX IF EXISTS idx_media_requests_cache_miru_user;
CREATE INDEX idx_media_requests_cache_miru_user
    ON media_requests_cache (miru_user_id)
    WHERE miru_user_id IS NOT NULL;

DROP INDEX IF EXISTS idx_media_requests_cache_miru_account;
CREATE INDEX idx_media_requests_cache_miru_account
    ON media_requests_cache (miru_account_id)
    WHERE miru_account_id IS NOT NULL;

DROP INDEX IF EXISTS idx_media_requests_cache_server;
CREATE INDEX idx_media_requests_cache_server
    ON media_requests_cache (server_id)
    WHERE server_id IS NOT NULL;

DROP INDEX IF EXISTS idx_media_requests_cache_mirror;
CREATE INDEX idx_media_requests_cache_mirror
    ON media_requests_cache (mirrored_provider_hint, mirrored_external_id)
    WHERE mirrored_provider_hint IS NOT NULL AND mirrored_external_id IS NOT NULL;

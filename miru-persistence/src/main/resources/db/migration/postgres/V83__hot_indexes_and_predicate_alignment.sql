-- MRU-352: Add 4 verified hot/partial indexes, reconcile postgres/V51 vs sqlite/V51 redundant
-- NOT NULL partial predicates on playback_history, and tighten the 5 nullable FK/mirror indexes
-- on media_requests_cache.
--
-- Audits retained without changes:
--   - history_media_dim V48 idx_history_media_dim_type_grandparent / idx_history_media_dim_type_parent:
--     All callers filter with exact media_type = 'episode' / 'track' (PlaybackWriteEnricher lowercases
--     on write), NOT LOWER(media_type); converting to LOWER(media_type) would regress those plans.
--   - media_items_cache grandparent indexes: all 4 have distinct leading keys or partial predicates
--     (server_id+gp_key+rating_key, gp_key+server_id, server_id+gp_title+section_key+gp_key,
--     LOWER(TRIM(gp_title))+server_id WHERE episode), so none is prefix-redundant.
--   - seerr_requests_cache's 5 legacy indexes remain untouched until MRU-339 retires that table.
--   - All 12 live playback_history indexes remain intact.

-- 1. Four verified hot/partial indexes
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_items_cache_unsynced
    ON media_items_cache (server_id, section_key)
    WHERE metadata_synced_at_ms IS NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_lower_type_live_tv
    ON history_media_dim (id)
    WHERE LOWER(media_type) = 'live_tv';

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_unlinked_episode
    ON history_media_dim (id)
    WHERE media_entity_id IS NULL AND LOWER(media_type) = 'episode';

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_active_sessions_rating_key
    ON active_sessions (rating_key);

-- 2. Reconcile postgres/V51 vs sqlite/V51 drift: drop redundant WHERE ... IS NOT NULL predicates
--    on the 4 NOT NULL dimension FK indexes (expand/contract swap avoids any unindexed window).
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_dims_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_dims_v83
    ON playback_history (stopped_at_ms, server_id, user_id, device_dim_id, stream_profile_dim_id, watched_duration_sec);
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_dims;
ALTER INDEX IF EXISTS idx_playback_history_stopped_dims_v83 RENAME TO idx_playback_history_stopped_dims;

DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_device_stopped_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_device_stopped_v83
    ON playback_history (device_dim_id, stopped_at_ms DESC);
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_device_stopped;
ALTER INDEX IF EXISTS idx_playback_history_device_stopped_v83 RENAME TO idx_playback_history_device_stopped;

DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_profile_stopped_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_profile_stopped_v83
    ON playback_history (stream_profile_dim_id, stopped_at_ms DESC);
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_profile_stopped;
ALTER INDEX IF EXISTS idx_playback_history_profile_stopped_v83 RENAME TO idx_playback_history_profile_stopped;

DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_media_stopped_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_media_stopped_v83
    ON playback_history (media_dim_id, stopped_at_ms DESC);
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_media_stopped;
ALTER INDEX IF EXISTS idx_playback_history_media_stopped_v83 RENAME TO idx_playback_history_media_stopped;

-- 3. Tighten the 5 nullable FK/mirror indexes on media_requests_cache with partial predicates.
DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_media_entity_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_requests_cache_media_entity_v83
    ON media_requests_cache (media_entity_id)
    WHERE media_entity_id IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_media_entity;
ALTER INDEX IF EXISTS idx_media_requests_cache_media_entity_v83 RENAME TO idx_media_requests_cache_media_entity;

DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_miru_user_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_requests_cache_miru_user_v83
    ON media_requests_cache (miru_user_id)
    WHERE miru_user_id IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_miru_user;
ALTER INDEX IF EXISTS idx_media_requests_cache_miru_user_v83 RENAME TO idx_media_requests_cache_miru_user;

DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_miru_account_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_requests_cache_miru_account_v83
    ON media_requests_cache (miru_account_id)
    WHERE miru_account_id IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_miru_account;
ALTER INDEX IF EXISTS idx_media_requests_cache_miru_account_v83 RENAME TO idx_media_requests_cache_miru_account;

DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_server_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_requests_cache_server_v83
    ON media_requests_cache (server_id)
    WHERE server_id IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_server;
ALTER INDEX IF EXISTS idx_media_requests_cache_server_v83 RENAME TO idx_media_requests_cache_server;

DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_mirror_v83;
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_media_requests_cache_mirror_v83
    ON media_requests_cache (mirrored_provider_hint, mirrored_external_id)
    WHERE mirrored_provider_hint IS NOT NULL AND mirrored_external_id IS NOT NULL;
DROP INDEX CONCURRENTLY IF EXISTS idx_media_requests_cache_mirror;
ALTER INDEX IF EXISTS idx_media_requests_cache_mirror_v83 RENAME TO idx_media_requests_cache_mirror;

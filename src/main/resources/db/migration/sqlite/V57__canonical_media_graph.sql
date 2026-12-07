-- Proposal 3 (MRU-230): Canonical Media Graph (expand-phase nullable columns + media_entities / media_entity_keys).

ALTER TABLE media_items_cache ADD COLUMN provider_guid TEXT;
ALTER TABLE media_items_cache ADD COLUMN external_guids_json TEXT;
ALTER TABLE media_items_cache ADD COLUMN grandparent_provider_guid TEXT;

ALTER TABLE active_sessions ADD COLUMN provider_guid TEXT;
ALTER TABLE active_sessions ADD COLUMN grandparent_provider_guid TEXT;

CREATE TABLE IF NOT EXISTS media_entities (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    media_type TEXT NOT NULL,
    provider_guid TEXT,
    canonical_key TEXT NOT NULL UNIQUE,
    title TEXT NOT NULL,
    norm_title TEXT NOT NULL,
    parent_title TEXT,
    norm_parent_title TEXT,
    year INTEGER,
    parent_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL,
    live_server_id TEXT REFERENCES media_servers(id) ON DELETE SET NULL,
    live_rating_key TEXT,
    is_available INTEGER NOT NULL DEFAULT 0,
    thumb_path TEXT,
    last_synced_at_ms INTEGER NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_media_entities_type_guid
    ON media_entities (media_type, provider_guid)
    WHERE provider_guid IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_media_entities_type_norm_title
    ON media_entities (media_type, norm_title, year);

CREATE INDEX IF NOT EXISTS idx_media_entities_type_norm_title_avail
    ON media_entities (media_type, norm_title, is_available);

CREATE INDEX IF NOT EXISTS idx_media_entities_parent
    ON media_entities (parent_entity_id)
    WHERE parent_entity_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_media_entities_live_server
    ON media_entities (live_server_id)
    WHERE live_server_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS media_entity_keys (
    server_id TEXT NOT NULL REFERENCES media_servers(id) ON DELETE CASCADE,
    rating_key TEXT NOT NULL,
    entity_id INTEGER NOT NULL REFERENCES media_entities(id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    is_live INTEGER NOT NULL DEFAULT 0,
    thumb_path TEXT,
    last_seen_at_ms INTEGER NOT NULL,
    PRIMARY KEY (server_id, rating_key)
);

CREATE INDEX IF NOT EXISTS idx_media_entity_keys_entity_live
    ON media_entity_keys (entity_id, is_live, server_id, rating_key);

CREATE INDEX IF NOT EXISTS idx_media_entity_keys_rating_live
    ON media_entity_keys (rating_key, is_live, server_id);

ALTER TABLE history_media_dim ADD COLUMN media_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL;
ALTER TABLE monthly_media_rollups ADD COLUMN media_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL;
ALTER TABLE server_monthly_media_rollups ADD COLUMN media_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL;
ALTER TABLE yearly_media_rollups ADD COLUMN media_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL;

-- Keep fresh empty databases aligned with STATS_ROLLUP_VERSION = 8 without seeding upgraded databases that have history.
UPDATE stats_rollup_state
SET rollup_version = 8
WHERE id = 1
  AND history_row_count = 0
  AND NOT EXISTS (SELECT 1 FROM playback_history);

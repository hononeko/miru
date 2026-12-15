-- Normalized Seerr media requests cache for request hygiene & Request-to-Play analytics (ADR-003 / MRU-263).
CREATE TABLE IF NOT EXISTS seerr_requests_cache (
    request_id INTEGER PRIMARY KEY,
    request_status TEXT NOT NULL,
    media_status TEXT NOT NULL,
    is_4k INTEGER NOT NULL DEFAULT 0,
    media_type TEXT NOT NULL,
    tmdb_id INTEGER NULL,
    tvdb_id INTEGER NULL,
    rating_key TEXT NULL,
    rating_key_4k TEXT NULL,
    jellyfin_media_id TEXT NULL,
    jellyfin_media_id_4k TEXT NULL,
    media_entity_id INTEGER NULL REFERENCES media_entities(id) ON DELETE SET NULL,
    seerr_user_id INTEGER NULL,
    requester_plex_id TEXT NULL,
    requester_jellyfin_user_id TEXT NULL,
    requester_email TEXT NULL,
    requester_display_name TEXT NULL,
    miru_user_id TEXT NULL REFERENCES users(id) ON DELETE SET NULL,
    miru_account_id TEXT NULL REFERENCES auth_accounts(id) ON DELETE SET NULL,
    requested_at_ms INTEGER NOT NULL,
    available_at_ms INTEGER NULL,
    synced_at_ms INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_seerr_requests_media_entity_id ON seerr_requests_cache(media_entity_id);
CREATE INDEX IF NOT EXISTS idx_seerr_requests_available_at ON seerr_requests_cache(available_at_ms);
CREATE INDEX IF NOT EXISTS idx_seerr_requests_requested_at ON seerr_requests_cache(requested_at_ms);
CREATE INDEX IF NOT EXISTS idx_seerr_requests_miru_user_id ON seerr_requests_cache(miru_user_id);
CREATE INDEX IF NOT EXISTS idx_seerr_requests_miru_account_id ON seerr_requests_cache(miru_account_id);

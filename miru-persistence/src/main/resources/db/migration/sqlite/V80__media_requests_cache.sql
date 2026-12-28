CREATE TABLE IF NOT EXISTS media_requests_cache (
    id TEXT PRIMARY KEY,
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    external_request_id TEXT NOT NULL,
    request_status TEXT NOT NULL,
    media_status TEXT NOT NULL,
    is_4k INTEGER NOT NULL DEFAULT 0,
    media_type TEXT NOT NULL,
    title TEXT,
    year INTEGER,
    seasons_json TEXT NOT NULL DEFAULT '[]',
    tmdb_id INTEGER,
    tvdb_id INTEGER,
    rating_key TEXT,
    rating_key_4k TEXT,
    jellyfin_media_id TEXT,
    jellyfin_media_id_4k TEXT,
    media_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL,
    external_requester_id TEXT,
    miru_user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
    miru_account_id TEXT REFERENCES auth_accounts(id) ON DELETE SET NULL,
    requester_display_name TEXT,
    source_origin TEXT NOT NULL DEFAULT 'unknown',
    mirrored_provider_hint TEXT,
    mirrored_external_id TEXT,
    detail_json TEXT NOT NULL DEFAULT '{}',
    requested_at_ms INTEGER NOT NULL,
    approved_at_ms INTEGER,
    available_at_ms INTEGER,
    updated_at_ms INTEGER,
    synced_at_ms INTEGER NOT NULL,
    UNIQUE (source_type, source_instance_id, external_request_id)
);

CREATE INDEX IF NOT EXISTS idx_media_requests_cache_source
    ON media_requests_cache(source_type, source_instance_id);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_status
    ON media_requests_cache(request_status, requested_at_ms DESC);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_media_entity
    ON media_requests_cache(media_entity_id);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_tmdb
    ON media_requests_cache(media_type, tmdb_id);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_miru_user
    ON media_requests_cache(miru_user_id);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_miru_account
    ON media_requests_cache(miru_account_id);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_server
    ON media_requests_cache(server_id);
CREATE INDEX IF NOT EXISTS idx_media_requests_cache_mirror
    ON media_requests_cache(mirrored_provider_hint, mirrored_external_id);

CREATE TABLE IF NOT EXISTS media_request_source_status (
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    requests_enabled INTEGER NOT NULL DEFAULT 1,
    access_mode TEXT NOT NULL,
    effective_decisions_json TEXT NOT NULL DEFAULT '[]',
    needs_approval_count INTEGER,
    in_progress_count INTEGER,
    failed_count INTEGER,
    done_count INTEGER,
    last_synced_at_ms INTEGER,
    last_error TEXT,
    PRIMARY KEY (source_type, source_instance_id)
);

CREATE INDEX IF NOT EXISTS idx_media_request_source_status_server
    ON media_request_source_status(server_id);

INSERT INTO media_requests_cache (
    id,
    source_type,
    source_instance_id,
    server_id,
    external_request_id,
    request_status,
    media_status,
    is_4k,
    media_type,
    title,
    year,
    seasons_json,
    tmdb_id,
    tvdb_id,
    rating_key,
    rating_key_4k,
    jellyfin_media_id,
    jellyfin_media_id_4k,
    media_entity_id,
    external_requester_id,
    miru_user_id,
    miru_account_id,
    requester_display_name,
    source_origin,
    mirrored_provider_hint,
    mirrored_external_id,
    detail_json,
    requested_at_ms,
    approved_at_ms,
    available_at_ms,
    updated_at_ms,
    synced_at_ms
)
SELECT
    'seerr-' || ei.id || '-' || CAST(r.request_id AS TEXT),
    'seerr',
    ei.id,
    NULL,
    CAST(r.request_id AS TEXT),
    r.request_status,
    r.media_status,
    r.is_4k,
    r.media_type,
    me.title,
    me.year,
    '[]',
    r.tmdb_id,
    r.tvdb_id,
    r.rating_key,
    r.rating_key_4k,
    r.jellyfin_media_id,
    r.jellyfin_media_id_4k,
    r.media_entity_id,
    CASE WHEN r.seerr_user_id IS NOT NULL THEN CAST(r.seerr_user_id AS TEXT) ELSE NULL END,
    r.miru_user_id,
    r.miru_account_id,
    r.requester_display_name,
    'unknown',
    NULL,
    NULL,
    '{}',
    r.requested_at_ms,
    NULL,
    r.available_at_ms,
    NULL,
    r.synced_at_ms
FROM seerr_requests_cache r
JOIN external_integrations ei ON LOWER(ei.integration_type) = 'seerr'
LEFT JOIN media_entities me ON me.id = r.media_entity_id
ON CONFLICT (source_type, source_instance_id, external_request_id) DO NOTHING;

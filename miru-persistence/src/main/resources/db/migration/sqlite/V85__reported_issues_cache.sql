CREATE TABLE IF NOT EXISTS reported_issues_cache (
    id TEXT PRIMARY KEY,
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    external_issue_id TEXT NOT NULL,
    revision TEXT,
    status TEXT NOT NULL,
    category TEXT NOT NULL,
    media_type TEXT NOT NULL,
    title TEXT,
    episode_title TEXT,
    year INTEGER,
    season_number INTEGER,
    episode_number INTEGER,
    tmdb_id INTEGER,
    tvdb_id INTEGER,
    imdb_id TEXT,
    source_content_id TEXT,
    source_series_id TEXT,
    media_entity_id INTEGER REFERENCES media_entities(id) ON DELETE SET NULL,
    miru_user_id TEXT REFERENCES users(id) ON DELETE SET NULL,
    miru_account_id TEXT REFERENCES auth_accounts(id) ON DELETE SET NULL,
    reporter_display_name TEXT,
    report_count INTEGER NOT NULL DEFAULT 1,
    summary_text TEXT,
    resolution_note TEXT,
    mirrored_provider_hint TEXT,
    mirrored_external_id TEXT,
    mirrored_external_url TEXT,
    playback_session_id TEXT,
    detail_json TEXT NOT NULL DEFAULT '{}',
    reported_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    resolved_at_ms INTEGER,
    first_seen_at_ms INTEGER NOT NULL,
    synced_at_ms INTEGER NOT NULL,
    UNIQUE (source_type, source_instance_id, external_issue_id)
);

CREATE INDEX IF NOT EXISTS idx_reported_issues_cache_status_reported
    ON reported_issues_cache(status, reported_at_ms DESC);
CREATE INDEX IF NOT EXISTS idx_reported_issues_cache_entity_status
    ON reported_issues_cache(media_entity_id, status);
CREATE INDEX IF NOT EXISTS idx_reported_issues_cache_source
    ON reported_issues_cache(source_type, source_instance_id);
CREATE INDEX IF NOT EXISTS idx_reported_issues_cache_server
    ON reported_issues_cache(server_id);

CREATE TABLE IF NOT EXISTS reported_issue_source_status (
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    reporting_enabled INTEGER NOT NULL DEFAULT 0,
    access_mode TEXT NOT NULL,
    open_count INTEGER,
    resolved_count INTEGER,
    dismissed_count INTEGER,
    last_synced_at_ms INTEGER,
    last_error TEXT,
    PRIMARY KEY (source_type, source_instance_id)
);

CREATE INDEX IF NOT EXISTS idx_reported_issue_source_status_server
    ON reported_issue_source_status(server_id);

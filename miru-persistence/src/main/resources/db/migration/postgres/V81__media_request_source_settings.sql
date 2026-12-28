CREATE TABLE IF NOT EXISTS media_request_source_settings (
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    sync_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    allow_triage BOOLEAN NOT NULL DEFAULT TRUE,
    show_external_url_to_viewers BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at_ms BIGINT NOT NULL,
    PRIMARY KEY (source_type, source_instance_id)
);

CREATE INDEX IF NOT EXISTS idx_media_request_source_settings_server
    ON media_request_source_settings(server_id);

ALTER TABLE media_request_source_settings
    ADD COLUMN baseline_required INTEGER NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS reported_issue_source_settings (
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    enabled INTEGER NOT NULL DEFAULT 1,
    baseline_required INTEGER NOT NULL DEFAULT 0,
    updated_at_ms INTEGER NOT NULL,
    PRIMARY KEY (source_type, source_instance_id)
);

CREATE INDEX IF NOT EXISTS idx_reported_issue_source_settings_server
    ON reported_issue_source_settings(server_id);

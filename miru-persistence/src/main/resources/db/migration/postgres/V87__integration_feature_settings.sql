ALTER TABLE media_request_source_settings
    ADD COLUMN IF NOT EXISTS baseline_required BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS reported_issue_source_settings (
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    baseline_required BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at_ms BIGINT NOT NULL,
    PRIMARY KEY (source_type, source_instance_id)
);

CREATE INDEX IF NOT EXISTS idx_reported_issue_source_settings_server
    ON reported_issue_source_settings(server_id);

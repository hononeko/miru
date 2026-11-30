ALTER TABLE webhook_targets ADD COLUMN server_scope TEXT NOT NULL DEFAULT 'ALL';

CREATE TABLE webhook_target_servers (
    target_id TEXT NOT NULL REFERENCES webhook_targets (id) ON DELETE CASCADE,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    PRIMARY KEY (target_id, server_id)
);

CREATE INDEX idx_webhook_target_servers_server_id ON webhook_target_servers (server_id);

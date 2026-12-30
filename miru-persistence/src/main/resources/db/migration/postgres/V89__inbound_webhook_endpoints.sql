CREATE TABLE inbound_webhook_endpoints (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(120) NOT NULL,
    classifier_key VARCHAR(32) NOT NULL DEFAULT 'generic',
    source_type VARCHAR(32),
    source_instance_id VARCHAR(128),
    allowed_topics VARCHAR(256) NOT NULL,
    auth_mode VARCHAR(32) NOT NULL CHECK (auth_mode IN ('bearer_token', 'header_token', 'hmac_sha256')),
    auth_header_name VARCHAR(64),
    secret_hash VARCHAR(64),
    encrypted_secret TEXT,
    secret_prefix VARCHAR(16) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    last_received_at_ms BIGINT,
    last_event_label VARCHAR(64),
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL,
    CONSTRAINT chk_inbound_webhook_auth_mode_credentials CHECK (
        (auth_mode = 'bearer_token' AND secret_hash IS NOT NULL AND encrypted_secret IS NULL AND auth_header_name IS NULL)
        OR (auth_mode = 'header_token' AND secret_hash IS NOT NULL AND encrypted_secret IS NULL AND auth_header_name IS NOT NULL)
        OR (auth_mode = 'hmac_sha256' AND encrypted_secret IS NOT NULL AND secret_hash IS NULL AND auth_header_name IS NULL)
    ),
    CONSTRAINT chk_inbound_webhook_atomic_source_binding CHECK (
        (source_type IS NULL AND source_instance_id IS NULL)
        OR (source_type IS NOT NULL AND source_instance_id IS NOT NULL)
    )
);

CREATE INDEX idx_inbound_webhook_endpoints_source
    ON inbound_webhook_endpoints (source_type, source_instance_id);

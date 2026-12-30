CREATE TABLE inbound_webhook_endpoints (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    classifier_key TEXT NOT NULL DEFAULT 'generic',
    source_type TEXT,
    source_instance_id TEXT,
    allowed_topics TEXT NOT NULL,
    auth_mode TEXT NOT NULL CHECK (auth_mode IN ('bearer_token', 'header_token', 'hmac_sha256')),
    auth_header_name TEXT,
    secret_hash TEXT,
    encrypted_secret TEXT,
    secret_prefix TEXT NOT NULL,
    enabled INTEGER NOT NULL DEFAULT 1 CHECK (enabled IN (0, 1)),
    last_received_at_ms INTEGER,
    last_event_label TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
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

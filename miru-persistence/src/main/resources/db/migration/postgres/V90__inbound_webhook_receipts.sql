-- V90: Bounded receipt and rejection log for inbound webhook receiver endpoints (PostgreSQL).
CREATE TABLE inbound_webhook_receipts (
    id VARCHAR(36) PRIMARY KEY,
    endpoint_id VARCHAR(36) NOT NULL REFERENCES inbound_webhook_endpoints(id) ON DELETE CASCADE,
    endpoint_name VARCHAR(120) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('ACCEPTED', 'TEST_PING', 'IGNORED', 'FAILED')),
    http_status INTEGER NOT NULL,
    outcome_code VARCHAR(48) NOT NULL,
    event_label VARCHAR(64),
    triggered_topics VARCHAR(256) NOT NULL DEFAULT '',
    error_message TEXT,
    received_at_ms BIGINT NOT NULL
);

CREATE INDEX idx_inbound_webhook_receipts_received
    ON inbound_webhook_receipts (received_at_ms DESC, id DESC);

CREATE INDEX idx_inbound_webhook_receipts_endpoint_received
    ON inbound_webhook_receipts (endpoint_id, received_at_ms DESC, id DESC);

CREATE INDEX idx_inbound_webhook_receipts_status_received
    ON inbound_webhook_receipts (status, received_at_ms DESC, id DESC);

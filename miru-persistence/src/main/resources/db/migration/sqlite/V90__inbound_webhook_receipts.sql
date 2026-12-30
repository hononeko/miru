-- V90: Bounded receipt and rejection log for inbound webhook receiver endpoints (SQLite).
CREATE TABLE inbound_webhook_receipts (
    id TEXT PRIMARY KEY,
    endpoint_id TEXT NOT NULL REFERENCES inbound_webhook_endpoints(id) ON DELETE CASCADE,
    endpoint_name TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('ACCEPTED', 'TEST_PING', 'IGNORED', 'FAILED')),
    http_status INTEGER NOT NULL,
    outcome_code TEXT NOT NULL,
    event_label TEXT,
    triggered_topics TEXT NOT NULL DEFAULT '',
    error_message TEXT,
    received_at_ms INTEGER NOT NULL
);

CREATE INDEX idx_inbound_webhook_receipts_received
    ON inbound_webhook_receipts (received_at_ms DESC, id DESC);

CREATE INDEX idx_inbound_webhook_receipts_endpoint_received
    ON inbound_webhook_receipts (endpoint_id, received_at_ms DESC, id DESC);

CREATE INDEX idx_inbound_webhook_receipts_status_received
    ON inbound_webhook_receipts (status, received_at_ms DESC, id DESC);

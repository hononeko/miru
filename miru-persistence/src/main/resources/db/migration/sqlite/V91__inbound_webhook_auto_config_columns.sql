-- V91: Add extensible HMAC signature scheme, upstream channel ID, and registered base URL for
-- auto-configured inbound webhook endpoints (SQLite).
ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN hmac_scheme TEXT NOT NULL DEFAULT 'miru_v1';

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN external_webhook_id TEXT;

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN receiver_base_url TEXT;

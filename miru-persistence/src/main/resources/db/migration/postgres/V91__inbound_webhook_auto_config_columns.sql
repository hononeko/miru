-- V91: Add extensible HMAC signature scheme, upstream channel ID, and registered base URL for
-- auto-configured inbound webhook endpoints (PostgreSQL).
ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN hmac_scheme VARCHAR(32) NOT NULL DEFAULT 'miru_v1';

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN external_webhook_id VARCHAR(128);

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN receiver_base_url VARCHAR(512);

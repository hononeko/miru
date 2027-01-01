ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN hmac_scheme TEXT NOT NULL DEFAULT 'miru_v1'
    CHECK (hmac_scheme IN ('miru_v1', 'silo_v1'));

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN external_webhook_id TEXT;

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN receiver_base_url TEXT;

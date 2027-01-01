ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN hmac_scheme VARCHAR(32) NOT NULL DEFAULT 'miru_v1'
    CHECK (hmac_scheme IN ('miru_v1', 'silo_v1'));

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN external_webhook_id VARCHAR(128);

ALTER TABLE inbound_webhook_endpoints
    ADD COLUMN receiver_base_url VARCHAR(512);

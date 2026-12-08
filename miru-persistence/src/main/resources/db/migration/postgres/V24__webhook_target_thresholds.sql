ALTER TABLE webhook_targets ADD COLUMN transcode_sw_only BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE webhook_targets ADD COLUMN bandwidth_threshold_mbps INTEGER NOT NULL DEFAULT 50;
ALTER TABLE webhook_targets ADD COLUMN bandwidth_wan_only BOOLEAN NOT NULL DEFAULT TRUE;

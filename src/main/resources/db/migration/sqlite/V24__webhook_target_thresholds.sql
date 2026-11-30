ALTER TABLE webhook_targets ADD COLUMN transcode_sw_only INTEGER NOT NULL DEFAULT 0;
ALTER TABLE webhook_targets ADD COLUMN bandwidth_threshold_mbps INTEGER NOT NULL DEFAULT 50;
ALTER TABLE webhook_targets ADD COLUMN bandwidth_wan_only INTEGER NOT NULL DEFAULT 1;

-- Per-server runtime setting overrides (nullable; null falls back to global MEDIA_SERVERS_* defaults).
ALTER TABLE media_servers ADD COLUMN poll_interval_seconds INTEGER;
ALTER TABLE media_servers ADD COLUMN websocket_enabled INTEGER;

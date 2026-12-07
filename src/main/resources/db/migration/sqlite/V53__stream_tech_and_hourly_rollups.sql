-- Proposal 4A (MRU-220, MRU-221): Write-through monthly stream-tech and hourly playback rollups.

CREATE TABLE monthly_stream_tech_rollups (
    utc_month INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    device_dim_id INTEGER NOT NULL REFERENCES history_device_dim (id),
    stream_profile_dim_id INTEGER NOT NULL REFERENCES history_stream_profile_dim (id),
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_month, server_id, user_id, device_dim_id, stream_profile_dim_id)
);

CREATE INDEX idx_monthly_stream_tech_rollups_user_month
    ON monthly_stream_tech_rollups (user_id, utc_month);
CREATE INDEX idx_monthly_stream_tech_rollups_server_month
    ON monthly_stream_tech_rollups (server_id, utc_month);

CREATE TABLE hourly_playback_rollups (
    utc_hour INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_hour, server_id, user_id)
);

CREATE INDEX idx_hourly_playback_rollups_user_hour
    ON hourly_playback_rollups (user_id, utc_hour);
CREATE INDEX idx_hourly_playback_rollups_server_hour
    ON hourly_playback_rollups (server_id, utc_hour);

CREATE TABLE server_hourly_playback_rollups (
    utc_hour INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_hour, server_id)
);

CREATE INDEX idx_server_hourly_playback_rollups_server_hour
    ON server_hourly_playback_rollups (server_id, utc_hour);

-- Keep fresh empty databases aligned with STATS_ROLLUP_VERSION = 7 without seeding upgraded databases that have history.
UPDATE stats_rollup_state
SET rollup_version = 7
WHERE id = 1
  AND history_row_count = 0
  AND NOT EXISTS (SELECT 1 FROM playback_history);

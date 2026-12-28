-- MRU-354: Daily decision and media rollups to eliminate multi-day partial-month playback_history scans on rolling 7d/30d windows.

CREATE TABLE daily_decision_rollups (
    utc_day INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    stream_decision TEXT NOT NULL,
    hw_transcode INTEGER NOT NULL DEFAULT 0,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    completed_plays INTEGER NOT NULL DEFAULT 0,
    completion_percent_bp INTEGER NOT NULL DEFAULT 0,
    completion_excluded_plays INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_day, server_id, user_id, stream_decision, hw_transcode)
);

CREATE INDEX idx_daily_decision_rollups_user_day ON daily_decision_rollups (user_id, utc_day);
CREATE INDEX idx_daily_decision_rollups_server_day ON daily_decision_rollups (server_id, utc_day);

CREATE TABLE daily_media_rollups (
    utc_day INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    media_key TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    completed_plays INTEGER NOT NULL DEFAULT 0,
    watch_ratio_bp INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_day, server_id, user_id, media_type, media_key)
);

CREATE INDEX idx_daily_media_rollups_user_day ON daily_media_rollups (user_id, utc_day, media_type);
CREATE INDEX idx_daily_media_rollups_server_day ON daily_media_rollups (server_id, utc_day, media_type);

CREATE TABLE server_daily_media_rollups (
    utc_day INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    media_key TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    completed_plays INTEGER NOT NULL DEFAULT 0,
    watch_ratio_bp INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_day, server_id, media_type, media_key)
);

CREATE INDEX idx_server_daily_media_rollups_server_day
    ON server_daily_media_rollups (server_id, utc_day, media_type);

-- Keep fresh empty databases aligned with STATS_ROLLUP_VERSION = 11 without advancing upgraded databases that have history.
UPDATE stats_rollup_state
SET rollup_version = 11
WHERE id = 1
  AND history_row_count = 0
  AND NOT EXISTS (SELECT 1 FROM playback_history);

-- Pre-aggregated daily and monthly playback rollups for fast cold Overview, User, and Wrapped stats.

CREATE TABLE daily_playback_rollups (
    utc_day INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    stream_decision TEXT NOT NULL,
    hw_transcode INTEGER NOT NULL DEFAULT 0,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    completed_plays INTEGER NOT NULL DEFAULT 0,
    completion_percent_bp INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_day, server_id, user_id, media_type, stream_decision, hw_transcode)
);

CREATE INDEX idx_daily_playback_rollups_user_day ON daily_playback_rollups (user_id, utc_day);
CREATE INDEX idx_daily_playback_rollups_server_day ON daily_playback_rollups (server_id, utc_day);

CREATE TABLE daily_dimension_rollups (
    utc_day INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    library_section_key TEXT NOT NULL DEFAULT '',
    player_platform TEXT NOT NULL,
    client_name TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_day, server_id, user_id, library_section_key, player_platform, client_name)
);

CREATE INDEX idx_daily_dimension_rollups_user_day ON daily_dimension_rollups (user_id, utc_day);
CREATE INDEX idx_daily_dimension_rollups_server_day ON daily_dimension_rollups (server_id, utc_day);

CREATE TABLE monthly_media_rollups (
    utc_month INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    media_key TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_month, server_id, user_id, media_type, media_key)
);

CREATE INDEX idx_monthly_media_rollups_user_month ON monthly_media_rollups (user_id, utc_month, media_type);
CREATE INDEX idx_monthly_media_rollups_server_month ON monthly_media_rollups (server_id, utc_month, media_type);

CREATE TABLE stats_rollup_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    rollup_version INTEGER NOT NULL,
    history_row_count INTEGER NOT NULL DEFAULT 0,
    history_max_stopped_at_ms INTEGER,
    history_sum_watched_sec INTEGER NOT NULL DEFAULT 0,
    history_sum_completion_bp INTEGER NOT NULL DEFAULT 0,
    reconciled_at_ms INTEGER NOT NULL DEFAULT 0
);

-- Seed clean state only when playback_history is empty; existing databases with history trigger startup reconciliation.
INSERT INTO stats_rollup_state (
    id,
    rollup_version,
    history_row_count,
    history_max_stopped_at_ms,
    history_sum_watched_sec,
    history_sum_completion_bp,
    reconciled_at_ms
)
SELECT 1, 1, 0, NULL, 0, 0, 0
WHERE NOT EXISTS (SELECT 1 FROM playback_history);

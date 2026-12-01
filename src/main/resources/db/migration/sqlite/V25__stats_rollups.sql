-- Pre-aggregated daily, monthly, and yearly playback rollups for fast cold Overview, User, and Wrapped stats.

CREATE TABLE daily_playback_rollups (
    utc_day INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_day, server_id, user_id)
);

CREATE INDEX idx_daily_playback_rollups_user_day ON daily_playback_rollups (user_id, utc_day);
CREATE INDEX idx_daily_playback_rollups_server_day ON daily_playback_rollups (server_id, utc_day);

CREATE TABLE monthly_decision_rollups (
    utc_month INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    stream_decision TEXT NOT NULL,
    hw_transcode INTEGER NOT NULL DEFAULT 0,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    completed_plays INTEGER NOT NULL DEFAULT 0,
    completion_percent_bp INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_month, server_id, user_id, stream_decision, hw_transcode)
);

CREATE INDEX idx_monthly_decision_rollups_user_month ON monthly_decision_rollups (user_id, utc_month);
CREATE INDEX idx_monthly_decision_rollups_server_month ON monthly_decision_rollups (server_id, utc_month);

CREATE TABLE monthly_dimension_rollups (
    utc_month INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    dimension_type TEXT NOT NULL,
    dimension_key TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_month, server_id, user_id, dimension_type, dimension_key)
);

CREATE INDEX idx_monthly_dimension_rollups_user_month ON monthly_dimension_rollups (user_id, utc_month, dimension_type);
CREATE INDEX idx_monthly_dimension_rollups_server_month ON monthly_dimension_rollups (server_id, utc_month, dimension_type);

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

CREATE TABLE server_monthly_media_rollups (
    utc_month INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    media_key TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_month, server_id, media_type, media_key)
);

CREATE INDEX idx_server_monthly_media_rollups_server_month
    ON server_monthly_media_rollups (server_id, utc_month, media_type);

CREATE TABLE yearly_media_rollups (
    utc_year INTEGER NOT NULL,
    server_id TEXT NOT NULL REFERENCES media_servers (id) ON DELETE CASCADE,
    media_type TEXT NOT NULL,
    media_key TEXT NOT NULL,
    play_count INTEGER NOT NULL DEFAULT 0,
    watch_duration_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (utc_year, server_id, media_type, media_key)
);

CREATE INDEX idx_yearly_media_rollups_server_year ON yearly_media_rollups (server_id, utc_year, media_type);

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

CREATE TABLE personal_highlights_snapshots (
    viewer_scope_key TEXT NOT NULL,
    window_key TEXT NOT NULL,
    time_zone_id TEXT NOT NULL,
    detector_version INTEGER NOT NULL,
    payload_json TEXT NOT NULL,
    computed_at_ms INTEGER NOT NULL,
    source_play_count INTEGER NOT NULL,
    source_max_stopped_at_ms INTEGER,
    PRIMARY KEY (viewer_scope_key, window_key, time_zone_id)
);

CREATE INDEX idx_personal_highlights_snapshots_computed
    ON personal_highlights_snapshots(computed_at_ms);

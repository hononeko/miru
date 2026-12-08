CREATE TABLE wrapped_insights_snapshots (
    viewer_scope_key TEXT NOT NULL,
    utc_year INT NOT NULL,
    time_zone_id TEXT NOT NULL,
    detector_version INT NOT NULL,
    payload_json TEXT NOT NULL,
    computed_at_ms BIGINT NOT NULL,
    source_play_count BIGINT NOT NULL,
    source_max_stopped_at_ms BIGINT,
    PRIMARY KEY (viewer_scope_key, utc_year, time_zone_id)
);

CREATE INDEX idx_wrapped_snapshots_year_computed
    ON wrapped_insights_snapshots(utc_year, computed_at_ms);

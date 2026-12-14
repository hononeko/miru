CREATE TABLE IF NOT EXISTS installations (
    installation_id TEXT PRIMARY KEY,
    version TEXT NOT NULL,
    first_seen_day TEXT NOT NULL, -- YYYY-MM-DD (UTC)
    last_seen_day TEXT NOT NULL,  -- YYYY-MM-DD (UTC)
    updated_at INTEGER NOT NULL   -- epoch seconds
);

CREATE INDEX IF NOT EXISTS idx_installations_last_seen
    ON installations(last_seen_day, version);

CREATE TABLE IF NOT EXISTS daily_version_snapshots (
    day TEXT NOT NULL,            -- YYYY-MM-DD (UTC)
    version TEXT NOT NULL,
    active_1d INTEGER NOT NULL,
    active_7d INTEGER NOT NULL,
    active_30d INTEGER NOT NULL,
    PRIMARY KEY (day, version)
);

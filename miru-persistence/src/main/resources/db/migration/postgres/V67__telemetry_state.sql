-- Singleton anonymous version telemetry state (MRU-257).
CREATE TABLE IF NOT EXISTS telemetry_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    installation_id TEXT NOT NULL,
    last_sent_at_ms BIGINT NULL,
    last_sent_version TEXT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL
);

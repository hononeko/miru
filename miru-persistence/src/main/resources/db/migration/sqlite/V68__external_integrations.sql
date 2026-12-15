-- Shared external API integration connections (ADR-003 / MRU-262).
CREATE TABLE IF NOT EXISTS external_integrations (
    id TEXT PRIMARY KEY,
    integration_type TEXT NOT NULL UNIQUE,
    base_url TEXT NOT NULL,
    encrypted_secret TEXT NULL,
    config_json TEXT NOT NULL DEFAULT '{}',
    enabled INTEGER NOT NULL DEFAULT 1,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

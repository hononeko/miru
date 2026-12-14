-- Singleton UI-managed S3 off-site backup target configuration (MRU-255).
CREATE TABLE IF NOT EXISTS backup_s3_config (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    enabled BOOLEAN NOT NULL DEFAULT FALSE,
    endpoint TEXT NOT NULL,
    region TEXT NOT NULL,
    bucket TEXT NOT NULL,
    prefix TEXT NOT NULL,
    force_path_style BOOLEAN NOT NULL DEFAULT FALSE,
    storage_mode TEXT NOT NULL,
    client_encryption BOOLEAN NOT NULL DEFAULT FALSE,
    encrypted_access_key_id TEXT NOT NULL,
    encrypted_secret_access_key TEXT NOT NULL,
    retention_count INTEGER NULL,
    retention_days INTEGER NULL,
    updated_at_ms BIGINT NOT NULL
);

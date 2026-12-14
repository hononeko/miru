-- Singleton UI-managed S3 off-site backup target configuration (MRU-255).
CREATE TABLE IF NOT EXISTS backup_s3_config (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    enabled INTEGER NOT NULL DEFAULT 0,
    endpoint TEXT NOT NULL,
    region TEXT NOT NULL,
    bucket TEXT NOT NULL,
    prefix TEXT NOT NULL,
    force_path_style INTEGER NOT NULL DEFAULT 0,
    storage_mode TEXT NOT NULL,
    client_encryption INTEGER NOT NULL DEFAULT 0,
    encrypted_access_key_id TEXT NOT NULL,
    encrypted_secret_access_key TEXT NOT NULL,
    retention_count INTEGER NULL,
    retention_days INTEGER NULL,
    updated_at_ms INTEGER NOT NULL
);

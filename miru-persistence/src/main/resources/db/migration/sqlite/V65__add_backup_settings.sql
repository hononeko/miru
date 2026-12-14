-- Singleton runtime retention override table for automatic SQLite backups (MRU-254).
CREATE TABLE IF NOT EXISTS backup_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    retention_count INTEGER NULL,
    retention_days INTEGER NULL,
    updated_at_ms INTEGER NOT NULL
);

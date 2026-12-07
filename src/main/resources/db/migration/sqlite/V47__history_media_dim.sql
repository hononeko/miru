-- Star Schema Slice 2: Extract immutable, server-scoped media metadata dimension
-- from playback_history with nullable FK for rolling-update expand/contract safety.
CREATE TABLE IF NOT EXISTS history_media_dim (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    server_id TEXT NOT NULL REFERENCES media_servers(id) ON DELETE CASCADE,
    fingerprint TEXT NOT NULL UNIQUE,
    rating_key TEXT NOT NULL,
    media_type TEXT NOT NULL,
    title TEXT NOT NULL,
    parent_title TEXT,
    grandparent_title TEXT,
    parent_index INTEGER,
    media_index INTEGER,
    year INTEGER,
    thumb_path TEXT,
    library_section_key TEXT,
    duration_ms INTEGER NOT NULL
);

ALTER TABLE playback_history ADD COLUMN media_dim_id INTEGER REFERENCES history_media_dim(id) ON DELETE CASCADE;

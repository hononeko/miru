-- MRU-246: Per-server excluded libraries (excluded from sync, live monitoring, and library analytics).

CREATE TABLE IF NOT EXISTS server_excluded_libraries (
    server_id TEXT NOT NULL REFERENCES media_servers(id) ON DELETE CASCADE,
    section_key TEXT NOT NULL,
    excluded_at_ms INTEGER NOT NULL,
    PRIMARY KEY (server_id, section_key)
);

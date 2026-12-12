-- V62: Opt-in Cross-Server Library Bundles (PostgreSQL)
-- Groups overlapping library sections across distinct media servers (e.g. Plex + Jellyfin + Silo
-- backed by the same storage) so Miru can compute deduplicated storage, ROI, hygiene, and recent items.

CREATE TABLE IF NOT EXISTS library_bundles (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    section_type TEXT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS library_bundle_members (
    bundle_id TEXT NOT NULL REFERENCES library_bundles(id) ON DELETE CASCADE,
    server_id TEXT NOT NULL REFERENCES media_servers(id) ON DELETE CASCADE,
    section_key TEXT NOT NULL,
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (server_id, section_key)
);

CREATE INDEX IF NOT EXISTS idx_library_bundle_members_bundle
    ON library_bundle_members (bundle_id, server_id, section_key);

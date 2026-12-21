-- Expand-safe partial index accelerating sparse-native play counts and upgrade candidate scans (ADR-005).
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_sparse_native
    ON playback_history (server_id, stopped_at_ms DESC)
    WHERE external_import_key LIKE 'plex-native:%' OR external_import_key LIKE 'jellyfin-native:%';

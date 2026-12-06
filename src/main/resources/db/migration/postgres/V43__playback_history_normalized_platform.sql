-- Expand migration: persist normalized platform key for SQL-level history platform filtering.
ALTER TABLE playback_history ADD COLUMN IF NOT EXISTS normalized_platform TEXT;

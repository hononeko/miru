-- Add completion count and watch-ratio basis points to media rollup tables for completion-weighted ranking.

ALTER TABLE monthly_media_rollups ADD COLUMN completed_plays INTEGER NOT NULL DEFAULT 0;
ALTER TABLE monthly_media_rollups ADD COLUMN watch_ratio_bp INTEGER NOT NULL DEFAULT 0;

ALTER TABLE server_monthly_media_rollups ADD COLUMN completed_plays INTEGER NOT NULL DEFAULT 0;
ALTER TABLE server_monthly_media_rollups ADD COLUMN watch_ratio_bp INTEGER NOT NULL DEFAULT 0;

ALTER TABLE yearly_media_rollups ADD COLUMN completed_plays INTEGER NOT NULL DEFAULT 0;
ALTER TABLE yearly_media_rollups ADD COLUMN watch_ratio_bp INTEGER NOT NULL DEFAULT 0;

-- Keep fresh empty databases aligned with STATS_ROLLUP_VERSION = 3 without seeding upgraded databases that have history.
UPDATE stats_rollup_state
SET rollup_version = 3
WHERE id = 1
  AND history_row_count = 0
  AND NOT EXISTS (SELECT 1 FROM playback_history);

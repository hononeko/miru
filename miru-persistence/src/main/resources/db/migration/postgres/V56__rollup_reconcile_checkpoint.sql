-- Proposal 5 (MRU-229): Checkpoint and enrichment_version columns on stats_rollup_state
-- for chunked, crash-resumable rollup reconciliation and background maintenance.
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_target_version INTEGER;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_cursor_stopped_at_ms BIGINT;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_cursor_id TEXT;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_processed_rows BIGINT NOT NULL DEFAULT 0;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_max_stopped_at_ms BIGINT;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_sum_watched_sec BIGINT NOT NULL DEFAULT 0;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS rebuild_sum_completion_bp BIGINT NOT NULL DEFAULT 0;
ALTER TABLE stats_rollup_state ADD COLUMN IF NOT EXISTS enrichment_version INTEGER NOT NULL DEFAULT 1;

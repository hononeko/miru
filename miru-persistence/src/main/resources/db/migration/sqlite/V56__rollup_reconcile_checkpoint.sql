-- Proposal 5 (MRU-229): Checkpoint and enrichment_version columns on stats_rollup_state
-- for chunked, crash-resumable rollup reconciliation and background maintenance.
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_target_version INTEGER;
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_cursor_stopped_at_ms INTEGER;
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_cursor_id TEXT;
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_processed_rows INTEGER NOT NULL DEFAULT 0;
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_max_stopped_at_ms INTEGER;
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_sum_watched_sec INTEGER NOT NULL DEFAULT 0;
ALTER TABLE stats_rollup_state ADD COLUMN rebuild_sum_completion_bp INTEGER NOT NULL DEFAULT 0;
ALTER TABLE stats_rollup_state ADD COLUMN enrichment_version INTEGER NOT NULL DEFAULT 1;

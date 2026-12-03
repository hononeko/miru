-- Partial index for fast transcode root-cause filtering on playback_history.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_primary_transcode_cause
    ON playback_history (primary_transcode_cause, stopped_at_ms DESC)
    WHERE primary_transcode_cause IS NOT NULL;

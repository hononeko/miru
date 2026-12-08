ALTER TABLE playback_history ADD COLUMN live_session_key TEXT;
CREATE UNIQUE INDEX idx_playback_history_live_play
    ON playback_history (server_id, live_session_key, rating_key, started_at_ms)
    WHERE live_session_key IS NOT NULL;

ALTER TABLE stream_termination_audit ADD COLUMN idempotency_key TEXT;
CREATE UNIQUE INDEX idx_stream_termination_audit_idempotency
    ON stream_termination_audit (idempotency_key)
    WHERE idempotency_key IS NOT NULL;

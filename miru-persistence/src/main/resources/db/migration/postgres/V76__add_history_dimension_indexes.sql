-- Accelerate history_device_dim and history_stream_profile_dim lookup predicates (MRU-299).
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_device_dim_machine_id
    ON history_device_dim (player_machine_id);

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_device_dim_normalized_platform
    ON history_device_dim (LOWER(normalized_platform));

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_stream_profile_dim_decision
    ON history_stream_profile_dim (stream_decision);

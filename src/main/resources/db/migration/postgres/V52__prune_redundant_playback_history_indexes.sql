-- Prune superseded secondary indexes on playback_history (MRU-224):
--   - idx_playback_history_stopped_rewatch: superseded by idx_playback_history_watched_rewatch (rewatch Stage 1)
--     and idx_playback_history_stopped_dims (heatmap/clients/transcode-causes/partial-day analytics).
--   - idx_playback_history_user_stopped_rewatch: superseded by idx_playback_history_user_watched_rewatch
--     and idx_playback_history_user_stopped.
--   - idx_playback_history_rating_stopped_id: superseded by history_media_dim (idx_history_media_dim_rating_key)
--     joined via idx_playback_history_media_stopped and idx_playback_history_server_rating_stopped.
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_rewatch;
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_user_stopped_rewatch;
DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_rating_stopped_id;

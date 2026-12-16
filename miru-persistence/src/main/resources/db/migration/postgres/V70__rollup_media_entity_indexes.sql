-- Partial concurrent indexes on rollup media_entity_id columns to avoid full table scans during Canonical Media Graph merges.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_monthly_media_rollups_entity
    ON monthly_media_rollups (media_entity_id)
    WHERE media_entity_id IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_server_monthly_media_rollups_entity
    ON server_monthly_media_rollups (media_entity_id)
    WHERE media_entity_id IS NOT NULL;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_yearly_media_rollups_entity
    ON yearly_media_rollups (media_entity_id)
    WHERE media_entity_id IS NOT NULL;

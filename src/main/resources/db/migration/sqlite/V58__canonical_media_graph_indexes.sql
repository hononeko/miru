-- Proposal 3 (MRU-230): Partial indexes linking history_media_dim and media_items_cache to the Canonical Media Graph.
CREATE INDEX IF NOT EXISTS idx_history_media_dim_entity
    ON history_media_dim (media_entity_id)
    WHERE media_entity_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_media_items_cache_provider_guid
    ON media_items_cache (media_type, provider_guid)
    WHERE provider_guid IS NOT NULL;

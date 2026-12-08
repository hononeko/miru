-- Proposal 4A (MRU-222): Partial track-key lookup index on history_media_dim for rolled-up top music metadata resolution.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_history_media_dim_track_key
    ON history_media_dim (LOWER(TRIM(COALESCE(grandparent_title, ''))), LOWER(TRIM(title)))
    WHERE LOWER(media_type) = 'track';

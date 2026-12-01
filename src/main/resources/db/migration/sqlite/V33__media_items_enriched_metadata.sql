ALTER TABLE media_items_cache ADD COLUMN genres_json TEXT;
ALTER TABLE media_items_cache ADD COLUMN directors_json TEXT;
ALTER TABLE media_items_cache ADD COLUMN cast_json TEXT;
ALTER TABLE media_items_cache ADD COLUMN studio TEXT;
ALTER TABLE media_items_cache ADD COLUMN metadata_synced_at_ms INTEGER;

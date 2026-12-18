-- Persist all external provider GUIDs (TMDB/TVDB/IMDb) for episode/track grandparents so
-- Canonical Media Graph indexing and incremental sync preserve secondary show/artist GUIDs.
ALTER TABLE media_items_cache ADD COLUMN IF NOT EXISTS grandparent_external_guids_json TEXT;

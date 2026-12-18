-- Persist all external provider GUIDs (TMDB/TVDB/IMDb) for episode/track grandparents so
-- Canonical Media Graph indexing and incremental sync preserve secondary show/artist GUIDs.
ALTER TABLE media_items_cache ADD COLUMN grandparent_external_guids_json TEXT;

-- Mark previously-cached TV episodes that lack show-level genres and studio as needing
-- a one-time metadata enrichment pass now that LibraryStatsCollector propagates show
-- genres, studio, and cast onto episode cache rows.
UPDATE media_items_cache
SET metadata_synced_at_ms = NULL
WHERE LOWER(media_type) = 'episode'
  AND genres_json IS NULL
  AND studio IS NULL
  AND metadata_synced_at_ms IS NOT NULL;

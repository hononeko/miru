-- Persist season/disc (parent_index) and episode/track (media_index) numbers in media_items_cache
-- so synced leaf enumeration (e.g. GET /api/v1/media/{ratingKey}/children?allLeaves=true on Silo)
-- can return ordered episodes/tracks with their season and episode numbers.
ALTER TABLE media_items_cache ADD COLUMN IF NOT EXISTS parent_index INTEGER;
ALTER TABLE media_items_cache ADD COLUMN IF NOT EXISTS media_index INTEGER;

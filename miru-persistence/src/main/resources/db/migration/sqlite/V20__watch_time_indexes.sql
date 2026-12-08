-- Tautulli/Seerr item watch-time queries resolve a show or artist's cached children and check same-title ambiguity
-- without scanning media_items_cache.
CREATE INDEX idx_media_items_cache_server_grandparent_key
    ON media_items_cache (server_id, grandparent_rating_key, rating_key);

CREATE INDEX idx_media_items_cache_server_grandparent_title
    ON media_items_cache (server_id, grandparent_title, section_key, grandparent_rating_key);

-- Show/artist watch-time queries also match plays whose episodes are no longer in the library cache.
CREATE INDEX idx_playback_history_server_grandparent_title
    ON playback_history (server_id, grandparent_title);

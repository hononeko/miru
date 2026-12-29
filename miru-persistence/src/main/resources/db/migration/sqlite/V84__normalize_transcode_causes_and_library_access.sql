-- MRU-353: Normalize history_stream_profile_dim.transcode_causes and
-- user_library_access.section_keys_json into indexed child tables, and add a
-- trigger-maintained media_items_cache.has_enriched_metadata flag.
-- Expand/contract: legacy columns remain populated for rolling-update safety.

CREATE TABLE IF NOT EXISTS history_stream_profile_causes (
    profile_id INTEGER NOT NULL REFERENCES history_stream_profile_dim (id) ON DELETE CASCADE,
    cause_code TEXT NOT NULL,
    PRIMARY KEY (profile_id, cause_code)
);

CREATE INDEX IF NOT EXISTS idx_history_stream_profile_causes_code_profile
    ON history_stream_profile_causes (cause_code, profile_id);

WITH RECURSIVE split(profile_id, part, rest) AS (
    SELECT
        id,
        '',
        transcode_causes || ','
    FROM history_stream_profile_dim
    WHERE transcode_causes IS NOT NULL
      AND TRIM(transcode_causes, ' ' || CHAR(9) || CHAR(10) || CHAR(13)) <> ''
    UNION ALL
    SELECT
        profile_id,
        LOWER(TRIM(SUBSTR(rest, 1, INSTR(rest, ',') - 1), ' ' || CHAR(9) || CHAR(10) || CHAR(13))),
        SUBSTR(rest, INSTR(rest, ',') + 1)
    FROM split
    WHERE rest <> ''
)
INSERT OR IGNORE INTO history_stream_profile_causes (profile_id, cause_code)
SELECT DISTINCT profile_id, part
FROM split
WHERE part <> '';

CREATE TABLE IF NOT EXISTS user_library_access_sections (
    server_id TEXT NOT NULL,
    external_user_id TEXT NOT NULL,
    section_key TEXT NOT NULL,
    PRIMARY KEY (server_id, external_user_id, section_key),
    FOREIGN KEY (server_id, external_user_id)
        REFERENCES user_library_access (server_id, external_user_id)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_user_library_access_sections_server_section
    ON user_library_access_sections (server_id, section_key);

INSERT OR IGNORE INTO user_library_access_sections (server_id, external_user_id, section_key)
SELECT DISTINCT
    u.server_id,
    u.external_user_id,
    TRIM(CAST(j.value AS TEXT), ' ' || CHAR(9) || CHAR(10) || CHAR(13)) AS section_key
FROM user_library_access u
JOIN json_each(
    CASE
        WHEN u.all_libraries = 0
         AND u.section_keys_json IS NOT NULL
         AND CASE WHEN json_valid(u.section_keys_json) THEN json_type(u.section_keys_json) ELSE NULL END = 'array'
        THEN u.section_keys_json
        ELSE '[]'
    END
) j
WHERE u.all_libraries = 0
  AND j.type = 'text'
  AND TRIM(CAST(j.value AS TEXT), ' ' || CHAR(9) || CHAR(10) || CHAR(13)) <> '';

ALTER TABLE media_items_cache ADD COLUMN has_enriched_metadata INTEGER NOT NULL DEFAULT 0;

UPDATE media_items_cache
SET has_enriched_metadata = 1
WHERE COALESCE(TRIM(genres_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
   OR COALESCE(TRIM(directors_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
   OR COALESCE(TRIM(cast_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
   OR COALESCE(TRIM(studio, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') <> '';

CREATE TRIGGER IF NOT EXISTS trg_media_items_cache_has_enriched_insert
AFTER INSERT ON media_items_cache
WHEN NEW.has_enriched_metadata IS NOT (
    CASE
        WHEN COALESCE(TRIM(NEW.genres_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.directors_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.cast_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.studio, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') <> ''
        THEN 1
        ELSE 0
    END
)
BEGIN
    UPDATE media_items_cache
    SET has_enriched_metadata = CASE
        WHEN COALESCE(TRIM(NEW.genres_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.directors_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.cast_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.studio, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') <> ''
        THEN 1
        ELSE 0
    END
    WHERE server_id = NEW.server_id AND rating_key = NEW.rating_key;
END;

CREATE TRIGGER IF NOT EXISTS trg_media_items_cache_has_enriched_update
AFTER UPDATE OF genres_json, directors_json, cast_json, studio, has_enriched_metadata ON media_items_cache
WHEN NEW.has_enriched_metadata IS NOT (
    CASE
        WHEN COALESCE(TRIM(NEW.genres_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.directors_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.cast_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.studio, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') <> ''
        THEN 1
        ELSE 0
    END
)
BEGIN
    UPDATE media_items_cache
    SET has_enriched_metadata = CASE
        WHEN COALESCE(TRIM(NEW.genres_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.directors_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.cast_json, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') NOT IN ('', '[]')
          OR COALESCE(TRIM(NEW.studio, ' ' || CHAR(9) || CHAR(10) || CHAR(13)), '') <> ''
        THEN 1
        ELSE 0
    END
    WHERE server_id = NEW.server_id AND rating_key = NEW.rating_key;
END;

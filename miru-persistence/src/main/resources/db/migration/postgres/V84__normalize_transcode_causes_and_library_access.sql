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

INSERT INTO history_stream_profile_causes (profile_id, cause_code)
SELECT DISTINCT
    p.id,
    LOWER(BTRIM(elem.code, E' \t\r\n')) AS cause_code
FROM history_stream_profile_dim p
CROSS JOIN LATERAL regexp_split_to_table(p.transcode_causes, ',') AS elem(code)
WHERE p.transcode_causes IS NOT NULL
  AND BTRIM(p.transcode_causes, E' \t\r\n') <> ''
  AND BTRIM(elem.code, E' \t\r\n') <> ''
ON CONFLICT (profile_id, cause_code) DO NOTHING;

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

DO $$
DECLARE
    rec RECORD;
    parsed JSONB;
BEGIN
    FOR rec IN
        SELECT server_id, external_user_id, section_keys_json
        FROM user_library_access
        WHERE all_libraries = FALSE
          AND section_keys_json IS NOT NULL
          AND BTRIM(section_keys_json, E' \t\r\n') <> ''
          AND BTRIM(section_keys_json, E' \t\r\n') <> '[]'
    LOOP
        BEGIN
            parsed := rec.section_keys_json::jsonb;
        EXCEPTION WHEN data_exception THEN
            CONTINUE;
        END;
        IF jsonb_typeof(parsed) <> 'array' THEN
            CONTINUE;
        END IF;
        INSERT INTO user_library_access_sections (server_id, external_user_id, section_key)
        SELECT DISTINCT
            rec.server_id,
            rec.external_user_id,
            BTRIM(elem.val #>> '{}', E' \t\r\n')
        FROM jsonb_array_elements(parsed) AS elem(val)
        WHERE jsonb_typeof(elem.val) = 'string'
          AND BTRIM(elem.val #>> '{}', E' \t\r\n') <> ''
        ON CONFLICT (server_id, external_user_id, section_key) DO NOTHING;
    END LOOP;
END $$;

ALTER TABLE media_items_cache ADD COLUMN IF NOT EXISTS has_enriched_metadata BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE media_items_cache
SET has_enriched_metadata = TRUE
WHERE has_enriched_metadata = FALSE
  AND (
      COALESCE(BTRIM(genres_json, E' \t\r\n'), '') NOT IN ('', '[]')
      OR COALESCE(BTRIM(directors_json, E' \t\r\n'), '') NOT IN ('', '[]')
      OR COALESCE(BTRIM(cast_json, E' \t\r\n'), '') NOT IN ('', '[]')
      OR COALESCE(BTRIM(studio, E' \t\r\n'), '') <> ''
  );

CREATE OR REPLACE FUNCTION sync_media_items_cache_has_enriched_metadata()
RETURNS TRIGGER AS $$
BEGIN
    NEW.has_enriched_metadata := (
        COALESCE(BTRIM(NEW.genres_json, E' \t\r\n'), '') NOT IN ('', '[]')
        OR COALESCE(BTRIM(NEW.directors_json, E' \t\r\n'), '') NOT IN ('', '[]')
        OR COALESCE(BTRIM(NEW.cast_json, E' \t\r\n'), '') NOT IN ('', '[]')
        OR COALESCE(BTRIM(NEW.studio, E' \t\r\n'), '') <> ''
    );
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_media_items_cache_has_enriched_metadata ON media_items_cache;
CREATE TRIGGER trg_media_items_cache_has_enriched_metadata
    BEFORE INSERT OR UPDATE OF genres_json, directors_json, cast_json, studio, has_enriched_metadata
    ON media_items_cache
    FOR EACH ROW
    EXECUTE FUNCTION sync_media_items_cache_has_enriched_metadata();

-- Proposal 6 (MRU-223): pg_trgm GIN index on history_media_dim for sub-millisecond
-- case-insensitive substring search across title, parent_title, and grandparent_title.
-- Gracefully skips index creation on managed PostgreSQL instances where pg_trgm cannot be enabled.
DO $$
DECLARE
    trgm_schema text;
BEGIN
    BEGIN
        CREATE EXTENSION IF NOT EXISTS pg_trgm;
    EXCEPTION
        WHEN insufficient_privilege OR undefined_file OR feature_not_supported THEN
            RAISE NOTICE 'pg_trgm extension unavailable; skipping trigram search index on history_media_dim';
    END;

    SELECT n.nspname INTO trgm_schema
    FROM pg_extension e
    JOIN pg_namespace n ON n.oid = e.extnamespace
    WHERE e.extname = 'pg_trgm';

    IF trgm_schema IS NOT NULL THEN
        EXECUTE format(
            'CREATE INDEX IF NOT EXISTS idx_history_media_dim_search_trgm ' ||
            'ON history_media_dim USING gin (' ||
            'LOWER(title) %1$I.gin_trgm_ops, ' ||
            'LOWER(parent_title) %1$I.gin_trgm_ops, ' ||
            'LOWER(grandparent_title) %1$I.gin_trgm_ops)',
            trgm_schema
        );
    END IF;
END
$$;

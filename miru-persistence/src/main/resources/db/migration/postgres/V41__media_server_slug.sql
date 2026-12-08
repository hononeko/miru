ALTER TABLE media_servers ADD COLUMN slug TEXT;

DO $$
DECLARE
    rec RECORD;
    name_slug TEXT;
    type_slug TEXT;
    base_slug TEXT;
    candidate TEXT;
    suffix INTEGER;
    suffix_str TEXT;
BEGIN
    FOR rec IN
        SELECT id, name, server_type
        FROM media_servers
        ORDER BY created_at_ms ASC, id ASC
    LOOP
        name_slug := rtrim(left(btrim(regexp_replace(lower(COALESCE(rec.name, '')), '[^a-z0-9]+', '-', 'g'), '-'), 63), '-');
        type_slug := rtrim(left(btrim(regexp_replace(lower(COALESCE(rec.server_type, '')), '[^a-z0-9]+', '-', 'g'), '-'), 63), '-');

        IF name_slug <> '' THEN
            base_slug := name_slug;
        ELSIF type_slug <> '' THEN
            base_slug := type_slug;
        ELSE
            base_slug := 'server';
        END IF;

        IF base_slug IN ('api', 'healthz', 'readyz', 'tautulli', 'admin', 'all', 'default', 'info') THEN
            base_slug := base_slug || '-server';
        END IF;

        candidate := base_slug;
        suffix := 2;
        WHILE EXISTS (SELECT 1 FROM media_servers WHERE slug = candidate) LOOP
            suffix_str := '-' || suffix::text;
            candidate := rtrim(left(base_slug, 63 - length(suffix_str)), '-') || suffix_str;
            suffix := suffix + 1;
        END LOOP;

        UPDATE media_servers SET slug = candidate WHERE id = rec.id;
    END LOOP;
END $$;

ALTER TABLE media_servers ALTER COLUMN slug SET NOT NULL;

CREATE UNIQUE INDEX idx_media_servers_slug ON media_servers (slug);

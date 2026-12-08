ALTER TABLE media_servers ADD COLUMN slug TEXT NOT NULL DEFAULT '';

WITH RECURSIVE
    name_clean(id, src, pos, acc) AS (
        SELECT id, lower(COALESCE(name, '')), 1, ''
        FROM media_servers
        UNION ALL
        SELECT
            id,
            src,
            pos + 1,
            CASE
                WHEN substr(src, pos, 1) GLOB '[a-z0-9]' THEN acc || substr(src, pos, 1)
                WHEN length(acc) > 0 AND substr(acc, length(acc), 1) != '-' THEN acc || '-'
                ELSE acc
            END
        FROM name_clean
        WHERE pos <= length(src) AND length(acc) < 64
    ),
    name_slugs AS (
        SELECT
            id,
            rtrim(substr(rtrim(acc, '-'), 1, 63), '-') AS slug
        FROM name_clean
        WHERE pos = length(src) + 1 OR length(acc) >= 64
    ),
    type_clean(id, src, pos, acc) AS (
        SELECT id, lower(COALESCE(server_type, '')), 1, ''
        FROM media_servers
        UNION ALL
        SELECT
            id,
            src,
            pos + 1,
            CASE
                WHEN substr(src, pos, 1) GLOB '[a-z0-9]' THEN acc || substr(src, pos, 1)
                WHEN length(acc) > 0 AND substr(acc, length(acc), 1) != '-' THEN acc || '-'
                ELSE acc
            END
        FROM type_clean
        WHERE pos <= length(src) AND length(acc) < 64
    ),
    type_slugs AS (
        SELECT
            id,
            rtrim(substr(rtrim(acc, '-'), 1, 63), '-') AS slug
        FROM type_clean
        WHERE pos = length(src) + 1 OR length(acc) >= 64
    ),
    raw_bases AS (
        SELECT
            ms.id,
            ms.created_at_ms,
            CASE
                WHEN COALESCE(ns.slug, '') != '' THEN ns.slug
                WHEN COALESCE(ts.slug, '') != '' THEN ts.slug
                ELSE 'server'
            END AS raw_base
        FROM media_servers ms
        LEFT JOIN name_slugs ns ON ns.id = ms.id
        LEFT JOIN type_slugs ts ON ts.id = ms.id
    ),
    ordered AS (
        SELECT
            ROW_NUMBER() OVER (ORDER BY created_at_ms ASC, id ASC) AS seq,
            id,
            CASE
                WHEN raw_base IN ('api', 'healthz', 'readyz', 'tautulli', 'admin', 'all', 'default', 'info')
                    THEN raw_base || '-server'
                ELSE raw_base
            END AS base_slug
        FROM raw_bases
    ),
    assigned(seq, id, base_slug, suffix, candidate, used, accepted) AS (
        SELECT seq, id, base_slug, 1, base_slug, ',', 0
        FROM ordered
        WHERE seq = 1
        UNION ALL
        SELECT
            a.seq,
            a.id,
            a.base_slug,
            CASE
                WHEN instr(a.used, ',' || a.candidate || ',') > 0 THEN a.suffix + 1
                ELSE a.suffix
            END,
            CASE
                WHEN instr(a.used, ',' || a.candidate || ',') > 0 THEN
                    rtrim(substr(a.base_slug, 1, 63 - length('-' || (a.suffix + 1))), '-') || '-' || (a.suffix + 1)
                ELSE a.candidate
            END,
            CASE
                WHEN instr(a.used, ',' || a.candidate || ',') > 0 THEN a.used
                ELSE a.used || a.candidate || ','
            END,
            CASE
                WHEN instr(a.used, ',' || a.candidate || ',') > 0 THEN 0
                ELSE 1
            END
        FROM assigned a
        WHERE a.accepted = 0
        UNION ALL
        SELECT
            o.seq,
            o.id,
            o.base_slug,
            1,
            o.base_slug,
            a.used,
            0
        FROM assigned a
        JOIN ordered o ON o.seq = a.seq + 1
        WHERE a.accepted = 1
    ),
    final_slugs AS (
        SELECT id, candidate AS slug
        FROM assigned
        WHERE accepted = 1
    )
UPDATE media_servers
SET slug = (SELECT slug FROM final_slugs WHERE final_slugs.id = media_servers.id);

CREATE UNIQUE INDEX idx_media_servers_slug ON media_servers (slug);

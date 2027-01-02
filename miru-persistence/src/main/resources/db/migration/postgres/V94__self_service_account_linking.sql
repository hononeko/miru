-- V94: Opt-in self-service media account linking schema & non-destructive backfill (PostgreSQL).

ALTER TABLE media_servers ADD COLUMN allow_self_linking BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE auth_accounts ADD COLUMN self_link_locked BOOLEAN NOT NULL DEFAULT FALSE;

ALTER TABLE auth_account_media_users ADD COLUMN link_source TEXT NOT NULL DEFAULT 'ADMIN_MANUAL';
ALTER TABLE auth_account_media_users ADD COLUMN server_id TEXT;

UPDATE auth_account_media_users
SET link_source = 'AUTO_EMAIL'
WHERE account_id IN (
    SELECT id FROM auth_accounts WHERE media_user_link_mode = 'AUTO'
);

-- Non-destructive backfill: populate server_id only on the earliest link per (account_id, users.server_id)
-- ordered by (created_at_ms ASC, media_user_id ASC), keeping legacy same-server duplicates NULL so V95's
-- partial unique index never fails or drops existing links.
UPDATE auth_account_media_users
SET server_id = (
    SELECT u.server_id
    FROM users u
    WHERE u.id = auth_account_media_users.media_user_id
)
WHERE NOT EXISTS (
    SELECT 1
    FROM auth_account_media_users earlier
    INNER JOIN users u_earlier ON u_earlier.id = earlier.media_user_id
    INNER JOIN users u_cur ON u_cur.id = auth_account_media_users.media_user_id
    WHERE earlier.account_id = auth_account_media_users.account_id
      AND u_earlier.server_id = u_cur.server_id
      AND (
          earlier.created_at_ms < auth_account_media_users.created_at_ms
          OR (
              earlier.created_at_ms = auth_account_media_users.created_at_ms
              AND earlier.media_user_id < auth_account_media_users.media_user_id
          )
      )
);

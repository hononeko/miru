-- V95: Enforce at most one media user link per (account_id, server_id) CONCURRENTLY when server_id is populated (PostgreSQL).

CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS idx_auth_account_media_users_account_server
    ON auth_account_media_users(account_id, server_id)
    WHERE server_id IS NOT NULL;

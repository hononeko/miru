CREATE TABLE IF NOT EXISTS web_push_config (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    public_key TEXT NOT NULL,
    encrypted_private_key TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS web_push_subscriptions (
    id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL REFERENCES auth_accounts(id) ON DELETE CASCADE,
    endpoint TEXT NOT NULL,
    endpoint_hash TEXT NOT NULL,
    encrypted_keys TEXT NOT NULL,
    user_agent TEXT,
    created_at_ms INTEGER NOT NULL,
    updated_at_ms INTEGER NOT NULL,
    last_success_at_ms INTEGER,
    failure_count INTEGER NOT NULL DEFAULT 0,
    UNIQUE (account_id, endpoint_hash)
);

CREATE INDEX IF NOT EXISTS idx_web_push_subscriptions_account
    ON web_push_subscriptions(account_id);

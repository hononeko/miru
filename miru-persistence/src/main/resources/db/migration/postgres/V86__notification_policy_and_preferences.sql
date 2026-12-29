CREATE TABLE notification_policy_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    web_push_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE notification_topic_policies (
    topic TEXT PRIMARY KEY,
    delivery_mode TEXT NOT NULL CHECK (delivery_mode IN ('OFF', 'IN_APP', 'IN_APP_AND_PUSH')),
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE account_notification_preferences (
    account_id TEXT NOT NULL REFERENCES auth_accounts(id) ON DELETE CASCADE,
    topic TEXT NOT NULL,
    delivery_mode TEXT NOT NULL CHECK (delivery_mode IN ('OFF', 'IN_APP', 'IN_APP_AND_PUSH')),
    updated_at_ms BIGINT NOT NULL,
    PRIMARY KEY (account_id, topic)
);

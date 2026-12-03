CREATE TABLE release_check_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    latest_version TEXT NOT NULL,
    latest_tag_name TEXT NOT NULL,
    latest_name TEXT NOT NULL,
    latest_body TEXT NOT NULL,
    latest_html_url TEXT NOT NULL,
    latest_published_at_ms BIGINT,
    checked_at_ms BIGINT NOT NULL,
    updated_at_ms BIGINT NOT NULL
);

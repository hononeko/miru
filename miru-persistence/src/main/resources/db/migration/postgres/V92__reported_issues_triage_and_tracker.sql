-- V92: Add reported issue triage effective decisions, issue_tracker.v1 filing_ref /
-- monotonic status_generation columns, filing settlement fence table, and cursor-based
-- bidirectional comment relay table (PostgreSQL, transactional DDL; partial unique index
-- on reported_issues_cache is built CONCURRENTLY in V93).

ALTER TABLE reported_issue_source_status
    ADD COLUMN IF NOT EXISTS effective_decisions_json TEXT NOT NULL DEFAULT '[]';

ALTER TABLE reported_issues_cache
    ADD COLUMN IF NOT EXISTS filing_ref TEXT,
    ADD COLUMN IF NOT EXISTS status_generation BIGINT NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS tracker_managed BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE IF NOT EXISTS reported_issue_tracker_filings (
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    server_id TEXT REFERENCES media_servers(id) ON DELETE CASCADE,
    filing_ref TEXT NOT NULL,
    issue_id TEXT REFERENCES reported_issues_cache(id) ON DELETE SET NULL,
    silo_issue_id TEXT,
    state TEXT NOT NULL,
    settled_at_ms BIGINT,
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (source_type, source_instance_id, filing_ref)
);

CREATE INDEX IF NOT EXISTS idx_reported_issue_tracker_filings_issue
    ON reported_issue_tracker_filings(issue_id)
    WHERE issue_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_reported_issue_tracker_filings_server
    ON reported_issue_tracker_filings(server_id)
    WHERE server_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS reported_issue_tracker_messages (
    cursor_id BIGSERIAL PRIMARY KEY,
    external_message_id TEXT NOT NULL UNIQUE,
    issue_id TEXT NOT NULL REFERENCES reported_issues_cache(id) ON DELETE CASCADE,
    source_type TEXT NOT NULL,
    source_instance_id TEXT NOT NULL,
    direction TEXT NOT NULL,
    silo_message_id TEXT,
    silo_seq BIGINT,
    author_role TEXT NOT NULL,
    author_label TEXT,
    body TEXT NOT NULL,
    reporter_visible BOOLEAN NOT NULL DEFAULT TRUE,
    created_at_ms BIGINT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_reported_issue_tracker_msg_silo_dedup
    ON reported_issue_tracker_messages(issue_id, silo_message_id)
    WHERE silo_message_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_reported_issue_tracker_msg_issue_cursor
    ON reported_issue_tracker_messages(issue_id, cursor_id ASC);

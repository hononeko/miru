-- V92: Add reported issue triage effective decisions, issue_tracker.v1 filing_ref /
-- monotonic status_generation columns, filing settlement fence table, and cursor-based
-- bidirectional comment relay table (PostgreSQL).

ALTER TABLE reported_issue_source_status
    ADD COLUMN IF NOT EXISTS effective_decisions_json TEXT NOT NULL DEFAULT '[]';

ALTER TABLE reported_issues_cache
    ADD COLUMN IF NOT EXISTS filing_ref VARCHAR(64);

ALTER TABLE reported_issues_cache
    ADD COLUMN IF NOT EXISTS status_generation BIGINT NOT NULL DEFAULT 0;

ALTER TABLE reported_issues_cache
    ADD COLUMN IF NOT EXISTS tracker_managed BOOLEAN NOT NULL DEFAULT FALSE;

CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_reported_issues_cache_filing_ref
    ON reported_issues_cache(source_type, source_instance_id, filing_ref)
    WHERE filing_ref IS NOT NULL;

CREATE TABLE IF NOT EXISTS reported_issue_tracker_filings (
    source_type VARCHAR(64) NOT NULL,
    source_instance_id VARCHAR(128) NOT NULL,
    filing_ref VARCHAR(64) NOT NULL,
    issue_id TEXT REFERENCES reported_issues_cache(id) ON DELETE SET NULL,
    silo_issue_id VARCHAR(128),
    state VARCHAR(32) NOT NULL,
    settled_at_ms BIGINT,
    created_at_ms BIGINT NOT NULL,
    PRIMARY KEY (source_type, source_instance_id, filing_ref)
);

CREATE INDEX IF NOT EXISTS idx_reported_issue_tracker_filings_issue
    ON reported_issue_tracker_filings(issue_id)
    WHERE issue_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS reported_issue_tracker_messages (
    cursor_id BIGSERIAL PRIMARY KEY,
    external_message_id VARCHAR(64) NOT NULL UNIQUE,
    issue_id TEXT NOT NULL REFERENCES reported_issues_cache(id) ON DELETE CASCADE,
    source_type VARCHAR(64) NOT NULL,
    source_instance_id VARCHAR(128) NOT NULL,
    direction VARCHAR(16) NOT NULL,
    silo_message_id VARCHAR(128),
    silo_seq BIGINT,
    author_role VARCHAR(32) NOT NULL,
    author_label VARCHAR(200),
    body TEXT NOT NULL,
    reporter_visible BOOLEAN NOT NULL DEFAULT TRUE,
    created_at_ms BIGINT NOT NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_reported_issue_tracker_msg_silo_dedup
    ON reported_issue_tracker_messages(issue_id, silo_message_id)
    WHERE silo_message_id IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_reported_issue_tracker_msg_issue_cursor
    ON reported_issue_tracker_messages(issue_id, cursor_id ASC);

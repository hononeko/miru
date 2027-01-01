-- V93: Enforce uniqueness on reported_issues_cache(source_type, source_instance_id, filing_ref)
-- CONCURRENTLY for native issue_tracker.v1 idempotent filing lookups (PostgreSQL).

CREATE UNIQUE INDEX CONCURRENTLY IF NOT EXISTS idx_reported_issues_cache_filing_ref
    ON reported_issues_cache(source_type, source_instance_id, filing_ref)
    WHERE filing_ref IS NOT NULL;

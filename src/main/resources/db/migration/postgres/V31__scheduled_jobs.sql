CREATE TABLE scheduled_jobs (
    job_id TEXT PRIMARY KEY,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    cron_expression TEXT,
    last_run_at_ms BIGINT,
    last_status TEXT,
    last_duration_ms BIGINT,
    last_summary TEXT,
    last_error TEXT,
    next_run_at_ms BIGINT,
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE scheduled_job_runs (
    id TEXT PRIMARY KEY,
    job_id TEXT NOT NULL REFERENCES scheduled_jobs(job_id) ON DELETE CASCADE,
    trigger_type TEXT NOT NULL,
    started_at_ms BIGINT NOT NULL,
    finished_at_ms BIGINT,
    duration_ms BIGINT,
    status TEXT NOT NULL,
    summary TEXT,
    error_detail TEXT
);

CREATE INDEX idx_scheduled_job_runs_job_started
    ON scheduled_job_runs(job_id, started_at_ms DESC);

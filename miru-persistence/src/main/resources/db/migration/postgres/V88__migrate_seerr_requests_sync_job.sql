-- Expand-safe upgrade migration: preserve 2.11.0 admin overrides for `seerr_requests_sync`
-- under the unified `media_requests_sync` job ID without deleting the legacy row (rolling-update safe).
INSERT INTO scheduled_jobs (
    job_id,
    enabled,
    cron_expression,
    run_on_startup,
    last_run_at_ms,
    last_status,
    last_duration_ms,
    last_summary,
    last_error,
    next_run_at_ms,
    updated_at_ms
)
SELECT
    'media_requests_sync',
    enabled,
    cron_expression,
    run_on_startup,
    last_run_at_ms,
    last_status,
    last_duration_ms,
    last_summary,
    last_error,
    next_run_at_ms,
    updated_at_ms
FROM scheduled_jobs
WHERE job_id = 'seerr_requests_sync'
  AND NOT EXISTS (
      SELECT 1 FROM scheduled_jobs WHERE job_id = 'media_requests_sync'
  )
ORDER BY updated_at_ms DESC
LIMIT 1;

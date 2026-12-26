-- Add per-media-user tracking ignore flag (MRU-319).
-- Orthogonal to auth_accounts.disabled (login/unclaimed invariants) and users.deactivated_at_ms (upstream roster removals).
ALTER TABLE users ADD COLUMN tracking_ignored BOOLEAN NOT NULL DEFAULT FALSE;

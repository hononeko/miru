-- Set when a media user no longer has access to their server; cleared when they get access again.
-- Their history stays, but the user is hidden from user lists.
ALTER TABLE users ADD COLUMN deactivated_at_ms INTEGER NULL;

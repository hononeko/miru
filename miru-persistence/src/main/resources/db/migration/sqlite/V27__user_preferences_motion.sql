ALTER TABLE user_preferences
    ADD COLUMN motion_preference TEXT NOT NULL DEFAULT 'system';
ALTER TABLE user_preferences
    ADD COLUMN smooth_live_progress INTEGER NOT NULL DEFAULT 0;

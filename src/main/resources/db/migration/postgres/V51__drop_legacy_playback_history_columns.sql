-- Star Schema Slice 3C (Contract): Drop 6 obsolete legacy/backfill indexes, enforce NOT NULL
-- on the three dimension FK columns (guaranteed populated by V50), and drop the 35 legacy
-- denormalized columns from playback_history.
DROP INDEX IF EXISTS idx_playback_history_type_stopped;
DROP INDEX IF EXISTS idx_playback_history_server_grandparent_title;
DROP INDEX IF EXISTS idx_playback_history_episode_show_stopped;
DROP INDEX IF EXISTS idx_playback_history_movie_key_stopped;
DROP INDEX IF EXISTS idx_playback_history_missing_dims;
DROP INDEX IF EXISTS idx_playback_history_missing_media_dim;

ALTER TABLE playback_history
    ALTER COLUMN device_dim_id SET NOT NULL,
    ALTER COLUMN stream_profile_dim_id SET NOT NULL,
    ALTER COLUMN media_dim_id SET NOT NULL,
    DROP COLUMN IF EXISTS media_type,
    DROP COLUMN IF EXISTS title,
    DROP COLUMN IF EXISTS parent_title,
    DROP COLUMN IF EXISTS grandparent_title,
    DROP COLUMN IF EXISTS parent_index,
    DROP COLUMN IF EXISTS media_index,
    DROP COLUMN IF EXISTS year,
    DROP COLUMN IF EXISTS thumb_path,
    DROP COLUMN IF EXISTS library_section_key,
    DROP COLUMN IF EXISTS duration_ms,
    DROP COLUMN IF EXISTS stream_decision,
    DROP COLUMN IF EXISTS video_decision,
    DROP COLUMN IF EXISTS audio_decision,
    DROP COLUMN IF EXISTS hw_transcode,
    DROP COLUMN IF EXISTS video_codec,
    DROP COLUMN IF EXISTS audio_codec,
    DROP COLUMN IF EXISTS video_resolution,
    DROP COLUMN IF EXISTS transcode_video_codec,
    DROP COLUMN IF EXISTS transcode_audio_codec,
    DROP COLUMN IF EXISTS transcode_video_resolution,
    DROP COLUMN IF EXISTS container,
    DROP COLUMN IF EXISTS transcode_container,
    DROP COLUMN IF EXISTS subtitle_decision,
    DROP COLUMN IF EXISTS subtitle_codec,
    DROP COLUMN IF EXISTS audio_channels,
    DROP COLUMN IF EXISTS transcode_audio_channels,
    DROP COLUMN IF EXISTS hdr_tone_mapped,
    DROP COLUMN IF EXISTS server_transcode_reasons,
    DROP COLUMN IF EXISTS primary_transcode_cause,
    DROP COLUMN IF EXISTS transcode_causes,
    DROP COLUMN IF EXISTS player_name,
    DROP COLUMN IF EXISTS player_platform,
    DROP COLUMN IF EXISTS normalized_platform,
    DROP COLUMN IF EXISTS player_product,
    DROP COLUMN IF EXISTS player_machine_id;

CREATE INDEX IF NOT EXISTS idx_history_media_dim_track
    ON history_media_dim (id)
    WHERE LOWER(media_type) = 'track';

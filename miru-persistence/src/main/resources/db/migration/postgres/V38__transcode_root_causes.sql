-- Root-cause transcode telemetry on active_sessions and playback_history, plus derived cause
-- classifications on playback_history for analytics and history drill-down filtering.
ALTER TABLE active_sessions ADD COLUMN subtitle_codec TEXT;
ALTER TABLE active_sessions ADD COLUMN transcode_video_resolution TEXT;
ALTER TABLE active_sessions ADD COLUMN audio_channels INTEGER;
ALTER TABLE active_sessions ADD COLUMN transcode_audio_channels INTEGER;
ALTER TABLE active_sessions ADD COLUMN hdr_tone_mapped BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE active_sessions ADD COLUMN server_transcode_reasons TEXT;

ALTER TABLE playback_history ADD COLUMN subtitle_codec TEXT;
ALTER TABLE playback_history ADD COLUMN transcode_video_resolution TEXT;
ALTER TABLE playback_history ADD COLUMN audio_channels INTEGER;
ALTER TABLE playback_history ADD COLUMN transcode_audio_channels INTEGER;
ALTER TABLE playback_history ADD COLUMN hdr_tone_mapped BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE playback_history ADD COLUMN server_transcode_reasons TEXT;
ALTER TABLE playback_history ADD COLUMN primary_transcode_cause TEXT;
ALTER TABLE playback_history ADD COLUMN transcode_causes TEXT;

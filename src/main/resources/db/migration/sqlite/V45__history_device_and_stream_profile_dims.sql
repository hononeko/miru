-- Star Schema Slice 1: Extract immutable player/device and stream-profile dimensions
-- from playback_history with nullable FKs for rolling-update expand/contract safety.
CREATE TABLE IF NOT EXISTS history_device_dim (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    fingerprint TEXT NOT NULL UNIQUE,
    player_name TEXT,
    player_product TEXT,
    player_platform TEXT,
    normalized_platform TEXT NOT NULL,
    player_machine_id TEXT
);

CREATE TABLE IF NOT EXISTS history_stream_profile_dim (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    fingerprint TEXT NOT NULL UNIQUE,
    media_type TEXT NOT NULL,
    stream_decision TEXT NOT NULL,
    video_decision TEXT,
    audio_decision TEXT,
    hw_transcode INTEGER NOT NULL DEFAULT 0,
    video_codec TEXT,
    audio_codec TEXT,
    video_resolution TEXT,
    transcode_video_codec TEXT,
    transcode_audio_codec TEXT,
    transcode_video_resolution TEXT,
    container TEXT,
    transcode_container TEXT,
    subtitle_decision TEXT,
    subtitle_codec TEXT,
    audio_channels INTEGER,
    transcode_audio_channels INTEGER,
    hdr_tone_mapped INTEGER NOT NULL DEFAULT 0,
    server_transcode_reasons TEXT,
    primary_transcode_cause TEXT,
    transcode_causes TEXT
);

ALTER TABLE playback_history ADD COLUMN device_dim_id INTEGER REFERENCES history_device_dim(id);
ALTER TABLE playback_history ADD COLUMN stream_profile_dim_id INTEGER REFERENCES history_stream_profile_dim(id);

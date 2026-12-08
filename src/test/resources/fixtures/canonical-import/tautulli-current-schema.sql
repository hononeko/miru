-- Current Tautulli schema with grouped reference_id segments, HDR HW transcode, subtitle burn-in,
-- framework platform inference via platform_version, and a music track with watched_status=1.
CREATE TABLE users (
    user_id INTEGER,
    username TEXT,
    friendly_name TEXT,
    email TEXT,
    thumb TEXT,
    is_admin INTEGER
);

CREATE TABLE session_history (
    id INTEGER PRIMARY KEY,
    reference_id INTEGER,
    started INTEGER,
    stopped INTEGER,
    paused_counter INTEGER,
    view_offset INTEGER,
    watched_status INTEGER,
    user_id INTEGER,
    user TEXT,
    rating_key TEXT,
    media_type TEXT,
    section_id TEXT,
    player TEXT,
    product TEXT,
    platform TEXT,
    platform_version TEXT,
    machine_id TEXT,
    ip_address TEXT,
    location TEXT
);

CREATE TABLE session_history_metadata (
    id INTEGER PRIMARY KEY,
    title TEXT,
    parent_title TEXT,
    grandparent_title TEXT,
    parent_media_index INTEGER,
    media_index INTEGER,
    full_title TEXT,
    year INTEGER,
    thumb TEXT,
    duration INTEGER
);

CREATE TABLE session_history_media_info (
    id INTEGER PRIMARY KEY,
    transcode_decision TEXT,
    video_decision TEXT,
    audio_decision TEXT,
    transcode_hw_decoding INTEGER,
    transcode_hw_encoding INTEGER,
    video_codec TEXT,
    audio_codec TEXT,
    video_resolution TEXT,
    stream_video_resolution TEXT,
    stream_video_codec TEXT,
    stream_audio_codec TEXT,
    container TEXT,
    stream_container TEXT,
    transcode_container TEXT,
    transcode_video_codec TEXT,
    transcode_audio_codec TEXT,
    stream_subtitle_decision TEXT,
    subtitle_codec TEXT,
    stream_subtitle_codec TEXT,
    audio_channels INTEGER,
    stream_audio_channels INTEGER,
    video_dynamic_range TEXT,
    stream_video_dynamic_range TEXT,
    bandwidth INTEGER,
    bitrate INTEGER
);

INSERT INTO users VALUES (7, 'jdoe', 'Jane', 'jane@example.com', 'https://plex.tv/users/7/avatar', 1);
INSERT INTO users VALUES (8, 'inactive_local', 'Local', NULL, NULL, 0);

-- Grouped reference_id=50: segment 1 burns PGS subtitles + HW HDR tone-mapping, segment 2 resumes direct play
INSERT INTO session_history VALUES (
    50, 50, 1701000000, 1701001800, 30, 1800000, 0, 7, 'jdoe', 'ep-101', 'episode', '2',
    'Plex for iOS', 'Plex for iOS', 'Flutter', 'iOS 18.2', 'iphone-1', '192.0.2.10', 'WAN'
);
INSERT INTO session_history VALUES (
    51, 50, 1701002000, 1701003500, 0, 3300000, 1, 7, 'jdoe', 'ep-101', 'episode', '2',
    'Plex for iOS', 'Plex for iOS', 'Flutter', 'iOS 18.2', 'iphone-1', '192.0.2.10', 'WAN'
);
INSERT INTO session_history_metadata VALUES (
    50, 'The Pilot', 'Season 1', 'Severance', 1, 1, 'Severance - The Pilot', 2022, '/library/metadata/ep-101/thumb', 3400000
);
INSERT INTO session_history_metadata VALUES (
    51, 'The Pilot', 'Season 1', 'Severance', 1, 1, 'Severance - The Pilot', 2022, '/library/metadata/ep-101/thumb', 3400000
);
INSERT INTO session_history_media_info VALUES (
    50, 'transcode', 'transcode', 'transcode', 1, 1, 'hevc', 'truehd', '4k', '1080', 'h264', 'aac',
    'mkv', 'mpegts', 'mpegts', 'h264', 'aac', 'burn', 'pgssub', 'pgssub', 8, 2, 'HDR10', 'SDR', 12000, 25000
);
INSERT INTO session_history_media_info VALUES (
    51, 'direct play', 'direct play', 'direct play', 0, 0, 'hevc', 'truehd', '4k', '4k', 'hevc', 'truehd',
    'mkv', 'mkv', NULL, NULL, NULL, NULL, NULL, NULL, 8, 8, 'HDR10', 'HDR10', 25000, 25000
);

-- Music track with watched_status = 1 and view_offset = 0
INSERT INTO session_history VALUES (
    60, 60, 1701005000, 1701005240, 0, 0, 1, 7, 'jdoe', 'tr-9', 'track', '3',
    'Plexamp', 'Plexamp', 'macOS', '15.0', 'mac-1', '192.0.2.11', 'lan'
);
INSERT INTO session_history_metadata VALUES (
    60, 'Everything In Its Right Place', 'Kid A', 'Radiohead', 1, 1, 'Radiohead - Everything In Its Right Place', 2000, NULL, 251000
);
INSERT INTO session_history_media_info VALUES (
    60, 'direct play', NULL, 'direct play', 0, 0, NULL, 'flac', NULL, NULL, NULL, 'flac',
    'flac', 'flac', NULL, NULL, NULL, NULL, NULL, NULL, 2, 2, NULL, NULL, 1000, 1000
);

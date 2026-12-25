-- Older PlexPy/Tautulli schema omitting optional columns (reference_id, watched_status,
-- friendly_name, email, transcode_hw_decoding, stream_subtitle_decision, video_dynamic_range, etc.)
CREATE TABLE users (
    user_id INTEGER,
    username TEXT
);

CREATE TABLE session_history (
    id INTEGER PRIMARY KEY,
    started INTEGER,
    stopped INTEGER,
    paused_counter INTEGER,
    user_id INTEGER,
    user TEXT,
    rating_key TEXT,
    media_type TEXT,
    player TEXT,
    platform TEXT
);

CREATE TABLE session_history_metadata (
    id INTEGER PRIMARY KEY,
    title TEXT,
    full_title TEXT,
    year INTEGER,
    duration INTEGER
);

CREATE TABLE session_history_media_info (
    id INTEGER PRIMARY KEY,
    transcode_decision TEXT,
    video_codec TEXT,
    audio_codec TEXT,
    video_resolution TEXT
);

INSERT INTO users (user_id, username) VALUES (101, 'alice');
INSERT INTO users (user_id, username) VALUES (202, 'ghost_without_plays');

INSERT INTO session_history (
    id, started, stopped, paused_counter, user_id, user, rating_key, media_type, player, platform
) VALUES (
    10, 1700000000, 1700003600, 60, 101, 'alice', 'rk-movie-1', 'movie', 'Living Room TV', 'Apple TV'
);

INSERT INTO session_history_metadata (id, title, full_title, year, duration)
VALUES (10, 'Arrival', 'Arrival', 2016, 6960000);

INSERT INTO session_history_media_info (id, transcode_decision, video_codec, audio_codec, video_resolution)
VALUES (10, 'direct play', 'h264', 'aac', '1080');

-- V63: Secondary external provider GUID index for Canonical Media Graph (PostgreSQL)
-- Indexes every normalized external provider ID (tmdb://, tvdb://, imdb://, mbid://) per canonical
-- media entity so cross-server items sharing any secondary GUID collapse onto one entity.

CREATE TABLE IF NOT EXISTS media_entity_guids (
    media_type TEXT NOT NULL,
    provider_guid TEXT NOT NULL,
    entity_id BIGINT NOT NULL REFERENCES media_entities(id) ON DELETE CASCADE,
    PRIMARY KEY (media_type, provider_guid)
);

CREATE INDEX IF NOT EXISTS idx_media_entity_guids_entity
    ON media_entity_guids (entity_id);

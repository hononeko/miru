-- Proposal 6 (MRU-223): External-content FTS5 trigram index on history_media_dim for
-- sub-millisecond case-insensitive substring search across title, parent_title, and grandparent_title.
CREATE VIRTUAL TABLE IF NOT EXISTS history_media_dim_fts USING fts5(
    title,
    parent_title,
    grandparent_title,
    content='history_media_dim',
    content_rowid='id',
    tokenize='trigram'
);

CREATE TRIGGER IF NOT EXISTS trg_history_media_dim_fts_ai
AFTER INSERT ON history_media_dim
BEGIN
    INSERT INTO history_media_dim_fts(rowid, title, parent_title, grandparent_title)
    VALUES (new.id, new.title, new.parent_title, new.grandparent_title);
END;

CREATE TRIGGER IF NOT EXISTS trg_history_media_dim_fts_ad
AFTER DELETE ON history_media_dim
BEGIN
    INSERT INTO history_media_dim_fts(history_media_dim_fts, rowid, title, parent_title, grandparent_title)
    VALUES ('delete', old.id, old.title, old.parent_title, old.grandparent_title);
END;

CREATE TRIGGER IF NOT EXISTS trg_history_media_dim_fts_au
AFTER UPDATE OF title, parent_title, grandparent_title ON history_media_dim
BEGIN
    INSERT INTO history_media_dim_fts(history_media_dim_fts, rowid, title, parent_title, grandparent_title)
    VALUES ('delete', old.id, old.title, old.parent_title, old.grandparent_title);
    INSERT INTO history_media_dim_fts(rowid, title, parent_title, grandparent_title)
    VALUES (new.id, new.title, new.parent_title, new.grandparent_title);
END;

INSERT INTO history_media_dim_fts(history_media_dim_fts) VALUES ('rebuild');

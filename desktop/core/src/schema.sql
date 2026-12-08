-- Schema version 1. Times are milliseconds since the Unix epoch (UTC). Booleans are 0 or 1.
-- Synced tables end with changed_at and deleted; a removal sets deleted = 1 and keeps the row.

CREATE TABLE songs (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    artist_name TEXT NOT NULL DEFAULT '',
    artist_id TEXT,
    album_title TEXT,
    album_id TEXT,
    duration_sec INTEGER NOT NULL DEFAULT 0,
    thumbnail TEXT,
    is_video INTEGER NOT NULL DEFAULT 0 CHECK (is_video IN (0, 1)),
    primary_artist TEXT NOT NULL DEFAULT '',
    artists_json TEXT
);

CREATE TABLE likes (
    song_id TEXT PRIMARY KEY,
    liked_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE plays (
    song_id TEXT NOT NULL,
    played_at INTEGER NOT NULL,
    played_ms INTEGER NOT NULL,
    source TEXT,
    excluded INTEGER NOT NULL DEFAULT 0 CHECK (excluded IN (0, 1)),
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    PRIMARY KEY (song_id, played_at)
);
CREATE INDEX plays_played_at ON plays (played_at);

CREATE TABLE playlists (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    smart_json TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE playlist_songs (
    playlist_id TEXT NOT NULL REFERENCES playlists (id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    song_id TEXT NOT NULL,
    PRIMARY KEY (playlist_id, position)
);

CREATE TABLE folders (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE folder_playlists (
    folder_id TEXT NOT NULL REFERENCES folders (id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    playlist_id TEXT NOT NULL,
    PRIMARY KEY (folder_id, position)
);

CREATE TABLE saved_albums (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    subtitle TEXT NOT NULL DEFAULT '',
    thumbnail TEXT,
    playlist_id TEXT,
    saved_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE saved_playlists (
    id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    subtitle TEXT NOT NULL DEFAULT '',
    thumbnail TEXT,
    saved_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE starred_artists (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    thumbnail TEXT,
    starred_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE prefs (
    store TEXT NOT NULL,
    key TEXT NOT NULL,
    value TEXT NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1)),
    PRIMARY KEY (store, key)
);

CREATE TABLE home_layout (
    id TEXT PRIMARY KEY,
    position INTEGER NOT NULL,
    data TEXT NOT NULL DEFAULT '{}',
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE lyrics (
    song_id TEXT NOT NULL,
    source TEXT NOT NULL,
    format TEXT NOT NULL,
    body TEXT NOT NULL,
    fetched_at INTEGER NOT NULL,
    PRIMARY KEY (song_id, source)
);

CREATE TABLE podcast_shows (
    id TEXT PRIMARY KEY,
    kind TEXT NOT NULL CHECK (kind IN ('rss', 'ytm')),
    feed_url TEXT,
    title TEXT NOT NULL,
    author TEXT NOT NULL DEFAULT '',
    thumbnail TEXT,
    followed_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE episode_progress (
    episode_id TEXT PRIMARY KEY,
    show_id TEXT,
    position_ms INTEGER NOT NULL,
    duration_ms INTEGER NOT NULL DEFAULT 0,
    played INTEGER NOT NULL DEFAULT 0 CHECK (played IN (0, 1)),
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

CREATE TABLE downloads (
    song_id TEXT PRIMARY KEY,
    title TEXT NOT NULL,
    artist_name TEXT NOT NULL DEFAULT '',
    thumbnail TEXT,
    downloaded_at INTEGER NOT NULL,
    changed_at INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0 CHECK (deleted IN (0, 1))
);

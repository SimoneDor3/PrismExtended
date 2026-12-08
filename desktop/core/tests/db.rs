//! S1.1: the local database, ready for sync. Groundwork for F-003 AC-003 ("playlists and saved albums are kept locally
//! and synced with the phone"): the schema, opening and migrating. Every test works in its own temp folder.

use prism_core::db::{
    Db, DbError, MIGRATIONS, SCHEMA_VERSION, SYNCED_TABLES, TABLES, migrate, migrate_steps,
};
use rusqlite::Connection;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};

static COUNTER: AtomicU32 = AtomicU32::new(0);

/// A fresh temp folder, removed on drop (also when the test fails).
struct Dir(PathBuf);

impl Dir {
    fn new() -> Dir {
        let n = COUNTER.fetch_add(1, Ordering::SeqCst);
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let p = std::env::temp_dir().join(format!(
            "prism_db_test_{}_{}_{}",
            std::process::id(),
            n,
            nanos
        ));
        std::fs::create_dir_all(&p).expect("temp folder");
        Dir(p)
    }
    fn file(&self, name: &str) -> PathBuf {
        self.0.join(name)
    }
}

impl Drop for Dir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Table names in `sqlite_master`, sorted, without `sqlite_%`.
fn table_names(conn: &Connection) -> Vec<String> {
    let mut st = conn
        .prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
        .expect("prepare");
    st.query_map([], |r| r.get::<_, String>(0))
        .expect("query")
        .map(|r| r.expect("row"))
        .collect()
}

/// `(name, type, notnull, default)` of every column of `table`.
fn columns(conn: &Connection, table: &str) -> Vec<(String, String, bool, Option<String>)> {
    let mut st = conn
        .prepare(&format!("PRAGMA table_info({table})"))
        .expect("prepare");
    st.query_map([], |r| {
        Ok((
            r.get::<_, String>(1)?,
            r.get::<_, String>(2)?,
            r.get::<_, i64>(3)? != 0,
            r.get::<_, Option<String>>(4)?,
        ))
    })
    .expect("query")
    .map(|r| r.expect("row"))
    .collect()
}

fn pragma_i64(conn: &Connection, name: &str) -> i64 {
    conn.query_row(&format!("PRAGMA {name}"), [], |r| r.get(0))
        .expect("pragma")
}

fn pragma_text(conn: &Connection, name: &str) -> String {
    conn.query_row(&format!("PRAGMA {name}"), [], |r| r.get(0))
        .expect("pragma")
}

fn schema_sql(conn: &Connection) -> Vec<(String, Option<String>)> {
    let mut st = conn
        .prepare("SELECT name, sql FROM sqlite_master ORDER BY name")
        .expect("prepare");
    st.query_map([], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, Option<String>>(1)?))
    })
    .expect("query")
    .map(|r| r.expect("row"))
    .collect()
}

fn open(path: &Path) -> Db {
    Db::open(path).expect("open")
}

// ---- the interface ----

#[test]
fn f003_ac003_schema_version_is_one_and_migrations_match() {
    assert_eq!(SCHEMA_VERSION, 1);
    assert_eq!(MIGRATIONS.len() as i32, SCHEMA_VERSION);
}

#[test]
fn f003_ac003_tables_lists_every_table_in_plan_order_and_synced_is_a_subset_in_order() {
    let expected = [
        "songs",
        "likes",
        "plays",
        "playlists",
        "playlist_songs",
        "folders",
        "folder_playlists",
        "saved_albums",
        "saved_playlists",
        "starred_artists",
        "prefs",
        "home_layout",
        "lyrics",
        "podcast_shows",
        "episode_progress",
        "downloads",
    ];
    assert_eq!(TABLES, expected);
    let synced = [
        "likes",
        "plays",
        "playlists",
        "folders",
        "saved_albums",
        "saved_playlists",
        "starred_artists",
        "prefs",
        "home_layout",
        "podcast_shows",
        "episode_progress",
        "downloads",
    ];
    assert_eq!(SYNCED_TABLES, synced);
}

// ---- create ----

#[test]
fn f003_ac003_create_new_file_has_current_version_and_exactly_the_listed_tables() {
    let dir = Dir::new();
    let db = open(&dir.file("prism.db"));
    assert_eq!(db.user_version().expect("version"), SCHEMA_VERSION);
    assert_eq!(pragma_i64(db.conn(), "user_version"), SCHEMA_VERSION as i64);

    let mut want: Vec<String> = TABLES.iter().map(|s| s.to_string()).collect();
    want.sort();
    assert_eq!(table_names(db.conn()), want);
    assert!(dir.file("prism.db").exists());
}

#[test]
fn f003_ac003_every_user_facing_thing_has_a_table() {
    // Songs, likes, plays, Prism playlists, folders, saved albums, starred artists, prefs, Home layout, lyrics,
    // podcast shows and progress, downloads list.
    let db = Db::open_in_memory().expect("open");
    let names = table_names(db.conn());
    for t in [
        "songs",
        "likes",
        "plays",
        "playlists",
        "folders",
        "saved_albums",
        "starred_artists",
        "prefs",
        "home_layout",
        "lyrics",
        "podcast_shows",
        "episode_progress",
        "downloads",
    ] {
        assert!(names.iter().any(|n| n == t), "missing table {t}");
    }
}

// ---- columns ----

#[test]
fn f003_ac003_synced_tables_have_changed_at_and_deleted_others_have_neither() {
    let db = Db::open_in_memory().expect("open");
    for t in TABLES {
        let cols = columns(db.conn(), t);
        let changed = cols.iter().find(|c| c.0 == "changed_at");
        let deleted = cols.iter().find(|c| c.0 == "deleted");
        if SYNCED_TABLES.contains(t) {
            let changed = changed.unwrap_or_else(|| panic!("{t}: no changed_at"));
            assert_eq!(changed.1.to_uppercase(), "INTEGER", "{t}.changed_at type");
            assert!(changed.2, "{t}.changed_at must be NOT NULL");
            let deleted = deleted.unwrap_or_else(|| panic!("{t}: no deleted"));
            assert_eq!(deleted.1.to_uppercase(), "INTEGER", "{t}.deleted type");
            assert!(deleted.2, "{t}.deleted must be NOT NULL");
            assert_eq!(deleted.3.as_deref(), Some("0"), "{t}.deleted default");
        } else {
            assert!(changed.is_none(), "{t} must not have changed_at");
            assert!(deleted.is_none(), "{t} must not have deleted");
        }
    }
}

#[test]
fn f003_ac003_synced_tables_end_with_changed_at_then_deleted() {
    let db = Db::open_in_memory().expect("open");
    for t in SYNCED_TABLES {
        let cols = columns(db.conn(), t);
        let n = cols.len();
        assert!(n >= 2, "{t}");
        assert_eq!(cols[n - 2].0, "changed_at", "{t}");
        assert_eq!(cols[n - 1].0, "deleted", "{t}");
    }
}

#[test]
fn f003_ac003_playlists_and_saved_albums_have_the_columns_the_phone_sync_needs() {
    let db = Db::open_in_memory().expect("open");
    let names =
        |t: &str| -> Vec<String> { columns(db.conn(), t).into_iter().map(|c| c.0).collect() };
    assert_eq!(
        names("playlists"),
        [
            "id",
            "title",
            "description",
            "smart_json",
            "created_at",
            "updated_at",
            "changed_at",
            "deleted"
        ]
    );
    assert_eq!(
        names("playlist_songs"),
        ["playlist_id", "position", "song_id"]
    );
    assert_eq!(
        names("saved_albums"),
        [
            "id",
            "title",
            "subtitle",
            "thumbnail",
            "playlist_id",
            "saved_at",
            "changed_at",
            "deleted"
        ]
    );
    assert_eq!(
        names("likes"),
        ["song_id", "liked_at", "changed_at", "deleted"]
    );
    assert_eq!(
        names("plays"),
        [
            "song_id",
            "played_at",
            "played_ms",
            "source",
            "excluded",
            "changed_at",
            "deleted"
        ]
    );
    assert_eq!(
        names("prefs"),
        ["store", "key", "value", "changed_at", "deleted"]
    );
    assert_eq!(
        names("podcast_shows"),
        [
            "id",
            "kind",
            "feed_url",
            "title",
            "author",
            "thumbnail",
            "followed_at",
            "changed_at",
            "deleted"
        ]
    );
    assert_eq!(
        names("songs"),
        [
            "id",
            "title",
            "artist_name",
            "artist_id",
            "album_title",
            "album_id",
            "duration_sec",
            "thumbnail",
            "is_video",
            "primary_artist",
            "artists_json"
        ]
    );
}

// ---- pragmas ----

#[test]
fn f003_ac003_file_db_pragmas() {
    let dir = Dir::new();
    let db = open(&dir.file("prism.db"));
    assert_eq!(pragma_i64(db.conn(), "secure_delete"), 1);
    assert_eq!(pragma_i64(db.conn(), "foreign_keys"), 1);
    assert_eq!(pragma_text(db.conn(), "journal_mode").to_lowercase(), "wal");
    assert_eq!(pragma_i64(db.conn(), "busy_timeout"), 5000);
}

#[test]
fn f003_ac003_memory_db_pragmas() {
    let db = Db::open_in_memory().expect("open");
    assert_eq!(pragma_i64(db.conn(), "secure_delete"), 1);
    assert_eq!(pragma_i64(db.conn(), "foreign_keys"), 1);
    assert_eq!(pragma_i64(db.conn(), "user_version"), 1);
    assert_eq!(
        pragma_text(db.conn(), "journal_mode").to_lowercase(),
        "memory"
    );
}

#[test]
fn f003_ac003_conn_mut_gives_the_same_connection() {
    let mut db = Db::open_in_memory().expect("open");
    db.conn_mut()
        .execute(
            "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('s1', 1, 1)",
            [],
        )
        .expect("insert");
    let n: i64 = db
        .conn()
        .query_row("SELECT COUNT(*) FROM likes", [], |r| r.get(0))
        .expect("count");
    assert_eq!(n, 1);
}

// ---- idempotent ----

#[test]
fn f003_ac003_reopen_keeps_version_rows_and_schema() {
    let dir = Dir::new();
    let path = dir.file("prism.db");
    let (before, version) = {
        let db = open(&path);
        db.conn()
            .execute(
                "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('s1', 10, 20)",
                [],
            )
            .expect("insert");
        (schema_sql(db.conn()), db.user_version().expect("version"))
    };
    let db = open(&path);
    assert_eq!(db.user_version().expect("version"), version);
    assert_eq!(schema_sql(db.conn()), before);
    let (liked_at, changed_at, deleted): (i64, i64, i64) = db
        .conn()
        .query_row(
            "SELECT liked_at, changed_at, deleted FROM likes WHERE song_id = 's1'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .expect("row");
    assert_eq!((liked_at, changed_at, deleted), (10, 20, 0));
}

#[test]
fn f003_ac003_migrate_twice_is_ok() {
    let mut conn = Connection::open_in_memory().expect("open");
    migrate(&mut conn).expect("first");
    let after_first = schema_sql(&conn);
    migrate(&mut conn).expect("second");
    assert_eq!(schema_sql(&conn), after_first);
    assert_eq!(pragma_i64(&conn, "user_version"), SCHEMA_VERSION as i64);
}

// ---- migrate from 0 ----

#[test]
fn f003_ac003_plain_sqlite_file_at_version_zero_is_migrated() {
    let dir = Dir::new();
    let path = dir.file("old.db");
    {
        let c = Connection::open(&path).expect("plain open");
        assert_eq!(pragma_i64(&c, "user_version"), 0);
        assert!(table_names(&c).is_empty());
    }
    let db = open(&path);
    assert_eq!(db.user_version().expect("version"), SCHEMA_VERSION);
    let mut want: Vec<String> = TABLES.iter().map(|s| s.to_string()).collect();
    want.sort();
    assert_eq!(table_names(db.conn()), want);
}

// ---- too new ----

#[test]
fn f003_ac003_too_new_file_is_refused_and_left_alone() {
    let dir = Dir::new();
    let path = dir.file("future.db");
    {
        let c = Connection::open(&path).expect("plain open");
        c.execute_batch("PRAGMA user_version = 99;")
            .expect("set version");
    }
    match Db::open(&path) {
        Err(DbError::TooNew { found, supported }) => {
            assert_eq!(found, 99);
            assert_eq!(supported, 1);
        }
        Err(other) => panic!("expected TooNew, got {other:?}"),
        Ok(_) => panic!("expected TooNew, got Ok"),
    }
    let c = Connection::open(&path).expect("reopen");
    assert_eq!(pragma_i64(&c, "user_version"), 99);
    assert!(table_names(&c).is_empty());
}

#[test]
fn f003_ac003_too_new_error_displays_both_numbers() {
    let e = DbError::TooNew {
        found: 99,
        supported: 1,
    };
    let text = e.to_string();
    assert!(text.contains("99") && text.contains('1'), "{text}");
    let _: &dyn std::error::Error = &e;
}

// ---- failed step ----

#[test]
fn f003_ac003_failed_step_rolls_back_and_keeps_earlier_steps() {
    let mut conn = Connection::open_in_memory().expect("open");
    let steps = [
        MIGRATIONS[0],
        "CREATE TABLE x(a); SELECT no_such_function();",
    ];
    let r = migrate_steps(&mut conn, &steps);
    assert!(matches!(r, Err(DbError::Sqlite(_))), "got {r:?}");
    assert_eq!(pragma_i64(&conn, "user_version"), 1);
    assert!(!table_names(&conn).iter().any(|n| n == "x"));
    assert!(
        table_names(&conn).iter().any(|n| n == "likes"),
        "step 1 must stay"
    );
}

#[test]
fn f003_ac003_migrate_steps_runs_later_steps_from_the_current_version() {
    let mut conn = Connection::open_in_memory().expect("open");
    migrate(&mut conn).expect("v1");
    let steps = [MIGRATIONS[0], "CREATE TABLE later(a INTEGER);"];
    migrate_steps(&mut conn, &steps).expect("v2");
    assert_eq!(pragma_i64(&conn, "user_version"), 2);
    assert!(table_names(&conn).iter().any(|n| n == "later"));
}

#[test]
fn f003_ac003_migrate_steps_with_no_steps_on_a_new_connection_is_a_no_op() {
    let mut conn = Connection::open_in_memory().expect("open");
    migrate_steps(&mut conn, &[]).expect("no steps");
    assert_eq!(pragma_i64(&conn, "user_version"), 0);
    assert!(table_names(&conn).is_empty());
}

// ---- constraints ----

#[test]
fn f003_ac003_deleted_must_be_zero_or_one() {
    let db = Db::open_in_memory().expect("open");
    let bad = db.conn().execute(
        "INSERT INTO likes (song_id, liked_at, changed_at, deleted) VALUES ('s1', 1, 1, 2)",
        [],
    );
    assert!(bad.is_err(), "deleted = 2 must fail");
    for d in [0, 1] {
        db.conn()
            .execute(
                "INSERT INTO likes (song_id, liked_at, changed_at, deleted) VALUES (?1, 1, 1, ?2)",
                rusqlite::params![format!("s{d}"), d],
            )
            .unwrap_or_else(|e| panic!("deleted = {d} must work: {e}"));
    }
}

#[test]
fn f003_ac003_removal_is_a_tombstone_the_row_stays() {
    let db = Db::open_in_memory().expect("open");
    db.conn()
        .execute(
            "INSERT INTO saved_albums (id, title, saved_at, changed_at) VALUES ('MPREb_1', 'Album', 5, 5)",
            [],
        )
        .expect("insert");
    db.conn()
        .execute(
            "UPDATE saved_albums SET deleted = 1, changed_at = 9 WHERE id = 'MPREb_1'",
            [],
        )
        .expect("tombstone");
    let (n, deleted, changed): (i64, i64, i64) = db
        .conn()
        .query_row(
            "SELECT COUNT(*), MAX(deleted), MAX(changed_at) FROM saved_albums",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .expect("row");
    assert_eq!((n, deleted, changed), (1, 1, 9));
}

#[test]
fn f003_ac003_playlist_delete_cascades_to_its_songs() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    c.execute(
        "INSERT INTO playlists (id, title, created_at, updated_at, changed_at) VALUES ('p1', 'Mine', 1, 1, 1)",
        [],
    )
    .expect("playlist");
    c.execute(
        "INSERT INTO playlists (id, title, created_at, updated_at, changed_at) VALUES ('p2', 'Other', 1, 1, 1)",
        [],
    )
    .expect("playlist 2");
    for (p, pos, s) in [("p1", 0, "a"), ("p1", 1, "b"), ("p2", 0, "c")] {
        c.execute(
            "INSERT INTO playlist_songs (playlist_id, position, song_id) VALUES (?1, ?2, ?3)",
            rusqlite::params![p, pos, s],
        )
        .expect("playlist song");
    }
    c.execute("DELETE FROM playlists WHERE id = 'p1'", [])
        .expect("delete");
    let left: Vec<String> = {
        let mut st = c
            .prepare("SELECT playlist_id FROM playlist_songs")
            .expect("prepare");
        st.query_map([], |r| r.get::<_, String>(0))
            .expect("query")
            .map(|r| r.expect("row"))
            .collect()
    };
    assert_eq!(left, ["p2"]);
}

#[test]
fn f003_ac003_folder_delete_cascades_to_its_playlists() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    c.execute(
        "INSERT INTO folders (id, name, created_at, changed_at) VALUES ('f1', 'Gym', 1, 1)",
        [],
    )
    .expect("folder");
    c.execute(
        "INSERT INTO folder_playlists (folder_id, position, playlist_id) VALUES ('f1', 0, 'p1')",
        [],
    )
    .expect("folder playlist");
    c.execute("DELETE FROM folders WHERE id = 'f1'", [])
        .expect("delete");
    let n: i64 = c
        .query_row("SELECT COUNT(*) FROM folder_playlists", [], |r| r.get(0))
        .expect("count");
    assert_eq!(n, 0);
}

#[test]
fn f003_ac003_child_rows_need_their_parent() {
    let db = Db::open_in_memory().expect("open");
    let r = db.conn().execute(
        "INSERT INTO playlist_songs (playlist_id, position, song_id) VALUES ('nope', 0, 's')",
        [],
    );
    assert!(r.is_err(), "foreign key must be enforced");
}

#[test]
fn f003_ac003_likes_and_plays_may_arrive_before_their_song() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    c.execute(
        "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('unknown', 1, 1)",
        [],
    )
    .expect("like without song");
    c.execute(
        "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES ('unknown', 1, 1000, 1)",
        [],
    )
    .expect("play without song");
}

#[test]
fn f003_ac003_same_play_twice_is_refused() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    c.execute(
        "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES ('s1', 100, 1000, 1)",
        [],
    )
    .expect("first");
    let again = c.execute(
        "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES ('s1', 100, 2000, 2)",
        [],
    );
    assert!(again.is_err(), "same (song_id, played_at) twice must fail");
    c.execute(
        "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES ('s1', 101, 1000, 1)",
        [],
    )
    .expect("same song at another time is another play");
}

#[test]
fn f003_ac003_plays_has_an_index_on_played_at() {
    let db = Db::open_in_memory().expect("open");
    let mut st = db
        .conn()
        .prepare("PRAGMA index_list(plays)")
        .expect("prepare");
    let names: Vec<String> = st
        .query_map([], |r| r.get::<_, String>(1))
        .expect("query")
        .map(|r| r.expect("row"))
        .collect();
    assert!(names.iter().any(|n| n == "plays_played_at"), "{names:?}");
}

#[test]
fn f003_ac003_podcast_kind_is_rss_or_ytm() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    for kind in ["rss", "ytm"] {
        c.execute(
            "INSERT INTO podcast_shows (id, kind, title, followed_at, changed_at) VALUES (?1, ?1, 'T', 1, 1)",
            rusqlite::params![kind],
        )
        .unwrap_or_else(|e| panic!("{kind}: {e}"));
    }
    let bad = c.execute(
        "INSERT INTO podcast_shows (id, kind, title, followed_at, changed_at) VALUES ('x', 'other', 'T', 1, 1)",
        [],
    );
    assert!(bad.is_err());
}

#[test]
fn f003_ac003_prefs_key_is_store_and_key() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    c.execute(
        "INSERT INTO prefs (store, key, value, changed_at) VALUES ('a', 'k', 'b:1', 1)",
        [],
    )
    .expect("first");
    c.execute(
        "INSERT INTO prefs (store, key, value, changed_at) VALUES ('b', 'k', 's:x', 1)",
        [],
    )
    .expect("same key, other store");
    let dup = c.execute(
        "INSERT INTO prefs (store, key, value, changed_at) VALUES ('a', 'k', 'b:0', 2)",
        [],
    );
    assert!(dup.is_err());
}

#[test]
fn f003_ac003_home_layout_data_defaults_to_empty_object() {
    let db = Db::open_in_memory().expect("open");
    db.conn()
        .execute(
            "INSERT INTO home_layout (id, position, changed_at) VALUES ('pin:abc', 0, 1)",
            [],
        )
        .expect("insert");
    let data: String = db
        .conn()
        .query_row(
            "SELECT data FROM home_layout WHERE id = 'pin:abc'",
            [],
            |r| r.get(0),
        )
        .expect("row");
    assert_eq!(data, "{}");
}

#[test]
fn f003_ac003_songs_and_lyrics_are_not_tombstoned_and_lyrics_key_is_song_and_source() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    c.execute("INSERT INTO songs (id, title) VALUES ('s1', 'T')", [])
        .expect("song");
    let (artist, dur, video, primary): (String, i64, i64, String) = c
        .query_row(
            "SELECT artist_name, duration_sec, is_video, primary_artist FROM songs WHERE id = 's1'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .expect("defaults");
    assert_eq!(
        (artist.as_str(), dur, video, primary.as_str()),
        ("", 0, 0, "")
    );
    c.execute(
        "INSERT INTO lyrics (song_id, source, format, body, fetched_at) VALUES ('s1', 'lrclib', 'lrc', 'x', 1)",
        [],
    )
    .expect("lyrics");
    c.execute(
        "INSERT INTO lyrics (song_id, source, format, body, fetched_at) VALUES ('s1', 'ytm', 'lrc', 'y', 1)",
        [],
    )
    .expect("other source");
    let dup = c.execute(
        "INSERT INTO lyrics (song_id, source, format, body, fetched_at) VALUES ('s1', 'ytm', 'lrc', 'z', 2)",
        [],
    );
    assert!(dup.is_err());
}

#[test]
fn f003_ac003_primary_keys_refuse_duplicates_on_every_keyed_table() {
    let db = Db::open_in_memory().expect("open");
    let c = db.conn();
    let pairs = [
        "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('k', 1, 1)",
        "INSERT INTO playlists (id, title, created_at, updated_at, changed_at) VALUES ('k', 't', 1, 1, 1)",
        "INSERT INTO folders (id, name, created_at, changed_at) VALUES ('k', 'n', 1, 1)",
        "INSERT INTO saved_albums (id, title, saved_at, changed_at) VALUES ('k', 't', 1, 1)",
        "INSERT INTO saved_playlists (id, title, saved_at, changed_at) VALUES ('k', 't', 1, 1)",
        "INSERT INTO starred_artists (id, name, starred_at, changed_at) VALUES ('k', 'n', 1, 1)",
        "INSERT INTO home_layout (id, position, changed_at) VALUES ('k', 0, 1)",
        "INSERT INTO podcast_shows (id, kind, title, followed_at, changed_at) VALUES ('k', 'rss', 't', 1, 1)",
        "INSERT INTO episode_progress (episode_id, position_ms, changed_at) VALUES ('k', 1, 1)",
        "INSERT INTO downloads (song_id, title, downloaded_at, changed_at) VALUES ('k', 't', 1, 1)",
        "INSERT INTO songs (id, title) VALUES ('k', 't')",
    ];
    for sql in pairs {
        c.execute(sql, [])
            .unwrap_or_else(|e| panic!("first insert failed: {sql}: {e}"));
        assert!(c.execute(sql, []).is_err(), "duplicate key accepted: {sql}");
    }
}

// ---- secure_delete (what AC-006 sign-out relies on) ----

#[test]
fn f003_ac003_deleted_text_does_not_stay_in_the_file() {
    let dir = Dir::new();
    let path = dir.file("prism.db");
    let secret = "ZZ-SECRET-MARKER-9f3a1c-ZZ";
    {
        let db = open(&path);
        db.conn()
            .execute(
                "INSERT INTO lyrics (song_id, source, format, body, fetched_at) VALUES ('s', 'x', 'lrc', ?1, 1)",
                [secret],
            )
            .expect("insert");
        db.conn().execute("DELETE FROM lyrics", []).expect("delete");
        db.conn()
            .execute_batch("PRAGMA wal_checkpoint(TRUNCATE);")
            .expect("checkpoint");
    }
    let mut bytes = std::fs::read(&path).expect("read db");
    let wal = dir.file("prism.db-wal");
    if wal.exists() {
        bytes.extend(std::fs::read(&wal).expect("read wal"));
    }
    let found = bytes.windows(secret.len()).any(|w| w == secret.as_bytes());
    assert!(!found, "deleted text still in the db file");
}

// ---- missing folder ----

#[test]
fn f003_ac003_missing_parent_folder_is_an_error_not_a_created_folder() {
    let dir = Dir::new();
    let path = dir.0.join("no_such_dir").join("prism.db");
    match Db::open(&path) {
        Err(DbError::Sqlite(_)) => {}
        Err(other) => panic!("expected Sqlite error, got {other:?}"),
        Ok(_) => panic!("expected an error"),
    }
    assert!(!dir.0.join("no_such_dir").exists());
}

#[test]
fn f003_ac003_sqlite_error_converts_into_db_error() {
    let e: DbError = rusqlite::Error::QueryReturnedNoRows.into();
    assert!(matches!(e, DbError::Sqlite(_)));
    assert!(!e.to_string().is_empty());
}

// ---- Send ----

#[test]
fn f003_ac003_db_can_move_to_another_thread() {
    fn is_send<T: Send>() {}
    is_send::<Db>();
    let db = Db::open_in_memory().expect("open");
    let v = std::thread::spawn(move || db.user_version().expect("version"))
        .join()
        .expect("join");
    assert_eq!(v, SCHEMA_VERSION);
}

//! S1.1 edge cases: empty, wrong, too much, twice, at once, without access. Groundwork for F-003 AC-003.

use prism_core::db::{Db, DbError, MIGRATIONS, SCHEMA_VERSION, SYNCED_TABLES, migrate_steps};
use rusqlite::Connection;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU32, Ordering};

static COUNTER: AtomicU32 = AtomicU32::new(0);

struct Dir(PathBuf);

impl Dir {
    fn new() -> Dir {
        let n = COUNTER.fetch_add(1, Ordering::SeqCst);
        let p = std::env::temp_dir().join(format!("prism_dbedge_{}_{}", std::process::id(), n));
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

fn version(c: &Connection) -> i64 {
    c.query_row("PRAGMA user_version", [], |r| r.get(0))
        .expect("version")
}

fn tables(c: &Connection) -> Vec<String> {
    let mut st = c
        .prepare("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")
        .expect("prepare");
    st.query_map([], |r| r.get::<_, String>(0))
        .expect("q")
        .map(|r| r.expect("row"))
        .collect()
}

/// (synced table, a valid insert with `changed_at` and `deleted` left to the caller via `{tail}`)
/// Each entry: (table, columns, values) without changed_at/deleted.
const ROWS: &[(&str, &str, &str)] = &[
    ("likes", "song_id, liked_at", "'a', 1"),
    ("plays", "song_id, played_at, played_ms", "'a', 1, 1"),
    (
        "playlists",
        "id, title, created_at, updated_at",
        "'a', 't', 1, 1",
    ),
    ("folders", "id, name, created_at", "'a', 'n', 1"),
    ("saved_albums", "id, title, saved_at", "'a', 't', 1"),
    ("saved_playlists", "id, title, saved_at", "'a', 't', 1"),
    ("starred_artists", "id, name, starred_at", "'a', 'n', 1"),
    ("prefs", "store, key, value", "'s', 'k', 'b:1'"),
    ("home_layout", "id, position", "'a', 0"),
    (
        "podcast_shows",
        "id, kind, title, followed_at",
        "'a', 'rss', 't', 1",
    ),
    ("episode_progress", "episode_id, position_ms", "'a', 0"),
    ("downloads", "song_id, title, downloaded_at", "'a', 't', 1"),
];

#[test]
fn rows_table_covers_every_synced_table() {
    let names: Vec<&str> = ROWS.iter().map(|r| r.0).collect();
    assert_eq!(names, SYNCED_TABLES);
}

#[test]
fn every_synced_table_accepts_a_row_with_changed_at_and_defaults_deleted_to_zero() {
    let db = Db::open_in_memory().expect("open");
    for (t, cols, vals) in ROWS {
        db.conn()
            .execute(
                &format!("INSERT INTO {t} ({cols}, changed_at) VALUES ({vals}, 5)"),
                [],
            )
            .unwrap_or_else(|e| panic!("{t}: {e}"));
        let d: i64 = db
            .conn()
            .query_row(&format!("SELECT deleted FROM {t}"), [], |r| r.get(0))
            .expect("deleted");
        assert_eq!(d, 0, "{t}");
    }
}

#[test]
fn every_synced_table_refuses_a_row_without_changed_at() {
    let db = Db::open_in_memory().expect("open");
    for (t, cols, vals) in ROWS {
        let r = db
            .conn()
            .execute(&format!("INSERT INTO {t} ({cols}) VALUES ({vals})"), []);
        assert!(r.is_err(), "{t} accepted a row without changed_at");
    }
}

#[test]
fn every_synced_table_refuses_deleted_two_and_minus_one_and_null() {
    let db = Db::open_in_memory().expect("open");
    for (t, cols, vals) in ROWS {
        for bad in ["2", "-1", "NULL"] {
            let r = db.conn().execute(
                &format!("INSERT INTO {t} ({cols}, changed_at, deleted) VALUES ({vals}, 5, {bad})"),
                [],
            );
            assert!(r.is_err(), "{t} accepted deleted = {bad}");
        }
    }
}

#[test]
fn every_synced_table_refuses_the_same_key_twice_and_stays_at_one_row() {
    let db = Db::open_in_memory().expect("open");
    for (t, cols, vals) in ROWS {
        let sql = format!("INSERT INTO {t} ({cols}, changed_at) VALUES ({vals}, 5)");
        db.conn().execute(&sql, []).expect("first");
        assert!(
            db.conn().execute(&sql, []).is_err(),
            "{t} took the same row twice"
        );
        let n: i64 = db
            .conn()
            .query_row(&format!("SELECT count(*) FROM {t}"), [], |r| r.get(0))
            .expect("n");
        assert_eq!(n, 1, "{t}");
    }
}

#[test]
fn song_needs_a_title() {
    let db = Db::open_in_memory().expect("open");
    assert!(
        db.conn()
            .execute("INSERT INTO songs (id) VALUES ('a')", [])
            .is_err()
    );
    assert!(
        db.conn()
            .execute("INSERT INTO songs (id, title) VALUES ('a', NULL)", [])
            .is_err()
    );
    // empty title is a value, not null
    db.conn()
        .execute("INSERT INTO songs (id, title) VALUES ('a', '')", [])
        .expect("empty title");
}

#[test]
fn song_defaults_match_the_plan() {
    let db = Db::open_in_memory().expect("open");
    db.conn()
        .execute("INSERT INTO songs (id, title) VALUES ('a', 't')", [])
        .expect("insert");
    let (artist, dur, vid, prim): (String, i64, i64, String) = db
        .conn()
        .query_row(
            "SELECT artist_name, duration_sec, is_video, primary_artist FROM songs",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .expect("row");
    assert_eq!((artist.as_str(), dur, vid, prim.as_str()), ("", 0, 0, ""));
}

#[test]
fn text_survives_unicode_emoji_quotes_nul_and_sql_characters() {
    let db = Db::open_in_memory().expect("open");
    let nasty = [
        "Bjork - Jóga ✨🎵",
        "日本語のタイトル",
        "'; DROP TABLE songs; --",
        "quote\" and 'single' and \\ back",
        "line\nbreak\ttab",
        "nul\0inside",
        "",
    ];
    for (i, t) in nasty.iter().enumerate() {
        db.conn()
            .execute(
                "INSERT INTO songs (id, title) VALUES (?1, ?2)",
                rusqlite::params![format!("id{i}"), t],
            )
            .expect("insert");
        let back: String = db
            .conn()
            .query_row(
                "SELECT title FROM songs WHERE id = ?1",
                [format!("id{i}")],
                |r| r.get(0),
            )
            .expect("read");
        assert_eq!(&back, t);
    }
    assert!(tables(db.conn()).contains(&"songs".to_string()));
}

#[test]
fn big_numbers_fit_times_up_to_i64_max() {
    let db = Db::open_in_memory().expect("open");
    db.conn()
        .execute(
            "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('a', ?1, ?1)",
            [i64::MAX],
        )
        .expect("insert");
    let v: i64 = db
        .conn()
        .query_row("SELECT changed_at FROM likes", [], |r| r.get(0))
        .expect("read");
    assert_eq!(v, i64::MAX);
}

#[test]
fn ten_thousand_plays_in_one_transaction_and_the_index_serves_a_range() {
    let mut db = Db::open_in_memory().expect("open");
    let tx = db.conn_mut().transaction().expect("tx");
    for i in 0..10_000i64 {
        tx.execute(
            "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES (?1, ?2, 1000, ?2)",
            rusqlite::params![format!("s{}", i % 50), i],
        )
        .expect("insert");
    }
    tx.commit().expect("commit");
    let n: i64 = db
        .conn()
        .query_row("SELECT count(*) FROM plays", [], |r| r.get(0))
        .expect("n");
    assert_eq!(n, 10_000);
    let plan: String = db
        .conn()
        .query_row(
            "EXPLAIN QUERY PLAN SELECT * FROM plays WHERE played_at BETWEEN 10 AND 20",
            [],
            |r| r.get(3),
        )
        .expect("plan");
    assert!(plan.contains("plays_played_at"), "{plan}");
}

#[test]
fn same_song_played_at_two_times_is_two_plays_and_same_time_two_songs_too() {
    let db = Db::open_in_memory().expect("open");
    for (s, t) in [("a", 1), ("a", 2), ("b", 1)] {
        db.conn()
            .execute(
                "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES (?1, ?2, 1, 1)",
                rusqlite::params![s, t],
            )
            .expect("insert");
    }
}

#[test]
fn playlist_position_is_unique_but_a_song_may_repeat_in_one_playlist() {
    let db = Db::open_in_memory().expect("open");
    db.conn()
        .execute("INSERT INTO playlists (id, title, created_at, updated_at, changed_at) VALUES ('p','t',1,1,1)", [])
        .expect("playlist");
    let ins = |pos: i64, song: &str| {
        db.conn().execute(
            "INSERT INTO playlist_songs (playlist_id, position, song_id) VALUES ('p', ?1, ?2)",
            rusqlite::params![pos, song],
        )
    };
    ins(0, "a").expect("0");
    ins(1, "a").expect("same song, other slot");
    assert!(ins(1, "b").is_err(), "slot 1 taken");
}

#[test]
fn cascade_and_foreign_keys_hold_on_a_file_db_after_reopen() {
    let dir = Dir::new();
    let path = dir.file("p.db");
    {
        let db = Db::open(&path).expect("open");
        db.conn()
            .execute(
                "INSERT INTO folders (id, name, created_at, changed_at) VALUES ('f','n',1,1)",
                [],
            )
            .expect("folder");
        db.conn()
            .execute("INSERT INTO folder_playlists (folder_id, position, playlist_id) VALUES ('f',0,'p')", [])
            .expect("child");
    }
    let db = Db::open(&path).expect("reopen");
    let fk: i64 = db
        .conn()
        .query_row("PRAGMA foreign_keys", [], |r| r.get(0))
        .expect("fk");
    assert_eq!(fk, 1);
    assert!(db
        .conn()
        .execute(
            "INSERT INTO folder_playlists (folder_id, position, playlist_id) VALUES ('nope',0,'p')",
            []
        )
        .is_err());
    db.conn()
        .execute("DELETE FROM folders", [])
        .expect("delete");
    let n: i64 = db
        .conn()
        .query_row("SELECT count(*) FROM folder_playlists", [], |r| r.get(0))
        .expect("n");
    assert_eq!(n, 0);
}

// ---- open: wrong, empty, no access ----

#[test]
fn zero_byte_file_is_migrated() {
    let dir = Dir::new();
    let path = dir.file("empty.db");
    std::fs::write(&path, b"").expect("write");
    let db = Db::open(&path).expect("open");
    assert_eq!(db.user_version().expect("v"), SCHEMA_VERSION);
}

#[test]
fn file_that_is_not_sqlite_is_an_error_and_is_not_overwritten() {
    let dir = Dir::new();
    let path = dir.file("junk.db");
    let junk = b"this is definitely not a sqlite database, just a long enough line of text to fill a header....";
    std::fs::write(&path, junk).expect("write");
    match Db::open(&path) {
        Err(DbError::Sqlite(_)) => {}
        Err(o) => panic!("expected Sqlite error, got {o:?}"),
        Ok(_) => panic!("opened junk as a database"),
    }
    assert_eq!(std::fs::read(&path).expect("read"), junk);
}

#[test]
fn a_folder_in_place_of_the_file_is_an_error() {
    let dir = Dir::new();
    let path = dir.file("a_dir.db");
    std::fs::create_dir(&path).expect("mkdir");
    assert!(Db::open(&path).is_err());
}

#[test]
fn empty_path_does_not_panic() {
    // SQLite treats "" as a private temp database; either outcome is fine, a panic is not.
    let r = Db::open(std::path::Path::new(""));
    if let Ok(db) = r {
        assert_eq!(db.user_version().expect("v"), SCHEMA_VERSION);
    }
}

#[test]
fn path_with_spaces_and_unicode_works() {
    let dir = Dir::new();
    let sub = dir.file("mi música ✨ 日本");
    std::fs::create_dir(&sub).expect("mkdir");
    let db = Db::open(&sub.join("prism data.db")).expect("open");
    assert_eq!(db.user_version().expect("v"), SCHEMA_VERSION);
}

#[test]
fn read_only_file_is_an_error_or_works_but_never_panics_and_keeps_data() {
    let dir = Dir::new();
    let path = dir.file("ro.db");
    {
        let db = Db::open(&path).expect("open");
        db.conn()
            .execute(
                "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('a',1,1)",
                [],
            )
            .expect("row");
        db.conn()
            .execute_batch("PRAGMA wal_checkpoint(TRUNCATE);")
            .expect("cp");
    }
    let mut perm = std::fs::metadata(&path).expect("meta").permissions();
    perm.set_readonly(true);
    std::fs::set_permissions(&path, perm.clone()).expect("ro");
    let r = Db::open(&path);
    #[allow(clippy::permissions_set_readonly_false)]
    {
        perm.set_readonly(false);
        let _ = std::fs::set_permissions(&path, perm);
    }
    if let Err(e) = r {
        assert!(matches!(e, DbError::Sqlite(_)), "{e:?}");
    }
    let c = Connection::open(&path).expect("plain");
    let n: i64 = c
        .query_row("SELECT count(*) FROM likes", [], |r| r.get(0))
        .expect("n");
    assert_eq!(n, 1);
}

// ---- twice ----

#[test]
fn two_handles_on_one_file_see_each_others_commits() {
    let dir = Dir::new();
    let path = dir.file("two.db");
    let a = Db::open(&path).expect("a");
    let b = Db::open(&path).expect("b");
    a.conn()
        .execute(
            "INSERT INTO likes (song_id, liked_at, changed_at) VALUES ('a',1,1)",
            [],
        )
        .expect("insert");
    let n: i64 = b
        .conn()
        .query_row("SELECT count(*) FROM likes", [], |r| r.get(0))
        .expect("n");
    assert_eq!(n, 1);
}

#[test]
fn reopen_ten_times_changes_nothing() {
    let dir = Dir::new();
    let path = dir.file("again.db");
    for _ in 0..10 {
        let db = Db::open(&path).expect("open");
        assert_eq!(db.user_version().expect("v"), SCHEMA_VERSION);
    }
    let c = Connection::open(&path).expect("plain");
    assert_eq!(tables(&c).len(), prism_core::db::TABLES.len());
}

// ---- at once ----

#[test]
fn eight_threads_open_the_same_new_file_at_once() {
    let dir = Dir::new();
    let path = dir.file("race.db");
    let barrier = std::sync::Arc::new(std::sync::Barrier::new(8));
    let handles: Vec<_> = (0..8)
        .map(|_| {
            let p = path.clone();
            let b = barrier.clone();
            std::thread::spawn(move || {
                b.wait();
                Db::open(&p)
                    .map(|d| d.user_version().expect("v"))
                    .map_err(|e| format!("{e:?}"))
            })
        })
        .collect();
    for h in handles {
        let r = h.join().expect("join");
        assert_eq!(r, Ok(SCHEMA_VERSION), "a racing opener failed");
    }
    let c = Connection::open(&path).expect("plain");
    assert_eq!(version(&c), SCHEMA_VERSION as i64);
    assert_eq!(tables(&c).len(), prism_core::db::TABLES.len());
}

#[test]
fn four_writers_at_once_lose_no_row_within_the_busy_timeout() {
    let dir = Dir::new();
    let path = dir.file("writers.db");
    drop(Db::open(&path).expect("create"));
    let handles: Vec<_> = (0..4)
        .map(|t| {
            let p = path.clone();
            std::thread::spawn(move || {
                let db = Db::open(&p).expect("open");
                for i in 0..100i64 {
                    db.conn()
                        .execute(
                            "INSERT INTO plays (song_id, played_at, played_ms, changed_at) VALUES (?1, ?2, 1, 1)",
                            rusqlite::params![format!("t{t}"), i],
                        )
                        .expect("insert under contention");
                }
            })
        })
        .collect();
    for h in handles {
        h.join().expect("join");
    }
    let db = Db::open(&path).expect("open");
    let n: i64 = db
        .conn()
        .query_row("SELECT count(*) FROM plays", [], |r| r.get(0))
        .expect("n");
    assert_eq!(n, 400);
}

// ---- migrate_steps ----

#[test]
fn step_with_two_statements_rolls_back_the_first_when_the_second_fails() {
    let mut c = Connection::open_in_memory().expect("open");
    let r = migrate_steps(&mut c, &["CREATE TABLE a(x); CREATE TABLE a(x);"]);
    assert!(matches!(r, Err(DbError::Sqlite(_))));
    assert_eq!(version(&c), 0);
    assert!(tables(&c).is_empty());
}

#[test]
fn failed_step_in_the_middle_leaves_the_version_of_the_last_good_step_and_a_retry_resumes() {
    let mut c = Connection::open_in_memory().expect("open");
    let bad = [
        "CREATE TABLE a(x);",
        "CREATE TABLE b(x); SELECT nope();",
        "CREATE TABLE c(x);",
    ];
    assert!(migrate_steps(&mut c, &bad).is_err());
    assert_eq!(version(&c), 1);
    assert_eq!(tables(&c), vec!["a".to_string()]);
    let good = [
        "CREATE TABLE a(x);",
        "CREATE TABLE b(x);",
        "CREATE TABLE c(x);",
    ];
    migrate_steps(&mut c, &good).expect("retry");
    assert_eq!(version(&c), 3);
    assert_eq!(tables(&c), vec!["a", "b", "c"]);
}

#[test]
fn half_made_schema_at_version_zero_fails_whole_and_leaves_no_new_tables() {
    let mut c = Connection::open_in_memory().expect("open");
    c.execute_batch("CREATE TABLE likes(x);")
        .expect("pre-existing");
    assert!(migrate_steps(&mut c, MIGRATIONS).is_err());
    assert_eq!(version(&c), 0);
    assert_eq!(tables(&c), vec!["likes".to_string()]);
}

#[test]
fn zero_steps_on_a_current_db_is_too_new_and_writes_nothing() {
    let mut c = Connection::open_in_memory().expect("open");
    migrate_steps(&mut c, MIGRATIONS).expect("v1");
    match migrate_steps(&mut c, &[]) {
        Err(DbError::TooNew {
            found: 1,
            supported: 0,
        }) => {}
        other => panic!("got {other:?}"),
    }
    assert_eq!(version(&c), 1);
    assert_eq!(tables(&c).len(), prism_core::db::TABLES.len());
}

#[test]
fn too_new_by_one_is_refused_and_exact_is_fine() {
    let mut c = Connection::open_in_memory().expect("open");
    c.execute_batch(&format!("PRAGMA user_version = {};", SCHEMA_VERSION + 1))
        .expect("set");
    assert!(matches!(
        migrate_steps(&mut c, MIGRATIONS),
        Err(DbError::TooNew {
            found: 2,
            supported: 1
        })
    ));
    c.execute_batch(&format!("PRAGMA user_version = {};", SCHEMA_VERSION))
        .expect("set");
    migrate_steps(&mut c, MIGRATIONS).expect("at version: no-op, tables absent is not checked");
}

#[test]
fn secure_delete_is_on_for_a_second_handle_too() {
    let dir = Dir::new();
    let path = dir.file("sd.db");
    let _a = Db::open(&path).expect("a");
    let b = Db::open(&path).expect("b");
    let sd: i64 = b
        .conn()
        .query_row("PRAGMA secure_delete", [], |r| r.get(0))
        .expect("sd");
    assert_eq!(sd, 1);
}

#[test]
fn tombstone_text_survives_but_a_hard_deleted_note_does_not_stay_in_the_file() {
    let dir = Dir::new();
    let path = dir.file("td.db");
    let marker = "YY-HARD-DELETED-MARKER-77c2-YY";
    {
        let db = Db::open(&path).expect("open");
        db.conn()
            .execute(
                "INSERT INTO playlists (id, title, description, created_at, updated_at, changed_at) VALUES ('p', 't', ?1, 1, 1, 1)",
                [marker],
            )
            .expect("insert");
        db.conn()
            .execute("DELETE FROM playlists", [])
            .expect("delete");
        db.conn()
            .execute_batch("PRAGMA wal_checkpoint(TRUNCATE);")
            .expect("cp");
    }
    let bytes = std::fs::read(&path).expect("read");
    assert!(!bytes.windows(marker.len()).any(|w| w == marker.as_bytes()));
}

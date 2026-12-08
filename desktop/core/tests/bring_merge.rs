//! Bring receive, the merge (plan S1.4, F-009 AC-006 "nothing changes" and part of AC-003 "additions arrive"): what a
//! phone's bundle adds to the PC's database, in one transaction, by the rules of Android's `BringOver.merge` and
//! `PrismLibrary.mergeFrom`. The bundle is `tests/fixtures/sync/bring/bring.zip`, made by Android's real
//! `Backup.writeBring` (`BringFixtureTest.kt`).
//!
//! The interface these tests hold `prism_core::sync` to (plan S1.4, Interface):
//! - `sync::bundle::{read_bring, BringContent, BringHistory}`.
//! - `sync::merge::{merge, BringMerged}`; `merge(db, content, now_ms)` is one `IMMEDIATE` transaction, rolled back on
//!   any error; every row written to a synced table gets `changed_at = now_ms`, `deleted = 0`; a row left as it was
//!   keeps its `changed_at`. (`songs`, `playlist_songs` and `folder_playlists` are not synced: no such columns.)
//!
//! The counts the fixture gives, worked out from the content in `BringFixtureTest.kt` and the plan's rules:
//! songs 3 (`a`, `b`, `c`; the `local:` song, the 10-character id and the repeat of `a` are out), likes 1 (`a`), plays 2
//! (`a` once although it came twice, `b`; the plays of the `local:` song, of a stranger and at time 0 are out), prefs 7
//! (`favorites` and `starred_first`, one `song_versions`, one `lyric_offsets`, one `best_part_mine`, one `exclusions`,
//! one `dislikes`), playlists 2 (the `prism:` ones), albums 2. The Look is stored too (D-039) and is not counted.

use prism_core::db::{Db, DbError, TABLES};
use prism_core::sync::bundle::{BringContent, BringHistory, read_bring};
use prism_core::sync::merge::{BringMerged, merge};
use rusqlite::types::ValueRef;
use std::path::PathBuf;

const NOW: i64 = 1_800_000_000_000;
const LATER: i64 = 1_800_000_009_999;
const A: &str = "aaaaaaaaaaa";
const B: &str = "bbbbbbbbbbb";
const C: &str = "ccccccccccc";
const D: &str = "ddddddddddd";
const E: &str = "eeeeeeeeeee";

// ------------------------------------------------------------------------------------------------ helpers

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("tests/fixtures/sync/bring")
        .join(name)
}

fn content() -> BringContent {
    let bytes = std::fs::read(fixture("bring.zip")).expect("bring.zip");
    read_bring(&bytes).expect("bring.zip reads")
}

fn fixture_counts() -> BringMerged {
    BringMerged {
        songs: 3,
        likes: 1,
        plays: 2,
        prefs: 7,
        playlists: 2,
        albums: 2,
    }
}

fn db() -> Db {
    Db::open_in_memory().expect("in-memory db")
}

fn show(v: ValueRef<'_>) -> String {
    match v {
        ValueRef::Null => "NULL".into(),
        ValueRef::Integer(n) => n.to_string(),
        ValueRef::Real(f) => f.to_string(),
        ValueRef::Text(t) => String::from_utf8_lossy(t).into_owned(),
        ValueRef::Blob(b) => format!("blob:{}", b.len()),
    }
}

/// Every row of a query, every column as text (`NULL` for null).
fn q(db: &Db, sql: &str) -> Vec<Vec<String>> {
    let mut st = db
        .conn()
        .prepare(sql)
        .unwrap_or_else(|e| panic!("{sql}: {e}"));
    let n = st.column_count();
    st.query_map([], |r| {
        (0..n)
            .map(|i| Ok(show(r.get_ref(i)?)))
            .collect::<Result<Vec<_>, _>>()
    })
    .unwrap()
    .map(|r| r.unwrap())
    .collect()
}

fn row(cells: &[&str]) -> Vec<String> {
    cells.iter().map(|c| c.to_string()).collect()
}

fn count(db: &Db, table: &str) -> i64 {
    db.conn()
        .query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get(0))
        .unwrap()
}

/// Every `TABLES` table's rows, in row order: "db unchanged" means two of these are equal.
fn snapshot(db: &Db) -> Vec<(String, Vec<Vec<String>>)> {
    TABLES
        .iter()
        .map(|t| {
            (
                t.to_string(),
                q(db, &format!("SELECT * FROM {t} ORDER BY rowid")),
            )
        })
        .collect()
}

fn run(db: &mut Db, c: &BringContent, now: i64) -> BringMerged {
    merge(db, c, now).expect("merge")
}

fn exec(db: &Db, sql: &str) {
    db.conn()
        .execute_batch(sql)
        .unwrap_or_else(|e| panic!("{sql}: {e}"));
}

fn song_row(db: &Db, id: &str, title: &str) {
    exec(
        db,
        &format!("INSERT INTO songs (id, title) VALUES ('{id}', '{title}')"),
    );
}

/// A bundle that holds only this library text.
fn library_only(text: String) -> BringContent {
    BringContent {
        history: BringHistory::default(),
        prefs: vec![],
        library: Some(text),
        look: None,
    }
}

// ------------------------------------------------------------------------------------------------ into an empty db

#[test]
fn f009_ac006_f009_ac003_merge_into_an_empty_db_gives_the_fixtures_counts_and_rows() {
    let mut db = db();
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(merged, fixture_counts());

    let n = NOW.to_string();
    let t300 = "T".repeat(300);
    let ten: Vec<String> = (1..=10)
        .map(|i| format!(r#"{{"name":"Artist {i}","id":"UCa{i}"}}"#))
        .collect();
    let ten_names: Vec<String> = (1..=10).map(|i| format!("Artist {i}")).collect();
    let ten_json = format!("[{}]", ten.join(","));
    let ten_text = ten_names.join(", ");

    // Songs: cleaned as Android's `clean` does. `e` came with the smart list.
    assert_eq!(
        q(
            &db,
            "SELECT id, title, artist_name, artist_id, album_title, album_id, duration_sec, thumbnail, is_video, \
             primary_artist, artists_json FROM songs ORDER BY id"
        ),
        vec![
            row(&[
                A,
                "First title",
                "Tyler, The Creator, Frank",
                "UC1",
                "Album One",
                "MPREb_1",
                "200",
                "https://lh3.googleusercontent.com/abc",
                "0",
                "Tyler, The Creator",
                r#"[{"name":"Tyler, The Creator","id":"UC1"},{"name":"Frank"}]"#,
            ]),
            row(&[
                B,
                &t300,
                "A, B",
                "UC2",
                "NULL",
                "NULL",
                "120",
                "NULL",
                "0",
                "A",
                r#"[{"name":"A","id":"UC2"},{"name":"B"}]"#,
            ]),
            row(&[
                C,
                "Twelve voices",
                &ten_text,
                "UCa1",
                "NULL",
                "NULL",
                "90",
                "NULL",
                "0",
                "Artist 1",
                &ten_json,
            ]),
            row(&[
                E,
                "Smart one",
                "Smart artist",
                "UC5",
                "NULL",
                "NULL",
                "30",
                "NULL",
                "0",
                "Smart artist",
                r#"[{"name":"Smart artist","id":"UC5"}]"#,
            ]),
        ]
    );

    assert_eq!(
        q(
            &db,
            "SELECT song_id, liked_at, changed_at, deleted FROM likes"
        ),
        vec![row(&[A, "1700000000000", &n, "0"])]
    );

    let s80 = "s".repeat(80);
    assert_eq!(
        q(
            &db,
            "SELECT song_id, played_at, played_ms, source, excluded, changed_at, deleted FROM plays ORDER BY played_at"
        ),
        vec![
            row(&[A, "1700000100000", "180000", "radio", "0", &n, "0"]),
            row(&[B, "1700000200000", "86400000", &s80, "1", &n, "0"]),
        ]
    );

    // Prefs: only the six stores; no `local:` key, no 301-character key, no `x:1` value, no `account`, no
    // `connect_handoff`. The Look is in `looks` (D-039).
    let favorites = concat!(
        r#"s:[{"id":"UC9","name":"Nine","thumbnail":null,"at":1700000005000},"#,
        r#"{"id":"UC1","name":"Tyler, The Creator","thumbnail":"https://lh3.googleusercontent.com/t","at":1700000000000}]"#
    );
    assert_eq!(
        q(
            &db,
            "SELECT store, key, value, changed_at, deleted FROM prefs ORDER BY store, key"
        ),
        vec![
            row(&["artist_prefs", "favorites", favorites, &n, "0"]),
            row(&["artist_prefs", "starred_first", "b:true", &n, "0"]),
            row(&["best_part_mine", A, "l:42000", &n, "0"]),
            row(&["dislikes", "ids", &format!(r#"ss:["{D}"]"#), &n, "0"]),
            row(&[
                "exclusions",
                "artists",
                r#"s:[{"id":"UCx","name":"Some Artist","thumbnail":null}]"#,
                &n,
                "0"
            ]),
            row(&["looks", "brought", "s:LOOK-CODE-1", &n, "0"]),
            row(&["lyric_offsets", A, "i:250", &n, "0"]),
            row(&["song_versions", A, &format!("s:{B}"), &n, "0"]),
        ]
    );

    // Library.
    assert_eq!(
        q(
            &db,
            "SELECT id, title, description, smart_json, created_at, updated_at, changed_at, deleted FROM playlists ORDER BY id"
        ),
        vec![
            row(&[
                "prism:one",
                "Road trip",
                "Long drive",
                "NULL",
                "1700000000000",
                "1700000500000",
                &n,
                "0"
            ]),
            row(&[
                "prism:smart",
                "Most played",
                "",
                r#"{"rules":[],"match":"ALL","sort":"MOST_PLAYED","limit":50}"#,
                "1700000001000",
                "1700000600000",
                &n,
                "0"
            ]),
        ]
    );
    // The `local:` song and the repeat are out; positions run from 0.
    assert_eq!(
        q(
            &db,
            "SELECT playlist_id, position, song_id FROM playlist_songs ORDER BY playlist_id, position"
        ),
        vec![
            row(&["prism:one", "0", A]),
            row(&["prism:one", "1", B]),
            row(&["prism:smart", "0", E]),
        ]
    );
    assert_eq!(
        q(
            &db,
            "SELECT id, title, subtitle, thumbnail, playlist_id, saved_at, changed_at, deleted FROM saved_albums ORDER BY id"
        ),
        vec![
            row(&[
                "MPREb_1",
                "Album One",
                "Album - Someone",
                "https://lh3.googleusercontent.com/al",
                "OLAK5uy_1",
                "1700000700000",
                &n,
                "0"
            ]),
            row(&[
                "MPREb_2",
                "Album Two",
                "Album - Other",
                "NULL",
                "NULL",
                "1700000800000",
                &n,
                "0"
            ]),
        ]
    );
    assert_eq!(
        q(
            &db,
            "SELECT id, title, subtitle, thumbnail, saved_at, changed_at, deleted FROM saved_playlists"
        ),
        vec![row(&[
            "VLPLsaved1",
            "Saved one",
            "Playlist",
            "https://i.ytimg.com/p",
            "1700000900000",
            &n,
            "0"
        ])]
    );
    assert_eq!(
        q(
            &db,
            "SELECT id, name, created_at, changed_at, deleted FROM folders"
        ),
        vec![row(&["folder1", "Mixes", "1700001000000", &n, "0"])]
    );
    assert_eq!(
        q(
            &db,
            "SELECT folder_id, position, playlist_id FROM folder_playlists ORDER BY position"
        ),
        vec![
            row(&["folder1", "0", "prism:one"]),
            row(&["folder1", "1", "PLsaved1"]),
        ]
    );

    // What Bring never carries to these tables.
    for t in [
        "starred_artists",
        "downloads",
        "podcast_shows",
        "episode_progress",
        "home_layout",
        "lyrics",
    ] {
        assert_eq!(count(&db, t), 0, "{t} stays empty");
    }
}

#[test]
fn f009_ac006_merging_the_same_bundle_twice_changes_nothing() {
    let mut db = db();
    run(&mut db, &content(), NOW);
    let before = snapshot(&db);
    let second = run(&mut db, &content(), LATER);
    assert_eq!(
        second,
        BringMerged::default(),
        "bringing again adds nothing"
    );
    assert_eq!(snapshot(&db), before, "changed_at included");
}

#[test]
fn f009_ac006_a_bundle_without_a_look_writes_no_looks_row() {
    let mut db = db();
    let mut c = content();
    c.look = None;
    run(&mut db, &c, NOW);
    assert_eq!(count(&db, "prefs"), 7, "the seven brought values only");
    assert!(q(&db, "SELECT 1 FROM prefs WHERE store = 'looks'").is_empty());
}

// ------------------------------------------------------------------------------------------------ onto existing rows

#[test]
fn f009_ac003_a_live_like_keeps_the_earlier_time_and_is_not_rewritten() {
    let mut db = db();
    song_row(&db, A, "Mine");
    exec(
        &db,
        &format!("INSERT INTO likes VALUES ('{A}', 1600000000000, 5, 0)"),
    );
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(
        merged.likes, 0,
        "a like that was already there is not added"
    );
    assert_eq!(
        q(
            &db,
            "SELECT song_id, liked_at, changed_at, deleted FROM likes"
        ),
        vec![row(&[A, "1600000000000", "5", "0"])],
        "an earlier like stays, changed_at too"
    );
}

#[test]
fn f009_ac003_a_live_like_takes_the_bundles_earlier_time() {
    let mut db = db();
    song_row(&db, A, "Mine");
    exec(
        &db,
        &format!("INSERT INTO likes VALUES ('{A}', 1800000000000, 5, 0)"),
    );
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(merged.likes, 0);
    assert_eq!(
        q(
            &db,
            "SELECT song_id, liked_at, changed_at, deleted FROM likes"
        ),
        vec![row(&[A, "1700000000000", &NOW.to_string(), "0"])]
    );
}

#[test]
fn f009_ac003_a_tombstoned_like_playlist_and_saved_album_stay_removed_and_unchanged() {
    let mut db = db();
    song_row(&db, A, "Mine");
    exec(
        &db,
        &format!(
            "INSERT INTO likes VALUES ('{A}', 1650000000000, 5, 1);\
             INSERT INTO playlists (id, title, description, created_at, updated_at, changed_at, deleted) \
               VALUES ('prism:one', 'Old', '', 1, 1, 5, 1);\
             INSERT INTO saved_albums (id, title, subtitle, saved_at, changed_at, deleted) \
               VALUES ('MPREb_1', 'Old album', '', 1, 5, 1);"
        ),
    );
    let likes = q(&db, "SELECT * FROM likes");
    let one = q(&db, "SELECT * FROM playlists WHERE id = 'prism:one'");
    let one_songs = q(
        &db,
        "SELECT * FROM playlist_songs WHERE playlist_id = 'prism:one'",
    );
    let album = q(&db, "SELECT * FROM saved_albums WHERE id = 'MPREb_1'");
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(merged.likes, 0, "a removed like is not added back");
    assert_eq!(merged.playlists, 1, "only `prism:smart` is new");
    assert_eq!(merged.albums, 1, "only `MPREb_2` is new");
    assert_eq!(
        q(&db, "SELECT * FROM likes"),
        likes,
        "the like row, changed_at and deleted included"
    );
    assert_eq!(
        q(&db, "SELECT * FROM playlists WHERE id = 'prism:one'"),
        one,
        "the removed playlist is not written over, even when the bundle's updated_at is later"
    );
    assert_eq!(
        q(
            &db,
            "SELECT * FROM playlist_songs WHERE playlist_id = 'prism:one'"
        ),
        one_songs,
        "and its songs are not brought back"
    );
    assert_eq!(
        q(&db, "SELECT * FROM saved_albums WHERE id = 'MPREb_1'"),
        album
    );
}

#[test]
fn f009_ac003_a_tombstoned_saved_playlist_stays_removed_under_its_plain_or_vl_id() {
    for (id, tag) in [("PLsaved1", "plain"), ("VLPLsaved1", "vl")] {
        let mut db = db();
        exec(
            &db,
            &format!(
                "INSERT INTO saved_playlists (id, title, subtitle, saved_at, changed_at, deleted) \
                   VALUES ('{id}', 'Old', '', 1, 5, 1)"
            ),
        );
        let before = q(&db, "SELECT * FROM saved_playlists");
        run(&mut db, &content(), NOW);
        assert_eq!(
            q(&db, "SELECT * FROM saved_playlists"),
            before,
            "{tag}: no revival and no second row"
        );
    }
}

#[test]
fn f009_ac003_a_tombstoned_folder_stays_removed_and_unchanged_with_its_playlists() {
    let mut db = db();
    exec(
        &db,
        "INSERT INTO folders VALUES ('folder1', 'Old name', 1, 7, 1);\
         INSERT INTO folder_playlists VALUES ('folder1', 0, 'PLother');",
    );
    let folders = q(&db, "SELECT * FROM folders");
    let members = q(&db, "SELECT * FROM folder_playlists");
    run(&mut db, &content(), NOW);
    assert_eq!(q(&db, "SELECT * FROM folders"), folders);
    assert_eq!(
        q(&db, "SELECT * FROM folder_playlists"),
        members,
        "the bundle's playlists are not put into a removed folder"
    );
}

#[test]
fn f009_ac003_a_tombstoned_list_pref_stays_removed_and_unchanged() {
    let mut db = db();
    exec(
        &db,
        r#"INSERT INTO prefs VALUES ('artist_prefs', 'favorites',
             's:[{"id":"UC1","name":"Old","thumbnail":null,"at":1}]', 5, 1);
           INSERT INTO prefs VALUES ('dislikes', 'ids', 'ss:[]', 5, 1);"#,
    );
    let before = q(
        &db,
        "SELECT * FROM prefs WHERE (store, key) IN (('artist_prefs','favorites'), ('dislikes','ids'))",
    );
    run(&mut db, &content(), NOW);
    assert_eq!(
        q(
            &db,
            "SELECT * FROM prefs WHERE (store, key) IN (('artist_prefs','favorites'), ('dislikes','ids'))"
        ),
        before
    );
}

#[test]
fn f009_ac003_existing_song_rows_are_only_filled_where_empty() {
    let mut db = db();
    // `a` has everything; `b` has no thumbnail, a blank primary artist and no artists_json.
    exec(
        &db,
        &format!(
            "INSERT INTO songs (id, title, artist_name, thumbnail, primary_artist, artists_json) \
               VALUES ('{A}', 'Mine', 'Mine artist', 'https://i.ytimg.com/mine', 'Mine P', '[]');\
             INSERT INTO songs (id, title, artist_name, thumbnail, primary_artist, artists_json) \
               VALUES ('{B}', 'Mine B', 'Mine artist', NULL, '', NULL);"
        ),
    );
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(merged.songs, 1, "only `c` is a new song");
    assert_eq!(
        q(
            &db,
            "SELECT id, title, artist_name, thumbnail, primary_artist, artists_json FROM songs \
             WHERE id IN ('aaaaaaaaaaa', 'bbbbbbbbbbb') ORDER BY id"
        ),
        vec![
            row(&[
                A,
                "Mine",
                "Mine artist",
                "https://i.ytimg.com/mine",
                "Mine P",
                "[]"
            ]),
            row(&[
                B,
                "Mine B",
                "Mine artist",
                "NULL", // the bundle's thumbnail is http://: not taken
                "A",
                r#"[{"name":"A","id":"UC2"},{"name":"B"}]"#,
            ]),
        ],
        "the PC's own details stay; only empty ones are filled"
    );
}

#[test]
fn f009_ac003_a_tombstoned_play_stays_as_it_is() {
    let mut db = db();
    exec(
        &db,
        &format!("INSERT INTO plays VALUES ('{A}', 1700000100000, 5, NULL, 0, 6, 1)"),
    );
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(merged.plays, 1, "only `b`'s play is new");
    assert_eq!(
        q(
            &db,
            "SELECT song_id, played_at, played_ms, changed_at, deleted FROM plays WHERE song_id = 'aaaaaaaaaaa'"
        ),
        vec![row(&[A, "1700000100000", "5", "6", "1"])]
    );
}

#[test]
fn f009_ac003_an_existing_pref_key_is_not_overwritten_and_a_tombstoned_one_stays_removed() {
    let mut db = db();
    exec(
        &db,
        &format!(
            "INSERT INTO prefs VALUES ('lyric_offsets', '{A}', 'i:999', 5, 0);\
             INSERT INTO prefs VALUES ('best_part_mine', '{A}', 'l:1', 5, 1);"
        ),
    );
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(
        merged.prefs, 5,
        "neither the live key nor the removed one is taken; the other five are"
    );
    assert_eq!(
        q(
            &db,
            "SELECT store, key, value, changed_at, deleted FROM prefs WHERE store IN ('lyric_offsets', 'best_part_mine') ORDER BY store"
        ),
        vec![
            row(&["best_part_mine", A, "l:1", "5", "1"]),
            row(&["lyric_offsets", A, "i:999", "5", "0"]),
        ]
    );
}

#[test]
fn f009_ac003_a_list_pref_is_joined_with_the_live_row() {
    let mut db = db();
    exec(
        &db,
        r#"INSERT INTO prefs VALUES ('artist_prefs', 'favorites',
             's:[{"id":"UC1","name":"Mine","thumbnail":null,"at":1700000000000}]', 5, 0)"#,
    );
    run(&mut db, &content(), NOW);
    assert_eq!(
        q(
            &db,
            "SELECT value, changed_at FROM prefs WHERE store = 'artist_prefs' AND key = 'favorites'"
        ),
        vec![row(&[
            concat!(
                r#"s:[{"id":"UC9","name":"Nine","thumbnail":null,"at":1700000005000},"#,
                r#"{"id":"UC1","name":"Mine","thumbnail":null,"at":1700000000000}]"#
            ),
            &NOW.to_string()
        ])],
        "the PC's entry stays as it is; the new one joins; newest first"
    );
}

#[test]
fn f009_ac003_a_playlist_with_a_later_or_equal_updated_at_is_left_with_its_songs() {
    for updated in [1_700_000_500_001i64, 1_700_000_500_000] {
        let mut db = db();
        song_row(&db, C, "Mine C");
        exec(
            &db,
            &format!(
                "INSERT INTO playlists (id, title, description, created_at, updated_at, changed_at, deleted) \
                   VALUES ('prism:one', 'Mine', 'Mine d', 1, {updated}, 5, 0);\
                 INSERT INTO playlist_songs VALUES ('prism:one', 0, '{C}');"
            ),
        );
        let merged = run(&mut db, &content(), NOW);
        assert_eq!(
            merged.playlists, 1,
            "only the smart list is new (updated {updated})"
        );
        assert_eq!(
            q(
                &db,
                "SELECT id, title, description, updated_at, changed_at FROM playlists WHERE id = 'prism:one'"
            ),
            vec![row(&[
                "prism:one",
                "Mine",
                "Mine d",
                &updated.to_string(),
                "5"
            ])]
        );
        assert_eq!(
            q(
                &db,
                "SELECT position, song_id FROM playlist_songs WHERE playlist_id = 'prism:one'"
            ),
            vec![row(&["0", C])],
            "its songs are left too"
        );
    }
}

#[test]
fn f009_ac003_an_older_playlist_is_replaced_with_its_songs_and_not_counted_again() {
    let mut db = db();
    song_row(&db, C, "Mine C");
    exec(
        &db,
        &format!(
            "INSERT INTO playlists (id, title, description, created_at, updated_at, changed_at, deleted) \
               VALUES ('prism:one', 'Old', 'Old d', 1, 1700000000001, 5, 0);\
             INSERT INTO playlist_songs VALUES ('prism:one', 0, '{C}');\
             INSERT INTO playlist_songs VALUES ('prism:one', 1, '{C}x');"
        ),
    );
    let merged = run(&mut db, &content(), NOW);
    assert_eq!(
        merged.playlists, 1,
        "the smart one is new; this one was there"
    );
    assert_eq!(
        q(
            &db,
            "SELECT title, description, updated_at, changed_at FROM playlists WHERE id = 'prism:one'"
        ),
        vec![row(&[
            "Road trip",
            "Long drive",
            "1700000500000",
            &NOW.to_string()
        ])]
    );
    assert_eq!(
        q(
            &db,
            "SELECT position, song_id FROM playlist_songs WHERE playlist_id = 'prism:one' ORDER BY position"
        ),
        vec![row(&["0", A]), row(&["1", B])],
        "deleted and written again from the bundle"
    );
}

#[test]
fn f009_ac003_a_playlist_already_in_a_folder_stays_there() {
    let mut db = db();
    exec(
        &db,
        "INSERT INTO folders VALUES ('other', 'Other', 1, 5, 0);\
         INSERT INTO folder_playlists VALUES ('other', 0, 'prism:one');",
    );
    run(&mut db, &content(), NOW);
    assert_eq!(
        q(
            &db,
            "SELECT folder_id, position, playlist_id FROM folder_playlists ORDER BY folder_id, position"
        ),
        vec![
            row(&["folder1", "0", "PLsaved1"]),
            row(&["other", "0", "prism:one"]),
        ]
    );
}

#[test]
fn f009_ac003_an_existing_folder_gets_the_new_playlists_after_its_last_one() {
    let mut db = db();
    exec(
        &db,
        "INSERT INTO folders VALUES ('folder1', 'Old name', 1, 7, 0);\
         INSERT INTO folder_playlists VALUES ('folder1', 0, 'PLother');",
    );
    run(&mut db, &content(), NOW);
    assert_eq!(
        q(&db, "SELECT id, name, created_at, changed_at FROM folders"),
        vec![row(&["folder1", "Old name", "1", &NOW.to_string()])]
    );
    assert_eq!(
        q(
            &db,
            "SELECT position, playlist_id FROM folder_playlists WHERE folder_id = 'folder1' ORDER BY position"
        ),
        vec![
            row(&["0", "PLother"]),
            row(&["1", "prism:one"]),
            row(&["2", "PLsaved1"]),
        ]
    );
}

#[test]
fn f009_ac003_an_existing_folder_with_nothing_new_keeps_its_changed_at() {
    let mut db = db();
    exec(
        &db,
        "INSERT INTO folders VALUES ('folder1', 'Old name', 1, 7, 0);\
         INSERT INTO folder_playlists VALUES ('folder1', 0, 'prism:one');\
         INSERT INTO folder_playlists VALUES ('folder1', 1, 'PLsaved1');",
    );
    run(&mut db, &content(), NOW);
    assert_eq!(
        q(&db, "SELECT id, name, changed_at FROM folders"),
        vec![row(&["folder1", "Old name", "7"])]
    );
}

#[test]
fn f009_ac003_a_vl_saved_playlist_matches_its_plain_id() {
    let mut db = db();
    exec(
        &db,
        "INSERT INTO saved_playlists (id, title, subtitle, saved_at, changed_at, deleted) \
           VALUES ('PLsaved1', 'Mine', '', 1, 5, 0)",
    );
    run(&mut db, &content(), NOW);
    assert_eq!(
        q(&db, "SELECT id, title, changed_at FROM saved_playlists"),
        vec![row(&["PLsaved1", "Mine", "5"])],
        "VLPLsaved1 is the same playlist: no second row"
    );
}

// ------------------------------------------------------------------------------------------------ not JSON, rollback, limits

#[test]
fn f009_ac006_library_text_that_is_not_json_still_merges_history_and_prefs() {
    let mut db = db();
    let mut c = content();
    c.library = Some("this is not json".into());
    let merged = run(&mut db, &c, NOW);
    assert_eq!(
        merged,
        BringMerged {
            playlists: 0,
            albums: 0,
            ..fixture_counts()
        }
    );
    for t in [
        "playlists",
        "playlist_songs",
        "saved_albums",
        "saved_playlists",
        "folders",
        "folder_playlists",
    ] {
        assert_eq!(count(&db, t), 0, "{t}");
    }
    assert_eq!(
        count(&db, "songs"),
        3,
        "history merged; no song of a library"
    );
    assert_eq!(count(&db, "likes"), 1);
}

#[test]
fn f009_ac006_a_failure_inside_the_merge_rolls_everything_back() {
    let mut db = db();
    exec(
        &db,
        "CREATE TRIGGER stop_playlists BEFORE INSERT ON playlists BEGIN SELECT RAISE(ABORT, 'x'); END;",
    );
    let before = snapshot(&db);
    let got = merge(&mut db, &content(), NOW);
    assert!(
        matches!(got, Err(DbError::Sqlite(_))),
        "a failing insert is Err(Sqlite)"
    );
    assert_eq!(
        snapshot(&db),
        before,
        "the songs, likes, plays and prefs written before it are gone too"
    );
}

#[test]
fn f009_ac006_a_failed_merge_can_be_tried_again() {
    let mut db = db();
    exec(
        &db,
        "CREATE TRIGGER stop_playlists BEFORE INSERT ON playlists BEGIN SELECT RAISE(ABORT, 'x'); END;",
    );
    assert!(merge(&mut db, &content(), NOW).is_err());
    exec(&db, "DROP TRIGGER stop_playlists");
    assert_eq!(run(&mut db, &content(), NOW), fixture_counts());
}

#[test]
fn f009_ac006_library_cuts_and_limits_hold() {
    let song = |id: &str| serde_json::json!({"id": id, "title": "S", "artists": [{"name": "X"}]});
    let long_id = |p: &str, total: usize| format!("{p}{}", "x".repeat(total - p.len()));
    let text = serde_json::json!({
        "lists": [
            {"id": long_id("prism:", 80), "title": "t".repeat(300), "description": "d".repeat(2500), "songs": [song(A)], "createdAt": 1, "updatedAt": 2},
            {"id": long_id("prism:", 81), "title": "too long id", "songs": [], "createdAt": 1, "updatedAt": 2},
        ],
        "albums": [
            {"id": long_id("m", 80), "title": "a".repeat(400), "subtitle": "s".repeat(400), "thumbnail": "http://x/y", "savedAt": 3},
            {"id": long_id("m", 81), "title": "too long id", "subtitle": "", "savedAt": 3},
        ],
        "playlists": [
            {"id": long_id("PL", 120), "title": "p".repeat(400), "subtitle": "u".repeat(400), "thumbnail": "http://x/y", "savedAt": 4},
            {"id": long_id("PL", 121), "title": "too long id", "subtitle": "", "savedAt": 4},
        ],
        "folders": [
            {"id": long_id("f", 80), "name": "n".repeat(150), "playlists": [long_id("PLf", 120), long_id("PLf", 121)], "createdAt": 5},
            {"id": long_id("f", 81), "name": "too long id", "playlists": [], "createdAt": 5},
        ],
    })
    .to_string();
    let mut db = db();
    let merged = run(&mut db, &library_only(text), NOW);
    assert_eq!((merged.playlists, merged.albums), (1, 1));
    assert_eq!(
        q(
            &db,
            "SELECT length(id), length(title), length(description) FROM playlists"
        ),
        vec![row(&["80", "200", "2000"])]
    );
    assert_eq!(
        q(
            &db,
            "SELECT length(id), length(title), length(subtitle), thumbnail FROM saved_albums"
        ),
        vec![row(&["80", "300", "300", "NULL"])]
    );
    assert_eq!(
        q(
            &db,
            "SELECT length(id), length(title), length(subtitle), thumbnail FROM saved_playlists"
        ),
        vec![row(&["120", "300", "300", "NULL"])]
    );
    assert_eq!(
        q(&db, "SELECT length(id), length(name) FROM folders"),
        vec![row(&["80", "100"])]
    );
    assert_eq!(
        q(&db, "SELECT length(playlist_id) FROM folder_playlists"),
        vec![row(&["120"])],
        "a playlist id over 120 characters is left out"
    );
}

#[test]
fn f009_ac006_at_most_five_thousand_lists_come_in_one_bundle() {
    let lists: Vec<_> = (0..5001)
        .map(|i| serde_json::json!({"id": format!("prism:{i}"), "title": "L", "songs": [], "createdAt": 1, "updatedAt": 2}))
        .collect();
    let text = serde_json::json!({"lists": lists}).to_string();
    let mut db = db();
    let merged = run(&mut db, &library_only(text), NOW);
    assert_eq!(merged.playlists, 5000);
    assert_eq!(count(&db, "playlists"), 5000);
}

#[test]
fn f009_ac006_a_playlist_song_that_is_not_a_youtube_id_or_is_repeated_is_dropped() {
    let text = serde_json::json!({"lists": [{
        "id": "prism:p", "title": "P", "createdAt": 1, "updatedAt": 2,
        "songs": [
            {"id": "local:1", "title": "f"},
            {"id": "short", "title": "s"},
            {"id": A, "title": "a", "thumbnail": "https://example.com/not-youtube.jpg"},
            {"id": A, "title": "again"},
            {"id": B, "title": "b"},
        ],
    }]})
    .to_string();
    let mut db = db();
    run(&mut db, &library_only(text), NOW);
    assert_eq!(
        q(
            &db,
            "SELECT position, song_id FROM playlist_songs ORDER BY position"
        ),
        vec![row(&["0", A]), row(&["1", B])]
    );
    assert_eq!(
        q(&db, "SELECT id, thumbnail FROM songs ORDER BY id"),
        vec![row(&[A, "NULL"]), row(&[B, "NULL"])],
        "the picture from another host is not kept"
    );
}

#[test]
fn f009_ac006_a_bundle_with_no_history_and_no_library_merges_to_nothing() {
    let mut db = db();
    let before = snapshot(&db);
    let c = BringContent {
        history: BringHistory::default(),
        prefs: vec![],
        library: None,
        look: None,
    };
    assert_eq!(run(&mut db, &c, NOW), BringMerged::default());
    assert_eq!(snapshot(&db), before);
}

// ------------------------------------------------------------------------------------------------ the Look code (D-039, D-040)

fn look_of(code: &str) -> BringContent {
    BringContent {
        history: BringHistory::default(),
        prefs: vec![],
        library: None,
        look: Some(code.into()),
    }
}

fn look_rows(db: &Db) -> Vec<Vec<String>> {
    q(
        db,
        "SELECT store, key, value, changed_at, deleted FROM prefs WHERE store = 'looks'",
    )
}

#[test]
fn f009_ac003_a_look_brought_later_replaces_the_one_still_waiting() {
    let mut db = db();
    run(&mut db, &look_of("FIRST"), NOW);
    run(&mut db, &look_of("SECOND"), LATER);
    assert_eq!(
        look_rows(&db),
        vec![row(&[
            "looks",
            "brought",
            "s:SECOND",
            &LATER.to_string(),
            "0"
        ])]
    );
}

#[test]
fn f009_ac003_the_same_look_twice_changes_nothing() {
    let mut db = db();
    run(&mut db, &look_of("FIRST"), NOW);
    let before = snapshot(&db);
    let merged = run(&mut db, &look_of("FIRST"), LATER);
    assert_eq!(merged, BringMerged::default());
    assert_eq!(snapshot(&db), before, "changed_at included");
    assert_eq!(
        look_rows(&db),
        vec![row(&["looks", "brought", "s:FIRST", &NOW.to_string(), "0"])]
    );
}

// ------------------------------------------------------------------------------------------------ thumbnails, folders, joined lists

const EVIL_A: &str = r"https://evil.com\.ytimg.com/a.jpg";
const EVIL_B: &str = r"https://evil.com\@i.ytimg.com/a.jpg";

#[test]
fn f009_ac006_no_stored_thumbnail_is_an_off_list_host() {
    let mut db = db();
    let lib = serde_json::json!({
        "lists": [{"id": "prism:t", "title": "T", "createdAt": 1, "updatedAt": 2, "songs": [
            {"id": A, "title": "S", "artists": [{"name": "X"}], "thumbnail": EVIL_A},
            {"id": B, "title": "S", "artists": [{"name": "X"}], "thumbnail": "https://example.com/a.jpg"},
            {"id": C, "title": "S", "artists": [{"name": "X"}], "thumbnail": "https://i.ytimg.com/ok.jpg"},
        ]}],
        "albums": [
            {"id": "al1", "title": "A", "subtitle": "", "thumbnail": EVIL_A, "savedAt": 1},
            {"id": "al2", "title": "A", "subtitle": "", "thumbnail": EVIL_B, "savedAt": 1},
            {"id": "al3", "title": "A", "subtitle": "", "thumbnail": "https://example.com/a.jpg", "savedAt": 1},
            {"id": "al4", "title": "A", "subtitle": "", "thumbnail": "https://lh3.googleusercontent.com/ok", "savedAt": 1},
        ],
        "playlists": [
            {"id": "PLs1", "title": "P", "subtitle": "", "thumbnail": EVIL_A, "savedAt": 1},
            {"id": "PLs2", "title": "P", "subtitle": "", "thumbnail": EVIL_B, "savedAt": 1},
            {"id": "PLs3", "title": "P", "subtitle": "", "thumbnail": "https://example.com/a.jpg", "savedAt": 1},
            {"id": "PLs4", "title": "P", "subtitle": "", "thumbnail": "https://yt3.ggpht.com/ok", "savedAt": 1},
        ],
    })
    .to_string();
    let favorites = serde_json::json!([
        {"id": "UC1", "name": "One", "thumbnail": EVIL_A, "at": 4},
        {"id": "UC2", "name": "Two", "thumbnail": EVIL_B, "at": 3},
        {"id": "UC3", "name": "Three", "thumbnail": "https://example.com/a.jpg", "at": 2},
        {"id": "UC4", "name": "Four", "thumbnail": "https://i.ytimg.com/ok", "at": 1},
    ]);
    let history = serde_json::json!({"songs": [
        {"id": D, "title": "H", "artistName": "X", "artistId": null, "albumTitle": null, "albumId": null,
         "durationSec": 1, "thumbnail": EVIL_B, "isVideo": false, "liked": false, "likedAt": 0, "lastPlayed": 0,
         "primaryArtist": "X", "artistsJson": null},
        {"id": E, "title": "H", "artistName": "X", "artistId": null, "albumTitle": null, "albumId": null,
         "durationSec": 1, "thumbnail": EVIL_A, "isVideo": false, "liked": false, "likedAt": 0, "lastPlayed": 0,
         "primaryArtist": "X", "artistsJson": null},
    ]});
    let c = BringContent {
        history: serde_json::from_value(history).unwrap(),
        prefs: vec![prism_core::sync::bundle::PrefStore {
            name: "artist_prefs".into(),
            values: vec![("favorites".into(), format!("s:{favorites}"))],
        }],
        library: Some(lib),
        look: None,
    };
    run(&mut db, &c, NOW);
    assert_eq!(
        q(&db, "SELECT id, thumbnail FROM songs ORDER BY id"),
        vec![
            row(&[A, "NULL"]),
            row(&[B, "NULL"]),
            row(&[C, "https://i.ytimg.com/ok.jpg"]),
            row(&[D, "NULL"]),
            row(&[E, "NULL"]),
        ],
        "songs, from the history and from a playlist"
    );
    assert_eq!(
        q(&db, "SELECT id, thumbnail FROM saved_albums ORDER BY id"),
        vec![
            row(&["al1", "NULL"]),
            row(&["al2", "NULL"]),
            row(&["al3", "NULL"]),
            row(&["al4", "https://lh3.googleusercontent.com/ok"]),
        ]
    );
    assert_eq!(
        q(&db, "SELECT id, thumbnail FROM saved_playlists ORDER BY id"),
        vec![
            row(&["PLs1", "NULL"]),
            row(&["PLs2", "NULL"]),
            row(&["PLs3", "NULL"]),
            row(&["PLs4", "https://yt3.ggpht.com/ok"]),
        ]
    );
    assert_eq!(
        q(
            &db,
            "SELECT value FROM prefs WHERE store = 'artist_prefs' AND key = 'favorites'"
        ),
        vec![row(&[concat!(
            r#"s:[{"id":"UC1","name":"One","thumbnail":null,"at":4},"#,
            r#"{"id":"UC2","name":"Two","thumbnail":null,"at":3},"#,
            r#"{"id":"UC3","name":"Three","thumbnail":null,"at":2},"#,
            r#"{"id":"UC4","name":"Four","thumbnail":"https://i.ytimg.com/ok","at":1}]"#
        )])]
    );
}

#[test]
fn f009_ac006_a_folder_that_lists_a_playlist_twice_gives_one_row() {
    let mut db = db();
    let text = serde_json::json!({"folders": [
        {"id": "f1", "name": "F", "playlists": ["PLa", "PLa", "PLb"], "createdAt": 1},
    ]})
    .to_string();
    run(&mut db, &library_only(text), NOW);
    assert_eq!(
        q(
            &db,
            "SELECT playlist_id FROM folder_playlists WHERE folder_id = 'f1' ORDER BY position"
        ),
        vec![row(&["PLa"]), row(&["PLb"])]
    );
}

#[test]
fn f009_ac006_an_existing_folder_is_given_a_repeated_playlist_once() {
    let mut db = db();
    exec(
        &db,
        "INSERT INTO folders VALUES ('f1', 'F', 1, 7, 0);\
         INSERT INTO folder_playlists VALUES ('f1', 0, 'PLold');",
    );
    let text = serde_json::json!({"folders": [
        {"id": "f1", "name": "F", "playlists": ["PLa", "PLa"], "createdAt": 1},
    ]})
    .to_string();
    run(&mut db, &library_only(text), NOW);
    assert_eq!(
        q(
            &db,
            "SELECT playlist_id FROM folder_playlists WHERE folder_id = 'f1' ORDER BY position"
        ),
        vec![row(&["PLold"]), row(&["PLa"])]
    );
}

#[test]
fn f009_ac006_a_joined_list_pref_in_the_db_keeps_whole_entries_and_stays_a_valid_list() {
    let mut db = db();
    let mine = format!(
        r#"s:[{{"id":"m","name":"{}","thumbnail":null}}]"#,
        "m".repeat(199_900)
    );
    exec(
        &db,
        &format!("INSERT INTO prefs VALUES ('exclusions', 'songs', '{mine}', 5, 0)"),
    );
    let c = BringContent {
        history: BringHistory::default(),
        prefs: vec![prism_core::sync::bundle::PrefStore {
            name: "exclusions".into(),
            values: vec![(
                "songs".into(),
                format!(
                    r#"s:[{{"id":"n","name":"{}","thumbnail":null}}]"#,
                    "n".repeat(200)
                ),
            )],
        }],
        library: None,
        look: None,
    };
    let read = |db: &_| {
        q(
            db,
            "SELECT value FROM prefs WHERE store = 'exclusions' AND key = 'songs'",
        )
    };
    run(&mut db, &c, NOW);
    let got = read(&db);
    assert_eq!(got.len(), 1);
    let value = got[0][0].clone();
    assert!(value.encode_utf16().count() <= 200_000, "within MAX_VALUE");
    let list: serde_json::Value =
        serde_json::from_str(value.strip_prefix("s:").expect("an s: value"))
            .expect("the stored value is a valid JSON list");
    let list = list.as_array().expect("a JSON list");
    let own: serde_json::Value = serde_json::from_str(mine.strip_prefix("s:").unwrap()).unwrap();
    let own = own.as_array().unwrap();
    assert_eq!(
        &list[..own.len()],
        &own[..],
        "what was there stays first, in order"
    );
    assert!(
        list.iter().all(|e| e["id"] != "n"),
        "an entry that does not fit is skipped"
    );
    run(&mut db, &c, NOW + 1);
    assert_eq!(
        read(&db)[0][0],
        value,
        "a second bring of the same bundle changes nothing"
    );
}

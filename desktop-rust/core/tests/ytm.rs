//! Plan S0.4 (D-031), the local set: `ytm::read` reads the owner's recorded YouTube Music responses
//! (`tests/fixtures/ytm/<name>.json`, raw bodies from `examples/record_ytm.rs`, gitignored per D-030). No network, no
//! cookie.
//!
//! S0.4 has no acceptance criteria of its own. The recordings feed F-003 AC-002 and AC-004 (library) and F-004 AC-001
//! (search), which S2.9 and S2.7 build; so each test is named `s0_4_<fixture>`.
//!
//! These tests need recordings, so they are `#[ignore]`: the owner runs the recorder, then
//! `cargo test -p prism_core -- --ignored`. Where `<name>.expected.json` exists (written by
//! `InnerTubeParityTest.kt`, local set), the reader's output must equal it. A failing test prints field names and
//! counts only, never the owner's titles or ids.

use prism_core::ytm::model::{BrowseItem, Song};
use prism_core::ytm::read;
use serde::Serialize;
use serde_json::Value;
use std::path::PathBuf;

fn fixtures() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/ytm")
}

/// The raw recorded body. A missing file is a failure with the way out in the message.
fn body(name: &str) -> String {
    let p = fixtures().join(format!("{name}.json"));
    std::fs::read_to_string(&p).unwrap_or_else(|e| {
        panic!(
            "{}: {e}; run `cargo run -p prism_core --example record_ytm`",
            p.display()
        )
    })
}

fn value(name: &str) -> Value {
    read::read_json(&body(name)).unwrap_or_else(|e| panic!("{name}.json is not JSON: {e}"))
}

fn ids() -> Value {
    serde_json::from_str(&body("ids")).expect("ids.json is JSON")
}

/// If `<name>.expected.json` exists, the reader's output equals it.
fn matches_expected<T: Serialize>(name: &str, got: &T) {
    let p = fixtures().join(format!("{name}.expected.json"));
    let Ok(text) = std::fs::read_to_string(&p) else {
        return;
    };
    let want: Value = serde_json::from_str(&text).expect("the expected file is JSON");
    let got = serde_json::to_value(got).expect("serialises");
    assert!(
        got == want,
        "{name}: the Rust reader differs from Android's output ({} items against {})",
        count(&got),
        count(&want)
    );
}

fn count(v: &Value) -> usize {
    match v {
        Value::Array(a) => a.len(),
        Value::Object(o) => o
            .get("items")
            .or_else(|| o.get("songs"))
            .and_then(Value::as_array)
            .map_or(o.len(), Vec::len),
        _ => 0,
    }
}

/// Every item has a non-empty id and title; the list is non-empty unless `may_be_empty`.
fn check<'a>(name: &str, items: impl Iterator<Item = (&'a str, &'a str)>, may_be_empty: bool) {
    let mut n = 0;
    for (i, (id, title)) in items.enumerate() {
        n += 1;
        assert!(!id.trim().is_empty(), "{name}[{i}]: empty id");
        assert!(!title.trim().is_empty(), "{name}[{i}]: empty title");
    }
    assert!(may_be_empty || n > 0, "{name}: the list is empty");
}

fn browse(name: &str, items: &[BrowseItem], may_be_empty: bool) {
    check(
        name,
        items.iter().map(|i| (i.id(), i.title())),
        may_be_empty,
    );
}

fn songs(name: &str, items: &[Song], may_be_empty: bool) {
    check(
        name,
        items.iter().map(|s| (s.id.as_str(), s.title.as_str())),
        may_be_empty,
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_playlists() {
    let page = read::library_page(&value("library_playlists"));
    browse("library_playlists", &page.items, false);
    matches_expected("library_playlists", &page.items);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_liked_songs() {
    let page = read::playlist_songs(&value("liked_songs"));
    songs("liked_songs", &page.items, false);
    matches_expected("liked_songs", &page);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_history() {
    let got = read::songs(&value("history"));
    songs("history", &got, false);
    matches_expected("history", &got);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_albums() {
    let got = read::library_albums(&value("library_albums"));
    browse("library_albums", &got, false);
    matches_expected("library_albums", &got);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_artists() {
    let got = read::library_artists(&value("library_artists"));
    browse("library_artists", &got, false);
    matches_expected("library_artists", &got);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_track_artists() {
    let got = read::library_artists(&value("library_track_artists"));
    browse("library_track_artists", &got, false);
    matches_expected("library_track_artists", &got);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_uploads() {
    // The owner's account has no uploads: an empty result is right, an item without id or title is not.
    let got = read::uploads(&value("library_uploads"));
    songs("library_uploads", &got.items, true);
    matches_expected("library_uploads", &got);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_all() {
    let top = read::search_top(&value("search_all"));
    assert!(
        top.card.is_some() || !top.songs.is_empty(),
        "search_all: no card and no songs"
    );
    if let Some(card) = &top.card {
        browse("search_all.card", std::slice::from_ref(card), false);
    }
    browse("search_all.songs", &top.songs, true);
    matches_expected("search_all", &top);
}

/// The recorded pages, under the ids that `InnerTubeParityTest.kt` gives them.
#[test]
#[ignore = "needs local ytm recordings"]
fn f004_ac002_recorded_pages() {
    let album = read::album(&value("album"), "MPREpage", &[], true);
    songs("album", &album.songs, false);
    matches_expected("album", &album);
    let artist = read::artist(&value("artist"), "UCpage");
    let items = artist.shelves.iter().flat_map(|s| s.items.clone());
    browse("artist", &items.collect::<Vec<_>>(), false);
    matches_expected("artist", &artist);
    let playlist = read::playlist(&value("playlist"), "PLpage", true);
    songs("playlist", &playlist.songs, false);
    matches_expected("playlist", &playlist);
}

fn search_file(name: &str) {
    let page = read::search(&value(name));
    browse(name, &page.items, false);
    matches_expected(name, &page);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_songs() {
    search_file("search_songs");
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_albums() {
    search_file("search_albums");
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_artists() {
    search_file("search_artists");
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_featured_playlists() {
    search_file("search_featured_playlists");
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_community_playlists() {
    search_file("search_community_playlists");
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_podcasts() {
    search_file("search_podcasts");
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_suggestions() {
    let got = read::suggestions(&value("search_suggestions"));
    assert!(!got.texts.is_empty(), "search_suggestions: no texts");
    assert!(
        got.texts.iter().all(|t| !t.trim().is_empty()),
        "search_suggestions: an empty text"
    );
    browse("search_suggestions.items", &got.items, true);
    matches_expected("search_suggestions", &got);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_ids_json_holds_what_the_plan_names() {
    let v = ids();
    for key in [
        "playlist_id",
        "album_id",
        "artist_channel_id",
        "artist_name",
        "video_id",
        "lyrics_id",
        "search_query",
    ] {
        let s = v[key]
            .as_str()
            .unwrap_or_else(|| panic!("ids.json has no string {key}"));
        assert!(!s.trim().is_empty(), "ids.json {key} is empty");
    }
    let playlist = v["playlist_id"].as_str().unwrap();
    assert!(
        playlist.starts_with("PL") || playlist.starts_with("OLAK"),
        "ids.json playlist_id is not a user playlist"
    );
    // The ids come through ytm::read.
    let first_artist = read::library_artists(&value("library_artists"));
    assert_eq!(first_artist[0].id(), v["artist_channel_id"]);
    assert_eq!(first_artist[0].title(), v["artist_name"]);
    let liked = read::playlist_songs(&value("liked_songs"));
    assert_eq!(liked.items[0].id, v["video_id"]);
    assert_eq!(
        read::lyrics_browse_id(&value("watch_playlist")).as_deref(),
        v["lyrics_id"].as_str()
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn f005_ac005_recorded_radio() {
    let v = value("watch_playlist");
    let page = read::next(&v, &v);
    assert_eq!(read::reload_token(&v), None);
    assert_eq!(Some(page.songs[0].id.as_str()), ids()["video_id"].as_str());
    assert!(page.next.is_some() && page.related_id.is_some());
    assert!(
        page.songs
            .iter()
            .all(|s| s.duration_sec > 0 && s.thumbnail.is_some() && !s.artists.is_empty())
    );
    let (all, songs) = (page.songs.len(), page.songs_only());
    println!("{all} in the radio, {} as songs", songs.len());
    assert!(songs.len() > 10 && songs.iter().all(|s| !s.is_video));
}

/// Every recording and `ids.json` is there, and no cookie value from `PRISM_YTM_COOKIE` (when set) appears in any
/// recording (D-030).
#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_all_recordings_present() {
    let names = [
        "library_playlists",
        "liked_songs",
        "history",
        "library_albums",
        "library_artists",
        "library_track_artists",
        "library_uploads",
        "playlist",
        "album",
        "artist",
        "home",
        "search_all",
        "search_songs",
        "search_albums",
        "search_artists",
        "search_featured_playlists",
        "search_community_playlists",
        "search_podcasts",
        "search_suggestions",
        "watch_playlist",
        "lyrics",
        "ids",
    ];
    // Every cookie value (8 or more characters), with and without quotes, as the recorder guards.
    let secrets: Vec<String> = std::env::var("PRISM_YTM_COOKIE")
        .unwrap_or_default()
        .split(';')
        .filter_map(|p| p.trim().split_once('=').map(|(_, v)| v.trim().to_owned()))
        .flat_map(|v| [v.clone(), v.trim_matches('"').to_owned()])
        .filter(|v| v.len() >= 8)
        .collect();
    for n in names {
        let b = body(n);
        assert!(!b.trim().is_empty(), "{n}.json is empty");
        read::read_json(&b).unwrap_or_else(|e| panic!("{n}.json is not JSON: {e}"));
        for marker in ["SAPISID", "__Secure-3PAPISID", "Cookie:", "Authorization:"] {
            assert!(!b.contains(marker), "{n}.json holds {marker}");
        }
        assert!(
            !secrets.iter().any(|s| b.contains(s.as_str())),
            "{n}.json holds a cookie value from PRISM_YTM_COOKIE"
        );
    }
}

//! Plan S0.4 (D-031), the Kotlin parity set: the Rust port of Android's `data/innertube/` must read, and ask for, what
//! Android does. `app/src/test/.../desktop/InnerTubeParityTest.kt` runs Android's real `YouTubeMusic` on the hand-written
//! inputs in `tests/fixtures/parity/ytm/` and writes `<name>.expected.json` (the model's serde shape) and `requests.json`
//! (what Android sent). These tests check the Rust side against both. No network, no cookie.
//!
//! S0.4 has no acceptance criteria of its own; each test is named `s0_4_<what>`.

use prism_core::ytm::client::{self, InnerTube, Locale, Session};
use prism_core::ytm::{parser, read, req};
use serde::Serialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::path::PathBuf;

fn parity_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/parity/ytm")
}

/// The Android repo's hand-written uploads answers, read in place (plan S0.4, `Parser.uploadSongRows` rows).
fn uploads_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../app/src/test/resources/uploads-handwritten")
}

fn read_file(p: &PathBuf) -> String {
    std::fs::read_to_string(p).unwrap_or_else(|e| panic!("{}: {e}", p.display()))
}

fn read_value(p: &PathBuf) -> Value {
    serde_json::from_str(&read_file(p)).unwrap_or_else(|e| panic!("{}: not JSON: {e}", p.display()))
}

fn expected(name: &str) -> Value {
    let p = parity_dir().join(format!("{name}.expected.json"));
    if !p.exists() {
        panic!(
            "{}: missing; run `./gradlew testDebugUnitTest --tests \"*InnerTubeParity*\"`",
            p.display()
        );
    }
    read_value(&p)
}

fn to_json<T: Serialize>(v: &T) -> Value {
    serde_json::to_value(v).expect("the model serialises")
}

/// The Rust reader on `<input>.json` must give `<name>.expected.json`; arrays are compared in order.
fn check(input: &PathBuf, name: &str, reader: impl Fn(&Value) -> Value) {
    let body = read_file(input);
    let v = read::read_json(&body).unwrap_or_else(|e| panic!("{}: {e}", input.display()));
    let got = reader(&v);
    let want = expected(name);
    assert_eq!(
        got,
        want,
        "{name}: the Rust reader differs from Android's output\n  rust:    {}\n  android: {}",
        serde_json::to_string(&got).unwrap(),
        serde_json::to_string(&want).unwrap()
    );
}

fn check_hand(name: &str, reader: impl Fn(&Value) -> Value) {
    check(&parity_dir().join(format!("{name}.json")), name, reader);
}

fn check_upload(name: &str, file: &str) {
    check(&uploads_dir().join(format!("{file}.json")), name, |v| {
        to_json(&read::uploads(v))
    });
}

#[test]
fn s0_4_parity_library_grid() {
    check_hand("library_grid", |v| to_json(&read::library_page(v).items));
}

#[test]
fn s0_4_parity_library_grid_carries_its_continuation() {
    // requests.json's `browse_continuation` is the next page Android asks for when this body carries `TOKEN`.
    let v = read::read_json(&read_file(&parity_dir().join("library_grid.json"))).unwrap();
    assert_eq!(read::library_page(&v).next.as_deref(), Some("TOKEN"));
}

#[test]
fn s0_4_parity_library_albums() {
    check_hand("library_albums", |v| to_json(&read::library_albums(v)));
}

#[test]
fn s0_4_parity_library_rows() {
    check_hand("library_rows", |v| to_json(&read::library_artists(v)));
}

#[test]
fn s0_4_parity_playlist_rows() {
    check_hand("playlist_rows", |v| to_json(&read::playlist_songs(v)));
}

#[test]
fn s0_4_parity_song_rows() {
    check_hand("song_rows", |v| to_json(&read::songs(v)));
}

#[test]
fn s0_4_parity_search_shelf() {
    check_hand("search_shelf", |v| to_json(&read::search(v)));
}

#[test]
fn s0_4_parity_search_top() {
    check_hand("search_top", |v| to_json(&read::search_top(v)));
}

#[test]
fn s0_4_parity_suggestions() {
    check_hand("suggestions", |v| to_json(&read::suggestions(v)));
}

fn next_page(res: &Value, songs: &Value) -> Value {
    let page = read::next(res, songs);
    json!({ "page": page.clone(), "songs_only": page.songs_only() })
}

#[test]
fn f005_ac005_parity_next_radio() {
    check_hand("next_radio", |v| {
        assert_eq!(read::reload_token(v), None);
        next_page(v, v)
    });
}

#[test]
fn f005_ac005_parity_next_reload() {
    // A single song's answer has no songs, only the token of the answer that has them.
    let bare = read_value(&parity_dir().join("next_bare.json"));
    assert_eq!(read::reload_token(&bare).as_deref(), Some("RELOAD"));
    check_hand("next_reload", |v| next_page(&bare, v));
}

#[test]
fn s0_4_parity_uploads_tracks() {
    check_upload("uploads-tracks", "tracks");
}

#[test]
fn s0_4_parity_uploads_tracks_next() {
    check_upload("uploads-tracks-next", "tracks-next");
}

#[test]
fn s0_4_parity_uploads_no_uploads() {
    check_upload("uploads-no-uploads", "no-uploads");
}

#[test]
fn s0_4_parity_uploads_other_shape() {
    check_upload("uploads-other-shape", "other-shape");
}

// ---------------------------------------------------------------- what Android sends

/// The Rust builder for each `requests.json` name (plan S0.4: the name table), and the URL query Android's `FakeYouTube` does not keep.
fn builder(name: &str) -> (req::Request, &'static str) {
    use req::SearchFilter::*;
    let cont = "&ctoken=TOKEN&continuation=TOKEN&type=next";
    let search = |f| (req::search("test query", f), "");
    match name {
        "browse_library" => (req::browse("FEmusic_liked_playlists", None), ""),
        "browse_liked" => (req::browse("VLLM", None), ""),
        "browse_continuation" => (req::continuation(req::BROWSE, "TOKEN"), cont),
        "search_top" => search(Top),
        "search_songs" => search(Songs),
        "search_videos" => search(Videos),
        "search_albums" => search(Albums),
        "search_artists" => search(Artists),
        "search_featured_playlists" => search(FeaturedPlaylists),
        "search_playlists" => search(Playlists),
        "search_podcasts" => search(Podcasts),
        "search_episodes" => search(Episodes),
        "search_continuation" => (req::continuation(req::SEARCH, "TOKEN"), cont),
        "suggestions" => (req::suggestions("test query"), ""),
        "next_radio" => (
            req::next(Some("dQw4w9WgXcQ"), Some("RDAMVMdQw4w9WgXcQ"), None, None),
            "",
        ),
        "next_single" => (req::next(Some("dQw4w9WgXcQ"), None, None, None), ""),
        "next_reload" => (req::next(None, None, None, Some("RELOAD")), ""),
        "next_more" => (
            req::next(
                Some("dQw4w9WgXcQ"),
                Some("RDAMVMdQw4w9WgXcQ"),
                None,
                Some("MORE"),
            ),
            "",
        ),
        other => panic!("requests.json has a name the test does not know: {other}"),
    }
}

const REQUEST_NAMES: [&str; 18] = [
    "browse_library",
    "browse_liked",
    "browse_continuation",
    "search_top",
    "search_songs",
    "search_videos",
    "search_albums",
    "search_artists",
    "search_featured_playlists",
    "search_playlists",
    "search_podcasts",
    "search_episodes",
    "search_continuation",
    "suggestions",
    "next_radio",
    "next_single",
    "next_reload",
    "next_more",
];

fn requests() -> Value {
    let p = parity_dir().join("requests.json");
    if !p.exists() {
        panic!(
            "{}: missing; run `./gradlew testDebugUnitTest --tests \"*InnerTubeParity*\"`",
            p.display()
        );
    }
    read_value(&p)
}

#[test]
fn s0_4_parity_requests_name_every_call() {
    let r = requests();
    let names: Vec<&str> = r["requests"]
        .as_array()
        .expect("requests.json holds a `requests` list")
        .iter()
        .map(|e| e["name"].as_str().expect("each request has a name"))
        .collect();
    let mut want = REQUEST_NAMES.to_vec();
    let mut got = names.clone();
    want.sort_unstable();
    got.sort_unstable();
    assert_eq!(got, want, "requests.json does not hold the planned names");
}

#[test]
fn s0_4_parity_every_request_equals_its_builder() {
    let r = requests();
    for e in r["requests"].as_array().expect("a `requests` list") {
        let name = e["name"].as_str().unwrap();
        let (b, query) = builder(name);
        assert_eq!(
            b.endpoint,
            e["endpoint"].as_str().unwrap(),
            "{name}: endpoint"
        );
        assert_eq!(b.body, e["body"], "{name}: body");
        assert_eq!(b.query, query, "{name}: query");
        assert!(
            b.body.get("context").is_none(),
            "{name}: a builder body holds no context"
        );
    }
}

#[test]
fn s0_4_parity_context_equals_android() {
    let r = requests();
    let session = Session {
        cookie: "SAPISID=abc; __Secure-3PAPISID=abc".into(),
        visitor_data: String::new(),
        data_sync_id: String::new(),
        auth_user: 0,
    };
    let c = InnerTube::new(Some(session), Locale::new("en", "US"));
    let p = c.payload(&json!({}), false);
    assert_eq!(p["context"], r["context"]);
}

#[test]
fn s0_4_parity_authorization_hash() {
    // sha1("1700000000 abc https://music.youtube.com"), written out.
    assert_eq!(
        client::authorization("SAPISID=abc", 1_700_000_000).as_deref(),
        Some("SAPISIDHASH 1700000000_2f3ec011e870f3fbd0238c090c2062c208cead32")
    );
}

// ---------------------------------------------------------------- the port has not fallen behind Android

const PORTED: [(&str, &str); 8] = [
    ("Json.kt", "innertube/Json.kt"),
    ("Parser.kt", "innertube/Parser.kt"),
    ("InnerTube.kt", "innertube/InnerTube.kt"),
    ("YouTubeMusic.kt", "innertube/YouTubeMusic.kt"),
    ("PlaylistEdits.kt", "innertube/PlaylistEdits.kt"),
    ("SearchRank.kt", "innertube/SearchRank.kt"),
    ("SearchAccount.kt", "innertube/SearchAccount.kt"),
    ("Models.kt", "model/Models.kt"),
];

#[test]
fn sources_unchanged() {
    let root = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../core/src/main/kotlin/com/prism/music/data");
    let pinned = read_value(&parity_dir().join("sources.json"));
    let mut changed = Vec::new();
    for (key, path) in PORTED {
        let p = root.join(path);
        let bytes = std::fs::read(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()));
        // CRLF normalised to LF, as git may check the file out either way.
        let text = String::from_utf8_lossy(&bytes).replace("\r\n", "\n");
        let hex: String = Sha256::digest(text.as_bytes())
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        if pinned[key].as_str() != Some(hex.as_str()) {
            changed.push(key);
        }
    }
    assert!(
        changed.is_empty(),
        "Android InnerTube changed: mirror the fix, then update sources.json ({changed:?})"
    );
}

#[test]
fn sources_json_names_the_ported_files() {
    let pinned = read_value(&parity_dir().join("sources.json"));
    for (key, _) in PORTED {
        assert!(
            pinned[key].is_string(),
            "sources.json has no hash for {key}"
        );
    }
}

// The continuation reader on a body whose token Android's `playlist(...).continuation` also gives.
#[test]
fn s0_4_parity_continuation_reads_android_tokens() {
    let v = read::read_json(&read_file(&parity_dir().join("playlist_rows.json"))).unwrap();
    assert_eq!(parser::continuation(Some(&v)).as_deref(), Some("PLTOKEN"));
}

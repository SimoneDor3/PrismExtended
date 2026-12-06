//! The ytmapi-rs spike (plan S0.4): `prism_core::ytm::parse` reads the owner's recorded YouTube Music responses
//! (`tests/fixtures/ytm/<name>.json`, raw bodies from `examples/record_ytm.rs`, gitignored per D-030) through ytmapi-rs's
//! offline parser. No network, no cookie.
//!
//! S0.4 has no acceptance criteria of its own. The recordings feed F-003 AC-002 and AC-004 (library) and F-004 AC-001
//! (search), which S2.9 and S2.7 build; so each test is named `s0_4_<fixture>`.
//!
//! Tests that need recordings are `#[ignore]`: the owner runs the recorder, then `cargo test -p prism_core --test ytm
//! -- --ignored`. The two `untrusted_*` tests run on CI without recordings.

use prism_core::ytm::parse;
use serde::Serialize;
use serde_json::Value;
use std::path::PathBuf;
use ytmapi_rs::auth::BrowserToken;
use ytmapi_rs::common::{LyricsID, PlaylistID, VideoID, YoutubeID};
use ytmapi_rs::query::search::{
    AlbumsFilter, ArtistsFilter, BasicSearch, CommunityPlaylistsFilter, FeaturedPlaylistsFilter,
    PodcastsFilter, SongsFilter,
};
use ytmapi_rs::query::{
    GetAlbumQuery, GetArtistQuery, GetHistoryQuery, GetLibraryAlbumsQuery,
    GetLibraryArtistSubscriptionsQuery, GetLibraryPlaylistsQuery, GetLibraryUploadSongsQuery,
    GetLyricsQuery, GetPlaylistTracksQuery, GetSearchSuggestionsQuery, GetWatchPlaylistQuery,
    Query, SearchQuery,
};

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

fn ids() -> Value {
    serde_json::from_str(&body("ids")).expect("ids.json is JSON")
}

fn id(key: &str) -> String {
    let v = ids();
    let s = v[key]
        .as_str()
        .unwrap_or_else(|| panic!("ids.json has no string {key}"));
    assert!(!s.trim().is_empty(), "ids.json {key} is empty");
    s.to_owned()
}

/// Parse the recorded body of `name` with `query`, and view the typed result as JSON.
fn parsed<Q>(name: &str, query: &Q) -> Value
where
    Q: Query<BrowserToken>,
    Q::Output: Serialize,
{
    let out = parse(body(name), query).unwrap_or_else(|e| panic!("{name}.json did not parse: {e}"));
    serde_json::to_value(out).expect("the parsed result serialises")
}

fn text<'a>(item: &'a Value, keys: &[&str]) -> Option<&'a str> {
    keys.iter()
        .find_map(|k| item.get(k)?.as_str())
        .filter(|s| !s.trim().is_empty())
}

/// An enum item serialises as `{"Variant": {..}}`; look inside it.
fn inner(item: &Value) -> &Value {
    match item.as_object() {
        Some(o) if o.len() == 1 => match o.values().next() {
            Some(v) if v.is_object() => v,
            _ => item,
        },
        _ => item,
    }
}

/// Field names only: a failing test must not print the owner's titles or ids.
fn field_names(item: &Value) -> Vec<&str> {
    item.as_object()
        .map(|o| o.keys().map(String::as_str).collect())
        .unwrap_or_default()
}

/// A list result: non-empty, and every item has a non-empty title and a non-empty id.
fn check_items(name: &str, items: &[Value], title: &[&str], id: &[&str]) {
    assert!(!items.is_empty(), "{name}: the list is empty");
    for (i, item) in items.iter().enumerate() {
        let item = inner(item);
        assert!(
            text(item, title).is_some(),
            "{name}[{i}]: no non-empty {title:?}; fields: {:?}",
            field_names(item)
        );
        assert!(
            text(item, id).is_some(),
            "{name}[{i}]: no non-empty {id:?}; fields: {:?}",
            field_names(item)
        );
    }
}

fn check_list(name: &str, value: &Value, title: &[&str], id: &[&str]) {
    let items = value
        .as_array()
        .unwrap_or_else(|| panic!("{name}: result is not a list"));
    check_items(name, items, title, id);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_playlists() {
    let v = parsed("library_playlists", &GetLibraryPlaylistsQuery);
    check_list("library_playlists", &v, &["title"], &["playlist_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_liked_songs() {
    // The liked songs are the playlist "LM".
    let q = GetPlaylistTracksQuery::new(PlaylistID::from_raw("LM"));
    let v = parsed("liked_songs", &q);
    check_list("liked_songs", &v, &["title"], &["video_id", "episode_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_history() {
    let v = parsed("history", &GetHistoryQuery);
    let periods = v.as_array().expect("history is a list of periods");
    assert!(!periods.is_empty(), "history: no periods");
    let items: Vec<Value> = periods
        .iter()
        .flat_map(|p| p["items"].as_array().cloned().unwrap_or_default())
        .collect();
    check_items("history", &items, &["title"], &["video_id", "episode_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_albums() {
    let q = GetLibraryAlbumsQuery::default();
    let v = parsed("library_albums", &q);
    check_list("library_albums", &v, &["title"], &["album_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_artists() {
    let q = GetLibraryArtistSubscriptionsQuery::default();
    let v = parsed("library_artists", &q);
    check_list("library_artists", &v, &["name"], &["channel_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_library_uploads() {
    let q = GetLibraryUploadSongsQuery::default();
    let v = parsed("library_uploads", &q);
    check_list("library_uploads", &v, &["title"], &["video_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_playlist() {
    let q = GetPlaylistTracksQuery::new(PlaylistID::from_raw(id("playlist_id")));
    let v = parsed("playlist", &q);
    check_list("playlist", &v, &["title"], &["video_id", "episode_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_album() {
    let q = GetAlbumQuery::new(ytmapi_rs::common::AlbumID::from_raw(id("album_id")));
    let v = parsed("album", &q);
    assert!(
        text(&v, &["title"]).is_some(),
        "album: no title; fields: {:?}",
        field_names(&v)
    );
    check_list("album.tracks", &v["tracks"], &["title"], &["video_id"]);
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_artist() {
    let q = GetArtistQuery::new(ytmapi_rs::common::ArtistChannelID::from_raw(id(
        "artist_channel_id",
    )));
    let v = parsed("artist", &q);
    assert!(
        text(&v, &["name"]).is_some(),
        "artist: no name; fields: {:?}",
        field_names(&v)
    );
    assert!(
        text(&v, &["channel_id"]).is_some(),
        "artist: no channel_id; fields: {:?}",
        field_names(&v)
    );
}

/// The unfiltered search: at least one group has items, and every item in every group has a title and an id.
#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_all() {
    let q = SearchQuery::<BasicSearch>::from(id("search_query"));
    let v = parsed("search_all", &q);
    let groups = v
        .as_object()
        .expect("search results are an object of groups");
    let mut total = 0;
    for (group, items) in groups {
        let items = items
            .as_array()
            .unwrap_or_else(|| panic!("search_all.{group}: not a list"));
        total += items.len();
        for (i, item) in items.iter().enumerate() {
            let item = inner(item);
            // `top_results` and `profiles` carry other shapes; only the names and ids every kind has are checked.
            let t = text(
                item,
                &["title", "artist", "name", "playlist_name", "username"],
            );
            assert!(
                t.is_some(),
                "search_all.{group}[{i}]: no title; fields: {:?}",
                field_names(item)
            );
        }
    }
    assert!(total > 0, "search_all: every group is empty");
    // Only groups the query returned are checked; a group the query is not sure to return may be absent.
    for group in ["songs", "albums", "artists"] {
        let Some(items) = groups.get(group).and_then(Value::as_array) else {
            continue;
        };
        let (t, i): (&[&str], &[&str]) = match group {
            "songs" => (&["title"], &["video_id"]),
            "albums" => (&["title"], &["album_id"]),
            _ => (&["artist"], &["browse_id"]),
        };
        for (n, item) in items.iter().enumerate() {
            assert!(
                text(item, t).is_some() && text(item, i).is_some(),
                "search_all.{group}[{n}]: missing {t:?} or {i:?}; fields: {:?}",
                field_names(item)
            );
        }
    }
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_songs() {
    let q = SearchQuery::new_filtered(id("search_query"), SongsFilter);
    check_list(
        "search_songs",
        &parsed("search_songs", &q),
        &["title"],
        &["video_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_albums() {
    let q = SearchQuery::new_filtered(id("search_query"), AlbumsFilter);
    check_list(
        "search_albums",
        &parsed("search_albums", &q),
        &["title"],
        &["album_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_artists() {
    let q = SearchQuery::new_filtered(id("search_query"), ArtistsFilter);
    check_list(
        "search_artists",
        &parsed("search_artists", &q),
        &["artist"],
        &["browse_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_featured_playlists() {
    let q = SearchQuery::new_filtered(id("search_query"), FeaturedPlaylistsFilter);
    check_list(
        "search_featured_playlists",
        &parsed("search_featured_playlists", &q),
        &["title"],
        &["playlist_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_community_playlists() {
    let q = SearchQuery::new_filtered(id("search_query"), CommunityPlaylistsFilter);
    check_list(
        "search_community_playlists",
        &parsed("search_community_playlists", &q),
        &["title"],
        &["playlist_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_podcasts() {
    let q = SearchQuery::new_filtered(id("search_query"), PodcastsFilter);
    check_list(
        "search_podcasts",
        &parsed("search_podcasts", &q),
        &["title"],
        &["podcast_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_search_suggestions() {
    let q = GetSearchSuggestionsQuery::new(id("search_query"));
    let out = parse(body("search_suggestions"), &q)
        .unwrap_or_else(|e| panic!("search_suggestions.json: {e}"));
    assert!(!out.is_empty(), "search_suggestions: the list is empty");
    for (i, s) in out.iter().enumerate() {
        let joined: String = s.runs.iter().map(|r| r.get_text()).collect();
        assert!(
            !joined.trim().is_empty(),
            "search_suggestions[{i}]: empty text"
        );
    }
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_watch_playlist() {
    let q = GetWatchPlaylistQuery::new_from_video_id(VideoID::from_raw(id("video_id")));
    check_list(
        "watch_playlist",
        &parsed("watch_playlist", &q),
        &["title"],
        &["video_id"],
    );
}

#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_lyrics() {
    let q = GetLyricsQuery::new(LyricsID::from_raw(id("lyrics_id")));
    let v = parsed("lyrics", &q);
    assert!(
        text(&v, &["lyrics"]).is_some(),
        "lyrics: no text; fields: {:?}",
        field_names(&v)
    );
}

/// Every recording and `ids.json` is there, and no cookie value from `PRISM_YTM_COOKIE` (when set) appears in any recording (D-030).
#[test]
#[ignore = "needs local ytm recordings"]
fn s0_4_all_recordings_present() {
    let names = [
        "library_playlists",
        "liked_songs",
        "history",
        "library_albums",
        "library_artists",
        "library_uploads",
        "playlist",
        "album",
        "artist",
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
        serde_json::from_str::<Value>(&b).unwrap_or_else(|e| panic!("{n}.json is not JSON: {e}"));
        for marker in ["SAPISID", "__Secure-3PAPISID", "Cookie:", "Authorization:"] {
            assert!(!b.contains(marker), "{n}.json holds {marker}");
        }
        assert!(
            !secrets.iter().any(|s| b.contains(s.as_str())),
            "{n}.json holds a cookie value from PRISM_YTM_COOKIE"
        );
    }
}

/// Untrusted input (CI, no recordings): bad bodies give `Err`, never a panic.
#[test]
fn untrusted_library_playlists_bad_json_is_err() {
    // ytmapi-rs 0.3.4 reads `"{}"`, `""`, `"null"` and `"[]"` as an empty library (`Ok(vec![])`), so only bodies that
    // are not JSON, or are cut short, must give `Err`.
    for bad in [
        "{\"contents\":",
        "not json",
        "\u{0}",
        "{\"contents\":{\"x\":",
    ] {
        let r = std::panic::catch_unwind(|| parse(bad.to_owned(), &GetLibraryPlaylistsQuery));
        let r = r.unwrap_or_else(|_| panic!("parse panicked on {bad:?}"));
        assert!(r.is_err(), "library playlists: {bad:?} gave Ok");
    }
}

#[test]
fn untrusted_search_bad_json_is_err() {
    for bad in [
        "{}",
        "{\"contents\":",
        "",
        "null",
        "[]",
        "not json",
        "\u{0}",
    ] {
        let r = std::panic::catch_unwind(|| {
            parse(bad.to_owned(), &SearchQuery::<BasicSearch>::from("beatles"))
        });
        let r = r.unwrap_or_else(|_| panic!("parse panicked on {bad:?}"));
        assert!(r.is_err(), "search: {bad:?} gave Ok");
    }
}

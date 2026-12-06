//! S0.4 edge cases that run on CI without recordings: empty, wrong, too much, twice, at once, without access.
//! `read_json` and the `ytm::read` readers are offline (no network, no cookie), so every input here is untrusted.
//! Malformed input gives `Err`; valid JSON of the wrong shape gives `Ok` with an empty result and no panic, as Android's
//! readers do.

use prism_core::ytm::{YtError, read};
use serde_json::{Value, json};
use std::panic::{AssertUnwindSafe, catch_unwind};

/// `read_json` must return, not panic. Returns whether it gave `Ok`.
fn parses(body: &str) -> bool {
    catch_unwind(AssertUnwindSafe(|| read::read_json(body)))
        .unwrap_or_else(|_| panic!("read_json panicked on a body of {} bytes", body.len()))
        .is_ok()
}

/// Every reader on `v`, as JSON, in a fixed order. Panics if any reader panics.
fn all_readers(v: &Value) -> Vec<(&'static str, Value)> {
    catch_unwind(AssertUnwindSafe(|| {
        vec![
            ("library_page", j(read::library_page(v))),
            ("library_albums", j(read::library_albums(v))),
            ("library_artists", j(read::library_artists(v))),
            ("playlist_songs", j(read::playlist_songs(v))),
            ("songs", j(read::songs(v))),
            ("search", j(read::search(v))),
            ("search_top", j(read::search_top(v))),
            ("suggestions", j(read::suggestions(v))),
            ("uploads", j(read::uploads(v))),
            ("lyrics_browse_id", j(read::lyrics_browse_id(v))),
        ]
    }))
    .unwrap_or_else(|_| panic!("a reader panicked on {}", short(v)))
}

fn j<T: serde::Serialize>(t: T) -> Value {
    serde_json::to_value(t).expect("serialises")
}

fn short(v: &Value) -> String {
    let s = v.to_string();
    s.chars().take(80).collect()
}

/// What every reader gives for an answer with nothing it can read.
fn empty_results() -> Vec<(&'static str, Value)> {
    vec![
        ("library_page", json!({ "items": [], "next": null })),
        ("library_albums", json!([])),
        ("library_artists", json!([])),
        ("playlist_songs", json!({ "items": [], "next": null })),
        ("songs", json!([])),
        ("search", json!({ "items": [], "next": null })),
        ("search_top", json!({ "card": null, "songs": [] })),
        ("suggestions", json!({ "texts": [], "items": [] })),
        (
            "uploads",
            json!({ "items": [], "rows": 0, "next": null, "entities": {} }),
        ),
        ("lyrics_browse_id", Value::Null),
    ]
}

fn assert_all_empty(v: &Value) {
    let got = all_readers(v);
    for ((name, got), (_, want)) in got.iter().zip(empty_results()) {
        assert_eq!(*got, want, "{name} on {}", short(v));
    }
}

#[test]
fn edge_empty_and_blank_bodies_are_errors() {
    for b in ["", " ", "\n", "\t\r\n"] {
        assert!(!parses(b), "{b:?} gave Ok");
        assert!(matches!(read::read_json(b), Err(YtError::Json)), "{b:?}");
    }
}

#[test]
fn edge_malformed_bodies_are_json_errors() {
    for b in [
        "not json",
        "{\"contents\":",
        "{\"contents\":{\"x\":",
        "{\"a\":1,}",
        "[1,2,",
        "\u{0}",
        "{\"a\":\"\u{0}\"}",
        "\u{FEFF}{}",
        "{'a':1}",
        "NaN",
    ] {
        assert!(
            matches!(read::read_json(b), Err(YtError::Json)),
            "{b:?} did not give Err(Json)"
        );
    }
}

#[test]
fn edge_valid_json_of_any_kind_parses() {
    for b in [
        "{}", "[]", "null", "true", "0", "\"text\"", "[1,2,3]", " {} \n",
    ] {
        assert!(parses(b), "{b:?} gave Err");
    }
}

#[test]
fn edge_wrong_shape_gives_ok_and_an_empty_result_for_every_reader() {
    for b in [
        json!({}),
        json!([]),
        json!(null),
        json!(true),
        json!(0),
        json!("text"),
        json!([1, 2, 3]),
        json!({ "contents": null }),
        json!({ "contents": [] }),
        json!({ "contents": {} }),
        json!({ "contents": "x" }),
        json!({ "error": { "code": 401, "message": "Request had invalid authentication credentials." } }),
        json!({ "contents": { "singleColumnBrowseResultsRenderer": { "tabs": [] } } }),
        json!({ "contents": { "singleColumnBrowseResultsRenderer": { "tabs": "x" } } }),
        json!({ "contents": { "tabbedSearchResultsRenderer": { "tabs": [ null, 5, "x", [] ] } } }),
    ] {
        assert_all_empty(&b);
    }
}

#[test]
fn edge_rows_with_wrong_types_inside_give_nothing_and_do_not_panic() {
    for row in [
        json!(null),
        json!(5),
        json!("x"),
        json!([]),
        json!({}),
        json!({ "flexColumns": null }),
        json!({ "flexColumns": "no" }),
        json!({ "flexColumns": [ null, 5, "x" ] }),
        json!({ "flexColumns": [ { "musicResponsiveListItemFlexColumnRenderer": 5 } ] }),
        json!({ "flexColumns": [ { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": "x" } } } ] }),
        json!({ "flexColumns": [ { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ null, 5, { "text": 7 } ] } } } ] }),
        json!({ "playlistItemData": 5, "overlay": [], "fixedColumns": "x", "badges": 7, "menu": 3 }),
        json!({ "navigationEndpoint": { "browseEndpoint": 5 } }),
        json!({ "navigationEndpoint": { "watchEndpoint": [] } }),
    ] {
        for key in [
            "musicResponsiveListItemRenderer",
            "musicTwoRowItemRenderer",
            "musicCardShelfRenderer",
        ] {
            let v = json!({ "contents": [ { (key): row.clone() } ] });
            let _ = all_readers(&v);
        }
    }
    // A row that is only a number, in the places the readers look.
    assert_all_empty(
        &json!({ "musicResponsiveListItemRenderer": 5, "musicTwoRowItemRenderer": "x", "musicCardShelfRenderer": [] }),
    );
}

#[test]
fn edge_deep_valid_json_is_read_without_overflowing_the_stack() {
    // serde_json's own limit is 128 levels; stay under it and put the answer at the bottom.
    for depth in [10, 100, 120] {
        let mut v = json!({ "musicShelfRenderer": { "contents": [] } });
        for _ in 0..depth {
            v = json!({ "x": v });
        }
        let text = v.to_string();
        let parsed = read::read_json(&text).unwrap_or_else(|e| panic!("depth {depth}: {e}"));
        assert_all_empty(&parsed);
    }
}

#[test]
fn edge_too_much_big_and_deep_input_is_an_error_not_a_crash() {
    // 20 MB of whitespace-padded junk
    let big = format!("{}x", " ".repeat(20 * 1024 * 1024));
    assert!(!parses(&big));
    // 50 000 array items are fine as JSON, and read as nothing
    let wide = format!("[{}]", vec!["0"; 50_000].join(","));
    let v = read::read_json(&wide).expect("a wide array is JSON");
    assert_all_empty(&v);
    // deep nesting, past serde_json's recursion limit, which read_json keeps
    for depth in [100_000usize, 1_000_000] {
        let deep = format!("{}{}", "[".repeat(depth), "]".repeat(depth));
        assert!(!parses(&deep), "depth {depth} gave Ok");
        let deep_obj = format!("{}1{}", "{\"a\":".repeat(depth), "}".repeat(depth));
        assert!(!parses(&deep_obj), "object depth {depth} gave Ok");
    }
}

#[test]
fn edge_unicode_and_sql_text_comes_through_unchanged() {
    let titles = [
        "\u{1F3B5} \u{202E}rtl\u{200B}zero",
        "'; DROP TABLE songs; --",
        "Ünïcödé 日本語 한국어",
        "tab\tnew\nline",
        "quote\"back\\slash",
    ];
    for t in titles {
        let row = json!({ "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": "v1" },
            "flexColumns": [
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": t } ] } } },
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": t } ] } } } ] } });
        let body = json!({ "contents": [ row ] }).to_string();
        let v = read::read_json(&body).unwrap();
        let songs = serde_json::to_value(read::songs(&v)).unwrap();
        assert_eq!(songs[0]["title"], t, "the title is kept exactly");
        assert_eq!(songs[0]["artists"][0]["name"], t);
    }
}

#[test]
fn edge_twice_gives_the_same_answer() {
    for b in ["{}", "not json", "{\"contents\":", "[1]"] {
        let a = read::read_json(b).map_err(|e| e.to_string());
        let c = read::read_json(b).map_err(|e| e.to_string());
        assert_eq!(a, c, "read_json differs for {b:?}");
    }
    let v = json!({ "contents": [ { "musicResponsiveListItemRenderer": { "flexColumns": [] } } ] });
    assert_eq!(all_readers(&v), all_readers(&v));
}

#[test]
fn edge_at_once_from_many_threads_all_return() {
    let handles: Vec<_> = (0..16)
        .map(|i| {
            std::thread::spawn(move || {
                for _ in 0..200 {
                    let bad = if i % 2 == 0 {
                        "not json"
                    } else {
                        "{\"contents\":"
                    };
                    assert!(read::read_json(bad).is_err());
                    assert!(read::read_json("\u{0}").is_err());
                    let v = read::read_json("{}").unwrap();
                    assert_all_empty(&v);
                }
            })
        })
        .collect();
    for h in handles {
        h.join().expect("a reading thread panicked");
    }
}

#[test]
fn edge_without_access_reading_needs_no_cookie_or_network() {
    let t = std::time::Instant::now();
    assert!(read::read_json("not json").is_err());
    assert_all_empty(&json!({}));
    assert!(
        t.elapsed() < std::time::Duration::from_secs(2),
        "reading took {:?}",
        t.elapsed()
    );
}

#[test]
fn edge_error_text_never_echoes_the_body() {
    // A body holding a secret-shaped value must not come back inside the error text (D-030: nothing prints a cookie).
    let body = "{\"contents\":\"SAPISID=abcSECRET123\" not json";
    let e = read::read_json(body).unwrap_err();
    for text in [e.to_string(), format!("{e:?}")] {
        assert!(
            !text.contains("abcSECRET123") && !text.contains("SAPISID"),
            "error text echoes the body: {text}"
        );
    }
}

#[test]
fn edge_many_rows_are_read_in_reasonable_time() {
    // 20 000 song rows and 20 000 album rows: distinct ids, document order kept, no quadratic blow-up.
    let mut rows = Vec::new();
    for i in 0..20_000 {
        rows.push(json!({ "musicResponsiveListItemRenderer": {
            "playlistItemData": { "videoId": format!("v{i}") },
            "flexColumns": [
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": format!("Song {i}") } ] } } },
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Someone" } ] } } } ] } }));
        rows.push(json!({ "musicResponsiveListItemRenderer": {
            "navigationEndpoint": { "browseEndpoint": { "browseId": format!("MPREb_{i}"), "browseEndpointContextSupportedConfigs": {
                "browseEndpointContextMusicConfig": { "pageType": "MUSIC_PAGE_TYPE_ALBUM" } } } },
            "flexColumns": [
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": format!("Album {i}") } ] } } },
                { "musicResponsiveListItemFlexColumnRenderer": { "text": { "runs": [ { "text": "Album" } ] } } } ] } }));
    }
    let v = read::read_json(&json!({ "contents": rows }).to_string()).unwrap();
    let t = std::time::Instant::now();
    let songs = read::songs(&v);
    let albums = read::library_albums(&v);
    let page = read::library_page(&v);
    assert_eq!(songs.len(), 20_000);
    assert_eq!(albums.len(), 20_000);
    assert_eq!(page.items.len(), 40_000);
    assert_eq!(songs[19_999].id, "v19999", "document order");
    assert!(
        t.elapsed() < std::time::Duration::from_secs(10),
        "reading 40 000 rows took {:?}",
        t.elapsed()
    );
}

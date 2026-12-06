//! S0.4 edge cases that run on CI without recordings: empty, wrong, too much, twice, at once, without access.
//! `parse` is the offline parser (no network, no cookie), so every input here is untrusted.

use prism_core::ytm::parse;
use std::panic::{AssertUnwindSafe, catch_unwind};
use ytmapi_rs::query::search::BasicSearch;
use ytmapi_rs::query::{GetLibraryPlaylistsQuery, GetSearchSuggestionsQuery, SearchQuery};

fn search() -> SearchQuery<'static, BasicSearch> {
    SearchQuery::<BasicSearch>::from("beatles")
}

/// Parse must return, not panic. Returns whether it gave `Ok`.
fn search_ok(body: &str) -> bool {
    catch_unwind(AssertUnwindSafe(|| parse(body.to_owned(), &search())))
        .unwrap_or_else(|_| panic!("parse panicked on a body of {} bytes", body.len()))
        .is_ok()
}

#[test]
fn edge_empty_and_blank_bodies_do_not_panic() {
    for b in ["", " ", "\n", "\t\r\n"] {
        assert!(!search_ok(b), "search: {b:?} gave Ok");
        let r = catch_unwind(|| parse(b.to_owned(), &GetLibraryPlaylistsQuery));
        assert!(r.is_ok(), "library playlists panicked on {b:?}");
    }
}

#[test]
fn edge_wrong_shape_valid_json_is_err_for_search() {
    for b in [
        "true",
        "0",
        "\"text\"",
        "[1,2,3]",
        "{\"contents\":null}",
        "{\"contents\":[]}",
        "{\"contents\":{}}",
        "{\"error\":{\"code\":401,\"message\":\"Request had invalid authentication credentials.\"}}",
        // a library-shaped body is the wrong body for a search query
        "{\"contents\":{\"singleColumnBrowseResultsRenderer\":{\"tabs\":[]}}}",
    ] {
        assert!(!search_ok(b), "search: wrong shape {b:?} gave Ok");
    }
}

#[test]
fn edge_wrong_query_for_the_body_does_not_panic() {
    let body = "{\"contents\":{\"tabbedSearchResultsRenderer\":{\"tabs\":[]}}}";
    let r = catch_unwind(|| parse(body.to_owned(), &GetLibraryPlaylistsQuery));
    assert!(
        r.is_ok(),
        "library playlists query panicked on a search-shaped body"
    );
    let r = catch_unwind(|| parse(body.to_owned(), &GetSearchSuggestionsQuery::from("beatles")));
    assert!(
        r.is_ok(),
        "suggestions query panicked on a search-shaped body"
    );
}

#[test]
fn edge_unicode_and_sql_text_do_not_panic() {
    for b in [
        "{\"contents\":\"\u{1F3B5}\u{202E}\u{0000}\"}",
        "{\"contents\":\"'; DROP TABLE songs; --\"}",
        "\u{FEFF}{}",
        "{\"a\":\"\\ud800\"}", // lone surrogate escape
    ] {
        let _ = search_ok(b);
    }
    // Unicode in the query text as well.
    for q in [
        "",
        "\u{1F3B5}",
        "Ünïcödé 日本語",
        "'; DROP TABLE x; --",
        "a\u{0}b",
    ] {
        let r = catch_unwind(|| parse("{}".to_owned(), &SearchQuery::<BasicSearch>::from(q)));
        assert!(r.is_ok(), "parse panicked with query {q:?}");
        assert!(r.unwrap().is_err(), "query {q:?} on {{}} gave Ok");
    }
}

#[test]
fn edge_too_much_big_and_deep_input_does_not_panic() {
    // 20 MB of whitespace-padded junk
    let big = format!("{}{}", " ".repeat(20 * 1024 * 1024), "x");
    assert!(!search_ok(&big));
    // 50 000 array items
    let wide = format!("[{}]", vec!["0"; 50_000].join(","));
    assert!(!search_ok(&wide));
    // deep nesting, past serde_json's recursion limit
    for depth in [100, 1_000, 100_000] {
        let deep = format!("{}{}", "[".repeat(depth), "]".repeat(depth));
        assert!(!search_ok(&deep), "depth {depth} gave Ok");
        let deep_obj = format!("{}1{}", "{\"a\":".repeat(depth), "}".repeat(depth));
        assert!(!search_ok(&deep_obj), "object depth {depth} gave Ok");
    }
}

#[test]
fn edge_twice_gives_the_same_answer() {
    for b in ["{}", "not json", "{\"contents\":"] {
        let a = parse(b.to_owned(), &search()).map_err(|e| e.to_string());
        let c = parse(b.to_owned(), &search()).map_err(|e| e.to_string());
        assert!(a.is_err() && c.is_err(), "{b:?} gave Ok");
        assert_eq!(
            a.unwrap_err(),
            c.unwrap_err(),
            "error text differs for {b:?}"
        );
    }
}

#[test]
fn edge_at_once_from_many_threads_all_return() {
    let handles: Vec<_> = (0..16)
        .map(|i| {
            std::thread::spawn(move || {
                for _ in 0..200 {
                    let bad = if i % 2 == 0 { "not json" } else { "{}" };
                    assert!(parse(bad.to_owned(), &search()).is_err());
                    assert!(parse("\u{0}".to_owned(), &GetLibraryPlaylistsQuery).is_err());
                }
            })
        })
        .collect();
    for h in handles {
        h.join().expect("a parsing thread panicked");
    }
}

#[test]
fn edge_without_access_parse_needs_no_cookie_or_network() {
    // No cookie, no token: the offline parser still answers (Err for junk), fast, with no network call.
    let t = std::time::Instant::now();
    assert!(parse("not json".to_owned(), &search()).is_err());
    assert!(
        t.elapsed() < std::time::Duration::from_secs(2),
        "parse took {:?}",
        t.elapsed()
    );
}

#[test]
fn edge_error_text_never_echoes_the_body() {
    // A body holding a secret-shaped value must not come back inside the error text (D-030: nothing prints a cookie).
    let body = "{\"contents\":\"SAPISID=abcSECRET123\" not json";
    let e = parse(body.to_owned(), &search()).unwrap_err();
    for text in [e.to_string(), format!("{e:?}")] {
        assert!(
            !text.contains("abcSECRET123"),
            "error text echoes the body: {text}"
        );
    }
}

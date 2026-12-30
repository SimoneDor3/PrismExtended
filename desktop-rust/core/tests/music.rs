//! Plan S2.7a, groundwork for F-004 AC-001: the search calls (`ytm::music`), against a local server that answers by what
//! is asked. The account's cases are Android's `SearchWithAccountTest.kt` (#396, #27).

use prism_core::ytm::YtError;
use prism_core::ytm::client::{InnerTube, Locale, Session};
use prism_core::ytm::music::Music;
use prism_core::ytm::req::SearchFilter::{self, *};
use prism_core::ytm::search_rank::{Taste, TopSearch};
use serde_json::Value;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, Mutex};

/// One request: its endpoint, its `params`, and whether it went with the account.
#[derive(Debug, Clone, PartialEq)]
struct Asked {
    endpoint: String,
    params: Option<String>,
    account: bool,
}

impl Asked {
    fn is(&self, filter: SearchFilter) -> bool {
        self.endpoint == "search" && self.params.as_deref() == filter.params()
    }
}

type Seen = Arc<Mutex<Vec<Asked>>>;

/// A YouTube Music that gives each request what `answer` says: a status and a body.
fn music(
    signed_in: bool,
    answer: impl Fn(&Asked) -> (u16, String) + Send + 'static,
) -> (Music, Seen) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let seen = Seen::default();
    let log = seen.clone();
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let mut stream = BufReader::new(stream.unwrap());
            let (mut head, mut line) = (String::new(), String::new());
            while stream.read_line(&mut line).is_ok_and(|n| n > 2) {
                head.push_str(&line);
                line.clear();
            }
            let headers = head.to_lowercase();
            let length = headers
                .lines()
                .find_map(|l| l.strip_prefix("content-length: "));
            let mut body = vec![0; length.map_or(0, |n| n.trim().parse().unwrap())];
            stream.read_exact(&mut body).unwrap();
            let endpoint = head
                .split("/youtubei/v1/")
                .nth(1)
                .and_then(|r| r.split('?').next());
            let (status, body) = match endpoint {
                None => (200, "<html></html>".into()),
                Some(endpoint) => {
                    let body: Value = serde_json::from_slice(&body).unwrap();
                    let asked = Asked {
                        endpoint: endpoint.into(),
                        params: body["params"].as_str().map(String::from),
                        account: headers.contains("\ncookie: "),
                    };
                    let answer = answer(&asked);
                    log.lock().unwrap().push(asked);
                    answer
                }
            };
            let _ = write!(
                stream.get_mut(),
                "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
        }
    });
    let session = signed_in.then(|| Session {
        cookie: "SAPISID=abc".into(),
        visitor_data: "VISITOR".into(),
        data_sync_id: String::new(),
        auth_user: 0,
    });
    let api = InnerTube::with_base_url(session, Locale::new("en", "US"), &base);
    (Music::new(api), seen)
}

const BEAT_IT: &str = r#"{"contents":{"musicShelfRenderer":{"contents":[{"musicResponsiveListItemRenderer":{"flexColumns":[
    {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Beat It"}]}}},
    {"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Michael Jackson"}]}}}],
    "playlistItemData":{"videoId":"oRdxUFDoQe0"}}}]}}}"#;

fn found() -> (u16, String) {
    (200, BEAT_IT.into())
}

fn nothing() -> (u16, String) {
    (200, "{}".into())
}

/// Serves the songs to the account only, as YouTube Music does where it needs Premium.
fn korea(signed_in: bool) -> (Music, Seen) {
    music(signed_in, |a| if a.account { found() } else { nothing() })
}

fn accounts(seen: &Seen) -> Vec<bool> {
    seen.lock().unwrap().iter().map(|a| a.account).collect()
}

async fn hits(m: &Music, query: &str, filter: SearchFilter) -> usize {
    m.search(query, filter, None).await.unwrap().items.len()
}

#[tokio::test]
async fn f004_ac001_an_empty_song_search_is_asked_again_with_the_account() {
    for filter in [Songs, Videos] {
        let (m, seen) = korea(true);
        assert_eq!(hits(&m, "beat it", filter).await, 1);
        assert_eq!(accounts(&seen), [false, true]);
        // From then on straight with it, other kinds too.
        assert_eq!(hits(&m, "thriller", Albums).await, 1);
        assert_eq!(accounts(&seen), [false, true, true]);
        // Not what is being typed: YouTube would keep every keystroke in the account's history.
        m.suggestions("thri").await.unwrap();
        assert_eq!(accounts(&seen), [false, true, true, false]);
    }
}

#[tokio::test]
async fn f004_ac001_no_search_goes_with_the_account_without_need() {
    // Signed out there is none to ask with.
    let (m, seen) = korea(false);
    assert_eq!(hits(&m, "beat it", Songs).await, 0);
    assert_eq!(accounts(&seen), [false]);
    // Kinds YouTube serves everywhere, a further page, and nothing typed.
    let (m, seen) = korea(true);
    assert_eq!(hits(&m, "beat it", Albums).await, 0);
    let more = m.search("beat it", Songs, Some("MORE")).await.unwrap();
    assert!(more.items.is_empty());
    assert_eq!(hits(&m, "  ", Songs).await, 0);
    assert_eq!(accounts(&seen), [false; 3]);
    // What is found without it stays without it.
    let (m, seen) = music(true, |_| found());
    assert_eq!(hits(&m, "beat it", Songs).await, 1);
    assert_eq!(hits(&m, "thriller", Songs).await, 1);
    assert_eq!(accounts(&seen), [false, false]);
}

#[tokio::test]
async fn f004_ac001_a_refused_second_ask_leaves_the_first_answer() {
    let (m, seen) = music(true, |a| match a.account {
        true => (500, "{}".into()),
        false => nothing(),
    });
    assert_eq!(hits(&m, "beat it", Songs).await, 0);
    assert_eq!(hits(&m, "beat it", Songs).await, 0);
    assert_eq!(accounts(&seen), [false, true, false, true]);
}

#[tokio::test]
async fn f004_ac001_the_top_search_asks_for_every_kind_at_once_and_ranks_them() {
    let (m, seen) = music(false, |a| match a.is(Songs) {
        true => found(),
        false => nothing(),
    });
    let r = m.search_top("beat it", &Taste::default()).await.unwrap();
    assert_eq!(r.top.unwrap().id(), "oRdxUFDoQe0");
    let seen = seen.lock().unwrap();
    assert_eq!(seen.len(), 6);
    for kind in [Top, Songs, Albums, Artists, Playlists, Videos] {
        assert!(seen.iter().any(|a| a.is(kind)), "{kind:?}");
    }
}

#[tokio::test]
async fn f004_ac001_a_top_search_shows_what_came_when_a_part_fails() {
    let (m, _) = music(false, |a| match a.is(Songs) {
        true => found(),
        false => (500, "{}".into()),
    });
    let r = m.search_top("beat it", &Taste::default()).await.unwrap();
    assert_eq!(r.top.unwrap().id(), "oRdxUFDoQe0");
}

#[tokio::test]
async fn f004_ac001_finding_nothing_is_not_failing() {
    let (m, _) = music(false, |_| nothing());
    let r = m.search_top("zzz", &Taste::default()).await.unwrap();
    assert_eq!(r, TopSearch::default());
    let (m, _) = music(false, |a| match a.is(Songs) {
        true => (500, "{}".into()),
        false => nothing(),
    });
    let e = m.search_top("zzz", &Taste::default()).await.unwrap_err();
    assert!(matches!(e, YtError::Http { status: 500, .. }), "{e}");
}

/// `cargo test -p prism_core --test music -- --ignored --nocapture`
#[tokio::test]
#[ignore = "goes to YouTube; run by hand"]
async fn the_real_youtube_music() {
    let m = Music::new(InnerTube::new(None, Locale::new("en", "US")));
    for (query, title) in [
        ("after hours", "After Hours"),
        ("rhcp", "Red Hot Chili Peppers"),
        ("halo", "Halo"),
        ("africa", "Africa"),
        ("upside down", "Upside Down"),
        ("taylor swfit", "Taylor Swift"),
    ] {
        let t = std::time::Instant::now();
        let r = m.search_top(query, &Taste::default()).await.unwrap();
        let top = r.top.expect("a top result");
        let sections = r.sections.iter().map(|(f, l)| (*f, l.len()));
        println!(
            "{query:14} {:?}: {} | {} | {:?}",
            t.elapsed(),
            top.title(),
            top.subtitle(),
            sections.collect::<Vec<_>>()
        );
        assert_eq!(top.title(), title);
    }
    let s = m.suggestions("bohemian").await.unwrap();
    println!("{:?}, {} items", s.texts, s.items.len());
    assert!(!s.texts.is_empty());
    let first = m.search("halo", Songs, None).await.unwrap();
    let next = m
        .search("halo", Songs, first.next.as_deref())
        .await
        .unwrap();
    println!("{} songs, then {}", first.items.len(), next.items.len());
    assert!(!next.items.is_empty());
}

//! Plan S0.4 (D-031): `ytm::client::InnerTube`, the port of Android's `InnerTube.kt:38-227` and `:295-313`, against a
//! local server on `127.0.0.1` (`InnerTube::with_base_url`). The server answers every request with `Connection: close`:
//! a `GET /` gives 200 and a page, and each `POST` gives the next scripted answer. No real network, no real account.
//!
//! S0.4 has no acceptance criteria of its own; each test is named `s0_4_<what>`.

use prism_core::ytm::YtError;
use prism_core::ytm::client::{self, InnerTube, Locale, Session};
use prism_core::ytm::req;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};

const SECRET: &str = "abcSECRET123";
const INVALID_ARGUMENT: &str = r#"{"error":{"message":"Request contains an invalid argument."}}"#;

#[derive(Clone, Debug)]
struct Seen {
    method: String,
    path: String,
    headers: HashMap<String, String>,
    body: String,
}

impl Seen {
    fn json(&self) -> Value {
        serde_json::from_str(&self.body)
            .unwrap_or_else(|e| panic!("the POST body is not JSON: {e}"))
    }
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(name).map(String::as_str)
    }
}

struct Server {
    addr: SocketAddr,
    seen: Arc<Mutex<Vec<Seen>>>,
}

impl Server {
    fn base(&self) -> String {
        format!("http://{}", self.addr)
    }
    fn posts(&self) -> Vec<Seen> {
        self.seen
            .lock()
            .unwrap()
            .iter()
            .filter(|s| s.method == "POST")
            .cloned()
            .collect()
    }
    fn gets(&self) -> Vec<Seen> {
        self.seen
            .lock()
            .unwrap()
            .iter()
            .filter(|s| s.method == "GET")
            .cloned()
            .collect()
    }
}

fn read_request(stream: &mut TcpStream) -> Option<Seen> {
    let mut buf = Vec::new();
    let mut chunk = [0u8; 4096];
    let head_end = loop {
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break i;
        }
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            return None;
        }
        buf.extend_from_slice(&chunk[..n]);
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
    let mut lines = head.split("\r\n");
    let mut first = lines.next()?.split(' ');
    let method = first.next()?.to_string();
    let path = first.next()?.to_string();
    let headers: HashMap<String, String> = lines
        .filter_map(|l| l.split_once(':'))
        .map(|(k, v)| (k.trim().to_lowercase(), v.trim().to_string()))
        .collect();
    let len: usize = headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let mut body = buf[head_end + 4..].to_vec();
    while body.len() < len {
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&chunk[..n]);
    }
    Some(Seen {
        method,
        path,
        headers,
        body: String::from_utf8_lossy(&body).to_string(),
    })
}

/// Serves from a thread until the test ends. `page` answers `GET /`; each `POST` takes the next of `script`
/// (status, body); with the script used up, a POST gets 500 and `{}`.
fn serve(script: &[(u16, &str)], page: &str) -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind 127.0.0.1:0");
    let addr = listener.local_addr().unwrap();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = Arc::clone(&seen);
    let mut script: std::collections::VecDeque<(u16, String)> =
        script.iter().map(|(c, b)| (*c, (*b).to_string())).collect();
    let page = page.to_string();
    std::thread::spawn(move || {
        for conn in listener.incoming() {
            let Ok(mut stream) = conn else { continue };
            let Some(req) = read_request(&mut stream) else {
                continue;
            };
            let (status, body) = if req.method == "GET" {
                (200, page.clone())
            } else {
                script.pop_front().unwrap_or((500, "{}".to_string()))
            };
            log.lock().unwrap().push(req);
            let reply = format!(
                "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
            let _ = stream.write_all(reply.as_bytes());
            let _ = stream.flush();
        }
    });
    Server { addr, seen }
}

fn session() -> Session {
    Session {
        cookie: format!("SAPISID={SECRET}"),
        visitor_data: "VISITOR".into(),
        data_sync_id: "BRAND||USER".into(),
        auth_user: 0,
    }
}

fn client_for(s: &Server, session: Option<Session>, locale: Locale) -> InnerTube {
    InnerTube::with_base_url(session, locale, &s.base())
}

fn en() -> Locale {
    Locale::new("en", "US")
}

fn home() -> req::Request {
    req::browse("FEmusic_home", None)
}

fn no_secret(e: &YtError) {
    for text in [e.to_string(), format!("{e:?}")] {
        assert!(
            !text.contains(SECRET),
            "error text holds the cookie: {text}"
        );
    }
}

// ---------------------------------------------------------------- the 400 rule (InnerTube.kt:198-216)

#[tokio::test]
async fn s0_4_a_400_is_retried_once_with_a_plain_context() {
    let s = serve(&[(400, INVALID_ARGUMENT), (200, "{}")], "");
    let c = client_for(&s, Some(session()), en());
    let r = c.post(&home()).await;
    assert!(r.is_ok(), "the plain retry went through: {r:?}");
    let posts = s.posts();
    assert_eq!(posts.len(), 2, "one request and one retry");
    let (first, second) = (posts[0].json(), posts[1].json());
    assert_eq!(first["context"]["user"]["onBehalfOfUser"], "BRAND");
    assert_eq!(first["context"]["client"]["visitorData"], "VISITOR");
    assert_eq!(
        second["context"]["user"]["onBehalfOfUser"], "BRAND",
        "never as the main account instead (D-020)"
    );
    assert!(second["context"]["client"].get("visitorData").is_none());
    assert!(
        posts[1].header("x-goog-visitor-id").is_none(),
        "a plain request sends no visitor id header"
    );
    assert!(
        posts[1].header("cookie").is_some(),
        "a plain request is still the account's"
    );
}

#[tokio::test]
async fn s0_4_a_plain_context_stays_after_the_retry_worked() {
    let s = serve(&[(400, INVALID_ARGUMENT), (200, "{}"), (200, "{}")], "");
    let c = client_for(&s, Some(session()), Locale::new("de", "DE"));
    c.post(&home()).await.expect("first call");
    c.post(&home()).await.expect("second call");
    let posts = s.posts();
    assert_eq!(posts.len(), 3);
    let (first, retry, later) = (posts[0].json(), posts[1].json(), posts[2].json());
    assert_eq!(first["context"]["client"]["hl"], "de");
    assert_eq!(first["context"]["client"]["gl"], "DE");
    for (n, p) in [("retry", &retry), ("later call", &later)] {
        assert_eq!(p["context"]["client"]["hl"], "en", "{n}: plain hl");
        assert_eq!(p["context"]["client"]["gl"], "US", "{n}: plain gl");
        assert_eq!(
            p["context"]["user"]["onBehalfOfUser"], "BRAND",
            "{n}: brand"
        );
        assert!(
            p["context"]["client"].get("visitorData").is_none(),
            "{n}: no visitorData"
        );
    }
}

#[tokio::test]
async fn s0_4_two_400s_give_the_first_error_and_clear_the_plain_flag() {
    let s = serve(
        &[
            (400, INVALID_ARGUMENT),
            (400, r#"{"error":{"message":"second"}}"#),
            (200, "{}"),
        ],
        "",
    );
    let c = client_for(&s, Some(session()), en());
    match c.post(&home()).await {
        Err(YtError::Http {
            status: 400,
            message,
        }) => assert_eq!(
            message.as_deref(),
            Some("Request contains an invalid argument."),
            "the first error is the one returned"
        ),
        other => panic!("expected Http 400, got {other:?}"),
    }
    c.post(&home()).await.expect("the next call");
    let posts = s.posts();
    assert_eq!(posts.len(), 3);
    assert_eq!(
        posts[2].json()["context"]["client"]["visitorData"],
        "VISITOR",
        "after a failed retry the next call goes out with the context that is not plain"
    );
}

#[tokio::test]
async fn s0_4_a_400_while_already_plain_is_not_retried() {
    // Plain is set by a retry that worked; a later 400 then gets no second try.
    let s = serve(
        &[
            (400, INVALID_ARGUMENT),
            (200, "{}"),
            (400, INVALID_ARGUMENT),
        ],
        "",
    );
    let c = client_for(&s, Some(session()), en());
    c.post(&home()).await.expect("first call");
    let r = c.post(&home()).await;
    assert!(matches!(r, Err(YtError::Http { status: 400, .. })), "{r:?}");
    assert_eq!(s.posts().len(), 3, "no retry of the third request");
}

// ---------------------------------------------------------------- anonymous and 404

#[tokio::test]
async fn s0_4_a_404_on_browse_is_asked_again_without_the_account() {
    let s = serve(&[(404, "{}"), (200, "{}")], "");
    let c = client_for(&s, Some(session()), en());
    c.browse("FEmusic_home", None).await.expect("second try");
    let posts = s.posts();
    assert_eq!(posts.len(), 2);
    assert!(posts[0].header("cookie").is_some());
    assert!(
        posts[1].header("cookie").is_none(),
        "the second POST carries no Cookie"
    );
    assert!(posts[1].header("authorization").is_none());
    assert!(posts[1].header("x-goog-authuser").is_none());
    let second = posts[1].json();
    assert!(second["context"]["user"].get("onBehalfOfUser").is_none());
    assert_eq!(
        second["context"]["client"]["visitorData"], "VISITOR",
        "the visitor id stays"
    );
    assert_eq!(second["browseId"], "FEmusic_home");
}

#[tokio::test]
async fn s0_4_two_404s_give_the_first_error() {
    let s = serve(
        &[
            (404, r#"{"error":{"message":"first"}}"#),
            (404, r#"{"error":{"message":"second"}}"#),
        ],
        "",
    );
    let c = client_for(&s, Some(session()), en());
    match c.browse("FEmusic_home", None).await {
        Err(YtError::Http {
            status: 404,
            message,
        }) => {
            assert_eq!(message.as_deref(), Some("first"))
        }
        other => panic!("expected Http 404, got {other:?}"),
    }
    assert_eq!(s.posts().len(), 2);
}

#[tokio::test]
async fn s0_4_a_404_on_post_is_not_retried() {
    let s = serve(&[(404, "{}"), (200, "{}")], "");
    let c = client_for(&s, Some(session()), en());
    let r = c.post(&home()).await;
    assert!(matches!(r, Err(YtError::Http { status: 404, .. })), "{r:?}");
    assert_eq!(s.posts().len(), 1);
}

#[tokio::test]
async fn s0_4_post_anonymous_sends_no_account_and_does_not_retry() {
    let s = serve(&[(400, INVALID_ARGUMENT), (200, "{}")], "");
    let c = client_for(&s, Some(session()), en());
    let r = c
        .post_anonymous(&req::search("q", req::SearchFilter::Top))
        .await;
    assert!(matches!(r, Err(YtError::Http { status: 400, .. })), "{r:?}");
    let posts = s.posts();
    assert_eq!(posts.len(), 1, "no retry on the anonymous path");
    assert!(posts[0].header("cookie").is_none());
    assert!(posts[0].header("authorization").is_none());
    assert!(posts[0].header("x-goog-authuser").is_none());
    let body = posts[0].json();
    assert!(body["context"]["user"].get("onBehalfOfUser").is_none());
    assert_eq!(body["context"]["client"]["visitorData"], "VISITOR");
    assert_eq!(body["query"], "q");
}

#[tokio::test]
async fn s0_4_post_anonymous_raw_gives_the_body_as_returned() {
    let raw = " {\"b\": 1,\n \"a\" : [ ] } ";
    let s = serve(&[(200, raw)], "");
    let c = client_for(&s, Some(session()), en());
    let got = c.post_anonymous_raw(&req::suggestions("q")).await;
    assert_eq!(got.as_deref().ok(), Some(raw));
}

// ---------------------------------------------------------------- the request itself

#[tokio::test]
async fn s0_4_the_request_has_android_s_url_headers_and_body() {
    let s = serve(&[(200, "{}")], "");
    let c = client_for(&s, Some(session()), en());
    c.post(&home()).await.expect("ok");
    let p = &s.posts()[0];
    assert_eq!(p.path, "/youtubei/v1/browse?prettyPrint=false");
    assert_eq!(p.header("origin"), Some(client::ORIGIN));
    assert_eq!(p.header("referer"), Some("https://music.youtube.com/"));
    assert_eq!(p.header("x-origin"), Some(client::ORIGIN));
    assert_eq!(p.header("x-youtube-client-name"), Some("67"));
    assert_eq!(
        p.header("x-youtube-client-version"),
        Some(client::DEFAULT_CLIENT_VERSION)
    );
    assert_eq!(p.header("user-agent"), Some(client::USER_AGENT));
    assert_eq!(p.header("x-goog-visitor-id"), Some("VISITOR"));
    assert_eq!(p.header("x-goog-authuser"), Some("0"));
    assert_eq!(
        p.header("cookie"),
        Some(format!("SAPISID={SECRET}").as_str())
    );
    let auth = p.header("authorization").expect("an Authorization header");
    assert!(auth.starts_with("SAPISIDHASH "), "{auth}");
    let b = p.json();
    let keys: Vec<&String> = b.as_object().unwrap().keys().collect();
    assert_eq!(
        keys,
        ["context", "browseId"],
        "context first, then the body's keys"
    );
    assert_eq!(b["context"]["client"]["clientName"], "WEB_REMIX");
    assert_eq!(b["context"]["client"]["platform"], "DESKTOP");
    assert_eq!(
        b["context"]["client"]["clientVersion"],
        client::DEFAULT_CLIENT_VERSION
    );
    assert_eq!(b["context"]["client"]["userAgent"], client::USER_AGENT);
}

#[tokio::test]
async fn s0_4_a_continuation_goes_with_its_url_query() {
    let s = serve(&[(200, "{}")], "");
    let c = client_for(&s, Some(session()), en());
    c.continue_browse("T0K").await.expect("ok");
    let p = &s.posts()[0];
    assert_eq!(
        p.path,
        "/youtubei/v1/browse?prettyPrint=false&ctoken=T0K&continuation=T0K&type=next"
    );
    assert_eq!(p.json()["continuation"], "T0K");
}

#[tokio::test]
async fn s0_4_without_a_session_nothing_of_an_account_goes_out() {
    let s = serve(&[(200, "{}")], "");
    let c = client_for(&s, None, en());
    assert!(!c.signed_in());
    c.post(&home()).await.expect("ok");
    let p = &s.posts()[0];
    assert!(p.header("cookie").is_none());
    assert!(p.header("authorization").is_none());
    assert!(p.header("x-goog-authuser").is_none());
    assert!(p.json()["context"]["user"].get("onBehalfOfUser").is_none());
}

#[tokio::test]
async fn s0_4_signed_in_and_visitor_data_say_what_the_session_holds() {
    let s = serve(&[], "");
    let c = client_for(&s, Some(session()), en());
    assert!(c.signed_in());
    assert_eq!(c.visitor_data(), "VISITOR");
    let none = client_for(&s, None, en());
    assert_eq!(none.visitor_data(), "");
}

// ---------------------------------------------------------------- the one-time version fetch

const PAGE: &str =
    r#"<html>"INNERTUBE_CLIENT_VERSION":"1.99.TEST","VISITOR_DATA":"FETCHEDV"</html>"#;

#[tokio::test]
async fn s0_4_the_client_version_and_visitor_id_are_fetched_once() {
    let s = serve(&[(200, "{}"), (200, "{}")], PAGE);
    let anon = Session {
        visitor_data: String::new(),
        ..session()
    };
    let c = client_for(&s, Some(anon), en());
    c.post(&home()).await.expect("first");
    c.post(&home()).await.expect("second");
    let gets = s.gets();
    assert_eq!(gets.len(), 1, "the fetch happens once");
    assert_eq!(gets[0].path, "/");
    for p in s.posts() {
        let b = p.json();
        assert_eq!(b["context"]["client"]["clientVersion"], "1.99.TEST");
        assert_eq!(b["context"]["client"]["visitorData"], "FETCHEDV");
        assert_eq!(p.header("x-youtube-client-version"), Some("1.99.TEST"));
        assert_eq!(p.header("x-goog-visitor-id"), Some("FETCHEDV"));
    }
    assert_eq!(c.visitor_data(), "FETCHEDV");
}

#[tokio::test]
async fn s0_4_a_visitor_id_the_session_holds_is_kept() {
    let s = serve(&[(200, "{}")], PAGE);
    let c = client_for(&s, Some(session()), en());
    c.post(&home()).await.expect("ok");
    let b = s.posts()[0].json();
    assert_eq!(b["context"]["client"]["clientVersion"], "1.99.TEST");
    assert_eq!(b["context"]["client"]["visitorData"], "VISITOR");
    assert_eq!(c.visitor_data(), "VISITOR");
}

// ---------------------------------------------------------------- the 403 rule (InnerTube.kt, retryOnce403)

#[tokio::test]
async fn a_403_reads_the_page_again_as_the_account_and_asks_once_more() {
    let s = serve(&[(403, "{}"), (200, r#"{"ok":1}"#), (200, "{}")], PAGE);
    let saved = Arc::new(Mutex::new(Vec::new()));
    let log = Arc::clone(&saved);
    let c = client_for(&s, Some(session()), en()).with_visitor_saver(Arc::new(move |v: &str| {
        log.lock().unwrap().push(v.to_owned());
    }));
    assert_eq!(c.post(&home()).await.expect("the second answer")["ok"], 1);
    c.post(&home()).await.expect("later requests");
    let gets = s.gets();
    assert_eq!(gets.len(), 2, "the start's reading, and one after the 403");
    assert_eq!(gets[0].header("cookie"), None);
    let cookie = format!("SAPISID={SECRET}");
    assert_eq!(gets[1].header("cookie"), Some(cookie.as_str()));
    let visitors: Vec<_> = s
        .posts()
        .iter()
        .map(|p| p.header("x-goog-visitor-id").map(str::to_owned))
        .collect();
    let of = |v: &str| Some(v.to_owned());
    assert_eq!(visitors, [of("VISITOR"), of("FETCHEDV"), of("FETCHEDV")]);
    assert_eq!(*saved.lock().unwrap(), ["FETCHEDV"]);
}

#[tokio::test]
async fn a_second_403_stands_and_the_page_is_not_read_again_at_once() {
    let no = r#"{"error":{"message":"nope"}}"#;
    let s = serve(&[(403, no), (403, no), (403, no), (403, no)], PAGE);
    let c = client_for(&s, Some(session()), en());
    for r in [
        c.post_raw(&home()).await,
        c.post_anonymous_raw(&home()).await,
    ] {
        match r {
            Err(e @ YtError::Http { status: 403, .. }) => no_secret(&e),
            other => panic!("{other:?}"),
        }
    }
    assert_eq!(s.posts().len(), 4, "each asked twice");
    assert_eq!(s.gets().len(), 2, "the refused requests share one reading");
}

#[tokio::test]
async fn s0_4_requests_that_arrive_together_fetch_once() {
    let s = serve(&[(200, "{}"), (200, "{}"), (200, "{}"), (200, "{}")], PAGE);
    let c = client_for(&s, Some(session()), en());
    let r = home();
    let (a, b, d, e) = tokio::join!(c.post(&r), c.post(&r), c.post(&r), c.post(&r));
    assert!(a.is_ok() && b.is_ok() && d.is_ok() && e.is_ok());
    assert_eq!(s.gets().len(), 1);
    for p in s.posts() {
        assert_eq!(
            p.json()["context"]["client"]["clientVersion"],
            "1.99.TEST",
            "every request waited for the version"
        );
    }
}

#[tokio::test]
async fn s0_4_a_failed_version_fetch_keeps_the_constant() {
    let s = serve(&[(200, "{}")], "<html>nothing here</html>");
    let c = client_for(&s, Some(session()), en());
    c.post(&home()).await.expect("ok");
    assert_eq!(
        s.posts()[0].json()["context"]["client"]["clientVersion"],
        client::DEFAULT_CLIENT_VERSION
    );
}

#[tokio::test]
async fn s0_4_payload_never_fetches() {
    let s = serve(&[], PAGE);
    let c = client_for(&s, Some(session()), en());
    let p = c.payload(&json!({"browseId": "x", "params": "y"}), false);
    assert_eq!(
        p["context"]["client"]["clientVersion"],
        client::DEFAULT_CLIENT_VERSION
    );
    let keys: Vec<&String> = p.as_object().unwrap().keys().collect();
    assert_eq!(keys, ["context", "browseId", "params"]);
    assert!(
        s.gets().is_empty() && s.posts().is_empty(),
        "no request was made"
    );
}

#[tokio::test]
async fn s0_4_payload_anonymous_drops_the_brand_account_only() {
    let s = serve(&[], "");
    let c = client_for(&s, Some(session()), en());
    let account = c.payload(&json!({}), false);
    let anon = c.payload(&json!({}), true);
    assert_eq!(account["context"]["user"]["onBehalfOfUser"], "BRAND");
    assert!(anon["context"]["user"].get("onBehalfOfUser").is_none());
    assert_eq!(anon["context"]["client"]["visitorData"], "VISITOR");
}

#[tokio::test]
async fn s0_4_a_brand_account_needs_both_halves_of_the_data_sync_id() {
    let s = serve(&[], "");
    for (id, brand) in [
        ("BRAND||USER", Some("BRAND")),
        ("BRAND", None),
        ("BRAND||", None),
        ("||USER", None),
        ("", None),
    ] {
        let c = client_for(
            &s,
            Some(Session {
                data_sync_id: id.into(),
                ..session()
            }),
            en(),
        );
        let p = c.payload(&json!({}), false);
        match brand {
            Some(b) => assert_eq!(p["context"]["user"]["onBehalfOfUser"], b, "{id:?}"),
            None => assert!(
                p["context"]["user"].get("onBehalfOfUser").is_none(),
                "{id:?} named a brand account"
            ),
        }
    }
}

// ---------------------------------------------------------------- errors say nothing of the account

#[tokio::test]
async fn s0_4_error_text_never_holds_the_cookie_or_the_body() {
    // The body echoes the cookie where YouTube's error.message is not.
    let echo = format!(r#"{{"echo":"SAPISID={SECRET}"}}"#);
    let html = format!("<html>SAPISID={SECRET}</html>");
    let not_json = format!("not json SAPISID={SECRET}");
    let s = serve(
        &[
            (500, echo.as_str()),
            (502, html.as_str()),
            (200, not_json.as_str()),
            (400, INVALID_ARGUMENT),
            (400, INVALID_ARGUMENT),
        ],
        "",
    );
    let c = client_for(&s, Some(session()), en());
    match c.post(&home()).await {
        Err(
            e @ YtError::Http {
                status: 500,
                message: None,
            },
        ) => no_secret(&e),
        other => panic!("500 with no error.message: {other:?}"),
    }
    match c.post(&home()).await {
        Err(
            e @ YtError::Http {
                status: 502,
                message: None,
            },
        ) => no_secret(&e),
        other => panic!("502 with an HTML body: {other:?}"),
    }
    match c.post(&home()).await {
        Err(e @ YtError::Json) => no_secret(&e),
        other => panic!("200 with a body that is not JSON: {other:?}"),
    }
    match c.post(&home()).await {
        Err(e @ YtError::Http { status: 400, .. }) => no_secret(&e),
        other => panic!("400 twice: {other:?}"),
    }
}

#[tokio::test]
async fn s0_4_a_post_raw_gives_the_body_even_when_it_is_not_json() {
    let s = serve(&[(200, "not json at all")], "");
    let c = client_for(&s, Some(session()), en());
    let got = c.post_raw(&home()).await;
    assert_eq!(got.as_deref().ok(), Some("not json at all"));
}

#[tokio::test]
async fn s0_4_a_200_that_is_not_json_is_a_json_error() {
    let s = serve(&[(200, "<html></html>")], "");
    let c = client_for(&s, Some(session()), en());
    assert!(matches!(c.post(&home()).await, Err(YtError::Json)));
}

#[tokio::test]
async fn s0_4_nobody_listening_is_a_network_error() {
    let dead = {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        l.local_addr().unwrap()
    };
    let c = InnerTube::with_base_url(Some(session()), en(), &format!("http://{dead}"));
    match c.post(&home()).await {
        Err(e @ YtError::Network) => {
            no_secret(&e);
            assert!(!e.to_string().is_empty());
        }
        other => panic!("expected Network, got {other:?}"),
    }
}

// ---------------------------------------------------------------- types

#[test]
fn s0_4_the_client_is_send_and_sync_and_errors_are_errors() {
    fn send_sync<T: Send + Sync>() {}
    fn is_error<E: std::error::Error>() {}
    send_sync::<InnerTube>();
    is_error::<YtError>();
}

#[test]
fn s0_4_the_session_debug_prints_no_cookie() {
    let text = format!("{:?}", session());
    assert!(!text.contains(SECRET), "{text}");
    assert_eq!(session().clone().auth_user, 0);
}

#[test]
fn s0_4_constants_are_android_s() {
    assert_eq!(client::ORIGIN, "https://music.youtube.com");
    assert_eq!(client::DEFAULT_CLIENT_VERSION, "1.20260928.13.00");
    assert_eq!(client::REQUEST_TIMEOUT, std::time::Duration::from_secs(20));
    assert_eq!(
        client::USER_AGENT,
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
    );
}

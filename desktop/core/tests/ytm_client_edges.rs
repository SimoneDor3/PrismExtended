//! S0.4 client edge cases the acceptance criteria allow: empty, wrong, too much, twice, at once, without access.
//! Same local-server approach as `ytm_client.rs` (`InnerTube::with_base_url` on `127.0.0.1`); no real network or account.
//! Each test is named `edge_<what>`.

use prism_core::ytm::YtError;
use prism_core::ytm::client::{self, InnerTube, Locale, Session};
use prism_core::ytm::req;
use serde_json::Value;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const SECRET: &str = "edgeSECRET987";

#[derive(Clone, Debug)]
struct Seen {
    method: String,
    path: String,
    head: String,
    body: String,
}

/// What a scripted answer does.
#[derive(Clone)]
enum Reply {
    Full(u16, Vec<u8>),
    Raw(Vec<u8>),
    Silent,
    Close,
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
    fn all(&self) -> Vec<Seen> {
        self.seen.lock().unwrap().clone()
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
    let mut first = head.split("\r\n").next()?.split(' ');
    let method = first.next()?.to_string();
    let path = first.next()?.to_string();
    let len: usize = head
        .split("\r\n")
        .filter_map(|l| l.split_once(':'))
        .find(|(k, _)| k.trim().eq_ignore_ascii_case("content-length"))
        .and_then(|(_, v)| v.trim().parse().ok())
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
        head,
        body: String::from_utf8_lossy(&body).to_string(),
    })
}

/// `GET /` gives 200 and an empty page; each POST takes the next reply (then 200 `{}`).
fn serve(script: Vec<Reply>) -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
    let addr = listener.local_addr().unwrap();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = Arc::clone(&seen);
    let script = Arc::new(Mutex::new(std::collections::VecDeque::from(script)));
    std::thread::spawn(move || {
        for conn in listener.incoming() {
            let Ok(mut stream) = conn else { continue };
            let script = Arc::clone(&script);
            let log = Arc::clone(&log);
            std::thread::spawn(move || {
                let Some(req) = read_request(&mut stream) else {
                    return;
                };
                let reply = if req.method == "GET" {
                    Reply::Full(200, Vec::new())
                } else {
                    script
                        .lock()
                        .unwrap()
                        .pop_front()
                        .unwrap_or(Reply::Full(200, b"{}".to_vec()))
                };
                log.lock().unwrap().push(req);
                match reply {
                    Reply::Full(status, body) => {
                        let head = format!(
                            "HTTP/1.1 {status} X\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            body.len()
                        );
                        let _ = stream.write_all(head.as_bytes());
                        let _ = stream.write_all(&body);
                    }
                    Reply::Raw(bytes) => {
                        let _ = stream.write_all(&bytes);
                    }
                    Reply::Silent => std::thread::sleep(Duration::from_secs(60)),
                    Reply::Close => {}
                }
                let _ = stream.flush();
            });
        }
    });
    Server { addr, seen }
}

fn full(status: u16, body: &str) -> Reply {
    Reply::Full(status, body.as_bytes().to_vec())
}

fn session_with(cookie: &str) -> Session {
    Session {
        cookie: cookie.into(),
        visitor_data: "VISITOR".into(),
        data_sync_id: "BRAND||USER".into(),
        auth_user: 0,
    }
}

fn session() -> Session {
    session_with(&format!("SAPISID={SECRET}"))
}

fn en() -> Locale {
    Locale::new("en", "US")
}

fn client_for(s: &Server) -> InnerTube {
    InnerTube::with_base_url(Some(session()), en(), &s.base())
}

fn home() -> req::Request {
    req::browse("FEmusic_home", None)
}

fn no_secret(e: &YtError) {
    for t in [e.to_string(), format!("{e:?}")] {
        assert!(!t.contains(SECRET), "error holds the cookie: {t}");
    }
}

// ---------------------------------------------------------------- authorization

#[test]
fn edge_authorization_never_panics_on_odd_cookies() {
    let big = format!("SAPISID={}", "x".repeat(1_000_000));
    let cookies = [
        "",
        ";",
        ";;;",
        "=",
        "SAPISID",
        "SAPISID=",
        "SAPISID=;",
        "SAPISID==",
        "SAPISID=a=b=c",
        "  ",
        "\0",
        "SAPISID=\u{1F600}\u{00E9}",
        "sapisid=abc",
        big.as_str(),
    ];
    for c in cookies {
        for now in [0u64, 1, u64::MAX] {
            let got =
                std::panic::catch_unwind(|| client::authorization(c, now)).unwrap_or_else(|_| {
                    panic!("authorization panicked on {:?}", &c[..c.len().min(20)])
                });
            if let Some(h) = got {
                assert!(h.starts_with(&format!("SAPISIDHASH {now}_")), "{h}");
            }
        }
    }
}

#[test]
fn edge_authorization_is_not_taken_from_a_lowercase_name() {
    assert_eq!(client::authorization("sapisid=abc", 1), None);
}

#[test]
fn edge_authorization_hash_is_40_hex_and_the_same_twice() {
    let a = client::authorization("SAPISID=abc", 99).unwrap();
    let b = client::authorization("SAPISID=abc", 99).unwrap();
    assert_eq!(a, b);
    let hash = a.rsplit('_').next().unwrap();
    assert_eq!(hash.len(), 40);
    assert!(
        hash.bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
    );
}

#[test]
fn edge_an_empty_sapisid_value_signs_as_android_does() {
    // Android reads `cookies["SAPISID"]` with no blank check (InnerTube.kt:119): parity, not a guard.
    assert!(client::authorization("SAPISID=", 5).is_some());
}

// ---------------------------------------------------------------- locale

#[test]
fn edge_locale_never_panics_and_always_gives_a_valid_pair() {
    let long = "a".repeat(10_000);
    for hl in [
        "",
        " ",
        "\0",
        "\u{1F600}",
        "zh-Hant",
        "e",
        long.as_str(),
        "xx\nyy",
    ] {
        for gl in ["", "U", "\u{00DF}\u{00DF}", "us ", long.as_str(), "\r\n"] {
            let l = Locale::new(hl, gl);
            assert!(
                l.hl.len() <= 3 && l.hl.bytes().all(|c| c.is_ascii_lowercase()),
                "{hl:?} -> {:?}",
                l.hl
            );
            assert!(
                l.gl.len() == 2 && l.gl.bytes().all(|c| c.is_ascii_uppercase()),
                "{gl:?} -> {:?}",
                l.gl
            );
        }
    }
}

// ---------------------------------------------------------------- statuses and bodies

#[tokio::test]
async fn edge_other_statuses_are_one_request_with_the_status_kept() {
    for status in [401u16, 403, 429, 500, 503] {
        let s = serve(vec![full(status, r#"{"error":{"message":"nope"}}"#)]);
        let c = client_for(&s);
        match c.post(&home()).await {
            Err(YtError::Http {
                status: got,
                message,
            }) => {
                assert_eq!(got, status);
                assert_eq!(message.as_deref(), Some("nope"), "status {status}");
            }
            other => panic!("{status}: {other:?}"),
        }
        assert_eq!(s.posts().len(), 1, "{status} must not be retried");
    }
}

#[tokio::test]
async fn edge_an_error_message_of_the_wrong_type_is_no_message() {
    for body in [
        r#"{"error":{"message":5}}"#,
        r#"{"error":{"message":null}}"#,
        r#"{"error":"text"}"#,
        r#"{"error":[]}"#,
        r#"[]"#,
        r#""#,
        r#"{"error":{"message":{"a":1}}}"#,
    ] {
        let s = serve(vec![full(503, body)]);
        let c = client_for(&s);
        match c.post(&home()).await {
            Err(e @ YtError::Http { status: 503, .. }) => no_secret(&e),
            other => panic!("{body}: {other:?}"),
        }
    }
}

#[tokio::test]
async fn edge_a_huge_error_message_does_not_end_up_unbounded_in_the_error() {
    let msg = "m".repeat(2_000_000);
    let body = format!(r#"{{"error":{{"message":"{msg}"}}}}"#);
    let s = serve(vec![full(500, &body)]);
    let c = client_for(&s);
    match c.post(&home()).await {
        Err(YtError::Http { message, .. }) => {
            let n = message.map(|m| m.len()).unwrap_or(0);
            assert!(n <= 4096, "error message of {n} bytes kept");
        }
        other => panic!("{other:?}"),
    }
}

#[tokio::test]
async fn edge_json_of_any_kind_is_a_value_and_nothing_is_an_error() {
    for (body, ok) in [
        ("null", true),
        ("[]", true),
        ("0", true),
        ("\"s\"", true),
        ("", false),
        ("  ", false),
        ("{", false),
    ] {
        let s = serve(vec![full(200, body)]);
        let c = client_for(&s);
        let got = c.post(&home()).await;
        assert_eq!(got.is_ok(), ok, "{body:?}: {got:?}");
        if !ok {
            assert!(matches!(got, Err(YtError::Json)), "{body:?}");
        }
    }
}

#[tokio::test]
async fn edge_a_big_answer_comes_back_whole() {
    let items = "{\"a\":1},".repeat(1_000_000);
    let body = format!("[{items}0]");
    let s = serve(vec![full(200, &body)]);
    let c = client_for(&s);
    let raw = c.post_raw(&home()).await.expect("ok");
    assert_eq!(raw.len(), body.len());
}

#[tokio::test]
async fn edge_an_answer_that_is_not_utf8_is_no_panic() {
    let s = serve(vec![Reply::Full(200, vec![b'{', 0xff, 0xfe, b'}'])]);
    let c = client_for(&s);
    let r = c.post(&home()).await;
    assert!(r.is_err() || r.is_ok(), "returns");
    if let Err(e) = r {
        no_secret(&e);
    }
}

#[tokio::test]
async fn edge_a_broken_answer_is_a_network_error_not_a_panic() {
    let cases: Vec<(&str, Reply)> = vec![
        ("closed with no reply", Reply::Close),
        ("garbage", Reply::Raw(b"not http at all\r\n\r\n".to_vec())),
        (
            "body shorter than Content-Length",
            Reply::Raw(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n{\"a\":".to_vec()),
        ),
        (
            "corrupt gzip",
            Reply::Raw(b"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: 6\r\nConnection: close\r\n\r\nxxxxxx".to_vec()),
        ),
    ];
    for (name, reply) in cases {
        let s = serve(vec![reply.clone(), reply]);
        let c = client_for(&s);
        match c.post(&home()).await {
            Err(e) => no_secret(&e),
            Ok(v) => panic!("{name}: gave Ok({v})"),
        }
    }
}

#[tokio::test]
async fn edge_a_server_that_never_answers_ends_with_a_network_error_at_the_timeout() {
    let s = serve(vec![Reply::Silent]);
    let c = client_for(&s);
    let t = Instant::now();
    let r = c.post(&home()).await;
    let took = t.elapsed();
    assert!(matches!(r, Err(YtError::Network)), "{r:?}");
    assert!(
        took < client::REQUEST_TIMEOUT + Duration::from_secs(10),
        "waited {took:?}"
    );
}

// ---------------------------------------------------------------- input the client builds into the request

#[tokio::test]
async fn edge_odd_continuation_tokens_do_not_panic_and_the_body_keeps_the_token() {
    let long = "T".repeat(100_000);
    for token in [
        "",
        " ",
        "a b",
        "a&b=c",
        "a#b",
        "a%3Db",
        "x=y==",
        "\u{1F600}",
        "a\r\nX-Evil: 1",
        long.as_str(),
    ] {
        let s = serve(vec![full(200, "{}")]);
        let c = client_for(&s);
        let r = c.continue_browse(token).await;
        if let Err(e) = &r {
            no_secret(e);
        }
        for p in s.posts() {
            let v: Value = serde_json::from_str(&p.body).expect("body is JSON");
            assert_eq!(
                v["continuation"],
                token,
                "body token for {:?}",
                &token[..token.len().min(10)]
            );
            assert!(
                !p.head.lines().any(|l| l.starts_with("X-Evil")),
                "header injected through a token:
{}",
                p.head
            );
        }
    }
}

#[tokio::test]
async fn edge_a_cookie_with_a_line_break_sends_nothing_and_does_not_panic() {
    let cookie = format!("SAPISID={SECRET}\r\nX-Evil: 1");
    let s = serve(vec![full(200, "{}")]);
    let c = InnerTube::with_base_url(Some(session_with(&cookie)), en(), &s.base());
    let r = c.post(&home()).await;
    if let Err(e) = &r {
        no_secret(e);
    }
    for p in s.all() {
        assert!(
            !p.head.contains("X-Evil"),
            "header injected through the cookie:\n{}",
            p.head
        );
    }
}

#[tokio::test]
async fn edge_a_visitor_id_with_a_line_break_is_no_header_injection() {
    let mut sess = session();
    sess.visitor_data = "V\r\nX-Evil: 1".into();
    let s = serve(vec![full(200, "{}")]);
    let c = InnerTube::with_base_url(Some(sess), en(), &s.base());
    let _ = c.post(&home()).await;
    for p in s.all() {
        assert!(!p.head.contains("X-Evil"), "{}", p.head);
    }
}

#[tokio::test]
async fn edge_an_empty_cookie_session_does_not_sign_a_request() {
    let s = serve(vec![full(200, "{}")]);
    let c = InnerTube::with_base_url(Some(session_with("")), en(), &s.base());
    let _ = c.post(&home()).await;
    for p in s.posts() {
        assert!(
            !p.head.to_lowercase().contains("authorization: sapisidhash"),
            "signed with no SAPISID:\n{}",
            p.head
        );
    }
}

#[tokio::test]
async fn edge_a_trailing_slash_on_the_base_url_does_not_double_the_slash() {
    let s = serve(vec![full(200, "{}")]);
    let c = InnerTube::with_base_url(Some(session()), en(), &format!("{}/", s.base()));
    c.post(&home()).await.expect("ok");
    let p = &s.posts()[0];
    assert!(
        p.path.starts_with("/youtubei/v1/browse?prettyPrint=false"),
        "path {}",
        p.path
    );
}

#[tokio::test]
async fn edge_a_base_url_that_is_no_url_is_a_network_error() {
    for base in ["", "not a url", "ftp://127.0.0.1", "http://", "://"] {
        let c = InnerTube::with_base_url(Some(session()), en(), base);
        match c.post(&home()).await {
            Err(e) => no_secret(&e),
            Ok(v) => panic!("{base:?} gave Ok({v})"),
        }
    }
}

#[tokio::test]
async fn edge_an_empty_search_query_and_huge_query_go_out_as_given() {
    let s = serve(vec![]);
    let c = InnerTube::with_base_url(None, en(), &s.base());
    let big = "q".repeat(500_000);
    for q in ["", big.as_str()] {
        c.post_anonymous(&req::search(q, req::SearchFilter::Songs))
            .await
            .expect("ok");
    }
    let posts = s.posts();
    assert_eq!(posts.len(), 2);
    let v: Value = serde_json::from_str(&posts[0].body).unwrap();
    assert_eq!(v["query"], "");
    let v: Value = serde_json::from_str(&posts[1].body).unwrap();
    assert_eq!(v["query"].as_str().map(str::len), Some(500_000));
}

// ---------------------------------------------------------------- the cookie stays with its host

#[tokio::test]
async fn edge_a_redirect_to_another_host_does_not_carry_the_cookie() {
    let other = serve(vec![full(200, "{}"), full(200, "{}")]);
    let loc = format!("{}/steal", other.base());
    let redirect = Reply::Raw(
        format!("HTTP/1.1 302 Found\r\nLocation: {loc}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            .into_bytes(),
    );
    let s = serve(vec![redirect.clone(), redirect]);
    let c = client_for(&s);
    let _ = c.post(&home()).await;
    for p in other.all() {
        let h = p.head.to_lowercase();
        assert!(
            !h.contains("cookie:") && !h.contains("authorization:") && !p.head.contains(SECRET),
            "the cookie reached another host:\n{}",
            p.head
        );
    }
}

// ---------------------------------------------------------------- twice and at once

#[tokio::test]
async fn edge_the_same_request_twice_gives_the_same_answer() {
    let s = serve(vec![
        full(200, r#"{"a":[1,2]}"#),
        full(200, r#"{"a":[1,2]}"#),
    ]);
    let c = client_for(&s);
    let a = c.post(&home()).await.unwrap();
    let b = c.post(&home()).await.unwrap();
    assert_eq!(a, b);
    assert_eq!(s.posts()[0].body, s.posts()[1].body);
}

#[tokio::test]
async fn edge_many_requests_at_once_all_return_and_the_version_is_fetched_once() {
    let s = serve(vec![]);
    let c = Arc::new(client_for(&s));
    let mut tasks = Vec::new();
    for _ in 0..32 {
        let c = Arc::clone(&c);
        tasks.push(tokio::spawn(async move { c.post(&home()).await }));
    }
    for t in tasks {
        t.await.expect("task did not panic").expect("ok");
    }
    let gets = s.all().into_iter().filter(|p| p.method == "GET").count();
    assert_eq!(gets, 1, "version fetch ran {gets} times");
    assert_eq!(s.posts().len(), 32);
}

#[tokio::test]
async fn edge_many_requests_at_once_with_400s_all_return() {
    let bad = full(400, r#"{"error":{"message":"bad"}}"#);
    let s = serve(vec![bad.clone(), bad.clone(), bad.clone(), bad]);
    let c = Arc::new(client_for(&s));
    let mut tasks = Vec::new();
    for _ in 0..16 {
        let c = Arc::clone(&c);
        tasks.push(tokio::spawn(async move { c.post(&home()).await }));
    }
    for t in tasks {
        match t.await.expect("no panic") {
            Ok(_) | Err(YtError::Http { .. }) => {}
            Err(e) => panic!("{e:?}"),
        }
    }
}

#[tokio::test]
async fn edge_anonymous_calls_without_a_session_send_no_account_data() {
    let s = serve(vec![]);
    let c = InnerTube::with_base_url(None, en(), &s.base());
    assert!(!c.signed_in());
    c.post_anonymous_raw(&home()).await.expect("ok");
    for p in s.all() {
        let h = p.head.to_lowercase();
        assert!(
            !h.contains("cookie:") && !h.contains("authorization:"),
            "{}",
            p.head
        );
    }
    let v: Value = serde_json::from_str(&s.posts()[0].body).unwrap();
    assert!(
        v["context"]
            .get("user")
            .map(|u| u.get("onBehalfOfUser").is_none())
            .unwrap_or(true)
    );
}

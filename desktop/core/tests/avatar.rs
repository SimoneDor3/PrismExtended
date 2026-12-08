//! Plan S1.5 (F-009 AC-001, UI side; leftover of S1.3): `account::fetch_avatar` and `fetch_avatar_with`.
//! The account picture is fetched only over `https:` and only from Google's image hosts, carries no cookie, is
//! size-capped, and no error shows the URL. Local servers on `127.0.0.1:0`, as `ytm_client.rs`.
//!
//! Interface held: `AvatarLimits { max_bytes, timeout, https_only }` (`Default` = 1 MiB, 10 s, true),
//! `AvatarError { NotAllowed, Network, Status(u16), TooBig }`, `fetch_avatar(url)`,
//! `fetch_avatar_with(url, allow, limits)`.

use prism_core::account::{AvatarError, AvatarLimits, fetch_avatar, fetch_avatar_with};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpListener};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const PNG: &[u8] = &[
    0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 1, 2, 3, 4, 5, 6, 7, 8,
];

fn allow_all(u: &str) -> Option<String> {
    Some(u.to_string())
}

fn limits() -> AvatarLimits {
    AvatarLimits {
        https_only: false,
        timeout: Duration::from_secs(2),
        ..AvatarLimits::default()
    }
}

/// Answers each connection with the next scripted raw reply (the last repeats); keeps every request's head.
struct Srv {
    addr: SocketAddr,
    seen: Arc<Mutex<Vec<String>>>,
}

impl Srv {
    fn url(&self, path: &str) -> String {
        format!("http://{}{path}", self.addr)
    }
    fn heads(&self) -> Vec<String> {
        self.seen.lock().unwrap().clone()
    }
}

fn serve(replies: Vec<Vec<u8>>) -> Srv {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    thread::spawn(move || {
        let mut n = 0;
        for stream in listener.incoming() {
            let Ok(mut s) = stream else { break };
            let log = log.clone();
            let reply = replies[n.min(replies.len() - 1)].clone();
            n += 1;
            thread::spawn(move || {
                let mut head = Vec::new();
                let mut b = [0u8; 1];
                while !head.ends_with(b"\r\n\r\n") {
                    if s.read(&mut b).unwrap_or(0) == 0 {
                        break;
                    }
                    head.push(b[0]);
                }
                log.lock()
                    .unwrap()
                    .push(String::from_utf8_lossy(&head).into());
                if reply.is_empty() {
                    thread::sleep(Duration::from_secs(8));
                    return;
                }
                let _ = s.write_all(&reply);
                let _ = s.flush();
            });
        }
    });
    Srv { addr, seen }
}

fn ok(body: &[u8]) -> Vec<u8> {
    let mut r = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
        body.len()
    )
    .into_bytes();
    r.extend_from_slice(body);
    r
}

fn status(code: u16) -> Vec<u8> {
    format!("HTTP/1.1 {code} X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").into_bytes()
}

fn redirect(to: &str) -> Vec<u8> {
    format!(
        "HTTP/1.1 302 Found\r\nLocation: {to}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
    )
    .into_bytes()
}

fn chunked(total: usize) -> Vec<u8> {
    let mut r =
        b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n".to_vec();
    let mut left = total;
    while left > 0 {
        let n = left.min(4096);
        r.extend(format!("{n:x}\r\n").into_bytes());
        r.extend(std::iter::repeat_n(b'x', n));
        r.extend(b"\r\n");
        left -= n;
    }
    r.extend(b"0\r\n\r\n");
    r
}

#[test]
fn f009_ac001_default_limits_are_one_mib_ten_seconds_https() {
    let d = AvatarLimits::default();
    assert_eq!(d.max_bytes, 1024 * 1024);
    assert_eq!(d.timeout, Duration::from_secs(10));
    assert!(d.https_only);
}

#[test]
fn f009_ac001_urls_off_googles_https_are_not_allowed_and_nothing_connects() {
    let watch = TcpListener::bind("127.0.0.1:0").unwrap();
    watch.set_nonblocking(true).unwrap();
    let port = watch.local_addr().unwrap().port();
    let urls = [
        "http://lh3.googleusercontent.com/a".to_string(),
        "https://evil.example/a".to_string(),
        "data:image/png;base64,AA".to_string(),
        "file:///C:/a.png".to_string(),
        "javascript:x".to_string(),
        format!("http://127.0.0.1:{port}/a"),
        format!("https://127.0.0.1:{port}/a"),
        String::new(),
    ];
    for u in &urls {
        assert_eq!(fetch_avatar(u), Err(AvatarError::NotAllowed), "{u}");
    }
    assert!(
        watch.accept().is_err(),
        "a listener named in a URL saw a connection"
    );
}

#[test]
fn f009_ac001_a_small_png_comes_back_whole_and_carries_no_cookie() {
    let s = serve(vec![ok(PNG)]);
    let got = fetch_avatar_with(&s.url("/a"), allow_all, limits());
    assert_eq!(got, Ok(PNG.to_vec()));
    let heads = s.heads();
    assert_eq!(heads.len(), 1);
    let low = heads[0].to_lowercase();
    assert!(!low.contains("cookie:"), "{}", heads[0]);
    assert!(
        low.contains("accept: image/jpeg, image/png"),
        "{}",
        heads[0]
    );
}

#[test]
fn f009_ac001_allow_none_is_not_allowed_with_no_connection() {
    let s = serve(vec![ok(PNG)]);
    let got = fetch_avatar_with(&s.url("/a"), |_| None, limits());
    assert_eq!(got, Err(AvatarError::NotAllowed));
    thread::sleep(Duration::from_millis(100));
    assert!(s.heads().is_empty());
}

#[test]
fn f009_ac001_a_body_over_max_bytes_is_too_big() {
    let s = serve(vec![chunked(200_000)]);
    let l = AvatarLimits {
        max_bytes: 10_000,
        ..limits()
    };
    assert_eq!(
        fetch_avatar_with(&s.url("/a"), allow_all, l),
        Err(AvatarError::TooBig)
    );
}

#[test]
fn f009_ac001_a_body_of_exactly_max_bytes_is_taken() {
    let body = vec![7u8; 5000];
    let s = serve(vec![ok(&body)]);
    let l = AvatarLimits {
        max_bytes: 5000,
        ..limits()
    };
    assert_eq!(fetch_avatar_with(&s.url("/a"), allow_all, l), Ok(body));
}

#[test]
fn f009_ac001_a_non_2xx_answer_is_its_status() {
    for code in [404u16, 500, 403] {
        let s = serve(vec![status(code)]);
        assert_eq!(
            fetch_avatar_with(&s.url("/a"), allow_all, limits()),
            Err(AvatarError::Status(code))
        );
    }
}

#[test]
fn f009_ac001_a_redirect_that_allow_refuses_is_not_allowed() {
    let target = serve(vec![ok(PNG)]);
    let s = serve(vec![redirect(&target.url("/b"))]);
    fn only_first(u: &str) -> Option<String> {
        u.ends_with("/a").then(|| u.to_string())
    }
    assert_eq!(
        fetch_avatar_with(&s.url("/a"), only_first, limits()),
        Err(AvatarError::NotAllowed)
    );
    thread::sleep(Duration::from_millis(100));
    assert!(
        target.heads().is_empty(),
        "the refused hop was not followed"
    );
}

#[test]
fn f009_ac001_a_redirect_that_allow_accepts_is_followed() {
    let target = serve(vec![ok(PNG)]);
    let s = serve(vec![redirect(&target.url("/b"))]);
    assert_eq!(
        fetch_avatar_with(&s.url("/a"), allow_all, limits()),
        Ok(PNG.to_vec())
    );
}

#[test]
fn f009_ac001_three_redirects_are_followed() {
    // Each hop goes to the same server, whose scripted answers are consumed in order.
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    drop(l);
    let hop = |n: usize| format!("http://{addr}/{n}");
    let build = |redirects: usize| {
        let mut replies: Vec<Vec<u8>> = (1..=redirects).map(|n| redirect(&hop(n))).collect();
        replies.push(ok(PNG));
        let listener = TcpListener::bind(addr).unwrap();
        let replies = Arc::new(replies);
        thread::spawn(move || {
            for (n, stream) in listener.incoming().enumerate() {
                let Ok(mut s) = stream else { break };
                let replies = replies.clone();
                thread::spawn(move || {
                    let mut head = Vec::new();
                    let mut b = [0u8; 1];
                    while !head.ends_with(b"\r\n\r\n") {
                        if s.read(&mut b).unwrap_or(0) == 0 {
                            break;
                        }
                        head.push(b[0]);
                    }
                    let _ = s.write_all(&replies[n.min(replies.len() - 1)]);
                });
            }
        });
    };
    build(3);
    assert_eq!(
        fetch_avatar_with(&format!("http://{addr}/0"), allow_all, limits()),
        Ok(PNG.to_vec())
    );
}

#[test]
fn f009_ac001_four_redirects_give_network() {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    let hop = move |n: usize| format!("http://{addr}/{n}");
    thread::spawn(move || {
        for (n, stream) in l.incoming().enumerate() {
            let Ok(mut s) = stream else { break };
            thread::spawn(move || {
                let mut head = Vec::new();
                let mut b = [0u8; 1];
                while !head.ends_with(b"\r\n\r\n") {
                    if s.read(&mut b).unwrap_or(0) == 0 {
                        break;
                    }
                    head.push(b[0]);
                }
                let _ = s.write_all(&if n < 4 {
                    redirect(&hop(n + 1))
                } else {
                    ok(PNG)
                });
            });
        }
    });
    assert_eq!(
        fetch_avatar_with(&format!("http://{addr}/start"), allow_all, limits()),
        Err(AvatarError::Network)
    );
}

#[test]
fn f009_ac001_a_server_that_answers_nothing_is_network_within_the_timeout() {
    let s = serve(vec![Vec::new()]);
    let l = AvatarLimits {
        timeout: Duration::from_millis(500),
        ..limits()
    };
    let t = Instant::now();
    assert_eq!(
        fetch_avatar_with(&s.url("/a"), allow_all, l),
        Err(AvatarError::Network)
    );
    assert!(
        t.elapsed() < Duration::from_millis(1500),
        "{:?}",
        t.elapsed()
    );
}

#[test]
fn f009_ac001_a_refused_connection_is_network() {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = l.local_addr().unwrap();
    drop(l);
    assert_eq!(
        fetch_avatar_with(&format!("http://{addr}/a"), allow_all, limits()),
        Err(AvatarError::Network)
    );
}

#[test]
fn f009_ac001_no_error_shows_the_url() {
    let secret = "SECRETPATH";
    let s = serve(vec![status(404)]);
    let mut errs = vec![
        fetch_avatar_with(&s.url(&format!("/{secret}")), allow_all, limits()).unwrap_err(),
        fetch_avatar_with(&s.url(&format!("/{secret}")), |_| None, limits()).unwrap_err(),
        fetch_avatar(&format!("https://evil.example/{secret}")).unwrap_err(),
    ];
    let big = serve(vec![chunked(50_000)]);
    errs.push(
        fetch_avatar_with(
            &big.url(&format!("/{secret}")),
            allow_all,
            AvatarLimits {
                max_bytes: 100,
                ..limits()
            },
        )
        .unwrap_err(),
    );
    let dead = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = dead.local_addr().unwrap();
    drop(dead);
    errs.push(
        fetch_avatar_with(&format!("http://{addr}/{secret}"), allow_all, limits()).unwrap_err(),
    );
    for e in errs {
        for text in [e.to_string(), format!("{e:?}")] {
            assert!(!text.contains(secret), "{text}");
            assert!(!text.contains("127.0.0.1"), "{text}");
            assert!(!text.contains("evil.example"), "{text}");
        }
    }
}

#[test]
fn f009_ac001_avatar_error_is_a_std_error() {
    fn takes(_: &dyn std::error::Error) {}
    takes(&AvatarError::TooBig);
}

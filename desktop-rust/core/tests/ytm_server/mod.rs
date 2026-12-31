//! A YouTube Music on this PC, for the tests of what asks it.
#![allow(dead_code)] // Each test file uses its part.

use prism_core::ytm::client::{InnerTube, Locale, Session};
use prism_core::ytm::music::Music;
use prism_core::ytm::req::SearchFilter;
use serde_json::Value;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpListener;
use std::sync::{Arc, Mutex};

/// One request: its endpoint (another address of the server: that, with its query), its `params`, and whether it went with the account.
#[derive(Debug, Clone, PartialEq)]
pub struct Asked {
    pub endpoint: String,
    pub params: Option<String>,
    /// What is searched for or typed, the page asked for, or the token of a further one.
    pub text: String,
    pub account: bool,
    pub body: Value,
    pub head: String,
}

impl Asked {
    pub fn is(&self, filter: SearchFilter) -> bool {
        self.endpoint == "search" && self.params.as_deref() == filter.params()
    }
}

pub type Seen = Arc<Mutex<Vec<Asked>>>;

/// A YouTube Music that gives each request what `answer` says: a status and a body. The status 0 drops the connection.
pub fn music(
    signed_in: bool,
    answer: impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static,
) -> (Music, Seen) {
    let (base, seen) = serve(answer);
    let session = signed_in.then(|| Session {
        cookie: "SAPISID=abc".into(),
        visitor_data: "VISITOR".into(),
        data_sync_id: String::new(),
        auth_user: 0,
    });
    let api = InnerTube::with_base_url(session, Locale::new("en", "US"), &base);
    (Music::new(api), seen)
}

/// Its address, and what it was asked.
pub fn serve(answer: impl Fn(&Asked) -> (u16, String) + Send + Sync + 'static) -> (String, Seen) {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let seen = Seen::default();
    let log = seen.clone();
    let answer = Arc::new(answer);
    std::thread::spawn(move || {
        for stream in listener.incoming() {
            let (answer, log) = (answer.clone(), log.clone());
            let mut stream = BufReader::new(stream.unwrap());
            std::thread::spawn(move || {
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
                let path = head.split(' ').nth(1).unwrap_or("/");
                let (status, body) = match endpoint {
                    None if path == "/" => (200, "<html></html>".into()),
                    _ => {
                        let endpoint = endpoint.unwrap_or(path);
                        let body: Value = serde_json::from_slice(&body).unwrap_or_default();
                        let asked = Asked {
                            endpoint: endpoint.into(),
                            params: body["params"].as_str().map(String::from),
                            text: ["query", "input", "browseId", "continuation", "playlistId"]
                                .iter()
                                .find_map(|k| body[*k].as_str())
                                .unwrap_or_default()
                                .into(),
                            account: headers.contains("\ncookie: "),
                            body,
                            head: head.clone(),
                        };
                        log.lock().unwrap().push(asked.clone());
                        answer(&asked)
                    }
                };
                if status == 0 {
                    return;
                }
                let _ = write!(
                    stream.get_mut(),
                    "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                    body.len()
                );
            });
        }
    });
    (base, seen)
}

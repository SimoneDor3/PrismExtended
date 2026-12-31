//! Finding a song's stream (plan S2.1, D-021): the quick request, yt-dlp behind it, and the links kept.
//! No network: a server on this PC answers as YouTube, and a script stands in for yt-dlp.

use prism_core::player::engine::{Audio, AudioEvent, Engine};
use prism_core::player::queue::Source;
use prism_core::stream::{Forget, Resolve, Resolver, StreamError, YtDlp};
use prism_core::ytm::client::{InnerTube, Locale};
use prism_core::ytm::model::Song;
use serde_json::{Value, json};
use std::collections::VecDeque;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const ID: &str = "dQw4w9WgXcQ";

/// What a request said: its path, its headers in lower case, and its body.
#[derive(Clone)]
struct Got {
    path: String,
    headers: String,
    body: Value,
}

struct Fake {
    base: String,
    got: Arc<Mutex<Vec<Got>>>,
}

/// Answers `visitor_id` with `v1`, `v2`, …, and each player request with the next of `answers` (the last one again).
fn youtube(answers: Vec<(u16, Value)>) -> Fake {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", l.local_addr().unwrap());
    let got = Arc::new(Mutex::new(Vec::new()));
    let (seen, mut answers, mut visitors) = (got.clone(), VecDeque::from(answers), 0);
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let mut r = BufReader::new(s.try_clone().unwrap());
            let mut lines = Vec::new();
            loop {
                let mut line = String::new();
                if r.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                    break;
                }
                lines.push(line);
            }
            let Some(first) = lines.first() else { continue };
            let path = first.split(' ').nth(1).unwrap().to_owned();
            let headers = lines[1..].concat().to_lowercase();
            let length = headers
                .lines()
                .find_map(|l| l.strip_prefix("content-length: "))
                .map_or(0, |n| n.trim().parse().unwrap());
            let mut body = vec![0; length];
            r.read_exact(&mut body).unwrap();
            let (status, answer) = if path.contains("visitor_id") {
                visitors += 1;
                (
                    200,
                    json!({"responseContext": {"visitorData": format!("v{visitors}")}}),
                )
            } else if answers.len() > 1 {
                answers.pop_front().unwrap()
            } else {
                answers[0].clone()
            };
            seen.lock().unwrap().push(Got {
                path,
                headers,
                body: serde_json::from_slice(&body).unwrap(),
            });
            let text = answer.to_string();
            let _ = write!(
                s,
                "HTTP/1.1 {status} X\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{text}",
                text.len()
            );
        }
    });
    Fake { base, got }
}

impl Fake {
    fn players(&self) -> Vec<Got> {
        let got = self.got.lock().unwrap();
        got.iter()
            .filter(|g| g.path.contains("/player"))
            .cloned()
            .collect()
    }
}

/// A script in yt-dlp's place that notes each run and then does `then`.
struct Script {
    exe: PathBuf,
    runs: PathBuf,
}

fn script(name: &str, then: &str) -> Script {
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(format!("yt-dlp-{name}"));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).unwrap();
    let (exe, runs) = (dir.join("yt-dlp.cmd"), dir.join("runs.txt"));
    std::fs::write(
        &exe,
        format!("@echo off\r\necho run>>\"%~dp0runs.txt\"\r\n{then}\r\n"),
    )
    .unwrap();
    Script { exe, runs }
}

impl Script {
    fn runs(&self) -> usize {
        std::fs::read_to_string(&self.runs).map_or(0, |s| s.lines().count())
    }
    fn yt_dlp(&self) -> YtDlp {
        YtDlp {
            exe: self.exe.clone(),
            qjs: "qjs.exe".into(),
        }
    }
}

fn resolver(yt: &Fake, s: &Script) -> Resolver {
    Resolver::with_base_url(Locale::new("it", "IT"), s.yt_dlp(), &yt.base)
}

fn link(itag: u32) -> String {
    format!("https://rr1---sn-x.googlevideo.com/videoplayback?itag={itag}")
}

fn format(itag: u32, mime: &str, bitrate: u32) -> Value {
    json!({"itag": itag, "mimeType": mime, "bitrate": bitrate, "url": link(itag)})
}

fn ok(formats: Vec<Value>) -> Value {
    json!({"playabilityStatus": {"status": "OK"},
        "videoDetails": {"lengthSeconds": "213", "isLiveContent": false},
        "streamingData": {"expiresInSeconds": "21540", "adaptiveFormats": formats}})
}

fn song() -> Value {
    ok(vec![
        format(137, "video/mp4; codecs=\"avc1.640028\"", 4_000_000),
        format(140, "audio/mp4; codecs=\"mp4a.40.2\"", 131_000),
        format(251, "audio/webm; codecs=\"opus\"", 128_000),
        format(249, "audio/webm; codecs=\"opus\"", 50_000),
    ])
}

fn refused(status: &str, reason: &str) -> Value {
    json!({"playabilityStatus": {"status": status, "reason": reason}})
}

const BOT: &str = "Sign in to confirm you’re not a bot";

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64
}

fn fallback(name: &str) -> Script {
    script(
        name,
        "echo https://rr9.googlevideo.com/videoplayback?expire=4102444800^&itag=251",
    )
}

const FROM_YT_DLP: &str = "https://rr9.googlevideo.com/videoplayback?expire=4102444800&itag=251";

#[tokio::test]
async fn f005_ac001_the_quick_request_is_androids_and_gives_opus() {
    let (yt, s) = (youtube(vec![(200, song())]), fallback("quick"));
    let got = resolver(&yt, &s).resolve(ID).await.unwrap();
    assert_eq!(got.url, link(251), "Opus over a slightly bigger AAC");
    let left = got.expires_at_ms - now_ms();
    let want = (21540 - 600) * 1000;
    assert!((want - 5000..=want).contains(&left), "{left}");

    let p = &yt.players()[0];
    assert_eq!(p.path, "/youtubei/v1/player?prettyPrint=false");
    assert_eq!(p.body["videoId"], ID);
    assert_eq!(p.body["contentCheckOk"], true);
    assert_eq!(p.body["racyCheckOk"], true);
    let client = &p.body["context"]["client"];
    assert_eq!(client["clientName"], "VISIONOS");
    assert_eq!(client["visitorData"], "v1");
    assert_eq!((&client["hl"], &client["gl"]), (&json!("it"), &json!("IT")));
    for h in [
        "x-goog-visitor-id: v1",
        "x-youtube-client-name: 101",
        "user-agent: com.google.visionos.youtube/1.02",
    ] {
        assert!(p.headers.contains(h), "{h} not in {}", p.headers);
    }
    assert!(!p.headers.contains("cookie"), "asked anonymously");
    assert_eq!(s.runs(), 0);
}

#[tokio::test]
async fn f005_ac001_a_dubbed_or_protected_track_is_not_picked() {
    let mut dubbed = format(774, "audio/webm; codecs=\"opus\"", 256_000);
    dubbed["audioTrack"] = json!({"audioIsDefault": false});
    let mut locked = format(141, "audio/mp4; codecs=\"mp4a.40.2\"", 256_000);
    locked["drmFamilies"] = json!(["WIDEVINE"]);
    let aac = format(140, "audio/mp4; codecs=\"mp4a.40.2\"", 128_000);
    let (yt, s) = (
        youtube(vec![
            (200, ok(vec![dubbed.clone(), locked, aac])),
            (200, ok(vec![dubbed])),
        ]),
        fallback("dubbed"),
    );
    let r = resolver(&yt, &s);
    assert_eq!(r.resolve(ID).await.unwrap().url, link(140));
    let only = r.resolve("kJQP7kiw5Fk").await.unwrap().url;
    assert_eq!(only, link(774), "a dubbed track when there is nothing else");
}

#[tokio::test]
async fn f005_ac001_a_link_is_kept_until_it_is_forgotten() {
    let (yt, s) = (youtube(vec![(200, song())]), fallback("kept"));
    let r = resolver(&yt, &s);
    // Asked for twice at once, then again: one request.
    let (a, b) = tokio::join!(r.resolve(ID), r.resolve(ID));
    assert_eq!(a, b);
    r.resolve(ID).await.unwrap();
    assert_eq!(yt.players().len(), 1);
    r.forget(ID, Forget::Stale);
    r.resolve(ID).await.unwrap();
    assert_eq!(yt.players().len(), 2);
}

/// The live failure of 2026-12-25: every link of one visitor id was refused, however often it was asked for again.
#[tokio::test]
async fn f005_ac009_after_a_refused_link_the_next_has_a_new_visitor() {
    let (yt, s) = (youtube(vec![(200, song())]), fallback("new-visitor"));
    let r = resolver(&yt, &s);
    let other = "kJQP7kiw5Fk";
    r.resolve(ID).await.unwrap();
    r.resolve(other).await.unwrap();
    r.forget(ID, Forget::Stale);
    r.resolve(ID).await.unwrap();
    r.forget(ID, Forget::Refused);
    r.resolve(ID).await.unwrap();
    // Kept from the refused visitor's time, the other song's link is asked for again too.
    r.resolve(other).await.unwrap();
    let visitors: Vec<Value> = yt
        .players()
        .iter()
        .map(|p| p.body["context"]["client"]["visitorData"].clone())
        .collect();
    assert_eq!(visitors, ["v1", "v1", "v1", "v2", "v2"]);
    assert_eq!(s.runs(), 0);
}

#[tokio::test]
async fn f005_ac009_a_song_refused_again_is_asked_for_another_way() {
    let (yt, s) = (youtube(vec![(200, song())]), fallback("other-way"));
    let r = resolver(&yt, &s);
    r.forget(ID, Forget::RefusedAgain);
    assert_eq!(r.resolve(ID).await.unwrap().url, FROM_YT_DLP);
    assert!(yt.players().is_empty());
    // Once: the next link comes the quick way again.
    r.forget(ID, Forget::Stale);
    assert_eq!(r.resolve(ID).await.unwrap().url, link(251));
    assert_eq!(s.runs(), 1);

    // yt-dlp has none: the quick way is still there.
    let s = script("no-other-way", "exit /b 1");
    let r = resolver(&yt, &s);
    r.forget(ID, Forget::RefusedAgain);
    assert_eq!(r.resolve(ID).await.unwrap().url, link(251));
    assert_eq!(s.runs(), 1);
}

#[tokio::test]
async fn f005_ac001_a_link_about_to_end_is_asked_for_again() {
    let mut short = song();
    short["streamingData"]["expiresInSeconds"] = "599".into();
    let (yt, s) = (youtube(vec![(200, short)]), fallback("short"));
    let r = resolver(&yt, &s);
    r.resolve(ID).await.unwrap();
    r.resolve(ID).await.unwrap();
    assert_eq!(yt.players().len(), 2);
}

#[tokio::test]
async fn f005_ac001_songs_with_no_plain_answer_go_to_yt_dlp() {
    let mut ciphered = song();
    ciphered["streamingData"]["adaptiveFormats"][1] =
        json!({"itag": 140, "mimeType": "audio/mp4", "signatureCipher": "s=x&url=y"});
    let mut n = song();
    n["streamingData"]["adaptiveFormats"][2]["url"] = format!("{}&n=abc", link(251)).into();
    let mut elsewhere = song();
    elsewhere["streamingData"]["adaptiveFormats"][2]["url"] = "https://evil.example/a".into();
    for (i, answer) in [
        (
            200,
            refused("LOGIN_REQUIRED", "Sign in to confirm your age"),
        ),
        (200, ciphered),
        (200, n),
        (200, elsewhere),
        (200, ok(vec![])),
        (403, json!({})),
    ]
    .into_iter()
    .enumerate()
    {
        let (yt, s) = (youtube(vec![answer]), fallback(&format!("fallback{i}")));
        let got = resolver(&yt, &s).resolve(ID).await.unwrap();
        assert_eq!(got.url, FROM_YT_DLP, "case {i}");
        assert_eq!(got.expires_at_ms, 4_102_444_800_000 - 600_000);
        assert_eq!(s.runs(), 1);
    }
}

#[tokio::test]
async fn f005_ac001_a_bot_check_gets_one_fresh_visitor_then_a_rest() {
    let check = (200, refused("LOGIN_REQUIRED", BOT));
    let (yt, s) = (
        youtube(vec![check.clone(), (200, song())]),
        fallback("bot-once"),
    );
    assert_eq!(resolver(&yt, &s).resolve(ID).await.unwrap().url, link(251));
    let visitors: Vec<Value> = yt
        .players()
        .iter()
        .map(|p| p.body["context"]["client"]["visitorData"].clone())
        .collect();
    assert_eq!(visitors, ["v1", "v2"]);

    let (yt, s) = (youtube(vec![check]), fallback("bot-twice"));
    let r = resolver(&yt, &s);
    assert_eq!(r.resolve(ID).await.unwrap().url, FROM_YT_DLP);
    assert_eq!(r.resolve("kJQP7kiw5Fk").await.unwrap().url, FROM_YT_DLP);
    assert_eq!(yt.players().len(), 2, "the second song did not ask YouTube");
}

#[tokio::test]
async fn f005_ac001_a_stream_on_air_is_said_and_a_past_one_plays() {
    let mut live = song();
    live["videoDetails"] = json!({"isLive": true, "isLiveContent": true});
    let mut past = song();
    past["videoDetails"]["isLiveContent"] = true.into();
    past["streamingData"]["hlsManifestUrl"] = "https://manifest.googlevideo.com/x".into();
    let (yt, s) = (youtube(vec![(200, live), (200, past)]), fallback("live"));
    let r = resolver(&yt, &s);
    assert_eq!(r.resolve(ID).await, Err(StreamError::Live));
    assert_eq!(r.resolve(ID).await.unwrap().url, link(251));
    assert_eq!(s.runs(), 0);
}

#[tokio::test]
async fn f005_ac001_offline_is_said_at_once_and_not_kept() {
    let free = TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap();
    let s = fallback("offline");
    let r = Resolver::with_base_url(
        Locale::new("en", "US"),
        s.yt_dlp(),
        &format!("http://{free}"),
    );
    assert_eq!(r.resolve(ID).await, Err(StreamError::Offline));
    assert_eq!(s.runs(), 0, "yt-dlp has no network either");
}

#[tokio::test]
async fn f005_ac001_what_yt_dlp_says_is_checked() {
    let no = || youtube(vec![(200, refused("ERROR", "Video unavailable"))]);
    let s = script(
        "says-why",
        "echo first 1>&2\r\necho ERROR: gone 1>&2\r\nexit /b 1",
    );
    let e = resolver(&no(), &s).resolve(ID).await.unwrap_err();
    assert!(
        matches!(&e, StreamError::YtDlp(m) if m.trim() == "ERROR: gone"),
        "{e:?}"
    );
    for (name, then) in [
        ("elsewhere", "echo https://evil.example/a"),
        ("exit-1", "echo https://rr9.googlevideo.com/a\r\nexit /b 1"),
        ("silent", "rem"),
    ] {
        let got = resolver(&no(), &script(name, then)).resolve(ID).await;
        assert!(matches!(got, Err(StreamError::YtDlp(_))), "{name}: {got:?}");
    }
}

#[tokio::test]
async fn f005_ac001_a_bad_id_asks_nobody() {
    let (yt, s) = (youtube(vec![(200, song())]), fallback("bad-id"));
    let r = resolver(&yt, &s);
    assert_eq!(r.resolve("--exec calc").await, Err(StreamError::NotAnId));
    assert_eq!(
        s.yt_dlp()
            .audio_url("--exec calc", Duration::from_secs(1))
            .await,
        Err(StreamError::NotAnId)
    );
    assert_eq!((yt.got.lock().unwrap().len(), s.runs()), (0, 0));
}

#[tokio::test]
async fn f005_ac001_a_stuck_yt_dlp_is_given_up() {
    let s = script("stuck", ":again\r\ngoto again");
    let start = Instant::now();
    let got = s.yt_dlp().audio_url(ID, Duration::from_secs(1)).await;
    assert_eq!(got, Err(StreamError::YtDlp("yt-dlp took too long".into())));
    assert!(
        start.elapsed() < Duration::from_secs(5),
        "{:?}",
        start.elapsed()
    );
}

struct Silent;

impl Audio for Silent {
    fn load(&mut self, _: &str, _: f64) -> Result<(), String> {
        Ok(())
    }
    fn set_paused(&mut self, _: bool) {}
    fn seek(&mut self, _: f64) {}
    fn stop(&mut self) {}
    fn position(&self) -> Option<f64> {
        None
    }
    fn duration(&self) -> Option<f64> {
        None
    }
    fn poll(&mut self) -> Option<AudioEvent> {
        None
    }
}

#[test]
fn f005_ac001_closing_prism_does_not_wait_for_yt_dlp() {
    // `ping` holds yt-dlp's output open after yt-dlp itself is ended, as its QuickJS could.
    let s = script("closing", "ping -n 15 127.0.0.1");
    let yt = youtube(vec![(404, json!({}))]);
    let engine = Engine::start(
        || Ok(Silent),
        Arc::new(resolver(&yt, &s)),
        Arc::new(InnerTube::with_base_url(None, Locale::new("en", "US"), "")),
        Arc::new(|| true),
        prism_core::player::engine::nobody(),
        Arc::new(()),
    )
    .unwrap();
    let song = Song::new(ID.to_owned(), String::new());
    engine.edit(|q| q.start(vec![song], 0, Source::default(), false));
    let end = Instant::now() + Duration::from_secs(10);
    while s.runs() == 0 {
        assert!(Instant::now() < end, "yt-dlp never ran");
        std::thread::sleep(Duration::from_millis(20));
    }
    let start = Instant::now();
    drop(engine);
    assert!(
        start.elapsed() < Duration::from_secs(3),
        "{:?}",
        start.elapsed()
    );
}

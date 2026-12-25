//! The player's engine (plan S2.1, F-005 AC-001): with a fake sound for its rules, and with mpv playing from a server
//! on this PC. mpv plays to `ao=null`, so no sound card is needed; it needs `scripts/fetch-deps.ps1`.

use prism_core::player::engine::{Audio, AudioEvent, Engine, MpvAudio, Phase, PlayError, State};
use prism_core::player::mpv::{Event, Mpv};
use prism_core::stream::{Resolve, Resolving, Stream, StreamError};
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const A: &str = "aaaaaaaaaaa";
const B: &str = "bbbbbbbbbbb";

/// Each song's answer, after its wait.
#[derive(Default)]
struct Streams {
    songs: HashMap<String, (Duration, Result<String, StreamError>)>,
    asked: Mutex<Vec<String>>,
    forgotten: Mutex<Vec<String>>,
}

impl Streams {
    fn with(songs: &[(&str, u64, Result<&str, StreamError>)]) -> Arc<Streams> {
        Arc::new(Streams {
            songs: songs
                .iter()
                .map(|(id, ms, url)| {
                    let url = url.clone().map(str::to_owned);
                    ((*id).to_owned(), (Duration::from_millis(*ms), url))
                })
                .collect(),
            ..Streams::default()
        })
    }
}

impl Resolve for Streams {
    fn resolve<'a>(&'a self, id: &'a str) -> Resolving<'a> {
        self.asked.lock().unwrap().push(id.to_owned());
        let (wait, url) = self.songs[id].clone();
        Box::pin(async move {
            tokio::time::sleep(wait).await;
            url.map(|url| Stream {
                url,
                expires_at_ms: u64::MAX,
            })
        })
    }
    fn forget(&self, id: &str) {
        self.forgotten.lock().unwrap().push(id.to_owned());
    }
}

/// What the engine asked of the sound, and what the sound will say next.
#[derive(Default)]
struct Sound {
    did: Vec<String>,
    events: Vec<AudioEvent>,
}

struct FakeAudio(Arc<Mutex<Sound>>);

impl FakeAudio {
    fn note(&self, what: String) {
        self.0.lock().unwrap().did.push(what);
    }
}

impl Audio for FakeAudio {
    fn load(&mut self, url: &str) -> Result<(), String> {
        self.note(format!("load {url}"));
        self.0.lock().unwrap().events.push(AudioEvent::Started);
        Ok(())
    }
    fn set_paused(&mut self, paused: bool) {
        self.note(format!("paused {paused}"));
    }
    fn seek(&mut self, seconds: f64) {
        self.note(format!("seek {seconds}"));
    }
    fn stop(&mut self) {
        self.note("stop".into());
    }
    fn position(&self) -> Option<f64> {
        None
    }
    fn duration(&self) -> Option<f64> {
        Some(200.0)
    }
    fn poll(&mut self) -> Option<AudioEvent> {
        let mut s = self.0.lock().unwrap();
        (!s.events.is_empty()).then(|| s.events.remove(0))
    }
}

fn fake(streams: &Arc<Streams>) -> (Engine, Arc<Mutex<Sound>>) {
    let sound = Arc::new(Mutex::new(Sound::default()));
    let given = sound.clone();
    let e = Engine::start(move || Ok(FakeAudio(given)), streams.clone()).unwrap();
    (e, sound)
}

fn wait(e: &Engine, what: &str, f: impl Fn(&State) -> bool) -> State {
    let end = Instant::now() + Duration::from_secs(10);
    loop {
        let s = e.state();
        if f(&s) {
            return s;
        }
        assert!(Instant::now() < end, "{what}: still {s:?}");
        std::thread::sleep(Duration::from_millis(5));
    }
}

fn playing(id: &str) -> impl Fn(&State) -> bool {
    move |s| s.phase == Phase::Playing && s.song.as_deref() == Some(id)
}

#[test]
fn f005_ac001_the_window_never_waits_for_a_slow_stream() {
    let streams = Streams::with(&[(A, 5000, Ok("a"))]);
    let (e, _) = fake(&streams);
    let start = Instant::now();
    e.play(A);
    wait(&e, "loading", |s| s.phase == Phase::Loading);
    let mut longest = Duration::ZERO;
    while !playing(A)(&e.state()) {
        let t = Instant::now();
        e.state();
        e.prepare(A);
        e.seek(1.0);
        longest = longest.max(t.elapsed());
        assert!(start.elapsed() < Duration::from_secs(15), "never played");
        std::thread::sleep(Duration::from_millis(16));
    }
    assert!(start.elapsed() >= Duration::from_secs(5));
    assert!(
        longest < Duration::from_millis(100),
        "a tick took {longest:?}"
    );
}

#[test]
fn f005_ac001_the_last_song_picked_is_the_one_that_plays() {
    let streams = Streams::with(&[(A, 200, Ok("a")), (B, 20, Ok("b"))]);
    let (e, sound) = fake(&streams);
    e.play(A);
    e.play(B);
    wait(&e, "b plays", playing(B));
    std::thread::sleep(Duration::from_millis(400));
    assert!(playing(B)(&e.state()), "{:?}", e.state());
    let did = &sound.lock().unwrap().did;
    assert!(!did.contains(&"load a".to_owned()), "{did:?}");
}

#[test]
fn f005_ac001_pausing_while_it_loads_holds() {
    let streams = Streams::with(&[(A, 100, Ok("a"))]);
    let (e, sound) = fake(&streams);
    e.play(A);
    e.set_paused(true);
    let s = wait(&e, "a loads", playing(A));
    assert!(s.paused);
    let did = sound.lock().unwrap().did.clone();
    let load = did.iter().position(|d| d == "load a").unwrap();
    assert_eq!(did[load - 1], "paused true", "{did:?}");
    // The next song plays, paused or not before.
    e.play(A);
    assert!(!wait(&e, "again", |s| !s.paused && playing(A)(s)).paused);
}

#[test]
fn f005_ac001_a_seek_stays_inside_the_song() {
    let (e, sound) = fake(&Streams::with(&[(A, 0, Ok("a"))]));
    e.play(A);
    wait(&e, "length", |s| s.duration == Some(200.0));
    for to in [30.5, -4.0, 999.0, f64::NAN] {
        e.seek(to);
    }
    wait(&e, "the end", |s| s.position == 200.0);
    let seeks = |s: &Sound| -> Vec<String> {
        s.did
            .iter()
            .filter(|d| d.starts_with("seek"))
            .cloned()
            .collect()
    };
    assert_eq!(
        seeks(&sound.lock().unwrap()),
        ["seek 30.5", "seek 0", "seek 200"]
    );
}

#[test]
fn f005_ac001_failures_are_said_and_a_bad_link_is_dropped() {
    let streams = Streams::with(&[(A, 0, Err(StreamError::Offline)), (B, 0, Ok("b"))]);
    let (e, sound) = fake(&streams);
    e.play(A);
    let s = wait(&e, "a fails", |s| matches!(s.phase, Phase::Failed(_)));
    assert_eq!(
        s.phase,
        Phase::Failed(PlayError::Stream(StreamError::Offline))
    );
    e.play(B);
    wait(&e, "b plays", playing(B));
    sound
        .lock()
        .unwrap()
        .events
        .push(AudioEvent::Failed("refused".into()));
    let s = wait(&e, "b fails", |s| matches!(s.phase, Phase::Failed(_)));
    assert_eq!(s.phase, Phase::Failed(PlayError::Audio("refused".into())));
    assert_eq!(*streams.forgotten.lock().unwrap(), [B]);
}

#[test]
fn f005_ac001_stop_and_prepare() {
    let streams = Streams::with(&[(A, 100, Ok("a")), (B, 0, Ok("b"))]);
    let (e, sound) = fake(&streams);
    e.prepare(B);
    e.play(A);
    e.stop();
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(e.state(), State::default());
    assert!(
        !sound
            .lock()
            .unwrap()
            .did
            .iter()
            .any(|d| d.starts_with("load"))
    );
    assert!(streams.asked.lock().unwrap().contains(&B.to_owned()));
}

#[test]
fn f005_ac001_a_sound_that_cannot_start_is_an_error() {
    let streams = Streams::with(&[]);
    let made = Engine::start(|| Err::<FakeAudio, _>("no mpv".to_owned()), streams);
    assert_eq!(made.err().as_deref(), Some("no mpv"));
}

// ------------------------------------------------------------------------------------------------ mpv

fn dll() -> PathBuf {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../vendor/mpv/libmpv-2.dll");
    assert!(
        p.exists(),
        "{} is missing: run scripts/fetch-deps.ps1",
        p.display()
    );
    p
}

/// `seconds` of a tone as Opus in WebM, what YouTube serves.
fn tone(name: &str, seconds: u32) -> Vec<u8> {
    let file = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(name);
    let _ = std::fs::remove_file(&file);
    let out = file.to_str().unwrap();
    let enc = Mpv::new(&dll(), &[("o", out), ("of", "webm"), ("oac", "libopus")]).unwrap();
    enc.command(&[
        "loadfile",
        &format!("av://lavfi:sine=frequency=440:duration={seconds}"),
    ])
    .unwrap();
    let end = Instant::now() + Duration::from_secs(20);
    while !matches!(enc.wait(0.5), Some(Event::EndFile { .. })) {
        assert!(Instant::now() < end, "the tone was not written");
    }
    drop(enc); // finishes the file
    std::fs::read(&file).unwrap()
}

/// Serves `body` at any path, in ranges as googlevideo does; `/gone` is a 403.
fn serve(body: Vec<u8>) -> String {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", l.local_addr().unwrap());
    let body = Arc::new(body);
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let body = body.clone();
            std::thread::spawn(move || {
                let mut r = BufReader::new(s.try_clone().unwrap());
                let (mut first, mut from) = (String::new(), None);
                let _ = r.read_line(&mut first);
                loop {
                    let mut line = String::new();
                    if r.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                        break;
                    }
                    if let Some(v) = line.to_lowercase().strip_prefix("range: bytes=") {
                        from = v.split('-').next().and_then(|n| n.parse::<usize>().ok());
                    }
                }
                if first.contains("/gone") {
                    let _ = s.write_all(
                        b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    );
                    return;
                }
                let (at, all) = (from.unwrap_or(0).min(body.len()), body.len());
                let head = match from {
                    Some(_) => format!(
                        "206 Partial Content\r\nContent-Range: bytes {at}-{}/{all}",
                        all - 1
                    ),
                    None => "200 OK".into(),
                };
                let _ = write!(
                    s,
                    "HTTP/1.1 {head}\r\nAccept-Ranges: bytes\r\nContent-Type: audio/webm\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    all - at
                );
                let _ = s.write_all(&body[at..]);
            });
        }
    });
    base
}

fn mpv_engine(streams: Arc<Streams>) -> Engine {
    Engine::start(
        || MpvAudio::new(&dll(), &[("ao", "null")]).map_err(|e| e.0),
        streams,
    )
    .unwrap()
}

#[test]
fn f005_ac001_mpv_plays_a_stream_within_3_seconds_seeks_and_ends() {
    let base = serve(tone("long.webm", 30));
    let e = mpv_engine(Streams::with(&[(A, 200, Ok(&format!("{base}/a")))]));
    let t = Instant::now();
    e.play(A);
    wait(&e, "sound", playing(A));
    assert!(t.elapsed() < Duration::from_secs(3), "{:?}", t.elapsed());
    let s = wait(&e, "it moves", |s| s.position > 0.3);
    assert!((s.duration.unwrap() - 30.0).abs() < 0.2, "{s:?}");

    e.set_paused(true);
    wait(&e, "paused", |s| s.paused);
    std::thread::sleep(Duration::from_millis(200));
    let held = e.state().position;
    std::thread::sleep(Duration::from_millis(400));
    assert!(
        (e.state().position - held).abs() < 0.05,
        "it moved while paused"
    );
    e.set_paused(false);

    e.seek(29.0);
    wait(&e, "after the seek", |s| s.position >= 29.0);
    let s = wait(&e, "the end", |s| s.phase == Phase::Ended);
    assert_eq!(Some(s.position), s.duration);
}

#[test]
fn f005_ac001_a_new_song_replaces_the_old_one_in_mpv() {
    let base = serve(tone("replace.webm", 5));
    let (a, b) = (format!("{base}/a"), format!("{base}/b"));
    let e = mpv_engine(Streams::with(&[(A, 0, Ok(&a)), (B, 0, Ok(&b))]));
    for _ in 0..5 {
        for id in [A, B] {
            e.play(id);
            wait(&e, id, playing(id));
        }
    }
    let s = wait(&e, "b moves", |s| s.position > 0.2);
    assert!(playing(B)(&s), "{s:?}");
}

#[test]
fn f005_ac001_a_refused_link_fails_in_mpv_and_the_next_song_plays() {
    let base = serve(tone("gone.webm", 5));
    let (gone, good) = (format!("{base}/gone"), format!("{base}/b"));
    let streams = Streams::with(&[(A, 0, Ok(&gone)), (B, 0, Ok(&good))]);
    let e = mpv_engine(streams.clone());
    e.play(A);
    wait(&e, "refused", |s| {
        matches!(s.phase, Phase::Failed(PlayError::Audio(_)))
    });
    assert_eq!(*streams.forgotten.lock().unwrap(), [A]);
    e.play(B);
    wait(&e, "b plays", playing(B));
}

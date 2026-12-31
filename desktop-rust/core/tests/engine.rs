//! The player's engine (plan S2.1 to S2.3, F-005 AC-001, AC-004, AC-005 and AC-009): with a fake sound for its rules, and with
//! mpv playing from a server on this PC. mpv plays to `ao=null`, so no sound card is needed; it needs `scripts/fetch-deps.ps1`.

use prism_core::player::engine::{
    Asking, Audio, AudioEvent, Engine, MpvAudio, Phase, PlayError, Radio, State, Telling, Tells,
    nobody,
};
use prism_core::player::mpv::{Event, Mpv};
use prism_core::player::queue::{By, Kind, Queue, Repeat, Source};
use prism_core::stream::{Forget, Resolve, Resolving, Stream, StreamError};
use prism_core::ytm::YtError;
use prism_core::ytm::client::{InnerTube, Locale};
use prism_core::ytm::model::{ArtistRef, Page, Song};
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering::SeqCst};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::watch;

const A: &str = "aaaaaaaaaaa";
const B: &str = "bbbbbbbbbbb";

/// Each song's answer, after its wait.
#[derive(Default)]
struct Streams {
    songs: HashMap<String, (Duration, Result<String, StreamError>)>,
    /// What the next lookups say instead.
    errors: Mutex<Vec<StreamError>>,
    asked: Mutex<Vec<String>>,
    forgotten: Mutex<Vec<(String, Forget)>>,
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
        let any = (Duration::ZERO, Ok(id.to_owned()));
        let (wait, mut url) = self.songs.get(id).cloned().unwrap_or(any);
        if let Some(e) = self.errors.lock().unwrap().pop() {
            url = Err(e);
        }
        Box::pin(async move {
            tokio::time::sleep(wait).await;
            url.map(|url| Stream {
                updated: url == "updated",
                url,
                expires_at_ms: u64::MAX,
            })
        })
    }
    fn forget(&self, id: &str, why: Forget) {
        self.forgotten.lock().unwrap().push((id.to_owned(), why));
    }
}

/// What the engine asked of the sound, and what the sound will say next.
#[derive(Default)]
struct Sound {
    did: Vec<String>,
    events: Vec<AudioEvent>,
    /// Where it is, once a test says so.
    at: Option<f64>,
    /// How long an end takes to be told, as mpv's does while the last sound goes out.
    hold: Duration,
    ending: bool,
}

struct FakeAudio(Arc<Mutex<Sound>>);

impl FakeAudio {
    fn note(&self, what: String) {
        self.0.lock().unwrap().did.push(what);
    }
}

impl Audio for FakeAudio {
    fn load(&mut self, url: &str, from: f64) -> Result<(), String> {
        self.note(match from {
            0.0 => format!("load {url}"),
            _ => format!("load {url} at {from}"),
        });
        let mut s = self.0.lock().unwrap();
        s.at = None;
        s.events.push(AudioEvent::Started);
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
        self.0.lock().unwrap().at
    }
    fn duration(&self) -> Option<f64> {
        Some(200.0)
    }
    fn poll(&mut self) -> Option<AudioEvent> {
        let mut s = self.0.lock().unwrap();
        let event = (!s.events.is_empty()).then(|| s.events.remove(0));
        if event == Some(AudioEvent::Ended) {
            s.ending = true;
            let hold = s.hold;
            drop(s);
            std::thread::sleep(hold);
        }
        event
    }
}

/// The radio's answers in turn, each after 50 ms; then none.
#[derive(Default)]
struct FakeRadio {
    pages: Mutex<Vec<Result<Page<Song>, YtError>>>,
    asked: Mutex<Vec<(String, Option<String>)>>,
}

impl Radio for FakeRadio {
    fn songs<'a>(&'a self, seed: &'a str, token: Option<&'a str>) -> Asking<'a> {
        let asked = (seed.to_owned(), token.map(str::to_owned));
        self.asked.lock().unwrap().push(asked);
        let mut pages = self.pages.lock().unwrap();
        let page = match pages.is_empty() {
            true => Err(YtError::Network),
            false => pages.remove(0),
        };
        Box::pin(async move {
            tokio::time::sleep(Duration::from_millis(50)).await;
            page
        })
    }
}

/// `ids` ("id" or "id by artist") and a token.
fn page(ids: &[&str], next: Option<&str>) -> Result<Page<Song>, YtError> {
    let items = ids.iter().map(|s| {
        let (id, artist) = s.split_once(" by ").unwrap_or((s, ""));
        let mut song = song(id);
        song.artists = vec![ArtistRef {
            name: artist.to_owned(),
            id: None,
        }];
        song
    });
    Ok(Page {
        items: items.collect(),
        next: next.map(str::to_owned),
    })
}

fn song(id: &str) -> Song {
    Song::new(id.to_owned(), id.to_owned())
}

fn play(e: &Engine, id: &str) {
    play_all(e, &[id]);
}

/// A list, so that nothing but the radio of its last song follows it.
fn play_all(e: &Engine, ids: &[&str]) {
    let songs = ids.iter().map(|id| song(id)).collect();
    e.edit(|q| q.start(songs, 0, Source::default(), false));
}

fn fake(streams: &Arc<Streams>) -> (Engine, Arc<Mutex<Sound>>) {
    with_radio(streams, Arc::new(FakeRadio::default()))
}

fn with_radio(streams: &Arc<Streams>, radio: Arc<dyn Radio>) -> (Engine, Arc<Mutex<Sound>>) {
    let sound = Arc::new(Mutex::new(Sound::default()));
    let given = sound.clone();
    let e = Engine::start(
        move || Ok(FakeAudio(given)),
        streams.clone(),
        radio,
        Arc::new(|| true),
        nobody(),
        Arc::new(()),
    );
    (e.unwrap(), sound)
}

/// The song playing ends by itself.
fn end(sound: &Mutex<Sound>) {
    stop_at(sound, 200.0, AudioEvent::Ended);
}

/// The sound stops `at` seconds into the 200 s song.
fn stop_at(sound: &Mutex<Sound>, at: f64, how: AudioEvent) {
    let mut s = sound.lock().unwrap();
    s.at = Some(at);
    s.events.push(how);
}

fn coming(q: &Queue) -> Vec<&str> {
    q.upcoming().iter().map(|i| i.song.id.as_str()).collect()
}

fn wait(e: &Engine, what: &str, f: impl Fn(&State) -> bool) -> State {
    let end = Instant::now() + Duration::from_secs(20);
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
    play(&e, A);
    wait(&e, "loading", |s| s.phase == Phase::Loading);
    let mut longest = Duration::ZERO;
    while !playing(A)(&e.state()) {
        let t = Instant::now();
        e.state();
        e.edit(Queue::cycle_repeat);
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
fn d018_the_player_knows_which_song_an_update_let_play() {
    let streams = Streams::with(&[(A, 0, Ok("updated")), (B, 0, Ok("b"))]);
    let (e, _) = fake(&streams);
    play(&e, A);
    assert!(wait(&e, "the first song", playing(A)).updated);
    play(&e, B);
    assert!(!wait(&e, "the next song", playing(B)).updated);
}

#[test]
fn f005_ac001_the_last_song_picked_is_the_one_that_plays() {
    let streams = Streams::with(&[(A, 200, Ok("a")), (B, 20, Ok("b"))]);
    let (e, sound) = fake(&streams);
    play(&e, A);
    play(&e, B);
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
    play(&e, A);
    e.set_paused(true);
    let s = wait(&e, "a loads", playing(A));
    assert!(s.paused);
    let did = sound.lock().unwrap().did.clone();
    let load = did.iter().position(|d| d == "load a").unwrap();
    assert_eq!(did[load - 1], "paused true", "{did:?}");
    // The next song plays, paused or not before.
    play(&e, A);
    assert!(!wait(&e, "again", |s| !s.paused && playing(A)(s)).paused);
}

#[test]
fn f005_ac001_a_seek_stays_inside_the_song() {
    let (e, sound) = fake(&Streams::with(&[(A, 0, Ok("a"))]));
    play(&e, A);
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
    let gone = StreamError::YtDlp("gone".into());
    let streams = Streams::with(&[(A, 0, Err(gone.clone())), (B, 0, Ok("b"))]);
    let (e, sound) = fake(&streams);
    play(&e, A);
    let s = wait(&e, "a fails", |s| matches!(s.phase, Phase::Failed(_)));
    assert_eq!(s.phase, Phase::Failed(PlayError::Stream(gone)));
    assert_eq!(*streams.asked.lock().unwrap(), [A], "YouTube's no is a no");
    play(&e, B);
    wait(&e, "b plays", playing(B));
    sound
        .lock()
        .unwrap()
        .events
        .push(AudioEvent::Failed("refused".into()));
    wait(&e, "b fails", |s| s.phase == Phase::Reconnecting);
    assert_eq!(
        *streams.forgotten.lock().unwrap(),
        [(B.into(), Forget::Stale)]
    );
    wait(&e, "b plays again", playing(B));
}

#[test]
fn f005_ac009_a_cut_song_plays_on_from_the_same_place() {
    let streams = Streams::with(&[]);
    let (e, sound) = fake(&streams);
    play_all(&e, &[A, B]);
    wait(&e, "a's length", |s| s.duration == Some(200.0));
    stop_at(&sound, 40.0, AudioEvent::Ended);
    let s = wait(&e, "it reconnects", |s| s.phase == Phase::Reconnecting);
    assert_eq!((s.song.as_deref(), s.position), (Some(A), 40.0));
    let s = wait(&e, "a plays on", playing(A));
    assert_eq!(s.position, 40.0);
    let load = format!("load {A} at 40");
    assert!(sound.lock().unwrap().did.contains(&load));
    assert!(streams.forgotten.lock().unwrap().is_empty(), "same link");
    // The next song starts at its start.
    end(&sound);
    assert_eq!(wait(&e, "b", playing(B)).position, 0.0);
}

#[test]
fn f005_ac009_without_a_network_it_waits_and_the_listener_still_decides() {
    let streams = Streams::with(&[]);
    let (sound, up) = (
        Arc::new(Mutex::new(Sound::default())),
        Arc::new(AtomicBool::new(true)),
    );
    let (given, flag) = (sound.clone(), up.clone());
    let e = Engine::start(
        move || Ok(FakeAudio(given)),
        streams.clone(),
        Arc::new(FakeRadio::default()),
        Arc::new(move || flag.load(SeqCst)),
        nobody(),
        Arc::new(()),
    )
    .unwrap();
    play_all(&e, &[A, B]);
    wait(&e, "a's length", |s| s.duration == Some(200.0));
    up.store(false, SeqCst);
    stop_at(&sound, 40.0, AudioEvent::Ended);
    wait(&e, "it waits", |s| {
        s.phase == Phase::Waiting && s.position == 40.0
    });
    std::thread::sleep(Duration::from_millis(1500));
    assert_eq!(e.state().phase, Phase::Waiting);
    // Sought and paused meanwhile, it comes back there and paused.
    e.seek(50.0);
    e.set_paused(true);
    up.store(true, SeqCst);
    let s = wait(&e, "a is back", playing(A));
    assert!(s.paused && s.position == 50.0, "{s:?}");
    let did = sound.lock().unwrap().did.clone();
    assert!(did.contains(&format!("load {A} at 50")), "{did:?}");

    // Another song picked while it waits is not sent to the old one's place.
    up.store(false, SeqCst);
    stop_at(&sound, 60.0, AudioEvent::Ended);
    wait(&e, "it waits again", |s| s.phase == Phase::Waiting);
    e.next();
    wait(&e, "b plays", playing(B));
    up.store(true, SeqCst);
    std::thread::sleep(Duration::from_millis(2500));
    let s = e.state();
    assert!(playing(B)(&s) && s.position == 0.0, "{s:?}");
}

#[test]
fn f005_ac009_out_of_tries_it_stops_on_the_song_and_play_tries_again() {
    let streams = Streams::with(&[(A, 0, Err(StreamError::Offline))]);
    let (e, _) = fake(&streams);
    play_all(&e, &[A, B]);
    let t = Instant::now();
    let failed = |s: &State| matches!(s.phase, Phase::Failed(_));
    let s = wait(&e, "it gives up", failed);
    assert!(t.elapsed() >= Duration::from_millis(7500));
    assert_eq!(s.song.as_deref(), Some(A), "never skipped");
    let why = PlayError::Stream(StreamError::Offline);
    assert_eq!(s.phase, Phase::Failed(why));
    assert_eq!(*streams.asked.lock().unwrap(), [A; 4]);
    let last = [(A.to_owned(), Forget::Stale)];
    assert_eq!(*streams.forgotten.lock().unwrap(), last, "a new link last");
    e.set_paused(false);
    wait(&e, "asked again", |s| {
        s.phase == Phase::Reconnecting && streams.asked.lock().unwrap().len() == 5
    });
}

/// The network is there but silent: yt-dlp has no answer either, and a try is still a try.
#[test]
fn f005_ac009_a_lookup_that_fails_while_it_reconnects_is_tried_again() {
    let streams = Streams::with(&[]);
    let (e, sound) = fake(&streams);
    play(&e, A);
    wait(&e, "a's length", |s| s.duration == Some(200.0));
    let gone = StreamError::YtDlp("no answer".into());
    streams.errors.lock().unwrap().push(gone);
    stop_at(&sound, 40.0, AudioEvent::Ended);
    wait(&e, "it reconnects", |s| s.phase == Phase::Reconnecting);
    let s = wait(&e, "it is over", |s| s.phase != Phase::Reconnecting);
    assert!(playing(A)(&s) && s.position == 40.0, "{s:?}");
}

/// A song shorter than its file says ends; one cut twice in its middle does not.
#[test]
fn f005_ac009_a_song_that_ends_twice_near_its_end_has_ended() {
    let (e, sound) = fake(&Streams::with(&[]));
    play_all(&e, &[A, B]);
    for at in [40.0, 40.0, 195.0] {
        wait(&e, "a plays", |s| playing(A)(s) && s.duration.is_some());
        stop_at(&sound, at, AudioEvent::Ended);
        wait(&e, "it reconnects", |s| {
            s.phase == Phase::Reconnecting && s.position == at
        });
    }
    wait(&e, "a plays on", playing(A));
    stop_at(&sound, 195.0, AudioEvent::Ended);
    wait(&e, "b", playing(B));
}

#[test]
fn f005_ac001_a_seek_counts_before_the_sound_and_after_it() {
    let streams = Streams::with(&[(A, 200, Ok("a"))]);
    let (e, sound) = fake(&streams);
    e.edit(|q| q.set_autoplay(false));
    play(&e, A);
    e.seek(30.0);
    assert_eq!(wait(&e, "a plays", playing(A)).position, 30.0);
    assert!(sound.lock().unwrap().did.contains(&"load a at 30".into()));
    wait(&e, "a's length", |s| s.duration.is_some());
    end(&sound);
    wait(&e, "the end", |s| s.phase == Phase::Ended);
    e.seek(50.0);
    assert_eq!(wait(&e, "a again", playing(A)).position, 50.0);

    let gone = StreamError::YtDlp("gone".into());
    streams.errors.lock().unwrap().push(gone);
    play(&e, A);
    wait(&e, "it fails", |s| matches!(s.phase, Phase::Failed(_)));
    e.seek(20.0);
    e.set_paused(false);
    assert_eq!(wait(&e, "from there", playing(A)).position, 20.0);
}

#[test]
fn f005_ac005_the_radio_of_a_failed_song_plays_it() {
    let streams = Streams::with(&[]);
    let gone = StreamError::YtDlp("gone".into());
    streams.errors.lock().unwrap().push(gone);
    let (e, _) = fake(&streams);
    play(&e, A);
    wait(&e, "it fails", |s| matches!(s.phase, Phase::Failed(_)));
    e.edit(|q| q.play_radio(song(A)));
    wait(&e, "it plays", playing(A));
}

/// Next pressed while the song is ending: the listener still sees the old one, and means to leave that.
#[test]
fn f005_ac004_next_as_a_song_ends_skips_one_song() {
    let (e, sound) = fake(&Streams::with(&[]));
    play_all(&e, &[A, B, "c", "d"]);
    wait(&e, "a plays", playing(A));
    let ending = |sound: &Mutex<Sound>| {
        sound.lock().unwrap().ending = false;
        sound.lock().unwrap().hold = Duration::from_millis(300);
        end(sound);
        while !sound.lock().unwrap().ending {
            std::thread::sleep(Duration::from_millis(2));
        }
    };
    ending(&sound);
    e.next();
    wait(&e, "b plays", playing(B));
    std::thread::sleep(Duration::from_millis(200));
    assert!(playing(B)(&e.state()), "{:?}", e.state());
    // Pressed twice, it means two.
    ending(&sound);
    e.next();
    e.next();
    wait(&e, "d plays", playing("d"));
    // The same song over again is not the one the listener asked for.
    play_all(&e, &[A, B, "c"]);
    e.edit(|q| {
        q.cycle_repeat();
        q.cycle_repeat();
    });
    wait(&e, "a plays", playing(A));
    ending(&sound);
    e.next();
    wait(&e, "b, not a again", playing(B));
}

#[test]
fn f005_ac001_an_emptied_queue_is_silent() {
    let streams = Streams::with(&[(A, 100, Ok("a"))]);
    let (e, sound) = fake(&streams);
    play(&e, A);
    e.edit(Queue::clear);
    std::thread::sleep(Duration::from_millis(300));
    let s = e.state();
    assert_eq!((s.song, s.phase), (None, Phase::Idle));
    let did = &sound.lock().unwrap().did;
    assert!(!did.iter().any(|d| d.starts_with("load")), "{did:?}");
}

#[test]
fn f005_ac004_a_song_that_ends_gives_way_to_the_next() {
    let streams = Streams::with(&[]);
    let (e, sound) = fake(&streams);
    play_all(&e, &[A, B]);
    wait(&e, "a plays", playing(A));
    // The next one's stream is found while this one plays.
    let t = Instant::now();
    while !streams.asked.lock().unwrap().contains(&B.to_owned()) {
        assert!(t.elapsed() < Duration::from_secs(5), "b not looked up");
        std::thread::sleep(Duration::from_millis(5));
    }
    end(&sound);
    wait(&e, "b plays", playing(B));
    end(&sound);
    wait(&e, "the end", |s| s.phase == Phase::Ended);
    // Play starts the queue again.
    e.set_paused(false);
    wait(&e, "a again", playing(A));

    e.edit(|q| {
        q.cycle_repeat();
        q.cycle_repeat();
    });
    let loads = |s: &Mutex<Sound>| {
        let did = &s.lock().unwrap().did;
        did.iter().filter(|d| **d == format!("load {A}")).count()
    };
    let before = loads(&sound);
    end(&sound);
    wait(&e, "repeat one", |s| {
        playing(A)(s) && loads(&sound) == before + 1
    });
}

#[test]
fn f005_ac004_next_and_previous_keep_a_pause_and_a_pick_ends_it() {
    let (e, sound) = fake(&Streams::with(&[]));
    play_all(&e, &[A, B]);
    wait(&e, "a plays", playing(A));
    e.set_paused(true);
    e.next();
    assert!(wait(&e, "b", playing(B)).paused);
    e.previous();
    assert!(wait(&e, "a", playing(A)).paused);
    e.edit(|q| q.skip_to(q.upcoming()[0].key));
    assert!(!wait(&e, "b picked", playing(B)).paused);

    // Under way, Previous starts the song again; at its start it goes to the one before.
    e.seek(3.5);
    wait(&e, "under way", |s| s.position == 3.5);
    e.previous();
    let s = wait(&e, "the start", |s| s.position == 0.0);
    assert!(playing(B)(&s), "{s:?}");
    assert_eq!(sound.lock().unwrap().did.last().unwrap(), "seek 0");
    e.previous();
    wait(&e, "a", playing(A));
    e.previous();
    std::thread::sleep(Duration::from_millis(100));
    assert!(playing(A)(&e.state()), "nothing before the first");
}

#[test]
fn f005_ac005_the_radio_follows_the_last_song() {
    let radio = Arc::new(FakeRadio {
        pages: Mutex::new(vec![
            page(
                &[
                    "r1 by x", "r2 by X", "a by q", "r3 by y", "r1 by x", "r4 by x", "r5 by x",
                ],
                Some("MORE"),
            ),
            page(&["r6 by z"], None),
        ]),
        ..FakeRadio::default()
    });
    let (e, sound) = with_radio(&Streams::with(&[]), radio.clone());
    play_all(&e, &["1", "2", "3", "a"]);
    wait(&e, "1 plays", playing("1"));
    std::thread::sleep(Duration::from_millis(150));
    assert!(radio.asked.lock().unwrap().is_empty(), "four songs left");
    end(&sound);
    // Nothing twice, and no artist a fourth time. x comes twice running because, as on Android, the artists are spread
    // before the songs already here ("a") are left out.
    let s = wait(&e, "the radio's songs", |s| s.queue.upcoming().len() > 3);
    assert_eq!(coming(&s.queue), ["3", "a", "r1", "r2", "r3", "r4"]);
    assert_eq!(s.queue.upcoming()[2].by, By::Radio);
    // What the listener adds goes before them.
    e.edit(|q| q.add_to_queue(vec![song("mine")]));
    let s = wait(&e, "mine", |s| s.queue.upcoming().len() == 7);
    assert_eq!(coming(&s.queue)[..4], ["3", "a", "mine", "r1"]);
    for id in ["3", "a", "mine", "r1", "r2", "r3", "r4", "r6"] {
        end(&sound);
        wait(&e, id, playing(id));
    }
    let asked = radio.asked.lock().unwrap();
    assert_eq!(asked[0], ("a".to_owned(), None));
    assert_eq!(asked[1], ("r4".to_owned(), Some("MORE".to_owned())));
}

#[test]
fn f005_ac005_a_radio_that_comes_late_still_goes_on() {
    // It fails while the only song plays; asked once more at the end, it answers.
    let radio = Arc::new(FakeRadio {
        pages: Mutex::new(vec![Err(YtError::Network), page(&["r1"], None)]),
        ..FakeRadio::default()
    });
    let (e, sound) = with_radio(&Streams::with(&[]), radio.clone());
    play(&e, A);
    wait(&e, "a plays", playing(A));
    std::thread::sleep(Duration::from_millis(200));
    assert!(e.state().queue.upcoming().is_empty());
    end(&sound);
    wait(&e, "the radio plays", playing("r1"));
}

#[test]
fn f005_ac005_autoplay_off_and_a_songs_own_radio() {
    let pages = || {
        let some = (0..9).map(|_| page(&["r1", "r2"], None)).collect();
        Arc::new(FakeRadio {
            pages: Mutex::new(some),
            ..FakeRadio::default()
        })
    };
    let radio = pages();
    let (e, sound) = with_radio(&Streams::with(&[]), radio.clone());
    e.edit(|q| q.set_autoplay(false));
    play(&e, A);
    wait(&e, "a plays", playing(A));
    end(&sound);
    wait(&e, "the end", |s| s.phase == Phase::Ended);
    std::thread::sleep(Duration::from_millis(150));
    assert_eq!(e.state().phase, Phase::Ended);
    assert!(radio.asked.lock().unwrap().is_empty());

    // A song's own radio plays all the same; the song playing isn't started again.
    play_all(&e, &[A, B]);
    wait(&e, "a plays", playing(A));
    e.set_paused(true);
    wait(&e, "paused", |s| s.paused);
    let loads = sound.lock().unwrap().did.len();
    e.edit(|q| q.play_radio(song(A)));
    let s = wait(&e, "its radio", |s| s.queue.upcoming().len() == 2);
    assert_eq!(coming(&s.queue), ["r1", "r2"]);
    assert!(playing(A)(&s) && !s.paused, "{s:?}");
    assert_eq!(sound.lock().unwrap().did[loads..], ["paused false"]);

    // Turned on it finds songs, turned off it takes them out again.
    play_all(&e, &[A, B]);
    e.edit(|q| q.set_autoplay(true));
    wait(&e, "on", |s| coming(&s.queue) == [B, "r1", "r2"]);
    e.edit(|q| q.set_autoplay(false));
    wait(&e, "off", |s| coming(&s.queue) == [B]);
}

#[test]
fn f005_ac005_an_old_queues_radio_is_dropped_and_episodes_have_none() {
    let radio = Arc::new(FakeRadio {
        pages: Mutex::new(vec![page(&["old"], None), page(&["new"], None)]),
        ..FakeRadio::default()
    });
    let (e, _) = with_radio(&Streams::with(&[]), radio.clone());
    play(&e, A);
    wait(&e, "a is asked for", |_| {
        radio.asked.lock().unwrap().len() == 1
    });
    play(&e, B);
    let s = wait(&e, "b's radio", |s| !s.queue.upcoming().is_empty());
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(coming(&s.queue), ["new"]);
    assert_eq!(coming(&e.state().queue), ["new"]);

    let mut episode = song("episode");
    episode.is_episode = true;
    e.edit(|q| q.start(vec![episode], 0, Source::default(), false));
    wait(&e, "it plays", playing("episode"));
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(radio.asked.lock().unwrap().len(), 2);
}

/// YouTube Music's own answers (the parity set) through the real client: a lone song's page has no songs, the second
/// request has them, and they play when the song ends.
#[test]
fn f005_ac005_youtube_musics_radio_plays_on() {
    let file = |name: &str| {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/parity/ytm");
        std::fs::read_to_string(dir.join(name)).unwrap()
    };
    let (bare, songs) = (file("next_bare.json"), file("next_radio.json"));
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", l.local_addr().unwrap());
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let mut r = BufReader::new(s.try_clone().unwrap());
            let mut length = 0;
            loop {
                let mut line = String::new();
                if r.read_line(&mut line).unwrap_or(0) == 0 || line == "\r\n" {
                    break;
                }
                if let Some(n) = line.to_lowercase().strip_prefix("content-length:") {
                    length = n.trim().parse().unwrap();
                }
            }
            let mut body = vec![0; length];
            std::io::Read::read_exact(&mut r, &mut body).unwrap();
            let body = String::from_utf8(body).unwrap();
            let answer = match body.contains("RELOAD") {
                true => &songs,
                false => &bare,
            };
            let _ = write!(
                s,
                "HTTP/1.1 200 OK\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{answer}",
                answer.len()
            );
        }
    });
    let yt = InnerTube::with_base_url(None, Locale::new("en", "US"), &base);
    let (e, sound) = with_radio(&Streams::with(&[]), Arc::new(yt));
    play(&e, "seedseed001");
    let s = wait(&e, "the radio", |s| !s.queue.upcoming().is_empty());
    // The song playing isn't there twice, the video is its song, and the one without a song is left out. 001 is by the
    // artist who is playing, so another comes first.
    assert_eq!(
        coming(&s.queue),
        ["songsong002", "songsong001", "songsong003"]
    );
    end(&sound);
    wait(&e, "it plays on", playing("songsong002"));
}

#[test]
fn f005_ac001_a_sound_that_cannot_start_is_an_error() {
    let streams = Streams::with(&[]);
    let radio = Arc::new(FakeRadio::default());
    let made = Engine::start(
        || Err::<FakeAudio, _>("no mpv".to_owned()),
        streams,
        radio,
        Arc::new(|| true),
        nobody(),
        Arc::new(()),
    );
    assert_eq!(made.err().as_deref(), Some("no mpv"));
}

// ---------------------------------------------------------------- what was heard (S2.11, F-008 AC-003)

type Told = Arc<Mutex<Vec<(String, Kind, u64)>>>;

/// A player that says what was heard: each song's id, what it was started from, and for how many ms.
fn telling() -> (Engine, Arc<Mutex<Sound>>, Told) {
    let (sound, told) = (Arc::new(Mutex::new(Sound::default())), Told::default());
    let (given, log) = (sound.clone(), told.clone());
    let e = Engine::start(
        move || Ok(FakeAudio(given)),
        Streams::with(&[]),
        Arc::new(FakeRadio::default()),
        Arc::new(|| true),
        Box::new(move |song, source, heard| {
            let heard = heard.as_millis() as u64;
            log.lock()
                .unwrap()
                .push((song.id.clone(), source.kind, heard));
        }),
        Arc::new(()),
    );
    (e.unwrap(), sound, told)
}

fn album(ids: &[&str]) -> impl FnOnce(&mut Queue) + Send + 'static {
    let songs: Vec<Song> = ids.iter().map(|id| song(id)).collect();
    let source = Source {
        kind: Kind::Album,
        ..Source::default()
    };
    move |q| q.start(songs, 0, source, false)
}

fn around(ms: u64, want: u64) -> bool {
    (want - 100..want + 1_000).contains(&ms)
}

#[test]
fn f008_ac003_a_song_is_told_once_with_the_time_it_sounded() {
    let (e, _, told) = telling();
    e.edit(album(&[A, B]));
    wait(&e, "a plays", playing(A));
    std::thread::sleep(Duration::from_millis(400));
    e.set_paused(true);
    // Not heard: the pause.
    std::thread::sleep(Duration::from_millis(2_000));
    e.set_paused(false);
    std::thread::sleep(Duration::from_millis(400));
    assert!(told.lock().unwrap().is_empty(), "not while it plays");
    // From another list, which is not what the first was started from.
    play(&e, B);
    wait(&e, "b plays", playing(B));
    let told = told.lock().unwrap().clone();
    let [(id, kind, ms)] = &told[..] else {
        panic!("{told:?}");
    };
    assert_eq!((id.as_str(), *kind), (A, Kind::Album));
    assert!(around(*ms, 800), "{ms}");
}

#[test]
fn f008_ac003_a_song_that_ends_and_plays_again_is_told_twice() {
    let (e, sound, told) = telling();
    e.edit(album(&[A]));
    e.edit(|q| {
        q.set_autoplay(false);
        q.cycle_repeat();
        q.cycle_repeat();
    });
    wait(&e, "a plays", |s| {
        playing(A)(s) && s.queue.repeat() == Repeat::One
    });
    std::thread::sleep(Duration::from_millis(300));
    end(&sound);
    let begun = Instant::now();
    while told.lock().unwrap().is_empty() {
        assert!(begun.elapsed() < Duration::from_secs(5), "never told");
        std::thread::sleep(Duration::from_millis(5));
    }
    e.edit(Queue::cycle_repeat);
    wait(&e, "a again", playing(A));
    std::thread::sleep(Duration::from_millis(300));
    end(&sound);
    wait(&e, "the end", |s| s.phase == Phase::Ended);
    assert_eq!(told.lock().unwrap().len(), 2);
    // At the end nothing sounds any more, and closing has nothing to add.
    e.tell();
    assert_eq!(told.lock().unwrap().len(), 2);
}

#[test]
fn f008_ac003_what_plays_as_prism_closes_is_told_before_it_is_gone() {
    let (e, _, told) = telling();
    e.edit(album(&[A]));
    wait(&e, "a plays", playing(A));
    std::thread::sleep(Duration::from_millis(300));
    e.tell();
    assert_eq!(told.lock().unwrap().len(), 1);
    // The PC stays on after all: the song goes on, and only the rest of it is told next.
    std::thread::sleep(Duration::from_millis(300));
    assert!(playing(A)(&e.state()));
    drop(e);
    let told = told.lock().unwrap();
    assert!(told.len() == 2 && around(told[1].2, 300), "{told:?}");
}

#[test]
fn f008_ac003_a_song_that_never_sounded_is_not_told() {
    let sound = Arc::new(Mutex::new(Sound::default()));
    let told = Arc::new(AtomicBool::new(false));
    let log = told.clone();
    let e = Engine::start(
        move || Ok(FakeAudio(sound)),
        Streams::with(&[(A, 60_000, Ok("a"))]),
        Arc::new(FakeRadio::default()),
        Arc::new(|| true),
        Box::new(move |_, _, _| log.store(true, SeqCst)),
        Arc::new(()),
    )
    .unwrap();
    play(&e, A);
    wait(&e, "a loads", |s| s.phase == Phase::Loading);
    std::thread::sleep(Duration::from_millis(200));
    e.tell();
    assert!(!told.load(SeqCst));
}

// ---------------------------------------------------------------- who is told while it plays (S2.14)

/// Notes each play's song, when it has sounded for 300 ms, and when it is dropped.
#[derive(Default)]
struct Listening(Mutex<Vec<String>>);

struct Dropped(Arc<Listening>, String);

impl Drop for Dropped {
    fn drop(&mut self) {
        self.0.note(format!("{} over", self.1));
    }
}

impl Listening {
    fn note(&self, what: String) {
        self.0.lock().unwrap().push(what);
    }
    fn log(&self) -> Vec<String> {
        self.0.lock().unwrap().clone()
    }
}

impl Tells for Listening {
    fn playing(self: Arc<Self>, song: Song, mut heard: watch::Receiver<Duration>) -> Telling {
        self.note(format!("{} sounds", song.id));
        Box::pin(async move {
            let _over = Dropped(self.clone(), song.id.clone());
            let long = Duration::from_millis(300);
            if heard.wait_for(|h| *h >= long).await.is_ok() {
                self.note(format!("{} heard", song.id));
            }
            std::future::pending::<()>().await;
        })
    }
}

fn listened(streams: &Arc<Streams>) -> (Engine, Arc<Mutex<Sound>>, Arc<Listening>) {
    let (sound, told) = (
        Arc::new(Mutex::new(Sound::default())),
        Arc::<Listening>::default(),
    );
    let given = sound.clone();
    let e = Engine::start(
        move || Ok(FakeAudio(given)),
        streams.clone(),
        Arc::new(FakeRadio::default()),
        Arc::new(|| true),
        nobody(),
        told.clone(),
    );
    (e.unwrap(), sound, told)
}

fn until_told(told: &Listening, want: &[String]) {
    let begun = Instant::now();
    while told.log() != want {
        assert!(begun.elapsed() < Duration::from_secs(5), "{:?}", told.log());
        std::thread::sleep(Duration::from_millis(5));
    }
}

#[test]
fn s2_14_a_play_is_told_once_as_it_sounds_and_dropped_as_the_next_begins() {
    let (e, sound, told) = listened(&Streams::with(&[]));
    play_all(&e, &[A, B]);
    let mut want = vec![format!("{A} sounds"), format!("{A} heard")];
    until_told(&told, &want);
    // Paused, cut off and sought, it is the same play.
    e.set_paused(true);
    e.set_paused(false);
    e.seek(1.0);
    stop_at(&sound, 50.0, AudioEvent::Ended);
    wait(&e, "a is cut", |s| s.phase == Phase::Reconnecting);
    wait(&e, "a plays on", playing(A));
    std::thread::sleep(Duration::from_millis(400));
    assert_eq!(told.log(), want);
    e.next();
    want.extend([format!("{A} over"), format!("{B} sounds")]);
    want.push(format!("{B} heard"));
    until_told(&told, &want);
}

#[test]
fn s2_14_the_same_song_again_is_another_play() {
    let (e, sound, told) = listened(&Streams::with(&[]));
    play(&e, A);
    e.edit(|q| {
        q.cycle_repeat();
        q.cycle_repeat();
    });
    let mut want = vec![format!("{A} sounds"), format!("{A} heard")];
    until_told(&told, &want);
    end(&sound);
    want.push(format!("{A} over"));
    want.extend_from_within(..2);
    until_told(&told, &want);
}

#[test]
fn s2_14_a_song_that_never_sounds_or_waits_paused_is_not_told() {
    let gone = StreamError::YtDlp("gone".into());
    let (e, _, told) = listened(&Streams::with(&[(A, 0, Err(gone))]));
    play(&e, A);
    wait(&e, "a fails", |s| matches!(s.phase, Phase::Failed(_)));
    play(&e, B);
    e.set_paused(true);
    wait(&e, "b waits", |s| playing(B)(s) && s.paused);
    std::thread::sleep(Duration::from_millis(200));
    // The moment between the two asks may have been heard, never the failed song.
    assert!(!told.log().contains(&format!("{A} sounds")));
    assert!(!told.log().contains(&format!("{B} heard")));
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

/// Serves `body` at any path, in ranges as googlevideo does; `/gone` is a 403, `/partly` is one past the first 30 %,
/// and at `/start` nothing past the first 2000 bytes arrives.
fn serve(body: Vec<u8>) -> String {
    serve_while(body, Arc::new(AtomicBool::new(true)))
}

/// While `up` is false, nothing past the first 30 % arrives.
fn serve_while(body: Vec<u8>, up: Arc<AtomicBool>) -> String {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", l.local_addr().unwrap());
    let body = Arc::new(body);
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let (body, up) = (body.clone(), up.clone());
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
                let (at, all) = (from.unwrap_or(0).min(body.len()), body.len());
                let partly = first.contains("/partly");
                if first.contains("/gone") || partly && at >= all * 3 / 10 {
                    let _ = s.write_all(
                        b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                    );
                    return;
                }
                let head = match from {
                    Some(_) => format!(
                        "206 Partial Content\r\nContent-Range: bytes {at}-{}/{all}",
                        all - 1
                    ),
                    None => "200 OK".into(),
                };
                let sent = match up.load(SeqCst) && !partly {
                    true if first.contains("/start") => 2000,
                    true => all,
                    false => all * 3 / 10,
                };
                if at >= sent && at < all {
                    return;
                }
                let _ = write!(
                    s,
                    "HTTP/1.1 {head}\r\nAccept-Ranges: bytes\r\nContent-Type: audio/webm\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                    all - at
                );
                let _ = s.write_all(&body[at..sent]);
            });
        }
    });
    base
}

fn mpv_engine(streams: Arc<Streams>) -> Engine {
    mpv_while(streams, Arc::new(AtomicBool::new(true)))
}

fn mpv_while(streams: Arc<Streams>, up: Arc<AtomicBool>) -> Engine {
    Engine::start(
        || MpvAudio::new(&dll(), &[("ao", "null")]).map_err(|e| e.0),
        streams,
        Arc::new(FakeRadio::default()),
        Arc::new(move || up.load(SeqCst)),
        nobody(),
        Arc::new(()),
    )
    .unwrap()
}

#[test]
fn f005_ac001_mpv_plays_a_stream_within_3_seconds_seeks_and_ends() {
    let base = serve(tone("long.webm", 30));
    let e = mpv_engine(Streams::with(&[(A, 200, Ok(&format!("{base}/a")))]));
    let t = Instant::now();
    play(&e, A);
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
            play(&e, id);
            wait(&e, id, playing(id));
        }
    }
    let s = wait(&e, "b moves", |s| s.position > 0.2);
    assert!(playing(B)(&s), "{s:?}");
}

#[test]
fn f005_ac004_the_queue_plays_on_in_mpv() {
    let base = serve(tone("queue.webm", 2));
    let (a, b) = (format!("{base}/a"), format!("{base}/b"));
    let e = mpv_engine(Streams::with(&[(A, 0, Ok(&a)), (B, 0, Ok(&b))]));
    play_all(&e, &[A, B]);
    wait(&e, "a", playing(A));
    wait(&e, "b by itself", playing(B));
    let s = wait(&e, "the end", |s| s.phase == Phase::Ended);
    assert_eq!(s.song.as_deref(), Some(B));
}

#[test]
fn f005_ac001_a_refused_link_fails_in_mpv_and_the_next_song_plays() {
    let base = serve(tone("gone.webm", 5));
    let (gone, good) = (format!("{base}/gone"), format!("{base}/b"));
    let streams = Streams::with(&[(A, 0, Ok(&gone)), (B, 0, Ok(&good))]);
    let e = mpv_engine(streams.clone());
    play(&e, A);
    wait(&e, "refused", |s| {
        matches!(s.phase, Phase::Failed(PlayError::Audio(_)))
    });
    let why = PlayError::Audio("HTTP error 403".into());
    assert_eq!(e.state().phase, Phase::Failed(why));
    let how: Vec<Forget> = streams
        .forgotten
        .lock()
        .unwrap()
        .iter()
        .map(|f| f.1)
        .collect();
    use Forget::{Refused, RefusedAgain};
    assert_eq!(how, [Refused, Refused, RefusedAgain, Refused]);
    play(&e, B);
    wait(&e, "b plays", playing(B));
}

/// The network goes 30 % into a 10 s song and comes back: the same song plays on from there to its end.
#[test]
fn f005_ac009_mpv_plays_on_after_a_cut_stream() {
    let up = Arc::new(AtomicBool::new(false));
    let base = serve_while(tone("cut.webm", 10), up.clone());
    let (a, b) = (format!("{base}/a"), format!("{base}/b"));
    let streams = Streams::with(&[(A, 0, Ok(&a)), (B, 0, Ok(&b))]);
    let e = mpv_while(streams, up.clone());
    play_all(&e, &[A, B]);
    wait(&e, "a plays", playing(A));
    let t = Instant::now();
    let s = wait(&e, "it waits", |s| s.phase == Phase::Waiting);
    eprintln!("cut noticed after {:?} at {}", t.elapsed(), s.position);
    assert_eq!(s.song.as_deref(), Some(A), "not skipped");
    assert!((2.0..4.0).contains(&s.position), "{s:?}");
    up.store(true, SeqCst);
    let on = wait(&e, "a plays on", playing(A));
    assert!((on.position - s.position).abs() < 0.5, "{on:?}");
    let last = wait(&e, "near a's end", |s| s.position > 9.0);
    assert_eq!(last.song.as_deref(), Some(A));
    wait(&e, "then b", playing(B));
}

#[test]
fn f005_ac009_mpv_cut_at_the_very_start_is_not_an_end() {
    let base = serve(tone("start.webm", 10));
    let (a, b) = (format!("{base}/start"), format!("{base}/b"));
    let e = mpv_engine(Streams::with(&[(A, 0, Ok(&a)), (B, 0, Ok(&b))]));
    play_all(&e, &[A, B]);
    let s = wait(&e, "it stops", |s| {
        !matches!(s.phase, Phase::Idle | Phase::Loading) || s.song.as_deref() == Some(B)
    });
    assert_eq!(s.phase, Phase::Reconnecting);
    assert_eq!(s.song.as_deref(), Some(A), "not skipped");
}

#[test]
fn f005_ac009_mpv_refused_in_the_middle_asks_for_another_link() {
    let base = serve(tone("partly.webm", 10));
    let streams = Streams::with(&[(A, 0, Ok(&format!("{base}/partly")))]);
    let e = mpv_engine(streams.clone());
    play_all(&e, &[A, B]);
    wait(&e, "a plays", playing(A));
    let s = wait(&e, "it stops", |s| s.phase != Phase::Playing);
    assert_eq!(s.phase, Phase::Reconnecting);
    let first = streams.forgotten.lock().unwrap().first().cloned();
    assert_eq!(first, Some((A.to_owned(), Forget::Refused)));
}

/// The song ends in mpv while the listener's Next is being done: its end is not the next song's.
#[test]
fn f005_ac004_mpv_an_old_songs_end_is_not_the_next_ones() {
    let base = serve(tone("late.webm", 2));
    let url = format!("{base}/a");
    let e = mpv_engine(Streams::with(&[
        (A, 0, Ok(&url)),
        (B, 300, Ok(&url)),
        ("c", 0, Ok(&url)),
    ]));
    play_all(&e, &[A, B, "c"]);
    wait(&e, "a plays", playing(A));
    e.edit(|q| {
        std::thread::sleep(Duration::from_secs(3));
        q.next();
    });
    let s = wait(&e, "the next plays", |s| {
        !playing(A)(s) && s.phase == Phase::Playing
    });
    assert_eq!(s.song.as_deref(), Some(B));
}

#[test]
fn f005_ac004_a_state_says_which_asks_it_already_answers() {
    let (e, _) = fake(&Streams::with(&[]));
    assert_eq!(e.state().heard, 0);
    let all = [
        e.edit(|q| q.start(vec![song(A), song(B)], 0, Source::default(), false)),
        e.set_paused(true),
        e.seek(3.0),
        e.next(),
        e.previous(),
    ];
    assert_eq!(all, [1, 2, 3, 4, 5]);
    // The lookups' own answers do not count, and a new song does not start the count again.
    wait(&e, "all asks heard", |s| s.heard == 5);
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(e.state().heard, 5);
    let n = e.edit(|q| {
        let key = q.upcoming()[0].key;
        q.remove(key);
    });
    let s = wait(&e, "the removal heard", |s| s.heard >= n);
    assert!(s.queue.removed().is_some());
}

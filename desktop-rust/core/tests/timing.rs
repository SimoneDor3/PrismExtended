//! Time to sound against YouTube itself, run by hand: `cargo test -p prism_core --test timing -- --ignored
//! --nocapture`. The engine as the app runs it, on the real audio device, muted (F-005 AC-001: under 3 s by the quick
//! request), then yt-dlp alone. S0.3's numbers are in product-desktop/build/mvp/S0.3-review.md.

use prism_core::player::engine::{Engine, MpvAudio, Phase};
use prism_core::player::queue::{Queue, Source};
use prism_core::stream::{Resolver, YtDlp};
use prism_core::ytm::client::{InnerTube, Locale};
use prism_core::ytm::model::Song;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

const SONGS: [&str; 5] = [
    "dQw4w9WgXcQ",
    "kJQP7kiw5Fk",
    "JGwWNGJdvx8",
    "fJ9rUzIMcZQ",
    "hTWKbfoikeg",
];

fn vendor(p: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../vendor")
        .join(p)
}

fn start(engine: &Engine, id: &str) {
    let song = Song::new(id.to_owned(), id.to_owned());
    engine.edit(|q| q.start(vec![song], 0, Source::default(), false));
}

/// Seconds from the ask to the sound.
fn to_sound(engine: &Engine, id: &str) -> Result<f64, String> {
    let t = Instant::now();
    start(engine, id);
    while t.elapsed() < Duration::from_secs(60) {
        let s = engine.state();
        match s.phase {
            Phase::Playing if s.song.as_deref() == Some(id) => {
                return Ok(t.elapsed().as_secs_f64());
            }
            Phase::Failed(e) if s.song.as_deref() == Some(id) => return Err(format!("{e:?}")),
            _ => std::thread::sleep(Duration::from_millis(5)),
        }
    }
    Err("no sound in 60 s".into())
}

fn engine(base: &str) -> Engine {
    let y = YtDlp {
        exe: vendor("yt-dlp/yt-dlp.exe"),
        qjs: vendor("qjs/qjs.exe"),
    };
    let streams = Arc::new(Resolver::with_base_url(Locale::new("en", "US"), y, base));
    Engine::start(
        || MpvAudio::new(&vendor("mpv/libmpv-2.dll"), &[("mute", "yes")]).map_err(|e| e.0),
        streams,
        Arc::new(InnerTube::new(None, Locale::new("en", "US"))),
        Arc::new(prism_core::net::online),
        prism_core::player::engine::nobody(),
        Arc::new(()),
    )
    .unwrap()
}

#[test]
#[ignore = "goes to YouTube; run by hand"]
fn time_to_sound() {
    let quick = engine(prism_core::stream::VISION_ORIGIN);
    for id in SONGS {
        println!("quick   {id} {:.2?}", to_sound(&quick, id));
    }
    // Looked up ahead, as the next song in a queue is.
    quick.edit(Queue::clear);
    println!("kept    {} {:.2?}", SONGS[0], to_sound(&quick, SONGS[0]));
}

#[test]
#[ignore = "goes to YouTube; run by hand"]
fn time_to_sound_by_yt_dlp() {
    // This PC answers the quick request with a 404, so every song goes to yt-dlp.
    let nobody = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}", nobody.local_addr().unwrap());
    std::thread::spawn(move || {
        for s in nobody.incoming().flatten() {
            use std::io::{Read, Write};
            let mut s = s;
            let _ = s.read(&mut [0; 4096]);
            let _ = s.write_all(
                b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
            );
        }
    });
    let slow = engine(&base);
    for id in &SONGS[..2] {
        println!("yt-dlp  {id} {:.2?}", to_sound(&slow, id));
    }
}

/// F-005 AC-005 on YouTube itself, without an account: one song, near its end, then its radio by itself.
#[test]
#[ignore = "goes to YouTube; run by hand"]
fn the_radio_follows_a_song() {
    let e = engine(prism_core::stream::VISION_ORIGIN);
    to_sound(&e, SONGS[0]).unwrap();
    let end = Instant::now() + Duration::from_secs(50);
    while e.state().queue.upcoming().is_empty() || e.state().duration.is_none() {
        assert!(Instant::now() < end, "no radio");
        std::thread::sleep(Duration::from_millis(50));
    }
    let s = e.state();
    for i in s.queue.upcoming() {
        let artist = i.song.artists.first().map_or("", |a| &a.name);
        println!("{} {} - {artist}", i.song.id, i.song.title);
    }
    e.seek(s.duration.unwrap() - 3.0);
    let next = s.queue.upcoming()[0].song.id.clone();
    loop {
        let s = e.state();
        if s.song.as_ref() == Some(&next) && s.phase == Phase::Playing && s.position > 1.0 {
            break println!("plays on with {next}");
        }
        let failed = matches!(s.phase, Phase::Failed(_));
        assert!(
            Instant::now() < end && !failed,
            "it stopped: {:?} {:?} at {}",
            s.song,
            s.phase,
            s.position
        );
        if s.phase == Phase::Reconnecting {
            println!("reconnecting {:?} at {}", s.song, s.position);
            std::thread::sleep(Duration::from_millis(400));
        }
        std::thread::sleep(Duration::from_millis(20));
    }
}

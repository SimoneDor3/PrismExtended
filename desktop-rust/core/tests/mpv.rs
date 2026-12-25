//! libmpv on Windows (plan S0.3): Opus decodes, the filters Sound needs load, two players run at once, mpv never
//! calls yt-dlp itself. Needs `scripts/fetch-deps.ps1`. Sound goes to `ao=null`, so CI needs no sound card.

use prism_core::player::mpv::{EndReason, Event, Mpv};
use std::path::PathBuf;
use std::sync::{Mutex, PoisonError};
use std::time::{Duration, Instant};

/// One second of a 440 Hz tone, made by ffmpeg inside mpv.
const TONE: &str = "av://lavfi:sine=frequency=440:duration=1";

fn dll() -> PathBuf {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../vendor/mpv/libmpv-2.dll");
    assert!(
        p.exists(),
        "{} is missing: run scripts/fetch-deps.ps1",
        p.display()
    );
    p
}

fn player(options: &[(&str, &str)]) -> Mpv {
    let mpv = Mpv::new(&dll(), &[[("ao", "null")].as_slice(), options].concat()).unwrap();
    mpv.log_from("warn").unwrap();
    mpv
}

/// Events until one matches `until`, with the warnings and errors seen on the way. Fails after 20 s.
/// (ffmpeg's own log is process-wide: mpv hands its lines to every player, so tests running alongside show up.)
fn run_until(mpv: &Mpv, until: impl Fn(&Event) -> bool) -> (Event, Vec<String>) {
    let (end, mut logs) = (Instant::now() + Duration::from_secs(20), Vec::new());
    while Instant::now() < end {
        match mpv.wait(0.5) {
            Some(Event::Log {
                level,
                prefix,
                text,
            }) => logs.push(format!("{level} [{prefix}] {text}")),
            Some(e) if until(&e) => return (e, logs),
            _ => {}
        }
    }
    panic!("timed out; log: {logs:#?}")
}

/// Held by the test that wants no errors in that log, and by the one that makes some.
static FFMPEG_LOG: Mutex<()> = Mutex::new(());

fn ended(e: &Event) -> bool {
    matches!(e, Event::EndFile { .. })
}

#[test]
fn an_opus_file_plays_to_the_end() {
    let _log = FFMPEG_LOG.lock().unwrap_or_else(PoisonError::into_inner);
    let file = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join("tone.opus");
    let _ = std::fs::remove_file(&file);
    {
        let enc = Mpv::new(
            &dll(),
            &[
                ("o", file.to_str().unwrap()),
                ("oac", "libopus"),
                ("oacopts", "b=96000"),
            ],
        )
        .unwrap();
        enc.command(&["loadfile", TONE]).unwrap();
        run_until(&enc, ended);
    } // dropping the encoder finishes the file
    assert!(
        std::fs::metadata(&file).unwrap().len() > 1000,
        "the encoder wrote a file"
    );

    let mpv = player(&[]);
    mpv.command(&["loadfile", file.to_str().unwrap()]).unwrap();
    run_until(&mpv, |e| *e == Event::FileLoaded);
    assert_eq!(mpv.get("audio-codec-name").as_deref(), Some("opus"));
    let length: f64 = mpv.get("duration").unwrap().parse().unwrap();
    assert!((length - 1.0).abs() < 0.1, "length {length}");
    let (end, logs) = run_until(&mpv, ended);
    assert_eq!(
        end,
        Event::EndFile {
            reason: EndReason::Eof,
            error: String::new()
        }
    );
    assert!(logs.iter().all(|l| !l.starts_with("error")), "{logs:#?}");
}

#[test]
fn the_sound_filters_load() {
    // Sound (S4.5): EQ, pitch/speed, skip silence, fades; all lavfi or mpv's own rubberband.
    let af = "lavfi=[equalizer=f=1000:t=q:w=1:g=3],rubberband=pitch-scale=1.05,\
              lavfi=[silenceremove=start_periods=1:start_threshold=-50dB],lavfi=[afade=t=in:d=0.2]";
    let mpv = player(&[("af", af)]);
    mpv.command(&["loadfile", TONE]).unwrap();
    let (end, logs) = run_until(&mpv, ended);
    assert_eq!(
        end,
        Event::EndFile {
            reason: EndReason::Eof,
            error: String::new()
        }
    );
    let filter = |l: &&String| {
        ["[af", "[lavfi", "[rubberband", "filter"]
            .iter()
            .any(|k| l.contains(k))
    };
    assert!(!logs.iter().any(|l| filter(&l)), "{logs:#?}");
    assert!(mpv.get("af").unwrap().contains("rubberband"));
}

#[test]
fn two_players_play_at_once() {
    // Crossfade (S4.5): mpv has no cross-file fade, so the next song starts in a second player.
    let (a, b) = (player(&[]), player(&[]));
    // Three seconds, so the first is still playing however slowly the second starts.
    a.command(&["loadfile", "av://lavfi:sine=frequency=440:duration=3"])
        .unwrap();
    run_until(&a, |e| *e == Event::PlaybackRestart);
    b.command(&["loadfile", TONE]).unwrap();
    run_until(&b, |e| *e == Event::PlaybackRestart);
    assert_eq!(a.get("pause").as_deref(), Some("no"));
    assert!(
        a.get("time-pos").is_some(),
        "the first still plays while the second starts"
    );
    for p in [&a, &b] {
        assert!(matches!(
            run_until(p, ended).0,
            Event::EndFile {
                reason: EndReason::Eof,
                ..
            }
        ));
    }
}

#[test]
fn mpv_never_starts_yt_dlp() {
    assert_eq!(player(&[]).get("ytdl").as_deref(), Some("no"));
}

#[test]
fn a_missing_file_ends_with_an_error() {
    let mpv = player(&[]);
    mpv.command(&["loadfile", r"C:\nowhere\missing.opus"])
        .unwrap();
    let (end, _) = run_until(&mpv, ended);
    assert!(
        matches!(end, Event::EndFile { reason: EndReason::Error, ref error } if !error.is_empty()),
        "{end:?}"
    );
}

/// A stream that turns out to be a playlist leads nowhere: not to a file or a Windows share, not to another server.
#[test]
fn a_playlist_leads_mpv_nowhere() {
    let _log = FFMPEG_LOG.lock().unwrap_or_else(PoisonError::into_inner);
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join("playlists");
    std::fs::create_dir_all(&dir).unwrap();
    let sound = dir.join("sound.ts");
    let _ = std::fs::remove_file(&sound);
    let enc = player(&[
        ("o", sound.to_str().unwrap()),
        ("of", "mpegts"),
        ("oac", "aac"),
    ]);
    enc.command(&["loadfile", "av://lavfi:sine=duration=1"])
        .unwrap();
    run_until(&enc, ended);
    drop(enc); // finishes the file

    let l = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
    l.set_nonblocking(true).unwrap();
    let lan = format!("http://{}/x", l.local_addr().unwrap());
    let file = format!("file:///{}", sound.to_str().unwrap().replace('\\', "/"));
    let hls =
        |to: &str| format!("#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n{to}\n#EXT-X-ENDLIST\n");
    for (name, text) in [
        ("file.m3u8", hls(&file)),
        ("lan.m3u8", hls(&format!("{lan}.ts"))),
        ("lan.m3u", format!("#EXTM3U\n{lan}.wav\n")),
        ("lan.edl", format!("# mpv EDL v0\n{lan}.wav\n")),
    ] {
        let list = dir.join(name);
        std::fs::write(&list, text).unwrap();
        let mpv = player(&[]);
        mpv.command(&["loadfile", list.to_str().unwrap()]).unwrap();
        // A playlist that mpv follows ends first as a redirect.
        let (e, _) = run_until(&mpv, |e| match e {
            Event::EndFile { reason, .. } => *reason != EndReason::Redirect,
            e => *e == Event::PlaybackRestart,
        });
        let refused = matches!(
            e,
            Event::EndFile {
                reason: EndReason::Error,
                ..
            }
        );
        assert!(refused, "{name}: {e:?}");
        assert!(l.accept().is_err(), "{name}: mpv went to another server");
    }
}

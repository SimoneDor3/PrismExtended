//! S0.3's measurement, run by hand (it goes to YouTube): `cargo test -p prism_core --test timing -- --ignored
//! --nocapture`. Time to a stream URL by the visionOS request (D-021's fast path, here through curl.exe until S2.1
//! ports it) and by yt-dlp with QuickJS-NG (D-018; Deno was measured too and dropped, see product-desktop/build/mvp/S0.3-review.md); then mpv's time from loadfile to the first audio
//! out, on the real audio device, muted.

use prism_core::player::mpv::{Event, Mpv};
use prism_core::stream::YtDlp;
use serde_json::{Value, json};
use std::path::PathBuf;
use std::process::Command;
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

/// InnerTube.visionOsPost (Android), anonymous.
fn vision(endpoint: &str, body: Value, visitor: Option<&str>) -> Value {
    let mut client = json!({"clientName": "VISIONOS", "clientVersion": "1.02", "clientScreen": "WATCH",
        "platform": "MOBILE", "deviceMake": "Apple", "deviceModel": "RealityDevice14,1", "osName": "visionOS",
        "osVersion": "25.6.0.23O471", "hl": "en", "gl": "US", "utcOffsetMinutes": 0});
    if let Some(v) = visitor {
        client["visitorData"] = v.into();
    }
    let mut payload = json!({"context": {"client": client}});
    payload
        .as_object_mut()
        .unwrap()
        .extend(body.as_object().unwrap().clone());
    let mut cmd = Command::new("curl.exe");
    cmd.args(["-s", "-X", "POST", &format!("https://www.youtube.com/youtubei/v1/{endpoint}?prettyPrint=false")])
        .args(["-H", "Content-Type: application/json", "-H", "X-Goog-Api-Format-Version: 2"])
        .args(["-H", "X-YouTube-Client-Name: 101", "-H", "X-YouTube-Client-Version: 1.02"])
        .args(["-A", "com.google.visionos.youtube/1.02(RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; US)"])
        .args(["--data-binary", &payload.to_string()]);
    if let Some(v) = visitor {
        cmd.args(["-H", &format!("X-Goog-Visitor-Id: {v}")]);
    }
    serde_json::from_slice(&cmd.output().unwrap().stdout).unwrap()
}

fn vision_url(id: &str, visitor: &str) -> Result<String, String> {
    let r = vision(
        "player",
        json!({"videoId": id, "contentCheckOk": true, "racyCheckOk": true}),
        Some(visitor),
    );
    r["streamingData"]["adaptiveFormats"]
        .as_array()
        .and_then(|f| {
            f.iter()
                .filter(|f| {
                    f["mimeType"]
                        .as_str()
                        .is_some_and(|m| m.starts_with("audio/"))
                })
                .max_by_key(|f| f["bitrate"].as_u64())
        })
        .and_then(|f| f["url"].as_str().map(str::to_owned))
        .ok_or_else(|| format!("{}", r["playabilityStatus"]))
}

/// Seconds from loadfile to the first audio out.
fn to_sound(url: &str) -> Result<f64, String> {
    let mpv = Mpv::new(&vendor("mpv/libmpv-2.dll"), &[("mute", "yes")]).unwrap();
    mpv.log_from("warn").unwrap();
    let (t, mut log) = (Instant::now(), String::new());
    mpv.command(&["loadfile", url]).unwrap();
    while t.elapsed() < Duration::from_secs(20) {
        match mpv.wait(0.5) {
            Some(Event::PlaybackRestart) => return Ok(t.elapsed().as_secs_f64()),
            Some(Event::Log { prefix, text, .. }) => log += &format!(" [{prefix}] {text}"),
            Some(Event::EndFile { error, .. }) => return Err(error + &log),
            _ => {}
        }
    }
    Err("no sound in 20 s".into())
}

fn row(path: &str, id: &str, resolve: Duration, url: Result<String, String>) {
    let r = resolve.as_secs_f64();
    match url.and_then(|u| to_sound(&u)) {
        Ok(s) => println!("| {path} | {id} | {r:.2} | {s:.2} | {:.2} |", r + s),
        Err(e) => println!("| {path} | {id} | {r:.2} | failed: {e} | |"),
    }
}

#[test]
#[ignore = "goes to YouTube; run by hand"]
fn time_to_sound() {
    println!("| path | song | URL s | load to sound s | total s |\n|---|---|---|---|---|");
    let visitor = vision("visitor_id", json!({}), None)["responseContext"]["visitorData"]
        .as_str()
        .unwrap()
        .to_owned();
    for id in SONGS {
        let t = Instant::now();
        let url = vision_url(id, &visitor);
        row("visionOS", id, t.elapsed(), url);
    }
    let y = YtDlp {
        exe: vendor("yt-dlp/yt-dlp.exe"),
        qjs: vendor("qjs/qjs.exe"),
    };
    for id in SONGS {
        let t = Instant::now();
        let url = y.audio_url(id);
        row("yt-dlp + QuickJS-NG", id, t.elapsed(), url);
    }
}

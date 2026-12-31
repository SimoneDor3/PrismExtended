//! Keeping yt-dlp current (plan S2.15, D-018, docs/adr/0001). No network: a server on this PC answers as GitHub, with
//! releases signed by a made-up key, and scripts stand in for yt-dlp.

use prism_core::stream::{Forget, Resolve, Resolver, StreamError, YtDlp};
use prism_core::updater::{UpdateError, Updater};
use prism_core::ytm::client::Locale;
use ring::signature::{RSA_PKCS1_SHA512, RsaKeyPair, RsaPublicKeyComponents};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{SystemTime, UNIX_EPOCH};

const ID: &str = "dQw4w9WgXcQ";
const OLD: &str = "2026.11.23";
const NEW: &str = "2026.12.12";
const LINK: &str = "https://rr9.googlevideo.com/videoplayback?expire=4102444800";
const PLAYS: &str = "echo https://rr9.googlevideo.com/videoplayback?expire=4102444800";
const FAILS: &str = "echo ERROR: gone 1>&2\r\nexit /b 1";

fn key() -> RsaKeyPair {
    RsaKeyPair::from_der(include_bytes!("fixtures/yt-dlp-update/made-up-key.der")).unwrap()
}

/// A yt-dlp that says it is `version`, takes Prism's options or not, and does `song` when asked for one.
fn tool(version: &str, takes_options: bool, song: &str) -> String {
    let code = if takes_options { 0 } else { 2 };
    format!(
        "@echo off\r\nif \"%~2\"==\"--version\" (\r\necho {version}\r\nexit /b 0\r\n)\r\n\
         echo %*| findstr /c:\"--list-impersonate\" >nul && exit /b {code}\r\n{song}\r\n"
    )
}

fn zip_of(files: &[(&str, &str)]) -> Vec<u8> {
    let mut zip = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
    for (name, text) in files {
        zip.start_file(*name, zip::write::SimpleFileOptions::default())
            .unwrap();
        zip.write_all(text.as_bytes()).unwrap();
    }
    zip.finish().unwrap().into_inner()
}

/// An OpenPGP signature as gpg makes it: one signed field (when), one unsigned (the key's id).
fn sign(data: &[u8]) -> Vec<u8> {
    let signed = [4, 0, 1, 10, 0, 6, 5, 2, 0x6a, 0, 0, 0];
    let message = [data, &signed, &[4, 0xff, 0, 0, 0, 12]].concat();
    let key = key();
    let mut number = vec![0; key.public().modulus_len()];
    let random = ring::rand::SystemRandom::new();
    key.sign(&RSA_PKCS1_SHA512, &random, &message, &mut number)
        .unwrap();
    let zeros = number.iter().take_while(|b| **b == 0).count();
    let number = &number[zeros..];
    let bits = number.len() as u16 * 8 - number[0].leading_zeros() as u16;
    let mut packet = signed.to_vec();
    packet.extend([0, 10, 9, 16, 1, 2, 3, 4, 5, 6, 7, 8, 0xab, 0xcd]);
    packet.extend(bits.to_be_bytes());
    packet.extend(number);
    let length = (packet.len() as u16).to_be_bytes();
    [&[0x89], &length[..], &packet].concat()
}

#[derive(Clone)]
enum Answer {
    Body(Vec<u8>),
    /// Says it is whole, and stops halfway.
    Cut(Vec<u8>),
    Redirect(String),
}

/// GitHub: what it answers for each path under the repository, and what it was asked for.
struct GitHub {
    base: String,
    pages: Arc<Mutex<HashMap<String, Answer>>>,
    asked: Arc<Mutex<Vec<String>>>,
}

fn github() -> GitHub {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let base = format!("http://{}/yt-dlp/yt-dlp", l.local_addr().unwrap());
    let pages = Arc::<Mutex<HashMap<String, Answer>>>::default();
    let asked = Arc::<Mutex<Vec<String>>>::default();
    let (from, seen) = (pages.clone(), asked.clone());
    std::thread::spawn(move || {
        for mut s in l.incoming().flatten() {
            let mut r = BufReader::new(s.try_clone().unwrap());
            let mut first = String::new();
            let _ = r.read_line(&mut first);
            let mut line = String::new();
            while r.read_line(&mut line).unwrap_or(0) > 2 {
                line.clear();
            }
            let Some(path) = first.split(' ').nth(1) else {
                continue;
            };
            let path = path.trim_start_matches("/yt-dlp/yt-dlp/").to_owned();
            seen.lock().unwrap().push(path.clone());
            let answer = from.lock().unwrap().get(&path).cloned();
            let mut say = |head: &str, length: usize, body: &[u8]| {
                let head = format!(
                    "HTTP/1.1 {head}\r\nContent-Length: {length}\r\nConnection: close\r\n\r\n"
                );
                let _ = s
                    .write_all(head.as_bytes())
                    .and_then(|()| s.write_all(body));
            };
            match answer {
                None => say("404 X", 0, b""),
                Some(Answer::Redirect(to)) => say(&format!("302 X\r\nLocation: {to}"), 0, b""),
                Some(Answer::Body(b)) => say("200 X", b.len(), &b),
                Some(Answer::Cut(b)) => say("200 X", b.len(), &b[..b.len() / 2]),
            }
        }
    });
    GitHub { base, pages, asked }
}

impl GitHub {
    fn set(&self, path: &str, answer: Answer) {
        self.pages.lock().unwrap().insert(path.into(), answer);
    }

    /// Makes `version` the latest release, its yt-dlp being `script`.
    fn release(&self, version: &str, script: &str) {
        let zip = zip_of(&[("yt-dlp.cmd", script), ("_internal/base.txt", "x")]);
        let hash = Sha256::digest(&zip);
        let hash: String = hash.iter().map(|b| format!("{b:02x}")).collect();
        let sums = format!("{}  yt-dlp.exe\n{hash}  yt-dlp_win.zip\n", "0".repeat(64)).into_bytes();
        let at = |name: &str| format!("releases/download/{version}/{name}");
        self.set(&at("SHA2-256SUMS.sig"), Answer::Body(sign(&sums)));
        self.set(&at("SHA2-256SUMS"), Answer::Body(sums));
        // As GitHub does, from another address.
        let stored = format!("stored/{version}");
        let to = format!("{}/{stored}", self.base);
        self.set(&at("yt-dlp_win.zip"), Answer::Redirect(to));
        self.set(&stored, Answer::Body(zip));
        let page = format!("{}/releases/tag/{version}", self.base);
        self.set("releases/latest", Answer::Redirect(page));
    }

    fn asked(&self, path: &str) -> usize {
        let asked = self.asked.lock().unwrap();
        asked.iter().filter(|p| p.starts_with(path)).count()
    }
}

/// A folder with the yt-dlp that came with Prism, and the place for updates.
struct Pc {
    bundled: YtDlp,
    updates: PathBuf,
}

fn pc(name: &str, bundled: &str) -> Pc {
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join(format!("updater-{name}"));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(dir.join("vendor")).unwrap();
    let exe = dir.join("vendor/yt-dlp.cmd");
    std::fs::write(&exe, bundled).unwrap();
    Pc {
        bundled: YtDlp {
            exe,
            qjs: "qjs.exe".into(),
        },
        updates: dir.join("yt-dlp"),
    }
}

impl Pc {
    /// Prism as it starts anew.
    fn updater(&self, hub: &GitHub) -> Arc<Updater> {
        let key = RsaPublicKeyComponents::<Vec<u8>>::from(key().public()).n;
        Arc::new(Updater::with_source(
            self.bundled.clone(),
            self.updates.clone(),
            &hub.base,
            &key,
        ))
    }

    fn exe(&self, version: &str) -> PathBuf {
        self.updates.join(version).join("yt-dlp.cmd")
    }
}

async fn uses(u: &Updater, exe: &Path) {
    assert_eq!(u.current().await.exe, exe);
}

#[tokio::test]
async fn d018_a_newer_signed_release_takes_over_and_stays() {
    let (hub, pc) = (github(), pc("newer", &tool(OLD, true, FAILS)));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let u = pc.updater(&hub);
    uses(&u, &pc.bundled.exe).await;
    assert_eq!(u.check().await, Ok(Some(NEW.into())));
    uses(&u, &pc.exe(NEW)).await;
    assert!(pc.updates.join(NEW).join("_internal/base.txt").is_file());
    assert!(
        pc.bundled.exe.is_file(),
        "the one that came with Prism stays"
    );
    // Once; and the next start uses it too.
    assert_eq!(u.check().await, Ok(None));
    assert_eq!(hub.asked("stored"), 1);
    uses(&pc.updater(&hub), &pc.exe(NEW)).await;
}

#[tokio::test]
async fn d018_an_older_release_is_left_alone() {
    let (hub, pc) = (github(), pc("older", &tool(NEW, true, PLAYS)));
    hub.release(OLD, &tool(OLD, true, PLAYS));
    let u = pc.updater(&hub);
    assert_eq!(u.check().await, Ok(None));
    assert_eq!(hub.asked("releases/download"), 0);
    uses(&u, &pc.bundled.exe).await;
}

#[tokio::test]
async fn d018_a_newer_prism_brings_a_newer_yt_dlp_than_the_update() {
    let (hub, old) = (github(), pc("newer-prism", &tool(OLD, true, FAILS)));
    hub.release("2026.12.06", &tool("2026.12.06", true, PLAYS));
    old.updater(&hub).check().await.unwrap();
    std::fs::write(&old.bundled.exe, tool(NEW, true, PLAYS)).unwrap();
    uses(&old.updater(&hub), &old.bundled.exe).await;
}

#[tokio::test]
async fn d018_a_bad_signature_installs_nothing() {
    let (hub, pc) = (github(), pc("signature", &tool(OLD, true, PLAYS)));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let sig = format!("releases/download/{NEW}/SHA2-256SUMS.sig");
    let of_others = include_bytes!("fixtures/yt-dlp-update/SHA2-256SUMS.sig").to_vec();
    for (name, bad) in [
        ("another text's", sign(b"something else")),
        ("another key's", of_others),
        ("none", Vec::new()),
    ] {
        hub.set(&sig, Answer::Body(bad));
        let u = pc.updater(&hub);
        assert_eq!(u.check().await, Err(UpdateError::Signature), "{name}");
        uses(&u, &pc.bundled.exe).await;
    }
    assert_eq!(hub.asked("stored"), 0, "nothing more is downloaded");
    assert!(!pc.updates.join(NEW).exists());
}

#[tokio::test]
async fn d018_a_bad_checksum_installs_nothing() {
    let (hub, pc) = (github(), pc("checksum", &tool(OLD, true, PLAYS)));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let other = zip_of(&[("yt-dlp.cmd", &tool(NEW, true, "echo changed"))]);
    hub.set(&format!("stored/{NEW}"), Answer::Body(other));
    let u = pc.updater(&hub);
    assert_eq!(u.check().await, Err(UpdateError::Checksum));
    uses(&u, &pc.bundled.exe).await;
    assert!(!pc.updates.join(NEW).exists());
}

#[tokio::test]
async fn d018_a_cut_download_installs_nothing_and_is_tried_again() {
    let (hub, pc) = (github(), pc("cut", &tool(OLD, true, PLAYS)));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let stored = format!("stored/{NEW}");
    let Answer::Body(whole) = hub.pages.lock().unwrap()[&stored].clone() else {
        unreachable!()
    };
    hub.set(&stored, Answer::Cut(whole.clone()));
    let u = pc.updater(&hub);
    assert_eq!(u.check().await, Err(UpdateError::Network));
    uses(&u, &pc.bundled.exe).await;
    // What a Prism closed midway leaves is not used either.
    std::fs::create_dir_all(pc.updates.join(NEW)).unwrap();
    std::fs::write(pc.exe(NEW), "half").unwrap();
    uses(&u, &pc.bundled.exe).await;
    hub.set(&stored, Answer::Body(whole));
    pc.updater(&hub).daily().await;
    uses(&pc.updater(&hub), &pc.exe(NEW)).await;
}

#[tokio::test]
async fn d018_a_release_that_fails_its_try_is_rolled_back() {
    for (name, script) in [
        ("does-not-run", "@exit /b 1".to_owned()),
        // An old release passed off as a new one: its signature holds.
        ("says-another", tool(OLD, true, PLAYS)),
        ("options", tool(NEW, false, PLAYS)),
    ] {
        let (hub, pc) = (github(), pc(name, &tool("2026.10.26", true, FAILS)));
        hub.release("2026.11.01", &tool("2026.11.01", true, PLAYS));
        let u = pc.updater(&hub);
        u.check().await.unwrap();
        hub.release(NEW, &script);
        let got = u.check().await;
        assert!(
            matches!(got, Err(UpdateError::SelfTest(_))),
            "{name}: {got:?}"
        );
        uses(&u, &pc.exe("2026.11.01")).await;
        assert!(!pc.updates.join(NEW).exists(), "{name}");
        // It is not downloaded again and again.
        assert_eq!(u.check().await, Ok(None));
        assert_eq!(hub.asked(&format!("stored/{NEW}")), 1);
    }
}

#[tokio::test]
async fn d018_an_update_that_no_longer_runs_gives_way_to_the_one_before() {
    let (hub, pc) = (github(), pc("broken-later", &tool(OLD, true, FAILS)));
    let u = pc.updater(&hub);
    std::fs::create_dir_all(pc.updates.join("2026.11.30/_internal")).unwrap();
    for v in ["2026.12.01", "2026.12.06", NEW] {
        hub.release(v, &tool(v, true, PLAYS));
        u.check().await.unwrap();
    }
    assert!(!pc.updates.join("2026.12.01").exists(), "two are kept");
    assert!(!pc.updates.join("2026.11.30").exists(), "nor a cut one");
    std::fs::write(pc.exe(NEW), "@exit /b 1").unwrap();
    hub.pages.lock().unwrap().clear();
    assert_eq!(u.check().await, Err(UpdateError::Answer));
    uses(&u, &pc.exe("2026.12.06")).await;
    // Gone altogether, as when a virus scanner takes it.
    std::fs::remove_file(pc.exe("2026.12.06")).unwrap();
    uses(&u, &pc.bundled.exe).await;
}

#[tokio::test]
async fn d018_offline_nothing_changes_and_the_next_start_asks_again() {
    let (hub, pc) = (github(), pc("offline", &tool(OLD, true, FAILS)));
    let free = TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap();
    let nobody = GitHub {
        base: format!("http://{free}"),
        pages: Arc::default(),
        asked: Arc::default(),
    };
    let u = pc.updater(&nobody);
    assert_eq!(u.check().await, Err(UpdateError::Network));
    u.daily().await;
    uses(&u, &pc.bundled.exe).await;
    hub.release(NEW, &tool(NEW, true, PLAYS));
    pc.updater(&hub).daily().await;
    uses(&pc.updater(&hub), &pc.exe(NEW)).await;
}

#[tokio::test]
async fn d018_github_is_asked_once_a_day() {
    let (hub, pc) = (github(), pc("daily", &tool(NEW, true, PLAYS)));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    pc.updater(&hub).daily().await;
    pc.updater(&hub).daily().await;
    assert_eq!(hub.asked("releases/latest"), 1);
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap();
    let hours = |h: u64| 3_600_000 * h;
    for (at, asked) in [
        (now.as_millis() as u64 - hours(23), 1),
        (now.as_millis() as u64 - hours(25), 2),
        // Written while the PC's clock was wrong.
        (now.as_millis() as u64 + hours(48), 3),
    ] {
        std::fs::write(pc.updates.join("checked"), at.to_string()).unwrap();
        pc.updater(&hub).daily().await;
        assert_eq!(hub.asked("releases/latest"), asked);
    }
}

#[tokio::test]
async fn d018_only_githubs_own_addresses_are_followed() {
    let (hub, elsewhere) = (github(), github());
    let pc = pc("elsewhere", &tool(OLD, true, PLAYS));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let zip = format!("releases/download/{NEW}/yt-dlp_win.zip");
    for to in [
        format!("{}/stored/{NEW}", elsewhere.base),
        "http://release-assets.githubusercontent.com/x".into(),
        "https://release-assets.githubusercontent.com.evil.example/x".into(),
        "file:///C:/x.zip".into(),
        format!("{}/{zip}", hub.base), // to itself, for ever
    ] {
        hub.set(&zip, Answer::Redirect(to.clone()));
        let got = pc.updater(&hub).check().await;
        assert_eq!(got, Err(UpdateError::Answer), "{to}");
    }
    assert_eq!(elsewhere.asked(""), 0);
    for page in [
        "releases/tag/..%2F..%2Fx",
        "releases/tag/nightly",
        "releases",
    ] {
        let to = format!("{}/{page}", hub.base);
        hub.set("releases/latest", Answer::Redirect(to));
        let got = pc.updater(&hub).check().await;
        assert_eq!(got, Err(UpdateError::Answer), "{page}");
    }
}

/// YouTube with no plain answer for any song.
fn resolver(pc: &Pc, u: &Arc<Updater>, youtube: &GitHub) -> Resolver {
    let locale = Locale::new("en", "US");
    Resolver::with_base_url(locale, pc.bundled.clone(), &youtube.base).updated_by(u.clone())
}

#[tokio::test]
async fn d018_a_song_yt_dlp_cannot_get_plays_after_the_update() {
    let (hub, youtube) = (github(), github());
    let pc = pc("song", &tool(OLD, true, FAILS));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let u = pc.updater(&hub);
    let r = resolver(&pc, &u, &youtube);
    let got = r.resolve(ID).await.unwrap();
    assert_eq!((got.url.as_str(), got.updated), (LINK, true));
    // Kept, its link is no news; and the next song goes to the new one at once.
    assert!(!r.resolve(ID).await.unwrap().updated);
    let next = r.resolve("kJQP7kiw5Fk").await.unwrap();
    assert_eq!((next.url.as_str(), next.updated), (LINK, false));
    assert_eq!(hub.asked("releases/latest"), 1);
}

/// The next song is looked up ahead; its turn comes while it waits for the update.
#[tokio::test]
async fn d018_a_song_looked_up_ahead_says_so_only_to_who_waited() {
    let (hub, youtube) = (github(), github());
    let pc = pc("ahead", &tool(OLD, true, FAILS));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let u = pc.updater(&hub);
    let r = resolver(&pc, &u, &youtube);
    let (_, turn) = tokio::join!(r.resolve(ID), r.resolve(ID));
    assert!(turn.unwrap().updated);
    assert!(!r.resolve(ID).await.unwrap().updated);
}

#[tokio::test]
async fn d018_going_back_to_an_older_one_is_not_called_an_update() {
    let (hub, youtube) = (github(), github());
    let pc = pc("back", &tool(OLD, true, PLAYS));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    pc.updater(&hub).check().await.unwrap();
    std::fs::write(pc.exe(NEW), "@exit /b 1").unwrap();
    hub.pages.lock().unwrap().clear();
    let r = resolver(&pc, &pc.updater(&hub), &youtube);
    let got = r.resolve(ID).await.unwrap();
    assert_eq!((got.url.as_str(), got.updated), (LINK, false));
}

#[tokio::test]
async fn d018_a_song_refused_again_asks_yt_dlp_once() {
    let (hub, youtube) = (github(), github());
    let song = format!("echo run>>\"%~dp0runs.txt\"\r\n{FAILS}");
    let pc = pc("refused-again", &tool(NEW, true, &song));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let r = resolver(&pc, &pc.updater(&hub), &youtube);
    r.forget(ID, Forget::RefusedAgain);
    assert!(matches!(r.resolve(ID).await, Err(StreamError::YtDlp(_))));
    let runs = std::fs::read_to_string(pc.bundled.exe.with_file_name("runs.txt")).unwrap();
    assert_eq!(runs.lines().count(), 1);
}

#[tokio::test]
async fn d018_with_nothing_newer_a_song_fails_and_github_is_asked_once() {
    let (hub, youtube) = (github(), github());
    let pc = pc("song-fails", &tool(NEW, true, FAILS));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let r = resolver(&pc, &pc.updater(&hub), &youtube);
    for id in [ID, "kJQP7kiw5Fk"] {
        let got = r.resolve(id).await;
        assert!(
            matches!(&got, Err(StreamError::YtDlp(m)) if m.trim() == "ERROR: gone"),
            "{got:?}"
        );
    }
    assert_eq!(hub.asked("releases/latest"), 1);
}

#[tokio::test]
async fn d018_a_song_passed_over_leaves_the_update_going() {
    let (hub, youtube) = (github(), github());
    let pc = pc("passed-over", &tool(OLD, true, FAILS));
    hub.release(NEW, &tool(NEW, true, PLAYS));
    let u = pc.updater(&hub);
    let r = Arc::new(resolver(&pc, &u, &youtube));
    let song = tokio::spawn(async move { r.resolve(ID).await });
    while hub.asked("releases/latest") == 0 {
        tokio::time::sleep(std::time::Duration::from_millis(5)).await;
    }
    song.abort();
    // Waits for the one under way.
    assert_eq!(u.check().await, Ok(None));
    uses(&u, &pc.exe(NEW)).await;
}

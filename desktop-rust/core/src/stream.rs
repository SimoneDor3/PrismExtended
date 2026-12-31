//! Finding a song's audio stream (D-021), a port of the parts of Android's `StreamResolver.kt` the PC needs: one
//! request as YouTube's visionOS app first, yt-dlp for the songs that has no plain answer for. Links are kept until
//! they expire, so the next song can be looked up ahead.

use crate::updater::Updater;
use crate::ytm::client::{Locale, base_allowed, read_body};
use crate::ytm::{YtError, json, read::read_json};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::ffi::OsString;
use std::fmt;
use std::future::Future;
use std::path::PathBuf;
use std::pin::Pin;
use std::process::Stdio;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::io::{AsyncRead, AsyncReadExt};

/// Where the visionOS app asks (`InnerTube.kt`, `visionOsPost`).
pub const VISION_ORIGIN: &str = "https://www.youtube.com";
/// `InnerTube.VISIONOS_VERSION`: newer NewPipe releases have the current one if YouTube stops answering it.
const VISION_VERSION: &str = "1.02";
/// The quick request answers in about 0.2 s; past this, yt-dlp is asked.
const VISION_LIMIT: Duration = Duration::from_secs(8);
/// yt-dlp took 7 to 12 s in S0.3's measurements.
const YT_DLP_LIMIT: Duration = Duration::from_secs(45);
/// For what it answers by itself, in under a second; more on a slow PC, or while a virus scanner reads it first.
const YT_DLP_TRY: Duration = Duration::from_secs(30);
/// yt-dlp's output kept, each of stdout and stderr: a link is about 1 KB.
const YT_DLP_OUTPUT: u64 = 64 * 1024;
/// How long the quick request is left alone after a bot check (`BLOCK_BACKOFF_MS`).
const BOT_BACKOFF: Duration = Duration::from_secs(30 * 60);
/// A link is dropped this long before YouTube says it ends.
const EXPIRY_MARGIN_MS: u64 = 10 * 60_000;

/// A YouTube video id: 11 of `[A-Za-z0-9_-]`. Checked before an id reaches another process.
pub fn is_video_id(id: &str) -> bool {
    id.len() == 11
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// An `https://` URL on YouTube's stream servers (`*.googlevideo.com`), the only place mpv is sent to. The server's
/// name has only a name's characters, so that mpv can't read another one in it (`https://a.googlevideo.com:x@other/`).
pub fn is_stream_url(url: &str) -> bool {
    url.strip_prefix("https://")
        .and_then(|rest| rest.split('/').next())
        .is_some_and(|host| {
            host.ends_with(".googlevideo.com")
                && host
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'.')
        })
}

#[derive(Debug, Clone)]
pub struct YtDlp {
    pub exe: PathBuf,
    /// QuickJS-NG, which yt-dlp solves YouTube's challenges with (D-018; S0.3 found Deno's answers refused).
    pub qjs: PathBuf,
}

impl YtDlp {
    /// What every run is told: no user config, no fetched scripts (the release bundles its solver), and only the given
    /// runtime.
    fn options(&self) -> Vec<OsString> {
        let mut runtime = OsString::from("quickjs:");
        runtime.push(&self.qjs);
        let mut a: Vec<OsString> = [
            "--ignore-config",
            "--no-playlist",
            "--no-warnings",
            "--no-remote-components",
            "--no-plugin-dirs",
            "--no-js-runtimes",
        ]
        .map(OsString::from)
        .into();
        a.extend([OsString::from("--js-runtimes"), runtime]);
        a
    }

    /// The arguments for `id`'s best audio URL, the id after `--` (it may start with `-`).
    pub fn args(&self, id: &str) -> Vec<OsString> {
        let mut a = self.options();
        a.extend(["-f", "bestaudio", "--get-url", "--", id].map(OsString::from));
        a
    }

    /// `id`'s audio stream URL, found within `limit`. Dropping the future ends yt-dlp.
    pub async fn audio_url(&self, id: &str, limit: Duration) -> Result<String, StreamError> {
        if !is_video_id(id) {
            return Err(StreamError::NotAnId);
        }
        let out = self.run(self.args(id), limit).await?;
        match out.lines().next() {
            Some(url) if is_stream_url(url) => Ok(url.to_owned()),
            _ => Err(StreamError::YtDlp("yt-dlp failed".into())),
        }
    }

    /// Its version, as it says it.
    pub(crate) async fn version(&self) -> Result<String, StreamError> {
        let args = ["--ignore-config", "--version"].map(OsString::from);
        let out = self.run(args.into(), YT_DLP_TRY).await?;
        Ok(out.trim().to_owned())
    }

    /// Whether it knows every option of [YtDlp::args], without the network (`--version` doesn't look at the others).
    pub(crate) async fn takes_our_options(&self) -> Result<(), StreamError> {
        let mut args = self.options();
        args.extend(
            ["-f", "bestaudio", "--get-url", "--list-impersonate-targets"].map(OsString::from),
        );
        self.run(args, YT_DLP_TRY).await.map(drop)
    }

    /// What it writes when it goes well, within `limit`; its last line of complaint when not.
    async fn run(&self, args: Vec<OsString>, limit: Duration) -> Result<String, StreamError> {
        let mut cmd = tokio::process::Command::new(&self.exe);
        cmd.args(args)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .kill_on_drop(true);
        // yt-dlp is Python: these would load other code into it.
        for (name, _) in std::env::vars_os() {
            if name.to_string_lossy().to_uppercase().starts_with("PYTHON") {
                cmd.env_remove(name);
            }
        }
        #[cfg(windows)]
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
        let failed = |e: std::io::Error| StreamError::YtDlp(format!("{}: {e}", self.exe.display()));
        let mut child = cmd.spawn().map_err(failed)?;
        let (out, err) = (child.stdout.take(), child.stderr.take());
        let run = async {
            let (out, err) = tokio::join!(head(out), head(err));
            (child.wait().await, out, err)
        };
        let Ok((status, out, err)) = tokio::time::timeout(limit, run).await else {
            return Err(StreamError::YtDlp("yt-dlp took too long".into()));
        };
        if status.map_err(failed)?.success() {
            return Ok(out);
        }
        Err(StreamError::YtDlp(
            err.lines().last().unwrap_or("yt-dlp failed").to_owned(),
        ))
    }
}

/// The first [YT_DLP_OUTPUT] bytes of `pipe`, which is closed then.
async fn head(pipe: Option<impl AsyncRead + Unpin>) -> String {
    let mut buf = Vec::new();
    if let Some(p) = pipe {
        // What came before a broken pipe still says why.
        let _ = p.take(YT_DLP_OUTPUT).read_to_end(&mut buf).await;
    }
    String::from_utf8_lossy(&buf).into_owned()
}

/// A song's audio, ready to play until [Stream::expires_at_ms].
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Stream {
    pub url: String,
    pub expires_at_ms: u64,
    /// yt-dlp had to be updated to find it.
    pub updated: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum StreamError {
    NotAnId,
    /// YouTube could not be reached at all.
    Offline,
    /// On air now: only its last seconds exist as a file.
    Live,
    /// Neither way had a link; yt-dlp's last line.
    YtDlp(String),
}

impl fmt::Display for StreamError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            StreamError::NotAnId => write!(f, "not a video id"),
            StreamError::Offline => write!(f, "YouTube could not be reached"),
            StreamError::Live => write!(f, "a live stream"),
            StreamError::YtDlp(e) => write!(f, "{e}"),
        }
    }
}

impl std::error::Error for StreamError {}

pub type Resolving<'a> = Pin<Box<dyn Future<Output = Result<Stream, StreamError>> + Send + 'a>>;

/// Where the player gets a song's stream.
pub trait Resolve: Send + Sync {
    fn resolve<'a>(&'a self, id: &'a str) -> Resolving<'a>;
    /// `id`'s link did not play: the next [Resolve::resolve] asks again.
    fn forget(&self, id: &str, why: Forget);
}

/// Why a link is not used again.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Forget {
    /// It may have ended, or the connection failed.
    Stale,
    /// YouTube's server said no. It does so to every link of some visitor ids (2026-12-25: about one new id in four,
    /// past the first 512 KB of a song), so the next link is asked for with a new one.
    Refused,
    /// Again: yt-dlp is asked first.
    RefusedAgain,
}

/// What the quick request came to.
enum Direct {
    Plain(Stream),
    /// Nothing to play as it is: yt-dlp's turn.
    No,
}

/// One song's link. Held while it is looked up, so a song asked for twice is looked up once.
type Slot = Arc<tokio::sync::Mutex<Option<Stream>>>;

pub struct Resolver {
    http: reqwest::Client,
    base_url: String,
    locale: Locale,
    yt_dlp: YtDlp,
    updater: Option<Arc<Updater>>,
    /// The visitor id the quick requests go out with, asked for once and again after a bot check.
    visitor: tokio::sync::Mutex<Option<String>>,
    direct_off_until: Mutex<Option<Instant>>,
    // ponytail: never emptied; about 1 KB a song, for as long as the app runs.
    links: Mutex<HashMap<String, Slot>>,
    /// Songs whose next link comes from yt-dlp, if it has one.
    other_way: Mutex<HashSet<String>>,
}

impl Resolver {
    pub fn new(locale: Locale, yt_dlp: YtDlp) -> Resolver {
        Resolver::with_base_url(locale, yt_dlp, VISION_ORIGIN)
    }

    /// The quick request goes to `base_url`: https, or http on this PC (the tests' servers).
    pub fn with_base_url(locale: Locale, yt_dlp: YtDlp, base_url: &str) -> Resolver {
        assert!(base_allowed(base_url), "{base_url} is not https");
        Resolver {
            http: reqwest::Client::builder()
                .timeout(VISION_LIMIT)
                .build()
                .expect("the HTTP client builds"),
            base_url: base_url.trim_end_matches('/').to_owned(),
            locale,
            yt_dlp,
            updater: None,
            visitor: tokio::sync::Mutex::default(),
            direct_off_until: Mutex::default(),
            links: Mutex::default(),
            other_way: Mutex::default(),
        }
    }

    /// yt-dlp is the one `updater` has, which is asked for a newer one when a song fails.
    pub fn updated_by(self, updater: Arc<Updater>) -> Resolver {
        Resolver {
            updater: Some(updater),
            ..self
        }
    }

    async fn by_yt_dlp(&self, id: &str) -> Result<Stream, StreamError> {
        let stream = |url: String, updated| Stream {
            expires_at_ms: expiry_of(&url),
            url,
            updated,
        };
        let Some(updater) = &self.updater else {
            let url = self.yt_dlp.audio_url(id, YT_DLP_LIMIT).await?;
            return Ok(stream(url, false));
        };
        let tool = updater.current().await;
        let failed = match tool.audio_url(id, YT_DLP_LIMIT).await {
            Ok(url) => return Ok(stream(url, false)),
            Err(e) => e,
        };
        let Some((other, newer)) = updater.after_failure(&tool).await else {
            return Err(failed);
        };
        let url = other.audio_url(id, YT_DLP_LIMIT).await?;
        Ok(stream(url, newer))
    }

    fn slot(&self, id: &str) -> Slot {
        let mut links = self.links.lock().unwrap_or_else(PoisonError::into_inner);
        links.entry(id.to_owned()).or_default().clone()
    }

    async fn find(&self, id: &str) -> Result<Stream, StreamError> {
        if !is_video_id(id) {
            return Err(StreamError::NotAnId);
        }
        let slot = self.slot(id);
        // That yt-dlp was updated is news to who waited for it, not to who uses the link later.
        let (mut kept, waited) = match slot.try_lock() {
            Ok(kept) => (kept, false),
            Err(_) => (slot.lock().await, true),
        };
        if let Some(s) = kept.as_ref().filter(|s| s.expires_at_ms > now_ms()) {
            return Ok(Stream {
                updated: s.updated && waited,
                ..s.clone()
            });
        }
        let other_way = self
            .other_way
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .remove(id);
        let other = match other_way {
            true => Some(self.by_yt_dlp(id).await),
            false => None,
        };
        let found = match other {
            Some(Ok(s)) => s,
            other => match (self.direct(id).await?, other) {
                (Direct::Plain(s), _) => s,
                // Not a second time: it may have waited a minute for an update.
                (Direct::No, Some(failed)) => failed?,
                (Direct::No, None) => self.by_yt_dlp(id).await?,
            },
        };
        *kept = Some(found.clone());
        Ok(found)
    }

    /// `StreamResolver.directFormats`: one player request as YouTube's visionOS app.
    async fn direct(&self, id: &str) -> Result<Direct, StreamError> {
        let off = |s: &Resolver| {
            *s.direct_off_until
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
        };
        if off(self).is_some_and(|until| Instant::now() < until) {
            return Ok(Direct::No);
        }
        let mut res = match self.player(id).await {
            Ok(res) => res,
            Err(YtError::Network) => return Err(StreamError::Offline),
            Err(_) => return Ok(Direct::No),
        };
        if bot_check(&res) {
            // One fresh visitor id and one more try.
            *self.visitor.lock().await = None;
            match self.player(id).await {
                Ok(again) => res = again,
                Err(_) => return Ok(Direct::No),
            }
            if bot_check(&res) {
                *self
                    .direct_off_until
                    .lock()
                    .unwrap_or_else(PoisonError::into_inner) = Some(Instant::now() + BOT_BACKOFF);
            }
        }
        plain_stream(&res, now_ms())
    }

    async fn player(&self, id: &str) -> Result<Value, YtError> {
        let visitor = {
            let mut kept = self.visitor.lock().await;
            match kept.as_ref() {
                Some(v) => v.clone(),
                None => {
                    let res = self.post("visitor_id", json!({}), None).await?;
                    let v = json::str_at(Some(&res), &["responseContext", "visitorData"])
                        .ok_or(YtError::Json)?;
                    kept.insert(v).clone()
                }
            }
        };
        let body = json!({"videoId": id, "contentCheckOk": true, "racyCheckOk": true});
        self.post("player", body, Some(&visitor)).await
    }

    /// `InnerTube.visionOsPost`: anonymous, whoever is signed in.
    async fn post(
        &self,
        endpoint: &str,
        mut body: Value,
        visitor: Option<&str>,
    ) -> Result<Value, YtError> {
        let gl = &self.locale.gl;
        let mut client = json!({
            "clientName": "VISIONOS", "clientVersion": VISION_VERSION, "clientScreen": "WATCH",
            "platform": "MOBILE", "deviceMake": "Apple", "deviceModel": "RealityDevice14,1",
            "osName": "visionOS", "osVersion": "25.6.0.23O471", "hl": self.locale.hl, "gl": gl,
            "utcOffsetMinutes": 0,
        });
        if let Some(v) = visitor {
            client["visitorData"] = v.into();
        }
        body["context"] = json!({ "client": client });
        let mut req = self
            .http
            .post(format!(
                "{}/youtubei/v1/{endpoint}?prettyPrint=false",
                self.base_url
            ))
            .header("Content-Type", "application/json; charset=utf-8")
            .header("User-Agent", format!("com.google.visionos.youtube/{VISION_VERSION}(RealityDevice14,1; U; CPU visionOS 25_6_0 like Mac OS X; {gl})"))
            .header("X-Goog-Api-Format-Version", "2")
            .header("X-YouTube-Client-Name", "101")
            .header("X-YouTube-Client-Version", VISION_VERSION);
        if let Some(v) = visitor {
            req = req.header("X-Goog-Visitor-Id", v);
        }
        // Only a refused connection means offline: a slow answer still leaves yt-dlp to try.
        let answer = req.body(body.to_string()).send().await.map_err(|e| {
            if e.is_connect() {
                YtError::Network
            } else {
                YtError::Json
            }
        })?;
        let status = answer.status().as_u16();
        if !answer.status().is_success() {
            return Err(YtError::Http {
                status,
                message: None,
            });
        }
        read_json(&read_body(answer).await.map_err(|_| YtError::Json)?)
    }
}

impl Resolve for Resolver {
    fn resolve<'a>(&'a self, id: &'a str) -> Resolving<'a> {
        Box::pin(self.find(id))
    }

    fn forget(&self, id: &str, why: Forget) {
        let other_way = why == Forget::RefusedAgain;
        if other_way {
            let mut ids = self
                .other_way
                .lock()
                .unwrap_or_else(PoisonError::into_inner);
            ids.insert(id.to_owned());
        }
        let mut links = self.links.lock().unwrap_or_else(PoisonError::into_inner);
        if why == Forget::Stale {
            links.remove(id);
            return;
        }
        // The links kept for other songs came with the same visitor id.
        links.clear();
        // Locked, it is being asked for: a new one already.
        if let Ok(mut visitor) = self.visitor.try_lock() {
            *visitor = None;
        }
    }
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |d| d.as_millis() as u64)
}

/// The value of `name` in a URL's query, as it stands.
fn query<'a>(url: &'a str, name: &str) -> Option<&'a str> {
    let (_, q) = url.split_once('?')?;
    q.split('&')
        .find_map(|p| p.strip_prefix(name)?.strip_prefix('='))
}

/// When a link from yt-dlp ends, from its own `expire`; an hour when it does not say.
fn expiry_of(url: &str) -> u64 {
    query(url, "expire")
        .and_then(|e| e.parse::<u64>().ok())
        .and_then(|e| e.checked_mul(1000))
        .map_or(now_ms() + 60 * 60_000, |e| {
            e.saturating_sub(EXPIRY_MARGIN_MS)
        })
}

/// What a link plays, from its own words (`qualityText` in `PlayerControls.kt`): "Opus 124 kbps", the bitrate being its bytes over its seconds.
pub(crate) fn quality_of(url: &str) -> Option<String> {
    let codec = match query(url, "mime")? {
        "audio%2Fwebm" => "Opus",
        "audio%2Fmp4" => "AAC",
        _ => return None,
    };
    let number = |name| query(url, name).and_then(|v| v.parse::<f64>().ok());
    let kbps = number("clen")
        .zip(number("dur"))
        .map(|(bytes, seconds)| bytes * 8.0 / seconds / 1000.0)
        .filter(|k| k.is_finite() && *k >= 1.0);
    Some(match kbps {
        Some(k) => format!("{codec} {} kbps", k as u32),
        None => codec.to_owned(),
    })
}

fn bot_check(res: &Value) -> bool {
    let play = |k| json::str_at(Some(res), &["playabilityStatus", k]);
    play("status").as_deref() == Some("LOGIN_REQUIRED")
        && play("reason").is_some_and(|r| r.to_lowercase().contains("bot"))
}

/// The best audio of a player answer when it can be played as it is: every link plain, on YouTube's servers, with no
/// `n` to solve.
fn plain_stream(res: &Value, now: u64) -> Result<Direct, StreamError> {
    let text = |path: &[&str]| json::str_at(Some(res), path);
    let number = |path: &[&str]| text(path).and_then(|s| s.parse::<u64>().ok());
    if text(&["playabilityStatus", "status"]).as_deref() != Some("OK") {
        return Ok(Direct::No);
    }
    // `isOnAir`: a past broadcast still says `isLiveContent`, but it has a length.
    let yes = |k| text(&["videoDetails", k]).as_deref() == Some("true");
    if yes("isLive")
        || yes("isLiveContent")
            && text(&["streamingData", "hlsManifestUrl"]).is_some()
            && number(&["videoDetails", "lengthSeconds"]).unwrap_or(0) == 0
    {
        return Err(StreamError::Live);
    }
    let none = Vec::new();
    let formats = json::arr(Some(res), &["streamingData", "adaptiveFormats"]).unwrap_or(&none);
    let plain = |f: &Value| {
        f["url"]
            .as_str()
            .is_some_and(|u| is_stream_url(u) && query(u, "n").is_none())
    };
    if !formats.iter().all(plain) {
        return Ok(Direct::No);
    }
    let Some(url) = best_audio(formats).and_then(|f| f["url"].as_str()) else {
        return Ok(Direct::No);
    };
    let lasts = number(&["streamingData", "expiresInSeconds"]).unwrap_or(3600);
    Ok(Direct::Plain(Stream {
        url: url.to_owned(),
        expires_at_ms: (now.saturating_add(lasts.saturating_mul(1000)))
            .saturating_sub(EXPIRY_MARGIN_MS),
        updated: false,
    }))
}

/// `AudioPick.pick` at High, Android's quality on Wi-Fi unless the listener changes it (the setting comes with S4.6):
/// Opus counts for 1.3 times its bitrate, and a dubbed track only plays when there is nothing else.
fn best_audio(formats: &[Value]) -> Option<&Value> {
    let text = |f: &Value, k| json::str_at(Some(f), &[k]);
    let audio = || {
        formats.iter().filter(|f| {
            text(f, "mimeType").is_some_and(|m| m.starts_with("audio/"))
                && json::arr(Some(f), &["drmFamilies"]).is_none_or(|d| d.is_empty())
        })
    };
    let original = |f: &&Value| {
        json::str_at(Some(f), &["audioTrack", "audioIsDefault"]).as_deref() != Some("false")
    };
    // Android's kbps are whole; 0 when YouTube gave none, taken as 128.
    let worth = |f: &Value| {
        let bits = text(f, "averageBitrate").or_else(|| text(f, "bitrate"));
        let kbps = bits.and_then(|b| b.parse::<u64>().ok()).unwrap_or(0) / 1000;
        let kbps = if kbps == 0 { 128 } else { kbps };
        let mime = text(f, "mimeType").unwrap_or_default();
        let opus = mime.contains("opus") || !mime.contains("codecs=") && mime.contains("webm");
        (kbps * if opus { 13 } else { 10 }, opus)
    };
    // The first of equals, as Kotlin's `maxWith`.
    let better = |top, f| if worth(f) > worth(top) { f } else { top };
    audio()
        .filter(original)
        .reduce(better)
        .or_else(|| audio().reduce(better))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_ids_are_eleven_safe_characters() {
        for ok in ["dQw4w9WgXcQ", "-abc_DEF123", "___________"] {
            assert!(is_video_id(ok), "{ok}");
        }
        for bad in [
            "",
            "dQw4w9WgXc",
            "dQw4w9WgXcQQ",
            "dQw4w9WgX Q",
            "dQw4w9WgX;Q",
            "../../etc/p",
            "dQw4w9WgXcé",
        ] {
            assert!(!is_video_id(bad), "{bad}");
        }
    }

    #[test]
    fn the_id_comes_last_after_a_double_dash_and_only_the_given_runtime_is_on() {
        let y = YtDlp {
            exe: "yt-dlp.exe".into(),
            qjs: r"C:\v\qjs.exe".into(),
        };
        let a = y.args("-abc_DEF123");
        let s: Vec<&str> = a.iter().map(|a| a.to_str().unwrap()).collect();
        assert_eq!(&s[s.len() - 2..], ["--", "-abc_DEF123"]);
        let no = s.iter().position(|a| *a == "--no-js-runtimes").unwrap();
        assert_eq!(
            &s[no + 1..no + 3],
            ["--js-runtimes", r"quickjs:C:\v\qjs.exe"]
        );
        assert!(s.contains(&"--ignore-config") && s.contains(&"--no-remote-components"));
    }

    #[test]
    fn a_link_says_its_codec_and_bitrate() {
        let of = |q: &str| quality_of(&format!("https://a.googlevideo.com/videoplayback?{q}"));
        let opus = of("itag=251&mime=audio%2Fwebm&clen=3100000&dur=200.0");
        assert_eq!(opus.as_deref(), Some("Opus 124 kbps"));
        assert_eq!(of("mime=audio%2Fmp4&dur=0&clen=5").as_deref(), Some("AAC"));
        assert_eq!(of("mime=audio%2Fmp4").as_deref(), Some("AAC"));
        assert_eq!(of("clen=3100000&dur=200.0"), None);
    }

    #[test]
    fn only_googlevideo_https_urls_are_streams() {
        assert!(is_stream_url(
            "https://rr4---sn-4g5e6nzl.googlevideo.com/videoplayback?expire=1"
        ));
        for bad in [
            "http://rr4.googlevideo.com/videoplayback",
            "https://googlevideo.com.evil.example/x",
            "https://evil.example/?u=.googlevideo.com",
            "https://127.0.0.1/videoplayback",
            "file:///C:/x.googlevideo.com",
            // Other readers of a URL see another server in these.
            "https://a.googlevideo.com:x@evil.example/x",
            "https://evil.example#.googlevideo.com/x",
            r"https://evil.example\.googlevideo.com/x",
        ] {
            assert!(!is_stream_url(bad), "{bad}");
        }
    }
}

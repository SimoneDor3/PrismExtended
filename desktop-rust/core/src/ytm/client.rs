//! Port of Android's `InnerTube.kt:38-227` and `:295-313`: YouTube Music's InnerTube API as the music.youtube.com web
//! app uses it. Signed-in requests carry the cookie and a SAPISIDHASH. The cookie lives only in `Session`; no error,
//! `Debug` output or log line holds it.

use crate::ytm::json;
use crate::ytm::model::NextPage;
use crate::ytm::read::{self, read_json};
use crate::ytm::req::{self, Request};
use regex::Regex;
use serde_json::{Map, Value};
use sha1::{Digest, Sha1};
use std::fmt;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, LazyLock, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::{Mutex, OnceCell};

pub const ORIGIN: &str = "https://music.youtube.com";
pub const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36";
pub const DEFAULT_CLIENT_VERSION: &str = "1.20260928.13.00";
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(20);
/// Requests refused together share one new reading of the page (`InnerTube.kt`, `REFRESH_GAP_MS`).
const REFRESH_GAP: Duration = Duration::from_secs(10);
/// A body over this is refused: no answer YouTube Music gives comes near it.
const MAX_BODY: usize = 16 * 1024 * 1024;
/// YouTube's message is cut to this many bytes in a `YtError`.
const MAX_MESSAGE: usize = 512;

static CLIENT_VERSION: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#""INNERTUBE_CLIENT_VERSION":"([^"]+)""#).unwrap());
static VISITOR_DATA: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#""VISITOR_DATA":"([^"]+)""#).unwrap());

/// A signed-in YouTube Music session. `Debug` prints no cookie.
#[derive(Clone, PartialEq, Eq)]
pub struct Session {
    pub cookie: String,
    pub visitor_data: String,
    /// "brand||user" when a brand account is in use.
    pub data_sync_id: String,
    pub auth_user: u32,
}

impl fmt::Debug for Session {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("Session")
            .field("cookie", &"<hidden>")
            .field("visitor_data", &"<hidden>")
            .field("data_sync_id", &"<hidden>")
            .field("auth_user", &self.auth_user)
            .finish()
    }
}

/// The language and country requests are asked in.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Locale {
    pub hl: String,
    pub gl: String,
}

impl Locale {
    /// As `InnerTube.kt:82-90`: a language of 2 or 3 letters, else `en`; a country of 2 letters, else `US` (regions
    /// that are not countries, such as "419", make YouTube refuse requests).
    pub fn new(hl: &str, gl: &str) -> Locale {
        let hl = hl.to_lowercase();
        let gl = gl.to_uppercase();
        let letters = |s: &str, n: std::ops::RangeInclusive<usize>, f: fn(&u8) -> bool| {
            n.contains(&s.len()) && s.bytes().all(|b| f(&b))
        };
        Locale {
            hl: if letters(&hl, 2..=3, u8::is_ascii_lowercase) {
                hl
            } else {
                "en".into()
            },
            gl: if letters(&gl, 2..=2, u8::is_ascii_uppercase) {
                gl
            } else {
                "US".into()
            },
        }
    }

    /// From a BCP 47 tag or a locale name, subtags split on `-` or `_`: the language is the first subtag, the country
    /// the first later subtag of exactly 2 ASCII letters. A singleton (such as the private-use `x`) ends the search.
    pub fn from_tag(tag: &str) -> Locale {
        let mut parts = tag.split(['-', '_']);
        let hl = parts.next().unwrap_or("");
        let gl = if hl.len() == 1 {
            ""
        } else {
            parts
                .take_while(|p| p.len() != 1)
                .find(|p| p.len() == 2 && p.bytes().all(|b| b.is_ascii_alphabetic()))
                .unwrap_or("")
        };
        Locale::new(hl, gl)
    }

    /// The Windows user locale; `en`/`US` if it cannot be read, and on other targets.
    pub fn system() -> Locale {
        #[cfg(windows)]
        {
            use windows_sys::Win32::Globalization::GetUserDefaultLocaleName;
            let mut buf = [0u16; 85];
            // SAFETY: a writable buffer and its length in UTF-16 units.
            let n = unsafe { GetUserDefaultLocaleName(buf.as_mut_ptr(), buf.len() as i32) };
            if n > 1 {
                return Locale::from_tag(&String::from_utf16_lossy(&buf[..n as usize - 1]));
            }
        }
        Locale::new("en", "US")
    }
}

/// `SAPISIDHASH {ts}_{sha1("{ts} {sapisid} {ORIGIN}")}`, with the cookie's `SAPISID`, else its `__Secure-3PAPISID`.
/// `None` when the cookie has neither. An empty `SAPISID=` is signed as is, as `InnerTube.kt:119` does.
pub fn authorization(cookie: &str, now_secs: u64) -> Option<String> {
    let (mut sapisid, mut secure) = (None, None);
    for part in cookie.split(';') {
        let Some(i) = part.find('=').filter(|i| *i > 0) else {
            continue;
        };
        let value = part[i + 1..].trim();
        match part[..i].trim() {
            "SAPISID" => sapisid = Some(value),
            "__Secure-3PAPISID" => secure = Some(value),
            _ => {}
        }
    }
    let sapisid = sapisid.or(secure)?;
    let hash: String = Sha1::digest(format!("{now_secs} {sapisid} {ORIGIN}").as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    Some(format!("SAPISIDHASH {now_secs}_{hash}"))
}

/// What went wrong with a request. No variant holds a body, a header or the cookie; a message is YouTube's
/// own, cut to `MAX_MESSAGE` bytes.
#[derive(Debug)]
pub enum YtError {
    Network,
    Http {
        status: u16,
        message: Option<String>,
    },
    Json,
    NotSignedIn,
    /// What was asked wasn't done, though nothing failed on the way: YouTube's message, when it said no.
    Refused(Option<String>),
}

impl fmt::Display for YtError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            YtError::Network => write!(f, "YouTube Music could not be reached"),
            YtError::Http {
                status,
                message: Some(m),
            } => write!(f, "YouTube Music returned HTTP {status}: {m}"),
            YtError::Http {
                status,
                message: None,
            } => write!(f, "YouTube Music returned HTTP {status}"),
            YtError::Json => write!(f, "YouTube Music's answer is not JSON"),
            YtError::NotSignedIn => write!(f, "not signed in to YouTube Music"),
            YtError::Refused(Some(m)) => write!(f, "YouTube Music refused: {m}"),
            YtError::Refused(None) => write!(f, "YouTube Music didn't do it"),
        }
    }
}

impl std::error::Error for YtError {}

impl YtError {
    pub(crate) fn refused(message: String) -> YtError {
        YtError::Refused(Some(cut(message)))
    }
}

fn cut(mut message: String) -> String {
    message.truncate(message.floor_char_boundary(MAX_MESSAGE));
    message
}

/// What the one-time read of the web app's page found.
struct Fetched {
    client_version: String,
    visitor_data: String,
}

/// What the page said when it was read again after a 403; each wins over what was used before.
#[derive(Default)]
struct Refreshed {
    client_version: Option<String>,
    visitor_data: Option<String>,
}

/// Gets the visitor id read from the page: the one-time fetch's, or the one that replaces a refused id.
type Saver = Arc<dyn Fn(&str) + Send + Sync>;

/// The InnerTube client. One per session; requests may run at once.
pub struct InnerTube {
    http: reqwest::Client,
    /// `None` when the base given was refused (not https, nor http on 127.0.0.1 or localhost): every request then
    /// fails with `YtError::Network`, so the cookie never goes out in plaintext.
    base_url: Option<String>,
    session: Option<Session>,
    locale: Locale,
    /// Set when YouTube refused a request as "invalid argument" and its plain version went through: from then on
    /// requests leave out the visitor id and the locale. One flag shared by requests running at once, as Android's
    /// `plainContext` (`InnerTube.kt:211`). Unlike Android the brand account stays: without it the request would act as
    /// the main account, and a change would land there (D-020).
    plain: AtomicBool,
    fetched: OnceCell<Fetched>,
    refreshed: RwLock<Refreshed>,
    /// When the page was last read again after a 403.
    refreshed_at: Mutex<Option<Instant>>,
    saver: Option<Saver>,
}

impl InnerTube {
    pub fn new(session: Option<Session>, locale: Locale) -> InnerTube {
        InnerTube::with_base_url(session, locale, ORIGIN)
    }

    /// Requests go to `{base_url}/youtubei/v1/…`, the version read to `{base_url}/`. `ORIGIN` stays in the headers
    /// and the SAPISIDHASH whatever the base. A base that is not https, except http on 127.0.0.1 or localhost (the
    /// tests' servers), is refused: requests then fail with `YtError::Network`.
    pub fn with_base_url(session: Option<Session>, locale: Locale, base_url: &str) -> InnerTube {
        let http = reqwest::Client::builder()
            .timeout(REQUEST_TIMEOUT)
            .build()
            .expect("the HTTP client builds");
        InnerTube {
            http,
            base_url: base_allowed(base_url).then(|| base_url.trim_end_matches('/').to_owned()),
            session,
            locale,
            plain: AtomicBool::new(false),
            fetched: OnceCell::new(),
            refreshed: RwLock::default(),
            refreshed_at: Mutex::new(None),
            saver: None,
        }
    }

    /// Android's `saveVisitorData` (`InnerTube.kt:30`): [save] gets the visitor id the one-time fetch took (only when
    /// the session had none), and each one read again after a 403, which replaces the session's.
    pub fn with_visitor_saver(mut self, save: Arc<dyn Fn(&str) + Send + Sync>) -> InnerTube {
        self.saver = Some(save);
        self
    }

    pub fn signed_in(&self) -> bool {
        self.session.is_some()
    }

    /// The visitor id read again after a 403, else the session's, else the one read from the web app's page, else empty.
    pub fn visitor_data(&self) -> String {
        if let Some(v) = self.refreshed().visitor_data.clone() {
            return v;
        }
        match &self.session {
            Some(s) if !s.visitor_data.trim().is_empty() => s.visitor_data.clone(),
            _ => self
                .fetched
                .get()
                .map(|f| f.visitor_data.clone())
                .unwrap_or_default(),
        }
    }

    fn refreshed(&self) -> std::sync::RwLockReadGuard<'_, Refreshed> {
        self.refreshed.read().unwrap_or_else(|e| e.into_inner())
    }

    fn client_version(&self) -> String {
        if let Some(v) = self.refreshed().client_version.clone() {
            return v;
        }
        self.fetched
            .get()
            .map_or(DEFAULT_CLIENT_VERSION, |f| f.client_version.as_str())
            .to_owned()
    }

    /// A brand account's id when the session is one (data sync id "brand||user").
    fn on_behalf_of_user(&self) -> Option<String> {
        let id = &self.session.as_ref()?.data_sync_id;
        let parts: Vec<&str> = id.split("||").collect();
        (parts.len() > 1 && !parts[1].trim().is_empty() && !parts[0].trim().is_empty())
            .then(|| parts[0].to_owned())
    }

    fn context(&self, anonymous: bool, plain: bool) -> Value {
        let mut client = Map::new();
        let mut put = |k: &str, v: &str| client.insert(k.to_owned(), Value::String(v.to_owned()));
        put("clientName", "WEB_REMIX");
        put("clientVersion", &self.client_version());
        put("hl", if plain { "en" } else { &self.locale.hl });
        put("gl", if plain { "US" } else { &self.locale.gl });
        put("platform", "DESKTOP");
        put("userAgent", USER_AGENT);
        let visitor = self.visitor_data();
        if !visitor.trim().is_empty() && !plain {
            put("visitorData", &visitor);
        }
        let mut user = Map::new();
        if !anonymous && let Some(brand) = self.on_behalf_of_user() {
            user.insert("onBehalfOfUser".into(), Value::String(brand));
        }
        let mut context = Map::new();
        context.insert("client".into(), Value::Object(client));
        context.insert("user".into(), Value::Object(user));
        Value::Object(context)
    }

    fn payload_with(&self, body: &Value, anonymous: bool, plain: bool) -> Value {
        let mut out = Map::new();
        out.insert("context".into(), self.context(anonymous, plain));
        if let Some(b) = body.as_object() {
            for (k, v) in b {
                out.insert(k.clone(), v.clone());
            }
        }
        Value::Object(out)
    }

    /// `{"context": …}` then the body's keys, with the current client version. It never fetches.
    pub fn payload(&self, body: &Value, anonymous: bool) -> Value {
        self.payload_with(body, anonymous, self.plain.load(Ordering::SeqCst))
    }

    /// Reads the live web client version (and a visitor id, when the session has none) once. Requests that arrive
    /// together wait for it. On failure the constant stays for the client's life, and the page's HTTP status is not
    /// checked (a page without the version leaves the constant): both as `InnerTube.kt:165-185`, whose
    /// `versionChecked` is set in `finally`.
    async fn ensure_fetched(&self) {
        self.fetched
            .get_or_init(|| async {
                let mut f = Fetched {
                    client_version: DEFAULT_CLIENT_VERSION.to_owned(),
                    visitor_data: String::new(),
                };
                let Some(base) = &self.base_url else {
                    return f;
                };
                let page = self
                    .http
                    .get(format!("{base}/"))
                    .header("User-Agent", USER_AGENT)
                    .send()
                    .await;
                let Ok(html) = (match page {
                    Ok(r) => read_body(r).await,
                    Err(_) => Err(YtError::Network),
                }) else {
                    return f;
                };
                if let Some(c) = CLIENT_VERSION.captures(&html) {
                    f.client_version = c[1].to_owned();
                }
                let has_visitor = self
                    .session
                    .as_ref()
                    .is_some_and(|s| !s.visitor_data.trim().is_empty());
                if !has_visitor && let Some(c) = VISITOR_DATA.captures(&html) {
                    f.visitor_data = c[1].to_owned();
                    if let Some(save) = &self.saver {
                        save(&f.visitor_data);
                    }
                }
                f
            })
            .await;
    }

    /// After a while YouTube can answer every request with a 403: the client version or the visitor id has gone stale
    /// (`InnerTube.kt`, `refreshAfterRefusal`). Reads both again, at most once in [REFRESH_GAP]. Signed in, the page is
    /// read as the account, so an anonymous visitor id never replaces its own. A failed read changes nothing.
    async fn refresh_after_refusal(&self) {
        let mut at = self.refreshed_at.lock().await;
        if at.is_some_and(|t| t.elapsed() < REFRESH_GAP) {
            return;
        }
        *at = Some(Instant::now());
        let Some(base) = &self.base_url else {
            return;
        };
        let mut b = self
            .http
            .get(format!("{base}/"))
            .header("User-Agent", USER_AGENT);
        if let Some(s) = &self.session {
            let Ok(cookie) = sensitive(&s.cookie) else {
                return;
            };
            b = b.header("Cookie", cookie);
        }
        let Ok(page) = b.send().await else {
            return;
        };
        let Ok(html) = read_body(page).await else {
            return;
        };
        let read = |r: &Regex| r.captures(&html).map(|c| c[1].to_owned());
        let visitor = read(&VISITOR_DATA);
        {
            let mut now = self.refreshed.write().unwrap_or_else(|e| e.into_inner());
            if let Some(v) = read(&CLIENT_VERSION) {
                now.client_version = Some(v);
            }
            if visitor.is_some() {
                now.visitor_data = visitor.clone();
            }
        }
        if let (Some(save), Some(v)) = (&self.saver, visitor) {
            save(&v);
        }
    }

    async fn post_once(&self, req: &Request, anonymous: bool) -> Result<String, YtError> {
        let Some(base) = &self.base_url else {
            return Err(YtError::Network);
        };
        let plain = self.plain.load(Ordering::SeqCst);
        let payload = self.payload_with(&req.body, anonymous, plain);
        let url = format!(
            "{base}/youtubei/v1/{}?prettyPrint=false{}",
            req.endpoint, req.query
        );
        let b = self
            .http
            .post(url)
            .header("Content-Type", "application/json; charset=utf-8");
        let resp = self
            .headers(b, anonymous, plain)?
            .body(payload.to_string())
            .send()
            .await
            .map_err(|_| YtError::Network)?;
        let status = resp.status();
        let text = read_body(resp).await?;
        if !status.is_success() {
            let message = serde_json::from_str::<Value>(&text)
                .ok()
                .and_then(|v| json::str_at(Some(&v), &["error", "message"]))
                .map(cut);
            return Err(YtError::Http {
                status: status.as_u16(),
                message,
            });
        }
        Ok(text)
    }

    /// `InnerTube.applyHeaders`.
    fn headers(
        &self,
        b: reqwest::RequestBuilder,
        anonymous: bool,
        plain: bool,
    ) -> Result<reqwest::RequestBuilder, YtError> {
        let mut b = b
            .header("User-Agent", USER_AGENT)
            .header("Origin", ORIGIN)
            .header("Referer", format!("{ORIGIN}/"))
            .header("X-Origin", ORIGIN)
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", self.client_version());
        let visitor = self.visitor_data();
        if !visitor.trim().is_empty() && !plain {
            b = b.header("X-Goog-Visitor-Id", visitor);
        }
        if let Some(s) = self.session.as_ref().filter(|_| !anonymous) {
            b = b.header("Cookie", sensitive(&s.cookie)?);
            let now = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_or(0, |d| d.as_secs());
            if let Some(auth) = authorization(&s.cookie, now) {
                b = b.header("Authorization", sensitive(&auth)?);
            }
            b = b.header("X-Goog-AuthUser", s.auth_user.to_string());
        }
        Ok(b)
    }

    /// Tells YouTube of a play: `InnerTube.ping`, to the address it gave for that, with what `registerPlayback` adds.
    /// A brand account is named, or the play would land in the Google account's own channel. The session goes along, so
    /// an address that isn't YouTube's is refused.
    pub async fn ping(&self, tracking_url: &str, cpn: &str) -> Result<(), YtError> {
        let joint = if tracking_url.contains('?') { '&' } else { '?' };
        let version = self.client_version();
        let url = format!("{tracking_url}{joint}ver=2&c=WEB_REMIX&cver={version}&cpn={cpn}");
        let url = reqwest::Url::parse(&url).map_err(|_| YtError::refused("no address".into()))?;
        if !self.is_youtube(&url) {
            return Err(YtError::refused("not YouTube's address".into()));
        }
        let plain = self.plain.load(Ordering::SeqCst);
        let mut b = self.headers(self.http.get(url), false, plain)?;
        if let Some(brand) = self.on_behalf_of_user() {
            b = b.header("X-Goog-PageId", brand);
        }
        let status = b.send().await.map_err(|_| YtError::Network)?.status();
        match status.is_success() {
            true => Ok(()),
            false => Err(YtError::Http {
                status: status.as_u16(),
                message: None,
            }),
        }
    }

    /// https on YouTube's servers, or where this client's requests go (the tests' servers).
    fn is_youtube(&self, url: &reqwest::Url) -> bool {
        let base = self.base_url.as_deref().map(reqwest::Url::parse);
        let host = url.host_str().unwrap_or("");
        url.scheme() == "https" && (host == "youtube.com" || host.ends_with(".youtube.com"))
            || base.is_some_and(|b| b.is_ok_and(|b| b.origin() == url.origin()))
    }

    /// As the account, with the 400 rule of `InnerTube.kt:198-216`: on a 400 when not plain, set plain and retry once;
    /// if the retry fails, clear plain and return the first error (`Network` when it was cut off). The body comes back exactly as returned. Kept as
    /// Android does: a request running at once with the retry sees plain set, and a failed retry clears it for all.
    /// On a 403, once more after [InnerTube::refresh_after_refusal]; the second answer stands.
    pub async fn post_raw(&self, req: &Request) -> Result<String, YtError> {
        self.ensure_fetched().await;
        match self.post_or_plain(req).await {
            Err(YtError::Http { status: 403, .. }) => {
                self.refresh_after_refusal().await;
                self.post_or_plain(req).await
            }
            other => other,
        }
    }

    async fn post_or_plain(&self, req: &Request) -> Result<String, YtError> {
        match self.post_once(req, false).await {
            Err(first @ YtError::Http { status: 400, .. })
                if !self.plain.load(Ordering::SeqCst) =>
            {
                self.plain.store(true, Ordering::SeqCst);
                match self.post_once(req, false).await {
                    Ok(body) => Ok(body),
                    Err(again) => {
                        self.plain.store(false, Ordering::SeqCst);
                        // The connection dropped: the retry may have gone through, so the first "no" isn't the answer.
                        Err(match again {
                            YtError::Network => again,
                            _ => first,
                        })
                    }
                }
            }
            other => other,
        }
    }

    pub async fn post(&self, req: &Request) -> Result<Value, YtError> {
        read_json(&self.post_raw(req).await?)
    }

    /// Without the account: no cookie, no SAPISIDHASH, no brand delegation, no plain retry; the visitor id stays.
    /// A 403 is asked once more, as in [InnerTube::post_raw].
    pub async fn post_anonymous_raw(&self, req: &Request) -> Result<String, YtError> {
        self.ensure_fetched().await;
        match self.post_once(req, true).await {
            Err(YtError::Http { status: 403, .. }) => {
                self.refresh_after_refusal().await;
                self.post_once(req, true).await
            }
            other => other,
        }
    }

    pub async fn post_anonymous(&self, req: &Request) -> Result<Value, YtError> {
        read_json(&self.post_anonymous_raw(req).await?)
    }

    /// A page, as the account; on a 404 asked once more without it (`YouTubeMusic.kt:403-416`). That failing too
    /// gives the first error.
    pub async fn browse(&self, browse_id: &str, params: Option<&str>) -> Result<Value, YtError> {
        let r = req::browse(browse_id, params);
        match self.post(&r).await {
            Err(first @ YtError::Http { status: 404, .. }) => {
                self.post_anonymous(&r).await.map_err(|_| first)
            }
            other => other,
        }
    }

    /// What YouTube Music lines up behind a song or in a playlist (`YouTubeMusic.next`), or its next page. An answer
    /// without the songs is asked for them once more; that failing gives a page without songs, as on Android.
    pub async fn next(
        &self,
        video_id: Option<&str>,
        playlist_id: Option<&str>,
        params: Option<&str>,
        continuation: Option<&str>,
    ) -> Result<NextPage, YtError> {
        let next = self.next_or_why(video_id, playlist_id, params, continuation);
        next.await.map(|(page, _)| page)
    }

    /// [InnerTube::next], and why its songs didn't come when asked for once more.
    pub(crate) async fn next_or_why(
        &self,
        video_id: Option<&str>,
        playlist_id: Option<&str>,
        params: Option<&str>,
        continuation: Option<&str>,
    ) -> Result<(NextPage, Option<YtError>), YtError> {
        let res = self
            .post(&req::next(video_id, playlist_id, params, continuation))
            .await?;
        let songs = match read::reload_token(&res) {
            Some(t) => self.post(&req::next(None, None, None, Some(&t))).await,
            None => return Ok((read::next(&res, &res), None)),
        };
        Ok(match songs {
            Ok(songs) => (read::next(&res, &songs), None),
            Err(e) => (read::next(&res, &res), Some(e)),
        })
    }

    pub async fn continue_browse(&self, token: &str) -> Result<Value, YtError> {
        self.post(&req::continuation(req::BROWSE, token)).await
    }
}

/// https, or http on 127.0.0.1 or localhost.
pub(crate) fn base_allowed(base: &str) -> bool {
    let Ok(url) = reqwest::Url::parse(base) else {
        return false;
    };
    match url.scheme() {
        "https" => true,
        "http" => matches!(url.host_str(), Some("127.0.0.1" | "localhost")),
        _ => false,
    }
}

/// A header value marked sensitive, so reqwest and its logs never print it. One that is not a valid header value
/// (a line break) sends nothing and is a network error.
fn sensitive(value: &str) -> Result<reqwest::header::HeaderValue, YtError> {
    let mut v = reqwest::header::HeaderValue::from_str(value).map_err(|_| YtError::Network)?;
    v.set_sensitive(true);
    Ok(v)
}

/// The body as text, refused over `MAX_BODY`. Bytes that are not UTF-8 are replaced, as `Response::text` does.
pub(crate) async fn read_body(mut resp: reqwest::Response) -> Result<String, YtError> {
    if resp.content_length().is_some_and(|n| n > MAX_BODY as u64) {
        return Err(YtError::Network);
    }
    let mut buf = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(|_| YtError::Network)? {
        if buf.len() + chunk.len() > MAX_BODY {
            return Err(YtError::Network);
        }
        buf.extend_from_slice(&chunk);
    }
    Ok(String::from_utf8_lossy(&buf).into_owned())
}

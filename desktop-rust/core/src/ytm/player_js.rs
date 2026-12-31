//! The number of YouTube's current web player, which a player request has to name: the part of Android's
//! `PlayerJsSolver.kt` the PC needs. Always asked without the account.

use crate::ytm::YtError;
use crate::ytm::client::{REQUEST_TIMEOUT, USER_AGENT, read_body};
use regex::Regex;
use std::sync::LazyLock;
use std::time::{Duration, Instant};
use tokio::sync::Mutex;

pub const PLAYER_ORIGIN: &str = "https://www.youtube.com";
/// The copies of a player, in the order they are asked for (`VARIANTS`).
const VARIANTS: [&str; 2] = [
    "tv-player-ias.vflset/tv-player-ias.js",
    "player_ias.vflset/en_US/base.js",
];
/// How long the player is taken to be the current one (`RECHECK_MS`).
const RECHECK: Duration = Duration::from_secs(60 * 60);

static PLAYER_ID: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"player\\?/([0-9a-fA-F]{8})\\?/").unwrap());
static TIMESTAMP: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"(?:signatureTimestamp|sts)\s*:\s*([0-9]{5})").unwrap());

struct Known {
    id: String,
    timestamp: u32,
    checked: Instant,
}

pub struct PlayerJs {
    http: reqwest::Client,
    base_url: String,
    known: Mutex<Option<Known>>,
}

impl PlayerJs {
    pub fn new(base_url: &str) -> PlayerJs {
        PlayerJs {
            http: reqwest::Client::builder()
                .timeout(REQUEST_TIMEOUT)
                .build()
                .expect("the HTTP client builds"),
            base_url: base_url.to_owned(),
            known: Mutex::default(),
        }
    }

    /// The current player's signature timestamp; the last one known when YouTube can't be asked, or none.
    pub async fn signature_timestamp(&self) -> Option<u32> {
        let mut known = self.known.lock().await;
        if let Some(k) = known.as_ref().filter(|k| k.checked.elapsed() < RECHECK) {
            return Some(k.timestamp);
        }
        let api = self.get("iframe_api").await.unwrap_or_default();
        let last = known.as_ref().map(|k| k.timestamp);
        let Some(id) = PLAYER_ID.captures(&api).map(|c| c[1].to_owned()) else {
            return last;
        };
        if let Some(k) = known.as_mut().filter(|k| k.id == id) {
            k.checked = Instant::now();
            return last;
        }
        for variant in VARIANTS {
            let Ok(code) = self.get(&format!("s/player/{id}/{variant}")).await else {
                continue;
            };
            let found = TIMESTAMP.captures(&code).and_then(|c| c[1].parse().ok());
            if let Some(timestamp) = found {
                *known = Some(Known {
                    id,
                    timestamp,
                    checked: Instant::now(),
                });
                return Some(timestamp);
            }
        }
        last
    }

    async fn get(&self, path: &str) -> Result<String, YtError> {
        let url = format!("{}/{path}", self.base_url);
        let ask = self.http.get(url).header("User-Agent", USER_AGENT);
        let answer = ask.send().await.and_then(|r| r.error_for_status());
        read_body(answer.map_err(|_| YtError::Network)?).await
    }
}

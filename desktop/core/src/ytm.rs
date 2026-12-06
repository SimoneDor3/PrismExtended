//! A thin wrapper over ytmapi-rs (plan S0.4). Prism's own song and album types wait for the screens that need them.

use ytmapi_rs::YtMusic;
use ytmapi_rs::auth::BrowserToken;
use ytmapi_rs::query::Query;

/// A signed-in YouTube Music handle.
pub struct Ytm(YtMusic<BrowserToken>);

impl Ytm {
    /// Signs in with a browser cookie.
    pub async fn from_cookie(cookie: &str) -> Result<Ytm, ytmapi_rs::Error> {
        YtMusic::from_cookie(cookie).await.map(Ytm)
    }

    pub fn api(&self) -> &YtMusic<BrowserToken> {
        &self.0
    }
}

/// Parses a raw response body offline: no network, no cookie.
pub fn parse<Q: Query<BrowserToken>>(
    json: String,
    query: &Q,
) -> Result<Q::Output, ytmapi_rs::Error> {
    ytmapi_rs::process_json::<Q, BrowserToken>(json, query)
}

//! The request bodies of Android's `YouTubeMusic.kt`, as pure builders: no network, no `context` (the client adds it).

use serde_json::{Map, Value};

pub const BROWSE: &str = "browse";
pub const SEARCH: &str = "search";
pub const SUGGESTIONS: &str = "music/get_search_suggestions";
pub const NEXT: &str = "next";

/// One request: where it goes, its body, and the URL suffix after `?prettyPrint=false` (`""` except continuations).
#[derive(Debug, Clone, PartialEq)]
pub struct Request {
    pub endpoint: &'static str,
    pub body: Value,
    pub query: String,
}

fn request(endpoint: &'static str, pairs: &[(&str, Option<Value>)]) -> Request {
    let mut body = Map::new();
    for (k, v) in pairs {
        if let Some(v) = v {
            body.insert((*k).to_owned(), v.clone());
        }
    }
    Request {
        endpoint,
        body: Value::Object(body),
        query: String::new(),
    }
}

fn text(s: Option<&str>) -> Option<Value> {
    s.map(|s| Value::String(s.to_owned()))
}

/// `YouTubeMusic.kt:404-407`.
pub fn browse(browse_id: &str, params: Option<&str>) -> Request {
    request(
        BROWSE,
        &[
            ("browseId", text(Some(browse_id))),
            ("params", text(params)),
        ],
    )
}

/// The next page of a `BROWSE` (`:418-419`) or `SEARCH` (`:586-590`) answer. The token goes into the URL unencoded,
/// as Android does.
pub fn continuation(endpoint: &'static str, token: &str) -> Request {
    let mut r = request(endpoint, &[("continuation", text(Some(token)))]);
    r.query = format!("&ctoken={token}&continuation={token}&type=next");
    r
}

/// `:586-589`.
pub fn search(query: &str, filter: SearchFilter) -> Request {
    request(
        SEARCH,
        &[
            ("query", text(Some(query))),
            ("params", text(filter.params())),
        ],
    )
}

/// `:509`.
pub fn suggestions(input: &str) -> Request {
    request(SUGGESTIONS, &[("input", text(Some(input)))])
}

/// `:902-912`, without the radio's `token`.
pub fn next(
    video_id: Option<&str>,
    playlist_id: Option<&str>,
    params: Option<&str>,
    continuation: Option<&str>,
) -> Request {
    request(
        NEXT,
        &[
            ("videoId", text(video_id)),
            ("playlistId", text(playlist_id)),
            ("params", text(params)),
            ("continuation", text(continuation)),
            ("isAudioOnly", Some(Value::Bool(true))),
            ("enablePersistentPlaylistPanel", Some(Value::Bool(true))),
            ("tunerSettingValue", text(Some("AUTOMIX_SETTING_NORMAL"))),
        ],
    )
}

/// Android's `SearchFilter` (`YouTubeMusic.kt:30-45`) without LIVE. `Top` is the unfiltered search.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SearchFilter {
    Top,
    Songs,
    Videos,
    Albums,
    Artists,
    /// Playlists made by YouTube Music itself.
    FeaturedPlaylists,
    /// Playlists made by people.
    Playlists,
    Podcasts,
    Episodes,
}

impl SearchFilter {
    /// The `params` as sent, `%3D` already decoded to `=` (`:588`).
    pub fn params(self) -> Option<&'static str> {
        Some(match self {
            SearchFilter::Top => return None,
            SearchFilter::Songs => "EgWKAQIIAWoMEA4QChADEAQQCRAF",
            SearchFilter::Videos => "EgWKAQIQAWoMEA4QChADEAQQCRAF",
            SearchFilter::Albums => "EgWKAQIYAWoMEA4QChADEAQQCRAF",
            SearchFilter::Artists => "EgWKAQIgAWoMEA4QChADEAQQCRAF",
            SearchFilter::FeaturedPlaylists => "EgeKAQQoADgBagwQDhAKEAMQBBAJEAU=",
            SearchFilter::Playlists => "EgeKAQQoAEABagwQDhAKEAMQBBAJEAU=",
            SearchFilter::Podcasts => "EgWKAQJQAWoMEA4QChADEAQQCRAF",
            SearchFilter::Episodes => "EgWKAQJIAWoMEA4QChADEAQQCRAF",
        })
    }
}

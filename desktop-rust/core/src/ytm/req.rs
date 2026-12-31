//! The request bodies of Android's `YouTubeMusic.kt`, as pure builders: no network, no `context` (the client adds it).

use crate::stream::is_video_id;
use serde_json::{Map, Value, json};
use std::collections::HashSet;

pub const BROWSE: &str = "browse";
pub const SEARCH: &str = "search";
pub const SUGGESTIONS: &str = "music/get_search_suggestions";
pub const NEXT: &str = "next";
pub const PLAYER: &str = "player";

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

/// `YouTubeMusic.playerExtras`. Without the `signature_timestamp` YouTube says "Video unavailable".
pub fn player(video_id: &str, signature_timestamp: Option<u32>) -> Request {
    let mut playback = json!({ "html5Preference": "HTML5_PREF_WANTS" });
    if let Some(sts) = signature_timestamp {
        playback["signatureTimestamp"] = sts.into();
    }
    request(
        PLAYER,
        &[
            ("videoId", text(Some(video_id))),
            ("racyCheckOk", Some(Value::Bool(true))),
            ("contentCheckOk", Some(Value::Bool(true))),
            (
                "playbackContext",
                Some(json!({ "contentPlaybackContext": playback })),
            ),
        ],
    )
}

/// What of `ids` can go in a YouTube playlist (`videoIdsFor`): video ids, each once, in order. A file's on this PC or a
/// feed episode's stays out.
pub fn video_ids_for(ids: &[String]) -> Vec<String> {
    let mut seen = HashSet::new();
    let videos = ids.iter().filter(|id| is_video_id(id) && seen.insert(*id));
    videos.cloned().collect()
}

/// A playlist's id as the writes take it, without the "VL" of its page's.
pub(crate) fn bare(playlist_id: &str) -> &str {
    playlist_id.strip_prefix("VL").unwrap_or(playlist_id)
}

/// A like, or a dislike, of a song or of a whole list (which saves it); not `on`, the end of it.
fn rate(endpoint: &'static str, on: bool, target: Value) -> Request {
    let endpoint = if on { endpoint } else { "like/removelike" };
    request(endpoint, &[("target", Some(target))])
}

pub fn like(video_id: &str, liked: bool) -> Request {
    rate("like/like", liked, json!({ "videoId": video_id }))
}

pub fn dislike(video_id: &str, disliked: bool) -> Request {
    rate("like/dislike", disliked, json!({ "videoId": video_id }))
}

/// Saves an album (by its playlist's id) or someone else's playlist to the library, or takes it out.
pub fn set_saved(playlist_id: &str, saved: bool) -> Request {
    let target = json!({ "playlistId": bare(playlist_id) });
    rate("like/like", saved, target)
}

fn edit(playlist_id: &str, actions: Vec<Value>) -> Request {
    request(
        "browse/edit_playlist",
        &[
            ("playlistId", text(Some(bare(playlist_id)))),
            ("actions", Some(Value::Array(actions))),
        ],
    )
}

/// Songs already in the playlist are skipped.
pub fn add_songs(playlist_id: &str, video_ids: &[String]) -> Request {
    let add = |id| {
        json!({
            "action": "ACTION_ADD_VIDEO",
            "addedVideoId": id,
            "dedupeOption": "DEDUPE_OPTION_SKIP",
        })
    };
    edit(playlist_id, video_ids.iter().map(add).collect())
}

/// Each of `items` is a video id and its slot in the playlist, which says which copy; without one it goes by the id.
pub fn remove_from_playlist(playlist_id: &str, items: &[(&str, Option<&str>)]) -> Request {
    let remove = |(id, slot): &(&str, Option<&str>)| match slot {
        Some(slot) => json!({
            "action": "ACTION_REMOVE_VIDEO",
            "removedVideoId": id,
            "setVideoId": slot,
        }),
        None => json!({ "action": "ACTION_REMOVE_VIDEO_BY_VIDEO_ID", "removedVideoId": id }),
    };
    edit(playlist_id, items.iter().map(remove).collect())
}

/// The song in `slot` goes just before the one in `before`, or to the end.
pub fn move_item(playlist_id: &str, slot: &str, before: Option<&str>) -> Request {
    let mut action = json!({ "action": "ACTION_MOVE_VIDEO_BEFORE", "setVideoId": slot });
    if let Some(before) = before {
        action["movedSetVideoIdSuccessor"] = before.into();
    }
    edit(playlist_id, vec![action])
}

/// `privacy`, here and in [edit_playlist]: "PRIVATE", "UNLISTED" or "PUBLIC". Only what [video_ids_for] keeps goes in.
pub fn create_playlist(
    title: &str,
    video_ids: &[String],
    description: &str,
    privacy: &str,
) -> Request {
    request(
        "playlist/create",
        &[
            ("title", text(Some(title))),
            ("description", text(Some(description))),
            ("privacyStatus", text(Some(privacy))),
            ("videoIds", Some(video_ids_for(video_ids).into())),
        ],
    )
}

/// Changes what is given of a playlist's name, description and privacy.
pub fn edit_playlist(
    playlist_id: &str,
    title: Option<&str>,
    description: Option<&str>,
    privacy: Option<&str>,
) -> Request {
    let actions = [
        ("ACTION_SET_PLAYLIST_NAME", "playlistName", title),
        (
            "ACTION_SET_PLAYLIST_DESCRIPTION",
            "playlistDescription",
            description,
        ),
        ("ACTION_SET_PLAYLIST_PRIVACY", "playlistPrivacy", privacy),
    ];
    let given = actions
        .into_iter()
        .filter_map(|(action, key, value)| Some(json!({ "action": action, key: value? })));
    edit(playlist_id, given.collect())
}

pub fn delete_playlist(playlist_id: &str) -> Request {
    request(
        "playlist/delete",
        &[("playlistId", text(Some(bare(playlist_id))))],
    )
}

/// Follows an artist's channel, or stops.
pub fn subscribe(channel_id: &str, subscribed: bool) -> Request {
    let endpoint = match subscribed {
        true => "subscription/subscribe",
        false => "subscription/unsubscribe",
    };
    request(endpoint, &[("channelIds", Some(json!([channel_id])))])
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

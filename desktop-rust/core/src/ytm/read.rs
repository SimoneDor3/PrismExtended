//! The reading halves of Android's `YouTubeMusic.kt` calls (`:160-164`, `:403-419`, `:507-522`, `:558-595`,
//! `:626-627`, `:756-774`, `:936-939`, `:1183-1224`, `:1328`). Offline and without a cookie: an answer in, models out.
//! They never panic; a wrong shape gives an empty result, as Android's readers do.

use crate::ytm::YtError;
use crate::ytm::json::{self, find_all, find_first};
use crate::ytm::model::{BrowseItem, NextPage, Page, Song, Suggestions, TopPage, UploadRows};
use crate::ytm::parser;
use serde_json::{Map, Value};
use std::collections::{BTreeMap, HashSet};

/// A response body as JSON. serde_json's recursion limit stays on.
pub fn read_json(body: &str) -> Result<Value, YtError> {
    serde_json::from_str(body).map_err(|_| YtError::Json)
}

fn distinct_by_id(items: impl IntoIterator<Item = BrowseItem>) -> Vec<BrowseItem> {
    let mut seen = HashSet::new();
    items
        .into_iter()
        .filter(|i| seen.insert(i.id().to_owned()))
        .collect()
}

fn responsive_items(res: &Value) -> impl Iterator<Item = BrowseItem> + '_ {
    find_all(res, "musicResponsiveListItemRenderer")
        .into_iter()
        .filter_map(parser::responsive)
}

fn song_of(item: BrowseItem) -> Option<Song> {
    match item {
        BrowseItem::Song { song, .. } => Some(song),
        _ => None,
    }
}

/// One page of a library list: the grid cards, then the rows, distinct by id (the first kept).
pub fn library_page(res: &Value) -> Page<BrowseItem> {
    let cards = find_all(res, "musicTwoRowItemRenderer")
        .into_iter()
        .filter_map(parser::two_row);
    Page {
        items: distinct_by_id(cards.chain(responsive_items(res))),
        next: parser::continuation(Some(res)),
    }
}

pub fn library_albums(res: &Value) -> Vec<BrowseItem> {
    library_page(res)
        .items
        .into_iter()
        .filter(|i| matches!(i, BrowseItem::Album { .. }))
        .collect()
}

pub fn library_artists(res: &Value) -> Vec<BrowseItem> {
    library_page(res)
        .items
        .into_iter()
        .filter(|i| matches!(i, BrowseItem::Artist { .. }))
        .collect()
}

/// The first value under `key` in `m`, as `find_first` on the object would give it.
fn first_in<'a>(m: &'a Map<String, Value>, key: &str) -> Option<&'a Value> {
    m.get(key)
        .or_else(|| m.values().find_map(|v| find_first(v, key)))
}

/// A playlist page's song rows and the token of its next page. Episode rows (`musicMultiRowListItemRenderer`) come
/// with the episode reader (S2.8a).
pub fn playlist_songs(res: &Value) -> Page<Song> {
    let shelf = find_first(res, "musicPlaylistShelfRenderer")
        .or_else(|| find_first(res, "musicShelfRenderer"));
    let items = json::arr(shelf, &["contents"])
        .map(|rows| {
            rows.iter()
                .filter_map(|row| json::obj(Some(row), &["musicResponsiveListItemRenderer"]))
                .filter_map(parser::responsive)
                .filter_map(song_of)
                .collect()
        })
        .unwrap_or_default();
    let next = parser::continuation(shelf).or_else(|| {
        let first = *find_all(res, "continuationItemRenderer").first()?;
        json::str_at(first_in(first, "continuationCommand"), &["token"])
    });
    Page { items, next }
}

/// Every song row of an answer (history, a page's songs).
pub fn songs(res: &Value) -> Vec<Song> {
    responsive_items(res).filter_map(song_of).collect()
}

/// A filtered search's results and the token of its next page.
pub fn search(res: &Value) -> Page<BrowseItem> {
    let holder = json::at(Some(res), &["contents"])
        .filter(|v| v.is_object())
        .or_else(|| json::at(Some(res), &["continuationContents"]).filter(|v| v.is_object()));
    Page {
        items: responsive_items(res).collect(),
        next: parser::continuation(holder),
    }
}

/// The unfiltered search: YouTube's "Top result" card, and the songs (not videos) on the same page.
pub fn search_top(res: &Value) -> TopPage {
    let card = find_all(res, "musicCardShelfRenderer")
        .first()
        .and_then(|c| parser::card(c));
    let songs = responsive_items(res)
        .filter(|i| matches!(i, BrowseItem::Song { song, .. } if !song.is_video))
        .collect();
    TopPage { card, songs }
}

/// Typing suggestions: the completions, and the items offered beside them.
pub fn suggestions(res: &Value) -> Suggestions {
    let mut texts: Vec<String> = Vec::new();
    for s in find_all(res, "searchSuggestionRenderer") {
        if let Some(t) = json::text(s.get("suggestion").filter(|v| v.is_object()))
            && !texts.contains(&t)
        {
            texts.push(t);
        }
    }
    Suggestions {
        texts,
        items: distinct_by_id(responsive_items(res)),
    }
}

/// One page of the listener's uploaded songs.
pub fn uploads(res: &Value) -> UploadRows {
    parser::upload_song_rows(res)
}

/// The panel a `next` answer lists its songs in.
fn panel(res: &Value) -> Option<&Value> {
    find_first(res, "playlistPanelRenderer")
        .or_else(|| find_first(res, "playlistPanelContinuation"))
}

/// Since late 2026 a single song's `next` answer comes without its songs, only a token to load them with.
pub fn reload_token(res: &Value) -> Option<String> {
    if panel(res).is_some() {
        return None;
    }
    json::str_at(find_first(res, "reloadContinuationData"), &["continuation"])
}

/// A `next` answer. `songs`: the answer that holds the songs, `res` itself unless [reload_token] was followed.
pub fn next(res: &Value, songs: &Value) -> NextPage {
    let mut page = NextPage {
        songs: Vec::new(),
        next: json::at(
            find_first(songs, "playlistPanelRenderer"),
            &["continuations"],
        )
        .and_then(|c| parser::continuation(Some(c)))
        .or_else(|| parser::continuation(json::at(Some(songs), &["continuationContents"]))),
        lyrics_id: tab_id(res, "MPLY"),
        related_id: tab_id(res, "MPTR"),
        counterparts: BTreeMap::new(),
    };
    let video = |v: Option<&Value>, keys: &[&str]| {
        json::obj(v, &[keys, &["playlistPanelVideoRenderer"]].concat())
            .and_then(parser::panel_video)
    };
    for row in json::arr(panel(songs), &["contents"]).into_iter().flatten() {
        page.songs.extend(video(Some(row), &[]));
        let both = json::at(Some(row), &["playlistPanelVideoWrapperRenderer"]);
        let Some(first) = video(both, &["primaryRenderer"]) else {
            continue;
        };
        let other = json::arr(both, &["counterpart"]).and_then(|c| c.first());
        if let Some(other) = video(other, &["counterpartRenderer"]) {
            page.counterparts.insert(first.id.clone(), other);
        }
        page.songs.push(first);
    }
    page
}

/// The lyrics tab's browse id ("MPLY…") of a `next` answer.
pub fn lyrics_browse_id(res: &Value) -> Option<String> {
    tab_id(res, "MPLY")
}

fn tab_id(res: &Value, prefix: &str) -> Option<String> {
    let tabs = json::arr(find_first(res, "watchNextTabbedResultsRenderer"), &["tabs"])?;
    tabs.iter().find_map(|t| {
        json::str_at(
            Some(t),
            &["tabRenderer", "endpoint", "browseEndpoint", "browseId"],
        )
        .filter(|id| id.starts_with(prefix))
    })
}

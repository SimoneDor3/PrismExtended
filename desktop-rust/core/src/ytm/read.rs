//! The reading halves of Android's `YouTubeMusic.kt` calls (`:160-164`, `:403-419`, `:507-522`, `:558-595`,
//! `:626-627`, `:756-774`, `:936-939`, `:1183-1224`, `:1328`) and its album, playlist and artist pages. Offline and without a cookie: an answer in, models out.
//! They never panic; a wrong shape gives an empty result, as Android's readers do.

use crate::ytm::YtError;
use crate::ytm::json::{self, find_all, find_first};
use crate::ytm::model::{
    AlbumRef, ArtistPage, BrowseItem, CollectionKind, CollectionPage, NextPage, Page,
    PlaylistChunk, Song, Suggestions, TopPage, UploadRows,
};
use crate::ytm::parser;
use serde_json::{Map, Value};
use std::collections::{BTreeMap, HashSet};
use std::sync::LazyLock;

use regex::Regex;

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

/// The list of a playlist's page.
pub(crate) fn playlist_shelf(res: &Value) -> Option<&Value> {
    find_first(res, "musicPlaylistShelfRenderer").or_else(|| find_first(res, "musicShelfRenderer"))
}

/// The token of the row that loads the next page.
fn continuation_item(res: &Value) -> Option<String> {
    let first = *find_all(res, "continuationItemRenderer").first()?;
    json::str_at(first_in(first, "continuationCommand"), &["token"])
}

fn episode_song(r: &Map<String, Value>) -> Option<Song> {
    parser::episode(r).map(|e| e.song)
}

/// A playlist page's songs and episodes, and the token of its next page.
pub fn playlist_songs(res: &Value) -> Page<Song> {
    let shelf = playlist_shelf(res);
    let items = json::arr(shelf, &["contents"])
        .map(|rows| {
            rows.iter()
                .filter_map(|row| {
                    let of = |key: &str| json::obj(Some(row), &[key]);
                    of("musicResponsiveListItemRenderer")
                        .and_then(parser::responsive)
                        .and_then(song_of)
                        .or_else(|| of("musicMultiRowListItemRenderer").and_then(episode_song))
                })
                .collect()
        })
        .unwrap_or_default();
    let next = parser::continuation(shelf).or_else(|| continuation_item(res));
    Page { items, next }
}

/// Each song's slot in an owned playlist, by its id; of a song that is in it twice, the first.
fn set_video_ids(node: Option<&Value>) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for (id, slot) in slots(node) {
        out.entry(id).or_insert(slot);
    }
    out
}

/// Every row's video id and slot in an owned playlist (`setVideoIdEntriesIn`). A row says it itself, or in its menu's
/// "Remove".
pub(crate) fn slots(node: Option<&Value>) -> Vec<(String, String)> {
    let mut out = Vec::new();
    let mut read = |r: &Map<String, Value>, played: Option<String>| {
        let of = |key: &str| json::str_at(r.get("playlistItemData"), &[key]);
        let filled = |slot: &String| !slot.trim().is_empty();
        let id = of("videoId").or(played);
        let said = id.clone().zip(of("playlistSetVideoId").filter(filled));
        let entry = said.or_else(|| {
            let edits = r.values().flat_map(|v| find_all(v, "playlistEditEndpoint"));
            let mut actions = edits
                .filter_map(|e| e.get("actions")?.as_array())
                .flatten()
                .map(Some);
            actions.find_map(|a| {
                let slot = json::str_at(a, &["setVideoId"]).filter(filled)?;
                Some((
                    json::str_at(a, &["removedVideoId"]).or_else(|| id.clone())?,
                    slot,
                ))
            })
        });
        out.extend(entry);
    };
    let rows = |key| node.map(|n| find_all(n, key)).unwrap_or_default();
    for r in rows("musicResponsiveListItemRenderer") {
        read(r, None);
    }
    for r in rows("musicMultiRowListItemRenderer") {
        read(r, parser::episode_id(r));
    }
    out
}

/// A page's header: what a playlist or an album says of itself.
fn header(res: &Value) -> Option<&Value> {
    find_first(res, "musicResponsiveHeaderRenderer")
        .or_else(|| find_first(res, "musicDetailHeaderRenderer"))
}

/// As Kotlin's `v.obj(key).text()`.
fn text_of(v: Option<&Value>, key: &str) -> Option<String> {
    json::text(json::at(v, &[key]))
}

fn thumbnail_of(v: Option<&Value>, key: &str) -> Option<String> {
    json::best_thumbnail(json::at(v, &[key]).filter(|v| v.is_object()))
}

fn within<'a>(v: Option<&'a Value>, key: &str) -> Option<&'a Value> {
    find_first(v?, key)
}

/// A header's description, a level down in the newer pages.
fn inner_description(header: Option<&Value>) -> Option<String> {
    let outer = json::at(header, &["description"]).filter(|v| v.is_object());
    json::text(within(outer, "description"))
}

/// The header's bookmark ("Save to library").
fn library_button(header: Option<&Value>) -> Option<&Value> {
    json::arr(header, &["buttons"])?
        .iter()
        .find_map(|b| b.get("toggleButtonRenderer").filter(|v| v.is_object()))
}

fn in_library(header: Option<&Value>, signed_in: bool) -> Option<bool> {
    let button = library_button(header).filter(|_| signed_in)?;
    Some(json::str_at(Some(button), &["isToggled"]).as_deref() == Some("true"))
}

/// A playlist's page. `id` with or without its "VL".
pub fn playlist(res: &Value, id: &str, signed_in: bool) -> CollectionPage {
    let id = id.strip_prefix("VL").unwrap_or(id);
    // The account's own playlists come with an edit header, and their visibility in it.
    let editable = find_first(res, "musicEditablePlaylistDetailHeaderRenderer");
    let owned = editable.is_some() && signed_in;
    let privacy = within(
        editable.filter(|_| owned),
        "musicPlaylistEditHeaderRenderer",
    )
    .and_then(|e| json::str_at(Some(e), &["privacy"]));
    let header = header(res);
    let for_later = id == "SE";
    let Page { items: songs, next } = playlist_songs(res);
    CollectionPage {
        id: id.to_owned(),
        kind: CollectionKind::Playlist,
        title: text_of(header, "title").unwrap_or_else(|| "Playlist".into()),
        subtitle: text_of(header, "straplineTextOne").unwrap_or_else(|| {
            let line = text_of(header, "subtitle").unwrap_or_default();
            without_privacy(line, privacy.as_deref())
        }),
        second_subtitle: text_of(header, "secondSubtitle").unwrap_or_default(),
        description: inner_description(header),
        thumbnail: thumbnail_of(header, "thumbnail"),
        songs,
        next,
        playlist_id: Some(id.to_owned()),
        artists: Vec::new(),
        track_plays: BTreeMap::new(),
        artist_thumbnail: None,
        owned,
        privacy,
        saved_to_library: in_library(header, signed_in && !owned && !for_later),
        set_video_ids: match owned || for_later && signed_in {
            true => set_video_ids(playlist_shelf(res)),
            false => BTreeMap::new(),
        },
        other_versions: Vec::new(),
        library_id: None,
        explicit: false,
    }
}

/// "Playlist • Private • 2026" without what the page says of its privacy elsewhere.
fn without_privacy(subtitle: String, privacy: Option<&str>) -> String {
    static SEPARATOR: LazyLock<Regex> = LazyLock::new(|| {
        Regex::new(r"[ \t\n\x0B\f\r]*[•·][ \t\n\x0B\f\r]*").expect("a fixed pattern")
    });
    let said = privacy.unwrap_or_default().to_lowercase();
    if !matches!(said.as_str(), "private" | "unlisted" | "public") {
        return subtitle;
    }
    let parts = SEPARATOR.split(&subtitle).map(str::trim);
    let parts = parts.filter(|p| {
        !p.is_empty() && !p.eq_ignore_ascii_case("playlist") && !p.eq_ignore_ascii_case(&said)
    });
    parts.collect::<Vec<_>>().join(" • ")
}

/// One more page of a long playlist.
pub fn playlist_page(res: &Value) -> PlaylistChunk {
    let episodes = find_all(res, "musicMultiRowListItemRenderer");
    let mut songs = songs(res);
    songs.extend(episodes.into_iter().filter_map(episode_song));
    PlaylistChunk {
        songs,
        next: continuation_item(res)
            .or_else(|| parser::continuation(find_first(res, "musicPlaylistShelfContinuation")))
            .or_else(|| parser::continuation(find_first(res, "musicShelfContinuation")))
            .or_else(|| parser::continuation(json::at(Some(res), &["continuationContents"]))),
        set_video_ids: set_video_ids(Some(res)),
    }
}

/// An album's own playlist ("OLAK5uy_…"). Its canonical address first: on a long page the first play button found can be
/// another album's.
fn album_playlist(res: &Value) -> Option<String> {
    let address = json::str_at(
        find_first(res, "microformatDataRenderer"),
        &["urlCanonical"],
    );
    let play = |v| json::str_at(within(v, "watchPlaylistEndpoint"), &["playlistId"]);
    address
        .and_then(|a| Some(a.split_once("list=")?.1.split('&').next()?.to_owned()))
        .filter(|id| !id.trim().is_empty())
        .or_else(|| play(header(res)))
        .or_else(|| play(Some(res)))
}

/// The playlist that has an album's songs, where its page lists music videos in their place (as YouTube does signed
/// out).
pub fn playlist_of_videos(res: &Value) -> Option<String> {
    album_playlist(res).filter(|_| songs(res).iter().any(|s| s.is_video))
}

/// For an album page that lists music videos, the song that its own playlist has in the place of each, by its place on
/// the page (Android's `pairAlbumTracks`).
fn pair_album_tracks(listed: &[Song], own: &[Song]) -> BTreeMap<usize, Song> {
    let videos = listed.iter().enumerate().filter(|(_, s)| s.is_video);
    if own.len() == listed.len() {
        return videos
            .map(|(i, video)| (i, video, &own[i]))
            .filter(|(_, v, song)| {
                !song.is_video && song.id != v.id && same_title(&v.title, &song.title)
            })
            .map(|(i, _, song)| (i, song.clone()))
            .collect();
    }
    // shortcut: only songs of the same title, the nearest length first; port `pickSongForVideo` when videos get their
    // songs elsewhere too.
    let mut taken = HashSet::new();
    videos
        .filter_map(|(i, video)| {
            let song = own
                .iter()
                .filter(|s| !s.is_video && s.id != video.id && !taken.contains(&s.id))
                .filter(|s| same_title(&video.title, &s.title))
                .min_by_key(|s| s.duration_sec.abs_diff(video.duration_sec))?;
            taken.insert(song.id.clone());
            Some((i, song.clone()))
        })
        .collect()
}

/// The same title, case, punctuation and spacing aside.
fn same_title(a: &str, b: &str) -> bool {
    static NOT_WORDS: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"[^\p{L}\p{N}]").expect("a fixed pattern"));
    let norm = |s: &str| NOT_WORDS.replace_all(&s.to_lowercase(), "").into_owned();
    !norm(a).is_empty() && norm(a) == norm(b)
}

/// An album's page. `own`: the songs of its [playlist_of_videos]; none leaves the videos where they are.
pub fn album(res: &Value, id: &str, own: &[Song], signed_in: bool) -> CollectionPage {
    let header = header(res);
    let title = text_of(header, "title").unwrap_or_else(|| "Album".into());
    let thumbnail = thumbnail_of(header, "thumbnail");
    let artists = parser::artists_from_runs(&json::runs(json::at(header, &["straplineTextOne"])));
    let listed = songs(res);
    let paired = pair_album_tracks(&listed, own);
    // A track played as its song keeps its play count under the song's id.
    let song_for: BTreeMap<&str, &str> = paired
        .iter()
        .map(|(i, song)| (listed[*i].id.as_str(), song.id.as_str()))
        .collect();
    let track_plays = find_all(res, "musicResponsiveListItemRenderer")
        .into_iter()
        .filter_map(|r| {
            let id = json::str_at(r.get("playlistItemData"), &["videoId"])?;
            let plays = parser::play_count(r)?;
            Some((
                song_for
                    .get(id.as_str())
                    .map_or(id.clone(), |s| (*s).into()),
                plays,
            ))
        })
        .collect();
    let songs = listed.iter().enumerate().map(|(i, page)| {
        let song = paired.get(&i);
        let mut track = song.unwrap_or(page).clone();
        // An album's tracks are its songs, those that YouTube types as music videos too.
        track.is_video = false;
        if track.artists.is_empty() {
            track.artists = artists.clone();
        }
        track.album = page.album.clone().or_else(|| {
            Some(AlbumRef {
                title: title.clone(),
                id: Some(id.to_owned()),
            })
        });
        track.thumbnail = page.thumbnail.clone().or_else(|| thumbnail.clone());
        track.explicit |= page.explicit;
        track.unavailable = page.unavailable;
        track
    });
    let button = library_button(header);
    CollectionPage {
        id: id.to_owned(),
        kind: CollectionKind::Album,
        subtitle: text_of(header, "straplineTextOne").unwrap_or_default(),
        second_subtitle: parser::canonical(&text_of(header, "subtitle").unwrap_or_default()),
        description: inner_description(header).or_else(|| text_of(header, "description")),
        songs: songs.collect(),
        next: None,
        playlist_id: album_playlist(res),
        track_plays,
        artist_thumbnail: thumbnail_of(header, "straplineThumbnail"),
        owned: false,
        privacy: None,
        saved_to_library: in_library(header, signed_in),
        set_video_ids: BTreeMap::new(),
        other_versions: parser::shelves(res)
            .into_iter()
            .find(|s| s.title.eq_ignore_ascii_case("Other versions"))
            .map(|s| s.items.into_iter().filter(|i| i.id() != id).collect())
            .unwrap_or_default(),
        library_id: ["defaultServiceEndpoint", "toggledServiceEndpoint"]
            .iter()
            .find_map(|e| {
                let like = within(json::at(button, &[e]), "likeEndpoint");
                json::str_at(like, &["target", "playlistId"])
            }),
        explicit: parser::has_explicit_badge(json::arr(header, &["subtitleBadge"])),
        title,
        thumbnail,
        artists,
    }
}

pub fn artist(res: &Value, id: &str) -> ArtistPage {
    let header = find_first(res, "musicImmersiveHeaderRenderer")
        .or_else(|| find_first(res, "musicVisualHeaderRenderer"))
        .or_else(|| find_first(res, "musicResponsiveHeaderRenderer"));
    let shelves = parser::shelves(res);
    let radio = within(header, "startRadioButton").or_else(|| find_first(res, "startRadioButton"));
    let radio = within(radio, "watchPlaylistEndpoint");
    let radio_list = json::str_at(radio, &["playlistId"]);
    // No radio of its own (common signed out): one from the artist's top song.
    let top_song = shelves
        .iter()
        .flat_map(|s| &s.items)
        .find_map(|i| match i {
            BrowseItem::Song { song, .. } if !song.is_video => Some(song.id.clone()),
            _ => None,
        })
        .filter(|_| radio_list.is_none());
    let play = within(header, "playButton");
    let shuffle = |key: &str| {
        json::str_at(within(play, "watchEndpoint"), &[key])
            .or_else(|| json::str_at(within(play, "watchPlaylistEndpoint"), &[key]))
    };
    let subscribe = within(header, "subscribeButtonRenderer");
    // "About" has the whole biography; the header's text is often just a promo line.
    let about = find_first(res, "musicDescriptionShelfRenderer");
    ArtistPage {
        id: id.to_owned(),
        name: text_of(header, "title").unwrap_or_else(|| "Artist".into()),
        thumbnail: thumbnail_of(header, "thumbnail")
            .or_else(|| thumbnail_of(header, "foregroundThumbnail")),
        description: text_of(about, "description")
            .filter(|t| !t.trim().is_empty())
            .or_else(|| text_of(header, "description")),
        views: text_of(about, "subheader").filter(|t| t.contains("view")),
        subscribers: text_of(header, "monthlyListenerCount")
            .or_else(|| json::text(within(header, "subscriberCountText")))
            .or_else(|| {
                let button = ["subscriptionButton", "subscribeButtonRenderer"];
                text_of(json::at(header, &button), "longSubscriberCountText")
            }),
        shelves,
        radio_playlist_id: radio_list.or_else(|| Some(format!("RDAMVM{}", top_song.as_ref()?))),
        radio_params: json::str_at(radio, &["params"]),
        radio_video_id: top_song,
        shuffle_playlist_id: shuffle("playlistId"),
        shuffle_video_id: json::str_at(within(play, "watchEndpoint"), &["videoId"]),
        shuffle_params: shuffle("params"),
        channel_id: json::str_at(subscribe, &["channelId"]),
        subscribed: json::str_at(subscribe, &["subscribed"]).as_deref() == Some("true"),
    }
}

/// Every song row of an answer (history, a page's songs).
pub fn songs(res: &Value) -> Vec<Song> {
    responsive_items(res).filter_map(song_of).collect()
}

/// The account's history as YouTube groups it, "Today", "Yesterday", "This week" (`historySections`); under "" when it
/// doesn't.
pub fn history(res: &Value) -> Vec<(String, Vec<Song>)> {
    let shelves = find_all(res, "musicShelfRenderer");
    let mut parts: Vec<_> = shelves
        .iter()
        .map(|s| {
            let title = json::text(s.get("title")).unwrap_or_default();
            (title, s.get("contents").map(songs).unwrap_or_default())
        })
        .collect();
    if shelves.is_empty() {
        parts.push((String::new(), songs(res)));
    }
    parts.retain(|(_, songs)| !songs.is_empty());
    parts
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
        title: text_of(
            find_first(songs, "musicQueueHeaderRenderer")
                .or_else(|| find_first(res, "musicQueueHeaderRenderer")),
            "subtitle",
        )
        .filter(|t| !t.trim().is_empty()),
        endless: json::str_at(find_first(songs, "playlistPanelRenderer"), &["isInfinite"])
            .as_deref()
            == Some("true"),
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

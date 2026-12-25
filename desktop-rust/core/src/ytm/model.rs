//! Port of Android's `Models.kt:9-108`: what the readers give. The serde output is the parity shape (snake_case, every
//! field written, `None` as `null`).

use serde::Serialize;
use std::collections::BTreeMap;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct ArtistRef {
    pub name: String,
    pub id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct AlbumRef {
    pub title: String,
    pub id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Song {
    pub id: String,
    pub title: String,
    pub artists: Vec<ArtistRef>,
    pub album: Option<AlbumRef>,
    pub duration_sec: u32,
    pub thumbnail: Option<String>,
    pub is_video: bool,
    pub explicit: bool,
    /// A podcast episode.
    pub is_episode: bool,
    /// An episode's show (its browse id, "MPSP…").
    pub podcast_id: Option<String>,
    /// Music the listener uploaded to YouTube Music.
    pub is_upload: bool,
    /// Not out yet, or not available on YouTube Music: shown dimmed and skipped when queueing. The id stays real.
    pub unavailable: bool,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum BrowseItem {
    /// `plays`: how often it was played, as a search result says ("189M plays", a video's "120M views").
    Song { song: Song, plays: Option<u64> },
    Album {
        id: String,
        title: String,
        subtitle: String,
        thumbnail: Option<String>,
        playlist_id: Option<String>,
    },
    Playlist {
        id: String,
        title: String,
        subtitle: String,
        thumbnail: Option<String>,
        /// Radio and mix lists are played through the watch endpoint, not browsed.
        is_mix: bool,
        seed_video_id: Option<String>,
        params: Option<String>,
        /// The listener's own playlist; false for one saved from someone else.
        owned: bool,
    },
    Artist {
        id: String,
        title: String,
        subtitle: String,
        thumbnail: Option<String>,
    },
    /// A podcast show: `id` is its browse id ("MPSP" + its playlist id).
    Podcast {
        id: String,
        title: String,
        subtitle: String,
        thumbnail: Option<String>,
    },
}

impl BrowseItem {
    pub fn id(&self) -> &str {
        match self {
            BrowseItem::Song { song, .. } => &song.id,
            BrowseItem::Album { id, .. }
            | BrowseItem::Playlist { id, .. }
            | BrowseItem::Artist { id, .. }
            | BrowseItem::Podcast { id, .. } => id,
        }
    }

    pub fn title(&self) -> &str {
        match self {
            BrowseItem::Song { song, .. } => &song.title,
            BrowseItem::Album { title, .. }
            | BrowseItem::Playlist { title, .. }
            | BrowseItem::Artist { title, .. }
            | BrowseItem::Podcast { title, .. } => title,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Page<T> {
    pub items: Vec<T>,
    pub next: Option<String>,
}

/// The unfiltered search's "Top result" card and the songs (not videos) on the same page.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct TopPage {
    pub card: Option<BrowseItem>,
    pub songs: Vec<BrowseItem>,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Suggestions {
    pub texts: Vec<String>,
    pub items: Vec<BrowseItem>,
}

/// One page of uploaded songs. `rows`: how many rows the answer had, readable or not. `entities`: each song's id to
/// delete it by, where its row's menu had one.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct UploadRows {
    pub items: Vec<Song>,
    pub rows: usize,
    pub next: Option<String>,
    pub entities: BTreeMap<String, String>,
}

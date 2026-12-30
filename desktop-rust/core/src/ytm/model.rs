//! Port of Android's `Models.kt:9-108`: what the readers give. The serde output is the parity shape (snake_case, every
//! field written, `None` as `null`).

use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::collections::{BTreeMap, HashSet};

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct ArtistRef {
    pub name: String,
    pub id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct AlbumRef {
    pub title: String,
    pub id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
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

impl Song {
    /// A song with only its id and title known.
    pub fn new(id: String, title: String) -> Song {
        Song {
            id,
            title,
            artists: Vec::new(),
            album: None,
            duration_sec: 0,
            thumbnail: None,
            is_video: false,
            explicit: false,
            is_episode: false,
            podcast_id: None,
            is_upload: false,
            unavailable: false,
        }
    }

    pub fn artist_text(&self) -> String {
        let names: Vec<&str> = self.artists.iter().map(|a| a.name.as_str()).collect();
        let all = names.join(", ");
        match all.trim().is_empty() {
            true => "Unknown artist".into(),
            false => all,
        }
    }
}

/// `hiRes` (`Models.kt`): a picture's address at `size` px a side, where its host serves sizes.
pub fn hi_res(url: &str, size: u32) -> String {
    if url.contains("googleusercontent.com") || url.contains("ggpht.com") {
        let sized = format!("=w{size}-h{size}-l90-rj");
        // The size comes last: "=w544-h544-l90-rj", or "=s576".
        return match url.rsplit_once('=') {
            Some((bare, old)) if is_size(old) => bare.to_owned() + &sized,
            _ => url.to_owned() + &sized,
        };
    }
    if url.contains("i.ytimg.com/vi/")
        && let Some((bare, name)) = url.rsplit_once('/')
        && let Some((kind, _)) = name.split_once("default.jpg")
        // "/default.jpg" alone stays as it is, as on Android.
        && !kind.is_empty()
        && kind.bytes().all(|b| matches!(b, b'a'..=b'z' | b'0'..=b'9' | b'_'))
    {
        return format!("{bare}/hqdefault.jpg");
    }
    url.to_owned()
}

/// "w544-h544…" or "s576…", up to the address's end.
fn is_size(text: &str) -> bool {
    let digits = |t: &str| t.bytes().take_while(u8::is_ascii_digit).count();
    let w = text.strip_prefix('w').is_some_and(|t| {
        let n = digits(t);
        n > 0 && t[n..].strip_prefix("-h").is_some_and(|t| digits(t) > 0)
    });
    !text.contains('/') && (w || text.strip_prefix('s').is_some_and(|t| digits(t) > 0))
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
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

    pub fn thumbnail(&self) -> Option<&str> {
        match self {
            BrowseItem::Song { song, .. } => song.thumbnail.as_deref(),
            BrowseItem::Album { thumbnail, .. }
            | BrowseItem::Playlist { thumbnail, .. }
            | BrowseItem::Artist { thumbnail, .. }
            | BrowseItem::Podcast { thumbnail, .. } => thumbnail.as_deref(),
        }
    }

    /// The line under the title; a song's is its artists.
    pub fn subtitle(&self) -> Cow<'_, str> {
        match self {
            BrowseItem::Song { song, .. } => song.artist_text().into(),
            BrowseItem::Album { subtitle, .. }
            | BrowseItem::Playlist { subtitle, .. }
            | BrowseItem::Artist { subtitle, .. }
            | BrowseItem::Podcast { subtitle, .. } => subtitle.into(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Page<T> {
    pub items: Vec<T>,
    pub next: Option<String>,
}

/// What YouTube Music lines up behind a song, or the next page of it.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct NextPage {
    pub songs: Vec<Song>,
    pub next: Option<String>,
    /// The lyrics tab ("MPLY…").
    pub lyrics_id: Option<String>,
    /// The Related tab ("MPTR…").
    pub related_id: Option<String>,
    /// The song of a music video, and the video of a song, by the id of the one in `songs`.
    pub counterparts: BTreeMap<String, Song>,
}

impl NextPage {
    /// Android's "Songs, not videos" (`NextResult.songsOnly`): a music video becomes its song, and one without a song
    /// is left out. If that would leave almost nothing, the songs stay as they were.
    pub fn songs_only(self) -> Vec<Song> {
        let mut seen = HashSet::new();
        let swapped: Vec<Song> = self
            .songs
            .iter()
            .filter_map(|s| match s.is_video && !s.is_episode {
                true => self.counterparts.get(&s.id).filter(|c| !c.is_video),
                false => Some(s),
            })
            .filter(|s| seen.insert(s.id.as_str()))
            .cloned()
            .collect();
        if swapped.len() < self.songs.len().min(3) {
            return self.songs;
        }
        swapped
    }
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

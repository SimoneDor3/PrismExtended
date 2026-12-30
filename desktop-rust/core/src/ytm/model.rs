//! Port of Android's `Models.kt:9-310`: what the readers give. The serde output is the parity shape (snake_case, every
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
    /// A tile of "Moods & genres": a page of shelves, opened with `params`.
    Mood {
        id: String,
        title: String,
        params: Option<String>,
        /// ARGB.
        color: u32,
    },
}

impl BrowseItem {
    pub fn id(&self) -> &str {
        match self {
            BrowseItem::Song { song, .. } => &song.id,
            BrowseItem::Album { id, .. }
            | BrowseItem::Playlist { id, .. }
            | BrowseItem::Artist { id, .. }
            | BrowseItem::Podcast { id, .. }
            | BrowseItem::Mood { id, .. } => id,
        }
    }

    pub fn title(&self) -> &str {
        match self {
            BrowseItem::Song { song, .. } => &song.title,
            BrowseItem::Album { title, .. }
            | BrowseItem::Playlist { title, .. }
            | BrowseItem::Artist { title, .. }
            | BrowseItem::Podcast { title, .. }
            | BrowseItem::Mood { title, .. } => title,
        }
    }

    pub fn thumbnail(&self) -> Option<&str> {
        match self {
            BrowseItem::Song { song, .. } => song.thumbnail.as_deref(),
            BrowseItem::Album { thumbnail, .. }
            | BrowseItem::Playlist { thumbnail, .. }
            | BrowseItem::Artist { thumbnail, .. }
            | BrowseItem::Podcast { thumbnail, .. } => thumbnail.as_deref(),
            BrowseItem::Mood { .. } => None,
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
            BrowseItem::Mood { .. } => "".into(),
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
    /// What it plays from ("My Supermix").
    pub title: Option<String>,
    /// A radio: its pages never end.
    pub endless: bool,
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

/// A row or grid of a page.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct Shelf {
    pub title: String,
    /// The small line over the title.
    pub strapline: Option<String>,
    pub items: Vec<BrowseItem>,
    /// Where "See all" leads.
    pub more_browse_id: Option<String>,
    pub more_params: Option<String>,
    /// YouTube's own grid, rather than a carousel.
    pub grid: bool,
    /// A carousel of song rows (a few per column) rather than cards: how YouTube Music lays out Quick picks.
    pub rows: bool,
    /// A few per column: how YouTube Music lays out Speed dial and Listen again, in any language.
    pub stacked: bool,
    /// Song rows that each play with their own radio: Quick picks, in any language.
    pub starts_radios: bool,
}

/// A podcast episode, with what a list shows beside it.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Episode {
    pub song: Song,
    /// "Oct 2", "1d ago".
    pub date: Option<String>,
    pub description: Option<String>,
    /// How much of it the account has heard on YouTube (0 to 1).
    pub progress: f64,
    pub played: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum CollectionKind {
    Album,
    Playlist,
}

/// An album's or a playlist's page.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct CollectionPage {
    pub id: String,
    pub kind: CollectionKind,
    pub title: String,
    pub subtitle: String,
    pub second_subtitle: String,
    pub description: Option<String>,
    pub thumbnail: Option<String>,
    pub songs: Vec<Song>,
    /// The token of a long playlist's next page.
    pub next: Option<String>,
    pub playlist_id: Option<String>,
    /// An album's artists, so their names can link to their pages.
    pub artists: Vec<ArtistRef>,
    /// How often each of an album's tracks was played on YouTube Music, by its id.
    pub track_plays: BTreeMap<String, u64>,
    /// The photo of an album's first artist.
    pub artist_thumbnail: Option<String>,
    /// A playlist the account made: it can be edited.
    pub owned: bool,
    /// An owned playlist's: "PRIVATE", "UNLISTED" or "PUBLIC".
    pub privacy: Option<String>,
    /// In the account's library; `None` when that isn't known or doesn't apply.
    pub saved_to_library: Option<bool>,
    /// Each song's slot in an owned playlist, needed to take it out or move it, by its id.
    pub set_video_ids: BTreeMap<String, String>,
    /// An album's "Other versions" (deluxe, clean, live).
    pub other_versions: Vec<BrowseItem>,
    /// The playlist that an album page's own library button saves (can differ from `playlist_id`).
    pub library_id: Option<String>,
    pub explicit: bool,
}

impl CollectionPage {
    /// An album's second line, "Album • 2026", split up.
    fn type_parts(&self) -> impl Iterator<Item = &str> {
        let album = self.kind == CollectionKind::Album;
        let line = if album { &self.second_subtitle } else { "" };
        line.split(" • ").map(str::trim)
    }

    /// "Album", "Single" or "EP".
    pub fn release_kind(&self) -> Option<&str> {
        self.type_parts()
            .find(|p| matches!(*p, "Album" | "Single" | "EP"))
    }

    pub fn year(&self) -> Option<u32> {
        self.type_parts()
            .filter(|p| p.len() == 4)
            .find_map(|p| p.parse().ok().filter(|y| (1900..=2100).contains(y)))
    }
}

/// One more page of a long playlist.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct PlaylistChunk {
    pub songs: Vec<Song>,
    pub next: Option<String>,
    pub set_video_ids: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
pub struct ArtistPage {
    pub id: String,
    pub name: String,
    pub thumbnail: Option<String>,
    pub description: Option<String>,
    pub subscribers: Option<String>,
    pub shelves: Vec<Shelf>,
    pub radio_playlist_id: Option<String>,
    pub shuffle_playlist_id: Option<String>,
    pub radio_params: Option<String>,
    /// The song that the radio starts from, where the page has no radio of its own.
    pub radio_video_id: Option<String>,
    pub shuffle_video_id: Option<String>,
    pub shuffle_params: Option<String>,
    /// "46,777,176,063 views".
    pub views: Option<String>,
    /// The channel to subscribe to (not always `id`, which can be the music "topic" channel).
    pub channel_id: Option<String>,
    pub subscribed: bool,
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

/// An album's standout tracks (`popularTracks`): played clearly more than its typical one, about a third of them at most,
/// and never more than five.
pub fn popular_tracks(plays: &BTreeMap<String, u64>) -> HashSet<String> {
    if plays.len() < 3 {
        return HashSet::new();
    }
    let mut most: Vec<(&String, u64)> = plays.iter().map(|(id, n)| (id, *n)).collect();
    most.sort_by_key(|(_, n)| std::cmp::Reverse(*n));
    // Kotlin's is the middle one from the least played up.
    let typical = most[most.len() - 1 - most.len() / 2].1.max(1);
    let cap = most.len().div_ceil(3).clamp(1, 5);
    let popular = most
        .into_iter()
        .take(cap)
        .filter(|(_, n)| *n >= typical.saturating_mul(2));
    popular.map(|(id, _)| id.clone()).collect()
}

/// `Releases.yearOf`: the first year in the line under it; 0 without one.
fn year_of(item: &BrowseItem) -> u32 {
    let line = item.subtitle();
    let words = line.split(|c: char| !(c.is_alphanumeric() || c == '_'));
    let year = |w: &str| w.len() == 4 && (w.starts_with("19") || w.starts_with("20"));
    words
        .filter(|w| year(w))
        .find_map(|w| w.parse().ok())
        .unwrap_or(0)
}

/// `Releases.newestFirst`: a row with albums, the newest first, in YouTube's order within a year.
pub fn newest_first(mut items: Vec<BrowseItem>) -> Vec<BrowseItem> {
    if items.iter().any(|i| matches!(i, BrowseItem::Album { .. })) {
        items.sort_by_key(|i| std::cmp::Reverse(year_of(i)));
    }
    items
}

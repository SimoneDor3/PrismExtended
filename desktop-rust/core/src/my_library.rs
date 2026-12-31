//! What the Library page shows, and what the listener arranges on it: Android's `LibraryRepository.kt` (order, pins, sorts,
//! albums and artists of the liked songs), the folders of `PrismLibrary.kt`, and the lists of `LibraryScreen.kt`.
//!
//! The account's lists are kept as last read, for when there is no network, in one row that goes with the account
//! ([crate::account::ACCOUNT_SCOPED]). Its liked songs stay in that row, apart from the likes this PC has: a list of them
//! that was cut short then takes nothing away.

use crate::account::PREFS_STORE;
use crate::db::{Db, DbError};
use crate::library::{LONGEST_NAME, SONG, is_own, plain, song};
use crate::like_waiting::{self, Waiting};
use crate::liked_merge;
use crate::sync::merge::{Typed, decode, favorites, pref, put_pref, same_playlist};
use crate::ytm::model::{BrowseItem, Song};
use crate::ytm::music::LikedRead;
use crate::ytm::search_rank::norm;
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::cmp::Reverse;
use std::collections::{HashMap, HashSet};

/// The account's lists, in the account's store.
const KEPT: &str = "library";
/// Android's own names (`library_order` of `LibraryRepository.kt`).
pub const ORDER_STORE: &str = "library_order";
pub const SETTINGS_STORE: &str = "settings";
/// What History shows of this PC.
// shortcut: only the latest plays are listed, page them when a listener misses the older ones.
const PLAYS: i64 = 1_000;
/// `LibraryTile.initial`, with Uploads, which only an account that has some shows.
const TILES: &str =
    "LIKED,DOWNLOADS,LOCAL,REPLAY,PODCASTS,TOGETHER,BLEND,RECOGNIZED,NEW_PLAYLIST,IMPORT,UPLOADS";
/// "A song and its video as one", on unless turned off.
const MERGE_VIDEOS: &str = "merge_liked_videos";
pub const NEW_PLAYLIST: &str = "NEW_PLAYLIST";
pub const UPLOADS: &str = "UPLOADS";

/// `LibTab`, without the ones for downloads and tags.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Hash)]
pub enum Tab {
    #[default]
    Playlists,
    Songs,
    Albums,
    Artists,
    History,
}

impl Tab {
    pub const ALL: [Tab; 5] = [
        Tab::Playlists,
        Tab::Songs,
        Tab::Albums,
        Tab::Artists,
        Tab::History,
    ];

    pub fn label(self) -> &'static str {
        match self {
            Tab::Playlists => "Playlists",
            Tab::Songs => "Songs",
            Tab::Albums => "Albums",
            Tab::Artists => "Artists",
            Tab::History => "History",
        }
    }

    /// Its name in Android's settings.
    pub fn name(self) -> String {
        self.label().to_uppercase()
    }

    /// Where its sort is kept.
    /// It shows covers, not songs.
    pub fn has_tiles(self) -> bool {
        matches!(self, Tab::Playlists | Tab::Albums | Tab::Artists)
    }

    pub fn sort_key(self) -> String {
        match self {
            Tab::Playlists => "playlist_sort".into(),
            tab => format!("sort:library:{}", tab.label().to_lowercase()),
        }
    }

    /// Its sorts, by Android's names, the usual one first.
    pub fn sorts(self) -> &'static [(&'static str, &'static str)] {
        match self {
            Tab::Playlists => &[
                ("LIBRARY", "Recent activity"),
                ("CUSTOM", "Your order"),
                ("TITLE", "Title"),
            ],
            Tab::Songs => &[
                ("RECENT", "Recently liked"),
                ("TITLE", "Title"),
                ("ARTIST", "Artist"),
                ("ALBUM", "Album"),
            ],
            Tab::Albums => &[
                ("LIBRARY", "Library order"),
                ("MOST", "Most songs"),
                ("TITLE", "Title"),
                ("ARTIST", "Artist"),
            ],
            Tab::Artists => &[
                ("LIBRARY", "Library order"),
                ("MOST", "Most songs"),
                ("NAME", "Name"),
            ],
            Tab::History => &[],
        }
    }
}

/// The account's lists as last read.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(default)]
pub struct Account {
    pub playlists: Vec<BrowseItem>,
    pub albums: Vec<BrowseItem>,
    pub artists: Vec<BrowseItem>,
    pub liked: Vec<Song>,
    /// It has music of its own there.
    pub uploads: bool,
    /// Likes and unlikes that no reading of the account has shown yet.
    pub waiting: Waiting,
    /// The playlists and albums just put in or taken out here, which the account's lists may not say yet.
    pub changes: Vec<Change>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Change {
    pub at: i64,
    pub item: BrowseItem,
    /// It was put in.
    pub here: bool,
}

/// How long a change made here stands without YouTube's lists saying the same (`LibraryRepository.PENDING_MS`).
const PENDING_MS: i64 = 10 * 60_000;

fn is_album(item: &BrowseItem) -> bool {
    matches!(item, BrowseItem::Album { .. })
}

impl Account {
    /// The account's playlists as just read, with what was changed here since
    /// (`LibraryRepository.mergePending`).
    pub fn playlists_came(&mut self, all: Vec<BrowseItem>, now_ms: i64) {
        self.playlists = self.merged(all, false, now_ms);
    }

    pub fn albums_came(&mut self, all: Vec<BrowseItem>, now_ms: i64) {
        self.albums = self.merged(all, true, now_ms);
    }

    fn merged(&mut self, mut all: Vec<BrowseItem>, albums: bool, now_ms: i64) -> Vec<BrowseItem> {
        let listed: HashSet<String> = all.iter().map(|i| plain(i.id()).to_owned()).collect();
        self.changes.retain(|c| {
            let said = listed.contains(plain(c.item.id())) == c.here;
            is_album(&c.item) != albums || !said && now_ms - c.at <= PENDING_MS
        });
        for c in self.changes.iter().filter(|c| is_album(&c.item) == albums) {
            match c.here {
                true => all.insert(0, c.item.clone()),
                false => all.retain(|i| plain(i.id()) != plain(c.item.id())),
            }
        }
        all
    }

    fn list_of(&mut self, item: &BrowseItem) -> &mut Vec<BrowseItem> {
        match is_album(item) {
            true => &mut self.albums,
            false => &mut self.playlists,
        }
    }

    fn changed(&mut self, item: &BrowseItem, here: bool, now_ms: i64) {
        self.changes
            .retain(|c| plain(c.item.id()) != plain(item.id()));
        self.changes.push(Change {
            at: now_ms,
            item: item.clone(),
            here,
        });
    }

    /// A playlist or an album comes to the top of its list.
    pub fn put(&mut self, item: BrowseItem, now_ms: i64) {
        self.changed(&item, true, now_ms);
        let list = self.list_of(&item);
        list.retain(|i| plain(i.id()) != plain(item.id()));
        list.insert(0, item);
    }

    /// Takes one out, and says where it was, for [Account::put_back].
    pub fn take_out(&mut self, item: &BrowseItem, now_ms: i64) -> Option<usize> {
        self.changed(item, false, now_ms);
        let list = self.list_of(item);
        let at = list
            .iter()
            .position(|i| plain(i.id()) == plain(item.id()))?;
        list.remove(at);
        Some(at)
    }

    /// YouTube didn't take it out.
    pub fn put_back(&mut self, item: BrowseItem, at: Option<usize>) {
        self.changes
            .retain(|c| plain(c.item.id()) != plain(item.id()));
        let list = self.list_of(&item);
        if let Some(at) = at
            && list.iter().all(|i| plain(i.id()) != plain(item.id()))
        {
            list.insert(at.min(list.len()), item);
        }
    }

    /// YouTube didn't put it in.
    pub fn forget(&mut self, id: &str) {
        let other = |i: &BrowseItem| plain(i.id()) != plain(id);
        self.changes.retain(|c| other(&c.item));
        self.playlists.retain(other);
        self.albums.retain(other);
    }

    pub fn rename(&mut self, id: &str, name: &str) {
        let made = self.changes.iter_mut().map(|c| &mut c.item);
        for item in self.playlists.iter_mut().chain(made) {
            if let BrowseItem::Playlist { id: its, title, .. } = item
                && plain(its) == plain(id)
            {
                *title = name.into();
            }
        }
    }

    /// The account's likes as just read. What was liked or unliked here and isn't there yet stays as the listener set it.
    pub fn likes_came(&mut self, read: LikedRead, now_ms: i64) -> like_waiting::Settle {
        let ids = |all: &[Song]| all.iter().map(|s| s.id.clone()).collect::<HashSet<_>>();
        let remote = ids(&read.songs);
        let settled = like_waiting::settle(&self.waiting, &remote, now_ms, read.complete);
        self.waiting = settled.still.clone();
        let set = |s: &Song| settled.still.get(&s.id).map(|w| w.liked);
        let before = std::mem::replace(&mut self.liked, read.songs);
        self.liked.retain(|s| set(s) != Some(false));
        let others = before.into_iter().filter(|s| !remote.contains(&s.id));
        let (waiting, others): (Vec<_>, Vec<_>) = others.partition(|s| set(s) == Some(true));
        self.liked.splice(0..0, waiting);
        if !read.complete {
            // Only the start of them came: what was here after it is still liked, as far as is known.
            self.liked.extend(others);
        }
        settled
    }
}

/// `PlaylistFolder`.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Folder {
    pub id: String,
    pub name: String,
    /// Playlists of every kind, by id.
    pub lists: Vec<String>,
}

impl Folder {
    /// `LibraryRepository.folderPin`.
    pub fn pin(&self) -> String {
        format!("folder:{}", self.id)
    }
}

/// One tile of a tab.
#[derive(Debug, Clone, PartialEq)]
pub enum Tile {
    New,
    Uploads,
    Folder(Folder),
    Item(BrowseItem),
}

#[derive(Debug, Clone, Default, PartialEq)]
pub struct Yours {
    pub signed_in: bool,
    /// Prism's own, then those saved here while signed out, then the account's: as "Recent activity" has them.
    pub playlists: Vec<BrowseItem>,
    pub folders: Vec<Folder>,
    /// The liked songs, the one liked last first.
    pub songs: Vec<Song>,
    /// The ids of all of them, those that don't show too.
    pub liked: HashSet<String>,
    pub albums: Vec<BrowseItem>,
    /// The starred ones first.
    pub artists: Vec<BrowseItem>,
    pub starred: HashSet<String>,
    pub uploads: bool,
    /// What was played, with its day; the last first, one after another only once.
    pub plays: Vec<(String, Song)>,
    /// How many liked songs an album or an artist has.
    counts: HashMap<String, usize>,
    /// [ORDER_STORE], and the settings that start with "library_", "home_" or "greeting_".
    kept: HashMap<String, Typed>,
}

impl Yours {
    pub fn text(&self, key: &str) -> Option<&str> {
        match self.kept.get(key) {
            Some(Typed::Str(t)) => Some(t),
            _ => None,
        }
    }

    /// One of the page's settings, just changed: shown before the database has it.
    pub fn set(&mut self, key: &str, value: Typed) {
        self.kept.insert(key.into(), value);
    }

    pub fn number(&self, key: &str) -> Option<i32> {
        match self.kept.get(key) {
            Some(Typed::Int(n)) => Some(*n),
            _ => None,
        }
    }

    pub fn flag(&self, key: &str, usual: bool) -> bool {
        match self.kept.get(key) {
            Some(Typed::Bool(on)) => *on,
            _ => usual,
        }
    }

    fn lines(&self, key: &str) -> Vec<&str> {
        let all = self.text(key).unwrap_or_default().split('\n');
        all.filter(|l| !l.trim().is_empty()).collect()
    }

    pub fn pinned(&self, id: &str) -> bool {
        self.lines("pinned").iter().any(|p| plain(p) == plain(id))
    }

    pub fn hidden(&self, id: &str) -> bool {
        self.lines("hidden_playlists").contains(&plain(id))
    }

    /// Whether Edit left the tab in the row.
    pub fn shows_tab(&self, tab: Tab) -> bool {
        let hidden = self.text("library_hidden_tabs").unwrap_or_default();
        tab == Tab::Playlists || !hidden.split(',').any(|t| t == tab.name())
    }

    pub fn shows_tile(&self, tile: &str) -> bool {
        let shown = self.text("library_tiles").unwrap_or(TILES);
        shown.split(',').any(|t| t == tile)
    }

    /// `library_hidden_tabs` and `library_tiles` with one put in or taken out.
    pub fn tabs_with(&self, tab: Tab, shown: bool) -> String {
        let hidden = self.text("library_hidden_tabs").unwrap_or_default();
        with(hidden, &tab.name(), !shown)
    }

    pub fn tiles_with(&self, tile: &str, shown: bool) -> String {
        with(self.text("library_tiles").unwrap_or(TILES), tile, shown)
    }

    /// Rows instead of covers. The PC's usual is the grid, where the phone's is the list.
    pub fn as_list(&self, tab: Tab) -> bool {
        let own = self.text("library_views").unwrap_or_default().split('|');
        let own = own
            .filter_map(|part| part.split_once('='))
            .find(|(t, _)| *t == tab.name());
        own.map(|(_, view)| view).or(self.text("library_view")) == Some("LIST")
    }

    /// `library_views` with this tab's view changed (`setLibraryViewOf`).
    pub fn views_with(&self, tab: Tab, list: bool) -> String {
        let name = tab.name();
        let own = self.text("library_views").unwrap_or_default().split('|');
        let others = own.filter(|p| p.split_once('=').is_some_and(|(t, _)| t != name));
        let mine = format!("{name}={}", if list { "LIST" } else { "GRID" });
        others.chain([mine.as_str()]).collect::<Vec<_>>().join("|")
    }

    /// The name of the tab's sort (`PlaylistSort` and its like).
    pub fn sort(&self, tab: Tab) -> &'static str {
        let kept = self.text(&tab.sort_key());
        let known = tab.sorts().iter().find(|(name, _)| Some(*name) == kept);
        match (known, tab) {
            (Some((name, _)), _) => name,
            (None, Tab::Playlists) if !self.lines("playlists").is_empty() => "CUSTOM",
            _ => tab.sorts().first().map_or("", |(name, _)| name),
        }
    }

    /// The playlists that aren't hidden, sorted, the pinned ones first; those in a folder too.
    pub fn sorted_playlists(&self) -> Vec<BrowseItem> {
        let shown = self.playlists.iter().filter(|i| !self.hidden(i.id()));
        let mut all: Vec<BrowseItem> = shown.cloned().collect();
        match self.sort(Tab::Playlists) {
            "CUSTOM" => all = in_order(all, &self.lines("playlists")),
            "TITLE" => all.sort_by_cached_key(|i| i.title().to_lowercase()),
            _ => {}
        }
        self.pinned_first(all)
    }

    fn pinned_first(&self, mut all: Vec<BrowseItem>) -> Vec<BrowseItem> {
        let pinned = self.lines("pinned");
        let rank = |id: &str| pinned.iter().position(|p| plain(p) == plain(id));
        all.sort_by_key(|i| rank(i.id()).unwrap_or(usize::MAX));
        all
    }

    /// The tiles of Playlists, Albums or Artists, in order.
    pub fn cells(&self, tab: Tab) -> Vec<Tile> {
        let items = |all: Vec<BrowseItem>| all.into_iter().map(Tile::Item).collect::<Vec<_>>();
        let count = |i: &BrowseItem| self.counts.get(i.id()).copied().unwrap_or(0);
        let not_starred = |i: &BrowseItem| !self.starred.contains(i.id());
        match tab {
            Tab::Playlists => {}
            Tab::Albums => {
                let mut all = self.albums.clone();
                match self.sort(tab) {
                    "MOST" => all.sort_by_key(|i| Reverse(count(i))),
                    "TITLE" => all.sort_by_cached_key(|i| i.title().to_lowercase()),
                    "ARTIST" => {
                        all.sort_by_cached_key(|i| (artist_of(i), i.title().to_lowercase()));
                    }
                    _ => {}
                }
                return items(self.pinned_first(all));
            }
            Tab::Artists => {
                let mut all = self.artists.clone();
                match self.sort(tab) {
                    "MOST" => all.sort_by_key(|i| (not_starred(i), Reverse(count(i)))),
                    "NAME" => {
                        let name = |i: &BrowseItem| norm(&artist_sort_key(i.title()));
                        all.sort_by_cached_key(|i| {
                            (not_starred(i), name(i), i.title().trim().to_lowercase())
                        });
                    }
                    _ => {}
                }
                return items(self.pinned_first(all));
            }
            Tab::Songs | Tab::History => return Vec::new(),
        }
        let pinned = self.lines("pinned");
        let rank = |f: &Folder| pinned.iter().position(|p| *p == f.pin());
        let (mut top, others): (Vec<_>, Vec<_>) = self
            .folders
            .iter()
            .cloned()
            .partition(|f| rank(f).is_some());
        top.sort_by_key(rank);
        let mut lists = items(self.sorted_playlists());
        // One in a folder shows only there.
        lists.retain(|c| !matches!(c, Tile::Item(i) if self.folder_of(i.id()).is_some()));
        let others: Vec<Tile> = others.into_iter().map(Tile::Folder).collect();
        let rest = match self.flag("library_folders_last", false) {
            true => [lists, others],
            false => [others, lists],
        };
        let mut out: Vec<Tile> = top.into_iter().map(Tile::Folder).collect();
        if self.shows_tile(NEW_PLAYLIST) {
            out.push(Tile::New);
        }
        if self.uploads && self.shows_tile(UPLOADS) {
            out.push(Tile::Uploads);
        }
        out.extend(rest.into_iter().flatten());
        out
    }

    pub fn folder(&self, id: &str) -> Option<&Folder> {
        self.folders.iter().find(|f| f.id == id)
    }

    pub fn folder_of(&self, list: &str) -> Option<&Folder> {
        let mut all = self.folders.iter();
        all.find(|f| f.lists.iter().any(|l| same_playlist(l, list)))
    }

    /// The playlists of a folder that are here, in its order.
    pub fn lists_in(&self, folder: &Folder) -> Vec<BrowseItem> {
        let here = |id: &String| self.playlists.iter().find(|i| same_playlist(i.id(), id));
        folder.lists.iter().filter_map(here).cloned().collect()
    }

    /// The liked songs as sorted.
    pub fn sorted_songs(&self) -> Vec<Song> {
        let mut all = self.songs.clone();
        let album = |s: &Song| s.album.as_ref().map(|a| a.title.to_lowercase());
        match self.sort(Tab::Songs) {
            "TITLE" => all.sort_by_cached_key(|s| s.title.to_lowercase()),
            "ARTIST" => all.sort_by_cached_key(|s| {
                let first = s.artists.first().map(|a| a.name.to_lowercase());
                (first.unwrap_or_default(), album(s).unwrap_or_default())
            }),
            // Those without an album last.
            "ALBUM" => {
                all.sort_by_cached_key(|s| (album(s).is_none(), album(s), s.title.to_lowercase()))
            }
            _ => {}
        }
        all
    }
}

fn with(names: &str, name: &str, on: bool) -> String {
    let mut all: Vec<&str> = names.split(',').collect();
    all.retain(|n| !n.is_empty() && *n != name);
    if on {
        all.push(name);
    }
    all.join(",")
}

/// `items` in the listener's order; those not placed yet lead (`LibraryRepository.inOrder`).
pub fn in_order(mut items: Vec<BrowseItem>, order: &[&str]) -> Vec<BrowseItem> {
    let at: HashMap<&str, usize> = order.iter().enumerate().map(|(i, id)| (*id, i)).collect();
    items.sort_by_key(|i| at.get(i.id()).map(|at| at + 1));
    items
}

/// `artistSortKey` (`LibraryFind.kt`): what comes before the first letter or digit is skipped, and "The ".
pub fn artist_sort_key(name: &str) -> String {
    let from_letter = |t: &str| t.find(char::is_alphanumeric).map(|i| t[i..].to_owned());
    // Kotlin's `trim` leaves invisible characters that aren't spaces, as Rust's does.
    let core = from_letter(name.trim()).unwrap_or_else(|| name.trim().to_owned());
    match core.get(..4) {
        Some(the) if core.len() > 4 && the.eq_ignore_ascii_case("the ") => {
            let rest = core[4..].trim_start();
            match from_letter(rest) {
                Some(rest) => rest,
                None if rest.is_empty() => core,
                None => rest.to_owned(),
            }
        }
        _ => core,
    }
}

/// The artist in an album's line, "Album • Daft Punk • 2013" (`artistOf`).
fn artist_of(album: &BrowseItem) -> String {
    let line = album.subtitle().to_lowercase();
    let mut parts = line.split(" • ");
    let by = parts.find(|p| !matches!(*p, "album" | "single" | "ep"));
    by.unwrap_or_default().to_owned()
}

pub fn count_of(n: usize, one: &str) -> String {
    let digits = n.to_string();
    let mut out = String::new();
    for (i, d) in digits.chars().enumerate() {
        if i > 0 && (digits.len() - i).is_multiple_of(3) {
            out.push(',');
        }
        out.push(d);
    }
    match n {
        1 => format!("1 {one}"),
        _ => format!("{out} {one}s"),
    }
}

/// The songs by a key of theirs, in the order the keys first come, those with most songs first.
fn grouped<'a>(songs: impl Iterator<Item = (&'a str, &'a Song)>) -> Vec<(String, Vec<&'a Song>)> {
    let mut at: HashMap<&str, usize> = HashMap::new();
    let mut out: Vec<(String, Vec<&Song>)> = Vec::new();
    for (key, song) in songs {
        let i = *at.entry(key).or_insert_with(|| {
            out.push((key.to_owned(), Vec::new()));
            out.len() - 1
        });
        out[i].1.push(song);
    }
    out.sort_by_key(|(_, songs)| Reverse(songs.len()));
    out
}

/// The albums the songs are from, most songs first (`LibraryRepository.albumsFrom`).
pub fn albums_from(songs: &[Song]) -> Vec<BrowseItem> {
    let of = |s: &'_ Song| s.album.as_ref().and_then(|a| a.id.as_deref()).is_some();
    let all = songs.iter().filter(|s| of(s) && !s.is_video);
    let all = all.filter_map(|s| Some((s.album.as_ref()?.id.as_deref()?, s)));
    let album = |(id, songs): (String, Vec<&Song>)| {
        let first = songs[0];
        let by = first.artists.first().map_or("", |a| a.name.as_str());
        BrowseItem::Album {
            id,
            title: first
                .album
                .as_ref()
                .map_or(String::new(), |a| a.title.clone()),
            subtitle: format!("{by} • {}", count_of(songs.len(), "song")),
            thumbnail: first.thumbnail.clone(),
            playlist_id: None,
        }
    };
    grouped(all).into_iter().map(album).collect()
}

/// The artists of the songs, most songs first (`LibraryRepository.artistsFrom`).
pub fn artists_from(songs: &[Song]) -> Vec<BrowseItem> {
    let of = |s| Song::artists_with_page(s).map(move |id| (id, s));
    let artist = |(id, songs): (String, Vec<&Song>)| {
        let mut all = songs[0].artists.iter();
        let name = all.find(|a| a.id.as_ref() == Some(&id));
        BrowseItem::Artist {
            title: name.map_or(String::new(), |a| a.name.clone()),
            id,
            subtitle: count_of(songs.len(), "song"),
            thumbnail: None,
        }
    };
    let all = grouped(songs.iter().flat_map(of));
    all.into_iter().map(artist).collect()
}

impl Song {
    fn artists_with_page(&self) -> impl Iterator<Item = &str> {
        self.artists.iter().filter_map(|a| a.id.as_deref())
    }
}

fn distinct(all: impl IntoIterator<Item = BrowseItem>) -> Vec<BrowseItem> {
    let mut seen = HashSet::new();
    let all = all.into_iter();
    all.filter(|i| seen.insert(i.id().to_owned())).collect()
}

// ---------------------------------------------------------------- reading

/// A preference that is text.
pub(crate) fn text(db: &Db, store: &str, key: &str) -> Result<Option<String>, DbError> {
    Ok(match pref(db, store, key)?.as_deref().and_then(decode) {
        Some(Typed::Str(text)) => Some(text),
        _ => None,
    })
}

pub fn account(db: &Db) -> Result<Account, DbError> {
    let kept = pref(db, PREFS_STORE, KEPT)?;
    Ok(match kept.as_deref().and_then(decode) {
        Some(Typed::Str(all)) => serde_json::from_str(&all).unwrap_or_default(),
        _ => Account::default(),
    })
}

pub(crate) fn keep_account(db: &Db, all: &Account, now_ms: i64) -> Result<(), DbError> {
    let all = format!("s:{}", json!(all));
    put_pref(db.conn(), PREFS_STORE, KEPT, &all, now_ms)
}

pub(crate) fn forget_account(db: &Db) -> Result<(), DbError> {
    let sql = "DELETE FROM prefs WHERE store = ?1 AND key = ?2";
    db.conn().execute(sql, [PREFS_STORE, KEPT])?;
    Ok(())
}

/// What the page shows: this PC's, and `account`'s when there is one.
pub fn read(
    db: &Db,
    account: Option<&Account>,
    hide_explicit: bool,
    now_ms: i64,
) -> Result<Yours, DbError> {
    let shown = |s: &Song| !(hide_explicit && s.explicit);
    let none = Account::default();
    let theirs = account.unwrap_or(&none);
    let mut songs = match account {
        // As on Android: signed in, what is liked is what the account likes.
        Some(a) => a.liked.clone(),
        None => liked(db)?,
    };
    let ids = songs.iter().map(|s| s.id.clone()).collect();
    songs.retain(shown);
    let kept = kept(db)?;
    if !matches!(kept.get(MERGE_VIDEOS), Some(Typed::Bool(false))) {
        songs = liked_merge::merge(songs);
    }
    let of_songs = artists_from(&songs);
    let mut albums = saved(db, "saved_albums")?;
    albums.extend(theirs.albums.iter().cloned());
    let mut playlists = own_playlists(db)?;
    if account.is_none() {
        playlists.extend(saved(db, "saved_playlists")?);
        albums.extend(albums_from(&songs));
    }
    let liked_music = |i: &BrowseItem| plain(i.id()) == "LM";
    playlists.extend(theirs.playlists.iter().filter(|i| !liked_music(i)).cloned());
    let stars = favorites(db)?;
    let starred: HashSet<String> = stars.iter().map(|f| f.id.clone()).collect();
    let stars = stars.into_iter().map(|f| BrowseItem::Artist {
        id: f.id,
        title: f.name,
        subtitle: "Favorite".into(),
        thumbnail: f.thumbnail,
    });
    let mut counts = HashMap::new();
    for song in &songs {
        let album = song.album.as_ref().and_then(|a| a.id.as_deref());
        for id in song.artists_with_page().chain(album) {
            *counts.entry(id.to_owned()).or_insert(0) += 1;
        }
    }
    Ok(Yours {
        signed_in: account.is_some(),
        playlists: distinct(playlists),
        folders: folders(db)?,
        albums: distinct(albums),
        artists: distinct(stars.chain(theirs.artists.iter().cloned()).chain(of_songs)),
        starred,
        liked: ids,
        uploads: theirs.uploads,
        plays: plays(db, now_ms)?,
        counts,
        kept,
        songs,
    })
}

fn liked(db: &Db) -> Result<Vec<Song>, DbError> {
    let mut q = db.conn().prepare_cached(&format!(
        "SELECT {SONG} FROM likes l JOIN songs s ON s.id = l.song_id WHERE l.deleted = 0 \
         ORDER BY l.liked_at DESC, l.song_id"
    ))?;
    let songs = q.query_map([], song)?;
    Ok(songs.collect::<Result<_, _>>()?)
}

/// Prism's own playlists, the one changed last first. Not the smart ones: what is in those comes from their rules.
fn own_playlists(db: &Db) -> Result<Vec<BrowseItem>, DbError> {
    let mut q = db.conn().prepare_cached(
        "SELECT p.id, p.title, (SELECT COUNT(*) FROM playlist_songs s WHERE s.playlist_id = p.id), \
         (SELECT s.thumbnail FROM playlist_songs ps JOIN songs s ON s.id = ps.song_id \
          WHERE ps.playlist_id = p.id AND s.thumbnail IS NOT NULL ORDER BY ps.position LIMIT 1) \
         FROM playlists p WHERE p.deleted = 0 AND p.smart_json IS NULL ORDER BY p.updated_at DESC, p.id",
    )?;
    let lists = q.query_map([], |r| {
        let n = r.get::<_, i64>(2)? as usize;
        Ok(BrowseItem::Playlist {
            id: r.get(0)?,
            title: r.get(1)?,
            subtitle: format!("Prism playlist • {}", count_of(n, "song")),
            thumbnail: r.get(3)?,
            is_mix: false,
            seed_video_id: None,
            params: None,
            owned: true,
        })
    })?;
    Ok(lists.collect::<Result<_, _>>()?)
}

/// `saved_albums` or `saved_playlists`, the one saved last first.
fn saved(db: &Db, table: &str) -> Result<Vec<BrowseItem>, DbError> {
    let albums = table == "saved_albums";
    let mut q = db.conn().prepare_cached(&format!(
        "SELECT id, title, subtitle, thumbnail FROM {table} WHERE deleted = 0 ORDER BY saved_at DESC, id"
    ))?;
    let all = q.query_map([], |r| {
        let (id, title): (String, String) = (r.get(0)?, r.get(1)?);
        let (subtitle, thumbnail) = (r.get(2)?, r.get(3)?);
        Ok(match albums {
            true => BrowseItem::Album {
                id,
                title,
                subtitle,
                thumbnail,
                playlist_id: None,
            },
            false => BrowseItem::Playlist {
                is_mix: crate::library::is_mix(&id),
                id,
                title,
                subtitle,
                thumbnail,
                seed_video_id: None,
                params: None,
                owned: false,
            },
        })
    })?;
    Ok(all.collect::<Result<_, _>>()?)
}

fn folders(db: &Db) -> Result<Vec<Folder>, DbError> {
    let mut q = db
        .conn()
        .prepare_cached("SELECT id, name FROM folders WHERE deleted = 0 ORDER BY created_at, id")?;
    let mut lists = db.conn().prepare_cached(
        "SELECT playlist_id FROM folder_playlists WHERE folder_id = ?1 ORDER BY position",
    )?;
    let all = q.query_map([], |r| {
        let id: String = r.get(0)?;
        Ok(Folder {
            lists: lists
                .query_map([&id], |r| r.get(0))?
                .collect::<Result<_, _>>()?,
            name: r.get(1)?,
            id,
        })
    })?;
    Ok(all.collect::<Result<_, _>>()?)
}

fn kept(db: &Db) -> Result<HashMap<String, Typed>, DbError> {
    let mut q = db.conn().prepare_cached(
        "SELECT key, value FROM prefs WHERE deleted = 0 \
         AND (store = ?1 OR store = ?2 AND (key = ?3 OR key LIKE 'library\\_%' ESCAPE '\\' \
         OR key LIKE 'home\\_%' ESCAPE '\\' OR key LIKE 'greeting\\_%' ESCAPE '\\'))",
    )?;
    let mut rows = q.query([ORDER_STORE, SETTINGS_STORE, MERGE_VIDEOS])?;
    let mut out = HashMap::new();
    while let Some(r) = rows.next()? {
        if let Some(value) = decode(&r.get::<_, String>(1)?) {
            out.insert(r.get(0)?, value);
        }
    }
    Ok(out)
}

/// The latest plays by day, in this PC's time; the same song again and again shows once (`historyByDay` of
/// `LibraryScreen.kt`, private there: its cases are in the tests by hand).
fn plays(db: &Db, now_ms: i64) -> Result<Vec<(String, Song)>, DbError> {
    // SQLite knows the PC's time zone.
    let mut q = db.conn().prepare_cached(&format!(
        "SELECT {SONG}, day, CAST(strftime('%w', day) AS INTEGER), \
         CAST(julianday(date(?1 / 1000, 'unixepoch', 'localtime')) - julianday(day) AS INTEGER) \
         FROM (SELECT song_id, played_at, date(played_at / 1000, 'unixepoch', 'localtime') AS day \
               FROM plays WHERE deleted = 0 ORDER BY played_at DESC LIMIT ?2) p \
         JOIN songs s ON s.id = p.song_id ORDER BY p.played_at DESC"
    ))?;
    let mut rows = q.query(params![now_ms, PLAYS])?;
    let mut out: Vec<(String, Song)> = Vec::new();
    while let Some(r) = rows.next()? {
        let (date, weekday, ago): (String, usize, i64) = (r.get(10)?, r.get(11)?, r.get(12)?);
        let day = day_name(&date, weekday, ago);
        let song = song(r)?;
        if !matches!(out.last(), Some((d, s)) if *d == day && s.id == song.id) {
            out.push((day, song));
        }
    }
    Ok(out)
}

/// "Today", "Yesterday", "Monday", then "3 March 2026". `date`: "2026-03-03".
fn day_name(date: &str, weekday: usize, ago: i64) -> String {
    const DAYS: [&str; 7] = [
        "Sunday",
        "Monday",
        "Tuesday",
        "Wednesday",
        "Thursday",
        "Friday",
        "Saturday",
    ];
    const MONTHS: [&str; 12] = [
        "January",
        "February",
        "March",
        "April",
        "May",
        "June",
        "July",
        "August",
        "September",
        "October",
        "November",
        "December",
    ];
    match (ago, DAYS.get(weekday)) {
        // A play from a clock that is ahead too.
        (..=0, _) => return "Today".into(),
        (1, _) => return "Yesterday".into(),
        (2..=6, Some(day)) => return (*day).into(),
        _ => {}
    }
    let parts: Vec<&str> = date.split('-').collect();
    let [year, month, day] = parts[..] else {
        return date.into();
    };
    let month = month.parse::<usize>().ok().and_then(|m| m.checked_sub(1));
    let month = month.and_then(|m| MONTHS.get(m));
    let day = day.trim_start_matches('0');
    month.map_or(date.into(), |month| format!("{day} {month} {year}"))
}

// ---------------------------------------------------------------- what the listener arranges

/// Keeps `value` as Android writes it. It stays on this PC until the settings sync.
pub fn keep(db: &Db, store: &str, key: &str, value: &Typed, now_ms: i64) -> Result<(), DbError> {
    let value = match value {
        Typed::Bool(on) => format!("b:{on}"),
        Typed::Int(n) => format!("i:{n}"),
        Typed::Long(n) => format!("l:{n}"),
        Typed::Float(n) => format!("f:{n}"),
        Typed::Str(t) => format!("s:{t}"),
        Typed::Set(all) => format!("ss:{}", json!(all)),
    };
    put_pref(db.conn(), store, key, &value, now_ms)
}

/// Puts `id` at the start of a list of [ORDER_STORE], or takes it out (`setPinned`, `setHidden`).
fn list_with(db: &Db, key: &str, id: &str, on: bool, now_ms: i64) -> Result<(), DbError> {
    let kept = pref(db, ORDER_STORE, key)?;
    let kept = match kept.as_deref().and_then(decode) {
        Some(Typed::Str(all)) => all,
        _ => String::new(),
    };
    let others = kept
        .split('\n')
        .filter(|l| !l.is_empty() && plain(l) != plain(id));
    let all: Vec<&str> = on.then_some(id).into_iter().chain(others).collect();
    keep(db, ORDER_STORE, key, &Typed::Str(all.join("\n")), now_ms)
}

/// Pins something to the top of its tab. `id`: an item's, or [Folder::pin].
pub fn pin(db: &Db, id: &str, on: bool, now_ms: i64) -> Result<(), DbError> {
    list_with(db, "pinned", id, on, now_ms)
}

/// Hides a playlist from Library without removing it.
pub fn hide(db: &Db, id: &str, on: bool, now_ms: i64) -> Result<(), DbError> {
    list_with(db, "hidden_playlists", plain(id), on, now_ms)
}

/// The listener's own order of the playlists, which is then their sort.
pub fn arrange(db: &mut Db, ids: &[String], now_ms: i64) -> Result<(), DbError> {
    let tx = db.conn_mut().transaction()?;
    let order = format!("s:{}", ids.join("\n"));
    put_pref(&tx, ORDER_STORE, "playlists", &order, now_ms)?;
    put_pref(&tx, ORDER_STORE, "playlist_sort", "s:CUSTOM", now_ms)?;
    tx.commit()?;
    Ok(())
}

/// A new folder with `list` in it (`createFolder`).
pub fn new_folder(db: &mut Db, name: &str, list: &str, now_ms: i64) -> Result<(), DbError> {
    let name: String = name.trim().chars().take(LONGEST_NAME).collect();
    let name = if name.is_empty() {
        "Folder".into()
    } else {
        name
    };
    let tx = db.conn_mut().transaction()?;
    let id: String = tx.query_row(
        "INSERT INTO folders (id, name, created_at, changed_at) \
         VALUES ('folder:' || lower(hex(randomblob(5))), ?1, ?2, ?2) RETURNING id",
        params![name, now_ms],
        |r| r.get(0),
    )?;
    place(&tx, list, Some(&id), now_ms)?;
    tx.commit()?;
    Ok(())
}

/// Puts a playlist into a folder, out of any other, or out of them all (`moveToFolder`). `false`: the folder is gone.
pub fn move_to(
    db: &mut Db,
    list: &str,
    folder: Option<&str>,
    now_ms: i64,
) -> Result<bool, DbError> {
    let tx = db.conn_mut().transaction()?;
    if let Some(folder) = folder {
        let sql = "SELECT 1 FROM folders WHERE id = ?1 AND deleted = 0";
        let here: Option<i64> = tx.query_row(sql, [folder], |r| r.get(0)).optional()?;
        if here.is_none() {
            return Ok(false);
        }
    }
    place(&tx, list, folder, now_ms)?;
    tx.commit()?;
    Ok(true)
}

fn place(tx: &Connection, list: &str, folder: Option<&str>, now_ms: i64) -> Result<(), DbError> {
    // With or without "VL", as `samePlaylist` has it.
    tx.execute(
        "UPDATE folders SET changed_at = ?2 WHERE deleted = 0 AND id IN \
         (SELECT folder_id FROM folder_playlists WHERE playlist_id IN (?1, 'VL' || ?1))",
        params![plain(list), now_ms],
    )?;
    tx.execute(
        "DELETE FROM folder_playlists WHERE playlist_id IN (?1, 'VL' || ?1)",
        [plain(list)],
    )?;
    if let Some(folder) = folder {
        tx.execute(
            "INSERT INTO folder_playlists (folder_id, position, playlist_id) VALUES (?1, \
             (SELECT COALESCE(MAX(position) + 1, 0) FROM folder_playlists WHERE folder_id = ?1), ?2)",
            params![folder, list],
        )?;
        let sql = "UPDATE folders SET changed_at = ?2 WHERE id = ?1";
        tx.execute(sql, params![folder, now_ms])?;
    }
    Ok(())
}

/// The folder goes; its playlists are back in the list (`deleteFolder`).
pub fn take_apart(db: &Db, folder: &str, now_ms: i64) -> Result<(), DbError> {
    let sql = "UPDATE folders SET deleted = 1, changed_at = ?2 WHERE id = ?1";
    db.conn().execute(sql, params![folder, now_ms])?;
    Ok(())
}

/// The id in a link to a playlist of YouTube's (Library's "Open a link").
pub fn linked_list(text: &str) -> Option<String> {
    let words = text.split_whitespace();
    let ours = |url: &url::Url| {
        let host = url.host_str().unwrap_or_default();
        matches!(url.scheme(), "http" | "https")
            && ["youtube.com", "youtu.be"]
                .iter()
                .any(|h| host == *h || host.strip_suffix(h).is_some_and(|sub| sub.ends_with('.')))
    };
    let url = words.filter_map(|w| url::Url::parse(w).ok()).find(ours)?;
    let (_, id) = url.query_pairs().find(|(k, _)| k == "list")?;
    let fits = |c: char| c.is_ascii_alphanumeric() || matches!(c, '-' | '_');
    let good = !id.is_empty() && id.len() <= 200 && id.chars().all(fits) && !is_own(&id);
    good.then(|| id.into_owned())
}

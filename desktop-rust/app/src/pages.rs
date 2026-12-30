//! What the album, artist and playlist pages do, without drawing them (`design/{album,artist,playlist}.md`): the pages
//! open over each other, their songs as sorted and searched, their menus, and what a press plays.

use crate::covers::LookOptions;
use crate::player::{self, Start};
use crate::search::reason;
use crate::theme::{Srgb, scheme_from_seed};
use crate::{Port, State};
use prism_core::library::{is_mix, is_own, is_saved, plain};
use prism_core::pages::{Ask, Collection, Page, Place, Radio};
use prism_core::player::queue::{Kind, Source};
use prism_core::search::Paging;
use prism_core::ytm::model::{BrowseItem, CollectionKind, CollectionPage, Song};
use rune::{LiveRegion, TextEdit, Tx};
use std::cell::Cell;
use std::collections::HashSet;
use std::rc::Rc;
use std::sync::Arc;

pub const BACK: &str = "page-back";
pub const MORE: &str = "page-more";
pub const FILTER: &str = "page-filter";
pub const SORT: &str = "page-sort";
/// How long a word about what was done stays.
pub const TOAST_MS: u64 = 4_000;

/// `SortMode`, without the ones that need genres or downloads.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Sort {
    #[default]
    Original,
    Title,
    Artist,
    Duration,
    Album,
}

impl Sort {
    const ALL: [Sort; 5] = [
        Sort::Original,
        Sort::Title,
        Sort::Artist,
        Sort::Duration,
        Sort::Album,
    ];

    fn label(self) -> &'static str {
        match self {
            Sort::Original => "Original order",
            Sort::Title => "Title",
            Sort::Artist => "Artist",
            Sort::Duration => "Duration",
            Sort::Album => "Album",
        }
    }
}

/// A page that is open.
pub struct Open {
    pub place: Place,
    /// What had the focus when it opened, and has it again after Back.
    from: Option<String>,
    pub filter: TextEdit,
    pub sort: Sort,
    /// All of About, or all of an artist's top songs.
    pub all: bool,
    /// How far it is scrolled, for coming back to it.
    pub scrolled: Rc<Cell<f32>>,
}

impl Open {
    pub fn new(place: Place, from: Option<String>) -> Open {
        Open {
            place,
            from,
            filter: TextEdit::default(),
            sort: Sort::default(),
            all: false,
            scrolled: Rc::default(),
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Menu {
    Song(Box<Song>),
    /// The page's own ⋯.
    Page,
    Sort,
    /// The playlists these songs can go to.
    Lists(Vec<Song>),
}

pub struct Popup {
    pub menu: Menu,
    /// What it stands beside, and what has the focus after it.
    pub anchor: String,
    pub back: String,
    /// The new playlist's name.
    pub name: TextEdit,
}

/// What a menu's line does.
#[derive(Debug, Clone, PartialEq)]
pub enum Act {
    PlayNext,
    AddToQueue,
    Radio,
    AddToPlaylist,
    Open(Place),
    Pin,
    Sort(Sort),
}

#[derive(Debug, Clone, PartialEq)]
pub struct Line {
    pub label: String,
    pub act: Act,
    pub enabled: bool,
    /// Of one choice among several, whether it is the one.
    pub chosen: Option<bool>,
}

/// A long list that plays before all of it is here (`LiveCollection.restAfter`).
struct Joining {
    place: Place,
    origin: String,
    /// The songs that were here when it was played, and those that joined since.
    seen: HashSet<String>,
}

impl Joining {
    fn new(place: &Place, origin: &str, here: &[Song]) -> Joining {
        Joining {
            place: place.clone(),
            origin: origin.into(),
            seen: here.iter().map(|s| s.id.clone()).collect(),
        }
    }
}

#[derive(Default)]
pub struct Pages {
    pub now: Arc<prism_core::pages::State>,
    pub open: Vec<Open>,
    pub popup: Option<Popup>,
    /// What was just done, and until when it shows.
    pub toast: Option<(String, u64)>,
    /// The top page's songs as they show: their places in it.
    rows: Vec<usize>,
    /// The top page's cover, and the colour it gives the playing song's title.
    accent: Option<(String, Option<Srgb>)>,
    /// The last radio's number, and whether it is still wanted.
    number: u64,
    awaited: bool,
    joining: Option<Joining>,
    /// For the screen reader, once.
    pub said: Option<String>,
}

static COMING: Page = Page::Coming;

impl Pages {
    pub fn top(&self) -> Option<&Open> {
        self.open.last()
    }

    /// What the top page shows.
    pub fn page(&self) -> &Page {
        let top = self.top().and_then(|o| self.now.page(&o.place));
        top.unwrap_or(&COMING)
    }

    pub fn collection(&self) -> Option<&Collection> {
        match self.page() {
            Page::Collection(c) => Some(c),
            _ => None,
        }
    }

    pub fn rows(&self) -> usize {
        self.rows.len()
    }

    /// The top page's songs as they show.
    fn shown(&self) -> Vec<Song> {
        let rows = (0..self.rows()).filter_map(|i| self.row(i));
        rows.map(|(_, s)| s.clone()).collect()
    }

    /// Row `i`: the song's place on the page, from 0, and the song.
    pub fn row(&self, i: usize) -> Option<(usize, &Song)> {
        let at = *self.rows.get(i)?;
        Some((at, self.collection()?.page.songs.get(at)?))
    }

    pub fn accent(&self) -> Option<Srgb> {
        self.accent.as_ref().and_then(|(_, a)| *a)
    }

    pub fn saved(&self) -> bool {
        let page = self.collection();
        page.is_some_and(|c| is_saved(&self.now.library, &c.page))
    }

    pub fn pinned(&self) -> bool {
        let pins = &self.now.library.pins;
        self.top().is_some_and(|o| pins.contains(&o.place.pin()))
    }

    /// Sorts and searches the top page's songs (`CollectionScreen.kt`): every word typed is in a song's title, artists or
    /// album.
    fn arrange(&mut self) {
        let (Some(open), Some(c)) = (self.top(), self.collection()) else {
            self.rows.clear();
            return;
        };
        let songs = &c.page.songs;
        let words = open.filter.text.to_lowercase();
        let words: Vec<&str> = words.split_whitespace().collect();
        let album = |s: &Song| s.album.as_ref().map_or("", |a| &a.title).to_lowercase();
        let has = |s: &Song| {
            let all = format!("{} {} {}", s.title, s.artist_text(), album(s)).to_lowercase();
            words.iter().all(|w| all.contains(w))
        };
        let shown = |i: &usize| words.is_empty() || has(&songs[*i]);
        let mut rows: Vec<usize> = (0..songs.len()).filter(shown).collect();
        match open.sort {
            Sort::Original => {}
            Sort::Title => rows.sort_by_cached_key(|i| songs[*i].title.to_lowercase()),
            Sort::Artist => rows.sort_by_cached_key(|i| songs[*i].artist_text().to_lowercase()),
            Sort::Duration => rows.sort_by_key(|i| songs[*i].duration_sec),
            Sort::Album => rows.sort_by_cached_key(|i| album(&songs[*i])),
        }
        self.rows = rows;
    }

    /// The lines of the menu that is open.
    pub fn lines(&self) -> Vec<Line> {
        let line = |label: &str, act: Act| Line {
            label: label.into(),
            act,
            enabled: true,
            chosen: None,
        };
        let Some(open) = self.top() else {
            return Vec::new();
        };
        let mut out = Vec::new();
        match self.popup.as_ref().map(|p| &p.menu) {
            Some(Menu::Song(song)) => {
                out.push(line("Play next", Act::PlayNext));
                out.push(line("Add to queue", Act::AddToQueue));
                out.push(line("Start radio", Act::Radio));
                out.push(line("Add to playlist", Act::AddToPlaylist));
                let artist = song.artists.iter().find_map(|a| a.id.clone());
                let album = song.album.as_ref().and_then(|a| a.id.clone());
                let artist = artist.map(|id| ("Go to artist", Place::Artist(id)));
                let album = album.map(|id| ("Go to album", Place::Album(id)));
                for (label, place) in artist.into_iter().chain(album) {
                    if place != open.place {
                        out.push(line(label, Act::Open(place)));
                    }
                }
            }
            Some(Menu::Page) => {
                if let Some(c) = self.collection() {
                    // Not half of a playlist that is still coming.
                    let whole = c.paging != Paging::Coming && self.rows() > 0;
                    let all = |label, act| Line {
                        enabled: whole,
                        ..line(label, act)
                    };
                    out.push(all("Play next", Act::PlayNext));
                    out.push(all("Add to queue", Act::AddToQueue));
                    if radio_of(&c.page).is_some() {
                        out.push(line("Start radio", Act::Radio));
                    }
                    out.push(all("Add to playlist", Act::AddToPlaylist));
                }
                let pin = match self.pinned() {
                    true => "Unpin from Home",
                    false => "Pin to Home",
                };
                out.push(line(pin, Act::Pin));
            }
            Some(Menu::Sort) => out.extend(Sort::ALL.map(|sort| Line {
                chosen: Some(sort == open.sort),
                ..line(sort.label(), Act::Sort(sort))
            })),
            Some(Menu::Lists(_)) | None => {}
        }
        out
    }

    /// Takes what the core has now, and says what to ask the player for because of it, and whether anything shown changed.
    pub(crate) fn observe(
        &mut self,
        now: &Arc<prism_core::pages::State>,
        port: &dyn Port,
        now_ms: u64,
    ) -> (Vec<player::Ask>, bool) {
        let mut asks = Vec::new();
        let toast = self.toast.take_if(|(_, until)| now_ms >= *until).is_some();
        let mut changed = toast;
        if !Arc::ptr_eq(&self.now, now) && self.now != *now {
            let before = std::mem::replace(&mut self.now, now.clone());
            changed = true;
            if before.word.0 != now.word.0 {
                self.tell(now.word.1.clone(), now_ms);
            }
            self.said_of_page(&before);
            asks.extend(self.radio_came(now_ms));
            asks.extend(self.rest_came());
            self.arrange();
        }
        (asks, changed | self.colour(port))
    }

    pub(crate) fn tell(&mut self, word: String, now_ms: u64) {
        self.said = Some(word.clone());
        self.toast = Some((word, now_ms + TOAST_MS));
    }

    /// The top page came, or didn't, since `before`.
    fn said_of_page(&mut self, before: &prism_core::pages::State) {
        let Some(open) = self.top() else {
            return;
        };
        if !matches!(before.page(&open.place), None | Some(Page::Coming)) {
            return;
        }
        let said = match self.page() {
            Page::Coming => return,
            Page::Collection(c) => c.page.title.clone(),
            Page::Artist(a) => a.page.name.clone(),
            Page::Failed(why) => {
                let why = reason(*why).unwrap_or_default();
                format!("{} {why}", didnt_load(&open.place))
            }
            Page::Gone => gone(&open.place).into(),
        };
        self.said = Some(said);
    }

    fn radio_came(&mut self, now_ms: u64) -> Option<player::Ask> {
        let came = self.now.radio.as_ref();
        let came = came.filter(|r| self.awaited && r.number == self.number)?;
        self.awaited = false;
        let (songs, source) = (came.songs.clone(), came.source.clone());
        match songs {
            Ok(songs) if !songs.is_empty() => {
                self.toast = None;
                Some(player::Ask::Start(Box::new(Start {
                    songs,
                    from: 0,
                    source,
                    shuffle: false,
                })))
            }
            Ok(_) => {
                self.tell("There is nothing to play there.".into(), now_ms);
                None
            }
            Err(why) => {
                let why = reason(why).map_or(String::new(), |r| format!(" {r}"));
                self.tell(format!("That didn't start.{why}"), now_ms);
                None
            }
        }
    }

    fn rest_came(&mut self) -> Option<player::Ask> {
        let j = self.joining.as_mut()?;
        let (songs, paging) = match self.now.page(&j.place) {
            Some(Page::Collection(c)) => (&c.page.songs, c.paging),
            Some(Page::Artist(a)) => (&a.all, a.paging),
            _ => {
                self.joining = None;
                return None;
            }
        };
        let fresh = songs.iter().filter(|s| j.seen.insert(s.id.clone()));
        let ask = player::Ask::Rest(j.origin.clone(), fresh.cloned().collect());
        if paging == Paging::Idle {
            self.joining = None;
        }
        Some(ask).filter(|a| !matches!(a, player::Ask::Rest(_, songs) if songs.is_empty()))
    }

    /// Takes the top cover's colour once it is here.
    fn colour(&mut self, port: &dyn Port) -> bool {
        let url = self.collection().and_then(|c| c.page.thumbnail.clone());
        let Some(url) = url else {
            return self.accent.take().is_some();
        };
        if self.accent.as_ref().is_some_and(|(of, _)| *of == url) {
            return false;
        }
        let had = self.accent.take().is_some();
        let Some(look) = port.look(&url, LookOptions::default()) else {
            return had;
        };
        let seed = look.and_then(|l| l.accent);
        // Light enough to read on the page, as every accent of a scheme is.
        self.accent = Some((
            url,
            seed.map(|seed| scheme_from_seed(seed, true, false).primary),
        ));
        true
    }

    /// Something else was started: a radio still on its way is not wanted, nor the rest of a list.
    pub(crate) fn other_music(&mut self) {
        self.awaited = false;
        self.joining = None;
    }
}

pub fn didnt_load(place: &Place) -> String {
    format!("This {} didn't load.", place.kind())
}

pub fn gone(place: &Place) -> &'static str {
    match place {
        Place::Album(_) => "This album is no longer available.",
        Place::Playlist(_) => "This playlist is no longer available.",
        Place::Artist(_) => "This artist is no longer available.",
    }
}

/// What a queue started from the page is known by (`QueueSource.id`).
fn origin(page: &CollectionPage) -> String {
    let id = page.playlist_id.as_deref().filter(|id| !id.is_empty());
    let own = plain(&page.id);
    id.unwrap_or(own).to_owned()
}

/// The radio of an album or a playlist. A mix is a radio already, and YouTube knows nothing of Prism's own playlists.
fn radio_of(page: &CollectionPage) -> Option<String> {
    let list = origin(page);
    let album = page.kind == CollectionKind::Album;
    let known = !is_own(&page.id) && !is_mix(&list) && !(album && page.playlist_id.is_none());
    known.then(|| format!("RDAMPL{list}"))
}

/// `item` has a page, or is a mix to play.
pub fn opens(item: &BrowseItem) -> bool {
    Place::of(item).is_some() || matches!(item, BrowseItem::Playlist { .. })
}

pub fn song_key(id: &str) -> String {
    format!("song-{id}")
}

impl State {
    /// Opens a page over what shows. `from` has the focus again once it closes.
    pub fn open_page(&mut self, place: Place, from: Option<String>, tx: &mut Tx) {
        let p = &mut self.pages;
        p.popup = None;
        if p.top().is_some_and(|o| o.place == place) {
            return;
        }
        self.port.pages(Ask::Open(place.clone()));
        p.open.push(Open::new(place, from));
        p.arrange();
        p.colour(&*self.port);
        tx.focus_when_shown(BACK, tx.focus_visible());
    }

    /// An album, artist or playlist opens; a mix plays; a song plays with its radio.
    pub(crate) fn open_or_play(&mut self, item: &BrowseItem, tx: &mut Tx) {
        match (Place::of(item), item) {
            (Some(place), _) => {
                let from = tx.focused().map(str::to_owned);
                self.open_page(place, from, tx);
            }
            (
                None,
                BrowseItem::Playlist {
                    id,
                    title,
                    seed_video_id,
                    params,
                    ..
                },
            ) => {
                let from = Radio {
                    list: plain(id).into(),
                    video: seed_video_id.clone(),
                    params: params.clone(),
                };
                self.start_radio(from, title.clone());
            }
            (None, BrowseItem::Song { song, .. }) if !song.unavailable => {
                self.ask(player::Ask::Radio(Box::new(song.clone())));
            }
            _ => {}
        }
    }

    pub(crate) fn go_back(&mut self, tx: &mut Tx) {
        let p = &mut self.pages;
        let Some(closed) = p.open.pop() else {
            return;
        };
        p.popup = None;
        if let Some(open) = p.open.last() {
            // The core keeps the last pages only.
            if p.now.page(&open.place).is_none() {
                self.port.pages(Ask::Open(open.place.clone()));
            }
            tx.scroll_to_instant(scroll_key(&open.place), 0.0, open.scrolled.get());
        }
        p.arrange();
        p.colour(&*self.port);
        if let Some(from) = closed.from {
            tx.focus_when_shown(from, tx.focus_visible());
        }
    }

    /// Back to the page of the rail under them all.
    pub(crate) fn close_pages(&mut self) {
        self.pages.open.clear();
        self.pages.popup = None;
    }

    pub(crate) fn load_again(&mut self, tx: &mut Tx) {
        if let Some(open) = self.pages.top() {
            self.port.pages(Ask::Open(open.place.clone()));
            tx.announce("Loading…", LiveRegion::Polite);
            // The button is gone while it loads.
            tx.focus(BACK, tx.focus_visible());
        }
    }

    pub(crate) fn load_rest(&mut self) {
        if let Some(open) = self.pages.top() {
            self.port.pages(Ask::More(open.place.clone()));
        }
    }

    pub(crate) fn filter_page(&mut self) {
        self.pages.arrange();
    }

    pub(crate) fn clear_filter(&mut self, tx: &mut Tx) {
        if let Some(open) = self.pages.open.last_mut() {
            open.filter.replace_text(String::new());
            self.pages.arrange();
            tx.focus(FILTER, tx.focus_visible());
        }
    }

    // ------------------------------------------------------------ playing

    /// Play, Shuffle, or a press on row `from` of an album or a playlist: its songs as they show.
    pub(crate) fn play_rows(&mut self, from: usize, shuffle: bool) {
        let p = &self.pages;
        let (Some(open), Some(c)) = (p.top(), p.collection()) else {
            return;
        };
        let songs = p.shown();
        if songs.is_empty() {
            return;
        }
        let origin = origin(&c.page);
        let joining =
            (c.paging != Paging::Idle).then(|| Joining::new(&open.place, &origin, &c.page.songs));
        let source = Source {
            kind: match c.page.kind {
                CollectionKind::Album => Kind::Album,
                CollectionKind::Playlist => Kind::Playlist,
            },
            title: c.page.title.clone(),
            origin: Some(origin),
        };
        self.ask(player::Ask::Start(Box::new(Start {
            songs,
            from,
            source,
            shuffle,
        })));
        self.pages.joining = joining;
    }

    /// Play on an artist's page: all their top songs. Those still on their way join, where Android waits 3 s for them.
    pub(crate) fn play_artist(&mut self) {
        let (Some(open), Page::Artist(a)) = (self.pages.top(), self.pages.page()) else {
            return;
        };
        let songs = if a.all.is_empty() { &a.top } else { &a.all };
        if songs.is_empty() {
            return self.shuffle_artist();
        }
        let joining =
            (a.paging == Paging::Coming).then(|| Joining::new(&open.place, open.place.id(), songs));
        let songs = songs.clone();
        self.start_top(songs, 0, false);
        self.pages.joining = joining;
    }

    /// The top songs that show, from the one at `from` (`ArtistScreen.kt`).
    pub(crate) fn play_top(&mut self, from: usize) {
        if let Page::Artist(a) = self.pages.page() {
            self.start_top(a.top.clone(), from, false);
        }
    }

    fn start_top(&mut self, songs: Vec<Song>, from: usize, shuffle: bool) {
        let Page::Artist(a) = self.pages.page() else {
            return;
        };
        let source = Source {
            kind: Kind::Playlist,
            title: format!("{}: Top songs", a.page.name),
            origin: Some(a.page.id.clone()),
        };
        self.ask(player::Ask::Start(Box::new(Start {
            songs,
            from,
            source,
            shuffle,
        })));
    }

    pub(crate) fn shuffle_artist(&mut self) {
        let Page::Artist(a) = self.pages.page() else {
            return;
        };
        match &a.page.shuffle_playlist_id {
            Some(list) => {
                let from = Radio {
                    list: list.clone(),
                    video: a.page.shuffle_video_id.clone(),
                    params: a.page.shuffle_params.clone(),
                };
                let name = a.page.name.clone();
                self.start_radio(from, name);
            }
            None if !a.top.is_empty() => self.start_top(a.top.clone(), 0, true),
            None => {}
        }
    }

    pub(crate) fn artist_radio(&mut self) {
        let Page::Artist(a) = self.pages.page() else {
            return;
        };
        if let Some(list) = &a.page.radio_playlist_id {
            let from = Radio {
                list: list.clone(),
                video: a.page.radio_video_id.clone(),
                params: a.page.radio_params.clone(),
            };
            let title = format!("{} mix", a.page.name);
            self.start_radio(from, title);
        }
    }

    fn start_radio(&mut self, from: Radio, title: String) {
        let p = &mut self.pages;
        // What plays now goes on until the radio is here, and may never be.
        p.number += 1;
        p.awaited = true;
        let source = Source {
            kind: Kind::Radio,
            title: title.clone(),
            origin: None,
        };
        self.port.pages(Ask::Radio {
            number: p.number,
            from,
            source,
        });
        p.tell(format!("Starting {title}…"), self.now_ms);
    }

    // ------------------------------------------------------------ the library

    pub(crate) fn save_page(&mut self) {
        if let Some(open) = self.pages.top() {
            let ask = Ask::Save(open.place.clone(), !self.pages.saved());
            self.port.pages(ask);
        }
    }

    pub(crate) fn follow(&mut self) {
        if let Some(open) = self.pages.top() {
            let on = self.pages.now.library.starred.contains(open.place.id());
            self.port.pages(Ask::Star(open.place.clone(), !on));
        }
    }

    pub(crate) fn pin_page(&mut self) {
        if let Some(open) = self.pages.top() {
            let ask = Ask::Pin(open.place.clone(), !self.pages.pinned());
            self.port.pages(ask);
        }
    }

    // ------------------------------------------------------------ the menus

    pub fn open_menu(&mut self, menu: Menu, anchor: String, back: String) {
        self.pages.popup = Some(Popup {
            menu,
            anchor,
            back,
            name: TextEdit::default(),
        });
    }

    /// The songs the open menu is about.
    fn menu_songs(&self) -> Vec<Song> {
        match self.pages.popup.as_ref().map(|p| &p.menu) {
            Some(Menu::Song(song)) => vec![(**song).clone()],
            Some(Menu::Page) => self.pages.shown(),
            _ => Vec::new(),
        }
    }

    pub(crate) fn act(&mut self, act: Act, tx: &mut Tx) {
        let songs = self.menu_songs();
        let Some(popup) = self.pages.popup.take() else {
            return;
        };
        match act {
            Act::PlayNext => {
                self.ask(player::Ask::PlayNext(songs));
                self.pages.tell("Playing next".into(), self.now_ms);
            }
            Act::AddToQueue => {
                self.ask(player::Ask::AddToQueue(songs));
                self.pages.tell("Added to queue".into(), self.now_ms);
            }
            Act::Radio => match popup.menu {
                Menu::Song(song) => self.ask(player::Ask::Radio(song)),
                _ => {
                    let page = self.pages.collection().map(|c| &c.page);
                    let radio = page.and_then(|p| Some((radio_of(p)?, p.title.clone())));
                    if let Some((list, title)) = radio {
                        let from = Radio {
                            list,
                            ..Radio::default()
                        };
                        self.start_radio(from, format!("{title} radio"));
                    }
                }
            },
            Act::AddToPlaylist => {
                self.open_menu(Menu::Lists(songs), popup.anchor, popup.back);
            }
            Act::Open(place) => self.open_page(place, Some(popup.back), tx),
            Act::Pin => self.pin_page(),
            Act::Sort(sort) => {
                if let Some(open) = self.pages.open.last_mut() {
                    open.sort = sort;
                }
                self.pages.arrange();
            }
        }
    }

    /// Adds the picker's songs to one of Prism's playlists, or, without one, to a new one of the name typed.
    pub(crate) fn add_to(&mut self, list: Option<String>) {
        let Some(popup) = self.pages.popup.take() else {
            return;
        };
        if let Menu::Lists(songs) = popup.menu {
            self.port.pages(match list {
                Some(list) => Ask::AddTo(list, songs),
                None => Ask::AddToNew(popup.name.text.clone(), songs),
            });
        }
    }
}

pub fn scroll_key(place: &Place) -> String {
    format!("page-{}-{}", place.kind(), place.id())
}

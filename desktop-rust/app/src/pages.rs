//! What the album, artist and playlist pages do, without drawing them (`design/{album,artist,playlist}.md`): the pages
//! open over each other, their songs as sorted and searched, what a press plays, and every page's menus, Library's too.

use crate::covers::LookOptions;
use crate::library::{COLUMN_CHOICES, COLUMNS, Grab, ROW, songs_of};
use crate::player::{self, Start};
use crate::shell::Dest;
use crate::theme::{Srgb, scheme_from_seed};
use crate::{Port, Screen, State, home, library};
use prism_core::library::{self as kept, is_mix, is_own, is_saved, plain};
use prism_core::my_library::{self, Folder, ORDER_STORE, Tab, Yours, count_of};
use prism_core::pages::{Ask, Collection, How, NewList, Page, Place, Radio};
use prism_core::player::queue::{Kind, Source};
use prism_core::search::Paging;
use prism_core::stream::is_video_id;
use prism_core::sync::merge::Typed;
use prism_core::ytm::model::{BrowseItem, CollectionKind, CollectionPage, Song};
use rune::{Key, KeyEvent, LiveRegion, TextEdit, Tx};
use std::cell::Cell;
use std::collections::HashSet;
use std::rc::Rc;
use std::sync::Arc;

pub const BACK: &str = "page-back";
pub const MORE: &str = "page-more";
/// The ⋯ of the player.
pub const PLAYER_MORE: &str = "player-more";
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
    /// A tile's: an album's, an artist's or a playlist's; a folder's.
    Item(BrowseItem),
    Folder(Folder),
    /// Library's options, what it shows, its order, and the playlists it hides.
    Options,
    Shown,
    LibrarySort(Tab),
    Hidden,
    /// The folders a playlist can go into, by its id.
    Folders(String),
    /// A link typed to open its playlist.
    Link,
    /// The name of a playlist to be made.
    NewList,
    /// The top page's name, description and who can open it.
    Edit,
    /// Asks before a playlist is deleted.
    Delete(BrowseItem),
}

/// Who can open a playlist of the account's: YouTube's word, Prism's, and what it means (`PlaylistPrivacy`).
pub const PRIVACIES: [(&str, &str, &str); 3] = [
    ("PRIVATE", "Private", "Only you can see it"),
    ("UNLISTED", "Unlisted", "Anyone with the link can open it"),
    ("PUBLIC", "Public", "Anyone can find it and open it"),
];

pub struct Popup {
    pub menu: Menu,
    /// What it stands beside, and what has the focus after it.
    pub anchor: String,
    pub back: String,
    /// The new playlist's or folder's name, or the link.
    pub name: TextEdit,
    /// The description of the playlist being edited.
    pub about: TextEdit,
    /// Of [PRIVACIES].
    pub privacy: &'static str,
    /// The three as the dialog opened with them.
    pub was: (String, String, &'static str),
    /// What was typed can't be used.
    pub wrong: bool,
}

/// What a menu's line does.
#[derive(Debug, Clone, PartialEq)]
pub enum Act {
    PlayNext,
    AddToQueue,
    Radio,
    AddToPlaylist,
    Like(bool),
    /// "Not for me", or no longer.
    Dislike(bool),
    /// Out of the playlist whose page this is, by the song's id.
    Remove(String),
    Edit,
    /// Deletes a playlist, or takes something out of the library.
    Delete(BrowseItem),
    Open(Place),
    Pin,
    Sort(Sort),
    /// With the songs of the tile.
    Gather(How),
    /// To the top of its tab in Library, or back.
    PinHere(String, bool),
    MoveTo(String),
    TakeOut(String),
    Hide(String, bool),
    TakeApart(String),
    SortBy(Tab, &'static str),
    Hidden,
    /// One of Library's settings: the menu stays, for the next one.
    Keep(&'static str, Typed),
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
    /// The song of the top page that the pointer holds, to move it.
    /// By its id, as its place may change meanwhile; and how far it has gone.
    pub grab: Option<(String, f32)>,
    /// What the listener changed here, by the ask's number, until the core has handled it.
    ahead: Vec<(u64, Ahead)>,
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
        let Some(page) = self.collection().map(|c| &c.page) else {
            return false;
        };
        let yours = &self.now.yours;
        let listed = || {
            let mut all = yours.playlists.iter().chain(&yours.albums);
            all.any(|i| plain(i.id()) == plain(&page.id))
        };
        is_saved(&self.now.library, page)
            || yours.signed_in && page.saved_to_library.unwrap_or_else(listed)
    }

    /// The top page is a playlist of the listener's.
    pub fn owned(&self) -> Option<&CollectionPage> {
        let page = self.collection().map(|c| &c.page);
        page.filter(|p| p.owned && p.kind == CollectionKind::Playlist)
    }

    /// Its songs can be moved: they show as the playlist has them.
    pub fn movable(&self) -> bool {
        let plainly = |o: &Open| o.sort == Sort::Original && o.filter.text.trim().is_empty();
        self.owned().is_some() && self.top().is_some_and(plainly) && self.rows() > 1
    }

    /// The held song's row now.
    fn held(&self) -> Option<Grab> {
        let (song, dy) = self.grab.as_ref().filter(|_| self.movable())?;
        let mut rows = (0..self.rows()).filter_map(|i| self.row(i));
        let from = rows.position(|(_, s)| s.id == *song)?;
        Some(Grab { from, dy: *dy })
    }

    /// Where the held song would land.
    fn landing(&self) -> Option<(usize, usize)> {
        let grab = self.held()?;
        let to = grab
            .from
            .saturating_add_signed((grab.dy / ROW).round() as isize);
        Some((grab.from, to.min(self.rows() - 1)))
    }

    /// How far row `i` stands aside for the held one, or has been carried itself.
    pub fn aside(&self, i: usize) -> f32 {
        let landing = self.landing();
        landing.map_or(0.0, |to| crate::library::stands_aside(i, to, self.held()))
    }

    /// The top page can have its own section on Home.
    pub fn pins(&self) -> bool {
        self.top().is_some_and(|o| {
            matches!(
                o.place,
                Place::Album(_) | Place::Playlist(_) | Place::Artist(_)
            )
        })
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

    pub fn liked(&self, song: &Song) -> bool {
        self.now.yours.liked.contains(&song.id)
    }

    /// The playlists that songs can go to, each with its id, name and size.
    pub fn takes_songs(&self) -> Vec<(&str, &str, String)> {
        let own = self.now.library.lists.iter();
        let own = own.map(|l| (&*l.id, &*l.title, count_of(l.songs, "song")));
        let theirs = self.now.yours.playlists.iter().filter(|i| {
            matches!(i, BrowseItem::Playlist { id, owned: true, is_mix: false, .. } if !is_own(id))
        });
        let theirs = theirs.map(|i| {
            let under = i.subtitle();
            let under = under.trim_start_matches("Playlist • ").to_owned();
            (i.id(), i.title(), under)
        });
        own.chain(theirs).collect()
    }

    /// The lines of the menu that is open.
    pub fn lines(&self) -> Vec<Line> {
        let line = |label: &str, act: Act| Line {
            label: label.into(),
            act,
            enabled: true,
            chosen: None,
        };
        let yours = &self.now.yours;
        let mut out = Vec::new();
        match self.popup.as_ref().map(|p| &p.menu) {
            Some(Menu::Song(song)) => {
                out.push(line("Play next", Act::PlayNext));
                out.push(line("Add to queue", Act::AddToQueue));
                out.push(line("Start radio", Act::Radio));
                let theirs = is_video_id(&song.id);
                if theirs {
                    let liked = self.liked(song);
                    out.push(line(like_words(liked), Act::Like(!liked)));
                }
                out.push(line("Add to playlist", Act::AddToPlaylist));
                // From its row, not from the player over the page.
                let row = self
                    .popup
                    .as_ref()
                    .is_some_and(|p| p.back == song_key(&song.id));
                if self.owned().is_some() && row {
                    out.push(line(
                        "Remove from this playlist",
                        Act::Remove(song.id.clone()),
                    ));
                }
                let artist = song.artists.iter().find_map(|a| a.id.clone());
                let album = song.album.as_ref().and_then(|a| a.id.clone());
                let artist = artist.map(|id| ("Go to artist", Place::Artist(id)));
                let album = album.map(|id| ("Go to album", Place::Album(id)));
                for (label, place) in artist.into_iter().chain(album) {
                    if self.top().is_none_or(|open| place != open.place) {
                        out.push(line(label, Act::Open(place)));
                    }
                }
                if theirs {
                    let not = self.now.library.disliked.contains(&song.id);
                    out.push(Line {
                        chosen: Some(not),
                        ..line("Not for me", Act::Dislike(!not))
                    });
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
                if self.pins() {
                    out.push(line(pin, Act::Pin));
                }
                if let Some(page) = self.owned() {
                    out.push(line("Edit details", Act::Edit));
                    out.push(line("Delete playlist", Act::Delete(kept::item(page))));
                }
            }
            Some(Menu::Sort) => {
                let now = self.top().map(|o| o.sort);
                out.extend(Sort::ALL.map(|sort| Line {
                    chosen: Some(Some(sort) == now),
                    ..line(sort.label(), Act::Sort(sort))
                }));
            }
            Some(Menu::Item(item)) => {
                if songs_of(item).is_some() {
                    out.extend(GATHERS.map(|(label, how)| line(label, Act::Gather(how))));
                }
                out.extend(
                    place_lines(yours, item)
                        .into_iter()
                        .map(|(l, act)| line(l, act)),
                );
                out.extend(leave_line(&self.now, item).map(|l| line(l, Act::Delete(item.clone()))));
            }
            Some(Menu::Folder(f)) => {
                let any = !yours.lists_in(f).is_empty();
                out.extend(GATHERS.map(|(label, how)| Line {
                    enabled: any,
                    ..line(label, Act::Gather(how))
                }));
                let (label, act) = pin_line(yours, &f.pin());
                out.push(line(label, act));
                out.push(line("Take the folder apart", Act::TakeApart(f.id.clone())));
            }
            Some(Menu::LibrarySort(tab)) => {
                let now = yours.sort(*tab);
                out.extend(tab.sorts().iter().map(|(name, label)| Line {
                    chosen: Some(*name == now),
                    ..line(label, Act::SortBy(*tab, name))
                }));
            }
            Some(Menu::Shown) => out.extend(shown_lines(yours)),
            Some(Menu::Options) => {
                let now = yours.number(COLUMNS).filter(|n| COLUMN_CHOICES.contains(n));
                let columns = |label: &str, n: Option<i32>| Line {
                    chosen: Some(now == n),
                    ..line(label, Act::Keep(COLUMNS, Typed::Int(n.unwrap_or(0))))
                };
                out.push(columns("As many columns as fit", None));
                out.extend(COLUMN_CHOICES.map(|n| columns(&format!("{n} columns"), Some(n))));
                for (label, key, usual) in [
                    ("Details under names", "library_subtitles", true),
                    ("Folders after playlists", "library_folders_last", false),
                ] {
                    let on = yours.flag(key, usual);
                    out.push(Line {
                        chosen: Some(on),
                        ..line(label, Act::Keep(key, Typed::Bool(!on)))
                    });
                }
                if yours.playlists.iter().any(|i| yours.hidden(i.id())) {
                    out.push(line("Hidden playlists", Act::Hidden));
                }
            }
            Some(Menu::Hidden) => {
                let hidden = yours.playlists.iter().filter(|i| yours.hidden(i.id()));
                out.extend(hidden.map(|i| {
                    let label = format!("Show {}", i.title());
                    line(&label, Act::Hide(i.id().into(), false))
                }));
            }
            Some(
                Menu::Lists(_)
                | Menu::Folders(_)
                | Menu::Link
                | Menu::NewList
                | Menu::Edit
                | Menu::Delete(_),
            )
            | None => {}
        }
        out
    }

    /// Shows what the listener changed at once: the next change, or a second press, may come before the core has answered.
    pub(crate) fn go_ahead(&mut self, ask: u64, change: Ahead) {
        change.make(Arc::make_mut(&mut self.now));
        self.ahead.push((ask, change));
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
        self.ahead.retain(|(n, _)| *n > now.handled);
        let mut new = now.clone();
        for (_, change) in &self.ahead {
            change.make(Arc::make_mut(&mut new));
        }
        if !Arc::ptr_eq(&self.now, &new) && self.now != new {
            let before = std::mem::replace(&mut self.now, new);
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
            Page::Items(i) => i.title.clone(),
            Page::Failed(why) => {
                let why = why.reason().unwrap_or_default();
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
        let (songs, source, how) = (came.songs.clone(), came.source.clone(), came.how);
        match songs {
            Ok(songs) if !songs.is_empty() && how == How::PlayNext => {
                self.tell(PLAYING_NEXT.into(), now_ms);
                Some(player::Ask::PlayNext(songs))
            }
            Ok(songs) if !songs.is_empty() && how == How::Queue => {
                self.tell(QUEUED.into(), now_ms);
                Some(player::Ask::AddToQueue(songs))
            }
            Ok(songs) if !songs.is_empty() => {
                self.toast = None;
                Some(player::Ask::Start(Box::new(Start {
                    songs,
                    from: 0,
                    source,
                    shuffle: how == How::Shuffle,
                })))
            }
            Ok(_) => {
                self.tell("There is nothing to play there.".into(), now_ms);
                None
            }
            Err(why) => {
                let why = why.reason().map_or(String::new(), |r| format!(" {r}"));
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

const PLAYING_NEXT: &str = "Playing next";
const QUEUED: &str = "Added to queue";

const GATHERS: [(&str, How); 4] = [
    ("Play", How::Play),
    ("Shuffle", How::Shuffle),
    ("Play next", How::PlayNext),
    ("Add to queue", How::Queue),
];

fn pin_line(yours: &Yours, id: &str) -> (&'static str, Act) {
    match yours.pinned(id) {
        true => ("Unpin", Act::PinHere(id.into(), false)),
        false => ("Pin to the top", Act::PinHere(id.into(), true)),
    }
}

/// Where something of the listener's stands in Library.
fn place_lines(yours: &Yours, item: &BrowseItem) -> Vec<(&'static str, Act)> {
    let id = item.id().to_owned();
    let among = |all: &[BrowseItem]| all.iter().any(|i| i.id() == id);
    let list = among(&yours.playlists);
    let mut out = Vec::new();
    if list || among(&yours.albums) || among(&yours.artists) {
        out.push(pin_line(yours, &id));
    }
    if list {
        out.push(("Move to a folder", Act::MoveTo(id.clone())));
        if yours.folder_of(&id).is_some() {
            out.push(("Take out of its folder", Act::TakeOut(id.clone())));
        }
        out.push(("Hide from Library", Act::Hide(id, true)));
    }
    out
}

pub fn like_words(liked: bool) -> &'static str {
    match liked {
        true => "Remove from liked songs",
        false => "Add to liked songs",
    }
}

/// How something in the library leaves it. An album that is only there for its liked songs can't.
fn leave_line(now: &prism_core::pages::State, item: &BrowseItem) -> Option<&'static str> {
    let (yours, id) = (&now.yours, item.id());
    match item {
        BrowseItem::Playlist { owned: true, .. } => Some("Delete playlist"),
        BrowseItem::Playlist { .. } => {
            let mut all = yours.playlists.iter();
            all.any(|i| i.id() == id).then_some("Remove from library")
        }
        BrowseItem::Album { .. } => {
            let there = yours.signed_in && yours.albums.iter().any(|i| i.id() == id);
            (there || now.library.albums.contains(id)).then_some("Remove from library")
        }
        _ => None,
    }
}

/// A change that shows before the core has made it.
#[derive(Debug, Clone)]
pub(crate) enum Ahead {
    Like(String, bool),
    Move {
        place: Place,
        song: String,
        before: Option<String>,
    },
    Keep(String, Typed),
}

impl Ahead {
    fn make(&self, now: &mut prism_core::pages::State) {
        match self {
            Ahead::Like(song, on) => {
                let liked = &mut Arc::make_mut(&mut now.yours).liked;
                match on {
                    true => liked.insert(song.clone()),
                    false => liked.remove(song),
                };
            }
            Ahead::Move {
                place,
                song,
                before,
            } => {
                // Only where the core will do the same.
                if let Some((_, Page::Collection(c))) =
                    now.pages.iter_mut().find(|(p, _)| p == place)
                    && (is_own(place.id()) || c.paging == Paging::Idle && !c.twice)
                {
                    let songs = &mut Arc::make_mut(c).page.songs;
                    kept::move_before(songs, |s| &s.id, song, before.as_deref());
                }
            }
            Ahead::Keep(key, value) => Arc::make_mut(&mut now.yours).set(key, value.clone()),
        }
    }
}

/// The tabs and tiles that Library can show, each of them on or off.
fn shown_lines(yours: &Yours) -> Vec<Line> {
    let line = |label: String, on: bool, act: Act| Line {
        label,
        act,
        enabled: true,
        chosen: Some(on),
    };
    let tabs = Tab::ALL.into_iter().filter(|t| *t != Tab::Playlists);
    let tabs = tabs.map(|tab| {
        let on = yours.shows_tab(tab);
        let hidden = Typed::Str(yours.tabs_with(tab, !on));
        line(
            tab.label().into(),
            on,
            Act::Keep("library_hidden_tabs", hidden),
        )
    });
    let tiles = [
        ("New playlist tile", my_library::NEW_PLAYLIST, true),
        ("Uploads tile", my_library::UPLOADS, yours.uploads),
    ];
    let tiles = tiles.into_iter().filter(|(_, _, here)| *here);
    let tiles = tiles.map(|(label, tile, _)| {
        let on = yours.shows_tile(tile);
        let shown = Typed::Str(yours.tiles_with(tile, !on));
        line(label.into(), on, Act::Keep("library_tiles", shown))
    });
    tabs.chain(tiles).collect()
}

pub fn didnt_load(place: &Place) -> String {
    format!("This {} didn't load.", place.kind())
}

pub fn gone(place: &Place) -> &'static str {
    match place {
        Place::Album(_) => "This album is no longer available.",
        Place::Playlist(_) => "This playlist is no longer available.",
        Place::Artist(_) => "This artist is no longer available.",
        Place::Folder(_) => "This folder is gone.\nIts playlists are back in Library.",
        Place::Uploads | Place::Shelf { .. } => "This list is no longer available.",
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
    let known = !list.is_empty()
        && !is_own(&page.id)
        && !is_mix(&list)
        && !(album && page.playlist_id.is_none());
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
        } else if self.screen == Screen::Home(Dest::Library) {
            tx.scroll_to_instant(library::PAGE, 0.0, self.library.scrolled.get());
        } else if self.screen == Screen::Home(Dest::Home) {
            tx.scroll_to_instant(home::PAGE, 0.0, self.home_scrolled.get());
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
        self.pages.grab = None;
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

    pub(crate) fn start_radio(&mut self, from: Radio, title: String) {
        let source = Source {
            kind: Kind::Radio,
            title: title.clone(),
            origin: None,
        };
        let number = self.wait_for_songs(format!("Starting {title}…"));
        self.port.pages(Ask::Radio {
            number,
            from,
            source,
        });
    }

    /// Has the songs of `from` read, and then what `how` says done with them.
    pub(crate) fn gather(&mut self, from: Vec<Place>, source: Source, how: How) {
        let title = &source.title;
        let number = self.wait_for_songs(match how {
            How::Play | How::Shuffle => format!("Starting {title}…"),
            How::PlayNext | How::Queue => format!("Adding {title}…"),
        });
        self.port.pages(Ask::Gather {
            number,
            from,
            source,
            how,
        });
    }

    /// What plays now goes on until the songs asked for are here, and they may never be. Their number.
    fn wait_for_songs(&mut self, word: String) -> u64 {
        let p = &mut self.pages;
        p.number += 1;
        p.awaited = true;
        p.tell(word, self.now_ms);
        p.number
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
            about: TextEdit::default(),
            privacy: PRIVACIES[0].0,
            was: Default::default(),
            wrong: false,
        });
    }

    /// Edit on a playlist of the listener's: what it says now, to be changed.
    pub(crate) fn edit_page(&mut self, anchor: String, back: String) {
        let Some(page) = self.pages.owned() else {
            return;
        };
        let (name, about) = (page.title.clone(), page.description.clone());
        let mut known = PRIVACIES.iter().map(|(p, ..)| *p);
        let privacy = known
            .find(|p| page.privacy.as_deref() == Some(p))
            .unwrap_or(PRIVACIES[0].0);
        self.open_menu(Menu::Edit, anchor, back);
        if let Some(p) = &mut self.pages.popup {
            p.name = TextEdit::new(&name);
            p.about = TextEdit::new(about.unwrap_or_default());
            p.privacy = privacy;
            p.was = (p.name.text.clone(), p.about.text.clone(), privacy);
        }
    }

    pub(crate) fn save_details(&mut self) {
        let (Some(popup), Some(open)) = (self.pages.popup.take(), self.pages.top()) else {
            return;
        };
        // Only what was changed: the rest may have changed under the dialog.
        let (name, about, privacy) = (&popup.name.text, &popup.about.text, popup.privacy);
        let ask = Ask::Describe {
            place: open.place.clone(),
            title: (*name != popup.was.0).then(|| name.clone()),
            about: (*about != popup.was.1).then(|| about.clone()),
            privacy: (privacy != popup.was.2).then(|| privacy.into()),
        };
        self.port.pages(ask);
    }

    /// Deletes what the open dialog is about. Its page, if it is the one that shows, closes.
    pub(crate) fn delete_it(&mut self, tx: &mut Tx) {
        let Some(Menu::Delete(item)) = self.pages.popup.take().map(|p| p.menu) else {
            return;
        };
        let its = |p: &CollectionPage| plain(&p.id) == plain(item.id());
        let shows = self.pages.owned().is_some_and(its);
        self.port.pages(Ask::Delete(item));
        if shows {
            self.go_back(tx);
        }
    }

    pub(crate) fn like(&mut self, song: Song, on: bool) {
        let change = Ahead::Like(song.id.clone(), on);
        let ask = self.port.pages(Ask::Like(Box::new(song), on));
        self.pages.go_ahead(ask, change);
    }

    // ------------------------------------------------------------ moving the songs of a playlist

    /// Moves row `from` to `to`, and says where it went.
    fn move_song(&mut self, from: usize, to: usize) -> Option<usize> {
        let p = &self.pages;
        let to = to.min(p.rows().checked_sub(1)?);
        if !p.movable() || from == to {
            return None;
        }
        let place = p.top()?.place.clone();
        let song = p.row(from)?.1.id.clone();
        let next = if to < from { to } else { to + 1 };
        let before = p.row(next).map(|(_, s)| s.id.clone());
        let ask = Ask::Reorder {
            place: place.clone(),
            song: song.clone(),
            before: before.clone(),
        };
        let ask = self.port.pages(ask);
        let change = Ahead::Move {
            place,
            song,
            before,
        };
        self.pages.go_ahead(ask, change);
        self.pages.arrange();
        Some(to)
    }

    pub(crate) fn drop_song(&mut self) {
        let landing = self.pages.landing();
        self.pages.grab = None;
        if let Some((from, to)) = landing {
            self.move_song(from, to);
        }
    }

    /// Alt with an arrow moves the song that has the focus.
    pub(crate) fn move_key(&mut self, i: usize, ev: &KeyEvent, tx: &mut Tx) -> bool {
        let to = match ev.key {
            Key::Down if ev.mods.alt => i + 1,
            Key::Up if ev.mods.alt => i.saturating_sub(1),
            _ => return false,
        };
        let count = self.pages.rows();
        if let Some(to) = self.move_song(i, to) {
            let word = format!("Moved to {} of {count}", to + 1);
            tx.announce(word, LiveRegion::Polite);
            if let (Some(open), Some((_, song))) = (self.pages.top(), self.pages.row(to)) {
                let key = song_key(&song.id);
                tx.scroll_into_view_in(scroll_key(&open.place), key.clone());
                tx.focus_when_shown(key, true);
            }
        }
        true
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
            Act::Gather(how) => match &popup.menu {
                Menu::Item(item) => self.gather_item(item, how),
                Menu::Folder(folder) => self.gather_folder(folder, how),
                _ => {}
            },
            Act::PinHere(id, on) => {
                self.port.pages(Ask::PinHere(id, on));
            }
            Act::MoveTo(list) => self.open_menu(Menu::Folders(list), popup.anchor, popup.back),
            Act::TakeOut(list) => {
                self.port.pages(Ask::MoveTo(list, None));
            }
            Act::Hide(id, on) => {
                self.port.pages(Ask::Hide(id, on));
            }
            Act::TakeApart(folder) => {
                self.port.pages(Ask::TakeApart(folder));
            }
            Act::SortBy(tab, name) => {
                let name = Typed::Str(name.into());
                self.port
                    .pages(Ask::Keep(ORDER_STORE, tab.sort_key(), name));
            }
            Act::Hidden => self.open_menu(Menu::Hidden, popup.anchor, popup.back),
            Act::Keep(key, value) => {
                self.keep(key, value);
                self.pages.popup = Some(popup);
            }
            Act::PlayNext => {
                self.ask(player::Ask::PlayNext(songs));
                self.pages.tell(PLAYING_NEXT.into(), self.now_ms);
            }
            Act::AddToQueue => {
                self.ask(player::Ask::AddToQueue(songs));
                self.pages.tell(QUEUED.into(), self.now_ms);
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
            Act::Like(on) => {
                if let Menu::Song(song) = popup.menu {
                    self.like(*song, on);
                }
            }
            Act::Dislike(on) => {
                if let Menu::Song(song) = popup.menu {
                    let plays = self.player.song().is_some_and(|now| now.id == song.id);
                    self.port.pages(Ask::Dislike(song, on));
                    // From the player, as on Android: on to the next.
                    if on
                        && plays
                        && popup.back == PLAYER_MORE
                        && !self.player.now.queue.upcoming().is_empty()
                    {
                        self.ask(player::Ask::Next);
                    }
                }
            }
            Act::Remove(song) => {
                if let Some(open) = self.pages.top() {
                    self.port.pages(Ask::Remove(open.place.clone(), song));
                }
            }
            Act::Edit => self.edit_page(popup.anchor, popup.back),
            Act::Delete(item) => match item {
                BrowseItem::Playlist { owned: true, .. } => {
                    self.open_menu(Menu::Delete(item), popup.anchor, popup.back);
                }
                item => {
                    self.port.pages(Ask::Delete(item));
                }
            },
            Act::Open(place) => {
                if self.player.open {
                    self.close_player(false, tx);
                }
                self.open_page(place, Some(popup.back), tx);
            }
            Act::Pin => self.pin_page(),
            Act::Sort(sort) => {
                if let Some(open) = self.pages.open.last_mut() {
                    open.sort = sort;
                }
                self.pages.arrange();
            }
        }
    }

    /// Adds the picker's songs to one of the playlists, or, without one, to a new one of the name typed.
    pub(crate) fn add_to(&mut self, list: Option<String>) {
        let Some(popup) = self.pages.popup.take() else {
            return;
        };
        if let Menu::Lists(songs) = popup.menu {
            self.port.pages(match list {
                Some(list) => Ask::AddTo(list, songs),
                None => Ask::AddToNew(
                    NewList {
                        name: popup.name.text.clone(),
                        privacy: popup.privacy.into(),
                    },
                    songs,
                ),
            });
        }
    }
}

pub fn scroll_key(place: &Place) -> String {
    format!("page-{}-{}", place.kind(), place.id())
}

//! What the Library page does, without drawing it (`design/library.md`): its tabs, what a press on a tile does, the
//! listener's own order, and what the options change.

use crate::home;
use crate::pages::{Ahead, Menu};
use crate::player::{self, Start};
use crate::shell::Dest;
use crate::{Choice, Screen, State};
use prism_core::library::{is_mix, plain};
use prism_core::my_library::{Folder, SETTINGS_STORE, Tab, Tile, Yours, linked_list};
use prism_core::pages::{Ask, How, NewList, Place, Radio};
use prism_core::player::queue::{Kind, Source};
use prism_core::sync::merge::Typed;
use prism_core::ytm::model::{BrowseItem, Song};
use rune::{Key, KeyEvent, LiveRegion, Tx};
use std::cell::Cell;
use std::rc::Rc;
use std::sync::Arc;

pub const PAGE: &str = "library-page";
pub const HEADING: &str = "home-heading";
/// The New playlist tile.
const NEW: &str = "tile-new";
pub const LINK: &str = "library-link";
pub const DONE: &str = "library-rearrange";
/// A playlist's row while they are rearranged.
pub const ROW: f32 = 58.0;
/// How many covers stand beside each other; none is as many as fit. Not Android's `library_columns`: two or three are
/// for a phone's width.
pub const COLUMNS: &str = "library_columns_pc";
pub const COLUMN_CHOICES: [i32; 5] = [3, 4, 5, 6, 8];

/// A line of History.
#[derive(Debug, Clone, PartialEq)]
pub enum Played {
    Day(String),
    Song(Box<Song>),
}

/// A row held by the pointer, and how far it has gone.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Grab {
    pub from: usize,
    pub dy: f32,
}

#[derive(Default)]
pub struct Library {
    pub tab: Tab,
    /// The tab's tiles, or its songs, or what was played: as they show.
    pub tiles: Vec<Tile>,
    pub songs: Vec<Song>,
    pub played: Vec<Played>,
    /// How many playlists there are, those in folders too.
    pub playlists: usize,
    /// History shows the account's rather than this PC's.
    pub of_account: bool,
    /// The playlists while the listener puts them in order.
    pub order: Option<Vec<BrowseItem>>,
    pub grab: Option<Grab>,
    pub scrolled: Rc<Cell<f32>>,
}

impl Library {
    /// Lays out what the core has now.
    pub(crate) fn arrange(&mut self, now: &prism_core::pages::State) {
        let yours = &now.yours;
        if !yours.shows_tab(self.tab) {
            self.tab = Tab::Playlists;
        }
        self.of_account &= yours.signed_in;
        self.tiles = yours.cells(self.tab);
        self.playlists = yours.sorted_playlists().len();
        self.songs.clear();
        self.played.clear();
        match self.tab {
            Tab::Songs => self.songs = yours.sorted_songs(),
            Tab::History if self.of_account => {
                let days = now.history.as_ref().and_then(|h| h.as_ref().ok());
                for (day, songs) in days.iter().flat_map(|d| d.iter()) {
                    if !day.is_empty() {
                        self.played.push(Played::Day(day.clone()));
                    }
                    let songs = songs.iter().map(|s| Played::Song(Box::new(s.clone())));
                    self.played.extend(songs);
                }
            }
            Tab::History => {
                let mut last = None;
                for (day, song) in &yours.plays {
                    if last != Some(day) {
                        self.played.push(Played::Day(day.clone()));
                        last = Some(day);
                    }
                    self.played.push(Played::Song(Box::new(song.clone())));
                }
            }
            _ => {}
        }
    }

    /// Where the held row would land.
    fn landing(&self, yours: &Yours) -> Option<(usize, usize)> {
        let grab = self.grab?;
        let rows = (grab.dy / ROW).round() as isize;
        let to = grab.from.saturating_add_signed(rows);
        Some((grab.from, self.within(grab.from, to, yours)?))
    }

    /// `to`, or the nearest place row `from` can have: the pinned ones stay above the others.
    fn within(&self, from: usize, to: usize, yours: &Yours) -> Option<usize> {
        let order = self.order.as_ref()?;
        let pinned = yours.pinned(order.get(from)?.id());
        let same = |i: &BrowseItem| yours.pinned(i.id()) == pinned;
        let first = order.iter().position(same)?;
        let last = order.iter().rposition(same)?;
        Some(to.clamp(first, last))
    }

    /// How far row `i` stands aside for the held one, or has been carried itself.
    pub fn aside(&self, i: usize, yours: &Yours) -> f32 {
        let landing = self.landing(yours);
        landing.map_or(0.0, |landing| stands_aside(i, landing, self.grab))
    }
}

/// How far row `i` stands from its place while row `from` is held over `to`.
pub(crate) fn stands_aside(i: usize, (from, to): (usize, usize), grab: Option<Grab>) -> f32 {
    match grab {
        Some(grab) if i == from => grab.dy,
        _ if from < i && i <= to => -ROW,
        _ if to <= i && i < from => ROW,
        _ => 0.0,
    }
}

/// What a tile is known by on the page.
pub fn id_of(tile: &Tile) -> String {
    match tile {
        Tile::New => "new".into(),
        Tile::Uploads => "uploads".into(),
        Tile::Folder(f) => f.pin(),
        Tile::Item(i) => i.id().into(),
    }
}

pub fn tile_key(tile: &Tile) -> String {
    format!("tile-{}", id_of(tile))
}

pub fn row_key(item: &BrowseItem) -> String {
    format!("arrange-{}", item.id())
}

/// The album or playlist whose songs `item` stands for.
pub fn songs_of(item: &BrowseItem) -> Option<Place> {
    Place::of(item).filter(|p| matches!(p, Place::Album(_) | Place::Playlist(_)))
}

impl State {
    fn yours(&self) -> &Yours {
        &self.pages.now.yours
    }

    pub(crate) fn show_tab(&mut self, tab: Tab, tx: &mut Tx) {
        self.library.tab = tab;
        self.library.order = None;
        self.library.arrange(&self.pages.now);
        self.library.scrolled.set(0.0);
        tx.scroll_to(PAGE, 0.0, 0.0);
    }

    pub(crate) fn show_history(&mut self, of_account: bool) {
        self.library.of_account = of_account;
        if of_account {
            self.port.pages(Ask::History);
        }
        self.library.arrange(&self.pages.now);
    }

    /// Reads the account again, after some of it didn't load.
    pub(crate) fn sync_again(&mut self, tx: &mut Tx) {
        match self.library.tab {
            Tab::History => self.show_history(true),
            _ => {
                self.port.pages(Ask::Sync);
            }
        }
        tx.announce("Loading…", LiveRegion::Polite);
    }

    pub(crate) fn press_tile(&mut self, tile: &Tile, tx: &mut Tx) {
        let key = tile_key(tile);
        match tile {
            Tile::New => self.open_menu(Menu::NewList, key.clone(), key),
            Tile::Uploads => self.open_page(Place::Uploads, Some(key), tx),
            Tile::Folder(f) => self.open_page(Place::Folder(f.id.clone()), Some(key), tx),
            Tile::Item(item) => self.open_or_play(item, tx),
        }
    }

    pub(crate) fn play_liked(&mut self, from: usize, shuffle: bool) {
        let songs = self.library.songs.clone();
        if songs.is_empty() {
            return;
        }
        self.ask(player::Ask::Start(Box::new(Start {
            songs,
            from,
            source: Source {
                kind: Kind::Library,
                title: "Liked songs".into(),
                origin: None,
            },
            shuffle,
        })));
    }

    pub(crate) fn gather_item(&mut self, item: &BrowseItem, how: How) {
        let Some(place) = songs_of(item) else {
            return;
        };
        let source = Source {
            kind: match place {
                Place::Album(_) => Kind::Album,
                _ => Kind::Playlist,
            },
            title: item.title().into(),
            origin: Some(plain(item.id()).into()),
        };
        self.gather(vec![place], source, how);
    }

    pub(crate) fn gather_folder(&mut self, folder: &Folder, how: How) {
        let lists = self.yours().lists_in(folder);
        let source = Source {
            kind: Kind::Library,
            title: folder.name.clone(),
            origin: None,
        };
        self.gather(lists.iter().filter_map(songs_of).collect(), source, how);
    }

    pub(crate) fn keep(&mut self, key: &str, value: Typed) {
        let ask = Ask::Keep(SETTINGS_STORE, key.into(), value.clone());
        let ask = self.port.pages(ask);
        self.pages.go_ahead(ask, Ahead::Keep(key.into(), value));
        self.library.arrange(&self.pages.now);
    }

    pub(crate) fn turn_view(&mut self) {
        let (tab, yours) = (self.library.tab, self.yours());
        let views = yours.views_with(tab, !yours.as_list(tab));
        self.keep("library_views", Typed::Str(views));
    }

    /// Opens the playlist of the link typed; what is no such link is said, and stays to be put right.
    pub(crate) fn open_link(&mut self, tx: &mut Tx) {
        let Some(popup) = &mut self.pages.popup else {
            return;
        };
        let Some(id) = linked_list(&popup.name.text) else {
            popup.wrong = true;
            return tx.announce(NO_LINK, LiveRegion::Assertive);
        };
        let back = popup.back.clone();
        if is_mix(&id) {
            self.pages.popup = None;
            let from = Radio {
                list: id,
                ..Radio::default()
            };
            return self.start_radio(from, "Mix".into());
        }
        self.open_page(Place::Playlist(id), Some(back), tx);
    }

    /// A new playlist, or a new folder with a playlist in it, of the name typed.
    pub(crate) fn make(&mut self, tx: &mut Tx) {
        let Some(popup) = self.pages.popup.take() else {
            return;
        };
        let name = popup.name.text.clone();
        match popup.menu {
            Menu::NewList => {
                let privacy = popup.privacy.into();
                self.port.pages(Ask::NewList(NewList { name, privacy }));
                // The button of an empty library goes as its first playlist comes.
                if popup.back != NEW {
                    tx.focus_when_shown(NEW, tx.focus_visible());
                }
            }
            Menu::Folders(list) => {
                self.port.pages(Ask::NewFolder(name, list));
            }
            _ => {}
        }
    }

    pub(crate) fn put_in_folder(&mut self, folder: String) {
        if let Some(Menu::Folders(list)) = self.pages.popup.take().map(|p| p.menu) {
            self.port.pages(Ask::MoveTo(list, Some(folder)));
        }
    }

    /// Pairs a phone to sign in, from Library or Home.
    pub(crate) fn sign_in_here(&mut self, tx: &mut Tx) {
        let from = match self.screen {
            Screen::Home(dest) => dest,
            _ => Dest::Home,
        };
        self.choose(Choice::SignIn);
        self.paired_from = Some(from);
        tx.focus_when_shown(LEAVE_PAIR, tx.focus_visible());
    }

    pub(crate) fn leave_pair(&mut self, tx: &mut Tx) {
        if let Some(dest) = self.paired_from.take() {
            self.port.close_pairing();
            self.screen = Screen::Home(dest);
            let from = match dest {
                Dest::Home => home::SIGN_IN,
                _ => "library-sign-in",
            };
            tx.focus_when_shown(from, tx.focus_visible());
        }
    }

    // ------------------------------------------------------------ the listener's own order

    /// Starts putting the playlists in order, or ends it: every move is kept as it is made.
    pub(crate) fn rearrange(&mut self) {
        let l = &mut self.library;
        l.grab = None;
        l.order = match l.order {
            Some(_) => None,
            None => Some(self.pages.now.yours.sorted_playlists()),
        };
    }

    pub(crate) fn move_list(&mut self, from: usize, to: usize) -> Option<usize> {
        let to = self.library.within(from, to, &self.pages.now.yours)?;
        let order = self.library.order.as_mut()?;
        if from != to {
            let item = order.remove(from);
            order.insert(to, item);
            let ids = order.iter().map(|i| i.id().to_owned()).collect();
            self.port.pages(Ask::Arrange(ids));
        }
        Some(to)
    }

    pub(crate) fn drop_list(&mut self) {
        let landing = self.library.landing(&self.pages.now.yours);
        self.library.grab = None;
        if let Some((from, to)) = landing {
            self.move_list(from, to);
        }
    }

    /// The arrows go through the rows, and with Alt move the one that has the focus.
    pub(crate) fn arrange_key(&mut self, i: usize, ev: &KeyEvent, tx: &mut Tx) -> bool {
        let beside = match ev.key {
            Key::Down => i + 1,
            Key::Up => i.saturating_sub(1),
            _ => return false,
        };
        let count = self.library.order.as_ref().map_or(0, Vec::len);
        let to = match ev.mods.alt {
            true => self.move_list(i, beside).unwrap_or(i),
            false => beside.min(count.saturating_sub(1)),
        };
        if ev.mods.alt {
            tx.announce(
                format!("Moved to {} of {count}", to + 1),
                LiveRegion::Polite,
            );
        }
        if let Some(item) = self.library.order.as_ref().and_then(|o| o.get(to)) {
            let key = row_key(item);
            tx.scroll_into_view_in(PAGE, key.clone());
            tx.focus_when_shown(key, true);
        }
        true
    }

    /// Library shows, or something in it may have changed.
    pub(crate) fn library_shown(&self) {
        self.port.pages(Ask::Shown);
    }

    pub(crate) fn library_came(&mut self, before: &Arc<prism_core::pages::State>) {
        let now = &self.pages.now;
        // Not compared by what it holds: it may be thousands of songs, and this runs on the UI's thread.
        let same = Arc::ptr_eq(&before.yours, &now.yours);
        if same && before.history == now.history {
            return;
        }
        self.library.arrange(now);
        if let Some(order) = &mut self.library.order {
            let lists = now.yours.sorted_playlists();
            let here = |i: &BrowseItem| order.iter().any(|o| o.id() == i.id());
            // One came or went; the listener's own move is there already.
            if lists.len() != order.len() || !lists.iter().all(here) {
                *order = lists;
                self.library.grab = None;
            }
        }
    }
}

pub const NO_LINK: &str = "That isn't a link to a playlist on YouTube.";
pub const LEAVE_PAIR: &str = "pair-leave";

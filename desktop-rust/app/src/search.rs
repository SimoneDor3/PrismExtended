//! What the Search page does, without drawing it: the box and its suggestions, which search is shown, and what a press on
//! a result means (`design/search.md`).
//!
//! A show has no page yet (S5): one picked from the suggestions or the landing page is searched by its name, and one among
//! the results only shows.

use crate::pages::opens;
use crate::player::{self, Start};
use crate::shell::Dest;
use crate::{Screen, State};
use prism_core::player::queue::{Kind, Source};
use prism_core::search::{Ask, Found, LONGEST, Results, Trouble, is_video};
use prism_core::ytm::model::{BrowseItem, Song};
use prism_core::ytm::req::SearchFilter;
use rune::{Key, KeyEvent, LiveRegion, TextEdit, Tx};
use std::sync::Arc;

pub const BOX: &str = "search-box";
pub const PAGE: &str = "search-page";
/// How many recent searches show before "Show all".
pub const SEARCHES_SHOWN: usize = 12;

/// The chips, in the mockup's order.
pub const FILTERS: [(SearchFilter, &str); 6] = [
    (SearchFilter::Top, "All"),
    (SearchFilter::Songs, "Songs"),
    (SearchFilter::Albums, "Albums"),
    (SearchFilter::Artists, "Artists"),
    (SearchFilter::Playlists, "Playlists"),
    (SearchFilter::Podcasts, "Podcasts"),
];

/// The search whose results the page shows, or waits for.
#[derive(Debug, Clone, PartialEq)]
pub struct Asked {
    pub number: u64,
    pub query: String,
    pub filter: SearchFilter,
}

/// A line under the box.
#[derive(Debug, Clone, PartialEq)]
pub enum Pick {
    Text(String),
    /// What is in the box itself.
    Typed(String),
    Item(BrowseItem),
}

impl Pick {
    pub fn key(&self) -> String {
        match self {
            Pick::Text(t) => format!("suggested-{t}"),
            Pick::Typed(_) => "suggested-as-typed".into(),
            Pick::Item(i) => format!("suggested-item-{}", i.id()),
        }
    }
}

#[derive(Default)]
pub struct Search {
    pub edit: TextEdit,
    /// The suggestions may show: the listener types, or asked for them with ↓.
    pub open: bool,
    /// The key of the suggestion ↑ and ↓ are on.
    pub picked: Option<String>,
    pub asked: Option<Asked>,
    /// Every recent search shows, not only the last ones.
    pub all: bool,
    pub now: Arc<prism_core::search::State>,
    /// The last search's number.
    number: u64,
    /// For the screen reader, once.
    pub said: Option<String>,
}

impl Search {
    /// The lines under the box; none while it is closed. With nothing to suggest, what is typed can be searched for.
    pub fn picks(&self) -> Vec<Pick> {
        if !self.open {
            return Vec::new();
        }
        let s = &self.now.suggestions;
        let texts = s.texts.iter().cloned().map(Pick::Text);
        let mut all: Vec<Pick> = texts
            .chain(s.items.iter().cloned().map(Pick::Item))
            .collect();
        let typed = self.edit.text.trim();
        if all.is_empty() && self.asked.is_none() && !typed.is_empty() {
            all.push(Pick::Typed(typed.to_owned()));
        }
        all
    }

    /// The results of the search the page is on; `None` while they are on their way.
    pub fn results(&self) -> Option<&Results> {
        let number = self.asked.as_ref()?.number;
        self.now.results.as_ref().filter(|r| r.number == number)
    }

    pub fn waiting(&self) -> bool {
        self.asked.is_some() && self.results().is_none()
    }

    /// One kind's results, when that is what shows.
    pub fn list(&self) -> &[BrowseItem] {
        match self.results().map(|r| &r.found) {
            Some(Found::List(items)) => items,
            _ => &[],
        }
    }

    /// Takes what the core has now; whether anything of the page changed.
    pub fn observe(&mut self, now: &Arc<prism_core::search::State>, shown: bool) -> bool {
        if Arc::ptr_eq(&self.now, now) || self.now == *now {
            return false;
        }
        let waited = self.waiting();
        self.now = now.clone();
        if waited && shown {
            self.said = self.outcome();
        }
        let picks = self.picks();
        self.picked
            .take_if(|key| !picks.iter().any(|p| p.key() == *key));
        true
    }

    /// What came of the search, in words.
    fn outcome(&self) -> Option<String> {
        let query = &self.asked.as_ref()?.query;
        Some(match &self.results()?.found {
            Found::Failed(t) => match reason(*t) {
                Some(why) => format!("{FAILED} {why}"),
                None => FAILED.into(),
            },
            found if found.is_empty() => nothing(query),
            Found::Top(top) => match &top.top {
                Some(best) => format!("Results for {query}. Top result: {}", best.title()),
                None => format!("Results for {query}"),
            },
            Found::List(_) => format!("Results for {query}"),
        })
    }
}

pub const FAILED: &str = "Search didn't load.";

/// What the listener can know about a search that didn't load.
pub fn reason(t: Trouble) -> Option<&'static str> {
    match t {
        Trouble::Offline => Some("There is no network connection."),
        Trouble::Refused => {
            Some("YouTube Music is turning away requests from this network for now.")
        }
        Trouble::Other => None,
    }
}

pub fn nothing(query: &str) -> String {
    format!("Nothing found for “{query}”.\nCheck the spelling or try fewer words.")
}

/// A song that can be played: not a music video, which the PC doesn't play yet, and not one that is greyed out.
pub fn playable(item: &BrowseItem) -> Option<&Song> {
    match item {
        BrowseItem::Song { song, .. } if !is_video(item) && !song.unavailable => Some(song),
        _ => None,
    }
}

impl State {
    pub(crate) fn go_to(&mut self, dest: Dest, tx: &mut Tx) {
        let search = Screen::Home(Dest::Search);
        let over = self.pages.top().is_some();
        self.close_pages();
        if dest == Dest::Search && self.screen == search && !over {
            // A second press on Search is for typing, as on Android.
            return self.type_a_search(tx);
        }
        self.screen = Screen::Home(dest);
        self.search.open = false;
        match dest {
            Dest::Search => self.port.search(Ask::Shown),
            Dest::Library => self.library_shown(),
            Dest::Home => {}
        }
    }

    /// Ctrl+K, from anywhere: the box, with what is in it ready to be typed over.
    pub fn type_a_search(&mut self, tx: &mut Tx) {
        if self.player.open {
            self.close_player(false, tx);
        }
        if self.screen != Screen::Home(Dest::Search) {
            self.go_to(Dest::Search, tx);
        }
        self.close_pages();
        let end = self.search.edit.text.len();
        self.search.edit.set_selection(0, end);
        tx.scroll_to(PAGE, 0.0, 0.0);
        tx.focus_when_shown(BOX, true);
    }

    pub(crate) fn typed(&mut self) {
        let s = &mut self.search;
        s.picked = None;
        let text = s.edit.text.clone();
        s.open = !text.trim().is_empty();
        // The results are of other words than the box's now: the page is as it was before the search.
        s.asked.take_if(|a| a.query != text.trim());
        self.port.search(Ask::Typed(text));
    }

    /// Searches for `query` among `filter`'s kind.
    pub fn find(&mut self, query: &str, filter: SearchFilter, tx: &mut Tx) {
        let query: String = query.trim().chars().take(LONGEST).collect();
        if query.is_empty() {
            return;
        }
        let s = &mut self.search;
        if s.edit.text != query {
            s.edit.replace_text(query.clone());
            s.edit.set_caret(query.len());
        }
        s.open = false;
        s.picked = None;
        s.number += 1;
        s.asked = Some(Asked {
            number: s.number,
            query: query.clone(),
            filter,
        });
        self.port.search(Ask::Find {
            number: s.number,
            query,
            filter,
        });
        tx.scroll_to(PAGE, 0.0, 0.0);
        tx.announce("Searching…", LiveRegion::Polite);
    }

    /// Enter: the suggestion the arrows are on, else what is typed.
    pub(crate) fn submit(&mut self, tx: &mut Tx) {
        match self.search.picked.clone() {
            Some(key) => self.pick(&key, tx),
            None => {
                let text = self.search.edit.text.clone();
                self.find(&text, SearchFilter::Top, tx);
            }
        }
    }

    pub(crate) fn pick(&mut self, key: &str, tx: &mut Tx) {
        match self.search.picks().into_iter().find(|p| p.key() == key) {
            Some(Pick::Text(text) | Pick::Typed(text)) => self.find(&text, SearchFilter::Top, tx),
            Some(Pick::Item(item)) => self.open_item(&item, tx),
            None => {}
        }
    }

    /// Something picked by itself: a song plays with its radio, and what has a page opens; the rest is searched for by its name.
    pub(crate) fn open_item(&mut self, item: &BrowseItem, tx: &mut Tx) {
        if let BrowseItem::Song { .. } = item {
            self.search.open = false;
            self.search.picked = None;
            let typed = self.search.edit.text.clone();
            self.port.search(Ask::Used(typed));
            self.play_one(item);
        } else if opens(item) {
            self.search.open = false;
            self.search.picked = None;
            self.port.search(Ask::Opened(item.clone()));
            self.open_or_play(item, tx);
        } else {
            self.port.search(Ask::Opened(item.clone()));
            self.find(item.title(), SearchFilter::Top, tx);
        }
    }

    /// A press on a result.
    pub(crate) fn use_result(&mut self, item: &BrowseItem, tx: &mut Tx) {
        match opens(item) {
            true => self.open_item(item, tx),
            false => self.play_one(item),
        }
    }

    fn play_one(&mut self, item: &BrowseItem) {
        if let Some(song) = playable(item) {
            self.port.search(Ask::Opened(item.clone()));
            self.ask(player::Ask::Radio(Box::new(song.clone())));
        }
    }

    /// A song among the top results: the ones beside it follow (`playTapped`).
    pub(crate) fn play_among(&mut self, id: &str) {
        let Some(Found::Top(top)) = self.search.results().map(|r| &r.found) else {
            return;
        };
        let songs = top
            .sections
            .iter()
            .find(|(kind, _)| *kind == SearchFilter::Songs);
        let items = songs.map_or(&[][..], |(_, items)| items);
        let songs: Vec<Song> = items.iter().filter_map(playable).cloned().collect();
        let Some(at) = songs.iter().position(|s| s.id == id) else {
            return;
        };
        let item = items.iter().find(|i| i.id() == id).cloned();
        self.port
            .search(Ask::Opened(item.expect("it is one of the songs")));
        self.ask(player::Ask::Start(Box::new(Start {
            songs,
            from: at,
            source: Source {
                kind: Kind::Other,
                title: "Search".into(),
                origin: None,
            },
            shuffle: false,
        })));
    }

    pub(crate) fn use_listed(&mut self, id: &str, tx: &mut Tx) {
        if let Some(item) = self.search.list().iter().find(|i| i.id() == id).cloned() {
            self.use_result(&item, tx);
        }
    }

    /// A chip: the same search among another kind. What is typed counts, since that is what the box shows.
    pub(crate) fn filter(&mut self, filter: SearchFilter, tx: &mut Tx) {
        let text = self.search.edit.text.clone();
        self.find(&text, filter, tx);
    }

    pub(crate) fn search_again(&mut self, tx: &mut Tx) {
        if let Some(Asked { query, filter, .. }) = self.search.asked.clone() {
            self.find(&query, filter, tx);
            // The button is gone while the search runs.
            tx.focus(BOX, tx.focus_visible());
        }
    }

    pub(crate) fn more_results(&mut self) {
        if let Some(asked) = &self.search.asked {
            self.port.search(Ask::More {
                number: asked.number,
            });
        }
    }

    pub(crate) fn clear_search(&mut self, tx: &mut Tx) {
        self.search.edit.replace_text(String::new());
        self.typed();
        tx.focus(BOX, tx.focus_visible());
    }

    /// Takes away a recent search or something opened. Focus goes to `beside`, or to the box after the last one.
    pub(crate) fn forget(&mut self, ask: Ask, beside: Option<String>, held: bool, tx: &mut Tx) {
        let what = match &ask {
            Ask::Forget(query) => query.clone(),
            Ask::ForgetOpened(id) => {
                let all = &self.search.now.opened;
                let item = all.iter().find(|i| i.id() == id);
                item.map_or(String::new(), |i| i.title().to_owned())
            }
            _ => "all recent searches".into(),
        };
        self.port.search(ask);
        tx.announce(format!("Removed {what}"), LiveRegion::Polite);
        if held {
            tx.focus_when_shown(beside.unwrap_or_else(|| BOX.into()), tx.focus_visible());
        }
    }

    /// The box's own keys: ↑ and ↓ go through the suggestions, Escape puts them away and then empties the box.
    pub(crate) fn box_key(&mut self, ev: &KeyEvent, tx: &mut Tx) -> bool {
        let s = &mut self.search;
        let empty = s.edit.text.is_empty();
        match ev.key {
            _ if ev.mods.alt || ev.mods.cmd || ev.mods.shift => return false,
            Key::Down if !s.open && !empty => {
                s.open = true;
                // They may be of an older text: a picked suggestion or recent search fills the box without typing.
                let text = s.edit.text.clone();
                if s.now.suggestions.query != text {
                    self.port.search(Ask::Typed(text));
                }
            }
            Key::Down | Key::Up if s.open => {
                let keys: Vec<String> = s.picks().iter().map(Pick::key).collect();
                let at = s.picked.as_ref();
                let at = at.and_then(|key| keys.iter().position(|k| k == key));
                // Past either end is the text itself.
                let to = match (at, ev.key == Key::Down) {
                    (None, true) => Some(0),
                    (None, false) => keys.len().checked_sub(1),
                    (Some(i), true) => Some(i + 1),
                    (Some(i), false) => i.checked_sub(1),
                };
                s.picked = to.and_then(|i| keys.get(i).cloned());
            }
            Key::Escape if s.open => {
                s.open = false;
                s.picked = None;
            }
            Key::Escape if !empty => self.clear_search(tx),
            _ => return false,
        }
        true
    }
}

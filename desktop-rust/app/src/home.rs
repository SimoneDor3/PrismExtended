//! What Home does, without drawing it (`design/home.md`): the greeting, the tiles, and what a press on them does.

use crate::player;
use crate::shell::Dest;
use crate::{Screen, State};
use prism_core::home::{recent, to_continue};
use prism_core::my_library::{Tab, Yours};
use prism_core::pages::{Ask, Place};
use prism_core::search::Trouble;
use prism_core::ytm::model::Song;
use rune::{LiveRegion, Tx};

pub const PAGE: &str = "home-page";
pub const LIKED: &str = "home-liked";
pub const CONTINUE: &str = "home-continue";
pub const AGAIN: &str = "home-again";
pub const SIGN_IN: &str = "home-sign-in";
/// The recent tiles, beside Liked songs: two rows of three. Android's usual three are for its two columns.
const RECENT: usize = 5;
const MOST_RECENT: i32 = 12;

/// The PC's date and hour, as its clock shows them.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Moment {
    pub hour: u16,
    /// 0 is Sunday.
    pub weekday: u16,
    /// 1 is January.
    pub month: u16,
    pub day: u16,
}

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

impl Moment {
    /// "Wednesday, December 2".
    pub fn date(self) -> String {
        let day = DAYS.get(usize::from(self.weekday)).unwrap_or(&"");
        let month = usize::from(self.month).checked_sub(1);
        let month = month.and_then(|m| MONTHS.get(m)).unwrap_or(&"");
        format!("{day}, {month} {}", self.day)
    }

    /// `HomeTopBar` of `HomeScreen.kt`.
    pub fn greeting(self) -> &'static str {
        match self.hour {
            5..=11 => "Good morning",
            12..=17 => "Good afternoon",
            _ => "Good evening",
        }
    }
}

/// The songs of the recent tiles (`home_recent_tiles`; `GreetingSection` of `HomeScreen.kt`).
pub fn tiles(yours: &Yours) -> Vec<&Song> {
    let most = yours.number("home_recent_tiles");
    let most = most.map_or(RECENT, |n| n.clamp(0, MOST_RECENT) as usize);
    recent(&yours.plays, most)
}

/// Liked songs has its tile, unless the listener took it away (`home_shortcuts`, as in `GreetingSection`) or hid the tab it opens.
pub fn shows_liked(yours: &Yours) -> bool {
    let chosen = yours.text("home_shortcuts");
    let anything = !yours.liked.is_empty() || !yours.plays.is_empty();
    anything
        && chosen.is_none_or(|all| all.split(',').any(|s| s == "LIKED"))
        && yours.shows_tab(Tab::Songs)
}

/// The album to go on with, by id and title (`home_continue`).
pub fn going_on(yours: &Yours) -> Option<(&str, &str)> {
    to_continue(&yours.plays).filter(|_| yours.flag("home_continue", true))
}

/// What Home says when YouTube Music's part of it isn't there.
pub fn words(why: Trouble) -> String {
    if why == Trouble::Offline {
        return "No internet connection. Quick picks and YouTube Music's sections come back when you're online."
            .into();
    }
    let what = "Quick picks and YouTube Music's sections didn't load.";
    why.reason()
        .map_or(what.into(), |why| format!("{what} {why}"))
}

impl State {
    /// Home itself shows, not a page over it.
    pub(crate) fn on_home(&self) -> bool {
        self.screen == Screen::Home(Dest::Home) && self.pages.top().is_none()
    }

    /// Why YouTube Music's part of Home isn't there. A reading that failed another way leaves the last one, as on Android.
    pub(crate) fn home_trouble(&self) -> Option<Trouble> {
        let home = &self.pages.now.home;
        let shows = |why: &Trouble| *why == Trouble::Offline || home.is_empty();
        home.failed.filter(shows)
    }

    pub(crate) fn home_again(&mut self, tx: &mut Tx) {
        self.port.pages(Ask::Home);
        tx.announce("Loading…", LiveRegion::Polite);
        // The button is gone while it loads.
        tx.focus("rail-home", tx.focus_visible());
    }

    pub(crate) fn open_liked(&mut self, tx: &mut Tx) {
        self.go_to(Dest::Library, tx);
        self.show_tab(Tab::Songs, tx);
        tx.focus_when_shown("tab-Songs", tx.focus_visible());
    }

    /// A recent tile: the song's album, or the song when it has none.
    pub(crate) fn open_recent(&mut self, song: &Song, key: String, tx: &mut Tx) {
        match song.album.as_ref().and_then(|a| a.id.clone()) {
            Some(id) => self.open_page(Place::Album(id), Some(key), tx),
            None => self.ask(player::Ask::Radio(Box::new(song.clone()))),
        }
    }
}

//! F-008 AC-003: what the Home page does (`prism_desktop::home`, `screens::home`), headless, with a fake core.

use prism_core::home::Home;
use prism_core::my_library::{Tab, Yours};
use prism_core::pages::{Ask, Place};
use prism_core::search::Trouble;
use prism_core::sync::merge::Typed;
use prism_core::ytm::model::{AlbumRef, BrowseItem, Shelf, Song};
use prism_desktop::fixtures::{FakePort, NOW, PC, at_home, home};
use prism_desktop::home::{AGAIN, CONTINUE, LIKED, Moment, PAGE, SIGN_IN, words};
use prism_desktop::library::LEAVE_PAIR;
use prism_desktop::player::{self, on_key};
use prism_desktop::shell::Dest;
use prism_desktop::{OUTFIT, Screen, Snapshot, State, view};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use std::sync::Arc;

struct Desk {
    rt: Runtime<State>,
    port: Arc<FakePort>,
    snap: Snapshot,
}

fn desk_of(snap: Snapshot, size: (f32, f32)) -> Desk {
    let port = Arc::new(FakePort::default());
    let s = State::new(port.clone(), PC, Screen::Home(Dest::Home));
    let s = at_home(s, snap.clone());
    let mut rt = Runtime::new(s, view, size, Env::new(true, 1.0));
    rt.on_key = Some(on_key);
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    Desk { rt, port, snap }
}

fn desk() -> Desk {
    desk_of(home("default-dark"), (1280.0, 1400.0))
}

impl Desk {
    fn click(&mut self, key: &str) {
        assert!(self.shows(key), "{key} is not there");
        self.rt.click(key);
        self.frame();
    }

    fn frame(&mut self) {
        for _ in 0..3 {
            self.rt.frame(1.0 / 60.0);
        }
    }

    fn shows(&self, key: &str) -> bool {
        self.rt.presented(key).is_some()
    }

    /// Not shown, or only fading out.
    fn gone(&self, key: &str) -> bool {
        !self.says(&format!("\"{key}\""))
    }

    fn says(&self, what: &str) -> bool {
        self.rt.accessibility_json().to_string().contains(what)
    }

    /// The core has something else now; what is said about it.
    fn core(&mut self, change: impl FnOnce(&mut Snapshot)) -> Option<String> {
        change(&mut self.snap);
        let snap = self.snap.clone();
        self.rt.update(move |s, _| {
            s.observe(&snap, NOW);
        });
        self.frame();
        self.rt.state.pages.said.take()
    }

    fn yours(&mut self, change: impl FnOnce(&mut Yours)) {
        self.core(|c| change(Arc::make_mut(&mut Arc::make_mut(&mut c.pages).yours)));
    }

    fn home(&mut self, home: Home) -> Option<String> {
        self.core(|c| Arc::make_mut(&mut c.pages).home = Arc::new(home))
    }

    fn asked(&self) -> Vec<Ask> {
        std::mem::take(&mut self.port.paged.lock().unwrap())
    }

    fn played(&self) -> Vec<player::Ask> {
        std::mem::take(&mut self.port.asked.lock().unwrap())
    }
}

fn offline(of: Home) -> Home {
    Home {
        failed: Some(Trouble::Offline),
        ..of
    }
}

#[test]
fn f008_ac003_the_greeting_goes_by_the_pcs_clock() {
    let at = |hour| Moment {
        hour,
        ..Moment::default()
    };
    let said = |hour| at(hour).greeting();
    assert_eq!(
        [4, 5, 11].map(said),
        ["Good evening", "Good morning", "Good morning"]
    );
    assert_eq!(
        [12, 17, 18].map(said),
        ["Good afternoon", "Good afternoon", "Good evening"]
    );
    let mut d = desk();
    assert!(d.says("Wednesday, December 2") && d.says("Good evening") && d.says("\"Alex\""));
    // Left open over night.
    d.core(|c| {
        c.moment = Moment {
            hour: 6,
            weekday: 4,
            month: 12,
            day: 3,
        }
    });
    assert!(d.says("Thursday, December 3") && d.says("Good morning"));
    d.yours(|y| {
        y.set("greeting_text", Typed::Str("Ahoy".into()));
        y.set("greeting_show_name", Typed::Bool(false));
    });
    assert!(d.says("Ahoy") && !d.says("Good morning") && !d.says("\"Alex\""));
}

#[test]
fn f008_ac003_the_tiles_open_liked_songs_and_the_albums_played_last() {
    let mut d = desk();
    d.click("recent-song-000001");
    assert_eq!(d.asked(), [Ask::Open(Place::Album("album-1".into()))]);
    d.click("page-back");
    assert_eq!(d.rt.presented_focus_key(), Some("recent-song-000001"));
    d.click(CONTINUE);
    assert_eq!(d.asked(), [Ask::Open(Place::Album("album-0".into()))]);
    d.click("page-back");
    d.click(LIKED);
    assert!(d.rt.state.screen == Screen::Home(Dest::Library));
    assert_eq!(d.rt.state.library.tab, Tab::Songs);
    assert_eq!(d.rt.presented_focus_key(), Some("tab-Songs"));
}

#[test]
fn f008_ac003_a_tile_of_a_song_without_an_album_page_plays_it() {
    let mut d = desk();
    let album = Some(AlbumRef {
        title: "A single".into(),
        id: None,
    });
    let song = Song {
        album,
        ..Song::new("bbbbbbbbbbb".into(), "One".into())
    };
    let plays = vec![("Today".to_owned(), song.clone())];
    d.yours(move |y| y.plays = plays);
    assert!(d.says("A single") && d.gone(CONTINUE));
    d.click("recent-bbbbbbbbbbb");
    assert_eq!(d.played(), [player::Ask::Radio(Box::new(song))]);
    assert_eq!(d.asked(), []);
}

#[test]
fn f008_ac003_the_phones_choices_for_the_tiles_and_the_line_count() {
    let mut d = desk();
    assert!(d.shows(LIKED) && d.shows("recent-song-000004") && d.gone("recent-song-000005"));
    d.yours(|y| {
        y.set("home_shortcuts", Typed::Str("DOWNLOADS,REPLAY".into()));
        y.set("home_recent_tiles", Typed::Int(2));
        y.set("home_continue", Typed::Bool(false));
    });
    assert!(d.shows("recent-song-000001") && d.gone("recent-song-000002"));
    assert!(d.gone(LIKED) && d.gone(CONTINUE));
    d.yours(|y| y.set("home_recent_tiles", Typed::Int(-1)));
    assert!(d.gone("recent-song-000000"));
}

#[test]
fn f008_ac003_a_quick_pick_starts_its_radio_and_the_rows_open_their_pages() {
    let mut d = desk();
    d.click("picks-song-000002");
    let [player::Ask::Radio(song)] = &d.played()[..] else {
        panic!("not a radio");
    };
    assert_eq!(song.id, "song-000002");
    d.click("home-Low key vibes-PL-1");
    assert_eq!(d.asked(), [Ask::Open(Place::Playlist("PL-1".into()))]);
    d.click("page-back");
    assert!(d.gone("home-Low key vibes-all"));
    d.click("home-New releases-all");
    let all = Place::Shelf {
        id: "FEmusic_new_releases_albums".into(),
        params: None,
        title: "New releases".into(),
    };
    assert_eq!(d.asked(), [Ask::Open(all)]);
}

#[test]
fn f008_ac003_a_song_that_is_not_available_does_not_play() {
    let mut d = desk();
    let song = Song {
        unavailable: true,
        ..Song::new("bbbbbbbbbbb".into(), "One".into())
    };
    d.home(Home {
        picks: Some(Shelf {
            title: "Quick picks".into(),
            items: vec![BrowseItem::Song { song, plays: None }],
            ..Shelf::default()
        }),
        ..Home::default()
    });
    d.click("picks-bbbbbbbbbbb");
    assert_eq!(d.played(), []);
}

#[test]
fn f008_ac003_without_a_network_the_tiles_stay_and_it_can_be_tried_again() {
    let mut d = desk_of(home("loading-dark"), (1280.0, 1400.0));
    assert!(d.shows("home-blank-0") && d.gone(AGAIN));
    let said = d.home(offline(Home::default()));
    assert_eq!(said, Some(words(Trouble::Offline)));
    assert!(d.shows(LIKED) && d.shows(CONTINUE) && d.gone("home-blank-0"));
    d.click(AGAIN);
    assert_eq!(d.asked(), [Ask::Home]);
    // It loads, and what was asked for is here: nothing more is said.
    assert_eq!(d.home(Home::default()), None);
    assert!(d.shows("home-blank-0") && d.gone(AGAIN));
    let here = home("default-dark").pages.home.clone();
    assert_eq!(d.home((*here).clone()), None);
    assert!(d.shows("picks-song-000000") && d.gone("home-blank-0"));
    // Gone again: what was here stays, with the reason.
    d.home(offline((*here).clone()));
    assert!(d.shows("picks-song-000000") && d.shows(AGAIN));
    // Another failure leaves the last Home alone, as on Android; with nothing to show it is said.
    let failed = Some(Trouble::Refused);
    let kept = Home {
        failed,
        ..(*here).clone()
    };
    assert_eq!(d.home(kept), None);
    assert!(d.gone(AGAIN));
    d.home(Home {
        failed,
        ..Home::default()
    });
    assert!(d.shows(AGAIN) && d.says("turning away requests"));
}

#[test]
fn f008_ac003_a_new_listener_has_no_tiles_and_no_line_to_go_on() {
    let d = desk_of(home("new-listener-dark"), (1280.0, 1400.0));
    assert!(d.gone(LIKED) && d.gone(CONTINUE) && d.shows("picks-song-000000"));
    assert!(d.gone("home-tiles"));
}

#[test]
fn f008_ac003_signed_out_the_way_in_stands_where_the_account_does() {
    let mut d = desk();
    assert!(d.shows("home-account") && d.gone(SIGN_IN));
    d.core(|c| c.account = None);
    assert!(d.gone("home-account"));
    d.click(SIGN_IN);
    assert!(matches!(d.rt.state.screen, Screen::Pair(_)));
    d.click(LEAVE_PAIR);
    assert!(d.rt.state.screen == Screen::Home(Dest::Home));
    assert_eq!(d.rt.presented_focus_key(), Some(SIGN_IN));
}

#[test]
fn f008_ac003_coming_back_from_a_page_is_to_where_it_was_scrolled() {
    let mut d = desk_of(home("default-dark"), (1280.0, 700.0));
    d.rt.update(|_, tx| tx.scroll_to_instant(PAGE, 0.0, 300.0));
    d.frame();
    let at = d.rt.state.home_scrolled.get();
    assert!(at > 100.0, "{at}");
    d.click("home-Low key vibes-PL-1");
    d.click("page-back");
    assert_eq!(d.rt.state.home_scrolled.get(), at);
}

#[test]
fn f008_ac003_showing_home_asks_for_it() {
    let mut d = desk();
    d.click("rail-search");
    d.click("rail-home");
    assert_eq!(d.asked(), [Ask::Home]);
}

#[test]
fn f008_ac003_everything_on_home_fits_the_smallest_window_and_long_names_do_too() {
    let mut d = desk_of(home("default-dark"), (840.0, 900.0));
    let long = "An album with quite a name, deluxe edition ".repeat(4);
    let mut plays = d.snap.pages.yours.plays.clone();
    for (_, song) in &mut plays {
        song.album.as_mut().unwrap().title = long.clone();
    }
    d.yours(move |y| {
        y.plays = plays;
        y.set("greeting_text", Typed::Str(long));
    });
    for key in [CONTINUE, LIKED, "recent-song-000001", "home-account"] {
        let [x, _, w, _] = d.rt.presented(key).unwrap_or_else(|| panic!("no {key}")).0;
        assert!(x >= 88.0 && x + w <= 840.0, "{key}: {x} {w}");
    }
    // The keyboard reaches a tile, and Enter presses it.
    let mods = Mods::default();
    while d.rt.presented_focus_key() != Some("recent-song-000001") {
        d.rt.key(KeyEvent {
            key: Key::Tab,
            mods,
        });
        d.frame();
    }
    d.rt.key(KeyEvent {
        key: Key::Enter,
        mods,
    });
    d.frame();
    assert_eq!(d.asked(), [Ask::Open(Place::Album("album-1".into()))]);
}

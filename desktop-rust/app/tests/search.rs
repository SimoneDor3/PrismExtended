//! F-004 AC-001: what the Search page does (`prism_desktop::search`, `screens::search`), headless, with a fake core.

use prism_core::pages;
use prism_core::search::{self, Ask, Found, Paging, Trouble};
use prism_core::ytm::model::{BrowseItem, Song};
use prism_core::ytm::req::SearchFilter::{self, Albums, Songs, Top, Videos};
use prism_core::ytm::search_rank::TopSearch;
use prism_desktop::fixtures::{FakePort, NOW, PC, artist, found, found_songs, playing};
use prism_desktop::player::{self, on_key};
use prism_desktop::search::{BOX, FAILED};
use prism_desktop::shell::Dest;
use prism_desktop::{OUTFIT, Screen, Snapshot, State, view};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use std::sync::Arc;

struct Desk {
    rt: Runtime<State>,
    port: Arc<FakePort>,
    /// What the core says of Search.
    core: search::State,
    /// A song is on.
    plays: bool,
}

fn desk_of(size: (f32, f32), dest: Dest) -> Desk {
    let port = Arc::new(FakePort::default());
    let s = State::new(port.clone(), PC, Screen::Home(dest));
    let mut rt = Runtime::new(s, view, size, Env::new(true, 1.0));
    rt.on_key = Some(on_key);
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    Desk {
        rt,
        port,
        core: search::State::default(),
        plays: false,
    }
}

fn desk() -> Desk {
    desk_of((1280.0, 800.0), Dest::Search)
}

const CTRL: Mods = Mods {
    shift: false,
    cmd: true,
    alt: false,
    ctrl: true,
    logo: false,
};

impl Desk {
    fn frame(&mut self) {
        for _ in 0..3 {
            self.rt.frame(1.0 / 60.0);
        }
    }

    fn key_with(&mut self, key: Key, mods: Mods) {
        self.rt.key(KeyEvent { key, mods });
        self.frame();
    }

    fn key(&mut self, key: Key) {
        self.key_with(key, Mods::default());
    }

    fn typing(&mut self, t: &str) {
        for c in t.chars() {
            self.key(Key::Text(c.to_string()));
        }
    }

    fn click(&mut self, key: &str) {
        assert!(self.shows(key), "{key} is not shown");
        self.rt.click(key);
        self.frame();
    }

    /// The core says something new of Search.
    fn core(&mut self, change: impl FnOnce(&mut search::State)) {
        change(&mut self.core);
        let mut snap = Snapshot {
            search: Arc::new(self.core.clone()),
            ..Snapshot::default()
        };
        if self.plays {
            snap.player = playing();
        }
        self.rt.update_if(|s, _| s.observe(&snap, NOW));
        self.frame();
    }

    /// The core's answer to the page's last search.
    fn answer(&mut self, found: Found) {
        let number = self
            .rt
            .state
            .search
            .asked
            .as_ref()
            .expect("a search")
            .number;
        self.core(|c| {
            c.results = Some(search::Results {
                number,
                found,
                next: None,
                paging: Paging::Idle,
            });
        });
    }

    fn suggest(&mut self, texts: &[&str], items: Vec<BrowseItem>) {
        self.core(|c| {
            c.suggestions.texts = texts.iter().map(|t| t.to_string()).collect();
            c.suggestions.items = items;
        });
    }

    /// Types and searches for `query`.
    fn find(&mut self, query: &str) {
        self.click(BOX);
        self.typing(query);
        self.key(Key::Enter);
    }

    fn searched(&self) -> Vec<Ask> {
        std::mem::take(&mut *self.port.searched.lock().unwrap())
    }

    /// The searches made: what for, and among what.
    fn finds(&self) -> Vec<(String, SearchFilter)> {
        let all = self.searched().into_iter();
        all.filter_map(|a| match a {
            Ask::Find { query, filter, .. } => Some((query, filter)),
            _ => None,
        })
        .collect()
    }

    fn paged(&self) -> Vec<pages::Ask> {
        std::mem::take(&mut *self.port.paged.lock().unwrap())
    }

    fn asked(&self) -> Vec<player::Ask> {
        std::mem::take(&mut *self.port.asked.lock().unwrap())
    }

    fn focus(&self) -> Option<&str> {
        self.rt.presented_focus_key()
    }

    fn shows(&self, key: &str) -> bool {
        let all = self.rt.elements();
        all.iter()
            .any(|e| e.key.as_deref() == Some(key) && !e.exiting)
    }

    fn text(&self) -> &str {
        &self.rt.state.search.edit.text
    }

    fn said(&mut self) -> Option<String> {
        self.rt.state.search.said.take()
    }

    fn tree(&self) -> String {
        self.rt.accessibility_json().to_string()
    }
}

fn artist_place(id: &str) -> pages::Place {
    pages::Place::Artist(id.into())
}

fn find(query: &str, filter: SearchFilter) -> (String, SearchFilter) {
    (query.into(), filter)
}

fn song(id: &str, change: impl FnOnce(&mut Song)) -> BrowseItem {
    let mut song = Song::new(id.into(), id.into());
    change(&mut song);
    BrowseItem::Song { song, plays: None }
}

// ---------------------------------------------------------------- the box

#[test]
fn f004_ac001_typing_asks_for_suggestions_and_enter_searches() {
    let mut d = desk();
    d.click(BOX);
    d.typing("abb");
    let typed = ["a", "ab", "abb"].map(|t| Ask::Typed(t.into()));
    assert_eq!(d.searched(), typed);
    d.suggest(&["abba", "abbey road"], Vec::new());
    assert!(d.shows("suggested-abba"));
    d.key(Key::Enter);
    assert_eq!(d.finds(), [find("abb", Top)]);
    assert!(!d.shows("suggested-abba"));
    // A search on its way is to be seen, and the page can still be used.
    assert!(d.shows("search-waiting") && d.shows("filter-Albums"));
    assert_eq!(d.focus(), Some(BOX));
}

#[test]
fn f004_ac001_the_arrows_pick_a_suggestion_and_enter_takes_it() {
    let mut d = desk();
    d.click(BOX);
    d.typing("abb");
    d.suggest(&["abba", "abbey road"], vec![artist(1, "ABBA", "")]);
    let picked = |d: &Desk| d.rt.state.search.picked.clone();
    let mut went = Vec::new();
    for key in [Key::Down, Key::Down, Key::Down, Key::Down, Key::Up, Key::Up] {
        d.key(key);
        went.push(picked(&d).unwrap_or_default());
    }
    let (abba, road, item) = (
        "suggested-abba",
        "suggested-abbey road",
        "suggested-item-artist-1",
    );
    assert_eq!(went, [abba, road, item, "", item, road]);
    // A better list keeps what was picked, if it is still there.
    d.suggest(&["abbey road", "abbey"], Vec::new());
    assert_eq!(picked(&d).as_deref(), Some(road));
    d.searched();
    d.key(Key::Enter);
    assert_eq!(d.finds(), [find("abbey road", Top)]);
    assert_eq!(d.text(), "abbey road");
    d.key(Key::Down);
    d.suggest(&["abba"], Vec::new());
    d.key(Key::Down);
    d.suggest(&["else"], Vec::new());
    assert_eq!(picked(&d), None, "what is gone is not picked");
}

#[test]
fn f004_ac001_a_suggestion_is_taken_with_the_mouse() {
    let mut d = desk();
    d.click(BOX);
    d.typing("abb");
    d.suggest(&["abba"], vec![artist(1, "ABBA", ""), song("s1", |_| {})]);
    d.searched();
    d.click("suggested-abba");
    assert_eq!(d.finds(), [find("abba", Top)]);
    // An artist's page opens.
    d.key(Key::Down);
    d.click("suggested-item-artist-1");
    assert_eq!(
        d.searched(),
        [
            Ask::Typed("abba".into()),
            Ask::Opened(artist(1, "ABBA", ""))
        ]
    );
    assert_eq!(d.paged(), [pages::Ask::Open(artist_place("artist-1"))]);
    d.key(Key::Escape);
    assert_eq!(d.text(), "abba");
    d.click(BOX);
    // A song plays, with its radio.
    d.key(Key::Down);
    d.searched();
    d.click("suggested-item-s1");
    assert_eq!(d.searched()[0], Ask::Used("abba".into()));
    let s1 = Song::new("s1".into(), "s1".into());
    assert_eq!(d.asked(), [player::Ask::Radio(Box::new(s1))]);
}

#[test]
fn f004_ac001_escape_puts_the_suggestions_away_and_then_empties_the_box() {
    let mut d = desk();
    d.find("abba");
    d.answer(found());
    d.typing("x");
    d.suggest(&["abbax"], Vec::new());
    assert!(!d.shows("search-top"));
    d.key(Key::Escape);
    // The results were of other words than the box's.
    assert!(!d.shows("suggested-abbax") && !d.shows("search-top"));
    assert!(d.shows("search-clear"));
    d.key(Key::Escape);
    assert_eq!((d.text(), d.shows("search-clear")), ("", false));
    assert_eq!(d.focus(), Some(BOX));
}

#[test]
fn f004_ac001_with_nothing_to_suggest_there_is_still_something_to_press() {
    let mut d = desk();
    d.find("abba");
    d.answer(Found::Failed(Trouble::Refused));
    // The error stays: there is nothing to put in its place.
    d.key(Key::Down);
    assert!(d.shows("search-again"));
    d.typing("x");
    assert!(!d.shows("search-again"));
    d.searched();
    d.key(Key::Down);
    d.key(Key::Enter);
    assert_eq!(d.finds(), [find("abbax", Top)]);
    d.typing("y");
    d.searched();
    d.click("suggested-as-typed");
    assert_eq!(d.finds(), [find("abbaxy", Top)]);
}

#[test]
fn f004_ac001_the_suggestions_go_with_the_focus() {
    let mut d = desk();
    d.click(BOX);
    d.typing("abb");
    d.suggest(&["abba"], Vec::new());
    d.key(Key::Tab);
    assert_ne!(d.focus(), Some(BOX));
    assert!(!d.shows("suggested-abba"));
}

#[test]
fn f004_ac001_nothing_is_searched_for_without_a_word() {
    let mut d = desk();
    d.click(BOX);
    d.key(Key::Enter);
    d.typing("  ");
    d.key(Key::Enter);
    assert!(d.finds().is_empty());
}

#[test]
fn f004_ac001_control_k_goes_to_the_box_from_anywhere() {
    let mut d = desk_of((1280.0, 800.0), Dest::Library);
    d.plays = true;
    d.core(|_| {});
    d.key_with(Key::Command('p'), CTRL);
    assert!(d.rt.state.player.open);
    d.key_with(Key::Command('k'), CTRL);
    assert_eq!(d.rt.state.screen, Screen::Home(Dest::Search));
    assert!(!d.rt.state.player.open);
    assert_eq!(d.focus(), Some(BOX));
    d.typing("abba");
    // Again, with the box in focus: what is there is typed over.
    d.key_with(Key::Command('k'), CTRL);
    d.typing("q l");
    assert_eq!(d.text(), "q l");
    assert!(d.asked().is_empty(), "the player's keys are the box's now");
}

#[test]
fn f004_ac001_the_rail_opens_search_and_again_goes_to_the_box() {
    let mut d = desk_of((1280.0, 800.0), Dest::Home);
    d.click("rail-search");
    assert_eq!(d.searched(), [Ask::Shown]);
    assert_ne!(d.focus(), Some(BOX));
    d.click("rail-search");
    assert_eq!(d.focus(), Some(BOX));
}

// ---------------------------------------------------------------- the results

#[test]
fn f004_ac001_results_are_grouped_with_a_top_result() {
    let mut d = desk();
    d.find("daft punk");
    d.answer(found());
    assert_eq!(
        d.said().as_deref(),
        Some("Results for daft punk. Top result: Daft Punk")
    );
    for key in [
        "search-top",
        "found-found-00001",
        "found-found-00004",
        "card-album-0",
    ] {
        assert!(d.shows(key), "{key}");
    }
    assert!(!d.shows("found-found-00005") && !d.shows("search-waiting"));
    d.searched();
    d.click("all-Songs");
    assert_eq!(d.finds(), [find("daft punk", Songs)]);
}

#[test]
fn f004_ac001_a_song_beside_the_top_result_plays_with_the_others_after_it() {
    let mut d = desk();
    d.find("daft punk");
    d.answer(found());
    d.searched();
    d.click("found-found-00002");
    let songs = found_songs().into_iter().filter_map(|i| match i {
        BrowseItem::Song { song, .. } => Some(song),
        _ => None,
    });
    let songs: Vec<Song> = songs.collect();
    assert!(
        matches!(&d.asked()[..], [player::Ask::Start(s)] if s.songs == songs && s.from == 1 && !s.shuffle)
    );
    assert_eq!(d.searched(), [Ask::Opened(found_songs()[1].clone())]);
}

#[test]
fn f004_ac001_a_chip_searches_among_its_kind() {
    let mut d = desk();
    d.find("abba");
    d.answer(found());
    d.searched();
    d.click("filter-Albums");
    assert_eq!(d.finds(), [find("abba", Albums)]);
    // The other kind's results are not these.
    assert!(d.shows("search-waiting") && !d.shows("search-top"));
    d.click("filter-Songs");
    d.answer(Found::List(found_songs()));
    d.click("found-found-00005");
    assert!(matches!(&d.asked()[..], [player::Ask::Radio(s)] if s.id == "found-00005"));
}

#[test]
fn f004_ac001_videos_and_greyed_songs_do_nothing() {
    let video = || song("v1", |s| s.is_video = true);
    let grey = song("g1", |s| s.unavailable = true);
    let mut d = desk();
    d.find("abba");
    d.answer(Found::Top(TopSearch {
        top: Some(video()),
        sections: vec![
            (Songs, vec![grey, song("s1", |_| {})]),
            (Videos, vec![video()]),
        ],
    }));
    d.searched();
    for key in ["search-top", "card-v1", "found-g1"] {
        d.click(key);
    }
    assert_eq!((d.asked().len(), d.searched().len()), (0, 0));
    assert!(d.tree().contains("Music videos don't play here yet"));
    // The greyed one isn't among what follows either.
    d.click("found-s1");
    assert!(matches!(&d.asked()[..], [player::Ask::Start(s)] if s.songs.len() == 1 && s.from == 0));
}

#[test]
fn f004_ac001_the_next_page_is_asked_for_as_its_place_comes_into_view() {
    let mut d = desk();
    d.find("abba");
    d.click("filter-Songs");
    let songs = |n: std::ops::Range<usize>| n.map(|i| song(&format!("s{i}"), |_| {})).collect();
    let asked = |d: &Desk| {
        let all = d.searched();
        all.iter().filter(|a| matches!(a, Ask::More { .. })).count()
    };
    d.answer(Found::List(songs(0..3)));
    assert_eq!(asked(&d), 0);
    d.core(|c| c.results.as_mut().unwrap().next = Some("P2".into()));
    assert_eq!(asked(&d), 1);
    // A short page: the place after it is in view too.
    d.core(|c| c.results.as_mut().unwrap().found = Found::List(songs(0..5)));
    assert_eq!(asked(&d), 1);
    d.core(|c| c.results.as_mut().unwrap().paging = Paging::Failed);
    assert_eq!(asked(&d), 0);
    d.click("more-again");
    assert_eq!(asked(&d), 1);
}

#[test]
fn f004_ac001_a_failed_search_says_why_and_tries_again() {
    let mut d = desk();
    let reasons = [
        (Trouble::Offline, "There is no network connection."),
        (Trouble::Refused, "turning away requests"),
        (Trouble::Other, ""),
    ];
    d.find("abba");
    for (why, told) in reasons {
        d.answer(Found::Failed(why));
        let said = d.said().unwrap();
        assert!(said.starts_with(FAILED) && said.contains(told), "{said}");
        assert!(d.tree().contains(told) && d.shows("filter-All"));
        d.searched();
        d.click("search-again");
        assert_eq!(d.finds(), [find("abba", Top)]);
        assert!(d.shows("search-waiting"));
        assert_eq!(d.focus(), Some(BOX));
    }
}

#[test]
fn f004_ac001_nothing_found_is_not_a_failure() {
    let mut d = desk();
    d.find("dfat pnuk");
    d.answer(Found::Top(TopSearch::default()));
    assert!(
        d.said()
            .unwrap()
            .starts_with("Nothing found for “dfat pnuk”.")
    );
    assert!(d.shows("search-message") && !d.shows("search-again"));
}

#[test]
fn f004_ac001_an_older_searchs_answer_does_not_show() {
    let mut d = desk();
    d.find("abba");
    d.answer(found());
    d.said();
    d.click("search-clear");
    assert!(!d.shows("search-top"));
    d.typing("queen");
    d.key(Key::Enter);
    // The core still has the last search's.
    d.core(|c| c.searches = vec!["queen".into()]);
    assert!(d.shows("search-waiting") && !d.shows("search-top"));
    assert_eq!(d.said(), None);
}

// ---------------------------------------------------------------- before a search

#[test]
fn f004_ac001_the_landing_page_offers_what_was_searched_and_opened() {
    let mut d = desk();
    d.core(|c| {
        c.searches = (0..14).map(|i| format!("q{i}")).collect();
        c.opened = vec![song("s1", |_| {}), artist(1, "ABBA", "Artist")];
        c.artists = vec![artist(2, "Queen", "Artist")];
    });
    assert!(d.shows("recent-q11") && !d.shows("recent-q12"));
    d.click("recent-all");
    assert!(d.shows("recent-q13"));
    d.click("opened-s1");
    assert_eq!(d.asked().len(), 1);
    d.searched();
    d.click("recent-q3");
    assert_eq!(d.finds(), [find("q3", Top)]);
    d.click("search-clear");
    d.click("artist-artist-2");
    assert_eq!(d.paged(), [pages::Ask::Open(artist_place("artist-2"))]);
}

#[test]
fn f004_ac001_a_recent_search_is_taken_away_with_its_cross_or_delete() {
    let mut d = desk();
    let left = |d: &mut Desk, all: &[&str]| {
        d.core(|c| c.searches = all.iter().map(|q| q.to_string()).collect());
    };
    left(&mut d, &["a", "b", "c"]);
    d.click("recent-remove-a");
    assert_eq!(d.searched(), [Ask::Forget("a".into())]);
    left(&mut d, &["b", "c"]);
    while d.focus() != Some("recent-c") {
        d.key(Key::Tab);
    }
    d.key(Key::Delete);
    left(&mut d, &["b"]);
    assert_eq!(d.focus(), Some("recent-b"));
    d.key(Key::Delete);
    left(&mut d, &[]);
    assert_eq!(d.focus(), Some(BOX));
    d.core(|c| c.opened = vec![artist(1, "ABBA", "")]);
    d.searched();
    d.click("opened-remove-artist-1");
    assert_eq!(d.searched(), [Ask::ForgetOpened("artist-1".into())]);
}

#[test]
fn f004_ac001_clear_all_takes_every_recent_search_away() {
    let mut d = desk();
    d.core(|c| c.searches = vec!["a".into(), "b".into()]);
    d.click("recent-clear");
    assert_eq!(d.searched(), [Ask::ForgetAll]);
}

// ---------------------------------------------------------------- its shape

#[test]
fn f004_ac001_the_page_fits_the_smallest_window_and_a_large_one() {
    for size in [(840.0, 600.0), (2560.0, 1440.0)] {
        let mut d = desk_of(size, Dest::Search);
        d.find("daft punk");
        d.answer(found());
        for key in [
            "search-line",
            "filter-Podcasts",
            "search-top",
            "found-found-00001",
        ] {
            let [x, _, w, _] = d.rt.presented(key).expect(key).0;
            assert!(x >= 128.0 && x + w <= size.0 - 40.0, "{key} in {size:?}");
        }
        let cards = (0..6).filter(|i| d.shows(&format!("card-album-{i}")));
        assert_eq!(cards.count(), if size.0 < 1000.0 { 4 } else { 6 });
    }
}

#[test]
fn f004_ac001_the_last_result_is_not_under_the_mini_player() {
    let mut d = desk();
    d.plays = true;
    d.find("abba");
    d.click("filter-Songs");
    let songs = (0..40).map(|i| song(&format!("s{i}"), |_| {}));
    d.answer(Found::List(songs.collect()));
    d.rt.update_if(|_, tx| {
        tx.scroll_to(prism_desktop::search::PAGE, 0.0, 1e6);
        true
    });
    for _ in 0..90 {
        d.rt.frame(1.0 / 60.0);
    }
    let [_, y, _, h] = d.rt.presented("found-s39").expect("the last one").0;
    let mini = d.rt.presented("mini").expect("mini").0[1];
    assert!(y + h <= mini, "{} is under {mini}", y + h);
}

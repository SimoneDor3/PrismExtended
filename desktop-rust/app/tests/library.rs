//! F-003 AC-002 and AC-004: what the Library page does (`prism_desktop::library`, `screens::library`), headless, with a
//! fake core.

use prism_core::my_library::{self, ORDER_STORE, SETTINGS_STORE, Tab};
use prism_core::pages::{self, Ask, How, Place, Started};
use prism_core::search::Trouble;
use prism_core::sync::merge::Typed;
use prism_desktop::fixtures::{FakePort, NOW, PC, library, page_songs, with_library};
use prism_desktop::library::{COLUMNS, DONE, LEAVE_PAIR, LINK};
use prism_desktop::player::{self, on_key};
use prism_desktop::shell::Dest;
use prism_desktop::{OUTFIT, Screen, Snapshot, State, view};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use std::sync::Arc;

struct Desk {
    rt: Runtime<State>,
    port: Arc<FakePort>,
    core: pages::State,
}

fn desk_with(core: pages::State) -> Desk {
    let port = Arc::new(FakePort::default());
    let s = State::new(port.clone(), PC, Screen::Home(Dest::Library));
    let s = with_library(s, core.clone());
    let mut rt = Runtime::new(s, view, (1280.0, 1000.0), Env::new(true, 1.0));
    rt.on_key = Some(on_key);
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    Desk { rt, port, core }
}

fn desk() -> Desk {
    desk_with(pages::State {
        yours: Arc::new(library(|_| {})),
        ..Default::default()
    })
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

    fn key(&mut self, key: Key, alt: bool) {
        let mods = Mods {
            alt,
            ..Mods::default()
        };
        self.rt.key(KeyEvent { key, mods });
        self.frame();
    }

    fn says(&self, what: &str) -> bool {
        self.rt.accessibility_json().to_string().contains(what)
    }

    /// The menu's line named `label`.
    fn pick(&mut self, label: &str) {
        let lines = self.rt.state.pages.lines();
        let at = lines.iter().position(|l| l.label == label);
        let at = at.unwrap_or_else(|| panic!("no {label} in {lines:?}"));
        self.click(&format!("menu-{at}"));
    }

    fn open_menu(&mut self, id: &str) {
        let at = self.rt.presented(&format!("tile-{id}"));
        let ([x, y, w, h], _) = at.unwrap_or_else(|| panic!("no tile {id}"));
        self.rt.secondary_down(x + w / 2.0, y + h / 2.0);
        self.rt.secondary_up(x + w / 2.0, y + h / 2.0);
        self.frame();
    }

    /// What was asked of the core since the last look.
    fn asked(&self) -> Vec<Ask> {
        std::mem::take(&mut self.port.paged.lock().unwrap())
    }

    fn played(&self) -> Vec<player::Ask> {
        std::mem::take(&mut self.port.asked.lock().unwrap())
    }

    fn core(&mut self, change: impl FnOnce(&mut pages::State)) {
        change(&mut self.core);
        let snap = Snapshot {
            pages: Arc::new(self.core.clone()),
            ..Snapshot::default()
        };
        self.rt.update(move |s, _| {
            s.observe(&snap, NOW);
        });
        self.frame();
    }
}

#[test]
fn f003_ac004_each_tab_shows_its_own_and_one_can_be_left_out() {
    let mut d = desk();
    assert!(d.shows("tile-new") && d.shows("tile-PL-0") && d.shows("tile-folder:folder:weekend"));
    assert!(!d.shows("tile-PL-5"), "it is in its folder");
    d.click("tab-Songs");
    assert!(d.shows("song-track-00001"));
    assert!(d.gone("tile-PL-0"));
    d.click("tab-Albums");
    assert!(d.shows("tile-album-0"));
    d.click("tab-Artists");
    assert!(d.shows("tile-artist-1"));
    d.asked();
    d.click("library-edit");
    d.pick("Artists");
    // Before the core has answered the first.
    d.pick("History");
    let hidden = |tabs: &str| {
        let tabs = Typed::Str(tabs.into());
        Ask::Keep(SETTINGS_STORE, "library_hidden_tabs".into(), tabs)
    };
    assert_eq!(d.asked(), [hidden("ARTISTS"), hidden("ARTISTS,HISTORY")]);
    assert!(d.shows("popup"), "for the next one");
    let without = library(|db| {
        let hidden = Typed::Str("ARTISTS".into());
        my_library::keep(db, SETTINGS_STORE, "library_hidden_tabs", &hidden, 1).unwrap();
    });
    d.core(|c| c.yours = Arc::new(without));
    assert!(d.gone("tab-Artists"));
    assert_eq!(d.rt.state.library.tab, Tab::Playlists);
}

#[test]
fn f003_ac004_the_options_are_kept() {
    let mut d = desk();
    d.click("library-view");
    let views = Typed::Str("PLAYLISTS=LIST".into());
    assert_eq!(
        d.asked(),
        [Ask::Keep(SETTINGS_STORE, "library_views".into(), views)]
    );
    d.click("library-options");
    d.pick("4 columns");
    d.pick("Details under names");
    d.pick("Folders after playlists");
    let keep = |key: &str, value| Ask::Keep(SETTINGS_STORE, key.into(), value);
    assert_eq!(
        d.asked(),
        [
            keep(COLUMNS, Typed::Int(4)),
            keep("library_subtitles", Typed::Bool(false)),
            keep("library_folders_last", Typed::Bool(true)),
        ]
    );
    d.key(Key::Escape, false);
    d.click("library-sort");
    d.pick("Title");
    let title = Typed::Str("TITLE".into());
    assert_eq!(
        d.asked(),
        [Ask::Keep(ORDER_STORE, "playlist_sort".into(), title)]
    );
}

#[test]
fn f003_ac004_a_tiles_menu_plays_pins_moves_and_hides_it() {
    let mut d = desk();
    d.open_menu("PL-0");
    d.pick("Shuffle");
    let Some(Ask::Gather {
        number, from, how, ..
    }) = d.asked().pop()
    else {
        panic!("nothing was asked for")
    };
    assert_eq!(from, [Place::Playlist("PL-0".into())]);
    assert_eq!(how, How::Shuffle);
    d.core(|c| {
        c.radio = Some(Started {
            number,
            how,
            songs: Ok(page_songs()),
            source: Default::default(),
        })
    });
    assert!(matches!(&d.played()[..], [player::Ask::Start(s)] if s.shuffle && s.songs.len() == 8));

    for (label, ask) in [
        ("Pin to the top", Ask::PinHere("PL-0".into(), true)),
        ("Hide from Library", Ask::Hide("PL-0".into(), true)),
    ] {
        d.open_menu("PL-0");
        d.pick(label);
        assert_eq!(d.asked(), [ask]);
    }
    d.open_menu("PL-0");
    d.pick("Move to a folder");
    d.click("into-folder:weekend");
    let into = Some("folder:weekend".to_owned());
    assert_eq!(d.asked(), [Ask::MoveTo("PL-0".into(), into)]);
    d.open_menu("folder:folder:weekend");
    d.pick("Take the folder apart");
    assert_eq!(d.asked(), [Ask::TakeApart("folder:weekend".into())]);
}

#[test]
fn f003_ac004_songs_added_to_the_queue_do_not_stop_what_plays() {
    let mut d = desk();
    d.open_menu("PL-0");
    d.pick("Add to queue");
    let Some(Ask::Gather { number, how, .. }) = d.asked().pop() else {
        panic!("nothing was asked for")
    };
    d.core(|c| {
        c.radio = Some(Started {
            number,
            how,
            songs: Ok(page_songs()),
            source: Default::default(),
        })
    });
    assert!(matches!(&d.played()[..], [player::Ask::AddToQueue(s)] if s.len() == 8));
}

#[test]
fn f003_ac004_the_listeners_order_by_the_keyboard_and_by_the_pointer() {
    let mut d = desk();
    let ids = |asked: Vec<Ask>| match &asked[..] {
        [Ask::Arrange(ids)] => ids.join(" "),
        other => panic!("{other:?}"),
    };
    d.click(DONE);
    let first = "arrange-prism:everything-i-like";
    d.rt.update(move |_, tx| tx.focus(first, true));
    d.frame();
    d.key(Key::Down, true);
    let all = "prism:late-night-drive prism:everything-i-like PL-0 PL-1 PL-2 PL-3 PL-4 PL-5";
    assert_eq!(ids(d.asked()), all);
    assert_eq!(d.rt.presented_focus_key(), Some(first));
    // Past the end it stays where it is.
    d.key(Key::Up, true);
    d.asked();
    d.key(Key::Up, true);
    assert!(d.asked().is_empty());

    let ([x, y, w, h], _) = d.rt.presented("arrange-drag-PL-0").unwrap();
    let (x, y) = (x + w / 2.0, y + h / 2.0);
    d.rt.pointer_move(x, y);
    d.rt.pointer_down(x, y);
    for step in 1..=5 {
        d.rt.pointer_move(x, y + 20.0 * step as f32);
        d.frame();
    }
    d.rt.pointer_up(x, y + 100.0);
    d.frame();
    let all = "prism:everything-i-like prism:late-night-drive PL-1 PL-2 PL-0 PL-3 PL-4 PL-5";
    assert_eq!(ids(d.asked()), all);
    // A playlist made meanwhile joins them.
    let more = library(|db| {
        prism_core::library::new_list(db, "Another", 1).unwrap();
    });
    d.core(|c| c.yours = Arc::new(more));
    assert_eq!(d.rt.state.library.order.as_ref().unwrap().len(), 9);
    d.click(DONE);
    assert!(d.shows("tile-new"));
}

#[test]
fn f003_ac004_a_link_opens_its_playlist_and_a_wrong_one_is_said() {
    let mut d = desk();
    d.click(LINK);
    let typed = |d: &mut Desk, t: &'static str| {
        d.rt.update(move |s, _| {
            if let Some(p) = &mut s.pages.popup {
                p.name.replace_text(t);
            }
        });
        d.frame();
        d.click("new-list");
    };
    typed(&mut d, "https://example.com/?list=PL1");
    assert!(d.shows("popup-wrong") && d.asked().is_empty());
    typed(&mut d, "https://music.youtube.com/playlist?list=PLabc");
    assert_eq!(d.asked(), [Ask::Open(Place::Playlist("PLabc".into()))]);
    assert!(d.gone("popup"));
}

#[test]
fn f003_ac002_what_did_not_load_is_said_beside_what_is_here() {
    let mut d = desk();
    d.core(|c| c.unread = vec![(Tab::Playlists, Trouble::Offline)]);
    assert!(d.shows("tile-PL-0"));
    assert!(d.says("Your YouTube Music playlists didn't load. There is no network connection."));
    d.click("library-again");
    assert_eq!(d.asked(), [Ask::Sync]);
}

#[test]
fn f003_ac002_the_accounts_history_is_asked_for_and_said_when_it_fails() {
    let mut d = desk();
    d.click("tab-History");
    d.click("history-true");
    assert_eq!(d.asked(), [Ask::History]);
    assert!(d.shows("library-blank-0"));
    let days = vec![("Today".to_owned(), page_songs())];
    d.core(|c| c.history = Some(Ok(Arc::new(days))));
    assert!(d.shows("played-1-track-00001"));
    d.core(|c| c.history = Some(Err(Trouble::Other)));
    assert!(d.says("Your YouTube Music history didn't load. Try again."));
}

#[test]
fn f003_ac002_signing_in_from_an_empty_library_can_be_left() {
    let mut d = desk_with(pages::State::default());
    assert!(d.says("Your playlists and saved albums will be here."));
    d.click("library-sign-in");
    assert!(matches!(d.rt.state.screen, Screen::Pair(_)));
    d.click(LEAVE_PAIR);
    assert!(d.rt.state.screen == Screen::Home(Dest::Library));
    assert_eq!(d.port.calls.lock().unwrap().last(), Some(&"close_pairing"));
}

#[test]
fn f003_ac004_coming_back_from_a_folder_is_to_its_tile() {
    let mut d = desk();
    let key = "tile-folder:folder:weekend";
    d.click(key);
    assert_eq!(
        d.asked(),
        [Ask::Open(Place::Folder("folder:weekend".into()))]
    );
    d.click("page-back");
    assert_eq!(d.rt.presented_focus_key(), Some(key));
}

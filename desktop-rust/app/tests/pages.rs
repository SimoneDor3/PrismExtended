//! F-004 AC-003 and AC-004: what the album, artist and playlist pages do (`prism_desktop::pages`, `screens::pages`),
//! headless, with a fake core.

use prism_core::library::OwnList;
use prism_core::pages::{self, Ask, Collection, How, NewList, Page, Place, Radio, Started};
use prism_core::player::queue::Kind;
use prism_core::search::{Paging, Trouble};
use prism_core::ytm::model::{BrowseItem, Song};
use prism_desktop::fixtures::{
    FakePort, NOW, PC, album_page, artist_page, found, own_list, page_songs, playing, searched,
};
use prism_desktop::pages::{BACK, FILTER, MORE, SORT};
use prism_desktop::player::{self, Start, on_key};
use prism_desktop::shell::Dest;
use prism_desktop::{OUTFIT, Screen, Snapshot, State, view};
use rune::{Env, Key, KeyEvent, Mods, PointerButton, Runtime};
use std::sync::Arc;

struct Desk {
    rt: Runtime<State>,
    port: Arc<FakePort>,
    /// What the core says of the pages.
    core: pages::State,
    now: u64,
}

fn album() -> Place {
    Place::Album("album-0".into())
}

fn dua() -> Place {
    Place::Artist("artist-1".into())
}

fn list() -> Place {
    Place::Playlist("VLPL1".into())
}

/// A playlist of YouTube Music's.
fn yt_list(songs: Vec<Song>) -> Collection {
    let mut c = own_list(songs);
    c.page.id = "VLPL1".into();
    c.page.owned = false;
    c
}

fn collection(c: Collection) -> Page {
    Page::Collection(Arc::new(c))
}

/// Search's results for "daft punk", at a window's size.
fn desk_of(size: (f32, f32)) -> Desk {
    let port = Arc::new(FakePort::default());
    let s = State::new(port.clone(), PC, Screen::Home(Dest::Search));
    let s = searched(
        s,
        "daft punk",
        prism_core::ytm::req::SearchFilter::Top,
        Some(found()),
    );
    let mut rt = Runtime::new(s, view, size, Env::new(true, 1.0));
    rt.on_key = Some(on_key);
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    let core = pages::State::default();
    Desk {
        rt,
        port,
        core,
        now: NOW,
    }
}

/// Tall enough that the mini player covers nothing that is pressed.
fn desk() -> Desk {
    desk_of((1280.0, 1000.0))
}

/// `page` open at `place`.
fn desk_at(place: Place, page: Page) -> Desk {
    let mut d = desk();
    let at = place.clone();
    d.rt.update(|s, tx| s.open_page(at, None, tx));
    d.came(place, page);
    d.paged();
    d
}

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

    /// The core says something new of the pages.
    fn core(&mut self, change: impl FnOnce(&mut pages::State)) {
        change(&mut self.core);
        self.tick();
    }

    /// What the UI does at every tick.
    fn tick(&mut self) {
        let mut snap = Snapshot {
            pages: Arc::new(self.core.clone()),
            search: self.rt.state.search.now.clone(),
            ..Snapshot::default()
        };
        snap.player = playing();
        let now = self.now;
        self.rt.update_if(|s, _| s.observe(&snap, now));
        self.frame();
    }

    fn came(&mut self, place: Place, page: Page) {
        self.core(|c| {
            c.pages.retain(|(p, _)| *p != place);
            c.pages.push((place, page));
        });
    }

    fn word(&mut self, word: &str) {
        self.core(|c| c.word = (c.word.0 + 1, word.into()));
    }

    fn paged(&self) -> Vec<Ask> {
        std::mem::take(&mut *self.port.paged.lock().unwrap())
    }

    fn asked(&self) -> Vec<player::Ask> {
        std::mem::take(&mut *self.port.asked.lock().unwrap())
    }

    /// The one list that was started.
    fn started(&self) -> Start {
        match &self.asked()[..] {
            [player::Ask::Start(s)] => (**s).clone(),
            other => panic!("not one start: {other:?}"),
        }
    }

    /// The radio that was asked for, and its number.
    fn radio(&self) -> (u64, Radio, String) {
        match &self.paged()[..] {
            [
                Ask::Radio {
                    number,
                    from,
                    source,
                },
            ] => (*number, from.clone(), source.title.clone()),
            other => panic!("not one radio: {other:?}"),
        }
    }

    fn radio_came(&mut self, number: u64, songs: Result<Vec<Song>, Trouble>) {
        let source = prism_core::player::queue::Source {
            kind: Kind::Radio,
            title: "a radio".into(),
            origin: None,
        };
        self.core(|c| {
            c.radio = Some(Started {
                number,
                how: How::Play,
                songs,
                source,
            })
        });
    }

    fn focus(&self) -> Option<&str> {
        self.rt.presented_focus_key()
    }

    fn shows(&self, key: &str) -> bool {
        let all = self.rt.elements();
        all.iter()
            .any(|e| e.key.as_deref() == Some(key) && !e.exiting)
    }

    /// The labels of the menu that is open.
    fn menu(&self) -> Vec<String> {
        let lines = self.rt.state.pages.lines();
        lines.into_iter().map(|l| l.label).collect()
    }

    /// Presses the menu's line of this name.
    fn choose(&mut self, label: &str) {
        let at = self.menu().iter().position(|l| l == label);
        let at = at.unwrap_or_else(|| panic!("no {label} in {:?}", self.menu()));
        self.click(&format!("menu-{at}"));
    }

    fn said(&mut self) -> Option<String> {
        self.rt.state.pages.said.take()
    }

    fn tree(&self) -> String {
        self.rt.accessibility_json().to_string()
    }

    fn places(&self) -> Vec<&Place> {
        self.rt.state.pages.open.iter().map(|o| &o.place).collect()
    }
}

fn ids(songs: &[Song]) -> Vec<&str> {
    songs.iter().map(|s| s.id.as_str()).collect()
}

const ALT: Mods = Mods {
    shift: false,
    cmd: false,
    alt: true,
    ctrl: false,
    logo: false,
};

// ---------------------------------------------------------------- open and back

#[test]
fn f004_ac003_what_search_finds_opens_its_page_and_back_returns() {
    let mut d = desk();
    d.click("card-album-0");
    assert_eq!(d.paged(), [Ask::Open(album())]);
    assert_eq!(d.focus(), Some(BACK));
    assert!(d.shows("page-loading") && !d.shows("search-box"));
    d.came(album(), collection(album_page()));
    assert_eq!(d.said().as_deref(), Some("Random Access Memories"));
    assert_eq!(d.focus(), Some(BACK), "it is the same button");
    assert!(d.shows("page-title") && !d.shows("page-loading"));
    d.click("page-artist-of-Daft Punk");
    let artist = Place::Artist("of-Daft Punk".into());
    assert_eq!(d.places(), [&album(), &artist]);
    // Every way back, one page at a time, to where the focus was.
    d.key(Key::Escape);
    assert_eq!(d.places(), [&album()]);
    assert_eq!(d.focus(), Some("page-artist-of-Daft Punk"));
    d.key_with(Key::Left, ALT);
    assert!(d.places().is_empty() && d.shows("search-top"));
    assert_eq!(d.focus(), Some("card-album-0"));
    d.click("card-album-0");
    d.click(BACK);
    assert!(d.places().is_empty());
    d.click("card-album-0");
    d.rt.button_down(700.0, 400.0, PointerButton::Back);
    d.rt.button_up(700.0, 400.0, PointerButton::Back);
    d.frame();
    assert!(d.places().is_empty());
}

#[test]
fn f004_ac003_the_rail_leaves_the_pages_and_search_is_as_it_was() {
    let mut d = desk_at(album(), collection(album_page()));
    d.click("rail-search");
    assert!(d.places().is_empty() && d.shows("search-top"));
    d.click("card-album-0");
    d.click("rail-library");
    assert_eq!(d.rt.state.screen, Screen::Home(Dest::Library));
    assert!(d.places().is_empty());
}

#[test]
fn f004_ac003_back_is_where_the_page_was_scrolled_to() {
    let songs = (0..200)
        .map(|i| Song::new(format!("s{i}"), format!("s{i}")))
        .collect();
    let mut d = desk_at(list(), collection(yt_list(songs)));
    let key = "page-playlist-VLPL1";
    d.rt.update(move |_, tx| tx.scroll_to_instant(key, 0.0, 4_000.0));
    d.frame();
    assert!(d.shows("song-s72") && !d.shows("song-s0"));
    d.rt.update(|s, tx| s.open_page(dua(), None, tx));
    d.came(dua(), Page::Artist(Arc::new(artist_page())));
    d.click(BACK);
    d.frame();
    assert!(d.shows("song-s72") && !d.shows("song-s0"));
}

#[test]
fn f004_ac003_a_page_the_core_let_go_is_loaded_again_on_the_way_back() {
    let mut d = desk_at(album(), collection(album_page()));
    d.rt.update(|s, tx| s.open_page(dua(), None, tx));
    d.core(|c| c.pages.clear());
    d.paged();
    d.click(BACK);
    assert_eq!(d.paged(), [Ask::Open(album())]);
}

// ---------------------------------------------------------------- playing

#[test]
fn f004_ac003_play_shuffle_and_a_song_play_the_album() {
    let mut d = desk_at(album(), collection(album_page()));
    d.click("page-play");
    let s = d.started();
    assert_eq!(
        (s.songs.clone(), s.from, s.shuffle),
        (page_songs(), 0, false)
    );
    assert_eq!(
        (s.source.kind, &*s.source.title),
        (Kind::Album, "Random Access Memories")
    );
    assert_eq!(s.source.origin.as_deref(), Some("OLAK-ram"));
    d.click("page-shuffle");
    assert!(d.started().shuffle);
    d.click("song-track-00003");
    let s = d.started();
    assert_eq!((s.songs.len(), s.from, s.shuffle), (8, 2, false));
}

#[test]
fn f004_ac003_a_playlist_plays_as_it_shows() {
    let mut d = desk_at(list(), collection(yt_list(page_songs())));
    d.click(FILTER);
    d.typing("punk ti");
    // "Fragments of Time" alone has both words.
    d.click("page-play");
    let s = d.started();
    assert_eq!(ids(&s.songs), ["track-00007"]);
    assert_eq!(
        (s.source.kind, s.source.origin.as_deref()),
        (Kind::Playlist, Some("PL1"))
    );
    // In the box Escape empties it, and doesn't go back.
    d.click(FILTER);
    d.key(Key::Escape);
    assert_eq!((d.rt.state.pages.rows(), d.places().len()), (8, 1));
    d.click(SORT);
    let modes = ["Original order", "Title", "Artist", "Duration", "Album"];
    assert_eq!(d.menu(), modes);
    d.choose("Duration");
    d.click("song-track-00005");
    let s = d.started();
    let by_length = [
        "track-00005",
        "track-00006",
        "track-00007",
        "track-00002",
        "track-00003",
        "track-00001",
        "track-00008",
        "track-00004",
    ];
    assert_eq!((ids(&s.songs), s.from), (by_length.to_vec(), 0));
    d.click(FILTER);
    d.typing("zzz");
    assert!(d.tree().contains("No songs match “zzz”."));
    d.click("page-play");
    assert!(d.asked().is_empty());
}

#[test]
fn f004_ac003_the_rest_of_a_long_list_joins_what_plays() {
    let some = |n: std::ops::Range<usize>| -> Vec<Song> {
        n.map(|i| Song::new(format!("s{i}"), format!("s{i}")))
            .collect()
    };
    let part = |to, paging| {
        let mut c = yt_list(some(0..to));
        c.paging = paging;
        collection(c)
    };
    let mut d = desk_at(list(), part(3, Paging::Coming));
    d.click("page-play");
    d.asked();
    d.came(list(), part(5, Paging::Coming));
    assert_eq!(d.asked(), [player::Ask::Rest("PL1".into(), some(3..5))]);
    d.came(list(), part(6, Paging::Idle));
    assert_eq!(d.asked(), [player::Ask::Rest("PL1".into(), some(5..6))]);
    // Sorted too, as on Android; a radio that fails takes nothing away from it.
    d.came(list(), part(3, Paging::Coming));
    d.click(SORT);
    d.choose("Title");
    d.click("page-play");
    d.asked();
    d.click(MORE);
    d.choose("Start radio");
    let (number, ..) = d.radio();
    d.radio_came(number, Err(Trouble::Offline));
    d.came(list(), part(4, Paging::Coming));
    assert_eq!(d.asked(), [player::Ask::Rest("PL1".into(), some(3..4))]);
    // Nothing joins once something else was started.
    d.click("song-more-s1");
    d.choose("Start radio");
    d.asked();
    d.came(list(), part(6, Paging::Idle));
    assert!(d.asked().is_empty());
}

#[test]
fn f004_ac003_an_artists_play_goes_on_into_the_whole_list() {
    let whole = || -> Vec<Song> {
        let more = (8..40).map(|i| Song::new(format!("top-{i:07}"), format!("t{i}")));
        artist_page().top.into_iter().chain(more).collect()
    };
    let page = |paging, all| {
        let a = prism_core::pages::Artist {
            paging,
            all,
            ..artist_page()
        };
        Page::Artist(Arc::new(a))
    };
    let mut d = desk_at(dua(), page(Paging::Coming, Vec::new()));
    d.click("page-play");
    assert_eq!(d.started().songs.len(), 8);
    d.came(dua(), page(Paging::Idle, whole()));
    let rest = whole()[8..].to_vec();
    assert_eq!(d.asked(), [player::Ask::Rest("artist-1".into(), rest)]);
    d.click("page-play");
    assert_eq!(d.started().songs.len(), 40);
}

#[test]
fn f004_ac003_the_rest_that_didnt_load_is_asked_for_again() {
    let mut c = yt_list(page_songs());
    c.paging = Paging::Failed;
    let mut d = desk_at(list(), collection(c));
    d.click("page-rest-again");
    assert_eq!(d.paged(), [Ask::More(list())]);
}

#[test]
fn f004_ac003_an_artist_plays_shuffles_and_starts_a_radio() {
    let mut d = desk_at(dua(), Page::Artist(Arc::new(artist_page())));
    d.click("page-play");
    let s = d.started();
    assert_eq!(
        (s.songs.len(), s.from, &*s.source.title),
        (8, 0, "Dua Lipa: Top songs")
    );
    d.click("song-top-0000003");
    assert_eq!(d.started().from, 3);
    d.click("page-shuffle");
    let (_, from, title) = d.radio();
    assert_eq!((&*from.list, &*title), ("RDAO-dua", "Dua Lipa"));
    d.click("page-radio");
    let (number, from, title) = d.radio();
    assert_eq!((&*from.list, &*title), ("RDEM-dua", "Dua Lipa mix"));
    d.radio_came(number, Ok(page_songs()));
    assert_eq!(d.started().songs, page_songs());
    // Told again of the same radio, it doesn't start again.
    d.core(|_| {});
    assert!(d.asked().is_empty());
}

#[test]
fn f004_ac003_a_late_radio_does_not_play_over_what_was_started_since() {
    let mut d = desk_at(dua(), Page::Artist(Arc::new(artist_page())));
    d.click("page-shuffle");
    let (first, ..) = d.radio();
    d.click("page-radio");
    let (second, ..) = d.radio();
    d.radio_came(first, Ok(page_songs()));
    assert!(d.asked().is_empty(), "the older of two");
    d.click("page-play");
    d.asked();
    d.radio_came(second, Ok(page_songs()));
    assert!(d.asked().is_empty(), "something else plays");
}

#[test]
fn f004_ac004_a_radio_that_fails_says_so() {
    let mut d = desk_at(dua(), Page::Artist(Arc::new(artist_page())));
    d.click("page-radio");
    let (number, ..) = d.radio();
    d.radio_came(number, Err(Trouble::Offline));
    let said = d.said().unwrap_or_default();
    assert!(said.starts_with("That didn't start."), "{said}");
    assert!(d.shows("toast") && d.asked().is_empty());
    // For a moment only.
    d.now += prism_desktop::pages::TOAST_MS;
    d.tick();
    assert!(!d.shows("toast"));
}

#[test]
fn f004_ac003_a_mix_among_the_results_plays() {
    let mut d = desk();
    let mix = BrowseItem::Playlist {
        id: "VLRDTMAK1".into(),
        title: "My mix".into(),
        subtitle: String::new(),
        thumbnail: None,
        is_mix: true,
        seed_video_id: Some("seed".into()),
        params: Some("wAEB".into()),
        owned: false,
    };
    let list = prism_core::search::Found::List(vec![mix]);
    d.rt.update(move |s, _| {
        Arc::make_mut(&mut s.search.now)
            .results
            .as_mut()
            .unwrap()
            .found = list
    });
    d.rt.update(|s, _| {
        s.search.asked.as_mut().unwrap().filter = prism_core::ytm::req::SearchFilter::Playlists
    });
    d.frame();
    d.click("found-VLRDTMAK1");
    let (_, from, title) = d.radio();
    let want = Radio {
        list: "RDTMAK1".into(),
        video: Some("seed".into()),
        params: Some("wAEB".into()),
    };
    assert_eq!((from, &*title), (want, "My mix"));
    assert!(d.places().is_empty());
}

// ---------------------------------------------------------------- the menus

#[test]
fn f004_ac003_a_songs_menu_does_what_androids_does() {
    let mut d = desk_at(album(), collection(album_page()));
    let open = |d: &mut Desk| d.click("song-more-track-00002");
    open(&mut d);
    // Not "Go to album": this is it.
    assert_eq!(
        d.menu(),
        [
            "Play next",
            "Add to queue",
            "Start radio",
            "Add to liked songs",
            "Add to playlist",
            "Go to artist",
            "Not for me"
        ]
    );
    let second = vec![page_songs()[1].clone()];
    d.choose("Play next");
    assert_eq!(d.asked(), [player::Ask::PlayNext(second.clone())]);
    assert_eq!(d.said().as_deref(), Some("Playing next"));
    open(&mut d);
    d.choose("Add to queue");
    assert_eq!(d.asked(), [player::Ask::AddToQueue(second.clone())]);
    open(&mut d);
    d.choose("Start radio");
    assert_eq!(d.asked(), [player::Ask::Radio(Box::new(second[0].clone()))]);
    open(&mut d);
    d.choose("Go to artist");
    assert_eq!(d.places()[1], &Place::Artist("of-Daft Punk".into()));
}

#[test]
fn f004_ac003_the_menus_work_from_the_keyboard() {
    let mut d = desk_at(album(), collection(album_page()));
    d.rt.update(|_, tx| tx.focus("song-track-00002", true));
    d.frame();
    let shift = Mods {
        shift: true,
        ..Mods::default()
    };
    d.key_with(Key::Function(10), shift);
    assert_eq!(d.focus(), Some("menu-0"));
    d.key(Key::Down);
    d.key(Key::Enter);
    assert!(matches!(&d.asked()[..], [player::Ask::AddToQueue(s)] if s[0].id == "track-00002"));
    assert_eq!(d.focus(), Some("song-track-00002"));
    d.key_with(Key::Function(10), shift);
    d.key(Key::Escape);
    // Escape closed the menu, not the page.
    assert!(!d.shows("popup"));
    assert_eq!((d.places().len(), d.focus()), (1, Some("song-track-00002")));
}

#[test]
fn f004_ac003_a_right_click_opens_the_songs_menu() {
    let mut d = desk_at(album(), collection(album_page()));
    let [x, y, w, h] = d.rt.presented("song-track-00004").expect("a row").0;
    d.rt.secondary_down(x + w / 2.0, y + h / 2.0);
    d.rt.secondary_up(x + w / 2.0, y + h / 2.0);
    d.frame();
    assert!(d.shows("popup"));
    d.choose("Play next");
    assert!(matches!(&d.asked()[..], [player::Ask::PlayNext(s)] if s[0].id == "track-00004"));
}

#[test]
fn f004_ac003_the_pages_menu_queues_all_of_it_and_starts_its_radio() {
    let mut d = desk_at(album(), collection(album_page()));
    d.click(MORE);
    assert_eq!(
        d.menu(),
        [
            "Play next",
            "Add to queue",
            "Start radio",
            "Add to playlist",
            "Pin to Home"
        ]
    );
    d.choose("Add to queue");
    assert_eq!(d.asked(), [player::Ask::AddToQueue(page_songs())]);
    d.click(MORE);
    d.choose("Start radio");
    let (_, from, title) = d.radio();
    assert_eq!(
        (&*from.list, &*title),
        ("RDAMPLOLAK-ram", "Random Access Memories radio")
    );
    // As the songs show.
    d.click(FILTER);
    d.typing("touch");
    d.click(MORE);
    d.choose("Play next");
    assert!(matches!(&d.asked()[..], [player::Ask::PlayNext(s)] if ids(s) == ["track-00008"]));
    // Half of a list that is still coming is not queued.
    let mut c = yt_list(page_songs());
    c.paging = Paging::Coming;
    let mut d = desk_at(list(), collection(c));
    d.click(MORE);
    d.choose("Play next");
    let asked = d.asked();
    assert!(asked.is_empty(), "{asked:?}");
}

#[test]
fn f004_ac003_songs_go_to_a_playlist_or_a_new_one() {
    let mut d = desk_at(album(), collection(album_page()));
    d.core(|c| {
        c.library.lists = vec![OwnList {
            id: "prism:late".into(),
            title: "Late night drive".into(),
            songs: 1,
        }];
    });
    let second = vec![page_songs()[1].clone()];
    d.click("song-more-track-00002");
    d.choose("Add to playlist");
    d.click("list-prism:late");
    assert_eq!(d.paged(), [Ask::AddTo("prism:late".into(), second)]);
    assert!(!d.shows("popup"));
    d.word("Added to Late night drive");
    assert_eq!(d.said().as_deref(), Some("Added to Late night drive"));
    assert!(d.shows("toast"));
    d.click(MORE);
    d.choose("Add to playlist");
    assert_eq!(d.focus(), Some("new-list-name"));
    d.typing("Road q");
    d.key(Key::Enter);
    let new = NewList {
        name: "Road q".into(),
        privacy: "PRIVATE".into(),
    };
    assert_eq!(d.paged(), [Ask::AddToNew(new, page_songs())]);
    assert!(d.asked().is_empty(), "the player's keys are the field's");
}

// ---------------------------------------------------------------- the library

#[test]
fn f004_ac003_save_follow_and_pin_turn_on_and_off() {
    let mut d = desk_at(album(), collection(album_page()));
    d.click("page-save");
    d.click("page-pin");
    assert_eq!(
        d.paged(),
        [Ask::Save(album(), true), Ask::Pin(album(), true)]
    );
    d.core(|c| {
        c.library.albums.insert("album-0".into());
        c.library.pins.insert(album().pin());
    });
    d.click("page-save");
    d.click(MORE);
    d.choose("Unpin from Home");
    assert_eq!(
        d.paged(),
        [Ask::Save(album(), false), Ask::Pin(album(), false)]
    );

    let mut d = desk_at(dua(), Page::Artist(Arc::new(artist_page())));
    d.click("page-follow");
    d.core(|c| {
        c.library.starred.insert("artist-1".into());
    });
    d.click("page-follow");
    assert_eq!(d.paged(), [Ask::Star(dua(), true), Ask::Star(dua(), false)]);
    d.click(MORE);
    d.choose("Pin to Home");
    assert_eq!(d.paged(), [Ask::Pin(dua(), true)]);
}

#[test]
fn f004_ac002_under_an_albums_songs_are_its_versions_and_more_of_its_artist() {
    let mut c = album_page();
    c.page.artists.insert(
        0,
        prism_core::ytm::model::ArtistRef {
            name: "Unlinked".into(),
            id: None,
        },
    );
    c.page.other_versions = vec![c.more[0].clone()];
    let mut d = desk_at(album(), collection(c));
    let tree = d.tree();
    let at = |t: &str| tree.find(t).unwrap_or_else(|| panic!("no {t}"));
    assert!(
        at("track-00008") < at("Other versions")
            && at("Other versions") < at("More from Daft Punk")
    );
    d.click("page-more-by-all");
    assert_eq!(d.places()[1], &Place::Artist("of-Daft Punk".into()));
}

#[test]
fn f004_ac003_an_empty_playlist_leads_to_search() {
    let own = Place::Playlist("prism:late".into());
    let mut d = desk_at(own, collection(own_list(Vec::new())));
    assert!(!d.shows("page-save"), "it is in the library already");
    d.click("page-add-songs");
    assert!(d.places().is_empty());
    assert_eq!(d.focus(), Some("search-box"));
}

// ---------------------------------------------------------------- slow, or not at all

#[test]
fn f004_ac004_the_window_answers_while_a_page_loads() {
    let mut d = desk();
    d.click("card-album-0");
    d.came(album(), Page::Coming);
    for _ in 0..50 {
        d.now += 500;
        d.tick();
    }
    assert!(d.shows("page-loading"));
    d.click("mini-play");
    assert_eq!(d.asked().len(), 1);
    // Left before it came: it doesn't come over what is there now.
    d.click(BACK);
    d.said();
    d.came(album(), collection(album_page()));
    assert!(d.shows("search-top") && !d.shows("page-title"));
    assert_eq!(d.said(), None);
}

#[test]
fn f004_ac004_what_didnt_load_says_why_and_can_be_tried_again() {
    let mut d = desk();
    d.click("card-album-0");
    d.paged();
    d.came(album(), Page::Failed(Trouble::Offline));
    let said = d.said().unwrap_or_default();
    assert!(said.starts_with("This album didn't load. "), "{said}");
    assert!(d.tree().contains("This album didn't load."));
    d.click("page-again");
    assert_eq!(d.paged(), [Ask::Open(album())]);
    d.came(album(), Page::Coming);
    assert!(d.shows("page-loading"));
    assert_eq!(d.focus(), Some(BACK));
    d.came(album(), Page::Gone);
    assert!(d.tree().contains("This album is no longer available."));
    assert!(!d.shows("page-again"));
}

#[test]
fn f004_ac004_the_focus_stays_on_back_whatever_comes() {
    let artist = || Page::Artist(Arc::new(artist_page()));
    for (place, page) in [(album(), collection(album_page())), (dua(), artist())] {
        let mut d = desk();
        let at = place.clone();
        d.rt.update(|s, tx| s.open_page(at, None, tx));
        d.frame();
        for page in [
            Page::Coming,
            Page::Failed(Trouble::Other),
            Page::Coming,
            page,
            Page::Gone,
        ] {
            d.came(place.clone(), page.clone());
            assert_eq!(d.focus(), Some(BACK), "{place:?} {page:?}");
        }
    }
}

#[test]
fn f004_ac004_an_artist_as_last_seen_says_so() {
    let mut a = artist_page();
    a.kept = Some(Trouble::Offline);
    let mut d = desk_at(dua(), Page::Artist(Arc::new(a)));
    assert!(d.shows("page-kept") && d.shows("page-top-0"));
    d.click("page-kept-again");
    assert_eq!(d.paged(), [Ask::Open(dua())]);
}

#[test]
fn f004_ac002_the_smallest_window_holds_every_button() {
    for (place, page) in [
        (album(), collection(album_page())),
        (dua(), Page::Artist(Arc::new(artist_page()))),
    ] {
        let mut d = desk_of((840.0, 600.0));
        let at = place.clone();
        d.rt.update(|s, tx| s.open_page(at, None, tx));
        d.came(place, page);
        for key in [BACK, MORE, "page-play", "page-shuffle"] {
            let [x, _, w, _] = d.rt.presented(key).unwrap_or_else(|| panic!("no {key}")).0;
            assert!(x >= 88.0 && x + w <= 840.0, "{key}: {x} + {w}");
        }
    }
}

// ---------------------------------------------------------------- changing things

fn own() -> Place {
    Place::Playlist("prism:late".into())
}

fn on_track(n: usize) -> String {
    format!("song-track-{n:05}")
}

fn titles(d: &Desk) -> Vec<String> {
    let p = &d.rt.state.pages;
    (0..p.rows())
        .filter_map(|i| p.row(i))
        .map(|(_, s)| s.id.clone())
        .collect()
}

#[test]
fn f003_ac005_a_heart_pressed_twice_at_once_likes_and_unlikes() {
    let mut d = desk_at(album(), collection(album_page()));
    // The core answers neither before the second.
    d.click("song-like-track-00002");
    d.click("song-like-track-00002");
    let song = || Box::new(page_songs()[1].clone());
    assert_eq!(
        d.paged(),
        [Ask::Like(song(), true), Ask::Like(song(), false)]
    );
}

#[test]
fn f003_ac003_a_songs_menu_says_what_the_listener_thinks_of_it() {
    let mut d = desk_at(album(), collection(album_page()));
    d.core(|c| {
        Arc::make_mut(&mut c.yours).liked = ["track-00002".to_owned()].into();
        c.library.disliked = Arc::new(["track-00003".to_owned()].into());
    });
    d.click("song-more-track-00002");
    assert!(d.menu().contains(&"Remove from liked songs".into()));
    d.choose("Not for me");
    let song = |i: usize| Box::new(page_songs()[i].clone());
    assert_eq!(d.paged(), [Ask::Dislike(song(1), true)]);
    d.click("song-more-track-00003");
    d.choose("Not for me");
    assert_eq!(d.paged(), [Ask::Dislike(song(2), false)]);
    // Not in a playlist of the listener's: nothing to remove it from.
    d.click("song-more-track-00003");
    assert!(!d.menu().contains(&"Remove from this playlist".into()));
}

#[test]
fn f003_ac003_a_song_leaves_its_playlist_from_its_menu() {
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    d.click("song-more-track-00002");
    d.choose("Remove from this playlist");
    assert_eq!(d.paged(), [Ask::Remove(own(), "track-00002".into())]);
}

#[test]
fn f003_ac003_songs_move_with_alt_and_the_arrows() {
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    let first = on_track(1);
    d.rt.update(move |_, tx| tx.focus(first, true));
    d.frame();
    d.key_with(Key::Down, ALT);
    // At once, before the core has answered.
    assert_eq!(
        titles(&d)[..3],
        ["track-00002", "track-00001", "track-00003"]
    );
    d.key_with(Key::Down, ALT);
    assert_eq!(
        titles(&d)[..3],
        ["track-00002", "track-00003", "track-00001"]
    );
    assert_eq!(d.focus(), Some(&*on_track(1)));
    let to = |before: &str| Ask::Reorder {
        place: own(),
        song: "track-00001".into(),
        before: Some(before.into()),
    };
    assert_eq!(d.paged(), [to("track-00003"), to("track-00004")]);
    // The last place has none after it, and past it is nowhere.
    let last = on_track(8);
    d.rt.update(move |_, tx| tx.focus(last, true));
    d.frame();
    d.key_with(Key::Down, ALT);
    assert!(d.paged().is_empty());
}

#[test]
fn f003_ac003_songs_move_by_their_handle_only_as_the_playlist_has_them() {
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    let [x, y, w, h] = d.rt.presented("song-drag-track-00002").expect("a handle").0;
    let (x, y) = (x + w / 2.0, y + h / 2.0);
    d.rt.pointer_move(x, y);
    d.rt.pointer_down(x, y);
    d.rt.pointer_move(x, y + 116.0);
    d.frame();
    assert_eq!(d.rt.state.pages.aside(3), -58.0);
    d.rt.pointer_up(x, y + 116.0);
    d.frame();
    assert_eq!(
        titles(&d)[1..4],
        ["track-00003", "track-00004", "track-00002"]
    );
    assert_eq!(
        d.paged(),
        [Ask::Reorder {
            place: own(),
            song: "track-00002".into(),
            before: Some("track-00005".into()),
        }]
    );
    d.click(FILTER);
    d.typing("lucky");
    assert!(!d.shows("song-drag-track-00001"));
    // Someone else's.
    let d = desk_at(list(), collection(yt_list(page_songs())));
    assert!(!d.shows("song-drag-track-00001") && !d.shows("page-edit"));
}

#[test]
fn f003_ac003_a_playlist_is_edited_from_its_page() {
    let mut c = own_list(page_songs());
    c.page.id = "VLPL1".into();
    c.page.description = Some("For the road".into());
    c.page.privacy = Some("PUBLIC".into());
    let mut d = desk_at(list(), collection(c));
    assert!(!d.shows("page-save"), "it is the listener's own");
    d.click("page-edit");
    assert_eq!(d.focus(), Some("details-name"));
    d.typing("!");
    d.click("privacy-UNLISTED");
    d.click("popup-save");
    let said = d.paged();
    let [
        Ask::Describe {
            title: Some(title),
            about: None,
            privacy,
            ..
        },
    ] = &said[..]
    else {
        panic!("{said:?}");
    };
    assert!(
        title.contains('!') && title.contains("Late night drive"),
        "{title}"
    );
    assert_eq!(privacy.as_deref(), Some("UNLISTED"));
    // One of Prism's own can be opened by nobody else.
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    d.click("page-edit");
    assert!(!d.shows("privacy-PUBLIC"));
    d.click("popup-cancel");
    assert!(!d.shows("popup") && d.paged().is_empty());
}

#[test]
fn f003_ac003_a_playlist_is_deleted_only_after_asking() {
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    d.click(MORE);
    d.choose("Delete playlist");
    assert!(d.paged().is_empty());
    // The first thing Enter reaches is not the one that can't be undone.
    assert_eq!(d.focus(), Some("popup-cancel"));
    d.click("popup-delete");
    let asked = d.paged();
    assert!(
        matches!(&asked[..], [Ask::Delete(i), ..] if i.id() == "prism:late"),
        "{asked:?}"
    );
    assert!(d.places().is_empty(), "its page went with it");
}

#[test]
fn f003_ac005_the_accounts_own_playlists_take_songs_too() {
    let mut d = desk_at(album(), collection(album_page()));
    let list = |id: &str, owned| BrowseItem::Playlist {
        id: id.into(),
        title: id.into(),
        subtitle: "Playlist • 3 songs".into(),
        thumbnail: None,
        is_mix: false,
        seed_video_id: None,
        params: None,
        owned,
    };
    d.core(|c| {
        let yours = Arc::make_mut(&mut c.yours);
        yours.signed_in = true;
        yours.playlists = vec![list("VLPL1", true), list("VLPL2", false)];
    });
    d.click("song-more-track-00002");
    d.choose("Add to playlist");
    assert!(!d.shows("list-VLPL2"), "someone else's");
    d.click("list-VLPL1");
    let song = vec![page_songs()[1].clone()];
    assert_eq!(d.paged(), [Ask::AddTo("VLPL1".into(), song)]);
}

#[test]
fn f003_ac005_an_older_state_of_the_core_does_not_undo_a_newer_press() {
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    let answers = |d: &Desk, n| d.port.number.store(n, std::sync::atomic::Ordering::Relaxed);
    answers(&d, 1);
    d.click("song-like-track-00001");
    answers(&d, 2);
    d.click("song-like-track-00002");
    let first = on_track(1);
    d.rt.update(move |_, tx| tx.focus(first, true));
    d.frame();
    answers(&d, 3);
    d.key_with(Key::Down, ALT);
    let liked = |d: &Desk| {
        let liked = &d.rt.state.pages.now.yours.liked;
        ["track-00001", "track-00002"].map(|id| liked.contains(id))
    };
    // What the core shows after the first of the three.
    d.core(|c| {
        c.handled = 1;
        Arc::make_mut(&mut c.yours).liked = ["track-00001".to_owned()].into();
    });
    assert_eq!(liked(&d), [true, true]);
    assert_eq!(titles(&d)[..2], ["track-00002", "track-00001"]);
    // Once it has handled them all, its word goes.
    d.core(|c| c.handled = 3);
    assert_eq!(liked(&d), [true, false]);
    assert_eq!(titles(&d)[..2], ["track-00001", "track-00002"]);
}

#[test]
fn f003_ac003_a_held_song_is_dropped_itself_when_the_order_changes_under_it() {
    let mut d = desk_at(own(), collection(own_list(page_songs())));
    let [x, y, w, h] = d.rt.presented("song-drag-track-00002").expect("a handle").0;
    let (x, y) = (x + w / 2.0, y + h / 2.0);
    d.rt.pointer_move(x, y);
    d.rt.pointer_down(x, y);
    d.rt.pointer_move(x, y + 58.0);
    d.frame();
    let mut songs = page_songs();
    songs.swap(0, 1);
    d.came(own(), collection(own_list(songs)));
    d.paged();
    d.rt.pointer_up(x, y + 58.0);
    d.frame();
    let asked = d.paged();
    assert!(
        matches!(&asked[..], [Ask::Reorder { song, .. }] if song == "track-00002"),
        "{asked:?}"
    );
}

#[test]
fn f003_ac005_a_new_playlist_for_songs_can_be_shared_too() {
    let mut d = desk_at(album(), collection(album_page()));
    d.core(|c| Arc::make_mut(&mut c.yours).signed_in = true);
    d.click("song-more-track-00002");
    d.choose("Add to playlist");
    assert!(!d.shows("privacy-UNLISTED"));
    d.typing("Road");
    d.click("privacy-UNLISTED");
    d.click("new-list");
    let asked = d.paged();
    assert!(
        matches!(&asked[..], [Ask::AddToNew(new, _)] if new.privacy == "UNLISTED" && new.name == "Road"),
        "{asked:?}"
    );
}

#[test]
fn f003_ac003_not_for_me_in_the_player_goes_on_to_the_next_song() {
    let mut d = desk_at(album(), collection(album_page()));
    d.click("mini");
    d.click("player-more");
    d.asked();
    d.choose("Not for me");
    assert_eq!(d.asked(), [player::Ask::Next]);
    assert!(matches!(&d.paged()[..], [Ask::Dislike(_, true)]));
    // Taken back, it only is.
    let song = d.rt.state.player.song().unwrap().id.clone();
    d.core(|c| c.library.disliked = Arc::new([song].into()));
    d.click("player-more");
    d.choose("Not for me");
    assert!(d.asked().is_empty());
}

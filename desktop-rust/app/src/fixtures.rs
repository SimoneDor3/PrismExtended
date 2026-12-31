//! The render and state tests' hook: each render name's state, built with a [FakePort] and fixed values.

use crate::covers::{Look, LookOptions, look_of};
use crate::home::Moment;
use crate::pages::{Menu, Open};
use crate::player::{Ask, Background, Layout, Pane, PlayerPrefs, Times, TitleAlign};
use crate::screens::first_sync::{Phase, SyncView};
use crate::screens::pair::{PairStatus, PairView};
use crate::shell::Dest;
use crate::{Opened, Port, Screen, Snapshot, State};
use image::{DynamicImage, RgbaImage};
use prism_core::account::AccountInfo;
use prism_core::db::Db;
use prism_core::home::Home;
use prism_core::library;
use prism_core::my_library::{self, Account, SETTINGS_STORE, Tab, Yours};
use prism_core::pages::{Artist, Collection, Items, Page, Place};
use prism_core::player::engine;
use prism_core::player::queue::{Kind, Queue, Repeat, Source};
use prism_core::search::{Found, Paging, Results, Suggested, Trouble};
use prism_core::sync::merge::Typed;
use prism_core::ytm::model::{
    AlbumRef, ArtistPage, ArtistRef, BrowseItem, CollectionKind, CollectionPage, Shelf, Song,
};
use prism_core::ytm::req::SearchFilter;
use prism_core::ytm::search_rank::TopSearch;
use rune::Pixels;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

/// Records what the UI asks of the core.
pub struct FakePort {
    pub calls: Mutex<Vec<&'static str>>,
    pub opened: Opened,
    pub asked: Mutex<Vec<Ask>>,
    pub searched: Mutex<Vec<prism_core::search::Ask>>,
    pub paged: Mutex<Vec<prism_core::pages::Ask>>,
    /// The covers handed out: the same picture each time, as [crate::covers::Covers] does.
    pub art: Mutex<HashMap<(String, u32), Pixels>>,
    /// No cover comes.
    pub no_covers: bool,
    /// What the next asks are numbered; 0 is a player that answers at once.
    pub number: std::sync::atomic::AtomicU64,
}

impl Default for FakePort {
    fn default() -> FakePort {
        FakePort {
            calls: Mutex::default(),
            opened: Opened {
                code: CODE.into(),
                link: Some(LINK.into()),
            },
            asked: Mutex::default(),
            searched: Mutex::default(),
            paged: Mutex::default(),
            art: Mutex::default(),
            no_covers: false,
            number: Default::default(),
        }
    }
}

impl FakePort {
    fn call(&self, what: &'static str) {
        self.calls.lock().unwrap().push(what);
    }
}

impl Port for FakePort {
    fn open_pairing(&self) -> Opened {
        self.call("open_pairing");
        self.opened.clone()
    }

    fn close_pairing(&self) {
        self.call("close_pairing");
    }

    fn mark_welcomed(&self) {
        self.call("mark_welcomed");
    }

    fn play(&self, ask: Ask) -> u64 {
        self.asked.lock().unwrap().push(ask);
        self.number.load(std::sync::atomic::Ordering::SeqCst)
    }

    fn search(&self, ask: prism_core::search::Ask) {
        self.searched.lock().unwrap().push(ask);
    }

    fn pages(&self, ask: prism_core::pages::Ask) -> u64 {
        self.paged.lock().unwrap().push(ask);
        self.number.load(std::sync::atomic::Ordering::Relaxed)
    }

    fn quitting(&self) {
        self.call("quitting");
    }

    fn art(&self, url: &str, side: u32) -> Option<Pixels> {
        if self.no_covers {
            return None;
        }
        let mut art = self.art.lock().unwrap();
        let made = || Pixels::from_rgba(side, side, cover(url, side).into_raw());
        Some(art.entry((url.into(), side)).or_insert_with(made).clone())
    }

    fn look(&self, url: &str, options: LookOptions) -> Option<Option<Look>> {
        let cover = DynamicImage::from(cover(url, 544));
        Some(look_of(&cover, url, options).filter(|_| !self.no_covers))
    }
}

pub const PC: &str = "LIVING-ROOM-PC";
pub const PHONE: &str = "Pixel 9";
pub const ACCOUNT: &str = "Alex";
pub const CODE: &str = "185557";
pub const NEW_CODE: &str = "730214";
pub const LINK: &str = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=185557&s=1";
const NEW_LINK: &str = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=730214&s=1";

/// The fixed clock of every fixture state.
pub const NOW: u64 = 100_000;

pub const RENDERS: &[&str] = &[
    "welcome-default-dark",
    "welcome-focus-continue-dark",
    "pair-waiting-dark",
    "pair-phone-pairing-dark",
    "pair-paired-dark",
    "pair-wrong-code-dark",
    "pair-not-found-30-s-dark",
    "pair-too-many-tries-dark",
    "first-sync-waiting-dark",
    "first-sync-bringing-dark",
    "first-sync-done-dark",
    "first-sync-dropped-dark",
    "first-sync-phone-is-new-dark",
    "shell-home-dark",
    "home-default-dark",
    "home-loading-dark",
    "home-new-listener-dark",
    "home-no-internet-dark",
    "player-up-next-dark",
    "player-no-lyrics-dark",
    "player-loading-dark",
    "player-reconnecting-dark",
    "player-queue-edit-dark",
    "player-layout-cover-dark",
    "player-options-blur-dark",
    "player-options-small-dark",
    "search-landing-dark",
    "search-typing-dark",
    "search-results-dark",
    "search-loading-dark",
    "search-error-dark",
    "search-no-results-dark",
    "search-songs-dark",
    "album-default-dark",
    "album-loading-dark",
    "album-error-dark",
    "artist-default-dark",
    "artist-loading-dark",
    "artist-offline-dark",
    "artist-error-dark",
    "library-default-dark",
    "library-loading-dark",
    "library-nothing-yet-dark",
    "library-error-dark",
    "library-list-dark",
    "library-4-columns-dark",
    "library-options-dark",
    "library-no-details-dark",
    "library-folders-last-dark",
    "library-hidden-tab-dark",
    "library-pinned-dark",
    "library-rearrange-dark",
    "library-folder-dark",
    "library-songs-dark",
    "library-albums-dark",
    "library-artists-dark",
    "library-history-dark",
    "playlist-default-dark",
    "playlist-loading-dark",
    "playlist-new-playlist-dark",
    "playlist-song-menu-dark",
    "playlist-moving-dark",
    "playlist-add-dark",
    "playlist-edit-dark",
    "playlist-edit-account-dark",
    "playlist-delete-dark",
    "library-new-playlist-dark",
    "player-song-menu-dark",
];

/// The mockups' songs: title, artist and the cover's two colours.
const SONGS: [(&str, &str, u32, u32); 6] = [
    ("Blinding Lights", "The Weeknd", 0xc01f1f, 0x1c0a05),
    ("Levitating", "Dua Lipa", 0x2b3a8f, 0xd9a0ff),
    ("Espresso", "Sabrina Carpenter", 0x1fa8e8, 0xf3e58a),
    ("Starboy", "The Weeknd", 0x1d3a73, 0xd81f4a),
    ("As It Was", "Harry Styles", 0xa03c18, 0xffd040),
    ("Flowers", "Miley Cyrus", 0xc2185b, 0xf8bbe0),
];

/// Song `i`'s cover: one colour running into the other, and on the first the mockup's sun.
fn cover(url: &str, side: u32) -> RgbaImage {
    let i = url.rsplit('/').next().and_then(|n| n.parse().ok());
    let (_, _, from, to) = SONGS[i.unwrap_or(0) % SONGS.len()];
    RgbaImage::from_fn(side, side, |x, y| {
        let at = |v: u32| (v as f32 + 0.5) / side as f32;
        let (x, y) = (at(x), at(y));
        if i == Some(0) && (x - 0.5).hypot(y - 0.42) < 0.136 {
            return image::Rgba([0xf3, 0xc6, 0xa0, 255]);
        }
        let t = (x * 0.35 + y) / 1.35;
        let part = |shift: u32| {
            let c = |v: u32| (v >> shift & 255) as f32;
            (c(from) + (c(to) - c(from)) * t) as u8
        };
        image::Rgba([part(16), part(8), part(0), 255])
    })
}

pub fn songs() -> Vec<Song> {
    let song = |(i, (title, artist, ..)): (usize, &(&str, &str, u32, u32))| Song {
        artists: vec![ArtistRef {
            name: (*artist).into(),
            id: None,
        }],
        album: Some(AlbumRef {
            title: (*title).into(),
            id: Some(format!("album-{i}")),
        }),
        duration_sec: 261,
        thumbnail: Some(format!("https://covers.test/{i}")),
        ..Song::new(format!("song-{i:06}"), (*title).to_owned())
    };
    SONGS.iter().enumerate().map(song).collect()
}

/// The first of [songs] playing at 2:04, from Daily Mix 1.
pub fn playing() -> engine::State {
    let mut queue = Queue::default();
    let source = Source {
        kind: Kind::Playlist,
        title: "Daily Mix 1".into(),
        origin: Some("mix".into()),
    };
    queue.start(songs(), 0, source, false);
    engine::State {
        song: Some("song-000000".into()),
        phase: engine::Phase::Playing,
        paused: false,
        position: 124.4,
        duration: Some(261.0),
        quality: Some("Opus 124 kbps".into()),
        updated: false,
        queue: Arc::new(queue),
        heard: 0,
    }
}

/// [s] with a song on, the player open (`None`: only the mini player) with `prefs`, and `change` made to what plays.
pub fn with_player(
    mut s: State,
    pane: Option<Option<Pane>>,
    prefs: PlayerPrefs,
    change: impl FnOnce(&mut engine::State),
) -> State {
    let mut snap = Snapshot {
        player: playing(),
        prefs,
        ..Snapshot::default()
    };
    change(&mut snap.player);
    s.observe(&snap, NOW);
    if let Some(pane) = pane {
        s.player.open = true;
        s.player.pane = pane;
    }
    s
}

/// The player's part of render [name].
fn player(name: &str, s: State) -> State {
    let up_next = Some(Some(Pane::UpNext));
    let lyrics = Some(Some(Pane::Lyrics));
    let plain = PlayerPrefs::default;
    match name {
        "player-up-next-dark" => with_player(s, up_next, plain(), |_| {}),
        "player-no-lyrics-dark" => with_player(s, lyrics, plain(), |_| {}),
        "player-song-menu-dark" => {
            let mut s = with_player(s, up_next, plain(), |_| {});
            if let Some(song) = s.player.song().cloned() {
                let more = "player-more";
                s.open_menu(Menu::Song(Box::new(song)), more.into(), more.into());
            }
            s
        }
        "player-loading-dark" => with_player(s, up_next, plain(), |p| {
            p.phase = engine::Phase::Loading;
            p.position = 0.0;
            p.quality = None;
        }),
        "player-reconnecting-dark" => with_player(s, up_next, plain(), |p| {
            p.phase = engine::Phase::Reconnecting;
        }),
        "player-queue-edit-dark" => {
            let mut s = with_player(s, up_next, plain(), |p| {
                let q = Arc::make_mut(&mut p.queue);
                let key = q.upcoming()[1].key;
                q.remove(key);
            });
            s.player.undo_until = Some(NOW + crate::player::UNDO_MS);
            let key = s.player.rows[0].song().map_or(0, |i| i.key);
            s.player.grab = Some(crate::player::Grab { key, dy: 50.0 });
            s
        }
        "player-layout-cover-dark" => {
            let prefs = PlayerPrefs {
                layout: Layout::Cover,
                ..plain()
            };
            with_player(s, Some(None), prefs, |_| {})
        }
        "player-options-blur-dark" => {
            let prefs = PlayerPrefs {
                background: Background::Blur,
                art_corners: 40.0,
                title_align: TitleAlign::Center,
                title_scale: 1.2,
                times: Times::Elapsed,
                buttons: vec![Pane::UpNext],
                shuffle_repeat: true,
                ..plain()
            };
            with_player(s, up_next, prefs, |p| {
                let q = Arc::make_mut(&mut p.queue);
                while q.repeat() != Repeat::One {
                    q.cycle_repeat();
                }
            })
        }
        "player-options-small-dark" => {
            let prefs = PlayerPrefs {
                art_corners: 0.0,
                title_scale: 0.82,
                times: Times::Left,
                look: LookOptions {
                    blur: 1.5,
                    ..LookOptions::default()
                },
                ..plain()
            };
            with_player(s, up_next, prefs, |p| p.paused = true)
        }
        _ => s,
    }
}

fn pair(status: PairStatus, code: &str, link: &str, opened_ms: u64) -> Screen {
    Screen::Pair(PairView {
        asked: matches!(status, PairStatus::Asking { .. }),
        code: code.into(),
        link: Some(link.into()),
        status,
        opened_ms,
    })
}

fn sync(phase: Phase) -> Screen {
    Screen::FirstSync(SyncView {
        phone: PHONE.into(),
        account: ACCOUNT.into(),
        initial: Some('A'),
        avatar: None,
        phase,
    })
}

/// The state of render [name]; `None` for other names.
pub fn state(name: &str) -> Option<State> {
    let screen = match name {
        "welcome-default-dark" | "welcome-focus-continue-dark" => Screen::Welcome,
        "pair-waiting-dark" => pair(PairStatus::Waiting, CODE, LINK, NOW),
        "pair-phone-pairing-dark" => {
            pair(PairStatus::Asking { from: PHONE.into() }, CODE, LINK, NOW)
        }
        "pair-paired-dark" => pair(PairStatus::Paired { name: PHONE.into() }, CODE, LINK, NOW),
        "pair-wrong-code-dark" => pair(PairStatus::WrongCode, NEW_CODE, NEW_LINK, NOW),
        "pair-not-found-30-s-dark" => pair(PairStatus::Waiting, CODE, LINK, NOW - 30_000),
        "pair-too-many-tries-dark" => pair(PairStatus::TooManyTries, CODE, LINK, NOW),
        "first-sync-waiting-dark" => sync(Phase::WaitingForPhone),
        "first-sync-bringing-dark" => sync(Phase::Bringing),
        "first-sync-done-dark" => sync(Phase::Done { since_ms: NOW }),
        "first-sync-dropped-dark" => sync(Phase::Dropped),
        "first-sync-phone-is-new-dark" => sync(Phase::PhoneIsNew),
        "shell-home-dark" => Screen::Home(Dest::Home),
        n if n.starts_with("playlist-") || n.starts_with("library-") => Screen::Home(Dest::Library),
        n if ["search-", "album-", "artist-"]
            .iter()
            .any(|p| n.starts_with(p)) =>
        {
            Screen::Home(Dest::Search)
        }
        n if RENDERS.contains(&n) => Screen::Home(Dest::Home),
        _ => return None,
    };
    let mut s = State::new(Arc::new(FakePort::default()), PC, screen);
    s.now_ms = NOW;
    if let Some(name) = name.strip_prefix("search-") {
        return Some(searching(
            name,
            with_player(s, None, PlayerPrefs::default(), |_| {}),
        ));
    }
    if name == "shell-home-dark" {
        // Signed out, before anything came.
        let moment = home("loading-dark").moment;
        let snap = Snapshot {
            moment,
            ..Snapshot::default()
        };
        return Some(at_home(s, snap));
    }
    if let Some(name) = name.strip_prefix("home-") {
        return Some(at_home(s, home(name)));
    }
    if let Some(name) = name.strip_prefix("library-") {
        let s = with_player(s, None, PlayerPrefs::default(), |_| {});
        return Some(in_library(name, s));
    }
    let page = name.split_once('-').and_then(|(kind, state)| {
        let place = place(kind)?;
        Some((page(&place, state)?, place))
    });
    if let Some((page, place)) = page {
        let s = with_player(s, None, PlayerPrefs::default(), |_| {});
        let mut s = opened(s, place, page);
        over_playlist(name, &mut s);
        return Some(s);
    }
    Some(player(name, s))
}

/// Where the pages of the renders are.
fn place(kind: &str) -> Option<Place> {
    Some(match kind {
        "album" => Place::Album("album-0".into()),
        "artist" => Place::Artist("artist-1".into()),
        "playlist" => Place::Playlist("prism:late".into()),
        _ => return None,
    })
}

/// What stands over the playlist of render [name]: its menu, a dialog, or a song on its way.
fn over_playlist(name: &str, s: &mut State) {
    if !name.starts_with("playlist-") {
        return;
    }
    let mut now = (*s.pages.now).clone();
    now.yours = Arc::new(library(|_| {}));
    now.library.lists = vec![library::OwnList {
        id: "prism:late".into(),
        title: "Late night drive".into(),
        songs: 8,
    }];
    let mut snap = s.last.clone();
    snap.pages = Arc::new(now);
    let song = Box::new(page_songs().remove(1));
    let more = "song-more-track-00002";
    let on_page = |s: &mut State, menu| s.open_menu(menu, "page-more".into(), "page-more".into());
    match name {
        "playlist-song-menu-dark" => {
            s.observe(&snap, NOW);
            let row = "song-track-00002";
            s.open_menu(Menu::Song(song), more.into(), row.into());
        }
        "playlist-moving-dark" => s.pages.grab = Some((song.id, 90.0)),
        "playlist-add-dark" => {
            s.observe(&snap, NOW);
            s.open_menu(Menu::Lists(vec![*song]), more.into(), more.into());
        }
        "playlist-edit-dark" | "playlist-edit-account-dark" => {
            s.edit_page("page-edit".into(), "page-edit".into());
        }
        "playlist-delete-dark" => {
            let item = library::item(&own_list(page_songs()).page);
            on_page(s, Menu::Delete(item));
        }
        _ => {}
    }
}

/// Page [place] in the `state` of a render's name.
fn page(place: &Place, state: &str) -> Option<Page> {
    Some(match state {
        "loading-dark" => Page::Coming,
        "error-dark" => Page::Failed(Trouble::Other),
        "offline-dark" => Page::Artist(Arc::new(Artist {
            kept: Some(Trouble::Offline),
            ..artist_page()
        })),
        "default-dark" => match place {
            Place::Album(_) => Page::Collection(Arc::new(album_page())),
            Place::Playlist(_) => Page::Collection(Arc::new(own_list(page_songs()))),
            Place::Artist(_) => Page::Artist(Arc::new(artist_page())),
            Place::Folder(_) | Place::Uploads | Place::Shelf { .. } => return None,
        },
        "new-playlist-dark" => Page::Collection(Arc::new(own_list(Vec::new()))),
        "edit-account-dark" => {
            let mut list = own_list(page_songs());
            list.page.id = "VLPL-0".into();
            list.page.privacy = Some("UNLISTED".into());
            Page::Collection(Arc::new(list))
        }
        "song-menu-dark" | "moving-dark" | "add-dark" | "edit-dark" | "delete-dark" => {
            Page::Collection(Arc::new(own_list(page_songs())))
        }
        _ => return None,
    })
}

/// [s] with `page` open.
pub fn opened(mut s: State, place: Place, page: Page) -> State {
    s.pages.open.push(Open::new(place.clone(), None));
    let mut snap = s.last.clone();
    snap.pages = Arc::new(prism_core::pages::State {
        pages: vec![(place, page)],
        ..Default::default()
    });
    s.observe(&snap, NOW);
    s.pages.said = None;
    s
}

/// What the core holds in render "home-[name]": the evening of the mockups, and Alex signed in.
pub fn home(name: &str) -> Snapshot {
    let mut yours = library(|_| {});
    yours.plays = songs().into_iter().map(|s| ("Today".into(), s)).collect();
    let new = name == "new-listener-dark";
    if new {
        let db = Db::open_in_memory().unwrap();
        yours = my_library::read(&db, Some(&Account::default()), false, NOW as i64).unwrap();
    }
    let shelf =
        |title: &str, line: Option<&str>, more: Option<&str>, items: Vec<BrowseItem>| Shelf {
            title: title.into(),
            strapline: line.map(String::from),
            more_browse_id: more.map(String::from),
            items,
            ..Shelf::default()
        };
    let picks = songs().into_iter().chain(page_songs());
    let picks = picks.map(|song| BrowseItem::Song { song, plays: None });
    let lists = ["Fall vibes", "Coffee shop", "Rainy day", "Soft pop"];
    let lists = lists.iter().enumerate();
    let albums = ["Discovery", "Homework", "Human After All"];
    let albums = albums.iter().enumerate();
    let here = Home {
        picks: Some(shelf("Quick picks", None, None, picks.collect())),
        shelves: vec![
            shelf(
                "Low key vibes",
                Some("EASE INTO THE DAY"),
                None,
                lists.map(|(i, t)| list(i, t, "YouTube Music")).collect(),
            ),
            shelf(
                "New releases",
                None,
                Some("FEmusic_new_releases_albums"),
                albums.map(|(i, t)| album(i, t)).collect(),
            ),
        ],
        failed: None,
    };
    let home = match name {
        "loading-dark" => Home::default(),
        "no-internet-dark" => Home {
            failed: Some(Trouble::Offline),
            ..Home::default()
        },
        _ => here,
    };
    Snapshot {
        account: Some(AccountInfo {
            name: ACCOUNT.into(),
            email: "alex@example.com".into(),
            avatar: String::new(),
            from: PHONE.into(),
        }),
        moment: Moment {
            hour: 19,
            weekday: 3,
            month: 12,
            day: 2,
        },
        player: if new {
            engine::State::default()
        } else {
            playing()
        },
        pages: Arc::new(prism_core::pages::State {
            yours: Arc::new(yours),
            home: Arc::new(home),
            ..Default::default()
        }),
        ..Snapshot::default()
    }
}

/// [s] with `snap` seen.
pub fn at_home(mut s: State, snap: Snapshot) -> State {
    s.observe(&snap, NOW);
    s.pages.said = None;
    s
}

/// A library as `change` leaves it: the mockups' playlists, a folder, and an account with its likes.
pub fn library(change: impl FnOnce(&mut Db)) -> Yours {
    let mut db = Db::open_in_memory().unwrap();
    let many = |n: usize| -> Vec<Song> {
        let song = |i: usize| Song {
            thumbnail: Some(format!("https://covers.test/{}", n + i)),
            ..Song::new(format!("{n:05}{i:06}"), format!("Song {i}"))
        };
        (0..n).map(song).collect()
    };
    for (title, songs) in [("Late night drive", 42), ("Everything I like", 1_100)] {
        let list = library::new_list(&db, title, songs as i64).unwrap();
        library::add_songs(&mut db, &list, &many(songs), 1).unwrap();
        // Ids as Prism makes them, but the same each time.
        let id = format!("prism:{}", title.replace(' ', "-").to_lowercase());
        db.conn()
            .execute_batch(&format!(
                "PRAGMA foreign_keys = OFF; UPDATE playlists SET id = '{id}', updated_at = {songs} WHERE id = '{list}'; \
                 UPDATE playlist_songs SET playlist_id = '{id}' WHERE playlist_id = '{list}';"
            ))
            .unwrap();
    }
    my_library::new_folder(&mut db, "Weekend", "PL-5", 1).unwrap();
    let sql = "UPDATE folders SET id = 'folder:weekend'; UPDATE folder_playlists SET folder_id = 'folder:weekend';";
    db.conn().execute_batch(sql).unwrap();
    change(&mut db);
    my_library::read(&db, Some(&account()), false, NOW as i64).unwrap()
}

fn account() -> Account {
    let lists = [
        ("Hip Hop Hits", "YouTube Music"),
        ("Classic Rock", "1,503 songs"),
        ("Pop Certified", "YouTube Music"),
        ("Chill Bangers", "YouTube Music"),
        ("Workout", "YouTube Music"),
        ("Saturday", "YouTube Music"),
    ];
    let lists = lists.iter().enumerate();
    Account {
        playlists: lists.map(|(i, (title, by))| list(i, title, by)).collect(),
        albums: ["Random Access Memories", "Discovery", "Homework"]
            .iter()
            .enumerate()
            .map(|(i, t)| album(i, t))
            .collect(),
        artists: vec![
            artist(1, "Dua Lipa", "12 songs"),
            artist(2, "Sabrina Carpenter", "4 songs"),
            artist(3, "The Weeknd", "31 songs"),
        ],
        liked: page_songs(),
        uploads: false,
        ..Account::default()
    }
}

fn list(i: usize, title: &str, by: &str) -> BrowseItem {
    BrowseItem::Playlist {
        id: format!("PL-{i}"),
        title: title.into(),
        subtitle: format!("Playlist • {by}"),
        thumbnail: Some(format!("https://covers.test/{i}")),
        is_mix: false,
        seed_video_id: None,
        params: None,
        owned: false,
    }
}

/// [s] with Library as `now` has it.
pub fn with_library(mut s: State, now: prism_core::pages::State) -> State {
    let mut snap = s.last.clone();
    snap.pages = Arc::new(now);
    s.observe(&snap, NOW);
    s.pages.said = None;
    s
}

/// Library's part of render "library-[name]".
fn in_library(name: &str, s: State) -> State {
    let set = |key: &'static str, value: Typed| {
        move |db: &mut Db| my_library::keep(db, SETTINGS_STORE, key, &value, 1).unwrap()
    };
    let yours = match name {
        "nothing-yet-dark" => {
            my_library::read(&Db::open_in_memory().unwrap(), None, false, 0).unwrap()
        }
        "loading-dark" => {
            let db = Db::open_in_memory().unwrap();
            my_library::read(&db, Some(&Account::default()), false, 0).unwrap()
        }
        "list-dark" => library(set("library_view", Typed::Str("LIST".into()))),
        "4-columns-dark" => library(set(crate::library::COLUMNS, Typed::Int(4))),
        "no-details-dark" => library(set("library_subtitles", Typed::Bool(false))),
        "folders-last-dark" => library(set("library_folders_last", Typed::Bool(true))),
        "hidden-tab-dark" => library(set("library_hidden_tabs", Typed::Str("ALBUMS".into()))),
        "pinned-dark" => library(|db| {
            my_library::pin(db, "PL-4", true, 1).unwrap();
            my_library::pin(db, "folder:folder:weekend", true, 1).unwrap();
        }),
        "artists-dark" => library(|db| {
            let sabrina = ArtistPage {
                id: "artist-2".into(),
                name: "Sabrina Carpenter".into(),
                thumbnail: Some("https://covers.test/2".into()),
                ..ArtistPage::default()
            };
            library::star(db, &sabrina, true, 1).unwrap();
        }),
        "history-dark" => {
            let mut yours = library(|_| {});
            let days = [
                "Today",
                "Today",
                "Today",
                "Yesterday",
                "Yesterday",
                "Monday",
            ];
            let days = days.iter().map(|d| (*d).to_owned());
            yours.plays = days.zip(page_songs()).collect();
            yours
        }
        _ => library(|_| {}),
    };
    let mut now = prism_core::pages::State {
        yours: Arc::new(yours),
        ..Default::default()
    };
    match name {
        "loading-dark" => now.reading = vec![Tab::Playlists],
        "error-dark" => now.unread = vec![(Tab::Playlists, Trouble::Other)],
        _ => {}
    }
    let mut s = with_library(s, now);
    s.library.tab = match name {
        "songs-dark" => Tab::Songs,
        "albums-dark" => Tab::Albums,
        "artists-dark" => Tab::Artists,
        "history-dark" => Tab::History,
        _ => Tab::Playlists,
    };
    s.library.arrange(&s.pages.now);
    match name {
        "rearrange-dark" => {
            s.rearrange();
            s.library.grab = Some(crate::library::Grab { from: 2, dy: 90.0 });
        }
        "new-playlist-dark" => {
            s.open_menu(Menu::NewList, "tile-new".into(), "tile-new".into());
        }
        "options-dark" => {
            let key = "library-options";
            s.open_menu(Menu::Options, key.into(), key.into());
        }
        "folder-dark" => {
            let place = Place::Folder("folder:weekend".into());
            let folder = &s.pages.now.yours.folders[0];
            let items = Items {
                title: folder.name.clone(),
                items: s.pages.now.yours.lists_in(folder),
            };
            s.pages.open.push(Open::new(place.clone(), None));
            let mut now = (*s.pages.now).clone();
            now.pages = vec![(place, Page::Items(Arc::new(items)))];
            return with_library(s, now);
        }
        _ => {}
    }
    s
}

fn named(name: &str) -> ArtistRef {
    ArtistRef {
        name: name.into(),
        id: Some(format!("of-{name}")),
    }
}

/// The songs of the album's and the playlist's mockups.
pub fn page_songs() -> Vec<Song> {
    let song = |i, title: &str, with: Option<&str>, duration_sec| Song {
        artists: ["Daft Punk"].into_iter().chain(with).map(named).collect(),
        album: Some(AlbumRef {
            title: "Random Access Memories".into(),
            id: Some("album-0".into()),
        }),
        duration_sec,
        thumbnail: Some(format!("https://covers.test/{i}")),
        ..Song::new(format!("track-{i:05}"), title.into())
    };
    vec![
        song(1, "Get Lucky", Some("Pharrell Williams"), 369),
        song(2, "Instant Crush", Some("Julian Casablancas"), 337),
        song(3, "Lose Yourself to Dance", None, 353),
        song(4, "Giorgio by Moroder", None, 544),
        song(5, "Within", None, 228),
        song(6, "Doin' it Right", Some("Panda Bear"), 251),
        song(7, "Fragments of Time", Some("Todd Edwards"), 279),
        song(8, "Touch", Some("Paul Williams"), 498),
    ]
}

fn collection(id: &str, kind: CollectionKind, title: &str, songs: Vec<Song>) -> Collection {
    Collection {
        page: CollectionPage {
            id: id.into(),
            kind,
            title: title.into(),
            subtitle: String::new(),
            second_subtitle: String::new(),
            description: None,
            thumbnail: Some("https://covers.test/2".into()),
            songs,
            next: None,
            playlist_id: None,
            artists: Vec::new(),
            track_plays: Default::default(),
            artist_thumbnail: None,
            owned: false,
            privacy: None,
            saved_to_library: None,
            set_video_ids: Default::default(),
            other_versions: Vec::new(),
            library_id: None,
            explicit: false,
        },
        paging: Paging::Idle,
        popular: Default::default(),
        more: Vec::new(),
        twice: false,
    }
}

/// The album of the mockup, "Random Access Memories".
pub fn album_page() -> Collection {
    let title = "Random Access Memories";
    let mut c = collection("album-0", CollectionKind::Album, title, page_songs());
    c.page.second_subtitle = "Album • 2013".into();
    c.page.artists = vec![named("Daft Punk")];
    c.page.playlist_id = Some("OLAK-ram".into());
    c.page.description = Some(
        "The fourth studio album, recorded with live musicians in Paris, New York and Los Angeles over four years, \
         without samples but for one.\n\nFrom Wikipedia (https://en.wikipedia.org/wiki/Random_Access_Memories) under \
         Creative Commons Attribution CC-BY-SA 3.0 (https://creativecommons.org/licenses/by-sa/3.0/legalcode)"
            .into(),
    );
    c.popular = ["track-00001".to_owned()].into();
    c.more = vec![album(3, "Discovery"), album(4, "Homework")];
    c
}

/// One of Prism's own playlists.
pub fn own_list(songs: Vec<Song>) -> Collection {
    let title = match songs.is_empty() {
        true => "New playlist",
        false => "Late night drive",
    };
    let mut c = collection("prism:late", CollectionKind::Playlist, title, songs);
    c.page.subtitle = "Prism playlist".into();
    c.page.owned = true;
    c.page.thumbnail = Some("https://covers.test/5".into());
    c
}

/// The artist of the mockup, Dua Lipa.
pub fn artist_page() -> Artist {
    const TOP: [&str; 8] = [
        "Levitating",
        "Don't Start Now",
        "Houdini",
        "New Rules",
        "Physical",
        "Training Season",
        "Dance The Night",
        "One Kiss",
    ];
    let top = TOP.iter().enumerate().map(|(i, title)| Song {
        artists: vec![ArtistRef {
            name: "Dua Lipa".into(),
            id: Some("artist-1".into()),
        }],
        thumbnail: Some(format!("https://covers.test/{i}")),
        ..Song::new(format!("top-{i:07}"), (*title).into())
    });
    let shelf = |title: &str, items| Shelf {
        title: title.into(),
        items,
        ..Shelf::default()
    };
    let albums = ["Radical Optimism", "Future Nostalgia", "Dua Lipa"];
    let albums = albums.iter().enumerate().map(|(i, t)| album(i, t));
    let fans = ["Ava Max", "Bebe Rexha", "Rita Ora"];
    let fans = fans.iter().enumerate().map(|(i, t)| artist(i + 2, t, ""));
    Artist {
        page: ArtistPage {
            id: "artist-1".into(),
            name: "Dua Lipa".into(),
            thumbnail: Some("https://covers.test/1".into()),
            subscribers: Some("61M monthly audience".into()),
            radio_playlist_id: Some("RDEM-dua".into()),
            shuffle_playlist_id: Some("RDAO-dua".into()),
            ..ArtistPage::default()
        },
        top: top.collect(),
        all: Vec::new(),
        paging: Paging::Idle,
        shelves: vec![
            shelf("Albums", albums.collect()),
            shelf("Fans might also like", fans.collect()),
        ],
        kept: None,
    }
}

pub fn artist(i: usize, title: &str, subtitle: &str) -> BrowseItem {
    BrowseItem::Artist {
        id: format!("artist-{i}"),
        title: title.into(),
        subtitle: subtitle.into(),
        thumbnail: Some(format!("https://covers.test/{i}")),
    }
}

fn album(i: usize, title: &str) -> BrowseItem {
    BrowseItem::Album {
        id: format!("album-{i}"),
        title: title.into(),
        subtitle: "Album • Daft Punk".into(),
        thumbnail: Some(format!("https://covers.test/{i}")),
        playlist_id: None,
    }
}

fn found_song(i: usize, title: &str, artists: &[&str], duration_sec: u32) -> BrowseItem {
    let artist = |name: &&str| ArtistRef {
        name: (*name).into(),
        id: None,
    };
    BrowseItem::Song {
        song: Song {
            artists: artists.iter().map(artist).collect(),
            duration_sec,
            thumbnail: Some(format!("https://covers.test/{i}")),
            ..Song::new(format!("found-{i:05}"), title.into())
        },
        plays: None,
    }
}

/// The mockups' songs for "daft punk", and a fifth, so that there is more to see.
pub fn found_songs() -> Vec<BrowseItem> {
    vec![
        found_song(1, "Get Lucky", &["Daft Punk", "Pharrell Williams"], 369),
        found_song(
            2,
            "Instant Crush",
            &["Daft Punk", "Julian Casablancas"],
            337,
        ),
        found_song(3, "Lose Yourself to Dance", &["Daft Punk"], 353),
        found_song(4, "Giorgio by Moroder", &["Daft Punk"], 544),
        found_song(5, "One More Time", &["Daft Punk"], 320),
    ]
}

/// What the mockups' search for "daft punk" finds.
pub fn found() -> Found {
    let albums = [
        "Random Access Memories",
        "Discovery",
        "Homework",
        "Human After All",
        "Alive 2007",
        "TRON: Legacy",
    ];
    let albums = albums.iter().enumerate().map(|(i, t)| album(i, t));
    Found::Top(TopSearch {
        top: Some(artist(1, "Daft Punk", "Artist • 21M monthly listeners")),
        sections: vec![
            (SearchFilter::Songs, found_songs()),
            (SearchFilter::Albums, albums.collect()),
        ],
    })
}

/// [s] on the search for `query` among `filter`'s kind, with `found` come of it or, without one, on its way.
pub fn searched(mut s: State, query: &str, filter: SearchFilter, found: Option<Found>) -> State {
    s.search.edit = rune::TextEdit::new(query);
    s.search.asked = Some(crate::search::Asked {
        number: 0,
        query: query.into(),
        filter,
    });
    Arc::make_mut(&mut s.search.now).results = found.map(|found| Results {
        number: 0,
        found,
        next: None,
        paging: Default::default(),
    });
    s
}

/// The Search page's part of render "search-[name]".
fn searching(name: &str, mut s: State) -> State {
    const ARTISTS: [&str; 7] = [
        "Sabrina Carpenter",
        "Kendrick Lamar",
        "Dua Lipa",
        "Olivia Rodrigo",
        "The Weeknd",
        "Taylor Swift",
        "Daft Punk",
    ];
    match name {
        "landing-dark" => {
            let all = ARTISTS.iter().enumerate();
            let now = Arc::make_mut(&mut s.search.now);
            now.opened = all.map(|(i, a)| artist(i, a, "Artist")).collect();
            now.searches = ARTISTS[..5].iter().map(|a| a.to_lowercase()).collect();
            s
        }
        "typing-dark" => {
            s.search.edit = rune::TextEdit::new("daft p");
            s.search.open = true;
            let texts = [
                "daft punk",
                "daft punk get lucky",
                "daft punk one more time",
            ];
            Arc::make_mut(&mut s.search.now).suggestions = Suggested {
                query: "daft p".into(),
                texts: texts.map(String::from).into(),
                items: vec![
                    artist(1, "Daft Punk", "Artist"),
                    album(2, "Random Access Memories"),
                ],
            };
            s.search.picked = s.search.picks().first().map(|p| p.key());
            s
        }
        "results-dark" => searched(s, "daft punk", SearchFilter::Top, Some(found())),
        "loading-dark" => searched(s, "daft punk", SearchFilter::Top, None),
        "error-dark" => {
            let failed = Found::Failed(Trouble::Other);
            searched(s, "daft punk", SearchFilter::Top, Some(failed))
        }
        "no-results-dark" => {
            let nothing = Found::Top(TopSearch::default());
            searched(s, "dfat pnuk", SearchFilter::Top, Some(nothing))
        }
        "songs-dark" => {
            let songs = Found::List(found_songs());
            searched(s, "daft punk", SearchFilter::Songs, Some(songs))
        }
        _ => s,
    }
}

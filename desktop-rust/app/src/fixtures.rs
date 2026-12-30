//! The render and state tests' hook: each render name's state, built with a [FakePort] and fixed values.

use crate::covers::{Look, LookOptions, look_of};
use crate::pages::Open;
use crate::player::{Ask, Background, Layout, Pane, PlayerPrefs, Times, TitleAlign};
use crate::screens::first_sync::{Phase, SyncView};
use crate::screens::pair::{PairStatus, PairView};
use crate::shell::Dest;
use crate::{Opened, Port, Screen, Snapshot, State};
use image::{DynamicImage, RgbaImage};
use prism_core::pages::{Artist, Collection, Page, Place};
use prism_core::player::engine;
use prism_core::player::queue::{Kind, Queue, Repeat, Source};
use prism_core::search::{Found, Paging, Results, Suggested, Trouble};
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

    fn pages(&self, ask: prism_core::pages::Ask) {
        self.paged.lock().unwrap().push(ask);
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
    "home-mini-player-dark",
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
    "playlist-default-dark",
    "playlist-loading-dark",
    "playlist-new-playlist-dark",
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
        ..Song::new(format!("song-{i}"), (*title).to_owned())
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
        song: Some("song-0".into()),
        phase: engine::Phase::Playing,
        paused: false,
        position: 124.4,
        duration: Some(261.0),
        quality: Some("Opus 124 kbps".into()),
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
        "home-mini-player-dark" => with_player(s, None, plain(), |_| {}),
        "player-up-next-dark" => with_player(s, up_next, plain(), |_| {}),
        "player-no-lyrics-dark" => with_player(s, lyrics, plain(), |_| {}),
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
        n if n.starts_with("playlist-") => Screen::Home(Dest::Library),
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
    let page = name.split_once('-').and_then(|(kind, state)| {
        let place = place(kind)?;
        Some((page(&place, state)?, place))
    });
    if let Some((page, place)) = page {
        let s = with_player(s, None, PlayerPrefs::default(), |_| {});
        return Some(opened(s, place, page));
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
        },
        "new-playlist-dark" => Page::Collection(Arc::new(own_list(Vec::new()))),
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
        ..Song::new(format!("track-{i}"), title.into())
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
    c.popular = ["track-1".to_owned()].into();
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
        ..Song::new(format!("top-{i}"), (*title).into())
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
            ..Song::new(format!("found-{i}"), title.into())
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

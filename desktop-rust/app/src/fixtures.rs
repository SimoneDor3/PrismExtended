//! The render and state tests' hook: each render name's state, built with a [FakePort] and fixed values.

use crate::covers::{Look, LookOptions, look_of};
use crate::player::{Ask, Background, Layout, Pane, PlayerPrefs, Times, TitleAlign};
use crate::screens::first_sync::{Phase, SyncView};
use crate::screens::pair::{PairStatus, PairView};
use crate::shell::Dest;
use crate::{Opened, Port, Screen, Snapshot, State};
use image::{DynamicImage, RgbaImage};
use prism_core::player::engine;
use prism_core::player::queue::{Kind, Queue, Repeat, Source};
use prism_core::ytm::model::{AlbumRef, ArtistRef, Song};
use rune::Pixels;
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

/// Records what the UI asks of the core.
pub struct FakePort {
    pub calls: Mutex<Vec<&'static str>>,
    pub opened: Opened,
    pub asked: Mutex<Vec<Ask>>,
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
        n if RENDERS.contains(&n) => Screen::Home(Dest::Home),
        _ => return None,
    };
    let mut s = State::new(Arc::new(FakePort::default()), PC, screen);
    s.now_ms = NOW;
    Some(player(name, s))
}

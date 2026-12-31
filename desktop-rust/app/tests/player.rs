//! F-005: what the player and the mini player do (`prism_desktop::player`, `screens::player`), headless, with a fake core.

use prism_core::palette::contrast_ratio;
use prism_core::player::engine::{self, Phase, PlayError};
use prism_core::player::queue::{Queue, Source};
use prism_core::stream::StreamError;
use prism_desktop::fixtures::{FakePort, NOW, PC, playing, songs, with_player};
use prism_desktop::player::{
    Ask, Background, Layout, MINI, PLAY, Pane, PlayerPrefs, Times, TitleAlign, UNDO, UNDO_MS,
    on_key, row_key, time,
};
use prism_desktop::screens::player::{INK_HIGH, INK_LOW, NOW_LIGHT};
use prism_desktop::shell::Dest;
use prism_desktop::theme::{Srgb, first_run_scheme};
use prism_desktop::{OUTFIT, Screen, Snapshot, State, view};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use std::sync::Arc;

struct Desk {
    rt: Runtime<State>,
    port: Arc<FakePort>,
}

fn desk_of(
    size: (f32, f32),
    pane: Option<Option<Pane>>,
    prefs: PlayerPrefs,
    change: impl FnOnce(&mut engine::State),
) -> Desk {
    let port = Arc::new(FakePort::default());
    let s = State::new(port.clone(), PC, Screen::Home(Dest::Home));
    let s = with_player(s, pane, prefs, change);
    let mut rt = Runtime::new(s, view, size, Env::new(true, 1.0));
    rt.on_key = Some(on_key);
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    Desk { rt, port }
}

/// The player open on the queue, or closed.
fn desk(open: bool) -> Desk {
    let pane = open.then_some(Some(Pane::UpNext));
    desk_of((1280.0, 800.0), pane, PlayerPrefs::default(), |_| {})
}

const CTRL: Mods = Mods {
    shift: false,
    cmd: true,
    alt: false,
    ctrl: true,
    logo: false,
};
const ALT: Mods = Mods {
    shift: false,
    cmd: false,
    alt: true,
    ctrl: false,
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

    fn text(&mut self, t: &str) {
        self.key(Key::Text(t.into()));
    }

    fn click(&mut self, key: &str) {
        self.rt.click(key);
        self.frame();
    }

    fn asked(&self) -> Vec<Ask> {
        std::mem::take(&mut *self.port.asked.lock().unwrap())
    }

    fn focus(&self) -> Option<&str> {
        self.rt.presented_focus_key()
    }

    fn rect(&self, key: &str) -> [f32; 4] {
        let found = self.rt.presented(key);
        found.unwrap_or_else(|| panic!("{key} is not shown")).0
    }

    fn shows(&self, key: &str) -> bool {
        // Not one on its way out.
        let all = self.rt.elements();
        all.iter()
            .any(|e| e.key.as_deref() == Some(key) && !e.exiting)
    }

    fn titles(&self) -> Vec<String> {
        let rows = self.rt.state.player.rows.iter();
        rows.filter_map(|r| Some(r.song()?.song.title.clone()))
            .collect()
    }

    fn row(&self, title: &str) -> u64 {
        let rows = &self.rt.state.player.rows;
        let mut songs = rows.iter().filter_map(|r| r.song());
        songs.find(|i| i.song.title == title).unwrap().key
    }

    fn observe(&mut self, player: engine::State, now: u64) -> bool {
        let snap = Snapshot {
            player,
            prefs: self.rt.state.player.prefs.clone(),
            ..Snapshot::default()
        };
        self.rt.update_if(|s, _| s.observe(&snap, now))
    }

    fn drag(&mut self, key: &str, by: (f32, f32), steps: u32) {
        let [x, y, w, h] = self.rect(key);
        let (x, y) = (x + w / 2.0, y + h / 2.0);
        self.rt.pointer_move(x, y);
        self.rt.pointer_down(x, y);
        self.frame();
        for i in 1..=steps {
            let t = i as f32 / steps as f32;
            self.rt.pointer_move(x + by.0 * t, y + by.1 * t);
            self.frame();
        }
    }

    fn let_go(&mut self, key: &str, by: (f32, f32)) {
        let [x, y, w, h] = self.rect(key);
        self.rt.pointer_up(x + w / 2.0 + by.0, y + h / 2.0 + by.1);
        self.frame();
    }
}

// ---------------------------------------------------------------- the keyboard

#[test]
fn f005_the_shortcuts_of_the_open_player() {
    let mut d = desk(true);
    let space = || Key::Text(" ".into());
    let table: [(Key, Mods, Ask); 5] = [
        (space(), Mods::default(), Ask::Pause(true)),
        (Key::Right, CTRL, Ask::Next),
        (Key::Left, CTRL, Ask::Previous),
        (Key::Right, Mods::default(), Ask::Seek(129.4)),
        (Key::Left, Mods::default(), Ask::Seek(124.4)),
    ];
    for (key, mods, want) in table {
        d.key_with(key.clone(), mods);
        assert_eq!(d.asked(), [want], "{key:?}");
    }
    d.key(space());
    assert_eq!(d.asked(), [Ask::Pause(false)], "paused a moment ago");
    d.text("l");
    assert_eq!(d.rt.state.player.pane, Some(Pane::Lyrics));
    d.text("Q");
    assert_eq!(d.rt.state.player.pane, Some(Pane::UpNext));
    d.text("f");
    d.text("x");
    assert!(d.asked().is_empty());
    d.key(Key::Escape);
    assert!(!d.rt.state.player.open);
    assert_eq!(d.focus(), Some(MINI));
}

#[test]
fn f005_the_shortcuts_with_the_player_closed() {
    let mut d = desk(false);
    d.text(" ");
    d.key_with(Key::Right, CTRL);
    assert_eq!(d.asked(), [Ask::Pause(true), Ask::Next]);
    d.key(Key::Right);
    d.text("q");
    d.key(Key::Escape);
    assert!(d.asked().is_empty() && !d.rt.state.player.open);
    d.key_with(Key::Command('p'), CTRL);
    assert!(d.rt.state.player.open);
    assert_eq!(d.focus(), Some(PLAY));
    d.key_with(Key::Command('p'), CTRL);
    assert!(!d.rt.state.player.open);
}

#[test]
fn f005_no_shortcut_works_without_a_song_or_before_home() {
    let mut d = desk(false);
    d.observe(engine::State::default(), NOW);
    d.frame();
    assert!(!d.shows("mini"));
    d.text(" ");
    d.key_with(Key::Command('p'), CTRL);
    assert!(d.asked().is_empty() && !d.rt.state.player.open);
    let mut d = desk(false);
    d.rt.update(|s, _| s.screen = Screen::Welcome);
    d.frame();
    assert!(!d.shows("mini"));
    d.key_with(Key::Right, CTRL);
    d.key_with(Key::Command('p'), CTRL);
    assert!(d.asked().is_empty() && !d.rt.state.player.open);
}

#[test]
fn f005_space_and_enter_press_the_button_that_has_focus_and_nothing_else() {
    let mut d = desk(true);
    while d.focus() != Some("player-next") {
        d.key(Key::Tab);
    }
    d.text(" ");
    d.key(Key::Enter);
    assert_eq!(d.asked(), [Ask::Next, Ask::Next]);
}

#[test]
fn f005_tab_goes_through_the_player_and_not_what_is_behind_it() {
    let mut d = desk(true);
    let mut seen = Vec::new();
    for _ in 0..30 {
        d.key(Key::Tab);
        let at = d.focus().expect("something has focus").to_owned();
        if seen.first() == Some(&at) {
            break;
        }
        seen.push(at);
    }
    let rows = ["Levitating", "Espresso", "Starboy", "As It Was", "Flowers"];
    let want: Vec<String> = [
        "player-close",
        "player-like",
        "player-more",
        "player-seek",
        "player-previous",
        PLAY,
        "player-next",
        "player-lyrics",
        "player-up-next",
    ]
    .map(String::from)
    .into_iter()
    .chain(rows.map(|t| row_key(d.row(t))))
    .collect();
    // The list itself is a stop of its own where Rune makes a scrolling area one.
    seen.retain(|k| k != "queue-scroll");
    assert_eq!(seen, want);
}

// ---------------------------------------------------------------- the mouse

#[test]
fn f005_the_mini_player_opens_the_player_and_has_previous_and_next() {
    let mut d = desk(false);
    d.click("mini-previous");
    d.click("mini-play");
    d.click("mini-next");
    assert_eq!(d.asked(), [Ask::Previous, Ask::Pause(true), Ask::Next]);
    let [x, y, w, h] = d.rect("mini");
    assert_eq!((x, y, w, h), (120.0, 704.0, 1128.0, 78.0));
    let line = d.rect("mini-line");
    assert_eq!(line[1] + line[3], y + h - 8.0, "8 px from the bottom edge");
    d.click(MINI);
    assert!(d.rt.state.player.open);
    assert!(!d.shows("mini") && d.shows("player"));
    d.click("player-close");
    assert!(d.shows("mini"));
}

#[test]
fn f005_dragging_the_line_seeks_once_when_let_go() {
    let mut d = desk(true);
    let width = d.rect("player-seek")[2];
    d.drag("player-seek", (width / 4.0, 0.0), 4);
    assert!(d.asked().is_empty(), "not while it is held");
    let held = d.rt.state.player.position();
    assert!((held - 261.0 * 0.75).abs() < 1.0, "{held}");
    // What plays meanwhile does not move it.
    d.observe(playing(), NOW);
    assert_eq!(d.rt.state.player.position(), held);
    d.let_go("player-seek", (width / 4.0, 0.0));
    let asked = d.asked();
    assert!(matches!(asked[..], [Ask::Seek(to)] if (to - held).abs() < 1.0));
}

#[test]
fn f005_ac004_a_row_dragged_two_down_lands_there() {
    let mut d = desk(true);
    let (key, beside) = (d.row("Levitating"), d.row("Starboy"));
    let handle = format!("queue-drag-{key}");
    let by = (0.0, 128.0);
    let [x, y, w, h] = d.rect(&handle);
    d.drag(&handle, by, 8);
    assert!(d.asked().is_empty());
    d.rt.pointer_up(x + w / 2.0, y + h / 2.0 + 128.0);
    d.frame();
    let want = Ask::Move {
        key,
        beside,
        after: true,
    };
    assert_eq!(d.asked(), [want]);
    assert_eq!(
        d.titles(),
        ["Espresso", "Starboy", "Levitating", "As It Was", "Flowers"],
        "shown at once"
    );
    assert_eq!(d.rt.state.player.grab, None);
}

#[test]
fn f005_ac004_escape_puts_a_held_row_back_and_the_player_stays() {
    let mut d = desk(true);
    let key = d.row("Flowers");
    let handle = format!("queue-drag-{key}");
    let [x, y, w, h] = d.rect(&handle);
    d.drag(&handle, (0.0, -200.0), 5);
    assert!(d.rt.state.player.grab.is_some());
    d.key(Key::Escape);
    d.rt.pointer_up(x + w / 2.0, y + h / 2.0 - 200.0);
    d.frame();
    assert!(d.asked().is_empty() && d.rt.state.player.open);
    assert_eq!(d.titles()[4], "Flowers");
}

#[test]
fn f005_ac004_a_row_plays_when_clicked_and_its_cross_removes_it() {
    let mut d = desk(true);
    let (key, other) = (d.row("Starboy"), d.row("Espresso"));
    d.click(&row_key(key));
    assert_eq!(d.asked(), [Ask::SkipTo(key)]);
    d.click(&format!("queue-remove-{other}"));
    assert_eq!(d.asked(), [Ask::Remove(other)]);
    assert_eq!(d.titles().len(), 4);
    d.click(UNDO);
    assert_eq!(d.asked(), [Ask::UndoRemove]);
    assert_eq!(d.titles()[1], "Espresso", "back where it was");
    assert!(!d.shows(UNDO));
}

// ---------------------------------------------------------------- the queue by keyboard

fn focus_row(d: &mut Desk, title: &str) -> u64 {
    let key = d.row(title);
    for _ in 0..30 {
        d.key(Key::Tab);
        if d.focus() == Some(row_key(key).as_str()) {
            return key;
        }
    }
    panic!("Tab does not reach {title}");
}

#[test]
fn f005_ac004_rows_move_go_and_play_from_the_keyboard() {
    let mut d = desk(true);
    let key = focus_row(&mut d, "Espresso");
    d.key_with(Key::Down, ALT);
    d.key_with(Key::Down, ALT);
    assert_eq!(d.titles()[3], "Espresso");
    assert_eq!(d.focus(), Some(row_key(key).as_str()), "focus goes with it");
    d.key_with(Key::Up, ALT);
    assert_eq!(d.titles()[2], "Espresso");
    assert_eq!(d.asked().len(), 3);

    d.key(Key::Up);
    let above = d.row("Starboy");
    assert_eq!(d.focus(), Some(row_key(above).as_str()));
    d.key(Key::Enter);
    assert_eq!(d.asked(), [Ask::SkipTo(above)]);

    d.key(Key::Delete);
    assert_eq!(d.asked(), [Ask::Remove(above)]);
    assert_eq!(d.focus(), Some(row_key(key).as_str()), "on to the next row");
}

#[test]
fn f005_ac004_removing_the_last_row_leaves_focus_on_undo() {
    let mut d = desk_of(
        (1280.0, 800.0),
        Some(Some(Pane::UpNext)),
        PlayerPrefs::default(),
        |p| {
            let mut q = Queue::default();
            q.start(songs()[..2].to_vec(), 0, Source::default(), false);
            p.queue = Arc::new(q);
        },
    );
    focus_row(&mut d, "Levitating");
    d.key(Key::Delete);
    assert_eq!(d.focus(), Some(UNDO));
    d.key(Key::Enter);
    assert_eq!(d.titles(), ["Levitating"]);
}

#[test]
fn f005_ac004_undo_goes_after_eight_seconds() {
    let mut d = desk(true);
    let key = d.row("Espresso");
    d.click(&format!("queue-remove-{key}"));
    let now = d.rt.state.player.now.clone();
    assert!(!d.observe(now.clone(), NOW + UNDO_MS - 1));
    assert!(d.observe(now, NOW + UNDO_MS));
    d.frame();
    assert!(!d.shows(UNDO));
}

// ---------------------------------------------------------------- what it says

#[test]
fn f005_ac009_trouble_is_said_in_place_of_the_codec() {
    let of = |phase: Phase| {
        let d = desk_of((1280.0, 800.0), None, PlayerPrefs::default(), |p| {
            p.phase = phase;
        });
        let p = &d.rt.state.player;
        (p.trouble(), p.playing())
    };
    let some = |t: &str| Some(t.to_owned());
    assert_eq!(of(Phase::Playing), (None, true));
    assert_eq!(
        of(Phase::Reconnecting),
        (some("Reconnecting… Prism picks up from 2:04"), true)
    );
    assert_eq!(
        of(Phase::Waiting),
        (some("Waiting for a connection."), true)
    );
    let failed = |e| of(Phase::Failed(PlayError::Stream(e)));
    let (said, playing) = failed(StreamError::YtDlp("ERROR: secret detail".into()));
    assert!(!said.unwrap().contains("secret") && !playing);
    assert!(failed(StreamError::Live).0.unwrap().contains("Live"));
}

#[test]
fn d018_an_update_that_let_a_song_play_is_said_as_it_starts() {
    let of = |updated, phase, position| {
        let d = desk_of((1280.0, 800.0), None, PlayerPrefs::default(), |p| {
            (p.updated, p.phase, p.position) = (updated, phase, position);
        });
        d.rt.state.player.notice()
    };
    assert!(of(true, Phase::Playing, 2.0).unwrap().contains("updated"));
    assert_eq!(of(true, Phase::Playing, 10.0), None);
    assert_eq!(of(true, Phase::Loading, 0.0), None);
    assert_eq!(of(false, Phase::Playing, 2.0), None);
}

#[test]
fn f005_only_what_is_drawn_asks_for_a_new_picture() {
    let mut d = desk(true);
    let now = playing();
    assert!(!d.observe(now.clone(), NOW + 200), "nothing moved");
    let mut a = now.clone();
    a.position += 0.05;
    assert!(!d.observe(a.clone(), NOW + 200), "less than a pixel");
    a.position += 0.4;
    assert!(d.observe(a, NOW + 400));
    let paused = engine::State {
        paused: true,
        ..now
    };
    assert!(d.observe(paused, NOW + 600));
}

#[test]
fn f005_the_player_closes_when_the_queue_is_cleared() {
    let mut d = desk(true);
    d.observe(engine::State::default(), NOW);
    d.frame();
    assert!(!d.rt.state.player.open && !d.shows("player"));
}

#[test]
fn f005_times_are_written_as_on_android() {
    for (s, want) in [
        (0.0, "0:00"),
        (124.9, "2:04"),
        (3599.0, "59:59"),
        (3724.0, "1:02:04"),
        (-3.0, "0:00"),
        (f64::NAN, "0:00"),
    ] {
        assert_eq!(time(s), want);
    }
}

// ---------------------------------------------------------------- the options

#[test]
fn f005_ac003_options_are_read_as_android_wrote_them() {
    let mut p = PlayerPrefs::default();
    for (k, v) in [
        ("player_background", "s:BLUR"),
        ("player_backdrop_show", "f:0.8"),
        ("player_art_corners", "i:32"),
        ("player_layout", "s:COVER"),
        ("player_buttons", "s:QUEUE,SLEEP,LYRICS,QUEUE"),
        ("player_title_align", "s:CENTER"),
        ("player_title_size", "s:LARGE"),
        ("player_times", "s:LEFT"),
        ("player_shuffle_repeat", "b:true"),
        ("player_blur", "f:1.5"),
        ("color_source", "s:ARTWORK"),
        ("artwork_change", "s:ALBUM"),
    ] {
        p.set(k, v);
    }
    assert_eq!(p.background, Background::Blur);
    assert_eq!((p.backdrop_show, p.art_corners), (0.8, 32.0));
    assert_eq!(p.layout, Layout::Cover);
    assert_eq!(p.buttons, [Pane::UpNext, Pane::Lyrics]);
    assert_eq!(p.title_align, TitleAlign::Center);
    assert_eq!((p.title_scale, p.look.blur), (1.2, 1.5));
    assert_eq!(p.times, Times::Left);
    assert!(p.shuffle_repeat && p.accent_from_cover && p.accent_by_album);

    // Broken, out of range, of another type or from a later version.
    let mut p = PlayerPrefs::default();
    for (k, v) in [
        ("player_backdrop_show", "f:NaN"),
        ("player_art_corners", "s:32"),
        ("player_blur", "f:Infinity"),
        ("player_times", ""),
        ("player_layout", "s:HOLOGRAM"),
        ("player_of_the_future", "b:true"),
    ] {
        p.set(k, v);
    }
    assert_eq!(p, PlayerPrefs::default());
    p.set("player_art_corners", "i:9999");
    p.set("player_blur", "f:40.0");
    assert_eq!((p.art_corners, p.look.blur), (48.0, 1.5));
}

fn with(change: impl FnOnce(&mut PlayerPrefs)) -> Desk {
    let mut prefs = PlayerPrefs::default();
    change(&mut prefs);
    desk_of((1280.0, 800.0), Some(Some(Pane::UpNext)), prefs, |_| {})
}

#[test]
fn f005_ac003_each_option_changes_what_is_drawn() {
    let plain = with(|_| {});
    let title = plain.rect("player-title");
    let (small, large) = (
        with(|p| p.title_scale = 0.82).rect("player-title"),
        with(|p| p.title_scale = 1.2).rect("player-title"),
    );
    assert!(small[3] < title[3] && title[3] < large[3]);

    let tree = |d: &Desk, text: &str| d.rt.accessibility_json().to_string().contains(text);
    for (times, elapsed, left) in [
        (Times::Both, true, true),
        (Times::Elapsed, true, false),
        (Times::Left, false, true),
        (Times::None, false, false),
    ] {
        let d = with(|p| p.times = times);
        let shown = (tree(&d, "\"2:04\""), tree(&d, "−2:17"));
        assert_eq!(shown, (elapsed, left), "{times:?}");
    }

    let d = with(|p| p.buttons = vec![Pane::UpNext]);
    assert!(d.shows("player-up-next") && !d.shows("player-lyrics"));
    let d = with(|p| p.shuffle_repeat = true);
    assert!(d.shows("player-shuffle") && d.shows("player-repeat"));
    assert!(!plain.shows("player-shuffle"));
}

#[test]
fn f005_ac003_the_cover_layout_opens_and_closes_its_pane() {
    let prefs = PlayerPrefs {
        layout: Layout::Cover,
        ..PlayerPrefs::default()
    };
    let mut d = desk_of((1280.0, 800.0), None, prefs, |_| {});
    d.click(MINI);
    let big = d.rect("player-cover")[2];
    assert!(big > 500.0 && !d.shows("queue-now"));
    d.text("q");
    assert!(d.shows("queue-now"));
    assert!(d.rect("player-cover")[2] <= 360.0);
    d.text("q");
    assert_eq!(d.rect("player-cover")[2], big);
}

#[test]
fn f005_ac003_the_lyrics_layout_opens_on_the_lyrics() {
    let prefs = PlayerPrefs {
        layout: Layout::Lyrics,
        ..PlayerPrefs::default()
    };
    let mut d = desk_of((1280.0, 800.0), None, prefs, |_| {});
    d.click(MINI);
    assert!(d.shows("player-message"));
}

#[test]
fn f005_the_player_fits_the_smallest_window_and_a_large_one() {
    for size in [(840.0, 600.0), (1000.0, 700.0), (2560.0, 1440.0)] {
        for layout in [Layout::Standard, Layout::Cover] {
            let prefs = PlayerPrefs {
                layout,
                title_scale: 1.2,
                shuffle_repeat: true,
                ..PlayerPrefs::default()
            };
            let pane = (layout == Layout::Standard).then_some(Pane::UpNext);
            let d = desk_of(size, Some(pane), prefs, |_| {});
            for key in [
                "player-close",
                "player-cover",
                "player-title",
                "player-seek",
                "player-shuffle",
                PLAY,
                "player-repeat",
                "player-up-next",
            ] {
                let [x, y, w, h] = d.rect(key);
                let inside = x >= 0.0 && y >= 0.0 && x + w <= size.0 && y + h <= size.1;
                assert!(inside, "{key} at {x},{y} {w}×{h} in {size:?} {layout:?}");
            }
        }
    }
}

// ---------------------------------------------------------------- the colours

/// `under` with `over` on it, `a` opaque.
fn on(under: Srgb, over: f32, a: f32) -> Srgb {
    let mix = |c: f32| c + (over - c) * a;
    Srgb {
        r: mix(under.r),
        g: mix(under.g),
        b: mix(under.b),
        a: 1.0,
    }
}

/// The brightest mesh there can be (a white cover's), under Android's shade: `y` is 0 at the window's top, 1 at its foot.
#[test]
fn f005_ac002_text_reads_at_4_5_to_1_on_the_brightest_cover() {
    // Luminance 0.18, `Backdrop.kt`'s ceiling.
    let grey = 0.4613;
    let mesh = Srgb {
        r: grey,
        g: grey,
        b: grey,
        a: 1.0,
    };
    let shade = |y: f32| {
        if y < 0.55 {
            0.08 + (0.22 - 0.08) * y / 0.55
        } else {
            0.22 + (0.42 - 0.22) * (y - 0.55) / 0.45
        }
    };
    let at = |y: f32| on(mesh, 0.0, shade(y / 800.0));
    let now = on(at(105.0), 1.0, NOW_LIGHT);
    for (what, back, ink) in [
        ("the top bar", at(68.0), INK_HIGH),
        ("the pane's heading", at(85.0), INK_HIGH),
        ("the playing row's artist", now, INK_HIGH),
        ("a row's artist", at(262.0), INK_HIGH),
        ("the song's artist", at(530.0), INK_LOW),
        ("the times", at(588.0), INK_LOW),
    ] {
        let ratio = contrast_ratio(on(back, 1.0, ink), back);
        assert!(ratio >= 4.5, "{what}: {ratio:.2}");
    }
}

#[test]
fn f005_ac002_the_accent_follows_the_cover_only_when_the_listener_chose_it() {
    let primary = |d: &Desk| d.rt.state.scheme().primary;
    assert_eq!(primary(&desk(false)), first_run_scheme().primary);
    let from_cover = |by_album: bool| PlayerPrefs {
        accent_from_cover: true,
        accent_by_album: by_album,
        ..PlayerPrefs::default()
    };
    let mut d = desk_of((1280.0, 800.0), None, from_cover(false), |_| {});
    let first = primary(&d);
    assert_ne!(first, first_run_scheme().primary);

    // The next song of the same album, with a cover of its own.
    let next = || {
        let mut all = songs();
        all[2].album = all[0].album.clone();
        let mut q = Queue::default();
        q.start(all, 2, Source::default(), false);
        engine::State {
            song: Some("song-000002".into()),
            queue: Arc::new(q),
            ..playing()
        }
    };
    assert!(d.observe(next(), NOW));
    assert_ne!(primary(&d), first);
    let mut d = desk_of((1280.0, 800.0), None, from_cover(true), |_| {});
    d.observe(next(), NOW);
    assert_eq!(primary(&d), first, "an album keeps its accent");
}

#[test]
fn f005_ac002_without_its_cover_a_song_still_shows_and_plays() {
    let port = Arc::new(FakePort {
        no_covers: true,
        ..FakePort::default()
    });
    let s = State::new(port, PC, Screen::Home(Dest::Home));
    let s = with_player(s, Some(Some(Pane::UpNext)), PlayerPrefs::default(), |_| {});
    assert!(s.player.look.is_none());
    let mut rt = Runtime::new(s, view, (1280.0, 800.0), Env::new(true, 1.0));
    rt.frame(0.0);
    assert!(rt.presented("player-cover").is_some());
}

#[test]
fn f005_no_up_next_heading_stands_over_nothing() {
    let headings = |d: &Desk| {
        let all = d.rt.elements();
        let up_next = |e: &&rune::ElementInfo| {
            e.text
                .as_deref()
                .is_some_and(|t| t.eq_ignore_ascii_case("up next"))
        };
        all.iter().filter(up_next).count()
    };
    assert_eq!(headings(&desk(true)), 1);
    let pane = Some(Some(Pane::UpNext));
    let d = desk_of((1280.0, 800.0), pane, PlayerPrefs::default(), |p| {
        let mut q = Queue::default();
        q.start(songs()[..1].to_vec(), 0, Source::default(), false);
        p.queue = Arc::new(q);
    });
    assert_eq!(headings(&d), 0);
}

// ---------------------------------------------------------------- found in review

#[test]
fn f005_ac004_a_state_from_before_the_press_does_not_take_it_back() {
    use std::sync::atomic::Ordering::SeqCst;
    let mut d = desk(true);
    let before = d.rt.state.player.now.clone();
    let key = d.row("Espresso");
    d.port.number.store(1, SeqCst);
    d.click(&format!("queue-remove-{key}"));
    // Read before the engine heard of it.
    d.observe(before.clone(), NOW + 10);
    d.frame();
    assert!(!d.titles().contains(&"Espresso".into()));
    assert!(d.shows(UNDO));
    // And its own answer.
    let mut q = (*before.queue).clone();
    q.remove(key);
    let heard = engine::State {
        queue: Arc::new(q),
        heard: 1,
        ..before.clone()
    };
    d.observe(heard.clone(), NOW + 30);
    d.frame();
    assert!(d.shows(UNDO) && d.titles().len() == 4);

    // Pause, then Play at once: the second press is not read as the first again.
    d.asked();
    d.port.number.store(2, SeqCst);
    d.text(" ");
    d.observe(heard, NOW + 40);
    d.port.number.store(3, SeqCst);
    d.text(" ");
    assert_eq!(d.asked(), [Ask::Pause(true), Ask::Pause(false)]);
}

#[test]
fn f005_ac004_control_z_undoes_a_removal_and_only_while_undo_shows() {
    let mut d = desk(true);
    d.key_with(Key::Command('z'), CTRL);
    assert!(d.asked().is_empty());
    let key = d.row("Espresso");
    d.click(&format!("queue-remove-{key}"));
    d.asked();
    d.key_with(Key::Command('z'), CTRL);
    assert_eq!(d.asked(), [Ask::UndoRemove]);
    assert_eq!(d.titles()[1], "Espresso");
}

/// The songs, the second playing, as after Next.
fn second() -> engine::State {
    let mut q = Queue::default();
    q.start(songs(), 1, Source::default(), false);
    engine::State {
        song: Some("song-000001".into()),
        queue: Arc::new(q),
        ..playing()
    }
}

#[test]
fn f005_a_song_asked_for_is_named_and_one_that_came_by_itself_is_not() {
    let mut d = desk(true);
    d.observe(second(), NOW);
    assert_eq!(d.rt.state.player.said, None);
    let mut d = desk(true);
    d.key_with(Key::Right, CTRL);
    d.observe(second(), NOW);
    let said = d.rt.state.player.said.clone();
    assert_eq!(said.as_deref(), Some("Levitating by Dua Lipa"));
}

#[test]
fn f005_focus_stays_on_next_when_the_last_song_starts() {
    let mut d = desk(true);
    while d.focus() != Some("player-next") {
        d.key(Key::Tab);
    }
    let mut q = Queue::default();
    let single = Source {
        kind: prism_core::player::queue::Kind::Playlist,
        ..Source::default()
    };
    q.start(songs()[..1].to_vec(), 0, single, false);
    let last = engine::State {
        queue: Arc::new(q),
        ..playing()
    };
    assert!(last.queue.coming().is_none());
    d.observe(last, NOW);
    d.frame();
    assert_eq!(d.focus(), Some("player-next"));
    d.key(Key::Enter);
    assert!(d.asked().is_empty());
}

#[test]
fn f005_ac002_a_cover_that_cannot_be_had_does_not_keep_the_last_songs_colours() {
    struct Broken(FakePort);
    impl prism_desktop::Port for Broken {
        fn quitting(&self) {}
        fn open_pairing(&self) -> prism_desktop::Opened {
            self.0.open_pairing()
        }
        fn close_pairing(&self) {}
        fn mark_welcomed(&self) {}
        fn play(&self, _: Ask) -> u64 {
            0
        }
        fn search(&self, _: prism_core::search::Ask) {}
        fn art(&self, _: &str, _: u32) -> Option<rune::Pixels> {
            None
        }

        fn pages(&self, _: prism_core::pages::Ask) -> u64 {
            0
        }
        fn look(
            &self,
            url: &str,
            options: prism_desktop::covers::LookOptions,
        ) -> Option<Option<prism_desktop::covers::Look>> {
            // The first song's is here, the second's is on its way, the third's can't be had.
            let all = songs();
            match all.iter().position(|s| s.thumbnail.as_deref() == Some(url)) {
                Some(0) => self.0.look(url, options),
                Some(1) => None,
                _ => Some(None),
            }
        }
    }
    let s = State::new(
        Arc::new(Broken(FakePort::default())),
        PC,
        Screen::Home(Dest::Home),
    );
    let mut s = with_player(s, None, PlayerPrefs::default(), |_| {});
    let mut at = |i: usize| {
        let mut q = Queue::default();
        q.start(songs(), i, Source::default(), false);
        let player = engine::State {
            queue: Arc::new(q),
            ..playing()
        };
        let snap = Snapshot {
            player,
            ..Snapshot::default()
        };
        s.observe(&snap, NOW);
        s.player.look.is_some()
    };
    assert!(at(0));
    assert!(at(1), "the last one's until its own are here");
    assert!(!at(2));
}

#[test]
fn f005_ac002_text_reads_at_4_5_to_1_on_any_blurred_cover() {
    for light in [0.1, 0.4, 0.55, 0.7, 1.0] {
        let grey = light * (1.0 - prism_desktop::screens::player::blur_shade(light));
        let back = Srgb {
            r: grey,
            g: grey,
            b: grey,
            a: 1.0,
        };
        let now = on(back, 1.0, NOW_LIGHT);
        for (back, ink) in [(back, INK_LOW), (back, INK_HIGH), (now, INK_HIGH)] {
            let ratio = contrast_ratio(on(back, 1.0, ink), back);
            assert!(ratio >= 4.5, "{light} {ink}: {ratio:.2}");
        }
    }
    assert_eq!(prism_desktop::screens::player::blur_shade(0.2), 0.0);
}

#[test]
fn f005_ac003_buttons_the_pc_lacks_are_a_choice_and_nothing_known_is_not() {
    let of = |v: &str| {
        let mut p = PlayerPrefs::default();
        p.set("player_buttons", v);
        p.buttons
    };
    assert_eq!(of("s:"), [Pane::Lyrics, Pane::UpNext]);
    assert_eq!(of("s:HOLOGRAM"), [Pane::Lyrics, Pane::UpNext]);
    assert_eq!(of("s:SLEEP,LIKE,SHARE"), []);
}

#[test]
fn f005_ac003_the_line_over_the_cover_follows_its_options() {
    let line = |album: bool, list: bool| {
        let d = with(|p| (p.from_album, p.from_list) = (album, list));
        let all = d.rt.elements();
        let line = all.iter().find(|e| e.key.as_deref() == Some("player-from"));
        line.and_then(|e| e.text.clone()).unwrap_or_default()
    };
    assert!(line(true, false).starts_with("From the album"));
    assert!(line(true, true).starts_with("Playing from"));
    assert_eq!(line(false, false), "");
}

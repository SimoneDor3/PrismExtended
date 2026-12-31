//! What the player and the mini player show and do, without drawing it: the listener's options (`PlayerPrefs`), what is
//! playing, the pane beside it, a row being dragged, Undo, and the keyboard.

use crate::covers::{Look, LookOptions};
use crate::{Port, Screen, State};
use prism_core::palette::cover::ArtworkSwatch;
use prism_core::player::engine::{self, Phase, PlayError};
use prism_core::player::queue::{By, Item, Queue, Source};
use prism_core::stream::StreamError;
use prism_core::sync::merge::{Typed, decode};
use prism_core::ytm::model::Song;
use rune::{Key, KeyEvent, LiveRegion, Tx};
use std::sync::Arc;

/// ← and → move this many seconds.
pub const SEEK_STEP: f64 = 5.0;
/// How long Undo stays (`QueueScreen.kt`).
pub const UNDO_MS: u64 = 8_000;
/// A row of the queue, and a heading between its rows.
pub const ROW: f32 = 64.0;
pub const HEADING: f32 = 48.0;

// ---------------------------------------------------------------- the options

/// `PlayerBackground`. The others ("Your background", Theme, ...) come with Appearance (S4.6); until then they are the mesh.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Background {
    #[default]
    Mesh,
    Blur,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Layout {
    #[default]
    Standard,
    /// A big cover beside the controls; a pane opens when asked for.
    Cover,
    /// Always opens on the lyrics.
    Lyrics,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum TitleAlign {
    #[default]
    Start,
    Center,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Times {
    #[default]
    Both,
    Elapsed,
    Left,
    None,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Pane {
    Lyrics,
    UpNext,
}

/// The part of Android's `PlayerPrefs` that the PC's player has.
#[derive(Debug, Clone, PartialEq)]
pub struct PlayerPrefs {
    pub background: Background,
    pub backdrop_show: f32,
    pub art_corners: f32,
    pub layout: Layout,
    pub buttons: Vec<Pane>,
    pub title_align: TitleAlign,
    pub title_scale: f32,
    pub times: Times,
    pub shuffle_repeat: bool,
    /// Over the cover: the song's album, and the list it plays from in its place.
    pub from_album: bool,
    pub from_list: bool,
    /// Behind the blur background's shade, the cover as it is.
    pub cover_sharp: bool,
    pub look: LookOptions,
    /// The app's colours follow the cover (`ColorSource.ARTWORK`), and only from album to album.
    pub accent_from_cover: bool,
    pub accent_by_album: bool,
}

impl Default for PlayerPrefs {
    fn default() -> PlayerPrefs {
        PlayerPrefs {
            background: Background::Mesh,
            backdrop_show: 0.35,
            // The approved design's; Android's own default is 20.
            art_corners: crate::theme::ui::ART,
            layout: Layout::Standard,
            buttons: vec![Pane::Lyrics, Pane::UpNext],
            title_align: TitleAlign::Start,
            title_scale: 1.0,
            times: Times::Both,
            shuffle_repeat: false,
            from_album: true,
            from_list: false,
            cover_sharp: false,
            look: LookOptions::default(),
            accent_from_cover: false,
            accent_by_album: false,
        }
    }
}

/// A number that is one, within `least..=most`.
fn within(v: f32, least: f32, most: f32) -> Option<f32> {
    v.is_finite().then(|| v.clamp(least, most))
}

impl PlayerPrefs {
    /// Takes one stored setting, by Android's own key and value. One that isn't known changes nothing.
    pub fn set(&mut self, key: &str, value: &str) {
        match (key, decode(value)) {
            ("player_background", Some(Typed::Str(v))) => {
                self.background = match v.as_str() {
                    "BLUR" => Background::Blur,
                    _ => Background::Mesh,
                }
            }
            ("player_backdrop_show", Some(Typed::Float(v))) => {
                self.backdrop_show = within(v, -0.25, 1.0).unwrap_or(self.backdrop_show);
            }
            ("player_art_corners", Some(Typed::Int(v))) => {
                self.art_corners = v.clamp(0, 48) as f32;
            }
            ("player_layout", Some(Typed::Str(v))) => {
                self.layout = match v.as_str() {
                    "COVER" => Layout::Cover,
                    "LYRICS" => Layout::Lyrics,
                    _ => Layout::Standard,
                }
            }
            ("player_buttons", Some(Typed::Str(v))) => {
                let known = |name: &str| match name {
                    "LYRICS" => Some(Pane::Lyrics),
                    "QUEUE" => Some(Pane::UpNext),
                    _ => None,
                };
                let mut buttons = Vec::new();
                for b in v.split(',').filter_map(known) {
                    if !buttons.contains(&b) {
                        buttons.push(b);
                    }
                }
                // Nothing chosen is Android's own choice; buttons the PC doesn't have yet are a choice.
                const OTHERS: [&str; 13] = [
                    "VIDEO",
                    "OUTPUT",
                    "SLEEP",
                    "LIKE",
                    "DISLIKE",
                    "ADD_TO_PLAYLIST",
                    "SHARE",
                    "SING",
                    "DJ",
                    "EQUALIZER",
                    "DOWNLOAD",
                    "RADIO",
                    "SPEED",
                ];
                if !buttons.is_empty() || v.split(',').any(|b| OTHERS.contains(&b)) {
                    self.buttons = buttons;
                }
            }
            ("player_title_align", Some(Typed::Str(v))) => {
                self.title_align = match v.as_str() {
                    "CENTER" => TitleAlign::Center,
                    _ => TitleAlign::Start,
                }
            }
            ("player_title_size", Some(Typed::Str(v))) => {
                self.title_scale = match v.as_str() {
                    "SMALL" => 0.82,
                    "LARGE" => 1.2,
                    _ => 1.0,
                }
            }
            ("player_times", Some(Typed::Str(v))) => {
                self.times = match v.as_str() {
                    "ELAPSED" => Times::Elapsed,
                    "LEFT" => Times::Left,
                    "NONE" => Times::None,
                    _ => Times::Both,
                }
            }
            ("show_playing_from", Some(Typed::Bool(v))) => self.from_album = v,
            ("show_playing_from_playlist", Some(Typed::Bool(v))) => self.from_list = v,
            ("player_cover_sharp", Some(Typed::Bool(v))) => self.cover_sharp = v,
            ("player_shuffle_repeat", Some(Typed::Bool(v))) => self.shuffle_repeat = v,
            ("player_blur", Some(Typed::Float(v))) => {
                self.look.blur = within(v, 0.5, 1.5).unwrap_or(self.look.blur);
            }
            ("artwork_swatch", Some(Typed::Str(v))) => {
                self.look.swatch = match v.as_str() {
                    "MUTED" => ArtworkSwatch::Muted,
                    "DOMINANT" => ArtworkSwatch::Dominant,
                    _ => ArtworkSwatch::Vibrant,
                }
            }
            ("artwork_vivid", Some(Typed::Bool(v))) => self.look.vivid = v,
            ("color_source", Some(Typed::Str(v))) => self.accent_from_cover = v == "ARTWORK",
            ("artwork_change", Some(Typed::Str(v))) => self.accent_by_album = v == "ALBUM",
            _ => {}
        }
    }
}

// ---------------------------------------------------------------- what is asked of the engine

/// What a press asks for. Rows are named by [Item::key].
#[derive(Debug, Clone, PartialEq)]
pub enum Ask {
    Pause(bool),
    Next,
    Previous,
    Seek(f64),
    SkipTo(u64),
    Remove(u64),
    UndoRemove,
    Move {
        key: u64,
        beside: u64,
        after: bool,
    },
    Shuffle,
    Repeat,
    /// This song, then songs like it.
    Radio(Box<Song>),
    Start(Box<Start>),
    PlayNext(Vec<Song>),
    AddToQueue(Vec<Song>),
    /// The later songs of the list with this [Source::origin], if it is still the one playing.
    Rest(String, Vec<Song>),
}

/// A list to play, from the song at `from`, or shuffled.
#[derive(Debug, Clone, PartialEq)]
pub struct Start {
    pub songs: Vec<Song>,
    pub from: usize,
    pub source: Source,
    pub shuffle: bool,
}

impl Ask {
    /// The change to the queue, for an ask that is one.
    pub fn edit(self, q: &mut Queue) {
        match self {
            Ask::SkipTo(key) => q.skip_to(key),
            Ask::Remove(key) => q.remove(key),
            Ask::UndoRemove => q.undo_remove(),
            Ask::Move { key, beside, after } => q.move_beside(key, beside, after),
            Ask::Shuffle => q.toggle_shuffle(),
            Ask::Repeat => q.cycle_repeat(),
            Ask::Radio(song) => q.play_radio(*song),
            Ask::Start(s) => q.start(s.songs, s.from, s.source, s.shuffle),
            Ask::PlayNext(songs) => q.play_next(songs),
            Ask::AddToQueue(songs) => q.add_to_queue(songs),
            Ask::Rest(origin, songs) => q.add_rest(&origin, songs),
            Ask::Pause(_) | Ask::Next | Ask::Previous | Ask::Seek(_) => {}
        }
    }
}

// ---------------------------------------------------------------- the player's state

/// A line of the Up next list.
#[derive(Debug, Clone, PartialEq)]
pub enum Row {
    Song(Item),
    /// "Then: radio from ...": over the radio's songs, or at the end while they have not come.
    Radio(String),
}

impl Row {
    pub fn height(&self) -> f32 {
        match self {
            Row::Song(_) => ROW,
            Row::Radio(_) => HEADING,
        }
    }

    pub fn song(&self) -> Option<&Item> {
        match self {
            Row::Song(i) => Some(i),
            Row::Radio(_) => None,
        }
    }
}

/// The rows still to come, with the radio's under their heading.
fn rows(q: &Queue) -> Vec<Row> {
    let mut radio = q.then_radio().map(|s| Row::Radio(s.title.clone()));
    let mut out = Vec::new();
    for i in q.upcoming() {
        if i.by == By::Radio {
            out.extend(radio.take());
        }
        out.push(Row::Song(i.clone()));
    }
    out.extend(radio);
    out
}

/// A row held by the pointer: which, and how far it has gone.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Grab {
    pub key: u64,
    pub dy: f32,
}

#[derive(Default)]
pub struct Player {
    pub open: bool,
    /// `None`: the Cover layout with nothing beside it.
    pub pane: Option<Pane>,
    pub prefs: PlayerPrefs,
    pub now: engine::State,
    pub rows: Vec<Row>,
    /// Where the pointer holds the progress line, until it lets go.
    pub scrub: Option<f64>,
    pub grab: Option<Grab>,
    pub undo_until: Option<u64>,
    /// The playing cover's colours, or the last cover's until its own are here; and what they were made from.
    pub look: Option<(String, LookOptions, Look)>,
    /// The album (or cover) the accent was taken from, and the accent.
    pub accent: Option<(String, u32)>,
    /// The last ask's number: what the engine said before it heard that one is old.
    asked: u64,
    /// The listener asked for another song, and is told its name once it is here.
    awaited: bool,
    /// For the screen reader, once.
    pub said: Option<String>,
    /// The background is another one, and fades in.
    pub recoloured: bool,
}

impl Player {
    pub fn song(&self) -> Option<&Song> {
        self.now.queue.current().map(|i| &i.song)
    }

    /// Seconds, as the listener sees them.
    pub fn position(&self) -> f64 {
        self.scrub.unwrap_or(self.now.position)
    }

    pub fn duration(&self) -> Option<f64> {
        self.now.length()
    }

    /// How far the song is, 0 to 1.
    pub fn progress(&self) -> f32 {
        self.duration()
            .map_or(0.0, |d| (self.position() / d).clamp(0.0, 1.0) as f32)
    }

    /// The button shows Pause: sound is on, or on its way.
    pub fn playing(&self) -> bool {
        self.now.is_playing()
    }

    /// The play button's ring turns.
    pub fn loading(&self) -> bool {
        self.now.phase == Phase::Loading && !self.now.paused
    }

    /// What is wrong, in the listener's words.
    pub fn trouble(&self) -> Option<String> {
        Some(match &self.now.phase {
            Phase::Reconnecting => format!(
                "Reconnecting… Prism picks up from {}",
                time(self.now.position)
            ),
            Phase::Waiting => "Waiting for a connection.".into(),
            Phase::Failed(PlayError::Stream(StreamError::Live)) => {
                "Live streams don't play here yet.".into()
            }
            Phase::Failed(_) => "This didn't play. Play tries again.".into(),
            _ => return None,
        })
    }

    /// What is new, for the song's first ten seconds.
    pub fn notice(&self) -> Option<&'static str> {
        let now = &self.now;
        (now.updated && now.phase == Phase::Playing && now.position < 10.0)
            .then_some("Prism updated its YouTube tool, and this plays again.")
    }

    /// The row [grab] would land beside, and on which side; `None` where it stands.
    pub fn landing(&self) -> Option<(u64, bool)> {
        let grab = self.grab?;
        let (from, to) = self.travel(grab)?;
        let beside = |i: usize| self.rows.get(i).and_then(Row::song).map(|s| s.key);
        match to.cmp(&from) {
            std::cmp::Ordering::Equal => None,
            // Past the radio's heading: beside the song it left behind.
            std::cmp::Ordering::Greater => (from + 1..=to)
                .rev()
                .find_map(beside)
                .map(|key| (key, true)),
            std::cmp::Ordering::Less => (to..from).find_map(beside).map(|key| (key, false)),
        }
    }

    /// The held row's place and the place it is over: a neighbour gives way once half of it is passed.
    fn travel(&self, grab: Grab) -> Option<(usize, usize)> {
        let from = self.index(grab.key)?;
        let mut left = grab.dy.abs();
        let mut to = from;
        loop {
            let next = if grab.dy > 0.0 {
                Some(to + 1)
            } else {
                to.checked_sub(1)
            };
            let Some((next, row)) = next.and_then(|n| Some((n, self.rows.get(n)?))) else {
                return Some((from, to));
            };
            if left < row.height() / 2.0 {
                return Some((from, to));
            }
            left -= row.height();
            to = next;
        }
    }

    /// How far row `i` stands aside for the held one, or has been carried itself.
    pub fn aside(&self, i: usize) -> f32 {
        let Some((from, to)) = self.grab.and_then(|g| self.travel(g)) else {
            return 0.0;
        };
        if i == from {
            self.grab.map_or(0.0, |g| g.dy)
        } else if from < i && i <= to {
            -ROW
        } else if to <= i && i < from {
            ROW
        } else {
            0.0
        }
    }

    pub fn index(&self, key: u64) -> Option<usize> {
        self.rows
            .iter()
            .position(|r| r.song().is_some_and(|i| i.key == key))
    }

    /// The nearest song's row after or before row `i`.
    fn neighbour(&self, i: usize, down: bool) -> Option<u64> {
        let song = |r: &Row| r.song().map(|s| s.key);
        if down {
            self.rows.get(i + 1..)?.iter().find_map(song)
        } else {
            self.rows[..i].iter().rev().find_map(song)
        }
    }

    /// Takes what the engine says now; whether anything shown changed.
    pub fn observe(
        &mut self,
        now: &engine::State,
        prefs: &PlayerPrefs,
        port: &dyn Port,
        now_ms: u64,
    ) -> bool {
        let mut changed = false;
        if self.prefs != *prefs {
            self.prefs = prefs.clone();
            changed = true;
        }
        // From before the last press: it would take back what that press showed.
        let old = now.heard < self.asked;
        let kept = self.now.clone();
        let now = if old { &kept } else { now };
        let song_before = self.now.song.clone();
        let same_queue = Arc::ptr_eq(&self.now.queue, &now.queue) || self.now.queue == now.queue;
        changed |= !same_queue
            || self.now.phase != now.phase
            || self.now.paused != now.paused
            || self.now.quality != now.quality
            || self.now.duration != now.duration
            || shown(self.now.position) != shown(now.position);
        self.now = now.clone();
        if !same_queue {
            self.rows = rows(&now.queue);
            if self.grab.is_some_and(|g| self.index(g.key).is_none()) {
                self.grab = None;
            }
        }
        if song_before != self.now.song {
            self.scrub = None;
        }
        if !old && std::mem::take(&mut self.awaited) && !same_queue {
            let song = self.song();
            self.said = song.map(|s| format!("{} by {}", s.title, s.artist_text()));
        }
        if now.queue.is_empty() && self.open {
            self.open = false;
            self.said = Some("The queue is empty. The player closed.".into());
            changed = true;
        }
        let undo = self.undo_until.is_some();
        self.undo_until = self
            .undo_until
            .filter(|t| now_ms < *t && now.queue.removed().is_some());
        changed |= undo && self.undo_until.is_none();
        changed | self.colours(port)
    }

    /// Takes the playing cover's colours once they are here.
    fn colours(&mut self, port: &dyn Port) -> bool {
        let Some(song) = self.song() else {
            return false;
        };
        let Some(url) = song.thumbnail.clone() else {
            // No cover: not the last song's colours either.
            return self.look.take().is_some();
        };
        let of = |(u, o, _): &(String, LookOptions, Look)| *u == url && *o == self.prefs.look;
        if self.look.as_ref().is_some_and(of) {
            return false;
        }
        let album = song.album.as_ref();
        let album = album.map(|a| a.id.clone().unwrap_or_else(|| a.title.clone()));
        // With how the colour is picked: another way of picking gives another accent.
        let LookOptions { swatch, vivid, .. } = self.prefs.look;
        let from = match album.filter(|_| self.prefs.accent_by_album) {
            Some(album) => format!("{album} {swatch:?} {vivid}"),
            None => url.clone(),
        };
        let look = match port.look(&url, self.prefs.look) {
            None => return false,
            // A cover that can't be had: not the last song's colours for the whole of this one.
            Some(None) => {
                let had = self.look.take().is_some();
                self.recoloured |= had;
                return had;
            }
            Some(Some(look)) => look,
        };
        // An album's songs keep the colour of the first one heard; a cover without one keeps the last.
        let new = self.accent.as_ref().is_none_or(|(of, _)| *of != from);
        if let Some(accent) = look.accent.filter(|_| new || !self.prefs.accent_by_album) {
            self.accent = Some((from, accent));
        }
        self.look = Some((url, self.prefs.look, look));
        self.recoloured = true;
        true
    }
}

/// What of a position is drawn: fifths of a second move the progress line, and seconds the times.
fn shown(position: f64) -> i64 {
    (position * 5.0) as i64
}

/// "2:04", or "1:02:04" (`formatTime`).
pub fn time(seconds: f64) -> String {
    let s = seconds.max(0.0) as u64;
    let (h, m, s) = (s / 3600, s / 60 % 60, s % 60);
    if h > 0 {
        format!("{h}:{m:02}:{s:02}")
    } else {
        format!("{m}:{s:02}")
    }
}

// ---------------------------------------------------------------- what the listener does

pub const PLAY: &str = "player-play";
pub const MINI: &str = "mini-open";
pub const UNDO: &str = "queue-undo";
pub const QUEUE: &str = "queue-scroll";

pub fn row_key(key: u64) -> String {
    format!("queue-{key}")
}

impl State {
    /// Asks the engine, and shows at once what is sure to come of it.
    pub fn ask(&mut self, ask: Ask) {
        let number = self.port.play(ask.clone());
        let p = &mut self.player;
        p.asked = p.asked.max(number);
        p.awaited |= matches!(
            ask,
            Ask::Next | Ask::Previous | Ask::SkipTo(_) | Ask::Radio(_) | Ask::Start(_)
        );
        if matches!(ask, Ask::Radio(_) | Ask::Start(_)) {
            self.pages.other_music();
        }
        match ask {
            Ask::Pause(paused) => p.now.paused = paused,
            Ask::Seek(to) => p.now.position = to,
            Ask::Remove(_) | Ask::UndoRemove | Ask::Move { .. } | Ask::Repeat => {
                ask.edit(Arc::make_mut(&mut p.now.queue));
                p.rows = rows(&p.now.queue);
            }
            // The song and the shuffled order are the engine's to say.
            Ask::Next
            | Ask::Previous
            | Ask::SkipTo(_)
            | Ask::Shuffle
            | Ask::Radio(_)
            | Ask::Start(_)
            | Ask::PlayNext(_)
            | Ask::AddToQueue(_)
            | Ask::Rest(..) => {}
        }
    }

    pub fn play_or_pause(&mut self) {
        self.ask(Ask::Pause(self.player.playing()));
    }

    pub fn seek_to(&mut self, to: f64) {
        if let Some(d) = self.player.duration() {
            self.ask(Ask::Seek(to.clamp(0.0, d)));
        }
    }

    pub fn seek_by(&mut self, by: f64) {
        self.seek_to(self.player.now.position + by);
    }

    /// On to the next song, if one follows.
    pub fn next(&mut self) {
        // The button stays where it is without one, so that focus does too.
        if self.player.now.queue.coming().is_some() {
            self.ask(Ask::Next);
        }
    }

    /// `ring`: from the keyboard, so the focus shows where it went.
    pub fn open_player(&mut self, ring: bool, tx: &mut Tx) {
        let p = &mut self.player;
        if p.open || p.song().is_none() {
            return;
        }
        p.open = true;
        p.pane = match p.prefs.layout {
            // Lyrics come with M3: until then the player opens on what there is to see.
            Layout::Standard => Some(Pane::UpNext),
            Layout::Cover => None,
            Layout::Lyrics => Some(Pane::Lyrics),
        };
        tx.focus_when_shown(PLAY, ring);
    }

    pub fn close_player(&mut self, ring: bool, tx: &mut Tx) {
        let p = &mut self.player;
        p.open = false;
        p.scrub = None;
        p.grab = None;
        tx.focus_when_shown(MINI, ring);
    }

    /// L, Q and their buttons. Where nothing has to be beside the cover, a second press puts the pane away.
    pub fn show_pane(&mut self, pane: Pane) {
        let p = &mut self.player;
        let away = p.pane == Some(pane) && p.prefs.layout == Layout::Cover;
        p.pane = (!away).then_some(pane);
        p.grab = None;
    }

    pub fn remove_row(&mut self, key: u64, tx: &mut Tx) {
        let p = &self.player;
        let Some(i) = p.index(key) else {
            return;
        };
        let title = p.rows[i].song().map(|s| s.song.title.clone());
        let beside = p.neighbour(i, true).or_else(|| p.neighbour(i, false));
        let held = tx.focus_within(&row_key(key));
        self.ask(Ask::Remove(key));
        self.player.undo_until = Some(self.now_ms + UNDO_MS);
        let title = title.unwrap_or_default();
        tx.announce(
            format!("Removed {title}. Control Z puts it back."),
            LiveRegion::Polite,
        );
        if held {
            tx.focus_when_shown(beside.map_or(UNDO.into(), row_key), true);
        }
    }

    pub fn undo_remove(&mut self, tx: &mut Tx) {
        let back = self.player.now.queue.removed().map(|i| i.key);
        self.ask(Ask::UndoRemove);
        self.player.undo_until = None;
        if let Some(key) = back {
            tx.scroll_into_view_in(QUEUE, row_key(key));
            let ring = tx.focus_visible();
            tx.focus_when_shown(row_key(key), ring);
        }
    }

    /// Lets the held row go where it is.
    pub fn drop_row(&mut self) {
        let to = self.player.landing();
        if let (Some(grab), Some((beside, after))) = (self.player.grab.take(), to) {
            let key = grab.key;
            self.ask(Ask::Move { key, beside, after });
        }
    }

    /// A key while a row of the queue has focus: Enter plays it, Delete takes it out, Alt with an arrow moves it, and
    /// an arrow alone goes to the next row.
    pub fn row_key_pressed(&mut self, key: u64, ev: &KeyEvent, tx: &mut Tx) -> bool {
        let down = match ev.key {
            Key::Enter => {
                self.ask(Ask::SkipTo(key));
                return true;
            }
            Key::Delete => {
                // Once a press: Undo brings back one song, and a held key would take them all.
                if !tx.key_repeat() {
                    self.remove_row(key, tx);
                }
                return true;
            }
            Key::Down => true,
            Key::Up => false,
            _ => return false,
        };
        let p = &self.player;
        let Some(beside) = p.index(key).and_then(|i| p.neighbour(i, down)) else {
            return true;
        };
        let to = if ev.mods.alt {
            self.ask(Ask::Move {
                key,
                beside,
                after: down,
            });
            let p = &self.player;
            let songs: Vec<u64> = p.rows.iter().filter_map(Row::song).map(|s| s.key).collect();
            if let Some(at) = songs.iter().position(|k| *k == key) {
                let said = format!("Moved to {} of {}", at + 1, songs.len());
                tx.announce(said, LiveRegion::Polite);
            }
            key
        } else {
            beside
        };
        tx.scroll_into_view_in(QUEUE, row_key(to));
        tx.focus_when_shown(row_key(to), true);
        true
    }
}

/// The window's keys, after whatever has focus: `player.md`'s map. Space, Ctrl+← and → and Ctrl+P work on every page, and so
/// does Ctrl+K, which goes to Search. Escape and Alt+← go back from an album, artist or playlist.
pub fn on_key(s: &mut State, ev: &KeyEvent, tx: &mut Tx) -> bool {
    let home = matches!(s.screen, Screen::Home(_));
    if home && ev.is_command('k') {
        s.type_a_search(tx);
        return true;
    }
    if home && !s.player.open && s.pages.top().is_some() {
        let back = match ev.key {
            Key::BrowserBack => true,
            Key::Left => ev.mods.alt && !ev.mods.cmd,
            Key::Escape => !tx.text_focused(),
            _ => false,
        };
        if back {
            if !tx.key_repeat() {
                s.go_back(tx);
            }
            return true;
        }
    }
    let playing = home && s.player.song().is_some();
    if !playing || tx.text_focused() || ev.mods.alt {
        return false;
    }
    let (ctrl, open, held) = (ev.mods.cmd, s.player.open, tx.key_repeat());
    let letter = |c: &str| matches!(&ev.key, Key::Text(t) if !ctrl && t.eq_ignore_ascii_case(c));
    match &ev.key {
        Key::Left | Key::Right if ctrl && held => {}
        Key::Left if ctrl => s.ask(Ask::Previous),
        Key::Right if ctrl => s.next(),
        Key::Left if open => s.seek_by(-SEEK_STEP),
        Key::Right if open => s.seek_by(SEEK_STEP),
        // The rest are one press each, however long the key is held.
        _ if held => return letter(" "),
        _ if letter(" ") => s.play_or_pause(),
        _ if ev.is_command('p') && open => s.close_player(true, tx),
        _ if ev.is_command('p') => s.open_player(true, tx),
        _ if ev.is_command('z') && open && s.player.undo_until.is_some() => s.undo_remove(tx),
        Key::Escape if open => s.close_player(true, tx),
        _ if open && letter("l") => s.show_pane(Pane::Lyrics),
        _ if open && letter("q") => s.show_pane(Pane::UpNext),
        _ => return false,
    }
    true
}

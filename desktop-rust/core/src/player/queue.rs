//! The queue: Android's rules (`playback/PlayerConnection.kt`, `HistoryShuffleOrder.kt`, `QueueEdit.kt`,
//! `PlaybackService.maybeAutoplay`) with Android's default settings, and no player or network of its own. The engine
//! plays what it says. Songs are named by [Item::key], so a click that arrives after the queue moved still means the
//! row the listener saw.

use crate::ytm::model::{Page, Song};
use std::collections::{HashMap, HashSet};
use std::sync::Arc;

/// A radio's batch, and the most songs by one artist in it (`RadioTopUp.kt`).
const BATCH: usize = 25;
const PER_ARTIST: usize = 3;
/// The radio is asked for more when this many songs are left, the playing one included.
const NEARLY_OVER: usize = 3;

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Repeat {
    #[default]
    Off,
    All,
    One,
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Kind {
    /// One song: similar music follows it.
    Single,
    Album,
    Playlist,
    /// A song's radio: it goes on whether or not autoplay is on.
    Radio,
    Library,
    #[default]
    Other,
}

/// What the queue was started from.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Source {
    pub kind: Kind,
    pub title: String,
    /// The album's or playlist's id.
    pub origin: Option<String>,
}

/// Who put a song in the queue.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum By {
    /// It came with the list that was started.
    List,
    /// Play next or Add to queue, and not played yet.
    Listener,
    /// The radio, when the queue neared its end.
    Radio,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Item {
    /// This row's own number: a song can be in the queue twice.
    pub key: u64,
    pub song: Song,
    pub by: By,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Queue {
    items: Vec<Item>,
    /// The playing song's place in `items`; 0 when there are none.
    current: usize,
    /// While shuffled: the places in `items`, in play order. What was heard stays before the playing song.
    order: Option<Vec<usize>>,
    repeat: Repeat,
    source: Source,
    autoplay: bool,
    /// The song the radio goes by; without one, the queue's last.
    seed: Option<String>,
    /// Where the radio's next page is.
    token: Option<String>,
    keys: u64,
    /// Goes up when a song is to start from its beginning.
    pub(crate) turn: u64,
    /// Goes up with every new queue: a radio's answer for an older one is late.
    pub(crate) started: u64,
    /// The last change also ends a pause.
    pub(crate) resume: bool,
    /// The row last taken out by the listener, for Undo.
    removed: Option<Removed>,
    /// The ids of the songs that aren't for the listener.
    disliked: Arc<HashSet<String>>,
}

/// A row that was taken out, and where it was (`PlayerConnection.removeForUndo`).
#[derive(Debug, Clone, PartialEq)]
struct Removed {
    item: Item,
    /// Its place in the list.
    index: usize,
    /// Its place in the play order, and the rows it played after and before.
    near: usize,
    after: Option<u64>,
    before: Option<u64>,
    /// It was still to come.
    ahead: bool,
}

impl Default for Queue {
    fn default() -> Queue {
        Queue {
            items: Vec::new(),
            current: 0,
            order: None,
            repeat: Repeat::Off,
            source: Source::default(),
            autoplay: true,
            seed: None,
            token: None,
            keys: 0,
            turn: 0,
            started: 0,
            resume: false,
            removed: None,
            disliked: Arc::default(),
        }
    }
}

// ---------------------------------------------------------------- what it holds

impl Queue {
    pub fn current(&self) -> Option<&Item> {
        self.items.get(self.current)
    }

    /// What is still to come, in the order it plays.
    pub fn upcoming(&self) -> Vec<&Item> {
        self.ahead().into_iter().map(|i| &self.items[i]).collect()
    }

    /// What played before the current song, in the order it played.
    pub fn played(&self) -> Vec<&Item> {
        let mut order = self.play_order();
        order.truncate(place(&order, self.current).unwrap_or(0));
        order.into_iter().map(|i| &self.items[i]).collect()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }

    pub fn source(&self) -> &Source {
        &self.source
    }

    pub fn shuffled(&self) -> bool {
        self.order.is_some()
    }

    pub fn repeat(&self) -> Repeat {
        self.repeat
    }

    pub fn autoplay(&self) -> bool {
        self.autoplay
    }

    /// What the Next button would play.
    pub fn coming(&self) -> Option<&Item> {
        self.step(true).map(|i| &self.items[i])
    }

    /// What follows when this song ends by itself: a song that isn't for the listener is passed over, unless nothing
    /// comes after it (`PlayerConnection`'s automatic transitions).
    fn follows(&self) -> Option<usize> {
        let not_for_them = |i: usize| self.disliked.contains(&self.items[i].song.id);
        let mut at = self.step(true)?;
        for _ in 0..self.items.len() {
            if !not_for_them(at) {
                break;
            }
            let Some(next) = self.step_from(at, true) else {
                break;
            };
            at = next;
        }
        Some(at)
    }

    /// The song to have ready.
    pub(crate) fn follower(&self) -> Option<&Item> {
        self.follows().map(|i| &self.items[i])
    }

    /// The songs that aren't for the listener, from now on.
    pub fn set_disliked(&mut self, ids: Arc<HashSet<String>>) {
        self.disliked = ids;
    }

    fn play_order(&self) -> Vec<usize> {
        match &self.order {
            Some(order) => order.clone(),
            None => (0..self.items.len()).collect(),
        }
    }

    fn ahead(&self) -> Vec<usize> {
        let order = self.play_order();
        let from = place(&order, self.current).map_or(order.len(), |p| p + 1);
        order[from..].to_vec()
    }

    /// The song after or before the playing one: round the end on repeat all. Repeat one counts as off here, as the
    /// player's own Next and Previous do.
    fn step(&self, forward: bool) -> Option<usize> {
        self.step_from(self.current, forward)
    }

    fn step_from(&self, from: usize, forward: bool) -> Option<usize> {
        let order = self.play_order();
        let at = place(&order, from)?;
        let next = if forward {
            order.get(at + 1)
        } else {
            at.checked_sub(1).and_then(|p| order.get(p))
        };
        let around = if forward { order.first() } else { order.last() };
        next.or(around.filter(|_| self.repeat == Repeat::All))
            .copied()
    }

    fn index(&self, key: u64) -> Option<usize> {
        self.items.iter().position(|i| i.key == key)
    }
}

// ---------------------------------------------------------------- starting

impl Queue {
    /// `songs` become the queue and play from `from`; `shuffle` starts on any of them. A song tapped in the list that
    /// is already playing shuffled keeps it shuffled.
    pub fn start(&mut self, songs: Vec<Song>, from: usize, source: Source, shuffle: bool) {
        if songs.is_empty() {
            return;
        }
        let (songs, from) = without_greyed(songs, from, shuffle);
        let is_list = !matches!(source.kind, Kind::Radio | Kind::Single)
            && songs.len() > 1
            && !songs[from].is_episode;
        let same_list = matches!(source.kind, Kind::Playlist | Kind::Album)
            && source.kind == self.source.kind
            && source.origin.as_deref().is_some_and(|o| !o.is_empty())
            && source.origin == self.source.origin;
        let shuffled = shuffle || (self.shuffled() && is_list && same_list);
        let from = if shuffle { below(songs.len()) } else { from };
        self.renew(source);
        if matches!(self.source.kind, Kind::Single | Kind::Radio) {
            self.seed = Some(songs[from].id.clone());
        }
        self.items = self.made(songs, By::List);
        self.order = shuffled.then(|| shuffled_from(self.items.len(), from));
        self.go(from, true);
    }

    /// `song`, then songs like it. The song playing now goes on where it is, and what was heard before stays.
    pub fn play_radio(&mut self, song: Song) {
        let source = Source {
            kind: Kind::Radio,
            title: song.title.clone(),
            origin: None,
        };
        let Some(now) = self.current() else {
            return self.start(vec![song], 0, source, false);
        };
        let other = now.song.id != song.id;
        let mut kept: Vec<Item> = self.played().into_iter().cloned().collect();
        kept.push(now.clone());
        kept.iter_mut().for_each(|i| i.by = By::List);
        self.renew(source);
        self.seed = Some(song.id.clone());
        if other {
            kept.extend(self.made(vec![song], By::List));
        }
        self.items = kept;
        self.order = None;
        let last = self.items.len() - 1;
        if other {
            self.go(last, true);
        } else {
            self.current = last;
            self.resume = true;
        }
    }

    /// Empties the queue, and the sound stops.
    pub fn clear(&mut self) {
        self.renew(self.source.clone());
        self.items.clear();
        self.current = 0;
        self.order = self.order.take().map(|_| Vec::new());
        self.turn += 1;
    }

    fn renew(&mut self, source: Source) {
        self.source = source;
        self.seed = None;
        self.token = None;
        self.removed = None;
        self.started += 1;
    }

    fn made(&mut self, songs: Vec<Song>, by: By) -> Vec<Item> {
        songs
            .into_iter()
            .map(|song| {
                self.keys += 1;
                Item {
                    key: self.keys,
                    song,
                    by,
                }
            })
            .collect()
    }

    /// Starts the song at `at`.
    fn go(&mut self, at: usize, resume: bool) {
        self.current = at;
        self.turn += 1;
        self.resume |= resume;
        if let Some(i) = self.items.get_mut(at)
            && i.by == By::Listener
        {
            i.by = By::List;
        }
    }
}

// ---------------------------------------------------------------- moving through it

impl Queue {
    /// The Next button. Nothing at the end of the queue. A pause stays.
    pub fn next(&mut self) {
        if let Some(i) = self.step(true) {
            self.go(i, false);
        }
    }

    /// The song before, if there is one. A pause stays.
    pub fn previous(&mut self) -> bool {
        let before = self.step(false);
        if let Some(i) = before {
            self.go(i, false);
        }
        before.is_some()
    }

    /// The playing song from its beginning.
    pub fn again(&mut self) {
        if !self.is_empty() {
            self.go(self.current, false);
        }
    }

    /// The queue from its first song, for Play once it has ended.
    pub fn from_the_top(&mut self) {
        if !self.is_empty() {
            self.go(0, true);
        }
    }

    /// The song ended by itself. False when nothing follows it.
    pub fn ended(&mut self) -> bool {
        let next = match self.repeat {
            Repeat::One => (!self.is_empty()).then_some(self.current),
            _ => self.follows(),
        };
        if let Some(i) = next {
            self.go(i, false);
        }
        next.is_some()
    }

    /// A row picked in the queue plays now. Shuffled, a song still to come is taken out of its place, so what was
    /// passed over still plays; one already heard starts a new shuffle from it.
    pub fn skip_to(&mut self, key: u64) {
        let Some(to) = self.index(key) else {
            return;
        };
        if let Some(order) = &mut self.order {
            let (now, at) = (place(order, self.current), place(order, to));
            if at < now {
                *order = shuffled_from(self.items.len(), to);
            } else if at > now {
                order.retain(|i| *i != to);
                let after = place(order, self.current).map_or(order.len(), |p| p + 1);
                order.insert(after, to);
            }
        }
        self.go(to, true);
    }

    /// Off, on, off. Each time a new order, with what is playing first.
    pub fn toggle_shuffle(&mut self) {
        self.order = match self.order {
            Some(_) => None,
            None => Some(shuffled_from(self.items.len(), self.current)),
        };
    }

    /// Off, all, one, off.
    pub fn cycle_repeat(&mut self) {
        self.repeat = match self.repeat {
            Repeat::Off => Repeat::All,
            Repeat::All => Repeat::One,
            Repeat::One => Repeat::Off,
        };
    }
}

// ---------------------------------------------------------------- changing it

impl Queue {
    /// Straight after the playing song; one already coming up moves there instead of playing twice. With nothing on,
    /// `songs` play.
    pub fn play_next(&mut self, songs: Vec<Song>) {
        let songs = playable(songs);
        if self.is_empty() {
            return self.start_with(songs);
        }
        let ahead = self.ahead();
        let same = |i: &usize, s: &Song| self.items[*i].song.id == s.id;
        if ahead.len() >= songs.len() && ahead.iter().zip(&songs).all(|(i, s)| same(i, s)) {
            for i in &ahead[..songs.len()] {
                self.items[*i].by = By::Listener;
            }
            return;
        }
        // The first copy of each: a list that holds a song twice keeps its other one.
        let mut moving: Vec<usize> = Vec::new();
        for s in &songs {
            if let Some(i) = ahead.iter().find(|i| !moving.contains(i) && same(i, s)) {
                moving.push(*i);
            }
        }
        moving.sort_unstable();
        for i in moving.into_iter().rev() {
            self.take_out(i);
        }
        self.insert(self.current + 1, songs, By::Listener);
    }

    /// After everything the listener chose, before the radio's songs. With nothing on, `songs` play.
    pub fn add_to_queue(&mut self, songs: Vec<Song>) {
        let songs = playable(songs);
        if self.is_empty() {
            return self.start_with(songs);
        }
        let at = match self.items.iter().position(|i| i.by == By::Radio) {
            None => self.items.len(),
            Some(radio) if radio > self.current => radio,
            // Already among the radio's songs: after what else was added, before the next of them.
            Some(_) => {
                let rest = &self.items[self.current + 1..];
                let mine = rest.iter().take_while(|i| i.by == By::Listener).count();
                self.current + 1 + mine
            }
        };
        self.insert(at, songs, By::Listener);
    }

    /// The later pages of the list the queue was started from: behind its songs, before what was added after them; while
    /// shuffled, anywhere among what is to come. Nothing when another list plays by now.
    pub fn add_rest(&mut self, origin: &str, mut songs: Vec<Song>) {
        songs.retain(|s| !s.unavailable);
        if self.is_empty() || self.source.origin.as_deref() != Some(origin) {
            return;
        }
        let list = self.items.iter().rposition(|i| i.by == By::List);
        let at = list.map_or(0, |i| i + 1).max(self.current + 1);
        let n = songs.len();
        self.insert(at, songs, By::List);
        let radio = |i: &usize| self.items[*i].by == By::Radio;
        if let Some(order) = &mut self.order {
            order.retain(|i| !(at..at + n).contains(i));
            let from = place(order, self.current).map_or(order.len(), |p| p + 1);
            let mut to = order[from..].iter().position(radio);
            for i in at..at + n {
                let end = to.map_or(order.len(), |t| from + t);
                order.insert(from + below(end - from + 1), i);
                to = to.map(|t| t + 1);
            }
        }
    }

    fn start_with(&mut self, songs: Vec<Song>) {
        let kind = match songs.len() {
            1 => Kind::Single,
            _ => Kind::Other,
        };
        let source = Source {
            kind,
            ..Source::default()
        };
        self.start(songs, 0, source, false);
    }

    /// Takes a row out. The playing song stays. [Queue::undo_remove] puts it back.
    pub fn remove(&mut self, key: u64) {
        let Some(index) = self.index(key).filter(|i| *i != self.current) else {
            return;
        };
        let order = self.play_order();
        let near = place(&order, index).unwrap_or(0);
        let row = |p: Option<usize>| p.and_then(|p| order.get(p)).map(|i| self.items[*i].key);
        self.removed = Some(Removed {
            item: self.items[index].clone(),
            index,
            near,
            after: row(near.checked_sub(1)),
            before: row(Some(near + 1)),
            ahead: Some(near) > place(&order, self.current),
        });
        self.take_out(index);
    }

    /// The row [Queue::undo_remove] would put back.
    pub fn removed(&self) -> Option<&Item> {
        self.removed.as_ref().map(|r| &r.item)
    }

    /// Puts the row last removed back beside the songs it was between, on its own side of the playing song.
    pub fn undo_remove(&mut self) {
        let Some(r) = self.removed.take() else {
            return;
        };
        let order = self.play_order();
        let keys: Vec<u64> = order.iter().map(|i| self.items[*i].key).collect();
        let spot = undo_spot(&keys, place(&order, self.current), &r);
        let at = match &mut self.order {
            None => spot,
            Some(order) => {
                let at = r.index.min(self.items.len());
                order.iter_mut().filter(|i| **i >= at).for_each(|i| *i += 1);
                order.insert(spot, at);
                at
            }
        };
        if !self.items.is_empty() && self.current >= at {
            self.current += 1;
        }
        self.items.insert(at, r.item);
    }

    /// Takes out all that plays after a row; after the playing one, all that is to come. The playing song stays.
    pub fn clear_after(&mut self, key: u64) {
        let order = self.play_order();
        let Some(at) = self.index(key).and_then(|i| place(&order, i)) else {
            return;
        };
        let mut gone = order[at + 1..].to_vec();
        gone.retain(|i| *i != self.current);
        gone.sort_unstable();
        for i in gone.into_iter().rev() {
            self.take_out(i);
        }
    }

    /// A row dragged to just after or before another, in the order they play. Shuffled, the list behind that order
    /// stays as it is.
    pub fn move_beside(&mut self, key: u64, beside: u64, after: bool) {
        let (Some(from), Some(to)) = (self.index(key), self.index(beside)) else {
            return;
        };
        if from == to {
            return;
        }
        // One of the radio's songs is the listener's once they move it.
        if self.items[from].by == By::Radio {
            self.items[from].by = By::List;
        }
        if let Some(order) = &mut self.order {
            order.retain(|i| *i != from);
            let at = place(order, to).unwrap_or(order.len());
            order.insert(at + usize::from(after), from);
            return;
        }
        let playing = self.items[self.current].key;
        let item = self.items.remove(from);
        let at = self.index(beside).unwrap_or(self.items.len());
        self.items.insert(at + usize::from(after), item);
        self.current = self.index(playing).unwrap_or(0);
    }

    fn insert(&mut self, at: usize, songs: Vec<Song>, by: By) {
        let n = songs.len();
        let added = self.made(songs, by);
        if let Some(order) = &mut self.order {
            let (now, end) = (place(order, self.current), order.len());
            let before = at.checked_sub(1).and_then(|b| place(order, b));
            let into = if at == self.current + 1 {
                now.map_or(end, |p| p + 1)
            } else if at < end && before > now {
                // Beside a song still to come.
                before.map_or(end, |p| p + 1)
            } else {
                end
            };
            for i in order.iter_mut().filter(|i| **i >= at) {
                *i += n;
            }
            order.splice(into..into, at..at + n);
        }
        self.items.splice(at..at, added);
        if self.current >= at {
            self.current += n;
        }
    }

    fn take_out(&mut self, at: usize) {
        self.items.remove(at);
        if let Some(order) = &mut self.order {
            order.retain(|i| *i != at);
            for i in order.iter_mut().filter(|i| **i > at) {
                *i -= 1;
            }
        }
        if self.current > at {
            self.current -= 1;
        }
    }
}

// ---------------------------------------------------------------- the radio

impl Queue {
    /// Off also takes the radio's songs still to come out, except from a song's own radio.
    pub fn set_autoplay(&mut self, on: bool) {
        self.autoplay = on;
        if on || self.source.kind == Kind::Radio {
            return;
        }
        let mut gone = self.ahead();
        gone.retain(|i| self.items[*i].by == By::Radio);
        gone.sort_unstable();
        for i in gone.into_iter().rev() {
            self.take_out(i);
        }
        self.token = None;
    }

    /// Whether songs from the radio may follow this queue.
    pub(crate) fn takes_radio(&self) -> bool {
        let radio = self.source.kind == Kind::Radio;
        (self.autoplay || radio)
            // No music after a podcast episode.
            && self.current().is_some_and(|i| !i.song.is_episode)
            && (radio || self.source.kind == Kind::Single || self.repeat == Repeat::Off)
    }

    /// The song whose radio plays once the queue is over, if one will.
    pub fn then_radio(&self) -> Option<&Song> {
        let seed = |i: &&Item| Some(&i.song.id) == self.seed.as_ref();
        let from = self.items.iter().find(seed).or(self.items.last());
        from.filter(|_| self.takes_radio()).map(|i| &i.song)
    }

    /// The song and the page to ask the radio for, when the queue nears its end.
    pub(crate) fn wants_radio(&self) -> Option<(String, Option<String>)> {
        let nearly = self.items.len() - self.current <= NEARLY_OVER || self.ahead().is_empty();
        if !nearly || !self.takes_radio() {
            return None;
        }
        let last = self.items.last().map(|i| i.song.id.clone());
        Some((self.seed.clone().or(last)?, self.token.clone()))
    }

    /// A radio's answer goes at the end: a few songs by any artist, none already here.
    pub(crate) fn add_radio(&mut self, page: Page<Song>) {
        self.token = page.next;
        let here: HashSet<&str> = self.items.iter().map(|i| i.song.id.as_str()).collect();
        let mut songs = page.items;
        songs.retain(|s| !self.disliked.contains(&s.id));
        let mut songs = varied(songs);
        songs.retain(|s| !here.contains(s.id.as_str()));
        self.insert(self.items.len(), songs, By::Radio);
    }
}

/// `Variety.arrange` with nothing but new songs: in the radio's order, but no artist twice running while there is
/// another, and none more than [PER_ARTIST] times.
fn varied(songs: Vec<Song>) -> Vec<Song> {
    let artist = |s: &Song| {
        s.artists
            .first()
            .map(|a| a.name.to_lowercase())
            .unwrap_or_default()
    };
    let mut seen = HashSet::new();
    let mut left: Vec<(String, Song)> = songs.into_iter().map(|s| (artist(&s), s)).collect();
    left.retain(|(_, s)| seen.insert(s.id.clone()));
    let mut times: HashMap<String, usize> = HashMap::new();
    let mut out = Vec::new();
    let mut last = String::new();
    while out.len() < BATCH {
        let fits = |a: &String| a.trim().is_empty() || times.get(a).is_none_or(|n| *n < PER_ARTIST);
        let other = |a: &String| a.trim().is_empty() || *a != last;
        let Some(i) = left
            .iter()
            .position(|(a, _)| fits(a) && other(a))
            .or_else(|| left.iter().position(|(a, _)| fits(a)))
        else {
            break;
        };
        let (a, song) = left.remove(i);
        *times.entry(a.clone()).or_default() += 1;
        last = a;
        out.push(song);
    }
    out
}

// ---------------------------------------------------------------- helpers

/// `QueueEdit.undoSpot`: where in the play order `keys` a removed row goes back. Its neighbours are known by their rows, so
/// a song in the queue twice needs no nearest copy.
fn undo_spot(keys: &[u64], now: Option<usize>, r: &Removed) -> usize {
    let row = |key: Option<u64>| keys.iter().position(|k| Some(*k) == key);
    let fits = |spot: &usize| now.is_none_or(|n| (*spot > n) == r.ahead);
    let beside = row(r.after).map(|p| p + 1).filter(fits);
    beside
        .or_else(|| row(r.before).filter(fits))
        .unwrap_or_else(|| match now {
            None => r.near.min(keys.len()),
            Some(n) if r.ahead => r.near.clamp(n + 1, keys.len()),
            Some(n) => r.near.min(n),
        })
}

fn place(order: &[usize], index: usize) -> Option<usize> {
    order.iter().position(|i| *i == index)
}

/// Songs YouTube greys out are left out, unless they are all there is.
fn playable(songs: Vec<Song>) -> Vec<Song> {
    if songs.iter().all(|s| s.unavailable) {
        return songs;
    }
    songs.into_iter().filter(|s| !s.unavailable).collect()
}

/// [playable], but the song picked to start on stays, as its stream can often be found. Also where that one lands.
fn without_greyed(songs: Vec<Song>, from: usize, shuffle: bool) -> (Vec<Song>, usize) {
    let from = from.min(songs.len().saturating_sub(1));
    if songs.iter().all(|s| s.unavailable) {
        return (songs, from);
    }
    let stays = |i: usize, s: &Song| !s.unavailable || (i == from && !shuffle);
    let at = songs
        .iter()
        .take(from)
        .enumerate()
        .filter(|(i, s)| stays(*i, s))
        .count();
    let kept: Vec<Song> = songs
        .into_iter()
        .enumerate()
        .filter(|(i, s)| stays(*i, s))
        .map(|(_, s)| s)
        .collect();
    let at = at.min(kept.len() - 1);
    (kept, at)
}

/// The places 0 to `n` in a random order, `first` before the rest.
fn shuffled_from(n: usize, first: usize) -> Vec<usize> {
    let mut rest: Vec<usize> = (0..n).filter(|i| *i != first).collect();
    for i in (1..rest.len()).rev() {
        rest.swap(i, below(i + 1));
    }
    if first < n {
        rest.insert(0, first);
    }
    rest
}

/// A random number from 0 up to, not including, `n`.
fn below(n: usize) -> usize {
    let mut b = [0; 8];
    // Without randomness from Windows the order is only less random.
    let _ = getrandom::getrandom(&mut b);
    (u64::from_le_bytes(b) % n.max(1) as u64) as usize
}

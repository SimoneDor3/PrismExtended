//! The player's engine: plays what the queue says on a thread of its own, so nothing the UI asks ever waits for
//! YouTube or mpv, and the music goes on when the window doesn't draw. A stream that drops plays on from the same place ([Retry]).

use crate::player::mpv::{self, EndReason, Event, Mpv};
use crate::player::queue::{Queue, Source};
use crate::player::retry::{Retry, Step};
use crate::stream::{Forget, Resolve, Stream, StreamError, quality_of};
use crate::ytm::YtError;
use crate::ytm::client::InnerTube;
use crate::ytm::model::{Page, Song};
use std::path::Path;
use std::pin::Pin;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::{Duration, Instant};
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio::sync::watch;
use tokio::task::JoinHandle;

/// How often the audio is asked where it is.
const TICK: Duration = Duration::from_millis(50);
/// Later than this into a song, Previous starts it again (Android's player has the same 3 s).
const PREVIOUS_RESTARTS: f64 = 3.0;
/// A sound that ends this far from the song's end was cut: mpv calls a lost connection an end.
const CUT_BEFORE_END: f64 = 2.0;
/// Sound that ends again where it was loaded, this close to the end: the file is shorter than it says.
const SHORTER_BY: f64 = 10.0;
/// How [AudioEvent::Failed] begins when the server answered, and said no.
const HTTP_ERROR: &str = "HTTP error ";
/// How often a waiting song looks whether the network is back.
const RECHECK: Duration = Duration::from_secs(1);
/// A moment for the network to settle once it is back (`NetworkRetry.BACK_ONLINE_MS`).
const BACK_ONLINE: Duration = Duration::from_secs(1);

/// Whether this PC has a network: [crate::net::online], or a test's flag.
pub type Online = Arc<dyn Fn() -> bool + Send + Sync>;

/// The most that counts as heard between two looks: a PC that slept in between played nothing.
const LONGEST_LOOK: Duration = Duration::from_secs(1);
/// How long closing waits for the player.
const CLOSES: Duration = Duration::from_secs(3);

/// Called on the engine's thread once a song gives way, ends, or Prism closes: the song, what it was started from, and how
/// long it sounded.
pub type Heard = Box<dyn Fn(&Song, &Source, Duration) + Send>;

/// For a player whose plays are not kept.
pub fn nobody() -> Heard {
    Box::new(|_, _, _| {})
}

pub type Telling = Pin<Box<dyn Future<Output = ()> + Send>>;

/// Who is told of a song while it plays: the account's history ([crate::plays::ToAccount]), or a test's fake.
pub trait Tells: Send + Sync {
    /// Begun once a play of `song` sounds, and dropped when the song gives way. `heard`: how long it has sounded so far.
    fn playing(self: Arc<Self>, song: Song, heard: watch::Receiver<Duration>) -> Telling;
}

/// Nobody.
impl Tells for () {
    fn playing(self: Arc<Self>, _: Song, _: watch::Receiver<Duration>) -> Telling {
        Box::pin(async {})
    }
}

pub type Asking<'a> = Pin<Box<dyn Future<Output = Result<Page<Song>, YtError>> + Send + 'a>>;

/// Where songs like another come from: YouTube Music, or a test's fake.
pub trait Radio: Send + Sync {
    /// The songs that go with `seed`, or the page of them that `token` names.
    fn songs<'a>(&'a self, seed: &'a str, token: Option<&'a str>) -> Asking<'a>;
}

impl Radio for InnerTube {
    fn songs<'a>(&'a self, seed: &'a str, token: Option<&'a str>) -> Asking<'a> {
        Box::pin(async move {
            let list = format!("RDAMVM{seed}");
            let page = self.next(Some(seed), Some(&list), None, token).await?;
            let next = page.next.clone();
            Ok(Page {
                items: page.songs_only(),
                next,
            })
        })
    }
}

/// What plays the sound: mpv, or a test's fake. Calls return at once.
pub trait Audio {
    /// Plays `url` from `from` seconds, instead of what played before.
    fn load(&mut self, url: &str, from: f64) -> Result<(), String>;
    fn set_paused(&mut self, paused: bool);
    fn seek(&mut self, seconds: f64);
    fn stop(&mut self);
    fn position(&self) -> Option<f64>;
    fn duration(&self) -> Option<f64>;
    /// The next thing that happened to the last [Audio::load], if any.
    fn poll(&mut self) -> Option<AudioEvent>;
    /// The server's no ("HTTP error 403") since the last [Audio::load], if it said one.
    fn refused(&mut self) -> Option<String> {
        None
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum AudioEvent {
    /// The first sound is on its way out.
    Started,
    Ended,
    Failed(String),
}

#[derive(Debug, Clone, Default, PartialEq)]
pub enum Phase {
    #[default]
    Idle,
    /// Finding the stream, or waiting for its first sound.
    Loading,
    Playing,
    /// The stream dropped: it is on its way again, from [State::position].
    Reconnecting,
    /// Without a network: it plays on from [State::position] once there is one.
    Waiting,
    Ended,
    /// Given up on, but never skipped: Play tries again from [State::position].
    Failed(PlayError),
}

#[derive(Debug, Clone, PartialEq)]
pub enum PlayError {
    Stream(StreamError),
    Audio(String),
}

/// What the player shows, read on every UI tick.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct State {
    /// The song's video id.
    pub song: Option<String>,
    pub phase: Phase,
    pub paused: bool,
    /// Seconds.
    pub position: f64,
    pub duration: Option<f64>,
    /// What the stream is, once it is found: "Opus 124 kbps".
    pub quality: Option<String>,
    /// yt-dlp had to be updated for this song to be found.
    pub updated: bool,
    pub queue: Arc<Queue>,
    /// How many of the listener's asks this already answers: [Engine::edit] and the others return their number.
    pub heard: u64,
}

impl State {
    /// Sound is on, or on its way.
    pub fn is_playing(&self) -> bool {
        let under_way = matches!(
            self.phase,
            Phase::Loading | Phase::Playing | Phase::Reconnecting | Phase::Waiting
        );
        under_way && !self.paused
    }

    /// The song's length in seconds: the sound's own, or what YouTube Music says until that is known.
    pub fn length(&self) -> Option<f64> {
        let told = self.queue.current().map(|i| i.song.duration_sec.into());
        self.duration.or(told).filter(|d| *d > 0.0)
    }
}

enum Ask {
    Edit(Box<dyn FnOnce(&mut Queue) + Send>),
    /// Next, pressed during the queue's turn `.0`.
    Next(u64),
    Previous,
    Pause(bool),
    Seek(f64),
    /// The radio's answer for the queue numbered `.0`.
    Radio(u64, Result<Page<Song>, YtError>),
    /// The answer to lookup number `.0`.
    Found(u64, Result<Stream, StreamError>),
    /// Prism closes; `.0` is dropped once what was heard is told.
    Tell(std::sync::mpsc::Sender<()>),
}

/// The player. Dropping it stops the sound.
pub struct Engine {
    asks: Option<UnboundedSender<Ask>>,
    asked: AtomicU64,
    state: Arc<Mutex<State>>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Engine {
    /// `audio` is made on the engine's thread; its error is returned here.
    pub fn start<A: Audio>(
        audio: impl FnOnce() -> Result<A, String> + Send + 'static,
        streams: Arc<dyn Resolve>,
        radio: Arc<dyn Radio>,
        online: Online,
        heard: Heard,
        tells: Arc<dyn Tells>,
    ) -> Result<Engine, String> {
        let (asks, inbox) = unbounded_channel();
        let state = Arc::new(Mutex::new(State::default()));
        let (shared, answers) = (state.clone(), asks.downgrade());
        let (ready, started) = std::sync::mpsc::channel();
        let thread = std::thread::Builder::new()
            .name("player".into())
            .spawn(move || {
                let made = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()
                    .map_err(|e| e.to_string())
                    .and_then(|rt| Ok((rt, audio()?)));
                let (rt, audio) = match made {
                    Ok(made) => made,
                    Err(e) => {
                        let _ = ready.send(Err(e));
                        return;
                    }
                };
                let _ = ready.send(Ok(()));
                let running = Running {
                    audio,
                    streams,
                    radio,
                    online,
                    answers,
                    state: State::default(),
                    turn: 0,
                    ended: None,
                    retry: Retry::default(),
                    loaded_at: 0.0,
                    lookup: 0,
                    looking: None,
                    preparing: None,
                    asking: None,
                    on_heard: heard,
                    tells,
                    telling: None,
                    playing: None,
                    sounded: Duration::ZERO,
                    counted: Instant::now(),
                };
                rt.block_on(running.run(inbox, &shared));
                // Ends yt-dlp without waiting for its output: a process it started may still hold that open.
                rt.shutdown_background();
            })
            .map_err(|e| e.to_string())?;
        started
            .recv()
            .unwrap_or_else(|_| Err("the player's thread ended".into()))?;
        Ok(Engine {
            asks: Some(asks),
            asked: AtomicU64::new(0),
            state,
            thread: Some(thread),
        })
    }

    /// The ask's number: a state whose [State::heard] is less is from before it.
    fn ask(&self, ask: Ask) -> u64 {
        // Fails only when the thread is gone, and then there is no sound to change and no answer to wait for.
        match self.asks.as_ref().map(|asks| asks.send(ask)) {
            Some(Ok(())) => self.asked.fetch_add(1, Ordering::SeqCst) + 1,
            _ => 0,
        }
    }

    /// Changes the queue: `engine.edit(|q| q.play_next(songs))`. What is playing follows it.
    pub fn edit(&self, change: impl FnOnce(&mut Queue) + Send + 'static) -> u64 {
        self.ask(Ask::Edit(Box::new(change)))
    }

    /// The Next button: on from the song the listener sees, even if it ends by itself meanwhile.
    pub fn next(&self) -> u64 {
        self.ask(Ask::Next(self.state().queue.turn))
    }

    /// The Previous button: the song before, or this one again once it is under way or first.
    pub fn previous(&self) -> u64 {
        self.ask(Ask::Previous)
    }

    /// Playing again after the queue has ended starts it from its first song; after a failure, it tries again.
    pub fn set_paused(&self, paused: bool) -> u64 {
        self.ask(Ask::Pause(paused))
    }

    pub fn seek(&self, seconds: f64) -> u64 {
        self.ask(Ask::Seek(seconds))
    }

    /// Prism closes: returns once what was heard so far is told, or after [CLOSES]: the process ends right after this, so
    /// here the UI does wait. The sound goes on, as the PC may not shut down after all.
    pub fn tell(&self) {
        let (done, told) = std::sync::mpsc::channel();
        self.ask(Ask::Tell(done));
        // An error is what it waits for: the other end is gone.
        let _ = told.recv_timeout(CLOSES);
    }

    pub fn state(&self) -> State {
        self.state
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }
}

impl Drop for Engine {
    fn drop(&mut self) {
        drop(self.asks.take());
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

struct Running<A> {
    audio: A,
    streams: Arc<dyn Resolve>,
    radio: Arc<dyn Radio>,
    online: Online,
    answers: tokio::sync::mpsc::WeakUnboundedSender<Ask>,
    state: State,
    /// The queue's turn that is playing.
    turn: u64,
    /// The turn that ended by itself and gave way to another song.
    ended: Option<u64>,
    /// The tries this turn has had.
    retry: Retry,
    /// Where in the song the sound was last loaded.
    loaded_at: f64,
    /// The newest lookup's number: an older one's answer is late, and dropped.
    lookup: u64,
    looking: Option<JoinHandle<()>>,
    /// The song looked up ahead, to be played next.
    preparing: Option<(String, JoinHandle<()>)>,
    /// The radio's answer on its way, and the number of the queue it is for.
    asking: Option<(u64, JoinHandle<()>)>,
    on_heard: Heard,
    tells: Arc<dyn Tells>,
    /// Being told of this turn's song, and how long it sounded in all.
    telling: Option<(watch::Sender<Duration>, JoinHandle<()>)>,
    /// The song of this turn, and what it was started from.
    playing: Option<(Song, Source)>,
    /// How long it sounded that was not told yet, and when that was last counted.
    sounded: Duration,
    counted: Instant,
}

impl<A: Audio> Running<A> {
    async fn run(mut self, mut inbox: UnboundedReceiver<Ask>, shared: &Mutex<State>) {
        let mut tick = tokio::time::interval(TICK);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        // Kept here: a new song starts a new state.
        let mut heard = 0;
        loop {
            tokio::select! {
                ask = inbox.recv() => match ask {
                    Some(ask) => {
                        // The radio's and the lookup's answers are nobody's asks.
                        heard += u64::from(!matches!(ask, Ask::Radio(..) | Ask::Found(..)));
                        self.count();
                        self.take(ask);
                    }
                    None => break,
                },
                _ = tick.tick() => {
                    self.count();
                    self.look();
                }
            }
            self.state.heard = heard;
            *shared.lock().unwrap_or_else(PoisonError::into_inner) = self.state.clone();
        }
        self.count();
        self.audio.stop();
        self.tell();
    }

    /// Adds the time since the last count, if the song sounded.
    // shortcut: a stream that stalls counts as heard until mpv gives it up (15 s), count what mpv played if that shows
    fn count(&mut self) {
        let since = self.counted.elapsed();
        self.counted = Instant::now();
        if self.state.phase == Phase::Playing && !self.state.paused {
            let since = since.min(LONGEST_LOOK);
            self.sounded += since;
            let Some((song, _)) = &self.playing else {
                return;
            };
            let (heard, _) = self.telling.get_or_insert_with(|| {
                let (heard, so_far) = watch::channel(Duration::ZERO);
                let telling = self.tells.clone().playing(song.clone(), so_far);
                (heard, tokio::spawn(telling))
            });
            heard.send_modify(|heard| *heard += since);
        }
    }

    /// Tells how long the song sounded, once.
    fn tell(&mut self) {
        let sounded = std::mem::take(&mut self.sounded);
        if let Some((song, source)) = &self.playing
            && !sounded.is_zero()
        {
            (self.on_heard)(song, source, sounded);
        }
    }

    fn take(&mut self, ask: Ask) {
        match ask {
            Ask::Edit(change) => {
                let was = (self.state.queue.started, self.state.queue.autoplay());
                change(self.queue());
                self.follow();
                if was != (self.state.queue.started, self.state.queue.autoplay()) {
                    self.ask_radio();
                }
            }
            // That song has already given way: once, this press is done.
            Ask::Next(turn) if self.ended == Some(turn) => self.ended = None,
            Ask::Next(_) => {
                self.queue().next();
                self.follow();
            }
            Ask::Previous => {
                let restart = self.state.position > PREVIOUS_RESTARTS;
                if restart || !self.queue().previous() {
                    if self.state.phase == Phase::Playing {
                        self.take(Ask::Seek(0.0));
                    } else {
                        self.queue().again();
                    }
                }
                self.follow();
            }
            Ask::Radio(n, songs) if n == self.state.queue.started => {
                self.asking = None;
                // Without an answer it is asked again at the next song, or at the end.
                if let Ok(page) = songs
                    && self.state.queue.takes_radio()
                {
                    self.queue().add_radio(page);
                    // The queue ran out while the radio was still on its way.
                    if self.state.phase == Phase::Ended {
                        self.queue().ended();
                        self.follow();
                    }
                }
            }
            Ask::Radio(..) => {}
            Ask::Found(n, found) if n == self.lookup => match found {
                Ok(s) => {
                    self.audio.set_paused(self.state.paused);
                    self.loaded_at = self.state.position;
                    self.state.quality = quality_of(&s.url);
                    self.state.updated |= s.updated;
                    if let Err(e) = self.audio.load(&s.url, self.loaded_at) {
                        self.dropped(PlayError::Audio(e), true);
                    }
                }
                Err(e) => {
                    // These two say something about the song, whatever the network does.
                    let songs_own = matches!(e, StreamError::NotAnId | StreamError::Live);
                    // A song that has played, or could not be asked for, has its tries; for a new one YouTube's no is a no.
                    let again = self.state.phase != Phase::Loading || !(self.online)();
                    if e == StreamError::Offline || !songs_own && again {
                        self.dropped(PlayError::Stream(e), false);
                    } else {
                        self.state.phase = Phase::Failed(PlayError::Stream(e));
                    }
                }
            },
            Ask::Found(..) => {}
            Ask::Tell(_done) => self.tell(),
            Ask::Pause(false) if self.state.phase == Phase::Ended => {
                self.queue().from_the_top();
                self.follow();
            }
            Ask::Pause(false) if matches!(self.state.phase, Phase::Failed(_)) => {
                self.state.paused = false;
                self.state.phase = match self.state.position > 0.0 {
                    true => Phase::Reconnecting,
                    false => Phase::Loading,
                };
                self.look_up_now();
            }
            Ask::Pause(paused) => {
                if self.state.phase == Phase::Loading || self.under_way() {
                    self.state.paused = paused;
                    self.audio.set_paused(paused);
                }
            }
            Ask::Seek(to) => {
                if self.state.phase != Phase::Idle && to.is_finite() {
                    let end = self.state.duration.unwrap_or(f64::MAX);
                    self.state.position = to.min(end).max(0.0);
                    match self.state.phase {
                        Phase::Playing => self.audio.seek(self.state.position),
                        Phase::Ended => {
                            self.state.phase = Phase::Loading;
                            self.look_up_now();
                        }
                        // It plays from there once it plays.
                        _ => {}
                    }
                }
            }
        }
    }

    /// Playing, or about to play on from where it stopped.
    fn under_way(&self) -> bool {
        matches!(
            self.state.phase,
            Phase::Playing | Phase::Reconnecting | Phase::Waiting
        )
    }

    fn queue(&mut self) -> &mut Queue {
        Arc::make_mut(&mut self.state.queue)
    }

    /// Plays what the queue says now, if that is not what is playing.
    fn follow(&mut self) {
        let resume = std::mem::take(&mut self.queue().resume);
        let turn = self.state.queue.turn;
        if turn == self.turn {
            if resume && matches!(self.state.phase, Phase::Failed(_)) {
                self.take(Ask::Pause(false));
            } else if resume && self.state.paused {
                self.state.paused = false;
                self.audio.set_paused(false);
            }
            return;
        }
        self.turn = turn;
        self.tell();
        if let Some((_, old)) = self.telling.take() {
            old.abort();
        }
        self.halt();
        let queue = &self.state.queue;
        self.playing = queue
            .current()
            .map(|i| (i.song.clone(), queue.source().clone()));
        let song = self.state.queue.current().map(|i| i.song.id.clone());
        self.state = State {
            phase: song.as_ref().map_or(Phase::Idle, |_| Phase::Loading),
            paused: self.state.paused && !resume && song.is_some(),
            queue: self.state.queue.clone(),
            song,
            ..State::default()
        };
        self.look_up_now();
        self.ask_radio();
    }

    /// Finds the song's stream, with all its tries.
    fn look_up_now(&mut self) {
        self.retry = Retry::default();
        self.look_up(Step::Retry {
            after: Duration::ZERO,
            last: false,
        });
    }

    /// Finds the song's stream, once `step`'s wait is over.
    fn look_up(&mut self, step: Step) {
        let Some(id) = self.state.song.clone() else {
            return;
        };
        self.lookup += 1;
        let (n, streams, answers) = (self.lookup, self.streams.clone(), self.answers.clone());
        let online = self.online.clone();
        let ask = tokio::spawn(async move {
            match step {
                Step::Retry { after, .. } => tokio::time::sleep(after).await,
                Step::Wait => {
                    while !online() {
                        tokio::time::sleep(RECHECK).await;
                    }
                    tokio::time::sleep(BACK_ONLINE).await;
                }
                Step::GiveUp => return,
            }
            let found = streams.resolve(&id).await;
            if let Some(a) = answers.upgrade() {
                let _ = a.send(Ask::Found(n, found));
            }
        });
        if let Some(old) = self.looking.replace(ask) {
            old.abort();
        }
    }

    /// Asks for more songs when the queue nears its end, once at a time.
    fn ask_radio(&mut self) {
        let started = self.state.queue.started;
        if let Some((_, old)) = self.asking.take_if(|(n, _)| *n != started) {
            old.abort();
        }
        if self.asking.is_some() {
            return;
        }
        if let Some((seed, token)) = self.state.queue.wants_radio() {
            let (radio, answers) = (self.radio.clone(), self.answers.clone());
            let ask = tokio::spawn(async move {
                let songs = radio.songs(&seed, token.as_deref()).await;
                if let Some(a) = answers.upgrade() {
                    let _ = a.send(Ask::Radio(started, songs));
                }
            });
            self.asking = Some((started, ask));
        }
    }

    /// Looks up the song after this one, once this one is heard.
    fn prepare(&mut self) {
        let Some(next) = self.state.queue.follower().map(|i| &i.song.id) else {
            return;
        };
        if self.preparing.as_ref().is_some_and(|(id, _)| id == next) {
            return;
        }
        let (id, streams) = (next.clone(), self.streams.clone());
        // A failure here shows when the song is played, and asked for again.
        let ask = tokio::spawn(async move {
            let _ = streams.resolve(&id).await;
        });
        if let Some((_, old)) = self.preparing.replace((next.clone(), ask)) {
            old.abort();
        }
    }

    /// No sound, and no answer still on its way.
    fn halt(&mut self) {
        self.lookup += 1;
        if let Some(old) = self.looking.take() {
            old.abort();
        }
        self.audio.stop();
    }

    /// The sound stopped before the song's end, or never came: it is tried again from the same place, as long as [Retry]
    /// allows. `bad_link`: the link may be the reason, so it is not used again.
    fn dropped(&mut self, why: PlayError, bad_link: bool) {
        let step = self.retry.failed(self.state.position, (self.online)());
        // The last try has a new link too: the old one may have gone stale meanwhile.
        if let Some(id) = &self.state.song {
            let last = matches!(step, Step::Retry { last: true, .. });
            if bad_link || last {
                let refused = matches!(&why, PlayError::Audio(e) if e.starts_with(HTTP_ERROR));
                self.streams.forget(
                    id,
                    match refused {
                        true if last => Forget::RefusedAgain,
                        true => Forget::Refused,
                        false => Forget::Stale,
                    },
                );
            }
        }
        self.state.phase = match step {
            Step::Retry { .. } => Phase::Reconnecting,
            Step::Wait => Phase::Waiting,
            Step::GiveUp => Phase::Failed(why),
        };
        self.look_up(step);
    }

    fn look(&mut self) {
        while let Some(e) = self.audio.poll() {
            match (e, &self.state.phase) {
                (AudioEvent::Started, Phase::Loading | Phase::Reconnecting | Phase::Waiting) => {
                    self.state.phase = Phase::Playing;
                    // Its end may be the next event.
                    self.state.duration = self.audio.duration().or(self.state.duration);
                    // Sought while it was on its way.
                    if self.state.position != self.loaded_at {
                        self.audio.seek(self.state.position);
                    }
                }
                (
                    AudioEvent::Ended,
                    Phase::Loading | Phase::Playing | Phase::Reconnecting | Phase::Waiting,
                ) => {
                    if let Some(at) = self.audio.position() {
                        self.state.position = at;
                    }
                    // Without a length, not even the file's beginning arrived.
                    let left = self.state.duration.map(|d| d - self.state.position);
                    let on = self.state.position - self.loaded_at;
                    let shorter = self.loaded_at > 0.0 && on < 1.0;
                    let end = if shorter { SHORTER_BY } else { CUT_BEFORE_END };
                    if left.is_none_or(|left| left > end) {
                        let no = self.audio.refused();
                        let refused = no.is_some();
                        let why = no.unwrap_or_else(|| "the stream was cut".into());
                        self.dropped(PlayError::Audio(why), refused);
                        continue;
                    }
                    let song = |q: &Queue| q.current().map(|i| i.key);
                    let was = song(&self.state.queue);
                    if self.queue().ended() {
                        // Repeat One's same song again is not what a Next pressed meanwhile asked for.
                        if song(&self.state.queue) != was {
                            self.ended = Some(self.turn);
                        }
                        self.follow();
                        continue;
                    }
                    self.tell();
                    self.ask_radio();
                    self.state.phase = Phase::Ended;
                    if let Some(d) = self.state.duration {
                        self.state.position = d;
                    }
                }
                (
                    AudioEvent::Failed(why),
                    Phase::Loading | Phase::Playing | Phase::Reconnecting | Phase::Waiting,
                ) => self.dropped(PlayError::Audio(why), true),
                _ => {}
            }
        }
        if self.state.phase == Phase::Playing {
            self.state.duration = self.audio.duration().or(self.state.duration);
            if let Some(at) = self.audio.position() {
                self.state.position = at;
            }
            self.retry.playing(self.state.position);
            self.prepare();
        }
    }
}

/// A seek that has not begun to play by now is no longer believed.
const SEEK_LIMIT: Duration = Duration::from_secs(20);

/// Sound through libmpv, with no picture.
pub struct MpvAudio {
    mpv: Mpv,
    /// Between a load and mpv's word that it began: what arrives until then is about the file before.
    waiting: bool,
    /// Where it was last sent, until it plays from there: mpv still tells the old place meanwhile.
    sought: Option<(f64, Instant)>,
    /// The server's no since the last load.
    no: Option<String>,
}

impl MpvAudio {
    pub fn new(dll: &Path, options: &[(&str, &str)]) -> mpv::Result<MpvAudio> {
        let sound_only = [
            ("vid", "no"),
            ("vo", "null"),
            ("audio-display", "no"),
            // A connection that went silent; mpv's own limit is a minute.
            ("network-timeout", "15"),
        ];
        let mpv = Mpv::new(dll, &[sound_only.as_slice(), options].concat())?;
        mpv.log_from("error")?;
        Ok(MpvAudio {
            mpv,
            waiting: false,
            sought: None,
            no: None,
        })
    }

    fn number(&self, name: &str) -> Option<f64> {
        self.mpv.get(name)?.parse().ok()
    }
}

impl Audio for MpvAudio {
    fn load(&mut self, url: &str, from: f64) -> Result<(), String> {
        self.waiting = true;
        self.sought = None;
        self.no = None;
        // Nor may the start of the file before, still unread, pass for this one's.
        while self.mpv.wait(0.0).is_some() {}
        self.mpv
            .set("start", &format!("{from:.3}"))
            .map_err(|e| e.0)?;
        self.mpv.command(&["loadfile", url]).map_err(|e| e.0)
    }

    // These three fail only when nothing is loaded, and then there is nothing to change.
    fn set_paused(&mut self, paused: bool) {
        let _ = self.mpv.set("pause", if paused { "yes" } else { "no" });
    }

    fn seek(&mut self, seconds: f64) {
        self.sought = Some((seconds, Instant::now()));
        let _ = self
            .mpv
            .command(&["seek", &format!("{seconds:.3}"), "absolute"]);
    }

    fn stop(&mut self) {
        // The song may have ended just before.
        self.waiting = true;
        let _ = self.mpv.command(&["stop"]);
    }

    fn position(&self) -> Option<f64> {
        match self.sought {
            Some((to, when)) if when.elapsed() < SEEK_LIMIT => Some(to),
            _ => self.number("time-pos"),
        }
    }

    fn duration(&self) -> Option<f64> {
        self.number("duration")
    }

    fn poll(&mut self) -> Option<AudioEvent> {
        while let Some(e) = self.mpv.wait(0.0) {
            match e {
                Event::StartFile => self.waiting = false,
                _ if self.waiting => {}
                Event::PlaybackRestart => {
                    // An earlier seek's word may come after a later one was asked for.
                    let at = self.number("time-pos");
                    if let (Some((to, _)), Some(at)) = (self.sought, at)
                        && (to - at).abs() < 1.0
                    {
                        self.sought = None;
                    }
                    return Some(AudioEvent::Started);
                }
                Event::EndFile { reason, error } => match reason {
                    EndReason::Eof => return Some(AudioEvent::Ended),
                    EndReason::Error => {
                        return Some(AudioEvent::Failed(self.refused().unwrap_or(error)));
                    }
                    _ => {}
                },
                Event::Log { text, .. } => self.no = refusal(&text).or(self.no.take()),
                _ => {}
            }
        }
        None
    }

    /// mpv may log it just after it says that the file ended.
    fn refused(&mut self) -> Option<String> {
        while self.no.is_none()
            && let Some(e) = self.mpv.wait(0.05)
        {
            if let Event::Log { text, .. } = e {
                self.no = refusal(&text);
            }
        }
        self.no.take()
    }
}

/// Only this much of mpv's log is kept: other lines have the song's link in them.
fn refusal(log: &str) -> Option<String> {
    log.find(HTTP_ERROR).map(|at| log[at..].to_owned())
}

//! The player's engine: plays what the queue says on a thread of its own, so nothing the UI asks ever waits for
//! YouTube or mpv, and the music goes on when the window doesn't draw. A dropped stream's retry comes with S2.3.

use crate::player::mpv::{self, EndReason, Event, Mpv};
use crate::player::queue::Queue;
use crate::stream::{Resolve, Stream, StreamError};
use crate::ytm::YtError;
use crate::ytm::client::InnerTube;
use crate::ytm::model::{Page, Song};
use std::path::Path;
use std::pin::Pin;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio::task::JoinHandle;

/// How often the audio is asked where it is.
const TICK: Duration = Duration::from_millis(50);
/// Later than this into a song, Previous starts it again (Android's player has the same 3 s).
const PREVIOUS_RESTARTS: f64 = 3.0;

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
    /// Plays `url` from the start, instead of what played before.
    fn load(&mut self, url: &str) -> Result<(), String>;
    fn set_paused(&mut self, paused: bool);
    fn seek(&mut self, seconds: f64);
    fn stop(&mut self);
    fn position(&self) -> Option<f64>;
    fn duration(&self) -> Option<f64>;
    /// The next thing that happened to the last [Audio::load], if any.
    fn poll(&mut self) -> Option<AudioEvent>;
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
    Ended,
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
    pub queue: Arc<Queue>,
}

enum Ask {
    Edit(Box<dyn FnOnce(&mut Queue) + Send>),
    Previous,
    Pause(bool),
    Seek(f64),
    /// The radio's answer for the queue numbered `.0`.
    Radio(u64, Result<Page<Song>, YtError>),
    /// The answer to lookup number `.0`.
    Found(u64, Result<Stream, StreamError>),
}

/// The player. Dropping it stops the sound.
pub struct Engine {
    asks: Option<UnboundedSender<Ask>>,
    state: Arc<Mutex<State>>,
    thread: Option<std::thread::JoinHandle<()>>,
}

impl Engine {
    /// `audio` is made on the engine's thread; its error is returned here.
    pub fn start<A: Audio>(
        audio: impl FnOnce() -> Result<A, String> + Send + 'static,
        streams: Arc<dyn Resolve>,
        radio: Arc<dyn Radio>,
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
                    answers,
                    state: State::default(),
                    turn: 0,
                    lookup: 0,
                    looking: None,
                    preparing: None,
                    asking: None,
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
            state,
            thread: Some(thread),
        })
    }

    fn ask(&self, ask: Ask) {
        if let Some(asks) = &self.asks {
            // Fails only when the thread is gone, and then there is no sound to change.
            let _ = asks.send(ask);
        }
    }

    /// Changes the queue: `engine.edit(|q| q.play_next(songs))`. What is playing follows it.
    pub fn edit(&self, change: impl FnOnce(&mut Queue) + Send + 'static) {
        self.ask(Ask::Edit(Box::new(change)));
    }

    /// The Previous button: the song before, or this one again once it is under way or first.
    pub fn previous(&self) {
        self.ask(Ask::Previous);
    }

    /// Playing again after the queue has ended starts it from its first song.
    pub fn set_paused(&self, paused: bool) {
        self.ask(Ask::Pause(paused));
    }

    pub fn seek(&self, seconds: f64) {
        self.ask(Ask::Seek(seconds));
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
    answers: tokio::sync::mpsc::WeakUnboundedSender<Ask>,
    state: State,
    /// The queue's turn that is playing.
    turn: u64,
    /// The newest lookup's number: an older one's answer is late, and dropped.
    lookup: u64,
    looking: Option<JoinHandle<()>>,
    /// The song looked up ahead, to be played next.
    preparing: Option<(String, JoinHandle<()>)>,
    /// The radio's answer on its way, and the number of the queue it is for.
    asking: Option<(u64, JoinHandle<()>)>,
}

impl<A: Audio> Running<A> {
    async fn run(mut self, mut inbox: UnboundedReceiver<Ask>, shared: &Mutex<State>) {
        let mut tick = tokio::time::interval(TICK);
        tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        loop {
            tokio::select! {
                ask = inbox.recv() => match ask {
                    Some(ask) => self.take(ask),
                    None => break,
                },
                _ = tick.tick() => self.look(),
            }
            *shared.lock().unwrap_or_else(PoisonError::into_inner) = self.state.clone();
        }
        self.audio.stop();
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
                    if let Err(e) = self.audio.load(&s.url) {
                        self.fail(e);
                    }
                }
                Err(e) => self.state.phase = Phase::Failed(PlayError::Stream(e)),
            },
            Ask::Found(..) => {}
            Ask::Pause(false) if self.state.phase == Phase::Ended => {
                self.queue().from_the_top();
                self.follow();
            }
            Ask::Pause(paused) => {
                if matches!(self.state.phase, Phase::Loading | Phase::Playing) {
                    self.state.paused = paused;
                    self.audio.set_paused(paused);
                }
            }
            Ask::Seek(to) => {
                if self.state.phase == Phase::Playing && to.is_finite() {
                    let end = self.state.duration.unwrap_or(f64::MAX);
                    let to = to.min(end).max(0.0);
                    self.audio.seek(to);
                    self.state.position = to;
                }
            }
        }
    }

    fn queue(&mut self) -> &mut Queue {
        Arc::make_mut(&mut self.state.queue)
    }

    /// Plays what the queue says now, if that is not what is playing.
    fn follow(&mut self) {
        let resume = std::mem::take(&mut self.queue().resume);
        let turn = self.state.queue.turn;
        if turn == self.turn {
            if resume && self.state.paused {
                self.state.paused = false;
                self.audio.set_paused(false);
            }
            return;
        }
        self.turn = turn;
        self.halt();
        let song = self.state.queue.current().map(|i| i.song.id.clone());
        self.state = State {
            phase: song.as_ref().map_or(Phase::Idle, |_| Phase::Loading),
            paused: self.state.paused && !resume && song.is_some(),
            queue: self.state.queue.clone(),
            song,
            ..State::default()
        };
        if let Some(id) = self.state.song.clone() {
            let (n, streams, answers) = (self.lookup, self.streams.clone(), self.answers.clone());
            self.looking = Some(tokio::spawn(async move {
                let found = streams.resolve(&id).await;
                if let Some(a) = answers.upgrade() {
                    let _ = a.send(Ask::Found(n, found));
                }
            }));
        }
        self.ask_radio();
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
        let Some(next) = self.state.queue.coming().map(|i| &i.song.id) else {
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

    fn fail(&mut self, why: String) {
        // The link may be the reason, so it is not used again.
        if let Some(id) = &self.state.song {
            self.streams.forget(id);
        }
        self.state.phase = Phase::Failed(PlayError::Audio(why));
    }

    fn look(&mut self) {
        while let Some(e) = self.audio.poll() {
            match (e, &self.state.phase) {
                (AudioEvent::Started, Phase::Loading) => self.state.phase = Phase::Playing,
                (AudioEvent::Ended, Phase::Loading | Phase::Playing) => {
                    if self.queue().ended() {
                        self.follow();
                        continue;
                    }
                    self.ask_radio();
                    self.state.phase = Phase::Ended;
                    if let Some(d) = self.state.duration {
                        self.state.position = d;
                    }
                }
                (AudioEvent::Failed(why), Phase::Loading | Phase::Playing) => self.fail(why),
                _ => {}
            }
        }
        if self.state.phase == Phase::Playing {
            self.state.duration = self.audio.duration().or(self.state.duration);
            if let Some(at) = self.audio.position() {
                self.state.position = at;
            }
            self.prepare();
        }
    }
}

/// Sound through libmpv, with no picture.
pub struct MpvAudio {
    mpv: Mpv,
    /// Between a load and mpv's word that it began: what arrives until then is about the file before.
    waiting: bool,
}

impl MpvAudio {
    pub fn new(dll: &Path, options: &[(&str, &str)]) -> mpv::Result<MpvAudio> {
        let sound_only = [("vid", "no"), ("vo", "null"), ("audio-display", "no")];
        Ok(MpvAudio {
            mpv: Mpv::new(dll, &[sound_only.as_slice(), options].concat())?,
            waiting: false,
        })
    }

    fn number(&self, name: &str) -> Option<f64> {
        self.mpv.get(name)?.parse().ok()
    }
}

impl Audio for MpvAudio {
    fn load(&mut self, url: &str) -> Result<(), String> {
        self.waiting = true;
        self.mpv.command(&["loadfile", url]).map_err(|e| e.0)
    }

    // These three fail only when nothing is loaded, and then there is nothing to change.
    fn set_paused(&mut self, paused: bool) {
        let _ = self.mpv.set("pause", if paused { "yes" } else { "no" });
    }

    fn seek(&mut self, seconds: f64) {
        let _ = self
            .mpv
            .command(&["seek", &format!("{seconds:.3}"), "absolute"]);
    }

    fn stop(&mut self) {
        let _ = self.mpv.command(&["stop"]);
    }

    fn position(&self) -> Option<f64> {
        self.number("time-pos")
    }

    fn duration(&self) -> Option<f64> {
        self.number("duration")
    }

    fn poll(&mut self) -> Option<AudioEvent> {
        while let Some(e) = self.mpv.wait(0.0) {
            match e {
                Event::StartFile => self.waiting = false,
                _ if self.waiting => {}
                Event::PlaybackRestart => return Some(AudioEvent::Started),
                Event::EndFile { reason, error } => match reason {
                    EndReason::Eof => return Some(AudioEvent::Ended),
                    EndReason::Error => return Some(AudioEvent::Failed(error)),
                    _ => {}
                },
                _ => {}
            }
        }
        None
    }
}

//! The player's engine: plays one song at a time on a thread of its own, so nothing the UI asks ever waits for
//! YouTube or mpv. The queue (S2.2) says what comes next, and a dropped stream's retry comes with S2.3.

use crate::player::mpv::{self, EndReason, Event, Mpv};
use crate::stream::{Resolve, Stream, StreamError};
use std::path::Path;
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;
use tokio::sync::mpsc::{UnboundedReceiver, UnboundedSender, unbounded_channel};
use tokio::task::JoinHandle;

/// How often the audio is asked where it is.
const TICK: Duration = Duration::from_millis(50);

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
}

enum Ask {
    Play(String),
    Prepare(String),
    Pause(bool),
    Seek(f64),
    Stop,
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
                    answers,
                    state: State::default(),
                    lookup: 0,
                    looking: None,
                    preparing: None,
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

    pub fn play(&self, id: &str) {
        self.ask(Ask::Play(id.to_owned()));
    }

    /// Finds the next song's stream ahead of time.
    pub fn prepare(&self, id: &str) {
        self.ask(Ask::Prepare(id.to_owned()));
    }

    pub fn set_paused(&self, paused: bool) {
        self.ask(Ask::Pause(paused));
    }

    pub fn seek(&self, seconds: f64) {
        self.ask(Ask::Seek(seconds));
    }

    pub fn stop(&self) {
        self.ask(Ask::Stop);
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
    answers: tokio::sync::mpsc::WeakUnboundedSender<Ask>,
    state: State,
    /// The newest lookup's number: an older one's answer is late, and dropped.
    lookup: u64,
    looking: Option<JoinHandle<()>>,
    preparing: Option<JoinHandle<()>>,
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
            let mut out = shared.lock().unwrap_or_else(PoisonError::into_inner);
            if *out != self.state {
                *out = self.state.clone();
            }
        }
        self.audio.stop();
    }

    fn take(&mut self, ask: Ask) {
        match ask {
            Ask::Play(id) => {
                self.halt();
                self.state = State {
                    song: Some(id.clone()),
                    phase: Phase::Loading,
                    ..State::default()
                };
                let (n, streams, answers) =
                    (self.lookup, self.streams.clone(), self.answers.clone());
                self.looking = Some(tokio::spawn(async move {
                    let found = streams.resolve(&id).await;
                    if let Some(a) = answers.upgrade() {
                        let _ = a.send(Ask::Found(n, found));
                    }
                }));
            }
            Ask::Prepare(id) => {
                if let Some(old) = self.preparing.take() {
                    old.abort();
                }
                let streams = self.streams.clone();
                // A failure here shows when the song is played, and asked for again.
                self.preparing = Some(tokio::spawn(async move {
                    let _ = streams.resolve(&id).await;
                }));
            }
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
            Ask::Stop => {
                self.halt();
                self.state = State::default();
            }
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

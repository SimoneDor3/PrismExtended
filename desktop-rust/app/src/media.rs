//! Prism in Windows' media overlay, on the lock screen, and on the keyboards' and headsets' media keys: Windows sends
//! those to the current media session, so they work whichever app has focus. A port of upstream's Windows app
//! (`MediaSessionSync.kt`, `WindowsMedia.kt`, `Smtc.kt`). What Windows is told is worked out in [Told], without Windows.

use crate::player::Ask;
use prism_core::player::engine::{self, Phase};
use prism_core::sync::merge::from_peer_thumbnail;
use prism_core::ytm::model::{Song, hi_res};

/// How often the timeline is told again while playing: Windows moves the bar on by itself between.
const TIMELINE_EVERY_MS: u64 = 5_000;
/// A position this far from where the last one would have got to is a seek. Seconds.
const SEEK: f64 = 1.5;
/// The cover's side in pixels (`thumbnailFor`).
const COVER: u32 = 544;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Status {
    Stopped,
    Playing,
    Paused,
}

/// Seconds.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Timeline {
    pub position: f64,
    pub duration: f64,
}

/// What changed for Windows since the last look; `None` is as before.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct News {
    /// `Some(None)`: nothing plays any more.
    pub song: Option<Option<Song>>,
    pub status: Option<Status>,
    pub timeline: Option<Timeline>,
}

/// What Windows was last told (`MediaSessionSync`).
#[derive(Default)]
pub struct Told {
    song: Option<Song>,
    status: Option<Status>,
    /// And when, in ms.
    timeline: Option<(Timeline, u64)>,
}

impl Told {
    /// What Windows must hear about `now`, at `at` ms.
    pub fn news(&mut self, now: &engine::State, at: u64) -> News {
        let mut news = News::default();
        let song = now.queue.current().map(|i| &i.song);
        // The first look always tells the song: [Told::status] is empty only then.
        if self.status.is_none() || self.song.as_ref() != song {
            self.song = song.cloned();
            news.song = Some(self.song.clone());
        }
        let status = match song {
            None => Status::Stopped,
            // Loading and reconnecting too, as Prism's own button: a media key then pauses.
            Some(_) if now.is_playing() => Status::Playing,
            Some(_) => Status::Paused,
        };
        if self.status != Some(status) {
            self.status = Some(status);
            news.status = Some(status);
        }
        if song.is_none() {
            self.timeline = None;
            return news;
        }
        let duration = now.length().unwrap_or(0.0);
        let most = if duration > 0.0 { duration } else { f64::MAX };
        let line = Timeline {
            position: now.position.clamp(0.0, most),
            duration,
        };
        let moved = self.timeline.is_none_or(|(last, then)| {
            let since = at.saturating_sub(then);
            let playing = status == Status::Playing;
            let on = if playing { since as f64 / 1000.0 } else { 0.0 };
            line.duration != last.duration
                || (line.position - last.position - on).abs() > SEEK
                || playing && since >= TIMELINE_EVERY_MS
        });
        if news.song.is_some() || news.status.is_some() || moved {
            self.timeline = Some((line, at));
            news.timeline = Some(line);
        }
        news
    }
}

/// The song's cover for the overlay: large, and only from YouTube's picture hosts, as Windows fetches it by itself.
pub fn cover(song: &Song) -> Option<String> {
    from_peer_thumbnail(&hi_res(song.thumbnail.as_deref()?, COVER))
}

/// A media key, or a press in the overlay.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Press {
    Play,
    Pause,
    Stop,
    Next,
    Previous,
    /// Seconds.
    Seek(f64),
}

/// What a press asks of the player (`onMediaButton`).
pub fn asks(press: Press, now: &engine::State) -> Vec<Ask> {
    if now.queue.current().is_none() {
        return Vec::new();
    }
    match press {
        Press::Play => vec![Ask::Pause(false)],
        Press::Pause => vec![Ask::Pause(true)],
        // A seek after the queue's end would start its last song again.
        Press::Stop if now.phase == Phase::Ended => Vec::new(),
        // The pause last: it holds also when the song ends meanwhile, and the seek starts it again.
        Press::Stop => vec![Ask::Seek(0.0), Ask::Pause(true)],
        // As the player's own button: nothing without a song to go on to.
        Press::Next if now.queue.coming().is_none() => Vec::new(),
        Press::Next => vec![Ask::Next],
        Press::Previous => vec![Ask::Previous],
        Press::Seek(to) => vec![Ask::Seek(to)],
    }
}

#[cfg(windows)]
pub use overlay::start;

#[cfg(windows)]
mod overlay {
    use super::{News, Press, Status, Timeline, Told, asks, cover};
    use crate::Port;
    use crate::run::{POLL, SETTLES, Services};
    use prism_core::ytm::model::Song;
    use rune::WindowHandle;
    use rune::raw_window_handle::RawWindowHandle;
    use std::sync::Arc;
    use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender, channel};
    use std::time::Instant;
    use windows::Foundation::{TimeSpan, TypedEventHandler, Uri};
    use windows::Media::{
        MediaPlaybackStatus, MediaPlaybackType, PlaybackPositionChangeRequestedEventArgs as Moved,
        SystemMediaTransportControls as Controls, SystemMediaTransportControlsButton as Button,
        SystemMediaTransportControlsButtonPressedEventArgs as Pressed,
        SystemMediaTransportControlsTimelineProperties as Line,
    };
    use windows::Storage::Streams::RandomAccessStreamReference;
    use windows::Win32::Foundation::HWND;
    use windows::Win32::System::WinRT::ISystemMediaTransportControlsInterop;
    use windows::core::{HSTRING, Ref, Result, factory};

    /// A second, in Windows' time spans.
    const TICKS: f64 = 10_000_000.0;

    enum Wake {
        /// Prism's window is made, or made anew; Windows ties the overlay to it.
        Window(isize),
        Pressed,
    }

    /// Tells Windows what plays, for as long as Prism runs, on a thread of its own: Windows may take its time. Gives
    /// what Rune calls with the window. Without the overlay Prism plays on; what is missing is printed.
    pub fn start(services: Arc<Services>) -> impl FnMut(&WindowHandle) {
        let (wake, woken) = channel();
        let pressed = wake.clone();
        std::thread::spawn(move || run(&services, &pressed, &woken));
        move |window| {
            let _ = window.with_raw_handle(|handle| {
                if let RawWindowHandle::Win32(w) = handle.as_raw() {
                    let _ = wake.send(Wake::Window(w.hwnd.get()));
                }
            });
        }
    }

    fn run(services: &Arc<Services>, pressed: &Sender<Wake>, woken: &Receiver<Wake>) {
        let (mut told, start, mut failed) = (Told::default(), Instant::now(), false);
        let mut controls = None;
        loop {
            match woken.recv_timeout(POLL) {
                Ok(Wake::Window(window)) => {
                    told = Told::default();
                    controls = connect(window, services, pressed)
                        .inspect_err(|e| {
                            eprintln!(
                                "Prism: the media keys and Windows' media overlay don't work: {e}"
                            );
                        })
                        .ok();
                }
                // Told at once: the play/pause key means what Windows last heard.
                Ok(Wake::Pressed) => std::thread::sleep(SETTLES),
                Err(RecvTimeoutError::Timeout) => {}
                Err(RecvTimeoutError::Disconnected) => return,
            }
            let Some(controls) = &controls else {
                continue;
            };
            let news = told.news(&services.player_state(), start.elapsed().as_millis() as u64);
            if let Err(e) = tell(controls, &news) {
                // Everything is told again at the next look.
                told = Told::default();
                if !std::mem::replace(&mut failed, true) {
                    eprintln!("Prism: Windows' media overlay could not be updated: {e}");
                }
            }
        }
    }

    fn connect(
        window: isize,
        services: &Arc<Services>,
        pressed: &Sender<Wake>,
    ) -> Result<Controls> {
        let interop = factory::<Controls, ISystemMediaTransportControlsInterop>()?;
        // SAFETY: Prism's own window; one closed meanwhile makes the call fail, nothing more.
        let controls: Controls = unsafe { interop.GetForWindow(HWND(window as _))? };
        controls.SetIsPlayEnabled(true)?;
        controls.SetIsPauseEnabled(true)?;
        controls.SetIsStopEnabled(true)?;
        controls.SetIsNextEnabled(true)?;
        controls.SetIsPreviousEnabled(true)?;
        // Windows calls these on its own threads, and the player's calls never wait.
        let (to, wake) = (services.clone(), pressed.clone());
        controls.ButtonPressed(&TypedEventHandler::new(move |_, args: Ref<Pressed>| {
            let pressed = match args.ok()?.Button()? {
                Button::Play => Press::Play,
                Button::Pause => Press::Pause,
                Button::Stop => Press::Stop,
                Button::Next => Press::Next,
                Button::Previous => Press::Previous,
                _ => return Ok(()),
            };
            press(&to, &wake, pressed);
            Ok(())
        }))?;
        let (to, wake) = (services.clone(), pressed.clone());
        controls.PlaybackPositionChangeRequested(&TypedEventHandler::new(
            move |_, args: Ref<Moved>| {
                let at = args.ok()?.RequestedPlaybackPosition()?.Duration;
                press(&to, &wake, Press::Seek(at as f64 / TICKS));
                Ok(())
            },
        ))?;
        controls.SetIsEnabled(true)?;
        Ok(controls)
    }

    fn press(services: &Services, wake: &Sender<Wake>, press: Press) {
        for ask in asks(press, &services.player_state()) {
            services.play(ask);
        }
        let _ = wake.send(Wake::Pressed);
    }

    fn tell(controls: &Controls, news: &News) -> Result<()> {
        if let Some(song) = &news.song {
            show(controls, song.as_ref())?;
        }
        if let Some(status) = news.status {
            controls.SetPlaybackStatus(match status {
                Status::Stopped => MediaPlaybackStatus::Stopped,
                Status::Playing => MediaPlaybackStatus::Playing,
                Status::Paused => MediaPlaybackStatus::Paused,
            })?;
        }
        if let Some(Timeline { position, duration }) = news.timeline {
            let span = |seconds: f64| TimeSpan {
                Duration: (seconds * TICKS) as i64,
            };
            let line = Line::new()?;
            line.SetEndTime(span(duration))?;
            line.SetMaxSeekTime(span(duration))?;
            line.SetPosition(span(position))?;
            controls.UpdateTimelineProperties(&line)?;
        }
        Ok(())
    }

    fn show(controls: &Controls, song: Option<&Song>) -> Result<()> {
        let display = controls.DisplayUpdater()?;
        // Nothing of the song before stays, its cover neither.
        display.ClearAll()?;
        if let Some(song) = song {
            display.SetType(MediaPlaybackType::Music)?;
            let music = display.MusicProperties()?;
            let artist = HSTRING::from(song.artist_text());
            music.SetTitle(&HSTRING::from(&song.title))?;
            music.SetArtist(&artist)?;
            music.SetAlbumArtist(&artist)?;
            if let Some(album) = &song.album {
                music.SetAlbumTitle(&HSTRING::from(&album.title))?;
            }
            if let Some(url) = cover(song) {
                // Without its cover the song is still told.
                let _ = Uri::CreateUri(&HSTRING::from(url))
                    .and_then(|from| RandomAccessStreamReference::CreateFromUri(&from))
                    .and_then(|picture| display.SetThumbnail(&picture));
            }
        }
        display.Update()
    }
}

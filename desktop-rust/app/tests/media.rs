//! F-005 AC-008: what Windows' media overlay is told, and what its keys ask of the player (`prism_desktop::media`).
//! The cases of upstream's `MediaSessionTest.kt`, and the PC player's own states.

use prism_core::player::engine::{self, Phase, PlayError};
use prism_core::player::queue::{Queue, Source};
use prism_desktop::fixtures::{playing, songs};
use prism_desktop::media::{News, Press, Status, Timeline, Told, asks, cover};
use prism_desktop::player::Ask;
use std::sync::Arc;

fn at(position: f64) -> engine::State {
    engine::State {
        position,
        ..playing()
    }
}

/// Windows already knows [playing] at 0 s, told at 0 ms.
fn told() -> Told {
    let mut t = Told::default();
    t.news(&at(0.0), 0);
    t
}

fn line(position: f64) -> Option<Timeline> {
    let duration = 261.0;
    Some(Timeline { position, duration })
}

fn only_line(position: f64) -> News {
    News {
        timeline: line(position),
        ..News::default()
    }
}

#[test]
fn f005_ac008_the_first_song_is_told_whole() {
    let news = Told::default().news(&at(0.0), 0);
    assert_eq!(news.song, Some(Some(songs()[0].clone())));
    assert_eq!(news.status, Some(Status::Playing));
    assert_eq!(news.timeline, line(0.0));
}

#[test]
fn f005_ac008_the_position_is_told_every_five_seconds() {
    let mut t = told();
    for ms in (200..5_000).step_by(200) {
        let news = t.news(&at(ms as f64 / 1000.0), ms);
        assert_eq!(news, News::default(), "at {ms} ms");
    }
    assert_eq!(t.news(&at(5.0), 5_000), only_line(5.0));
}

#[test]
fn f005_ac008_a_seek_is_told_at_once_playing_or_paused() {
    let mut t = told();
    assert_eq!(t.news(&at(90.0), 1_000), only_line(90.0));
    let paused = |position| engine::State {
        paused: true,
        ..at(position)
    };
    let news = t.news(&paused(90.5), 1_500);
    assert_eq!(news.status, Some(Status::Paused));
    assert_eq!(news.timeline, line(90.5));
    assert_eq!(t.news(&paused(90.5), 60_000), News::default());
    assert_eq!(t.news(&paused(10.0), 61_000), only_line(10.0));
}

#[test]
fn f005_ac008_another_song_and_the_queues_end_are_told_once() {
    let mut t = told();
    let mut next = at(0.0);
    Arc::make_mut(&mut next.queue).next();
    let news = t.news(&next, 100);
    assert_eq!(news.song, Some(Some(songs()[1].clone())));
    assert_eq!((news.status, news.timeline), (None, line(0.0)));

    let empty = engine::State::default();
    let news = t.news(&empty, 200);
    assert_eq!(
        (news.song, news.status),
        (Some(None), Some(Status::Stopped))
    );
    assert_eq!(news.timeline, None);
    assert_eq!(t.news(&empty, 300), News::default());
}

#[test]
fn f005_ac008_nothing_playing_yet_clears_the_overlay_once() {
    let mut t = Told::default();
    let news = t.news(&engine::State::default(), 0);
    assert_eq!(
        (news.song, news.status),
        (Some(None), Some(Status::Stopped))
    );
    assert_eq!(t.news(&engine::State::default(), 200), News::default());
}

#[test]
fn f005_ac008_the_status_is_what_prisms_own_button_shows() {
    let status = |phase, paused| {
        let now = engine::State {
            phase,
            paused,
            ..playing()
        };
        Told::default().news(&now, 0).status.unwrap()
    };
    for phase in [
        Phase::Loading,
        Phase::Playing,
        Phase::Reconnecting,
        Phase::Waiting,
    ] {
        assert_eq!(status(phase.clone(), false), Status::Playing, "{phase:?}");
        assert_eq!(status(phase.clone(), true), Status::Paused, "{phase:?}");
    }
    // Play goes on from these.
    let failed = Phase::Failed(PlayError::Audio("no".into()));
    assert_eq!(status(failed, false), Status::Paused);
    assert_eq!(status(Phase::Ended, false), Status::Paused);
}

#[test]
fn f005_ac008_a_song_of_unknown_length_has_a_position() {
    let mut now = at(12.0);
    now.duration = None;
    let mut queue = Queue::default();
    let mut song = songs()[0].clone();
    song.duration_sec = 0;
    let source: Source = now.queue.source().clone();
    queue.start(vec![song], 0, source, false);
    now.queue = Arc::new(queue);
    let told = Told::default().news(&now, 0).timeline;
    let expected = Timeline {
        position: 12.0,
        duration: 0.0,
    };
    assert_eq!(told, Some(expected));
}

#[test]
fn f005_ac008_the_cover_is_large_and_from_youtubes_hosts_only() {
    let of = |url: Option<&str>| {
        let mut song = songs()[0].clone();
        song.thumbnail = url.map(String::from);
        cover(&song)
    };
    assert_eq!(
        of(Some("https://lh3.googleusercontent.com/abc=w60-h60-l90-rj")).as_deref(),
        Some("https://lh3.googleusercontent.com/abc=w544-h544-l90-rj")
    );
    assert_eq!(of(None), None);
    assert_eq!(of(Some("file:///C:/cover.jpg")), None);
    assert_eq!(of(Some("http://lh3.googleusercontent.com/abc")), None);
    assert_eq!(of(Some("https://192.168.1.1/cover.jpg")), None);
}

#[test]
fn f005_ac008_the_keys_ask_the_player() {
    let now = playing();
    assert_eq!(asks(Press::Play, &now), [Ask::Pause(false)]);
    assert_eq!(asks(Press::Pause, &now), [Ask::Pause(true)]);
    assert_eq!(asks(Press::Next, &now), [Ask::Next]);
    assert_eq!(asks(Press::Previous, &now), [Ask::Previous]);
    assert_eq!(asks(Press::Seek(60.0), &now), [Ask::Seek(60.0)]);
    assert_eq!(asks(Press::Stop, &now), [Ask::Seek(0.0), Ask::Pause(true)]);
}

#[test]
fn f005_ac008_a_key_with_nothing_to_do_does_nothing() {
    let empty = engine::State::default();
    for press in [
        Press::Play,
        Press::Pause,
        Press::Stop,
        Press::Next,
        Press::Previous,
        Press::Seek(9.0),
    ] {
        assert_eq!(asks(press, &empty), [], "{press:?}");
    }
    // Stop once the queue has ended: a seek would start the last song again.
    let mut ended = playing();
    ended.phase = Phase::Ended;
    assert_eq!(asks(Press::Stop, &ended), []);
    // Next on the last song.
    let mut last = playing();
    let queue = Arc::make_mut(&mut last.queue);
    while queue.coming().is_some() {
        queue.next();
    }
    assert_eq!(asks(Press::Next, &last), []);
}

//! The render and state tests' hook: each render name's state, built with a [FakePort] and fixed values.

use crate::screens::first_sync::{Phase, SyncView};
use crate::screens::pair::{PairStatus, PairView};
use crate::shell::Dest;
use crate::{Opened, Port, Screen, State};
use std::sync::{Arc, Mutex};

/// Records what the UI asks of the core.
pub struct FakePort {
    pub calls: Mutex<Vec<&'static str>>,
    pub opened: Opened,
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
}

pub const PC: &str = "LIVING-ROOM-PC";
pub const PHONE: &str = "Pixel 9";
pub const ACCOUNT: &str = "Alex";
pub const CODE: &str = "185557";
pub const NEW_CODE: &str = "730214";
pub const LINK: &str = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=185557&s=1";
const NEW_LINK: &str = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=730214&s=1";

/// The fixed clock of every fixture state.
const NOW: u64 = 100_000;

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
];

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
        _ => return None,
    };
    let port = Arc::new(FakePort {
        calls: Mutex::new(Vec::new()),
        opened: Opened {
            code: CODE.into(),
            link: Some(LINK.into()),
        },
    });
    let mut s = State::new(port, PC, screen);
    s.now_ms = NOW;
    Some(s)
}

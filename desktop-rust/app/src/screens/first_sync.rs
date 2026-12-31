//! First sync (design/first-sync.md, mockup j01-first-run.html#sync), the simple version of D-042: three rows with
//! no counts, a state waiting for the phone, and Dropped with Go to Home only. The full design returns in M6.

use crate::shell::spinner;
use crate::theme::{Scheme, Srgb, ToRune, TypeRole, type_style};
use crate::{Avatar, Screen, State};
use rune::tok::TextStyle;
use rune::{El, Pixels, col, el, row, text};
use std::time::Duration;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Part {
    Account,
    LooksAndSettings,
    Home,
    Library,
    History,
    Podcasts,
    Downloads,
}

impl Part {
    fn label(self) -> &'static str {
        match self {
            Part::Account => "Your account",
            Part::LooksAndSettings => "Looks and settings",
            Part::Home => "Home",
            Part::Library => "Library and playlists",
            Part::History => "Listening history",
            Part::Podcasts => "Podcasts",
            Part::Downloads => "Downloads list",
        }
    }

    fn key(self) -> &'static str {
        match self {
            Part::Account => "part-account",
            Part::LooksAndSettings => "part-looks",
            Part::Home => "part-home",
            Part::Library => "part-library",
            Part::History => "part-history",
            Part::Podcasts => "part-podcasts",
            Part::Downloads => "part-downloads",
        }
    }
}

/// The parts drawn (D-042).
pub const SHOWN: &[Part] = &[Part::Account, Part::Library, Part::History];
/// What one bring fills.
pub const CARRIED: &[Part] = &[Part::Library, Part::History];
/// Go to Home shows once each of these that is shown is done (first-sync.md).
pub const GO_HOME_NEEDS: &[Part] = &[Part::Account, Part::LooksAndSettings, Part::Home];

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mark {
    Waiting,
    Bringing,
    Done,
    Failed,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Phase {
    WaitingForPhone,
    Bringing,
    Done { since_ms: u64 },
    Dropped,
    PhoneIsNew,
}

#[derive(Debug, Clone, PartialEq)]
pub struct SyncView {
    pub phone: String,
    pub account: String,
    pub initial: Option<char>,
    pub avatar: Option<Avatar>,
    pub phase: Phase,
}

/// Done shows this long, then Home (Kotlin's `bringEnded`).
pub const HOME_AFTER: Duration = Duration::from_secs(6);

impl SyncView {
    pub fn mark(&self, p: Part) -> Mark {
        if p == Part::Account {
            return Mark::Done;
        }
        if !CARRIED.contains(&p) {
            return Mark::Waiting;
        }
        match self.phase {
            Phase::WaitingForPhone => Mark::Waiting,
            Phase::Bringing => Mark::Bringing,
            Phase::Done { .. } | Phase::PhoneIsNew => Mark::Done,
            Phase::Dropped => Mark::Failed,
        }
    }

    fn go_home(&self) -> bool {
        !matches!(self.phase, Phase::Done { .. })
            && GO_HOME_NEEDS
                .iter()
                .filter(|p| SHOWN.contains(p))
                .all(|p| self.mark(*p) == Mark::Done)
    }
}

/// The avatar's circle when there is no picture (the mockup's `.ava`).
const AVATAR_FILL: u32 = 0xFF1E8E6E;

fn avatar(v: &SyncView) -> El {
    let label = if v.account.is_empty() {
        Part::Account.label().into()
    } else {
        v.account.clone()
    };
    avatar_circle("sync-avatar", label, v.avatar.as_ref(), v.initial)
}

/// The account's picture, or its letter.
pub(crate) fn avatar_circle(
    key: &'static str,
    label: String,
    picture: Option<&Avatar>,
    initial: Option<char>,
) -> El {
    let circle = el()
        .key(key)
        .role("image")
        .label(label)
        .size(52.0, 52.0)
        .radius(26.0);
    match picture {
        Some(a) => circle.pixels(&Pixels::from_rgba(a.side, a.side, a.rgba.to_vec())),
        None => circle
            .center()
            .fill(Srgb::from_argb(AVATAR_FILL).to_rune())
            .color(rune::Color::WHITE)
            .child(
                text(initial.map(String::from).unwrap_or_default())
                    .font(TextStyle::new(22.0, 500.0)),
            ),
    }
}

fn part_row(v: &SyncView, p: Part, scheme: &Scheme) -> El {
    let m = v.mark(p);
    let said = match m {
        Mark::Waiting => "waiting",
        Mark::Bringing => "bringing",
        Mark::Done => "done",
        Mark::Failed => "didn't arrive",
    };
    // The row's name says it all: the glyph and the label are drawn, not read.
    let glyph = match m {
        Mark::Bringing => spinner(format!("{}-spinner", p.key()), 14.0),
        _ => text(match m {
            Mark::Waiting => "○",
            Mark::Done => "✓",
            _ => "!",
        })
        .color(if m == Mark::Waiting {
            scheme.ink3(0).to_rune()
        } else {
            scheme.on_background.to_rune()
        }),
    };
    let mut label = text(p.label()).a11y_hidden();
    if m == Mark::Waiting {
        label = label.color(scheme.ink2(0).to_rune());
    }
    row()
        .key(p.key())
        .label(format!("{}: {said}", p.label()))
        .items_center()
        .gap(14.0)
        .py(12.0)
        .border_sides([0.0, 0.0, 1.0, 0.0], scheme.hairline(0).to_rune())
        .font(TextStyle {
            line_height: 22.0,
            ..TextStyle::new(16.0, 400.0)
        })
        .child(row().w(24.0).justify_center().a11y_hidden().child(glyph))
        .child(label)
}

fn go_home(primary: bool, scheme: &Scheme) -> El {
    let b = row()
        .key("go-home")
        .role("button")
        .focusable(true)
        .default_button()
        .px(28.0)
        .py(14.0)
        .radius(999.0)
        .child(text("Go to Home").font(TextStyle {
            line_height: 20.0,
            tracking: 0.15,
            ..TextStyle::new(15.0, 500.0)
        }))
        .on_press(|s: &mut State| s.screen = Screen::Home(crate::shell::Dest::Home));
    if primary {
        b.fill(scheme.primary.to_rune())
            .color(scheme.on_primary.to_rune())
    } else {
        b.opacity(0.8)
    }
}

fn note(said: String, scheme: &Scheme) -> El {
    text(said)
        .key("sync-note")
        .wrap()
        .font(TextStyle {
            line_height: 22.0,
            ..TextStyle::new(15.0, 400.0)
        })
        .color(scheme.ink2(0).to_rune())
}

/// The note while the phone has not started bringing. D-042 names the state, not its words.
// ponytail: wording to be confirmed by the owner (builder's report, S1.5).
const WAITING_NOTE: &str = "Say yes on your phone to bring your library and history.";

fn title(phase: Phase) -> &'static str {
    match phase {
        Phase::Done { .. } => "You're all set",
        Phase::Dropped => "The connection dropped",
        Phase::PhoneIsNew => "Your phone's Prism is new too",
        Phase::WaitingForPhone | Phase::Bringing => "Bringing your Prism",
    }
}

const TAKING_YOU_HOME: &str = "Taking you to Home…";

/// What a screen reader is told when [phase] shows: its heading, and on Done the hop to Home.
pub fn said(phase: Phase) -> String {
    match phase {
        Phase::Done { .. } => format!("{} {TAKING_YOU_HOME}", title(phase)),
        _ => title(phase).into(),
    }
}

pub fn view(v: &SyncView, scheme: &Scheme) -> El {
    let title = title(v.phase);
    let from = if v.account.is_empty() {
        format!("from {}", v.phone)
    } else {
        format!("from {} · {}", v.phone, v.account)
    };
    let who = row()
        .items_center()
        .gap(14.0)
        .mb(28.0)
        .child(avatar(v))
        .child(
            col()
                .grow(1.0)
                .min_w(0.0)
                .child(
                    text(title)
                        .key("sync-title")
                        .role("heading")
                        .level(1)
                        .wrap()
                        .font(TextStyle {
                            line_height: 36.0,
                            ..TextStyle::new(30.0, 300.0)
                        }),
                )
                .child(
                    text(from)
                        .key("sync-from")
                        .wrap()
                        .font(TextStyle::new(15.0, 400.0))
                        .color(scheme.ink2(0).to_rune()),
                ),
        );
    let mut body = col().w_full().max_w(620.0).pt(80.0).child(who);
    if v.phase == Phase::PhoneIsNew {
        body = body.child(note("Nothing to bring yet. You're all set.".into(), scheme));
    } else {
        for p in SHOWN {
            body = body.child(part_row(v, *p, scheme));
        }
    }
    let mut acts = row().items_center().gap(12.0).mt(28.0);
    match v.phase {
        Phase::Done { .. } => acts = acts.child(note(TAKING_YOU_HOME.into(), scheme)),
        Phase::Dropped => {
            body = body.child(
                note(
                    format!(
                        "The connection to {} dropped. Nothing was changed. Prism will try again by itself.",
                        v.phone
                    ),
                    scheme,
                )
                .mt(28.0),
            );
            acts = acts.mt(12.0);
        }
        Phase::WaitingForPhone => {
            body = body.child(note(WAITING_NOTE.into(), scheme).mt(28.0));
            acts = acts.mt(12.0);
        }
        Phase::Bringing | Phase::PhoneIsNew => {}
    }
    if v.go_home() {
        acts = acts.child(go_home(v.phase != Phase::Dropped, scheme));
        if matches!(v.phase, Phase::Bringing | Phase::WaitingForPhone) {
            acts = acts.child(
                text("The rest keeps coming in the background.")
                    .font(type_style(TypeRole::BodyMedium))
                    .color(scheme.ink2(0).to_rune()),
            );
        }
    }
    col()
        .w_full()
        .grow(1.0)
        .min_h(0.0)
        .scroll(rune::ScrollSpec::default())
        .px(48.0)
        .items_center()
        .child(body.child(acts))
}

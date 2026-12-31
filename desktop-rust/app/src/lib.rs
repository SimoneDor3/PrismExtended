//! Prism Desktop's UI. The window lives in `main.rs`; the view and the screens' rules are here so headless tests
//! can drive them.

pub mod avatar;
pub mod covers;
#[doc(hidden)]
pub mod fixtures;
pub mod home;
pub mod library;
pub mod media;
pub mod pages;
pub mod player;
pub mod run;
pub mod search;
pub mod shell;
pub mod single;
pub mod text;
pub mod theme;
pub mod screens {
    pub mod first_sync;
    pub mod home;
    pub mod library;
    pub mod pages;
    pub mod pair;
    pub mod player;
    pub mod search;
    pub mod welcome;
}

use crate::covers::{Look, LookOptions};
use crate::home::Moment;
use crate::player::{Player, PlayerPrefs};
use crate::theme::ToRune;
use prism_core::account::AccountInfo;
use prism_core::link::bring::BringIn;
use prism_core::link::peer::PairState;
use prism_core::player::engine;
use prism_core::sync::merge::BringMerged;
use rune::{Cx, El, Pixels};
use screens::first_sync::{HOME_AFTER, Phase, SyncView};
use screens::pair::{PairStatus, PairView};
use shell::Dest;
use std::cell::Cell;
use std::rc::Rc;
use std::sync::{Arc, LazyLock};

/// Prism's own typeface, the Android app's file.
pub const OUTFIT: &[u8] = include_bytes!("../../../app/src/main/res/font/outfit.ttf");

/// The way in the listener picked on Welcome.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Choice {
    SignIn,
    WithoutAccount,
}

/// What the UI asks of the core. Nothing here waits for the network or the player.
pub trait Port: Send + Sync {
    fn open_pairing(&self) -> Opened;
    fn close_pairing(&self);
    fn mark_welcomed(&self);
    /// The ask's number: the engine's states with a smaller `heard` are from before it.
    fn play(&self, ask: player::Ask) -> u64;
    /// What comes of it is in [Snapshot::search].
    fn search(&self, ask: prism_core::search::Ask);
    /// What comes of it is in [Snapshot::pages].
    /// The number of the ask, which [prism_core::pages::State::handled] reaches once its result shows.
    fn pages(&self, ask: prism_core::pages::Ask) -> u64;
    /// A cover, `side` px square, once it is here ([Snapshot::covers] tells).
    fn art(&self, url: &str, side: u32) -> Option<Pixels>;
    /// The app closes: what must not be lost is kept now.
    fn quitting(&self);
    /// The colours the player takes from a cover, likewise; `Some(None)` when the cover couldn't be had.
    fn look(&self, url: &str, options: LookOptions) -> Option<Option<Look>>;
}

/// A pairing just opened: its code, and the QR link when the PC has an address to put in it.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Opened {
    pub code: String,
    pub link: Option<String>,
}

/// The account's picture, decoded ([avatar::decode]).
#[derive(Debug, Clone, PartialEq)]
pub struct Avatar {
    pub side: u32,
    pub rgba: Arc<[u8]>,
}

/// What the core holds, read every poll.
#[derive(Debug, Clone, PartialEq)]
pub struct Snapshot {
    pub pair: PairState,
    pub code: Option<String>,
    pub link: Option<String>,
    pub bring: Option<BringIn>,
    pub account: Option<AccountInfo>,
    pub avatar: Option<Avatar>,
    pub moment: Moment,
    pub player: engine::State,
    pub prefs: PlayerPrefs,
    /// Grows whenever a cover came.
    pub covers: u64,
    pub search: Arc<prism_core::search::State>,
    pub pages: Arc<prism_core::pages::State>,
}

impl Default for Snapshot {
    fn default() -> Snapshot {
        Snapshot {
            pair: PairState::Closed,
            code: None,
            link: None,
            bring: None,
            account: None,
            avatar: None,
            moment: Moment::default(),
            player: engine::State::default(),
            prefs: PlayerPrefs::default(),
            covers: 0,
            search: Arc::default(),
            pages: Arc::default(),
        }
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum Screen {
    Welcome,
    Pair(PairView),
    FirstSync(SyncView),
    Home(Dest),
}

/// Welcome on a first run (`tvWelcomeDue`), else Home.
pub fn first_screen(welcomed: bool, signed_in: bool) -> Screen {
    if !welcomed && !signed_in {
        Screen::Welcome
    } else {
        Screen::Home(Dest::Home)
    }
}

pub struct State {
    pub screen: Screen,
    pub pc_name: String,
    pub now_ms: u64,
    pub choice: Option<Choice>,
    pub player: Player,
    pub search: search::Search,
    pub library: library::Library,
    /// How far Home is scrolled, for coming back to it.
    pub home_scrolled: Rc<Cell<f32>>,
    /// The album, artist and playlist pages open over the rail's.
    pub pages: pages::Pages,
    /// Where pairing was asked for, when that wasn't Welcome.
    pub paired_from: Option<Dest>,
    /// The pages' colours: Prism's own, or the cover's when the listener chose that.
    scheme: theme::Scheme,
    port: Arc<dyn Port>,
    /// The last snapshot seen: changes are read against it.
    last: Snapshot,
}

impl State {
    pub fn new(port: Arc<dyn Port>, pc_name: &str, screen: Screen) -> State {
        State {
            screen,
            pc_name: pc_name.into(),
            now_ms: 0,
            choice: None,
            player: Player::default(),
            search: search::Search::default(),
            library: library::Library::default(),
            home_scrolled: Rc::default(),
            pages: pages::Pages::default(),
            paired_from: None,
            scheme: *SCHEME,
            port,
            last: Snapshot::default(),
        }
    }

    /// Welcome's buttons.
    fn choose(&mut self, choice: Choice) {
        self.choice = Some(choice);
        self.paired_from = None;
        match choice {
            Choice::SignIn => {
                let opened = self.port.open_pairing();
                self.screen = Screen::Pair(PairView {
                    code: opened.code,
                    link: opened.link,
                    status: PairStatus::Waiting,
                    opened_ms: self.now_ms,
                    asked: false,
                });
            }
            Choice::WithoutAccount => {
                self.port.mark_welcomed();
                self.screen = Screen::Home(Dest::Home);
            }
        }
    }

    /// Applies [snap] at [now_ms]; whether anything shown changed.
    pub fn observe(&mut self, snap: &Snapshot, now_ms: u64) -> bool {
        let before = self.screen.clone();
        let hint_before = self.hint();
        self.now_ms = now_ms;
        let pair_changed = snap.pair != self.last.pair;
        let bring_changed = snap.bring != self.last.bring;
        let signed_in = matches!(snap.pair, PairState::SignedIn { .. });
        let brought = snap.bring.as_ref().is_some_and(|b| b.done);
        if pair_changed && signed_in || bring_changed && brought {
            self.library_shown();
            self.port.pages(prism_core::pages::Ask::Home);
        }

        if let PairState::SignedIn { from, .. } = &snap.pair
            && pair_changed
            && matches!(self.screen, Screen::Welcome | Screen::Pair(_))
        {
            self.port.close_pairing();
            self.port.mark_welcomed();
            let (name, email) = snap
                .account
                .as_ref()
                .map_or(("", ""), |a| (a.name.as_str(), a.email.as_str()));
            self.screen = Screen::FirstSync(SyncView {
                phone: text::phone_name(from),
                account: text::person_name(name),
                initial: text::initial(name, email),
                avatar: snap.avatar.clone(),
                // A bring already running when the sign-in lands is shown at once; a finished one held on
                // entry is stale and waits for the next change.
                phase: match &snap.bring {
                    Some(b) if bring_changed && !b.done && !b.failed => Phase::Bringing,
                    _ => Phase::WaitingForPhone,
                },
            });
        } else if let Screen::Pair(v) = &mut self.screen {
            if let Some(code) = &snap.code {
                v.code = code.clone();
                v.link = snap.link.clone();
            }
            if pair_changed {
                match &snap.pair {
                    PairState::Waiting => v.status = PairStatus::Waiting,
                    PairState::Asking { from } => {
                        v.status = PairStatus::Asking {
                            from: text::phone_name(from),
                        };
                        v.asked = true;
                    }
                    PairState::WrongCode => v.status = PairStatus::WrongCode,
                    PairState::TooManyTries => v.status = PairStatus::TooManyTries,
                    PairState::Paired { name, .. } => {
                        v.status = PairStatus::Paired {
                            name: text::phone_name(name),
                        }
                    }
                    PairState::Closed | PairState::SignedIn { .. } => {}
                }
            }
        } else if let Screen::FirstSync(v) = &mut self.screen {
            if bring_changed && let Some(b) = &snap.bring {
                v.phase = phase_of(b, now_ms);
            }
            if snap.avatar.is_some() && snap.avatar != v.avatar {
                v.avatar = snap.avatar.clone();
            }
            if let Phase::Done { since_ms } = v.phase
                && now_ms.saturating_sub(since_ms) >= HOME_AFTER.as_millis() as u64
            {
                self.screen = Screen::Home(Dest::Home);
            }
        }
        let covers = snap.covers != self.last.covers;
        let playing = self
            .player
            .observe(&snap.player, &snap.prefs, &*self.port, now_ms);
        if playing {
            self.scheme = self.colours();
        }
        let over = self.pages.top().is_some();
        let searching = self.screen == Screen::Home(Dest::Search) && !over;
        let found = self
            .search
            .observe(&snap.search, searching && !self.player.open);
        let before_pages = self.pages.now.clone();
        let (asks, paged) = self.pages.observe(&snap.pages, &*self.port, now_ms);
        self.library_came(&before_pages);
        let greets = self.on_home()
            && (snap.moment != self.last.moment
                || snap.account != self.last.account
                || snap.avatar != self.last.avatar);
        let trouble = self.home_trouble().filter(|_| self.on_home());
        if trouble.is_some() && before_pages.home.failed != trouble {
            self.pages.said = trouble.map(home::words);
        }
        for ask in asks {
            self.ask(ask);
        }
        self.last = snap.clone();
        self.screen != before
            || self.hint() != hint_before
            || playing
            || covers
            || greets
            || paged
            || found && searching
    }

    /// `seedFor`: the cover's accent, where the listener's colour source is the cover.
    fn colours(&self) -> theme::Scheme {
        let accent = self.player.accent.as_ref();
        match accent.filter(|_| self.player.prefs.accent_from_cover) {
            Some((_, seed)) => theme::scheme_from_seed(*seed, true, false),
            None => *SCHEME,
        }
    }

    /// The pages' colours now.
    pub fn scheme(&self) -> &theme::Scheme {
        &self.scheme
    }

    /// The app closes.
    pub fn quitting(&self) {
        self.port.quitting();
    }

    pub(crate) fn art(&self, url: &str, side: u32) -> Option<Pixels> {
        self.port.art(url, side)
    }

    fn hint(&self) -> bool {
        matches!(&self.screen, Screen::Pair(v) if v.hint(self.now_ms))
    }
}

/// The First sync phase a changed [bring] gives at [now_ms].
fn phase_of(b: &BringIn, now_ms: u64) -> Phase {
    if b.failed {
        Phase::Dropped
    } else if b.done && b.merged == Some(BringMerged::default()) {
        Phase::PhoneIsNew
    } else if b.done {
        Phase::Done { since_ms: now_ms }
    } else {
        Phase::Bringing
    }
}

/// What a screen reader is told when the screen goes from [before] to [after] (WCAG 4.1.3): a new pairing code,
/// read digit by digit; a new First sync heading; Home.
pub fn announcement(before: &Screen, after: &Screen) -> Option<String> {
    match (before, after) {
        (Screen::Pair(b), Screen::Pair(a)) if a.code != b.code => Some(
            a.code
                .chars()
                .filter(char::is_ascii_digit)
                .map(String::from)
                .collect::<Vec<_>>()
                .join(" "),
        ),
        (Screen::FirstSync(b), Screen::FirstSync(a)) if a.phase == b.phase => None,
        (_, Screen::FirstSync(a)) => Some(screens::first_sync::said(a.phase)),
        (Screen::FirstSync(_), Screen::Home(d)) => Some(d.label().into()),
        _ => None,
    }
}

/// Every first-run screen is drawn dark at the mockups' defaults.
static SCHEME: LazyLock<theme::Scheme> = LazyLock::new(theme::first_run_scheme);

pub fn view(s: &State, cx: &mut Cx<State>) -> El {
    let home = matches!(s.screen, Screen::Home(_));
    if home && s.player.open {
        // White, as everything on the cover's colours: an accent could be lost on them.
        cx.focus_ring(2.0, 3.0, theme::Srgb::from_argb(0xffff_ffff).to_rune());
        let page = screens::player::view(s, cx.window_size());
        return shell::window_over(&s.scheme, screens::player::backdrop(s), page)
            .children(screens::pages::toast(s, &s.scheme))
            .children(screens::pages::popup(s, &s.scheme));
    }
    let scheme = if home { &s.scheme } else { &*SCHEME };
    cx.focus_ring(2.0, 3.0, scheme.primary.to_rune());
    let page = match &s.screen {
        Screen::Welcome => screens::welcome::view(scheme),
        Screen::Pair(v) => screens::pair::view(s, v, scheme, cx.window_size().0),
        Screen::FirstSync(v) => screens::first_sync::view(v, scheme),
        Screen::Home(dest) if s.pages.top().is_some() => {
            screens::pages::view(s, scheme, *dest, cx.window_size().0)
        }
        Screen::Home(Dest::Home) => screens::home::view(s, scheme, cx.window_size().0),
        Screen::Home(Dest::Search) => screens::search::view(s, scheme, cx.window_size().0),
        Screen::Home(Dest::Library) => screens::library::view(s, scheme, cx.window_size().0),
    };
    let window = shell::window(scheme, page);
    if !home {
        return window;
    }
    window
        .children(screens::player::mini(s, scheme))
        .children(screens::pages::toast(s, scheme))
        .children(screens::pages::popup(s, scheme))
}

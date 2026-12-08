//! Plan S1.5 (F-009 AC-001, UI side): the screens' rules without a GPU. `State::observe` is fed snapshots built by
//! hand, `FakePort` records what the UI asks of the core, and what is shown is read from the element tree.
//!
//! Interface held (plan S1.5): `State::{new, observe}`, `Screen`, `Snapshot`, `Port`, `Opened`, `first_screen`,
//! `screens::pair::{PairView, PairStatus, NOT_FOUND_AFTER}`, `screens::first_sync::{SyncView, Phase, Part, Mark, ..}`,
//! `shell::Dest`, `text::*`, `avatar::{decode, SIDE}`, `fixtures::*`.

use prism_core::account::AccountInfo;
use prism_core::link::bring::BringIn;
use prism_core::link::peer::PairState;
use prism_core::sync::merge::BringMerged;
use prism_desktop::fixtures::{ACCOUNT, CODE, FakePort, LINK, NEW_CODE, PC, PHONE};
use prism_desktop::screens::first_sync::{
    CARRIED, GO_HOME_NEEDS, HOME_AFTER, Mark, Part, Phase, SHOWN, SyncView,
};
use prism_desktop::screens::pair::{NOT_FOUND_AFTER, PairStatus, PairView, steps};
use prism_desktop::shell::Dest;
use prism_desktop::{OUTFIT, Opened, Screen, Snapshot, State, avatar, first_screen, text, view};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use serde_json::Value;
use std::sync::{Arc, Mutex};
use std::time::Duration;

const T0: u64 = 10_000;
const NEW_LINK: &str = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=730214&s=1";

// ------------------------------------------------------------------------------------------------ harness

struct H {
    rt: Runtime<State>,
    port: Arc<FakePort>,
}

fn port() -> Arc<FakePort> {
    Arc::new(FakePort {
        calls: Mutex::new(Vec::new()),
        opened: Opened {
            code: CODE.into(),
            link: Some(LINK.into()),
        },
    })
}

fn harness_at(screen: Screen, w: f32, h: f32) -> H {
    let port = port();
    let mut state = State::new(port.clone(), PC, screen);
    state.now_ms = T0;
    let mut rt = Runtime::new(state, view, (w, h), Env::new(true, 1.0));
    assert_eq!(rt.add_font(OUTFIT), ["Outfit"]);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    H { rt, port }
}

fn harness(screen: Screen) -> H {
    harness_at(screen, 1280.0, 800.0)
}

fn fixture_runtime(name: &str, w: f32, h: f32) -> Runtime<State> {
    let state = prism_desktop::fixtures::state(name).unwrap_or_else(|| panic!("fixture {name}"));
    let mut rt = Runtime::new(state, view, (w, h), Env::new(true, 1.0));
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    rt
}

impl H {
    fn observe(&mut self, snap: &Snapshot, now: u64) -> bool {
        let changed = self.rt.update_if(|s, _| s.observe(snap, now));
        self.rt.frame(1.0 / 60.0);
        changed
    }

    fn press(&mut self, key: Key) {
        self.rt.key(KeyEvent {
            key,
            mods: Mods::default(),
        });
        self.rt.frame(1.0 / 60.0);
    }

    fn click(&mut self, key: &str) {
        self.rt.click(key);
        self.rt.frame(1.0 / 60.0);
    }

    fn screen(&self) -> &Screen {
        &self.rt.state.screen
    }

    fn calls(&self) -> Vec<&'static str> {
        self.port.calls.lock().unwrap().clone()
    }

    fn tree(&self) -> Value {
        self.rt.accessibility_json()
    }

    fn pair(&self) -> &PairView {
        match self.screen() {
            Screen::Pair(p) => p,
            other => panic!("expected Pair, got {other:?}"),
        }
    }

    fn sync(&self) -> &SyncView {
        match self.screen() {
            Screen::FirstSync(s) => s,
            other => panic!("expected FirstSync, got {other:?}"),
        }
    }

    fn text_of(&self, key: &str) -> Option<String> {
        find(&self.tree(), key).map(text_in)
    }

    fn has(&self, key: &str) -> bool {
        find(&self.tree(), key).is_some()
    }
}

fn find<'a>(node: &'a Value, key: &str) -> Option<&'a Value> {
    if node["key"] == key {
        return Some(node);
    }
    node["children"]
        .as_array()?
        .iter()
        .find_map(|c| find(c, key))
}

fn text_in(node: &Value) -> String {
    if let Some(n) = node["name"].as_str() {
        return n.to_string();
    }
    node["children"]
        .as_array()
        .map(|c| c.iter().map(text_in).collect::<Vec<_>>().join(""))
        .unwrap_or_default()
}

fn all_text(node: &Value, out: &mut String) {
    if let Some(n) = node["name"].as_str() {
        out.push_str(n);
        out.push('\n');
    }
    for c in node["children"].as_array().into_iter().flatten() {
        all_text(c, out);
    }
}

fn snap(pair: PairState) -> Snapshot {
    Snapshot {
        pair,
        code: Some(CODE.into()),
        link: Some(LINK.into()),
        ..Snapshot::default()
    }
}

fn waiting() -> Snapshot {
    snap(PairState::Waiting)
}

fn signed_in(bring: Option<BringIn>) -> Snapshot {
    Snapshot {
        pair: PairState::SignedIn {
            account: "alex@example.com".into(),
            from: PHONE.into(),
        },
        code: None,
        link: None,
        bring,
        account: Some(AccountInfo {
            name: ACCOUNT.into(),
            email: "alex@example.com".into(),
            avatar: String::new(),
            from: PHONE.into(),
        }),
        avatar: None,
    }
}

fn view_waiting(opened_ms: u64) -> PairView {
    PairView {
        code: CODE.into(),
        link: Some(LINK.into()),
        status: PairStatus::Waiting,
        opened_ms,
        asked: false,
    }
}

fn running(got: i64) -> BringIn {
    BringIn {
        from: PHONE.into(),
        got,
        total: 1000,
        done: false,
        failed: false,
        merged: None,
    }
}

fn finished(merged: BringMerged) -> BringIn {
    BringIn {
        from: PHONE.into(),
        got: 1000,
        total: 1000,
        done: true,
        failed: false,
        merged: Some(merged),
    }
}

fn some_merged() -> BringMerged {
    BringMerged {
        songs: 3,
        likes: 1,
        plays: 2,
        prefs: 7,
        playlists: 2,
        albums: 2,
    }
}

fn failed() -> BringIn {
    BringIn {
        from: PHONE.into(),
        got: 400,
        total: 1000,
        done: false,
        failed: true,
        merged: None,
    }
}

/// A State on Pair that has just been signed in, with [bring] held by the core at that moment.
fn first_sync(bring: Option<BringIn>) -> H {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(bring), T0 + 100);
    assert!(
        matches!(h.screen(), Screen::FirstSync(_)),
        "{:?}",
        h.screen()
    );
    h
}

// ------------------------------------------------------------------------------------------------ Welcome and Pair rules

#[test]
fn f009_ac001_sign_in_on_welcome_opens_pairing_and_shows_waiting() {
    let mut h = harness(Screen::Welcome);
    h.click("sign-in");
    assert_eq!(h.rt.state.choice, Some(prism_desktop::Choice::SignIn));
    assert_eq!(h.calls(), ["open_pairing"]);
    let p = h.pair();
    assert_eq!(p.status, PairStatus::Waiting);
    assert_eq!(p.opened_ms, T0);
    assert!(!p.asked);
    assert_eq!(h.text_of("pair-code").as_deref(), Some("185 557"));
}

#[test]
fn f009_ac001_continue_without_an_account_marks_welcomed_and_shows_home() {
    let mut h = harness(Screen::Welcome);
    h.click("continue");
    assert_eq!(
        h.rt.state.choice,
        Some(prism_desktop::Choice::WithoutAccount)
    );
    assert_eq!(h.calls(), ["mark_welcomed"]);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
}

#[test]
fn f009_ac001_esc_on_pair_closes_pairing_and_shows_welcome() {
    let mut h = harness(Screen::Welcome);
    h.click("sign-in");
    h.press(Key::Escape);
    assert_eq!(*h.screen(), Screen::Welcome);
    assert_eq!(h.calls(), ["open_pairing", "close_pairing"]);
}

#[test]
fn f009_ac001_the_pair_sequence_shows_each_status() {
    let mut h = harness(Screen::Welcome);
    h.click("sign-in");
    h.observe(&waiting(), T0 + 200);
    assert_eq!(h.pair().status, PairStatus::Waiting);
    assert_eq!(h.text_of("pair-status").unwrap(), "Waiting for your phone…");

    h.observe(&snap(PairState::Asking { from: PHONE.into() }), T0 + 400);
    assert_eq!(h.pair().status, PairStatus::Asking { from: PHONE.into() });
    assert!(h.pair().asked);
    assert_eq!(h.text_of("pair-status").unwrap(), "Your phone is pairing…");
    assert!(h.has("pair-spinner"));
    assert_eq!(
        h.text_of("pair-code").as_deref(),
        Some("185 557"),
        "the code stays"
    );

    let wrong = Snapshot {
        code: Some(NEW_CODE.into()),
        link: Some(NEW_LINK.into()),
        ..snap(PairState::WrongCode)
    };
    h.observe(&wrong, T0 + 600);
    assert_eq!(h.pair().status, PairStatus::WrongCode);
    assert_eq!(h.pair().link.as_deref(), Some(NEW_LINK));
    assert_eq!(h.text_of("pair-code").as_deref(), Some("730 214"));
    assert_eq!(
        h.text_of("pair-status").unwrap(),
        "That code didn't match. A new one is on screen."
    );

    let many = Snapshot {
        code: Some(NEW_CODE.into()),
        link: Some(NEW_LINK.into()),
        ..snap(PairState::TooManyTries)
    };
    h.observe(&many, T0 + 800);
    assert_eq!(h.pair().status, PairStatus::TooManyTries);
    assert_eq!(
        h.text_of("pair-code").as_deref(),
        Some("730 214"),
        "code unchanged"
    );
    assert_eq!(
        h.text_of("pair-status").unwrap(),
        "Too many tries. Wait a minute and try again."
    );

    let paired = Snapshot {
        code: Some(NEW_CODE.into()),
        link: Some(NEW_LINK.into()),
        ..snap(PairState::Paired {
            device: "phone-1".into(),
            name: PHONE.into(),
        })
    };
    h.observe(&paired, T0 + 1000);
    assert_eq!(h.pair().status, PairStatus::Paired { name: PHONE.into() });
    assert_eq!(
        h.text_of("pair-status").unwrap(),
        "Paired with Pixel 9. Say yes on your phone to sign this PC in."
    );

    for i in 0..4 {
        h.observe(&signed_in(None), T0 + 1200 + i * 200);
    }
    assert_eq!(h.sync().phase, Phase::WaitingForPhone);
    assert_eq!(h.sync().phone, PHONE);
    assert_eq!(h.sync().account, ACCOUNT);
    assert_eq!(h.sync().initial, Some('A'));
    assert_eq!(
        h.calls(),
        ["open_pairing", "close_pairing", "mark_welcomed"]
    );
}

#[test]
fn f009_ac001_the_screen_reports_a_change_only_when_something_shown_changed() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    assert!(
        !h.observe(&waiting(), T0 + 200),
        "nothing changed, nothing to draw"
    );
    assert!(h.observe(&snap(PairState::Asking { from: PHONE.into() }), T0 + 400));
    assert!(!h.observe(&snap(PairState::Asking { from: PHONE.into() }), T0 + 400));
}

#[test]
fn f009_ac001_a_code_that_is_none_keeps_the_last_one_once_paired() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let paired = Snapshot {
        code: None,
        link: None,
        ..snap(PairState::Paired {
            device: "d".into(),
            name: PHONE.into(),
        })
    };
    h.observe(&paired, T0 + 200);
    assert_eq!(h.text_of("pair-code").as_deref(), Some("185 557"));
    assert_eq!(h.pair().link.as_deref(), Some(LINK));
    assert!(h.has("pair-qr"), "the QR stays with the code");
}

#[test]
fn f009_ac001_the_hint_shows_at_30_s_and_not_a_moment_before() {
    assert_eq!(NOT_FOUND_AFTER, Duration::from_secs(30));
    let v = view_waiting(1000);
    assert!(!v.hint(1000 + 29_999));
    assert!(v.hint(1000 + 30_000));
    assert!(v.hint(1000 + 90_000));
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&waiting(), T0 + 29_999);
    assert!(!h.has("pair-hint"));
    assert!(h.observe(&waiting(), T0 + 30_000), "the hint is a change");
    assert_eq!(
        h.text_of("pair-hint").unwrap(),
        "Not finding your phone? Check it's on the same Wi-Fi and Prism is open on it."
    );
    assert_eq!(h.text_of("pair-status").unwrap(), "Waiting for your phone…");
    assert!(h.has("pair-code"), "the code stays valid and shown");
}

#[test]
fn f009_ac001_the_hint_never_shows_after_the_phone_asked() {
    let mut v = view_waiting(0);
    v.asked = true;
    assert!(!v.hint(10 * 60_000));
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&snap(PairState::Asking { from: PHONE.into() }), T0 + 5_000);
    h.observe(&waiting(), T0 + 60_000);
    assert!(!h.pair().hint(T0 + 60_000));
    assert!(!h.has("pair-hint"));
}

#[test]
fn f009_ac001_the_hint_needs_the_waiting_status() {
    for status in [
        PairStatus::Asking { from: "x".into() },
        PairStatus::Paired { name: "x".into() },
        PairStatus::WrongCode,
        PairStatus::TooManyTries,
    ] {
        let mut v = view_waiting(0);
        v.status = status.clone();
        assert!(!v.hint(10 * 60_000), "{status:?}");
    }
}

#[test]
fn f009_ac001_without_a_link_the_hint_shows_at_once_and_there_is_no_qr() {
    let mut v = view_waiting(5000);
    v.link = None;
    assert!(v.hint(5000));
    let h = harness(Screen::Pair(v));
    assert!(h.has("pair-hint"));
    assert!(!h.has("pair-qr"));
    assert!(h.has("pair-code"), "the typed code still works");
}

#[test]
fn f009_ac001_pair_steps_name_the_pc_and_come_in_four() {
    let s = steps(PC);
    assert_eq!(s.len(), 4);
    assert!(s.iter().all(|t| !t.trim().is_empty()));
    assert!(s.iter().any(|t| t.contains(PC)), "{s:?}");
    let h = harness(Screen::Pair(view_waiting(T0)));
    for (i, step) in s.iter().enumerate() {
        assert_eq!(
            h.text_of(&format!("pair-step-{}", i + 1)).as_deref(),
            Some(step.as_str())
        );
    }
}

#[test]
fn f009_ac001_pair_shows_the_title_the_qr_and_its_caption() {
    let h = harness(Screen::Pair(view_waiting(T0)));
    assert_eq!(h.text_of("pair-title").unwrap(), "Sign in with your phone");
    assert_eq!(
        h.text_of("pair-qr-caption").unwrap(),
        "Or scan this with your phone's camera"
    );
    let tree = h.tree();
    let qr = find(&tree, "pair-qr").expect("pair-qr");
    assert_eq!(qr["role"], "image");
    assert_eq!(qr["name"], "QR code for pairing");
}

// ------------------------------------------------------------------------------------------------ hostile text

#[test]
fn f009_ac001_markup_and_links_in_a_phone_name_reach_the_tree_unchanged() {
    for raw in ["<b>x</b>", "[a](http://x)"] {
        let mut h = harness(Screen::Pair(view_waiting(T0)));
        let s = snap(PairState::Paired {
            device: "d".into(),
            name: raw.into(),
        });
        h.observe(&s, T0 + 200);
        assert_eq!(
            h.text_of("pair-status").unwrap(),
            format!("Paired with {raw}. Say yes on your phone to sign this PC in.")
        );
    }
}

#[test]
fn f009_ac001_bidi_and_control_characters_in_a_phone_name_are_stripped_on_screen() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let s = snap(PairState::Paired {
        device: "d".into(),
        name: "Pi\u{202E}xel\u{200B} 9\n".into(),
    });
    h.observe(&s, T0 + 200);
    assert_eq!(
        h.text_of("pair-status").unwrap(),
        "Paired with Pixel 9. Say yes on your phone to sign this PC in."
    );
}

#[test]
fn f009_ac001_a_phone_named_only_with_bidi_marks_is_another_device() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let s = snap(PairState::Paired {
        device: "d".into(),
        name: "\u{202E}\u{200B}\u{2066}".into(),
    });
    h.observe(&s, T0 + 200);
    assert_eq!(
        h.text_of("pair-status").unwrap(),
        "Paired with Another device. Say yes on your phone to sign this PC in."
    );
}

// ------------------------------------------------------------------------------------------------ First sync rules

#[test]
fn f009_ac001_a_stale_finished_bring_on_entry_stays_waiting() {
    let mut h = first_sync(Some(finished(some_merged())));
    assert_eq!(h.sync().phase, Phase::WaitingForPhone);
    h.observe(&signed_in(Some(finished(some_merged()))), T0 + 10_000);
    assert_eq!(h.sync().phase, Phase::WaitingForPhone);
    h.observe(&signed_in(Some(finished(some_merged()))), T0 + 60_000);
    assert_eq!(
        h.sync().phase,
        Phase::WaitingForPhone,
        "never goes Home by itself"
    );
}

#[test]
fn f009_ac001_a_running_bring_shows_bringing_from_any_phase() {
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(100))), T0 + 1000);
    assert_eq!(h.sync().phase, Phase::Bringing);
    h.observe(&signed_in(Some(running(600))), T0 + 1200);
    assert_eq!(h.sync().phase, Phase::Bringing);
}

#[test]
fn f009_ac001_a_finished_bring_with_something_merged_is_done_then_home_after_6_s() {
    assert_eq!(HOME_AFTER, Duration::from_secs(6));
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(100))), T0 + 1000);
    let at = T0 + 2000;
    h.observe(&signed_in(Some(finished(some_merged()))), at);
    assert_eq!(h.sync().phase, Phase::Done { since_ms: at });
    assert_eq!(h.text_of("sync-title").unwrap(), "You're all set");
    assert_eq!(h.text_of("sync-note").unwrap(), "Taking you to Home…");
    assert!(!h.has("go-home"), "no button once done");
    h.observe(&signed_in(Some(finished(some_merged()))), at + 5_999);
    assert!(
        matches!(h.screen(), Screen::FirstSync(_)),
        "still shown at +5_999"
    );
    h.observe(&signed_in(Some(finished(some_merged()))), at + 6_000);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home), "Home at +6_000");
}

#[test]
fn f009_ac001_a_finished_bring_that_merged_nothing_means_the_phone_is_new_and_stays() {
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(100))), T0 + 1000);
    h.observe(
        &signed_in(Some(finished(BringMerged::default()))),
        T0 + 2000,
    );
    assert_eq!(h.sync().phase, Phase::PhoneIsNew);
    assert_eq!(
        h.text_of("sync-title").unwrap(),
        "Your phone's Prism is new too"
    );
    h.observe(
        &signed_in(Some(finished(BringMerged::default()))),
        T0 + 600_000,
    );
    assert_eq!(h.sync().phase, Phase::PhoneIsNew, "waits for the listener");
    assert!(h.has("go-home"));
}

#[test]
fn f009_ac001_a_failed_bring_is_dropped_and_stays_until_a_new_one_starts() {
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(100))), T0 + 1000);
    h.observe(&signed_in(Some(failed())), T0 + 2000);
    assert_eq!(h.sync().phase, Phase::Dropped);
    assert_eq!(h.text_of("sync-title").unwrap(), "The connection dropped");
    assert_eq!(
        h.text_of("sync-note").unwrap(),
        format!(
            "The connection to {PHONE} dropped. Nothing was changed. Prism will try again by itself."
        )
    );
    h.observe(&signed_in(Some(failed())), T0 + 300_000);
    assert_eq!(h.sync().phase, Phase::Dropped, "latched");
    h.observe(&signed_in(Some(running(5))), T0 + 301_000);
    assert_eq!(h.sync().phase, Phase::Bringing);
}

#[test]
fn f009_ac001_go_to_home_shows_home_and_asks_nothing_of_pairing() {
    let mut h = first_sync(None);
    h.click("go-home");
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
    assert!(!h.calls().contains(&"open_pairing"), "{:?}", h.calls());
}

#[test]
fn f009_ac001_enter_on_first_sync_takes_go_to_home() {
    let mut h = first_sync(Some(running(100)));
    h.observe(&signed_in(Some(running(200))), T0 + 1000);
    assert_eq!(h.sync().phase, Phase::Bringing);
    h.press(Key::Enter);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
}

#[test]
fn f009_ac001_signed_in_while_home_shows_changes_nothing() {
    let mut h = harness(Screen::Home(Dest::Home));
    h.observe(&signed_in(Some(running(10))), T0 + 100);
    h.observe(&signed_in(None), T0 + 200);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
    assert!(h.calls().is_empty(), "{:?}", h.calls());
}

#[test]
fn f009_ac001_signed_in_while_welcome_shows_first_sync() {
    let mut h = harness(Screen::Welcome);
    h.observe(&signed_in(None), T0 + 100);
    assert_eq!(h.sync().phase, Phase::WaitingForPhone);
    assert_eq!(h.calls(), ["close_pairing", "mark_welcomed"]);
}

#[test]
fn f009_ac001_an_avatar_that_arrives_later_replaces_the_initial() {
    let mut h = first_sync(None);
    assert!(h.sync().avatar.is_none());
    assert!(h.has("sync-avatar"));
    let mut s = signed_in(None);
    s.avatar = Some(prism_desktop::Avatar {
        side: avatar::SIDE,
        rgba: vec![200u8; (avatar::SIDE * avatar::SIDE * 4) as usize].into(),
    });
    assert!(h.observe(&s, T0 + 500));
    assert_eq!(h.sync().avatar.as_ref().map(|a| a.side), Some(avatar::SIDE));
}

#[test]
fn f009_ac001_the_first_sync_header_names_the_phone_and_the_account() {
    let h = first_sync(None);
    assert_eq!(
        h.text_of("sync-from").unwrap(),
        format!("from {PHONE} · {ACCOUNT}")
    );
    let tree = h.tree();
    assert_eq!(find(&tree, "sync-avatar").unwrap()["name"], ACCOUNT);
    assert_eq!(h.text_of("sync-title").unwrap(), "Bringing your Prism");
}

#[test]
fn f009_ac001_a_blank_account_name_leaves_the_dot_out_of_the_header() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let mut s = signed_in(None);
    s.account.as_mut().unwrap().name = "  ".into();
    s.account.as_mut().unwrap().email = String::new();
    h.observe(&s, T0 + 100);
    assert_eq!(h.sync().initial, None);
    assert_eq!(h.text_of("sync-from").unwrap(), format!("from {PHONE}"));
}

#[test]
fn f009_ac001_marks_follow_the_phase() {
    let v = |phase| SyncView {
        phone: PHONE.into(),
        account: ACCOUNT.into(),
        initial: Some('A'),
        avatar: None,
        phase,
    };
    for phase in [
        Phase::WaitingForPhone,
        Phase::Bringing,
        Phase::Done { since_ms: 1 },
        Phase::Dropped,
        Phase::PhoneIsNew,
    ] {
        let view = v(phase);
        assert_eq!(view.mark(Part::Account), Mark::Done, "{phase:?}");
        for p in [
            Part::LooksAndSettings,
            Part::Home,
            Part::Podcasts,
            Part::Downloads,
        ] {
            assert_eq!(view.mark(p), Mark::Waiting, "{p:?} {phase:?}");
        }
        for p in CARRIED {
            let want = match phase {
                Phase::WaitingForPhone => Mark::Waiting,
                Phase::Bringing => Mark::Bringing,
                Phase::Done { .. } | Phase::PhoneIsNew => Mark::Done,
                Phase::Dropped => Mark::Failed,
            };
            assert_eq!(view.mark(*p), want, "{p:?} {phase:?}");
        }
    }
}

#[test]
fn f009_ac001_the_parts_are_the_simple_version_of_d_042() {
    assert_eq!(SHOWN, [Part::Account, Part::Library, Part::History]);
    assert_eq!(CARRIED, [Part::Library, Part::History]);
    assert_eq!(
        GO_HOME_NEEDS,
        [Part::Account, Part::LooksAndSettings, Part::Home]
    );
}

#[test]
fn f009_ac001_each_shown_part_is_a_row_with_its_state_in_its_name() {
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(10))), T0 + 100);
    let tree = h.tree();
    for (key, label) in [
        ("part-account", "Your account"),
        ("part-library", "Library and playlists"),
        ("part-history", "Listening history"),
    ] {
        let row = find(&tree, key).unwrap_or_else(|| panic!("{key}"));
        let name = row["name"].as_str().unwrap_or_default();
        assert!(name.starts_with(&format!("{label}: ")), "{key}: {name}");
    }
    assert_eq!(
        find(&tree, "part-account").unwrap()["name"],
        "Your account: done"
    );
    assert_eq!(
        find(&tree, "part-library").unwrap()["name"],
        "Library and playlists: bringing"
    );
    for hidden in ["part-looks", "part-home", "part-podcasts", "part-downloads"] {
        assert!(find(&tree, hidden).is_none(), "{hidden} is not drawn in M1");
    }
}

#[test]
fn f009_ac001_waiting_and_dropped_rows_read_waiting_and_didnt_arrive() {
    let h = first_sync(None);
    assert_eq!(
        find(&h.tree(), "part-history").unwrap()["name"],
        "Listening history: waiting"
    );
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(10))), T0 + 100);
    h.observe(&signed_in(Some(failed())), T0 + 200);
    assert_eq!(
        find(&h.tree(), "part-history").unwrap()["name"],
        "Listening history: didn't arrive"
    );
}

#[test]
fn f009_ac001_dropped_offers_only_go_to_home() {
    let mut h = first_sync(None);
    h.observe(&signed_in(Some(running(10))), T0 + 100);
    h.observe(&signed_in(Some(failed())), T0 + 200);
    assert!(h.has("go-home"));
    assert!(!h.has("try-now"), "D-042: no Try now until M6");
}

// ------------------------------------------------------------------------------------------------ first_screen

#[test]
fn f009_ac001_first_screen_is_welcome_only_when_neither_welcomed_nor_signed_in() {
    assert_eq!(first_screen(false, false), Screen::Welcome);
    assert_eq!(first_screen(true, false), Screen::Home(Dest::Home));
    assert_eq!(first_screen(false, true), Screen::Home(Dest::Home));
    assert_eq!(first_screen(true, true), Screen::Home(Dest::Home));
}

// ------------------------------------------------------------------------------------------------ text

#[test]
fn f009_ac001_plain_removes_bidi_and_invisible_characters_and_keeps_the_letters() {
    assert_eq!(text::plain("a\u{202E}b\u{200B}c\u{2066}d", 60), "abcd");
    for c in [
        '\u{061C}', '\u{200B}', '\u{200F}', '\u{202A}', '\u{202E}', '\u{2060}', '\u{2064}',
        '\u{2066}', '\u{2069}', '\u{FEFF}', '\u{FFF9}', '\u{FFFB}',
    ] {
        assert_eq!(
            text::plain(&format!("x{c}y"), 60),
            "xy",
            "U+{:04X}",
            c as u32
        );
    }
}

#[test]
fn f009_ac001_plain_turns_control_characters_into_one_space() {
    assert_eq!(text::plain("a\n\tb", 60), "a b");
    assert_eq!(text::plain("a\u{0085}b", 60), "a b");
    assert_eq!(text::plain("  a   b  ", 60), "a b");
    assert_eq!(text::plain("", 60), "");
    assert_eq!(text::plain("\n\t ", 60), "");
}

#[test]
fn f009_ac001_plain_cuts_by_characters_and_adds_an_ellipsis() {
    let long = "x".repeat(100);
    let cut = text::plain(&long, 60);
    assert_eq!(cut.chars().count(), 60);
    assert!(cut.ends_with('…'));
    assert_eq!(&cut[..59], "x".repeat(59));
    assert_eq!(text::plain("abc", 3), "abc");
    assert_eq!(text::plain("abcd", 3), "ab…");
    assert_eq!(text::plain("😀😀😀😀", 3), "😀😀…");
}

#[test]
fn f009_ac001_phone_and_person_names_have_their_limits() {
    assert_eq!(text::phone_name("\u{202E}\u{200B}"), "Another device");
    assert_eq!(text::phone_name(""), "Another device");
    assert_eq!(text::phone_name("Pixel 9"), "Pixel 9");
    assert_eq!(text::phone_name(&"p".repeat(100)).chars().count(), 60);
    assert_eq!(text::person_name(&"p".repeat(100)).chars().count(), 80);
    assert_eq!(text::person_name(""), "");
}

#[test]
fn f009_ac001_initial_is_the_first_letter_of_the_name_else_the_email() {
    assert_eq!(text::initial("  alex", ""), Some('A'));
    assert_eq!(text::initial("", "zoe@x"), Some('Z'));
    assert_eq!(text::initial("", ""), None);
    assert_eq!(text::initial("  ", " \n"), None);
    assert_eq!(text::initial("\u{202E}", "zoe@x"), Some('Z'));
    assert_eq!(text::initial("ß", ""), Some('S'));
    assert_eq!(text::initial("élan", ""), Some('É'));
}

#[test]
fn f009_ac001_format_code_groups_six_digits() {
    assert_eq!(text::format_code("185557"), "185 557");
    assert_eq!(text::format_code("12345"), "12345");
    assert_eq!(text::format_code("1855577"), "1855577");
    assert_eq!(text::format_code("abcdef"), "abcdef");
    assert_eq!(text::format_code(""), "");
}

// ------------------------------------------------------------------------------------------------ avatar

fn png_of(w: u32, h: u32, rgba: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut e = png::Encoder::new(&mut out, w, h);
    e.set_color(png::ColorType::Rgba);
    e.set_depth(png::BitDepth::Eight);
    e.write_header().unwrap().write_image_data(rgba).unwrap();
    out
}

fn crc32(data: &[u8]) -> u32 {
    let mut c = 0xFFFF_FFFFu32;
    for b in data {
        c ^= *b as u32;
        for _ in 0..8 {
            c = if c & 1 == 1 {
                (c >> 1) ^ 0xEDB8_8320
            } else {
                c >> 1
            };
        }
    }
    !c
}

/// A PNG that is only its signature and an IHDR claiming [w] x [h]: nothing to decode, nothing to allocate.
fn png_header_only(w: u32, h: u32) -> Vec<u8> {
    let mut chunk = b"IHDR".to_vec();
    chunk.extend(w.to_be_bytes());
    chunk.extend(h.to_be_bytes());
    chunk.extend([8, 6, 0, 0, 0]);
    let mut out = vec![0x89, b'P', b'N', b'G', 0x0D, 0x0A, 0x1A, 0x0A];
    out.extend(13u32.to_be_bytes());
    out.extend(&chunk);
    out.extend(crc32(&chunk).to_be_bytes());
    out
}

#[test]
fn f009_ac001_avatar_decode_makes_a_square_of_side_from_a_png() {
    let rgba: Vec<u8> = (0..6u8).flat_map(|i| [i * 40, 10, 200, 255]).collect();
    let (side, px) = avatar::decode(&png_of(3, 2, &rgba)).expect("a 3 x 2 PNG decodes");
    assert_eq!(side, avatar::SIDE);
    assert_eq!(avatar::SIDE, 104);
    assert_eq!(px.len(), (side * side * 4) as usize);
}

#[test]
fn f009_ac001_avatar_decode_reads_a_jpeg_by_content() {
    let img = image::RgbImage::from_pixel(8, 8, image::Rgb([200, 30, 30]));
    let mut bytes = Vec::new();
    image::codecs::jpeg::JpegEncoder::new(&mut bytes)
        .encode_image(&img)
        .unwrap();
    let (side, px) = avatar::decode(&bytes).expect("a JPEG decodes");
    assert_eq!(px.len(), (side * side * 4) as usize);
    assert_eq!(side, avatar::SIDE);
    let mid = ((52 * side + 52) * 4) as usize;
    assert!(
        px[mid] > 150 && px[mid + 1] < 80,
        "red stays red: {:?}",
        &px[mid..mid + 4]
    );
}

#[test]
fn f009_ac001_avatar_decode_centre_crops_before_scaling() {
    // 4 x 2: red, green, blue, white columns. The centre square is the green and blue columns.
    let cols = [
        [255u8, 0, 0, 255],
        [0, 255, 0, 255],
        [0, 0, 255, 255],
        [255, 255, 255, 255],
    ];
    let rgba: Vec<u8> = (0..2)
        .flat_map(|_| cols.iter().flatten().copied().collect::<Vec<u8>>())
        .collect();
    let (side, px) = avatar::decode(&png_of(4, 2, &rgba)).unwrap();
    let at = |x: u32, y: u32| {
        let i = ((y * side + x) * 4) as usize;
        [px[i], px[i + 1], px[i + 2], px[i + 3]]
    };
    let (l, r) = (at(8, 52), at(side - 9, 52));
    assert!(l[1] > 200 && l[0] < 60 && l[2] < 60, "left is green: {l:?}");
    assert!(r[2] > 200 && r[0] < 60 && r[1] < 60, "right is blue: {r:?}");
}

#[test]
fn f009_ac001_avatar_decode_refuses_garbage_and_huge_claims() {
    assert!(avatar::decode(b"").is_none());
    assert!(avatar::decode(b"not a picture at all").is_none());
    assert!(avatar::decode(&[0xFF, 0xD8, 0xFF, 0x00]).is_none());
    let t = std::time::Instant::now();
    assert!(avatar::decode(&png_header_only(10_000, 10_000)).is_none());
    assert!(avatar::decode(&png_header_only(4097, 10)).is_none());
    assert!(avatar::decode(&png_header_only(10, 4097)).is_none());
    assert!(t.elapsed() < Duration::from_secs(2));
}

// ------------------------------------------------------------------------------------------------ layout

fn inside(node: &Value, w: f32, h: f32, path: &str, bad: &mut Vec<String>) {
    if let Some(b) = node["bounds"].as_array() {
        let n: Vec<f32> = b.iter().map(|v| v.as_f64().unwrap() as f32).collect();
        let (x, y, bw, bh) = (n[0], n[1], n[2], n[3]);
        if x < -0.5 || y < -0.5 || x + bw > w + 0.5 || y + bh > h + 0.5 {
            bad.push(format!("{path}: [{x}, {y}, {bw}, {bh}]"));
        }
    }
    for (i, c) in node["children"]
        .as_array()
        .into_iter()
        .flatten()
        .enumerate()
    {
        let name = c["key"]
            .as_str()
            .or(c["name"].as_str())
            .unwrap_or("?")
            .to_string();
        inside(c, w, h, &format!("{path}/{i}:{name}"), bad);
    }
}

#[test]
fn f009_ac001_pair_and_first_sync_stay_inside_the_minimum_window() {
    for name in ["pair-waiting-dark", "first-sync-bringing-dark"] {
        let rt = fixture_runtime(name, 840.0, 600.0);
        let mut bad = Vec::new();
        inside(&rt.accessibility_json(), 840.0, 600.0, name, &mut bad);
        assert!(bad.is_empty(), "outside 840 x 600: {bad:#?}");
    }
}

#[test]
fn f009_ac001_pair_below_1100_px_puts_the_qr_under_the_hint() {
    let rt = fixture_runtime("pair-not-found-30-s-dark", 840.0, 600.0);
    let hint = rt.presented("pair-hint").expect("hint").0;
    let qr = rt.presented("pair-qr").expect("qr").0;
    assert!(
        qr[1] >= hint[1] + hint[3] - 0.5,
        "qr {qr:?} under hint {hint:?}"
    );
}

// ------------------------------------------------------------------------------------------------ fixtures

#[test]
fn f009_ac001_fixtures_name_every_render_and_build_each() {
    let names = prism_desktop::fixtures::RENDERS;
    for want in [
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
    ] {
        assert!(names.contains(&want), "RENDERS lacks {want}");
        assert!(prism_desktop::fixtures::state(want).is_some(), "{want}");
    }
    assert!(prism_desktop::fixtures::state("nope").is_none());
}

#[test]
fn f009_ac001_fixture_values_are_the_plans() {
    assert_eq!(
        (PC, PHONE, ACCOUNT, CODE, NEW_CODE),
        ("LIVING-ROOM-PC", "Pixel 9", "Alex", "185557", "730214")
    );
    assert_eq!(
        LINK,
        "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=185557&s=1"
    );
}

#[test]
fn f009_ac001_the_waiting_render_shows_the_texts_of_its_table_row() {
    let rt = fixture_runtime("pair-waiting-dark", 1280.0, 800.0);
    let mut all = String::new();
    all_text(&rt.accessibility_json(), &mut all);
    for t in [
        "Sign in with your phone",
        "185 557",
        "Waiting for your phone…",
        "Or scan this with your phone's camera",
    ] {
        assert!(all.contains(t), "missing {t:?} in\n{all}");
    }
    assert!(!all.contains("Not finding your phone"));
}

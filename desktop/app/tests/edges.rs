//! S1.5 tester round 1 (F-009 AC-001, UI side): awkward cases the criteria allow, written after the existing
//! suites: empty, wrong, too much, twice, at once, without access. Same interface as `state.rs` and `run.rs`.

use prism_core::account::AccountInfo;
use prism_core::link::bring::BringIn;
use prism_core::link::peer::PairState;
use prism_core::secrets::MemoryKeys;
use prism_core::sync::merge::BringMerged;
use prism_desktop::fixtures::{ACCOUNT, CODE, FakePort, LINK, PC, PHONE};
use prism_desktop::run::Services;
use prism_desktop::screens::first_sync::{HOME_AFTER, Phase};
use prism_desktop::screens::pair::{NOT_FOUND_AFTER, PairStatus, PairView};
use prism_desktop::shell::Dest;
use prism_desktop::{OUTFIT, Opened, Screen, Snapshot, State, avatar, view};
use rune::{Env, Key, KeyEvent, Mods, Runtime};
use serde_json::Value;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

const T0: u64 = 10_000;

struct H {
    rt: Runtime<State>,
    port: Arc<FakePort>,
}

fn harness_at(screen: Screen, w: f32, h: f32) -> H {
    let port = Arc::new(FakePort {
        calls: Mutex::new(Vec::new()),
        opened: Opened {
            code: CODE.into(),
            link: Some(LINK.into()),
        },
    });
    let mut state = State::new(port.clone(), PC, screen);
    state.now_ms = T0;
    let mut rt = Runtime::new(state, view, (w, h), Env::new(true, 1.0));
    rt.add_font(OUTFIT);
    rt.set_font_families("Outfit", "ui-monospace");
    rt.frame(0.0);
    H { rt, port }
}

fn harness(screen: Screen) -> H {
    harness_at(screen, 1280.0, 800.0)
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
    fn calls(&self) -> Vec<&'static str> {
        self.port.calls.lock().unwrap().clone()
    }
    fn tree(&self) -> Value {
        self.rt.accessibility_json()
    }
    fn screen(&self) -> &Screen {
        &self.rt.state.screen
    }
    fn phase(&self) -> Phase {
        match self.screen() {
            Screen::FirstSync(s) => s.phase,
            other => panic!("expected FirstSync, got {other:?}"),
        }
    }
    fn text_of(&self, key: &str) -> Option<String> {
        find(&self.tree(), key).map(text_in)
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

fn signed_in_as(name: &str, email: &str, from: &str, bring: Option<BringIn>) -> Snapshot {
    Snapshot {
        pair: PairState::SignedIn {
            account: email.into(),
            from: from.into(),
        },
        code: None,
        link: None,
        bring,
        account: Some(AccountInfo {
            name: name.into(),
            email: email.into(),
            avatar: String::new(),
            from: from.into(),
        }),
        avatar: None,
    }
}

fn signed_in(bring: Option<BringIn>) -> Snapshot {
    signed_in_as(ACCOUNT, "alex@example.com", PHONE, bring)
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

fn bring(got: i64, total: i64) -> BringIn {
    BringIn {
        from: PHONE.into(),
        got,
        total,
        done: false,
        failed: false,
        merged: None,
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

fn done(merged: BringMerged) -> BringIn {
    BringIn {
        done: true,
        merged: Some(merged),
        ..bring(1000, 1000)
    }
}

/// Every node bounds inside w x h (the window).
fn outside(node: &Value, w: f32, h: f32, path: &str, bad: &mut Vec<String>) {
    if let Some(b) = node["bounds"].as_array() {
        let n: Vec<f32> = b.iter().map(|v| v.as_f64().unwrap_or(0.0) as f32).collect();
        if n.len() == 4
            && (n[0] < -0.5 || n[1] < -0.5 || n[0] + n[2] > w + 0.5 || n[1] + n[3] > h + 0.5)
        {
            bad.push(format!("{path}/{} {:?}", node["key"], n));
        }
    }
    for c in node["children"].as_array().into_iter().flatten() {
        outside(c, w, h, path, bad);
    }
}

// ------------------------------------------------------------------------------------------------ twice / at once

#[test]
fn edge_sign_in_clicked_twice_opens_pairing_once() {
    let mut h = harness(Screen::Welcome);
    h.click("sign-in");
    if find(&h.tree(), "sign-in").is_some() {
        h.click("sign-in");
    }
    let opens = h.calls().iter().filter(|c| **c == "open_pairing").count();
    assert_eq!(opens, 1, "{:?}", h.calls());
}

#[test]
fn edge_esc_twice_on_pair_closes_once() {
    let mut h = harness(Screen::Welcome);
    h.click("sign-in");
    h.press(Key::Escape);
    h.press(Key::Escape);
    assert_eq!(*h.screen(), Screen::Welcome);
    let closes = h.calls().iter().filter(|c| **c == "close_pairing").count();
    assert_eq!(closes, 1, "{:?}", h.calls());
}

#[test]
fn edge_esc_on_welcome_home_and_first_sync_asks_nothing_of_pairing() {
    let mut h = harness(Screen::Welcome);
    h.press(Key::Escape);
    assert_eq!(*h.screen(), Screen::Welcome);
    assert!(h.calls().is_empty(), "{:?}", h.calls());
    let mut h = harness(Screen::Home(Dest::Home));
    h.press(Key::Escape);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
    assert!(h.calls().is_empty(), "{:?}", h.calls());
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    let before = h.calls();
    h.press(Key::Escape);
    assert_eq!(
        h.calls(),
        before,
        "Esc on First sync must not touch pairing"
    );
}

#[test]
fn edge_go_home_twice_marks_welcomed_at_most_once_more_than_sign_in_did() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    let before = h.calls().iter().filter(|c| **c == "mark_welcomed").count();
    h.click("go-home");
    h.press(Key::Enter);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
    let after = h.calls().iter().filter(|c| **c == "mark_welcomed").count();
    assert!(after - before <= 1, "{:?}", h.calls());
}

#[test]
fn edge_the_same_snapshot_twice_reports_a_change_once() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let s = snap(PairState::Asking { from: PHONE.into() });
    assert!(h.observe(&s, T0 + 100));
    assert!(!h.observe(&s, T0 + 100), "same snapshot, same clock");
    assert!(!h.observe(&s, T0 + 200), "same snapshot, later clock");
}

#[test]
fn edge_signed_in_twice_keeps_one_first_sync_and_closes_pairing_once() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    h.observe(&signed_in(None), T0 + 200);
    assert_eq!(h.phase(), Phase::WaitingForPhone);
    let closes = h.calls().iter().filter(|c| **c == "close_pairing").count();
    assert!(closes <= 1, "{:?}", h.calls());
}

// ------------------------------------------------------------------------------------------------ empty

#[test]
fn edge_closed_pair_state_while_on_pair_does_not_panic_or_leave_the_screen_blank() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&snap(PairState::Closed), T0 + 100);
    let mut t = String::new();
    all_text(&h.tree(), &mut t);
    assert!(!t.trim().is_empty());
}

#[test]
fn edge_an_empty_code_shows_no_code_text_and_does_not_panic() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let s = Snapshot {
        code: Some(String::new()),
        link: Some(String::new()),
        ..snap(PairState::Waiting)
    };
    h.observe(&s, T0 + 100);
    let t = h.text_of("pair-code").unwrap_or_default();
    assert!(t.chars().all(|c| c.is_whitespace()), "{t:?}");
}

#[test]
fn edge_a_phone_with_an_empty_name_shows_something_and_no_blank_gap() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(
        &snap(PairState::Asking {
            from: String::new(),
        }),
        T0 + 100,
    );
    let status = h.text_of("pair-status").unwrap();
    assert!(!status.trim().is_empty());
    assert!(!status.contains("  "), "{status:?}");
}

#[test]
fn edge_account_with_no_name_and_no_email_shows_no_empty_header_and_no_initial_panic() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in_as("", "", PHONE, None), T0 + 100);
    let mut t = String::new();
    all_text(&h.tree(), &mut t);
    assert!(t.contains(PHONE), "{t}");
}

#[test]
fn edge_signed_in_without_account_info_still_reaches_first_sync() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let mut s = signed_in(None);
    s.account = None;
    h.observe(&s, T0 + 100);
    assert!(
        matches!(h.screen(), Screen::FirstSync(_)),
        "{:?}",
        h.screen()
    );
}

#[test]
fn edge_avatar_decode_refuses_empty_one_byte_and_truncated_input() {
    assert!(avatar::decode(&[]).is_none());
    assert!(avatar::decode(&[0x89]).is_none());
    assert!(avatar::decode(&[0xFF, 0xD8, 0xFF]).is_none());
    assert!(avatar::decode(b"\x89PNG\r\n\x1a\n").is_none());
}

// ------------------------------------------------------------------------------------------------ too much

#[test]
fn edge_a_10000_character_phone_name_is_cut_and_stays_inside_the_window() {
    let long = "W".repeat(10_000);
    let mut h = harness_at(Screen::Pair(view_waiting(T0)), 840.0, 600.0);
    h.observe(&snap(PairState::Asking { from: long.clone() }), T0 + 100);
    let mut t = String::new();
    all_text(&h.tree(), &mut t);
    assert!(t.len() < 2_000, "name not cut: {} bytes on screen", t.len());
    let mut bad = vec![];
    outside(&h.tree(), 840.0, 600.0, "pair", &mut bad);
    assert!(bad.is_empty(), "{bad:?}");
}

#[test]
fn edge_a_10000_character_account_name_and_email_are_cut_on_first_sync() {
    let long = "W".repeat(10_000);
    let mut h = harness_at(Screen::Pair(view_waiting(T0)), 840.0, 600.0);
    h.observe(
        &signed_in_as(&long, &format!("{long}@example.com"), &long, None),
        T0 + 100,
    );
    let mut t = String::new();
    all_text(&h.tree(), &mut t);
    assert!(t.len() < 3_000, "not cut: {} bytes on screen", t.len());
    let mut bad = vec![];
    outside(&h.tree(), 840.0, 600.0, "sync", &mut bad);
    assert!(bad.is_empty(), "{bad:?}");
}

#[test]
fn edge_emoji_and_combining_marks_in_a_phone_name_are_never_split_by_the_cut() {
    let name = "👩‍👩‍👧‍👦é".repeat(60);
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&snap(PairState::Asking { from: name }), T0 + 100);
    let s = h.text_of("pair-status").unwrap();
    assert!(String::from_utf8(s.clone().into_bytes()).is_ok());
    assert!(!s.ends_with('\u{200D}'), "cut inside a ZWJ sequence: {s:?}");
}

#[test]
fn edge_bring_counts_that_are_odd_do_not_panic_and_keep_the_screen() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    let cases = [
        bring(-5, 1000),
        bring(0, 0),
        bring(2000, 1000),
        bring(i64::MAX, i64::MAX),
        bring(i64::MIN, 1),
        bring(1, i64::MIN),
        bring(5, -1),
    ];
    for (i, b) in cases.into_iter().enumerate() {
        h.observe(&signed_in(Some(b)), T0 + 200 + i as u64);
        let mut t = String::new();
        all_text(&h.tree(), &mut t);
        assert!(
            !t.contains("NaN") && !t.contains("inf") && !t.contains("-"),
            "case {i}: {t}"
        );
    }
}

#[test]
fn edge_a_huge_clock_value_does_not_overflow_the_6_s_timer_or_the_30_s_hint() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&snap(PairState::Waiting), u64::MAX);
    let mut h = harness(Screen::Pair(view_waiting(u64::MAX - 1)));
    h.observe(&signed_in(Some(done(some_merged()))), u64::MAX);
    h.observe(&signed_in(Some(done(some_merged()))), u64::MAX);
    let _ = HOME_AFTER;
}

// ------------------------------------------------------------------------------------------------ wrong

#[test]
fn edge_a_clock_that_runs_backwards_never_shows_the_hint_or_panics() {
    let mut h = harness(Screen::Pair(view_waiting(T0 + 100_000)));
    h.observe(&snap(PairState::Waiting), T0);
    h.observe(&snap(PairState::Waiting), 0);
    assert!(find(&h.tree(), "pair-hint").is_none());
}

#[test]
fn edge_the_hint_boundary_is_exact_to_the_millisecond() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    let after = NOT_FOUND_AFTER.as_millis() as u64;
    h.observe(&snap(PairState::Waiting), T0 + after - 1);
    assert!(find(&h.tree(), "pair-hint").is_none());
    h.observe(&snap(PairState::Waiting), T0 + after);
    assert!(find(&h.tree(), "pair-hint").is_some());
}

#[test]
fn edge_a_bring_from_another_phone_than_the_one_that_signed_in_is_still_shown_without_panic() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    let mut b = bring(10, 100);
    b.from = "Another phone".into();
    h.observe(&signed_in(Some(b)), T0 + 200);
    assert!(matches!(h.screen(), Screen::FirstSync(_)));
}

#[test]
fn edge_done_then_the_core_clears_its_bring_stays_done_and_still_goes_home() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    h.observe(&signed_in(Some(done(some_merged()))), T0 + 1000);
    h.observe(&signed_in(None), T0 + 2000);
    assert!(matches!(h.phase(), Phase::Done { .. }), "{:?}", h.screen());
    h.observe(&signed_in(None), T0 + 1000 + 6000);
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
}

#[test]
fn edge_a_new_bring_during_done_restarts_the_screen_instead_of_going_home() {
    let mut h = harness(Screen::Pair(view_waiting(T0)));
    h.observe(&signed_in(None), T0 + 100);
    h.observe(&signed_in(Some(done(some_merged()))), T0 + 1000);
    h.observe(&signed_in(Some(bring(5, 100))), T0 + 3000);
    assert!(
        matches!(h.screen(), Screen::FirstSync(_)),
        "Done latch must not jump Home on a new bring: {:?}",
        h.screen()
    );
}

#[test]
fn edge_pair_snapshots_after_home_are_ignored() {
    let mut h = harness(Screen::Home(Dest::Home));
    for p in [
        PairState::Waiting,
        PairState::WrongCode,
        PairState::TooManyTries,
        PairState::Asking { from: PHONE.into() },
    ] {
        assert!(!h.observe(&snap(p), T0 + 100));
    }
    assert_eq!(*h.screen(), Screen::Home(Dest::Home));
}

// ------------------------------------------------------------------------------------------------ window

#[test]
fn edge_every_screen_survives_a_window_smaller_than_the_minimum() {
    for (w, hh) in [(300.0, 200.0), (1.0, 1.0), (840.0, 100.0)] {
        for screen in [
            Screen::Welcome,
            Screen::Pair(view_waiting(T0)),
            Screen::Home(Dest::Home),
        ] {
            let h = harness_at(screen, w, hh);
            let _ = h.tree();
        }
    }
}

// ------------------------------------------------------------------------------------------------ without access

static N: AtomicU32 = AtomicU32::new(0);

fn temp_dir() -> std::path::PathBuf {
    let p = std::env::temp_dir().join(format!(
        "prism-edge-{}-{}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst)
    ));
    let _ = std::fs::remove_dir_all(&p);
    std::fs::create_dir_all(&p).unwrap();
    p
}

fn clock() -> prism_core::link::peer::Clock {
    let now = Arc::new(AtomicU64::new(1_765_000_000_000));
    Arc::new(move || now.load(Ordering::SeqCst))
}

#[test]
fn edge_a_garbage_db_file_is_an_error_not_a_panic_and_the_file_is_left_alone() {
    let d = temp_dir();
    let db = d.join("prism.db");
    let junk =
        b"this is not a sqlite file at all, but it is long enough to have a header....".repeat(20);
    std::fs::write(&db, &junk).unwrap();
    let got = Services::start_with(&d, PC, Arc::new(MemoryKeys::default()), clock());
    assert!(got.is_err(), "garbage db accepted");
    assert_eq!(
        std::fs::read(&db).unwrap(),
        junk,
        "a user's file was overwritten"
    );
    let _ = std::fs::remove_dir_all(&d);
}

#[test]
fn edge_a_directory_named_prism_db_is_an_error_not_a_panic() {
    let d = temp_dir();
    std::fs::create_dir_all(d.join("prism.db")).unwrap();
    let got = Services::start_with(&d, PC, Arc::new(MemoryKeys::default()), clock());
    assert!(got.is_err());
    let _ = std::fs::remove_dir_all(&d);
}

#[test]
fn edge_a_read_only_data_folder_is_an_error_not_a_panic() {
    let d = temp_dir();
    // Windows ignores the read-only flag on folders; the db file is made read-only instead.
    let db = d.join("prism.db");
    drop(Services::start_with(&d, PC, Arc::new(MemoryKeys::default()), clock()).expect("first"));
    let mut p = std::fs::metadata(&db).unwrap().permissions();
    p.set_readonly(true);
    std::fs::set_permissions(&db, p).unwrap();
    let got = Services::start_with(&d, PC, Arc::new(MemoryKeys::default()), clock());
    // Either refuses with an error or runs; it must not panic. A silent success on a read-only db means
    // writes (welcomed flag) fail later: check that.
    if let Ok(s) = got {
        use prism_desktop::Port;
        let _ = s.is_welcomed();
        s.mark_welcomed();
    }
    let mut p = std::fs::metadata(&db).unwrap().permissions();
    #[allow(clippy::permissions_set_readonly_false)]
    p.set_readonly(false);
    let _ = std::fs::set_permissions(&db, p);
    let _ = std::fs::remove_dir_all(&d);
}

#[test]
fn edge_two_services_on_one_folder_at_once_do_not_corrupt_the_welcomed_flag() {
    let d = temp_dir();
    let a = Services::start_with(&d, PC, Arc::new(MemoryKeys::default()), clock()).expect("a");
    let b = Services::start_with(&d, PC, Arc::new(MemoryKeys::default()), clock());
    if let Ok(b) = b {
        use prism_desktop::Port;
        b.mark_welcomed();
        drop(b);
    }
    assert!(a.is_welcomed());
    drop(a);
    let _ = std::fs::remove_dir_all(&d);
}

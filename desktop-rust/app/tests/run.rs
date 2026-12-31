//! Plan S1.5 (F-009 AC-001, UI side): the start-up that wires the core together (`prism_desktop::run`), without a
//! window. A fresh temp folder per test, `MemoryKeys`, a fixed clock, loopback only.
//!
//! Interface held (plan S1.5, `run`): `data_dir`, `pc_name`, `mdns_host`, `POLL`, `DEVICE_STORE`, `WELCOMED`,
//! `StartError`, `Services::{start_with, is_welcomed, signed_in, start_link, link_port, stop_link, snapshot}`,
//! `impl Port for Services`.

use prism_core::link::bring;
use prism_core::link::peer::{
    CallResult, Clock, Expect, Local, PairEvent, Peer, Request, Timing, own_ipv4s, pairing_host,
    pairing_link, system_clock,
};
use prism_core::link::wire::Link;
use prism_core::player::queue::{Kind, Source};
use prism_core::secrets::MemoryKeys;
use prism_core::ytm::model::Song;
use prism_desktop::fixtures::PC;
use prism_desktop::run::{
    DEVICE_STORE, POLL, Services, StartError, WELCOMED, data_dir, mdns_host, pc_name,
};
use prism_desktop::screens::first_sync::Phase;
use prism_desktop::screens::pair::{PairStatus, PairView};
use prism_desktop::shell::Dest;
use prism_desktop::{Port, Screen, State};
use serde_json::Value;
use std::collections::{BTreeMap, HashMap};
use std::ffi::OsStr;
use std::net::{Ipv4Addr, SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const T0: u64 = 1_765_000_000_000;

// ------------------------------------------------------------------------------------------------ helpers

struct Dir(PathBuf);

impl Dir {
    fn new() -> Dir {
        static N: AtomicU32 = AtomicU32::new(0);
        let p = std::env::temp_dir().join(format!(
            "prism-run-test-{}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::SeqCst)
        ));
        let _ = std::fs::remove_dir_all(&p);
        Dir(p)
    }
    fn path(&self) -> &Path {
        &self.0
    }
}

impl Drop for Dir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn clock() -> Clock {
    let now = Arc::new(AtomicU64::new(T0));
    Arc::new(move || now.load(Ordering::SeqCst))
}

fn start(dir: &Path) -> Services {
    Services::start_with(dir, PC, Arc::new(MemoryKeys::default()), clock()).expect("start_with")
}

/// One test at a time runs the link's server: the port one test frees is the next one's first pick.
fn one_server() -> std::sync::MutexGuard<'static, ()> {
    static ONE: Mutex<()> = Mutex::new(());
    ONE.lock()
        .unwrap_or_else(std::sync::PoisonError::into_inner)
}

fn names(dir: &Path) -> Vec<String> {
    let mut v: Vec<String> = std::fs::read_dir(dir)
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
        .collect();
    v.sort();
    v
}

fn wait_until(what: &str, mut f: impl FnMut() -> bool) {
    let t = Instant::now();
    while !f() {
        assert!(t.elapsed() < Duration::from_secs(10), "timed out: {what}");
        std::thread::sleep(Duration::from_millis(20));
    }
}

// ------------------------------------------------------------------------------------------------ pure functions

#[test]
fn f009_ac001_data_dir_is_prism_desktop_under_local_app_data() {
    let d = data_dir(Some(OsStr::new("C:\\Users\\x\\AppData\\Local"))).expect("a folder");
    assert_eq!(d.file_name().unwrap(), "Prism Desktop");
    assert_eq!(
        d.parent().unwrap(),
        Path::new("C:\\Users\\x\\AppData\\Local")
    );
}

#[test]
fn f009_ac001_data_dir_is_none_without_local_app_data() {
    assert_eq!(data_dir(None), None);
    assert_eq!(data_dir(Some(OsStr::new(""))), None);
}

#[test]
fn f009_ac001_pc_name_is_plain_cut_to_40_and_never_blank() {
    assert_eq!(pc_name(None), "This PC");
    assert_eq!(pc_name(Some(OsStr::new("  "))), "This PC");
    assert_eq!(pc_name(Some(OsStr::new("\u{202E}\u{200B}"))), "This PC");
    assert_eq!(
        pc_name(Some(OsStr::new("LIVING-ROOM-PC"))),
        "LIVING-ROOM-PC"
    );
    let long = pc_name(Some(OsStr::new(&"A".repeat(50))));
    assert_eq!(long.chars().count(), 40);
    assert!(long.ends_with('…'));
    assert_eq!(pc_name(Some(OsStr::new("A\nB"))), "A B");
}

#[test]
fn f009_ac001_mdns_host_is_a_lower_case_label() {
    assert_eq!(mdns_host("Living Room PC!"), "living-room-pc");
    assert_eq!(mdns_host("ÆØÅ"), "prism-pc");
    assert_eq!(mdns_host(""), "prism-pc");
    assert_eq!(mdns_host("--a--"), "a");
    assert_eq!(mdns_host("A  B__C"), "a-b-c");
    assert_eq!(mdns_host("PC-01"), "pc-01");
    assert_eq!(mdns_host(&"a".repeat(70)).len(), 63);
}

#[test]
fn f009_ac001_the_run_constants_are_the_plans() {
    assert_eq!(POLL, Duration::from_millis(200));
    assert_eq!(DEVICE_STORE, "device");
    assert_eq!(WELCOMED, "welcomed");
}

// ------------------------------------------------------------------------------------------------ start

#[test]
fn f009_ac001_start_makes_the_db_and_no_other_file() {
    let d = Dir::new();
    let dir = d.path().join("Prism Desktop");
    let s = start(&dir);
    drop(s);
    let got = names(&dir);
    assert!(got.contains(&"prism.db".to_string()), "{got:?}");
    assert!(
        got.iter()
            .all(|n| n == "prism.db" || n.starts_with("prism.db-")),
        "no other file: {got:?}"
    );
    assert!(
        !got.contains(&"session.key".to_string()),
        "MemoryKeys writes no file"
    );
}

#[test]
fn f009_ac001_start_twice_on_one_folder_works() {
    let d = Dir::new();
    drop(start(d.path()));
    drop(start(d.path()));
}

#[test]
fn f009_ac001_a_folder_that_cannot_be_made_is_a_folder_error() {
    let d = Dir::new();
    std::fs::create_dir_all(d.path()).unwrap();
    let file = d.path().join("a-file");
    std::fs::write(&file, b"x").unwrap();
    let got = Services::start_with(
        &file.join("sub"),
        PC,
        Arc::new(MemoryKeys::default()),
        clock(),
    );
    assert!(matches!(got, Err(StartError::Folder(_))), "{:?}", got.err());
}

#[test]
fn f009_ac001_start_error_displays_and_is_an_error() {
    let d = Dir::new();
    std::fs::create_dir_all(d.path()).unwrap();
    let file = d.path().join("a-file");
    std::fs::write(&file, b"x").unwrap();
    let Err(e) = Services::start_with(
        &file.join("sub"),
        PC,
        Arc::new(MemoryKeys::default()),
        clock(),
    ) else {
        panic!("expected an error")
    };
    assert!(!e.to_string().is_empty());
    let _: &dyn std::error::Error = &e;
}

#[test]
fn f009_ac001_welcomed_is_false_then_true_and_kept_across_starts() {
    let d = Dir::new();
    let s = start(d.path());
    assert!(!s.is_welcomed());
    s.mark_welcomed();
    assert!(s.is_welcomed());
    drop(s);
    assert!(
        start(d.path()).is_welcomed(),
        "a new Services on the same folder"
    );

    let db = prism_core::db::Db::open(&d.path().join("prism.db")).unwrap();
    let (store, key, value): (String, String, String) = db
        .conn()
        .query_row(
            "SELECT store, key, value FROM prefs WHERE store = 'device'",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .unwrap();
    assert_eq!(
        (store.as_str(), key.as_str(), value.as_str()),
        ("device", "welcomed", "b:true")
    );
}

#[test]
fn f009_ac001_a_new_install_is_not_signed_in() {
    let d = Dir::new();
    let s = start(d.path());
    assert!(!s.signed_in());
    let snap = s.snapshot();
    let moment = snap.moment;
    assert!((1..=12).contains(&moment.month) && (1..=31).contains(&moment.day));
    let new = prism_desktop::Snapshot {
        moment,
        ..Default::default()
    };
    assert_eq!(snap, new);
}

// ------------------------------------------------------------------------------------------------ the link

#[test]
fn f009_ac001_start_link_twice_gives_one_port_and_stop_ends_it() {
    let _one = one_server();
    let d = Dir::new();
    let s = start(d.path());
    assert_eq!(s.link_port(), None, "D-043: no server before Pair opens");
    let a = s.start_link().expect("start_link");
    let b = s.start_link().expect("start_link again");
    assert_eq!(a, b);
    assert_eq!(s.link_port(), Some(a));
    let to = SocketAddr::from((Ipv4Addr::LOCALHOST, a));
    assert!(TcpStream::connect_timeout(&to, Duration::from_secs(2)).is_ok());
    s.stop_link();
    assert_eq!(s.link_port(), None);
    assert!(TcpStream::connect_timeout(&to, Duration::from_secs(2)).is_err());
}

#[test]
fn f009_ac001_open_pairing_gives_six_digits_and_a_link_that_matches_the_parts() {
    let _one = one_server();
    let d = Dir::new();
    let s = start(d.path());
    let opened = s.open_pairing();
    assert_eq!(opened.code.len(), 6);
    assert!(
        opened.code.bytes().all(|b| b.is_ascii_digit()),
        "{}",
        opened.code
    );
    let port = s.link_port().expect("open_pairing starts the server");
    let own = own_ipv4s();
    match (own.is_empty(), &opened.link) {
        (true, None) => {}
        (false, Some(link)) => {
            let host = pairing_host(&own).unwrap();
            assert_eq!(*link, pairing_link(host, port, PC, &opened.code));
        }
        (empty, link) => panic!("link is Some exactly when an address exists: {empty} {link:?}"),
    }
    let snap = s.snapshot();
    assert_eq!(snap.code.as_deref(), Some(opened.code.as_str()));
    assert_eq!(snap.link, opened.link);
    s.close_pairing();
    assert_eq!(s.snapshot().pair, prism_core::link::peer::PairState::Closed);
}

// ------------------------------------------------------------------------------------------------ end to end

/// The phone, in memory (as S1.2's `MemLocal`).
struct Phone {
    keys: Mutex<HashMap<String, [u8; 32]>>,
}

impl Local for Phone {
    fn name(&self) -> String {
        "Pixel 9".into()
    }
    fn device(&self) -> String {
        "phone-1".into()
    }
    fn is_tv(&self) -> bool {
        false
    }
    fn secret_for(&self, device: &str) -> Option<[u8; 32]> {
        self.keys.lock().unwrap().get(device).copied()
    }
    fn save_pairing(&self, device: &str, _name: &str, key: &[u8; 32]) -> bool {
        self.keys.lock().unwrap().insert(device.into(), *key);
        true
    }
    fn takes_pairing(&self) -> bool {
        false
    }
    fn pairing_code(&self, _from: &str) -> Option<String> {
        None
    }
    fn pair_event(&self, _e: PairEvent) {}
}

fn fixture(rel: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../core/tests/fixtures")
        .join(rel)
}

fn feed(state: &mut State, services: &Services, now: &mut u64) {
    *now += 200;
    state.observe(&services.snapshot(), *now);
}

fn call(caller: &Peer, addr: SocketAddr, request: Request, code: Option<String>) -> CallResult {
    let mut link = Link::new(TcpStream::connect(addr).unwrap()).unwrap();
    caller.request(&mut link, request, &Expect::default(), &mut |_: &str| {
        code.clone()
    })
}

#[test]
fn f009_ac001_a_phone_pairs_signs_in_and_brings_and_the_screens_follow() {
    let _one = one_server();
    let d = Dir::new();
    let services = Arc::new(start(d.path()));

    // The screen the listener is on: Pair, opened through the Port.
    let opened = services.open_pairing();
    let mut state = State::new(
        services.clone(),
        PC,
        Screen::Pair(PairView {
            code: opened.code.clone(),
            link: opened.link.clone(),
            status: PairStatus::Waiting,
            opened_ms: 0,
            asked: false,
        }),
    );
    let mut now = 1_000u64;
    feed(&mut state, &services, &mut now);
    assert!(matches!(
        state.screen,
        Screen::Pair(PairView {
            status: PairStatus::Waiting,
            ..
        })
    ));

    // The phone pairs with the shown code.
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, services.link_port().unwrap()));
    let phone = Arc::new(Phone {
        keys: Mutex::new(HashMap::new()),
    });
    let caller = Peer::with(
        phone as Arc<dyn Local>,
        Timing {
            refused_auth_pause: Duration::from_millis(0),
            wrong_code_pause: Duration::from_millis(10),
            ..Timing::default()
        },
        system_clock(),
    );
    let got = call(&caller, addr, Request::Pair, Some(opened.code.clone()));
    assert!(matches!(got, CallResult::Done { peer: Some(_) }), "{got:?}");
    feed(&mut state, &services, &mut now);
    match &state.screen {
        Screen::Pair(p) => assert_eq!(
            p.status,
            PairStatus::Paired {
                name: "Pixel 9".into()
            }
        ),
        other => panic!("expected Pair Paired, got {other:?}"),
    }

    // Then the phone signs the PC in, with S1.3's fixture.
    let text = std::fs::read_to_string(fixture("link/sign_in.json")).unwrap();
    let v: Value = serde_json::from_str(&text).unwrap();
    let values: BTreeMap<String, String> = v["values"]
        .as_object()
        .unwrap()
        .iter()
        .map(|(k, x)| (k.clone(), x.as_str().unwrap().to_string()))
        .collect();
    let account = v["account"].as_str().unwrap().to_string();
    let got = call(&caller, addr, Request::SignIn { values, account }, None);
    assert!(matches!(got, CallResult::Done { peer: None }), "{got:?}");
    feed(&mut state, &services, &mut now);
    let Screen::FirstSync(sync) = &state.screen else {
        panic!("expected FirstSync, got {:?}", state.screen)
    };
    assert_eq!(sync.phase, Phase::WaitingForPhone);
    assert_eq!(sync.phone, "Pixel 9");
    assert_eq!(sync.account, "Prism Test Listener", "the fixture's account");
    assert!(services.signed_in());
    // The server stays: the bring comes over the same link.
    assert_eq!(services.link_port(), Some(addr.port()));

    // Then the phone brings its Prism, S1.4's fixture.
    let bundle = std::fs::read(fixture("sync/bring/bring.zip")).unwrap();
    let sha256 = bring::sha256_hex(&bundle);
    let got = call(&caller, addr, Request::Bring { bundle, sha256 }, None);
    assert!(matches!(got, CallResult::Done { .. }), "{got:?}");
    wait_until("the bring finishes on the PC", || {
        services.snapshot().bring.is_some_and(|b| b.done)
    });
    feed(&mut state, &services, &mut now);
    assert!(
        matches!(state.screen, Screen::FirstSync(ref s) if matches!(s.phase, Phase::Done { .. })),
        "{:?}",
        state.screen
    );
    // Six seconds on it goes Home.
    now += 6_000;
    state.observe(&services.snapshot(), now);
    assert_eq!(state.screen, Screen::Home(Dest::Home));
    assert!(
        services.is_welcomed(),
        "signing in marks the first run done"
    );
}

// ------------------------------------------------------------------------------------------------ plan S2.5

/// Android's settings, as the bring or the sync stores them, reach the player on the next look.
#[test]
fn f005_ac003_the_players_options_come_from_the_settings_store() {
    use prism_desktop::player::{Background, PlayerPrefs, Times};
    let dir = Dir::new();
    let s = start(dir.path());
    assert_eq!(s.snapshot().prefs, PlayerPrefs::default());
    let db = prism_core::db::Db::open(&dir.path().join("prism.db")).unwrap();
    for (store, key, value, deleted) in [
        ("settings", "player_background", "s:BLUR", 0),
        ("settings", "player_times", "s:NONE", 1),
        ("other", "player_layout", "s:COVER", 0),
    ] {
        db.conn()
            .execute(
                "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES (?1, ?2, ?3, 1, ?4)",
                (store, key, value, deleted),
            )
            .unwrap();
    }
    let want = PlayerPrefs {
        background: Background::Blur,
        times: Times::Both,
        ..PlayerPrefs::default()
    };
    assert_eq!(s.snapshot().prefs, want);
}

#[test]
fn f005_without_its_player_prism_goes_on() {
    use prism_desktop::player::Ask;
    let dir = Dir::new();
    let s = start(dir.path());
    s.play(Ask::Next);
    s.play(Ask::Pause(true));
    s.play_song(prism_core::ytm::model::Song::new("a".into(), "A".into()));
    assert_eq!(s.snapshot().player, Default::default());
}

#[test]
fn f005_a_press_shortens_the_wait_for_the_next_look() {
    use prism_desktop::player::Ask;
    let dir = Dir::new();
    let s = Arc::new(start(dir.path()));
    let long = Duration::from_secs(20);
    let from = Instant::now();
    s.play(Ask::Next);
    s.wait_for_news(long);
    let pressed = s.clone();
    let press = std::thread::spawn(move || {
        std::thread::sleep(Duration::from_millis(50));
        pressed.play(Ask::Next);
    });
    s.wait_for_news(long);
    press.join().unwrap();
    assert!(from.elapsed() < Duration::from_secs(10));
    // And only once.
    let from = Instant::now();
    s.wait_for_news(Duration::from_millis(80));
    assert!(from.elapsed() >= Duration::from_millis(80));
}

#[test]
fn f008_ac003_what_was_heard_joins_the_history_that_shows() {
    let dir = Dir::new();
    let s = start(dir.path());
    let heard = s.keeps_plays();
    let song = Song::new("aaaaaaaaaaa".into(), "One".into());
    let from = Source {
        kind: Kind::Other,
        title: "Search".into(),
        origin: None,
    };
    heard(&song, &from, Duration::from_secs(9));
    heard(&song, &from, Duration::from_secs(10));
    let plays = |s: &Services| s.snapshot().pages.yours.plays.clone();
    wait_until("the play shows", || !plays(&s).is_empty());
    assert_eq!(plays(&s)[0].1.id, song.id);
    drop((heard, s));
    // It is there at the next start too.
    let s = start(dir.path());
    s.pages(prism_core::pages::Ask::Shown);
    wait_until("the play is kept", || plays(&s).len() == 1);
    // Without a player there is nothing to keep, and closing goes on.
    s.quitting();
}

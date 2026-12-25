//! Prism Connect on the PC, the receiver (plan S1.2, F-009 AC-001): the PC shows a code, the phone types it, they
//! pair; a wrong code is refused and a new one shows; Android's limits on tries hold. A port of the phone's
//! `HandoffPeer.serve`/`request`, `PairingCode`, `LinkGate`, `Lan` and `Handoff.startServer`.
//!
//! Callers here are Rust (`Peer::request` on a test `MemLocal`, or a scripted phone built only on S0.5's `crypto` and
//! `wire::Link`, with a private key from `tests/fixtures/link/vectors.json`). Receivers are `PcLocal` on
//! `Db::open_in_memory()` unless stated. Loopback only.
//!
//! The interface these tests hold `prism_core::link::peer` to (plan S1.2, Interface):
//! - constants `PORT`, `HANDSHAKE`, `PAIR_WAIT`, `PAIR_ASKS_PER_MINUTE(_ALL)`, `MAX_LINKS(_PER_ADDRESS)`, `PREFS_STORE`;
//!   `reason::*` texts; `Timing` (pub `Duration` fields, `Default` = Kotlin's); `Clock`, `system_clock()`.
//! - `Local` (this device's side), `PairEvent`, `LinkPeer`, `Served`, `CallResult`, `Request`, `Expect`.
//! - `Peer::{new, with, serve, serve_from, pair_allowed, request}`.
//! - `new_code()`, `PairingCode::{new, with_generator, open, close, value, ended}`.
//! - `Gate::{new, take, active, active_from}`; `is_local`, `same_network`, `accepts`, `own_networks`, `own_ipv4s`.
//! - `Server::{start, start_at, port, stop}`; `PairState`; `PcLocal::{open, with, open_pairing, close_pairing, code,
//!   pair_state, paired_devices, forget}`.
//! - `wire` additions: receive-only `Msg::{Move, Pull, Remote, Now, Add, Look, FollowStart}`,
//!   `Link::{peer_ip, set_timeout, deadline}`.
//!
//! The owner's end-to-end check with a real phone is CP1.

use prism_core::db::Db;
use prism_core::link::crypto::{self, SealedChannel, Transcript, passkey};
use prism_core::link::peer::{
    self, CallResult, Clock, Expect, Gate, HANDSHAKE, LinkPeer, Local, MAX_LINKS,
    MAX_LINKS_PER_ADDRESS, PAIR_ASKS_PER_MINUTE, PAIR_ASKS_PER_MINUTE_ALL, PAIR_WAIT, PORT,
    PREFS_STORE, PairEvent, PairState, PairingCode, PcLocal, Peer, Request, Served, Server, Timing,
    reason,
};
use prism_core::link::wire::{self, Link, Msg};
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashMap};
use std::io::{ErrorKind, Read, Write};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Barrier, LazyLock, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const PC_NAME: &str = "Test PC";
const T0: u64 = 1_765_000_000_000;

// ------------------------------------------------------------------------------------------------ helpers

static VECTORS: LazyLock<Value> = LazyLock::new(|| {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/link/vectors.json");
    let text = std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()));
    serde_json::from_str(&text).expect("vectors.json is JSON")
});

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn unhex(t: &str) -> Vec<u8> {
    assert!(t.len().is_multiple_of(2), "odd hex: {t}");
    (0..t.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&t[i..i + 2], 16).unwrap_or_else(|_| panic!("not hex: {t}")))
        .collect()
}

fn key32(t: &str) -> [u8; 32] {
    unhex(t).try_into().expect("32 bytes")
}

fn is_lower_hex(t: &str) -> bool {
    t.bytes()
        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn fresh_nonce() -> String {
    hex(&crypto::new_private_key()[..16])
}

/// Timing for tests: Kotlin's deadlines, pauses near zero.
fn fast() -> Timing {
    Timing {
        refused_auth_pause: Duration::from_millis(0),
        wrong_code_pause: Duration::from_millis(10),
        ..Timing::default()
    }
}

fn fixed_clock(at: u64) -> (Arc<AtomicU64>, Clock) {
    let now = Arc::new(AtomicU64::new(at));
    let n = now.clone();
    (now, Arc::new(move || n.load(Ordering::SeqCst)))
}

/// Codes "111111", "222222", … "999999", then 100000 + 1013·n: every one different and predictable.
fn fixed_codes() -> PairingCode {
    let mut n: u32 = 0;
    PairingCode::with_generator(Box::new(move || {
        n += 1;
        if n <= 9 {
            n.to_string().repeat(6)
        } else {
            (100_000 + n * 1013).to_string()
        }
    }))
}

fn mem_db() -> Arc<Mutex<Db>> {
    Arc::new(Mutex::new(Db::open_in_memory().expect("in-memory db")))
}

struct Pc {
    local: Arc<PcLocal>,
    peer: Arc<Peer>,
    db: Arc<Mutex<Db>>,
    now: Arc<AtomicU64>,
}

fn pc_with(timing: Timing) -> Pc {
    let db = mem_db();
    let (now, clock) = fixed_clock(T0);
    let local = Arc::new(
        PcLocal::with(db.clone(), PC_NAME, clock.clone(), fixed_codes()).expect("PcLocal"),
    );
    let peer = Arc::new(Peer::with(local.clone() as Arc<dyn Local>, timing, clock));
    Pc {
        local,
        peer,
        db,
        now,
    }
}

fn pc() -> Pc {
    pc_with(fast())
}

/// A caller's side, in memory.
struct MemLocal {
    name: String,
    device: String,
    tv: bool,
    keys: Mutex<HashMap<String, [u8; 32]>>,
    events: Mutex<Vec<PairEvent>>,
}

impl MemLocal {
    fn new(name: &str, device: &str) -> Arc<MemLocal> {
        Arc::new(MemLocal {
            name: name.into(),
            device: device.into(),
            tv: false,
            keys: Mutex::new(HashMap::new()),
            events: Mutex::new(Vec::new()),
        })
    }

    fn not_tv_receiver(name: &str, device: &str) -> Arc<MemLocal> {
        MemLocal::new(name, device)
    }

    fn key_for(&self, device: &str) -> Option<[u8; 32]> {
        self.keys.lock().unwrap().get(device).copied()
    }
}

impl Local for MemLocal {
    fn name(&self) -> String {
        self.name.clone()
    }
    fn device(&self) -> String {
        self.device.clone()
    }
    fn is_tv(&self) -> bool {
        self.tv
    }
    fn secret_for(&self, device: &str) -> Option<[u8; 32]> {
        self.key_for(device)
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
    fn pair_event(&self, e: PairEvent) {
        self.events.lock().unwrap().push(e);
    }
}

fn caller_peer(local: &Arc<MemLocal>) -> Peer {
    Peer::with(
        local.clone() as Arc<dyn Local>,
        fast(),
        peer::system_clock(),
    )
}

/// A receiver on a loopback port: every connection served on its own thread, each `Served` reported. [from] stands
/// in for the caller's address when given.
struct Rx {
    addr: SocketAddr,
    served: mpsc::Receiver<Served>,
}

impl Rx {
    fn next(&self) -> Served {
        self.served
            .recv_timeout(Duration::from_secs(10))
            .expect("the receiver's serve returned")
    }
}

fn rx(peer: Arc<Peer>, from: Option<IpAddr>) -> Rx {
    let l = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let addr = l.local_addr().unwrap();
    let (tx, served) = mpsc::channel();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(s) = s else { continue };
            let (peer, tx) = (peer.clone(), tx.clone());
            thread::spawn(move || {
                let mut link = Link::new(s).unwrap();
                let got = match from {
                    Some(ip) => peer.serve_from(&mut link, ip),
                    None => peer.serve(&mut link),
                };
                drop(link);
                let _ = tx.send(got);
            });
        }
    });
    Rx { addr, served }
}

fn connect(addr: SocketAddr) -> Link {
    Link::new(TcpStream::connect(addr).unwrap()).unwrap()
}

fn call(
    caller: &Peer,
    addr: SocketAddr,
    request: Request,
    expect: &Expect,
    ask: &mut dyn FnMut(&str) -> Option<String>,
) -> CallResult {
    caller.request(&mut connect(addr), request, expect, ask)
}

fn pair(caller: &Peer, addr: SocketAddr, code: Option<String>) -> CallResult {
    call(
        caller,
        addr,
        Request::Pair,
        &Expect::default(),
        &mut |_: &str| code.clone(),
    )
}

/// For a call that must never ask for a code.
fn no_code(_: &str) -> Option<String> {
    panic!("asked for a code it should not need")
}

fn failed(reason: &str) -> CallResult {
    CallResult::Failed {
        reason: reason.into(),
    }
}

fn denied(reason: &str, unpaired: bool) -> Served {
    Served::Denied {
        reason: reason.into(),
        unpaired,
    }
}

fn wait_until(what: &str, mut f: impl FnMut() -> bool) {
    let end = Instant::now() + Duration::from_secs(5);
    while !f() {
        assert!(Instant::now() < end, "timed out waiting for: {what}");
        thread::sleep(Duration::from_millis(10));
    }
}

/// Reads until the other side closes; panics if it is still open after [within].
fn reads_eof_within(s: &mut TcpStream, within: Duration) -> Duration {
    let start = Instant::now();
    s.set_read_timeout(Some(within)).unwrap();
    let mut b = [0u8; 4096];
    loop {
        match s.read(&mut b) {
            Ok(0) => return start.elapsed(),
            Ok(_) => continue,
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {
                panic!("still open after {within:?}")
            }
            Err(_) => return start.elapsed(), // reset or aborted: closed all the same
        }
    }
}

fn raw_line(s: &mut TcpStream, line: &str) {
    s.write_all(line.as_bytes()).unwrap();
    s.write_all(b"\n").unwrap();
    s.flush().unwrap();
}

/// A phone that knows only the wire and the crypto: a hello with [private]'s key.
struct Scripted {
    link: Link,
    private: [u8; 32],
    public: [u8; 32],
    nonce: String,
    device: String,
    challenge: Option<(String, String, String, String, bool)>, // name, device, nonce, key, tv
}

impl Scripted {
    fn hello(addr: SocketAddr, private: [u8; 32], device: &str, name: &str) -> Scripted {
        let mut link = connect(addr);
        let public = crypto::public_key(&private);
        let nonce = fresh_nonce();
        link.send(&Msg::Hello {
            name: name.into(),
            device: device.into(),
            version: 2,
            key: hex(&public),
            nonce: nonce.clone(),
            tv: false,
        })
        .unwrap();
        let challenge = match link.read() {
            Some(Msg::Challenge {
                name,
                device,
                nonce,
                key,
                tv,
            }) => Some((name, device, nonce, key, tv)),
            other => panic!("expected a challenge, got {other:?}"),
        };
        Scripted {
            link,
            private,
            public,
            nonce,
            device: device.into(),
            challenge,
        }
    }

    fn their_key(&self) -> [u8; 32] {
        key32(&self.challenge.as_ref().unwrap().3)
    }

    fn shared(&self) -> [u8; 32] {
        crypto::shared(&self.private, &self.their_key()).expect("a real key")
    }

    fn transcript(&self, caller_tv: bool, receiver_tv: bool) -> String {
        let (_, device, nonce, key, _) = self.challenge.as_ref().unwrap();
        Transcript {
            caller_device: self.device.clone(),
            receiver_device: device.clone(),
            caller_key: hex(&self.public),
            receiver_key: key.clone(),
            caller_nonce: self.nonce.clone(),
            receiver_nonce: nonce.clone(),
            caller_tv,
            receiver_tv,
        }
        .text()
    }

    /// `confirmCode` as the caller: commit first, reveal first, check each of the receiver's reveals.
    fn rounds(&mut self, code: &str) -> bool {
        let (own, other) = (self.public, self.their_key());
        for round in 0..passkey::ROUNDS {
            let bit = passkey::bit(code, round);
            let n: [u8; 16] = crypto::new_private_key()[..16].try_into().unwrap();
            self.link
                .send(&Msg::Commit {
                    c: passkey::commit(&n, "c", &own, &other, bit),
                })
                .unwrap();
            let Some(Msg::Commit { c: theirs }) = self.link.read() else {
                return false;
            };
            self.link.send(&Msg::Reveal { n: hex(&n) }).unwrap();
            let Some(Msg::Reveal { n: revealed }) = self.link.read() else {
                return false;
            };
            if !passkey::opens(&theirs, &unhex(&revealed), "s", &other, &own, bit) {
                return false;
            }
        }
        true
    }

    /// Proves [key] and opens the sealed channel; panics unless the receiver proves it back.
    fn auth(&mut self, key: &[u8; 32]) {
        let t = self.transcript(false, true);
        self.link
            .send(&Msg::Auth {
                mac: crypto::proof(key, "c", &t),
            })
            .unwrap();
        match self.link.read() {
            Some(Msg::AuthOk { mac }) => assert_eq!(mac, crypto::proof(key, "s", &t)),
            other => panic!("expected auth_ok, got {other:?}"),
        }
        let (to_receiver, to_caller) = crypto::session_keys(&self.shared(), key, &t);
        self.link
            .set_channel(SealedChannel::new(to_receiver, to_caller));
    }
}

fn vector_private(i: usize) -> [u8; 32] {
    let k = VECTORS["x25519"]["keys"][i]["private"]
        .as_str()
        .expect("vectors.json x25519.keys[i].private");
    key32(k)
}

/// A hello line as raw JSON, for the malformed cases.
fn hello_json(version: i32, key: &str, nonce: &str) -> String {
    json!({"t": "hello", "name": "Pixel", "device": "phone-1", "version": version, "key": key, "nonce": nonce, "tv": false, "kind": "phone"})
        .to_string()
}

// ------------------------------------------------------------------------------------------------ constants and texts

#[test]
fn f009_ac001_constants_are_kotlins() {
    assert_eq!(PORT, 47321);
    assert_eq!(HANDSHAKE, Duration::from_secs(15));
    assert_eq!(PAIR_WAIT, Duration::from_secs(180));
    assert_eq!(PAIR_ASKS_PER_MINUTE, 5);
    assert_eq!(PAIR_ASKS_PER_MINUTE_ALL, 20);
    assert_eq!(MAX_LINKS, 6);
    assert_eq!(MAX_LINKS_PER_ADDRESS, 3);
    assert_eq!(PREFS_STORE, "connect_handoff");
}

#[test]
fn f009_ac001_default_timing_is_kotlins() {
    let t = Timing::default();
    let ms = Duration::from_millis;
    assert_eq!(t.handshake, ms(15_000));
    assert_eq!(t.first_read, ms(8_000));
    assert_eq!(t.pair_wait, ms(180_000));
    assert_eq!(t.after_code, ms(10_000));
    assert_eq!(t.command, ms(20_000));
    assert_eq!(t.request, ms(60_000));
    assert_eq!(t.refused_auth_pause, ms(400));
    assert_eq!(t.wrong_code_pause, ms(700));
}

#[test]
fn f009_ac001_reason_texts_are_the_phones() {
    assert_eq!(reason::LATEST, "Both devices need the latest Prism");
    assert_eq!(reason::ANOTHER_DEVICE, "Another device");
    assert_eq!(reason::THE_OTHER_DEVICE, "the other device");
    assert_eq!(
        reason::TOO_MANY_TRIES,
        "Too many pairing tries. Wait a minute."
    );
    assert_eq!(
        reason::NO_MATCH,
        "That code didn't match. Try again for a new one."
    );
    assert_eq!(reason::COULDNT_REACH, "Couldn't reach it");
    assert_eq!(reason::NO_ANSWER, "It didn't answer");
    assert_eq!(
        reason::not_paired("Pixel", "Test PC"),
        "Pixel isn't paired with Test PC any more"
    );
    assert_eq!(reason::didnt_answer("Test PC"), "Test PC didn't answer");
    assert_eq!(
        reason::not_a_tv("Laptop"),
        "Laptop isn't a TV: only a TV takes this"
    );
    assert_eq!(
        reason::pair_first("Test PC"),
        "Pair with Test PC first, then sign it in"
    );
    assert_eq!(
        reason::pairing_closed("Test PC"),
        "Test PC isn't pairing now: on the PC, open Settings → Devices and pick Pair with your phone"
    );
}

// ------------------------------------------------------------------------------------------------ pairing

#[test]
fn f009_ac001_pair_over_the_server_with_the_shown_code() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).expect("server");
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    let shown = pc.local.open_pairing();
    assert_eq!(pc.local.pair_state(), PairState::Waiting);
    assert_eq!(pc.local.code().as_deref(), Some(shown.as_str()));

    let phone = MemLocal::new("Pixel", "phone-1");
    let local = pc.local.clone();
    let mut asked = 0;
    let got = call(
        &caller_peer(&phone),
        addr,
        Request::Pair,
        &Expect::default(),
        &mut |from: &str| {
            asked += 1;
            assert_eq!(from, PC_NAME);
            // pair.md "Phone asking": the PC knows the phone is pairing while the code is typed.
            assert_eq!(
                local.pair_state(),
                PairState::Asking {
                    from: "Pixel".into()
                }
            );
            Some(shown.clone())
        },
    );
    assert_eq!(
        got,
        CallResult::Done {
            peer: Some(LinkPeer {
                device: pc.local.device(),
                name: PC_NAME.into(),
                tv: true,
            })
        }
    );
    assert_eq!(asked, 1);

    let phone_key = phone
        .key_for(&pc.local.device())
        .expect("the phone stored the key");
    assert_eq!(
        pc.local.secret_for("phone-1"),
        Some(phone_key),
        "both sides hold the same key"
    );
    assert_eq!(
        pc.local.pair_state(),
        PairState::Paired {
            device: "phone-1".into(),
            name: "Pixel".into()
        }
    );
    assert_eq!(pc.local.code(), None, "a used code is gone");
    assert_eq!(
        pc.local.paired_devices().unwrap(),
        vec![("phone-1".to_string(), "Pixel".to_string())]
    );

    // Pairing is closed now: another phone's pair_request is refused with the PC's text, its code never asked.
    let other = MemLocal::new("Galaxy", "phone-2");
    let got = call(
        &caller_peer(&other),
        addr,
        Request::Pair,
        &Expect::default(),
        &mut no_code,
    );
    assert_eq!(got, failed(&reason::pairing_closed(PC_NAME)));
    assert_eq!(other.key_for(&pc.local.device()), None);
    server.stop();
}

#[test]
fn f009_ac001_served_done_paired_now_then_later_connection_needs_no_code() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let phone = MemLocal::new("Pixel", "phone-1");
    let caller = caller_peer(&phone);
    let code = pc.local.open_pairing();
    assert!(matches!(
        pair(&caller, rx.addr, Some(code)),
        CallResult::Done { .. }
    ));
    assert_eq!(
        rx.next(),
        Served::Done {
            device: "phone-1".into(),
            name: "Pixel".into(),
            paired_now: true
        }
    );

    let got = call(
        &caller,
        rx.addr,
        Request::Pair,
        &Expect::default(),
        &mut no_code,
    );
    assert!(matches!(got, CallResult::Done { peer: Some(_) }), "{got:?}");
    assert_eq!(
        rx.next(),
        Served::Done {
            device: "phone-1".into(),
            name: "Pixel".into(),
            paired_now: false
        }
    );
}

#[test]
fn f009_ac001_typed_code_keeps_ascii_digits_and_must_be_six_long() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let caller = caller_peer(&MemLocal::new("Pixel", "phone-1"));
    pc.local.open_pairing();
    for typed in [
        None,
        Some("12345".to_string()),
        Some("1234567".to_string()),
        Some("１２３４５６".to_string()),
        Some(String::new()),
    ] {
        assert_eq!(
            pair(&caller, rx.addr, typed.clone()),
            CallResult::Cancelled,
            "{typed:?}"
        );
        rx.next();
    }
    // Those five tries counted; a minute later, "185 557" as pair.md shows it: the space is dropped.
    pc.now.store(T0 + 60_001, Ordering::SeqCst);
    let code = pc.local.code().expect("a code is in force");
    let spaced = format!("{} {}", &code[..3], &code[3..]);
    assert!(matches!(
        pair(&caller, rx.addr, Some(spaced)),
        CallResult::Done { .. }
    ));
}

#[test]
fn f009_ac001_wrong_code_is_refused_and_a_new_code_shows() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let phone = MemLocal::new("Pixel", "phone-1");
    let caller = caller_peer(&phone);
    let first = pc.local.open_pairing();
    assert_eq!(first, "111111");

    assert_eq!(
        pair(&caller, rx.addr, Some("000000".into())),
        failed(reason::NO_MATCH)
    );
    assert_eq!(rx.next(), denied(reason::NO_MATCH, false));
    assert_eq!(
        phone.key_for(&pc.local.device()),
        None,
        "nothing stored on the phone"
    );
    assert_eq!(
        pc.local.secret_for("phone-1"),
        None,
        "nothing stored on the PC"
    );
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert_eq!(
        pc.local.code().as_deref(),
        Some("222222"),
        "a new code after every try"
    );
    assert_eq!(pc.local.pair_state(), PairState::WrongCode);

    // The old code no longer pairs (and that try burns the new one too).
    assert_eq!(
        pair(&caller, rx.addr, Some(first)),
        failed(reason::NO_MATCH)
    );
    rx.next();
    let now = pc.local.code().expect("a code is in force");
    assert_ne!(now, "222222");
    assert!(matches!(
        pair(&caller, rx.addr, Some(now)),
        CallResult::Done { .. }
    ));
    assert!(pc.local.secret_for("phone-1").is_some());
}

#[test]
fn f009_ac001_sixth_try_in_a_minute_is_refused() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let caller = caller_peer(&MemLocal::new("Pixel", "phone-1"));
    pc.local.open_pairing();
    for i in 0..5 {
        assert_eq!(
            pair(&caller, rx.addr, Some("000000".into())),
            failed(reason::NO_MATCH),
            "try {i}"
        );
        rx.next();
    }
    let code = pc.local.code().expect("a code is in force");

    let asked = AtomicBool::new(false);
    let mut ask = |_: &str| {
        asked.store(true, Ordering::SeqCst);
        Some("000000".to_string())
    };
    assert_eq!(
        call(
            &caller,
            rx.addr,
            Request::Pair,
            &Expect::default(),
            &mut ask
        ),
        failed(reason::TOO_MANY_TRIES)
    );
    assert_eq!(rx.next(), denied(reason::TOO_MANY_TRIES, false));
    assert!(
        !asked.load(Ordering::SeqCst),
        "the 6th try never reaches the code"
    );
    assert_eq!(
        pc.local.code(),
        Some(code.clone()),
        "a refused try leaves the code"
    );
    assert_eq!(pc.local.pair_state(), PairState::TooManyTries);

    // A try exactly a minute old still counts; a millisecond later it doesn't.
    pc.now.store(T0 + 60_000, Ordering::SeqCst);
    assert_eq!(
        pair(&caller, rx.addr, Some(code.clone())),
        failed(reason::TOO_MANY_TRIES)
    );
    rx.next();
    pc.now.store(T0 + 60_001, Ordering::SeqCst);
    assert!(matches!(
        pair(&caller, rx.addr, Some(code)),
        CallResult::Done { .. }
    ));
}

#[test]
fn f009_ac001_pair_allowed_counts_per_address_and_for_all() {
    let pc = pc();
    let a: IpAddr = "10.0.0.1".parse().unwrap();
    for i in 0..5 {
        assert!(pc.peer.pair_allowed(a), "try {i}");
    }
    assert!(!pc.peer.pair_allowed(a), "the 6th from one address");
    for host in 2..=4 {
        let ip: IpAddr = format!("10.0.0.{host}").parse().unwrap();
        for _ in 0..5 {
            assert!(pc.peer.pair_allowed(ip));
        }
    }
    assert!(
        !pc.peer.pair_allowed("10.0.0.5".parse().unwrap()),
        "20 from all addresses"
    );
    pc.now.store(T0 + 60_000, Ordering::SeqCst);
    assert!(
        !pc.peer.pair_allowed("10.0.0.5".parse().unwrap()),
        "60 000 ms old still counts"
    );
    pc.now.store(T0 + 60_001, Ordering::SeqCst);
    assert!(pc.peer.pair_allowed("10.0.0.5".parse().unwrap()));
    assert!(pc.peer.pair_allowed(a));
}

#[test]
fn f009_ac001_per_address_limit_counts_the_callers_address() {
    let pc = pc();
    let one = rx(pc.peer.clone(), Some("192.168.1.10".parse().unwrap()));
    let two = rx(pc.peer.clone(), Some("192.168.1.11".parse().unwrap()));
    let caller = caller_peer(&MemLocal::new("Pixel", "phone-1"));
    pc.local.open_pairing();
    for _ in 0..5 {
        assert_eq!(
            pair(&caller, one.addr, Some("000000".into())),
            failed(reason::NO_MATCH)
        );
        one.next();
    }
    assert_eq!(
        pair(&caller, one.addr, Some("000000".into())),
        failed(reason::TOO_MANY_TRIES)
    );
    one.next();
    let code = pc.local.code();
    assert!(
        matches!(pair(&caller, two.addr, code), CallResult::Done { .. }),
        "another address still reaches the code"
    );
}

#[test]
fn f009_ac001_asks_while_pairing_is_closed_are_not_counted() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let caller = caller_peer(&MemLocal::new("Pixel", "phone-1"));
    for _ in 0..10 {
        assert_eq!(
            pair(&caller, rx.addr, Some("000000".into())),
            failed(&reason::pairing_closed(PC_NAME))
        );
        assert_eq!(rx.next(), denied(&reason::pairing_closed(PC_NAME), false));
    }
    pc.local.open_pairing();
    pc.local.close_pairing();
    assert_eq!(pc.local.pair_state(), PairState::Closed);
    assert_eq!(pc.local.code(), None);
    assert_eq!(
        pair(&caller, rx.addr, Some("000000".into())),
        failed(&reason::pairing_closed(PC_NAME))
    );
    rx.next();
    let lo: IpAddr = Ipv4Addr::LOCALHOST.into();
    for i in 0..5 {
        assert!(pc.peer.pair_allowed(lo), "try {i}: closed asks used it up");
    }
}

#[test]
fn f009_ac001_two_callers_typing_the_same_code_at_once_pair_at_most_once() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let code = pc.local.open_pairing();
    let both = Arc::new(Barrier::new(2));
    let runs: Vec<_> = ["phone-a", "phone-b"]
        .into_iter()
        .map(|device| {
            let (both, code, addr) = (both.clone(), code.clone(), rx.addr);
            thread::spawn(move || {
                let caller = caller_peer(&MemLocal::new(device, device));
                call(
                    &caller,
                    addr,
                    Request::Pair,
                    &Expect::default(),
                    &mut |_: &str| {
                        both.wait();
                        Some(code.clone())
                    },
                )
            })
        })
        .collect();
    let results: Vec<CallResult> = runs.into_iter().map(|h| h.join().unwrap()).collect();
    let done = results
        .iter()
        .filter(|r| matches!(r, CallResult::Done { .. }))
        .count();
    assert!(done <= 1, "{results:?}");
    assert!(pc.local.paired_devices().unwrap().len() <= 1);
}

// ------------------------------------------------------------------------------------------------ proofs and hellos

#[test]
fn f009_ac001_wrong_key_is_unpaired_and_the_caller_keeps_it() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let phone = MemLocal::new("Pixel", "phone-1");
    phone.save_pairing(&pc.local.device(), PC_NAME, &[7u8; 32]);
    let got = call(
        &caller_peer(&phone),
        rx.addr,
        Request::Pair,
        &Expect::default(),
        &mut no_code,
    );
    assert_eq!(got, CallResult::Unpaired);
    assert_eq!(
        phone.key_for(&pc.local.device()),
        Some([7u8; 32]),
        "the key stays until a new pairing"
    );
    assert_eq!(
        rx.next(),
        denied(&reason::not_paired("Pixel", PC_NAME), true)
    );

    // The PC holds a key for the phone, but not this one.
    pc.local.save_pairing("phone-1", "Pixel", &[9u8; 32]);
    let got = call(
        &caller_peer(&phone),
        rx.addr,
        Request::Pair,
        &Expect::default(),
        &mut no_code,
    );
    assert_eq!(got, CallResult::Unpaired);
    assert_eq!(
        rx.next(),
        denied(&reason::not_paired("Pixel", PC_NAME), true)
    );
}

#[test]
fn f009_ac001_bad_hello_is_denied_latest() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let good_key = hex(&crypto::public_key(&crypto::new_private_key()));
    let good_nonce = fresh_nonce();
    let cases = [
        ("version 1", hello_json(1, &good_key, &good_nonce)),
        ("version 3", hello_json(3, &good_key, &good_nonce)),
        ("31-byte key", hello_json(2, &good_key[..62], &good_nonce)),
        (
            "33-byte key",
            hello_json(2, &format!("{good_key}00"), &good_nonce),
        ),
        (
            "non-hex key",
            hello_json(2, &format!("zz{}", &good_key[2..]), &good_nonce),
        ),
        (
            "signed hex key",
            hello_json(2, &format!("+a{}", &good_key[2..]), &good_nonce),
        ),
        (
            "negative hex key",
            hello_json(2, &format!("-a{}", &good_key[2..]), &good_nonce),
        ),
        ("empty key", hello_json(2, "", &good_nonce)),
        (
            "31-character nonce",
            hello_json(2, &good_key, &good_nonce[..31]),
        ),
        (
            "33-character nonce",
            hello_json(2, &good_key, &format!("{good_nonce}0")),
        ),
    ];
    for (what, line) in cases {
        let mut s = TcpStream::connect(rx.addr).unwrap();
        raw_line(&mut s, &line);
        let mut link = Link::new(s).unwrap();
        assert_eq!(
            link.read(),
            Some(Msg::Denied {
                reason: reason::LATEST.into(),
                unpaired: false
            }),
            "{what}"
        );
        assert_eq!(rx.next(), denied(reason::LATEST, false), "{what}");
    }
}

#[test]
fn f009_ac001_first_line_not_hello_ends_with_nothing_sent() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    for line in [
        r#"{"t":"ok"}"#,
        r#"{"t":"pair_request"}"#,
        "not json",
        r#"{"t":"nope"}"#,
    ] {
        let mut s = TcpStream::connect(rx.addr).unwrap();
        raw_line(&mut s, line);
        let mut got = Vec::new();
        s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
        let _ = s.read_to_end(&mut got);
        assert!(
            got.is_empty(),
            "{line}: sent {:?}",
            String::from_utf8_lossy(&got)
        );
        assert_eq!(rx.next(), Served::Ended, "{line}");
    }
}

#[test]
fn f009_ac001_all_zero_key_gets_a_challenge_then_ends() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let mut s = TcpStream::connect(rx.addr).unwrap();
    raw_line(&mut s, &hello_json(2, &"00".repeat(32), &fresh_nonce()));
    let mut link = Link::new(s).unwrap();
    assert!(matches!(link.read(), Some(Msg::Challenge { .. })));
    assert_eq!(link.read(), None, "nothing after the challenge");
    assert_eq!(rx.next(), Served::Ended);
}

// ------------------------------------------------------------------------------------------------ transcript

#[test]
fn f009_ac001_scripted_phone_pairs_with_the_kotlin_transcript() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let code = pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, vector_private(0), "phone-1", "Pixel");
    assert_eq!(
        hex(&phone.public),
        VECTORS["x25519"]["keys"][0]["public"].as_str().unwrap()
    );

    let (name, device, nonce, key, tv) = phone.challenge.clone().unwrap();
    assert_eq!(name, PC_NAME);
    assert_eq!(device, pc.local.device());
    assert!(tv, "the PC says tv=1");
    assert_eq!(nonce.len(), 32);
    assert!(is_lower_hex(&nonce), "{nonce}");
    assert_eq!(key.len(), 64);
    assert!(is_lower_hex(&key), "{key}");

    phone.link.send(&Msg::PairRequest).unwrap();
    assert_eq!(phone.link.read(), Some(Msg::EnterCode));
    assert!(
        phone.rounds(&code),
        "the receiver's reveals open with the shown code"
    );
    assert_eq!(phone.link.read(), Some(Msg::Paired));

    let t = phone.transcript(false, true);
    let want = crypto::pairing_key(&phone.shared(), &t);
    assert_eq!(
        pc.local.secret_for("phone-1"),
        Some(want),
        "stored key = pairing_key(shared, transcript)"
    );

    phone.auth(&want); // checks auth_ok.mac = proof(key, "s", t)
    phone.link.send(&Msg::Ok).unwrap();
    assert_eq!(
        rx.next(),
        Served::Done {
            device: "phone-1".into(),
            name: "Pixel".into(),
            paired_now: true
        }
    );
}

#[test]
fn f009_ac001_proof_with_the_tv_bits_swapped_is_refused() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let key = [0x5au8; 32];
    pc.local.save_pairing("phone-1", "Pixel", &key);
    let mut phone = Scripted::hello(rx.addr, vector_private(1), "phone-1", "Pixel");
    let swapped = phone.transcript(true, false);
    phone
        .link
        .send(&Msg::Auth {
            mac: crypto::proof(&key, "c", &swapped),
        })
        .unwrap();
    assert_eq!(
        phone.link.read(),
        Some(Msg::Denied {
            reason: reason::not_paired("Pixel", PC_NAME),
            unpaired: true
        })
    );
    assert_eq!(
        rx.next(),
        denied(&reason::not_paired("Pixel", PC_NAME), true)
    );

    // The right bits pass.
    let mut phone = Scripted::hello(rx.addr, vector_private(1), "phone-1", "Pixel");
    phone.auth(&key);
}

// ------------------------------------------------------------------------------------------------ after auth

fn proved_phone(pc: &Pc, rx: &Rx) -> Scripted {
    let key = [0x33u8; 32];
    assert!(pc.local.save_pairing("phone-1", "Pixel", &key));
    let mut phone = Scripted::hello(rx.addr, crypto::new_private_key(), "phone-1", "Pixel");
    phone.auth(&key);
    phone
}

#[test]
fn f009_ac001_commands_after_auth_are_denied_latest_for_now() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let commands = [
        Msg::SignIn {
            values: BTreeMap::from([("cookie".to_string(), "SAPISID=abc".to_string())]),
            account: "me".into(),
        },
        Msg::BringBegin {
            size: 10,
            sha256: "00".repeat(32),
            chunks: 1,
        },
        Msg::FollowStart { state: json!({}) },
        Msg::Move {
            snapshot: json!({}),
        },
        Msg::Look { code: "abc".into() },
        Msg::Pull,
        Msg::Now,
        Msg::Remote {
            key: json!("PLAY_PAUSE"),
            value: 0,
        },
        Msg::Add {
            songs: json!([]),
            next: true,
        },
    ];
    for cmd in commands {
        let what = format!("{cmd:?}");
        let mut phone = proved_phone(&pc, &rx);
        phone.link.send(&cmd).unwrap();
        assert_eq!(
            phone.link.read(),
            Some(Msg::Denied {
                reason: reason::LATEST.into(),
                unpaired: false
            }),
            "{what}"
        );
        rx.next();
    }
}

#[test]
fn f009_ac001_sign_in_to_the_paired_pc_is_denied_until_s1_3() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let phone = MemLocal::new("Pixel", "phone-1");
    let caller = caller_peer(&phone);
    assert!(matches!(
        pair(&caller, rx.addr, Some(pc.local.open_pairing())),
        CallResult::Done { .. }
    ));
    rx.next();
    let values = BTreeMap::from([("cookie".to_string(), "SAPISID=abc".to_string())]);
    let got = call(
        &caller,
        rx.addr,
        Request::SignIn {
            values,
            account: "me".into(),
        },
        &Expect::default(),
        &mut |_: &str| None,
    );
    assert_eq!(got, failed(reason::LATEST));
}

#[test]
fn f009_ac001_caller_rules_for_sign_in_and_expect() {
    // To a receiver that is not a TV.
    let laptop = MemLocal::not_tv_receiver("Laptop", "laptop-1");
    let laptop_rx = rx(
        Arc::new(Peer::with(
            laptop as Arc<dyn Local>,
            fast(),
            peer::system_clock(),
        )),
        None,
    );
    let phone = MemLocal::new("Pixel", "phone-1");
    let caller = caller_peer(&phone);
    let values = || BTreeMap::from([("cookie".to_string(), "SAPISID=abc".to_string())]);
    let got = call(
        &caller,
        laptop_rx.addr,
        Request::SignIn {
            values: values(),
            account: "me".into(),
        },
        &Expect::default(),
        &mut |_: &str| None,
    );
    assert_eq!(got, failed(&reason::not_a_tv("Laptop")));

    // To a TV it isn't paired with: refused before any pair_request.
    let pc = pc();
    let pc_rx = rx(pc.peer.clone(), None);
    pc.local.open_pairing();
    let got = call(
        &caller,
        pc_rx.addr,
        Request::SignIn {
            values: values(),
            account: "me".into(),
        },
        &Expect::default(),
        &mut no_code,
    );
    assert_eq!(got, failed(&reason::pair_first(PC_NAME)));
    assert_eq!(pc_rx.next(), Served::Ended);
    assert_eq!(
        pc.local.pair_state(),
        PairState::Waiting,
        "no pair_request reached the PC"
    );

    // Someone else answering where another device was expected.
    let expect = Expect {
        device: Some("other".into()),
        repair: false,
    };
    let got = call(&caller, pc_rx.addr, Request::Pair, &expect, &mut no_code);
    assert_eq!(got, failed(&reason::didnt_answer(PC_NAME)));
}

// ------------------------------------------------------------------------------------------------ deadlines

fn short() -> Timing {
    Timing {
        handshake: Duration::from_millis(300),
        pair_wait: Duration::from_millis(500),
        ..fast()
    }
}

#[test]
fn f009_ac001_hello_then_nothing_is_cut_within_the_handshake() {
    let pc = pc_with(short());
    let rx = rx(pc.peer.clone(), None);
    let start = Instant::now();
    let mut s = TcpStream::connect(rx.addr).unwrap();
    raw_line(
        &mut s,
        &hello_json(
            2,
            &hex(&crypto::public_key(&crypto::new_private_key())),
            &fresh_nonce(),
        ),
    );
    reads_eof_within(&mut s, Duration::from_secs(5));
    assert!(
        start.elapsed() < Duration::from_millis(1300),
        "cut after {:?}",
        start.elapsed()
    );
    assert_eq!(rx.next(), Served::Ended);
}

#[test]
fn f009_ac001_trickled_hello_is_cut_within_the_handshake() {
    let pc = pc_with(short());
    let rx = rx(pc.peer.clone(), None);
    let start = Instant::now();
    let s = TcpStream::connect(rx.addr).unwrap();
    let mut w = s.try_clone().unwrap();
    let line = json!({"t": "hello", "name": "x".repeat(400), "device": "phone-1", "version": 2,
        "key": "00".repeat(32), "nonce": "0".repeat(32)})
    .to_string();
    thread::spawn(move || {
        for b in line.bytes() {
            if w.write_all(&[b]).is_err() {
                return;
            }
            thread::sleep(Duration::from_millis(50));
        }
    });
    let mut r = s;
    reads_eof_within(&mut r, Duration::from_secs(5));
    assert!(
        start.elapsed() < Duration::from_millis(1300),
        "cut after {:?}",
        start.elapsed()
    );
    assert_eq!(rx.next(), Served::Ended);
}

#[test]
fn f009_ac001_caller_stalled_at_the_code_is_cut_after_pair_wait_and_the_code_changes() {
    let pc = pc_with(short());
    let rx = rx(pc.peer.clone(), None);
    let first = pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, crypto::new_private_key(), "phone-1", "Pixel");
    phone.link.send(&Msg::PairRequest).unwrap();
    assert_eq!(phone.link.read(), Some(Msg::EnterCode));
    let start = Instant::now();
    let got = phone.link.read();
    let took = start.elapsed();
    assert!(
        got.is_none()
            || got
                == Some(Msg::Denied {
                    reason: reason::NO_MATCH.into(),
                    unpaired: false
                }),
        "{got:?}"
    );
    assert!(
        took >= Duration::from_millis(450),
        "cut after {took:?}: the handshake's deadline, not pair_wait's"
    );
    assert!(took < Duration::from_millis(1800), "cut after {took:?}");
    rx.next();
    let now = pc.local.code().expect("pairing stays open");
    assert_ne!(
        now, first,
        "a stalled try counts as wrong: a new code shows"
    );
}

#[test]
fn f009_ac001_proved_caller_idle_past_the_handshake_is_still_served() {
    let pc = pc_with(short());
    let rx = rx(pc.peer.clone(), None);
    let mut phone = proved_phone(&pc, &rx);
    thread::sleep(Duration::from_secs(1));
    phone.link.send(&Msg::Look { code: "abc".into() }).unwrap();
    assert_eq!(
        phone.link.read(),
        Some(Msg::Denied {
            reason: reason::LATEST.into(),
            unpaired: false
        })
    );
}

// ------------------------------------------------------------------------------------------------ wire additions

fn stream_pair() -> (TcpStream, TcpStream) {
    let l = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let c = TcpStream::connect(l.local_addr().unwrap()).unwrap();
    let (s, _) = l.accept().unwrap();
    (c, s)
}

#[test]
fn f009_ac001_receive_only_messages_decode() {
    assert!(matches!(
        wire::decode(r#"{"t":"move","snapshot":{"songs":[]}}"#),
        Some(Msg::Move { .. })
    ));
    assert_eq!(wire::decode(r#"{"t":"pull"}"#), Some(Msg::Pull));
    assert!(matches!(
        wire::decode(r#"{"t":"remote","key":"PLAY_PAUSE"}"#),
        Some(Msg::Remote { value: 0, .. })
    ));
    assert!(matches!(
        wire::decode(r#"{"t":"remote","key":"SEEK_TO","value":5000}"#),
        Some(Msg::Remote { value: 5000, .. })
    ));
    assert_eq!(wire::decode(r#"{"t":"now"}"#), Some(Msg::Now));
    assert!(matches!(
        wire::decode(r#"{"t":"add","songs":[],"next":true}"#),
        Some(Msg::Add { next: true, .. })
    ));
    assert_eq!(
        wire::decode(r#"{"t":"look","code":"x"}"#),
        Some(Msg::Look { code: "x".into() })
    );
    assert!(matches!(
        wire::decode(r#"{"t":"follow_start","state":{}}"#),
        Some(Msg::FollowStart { .. })
    ));
    assert_eq!(wire::decode(r#"{"t":"nope"}"#), None);
}

#[test]
fn f009_ac001_link_peer_ip_is_the_remote_address() {
    let (_c, s) = stream_pair();
    assert_eq!(
        Link::new(s).unwrap().peer_ip(),
        Some(IpAddr::V4(Ipv4Addr::LOCALHOST))
    );
}

#[test]
fn f009_ac001_link_timeout_ends_a_silent_read() {
    let (_c, s) = stream_pair();
    let mut link = Link::new(s).unwrap();
    link.set_timeout(Duration::from_millis(200)).unwrap();
    let start = Instant::now();
    assert_eq!(link.read(), None);
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "{:?}",
        start.elapsed()
    );
}

#[test]
fn f009_ac001_link_deadline_shuts_the_socket_both_ways() {
    let (mut c, s) = stream_pair();
    let mut link = Link::new(s).unwrap();
    link.deadline(Some(Duration::from_millis(200)));
    let start = Instant::now();
    assert_eq!(link.read(), None);
    assert!(
        start.elapsed() < Duration::from_millis(1200),
        "{:?}",
        start.elapsed()
    );
    reads_eof_within(&mut c, Duration::from_secs(2));
}

#[test]
fn f009_ac001_link_deadline_none_cancels_and_a_new_one_replaces() {
    for second in [None, Some(Duration::from_secs(5))] {
        let (mut c, s) = stream_pair();
        let mut link = Link::new(s).unwrap();
        link.deadline(Some(Duration::from_millis(150)));
        link.deadline(second);
        thread::spawn(move || {
            thread::sleep(Duration::from_millis(600));
            raw_line(&mut c, r#"{"t":"ok"}"#);
            thread::sleep(Duration::from_secs(2));
        });
        assert_eq!(link.read(), Some(Msg::Ok), "{second:?}");
    }
}

// ------------------------------------------------------------------------------------------------ gate

fn blocking_serve(ended: Arc<AtomicUsize>) -> Arc<dyn Fn(TcpStream, IpAddr) + Send + Sync> {
    Arc::new(move |mut s: TcpStream, _ip: IpAddr| {
        let mut b = [0u8; 64];
        while matches!(s.read(&mut b), Ok(n) if n > 0) {}
        ended.fetch_add(1, Ordering::SeqCst);
    })
}

#[test]
fn f009_ac001_gate_caps_three_per_address_and_six_in_all() {
    let ended = Arc::new(AtomicUsize::new(0));
    let gate = Gate::new(6, 3, blocking_serve(ended.clone()));
    let l = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let addr = l.local_addr().unwrap();
    let take = |from: &str| -> (bool, TcpStream) {
        let c = TcpStream::connect(addr).unwrap();
        let (s, _) = l.accept().unwrap();
        (gate.take(s, from.parse().unwrap()), c)
    };
    let mut held = Vec::new();
    for _ in 0..3 {
        let (ok, c) = take("10.0.0.1");
        assert!(ok);
        held.push(c);
    }
    let (ok, mut refused) = take("10.0.0.1");
    assert!(!ok, "the 4th from one address");
    reads_eof_within(&mut refused, Duration::from_secs(3));
    assert_eq!(gate.active_from("10.0.0.1".parse().unwrap()), 3);

    for _ in 0..3 {
        let (ok, c) = take("10.0.0.2");
        assert!(ok);
        held.push(c);
    }
    assert_eq!(gate.active(), 6);
    let (ok, mut refused) = take("10.0.0.3");
    assert!(!ok, "6 in all");
    reads_eof_within(&mut refused, Duration::from_secs(3));

    // Ending one frees its slot.
    drop(held.remove(0));
    wait_until("a slot freed", || gate.active() == 5);
    assert_eq!(gate.active_from("10.0.0.1".parse().unwrap()), 2);
    let (ok, c) = take("10.0.0.3");
    assert!(ok);
    held.push(c);
    assert_eq!(ended.load(Ordering::SeqCst), 1);
}

fn panicking_serve(_s: TcpStream, _ip: IpAddr) {
    panic!("serve panics on purpose")
}

#[test]
fn f009_ac001_gate_frees_the_slot_of_a_serve_that_panics() {
    let gate = Gate::new(6, 3, Arc::new(panicking_serve));
    let (mut c, s) = stream_pair();
    assert!(gate.take(s, "10.0.0.1".parse().unwrap()));
    wait_until("the slot freed", || gate.active() == 0);
    assert_eq!(gate.active_from("10.0.0.1".parse().unwrap()), 0);
    reads_eof_within(&mut c, Duration::from_secs(3));
    for _ in 0..3 {
        let (_c, s) = stream_pair();
        assert!(
            gate.take(s, "10.0.0.1".parse().unwrap()),
            "panics never use up the address's slots"
        );
        wait_until("the slot freed", || gate.active() == 0);
    }
}

// ------------------------------------------------------------------------------------------------ LAN

#[test]
fn f009_ac001_lan_is_local() {
    for ip in [
        "127.0.0.1",
        "::1",
        "10.1.2.3",
        "172.16.0.1",
        "172.31.255.255",
        "192.168.1.2",
        "169.254.1.1",
        "fe80::1",
        "fc00::1",
        "fd12::1",
        "fec0::1",
        "::ffff:192.168.1.2",
    ] {
        assert!(peer::is_local(ip.parse().unwrap()), "{ip}");
    }
    for ip in [
        "8.8.8.8",
        "172.32.0.1",
        "100.64.0.1",
        "2001:db8::1",
        "::ffff:8.8.8.8",
        "172.15.255.255",
        "11.0.0.1",
    ] {
        assert!(!peer::is_local(ip.parse().unwrap()), "{ip}");
    }
}

#[test]
fn f009_ac001_lan_same_network_and_accepts() {
    let ip = |t: &str| -> IpAddr { t.parse().unwrap() };
    let cgnat = [(ip("100.64.0.2"), 24u8)];
    assert!(peer::same_network(ip("100.64.0.5"), &cgnat));
    assert!(!peer::same_network(ip("100.64.1.5"), &cgnat));
    assert!(
        peer::same_network(ip("::ffff:100.64.0.5"), &cgnat),
        "IPv4-mapped counts as IPv4"
    );
    assert!(
        !peer::same_network(ip("100.64.0.5"), &[(ip("100.64.0.2"), 0)]),
        "prefix 0"
    );
    assert!(
        !peer::same_network(ip("2001:db8::5"), &cgnat),
        "mixed families"
    );
    assert!(
        !peer::same_network(ip("100.64.0.5"), &[(ip("2001:db8::2"), 64)]),
        "mixed families"
    );
    assert!(peer::same_network(
        ip("2001:db8::5"),
        &[(ip("2001:db8::2"), 64)]
    ));
    assert!(!peer::same_network(ip("100.64.0.5"), &[]));

    assert!(peer::accepts(ip("100.64.0.5"), &cgnat));
    assert!(peer::accepts(ip("192.168.1.2"), &[]));
    assert!(!peer::accepts(ip("8.8.8.8"), &cgnat));
}

#[test]
fn f009_ac001_lan_own_networks_skip_loopback() {
    for (ip, prefix) in peer::own_networks() {
        assert!(!ip.is_loopback(), "{ip}");
        assert!(
            prefix <= if ip.is_ipv4() { 32 } else { 128 },
            "{ip}/{prefix}"
        );
    }
    for ip in peer::own_ipv4s() {
        assert!(ip.is_private() || ip.is_link_local(), "{ip}");
    }
}

// ------------------------------------------------------------------------------------------------ server

#[test]
fn f009_ac001_server_takes_another_port_when_its_own_is_held_and_stops() {
    let _hold4 = TcpListener::bind((Ipv4Addr::UNSPECIFIED, PORT)).ok();
    let _hold6 = TcpListener::bind((Ipv6Addr::UNSPECIFIED, PORT)).ok();
    let pc = pc();
    let server = Server::start(pc.peer.clone()).expect("a free port");
    let port = server.port();
    assert_ne!(port, PORT);
    assert_ne!(port, 0);
    let to = SocketAddr::from((Ipv4Addr::LOCALHOST, port));
    // It serves: a bad hello gets an answer.
    let mut s = TcpStream::connect(to).unwrap();
    raw_line(&mut s, &hello_json(1, "", ""));
    assert!(matches!(
        Link::new(s).unwrap().read(),
        Some(Msg::Denied { .. })
    ));
    server.stop();
    assert!(
        TcpStream::connect_timeout(&to, Duration::from_secs(5)).is_err(),
        "the port refuses after stop"
    );
}

#[test]
fn f009_ac001_server_reaches_ipv4_through_its_dual_stack_listener() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).unwrap();
    let mut s = TcpStream::connect((Ipv4Addr::LOCALHOST, server.port())).unwrap();
    raw_line(&mut s, r#"{"t":"ok"}"#);
    reads_eof_within(&mut s, Duration::from_secs(5));
    if let Ok(mut s6) = TcpStream::connect((Ipv6Addr::LOCALHOST, server.port())) {
        raw_line(&mut s6, &hello_json(1, "", ""));
        assert!(
            matches!(Link::new(s6).unwrap().read(), Some(Msg::Denied { .. })),
            "IPv6 loopback served too"
        );
    }
}

// ------------------------------------------------------------------------------------------------ PairingCode, new_code

#[test]
fn f009_ac001_pairing_code_new_code_after_every_try() {
    let codes = fixed_codes();
    assert_eq!(codes.value(), None);
    assert_eq!(codes.open(), "111111");
    assert_eq!(codes.value().as_deref(), Some("111111"));

    // A stale code changes nothing, matched or not.
    assert!(!codes.ended("999999", false));
    assert!(!codes.ended("999999", true));
    assert_eq!(codes.value().as_deref(), Some("111111"));

    // Wrong: a new code.
    assert!(!codes.ended("111111", false));
    assert_eq!(codes.value().as_deref(), Some("222222"));
    assert!(
        !codes.ended("111111", true),
        "the old code is no longer in force"
    );
    assert_eq!(codes.value().as_deref(), Some("222222"));

    // Right: no code any more.
    assert!(codes.ended("222222", true));
    assert_eq!(codes.value(), None);
    assert!(!codes.ended("222222", true), "used once");

    assert_eq!(codes.open(), "333333");
    codes.close();
    assert_eq!(codes.value(), None);
    assert!(!codes.ended("333333", true), "closed");
}

#[test]
fn f009_ac001_new_code_is_six_digits_in_range() {
    let mut seen = std::collections::HashSet::new();
    for _ in 0..10_000 {
        let c = peer::new_code();
        assert_eq!(c.len(), 6, "{c}");
        assert!(c.bytes().all(|b| b.is_ascii_digit()), "{c}");
        let n: u32 = c.parse().unwrap();
        assert!((100_000..=999_999).contains(&n), "{c}");
        seen.insert(c);
    }
    assert!(seen.len() > 9_000, "codes repeat too often: {}", seen.len());
    let real = PairingCode::new();
    let c = real.open();
    assert_eq!(c.len(), 6);
    assert_eq!(real.value(), Some(c));
}

// ------------------------------------------------------------------------------------------------ PcLocal

struct Dir(PathBuf);

impl Dir {
    fn new() -> Dir {
        static N: AtomicU64 = AtomicU64::new(0);
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let p = std::env::temp_dir().join(format!(
            "prism-link-peer-{}-{nanos}-{}",
            std::process::id(),
            N.fetch_add(1, Ordering::SeqCst)
        ));
        std::fs::create_dir_all(&p).unwrap();
        Dir(p)
    }
}

impl Drop for Dir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn is_uuid_v4(t: &str) -> bool {
    let parts: Vec<&str> = t.split('-').collect();
    parts.iter().map(|p| p.len()).collect::<Vec<_>>() == [8, 4, 4, 4, 12]
        && parts.iter().all(|p| is_lower_hex(p))
        && t.as_bytes()[14] == b'4'
        && matches!(t.as_bytes()[19], b'8' | b'9' | b'a' | b'b')
}

#[test]
fn f009_ac001_pc_device_is_a_v4_uuid_stable_across_reopening() {
    let dir = Dir::new();
    let path = dir.0.join("prism.db");
    let open = || {
        let db = Arc::new(Mutex::new(Db::open(&path).unwrap()));
        PcLocal::open(db, PC_NAME).unwrap()
    };
    let first = open();
    let id = first.device();
    assert!(is_uuid_v4(&id), "{id}");
    assert_eq!(first.name(), PC_NAME);
    assert!(first.is_tv());
    drop(first);
    assert_eq!(open().device(), id);
    let other = PcLocal::open(mem_db(), PC_NAME).unwrap().device();
    assert!(is_uuid_v4(&other));
    assert_ne!(other, id, "a new database gets a new id");
}

fn prefs_rows(db: &Arc<Mutex<Db>>) -> Vec<(String, String, i64, i64)> {
    let db = db.lock().unwrap();
    let mut q = db
        .conn()
        .prepare("SELECT key, value, changed_at, deleted FROM prefs WHERE store = ?1 ORDER BY key")
        .unwrap();
    q.query_map([PREFS_STORE], |r| {
        Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?))
    })
    .unwrap()
    .map(Result::unwrap)
    .collect()
}

#[test]
fn f009_ac001_pc_keys_live_in_prefs_as_android_writes_them() {
    let pc = pc();
    let me = pc.local.device();
    assert!(pc.local.save_pairing("phone-1", "Pixel", &[0xab; 32]));
    let t = T0 as i64;
    assert_eq!(
        prefs_rows(&pc.db),
        vec![
            (
                "k:phone-1".to_string(),
                format!("s:{}", "ab".repeat(32)),
                t,
                0
            ),
            ("me".to_string(), format!("s:{me}"), t, 0),
            ("n:phone-1".to_string(), "s:Pixel".to_string(), t, 0),
        ]
    );
    assert_eq!(pc.local.secret_for("phone-1"), Some([0xab; 32]));

    // Pairing again replaces, one row each.
    pc.now.store(T0 + 5, Ordering::SeqCst);
    assert!(pc.local.save_pairing("phone-1", "Pixel 9", &[0xcd; 32]));
    let rows = prefs_rows(&pc.db);
    assert_eq!(rows.len(), 3);
    assert_eq!(
        rows[0],
        (
            "k:phone-1".to_string(),
            format!("s:{}", "cd".repeat(32)),
            t + 5,
            0
        )
    );
    assert_eq!(
        rows[2],
        ("n:phone-1".to_string(), "s:Pixel 9".to_string(), t + 5, 0)
    );
    assert_eq!(pc.local.secret_for("phone-1"), Some([0xcd; 32]));

    pc.local.forget("phone-1").unwrap();
    assert_eq!(
        prefs_rows(&pc.db),
        vec![("me".to_string(), format!("s:{me}"), t, 0)]
    );
    assert_eq!(pc.local.secret_for("phone-1"), None);
    assert!(pc.local.paired_devices().unwrap().is_empty());
}

#[test]
fn f009_ac001_pc_malformed_key_rows_give_none() {
    let pc = pc();
    let bad = [
        format!("s:{}", "a".repeat(63)),
        format!("s:{}", "a".repeat(65)),
        format!("s:{}", "z".repeat(64)),
        "a".repeat(64), // no type prefix
        format!("i:{}", "a".repeat(64)),
        String::new(),
    ];
    for (i, value) in bad.iter().enumerate() {
        let device = format!("bad-{i}");
        pc.db
            .lock()
            .unwrap()
            .conn()
            .execute(
                "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES (?1, ?2, ?3, 0, 0)",
                [PREFS_STORE, &format!("k:{device}"), value],
            )
            .unwrap();
        assert_eq!(pc.local.secret_for(&device), None, "{value:?}");
    }
    assert_eq!(pc.local.secret_for("never-paired"), None);
}

#[test]
fn f009_ac001_pc_paired_devices_sorted_by_lowercased_name() {
    let pc = pc();
    pc.local.save_pairing("d1", "beta", &[1; 32]);
    pc.local.save_pairing("d2", "Alpha", &[2; 32]);
    pc.local.save_pairing("d3", "Charlie", &[3; 32]);
    assert_eq!(
        pc.local.paired_devices().unwrap(),
        vec![
            ("d2".to_string(), "Alpha".to_string()),
            ("d1".to_string(), "beta".to_string()),
            ("d3".to_string(), "Charlie".to_string()),
        ]
    );
}

#[test]
fn f009_ac001_hello_names_are_cut_to_60_and_blank_is_another_device() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let cases = [
        ("phone-long", "x".repeat(100), "x".repeat(60)),
        (
            "phone-pair",
            format!("{}😀", "a".repeat(59)),
            "a".repeat(59),
        ),
        ("phone-trim", "  Pixel  ".to_string(), "Pixel".to_string()),
        (
            "phone-blank",
            "   ".to_string(),
            reason::ANOTHER_DEVICE.to_string(),
        ),
    ];
    for (device, name, stored) in cases {
        let code = pc.local.open_pairing();
        let caller = caller_peer(&MemLocal::new(&name, device));
        assert!(
            matches!(pair(&caller, rx.addr, Some(code)), CallResult::Done { .. }),
            "{device}"
        );
        rx.next();
        assert_eq!(
            pc.local.pair_state(),
            PairState::Paired {
                device: device.into(),
                name: stored.clone()
            }
        );
        let rows = pc.local.paired_devices().unwrap();
        assert!(
            rows.contains(&(device.to_string(), stored.clone())),
            "{device}: {rows:?}"
        );
    }
}

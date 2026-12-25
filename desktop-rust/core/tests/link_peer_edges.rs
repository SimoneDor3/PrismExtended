//! Awkward cases for the PC's link server and pairing (plan S1.2, F-009 AC-001): empty, wrong, too much, twice, at
//! once and without access. Expected behaviour is the plan's S1.2 interface (`build/mvp/plan.md`, S1.2), which ports
//! Kotlin's `HandoffPeer.serve`, `PairingCode`, `LinkGate` and `Handoff.startServer`. Same interface as
//! `tests/link_peer.rs`; loopback only.

use prism_core::db::Db;
use prism_core::link::crypto::{self, SealedChannel, Transcript, passkey};
use prism_core::link::peer::{
    self, CallResult, Clock, Expect, Local, PairState, PairingCode, PcLocal, Peer, Request, Served,
    Server, Timing, reason,
};
use prism_core::link::wire::{Link, Msg, PLAIN_MAX_LINE};
use serde_json::json;
use std::collections::{BTreeMap, HashMap};
use std::io::{ErrorKind, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Barrier, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const PC_NAME: &str = "Test PC";
const T0: u64 = 1_765_000_000_000;

// ------------------------------------------------------------------------------------------------ helpers

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn unhex(t: &str) -> Vec<u8> {
    (0..t.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&t[i..i + 2], 16).unwrap())
        .collect()
}

fn key32(t: &str) -> [u8; 32] {
    unhex(t).try_into().expect("32 bytes")
}

fn fresh_nonce() -> String {
    hex(&crypto::new_private_key()[..16])
}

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

/// "111111", "222222", … "999999", then 100000 + 1013·n.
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

fn pc() -> Pc {
    let db = mem_db();
    let (now, clock) = fixed_clock(T0);
    let local = Arc::new(
        PcLocal::with(db.clone(), PC_NAME, clock.clone(), fixed_codes()).expect("PcLocal"),
    );
    let peer = Arc::new(Peer::with(local.clone() as Arc<dyn Local>, fast(), clock));
    Pc {
        local,
        peer,
        db,
        now,
    }
}

/// A caller's side, in memory.
struct MemLocal {
    name: String,
    device: String,
    keys: Mutex<HashMap<String, [u8; 32]>>,
}

impl MemLocal {
    fn new(name: &str, device: &str) -> Arc<MemLocal> {
        Arc::new(MemLocal {
            name: name.into(),
            device: device.into(),
            keys: Mutex::new(HashMap::new()),
        })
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
}

fn caller_peer(local: &Arc<MemLocal>) -> Peer {
    Peer::with(
        local.clone() as Arc<dyn Local>,
        fast(),
        peer::system_clock(),
    )
}

/// A receiver standing in for the PC that records what reaches its `sign_in` and `bring` hooks. It holds [REC_KEY] for
/// "phone-1" and takes no pairing.
const REC_KEY: [u8; 32] = [0x44; 32];

/// What reached `sign_in`: values, account, from.
type SignInCall = (BTreeMap<String, String>, String, String);
/// What reached `bring`: size, sha256, chunks, from, from_tv.
type BringCall = (i64, String, i32, String, bool);

#[derive(Default)]
struct RecLocal {
    sign_ins: Mutex<Vec<SignInCall>>,
    brings: Mutex<Vec<BringCall>>,
}

impl Local for RecLocal {
    fn name(&self) -> String {
        "Rec PC".into()
    }
    fn device(&self) -> String {
        "rec-pc".into()
    }
    fn is_tv(&self) -> bool {
        true
    }
    fn secret_for(&self, device: &str) -> Option<[u8; 32]> {
        (device == "phone-1").then_some(REC_KEY)
    }
    fn save_pairing(&self, _device: &str, _name: &str, _key: &[u8; 32]) -> bool {
        false
    }
    fn takes_pairing(&self) -> bool {
        false
    }
    fn pairing_code(&self, _from: &str) -> Option<String> {
        None
    }
    fn sign_in(
        &self,
        values: &BTreeMap<String, String>,
        account: &str,
        from: &str,
    ) -> Option<String> {
        self.sign_ins
            .lock()
            .unwrap()
            .push((values.clone(), account.into(), from.into()));
        None
    }
    fn bring(
        &self,
        link: &mut Link,
        size: i64,
        sha256: &str,
        chunks: i32,
        from: &str,
        from_tv: bool,
    ) {
        self.brings
            .lock()
            .unwrap()
            .push((size, sha256.into(), chunks, from.into(), from_tv));
        let _ = link.send(&Msg::Denied {
            reason: "recorded".into(),
            unpaired: false,
        });
    }
}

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

fn pair(caller: &Peer, addr: SocketAddr, code: Option<String>) -> CallResult {
    caller.request(
        &mut connect(addr),
        Request::Pair,
        &Expect::default(),
        &mut |_: &str| code.clone(),
    )
}

fn no_code(_: &str) -> Option<String> {
    panic!("asked for a code it should not need")
}

fn denied_msg(reason: &str, unpaired: bool) -> Msg {
    Msg::Denied {
        reason: reason.into(),
        unpaired,
    }
}

fn raw_line(s: &mut TcpStream, line: &str) {
    s.write_all(line.as_bytes()).unwrap();
    s.write_all(b"\n").unwrap();
    s.flush().unwrap();
}

/// Everything the other side sends until it closes (5 s at most).
fn read_all(s: &mut TcpStream) -> Vec<u8> {
    let mut got = Vec::new();
    s.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
    let _ = s.read_to_end(&mut got);
    got
}

/// True when the other side closed within [within]; false when it is still open.
fn closed_within(s: &mut TcpStream, within: Duration) -> bool {
    s.set_read_timeout(Some(within)).unwrap();
    let mut b = [0u8; 4096];
    loop {
        match s.read(&mut b) {
            Ok(0) => return true,
            Ok(_) => continue,
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {
                return false;
            }
            Err(_) => return true,
        }
    }
}

fn hello_line(name: &str, device: &str, key: &str, nonce: &str, tv: bool) -> String {
    json!({"t": "hello", "name": name, "device": device, "version": 2, "key": key, "nonce": nonce, "tv": tv, "kind": "phone"})
        .to_string()
}

/// A phone built only on S0.5's wire and crypto.
struct Scripted {
    link: Link,
    private: [u8; 32],
    public: [u8; 32],
    nonce: String,
    device: String,
    tv: bool,
    their_device: String,
    their_nonce: String,
    their_key: String,
}

impl Scripted {
    fn hello(addr: SocketAddr, device: &str, name: &str, tv: bool) -> Scripted {
        let mut link = connect(addr);
        let private = crypto::new_private_key();
        let public = crypto::public_key(&private);
        let nonce = fresh_nonce();
        link.send(&Msg::Hello {
            name: name.into(),
            device: device.into(),
            version: 2,
            key: hex(&public),
            nonce: nonce.clone(),
            tv,
        })
        .unwrap();
        let Some(Msg::Challenge {
            device: their_device,
            nonce: their_nonce,
            key: their_key,
            ..
        }) = link.read()
        else {
            panic!("expected a challenge");
        };
        Scripted {
            link,
            private,
            public,
            nonce,
            device: device.into(),
            tv,
            their_device,
            their_nonce,
            their_key,
        }
    }

    fn shared(&self) -> [u8; 32] {
        crypto::shared(&self.private, &key32(&self.their_key)).expect("a real key")
    }

    fn transcript(&self) -> String {
        Transcript {
            caller_device: self.device.clone(),
            receiver_device: self.their_device.clone(),
            caller_key: hex(&self.public),
            receiver_key: self.their_key.clone(),
            caller_nonce: self.nonce.clone(),
            receiver_nonce: self.their_nonce.clone(),
            caller_tv: self.tv,
            receiver_tv: true,
        }
        .text()
    }

    fn send_auth(&mut self, key: &[u8; 32]) {
        let t = self.transcript();
        self.link
            .send(&Msg::Auth {
                mac: crypto::proof(key, "c", &t),
            })
            .unwrap();
    }

    /// Proves [key], checks `auth_ok`, opens the sealed channel.
    fn auth(&mut self, key: &[u8; 32]) {
        self.send_auth(key);
        let t = self.transcript();
        match self.link.read() {
            Some(Msg::AuthOk { mac }) => assert_eq!(mac, crypto::proof(key, "s", &t)),
            other => panic!("expected auth_ok, got {other:?}"),
        }
        let (to_receiver, to_caller) = crypto::session_keys(&self.shared(), key, &t);
        self.link
            .set_channel(SealedChannel::new(to_receiver, to_caller));
    }

    /// The caller's `confirmCode` rounds; false when the receiver's reveal does not open.
    fn rounds(&mut self, code: &str) -> bool {
        let (own, other) = (self.public, key32(&self.their_key));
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

    fn ask_to_pair(&mut self) {
        self.link.send(&Msg::PairRequest).unwrap();
        assert_eq!(self.link.read(), Some(Msg::EnterCode));
    }
}

fn rec_rx() -> (Arc<RecLocal>, Rx) {
    let rec = Arc::new(RecLocal::default());
    let peer = Arc::new(Peer::with(
        rec.clone() as Arc<dyn Local>,
        fast(),
        peer::system_clock(),
    ));
    (rec, rx(peer, None))
}

fn utf16_len(s: &str) -> usize {
    s.encode_utf16().count()
}

// ------------------------------------------------------------------------------------------------ empty

#[test]
fn edge_connect_and_close_at_once_or_an_empty_line_ends_with_nothing_sent() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    drop(TcpStream::connect(rx.addr).unwrap());
    assert_eq!(rx.next(), Served::Ended, "closed before any byte");

    let mut s = TcpStream::connect(rx.addr).unwrap();
    raw_line(&mut s, "");
    assert!(read_all(&mut s).is_empty(), "an empty line gets no answer");
    assert_eq!(rx.next(), Served::Ended);

    // Half-closed after a partial hello: no line ever ends.
    let mut s = TcpStream::connect(rx.addr).unwrap();
    s.write_all(br#"{"t":"hello","name":"#).unwrap();
    s.shutdown(std::net::Shutdown::Write).unwrap();
    assert!(read_all(&mut s).is_empty());
    assert_eq!(rx.next(), Served::Ended);

    // And it still serves.
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.link.send(&Msg::PairRequest).unwrap();
    assert_eq!(
        phone.link.read(),
        Some(denied_msg(&reason::pairing_closed(PC_NAME), false))
    );
}

#[test]
fn edge_hello_with_empty_or_missing_key_and_nonce_is_denied_latest() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let key = hex(&crypto::public_key(&crypto::new_private_key()));
    let cases = [
        (
            "empty nonce",
            hello_line("Pixel", "phone-1", &key, "", false),
        ),
        (
            "no key, no nonce",
            json!({"t": "hello", "name": "Pixel", "device": "phone-1"}).to_string(),
        ),
        (
            "no nonce",
            json!({"t": "hello", "name": "Pixel", "device": "phone-1", "key": key}).to_string(),
        ),
    ];
    for (what, line) in cases {
        let mut s = TcpStream::connect(rx.addr).unwrap();
        raw_line(&mut s, &line);
        assert_eq!(
            Link::new(s).unwrap().read(),
            Some(denied_msg(reason::LATEST, false)),
            "{what}"
        );
        assert_eq!(
            rx.next(),
            Served::Denied {
                reason: reason::LATEST.into(),
                unpaired: false
            },
            "{what}"
        );
    }
}

#[test]
fn edge_pair_request_to_a_fresh_pc_is_closed_and_stores_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    assert_eq!(pc.local.pair_state(), PairState::Closed);
    assert_eq!(pc.local.code(), None);
    let phone = MemLocal::new("Pixel", "phone-1");
    assert_eq!(
        caller_peer(&phone).request(
            &mut connect(rx.addr),
            Request::Pair,
            &Expect::default(),
            &mut no_code
        ),
        CallResult::Failed {
            reason: reason::pairing_closed(PC_NAME)
        }
    );
    rx.next();
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert_eq!(phone.key_for(&pc.local.device()), None);
}

// ------------------------------------------------------------------------------------------------ wrong

#[test]
fn edge_garbage_in_place_of_a_commit_burns_the_code_and_stores_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let first = pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.ask_to_pair();
    phone.link.send(&Msg::Ok).unwrap();
    let got = phone.link.read();
    assert!(
        got.is_none() || got == Some(denied_msg(reason::NO_MATCH, false)),
        "{got:?}"
    );
    let served = rx.next();
    assert!(!matches!(served, Served::Done { .. }), "{served:?}");
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert_eq!(pc.local.secret_for("phone-1"), None);
    let now = pc.local.code().expect("pairing stays open");
    assert_ne!(now, first, "a failed try shows a new code");
}

#[test]
fn edge_phone_gone_after_enter_code_counts_as_a_wrong_try() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let first = pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.ask_to_pair();
    assert!(matches!(pc.local.pair_state(), PairState::Asking { .. }));
    drop(phone);
    let served = rx.next();
    assert!(!matches!(served, Served::Done { .. }), "{served:?}");
    assert_ne!(pc.local.code().expect("still open"), first);
    assert_eq!(pc.local.pair_state(), PairState::WrongCode);
    assert!(pc.local.paired_devices().unwrap().is_empty());
}

#[test]
fn edge_a_reveal_that_does_not_open_its_commit_gets_no_reveal_back() {
    // The receiver checks each of the caller's reveals before revealing its own: else a caller could read the code's
    // bits one round at a time.
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let first = pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.ask_to_pair();
    let (own, other) = (phone.public, key32(&phone.their_key));
    let n = [1u8; 16];
    phone
        .link
        .send(&Msg::Commit {
            c: passkey::commit(&n, "c", &own, &other, 0),
        })
        .unwrap();
    assert!(matches!(phone.link.read(), Some(Msg::Commit { .. })));
    phone
        .link
        .send(&Msg::Reveal { n: hex(&[2u8; 16]) })
        .unwrap();
    let got = phone.link.read();
    assert!(
        !matches!(got, Some(Msg::Reveal { .. })),
        "the receiver revealed after a bad reveal"
    );
    assert!(!matches!(rx.next(), Served::Done { .. }));
    assert_ne!(pc.local.code().expect("still open"), first);
    assert!(pc.local.paired_devices().unwrap().is_empty());
}

#[test]
fn edge_wrong_mac_after_paired_ends_without_auth_ok() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let code = pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.ask_to_pair();
    assert!(phone.rounds(&code));
    assert_eq!(phone.link.read(), Some(Msg::Paired));
    phone.send_auth(&[0u8; 32]);
    assert_eq!(phone.link.read(), None, "nothing answered");
    assert_eq!(rx.next(), Served::Ended);
}

#[test]
fn edge_empty_or_non_hex_mac_from_a_paired_phone_is_unpaired() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    assert!(pc.local.save_pairing("phone-1", "Pixel", &[0x33; 32]));
    for mac in ["", "zz", &"0".repeat(64), &"0".repeat(10_000)] {
        let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
        phone.link.send(&Msg::Auth { mac: mac.into() }).unwrap();
        assert_eq!(
            phone.link.read(),
            Some(denied_msg(&reason::not_paired("Pixel", PC_NAME), true)),
            "mac of {} chars",
            mac.len()
        );
        rx.next();
    }
    assert!(
        pc.local.secret_for("phone-1").is_some(),
        "a bad proof never drops the PC's key"
    );
}

#[test]
fn edge_bring_hears_whether_the_caller_said_tv() {
    let (rec, rx) = rec_rx();
    for tv in [false, true] {
        let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", tv);
        phone.auth(&REC_KEY);
        phone
            .link
            .send(&Msg::BringBegin {
                size: 10,
                sha256: "ab".repeat(32),
                chunks: 1,
            })
            .unwrap();
        assert_eq!(phone.link.read(), Some(denied_msg("recorded", false)));
        rx.next();
    }
    let got = rec.brings.lock().unwrap().clone();
    assert_eq!(
        got,
        vec![
            (10, "ab".repeat(32), 1, "Pixel".into(), false),
            (10, "ab".repeat(32), 1, "Pixel".into(), true),
        ]
    );
}

// ------------------------------------------------------------------------------------------------ too much

#[test]
fn edge_a_huge_hello_name_is_cut_to_60_utf16_units() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let cases = [
        ("phone-a", "y".repeat(10_000), "y".repeat(60)),
        ("phone-b", "😀".repeat(100), "😀".repeat(30)),
        (
            "phone-c",
            format!("{}é", "a".repeat(59)),
            format!("{}é", "a".repeat(59)),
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
        let rows = pc.local.paired_devices().unwrap();
        let got = rows
            .iter()
            .find(|(d, _)| d == device)
            .map(|(_, n)| n.clone());
        assert_eq!(got.as_deref(), Some(stored.as_str()), "{device}");
        assert!(utf16_len(&stored) <= 60);
    }
}

#[test]
fn edge_a_hello_past_the_line_limit_ends_and_the_server_keeps_serving() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let mut s = TcpStream::connect(rx.addr).unwrap();
    let key = hex(&crypto::public_key(&crypto::new_private_key()));
    let line = hello_line(
        &"x".repeat(PLAIN_MAX_LINE + 10),
        "phone-1",
        &key,
        &fresh_nonce(),
        false,
    );
    // The receiver may close mid-write; a failed write is fine.
    let _ = s.write_all(line.as_bytes());
    let _ = s.write_all(b"\n");
    let got = read_all(&mut s);
    assert!(
        got.is_empty(),
        "answered a line past the limit: {:?}",
        String::from_utf8_lossy(&got[..got.len().min(200)])
    );
    assert_eq!(rx.next(), Served::Ended);
    let _phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
}

#[test]
fn edge_sign_in_account_is_cut_to_200_utf16_units_and_values_pass_unchanged() {
    let (rec, rx) = rec_rx();
    let values = BTreeMap::from([
        (
            "cookie".to_string(),
            format!("SAPISID={}", "c".repeat(5000)),
        ),
        ("visitor_data".to_string(), "v\"x\\y\n".to_string()),
    ]);
    let accounts = [
        ("a".repeat(500), "a".repeat(200)),
        (format!("{}😀", "b".repeat(199)), "b".repeat(199)),
        ("short".to_string(), "short".to_string()),
        (String::new(), String::new()),
    ];
    for (account, _) in &accounts {
        let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
        phone.auth(&REC_KEY);
        phone
            .link
            .send(&Msg::SignIn {
                values: values.clone(),
                account: account.clone(),
            })
            .unwrap();
        let _ = phone.link.read();
        let served = rx.next();
        assert!(matches!(served, Served::Done { .. }), "{served:?}");
    }
    let got = rec.sign_ins.lock().unwrap().clone();
    assert_eq!(got.len(), accounts.len());
    for ((v, account, from), (_, want)) in got.iter().zip(&accounts) {
        assert_eq!(v, &values);
        assert_eq!(account, want);
        assert_eq!(from, "Pixel");
    }
}

#[test]
fn edge_ten_thousand_asks_over_fifty_minutes_allow_twenty_a_minute() {
    let pc = pc();
    for minute in 0..50u64 {
        pc.now.store(T0 + minute * 60_001, Ordering::SeqCst);
        let mut allowed = 0;
        for host in 0..200u32 {
            let ip = IpAddr::V4(Ipv4Addr::from(0x0a00_0000 + host));
            if pc.peer.pair_allowed(ip) {
                allowed += 1;
            }
        }
        assert_eq!(allowed, 20, "minute {minute}");
    }
}

// ------------------------------------------------------------------------------------------------ twice

#[test]
fn edge_a_second_command_after_auth_is_never_dispatched() {
    let (rec, rx) = rec_rx();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.auth(&REC_KEY);
    phone.link.send(&Msg::Look { code: "x".into() }).unwrap();
    assert_eq!(phone.link.read(), Some(denied_msg(reason::LATEST, false)));
    let _ = phone.link.send(&Msg::SignIn {
        values: BTreeMap::from([("cookie".to_string(), "x".to_string())]),
        account: "me".into(),
    });
    assert_eq!(phone.link.read(), None, "one command per connection");
    assert!(matches!(rx.next(), Served::Done { .. }));
    assert!(rec.sign_ins.lock().unwrap().is_empty());
}

#[test]
fn edge_hello_twice_is_not_a_pairing_or_a_proof() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    pc.local.open_pairing();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    let again = Msg::Hello {
        name: "Pixel".into(),
        device: "phone-1".into(),
        version: 2,
        key: hex(&phone.public),
        nonce: phone.nonce.clone(),
        tv: false,
    };
    phone.link.send(&again).unwrap();
    let got = phone.link.read();
    assert!(
        !matches!(
            got,
            Some(Msg::EnterCode | Msg::AuthOk { .. } | Msg::Challenge { .. })
        ),
        "{got:?}"
    );
    assert!(!matches!(rx.next(), Served::Done { .. }));
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert_eq!(pc.local.pair_state(), PairState::Waiting);
}

#[test]
fn edge_pairing_the_same_phone_again_replaces_the_key() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let old = MemLocal::new("Pixel", "phone-1");
    assert!(matches!(
        pair(&caller_peer(&old), rx.addr, Some(pc.local.open_pairing())),
        CallResult::Done { .. }
    ));
    rx.next();
    let old_key = old.key_for(&pc.local.device()).unwrap();

    // The phone lost its key (reinstalled) and pairs again under the same id.
    let new = MemLocal::new("Pixel 9", "phone-1");
    assert!(matches!(
        pair(&caller_peer(&new), rx.addr, Some(pc.local.open_pairing())),
        CallResult::Done { .. }
    ));
    rx.next();
    let new_key = new.key_for(&pc.local.device()).unwrap();
    assert_ne!(old_key, new_key);
    assert_eq!(pc.local.secret_for("phone-1"), Some(new_key));
    assert_eq!(
        pc.local.paired_devices().unwrap(),
        vec![("phone-1".to_string(), "Pixel 9".to_string())]
    );

    // The old key no longer proves.
    assert_eq!(
        caller_peer(&old).request(
            &mut connect(rx.addr),
            Request::Pair,
            &Expect::default(),
            &mut no_code
        ),
        CallResult::Unpaired
    );
}

#[test]
fn edge_forget_twice_or_unknown_is_ok() {
    let pc = pc();
    assert!(pc.local.save_pairing("phone-1", "Pixel", &[1; 32]));
    pc.local.forget("phone-1").unwrap();
    pc.local.forget("phone-1").unwrap();
    pc.local.forget("never-paired").unwrap();
    pc.local.forget("").unwrap();
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert!(!pc.local.device().is_empty(), "me survives");
}

#[test]
fn edge_two_servers_at_once_take_different_ports_and_both_serve() {
    let one = pc();
    let two = pc();
    let a = Server::start(one.peer.clone()).expect("first");
    let b = Server::start(two.peer.clone()).expect("second");
    assert_ne!(a.port(), b.port());
    for (port, name) in [(a.port(), PC_NAME), (b.port(), PC_NAME)] {
        let mut link = connect(SocketAddr::from((Ipv4Addr::LOCALHOST, port)));
        link.send(&Msg::Hello {
            name: "Pixel".into(),
            device: "phone-1".into(),
            version: 2,
            key: hex(&crypto::public_key(&crypto::new_private_key())),
            nonce: fresh_nonce(),
            tv: false,
        })
        .unwrap();
        assert!(
            matches!(link.read(), Some(Msg::Challenge { name: n, .. }) if n == name),
            "port {port}"
        );
    }
    a.stop();
    b.stop();
}

#[test]
fn edge_open_and_close_pairing_twice() {
    let pc = pc();
    pc.local.close_pairing();
    pc.local.close_pairing();
    assert_eq!(pc.local.pair_state(), PairState::Closed);
    assert_eq!(pc.local.code(), None);
    let a = pc.local.open_pairing();
    assert_eq!(pc.local.code().as_deref(), Some(a.as_str()));
    let b = pc.local.open_pairing();
    assert_eq!(
        pc.local.code().as_deref(),
        Some(b.as_str()),
        "the shown code is in force"
    );
    assert_eq!(pc.local.pair_state(), PairState::Waiting);
}

// ------------------------------------------------------------------------------------------------ at once

#[test]
fn edge_pair_allowed_from_many_threads_at_once_keeps_both_caps() {
    let first = pc();
    let one: IpAddr = "10.9.9.9".parse().unwrap();
    let start = Arc::new(Barrier::new(50));
    let yes = Arc::new(AtomicUsize::new(0));
    let runs: Vec<_> = (0..50)
        .map(|_| {
            let (peer, start, yes) = (first.peer.clone(), start.clone(), yes.clone());
            thread::spawn(move || {
                start.wait();
                if peer.pair_allowed(one) {
                    yes.fetch_add(1, Ordering::SeqCst);
                }
            })
        })
        .collect();
    runs.into_iter().for_each(|h| h.join().unwrap());
    assert_eq!(yes.load(Ordering::SeqCst), 5, "one address");

    let pc = pc();
    let start = Arc::new(Barrier::new(100));
    let per: Arc<Mutex<HashMap<IpAddr, usize>>> = Arc::default();
    let runs: Vec<_> = (0..100u32)
        .map(|i| {
            let (peer, start, per) = (pc.peer.clone(), start.clone(), per.clone());
            thread::spawn(move || {
                let ip = IpAddr::V4(Ipv4Addr::new(10, 0, 0, (i % 10) as u8 + 1));
                start.wait();
                if peer.pair_allowed(ip) {
                    *per.lock().unwrap().entry(ip).or_default() += 1;
                }
            })
        })
        .collect();
    runs.into_iter().for_each(|h| h.join().unwrap());
    let per = per.lock().unwrap();
    assert_eq!(per.values().sum::<usize>(), 20, "all addresses: {per:?}");
    assert!(per.values().all(|&n| n <= 5), "{per:?}");
}

#[test]
fn edge_another_phones_wrong_try_while_typing_makes_the_typed_code_stale() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let shown = pc.local.open_pairing();
    let a = MemLocal::new("Pixel", "phone-a");
    let b = caller_peer(&MemLocal::new("Galaxy", "phone-b"));
    let addr = rx.addr;
    let got = caller_peer(&a).request(
        &mut connect(addr),
        Request::Pair,
        &Expect::default(),
        &mut |_: &str| {
            // While phone A types, phone B gets it wrong: a new code shows.
            assert_eq!(
                pair(&b, addr, Some("000000".into())),
                CallResult::Failed {
                    reason: reason::NO_MATCH.into()
                }
            );
            Some(shown.clone())
        },
    );
    assert_eq!(
        got,
        CallResult::Failed {
            reason: reason::NO_MATCH.into()
        }
    );
    rx.next();
    rx.next();
    assert_eq!(a.key_for(&pc.local.device()), None);
    assert!(pc.local.paired_devices().unwrap().is_empty());
}

#[test]
fn edge_server_holds_three_from_one_address_and_closes_the_rest_at_once() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).unwrap();
    let to = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    let mut held = Vec::new();
    for _ in 0..3 {
        held.push(TcpStream::connect(to).unwrap());
        thread::sleep(Duration::from_millis(50));
    }
    for i in 0..3 {
        let mut extra = TcpStream::connect(to).unwrap();
        assert!(
            closed_within(&mut extra, Duration::from_secs(3)),
            "extra {i} from loopback was held"
        );
    }
    for (i, s) in held.iter_mut().enumerate() {
        assert!(
            !closed_within(s, Duration::from_millis(200)),
            "held {i} was closed"
        );
    }
    // One ends: its slot is free again.
    drop(held.remove(0));
    let mut ok = false;
    let end = Instant::now() + Duration::from_secs(5);
    while Instant::now() < end {
        let mut s = TcpStream::connect(to).unwrap();
        if !closed_within(&mut s, Duration::from_millis(300)) {
            ok = true;
            held.push(s);
            break;
        }
    }
    assert!(ok, "the freed slot was never taken again");
    server.stop();
}

#[test]
fn edge_save_pairing_and_secret_for_from_many_threads() {
    let pc = pc();
    let runs: Vec<_> = (0..8u8)
        .map(|i| {
            let local = pc.local.clone();
            thread::spawn(move || {
                for j in 0..25u8 {
                    let device = format!("d{i}-{j}");
                    assert!(local.save_pairing(&device, &device, &[i ^ j; 32]));
                    assert_eq!(local.secret_for(&device), Some([i ^ j; 32]));
                }
            })
        })
        .collect();
    runs.into_iter().for_each(|h| h.join().unwrap());
    assert_eq!(pc.local.paired_devices().unwrap().len(), 200);
    let rows: i64 = pc
        .db
        .lock()
        .unwrap()
        .conn()
        .query_row(
            "SELECT COUNT(*) FROM prefs WHERE store = 'connect_handoff'",
            [],
            |r| r.get(0),
        )
        .unwrap();
    assert_eq!(rows, 401, "200 k:, 200 n:, one me");
}

// ------------------------------------------------------------------------------------------------ without access

#[test]
fn edge_a_command_without_auth_is_never_dispatched() {
    let (rec, rx) = rec_rx();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone
        .link
        .send(&Msg::SignIn {
            values: BTreeMap::from([("cookie".to_string(), "SAPISID=evil".to_string())]),
            account: "me".into(),
        })
        .unwrap();
    let got = phone.link.read();
    assert!(
        !matches!(got, Some(Msg::AuthOk { .. } | Msg::Ok)),
        "{got:?}"
    );
    assert!(!matches!(rx.next(), Served::Done { .. }));
    assert!(rec.sign_ins.lock().unwrap().is_empty());

    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone
        .link
        .send(&Msg::BringBegin {
            size: 1,
            sha256: "00".repeat(32),
            chunks: 1,
        })
        .unwrap();
    let _ = phone.link.read();
    assert!(!matches!(rx.next(), Served::Done { .. }));
    assert!(rec.brings.lock().unwrap().is_empty());
}

#[test]
fn edge_a_plain_command_after_auth_ok_is_never_dispatched() {
    let (rec, rx) = rec_rx();
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.send_auth(&REC_KEY);
    assert!(matches!(phone.link.read(), Some(Msg::AuthOk { .. })));
    // No sealed channel on this side: the sign-in goes as plain text.
    phone
        .link
        .send(&Msg::SignIn {
            values: BTreeMap::from([("cookie".to_string(), "x".to_string())]),
            account: "me".into(),
        })
        .unwrap();
    let _ = phone.link.read();
    rx.next();
    assert!(rec.sign_ins.lock().unwrap().is_empty());

    // Sealed with the keys the wrong way round.
    let mut phone = Scripted::hello(rx.addr, "phone-1", "Pixel", false);
    phone.send_auth(&REC_KEY);
    assert!(matches!(phone.link.read(), Some(Msg::AuthOk { .. })));
    let (to_receiver, to_caller) =
        crypto::session_keys(&phone.shared(), &REC_KEY, &phone.transcript());
    phone
        .link
        .set_channel(SealedChannel::new(to_caller, to_receiver));
    phone
        .link
        .send(&Msg::SignIn {
            values: BTreeMap::from([("cookie".to_string(), "x".to_string())]),
            account: "me".into(),
        })
        .unwrap();
    let _ = phone.link.read();
    rx.next();
    assert!(rec.sign_ins.lock().unwrap().is_empty());
}

#[test]
fn edge_a_key_proves_only_for_its_own_device() {
    let (rec, rx) = rec_rx();
    // REC_KEY belongs to phone-1; phone-2 holding it is refused.
    let mut phone = Scripted::hello(rx.addr, "phone-2", "Thief", false);
    phone.send_auth(&REC_KEY);
    assert_eq!(
        phone.link.read(),
        Some(denied_msg(&reason::not_paired("Thief", "Rec PC"), true))
    );
    rx.next();
    assert!(rec.sign_ins.lock().unwrap().is_empty());
}

#[test]
fn edge_after_forget_the_phone_is_unpaired() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let phone = MemLocal::new("Pixel", "phone-1");
    assert!(matches!(
        pair(&caller_peer(&phone), rx.addr, Some(pc.local.open_pairing())),
        CallResult::Done { .. }
    ));
    rx.next();
    pc.local.forget("phone-1").unwrap();
    assert_eq!(
        caller_peer(&phone).request(
            &mut connect(rx.addr),
            Request::Pair,
            &Expect::default(),
            &mut no_code
        ),
        CallResult::Unpaired
    );
    assert_eq!(
        rx.next(),
        Served::Denied {
            reason: reason::not_paired("Pixel", PC_NAME),
            unpaired: true
        }
    );
}

#[test]
fn edge_closing_pairing_while_the_phone_types_refuses_the_right_code() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let shown = pc.local.open_pairing();
    let phone = MemLocal::new("Pixel", "phone-1");
    let local = pc.local.clone();
    let got = caller_peer(&phone).request(
        &mut connect(rx.addr),
        Request::Pair,
        &Expect::default(),
        &mut |_: &str| {
            local.close_pairing(); // Esc on the Pair screen
            Some(shown.clone())
        },
    );
    assert!(!matches!(got, CallResult::Done { .. }), "{got:?}");
    assert!(!matches!(rx.next(), Served::Done { .. }));
    assert_eq!(phone.key_for(&pc.local.device()), None);
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert_eq!(pc.local.code(), None, "closing is not undone by the try");
}

#[test]
fn edge_unsupported_hello_versions_and_types_never_reach_pairing() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    pc.local.open_pairing();
    let key = hex(&crypto::public_key(&crypto::new_private_key()));
    for version in [0i64, -2, 2_147_483_647, 4_294_967_298] {
        let mut s = TcpStream::connect(rx.addr).unwrap();
        raw_line(
            &mut s,
            &json!({"t": "hello", "name": "P", "device": "d", "version": version, "key": key, "nonce": fresh_nonce()})
                .to_string(),
        );
        let got = read_all(&mut s);
        let text = String::from_utf8_lossy(&got);
        assert!(!text.contains("challenge"), "version {version}: {text}");
        let served = rx.next();
        assert!(!matches!(served, Served::Done { .. }), "{served:?}");
    }
    assert_eq!(pc.local.pair_state(), PairState::Waiting);
}

// ------------------------------------------------------------------------------------------------ round 2
// The fix rounds' rules: a pairing that can't be saved (D-033, plan.md PcLocal `save_pairing`), a poisoned db lock
// recovered, a hello device id of at most 128 characters, `Server::stop` bounded, the listener held exclusively.

/// Makes every write of a `k:` row in the pairing store fail, as a full or locked disk would.
fn break_saves(db: &Arc<Mutex<Db>>) {
    db.lock()
        .unwrap()
        .conn()
        .execute_batch(
            "CREATE TRIGGER no_key_insert BEFORE INSERT ON prefs
                 WHEN NEW.store = 'connect_handoff' AND NEW.key LIKE 'k:%'
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;
             CREATE TRIGGER no_key_update BEFORE UPDATE ON prefs
                 WHEN NEW.store = 'connect_handoff' AND NEW.key LIKE 'k:%'
                 BEGIN SELECT RAISE(ABORT, 'disk full'); END;",
        )
        .unwrap();
}

fn mend_saves(db: &Arc<Mutex<Db>>) {
    db.lock()
        .unwrap()
        .conn()
        .execute_batch("DROP TRIGGER no_key_insert; DROP TRIGGER no_key_update;")
        .unwrap();
}

/// Rows of the pairing store other than `me`.
fn pairing_rows(db: &Arc<Mutex<Db>>) -> Vec<String> {
    let db = db.lock().unwrap();
    let mut q = db
        .conn()
        .prepare(
            "SELECT key FROM prefs WHERE store = 'connect_handoff' AND key <> 'me' ORDER BY key",
        )
        .unwrap();
    q.query_map([], |r| r.get::<_, String>(0))
        .unwrap()
        .map(|r| r.unwrap())
        .collect()
}

#[test]
fn edge_r2_a_pairing_that_cannot_be_saved_fails_cleanly_with_a_new_code() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let shown = pc.local.open_pairing();
    break_saves(&pc.db);
    let phone = MemLocal::new("Pixel", "phone-1");
    let got = pair(&caller_peer(&phone), rx.addr, Some(shown.clone()));
    assert_eq!(
        got,
        CallResult::Failed {
            reason: reason::COULDNT_SAVE.into()
        }
    );
    assert_eq!(
        reason::COULDNT_SAVE,
        "Couldn't save the pairing. Try again."
    );
    assert_eq!(
        rx.next(),
        Served::Denied {
            reason: reason::COULDNT_SAVE.into(),
            unpaired: false
        }
    );
    assert_eq!(
        phone.key_for(&pc.local.device()),
        None,
        "the phone stores nothing"
    );
    assert_eq!(pc.local.secret_for("phone-1"), None);
    assert!(pc.local.paired_devices().unwrap().is_empty());
    assert!(
        pairing_rows(&pc.db).is_empty(),
        "no half-written n: row: {:?}",
        pairing_rows(&pc.db)
    );
    assert_eq!(pc.local.pair_state(), PairState::Waiting, "back to Waiting");
    let now = pc.local.code().expect("pairing stays open");
    assert_ne!(now, shown, "a new code is shown");

    // The used code is spent; the new one pairs once the disk is fine.
    mend_saves(&pc.db);
    let stale = pair(&caller_peer(&phone), rx.addr, Some(shown));
    assert_eq!(
        stale,
        CallResult::Failed {
            reason: reason::NO_MATCH.into()
        }
    );
    rx.next();
    let fresh = pc.local.code().unwrap();
    assert!(matches!(
        pair(&caller_peer(&phone), rx.addr, Some(fresh)),
        CallResult::Done { .. }
    ));
    assert!(matches!(
        rx.next(),
        Served::Done {
            paired_now: true,
            ..
        }
    ));
    assert_eq!(
        pc.local.secret_for("phone-1"),
        phone.key_for(&pc.local.device())
    );
}

#[test]
fn edge_r2_a_failed_save_twice_shows_a_new_code_each_time_and_is_not_wrong_code() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    pc.local.open_pairing();
    break_saves(&pc.db);
    let phone = MemLocal::new("Pixel", "phone-1");
    let mut seen = vec![pc.local.code().unwrap()];
    for i in 0..2 {
        let code = pc.local.code().unwrap();
        let got = pair(&caller_peer(&phone), rx.addr, Some(code));
        assert_eq!(
            got,
            CallResult::Failed {
                reason: reason::COULDNT_SAVE.into()
            },
            "try {i}"
        );
        rx.next();
        assert_eq!(pc.local.pair_state(), PairState::Waiting, "try {i}");
        let now = pc.local.code().unwrap();
        assert!(!seen.contains(&now), "try {i}: code {now} reused");
        seen.push(now);
    }
    assert!(pairing_rows(&pc.db).is_empty());
}

#[test]
fn edge_r2_a_failed_save_for_a_known_phone_keeps_its_old_key() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let old = MemLocal::new("Pixel", "phone-1");
    assert!(matches!(
        pair(&caller_peer(&old), rx.addr, Some(pc.local.open_pairing())),
        CallResult::Done { .. }
    ));
    rx.next();
    let old_key = pc.local.secret_for("phone-1").unwrap();

    // Re-pairing the same id (lost key) while the disk refuses: the stored key and name stay as they were.
    break_saves(&pc.db);
    let new = MemLocal::new("Pixel 9", "phone-1");
    let got = pair(&caller_peer(&new), rx.addr, Some(pc.local.open_pairing()));
    assert_eq!(
        got,
        CallResult::Failed {
            reason: reason::COULDNT_SAVE.into()
        }
    );
    rx.next();
    assert_eq!(pc.local.secret_for("phone-1"), Some(old_key));
    assert_eq!(
        pc.local.paired_devices().unwrap(),
        vec![("phone-1".to_string(), "Pixel".to_string())],
        "the name row is not changed alone"
    );
    assert_eq!(new.key_for(&pc.local.device()), None);
}

/// Panics on another thread while holding the db lock, leaving it poisoned.
fn poison(db: &Arc<Mutex<Db>>) {
    let held = db.clone();
    let _ = thread::spawn(move || {
        let _g = held.lock().unwrap();
        panic!("poison the db lock on purpose");
    })
    .join();
    assert!(db.is_poisoned());
}

#[test]
fn edge_r2_a_poisoned_db_lock_still_saves_and_reads_pairings() {
    let pc = pc();
    poison(&pc.db);
    assert!(pc.local.save_pairing("phone-1", "Pixel", &[7; 32]));
    assert_eq!(pc.local.secret_for("phone-1"), Some([7; 32]));
    assert!(matches!(pc.local.pair_state(), PairState::Paired { .. }));
}

#[test]
fn edge_r2_a_poisoned_db_lock_still_pairs_and_proves_over_the_link() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    poison(&pc.db);
    let phone = MemLocal::new("Pixel", "phone-1");
    let got = pair(&caller_peer(&phone), rx.addr, Some(pc.local.open_pairing()));
    assert!(matches!(got, CallResult::Done { .. }), "{got:?}");
    rx.next();
    assert_eq!(
        pc.local.secret_for("phone-1"),
        phone.key_for(&pc.local.device())
    );
    // Later connection proves the stored key.
    assert!(matches!(
        caller_peer(&phone).request(
            &mut connect(rx.addr),
            Request::Pair,
            &Expect::default(),
            &mut no_code
        ),
        CallResult::Done { .. }
    ));
    assert!(matches!(
        rx.next(),
        Served::Done {
            paired_now: false,
            ..
        }
    ));
}

fn hello_with_device(addr: SocketAddr, device: &str) -> Option<Msg> {
    let mut link = connect(addr);
    link.send(&Msg::Hello {
        name: "Pixel".into(),
        device: device.into(),
        version: 2,
        key: hex(&crypto::public_key(&crypto::new_private_key())),
        nonce: fresh_nonce(),
        tv: false,
    })
    .unwrap();
    link.read()
}

#[test]
fn edge_r2_a_hello_device_id_past_128_characters_is_malformed() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    pc.local.open_pairing();
    for len in [129usize, 1_000, 10_000] {
        let got = hello_with_device(rx.addr, &"d".repeat(len));
        assert_eq!(
            got,
            Some(denied_msg(reason::LATEST, false)),
            "device of {len}"
        );
        assert_eq!(
            rx.next(),
            Served::Denied {
                reason: reason::LATEST.into(),
                unpaired: false
            },
            "device of {len}"
        );
    }
    assert_eq!(pc.local.pair_state(), PairState::Waiting);
    assert!(pairing_rows(&pc.db).is_empty());
}

#[test]
fn edge_r2_a_hello_device_id_of_exactly_128_characters_pairs() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), None);
    let id = "d".repeat(128);
    let phone = MemLocal::new("Pixel", &id);
    let got = pair(&caller_peer(&phone), rx.addr, Some(pc.local.open_pairing()));
    assert!(matches!(got, CallResult::Done { .. }), "{got:?}");
    assert!(matches!(rx.next(), Served::Done { .. }));
    assert_eq!(pc.local.secret_for(&id), phone.key_for(&pc.local.device()));
    assert_eq!(
        pairing_rows(&pc.db),
        vec![format!("k:{id}"), format!("n:{id}")]
    );
}

#[test]
fn edge_r2_a_long_device_id_cannot_use_a_pairing_try() {
    let pc = pc();
    let rx = rx(pc.peer.clone(), Some("10.1.1.1".parse().unwrap()));
    let shown = pc.local.open_pairing();
    for _ in 0..10 {
        let mut link = connect(rx.addr);
        link.send(&Msg::Hello {
            name: "Pixel".into(),
            device: "x".repeat(200),
            version: 2,
            key: hex(&crypto::public_key(&crypto::new_private_key())),
            nonce: fresh_nonce(),
            tv: false,
        })
        .unwrap();
        let _ = link.read();
        let _ = link.send(&Msg::PairRequest);
        assert_ne!(link.read(), Some(Msg::EnterCode));
        rx.next();
    }
    assert_eq!(pc.local.code(), Some(shown), "the code is not burned");
    assert!(
        pc.peer.pair_allowed("10.1.1.1".parse().unwrap()),
        "no try was counted"
    );
}

#[test]
fn edge_r2_stop_with_connections_in_flight_returns_at_once() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).unwrap();
    let to = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    let held: Vec<_> = (0..3).map(|_| TcpStream::connect(to).unwrap()).collect();
    thread::sleep(Duration::from_millis(100));
    let start = Instant::now();
    server.stop();
    assert!(
        start.elapsed() < Duration::from_secs(2),
        "stop took {:?}",
        start.elapsed()
    );
    drop(held);
}

#[test]
fn edge_r2_a_pairing_in_flight_completes_after_stop() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).unwrap();
    let to = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    let shown = pc.local.open_pairing();
    let mut phone = Scripted::hello(to, "phone-1", "Pixel", false);
    phone.ask_to_pair();
    server.stop();
    assert!(phone.rounds(&shown), "rounds cut by stop");
    let got = phone.link.read();
    assert_eq!(got, Some(Msg::Paired), "after stop: {got:?}");
}

/// True when nothing takes a new connection on [port] within 3 s (refused, or closed with no answer to a hello).
fn not_served(port: u16) -> bool {
    let Ok(mut s) = TcpStream::connect_timeout(
        &SocketAddr::from((Ipv4Addr::LOCALHOST, port)),
        Duration::from_secs(1),
    ) else {
        return true;
    };
    raw_line(
        &mut s,
        &hello_line(
            "P",
            "d",
            &hex(&crypto::public_key(&crypto::new_private_key())),
            &fresh_nonce(),
            false,
        ),
    );
    !String::from_utf8_lossy(&read_all(&mut s)).contains("challenge")
}

#[test]
fn edge_r2_after_stop_or_drop_nothing_is_served() {
    let pc = pc();
    let a = Server::start_at(pc.peer.clone(), 0).unwrap();
    let pa = a.port();
    a.stop();
    assert!(not_served(pa), "served after stop");

    let b = Server::start_at(pc.peer.clone(), 0).unwrap();
    let pb = b.port();
    drop(b);
    assert!(not_served(pb), "served after drop");
}

#[test]
fn edge_r2_stop_many_servers_from_many_threads_at_once() {
    let servers: Vec<_> = (0..8)
        .map(|_| Server::start_at(pc().peer.clone(), 0).unwrap())
        .collect();
    let start = Instant::now();
    let joins: Vec<_> = servers
        .into_iter()
        .map(|s| thread::spawn(move || s.stop()))
        .collect();
    for j in joins {
        j.join().expect("stop panicked");
    }
    assert!(
        start.elapsed() < Duration::from_secs(3),
        "{:?}",
        start.elapsed()
    );
}

#[test]
fn edge_r2_a_port_held_by_the_server_cannot_be_taken_by_another_listener() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).unwrap();
    let port = server.port();
    assert!(
        Server::start_at(pc.peer.clone(), port).is_err(),
        "a second server bound the same port"
    );
    assert!(
        TcpListener::bind((Ipv4Addr::LOCALHOST, port)).is_err(),
        "127.0.0.1:{port} was taken over while the server holds it"
    );
    assert!(
        TcpListener::bind((Ipv4Addr::UNSPECIFIED, port)).is_err(),
        "0.0.0.0:{port} was taken over while the server holds it"
    );
    server.stop();
}

#[test]
fn edge_r2_start_at_a_port_another_listener_holds_fails() {
    let squatter = TcpListener::bind((Ipv4Addr::UNSPECIFIED, 0)).unwrap();
    let port = squatter.local_addr().unwrap().port();
    let pc = pc();
    let got = Server::start_at(pc.peer.clone(), port);
    assert!(
        got.is_err(),
        "start_at shared port {port} with another listener"
    );
}

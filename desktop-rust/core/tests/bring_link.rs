//! Bring receive over the link (plan S1.4, F-009 AC-006, receive side): the phone sends its bundle in chunks; the PC
//! checks the size and the SHA-256 and merges it in one transaction. A dropped connection, a stray message, a bundle
//! whose size or hash does not match, or one that does not read changes nothing, and the phone may try again.
//! A port of Android's `BringTransfer.receive`/`send`, the TV's `bringStarting`/`bringProgress`/`bringArrived`/`bringEnded`
//! and the `Bring` request rules of `HandoffPeer`.
//!
//! The interface these tests hold the code to (plan S1.4, Interface):
//! - `link::bring`: `CHUNK`, `MAX_BYTES`, `TRANSFER`, `MERGE_WAIT`, `chunks_for`, `sha256_hex`, `Begin`, `BringIn`,
//!   `BringLocal`, `Received`, `receive`.
//! - `link::peer`: `reason::{BRING_FAILED, BRING_FROM_A_PHONE, BRING_TOO_BIG, BRING_DIDNT_CHECK_OUT, bring_busy,
//!   bring_pair_first}`, `Request::Bring { bundle, sha256 }`, `PcLocal::{with_bring, bring_state}`.
//!
//! Callers are Rust (`Peer::request`), or a scripted phone built only on `crypto` and `wire::Link`. Receivers are
//! `PcLocal` on `Db::open_in_memory()` with a fixed clock and a short transfer deadline. Loopback only. "Db unchanged"
//! means every `TABLES` table's rows, ordered, equal before and after.

use base64::{Engine, engine::general_purpose::STANDARD};
use prism_core::db::{Db, TABLES};
use prism_core::link::bring::{
    self, Begin, BringIn, BringLocal, CHUNK, MAX_BYTES, MERGE_WAIT, Received, TRANSFER,
};
use prism_core::link::crypto::{self, SealedChannel, Transcript};
use prism_core::link::peer::{
    CallResult, Clock, Expect, Local, PairEvent, PairState, PairingCode, PcLocal, Peer, Request,
    Served, Server, Timing, reason,
};
use prism_core::link::wire::{Link, Msg};
use prism_core::sync::bundle::read_bring;
use prism_core::sync::merge::{BringMerged, merge};
use rusqlite::types::ValueRef;
use std::collections::HashMap;
use std::io::{ErrorKind, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const PC_NAME: &str = "Test PC";
const T0: u64 = 1_765_000_000_000;
const A: &str = "aaaaaaaaaaa";

// ------------------------------------------------------------------------------------------------ helpers

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("tests/fixtures/sync/bring")
        .join(name)
}

fn bring_zip() -> Vec<u8> {
    std::fs::read(fixture("bring.zip")).expect("bring.zip")
}

fn fixture_counts() -> BringMerged {
    // As bring_merge.rs: worked out from the content in BringFixtureTest.kt.
    BringMerged {
        songs: 3,
        likes: 1,
        plays: 2,
        prefs: 7,
        playlists: 2,
        albums: 2,
    }
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

fn unhex(t: &str) -> Vec<u8> {
    (0..t.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&t[i..i + 2], 16).expect("hex"))
        .collect()
}

fn key32(t: &str) -> [u8; 32] {
    unhex(t).try_into().expect("32 bytes")
}

/// Bytes that are no zip and not all alike.
fn blob(n: usize) -> Vec<u8> {
    (0..n).map(|i| (i * 31 % 251) as u8).collect()
}

fn fast() -> Timing {
    Timing {
        refused_auth_pause: Duration::from_millis(0),
        wrong_code_pause: Duration::from_millis(10),
        ..Timing::default()
    }
}

fn fixed_clock(at: u64) -> Clock {
    let now = Arc::new(AtomicU64::new(at));
    Arc::new(move || now.load(Ordering::SeqCst))
}

fn show(v: ValueRef<'_>) -> String {
    match v {
        ValueRef::Null => "NULL".into(),
        ValueRef::Integer(n) => n.to_string(),
        ValueRef::Real(f) => f.to_string(),
        ValueRef::Text(t) => String::from_utf8_lossy(t).into_owned(),
        ValueRef::Blob(b) => format!("blob:{}", b.len()),
    }
}

type Snapshot = Vec<(String, Vec<Vec<String>>)>;

fn snapshot_of(db: &Db) -> Snapshot {
    TABLES
        .iter()
        .map(|t| {
            let mut st = db
                .conn()
                .prepare(&format!("SELECT * FROM {t} ORDER BY rowid"))
                .unwrap();
            let n = st.column_count();
            let rows = st
                .query_map([], |r| {
                    (0..n)
                        .map(|i| Ok(show(r.get_ref(i)?)))
                        .collect::<Result<Vec<_>, _>>()
                })
                .unwrap()
                .map(|r| r.unwrap())
                .collect();
            (t.to_string(), rows)
        })
        .collect()
}

fn count(db: &Mutex<Db>, table: &str) -> i64 {
    db.lock()
        .unwrap()
        .conn()
        .query_row(&format!("SELECT count(*) FROM {table}"), [], |r| r.get(0))
        .unwrap()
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
            Err(_) => return start.elapsed(),
        }
    }
}

fn failed(reason: &str) -> CallResult {
    CallResult::Failed {
        reason: reason.into(),
    }
}

fn denied_msg(reason: &str) -> Msg {
    Msg::Denied {
        reason: reason.into(),
        unpaired: false,
    }
}

// ------------------------------------------------------------------------------------------------ the PC

struct Pc {
    local: Arc<PcLocal>,
    peer: Arc<Peer>,
    db: Arc<Mutex<Db>>,
}

fn pc_with(timing: Timing, transfer: Option<Duration>) -> Pc {
    let db = Arc::new(Mutex::new(Db::open_in_memory().expect("in-memory db")));
    let clock = fixed_clock(T0);
    let mut local =
        PcLocal::with(db.clone(), PC_NAME, clock.clone(), PairingCode::new()).expect("PcLocal");
    if let Some(t) = transfer {
        local = local.with_bring(t);
    }
    let local = Arc::new(local);
    let peer = Arc::new(Peer::with(local.clone() as Arc<dyn Local>, timing, clock));
    Pc { local, peer, db }
}

fn pc() -> Pc {
    pc_with(fast(), Some(Duration::from_secs(30)))
}

impl Pc {
    fn snapshot(&self) -> Snapshot {
        snapshot_of(&self.db.lock().unwrap())
    }

    fn state(&self) -> Option<BringIn> {
        self.local.bring_state()
    }

    fn state_is_over(&self) -> bool {
        self.state().is_some_and(|s| s.done || s.failed)
    }

    /// The reply reaches the phone before the PC's own bookkeeping ends (`ended` runs after `ok` or `Denied` is sent).
    fn settle(&self) {
        wait_until("the bring is over", || self.state_is_over());
    }
}

/// A caller's side, in memory.
struct MemLocal {
    name: String,
    device: String,
    tv: bool,
    keys: Mutex<HashMap<String, [u8; 32]>>,
}

impl MemLocal {
    fn new(name: &str, device: &str) -> Arc<MemLocal> {
        Arc::new(MemLocal {
            name: name.into(),
            device: device.into(),
            tv: false,
            keys: Mutex::new(HashMap::new()),
        })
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

/// Both sides hold one key, as if they had paired (S1.2 holds the pairing itself).
fn paired(pc: &Pc, name: &str, device: &str) -> Arc<MemLocal> {
    let phone = MemLocal::new(name, device);
    let key = [0x33u8; 32];
    assert!(pc.local.save_pairing(device, name, &key));
    assert!(phone.save_pairing(&pc.local.device(), PC_NAME, &key));
    phone
}

fn caller_peer(local: &Arc<MemLocal>) -> Peer {
    Peer::with(local.clone() as Arc<dyn Local>, fast(), Arc::new(|| T0))
}

/// A receiver on a loopback port: every connection served on its own thread, each `Served` reported.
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

fn rx(peer: Arc<Peer>) -> Rx {
    let l = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let addr = l.local_addr().unwrap();
    let (tx, served) = mpsc::channel();
    thread::spawn(move || {
        for s in l.incoming() {
            let Ok(s) = s else { continue };
            let (peer, tx) = (peer.clone(), tx.clone());
            thread::spawn(move || {
                let mut link = Link::new(s).unwrap();
                let got = peer.serve(&mut link);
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

fn no_code(_: &str) -> Option<String> {
    panic!("asked for a code it should not need")
}

/// A paired caller's `Bring` of [bundle] with the hash of exactly those bytes.
fn bring_of(caller: &Peer, addr: SocketAddr, bundle: Vec<u8>) -> CallResult {
    let sha256 = bring::sha256_hex(&bundle);
    bring_with_hash(caller, addr, bundle, sha256)
}

fn bring_with_hash(caller: &Peer, addr: SocketAddr, bundle: Vec<u8>, sha256: String) -> CallResult {
    caller.request(
        &mut connect(addr),
        Request::Bring { bundle, sha256 },
        &Expect::default(),
        &mut no_code,
    )
}

/// A phone that knows only the wire and the crypto, proved with the shared key and sealed.
struct Phone {
    link: Link,
    raw: TcpStream,
}

impl Phone {
    fn new(addr: SocketAddr, device: &str, name: &str, tv: bool, key: &[u8; 32]) -> Phone {
        let stream = TcpStream::connect(addr).unwrap();
        let raw = stream.try_clone().unwrap();
        let mut link = Link::new(stream).unwrap();
        let private = crypto::new_private_key();
        let public = crypto::public_key(&private);
        let nonce = hex(&crypto::new_private_key()[..16]);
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
            tv: their_tv,
            ..
        }) = link.read()
        else {
            panic!("expected a challenge")
        };
        let t = Transcript {
            caller_device: device.into(),
            receiver_device: their_device,
            caller_key: hex(&public),
            receiver_key: their_key.clone(),
            caller_nonce: nonce,
            receiver_nonce: their_nonce,
            caller_tv: tv,
            receiver_tv: their_tv,
        }
        .text();
        link.send(&Msg::Auth {
            mac: crypto::proof(key, "c", &t),
        })
        .unwrap();
        match link.read() {
            Some(Msg::AuthOk { mac }) => assert_eq!(mac, crypto::proof(key, "s", &t)),
            other => panic!("expected auth_ok, got {other:?}"),
        }
        let shared = crypto::shared(&private, &key32(&their_key)).expect("a real key");
        let (to_receiver, to_caller) = crypto::session_keys(&shared, key, &t);
        link.set_channel(SealedChannel::new(to_receiver, to_caller));
        link.set_timeout(Duration::from_secs(8)).unwrap();
        Phone { link, raw }
    }

    fn begin(&mut self, size: i64, sha256: &str, chunks: i32) {
        self.link
            .send(&Msg::BringBegin {
                size,
                sha256: sha256.into(),
                chunks,
            })
            .unwrap();
    }

    fn chunk(&mut self, n: i32, bytes: &[u8]) {
        self.link
            .send(&Msg::BringChunk {
                n,
                data: STANDARD.encode(bytes),
            })
            .unwrap();
    }

    fn read(&mut self) -> Option<Msg> {
        self.link.read()
    }
}

/// A phone paired with the PC (key `0x33…`) and connected to [rx].
fn phone(pc: &Pc, rx: &Rx, device: &str, name: &str) -> Phone {
    let key = [0x33u8; 32];
    assert!(pc.local.save_pairing(device, name, &key));
    Phone::new(rx.addr, device, name, false, &key)
}

/// Pairs a phone's rows now, so a `before` snapshot taken after this holds the pairing the test needs.
fn pre_pair(pc: &Pc, device: &str, name: &str) {
    assert!(pc.local.save_pairing(device, name, &[0x33u8; 32]));
}

// ------------------------------------------------------------------------------------------------ constants and texts

#[test]
fn f009_ac006_bring_constants_and_helpers_are_androids() {
    assert_eq!(CHUNK, 256 * 1024);
    assert_eq!(MAX_BYTES, 64 * 1024 * 1024);
    assert_eq!(TRANSFER, Duration::from_secs(15 * 60));
    assert_eq!(MERGE_WAIT, Duration::from_secs(120));
    assert_eq!(bring::chunks_for(1), 1);
    assert_eq!(bring::chunks_for(CHUNK as i64), 1);
    assert_eq!(bring::chunks_for(CHUNK as i64 + 1), 2);
    assert_eq!(bring::chunks_for(3 * CHUNK as i64), 3);
    assert_eq!(bring::chunks_for(MAX_BYTES), 256);
    assert_eq!(
        bring::sha256_hex(b"abc"),
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    );
    assert_eq!(
        bring::sha256_hex(b""),
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    );
}

#[test]
fn f009_ac006_bring_texts_are_the_phones() {
    assert_eq!(reason::BRING_FAILED, "Couldn't finish, try again");
    assert_eq!(
        reason::BRING_FROM_A_PHONE,
        "Only a phone can bring its Prism here"
    );
    assert_eq!(
        reason::BRING_TOO_BIG,
        "That's too much to bring at once (over 64 MB)"
    );
    assert_eq!(
        reason::BRING_DIDNT_CHECK_OUT,
        "What came didn't check out, so nothing was changed"
    );
    assert_eq!(
        reason::bring_busy("Pixel"),
        "Already bringing in Prism from Pixel"
    );
    assert_eq!(
        reason::bring_pair_first("Test PC"),
        "Pair with Test PC first, then bring your Prism"
    );
}

// ------------------------------------------------------------------------------------------------ happy path

#[test]
fn f009_ac006_a_bundle_over_the_server_is_merged_and_the_state_says_done() {
    let pc = pc();
    let server = Server::start_at(pc.peer.clone(), 0).expect("server");
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    let phone = paired(&pc, "Pixel", "phone-1");
    assert_eq!(pc.state(), None, "nothing brought yet");

    let bundle = bring_zip();
    let size = bundle.len() as i64;
    let got = bring_of(&caller_peer(&phone), addr, bundle);
    assert_eq!(got, CallResult::Done { peer: None });
    pc.settle();

    assert_eq!(
        pc.state(),
        Some(BringIn {
            from: "Pixel".into(),
            got: size,
            total: size,
            done: true,
            failed: false,
            merged: Some(fixture_counts()),
        })
    );

    // The database holds exactly what a direct merge of the same content gives (pairing rows aside).
    let mut direct = Db::open_in_memory().unwrap();
    merge(&mut direct, &read_bring(&bring_zip()).unwrap(), T0 as i64).unwrap();
    let want = snapshot_of(&direct);
    let have = pc.snapshot();
    for ((t, w), (_, h)) in want.iter().zip(have.iter()) {
        if *t == "prefs" {
            let brought = |rows: &Vec<Vec<String>>| {
                rows.iter()
                    .filter(|r| {
                        [
                            "artist_prefs",
                            "song_versions",
                            "lyric_offsets",
                            "best_part_mine",
                            "exclusions",
                            "dislikes",
                            "looks",
                        ]
                        .contains(&r[0].as_str())
                    })
                    .cloned()
                    .collect::<Vec<_>>()
            };
            assert_eq!(brought(h), brought(w), "prefs");
        } else {
            assert_eq!(h, w, "{t}");
        }
    }
    server.stop();
}

#[test]
fn f009_ac006_the_scripted_dialogue_is_android_s() {
    // ok after bring_begin, bring_got n after chunk n, ok after bring_end.
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    let bundle = bring_zip();
    p.begin(
        bundle.len() as i64,
        &bring::sha256_hex(&bundle),
        bring::chunks_for(bundle.len() as i64) as i32,
    );
    assert_eq!(p.read(), Some(Msg::Ok));
    for (n, c) in bundle.chunks(CHUNK).enumerate() {
        p.chunk(n as i32, c);
        assert_eq!(p.read(), Some(Msg::BringGot { n: n as i32 }));
    }
    p.link.send(&Msg::BringEnd).unwrap();
    assert_eq!(p.read(), Some(Msg::Ok), "the merge is done when this comes");
    pc.settle();
    assert_eq!(count(&pc.db, "likes"), 1, "merged before the ok");
    assert_eq!(pc.state().map(|s| (s.done, s.failed)), Some((true, false)));
    assert!(matches!(
        rx.next(),
        Served::Done {
            paired_now: false,
            ..
        }
    ));
    assert_eq!(count(&pc.db, "likes"), 1);
}

/// A stored zip of a manifest and a history that holds [plays] plays of one song: more than two chunks.
fn big_bundle(plays: usize) -> Vec<u8> {
    fn crc32(data: &[u8]) -> u32 {
        let mut crc = !0u32;
        for &b in data {
            crc ^= b as u32;
            for _ in 0..8 {
                crc = if crc & 1 == 1 {
                    (crc >> 1) ^ 0xEDB8_8320
                } else {
                    crc >> 1
                };
            }
        }
        !crc
    }
    let manifest = br#"{"format":2,"app":"com.prism.music","bring":true}"#.to_vec();
    let play_list: Vec<_> = (0..plays)
        .map(|i| serde_json::json!({"songId": A, "timestamp": 1_700_000_000_000i64 + i as i64 * 1000, "playedMs": 1000, "source": null, "excluded": false}))
        .collect();
    let history = serde_json::json!({
        "songs": [{"id": A, "title": "T", "artistName": "A"}],
        "plays": play_list,
        "genres": [],
    })
    .to_string()
    .into_bytes();
    let entries: [(&str, &[u8]); 2] = [
        ("prism-backup.json", &manifest),
        ("bring/history.json", &history),
    ];
    let mut out = Vec::new();
    let mut central = Vec::new();
    for (name, data) in entries {
        let offset = out.len() as u32;
        let crc = crc32(data);
        out.extend_from_slice(&0x0403_4b50u32.to_le_bytes());
        out.extend_from_slice(&20u16.to_le_bytes());
        out.extend_from_slice(&[0, 0, 0, 0, 0, 0]);
        out.extend_from_slice(&33u16.to_le_bytes());
        out.extend_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&(data.len() as u32).to_le_bytes());
        out.extend_from_slice(&(data.len() as u32).to_le_bytes());
        out.extend_from_slice(&(name.len() as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(name.as_bytes());
        out.extend_from_slice(data);
        central.extend_from_slice(&0x0201_4b50u32.to_le_bytes());
        central.extend_from_slice(&20u16.to_le_bytes());
        central.extend_from_slice(&20u16.to_le_bytes());
        central.extend_from_slice(&[0, 0, 0, 0, 0, 0]);
        central.extend_from_slice(&33u16.to_le_bytes());
        central.extend_from_slice(&crc.to_le_bytes());
        central.extend_from_slice(&(data.len() as u32).to_le_bytes());
        central.extend_from_slice(&(data.len() as u32).to_le_bytes());
        central.extend_from_slice(&(name.len() as u16).to_le_bytes());
        central.extend_from_slice(&[0u8; 12]);
        central.extend_from_slice(&offset.to_le_bytes());
        central.extend_from_slice(name.as_bytes());
    }
    let cd_offset = out.len() as u32;
    out.extend_from_slice(&central);
    out.extend_from_slice(&0x0605_4b50u32.to_le_bytes());
    out.extend_from_slice(&[0u8; 4]);
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&2u16.to_le_bytes());
    out.extend_from_slice(&(central.len() as u32).to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out
}

#[test]
fn f009_ac006_a_bundle_of_more_than_two_chunks_arrives_whole() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let bundle = big_bundle(7000);
    assert!(
        bundle.len() > 2 * CHUNK,
        "the test bundle is {} bytes, over two chunks",
        bundle.len()
    );
    let size = bundle.len() as i64;
    assert!(bring::chunks_for(size) >= 3);
    let got = bring_of(&caller_peer(&phone), rx.addr, bundle);
    assert_eq!(got, CallResult::Done { peer: None });
    pc.settle();
    let s = pc.state().expect("a state");
    assert_eq!(
        (s.got, s.total, s.done, s.failed),
        (size, size, true, false)
    );
    assert_eq!(s.merged.map(|m| (m.songs, m.plays)), Some((1, 7000)));
    assert_eq!(count(&pc.db, "plays"), 7000);
}

#[test]
fn f009_ac006_an_uppercase_hash_of_the_right_bytes_is_taken() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let bundle = bring_zip();
    let sha = bring::sha256_hex(&bundle).to_uppercase();
    assert_eq!(
        bring_with_hash(&caller_peer(&phone), rx.addr, bundle, sha),
        CallResult::Done { peer: None }
    );
    pc.settle();
    assert_eq!(pc.state().map(|s| s.done), Some(true));
}

#[test]
fn f009_ac006_bringing_the_same_bundle_again_is_taken_and_adds_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let caller = caller_peer(&phone);
    assert_eq!(
        bring_of(&caller, rx.addr, bring_zip()),
        CallResult::Done { peer: None }
    );
    pc.settle();
    let after_first = pc.snapshot();
    assert_eq!(
        bring_of(&caller, rx.addr, bring_zip()),
        CallResult::Done { peer: None }
    );
    pc.settle();
    assert_eq!(
        pc.state().and_then(|s| s.merged),
        Some(BringMerged::default()),
        "a finished bring does not block the next, and bringing again adds nothing"
    );
    assert_eq!(pc.snapshot(), after_first);
}

// ------------------------------------------------------------------------------------------------ a hash or size that does not match

#[test]
fn f009_ac006_a_corrupted_hash_is_denied_with_the_db_unchanged_and_a_retry_works() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let caller = caller_peer(&phone);
    let before = pc.snapshot();

    let bundle = bring_zip();
    let mut sha = bring::sha256_hex(&bundle);
    let last = sha.pop().unwrap();
    sha.push(if last == '0' { '1' } else { '0' });
    assert_eq!(
        bring_with_hash(&caller, rx.addr, bundle.clone(), sha),
        failed(reason::BRING_DIDNT_CHECK_OUT)
    );
    pc.settle();
    assert_eq!(pc.snapshot(), before, "nothing changed");
    let s = pc.state().expect("a state");
    assert!(s.failed && !s.done, "{s:?}");
    assert_eq!(s.merged, None);

    // The right bytes with the hash of other bytes: the same.
    let other = bring::sha256_hex(b"other bytes");
    assert_eq!(
        bring_with_hash(&caller, rx.addr, bundle.clone(), other),
        failed(reason::BRING_DIDNT_CHECK_OUT)
    );
    pc.settle();
    // Changed bytes with the hash of the right ones: the same.
    let mut changed = bundle.clone();
    let mid = changed.len() / 2;
    changed[mid] ^= 0x01;
    let sha_of_right = bring::sha256_hex(&bundle);
    assert_eq!(
        bring_with_hash(&caller, rx.addr, changed, sha_of_right),
        failed(reason::BRING_DIDNT_CHECK_OUT)
    );
    pc.settle();
    assert_eq!(pc.snapshot(), before);

    // It tries again at the next sync: the right hash goes through.
    assert_eq!(
        bring_of(&caller, rx.addr, bundle),
        CallResult::Done { peer: None }
    );
    pc.settle();
    assert_eq!(pc.state().map(|s| (s.done, s.failed)), Some((true, false)));
    assert_ne!(pc.snapshot(), before);
}

#[test]
fn f009_ac006_a_correctly_hashed_bundle_that_does_not_read_is_denied_and_changes_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let before = pc.snapshot();
    assert_eq!(
        bring_of(&caller_peer(&phone), rx.addr, b"not a zip".to_vec()),
        failed(reason::BRING_FAILED)
    );
    pc.settle();
    assert_eq!(pc.snapshot(), before);
    assert!(pc.state().is_some_and(|s| s.failed && !s.done));
    // A bundle that is a zip but not a bring: the same.
    let mut half = bring_zip();
    half.truncate(half.len() / 2);
    assert_eq!(
        bring_of(&caller_peer(&phone), rx.addr, half),
        failed(reason::BRING_FAILED)
    );
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn f009_ac006_the_wrong_size_is_denied_and_changes_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    pre_pair(&pc, "phone-1", "Pixel");
    let before = pc.snapshot();
    let two = CHUNK as i64 + 10;

    // A chunk over CHUNK.
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    let big = blob(CHUNK + 1);
    p.begin(two, &bring::sha256_hex(&big), 2);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(0, &big);
    assert_eq!(p.read(), Some(denied_msg(reason::BRING_TOO_BIG)));
    pc.settle();
    assert_eq!(pc.snapshot(), before);
    assert!(pc.state().is_some_and(|s| s.failed));

    // Bytes past the size, inside one chunk.
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    let eleven = blob(11);
    p.begin(10, &bring::sha256_hex(&eleven[..10]), 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(0, &eleven);
    assert_eq!(p.read(), Some(denied_msg(reason::BRING_TOO_BIG)));
    wait_until("the second bring is over", || {
        pc.state().is_some_and(|s| s.failed && s.total == 10)
    });
    assert_eq!(pc.snapshot(), before);

    // Fewer bytes than announced, across the announced chunks.
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    let first = blob(CHUNK - 5);
    let second = blob(10);
    let mut all = first.clone();
    all.extend_from_slice(&second);
    p.begin(two, &bring::sha256_hex(&all), 2);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(0, &first);
    assert_eq!(p.read(), Some(Msg::BringGot { n: 0 }));
    p.chunk(1, &second);
    assert_eq!(p.read(), Some(Msg::BringGot { n: 1 }));
    p.link.send(&Msg::BringEnd).unwrap();
    assert_eq!(p.read(), Some(denied_msg(reason::BRING_DIDNT_CHECK_OUT)));
    wait_until("the third bring is over", || {
        pc.state().is_some_and(|s| s.failed && s.total == two)
    });
    assert_eq!(pc.snapshot(), before);
}

// ------------------------------------------------------------------------------------------------ a link that is cut

#[test]
fn f009_ac006_a_link_cut_mid_way_leaves_the_db_unchanged_and_the_state_failed() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    pre_pair(&pc, "phone-1", "Pixel");
    let before = pc.snapshot();
    let size = 2 * CHUNK as i64 + 10;
    let all = blob(size as usize);

    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(size, &bring::sha256_hex(&all), 3);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(0, &all[..CHUNK]);
    assert_eq!(p.read(), Some(Msg::BringGot { n: 0 }));
    assert_eq!(
        pc.state()
            .map(|s| (s.from, s.got, s.total, s.done, s.failed)),
        Some(("Pixel".to_string(), CHUNK as i64, size, false, false)),
        "progress shows while it is under way"
    );
    drop(p); // the link is cut

    wait_until("the bring ends", || pc.state_is_over());
    assert!(matches!(rx.next(), Served::Done { .. } | Served::Ended));
    assert_eq!(pc.snapshot(), before);
    assert_eq!(
        pc.state(),
        Some(BringIn {
            from: "Pixel".into(),
            got: CHUNK as i64,
            total: size,
            done: false,
            failed: true,
            merged: None,
        })
    );
}

#[test]
fn f009_ac006_a_chunk_out_of_turn_a_bad_base64_or_no_end_ends_the_link_and_changes_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    pre_pair(&pc, "phone-1", "Pixel");
    let before = pc.snapshot();
    let ten = blob(10);
    let sha = bring::sha256_hex(&ten);

    let ends = |mut p: Phone| {
        assert_eq!(p.read(), None, "the receiver ends the link with no answer");
    };

    // Chunk 1 first.
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(10, &sha, 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(1, &ten);
    ends(p);
    pc.settle();
    assert_eq!(pc.snapshot(), before);

    // Data that is not Base64.
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(10, &sha, 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.link
        .send(&Msg::BringChunk {
            n: 0,
            data: "!!! not base64 !!!".into(),
        })
        .unwrap();
    ends(p);
    assert_eq!(pc.snapshot(), before);

    // The one chunk, then something that is not bring_end.
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(10, &sha, 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(0, &ten);
    assert_eq!(p.read(), Some(Msg::BringGot { n: 0 }));
    p.link.send(&Msg::Pull).unwrap();
    ends(p);
    assert_eq!(pc.snapshot(), before);
    assert!(pc.state().is_some_and(|s| s.failed && !s.done));
}

#[test]
fn f009_ac006_a_phone_that_trickles_a_chunk_is_cut_at_the_transfer_deadline() {
    let pc = pc_with(fast(), Some(Duration::from_millis(300)));
    let rx = rx(pc.peer.clone());
    pre_pair(&pc, "phone-1", "Pixel");
    let before = pc.snapshot();
    let ten = blob(10);
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(10, &bring::sha256_hex(&ten), 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    let start = Instant::now();
    let mut writer = p.raw.try_clone().unwrap();
    thread::spawn(move || {
        // A sealed line that never ends: one byte every 50 ms.
        let line = format!("e:{}", "A".repeat(200));
        for b in line.bytes() {
            if writer.write_all(&[b]).is_err() {
                return;
            }
            thread::sleep(Duration::from_millis(50));
        }
    });
    let mut reader = p.raw.try_clone().unwrap();
    reads_eof_within(&mut reader, Duration::from_secs(5));
    assert!(
        start.elapsed() < Duration::from_millis(300 + 1000),
        "cut after {:?}",
        start.elapsed()
    );
    wait_until("over", || pc.state_is_over());
    assert_eq!(pc.snapshot(), before);
    assert!(pc.state().is_some_and(|s| s.failed));
}

// ------------------------------------------------------------------------------------------------ begin refused

#[test]
fn f009_ac006_a_begin_that_cannot_be_right_is_denied_before_any_state() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let sha = "ab".repeat(32);
    let plus = format!("+{}", "0".repeat(63));
    let g = "g".repeat(64);
    let cases: Vec<(&str, i64, String, i32, &str)> = vec![
        ("size 0", 0, sha.clone(), 0, reason::LATEST),
        ("size -1", -1, sha.clone(), 0, reason::LATEST),
        ("one chunk too many", 10, sha.clone(), 2, reason::LATEST),
        ("no chunks", 10, sha.clone(), 0, reason::LATEST),
        (
            "a negative chunk count",
            10,
            sha.clone(),
            -1,
            reason::LATEST,
        ),
        (
            "a huge chunk count",
            10,
            sha.clone(),
            i32::MAX,
            reason::LATEST,
        ),
        ("a 63-character hash", 10, "a".repeat(63), 1, reason::LATEST),
        ("a 65-character hash", 10, "a".repeat(65), 1, reason::LATEST),
        ("a signed hash", 10, plus, 1, reason::LATEST),
        ("a hash that is not hex", 10, g, 1, reason::LATEST),
        ("an empty hash", 10, String::new(), 1, reason::LATEST),
        (
            "over the most",
            MAX_BYTES + 1,
            sha.clone(),
            bring::chunks_for(MAX_BYTES + 1) as i32,
            reason::BRING_TOO_BIG,
        ),
    ];
    for (what, size, hash, chunks, want) in cases {
        let mut p = phone(&pc, &rx, "phone-1", "Pixel");
        p.begin(size, &hash, chunks);
        assert_eq!(p.read(), Some(denied_msg(want)), "{what}");
        assert_eq!(pc.state(), None, "{what}: no state change");
    }
    assert_eq!(count(&pc.db, "songs"), 0);
}

#[test]
fn f009_ac006_exactly_the_most_is_not_too_big() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(
        MAX_BYTES,
        &"ab".repeat(32),
        bring::chunks_for(MAX_BYTES) as i32,
    );
    assert_eq!(p.read(), Some(Msg::Ok), "64 MB is allowed");
    drop(p);
    wait_until("over", || pc.state_is_over());
}

#[test]
fn f009_ac006_a_caller_that_is_a_tv_is_denied() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let key = [0x33u8; 32];
    assert!(pc.local.save_pairing("tv-1", "Living room", &key));
    let mut p = Phone::new(rx.addr, "tv-1", "Living room", true, &key);
    p.begin(10, &"ab".repeat(32), 1);
    assert_eq!(p.read(), Some(denied_msg(reason::BRING_FROM_A_PHONE)));
    assert_eq!(pc.state(), None);
}

#[test]
fn f009_ac006_without_bring_the_pc_still_denies_it_as_before() {
    let pc = pc_with(fast(), None);
    let rx = rx(pc.peer.clone());
    let mut p = phone(&pc, &rx, "phone-1", "Pixel");
    p.begin(10, &"ab".repeat(32), 1);
    assert_eq!(p.read(), Some(denied_msg(reason::LATEST)));
    assert_eq!(pc.state(), None);
}

// ------------------------------------------------------------------------------------------------ one at a time

#[test]
fn f009_ac006_a_second_phone_is_told_a_bring_is_under_way_until_the_first_is_cut() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    pre_pair(&pc, "phone-1", "Pixel");
    pre_pair(&pc, "phone-2", "Galaxy");
    let before = pc.snapshot();
    let size = CHUNK as i64 + 10;
    let all = blob(size as usize);

    let mut first = phone(&pc, &rx, "phone-1", "Pixel");
    first.begin(size, &bring::sha256_hex(&all), 2);
    assert_eq!(first.read(), Some(Msg::Ok));
    first.chunk(0, &all[..CHUNK]);
    assert_eq!(first.read(), Some(Msg::BringGot { n: 0 }));
    // ... and stalls.

    let galaxy = paired(&pc, "Galaxy", "phone-2");
    let caller = caller_peer(&galaxy);
    assert_eq!(
        bring_of(&caller, rx.addr, bring_zip()),
        failed(&reason::bring_busy("Pixel"))
    );
    assert_eq!(pc.snapshot(), before);
    let s = pc.state().expect("the first one's state");
    assert_eq!((s.from.as_str(), s.done, s.failed), ("Pixel", false, false));

    drop(first); // cut
    wait_until("the first is over", || pc.state_is_over());
    assert_eq!(
        bring_of(&caller, rx.addr, bring_zip()),
        CallResult::Done { peer: None },
        "a new bring is taken"
    );
    wait_until("the second is over", || {
        pc.state().is_some_and(|s| s.from == "Galaxy" && s.done)
    });
    let s = pc.state().expect("a state");
    assert_eq!((s.from.as_str(), s.done), ("Galaxy", true));
}

// ------------------------------------------------------------------------------------------------ caller rules

#[test]
fn f009_ac006_bring_to_a_receiver_that_is_not_a_tv_fails_before_anything_is_sent() {
    let laptop = MemLocal::new("Laptop", "laptop-1");
    let laptop_rx = rx(Arc::new(Peer::with(
        laptop as Arc<dyn Local>,
        fast(),
        Arc::new(|| T0),
    )));
    let phone = MemLocal::new("Pixel", "phone-1");
    assert_eq!(
        bring_of(&caller_peer(&phone), laptop_rx.addr, bring_zip()),
        failed(&reason::not_a_tv("Laptop"))
    );
}

#[test]
fn f009_ac006_bring_to_a_pc_it_is_not_paired_with_asks_to_pair_first() {
    let pc = pc();
    pc.local.open_pairing();
    let rx = rx(pc.peer.clone());
    let phone = MemLocal::new("Pixel", "phone-1");
    assert_eq!(
        bring_of(&caller_peer(&phone), rx.addr, bring_zip()),
        failed(&reason::bring_pair_first(PC_NAME))
    );
    assert_eq!(rx.next(), Served::Ended);
    assert_eq!(
        pc.local.pair_state(),
        PairState::Waiting,
        "no pair_request reached the PC"
    );
    assert_eq!(pc.state(), None);
}

// ------------------------------------------------------------------------------------------------ link::bring::receive itself

/// Records every call, as the TV's hooks are called.
#[derive(Default)]
struct Fake {
    calls: Mutex<Vec<String>>,
    bundle: Mutex<Vec<u8>>,
    refuse_start: Option<String>,
    refuse_arrival: Option<String>,
    panic_on_arrival: bool,
}

impl BringLocal for Fake {
    fn starting(&self, from: &str, size: i64) -> Option<String> {
        self.calls
            .lock()
            .unwrap()
            .push(format!("starting {from} {size}"));
        self.refuse_start.clone()
    }
    fn progress(&self, from: &str, got: i64, total: i64) {
        self.calls
            .lock()
            .unwrap()
            .push(format!("progress {from} {got} {total}"));
    }
    fn arrived(&self, bundle: &[u8], from: &str) -> Option<String> {
        self.calls.lock().unwrap().push(format!("arrived {from}"));
        *self.bundle.lock().unwrap() = bundle.to_vec();
        if self.panic_on_arrival {
            panic!("the merge panicked");
        }
        self.refuse_arrival.clone()
    }
    fn ended(&self, from: &str, ok: bool) {
        self.calls
            .lock()
            .unwrap()
            .push(format!("ended {from} {ok}"));
    }
}

fn sealed_pair() -> (Link, Link) {
    let l = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let c = TcpStream::connect(l.local_addr().unwrap()).unwrap();
    let (s, _) = l.accept().unwrap();
    let (mut client, mut server) = (Link::new(c).unwrap(), Link::new(s).unwrap());
    let (up, down) = ([1u8; 32], [2u8; 32]);
    client.set_channel(SealedChannel::new(up, down));
    server.set_channel(SealedChannel::new(down, up));
    client.set_timeout(Duration::from_secs(8)).unwrap();
    (client, server)
}

/// `receive` on a thread with [begin]; [script] plays the phone. The result and the calls recorded.
fn drive(
    fake: Fake,
    begin: Begin,
    from_tv: bool,
    transfer: Duration,
    script: impl FnOnce(&mut Link),
) -> (Received, Vec<String>, Arc<Fake>) {
    let (mut client, mut server) = sealed_pair();
    let fake = Arc::new(fake);
    let f = fake.clone();
    let t = thread::spawn(move || {
        bring::receive(&mut server, begin, f.as_ref(), "Pixel", from_tv, transfer)
    });
    script(&mut client);
    drop(client);
    let got = t.join().expect("receive returned");
    let calls = fake.calls.lock().unwrap().clone();
    (got, calls, fake)
}

fn begin_for(bytes: &[u8]) -> Begin {
    Begin {
        size: bytes.len() as i64,
        sha256: bring::sha256_hex(bytes),
        chunks: bring::chunks_for(bytes.len() as i64) as i32,
    }
}

#[test]
fn f009_ac006_receive_reports_every_step_and_ends_once() {
    let bytes = blob(2 * CHUNK + 1000);
    let want = bytes.clone();
    let (got, calls, fake) = drive(Fake::default(), begin_for(&bytes), false, TRANSFER, |c| {
        assert_eq!(c.read(), Some(Msg::Ok));
        for (n, part) in bytes.chunks(CHUNK).enumerate() {
            c.send(&Msg::BringChunk {
                n: n as i32,
                data: STANDARD.encode(part),
            })
            .unwrap();
            assert_eq!(c.read(), Some(Msg::BringGot { n: n as i32 }));
        }
        c.send(&Msg::BringEnd).unwrap();
        assert_eq!(c.read(), Some(Msg::Ok));
    });
    assert_eq!(got, Received::Merged);
    let total = bytes.len();
    assert_eq!(
        calls,
        vec![
            format!("starting Pixel {total}"),
            format!("progress Pixel {CHUNK} {total}"),
            format!("progress Pixel {} {total}", 2 * CHUNK),
            format!("progress Pixel {total} {total}"),
            "arrived Pixel".to_string(),
            "ended Pixel true".to_string(),
        ]
    );
    assert_eq!(
        *fake.bundle.lock().unwrap(),
        want,
        "the bundle arrives whole"
    );
}

#[test]
fn f009_ac006_receive_refuses_a_begin_without_touching_the_hooks_but_starting() {
    let ok = "ab".repeat(32);
    let cases: Vec<(Begin, bool, &str)> = vec![
        (
            Begin {
                size: 0,
                sha256: ok.clone(),
                chunks: 0,
            },
            false,
            reason::LATEST,
        ),
        (
            Begin {
                size: 10,
                sha256: ok.clone(),
                chunks: 2,
            },
            false,
            reason::LATEST,
        ),
        (
            Begin {
                size: 10,
                sha256: "z".repeat(64),
                chunks: 1,
            },
            false,
            reason::LATEST,
        ),
        (
            Begin {
                size: MAX_BYTES + 1,
                sha256: ok.clone(),
                chunks: 257,
            },
            false,
            reason::BRING_TOO_BIG,
        ),
        (
            Begin {
                size: 10,
                sha256: ok.clone(),
                chunks: 1,
            },
            true,
            reason::BRING_FROM_A_PHONE,
        ),
    ];
    for (begin, from_tv, want) in cases {
        let what = format!("{begin:?} tv={from_tv}");
        let (got, calls, _) = drive(Fake::default(), begin, from_tv, TRANSFER, |c| {
            assert_eq!(c.read(), Some(denied_msg(want)));
        });
        assert_eq!(
            got,
            Received::Denied {
                reason: want.into()
            },
            "{what}"
        );
        assert!(
            calls.iter().all(|c| c.starts_with("starting ")),
            "{what}: only starting may be called, got {calls:?}"
        );
        assert!(
            !calls.iter().any(|c| c.starts_with("ended")),
            "{what}: ended is not called"
        );
    }
}

#[test]
fn f009_ac006_receive_denies_with_the_reason_starting_gives_and_never_ends() {
    let fake = Fake {
        refuse_start: Some("Already bringing in Prism from Other".into()),
        ..Fake::default()
    };
    let bytes = blob(10);
    let (got, calls, _) = drive(fake, begin_for(&bytes), false, TRANSFER, |c| {
        assert_eq!(
            c.read(),
            Some(denied_msg("Already bringing in Prism from Other"))
        );
    });
    assert_eq!(
        got,
        Received::Denied {
            reason: "Already bringing in Prism from Other".into()
        }
    );
    assert_eq!(calls, vec!["starting Pixel 10".to_string()]);
}

#[test]
fn f009_ac006_receive_denies_with_the_reason_arrived_gives_and_ends_not_ok() {
    let fake = Fake {
        refuse_arrival: Some(reason::BRING_FAILED.into()),
        ..Fake::default()
    };
    let bytes = blob(10);
    let (got, calls, _) = drive(fake, begin_for(&bytes), false, TRANSFER, |c| {
        assert_eq!(c.read(), Some(Msg::Ok));
        c.send(&Msg::BringChunk {
            n: 0,
            data: STANDARD.encode(&bytes),
        })
        .unwrap();
        assert_eq!(c.read(), Some(Msg::BringGot { n: 0 }));
        c.send(&Msg::BringEnd).unwrap();
        assert_eq!(c.read(), Some(denied_msg(reason::BRING_FAILED)));
    });
    assert_eq!(
        got,
        Received::Denied {
            reason: reason::BRING_FAILED.into()
        }
    );
    assert_eq!(calls.last().map(String::as_str), Some("ended Pixel false"));
    assert_eq!(calls.iter().filter(|c| c.starts_with("ended")).count(), 1);
}

#[test]
fn f009_ac006_receive_checks_the_hash_before_it_lets_anything_merge() {
    let bytes = blob(10);
    let mut begin = begin_for(&bytes);
    begin.sha256 = bring::sha256_hex(b"something else");
    let (got, calls, _) = drive(Fake::default(), begin, false, TRANSFER, |c| {
        assert_eq!(c.read(), Some(Msg::Ok));
        c.send(&Msg::BringChunk {
            n: 0,
            data: STANDARD.encode(&bytes),
        })
        .unwrap();
        assert_eq!(c.read(), Some(Msg::BringGot { n: 0 }));
        c.send(&Msg::BringEnd).unwrap();
        assert_eq!(c.read(), Some(denied_msg(reason::BRING_DIDNT_CHECK_OUT)));
    });
    assert_eq!(
        got,
        Received::Denied {
            reason: reason::BRING_DIDNT_CHECK_OUT.into()
        }
    );
    assert!(!calls.iter().any(|c| c.starts_with("arrived")), "{calls:?}");
    assert_eq!(calls.last().map(String::as_str), Some("ended Pixel false"));
}

#[test]
fn f009_ac006_receive_ended_once_even_when_the_merge_panics() {
    let fake = Fake {
        panic_on_arrival: true,
        ..Fake::default()
    };
    let bytes = blob(10);
    let (mut client, mut server) = sealed_pair();
    let fake = Arc::new(fake);
    let f = fake.clone();
    let begin = begin_for(&bytes);
    let t = thread::spawn(move || {
        bring::receive(&mut server, begin, f.as_ref(), "Pixel", false, TRANSFER)
    });
    assert_eq!(client.read(), Some(Msg::Ok));
    client
        .send(&Msg::BringChunk {
            n: 0,
            data: STANDARD.encode(&bytes),
        })
        .unwrap();
    assert_eq!(client.read(), Some(Msg::BringGot { n: 0 }));
    client.send(&Msg::BringEnd).unwrap();
    assert!(t.join().is_err(), "the panic goes on");
    let calls = fake.calls.lock().unwrap().clone();
    assert_eq!(
        calls.iter().filter(|c| c.starts_with("ended")).count(),
        1,
        "{calls:?}"
    );
    assert_eq!(calls.last().map(String::as_str), Some("ended Pixel false"));
}

#[test]
fn f009_ac006_receive_ends_with_no_answer_on_a_cut_a_stray_message_or_a_bad_chunk() {
    let bytes = blob(CHUNK + 10);
    let begin = || begin_for(&bytes);
    let chunk0 = |c: &mut Link| {
        assert_eq!(c.read(), Some(Msg::Ok));
        c.send(&Msg::BringChunk {
            n: 0,
            data: STANDARD.encode(&bytes[..CHUNK]),
        })
        .unwrap();
        assert_eq!(c.read(), Some(Msg::BringGot { n: 0 }));
    };

    // Cut after the first of two.
    let (got, calls, _) = drive(Fake::default(), begin(), false, TRANSFER, chunk0);
    assert_eq!(got, Received::Ended);
    assert_eq!(calls.last().map(String::as_str), Some("ended Pixel false"));
    assert!(!calls.iter().any(|c| c.starts_with("arrived")));

    // The second chunk is numbered 5.
    let (got, calls, _) = drive(Fake::default(), begin(), false, TRANSFER, |c| {
        chunk0(c);
        c.send(&Msg::BringChunk {
            n: 5,
            data: STANDARD.encode(&bytes[CHUNK..]),
        })
        .unwrap();
        assert_eq!(c.read(), None);
    });
    assert_eq!(got, Received::Ended);
    assert_eq!(calls.iter().filter(|c| c.starts_with("ended")).count(), 1);

    // A message that is no chunk.
    let (got, _, _) = drive(Fake::default(), begin(), false, TRANSFER, |c| {
        chunk0(c);
        c.send(&Msg::Now).unwrap();
        assert_eq!(c.read(), None);
    });
    assert_eq!(got, Received::Ended);
}

#[test]
fn f009_ac006_receive_cuts_a_stalled_phone_at_the_transfer_deadline() {
    let bytes = blob(10);
    let start = Instant::now();
    let (got, calls, _) = drive(
        Fake::default(),
        begin_for(&bytes),
        false,
        Duration::from_millis(300),
        |c| {
            assert_eq!(c.read(), Some(Msg::Ok));
            // The phone says nothing more: the deadline shuts the link.
            assert_eq!(c.read(), None);
        },
    );
    assert_eq!(got, Received::Ended);
    assert!(
        start.elapsed() < Duration::from_millis(1300),
        "{:?}",
        start.elapsed()
    );
    assert_eq!(calls.last().map(String::as_str), Some("ended Pixel false"));
}

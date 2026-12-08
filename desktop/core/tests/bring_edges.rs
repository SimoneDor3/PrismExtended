//! Bring receive, awkward cases (plan S1.4, F-009 AC-006 and part of AC-003): empty, wrong, too much, twice, at once,
//! without access. Added by the tester on top of `bring_bundle.rs`, `bring_merge.rs` and `bring_link.rs`; it holds the
//! same interface to the same rules and adds no expectation the plan does not state. "Db unchanged" means every
//! `TABLES` table's rows, ordered, equal before and after.

use base64::{Engine, engine::general_purpose::STANDARD};
use prism_core::db::{Db, DbError, TABLES};
use prism_core::link::bring::{self, BringIn, CHUNK, MAX_BYTES};
use prism_core::link::crypto::{self, SealedChannel, Transcript};
use prism_core::link::peer::{
    CallResult, Clock, Expect, Local, PairEvent, PairingCode, PcLocal, Peer, Request, Served,
    Timing, reason,
};
use prism_core::link::wire::{Link, Msg};
use prism_core::sync::bundle::{
    BringContent, BringHistory, BundleError, HISTORY, MANIFEST, PREFS, PrefStore, read_bring,
};
use prism_core::sync::merge::{BringMerged, merge};
use rusqlite::types::ValueRef;
use serde_json::{Value, json};
use std::collections::HashMap;
use std::io::{Cursor, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

const PC_NAME: &str = "Test PC";
const T0: u64 = 1_765_000_000_000;
const NOW: i64 = 1_800_000_000_000;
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

fn q(db: &Db, sql: &str) -> Vec<Vec<String>> {
    let mut st = db
        .conn()
        .prepare(sql)
        .unwrap_or_else(|e| panic!("{sql}: {e}"));
    let n = st.column_count();
    st.query_map([], |r| {
        (0..n)
            .map(|i| Ok(show(r.get_ref(i)?)))
            .collect::<Result<Vec<_>, _>>()
    })
    .unwrap()
    .map(|r| r.unwrap())
    .collect()
}

fn snapshot_of(db: &Db) -> Snapshot {
    TABLES
        .iter()
        .map(|t| {
            (
                t.to_string(),
                q(db, &format!("SELECT * FROM {t} ORDER BY rowid")),
            )
        })
        .collect()
}

fn count(db: &Db, table: &str) -> i64 {
    db.conn()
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

/// A zip with every entry stored, in the order given.
fn stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut central = Vec::new();
    for (name, data) in entries {
        let offset = out.len() as u32;
        let crc = crc32(data);
        let le16 = |v: u16| v.to_le_bytes();
        let le32 = |v: u32| v.to_le_bytes();
        out.extend_from_slice(&le32(0x0403_4b50));
        out.extend_from_slice(&le16(20));
        out.extend_from_slice(&le16(0));
        out.extend_from_slice(&le16(0));
        out.extend_from_slice(&le16(0));
        out.extend_from_slice(&le16(33));
        out.extend_from_slice(&le32(crc));
        out.extend_from_slice(&le32(data.len() as u32));
        out.extend_from_slice(&le32(data.len() as u32));
        out.extend_from_slice(&le16(name.len() as u16));
        out.extend_from_slice(&le16(0));
        out.extend_from_slice(name.as_bytes());
        out.extend_from_slice(data);

        central.extend_from_slice(&le32(0x0201_4b50));
        central.extend_from_slice(&le16(20));
        central.extend_from_slice(&le16(20));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(33));
        central.extend_from_slice(&le32(crc));
        central.extend_from_slice(&le32(data.len() as u32));
        central.extend_from_slice(&le32(data.len() as u32));
        central.extend_from_slice(&le16(name.len() as u16));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le16(0));
        central.extend_from_slice(&le32(0));
        central.extend_from_slice(&le32(offset));
        central.extend_from_slice(name.as_bytes());
    }
    let cd_offset = out.len() as u32;
    out.extend_from_slice(&central);
    out.extend_from_slice(&0x0605_4b50u32.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
    out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
    out.extend_from_slice(&(central.len() as u32).to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out
}

/// A deflated zip: `(name, head, mib)` writes `head`, then `mib` MiB of spaces (or zeros for a `.bin`), in order.
fn deflated_zip(entries: &[(&str, &[u8], usize)]) -> Vec<u8> {
    use zip::{CompressionMethod, ZipWriter, write::SimpleFileOptions};
    let mut w = ZipWriter::new(Cursor::new(Vec::new()));
    let opts = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .compression_level(Some(1));
    for (name, head, mib) in entries {
        w.start_file(*name, opts).unwrap();
        w.write_all(head).unwrap();
        let fill = if name.ends_with(".bin") { 0u8 } else { b' ' };
        let block = vec![fill; 1024 * 1024];
        for _ in 0..*mib {
            w.write_all(&block).unwrap();
        }
    }
    w.finish().unwrap().into_inner()
}

fn ok_manifest() -> Vec<u8> {
    json!({"format": 2, "app": "com.prism.music", "bring": true})
        .to_string()
        .into_bytes()
}

fn read(entries: &[(&str, &[u8])]) -> Result<BringContent, BundleError> {
    read_bring(&stored_zip(entries))
}

fn db() -> Db {
    Db::open_in_memory().expect("in-memory db")
}

fn history(v: Value) -> BringHistory {
    serde_json::from_value(v).expect("a history")
}

fn content_of(h: Value) -> BringContent {
    BringContent {
        history: history(h),
        prefs: vec![],
        library: None,
        look: None,
    }
}

fn library_only(v: Value) -> BringContent {
    BringContent {
        history: BringHistory::default(),
        prefs: vec![],
        library: Some(v.to_string()),
        look: None,
    }
}

fn song(id: &str, title: &str) -> Value {
    json!({
        "id": id, "title": title, "artistName": "X", "artistId": null, "albumTitle": null, "albumId": null,
        "durationSec": 1, "thumbnail": null, "isVideo": false, "liked": false, "likedAt": 0, "lastPlayed": 0,
        "primaryArtist": "", "artistsJson": null
    })
}

fn id_of(i: usize) -> String {
    format!("s{i:010}")
}

fn temp_file(tag: &str) -> PathBuf {
    static N: AtomicU64 = AtomicU64::new(0);
    let dir = std::env::temp_dir().join(format!(
        "prism-bring-edges-{}-{}-{tag}",
        std::process::id(),
        N.fetch_add(1, Ordering::SeqCst)
    ));
    std::fs::create_dir_all(&dir).unwrap();
    dir.join("prism.db")
}

// ------------------------------------------------------------------------------------------------ empty (bundle)

#[test]
fn edge_empty_bytes_and_a_zip_with_no_entries_are_refused_by_kind() {
    assert_eq!(read_bring(&[]), Err(BundleError::NotZip));
    assert_eq!(read_bring(&[0u8; 22]), Err(BundleError::NotZip));
    assert_eq!(read(&[]), Err(BundleError::NoManifest));
}

#[test]
fn edge_an_empty_entry_is_not_json() {
    assert_eq!(
        read(&[(MANIFEST, b"")]),
        Err(BundleError::BadEntry { name: MANIFEST })
    );
    assert_eq!(
        read(&[(MANIFEST, &ok_manifest()), (HISTORY, b"")]),
        Err(BundleError::BadEntry { name: HISTORY })
    );
    assert_eq!(
        read(&[(MANIFEST, &ok_manifest()), (PREFS, b"")]),
        Err(BundleError::BadEntry { name: PREFS })
    );
}

#[test]
fn edge_empty_objects_empty_library_and_empty_look_read_without_error() {
    let c = read(&[
        (MANIFEST, &ok_manifest()),
        (HISTORY, b"{}"),
        (PREFS, b"{}"),
        ("files/library/prism.json", b""),
        ("bring/look.txt", b""),
    ])
    .expect("reads");
    assert_eq!(c.history, BringHistory::default());
    assert!(c.prefs.is_empty());
    assert_eq!(c.library.as_deref(), Some(""));
    assert_eq!(c.look.as_deref(), Some(""));
    let mut d = db();
    assert_eq!(
        merge(&mut d, &c, NOW).expect("merge"),
        BringMerged::default()
    );
}

// ------------------------------------------------------------------------------------------------ wrong (bundle)

#[test]
fn edge_history_and_prefs_of_the_wrong_json_type_are_bad_entries() {
    let mut wrong: Vec<String> = vec![];
    for (name, body) in [
        (HISTORY, "null"),
        (HISTORY, "[]"),
        (HISTORY, "\"x\""),
        (HISTORY, r#"{"songs":[null]}"#),
        (
            HISTORY,
            r#"{"plays":[{"songId":"a","timestamp":"x","playedMs":1}]}"#,
        ),
        (HISTORY, r#"{"genres":[{"key":"k","fetchedAt":1}]}"#),
        (PREFS, "null"),
        (PREFS, "[]"),
        (PREFS, r#"{"s":[]}"#),
        (PREFS, r#"{"s":null}"#),
        (PREFS, r#"{"s":{"k":null}}"#),
        (PREFS, r#"{"s":{"k":1}}"#),
    ] {
        let got = read(&[(MANIFEST, &ok_manifest()), (name, body.as_bytes())]);
        if got != Err(BundleError::BadEntry { name }) {
            wrong.push(format!("{name}: {body} read as {got:?}"));
        }
    }
    assert!(
        wrong.is_empty(),
        "{}",
        wrong.join(
            "
"
        )
    );
}

#[test]
fn edge_a_zip_cut_anywhere_is_never_a_panic_and_never_a_bring() {
    let z = bring_zip();
    for cut in [
        1,
        2,
        3,
        10,
        22,
        z.len() / 4,
        z.len() / 2,
        z.len() - 23,
        z.len() - 1,
    ] {
        assert!(
            read_bring(&z[..cut]).is_err(),
            "cut at {cut} of {} read as a bring",
            z.len()
        );
    }
}

// ------------------------------------------------------------------------------------------------ too much (bundle)

#[test]
fn edge_two_entries_each_under_the_limit_but_together_over_it_are_too_big() {
    // `{}` and then spaces: valid JSON, so only the running total can refuse it.
    let z = deflated_zip(&[
        (MANIFEST, &ok_manifest(), 0),
        (HISTORY, b"{}", 65),
        (PREFS, b"{}", 65),
    ]);
    assert!(z.len() < 1024 * 1024, "the bomb itself is small");
    assert_eq!(read_bring(&z), Err(BundleError::TooBig));
    // Each alone is fine.
    let one = deflated_zip(&[(MANIFEST, &ok_manifest(), 0), (HISTORY, b"{}", 65)]);
    assert!(read_bring(&one).is_ok());
}

#[test]
fn edge_a_huge_entry_nobody_reads_is_skipped_not_counted() {
    let z = deflated_zip(&[
        ("files/other.bin", b"", 130),
        (MANIFEST, &ok_manifest(), 0),
        (HISTORY, b"{}", 0),
    ]);
    assert!(read_bring(&z).is_ok());
}

#[test]
fn edge_thousands_of_unknown_entries_still_read() {
    let names: Vec<String> = (0..5000).map(|i| format!("junk/{i}.bin")).collect();
    let mut entries: Vec<(&str, &[u8])> = names.iter().map(|n| (n.as_str(), &b"x"[..])).collect();
    let m = ok_manifest();
    entries.push((MANIFEST, &m));
    assert!(read(&entries).is_ok());
}

// ------------------------------------------------------------------------------------------------ the merge

#[test]
fn edge_empty_strings_blank_keys_and_special_characters_are_data_not_code() {
    let nasty = "x'); DROP TABLE songs; --";
    let rtl = "\u{202e}evil\u{200b}\u{0301}";
    let mut c = content_of(json!({"songs": [
        song("nastynasty1", nasty),
        song("emojiemoji1", "\u{1F3B5} music \u{1F3B6}"),
        song("rtlrtlrtl11", rtl),
        song("nulnulnul11", "a\u{0}b"),
        song("emptyempty1", ""),
    ]}));
    c.prefs = vec![PrefStore {
        name: "lyric_offsets".into(),
        values: vec![
            (String::new(), "i:1".into()),
            ("   ".into(), "i:2".into()),
            ("k'; DROP TABLE prefs; --".into(), "s:".into()),
            ("\u{1F3B5}".into(), "s:\u{1F3B6}".into()),
        ],
    }];
    let mut d = db();
    let merged = merge(&mut d, &c, NOW).expect("merge");
    assert_eq!(merged.songs, 5, "{merged:?}");
    assert_eq!(count(&d, "songs"), 5, "the table is still there");
    assert_eq!(
        q(&d, "SELECT title FROM songs WHERE id = 'nastynasty1'"),
        vec![vec![nasty.to_string()]]
    );
    assert_eq!(
        q(&d, "SELECT title FROM songs WHERE id = 'rtlrtlrtl11'"),
        vec![vec![rtl.to_string()]]
    );
    assert_eq!(
        q(&d, "SELECT title FROM songs WHERE id = 'nulnulnul11'"),
        vec![vec!["a\u{0}b".to_string()]]
    );
    let keys = q(
        &d,
        "SELECT key, value FROM prefs WHERE store = 'lyric_offsets' ORDER BY key",
    );
    assert!(
        keys.iter().all(|r| !r[0].trim().is_empty()),
        "a blank key is skipped: {keys:?}"
    );
    assert!(keys.contains(&vec!["\u{1F3B5}".to_string(), "s:\u{1F3B6}".to_string()]));
    assert!(keys.contains(&vec![
        "k'; DROP TABLE prefs; --".to_string(),
        "s:".to_string()
    ]));
    assert_eq!(
        q(&d, "PRAGMA integrity_check"),
        vec![vec!["ok".to_string()]]
    );
    assert!(q(&d, "PRAGMA foreign_key_check").is_empty());
}

#[test]
fn edge_ten_thousand_songs_and_plays_merge_whole_and_a_second_time_changes_nothing() {
    let songs: Vec<Value> = (0..10_000).map(|i| song(&id_of(i), "T")).collect();
    let plays: Vec<Value> = (0..10_000)
        .map(|i| json!({"songId": id_of(i), "timestamp": 1000 + i as i64, "playedMs": 5, "source": null, "excluded": false}))
        .collect();
    let c = content_of(json!({"songs": songs, "plays": plays}));
    let mut d = db();
    let start = Instant::now();
    let merged = merge(&mut d, &c, NOW).expect("merge");
    assert!(
        start.elapsed() < Duration::from_secs(60),
        "10k songs and plays took {:?}",
        start.elapsed()
    );
    assert_eq!((merged.songs, merged.plays), (10_000, 10_000));
    assert_eq!(count(&d, "songs"), 10_000);
    assert_eq!(count(&d, "plays"), 10_000);
    let before = snapshot_of(&d);
    assert_eq!(
        merge(&mut d, &c, NOW + 5).expect("again"),
        BringMerged::default()
    );
    assert_eq!(snapshot_of(&d), before);
}

#[test]
fn edge_albums_saved_playlists_and_folders_stop_at_five_thousand() {
    let albums: Vec<Value> = (0..5001)
        .map(|i| json!({"id": format!("al{i}"), "title": "A", "subtitle": "", "savedAt": 1}))
        .collect();
    let saved: Vec<Value> = (0..5001)
        .map(|i| json!({"id": format!("PL{i}"), "title": "P", "subtitle": "", "savedAt": 1}))
        .collect();
    let folders: Vec<Value> = (0..5001)
        .map(|i| json!({"id": format!("f{i}"), "name": "F", "playlists": [], "createdAt": 1}))
        .collect();
    let mut d = db();
    let merged = merge(
        &mut d,
        &library_only(json!({"albums": albums, "playlists": saved, "folders": folders})),
        NOW,
    )
    .expect("merge");
    assert_eq!(merged.albums, 5000);
    assert_eq!(count(&d, "saved_albums"), 5000);
    assert_eq!(count(&d, "saved_playlists"), 5000);
    assert_eq!(count(&d, "folders"), 5000);
}

#[test]
fn edge_a_playlist_keeps_its_first_twenty_thousand_songs() {
    let songs: Vec<Value> = (0..20_001)
        .map(|i| json!({"id": id_of(i), "title": "S", "artists": [{"name": "X"}]}))
        .collect();
    let mut d = db();
    merge(
        &mut d,
        &library_only(json!({"lists": [{
            "id": "prism:big", "title": "Big", "createdAt": 1, "updatedAt": 2, "songs": songs
        }]})),
        NOW,
    )
    .expect("merge");
    assert_eq!(count(&d, "playlist_songs"), 20_000);
    assert_eq!(
        q(&d, "SELECT max(position) FROM playlist_songs"),
        vec![vec!["19999".to_string()]]
    );
}

#[test]
fn edge_a_second_writer_holding_the_database_makes_merge_an_error_and_changes_nothing() {
    let path = temp_file("busy");
    let mut d = Db::open(&path).expect("file db");
    let before = snapshot_of(&d);
    let other = rusqlite::Connection::open(&path).unwrap();
    other.execute_batch("BEGIN IMMEDIATE").unwrap();
    let got = merge(&mut d, &content_of(json!({"songs": [song(A, "T")]})), NOW);
    assert!(
        matches!(got, Err(DbError::Sqlite(_))),
        "a locked database is Err(Sqlite), got {got:?}"
    );
    assert_eq!(snapshot_of(&d), before);
    other.execute_batch("ROLLBACK").unwrap();
    assert_eq!(
        merge(&mut d, &content_of(json!({"songs": [song(A, "T")]})), NOW)
            .expect("retry once the lock is gone")
            .songs,
        1
    );
    drop(other);
    drop(d);
    let _ = std::fs::remove_dir_all(path.parent().unwrap());
}

#[test]
fn edge_a_second_look_after_a_first_never_leaves_two_rows() {
    let mut d = db();
    let mut c = content_of(json!({}));
    c.look = Some("FIRST".into());
    merge(&mut d, &c, NOW).expect("first");
    c.look = Some("SECOND".into());
    merge(&mut d, &c, NOW + 1).expect("second");
    assert_eq!(
        q(
            &d,
            "SELECT count(*) FROM prefs WHERE store = 'looks' AND key = 'brought'"
        ),
        vec![vec!["1".to_string()]]
    );
}

// ------------------------------------------------------------------------------------------------ the PC and the phones

struct Pc {
    local: Arc<PcLocal>,
    peer: Arc<Peer>,
    db: Arc<Mutex<Db>>,
}

fn pc() -> Pc {
    let db = Arc::new(Mutex::new(Db::open_in_memory().expect("in-memory db")));
    let clock = fixed_clock(T0);
    let local = Arc::new(
        PcLocal::with(db.clone(), PC_NAME, clock.clone(), PairingCode::new())
            .expect("PcLocal")
            .with_bring(Duration::from_secs(30)),
    );
    let peer = Arc::new(Peer::with(local.clone() as Arc<dyn Local>, fast(), clock));
    Pc { local, peer, db }
}

impl Pc {
    fn snapshot(&self) -> Snapshot {
        snapshot_of(&self.db.lock().unwrap())
    }
    fn state(&self) -> Option<BringIn> {
        self.local.bring_state()
    }
    fn settle(&self) {
        wait_until("the bring is over", || {
            self.state().is_some_and(|s| s.done || s.failed)
        });
    }
}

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
}

impl Local for MemLocal {
    fn name(&self) -> String {
        self.name.clone()
    }
    fn device(&self) -> String {
        self.device.clone()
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

struct Rx {
    addr: SocketAddr,
    #[allow(dead_code)]
    served: mpsc::Receiver<Served>,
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

fn bring_with_hash(caller: &Peer, addr: SocketAddr, bundle: Vec<u8>, sha256: String) -> CallResult {
    caller.request(
        &mut connect(addr),
        Request::Bring { bundle, sha256 },
        &Expect::default(),
        &mut no_code,
    )
}

fn bring_of(caller: &Peer, addr: SocketAddr, bundle: Vec<u8>) -> CallResult {
    let sha256 = bring::sha256_hex(&bundle);
    bring_with_hash(caller, addr, bundle, sha256)
}

/// A phone that knows only the wire and the crypto.
struct Phone {
    link: Link,
}

/// `auth`: the key it proves with (None: it never proves); `seal`: whether it seals after `auth_ok`.
fn phone_at(
    addr: SocketAddr,
    device: &str,
    auth: Option<&[u8; 32]>,
    seal: bool,
) -> Result<Phone, Option<Msg>> {
    let mut link = Link::new(TcpStream::connect(addr).unwrap()).unwrap();
    link.set_timeout(Duration::from_secs(8)).unwrap();
    let private = crypto::new_private_key();
    let public = crypto::public_key(&private);
    let nonce = hex(&crypto::new_private_key()[..16]);
    link.send(&Msg::Hello {
        name: "Pixel".into(),
        device: device.into(),
        version: 2,
        key: hex(&public),
        nonce: nonce.clone(),
        tv: false,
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
    let Some(key) = auth else {
        return Ok(Phone { link });
    };
    let t = Transcript {
        caller_device: device.into(),
        receiver_device: their_device,
        caller_key: hex(&public),
        receiver_key: their_key.clone(),
        caller_nonce: nonce,
        receiver_nonce: their_nonce,
        caller_tv: false,
        receiver_tv: their_tv,
    }
    .text();
    link.send(&Msg::Auth {
        mac: crypto::proof(key, "c", &t),
    })
    .unwrap();
    match link.read() {
        Some(Msg::AuthOk { .. }) => {}
        other => return Err(other),
    }
    if seal {
        let shared = crypto::shared(&private, &key32(&their_key)).expect("a real key");
        let (to_receiver, to_caller) = crypto::session_keys(&shared, key, &t);
        link.set_channel(SealedChannel::new(to_receiver, to_caller));
    }
    Ok(Phone { link })
}

const KEY: [u8; 32] = [0x33u8; 32];

/// A phone paired with the PC and connected, sealed.
fn phone(pc: &Pc, rx: &Rx, device: &str) -> Phone {
    assert!(pc.local.save_pairing(device, "Pixel", &KEY));
    phone_at(rx.addr, device, Some(&KEY), true).unwrap_or_else(|e| panic!("auth refused: {e:?}"))
}

impl Phone {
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
    fn raw_chunk(&mut self, n: i32, data: &str) {
        self.link
            .send(&Msg::BringChunk {
                n,
                data: data.into(),
            })
            .unwrap();
    }
    fn read(&mut self) -> Option<Msg> {
        self.link.read()
    }
}

/// Reads on and asserts the PC never says `ok` or `bring_got` (it may close, or deny).
fn assert_no_go_ahead(p: &mut Phone, what: &str) {
    p.link.set_timeout(Duration::from_secs(3)).unwrap();
    loop {
        match p.read() {
            Some(Msg::Ok) | Some(Msg::BringGot { .. }) => panic!("{what}: the PC went ahead"),
            Some(_) => continue,
            None => return,
        }
    }
}

// ------------------------------------------------------------------------------------------------ wrong (link)

#[test]
fn edge_a_begin_with_a_hash_that_is_not_64_hex_characters_is_denied_before_any_state() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    for bad in [
        String::new(),
        "g".repeat(64),
        "ab".repeat(32) + "a",
        "é".repeat(32), // 64 bytes, 32 characters
        format!("{} ", "a".repeat(63)),
        "-".repeat(64),
    ] {
        let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), true).unwrap();
        p.begin(10, &bad, 1);
        assert_eq!(p.read(), Some(denied_msg(reason::LATEST)), "hash {bad:?}");
    }
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_begin_with_extreme_sizes_and_chunk_counts_is_denied_and_costs_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    let h = "ab".repeat(32);
    for (size, chunks, want) in [
        (i64::MAX, 1, reason::BRING_TOO_BIG),
        (i64::MAX, i32::MAX, reason::BRING_TOO_BIG),
        (MAX_BYTES + 1, 1, reason::BRING_TOO_BIG),
        (i64::MIN, 1, reason::LATEST),
        (10, -1, reason::LATEST),
        (10, i32::MAX, reason::LATEST),
        (10, i32::MIN, reason::LATEST),
        (10, 0, reason::LATEST),
        (0, 0, reason::LATEST),
        (CHUNK as i64 + 1, 1, reason::LATEST),
        (CHUNK as i64, 2, reason::LATEST),
    ] {
        let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), true).unwrap();
        p.begin(size, &h, chunks);
        assert_eq!(
            p.read(),
            Some(denied_msg(want)),
            "size {size}, chunks {chunks}"
        );
    }
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_an_empty_chunk_for_a_nonempty_bundle_does_not_check_out() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), true).unwrap();
    p.begin(10, &bring::sha256_hex(&blob(10)), 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.raw_chunk(0, "");
    assert_eq!(p.read(), Some(Msg::BringGot { n: 0 }));
    p.link.send(&Msg::BringEnd).unwrap();
    assert_eq!(p.read(), Some(denied_msg(reason::BRING_DIDNT_CHECK_OUT)));
    pc.settle();
    assert!(pc.state().unwrap().failed);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_chunk_that_repeats_skips_goes_back_or_is_negative_ends_the_link() {
    let all = blob(CHUNK * 2 + 5);
    let h = bring::sha256_hex(&all);
    for order in [vec![0, 0], vec![0, 2], vec![1], vec![-1], vec![0, 1, 1]] {
        let pc = pc();
        let rx = rx(pc.peer.clone());
        assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
        let before = pc.snapshot();
        let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), true).unwrap();
        p.begin(all.len() as i64, &h, 3);
        assert_eq!(p.read(), Some(Msg::Ok));
        let mut ended = false;
        for n in &order {
            let at = (*n).clamp(0, 2) as usize * CHUNK;
            p.chunk(*n, &all[at..(at + CHUNK).min(all.len())]);
            match p.read() {
                Some(Msg::BringGot { .. }) => {}
                _ => {
                    ended = true;
                    break;
                }
            }
        }
        if !ended {
            ended = p.read().is_none();
        }
        assert!(ended, "order {order:?}: the PC kept the link");
        pc.settle();
        assert!(pc.state().unwrap().failed, "order {order:?}");
        assert_eq!(pc.snapshot(), before, "order {order:?}");
    }
}

#[test]
fn edge_a_chunk_that_is_not_base64_ends_the_link() {
    for bad in ["*not base64*", "AA-A", "A", "====", "QUJD\nREVG"] {
        let pc = pc();
        let rx = rx(pc.peer.clone());
        assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
        let before = pc.snapshot();
        let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), true).unwrap();
        p.begin(6, &bring::sha256_hex(b"ABCDEF"), 1);
        assert_eq!(p.read(), Some(Msg::Ok));
        p.raw_chunk(0, bad);
        assert_eq!(p.read(), None, "{bad:?}");
        pc.settle();
        assert_eq!(pc.snapshot(), before, "{bad:?}");
    }
}

#[test]
fn edge_a_second_chunk_instead_of_bring_end_ends_the_link() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), true).unwrap();
    p.begin(5, &bring::sha256_hex(&blob(5)), 1);
    assert_eq!(p.read(), Some(Msg::Ok));
    p.chunk(0, &blob(5));
    assert_eq!(p.read(), Some(Msg::BringGot { n: 0 }));
    p.chunk(1, &blob(5));
    assert_eq!(p.read(), None);
    pc.settle();
    assert!(pc.state().unwrap().failed);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_caller_whose_hash_is_for_other_bytes_changes_nothing_and_the_right_hash_then_works() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let caller = caller_peer(&phone);
    let before = pc.snapshot();
    let mut other = bring_zip();
    other.push(0);
    let wrong = bring::sha256_hex(&other);
    assert_eq!(
        bring_with_hash(&caller, rx.addr, bring_zip(), wrong),
        failed(reason::BRING_DIDNT_CHECK_OUT)
    );
    pc.settle();
    assert_eq!(pc.snapshot(), before);
    assert_eq!(
        bring_of(&caller, rx.addr, bring_zip()),
        CallResult::Done { peer: None }
    );
}

// ------------------------------------------------------------------------------------------------ twice

#[test]
fn edge_a_bring_after_a_failed_one_and_after_a_finished_one_is_taken_each_time() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let caller = caller_peer(&phone);
    let junk = blob(1000);
    assert_eq!(
        bring_of(&caller, rx.addr, junk),
        failed(reason::BRING_FAILED)
    );
    pc.settle();
    assert!(pc.state().unwrap().failed);
    for round in 0..3 {
        assert_eq!(
            bring_of(&caller, rx.addr, bring_zip()),
            CallResult::Done { peer: None },
            "round {round}"
        );
        wait_until("done", || pc.state().is_some_and(|s| s.done));
        let s = pc.state().unwrap();
        assert!(s.done && !s.failed, "round {round}: {s:?}");
        if round == 0 {
            assert_eq!(s.merged.map(|m| m.songs), Some(3));
        } else {
            assert_eq!(
                s.merged,
                Some(BringMerged::default()),
                "round {round}: nothing new the second and third time"
            );
        }
    }
}

// ------------------------------------------------------------------------------------------------ at once

#[test]
fn edge_six_phones_bringing_at_once_give_one_merge_and_busy_for_the_rest() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let callers: Vec<_> = (0..6)
        .map(|i| {
            let p = paired(&pc, &format!("Phone{i}"), &format!("phone-{i}"));
            Arc::new(caller_peer(&p))
        })
        .collect();
    let bundle = bring_zip();
    let gate = Arc::new(std::sync::Barrier::new(callers.len()));
    let handles: Vec<_> = callers
        .into_iter()
        .map(|c| {
            let (gate, bundle, addr) = (gate.clone(), bundle.clone(), rx.addr);
            thread::spawn(move || {
                gate.wait();
                bring_of(&c, addr, bundle)
            })
        })
        .collect();
    let results: Vec<CallResult> = handles.into_iter().map(|h| h.join().unwrap()).collect();
    let done = results
        .iter()
        .filter(|r| matches!(r, CallResult::Done { .. }))
        .count();
    assert!(done >= 1, "someone got through: {results:?}");
    for r in &results {
        match r {
            CallResult::Done { .. } => {}
            CallResult::Failed { reason } => assert!(
                reason.starts_with("Already bringing in Prism from "),
                "the others are told it is busy, got {reason:?}"
            ),
            other => panic!("unexpected {other:?}"),
        }
    }
    pc.settle();
    let mut reference = db();
    let content = read_bring(&bundle).unwrap();
    merge(&mut reference, &content, T0 as i64).unwrap();
    let ours = pc.snapshot();
    let only = |s: &Snapshot, t: &str| s.iter().find(|(n, _)| n == t).unwrap().1.clone();
    let theirs = snapshot_of(&reference);
    for t in [
        "songs",
        "likes",
        "plays",
        "playlists",
        "playlist_songs",
        "saved_albums",
    ] {
        assert_eq!(only(&ours, t), only(&theirs, t), "{t}");
    }
}

#[test]
fn edge_one_phone_connecting_six_times_at_once_is_served_each_time_or_told_busy() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let caller = Arc::new(caller_peer(&phone));
    let bundle = bring_zip();
    let handles: Vec<_> = (0..6)
        .map(|_| {
            let (c, b, addr) = (caller.clone(), bundle.clone(), rx.addr);
            thread::spawn(move || bring_of(&c, addr, b))
        })
        .collect();
    for h in handles {
        match h.join().unwrap() {
            CallResult::Done { .. } => {}
            CallResult::Failed { reason } => {
                assert!(
                    reason.starts_with("Already bringing in Prism from "),
                    "{reason}"
                )
            }
            other => panic!("unexpected {other:?}"),
        }
    }
    pc.settle();
    let mut reference = db();
    merge(&mut reference, &read_bring(&bundle).unwrap(), T0 as i64).unwrap();
    assert_eq!(
        count(&pc.db.lock().unwrap(), "songs"),
        count(&reference, "songs")
    );
}

// ------------------------------------------------------------------------------------------------ without access

#[test]
fn edge_a_phone_that_never_proves_itself_gets_no_go_ahead_and_changes_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    let mut p = phone_at(rx.addr, "phone-1", None, false).unwrap();
    p.begin(5, &bring::sha256_hex(&blob(5)), 1);
    assert_no_go_ahead(&mut p, "no auth");
    drop(p);
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_phone_that_has_never_been_paired_gets_no_go_ahead_and_changes_nothing() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let before = pc.snapshot();
    let mut p = phone_at(rx.addr, "stranger", None, false).unwrap();
    p.begin(5, &bring::sha256_hex(&blob(5)), 1);
    assert_no_go_ahead(&mut p, "stranger");
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_phone_with_the_wrong_key_is_refused_and_its_bring_never_starts() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    let wrong = [0x44u8; 32];
    match phone_at(rx.addr, "phone-1", Some(&wrong), true) {
        Ok(_) => panic!("a wrong key was accepted"),
        Err(Some(Msg::Denied { .. })) | Err(None) => {}
        Err(other) => panic!("unexpected {other:?}"),
    }
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_proved_phone_that_forgets_to_seal_gets_no_go_ahead() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    assert!(pc.local.save_pairing("phone-1", "Pixel", &KEY));
    let before = pc.snapshot();
    let mut p = phone_at(rx.addr, "phone-1", Some(&KEY), false).unwrap();
    p.begin(5, &bring::sha256_hex(&blob(5)), 1);
    assert_no_go_ahead(&mut p, "unsealed");
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
}

#[test]
fn edge_a_chunk_or_end_with_no_begin_is_not_answered() {
    for second in [0, 1] {
        let pc = pc();
        let rx = rx(pc.peer.clone());
        let mut p = phone(&pc, &rx, "phone-1");
        let before = pc.snapshot();
        if second == 0 {
            p.chunk(0, b"abc");
        } else {
            p.link.send(&Msg::BringEnd).unwrap();
        }
        assert_no_go_ahead(&mut p, "no begin");
        assert_eq!(pc.state(), None);
        assert_eq!(pc.snapshot(), before);
    }
}

#[test]
fn edge_a_phone_the_pc_has_forgotten_cannot_bring() {
    let pc = pc();
    let rx = rx(pc.peer.clone());
    let phone = paired(&pc, "Pixel", "phone-1");
    let caller = caller_peer(&phone);
    pc.local.forget("phone-1").expect("forget");
    let before = pc.snapshot();
    let got = bring_of(&caller, rx.addr, bring_zip());
    assert!(
        !matches!(got, CallResult::Done { .. }),
        "a forgotten phone is refused, got {got:?}"
    );
    assert_eq!(pc.state(), None);
    assert_eq!(pc.snapshot(), before);
    assert_eq!(
        q(&pc.db.lock().unwrap(), "SELECT count(*) FROM songs"),
        vec![vec!["0".to_string()]]
    );
}

#[test]
fn edge_a_pc_without_bring_turned_on_takes_nothing_from_a_paired_phone() {
    let db = Arc::new(Mutex::new(Db::open_in_memory().unwrap()));
    let clock = fixed_clock(T0);
    let local =
        Arc::new(PcLocal::with(db.clone(), PC_NAME, clock.clone(), PairingCode::new()).unwrap());
    let peer = Arc::new(Peer::with(local.clone() as Arc<dyn Local>, fast(), clock));
    let rx = rx(peer);
    let phone = MemLocal::new("Pixel", "phone-1");
    assert!(local.save_pairing("phone-1", "Pixel", &KEY));
    assert!(phone.save_pairing(&local.device(), PC_NAME, &KEY));
    let before = snapshot_of(&db.lock().unwrap());
    assert_eq!(
        bring_of(&caller_peer(&phone), rx.addr, bring_zip()),
        failed(reason::LATEST)
    );
    assert_eq!(snapshot_of(&db.lock().unwrap()), before);
    assert_eq!(local.bring_state(), None);
}

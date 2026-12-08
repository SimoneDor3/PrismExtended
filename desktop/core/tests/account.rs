//! S1.3: sign-in, account and sign-out (F-003 AC-001, AC-006; D-016, D-020, D-034, D-035, D-036).
//!
//! The phone sends the YouTube Music session over the paired link; the PC keeps it sealed in the db with a key in a
//! DPAPI-protected file (D-036; a `MemoryKeys` here, the real `DpapiFile` where noted), builds the account's `InnerTube` client from it, and on sign-out leaves
//! nothing of it on disk. Every test works in its own temp folder or in memory.
//!
//! The interface these tests hold `prism_core` to (plan S1.3, Interface):
//! - `secrets::{KEY_FILE, AAD, SecretError, KeyStore, DpapiFile (windows), MemoryKeys, seal_session,
//!   open_session, save_session, load_session, delete_session}`.
//! - `account::{SIGN_IN_KEYS, PREFS_STORE, ACCOUNT_SCOPED, AccountInfo, SignInError, Accounts}`.
//! - `ytm::client::{Locale::from_tag, Locale::system, InnerTube::with_visitor_saver, Session: PartialEq}`.
//! - `link::peer::{reason::COULDNT_SAVE_SIGN_IN, PairState::SignedIn, PcLocal::with_accounts}`.
//!
//! Without a build that has these, this file does not compile: that is the failure before S1.3 is built.

use prism_core::account::{
    ACCOUNT_SCOPED, AccountInfo, Accounts, PREFS_STORE, SIGN_IN_KEYS, SignInError,
};
use prism_core::db::{Db, DbError};
use prism_core::link::peer::{
    self, CallResult, Clock, Expect, LinkPeer, Local, PairEvent, PairState, PcLocal, Peer, Request,
    Server, Timing, reason,
};
use prism_core::link::wire::Link;
use prism_core::secrets::{
    AAD, KEY_FILE, KeyStore, MemoryKeys, SecretError, delete_session, load_session, open_session,
    save_session, seal_session,
};
use prism_core::ytm::client::{Locale, Session};
use prism_core::ytm::req;
use serde_json::Value;
use std::collections::{BTreeMap, HashMap};
use std::io::{Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const PC_NAME: &str = "Test PC";
const PHONE: &str = "Pixel";
const T0: u64 = 1_765_000_000_000;
const COOKIE: &str = "SAPISID=PrismTestSapisid0001; __Secure-3PAPISID=PrismTestSapisid0001; SID=PrismTestSid0000000001";

// ------------------------------------------------------------------------------------------------ helpers

static COUNTER: AtomicU32 = AtomicU32::new(0);

/// A fresh temp folder, removed on drop (also when the test fails).
struct Dir(PathBuf);

impl Dir {
    fn new() -> Dir {
        let n = COUNTER.fetch_add(1, Ordering::SeqCst);
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        let p = std::env::temp_dir().join(format!(
            "prism_account_test_{}_{}_{}",
            std::process::id(),
            n,
            nanos
        ));
        std::fs::create_dir_all(&p).expect("temp folder");
        Dir(p)
    }
    fn file(&self, name: &str) -> PathBuf {
        self.0.join(name)
    }
    /// Every file in the folder: (name, bytes).
    fn files(&self) -> Vec<(String, Vec<u8>)> {
        std::fs::read_dir(&self.0)
            .expect("read folder")
            .map(|e| {
                let p = e.expect("entry").path();
                (
                    p.file_name().unwrap().to_string_lossy().into_owned(),
                    std::fs::read(&p).unwrap_or_default(),
                )
            })
            .collect()
    }
}

impl Drop for Dir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn holds(hay: &[u8], needle: &str) -> bool {
    !needle.is_empty() && hay.windows(needle.len()).any(|w| w == needle.as_bytes())
}

/// The needles found in any file of [dir], as "file: needle".
fn found_in(dir: &Dir, needles: &[&str]) -> Vec<String> {
    let mut out = Vec::new();
    for (name, bytes) in dir.files() {
        for n in needles {
            if holds(&bytes, n) {
                out.push(format!("{name}: {n}"));
            }
        }
    }
    out
}

/// The fixture the phone's `Settings.forBackup` shape gives: (values, account).
fn fixture() -> (BTreeMap<String, String>, String) {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/link/sign_in.json");
    let text = std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()));
    let v: Value = serde_json::from_str(&text).expect("sign_in.json is JSON");
    let values = v["values"]
        .as_object()
        .expect("values")
        .iter()
        .map(|(k, v)| (k.clone(), v.as_str().expect("text").to_string()))
        .collect();
    (values, v["account"].as_str().expect("account").to_string())
}

fn values(pairs: &[(&str, &str)]) -> BTreeMap<String, String> {
    pairs
        .iter()
        .map(|(k, v)| (k.to_string(), v.to_string()))
        .collect()
}

fn fast() -> Timing {
    Timing {
        refused_auth_pause: Duration::from_millis(0),
        wrong_code_pause: Duration::from_millis(10),
        ..Timing::default()
    }
}

fn mem_db() -> Arc<Mutex<Db>> {
    Arc::new(Mutex::new(Db::open_in_memory().expect("in-memory db")))
}

fn en() -> Locale {
    Locale::new("en", "US")
}

/// All rows of the `account` store: (key, value, changed_at, deleted), sorted by key.
fn account_rows(db: &Arc<Mutex<Db>>) -> Vec<(String, String, i64, i64)> {
    let db = db.lock().unwrap_or_else(|e| e.into_inner());
    let mut st = db
        .conn()
        .prepare("SELECT key, value, changed_at, deleted FROM prefs WHERE store = 'account' ORDER BY key")
        .expect("prepare");
    st.query_map([], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)))
        .expect("query")
        .map(|r| r.expect("row"))
        .collect()
}

fn session_value(db: &Arc<Mutex<Db>>) -> Option<String> {
    account_rows(db)
        .into_iter()
        .find(|r| r.0 == "session")
        .map(|r| r.1)
}

fn sql(db: &Arc<Mutex<Db>>, text: &str) {
    let db = db.lock().unwrap_or_else(|e| e.into_inner());
    db.conn().execute_batch(text).expect("sql");
}

fn count(db: &Arc<Mutex<Db>>, text: &str) -> i64 {
    let db = db.lock().unwrap_or_else(|e| e.into_inner());
    db.conn().query_row(text, [], |r| r.get(0)).expect("count")
}

/// The PC: accounts on `MemoryKeys`, a `PcLocal` that uses them, a `Peer`.
struct Pc {
    db: Arc<Mutex<Db>>,
    keys: Arc<MemoryKeys>,
    accounts: Arc<Accounts>,
    local: Arc<PcLocal>,
    peer: Arc<Peer>,
}

fn clock() -> Clock {
    let now = Arc::new(AtomicU64::new(T0));
    Arc::new(move || now.load(Ordering::SeqCst))
}

fn pc_on(db: Arc<Mutex<Db>>, keys: Arc<MemoryKeys>) -> Pc {
    pc_with_store(db, keys.clone() as Arc<dyn KeyStore>, keys)
}

/// A PC whose key store is [store]. [keys] is only what `Pc::keys` shows: pass an unused `MemoryKeys` when [store]
/// is another kind (the real `DpapiFile`).
fn pc_with_store(db: Arc<Mutex<Db>>, store: Arc<dyn KeyStore>, keys: Arc<MemoryKeys>) -> Pc {
    let accounts = Arc::new(Accounts::with(db.clone(), store, clock(), en()));
    let local = Arc::new(
        PcLocal::open(db.clone(), PC_NAME)
            .expect("PcLocal")
            .with_accounts(accounts.clone()),
    );
    let peer = Arc::new(Peer::with(
        local.clone() as Arc<dyn Local>,
        fast(),
        peer::system_clock(),
    ));
    Pc {
        db,
        keys,
        accounts,
        local,
        peer,
    }
}

fn pc() -> Pc {
    pc_on(mem_db(), Arc::new(MemoryKeys::default()))
}

/// Accounts alone, no link.
fn bare() -> (Arc<Mutex<Db>>, Arc<MemoryKeys>, Arc<Accounts>) {
    let (db, keys) = (mem_db(), Arc::new(MemoryKeys::default()));
    let accounts = Arc::new(Accounts::with(
        db.clone(),
        keys.clone() as Arc<dyn KeyStore>,
        clock(),
        en(),
    ));
    (db, keys, accounts)
}

fn cookie_session(cookie: &str) -> Session {
    Session {
        cookie: cookie.into(),
        visitor_data: "".into(),
        data_sync_id: "".into(),
        auth_user: 0,
    }
}

/// The phone, in memory.
struct MemLocal {
    name: String,
    device: String,
    keys: Mutex<HashMap<String, [u8; 32]>>,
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

/// A paired phone calling the PC's server on loopback.
struct Phone {
    _server: Server,
    addr: SocketAddr,
    caller: Peer,
}

impl Phone {
    /// Starts the server and pairs the phone with the code the PC shows.
    fn paired_with(pc: &Pc) -> Phone {
        let server = Server::start_at(pc.peer.clone(), 0).expect("server");
        let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
        let me = Arc::new(MemLocal {
            name: PHONE.into(),
            device: "phone-1".into(),
            keys: Mutex::new(HashMap::new()),
        });
        let caller = Peer::with(me as Arc<dyn Local>, fast(), peer::system_clock());
        let phone = Phone {
            _server: server,
            addr,
            caller,
        };
        let shown = pc.local.open_pairing();
        let got = phone.call(Request::Pair, &mut |_: &str| Some(shown.clone()));
        assert!(
            matches!(
                got,
                CallResult::Done {
                    peer: Some(LinkPeer { .. })
                }
            ),
            "the phone pairs: {got:?}"
        );
        phone
    }

    fn call(&self, request: Request, ask: &mut dyn FnMut(&str) -> Option<String>) -> CallResult {
        let mut link = Link::new(TcpStream::connect(self.addr).unwrap()).unwrap();
        self.caller
            .request(&mut link, request, &Expect::default(), ask)
    }

    fn sign_in(&self, values: BTreeMap<String, String>, account: &str) -> CallResult {
        self.call(
            Request::SignIn {
                values,
                account: account.into(),
            },
            &mut |_: &str| panic!("a paired phone is not asked for a code"),
        )
    }
}

fn failed(reason: &str) -> CallResult {
    CallResult::Failed {
        reason: reason.into(),
    }
}

fn done() -> CallResult {
    CallResult::Done { peer: None }
}

fn is_signed_in_state(s: &PairState) -> bool {
    matches!(s, PairState::SignedIn { .. })
}

// A local YouTube server, as `ytm_client.rs`: GET / gives `page`; each POST takes the next of `script`.

#[derive(Clone, Debug)]
struct Seen {
    method: String,
    headers: HashMap<String, String>,
    body: String,
}

struct Yt {
    addr: SocketAddr,
    seen: Arc<Mutex<Vec<Seen>>>,
}

impl Yt {
    fn base(&self) -> String {
        format!("http://{}", self.addr)
    }
    fn posts(&self) -> Vec<Seen> {
        self.seen
            .lock()
            .unwrap()
            .iter()
            .filter(|s| s.method == "POST")
            .cloned()
            .collect()
    }
}

fn read_request(stream: &mut TcpStream) -> Option<Seen> {
    let mut buf = Vec::new();
    let mut chunk = [0u8; 4096];
    let head_end = loop {
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break i;
        }
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            return None;
        }
        buf.extend_from_slice(&chunk[..n]);
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).to_string();
    let mut lines = head.split("\r\n");
    let method = lines.next()?.split(' ').next()?.to_string();
    let headers: HashMap<String, String> = lines
        .filter_map(|l| l.split_once(':'))
        .map(|(k, v)| (k.trim().to_lowercase(), v.trim().to_string()))
        .collect();
    let len: usize = headers
        .get("content-length")
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    let mut body = buf[head_end + 4..].to_vec();
    while body.len() < len {
        let n = stream.read(&mut chunk).ok()?;
        if n == 0 {
            break;
        }
        body.extend_from_slice(&chunk[..n]);
    }
    Some(Seen {
        method,
        headers,
        body: String::from_utf8_lossy(&body).to_string(),
    })
}

fn yt(page: &str) -> Yt {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
    let addr = listener.local_addr().unwrap();
    let seen = Arc::new(Mutex::new(Vec::new()));
    let log = seen.clone();
    let page = page.to_string();
    std::thread::spawn(move || {
        for conn in listener.incoming() {
            let Ok(mut stream) = conn else { continue };
            let Some(req) = read_request(&mut stream) else {
                continue;
            };
            let body = if req.method == "GET" {
                page.clone()
            } else {
                "{}".to_string()
            };
            log.lock().unwrap().push(req);
            let reply = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                body.len()
            );
            let _ = stream.write_all(reply.as_bytes());
            let _ = stream.flush();
        }
    });
    Yt { addr, seen }
}

fn home() -> req::Request {
    req::browse("FEmusic_home", None)
}

const VISITOR_PAGE: &str = r#"<html>"INNERTUBE_CLIENT_VERSION":"1.20250101.01.00","VISITOR_DATA":"CgtQcmlzbVZpc2l0b3I%3D"</html>"#;
const VISITOR_ID: &str = "CgtQcmlzbVZpc2l0b3I%3D";

// ------------------------------------------------------------------------------------------------ constants

#[test]
fn f003_ac001_the_names_the_plan_pins() {
    assert_eq!(
        SIGN_IN_KEYS,
        &[
            "cookie",
            "visitor_data",
            "data_sync_id",
            "auth_user",
            "account_name",
            "account_email",
            "account_avatar"
        ]
    );
    assert_eq!(PREFS_STORE, "account");
    assert_eq!(
        ACCOUNT_SCOPED,
        &["DELETE FROM prefs WHERE store = 'account'"]
    );
    assert_eq!(KEY_FILE, "session.key");
    assert_eq!(AAD, b"prism.session.v1");
    assert_eq!(
        reason::COULDNT_SAVE_SIGN_IN,
        "Couldn't save the sign-in. Try again."
    );
}

// ------------------------------------------------------------------------------------------------ AC-001: over the link

#[test]
fn f003_ac001_a_fixture_sign_in_over_the_link_signs_the_pc_in() {
    let dir = Dir::new();
    let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
    let pc = pc_on(db.clone(), Arc::new(MemoryKeys::default()));
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();

    assert_eq!(phone.sign_in(v, &account), done());

    assert_eq!(
        pc.local.pair_state(),
        PairState::SignedIn {
            account: "listener@example.com".into(),
            from: PHONE.into()
        }
    );
    assert!(pc.accounts.signed_in());
    assert_eq!(
        pc.accounts.account().expect("db"),
        Some(AccountInfo {
            name: "Prism Test Listener".into(),
            email: "listener@example.com".into(),
            avatar: "https://example.com/avatars/prism-test-listener.jpg".into(),
            from: PHONE.into(),
        })
    );
    let s = pc.accounts.session().expect("a session");
    assert_eq!(s.cookie, COOKIE);
    assert_eq!(s.data_sync_id, "BRAND123||USER456");
    assert_eq!(s.auth_user, 1);
    assert_eq!(s.visitor_data, "");
    assert!(pc.keys.key().is_some(), "the key is held");

    // Only the account's own rows; the three keys that must not arrive left no trace anywhere.
    let keys: Vec<String> = account_rows(&db).into_iter().map(|r| r.0).collect();
    assert_eq!(
        keys,
        [
            "account_avatar",
            "account_email",
            "account_name",
            "session",
            "signed_in_from"
        ]
    );
    let extra = [
        "DiscordMustNotArrive01",
        "LastfmMustNotArrive01",
        "1700000000000",
        "account_saved_at",
        "discord_token",
        "lastfm_session",
    ];
    assert_eq!(found_in(&dir, &extra), Vec::<String>::new());
    assert_eq!(
        count(
            &db,
            "SELECT count(*) FROM prefs WHERE value LIKE '%MustNotArrive%'"
        ),
        0
    );
}

#[test]
fn f003_ac001_the_info_rows_are_typed_text_stamped_with_the_clock() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v, &account), done());
    let rows: HashMap<String, (String, i64, i64)> = account_rows(&pc.db)
        .into_iter()
        .map(|r| (r.0, (r.1, r.2, r.3)))
        .collect();
    let text = |k: &str| rows[k].0.clone();
    assert_eq!(text("account_name"), "s:Prism Test Listener");
    assert_eq!(text("account_email"), "s:listener@example.com");
    assert_eq!(
        text("account_avatar"),
        "s:https://example.com/avatars/prism-test-listener.jpg"
    );
    assert_eq!(text("signed_in_from"), format!("s:{PHONE}"));
    assert!(text("session").starts_with("s:"));
    for (k, (_, at, deleted)) in &rows {
        if k == "session" || k.starts_with("account_") || k == "signed_in_from" {
            assert_eq!(*deleted, 0, "{k} is live");
        }
        assert!(*at > 0, "{k} has a change time");
    }
    assert_eq!(rows["account_name"].1, T0 as i64);
    assert_eq!(rows["session"].1, T0 as i64);
}

#[test]
fn f003_ac001_a_sign_in_with_only_a_cookie_leaves_the_rest_blank() {
    let (_, _, accounts) = bare();
    let got = accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .expect("signed in");
    assert_eq!(
        got,
        AccountInfo {
            name: "".into(),
            email: "".into(),
            avatar: "".into(),
            from: PHONE.into()
        }
    );
    assert_eq!(accounts.account().unwrap(), Some(got));
    let s = accounts.session().unwrap();
    assert_eq!(
        (
            s.visitor_data.as_str(),
            s.data_sync_id.as_str(),
            s.auth_user
        ),
        ("", "", 0)
    );
}

#[test]
fn f003_ac001_no_account_means_no_info_and_no_session() {
    let (_, _, accounts) = bare();
    assert_eq!(accounts.session(), None);
    assert_eq!(accounts.account().unwrap(), None);
    assert!(!accounts.signed_in());
}

#[test]
fn f003_ac001_a_sign_in_without_a_usable_cookie_is_refused_and_changes_nothing() {
    let (fix, account) = fixture();
    let without = {
        let mut v = fix.clone();
        v.remove("cookie");
        v
    };
    let with = |c: &str| {
        let mut v = fix.clone();
        v.insert("cookie".into(), c.into());
        v
    };
    let under_another_key = {
        let mut v = fix.clone();
        v.remove("cookie");
        v.insert("cookies".into(), format!("s:{COOKIE}"));
        v.insert("visitor_data".into(), format!("s:{COOKIE}"));
        v
    };
    let cases = [
        ("missing", without),
        ("s: empty", with("s:")),
        ("s: blanks", with("s:   ")),
        ("s: tab and newline", with("s:\t\n ")),
        ("int tag", with("i:5")),
        ("long tag", with("l:5")),
        ("no tag", with(COOKIE)),
        ("under another key", under_another_key),
    ];
    for (name, v) in cases {
        let pc = pc();
        let phone = Phone::paired_with(&pc);
        assert_eq!(
            phone.sign_in(v, &account),
            failed(&reason::not_a_tv(PC_NAME)),
            "{name}"
        );
        assert_eq!(pc.keys.key(), None, "{name}: no key");
        assert_eq!(account_rows(&pc.db), vec![], "{name}: no rows");
        assert!(
            !is_signed_in_state(&pc.local.pair_state()),
            "{name}: not SignedIn"
        );
        assert_eq!(pc.accounts.session(), None, "{name}");
        assert!(!pc.accounts.signed_in(), "{name}");
    }
}

#[test]
fn f003_ac001_a_refused_sign_in_leaves_the_account_that_was_in() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v, &account), done());
    let (key, sealed, before) = (
        pc.keys.key(),
        session_value(&pc.db),
        pc.accounts.session().unwrap(),
    );
    let bad = values(&[("cookie", "s:   "), ("account_name", "s:Someone Else")]);
    assert_eq!(
        phone.sign_in(bad, "other@example.com"),
        failed(&reason::not_a_tv(PC_NAME))
    );
    assert_eq!(pc.keys.key(), key);
    assert_eq!(session_value(&pc.db), sealed);
    assert_eq!(pc.accounts.session(), Some(before));
    assert_eq!(
        pc.accounts.account().unwrap().unwrap().name,
        "Prism Test Listener"
    );
}

#[test]
fn f003_ac001_a_pc_that_cannot_save_the_key_is_left_signed_out() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    pc.keys.fail_writes(true);
    let (v, account) = fixture();
    assert_eq!(
        phone.sign_in(v, &account),
        failed(reason::COULDNT_SAVE_SIGN_IN)
    );
    assert_eq!(account_rows(&pc.db), vec![]);
    assert_eq!(pc.accounts.session(), None);
    assert!(!pc.accounts.signed_in());
    assert!(!is_signed_in_state(&pc.local.pair_state()));
}

#[test]
fn f003_ac001_a_pc_that_cannot_save_the_rows_is_left_signed_out_and_the_key_is_gone() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    sql(
        &pc.db,
        "CREATE TRIGGER no_account BEFORE INSERT ON prefs WHEN NEW.store = 'account' \
         BEGIN SELECT RAISE(ABORT, 'x'); END;",
    );
    let (v, account) = fixture();
    assert_eq!(
        phone.sign_in(v, &account),
        failed(reason::COULDNT_SAVE_SIGN_IN)
    );
    assert_eq!(pc.keys.key(), None, "the key is gone");
    assert_eq!(account_rows(&pc.db), vec![]);
    assert_eq!(pc.accounts.session(), None);
    assert!(!is_signed_in_state(&pc.local.pair_state()));
}

#[test]
fn f003_ac001_a_failed_second_sign_in_leaves_the_pc_signed_out_not_on_the_first_account() {
    // D-034, with the row insert failing.
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v.clone(), &account), done());
    let first_sealed = session_value(&pc.db).unwrap();
    sql(
        &pc.db,
        "CREATE TRIGGER no_account BEFORE INSERT ON prefs WHEN NEW.store = 'account' \
         BEGIN SELECT RAISE(ABORT, 'x'); END;",
    );
    let mut second = v;
    second.insert("account_name".into(), "s:Second Listener".into());
    assert_eq!(
        phone.sign_in(second, "second@example.com"),
        failed(reason::COULDNT_SAVE_SIGN_IN)
    );
    assert_eq!(pc.accounts.session(), None);
    assert!(!pc.accounts.signed_in());
    assert_eq!(account_rows(&pc.db), vec![]);
    assert_eq!(pc.keys.key(), None);
    assert_ne!(session_value(&pc.db), Some(first_sealed));
}

#[test]
fn f003_ac001_a_failed_second_sign_in_on_a_key_that_cannot_be_written_leaves_no_rows() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v.clone(), &account), done());
    pc.keys.fail_writes(true);
    assert_eq!(
        phone.sign_in(v, &account),
        failed(reason::COULDNT_SAVE_SIGN_IN)
    );
    assert_eq!(account_rows(&pc.db), vec![]);
    assert_eq!(pc.accounts.session(), None);
}

#[test]
fn f003_ac001_a_sign_in_is_refused_by_a_pc_without_accounts_as_before() {
    // `with_accounts` is what turns the PC's sign-in on: without it S1.2's answer stays.
    let db = mem_db();
    let local = Arc::new(PcLocal::open(db, PC_NAME).expect("PcLocal"));
    let (v, account) = fixture();
    assert_eq!(
        local.sign_in(&v, &account, PHONE),
        Some(reason::LATEST.to_string())
    );
}

#[test]
fn f003_ac001_the_typed_text_of_the_values() {
    let auth = |t: Option<&str>| {
        let (_, _, accounts) = bare();
        let mut v = values(&[("cookie", "s:SAPISID=abcdefgh1")]);
        if let Some(t) = t {
            v.insert("auth_user".into(), t.into());
        }
        accounts.sign_in(&v, PHONE).expect("signed in");
        accounts.session().unwrap().auth_user
    };
    assert_eq!(auth(Some("i:2")), 2);
    assert_eq!(auth(Some("i:0")), 0);
    assert_eq!(auth(Some("i:4294967295")), u32::MAX);
    for bad in ["i:-1", "i:x", "i:", "i:4294967296", "s:3", "l:3", "3"] {
        assert_eq!(auth(Some(bad)), 0, "{bad}");
    }
    assert_eq!(auth(None), 0);

    let (_, _, accounts) = bare();
    let v = values(&[
        ("cookie", "s:a:SAPISID=x"),
        ("data_sync_id", "s:a:b"),
        ("visitor_data", "i:5"),
        ("account_name", "l:7"),
        ("account_email", "e@example.com"),
        ("account_avatar", "s:"),
    ]);
    let info = accounts.sign_in(&v, PHONE).expect("signed in");
    let s = accounts.session().unwrap();
    assert_eq!(s.cookie, "a:SAPISID=x", "the text after the first colon");
    assert_eq!(s.data_sync_id, "a:b");
    assert_eq!(
        s.visitor_data, "",
        "a string value is used only with the s tag"
    );
    assert_eq!(info.name, "");
    assert_eq!(info.email, "", "no tag counts as missing");
    assert_eq!(info.avatar, "");
}

#[test]
fn f003_ac001_signed_in_is_a_cookie_with_sapisid() {
    for (cookie, expect) in [
        ("SAPISID=abcdefgh1", true),
        ("SID=a; SAPISID=abcdefgh1", true),
        ("SID=abcdefgh1", false),
        ("__Secure-3PAPISID=abcdefgh1", false),
    ] {
        let (_, _, accounts) = bare();
        accounts
            .sign_in(&values(&[("cookie", &format!("s:{cookie}"))]), PHONE)
            .expect("a cookie is enough to store");
        assert_eq!(accounts.signed_in(), expect, "{cookie}");
    }
}

#[test]
fn f003_ac001_a_sign_in_clears_what_the_account_store_held_and_keeps_other_stores() {
    let (db, _, accounts) = bare();
    sql(
        &db,
        "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES \
         ('account', 'stale', 's:old', 1, 0), ('other', 'k', 's:v', 1, 0)",
    );
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    assert!(account_rows(&db).iter().all(|r| r.0 != "stale"));
    assert_eq!(
        count(&db, "SELECT count(*) FROM prefs WHERE store = 'other'"),
        1
    );
    accounts.sign_out().unwrap();
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(
        count(&db, "SELECT count(*) FROM prefs WHERE store = 'other'"),
        1
    );
}

#[test]
fn f003_ac001_the_second_account_replaces_the_first() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v, &account), done());
    let (key1, sealed1) = (pc.keys.key().unwrap(), session_value(&pc.db).unwrap());

    let second = values(&[
        ("cookie", "s:SAPISID=SecondSapisid0002"),
        ("account_name", "s:Second Listener"),
        ("account_email", "s:second@example.com"),
    ]);
    assert_eq!(phone.sign_in(second, "second@example.com"), done());

    assert_ne!(pc.keys.key().unwrap(), key1, "a new key each time");
    assert_ne!(session_value(&pc.db).unwrap(), sealed1);
    assert_eq!(
        pc.accounts.session().unwrap().cookie,
        "SAPISID=SecondSapisid0002"
    );
    let info = pc.accounts.account().unwrap().unwrap();
    assert_eq!(info.name, "Second Listener");
    assert_eq!(info.avatar, "", "nothing of the first account's picture");
    assert_eq!(
        count(
            &pc.db,
            "SELECT count(*) FROM prefs WHERE store = 'account' AND \
             (value LIKE '%Prism Test Listener%' OR value LIKE '%listener@example.com%' OR value LIKE '%prism-test-listener%')"
        ),
        0
    );
    // The first sealed session cannot be opened with the new key.
    let first_bytes = {
        use base64::Engine;
        base64::engine::general_purpose::STANDARD
            .decode(sealed1.strip_prefix("s:").unwrap())
            .unwrap()
    };
    assert_eq!(open_session(&pc.keys.key().unwrap(), &first_bytes), None);
}

#[test]
fn f003_ac001_signing_in_again_as_the_same_account_still_makes_a_new_key() {
    let (_, keys, accounts) = bare();
    let v = values(&[("cookie", "s:SAPISID=abcdefgh1")]);
    accounts.sign_in(&v, PHONE).unwrap();
    let first = keys.key().unwrap();
    accounts.sign_in(&v, PHONE).unwrap();
    assert_ne!(keys.key().unwrap(), first);
    assert_eq!(accounts.session().unwrap().cookie, "SAPISID=abcdefgh1");
}

// ------------------------------------------------------------------------------------------------ the account applied (D-020)

#[tokio::test]
async fn f003_ac001_the_client_sends_the_account_as_d020_says() {
    let (db, _, accounts) = bare();
    let (fix, account) = fixture();
    let _ = db;
    accounts.sign_in(&fix, &account).unwrap();
    let server = yt("");
    let c = accounts.client_at(&server.base());
    assert!(c.signed_in());
    c.post(&home()).await.expect("post");
    let p = &server.posts()[0];
    assert_eq!(
        p.headers.get("cookie").map(String::as_str),
        Some(COOKIE),
        "the cookie is sent"
    );
    assert_eq!(
        p.headers.get("x-goog-authuser").map(String::as_str),
        Some("1")
    );
    let body: Value = serde_json::from_str(&p.body).unwrap();
    assert_eq!(body["context"]["user"]["onBehalfOfUser"], "BRAND123");
    assert_eq!(body["context"]["client"]["hl"], "en");
    assert_eq!(body["context"]["client"]["gl"], "US");
}

#[tokio::test]
async fn f003_ac001_the_client_asks_in_the_accounts_locale() {
    let (db, keys) = (mem_db(), Arc::new(MemoryKeys::default()));
    let accounts = Arc::new(Accounts::with(
        db,
        keys as Arc<dyn KeyStore>,
        clock(),
        Locale::new("it", "IT"),
    ));
    assert_eq!(accounts.locale(), Locale::new("it", "IT"));
    let (fix, account) = fixture();
    accounts.sign_in(&fix, &account).unwrap();
    let server = yt("");
    accounts
        .client_at(&server.base())
        .post(&home())
        .await
        .expect("post");
    let body: Value = serde_json::from_str(&server.posts()[0].body).unwrap();
    assert_eq!(body["context"]["client"]["hl"], "it");
    assert_eq!(body["context"]["client"]["gl"], "IT");
}

#[tokio::test]
async fn f003_ac001_a_cookie_without_sapisid_builds_a_client_that_is_not_signed_in() {
    let (_, _, accounts) = bare();
    accounts
        .sign_in(&values(&[("cookie", "s:SID=abcdefgh1")]), PHONE)
        .unwrap();
    let server = yt("");
    let c = accounts.client_at(&server.base());
    assert!(!c.signed_in());
    c.post(&home()).await.expect("post");
    assert!(!server.posts()[0].headers.contains_key("cookie"));
}

#[tokio::test]
async fn f003_ac001_with_no_account_the_client_is_anonymous() {
    let (_, _, accounts) = bare();
    let server = yt("");
    let c = accounts.client_at(&server.base());
    assert!(!c.signed_in());
    c.post(&home()).await.expect("post");
    assert!(!server.posts()[0].headers.contains_key("cookie"));
}

// ------------------------------------------------------------------------------------------------ the visitor id

#[tokio::test]
async fn f003_ac001_a_visitor_id_the_client_fetches_goes_back_into_the_stored_session() {
    let (db, keys, accounts) = bare();
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    let before = session_value(&db).unwrap();
    let server = yt(VISITOR_PAGE);
    let c = accounts.client_at(&server.base());
    c.post(&home()).await.expect("post");

    assert_eq!(accounts.session().unwrap().visitor_data, VISITOR_ID);
    assert_ne!(session_value(&db).unwrap(), before, "sealed again");
    // A later start loads it.
    let again = Accounts::with(db.clone(), keys.clone() as Arc<dyn KeyStore>, clock(), en());
    assert_eq!(again.session().unwrap().visitor_data, VISITOR_ID);
    assert_eq!(again.session().unwrap().cookie, "SAPISID=abcdefgh1");
    // Once per client: a second request does not seal again.
    let sealed = session_value(&db).unwrap();
    c.post(&home()).await.expect("second post");
    assert_eq!(session_value(&db).unwrap(), sealed);
}

#[tokio::test]
async fn f003_ac001_a_visitor_id_already_set_is_not_saved_over() {
    let (db, _, accounts) = bare();
    accounts
        .sign_in(
            &values(&[
                ("cookie", "s:SAPISID=abcdefgh1"),
                ("visitor_data", "s:PhoneVisitorId01"),
            ]),
            PHONE,
        )
        .unwrap();
    let before = session_value(&db).unwrap();
    let server = yt(VISITOR_PAGE);
    accounts
        .client_at(&server.base())
        .post(&home())
        .await
        .expect("post");
    assert_eq!(accounts.session().unwrap().visitor_data, "PhoneVisitorId01");
    assert_eq!(session_value(&db).unwrap(), before, "not written again");
}

#[tokio::test]
async fn f003_ac001_an_anonymous_client_fetching_a_visitor_id_stores_nothing() {
    let (db, keys, accounts) = bare();
    let server = yt(VISITOR_PAGE);
    accounts
        .client_at(&server.base())
        .post(&home())
        .await
        .expect("post");
    assert_eq!(keys.key(), None);
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(accounts.session(), None);
}

#[tokio::test]
async fn f003_ac006_a_client_built_before_sign_out_stores_nothing_after_it() {
    let (db, keys, accounts) = bare();
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    let server = yt(VISITOR_PAGE);
    let c = accounts.client_at(&server.base());
    accounts.sign_out().unwrap();
    c.post(&home()).await.expect("post");
    assert_eq!(keys.key(), None);
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(accounts.session(), None);
}

#[tokio::test]
async fn f003_ac006_a_client_of_an_earlier_sign_in_does_not_write_into_the_next_one() {
    let (db, keys, accounts) = bare();
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=FirstAccount01")]), PHONE)
        .unwrap();
    let server = yt(VISITOR_PAGE);
    let old = accounts.client_at(&server.base());
    accounts.sign_out().unwrap();
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=SecondAccount2")]), PHONE)
        .unwrap();
    let (key, sealed) = (keys.key(), session_value(&db));
    old.post(&home()).await.expect("post");
    assert_eq!(accounts.session().unwrap().visitor_data, "");
    assert_eq!(accounts.session().unwrap().cookie, "SAPISID=SecondAccount2");
    assert_eq!(keys.key(), key);
    assert_eq!(session_value(&db), sealed);
}

// ------------------------------------------------------------------------------------------------ AC-006: sign-out

#[test]
fn f003_ac006_after_sign_out_no_file_in_the_data_folder_holds_the_session() {
    let dir = Dir::new();
    let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
    #[cfg(windows)]
    let store: Arc<dyn KeyStore> =
        Arc::new(prism_core::secrets::DpapiFile::new(dir.file(KEY_FILE)));
    #[cfg(not(windows))]
    let store: Arc<dyn KeyStore> = Arc::new(MemoryKeys::default());
    let pc = pc_with_store(db.clone(), store.clone(), Arc::new(MemoryKeys::default()));
    let phone = Phone::paired_with(&pc);
    let (mut v, account) = fixture();
    v.insert("visitor_data".into(), "s:PrismTestVisitor0001".into());
    assert_eq!(phone.sign_in(v, &account), done());

    let sealed_text = session_value(&db).unwrap();
    let sealed_b64 = sealed_text.strip_prefix("s:").unwrap().to_string();
    let cookie_values: Vec<String> = COOKIE
        .split(';')
        .filter_map(|p| p.trim().split_once('='))
        .map(|(_, v)| v.to_string())
        .filter(|v| v.len() >= 8)
        .collect();
    assert!(!cookie_values.is_empty());
    let mut secrets_: Vec<&str> = vec![COOKIE, "PrismTestVisitor0001", "BRAND123||USER456"];
    secrets_.extend(cookie_values.iter().map(String::as_str));

    // While signed in: the session is sealed, so nothing of it is in the clear.
    assert_eq!(found_in(&dir, &secrets_), Vec::<String>::new(), "signed in");
    let key_bytes = store.get().unwrap().expect("a key is held while signed in");
    #[cfg(windows)]
    {
        let on_disk = std::fs::read(dir.file(KEY_FILE)).expect("the key file exists");
        assert!(!on_disk.is_empty());
        assert!(
            !on_disk.windows(32).any(|w| w == key_bytes),
            "the key file does not hold the raw key"
        );
    }

    assert!(pc.accounts.sign_out().is_ok());

    assert_eq!(store.get().unwrap(), None);
    #[cfg(windows)]
    {
        assert!(!dir.file(KEY_FILE).exists(), "session.key is deleted");
        assert!(
            !dir.file(&format!("{KEY_FILE}.tmp")).exists(),
            "session.key.tmp is absent"
        );
    }
    assert_eq!(account_rows(&db), vec![]);
    assert!(!pc.accounts.signed_in());
    let wal = dir.file("prism.db-wal");
    assert!(
        !wal.exists() || std::fs::metadata(&wal).unwrap().len() == 0,
        "the WAL is absent or empty"
    );
    let mut gone: Vec<&str> = secrets_.clone();
    gone.extend([
        "Prism Test Listener",
        "listener@example.com",
        "https://example.com/avatars/prism-test-listener.jpg",
        sealed_b64.as_str(),
    ]);
    assert_eq!(
        found_in(&dir, &gone),
        Vec::<String>::new(),
        "after sign-out"
    );
    for (name, bytes) in dir.files() {
        assert!(
            !bytes.windows(32).any(|w| w == key_bytes),
            "{name} holds the key bytes"
        );
    }
    // The folder has the files it should: the scan reads something.
    assert!(
        dir.files()
            .iter()
            .any(|(n, b)| n == "prism.db" && !b.is_empty()),
        "the db file is there"
    );
}

#[test]
fn f003_ac006_the_phone_stays_paired_after_sign_out() {
    let pc = pc();
    let phone = Phone::paired_with(&pc);
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v, &account), done());
    pc.accounts.sign_out().unwrap();
    assert_eq!(
        pc.local.paired_devices().unwrap(),
        vec![("phone-1".to_string(), PHONE.to_string())]
    );
    // And it can sign the PC in again over the same pairing.
    let (v, account) = fixture();
    assert_eq!(phone.sign_in(v, &account), done());
    assert!(pc.accounts.signed_in());
}

#[tokio::test]
async fn f003_ac006_sign_out_removes_a_visitor_id_the_client_saved() {
    // D-035: the PC keeps no visitor id while signed out.
    let dir = Dir::new();
    let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
    let keys = Arc::new(MemoryKeys::default());
    let accounts = Arc::new(Accounts::with(
        db.clone(),
        keys.clone() as Arc<dyn KeyStore>,
        clock(),
        en(),
    ));
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    let server = yt(VISITOR_PAGE);
    accounts
        .client_at(&server.base())
        .post(&home())
        .await
        .expect("post");
    assert_eq!(accounts.session().unwrap().visitor_data, VISITOR_ID);
    accounts.sign_out().unwrap();
    assert_eq!(accounts.session(), None);
    assert_eq!(
        found_in(&dir, &[VISITOR_ID, "abcdefgh1"]),
        Vec::<String>::new()
    );
    let again = Accounts::with(db, keys as Arc<dyn KeyStore>, clock(), en());
    assert_eq!(again.session(), None);
}

#[test]
fn f003_ac006_sign_out_when_signed_out_is_ok_and_twice_is_ok() {
    let (db, keys, accounts) = bare();
    assert!(accounts.sign_out().is_ok());
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    assert!(accounts.sign_out().is_ok());
    assert!(accounts.sign_out().is_ok());
    assert_eq!(keys.key(), None);
    assert_eq!(account_rows(&db), vec![]);
}

#[test]
fn f003_ac006_sign_out_that_cannot_reach_the_key_store_still_removes_the_rows() {
    let (db, keys, accounts) = bare();
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    keys.fail_writes(true);
    let r = accounts.sign_out();
    assert!(
        matches!(r, Err(SecretError::Store { .. })),
        "the first error is returned: {r:?}"
    );
    assert_eq!(account_rows(&db), vec![]);
    assert!(!accounts.signed_in());
    assert_eq!(accounts.session(), None);
}

#[test]
fn f003_ac006_sign_out_says_so_when_the_wal_cannot_be_truncated() {
    let dir = Dir::new();
    let path = dir.file("prism.db");
    let db = Arc::new(Mutex::new(Db::open(&path).expect("db")));
    let keys = Arc::new(MemoryKeys::default());
    let accounts = Accounts::with(db.clone(), keys.clone() as Arc<dyn KeyStore>, clock(), en());
    accounts
        .sign_in(&values(&[("cookie", "s:SAPISID=abcdefgh1")]), PHONE)
        .unwrap();
    // Another connection with a read open keeps the checkpoint from finishing.
    let reader = rusqlite::Connection::open(&path).expect("reader");
    reader
        .execute_batch("BEGIN; SELECT count(*) FROM prefs;")
        .expect("read open");
    let r = accounts.sign_out();
    assert!(matches!(r, Err(SecretError::WalBusy)), "{r:?}");
    // The rest was done all the same.
    assert_eq!(keys.key(), None);
    assert_eq!(account_rows(&db), vec![]);
    assert!(!accounts.signed_in());
    drop(reader);
}

// ------------------------------------------------------------------------------------------------ start-up

#[test]
fn f003_ac006_a_restart_loads_the_session_and_the_account() {
    let (db, keys, accounts) = bare();
    let (fix, account) = fixture();
    accounts.sign_in(&fix, &account).unwrap();
    let again = Accounts::with(db, keys as Arc<dyn KeyStore>, clock(), en());
    assert_eq!(again.session(), accounts.session());
    assert!(again.signed_in());
    assert_eq!(again.account().unwrap(), accounts.account().unwrap());
}

#[test]
fn f003_ac006_account_rows_without_a_key_start_signed_out_with_neither_left() {
    let (db, keys, accounts) = bare();
    let (fix, account) = fixture();
    accounts.sign_in(&fix, &account).unwrap();
    keys.delete().unwrap(); // a deleted key file
    let again = Accounts::with(db.clone(), keys.clone() as Arc<dyn KeyStore>, clock(), en());
    assert_eq!(again.session(), None);
    assert!(!again.signed_in());
    assert_eq!(again.account().unwrap(), None);
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(keys.key(), None);
}

#[test]
fn f003_ac006_a_key_without_a_session_row_starts_signed_out_with_neither_left() {
    let (db, keys, accounts) = bare();
    let (fix, account) = fixture();
    accounts.sign_in(&fix, &account).unwrap();
    sql(
        &db,
        "DELETE FROM prefs WHERE store = 'account' AND key = 'session'",
    );
    let again = Accounts::with(db.clone(), keys.clone() as Arc<dyn KeyStore>, clock(), en());
    assert_eq!(again.session(), None);
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(keys.key(), None);
}

#[test]
fn f003_ac006_a_session_row_that_cannot_be_opened_starts_signed_out_with_neither_left() {
    for bad in ["x:abc", "s:!!!not base64!!!", "s:", "s:AAAA"] {
        let (db, keys, accounts) = bare();
        let (fix, account) = fixture();
        accounts.sign_in(&fix, &account).unwrap();
        let q =
            format!("UPDATE prefs SET value = '{bad}' WHERE store = 'account' AND key = 'session'");
        sql(&db, &q);
        let again = Accounts::with(db.clone(), keys.clone() as Arc<dyn KeyStore>, clock(), en());
        assert_eq!(again.session(), None, "{bad}");
        assert_eq!(account_rows(&db), vec![], "{bad}");
        assert_eq!(keys.key(), None, "{bad}");
    }
}

// ------------------------------------------------------------------------------------------------ concurrency, leaks

#[test]
fn f003_ac006_eight_threads_of_sign_in_and_sign_out_end_in_one_consistent_state() {
    for _round in 0..3 {
        let (db, keys, accounts) = bare();
        let threads: Vec<_> = (0..8)
            .map(|t| {
                let a = accounts.clone();
                std::thread::spawn(move || {
                    for i in 0..15 {
                        if (t + i) % 3 == 0 {
                            let _ = a.sign_out();
                        } else {
                            let _ = a.sign_in(
                                &values(&[(
                                    "cookie",
                                    &format!("s:SAPISID=Thread{t}Round{i}Value"),
                                )]),
                                PHONE,
                            );
                        }
                    }
                })
            })
            .collect();
        for t in threads {
            t.join().expect("a thread panicked");
        }
        match accounts.session() {
            Some(s) => {
                let loaded = {
                    let g = db.lock().unwrap_or_else(|e| e.into_inner());
                    load_session(&*keys, &g)
                };
                assert_eq!(loaded, Some(s), "memory and storage agree");
            }
            None => {
                assert_eq!(keys.key(), None, "signed out: no key");
                assert_eq!(account_rows(&db), vec![], "signed out: no rows");
            }
        }
    }
}

#[test]
fn f003_ac006_no_error_or_debug_text_holds_the_cookie() {
    let secret = "SAPISID=LeakCheckSapisid9";
    let s = cookie_session(secret);
    let mut texts = vec![format!("{s:?}"), format!("{s:#?}")];
    let errors = [
        SecretError::Store { code: 5 },
        SecretError::WalBusy,
        SecretError::Db(DbError::BadVersion(-1)),
    ];
    for e in &errors {
        texts.push(format!("{e}"));
        texts.push(format!("{e:?}"));
    }
    for e in [
        SignInError::NoCookie,
        SignInError::Secret(SecretError::Store { code: 5 }),
        SignInError::Secret(SecretError::WalBusy),
    ] {
        texts.push(format!("{e}"));
        texts.push(format!("{e:?}"));
    }
    // A real failure: the sign-in that cannot be saved.
    let (_, keys, accounts) = bare();
    keys.fail_writes(true);
    let err = accounts
        .sign_in(&values(&[("cookie", &format!("s:{secret}"))]), PHONE)
        .expect_err("cannot save");
    assert!(matches!(
        err,
        SignInError::Secret(SecretError::Store { code: 5 })
    ));
    texts.push(format!("{err}"));
    texts.push(format!("{err:?}"));
    for t in texts {
        assert!(!t.contains("LeakCheckSapisid9"), "leaked: {t}");
        assert!(!t.is_empty());
    }
    assert!(format!("{:?}", cookie_session(secret)).contains("<hidden>"));
}

// ------------------------------------------------------------------------------------------------ secrets

fn key(n: u8) -> [u8; 32] {
    [n; 32]
}

fn full_session() -> Session {
    Session {
        cookie: COOKIE.into(),
        visitor_data: "VISITOR".into(),
        data_sync_id: "BRAND||USER".into(),
        auth_user: 3,
    }
}

#[test]
fn f003_ac006_a_sealed_session_opens_with_its_key_only() {
    let s = full_session();
    let sealed = seal_session(&key(7), &s);
    assert_eq!(open_session(&key(7), &sealed), Some(s.clone()));
    assert!(sealed.len() > 28);
    assert!(!holds(&sealed, COOKIE) && !holds(&sealed, "PrismTestSapisid0001"));

    assert_eq!(open_session(&key(8), &sealed), None, "wrong key");
    for at in [0, 11, 12, sealed.len() / 2, sealed.len() - 1] {
        let mut flipped = sealed.clone();
        flipped[at] ^= 1;
        assert_eq!(open_session(&key(7), &flipped), None, "byte {at} flipped");
    }
    assert_eq!(open_session(&key(7), &sealed[..27]), None, "27 bytes");
    assert_eq!(open_session(&key(7), &[]), None, "empty");
    assert_eq!(
        open_session(&key(7), &sealed[..sealed.len() - 1]),
        None,
        "cut"
    );
    assert_ne!(seal_session(&key(7), &s), sealed, "a fresh nonce each time");
}

/// The format, from outside: 12-byte nonce, then ciphertext and tag, AES-256-GCM with `AAD`, JSON of four fields.
mod sealed_format {
    use super::*;
    use aes_gcm::aead::{Aead, Payload};
    use aes_gcm::{Aes256Gcm, KeyInit, Nonce};

    fn seal_raw(k: &[u8; 32], aad: &[u8], plain: &[u8]) -> Vec<u8> {
        let nonce = [9u8; 12];
        let c = Aes256Gcm::new_from_slice(k).unwrap();
        let mut out = nonce.to_vec();
        out.extend(
            c.encrypt(Nonce::from_slice(&nonce), Payload { msg: plain, aad })
                .unwrap(),
        );
        out
    }

    fn open_raw(k: &[u8; 32], aad: &[u8], sealed: &[u8]) -> Option<Vec<u8>> {
        let c = Aes256Gcm::new_from_slice(k).unwrap();
        c.decrypt(
            Nonce::from_slice(&sealed[..12]),
            Payload {
                msg: &sealed[12..],
                aad,
            },
        )
        .ok()
    }

    #[test]
    fn f003_ac006_the_sealed_bytes_are_nonce_then_gcm_with_the_aad_over_the_four_fields() {
        let s = full_session();
        let sealed = seal_session(&key(5), &s);
        let plain = open_raw(&key(5), AAD, &sealed).expect("opens as AES-256-GCM with AAD");
        let v: Value = serde_json::from_slice(&plain).expect("JSON");
        let obj = v.as_object().expect("an object");
        let mut names: Vec<&str> = obj.keys().map(String::as_str).collect();
        names.sort();
        assert_eq!(
            names,
            ["auth_user", "cookie", "data_sync_id", "visitor_data"]
        );
        assert_eq!(v["cookie"], COOKIE);
        assert_eq!(v["auth_user"], 3);
        assert_eq!(open_raw(&key(5), b"other", &sealed), None, "AAD is bound");
    }

    #[test]
    fn f003_ac006_a_foreign_aad_a_wrong_shape_or_a_blank_cookie_is_none() {
        let good = br#"{"cookie":"SAPISID=x","visitor_data":"","data_sync_id":"","auth_user":0}"#;
        assert!(open_session(&key(5), &seal_raw(&key(5), AAD, good)).is_some());
        assert_eq!(
            open_session(&key(5), &seal_raw(&key(5), b"other", good)),
            None
        );
        for (name, plain) in [
            ("not json", &b"hello"[..]),
            ("a list", b"[1,2]"),
            (
                "no cookie",
                br#"{"visitor_data":"","data_sync_id":"","auth_user":0}"#,
            ),
            (
                "blank cookie",
                br#"{"cookie":"   ","visitor_data":"","data_sync_id":"","auth_user":0}"#,
            ),
            (
                "empty cookie",
                br#"{"cookie":"","visitor_data":"","data_sync_id":"","auth_user":0}"#,
            ),
            (
                "cookie not text",
                br#"{"cookie":5,"visitor_data":"","data_sync_id":"","auth_user":0}"#,
            ),
            ("empty", b""),
        ] {
            assert_eq!(
                open_session(&key(5), &seal_raw(&key(5), AAD, plain)),
                None,
                "{name}"
            );
        }
    }
}

fn pref_text(db: &Arc<Mutex<Db>>, store: &str, k: &str) -> Option<(String, i64, i64)> {
    let g = db.lock().unwrap_or_else(|e| e.into_inner());
    g.conn()
        .query_row(
            "SELECT value, changed_at, deleted FROM prefs WHERE store = ?1 AND key = ?2",
            [store, k],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .ok()
}

fn load(keys: &MemoryKeys, db: &Arc<Mutex<Db>>) -> Option<Session> {
    let g = db.lock().unwrap_or_else(|e| e.into_inner());
    load_session(keys, &g)
}

fn save(keys: &MemoryKeys, db: &Arc<Mutex<Db>>, s: &Session, at: i64) -> Result<(), SecretError> {
    let g = db.lock().unwrap_or_else(|e| e.into_inner());
    save_session(keys, &g, s, at)
}

fn delete(keys: &MemoryKeys, db: &Arc<Mutex<Db>>) -> Result<(), SecretError> {
    let g = db.lock().unwrap_or_else(|e| e.into_inner());
    delete_session(keys, &g)
}

#[test]
fn f003_ac006_save_then_load_gives_the_session_back_in_the_pinned_row() {
    use base64::Engine;
    let (db, keys) = (mem_db(), MemoryKeys::default());
    let s = full_session();
    save(&keys, &db, &s, 1234).expect("saved");
    assert_eq!(load(&keys, &db), Some(s.clone()));
    let (value, at, deleted) = pref_text(&db, "account", "session").expect("the row");
    assert_eq!((at, deleted), (1234, 0));
    let b64 = value.strip_prefix("s:").expect("typed text");
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(b64)
        .expect("standard Base64");
    assert_eq!(open_session(&keys.key().unwrap(), &bytes), Some(s.clone()));

    // A second save keeps the key and the one row; the row is new.
    let key1 = keys.key().unwrap();
    let mut s2 = s;
    s2.visitor_data = "OTHER".into();
    save(&keys, &db, &s2, 2000).expect("saved again");
    assert_eq!(keys.key().unwrap(), key1, "the stored key is used");
    assert_eq!(load(&keys, &db), Some(s2));
    assert_eq!(account_rows(&db).len(), 1);
    assert_eq!(pref_text(&db, "account", "session").unwrap().1, 2000);
}

#[test]
fn f003_ac006_load_is_none_without_a_key_a_row_or_a_row_it_can_read() {
    let (db, keys) = (mem_db(), MemoryKeys::default());
    assert_eq!(load(&keys, &db), None, "nothing");
    save(&keys, &db, &full_session(), 1).unwrap();
    let other = MemoryKeys::default();
    assert_eq!(load(&other, &db), None, "no key");
    other.set(&key(1)).unwrap();
    assert_eq!(load(&other, &db), None, "another key");
    sql(
        &db,
        "UPDATE prefs SET value = 'x:abc' WHERE store = 'account'",
    );
    assert_eq!(load(&keys, &db), None, "not s:");
    sql(
        &db,
        "UPDATE prefs SET value = 's:%%%' WHERE store = 'account'",
    );
    assert_eq!(load(&keys, &db), None, "not Base64");
    sql(&db, "DELETE FROM prefs WHERE store = 'account'");
    assert_eq!(load(&keys, &db), None, "no row");
}

#[test]
fn f003_ac006_save_with_a_key_store_that_fails_stores_no_row() {
    let (db, keys) = (mem_db(), MemoryKeys::default());
    keys.fail_writes(true);
    let r = save(&keys, &db, &full_session(), 1);
    assert!(matches!(r, Err(SecretError::Store { code: 5 })), "{r:?}");
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(keys.key(), None);
}

#[test]
fn f003_ac006_delete_removes_the_key_and_the_row_without_a_tombstone() {
    let (db, keys) = (mem_db(), MemoryKeys::default());
    save(&keys, &db, &full_session(), 1).unwrap();
    delete(&keys, &db).expect("deleted");
    assert_eq!(keys.key(), None);
    assert_eq!(
        count(
            &db,
            "SELECT count(*) FROM prefs WHERE store = 'account' AND key = 'session'"
        ),
        0,
        "no row at all, not even deleted = 1"
    );
    assert_eq!(load(&keys, &db), None);
    assert!(delete(&keys, &db).is_ok(), "nothing to delete is Ok");
}

#[test]
fn f003_ac006_delete_tries_the_row_when_the_key_store_fails_and_returns_the_error() {
    let (db, keys) = (mem_db(), MemoryKeys::default());
    save(&keys, &db, &full_session(), 1).unwrap();
    keys.fail_writes(true);
    let r = delete(&keys, &db);
    assert!(matches!(r, Err(SecretError::Store { code: 5 })), "{r:?}");
    assert_eq!(account_rows(&db), vec![], "the row is gone anyway");
}

#[test]
fn f003_ac006_the_memory_key_store_does_what_the_trait_says() {
    let keys = MemoryKeys::default();
    assert_eq!(keys.get().unwrap(), None);
    assert!(keys.delete().is_ok());
    keys.set(&key(1)).unwrap();
    keys.set(&key(2)).unwrap();
    assert_eq!(keys.get().unwrap(), Some(key(2)));
    assert_eq!(keys.key(), Some(key(2)));
    keys.fail_writes(true);
    assert!(matches!(
        keys.set(&key(3)),
        Err(SecretError::Store { code: 5 })
    ));
    assert!(matches!(keys.delete(), Err(SecretError::Store { code: 5 })));
    assert_eq!(keys.get().unwrap(), Some(key(2)), "changed nothing");
    keys.fail_writes(false);
    keys.delete().unwrap();
    assert_eq!(keys.get().unwrap(), None);
}

// ------------------------------------------------------------------------------------------------ Locale

#[test]
fn f003_ac001_locale_from_tag() {
    let cases = [
        ("it-IT", "it", "IT"),
        ("zh-Hans-CN", "zh", "CN"),
        ("es-419", "es", "US"),
        ("ca-ES-valencia", "ca", "ES"),
        ("en", "en", "US"),
        ("", "en", "US"),
        ("sr-Latn-RS", "sr", "RS"),
        ("qps-ploc", "qps", "US"),
        ("x-IV", "en", "US"),
        ("en_GB", "en", "GB"),
        ("en-us", "en", "US"),
    ];
    for (tag, hl, gl) in cases {
        assert_eq!(Locale::from_tag(tag), Locale::new(hl, gl), "{tag:?}");
    }
}

#[test]
fn f003_ac001_the_system_locale_is_a_valid_locale() {
    let l = Locale::system();
    assert!((2..=3).contains(&l.hl.len()) && l.hl.bytes().all(|b| b.is_ascii_lowercase()));
    assert!(l.gl.len() == 2 && l.gl.bytes().all(|b| b.is_ascii_uppercase()));
}

// ------------------------------------------------------------------------------------------------ DPAPI key file

#[cfg(windows)]
mod dpapi_file {
    use super::*;
    use prism_core::secrets::DpapiFile;

    fn tmp_of(path: &std::path::Path) -> PathBuf {
        let mut o = path.as_os_str().to_owned();
        o.push(".tmp");
        PathBuf::from(o)
    }

    fn no_tmp(dir: &Dir, step: &str) {
        let left: Vec<String> = dir
            .files()
            .into_iter()
            .map(|(n, _)| n)
            .filter(|n| n.ends_with(".tmp"))
            .collect();
        assert!(left.is_empty(), "{step}: left {left:?}");
    }

    fn random(n: usize) -> Vec<u8> {
        let mut b = vec![0u8; n];
        getrandom::getrandom(&mut b).unwrap();
        b
    }

    #[test]
    fn f003_ac006_the_key_file_is_set_read_replaced_and_deleted() {
        let dir = Dir::new();
        let path = dir.file("session.key");
        let f = DpapiFile::new(&path);
        assert_eq!(f.get().unwrap(), None, "no file");
        assert!(!path.exists(), "new and get touch no file");
        f.set(&key(1)).unwrap();
        assert!(path.exists());
        no_tmp(&dir, "after set");
        assert_eq!(f.get().unwrap(), Some(key(1)));
        let mixed: [u8; 32] = std::array::from_fn(|i| (i * 8 + 3) as u8);
        f.set(&mixed).unwrap();
        no_tmp(&dir, "after replace");
        assert_eq!(f.get().unwrap(), Some(mixed), "replaced");
        f.delete().unwrap();
        assert_eq!(f.get().unwrap(), None);
        assert!(!path.exists(), "the file is gone");
        no_tmp(&dir, "after delete");
        assert!(f.delete().is_ok(), "a second delete is Ok");
        no_tmp(&dir, "after second delete");
    }

    #[test]
    fn f003_ac006_delete_removes_a_leftover_tmp_file() {
        let dir = Dir::new();
        let path = dir.file("session.key");
        let f = DpapiFile::new(&path);
        f.set(&key(9)).unwrap();
        std::fs::write(tmp_of(&path), b"left by a crash").unwrap();
        f.delete().unwrap();
        assert!(!path.exists());
        assert!(!tmp_of(&path).exists());
    }

    #[test]
    fn f003_ac006_keys_of_zero_bytes_and_high_bytes_survive() {
        let dir = Dir::new();
        let f = DpapiFile::new(dir.file("session.key"));
        for k in [[0x00u8; 32], [0xffu8; 32]] {
            f.set(&k).unwrap();
            assert_eq!(f.get().unwrap(), Some(k));
        }
    }

    #[test]
    fn f003_ac006_two_paths_in_one_folder_do_not_share_a_key() {
        let dir = Dir::new();
        let (a, b) = (
            DpapiFile::new(dir.file("a.key")),
            DpapiFile::new(dir.file("b.key")),
        );
        a.set(&key(4)).unwrap();
        assert_eq!(b.get().unwrap(), None);
        b.set(&key(5)).unwrap();
        a.delete().unwrap();
        assert_eq!(b.get().unwrap(), Some(key(5)));
        assert_eq!(a.get().unwrap(), None);
    }

    #[test]
    fn f003_ac006_the_key_file_does_not_hold_the_key() {
        let dir = Dir::new();
        let path = dir.file("session.key");
        let f = DpapiFile::new(&path);
        for k in [key(7), std::array::from_fn(|i| (i * 7 + 1) as u8)] {
            f.set(&k).unwrap();
            let bytes = std::fs::read(&path).unwrap();
            assert!(!bytes.is_empty());
            assert!(!bytes.windows(32).any(|w| w == k), "raw key in the file");
        }
    }

    #[test]
    fn f003_ac006_a_file_dpapi_refuses_is_no_key() {
        let dir = Dir::new();
        for (name, bytes) in [("empty", Vec::new()), ("random", random(64))] {
            let path = dir.file(&format!("{name}.key"));
            std::fs::write(&path, &bytes).unwrap();
            let f = DpapiFile::new(&path);
            assert!(matches!(f.get(), Ok(None)), "{name}: {:?}", f.get());
        }
    }

    #[test]
    fn f003_ac006_start_up_on_an_unusable_key_file_signs_out_and_clears_file_and_rows() {
        for (name, bytes) in [("empty", Vec::new()), ("random", random(64))] {
            let dir = Dir::new();
            let path = dir.file("session.key");
            let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
            let store = || Arc::new(DpapiFile::new(&path)) as Arc<dyn KeyStore>;
            let first = Accounts::with(db.clone(), store(), clock(), en());
            let (fix, account) = fixture();
            first.sign_in(&fix, &account).unwrap();
            assert!(!account_rows(&db).is_empty());
            std::fs::write(&path, &bytes).unwrap();
            let again = Accounts::with(db.clone(), store(), clock(), en());
            assert_eq!(again.session(), None, "{name}");
            assert!(!again.signed_in(), "{name}");
            assert_eq!(account_rows(&db), vec![], "{name}");
            assert!(!path.exists(), "{name}: the file is cleared");
            assert!(!tmp_of(&path).exists(), "{name}");
        }
    }

    #[test]
    fn f003_ac006_a_signed_in_pc_restarts_signed_in_on_the_real_key_file() {
        let dir = Dir::new();
        let path = dir.file("session.key");
        let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
        let store = || Arc::new(DpapiFile::new(&path)) as Arc<dyn KeyStore>;
        let first = Accounts::with(db.clone(), store(), clock(), en());
        let (fix, account) = fixture();
        first.sign_in(&fix, &account).unwrap();
        let again = Accounts::with(db.clone(), store(), clock(), en());
        assert_eq!(again.session(), first.session());
        assert!(again.signed_in());
    }

    #[test]
    fn f003_ac006_set_in_a_folder_that_does_not_exist_is_error_3_and_makes_no_file() {
        let dir = Dir::new();
        let path = dir.file("missing").join("session.key");
        let f = DpapiFile::new(&path);
        let r = f.set(&key(1));
        assert!(matches!(r, Err(SecretError::Store { code: 3 })), "{r:?}");
        assert!(!path.exists());
        assert!(!dir.file("missing").exists(), "no folder is made");
    }
}

// ------------------------------------------------------------------------------------------------ edges: too much, special characters

#[test]
fn f003_ac006_a_huge_cookie_and_unicode_text_sign_in_restart_and_leave_nothing_after_sign_out() {
    let dir = Dir::new();
    let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
    #[cfg(windows)]
    let store: Arc<dyn KeyStore> =
        Arc::new(prism_core::secrets::DpapiFile::new(dir.file(KEY_FILE)));
    #[cfg(not(windows))]
    let store: Arc<dyn KeyStore> = Arc::new(MemoryKeys::default());
    let accounts = Accounts::with(db.clone(), store.clone(), clock(), en());

    // 600 KB of cookie, with a Unicode value and SQL characters.
    let marker = "PrismHugeMarker9f3a_\u{1F3B5}_\u{65E5}\u{672C}_'\";--";
    let cookie = format!("SAPISID=abc; BIG={}; U={marker}", "x".repeat(600_000));
    let v = values(&[
        ("cookie", &format!("s:{cookie}")),
        (
            "account_name",
            "s:Zo\u{eb} \u{1F3B5} O'Brien \"; DROP TABLE prefs;--",
        ),
        ("account_email", "s:zo\u{eb}@example.com"),
        ("data_sync_id", "s:BRAND\u{1F3B5}||USER"),
    ]);
    let info = accounts.sign_in(&v, "Pixel \u{1F4F1}").expect("sign in");
    assert_eq!(
        info.name,
        "Zo\u{eb} \u{1F3B5} O'Brien \"; DROP TABLE prefs;--"
    );

    // A restart on the same folder and key file loads it back, bit for bit.
    let again = Accounts::open(db.clone(), store.clone());
    assert_eq!(again.session().expect("session").cookie, cookie);
    assert_eq!(again.account().unwrap().expect("account").name, info.name);

    accounts.sign_out().expect("sign out");
    assert_eq!(account_rows(&db), vec![]);
    assert_eq!(
        found_in(&dir, &[marker, "PrismHugeMarker9f3a", "BRAND", "O'Brien"]),
        Vec::<String>::new()
    );
    assert!(!accounts.signed_in());
}

#[test]
fn f003_ac001_values_of_the_wrong_type_or_outside_the_list_are_not_kept() {
    let (db, keys, accounts) = bare();
    let v = values(&[
        ("cookie", "s:SAPISID=abc"),
        ("auth_user", "s:3"),
        ("account_name", "i:7"),
        ("visitor_data", "b:true"),
        ("device_secret", "s:leak-me-0001"),
        ("theme", "s:dark"),
    ]);
    let info = accounts.sign_in(&v, "Pixel").expect("sign in");
    assert_eq!(info.name, "");
    let s = accounts.session().expect("session");
    assert_eq!(s.auth_user, 0, "a text auth_user is not a number");
    assert_eq!(s.visitor_data, "");
    for (k, val, _, _) in account_rows(&db) {
        assert!(!val.contains("leak-me-0001"), "{k}");
        assert!(!val.contains("dark"), "{k}");
    }
    assert_eq!(
        count(
            &db,
            "SELECT COUNT(*) FROM prefs WHERE key IN ('device_secret','theme')"
        ),
        0
    );
    assert!(keys.key().is_some());
}

/// A key store whose `get` fails (a read error that is not "no key"); the rest goes to the inner store.
struct FlakyGet {
    inner: Arc<MemoryKeys>,
    fail: std::sync::atomic::AtomicBool,
}

impl KeyStore for FlakyGet {
    fn get(&self) -> Result<Option<[u8; 32]>, SecretError> {
        if self.fail.load(Ordering::SeqCst) {
            Err(SecretError::Store { code: 5 })
        } else {
            self.inner.get()
        }
    }
    fn set(&self, key: &[u8; 32]) -> Result<(), SecretError> {
        self.inner.set(key)
    }
    fn delete(&self) -> Result<(), SecretError> {
        self.inner.delete()
    }
}

#[test]
fn f003_ac006_a_key_read_error_at_start_keeps_the_sign_in_for_the_next_start() {
    let (db, keys, accounts) = bare();
    let (fix, account) = fixture();
    accounts.sign_in(&fix, &account).unwrap();
    let rows = account_rows(&db);
    let flaky = Arc::new(FlakyGet {
        inner: keys.clone(),
        fail: std::sync::atomic::AtomicBool::new(true),
    });
    let again = Accounts::with(
        db.clone(),
        flaky.clone() as Arc<dyn KeyStore>,
        clock(),
        en(),
    );
    assert_eq!(again.session(), None, "no key read, no session");
    assert!(!again.signed_in());
    assert_eq!(account_rows(&db), rows, "the rows stay");
    assert!(keys.key().is_some(), "the key stays");
    // The store works again: the next start is signed in.
    flaky.fail.store(false, Ordering::SeqCst);
    let third = Accounts::with(db, flaky as Arc<dyn KeyStore>, clock(), en());
    assert_eq!(third.session(), accounts.session());
}

#[test]
fn f003_ac001_a_second_sign_in_leaves_no_trace_of_the_first_cookie_in_the_db_or_wal() {
    let dir = Dir::new();
    let db = Arc::new(Mutex::new(Db::open(&dir.file("prism.db")).expect("db")));
    let keys = Arc::new(MemoryKeys::default());
    let accounts = Accounts::with(db, keys as Arc<dyn KeyStore>, clock(), en());
    let first = "SAPISID=FirstAccountSapisid0001";
    accounts
        .sign_in(
            &values(&[
                ("cookie", &format!("s:{first}")),
                ("account_name", "s:FirstAccountName"),
                ("visitor_data", "s:FirstAccountVisitor0001"),
            ]),
            PHONE,
        )
        .unwrap();
    accounts
        .sign_in(
            &values(&[("cookie", "s:SAPISID=SecondAccountSapisid2")]),
            PHONE,
        )
        .unwrap();
    assert_eq!(
        found_in(
            &dir,
            &[
                first,
                "FirstAccountSapisid0001",
                "FirstAccountName",
                "FirstAccountVisitor0001"
            ]
        ),
        Vec::<String>::new()
    );
}

#[test]
fn f003_ac006_the_seal_error_names_no_value() {
    let e = SecretError::Seal;
    let (d, g) = (format!("{e}"), format!("{e:?}"));
    assert!(!d.is_empty() && !g.is_empty());
    let wrapped = SignInError::Secret(SecretError::Seal);
    assert!(!format!("{wrapped}").is_empty());
    assert!(!format!("{wrapped:?}").contains("SAPISID"));
}

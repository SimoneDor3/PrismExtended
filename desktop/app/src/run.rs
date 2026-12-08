//! Start-up: the data folder, the db, the account, the PC's link side, the server and the mDNS advert, wired
//! together behind [Port]. Nothing here is drawn.

use crate::{Avatar, Opened, Port, Snapshot, State, avatar, first_screen, text};
use prism_core::account::{Accounts, fetch_avatar};
use prism_core::db::{Db, DbError};
use prism_core::link::bring;
use prism_core::link::mdns::Advert;
use prism_core::link::peer::{
    Clock, Local, PairingCode, PcLocal, Peer, Server, own_ipv4s, pairing_host, pairing_link,
    system_clock,
};
use prism_core::secrets::{DpapiFile, KEY_FILE, KeyStore};
use prism_core::ytm::client::Locale;
use std::ffi::OsStr;
use std::fmt;
use std::io;
use std::net::Ipv4Addr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, PoisonError};
use std::time::Duration;

/// How often the UI reads the core.
pub const POLL: Duration = Duration::from_millis(200);
/// Device-only `prefs` store (never synced, as `account` and `connect_handoff`).
pub const DEVICE_STORE: &str = "device";
/// The first-run flag's key in [DEVICE_STORE]: `b:true` once welcomed.
pub const WELCOMED: &str = "welcomed";

/// `<LOCALAPPDATA>\Prism Desktop`; `None` when it is missing or empty.
pub fn data_dir(local_app_data: Option<&OsStr>) -> Option<PathBuf> {
    local_app_data
        .filter(|d| !d.is_empty())
        .map(|d| Path::new(d).join("Prism Desktop"))
}

/// The PC's name as the phone sees it: `COMPUTERNAME` made plain, cut to 40 (the advert's cut); blank is "This PC".
pub fn pc_name(computer_name: Option<&OsStr>) -> String {
    let name = text::plain(&computer_name.unwrap_or_default().to_string_lossy(), 40);
    if name.is_empty() {
        "This PC".into()
    } else {
        name
    }
}

/// A DNS label from the PC's name: lower-case ASCII letters and digits, other runs as one `-`, at most 63.
pub fn mdns_host(pc_name: &str) -> String {
    let mut out = String::new();
    for c in pc_name.chars() {
        let c = c.to_ascii_lowercase();
        if c.is_ascii_lowercase() || c.is_ascii_digit() {
            out.push(c);
        } else if !out.ends_with('-') {
            out.push('-');
        }
    }
    let out: String = out.trim_matches('-').chars().take(63).collect();
    let out = out.trim_end_matches('-');
    if out.is_empty() {
        "prism-pc".into()
    } else {
        out.into()
    }
}

#[derive(Debug)]
pub enum StartError {
    Folder(io::Error),
    Db(DbError),
}

impl fmt::Display for StartError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            StartError::Folder(e) => write!(f, "the data folder could not be made: {e}"),
            StartError::Db(e) => write!(f, "the database could not be opened: {e}"),
        }
    }
}

impl std::error::Error for StartError {}

impl From<DbError> for StartError {
    fn from(e: DbError) -> StartError {
        StartError::Db(e)
    }
}

/// The server and the advert, while they run.
struct Running {
    server: Server,
    advert: Option<mdns_sd::ServiceDaemon>,
}

/// The account picture: the URL fetched this run, and what came of it.
#[derive(Default)]
struct Picture {
    url: Option<String>,
    avatar: Option<Avatar>,
}

pub struct Services {
    db: Arc<Mutex<Db>>,
    pc: Arc<PcLocal>,
    accounts: Arc<Accounts>,
    pc_name: String,
    clock: Clock,
    link: Mutex<Option<Running>>,
    /// The QR's address, read once when pairing opens (not on every poll).
    host: Mutex<Option<Ipv4Addr>>,
    picture: Arc<Mutex<Picture>>,
}

impl Services {
    pub fn start(dir: &Path, pc_name: &str) -> Result<Services, StartError> {
        Services::start_with(
            dir,
            pc_name,
            Arc::new(DpapiFile::new(dir.join(KEY_FILE))),
            system_clock(),
        )
    }

    pub fn start_with(
        dir: &Path,
        pc_name: &str,
        keys: Arc<dyn KeyStore>,
        clock: Clock,
    ) -> Result<Services, StartError> {
        std::fs::create_dir_all(dir).map_err(StartError::Folder)?;
        let db = Arc::new(Mutex::new(Db::open(&dir.join("prism.db"))?));
        let accounts = Arc::new(Accounts::with(
            db.clone(),
            keys,
            clock.clone(),
            Locale::system(),
        ));
        let pc = PcLocal::with(db.clone(), pc_name, clock.clone(), PairingCode::new())?
            .with_accounts(accounts.clone())
            .with_bring(bring::TRANSFER);
        Ok(Services {
            db,
            pc: Arc::new(pc),
            accounts,
            pc_name: pc_name.into(),
            clock,
            link: Mutex::new(None),
            host: Mutex::new(None),
            picture: Arc::default(),
        })
    }

    fn running(&self) -> std::sync::MutexGuard<'_, Option<Running>> {
        self.link.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn is_welcomed(&self) -> bool {
        let db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        db.conn()
            .query_row(
                "SELECT value FROM prefs WHERE store = ?1 AND key = ?2 AND deleted = 0",
                [DEVICE_STORE, WELCOMED],
                |r| r.get::<_, String>(0),
            )
            .ok()
            .is_some_and(|v| v == "b:true")
    }

    pub fn signed_in(&self) -> bool {
        self.accounts.signed_in()
    }

    /// A phone is paired: the server starts with the app (D-043).
    pub fn has_paired(&self) -> bool {
        self.pc.paired_devices().is_ok_and(|d| !d.is_empty())
    }

    /// Starts the server and the advert once; later calls give the same port. An advert that fails is left out:
    /// the code and the QR still work.
    pub fn start_link(&self) -> io::Result<u16> {
        let mut link = self.running();
        if let Some(r) = link.as_ref() {
            return Ok(r.server.port());
        }
        let server = Server::start(Arc::new(Peer::new(self.pc.clone() as Arc<dyn Local>)))?;
        let port = server.port();
        let advert = Advert::new(&self.pc_name, &self.pc.device(), port, &own_ipv4s())
            .publish(&mdns_host(&self.pc_name))
            .ok();
        *link = Some(Running { server, advert });
        Ok(port)
    }

    pub fn link_port(&self) -> Option<u16> {
        self.running().as_ref().map(|r| r.server.port())
    }

    pub fn stop_link(&self) {
        let Some(r) = self.running().take() else {
            return;
        };
        if let Some(d) = r.advert {
            let _ = d.shutdown();
        }
        r.server.stop();
    }

    fn link_for(&self, code: &str) -> Option<String> {
        let port = self.link_port()?;
        Some(pairing_link(
            (*self.host.lock().unwrap_or_else(PoisonError::into_inner))?,
            port,
            &self.pc_name,
            code,
        ))
    }

    /// What the UI shows, read now. A new account picture is fetched once, on its own thread.
    pub fn snapshot(&self) -> Snapshot {
        let code = self.pc.code();
        let account = self.accounts.account().ok().flatten();
        let avatar = {
            let mut p = self.picture.lock().unwrap_or_else(PoisonError::into_inner);
            let url = account
                .as_ref()
                .map(|a| a.avatar.clone())
                .filter(|u| !u.is_empty());
            if url.is_some() && url != p.url {
                p.url = url.clone();
                p.avatar = None;
                let slot = self.picture.clone();
                let url = url.unwrap_or_default();
                std::thread::spawn(move || {
                    let got = fetch_avatar(&url).ok().and_then(|b| avatar::decode(&b));
                    let mut p = slot.lock().unwrap_or_else(PoisonError::into_inner);
                    if let Some((side, rgba)) = got
                        && p.url.as_deref() == Some(url.as_str())
                    {
                        p.avatar = Some(Avatar {
                            side,
                            rgba: rgba.into(),
                        });
                    }
                });
            }
            p.avatar.clone()
        };
        Snapshot {
            pair: self.pc.pair_state(),
            link: code.as_deref().and_then(|c| self.link_for(c)),
            code,
            bring: self.pc.bring_state(),
            account,
            avatar,
        }
    }
}

impl Port for Services {
    fn open_pairing(&self) -> Opened {
        let _ = self.start_link();
        *self.host.lock().unwrap_or_else(PoisonError::into_inner) = pairing_host(&own_ipv4s());
        let code = self.pc.open_pairing();
        Opened {
            link: self.link_for(&code),
            code,
        }
    }

    fn close_pairing(&self) {
        self.pc.close_pairing();
    }

    fn mark_welcomed(&self) {
        let db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        if let Err(e) = db.conn().execute(
            "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES (?1, ?2, 'b:true', ?3, 0)
             ON CONFLICT (store, key) DO UPDATE SET value = excluded.value, changed_at = excluded.changed_at, deleted = 0",
            (DEVICE_STORE, WELCOMED, (self.clock)() as i64),
        ) {
            // Welcome shows again next start; nothing else depends on the flag.
            eprintln!("Prism: the first-run flag could not be saved: {e}");
        }
    }
}

/// The window's first state: the first screen for this PC.
pub fn init_state(services: Arc<Services>) -> State {
    let screen = first_screen(services.is_welcomed(), services.signed_in());
    let name = services.pc_name.clone();
    State::new(services, &name, screen)
}

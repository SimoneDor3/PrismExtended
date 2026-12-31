//! Start-up: the data folder, the db, the account, the PC's link side, the server and the mDNS advert, wired
//! together behind [Port]. Nothing here is drawn.

use crate::covers::{Covers, Look, LookOptions};
use crate::home::Moment;
use crate::player::{Ask, PlayerPrefs};
use crate::{Avatar, Opened, Port, Snapshot, State, avatar, first_screen, text};
use prism_core::account::{Accounts, fetch_avatar};
use prism_core::db::{Db, DbError};
use prism_core::link::bring;
use prism_core::link::mdns::Advert;
use prism_core::link::peer::{
    Clock, Local, PairingCode, PcLocal, Peer, Server, own_ipv4s, pairing_host, pairing_link,
    system_clock,
};
use prism_core::pages::{self, Pages};
use prism_core::player::engine::{self, Asking, Engine, MpvAudio, Radio};
use prism_core::player::queue::Queue;
use prism_core::plays;
use prism_core::search::{self, Search};
use prism_core::secrets::{DpapiFile, KEY_FILE, KeyStore};
use prism_core::stream::{Resolver, YtDlp};
use prism_core::updater::Updater;
use prism_core::ytm::client::Locale;
use prism_core::ytm::model::Song;
use prism_core::ytm::music::Music;
use prism_core::ytm::player_js::{PLAYER_ORIGIN, PlayerJs};
use rune::Pixels;
use std::collections::HashSet;
use std::ffi::OsStr;
use std::fmt;
use std::io;
use std::net::Ipv4Addr;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Condvar, Mutex, OnceLock, PoisonError};
use std::time::Duration;

/// How often the UI reads the core.
pub const POLL: Duration = Duration::from_millis(200);
/// Device-only `prefs` store (never synced, as `account` and `connect_handoff`).
pub const DEVICE_STORE: &str = "device";
/// The first-run flag's key in [DEVICE_STORE]: `b:true` once welcomed.
pub const WELCOMED: &str = "welcomed";
/// The `prefs` store with Android's settings (`prism_settings`), by Android's keys and typed values.
pub const SETTINGS_STORE: &str = "settings";
/// How long the engine gets to act on a press before it is asked what came of it.
pub(crate) const SETTLES: Duration = Duration::from_millis(15);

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
    /// One of the core's threads.
    Worker(io::Error),
}

impl fmt::Display for StartError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            StartError::Folder(e) => write!(f, "the data folder could not be made: {e}"),
            StartError::Db(e) => write!(f, "the database could not be opened: {e}"),
            StartError::Worker(e) => write!(f, "a part of Prism could not start: {e}"),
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
    /// The data folder.
    dir: PathBuf,
    db: Arc<Mutex<Db>>,
    pc: Arc<PcLocal>,
    accounts: Arc<Accounts>,
    music: search::Source,
    pc_name: String,
    clock: Clock,
    link: Mutex<Option<Running>>,
    /// The QR's address, read once when pairing opens (not on every poll).
    host: Mutex<Option<Ipv4Addr>>,
    picture: Arc<Mutex<Picture>>,
    covers: Covers,
    player: OnceLock<Engine>,
    /// The player's options as last read.
    prefs: Mutex<PlayerPrefs>,
    search: Search,
    pages: Arc<Pages>,
    /// The songs that aren't for the listener, as the player was last told.
    disliked: Mutex<Arc<HashSet<String>>>,
    /// Something was asked of the player, or came for Search or a page: the next look doesn't wait for [POLL].
    news: Arc<News>,
}

#[derive(Default)]
struct News(Mutex<bool>, Condvar);

impl News {
    fn tell(&self) {
        *self.0.lock().unwrap_or_else(PoisonError::into_inner) = true;
        self.1.notify_one();
    }
}

/// YouTube Music as whoever is signed in now, made anew only when that changes.
fn music(accounts: Arc<Accounts>) -> search::Source {
    let made: Mutex<Option<(u64, Arc<Music>)>> = Mutex::default();
    Arc::new(move || {
        let epoch = accounts.epoch();
        let mut made = made.lock().unwrap_or_else(PoisonError::into_inner);
        match &*made {
            Some((of, music)) if *of == epoch => music.clone(),
            _ => {
                let music = Arc::new(Music::new(accounts.client()));
                *made = Some((epoch, music.clone()));
                music
            }
        }
    })
}

/// The radio asked for as whoever is signed in now.
struct AccountRadio(Arc<Accounts>);

impl Radio for AccountRadio {
    fn songs<'a>(&'a self, seed: &'a str, token: Option<&'a str>) -> Asking<'a> {
        let client = self.0.client();
        Box::pin(async move { client.songs(seed, token).await })
    }
}

/// Where mpv and yt-dlp are: beside the program, or, while developing, where they are fetched to. Nowhere else, so that
/// no other folder can put a library into Prism. A newer yt-dlp, a program of its own, comes from the data folder
/// (docs/adr/0001).
fn vendor_dir() -> Option<PathBuf> {
    let beside = std::env::current_exe().ok()?.parent()?.join("vendor");
    if cfg!(debug_assertions) && !beside.exists() {
        return Some(Path::new(env!("CARGO_MANIFEST_DIR")).join("../vendor"));
    }
    Some(beside)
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
        let news = Arc::<News>::default();
        let tell = news.clone();
        let music = music(accounts.clone());
        let search = Search::start(db.clone(), music.clone(), clock.clone(), move || {
            tell.tell();
        })
        .map_err(StartError::Worker)?;
        let tell = news.clone();
        let pages = Pages::start(db.clone(), music.clone(), clock.clone(), move || {
            tell.tell()
        })
        .map_err(StartError::Worker)?;
        Ok(Services {
            dir: dir.into(),
            db,
            pc: Arc::new(pc),
            accounts,
            music,
            pc_name: pc_name.into(),
            clock,
            link: Mutex::new(None),
            host: Mutex::new(None),
            picture: Arc::default(),
            covers: Covers::default(),
            player: OnceLock::new(),
            prefs: Mutex::default(),
            search,
            pages: Arc::new(pages),
            disliked: Mutex::default(),
            news,
        })
    }

    /// Starts the player, once.
    pub fn start_player(&self) -> Result<(), String> {
        let vendor = vendor_dir().ok_or("the program's folder is not known")?;
        let tools = YtDlp {
            exe: vendor.join("yt-dlp/yt-dlp.exe"),
            qjs: vendor.join("qjs/qjs.exe"),
        };
        let updater = Arc::new(Updater::new(tools.clone(), self.dir.join("yt-dlp")));
        // For trying the player without a sound, while developing.
        let mute = cfg!(debug_assertions) && std::env::var_os("PRISM_MUTE").is_some();
        let options: &[_] = if mute { &[("mute", "yes")] } else { &[] };
        let engine = Engine::start(
            move || MpvAudio::new(&vendor.join("mpv/libmpv-2.dll"), options).map_err(|e| e.0),
            Arc::new(Resolver::new(self.accounts.locale(), tools).updated_by(updater.clone())),
            Arc::new(AccountRadio(self.accounts.clone())),
            Arc::new(prism_core::net::online),
            self.keeps_plays(),
            Arc::new(plays::ToAccount {
                db: self.db.clone(),
                music: self.music.clone(),
                clock: self.clock.clone(),
                player_js: PlayerJs::new(PLAYER_ORIGIN),
            }),
        )?;
        // A second one, if it was started meanwhile, stops as it is dropped.
        if self.player.set(engine).is_ok()
            && let Err(e) = updater.start()
        {
            eprintln!("Prism: yt-dlp could not be checked: {e}");
        }
        Ok(())
    }

    /// Keeps what was heard in the listener's history, and has the pages that show it read again.
    pub fn keeps_plays(&self) -> engine::Heard {
        let (db, clock, pages) = (self.db.clone(), self.clock.clone(), self.pages.clone());
        Box::new(move |song, from, heard| {
            let ms = heard.as_millis() as i64;
            let mut held = db.lock().unwrap_or_else(PoisonError::into_inner);
            let kept = plays::keep(&mut held, song, from, ms, clock() as i64);
            drop(held);
            match kept {
                Ok(true) => {
                    pages.ask(pages::Ask::Played);
                }
                Ok(false) => {}
                Err(e) => eprintln!("Prism: what was played could not be saved: {e}"),
            }
        })
    }

    /// What the player says now; nothing plays while there is none.
    pub fn player_state(&self) -> engine::State {
        self.player.get().map(Engine::state).unwrap_or_default()
    }

    /// Plays `song`, and then its radio.
    pub fn play_song(&self, song: Song) {
        self.edit(|q| q.play_radio(song));
    }

    fn edit(&self, change: impl FnOnce(&mut Queue) + Send + 'static) {
        if let Some(e) = self.player.get() {
            e.edit(change);
        }
    }

    /// Waits for the next look at the core: `most`, or less when the player was asked for something.
    pub fn wait_for_news(&self, most: Duration) {
        let News(news, came) = &*self.news;
        let held = news.lock().unwrap_or_else(PoisonError::into_inner);
        let (mut held, _) = came
            .wait_timeout_while(held, most, |news| !*news)
            .unwrap_or_else(PoisonError::into_inner);
        if std::mem::take(&mut *held) {
            drop(held);
            std::thread::sleep(SETTLES);
        }
    }

    /// The listener's options for the player, as Android wrote them.
    fn player_prefs(&self) -> PlayerPrefs {
        let mut prefs = PlayerPrefs::default();
        let db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        let read = db
            .conn()
            .prepare_cached("SELECT key, value FROM prefs WHERE store = ?1 AND deleted = 0")
            .and_then(|mut q| {
                let mut rows = q.query([SETTINGS_STORE])?;
                while let Some(r) = rows.next()? {
                    prefs.set(&r.get::<_, String>(0)?, &r.get::<_, String>(1)?);
                }
                Ok(())
            });
        let mut last = self.prefs.lock().unwrap_or_else(PoisonError::into_inner);
        match read {
            Ok(()) => *last = prefs,
            // The ones read before stay: one failed look doesn't change how the player looks.
            Err(e) => eprintln!("Prism: the player's settings could not be read: {e}"),
        }
        last.clone()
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

    /// Tells the player which songs aren't for the listener, when that changed.
    fn steer(&self, pages: &pages::State) {
        let now = &pages.library.disliked;
        let mut told = self.disliked.lock().unwrap_or_else(PoisonError::into_inner);
        if self.player.get().is_some() && *told != *now {
            *told = now.clone();
            let now = now.clone();
            self.edit(|q| q.set_disliked(now));
        }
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
        let pages = self.pages.state();
        self.steer(&pages);
        Snapshot {
            pair: self.pc.pair_state(),
            link: code.as_deref().and_then(|c| self.link_for(c)),
            code,
            bring: self.pc.bring_state(),
            account,
            avatar,
            moment: moment(),
            player: self.player_state(),
            prefs: self.player_prefs(),
            covers: self.covers.revision(),
            search: self.search.state(),
            pages,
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

    fn play(&self, ask: Ask) -> u64 {
        let number = self.player.get().map_or(0, |engine| match ask {
            Ask::Pause(paused) => engine.set_paused(paused),
            Ask::Next => engine.next(),
            Ask::Previous => engine.previous(),
            Ask::Seek(to) => engine.seek(to),
            edit => engine.edit(|q| edit.edit(q)),
        });
        // Without a player too: the next look puts back what the press showed.
        self.news.tell();
        number
    }

    fn search(&self, ask: search::Ask) {
        self.search.ask(ask);
    }

    fn pages(&self, ask: pages::Ask) -> u64 {
        self.pages.ask(ask)
    }

    fn art(&self, url: &str, side: u32) -> Option<Pixels> {
        self.covers.art(url, side)
    }

    fn look(&self, url: &str, options: LookOptions) -> Option<Option<Look>> {
        self.covers.look(url, options)
    }

    fn quitting(&self) {
        if let Some(engine) = self.player.get() {
            engine.tell();
        }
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

/// The PC's date and hour, in its own time zone.
#[cfg(windows)]
fn moment() -> Moment {
    use windows_sys::Win32::Foundation::SYSTEMTIME;
    use windows_sys::Win32::System::SystemInformation::GetLocalTime;
    let mut t = SYSTEMTIME::default();
    // SAFETY: it only writes the struct, which lives through the call.
    unsafe { GetLocalTime(&mut t) };
    Moment {
        hour: t.wHour,
        weekday: t.wDayOfWeek,
        month: t.wMonth,
        day: t.wDay,
    }
}

#[cfg(not(windows))]
fn moment() -> Moment {
    Moment::default()
}

/// The window's first state: the first screen for this PC.
pub fn init_state(services: Arc<Services>) -> State {
    let screen = first_screen(services.is_welcomed(), services.signed_in());
    let name = services.pc_name.clone();
    let (now, clock) = (services.snapshot(), services.clock.clone());
    let mut state = State::new(services, &name, screen);
    // Who is signed in and what day it is show from the first frame.
    state.observe(&now, clock());
    state
}

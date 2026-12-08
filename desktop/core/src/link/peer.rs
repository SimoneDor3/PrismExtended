//! The link's two ends over one connection, a port of the phone's `HandoffPeer` (`serve`; `request` for a pairing and a
//! sign-in), with `PairingCode`, `LinkGate`, `Lan` and the accept loop of `Handoff.startServer`. The PC is the receiver:
//! it shows the code, says `tv=1`, and keeps its pairings in the `prefs` table ([PcLocal]).

use crate::account::{Accounts, SignInError};
use crate::db::{Db, DbError};
use crate::link::bring::{self, Begin, BringIn, BringLocal};
use crate::link::crypto::{self, SealedChannel, Transcript, VERSION, passkey};
use crate::link::wire::{Link, Msg};
use crate::sync::{bundle, merge};
use rusqlite::{OptionalExtension, params};
use std::collections::{BTreeMap, HashMap, VecDeque};
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, Shutdown, SocketAddr, TcpListener, TcpStream};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const PORT: u16 = 47321;
/// A stranger's whole handshake, up to the code (or the proof of a pairing).
pub const HANDSHAKE: Duration = Duration::from_secs(15);
pub const PAIR_WAIT: Duration = Duration::from_secs(180);
pub const PAIR_ASKS_PER_MINUTE: usize = 5;
pub const PAIR_ASKS_PER_MINUTE_ALL: usize = 20;
pub const MAX_LINKS: usize = 6;
pub const MAX_LINKS_PER_ADDRESS: usize = 3;
/// The `prefs` store of the pairings, as Android names its SharedPreferences. It never syncs.
pub const PREFS_STORE: &str = "connect_handoff";

/// What the other device is told (`Denied.reason`) or the caller gets (`CallResult::Failed`). Display names only,
/// never a key, nonce, code or cookie.
pub mod reason {
    pub const LATEST: &str = "Both devices need the latest Prism";
    pub const ANOTHER_DEVICE: &str = "Another device";
    pub const THE_OTHER_DEVICE: &str = "the other device";
    pub const TOO_MANY_TRIES: &str = "Too many pairing tries. Wait a minute.";
    pub const NO_MATCH: &str = "That code didn't match. Try again for a new one.";
    pub const COULDNT_REACH: &str = "Couldn't reach it";
    pub const COULDNT_SAVE: &str = "Couldn't save the pairing. Try again.";
    pub const NO_ANSWER: &str = "It didn't answer";
    /// D-034.
    pub const COULDNT_SAVE_SIGN_IN: &str = "Couldn't save the sign-in. Try again.";
    pub const BRING_FAILED: &str = "Couldn't finish, try again";
    pub const BRING_FROM_A_PHONE: &str = "Only a phone can bring its Prism here";
    pub const BRING_TOO_BIG: &str = "That's too much to bring at once (over 64 MB)";
    pub const BRING_DIDNT_CHECK_OUT: &str = "What came didn't check out, so nothing was changed";

    pub fn not_paired(them: &str, me: &str) -> String {
        format!("{them} isn't paired with {me} any more")
    }

    pub fn didnt_answer(them: &str) -> String {
        format!("{them} didn't answer")
    }

    pub fn not_a_tv(them: &str) -> String {
        format!("{them} isn't a TV: only a TV takes this")
    }

    pub fn pair_first(them: &str) -> String {
        format!("Pair with {them} first, then sign it in")
    }

    pub fn bring_busy(from: &str) -> String {
        format!("Already bringing in Prism from {from}")
    }

    pub fn bring_pair_first(them: &str) -> String {
        format!("Pair with {them} first, then bring your Prism")
    }

    /// The PC's text in place of the TV's `tv_pairing_closed`, whose steps are TV-only.
    pub fn pairing_closed(me: &str) -> String {
        format!(
            "{me} isn't pairing now: on the PC, open Settings → Devices and pick Pair with your phone"
        )
    }
}

/// Every deadline and pause of a link; `Default` is the phone's.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Timing {
    pub handshake: Duration,
    pub first_read: Duration,
    pub pair_wait: Duration,
    /// The receiver's wait for `auth` after `paired`; the caller's read timeout once the code is typed.
    pub after_code: Duration,
    pub command: Duration,
    /// A request beyond the code's wait.
    pub request: Duration,
    pub refused_auth_pause: Duration,
    pub wrong_code_pause: Duration,
}

impl Default for Timing {
    fn default() -> Self {
        Timing {
            handshake: HANDSHAKE,
            first_read: Duration::from_secs(8),
            pair_wait: PAIR_WAIT,
            after_code: Duration::from_secs(10),
            command: Duration::from_secs(20),
            request: Duration::from_secs(60),
            refused_auth_pause: Duration::from_millis(400),
            wrong_code_pause: Duration::from_millis(700),
        }
    }
}

/// Milliseconds since the Unix epoch.
pub type Clock = Arc<dyn Fn() -> u64 + Send + Sync>;

pub fn system_clock() -> Clock {
    Arc::new(|| {
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map_or(0, |d| d.as_millis() as u64)
    })
}

/// This device's side of a link (`HandoffLocal`).
pub trait Local: Send + Sync {
    fn name(&self) -> String;
    fn device(&self) -> String;
    fn is_tv(&self) -> bool {
        false
    }
    /// The pairing key shared with [device], if any.
    fn secret_for(&self, device: &str) -> Option<[u8; 32]>;
    /// `false` when it could not be stored.
    fn save_pairing(&self, device: &str, name: &str, key: &[u8; 32]) -> bool;
    /// Whether this device takes pairings now (asked before [Local::pairing_code]).
    fn takes_pairing(&self) -> bool {
        true
    }
    /// The code [from] has to type, shown here; `None` when this device isn't taking pairings now.
    fn pairing_code(&self, from: &str) -> Option<String>;
    /// A try with [code] is over ([matched]: all its rounds held). True when it may complete.
    fn pairing_ended(&self, _code: &str, matched: bool) -> bool {
        matched
    }
    /// Shows [code] for [from] to type in (`None`: put it away).
    fn show_code(&self, _code: Option<&str>, _from: &str) {}
    /// A PC addition, for `pair.md`'s states.
    fn pair_event(&self, _e: PairEvent) {}
    /// [from]'s YouTube Music sign-in: `None` when signed in, else why not.
    fn sign_in(
        &self,
        _values: &BTreeMap<String, String>,
        _account: &str,
        _from: &str,
    ) -> Option<String> {
        Some(reason::LATEST.into())
    }
    /// "Bring your Prism" from [from], over [link].
    fn bring(
        &self,
        link: &mut Link,
        _size: i64,
        _sha256: &str,
        _chunks: i32,
        _from: &str,
        _from_tv: bool,
    ) {
        let _ = link.send(&Msg::Denied {
            reason: reason::LATEST.into(),
            unpaired: false,
        });
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairEvent {
    /// `enter_code` goes to [from].
    Asking { from: String },
    /// [from]'s try was over the limits.
    TooManyTries { from: String },
    /// [from]'s try did not pair.
    WrongCode { from: String },
}

/// The device at the other end, as it proved itself.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LinkPeer {
    pub device: String,
    pub name: String,
    pub tv: bool,
}

/// What one [Peer::serve] did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Served {
    /// The connection ended or misbehaved; nothing was answered.
    Ended,
    /// Exactly what was sent.
    Denied { reason: String, unpaired: bool },
    /// The caller proved its key; its one command, whatever it was, was handled.
    Done {
        device: String,
        name: String,
        paired_now: bool,
    },
}

/// The calling side's outcome (`HandoffResult`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CallResult {
    /// [peer] is `Some` for [Request::Pair] only.
    Done {
        peer: Option<LinkPeer>,
    },
    Failed {
        reason: String,
    },
    /// The key this side had was refused: pair again.
    Unpaired,
    Cancelled,
}

/// What a caller asks of the other side, once the link is up.
#[derive(Debug, Clone)]
pub enum Request {
    /// Only pair (or check the pairing).
    Pair,
    SignIn {
        values: BTreeMap<String, String>,
        account: String,
    },
    /// "Bring your Prism": [bundle], whose SHA-256 is [sha256] ([bring::sha256_hex]).
    Bring { bundle: Vec<u8>, sha256: String },
}

/// What a caller expects of the device it reaches.
#[derive(Debug, Clone, Default)]
pub struct Expect {
    /// Its device id: anyone else answering there is refused.
    pub device: Option<String>,
    /// Pair again even though a key is kept.
    pub repair: bool,
}

/// One device's ends of its links (`HandoffPeer`), shared by the server's threads.
pub struct Peer {
    local: Arc<dyn Local>,
    timing: Timing,
    clock: Clock,
    /// Pairing tries that reached the code, in the last minute, by address.
    asks: Mutex<HashMap<IpAddr, VecDeque<u64>>>,
}

impl Peer {
    pub fn new(local: Arc<dyn Local>) -> Peer {
        Peer::with(local, Timing::default(), system_clock())
    }

    pub fn with(local: Arc<dyn Local>, timing: Timing, clock: Clock) -> Peer {
        Peer {
            local,
            timing,
            clock,
            asks: Mutex::new(HashMap::new()),
        }
    }

    /// Whether [from] may try a code now: [PAIR_ASKS_PER_MINUTE] a minute from one address,
    /// [PAIR_ASKS_PER_MINUTE_ALL] from all. Counts the try.
    pub fn pair_allowed(&self, from: IpAddr) -> bool {
        let mut asks = self.asks.lock().unwrap_or_else(PoisonError::into_inner);
        let now = (self.clock)();
        let oldest = now.saturating_sub(60_000);
        asks.retain(|_, q| {
            while q.front().is_some_and(|&t| t < oldest) {
                q.pop_front();
            }
            !q.is_empty()
        });
        let mine = asks.get(&from).map_or(0, VecDeque::len);
        let all: usize = asks.values().map(VecDeque::len).sum();
        if mine >= PAIR_ASKS_PER_MINUTE || all >= PAIR_ASKS_PER_MINUTE_ALL {
            return false;
        }
        asks.entry(from).or_default().push_back(now);
        true
    }

    pub fn serve(&self, link: &mut Link) -> Served {
        let from = link.peer_ip().unwrap_or(Ipv4Addr::UNSPECIFIED.into());
        self.serve_from(link, from)
    }

    /// The receiving side, for one connection; the pairing limits count [from]. Blocking. Until the caller has
    /// proved its key (or paired) the connection has a deadline as a whole, whatever it sends.
    pub fn serve_from(&self, link: &mut Link, from: IpAddr) -> Served {
        let t = self.timing;
        link.deadline(Some(t.handshake));
        let _ = link.set_timeout(t.first_read);
        let Some(Msg::Hello {
            name,
            device,
            version,
            key,
            nonce,
            tv,
        }) = link.read()
        else {
            return Served::Ended;
        };
        let their_key = unhex32(&key);
        let Some(their_key) = their_key.filter(|_| {
            version == VERSION
                    && nonce.encode_utf16().count() == 32
                    // The id becomes a `prefs` key: a longer one is a malformed hello.
                    && device.encode_utf16().count() <= 128
        }) else {
            return deny(link, reason::LATEST.into(), false);
        };
        let them = display_name(&name, reason::ANOTHER_DEVICE);
        let (me, my_name, my_tv) = (self.local.device(), self.local.name(), self.local.is_tv());
        let mine = crypto::new_private_key();
        let my_public = crypto::public_key(&mine);
        let my_key = hex(&my_public);
        let my_nonce = hex(&random16());
        let _ = link.send(&Msg::Challenge {
            name: my_name.clone(),
            device: me.clone(),
            nonce: my_nonce.clone(),
            key: my_key.clone(),
            tv: my_tv,
        });
        let Some(shared) = crypto::shared(&mine, &their_key) else {
            return Served::Ended;
        };
        let tr = Transcript {
            caller_device: device.clone(),
            receiver_device: me,
            caller_key: key,
            receiver_key: my_key,
            caller_nonce: nonce,
            receiver_nonce: my_nonce,
            caller_tv: tv,
            receiver_tv: my_tv,
        }
        .text();
        let (pairing_key, paired_now) = match link.read() {
            Some(Msg::Auth { mac }) => match self.local.secret_for(&device) {
                Some(k) if same(crypto::proof(&k, "c", &tr).as_bytes(), mac.as_bytes()) => {
                    (k, false)
                }
                _ => {
                    thread::sleep(t.refused_auth_pause);
                    return deny(link, reason::not_paired(&them, &my_name), true);
                }
            },
            Some(Msg::PairRequest) => {
                let pairing = Pairing {
                    them: &them,
                    device: &device,
                    shared: &shared,
                    transcript: &tr,
                    own: &my_public,
                    other: &their_key,
                };
                match self.pair(link, from, &my_name, &pairing) {
                    Ok(k) => (k, true),
                    Err(served) => return served,
                }
            }
            _ => return Served::Ended,
        };
        // Proved: the caller is a paired device, no longer a stranger on a deadline.
        link.deadline(None);
        let _ = link.send(&Msg::AuthOk {
            mac: crypto::proof(&pairing_key, "s", &tr),
        });
        let (to_receiver, to_caller) = crypto::session_keys(&shared, &pairing_key, &tr);
        link.set_channel(SealedChannel::new(to_caller, to_receiver));
        let _ = link.set_timeout(t.command);
        match link.read() {
            Some(Msg::SignIn { values, account }) => {
                let why = self.local.sign_in(&values, cut(&account, 200), &them);
                let _ = link.send(&why.map_or(Msg::Ok, |reason| Msg::Denied {
                    reason,
                    unpaired: false,
                }));
            }
            Some(Msg::BringBegin {
                size,
                sha256,
                chunks,
            }) => self.local.bring(link, size, &sha256, chunks, &them, tv),
            Some(
                Msg::Move { .. }
                | Msg::Pull
                | Msg::Remote { .. }
                | Msg::Now
                | Msg::Add { .. }
                | Msg::Look { .. }
                | Msg::FollowStart { .. },
            ) => {
                let _ = link.send(&Msg::Denied {
                    reason: reason::LATEST.into(),
                    unpaired: false,
                });
            }
            // Pairing only (`ok`), or nothing more: done.
            _ => {}
        }
        Served::Done {
            device,
            name: them,
            paired_now,
        }
    }

    /// A `pair_request`, from the limits to the new key's proof: the key, or what `serve` ends with.
    fn pair(
        &self,
        link: &mut Link,
        from: IpAddr,
        my_name: &str,
        p: &Pairing,
    ) -> Result<[u8; 32], Served> {
        let t = self.timing;
        // Only tries that get as far as a code count, so asking while pairing is closed never uses them up.
        if !self.local.takes_pairing() {
            return Err(deny(link, reason::pairing_closed(my_name), false));
        }
        if !self.pair_allowed(from) {
            self.local.pair_event(PairEvent::TooManyTries {
                from: p.them.into(),
            });
            return Err(deny(link, reason::TOO_MANY_TRIES.into(), false));
        }
        let Some(code) = self.local.pairing_code(p.them) else {
            return Err(deny(link, reason::pairing_closed(my_name), false));
        };
        let mut ending = Ending {
            local: &*self.local,
            code: &code,
            them: p.them,
            ended: false,
        };
        // Raised before `enter_code` goes, so the state is there by the time the caller asks for the code.
        self.local.pair_event(PairEvent::Asking {
            from: p.them.into(),
        });
        let _ = link.send(&Msg::EnterCode);
        link.deadline(Some(t.pair_wait + t.handshake));
        let _ = link.set_timeout(t.pair_wait);
        let matched = confirm_code(link, &code, false, p.own, p.other);
        ending.ended = true;
        if !self.local.pairing_ended(&code, matched) {
            self.local.pair_event(PairEvent::WrongCode {
                from: p.them.into(),
            });
            thread::sleep(t.wrong_code_pause);
            return Err(deny(link, reason::NO_MATCH.into(), false));
        }
        let key = crypto::pairing_key(p.shared, p.transcript);
        if !self.local.save_pairing(p.device, p.them, &key) {
            return Err(deny(link, reason::COULDNT_SAVE.into(), false));
        }
        let _ = link.send(&Msg::Paired);
        link.deadline(Some(t.handshake));
        let _ = link.set_timeout(t.after_code);
        // The caller now proves the new key, as on any later connection.
        match link.read() {
            Some(Msg::Auth { mac })
                if same(
                    crypto::proof(&key, "c", p.transcript).as_bytes(),
                    mac.as_bytes(),
                ) =>
            {
                Ok(key)
            }
            _ => Err(Served::Ended),
        }
    }

    /// The calling side: [request] of the device at the other end of [link] ([expect]: which device that must be).
    /// [ask_code] is called (blocking) when they need pairing first, for the code the other device shows; `None`
    /// cancels. A sign-in only goes to a TV this device was paired with before the request. Blocking.
    pub fn request(
        &self,
        link: &mut Link,
        request: Request,
        expect: &Expect,
        ask_code: &mut dyn FnMut(&str) -> Option<String>,
    ) -> CallResult {
        let t = self.timing;
        // The whole request, the code's wait included.
        link.deadline(Some(t.pair_wait + t.request));
        let _ = link.set_timeout(t.first_read);
        let (me, my_tv) = (self.local.device(), self.local.is_tv());
        let mine = crypto::new_private_key();
        let my_public = crypto::public_key(&mine);
        let my_key = hex(&my_public);
        let nonce = hex(&random16());
        let hello = Msg::Hello {
            name: self.local.name(),
            device: me.clone(),
            version: VERSION,
            key: my_key.clone(),
            nonce: nonce.clone(),
            tv: my_tv,
        };
        if link.send(&hello).is_err() {
            return failed(reason::COULDNT_REACH);
        }
        let (name, device, their_nonce, key, their_tv) = match link.read() {
            Some(Msg::Challenge {
                name,
                device,
                nonce,
                key,
                tv,
            }) => (name, device, nonce, key, tv),
            Some(Msg::Denied { reason, .. }) => return CallResult::Failed { reason },
            _ => return failed(reason::NO_ANSWER),
        };
        let them = display_name(&name, reason::THE_OTHER_DEVICE);
        let Some(their_key) = unhex32(&key) else {
            return failed(reason::LATEST);
        };
        let Some(shared) = crypto::shared(&mine, &their_key) else {
            return failed(reason::NO_ANSWER);
        };
        // Someone else answering where the expected device was.
        if expect.device.as_ref().is_some_and(|d| *d != device) {
            return failed(&reason::didnt_answer(&them));
        }
        let tr = Transcript {
            caller_device: me,
            receiver_device: device.clone(),
            caller_key: my_key,
            receiver_key: key,
            caller_nonce: nonce,
            receiver_nonce: their_nonce,
            caller_tv: my_tv,
            receiver_tv: their_tv,
        }
        .text();
        let kept = if expect.repair {
            None
        } else {
            self.local.secret_for(&device)
        };
        // The account goes only to a TV paired already (never to one paired on the way, nor to a phone).
        if let Request::SignIn { .. } = request {
            if !their_tv {
                return failed(&reason::not_a_tv(&them));
            }
            if kept.is_none() {
                return failed(&reason::pair_first(&them));
            }
        }
        // So does the listening.
        if let Request::Bring { .. } = request {
            if !their_tv {
                return failed(&reason::not_a_tv(&them));
            }
            if kept.is_none() {
                return failed(&reason::bring_pair_first(&them));
            }
        }
        let pairing_key = match kept {
            Some(k) => k,
            None => {
                let _ = link.send(&Msg::PairRequest);
                match link.read() {
                    Some(Msg::EnterCode) => {}
                    Some(Msg::Denied { reason, .. }) => return CallResult::Failed { reason },
                    _ => return failed(&reason::didnt_answer(&them)),
                }
                let _ = link.set_timeout(t.pair_wait);
                let typed = ask_code(&them)
                    .map(|c| c.chars().filter(char::is_ascii_digit).collect::<String>());
                let Some(code) = typed.filter(|c| c.len() == 6) else {
                    return CallResult::Cancelled;
                };
                let _ = link.set_timeout(t.after_code);
                if !confirm_code(link, &code, true, &my_public, &their_key) {
                    return failed(reason::NO_MATCH);
                }
                match link.read() {
                    Some(Msg::Paired) => {}
                    Some(Msg::Denied { reason, .. }) => return CallResult::Failed { reason },
                    _ => return failed(&reason::didnt_answer(&them)),
                }
                let k = crypto::pairing_key(&shared, &tr);
                if !self.local.save_pairing(&device, &them, &k) {
                    return failed(reason::COULDNT_SAVE);
                }
                k
            }
        };
        let _ = link.send(&Msg::Auth {
            mac: crypto::proof(&pairing_key, "c", &tr),
        });
        match link.read() {
            Some(Msg::AuthOk { mac }) => {
                if !same(
                    crypto::proof(&pairing_key, "s", &tr).as_bytes(),
                    mac.as_bytes(),
                ) {
                    // Whoever answered doesn't hold the pairing's key: not the device it says it is.
                    return failed(&reason::didnt_answer(&them));
                }
            }
            Some(Msg::Denied { reason, unpaired }) => {
                // Not proved by anyone (a stranger can say it): the key stays until a new pairing replaces it.
                if unpaired && !expect.repair {
                    return CallResult::Unpaired;
                }
                return CallResult::Failed { reason };
            }
            _ => return failed(&reason::didnt_answer(&them)),
        }
        let (to_receiver, to_caller) = crypto::session_keys(&shared, &pairing_key, &tr);
        link.set_channel(SealedChannel::new(to_receiver, to_caller));
        let _ = link.set_timeout(t.command);
        match request {
            Request::Pair => {
                let _ = link.send(&Msg::Ok);
                CallResult::Done {
                    peer: Some(LinkPeer {
                        device,
                        name: them,
                        tv: their_tv,
                    }),
                }
            }
            Request::SignIn { values, account } => {
                let _ = link.send(&Msg::SignIn { values, account });
                match link.read() {
                    Some(Msg::Ok) => CallResult::Done { peer: None },
                    Some(Msg::Denied { reason, .. }) => CallResult::Failed { reason },
                    _ => failed(&reason::didnt_answer(&them)),
                }
            }
            Request::Bring { bundle, sha256 } => {
                bring::send(link, &bundle, &sha256, &them, bring::TRANSFER)
            }
        }
    }
}

/// What a pairing is bound to, on the receiving side.
struct Pairing<'a> {
    them: &'a str,
    device: &'a str,
    shared: &'a [u8; 32],
    transcript: &'a str,
    own: &'a [u8; 32],
    other: &'a [u8; 32],
}

/// On every way out of a pairing try: a try whose rounds never finished counts as wrong; the code is put away.
struct Ending<'a> {
    local: &'a dyn Local,
    code: &'a str,
    them: &'a str,
    ended: bool,
}

impl Drop for Ending<'_> {
    fn drop(&mut self) {
        if !self.ended {
            self.local.pairing_ended(self.code, false);
        }
        self.local.show_code(None, self.them);
    }
}

fn deny(link: &mut Link, reason: String, unpaired: bool) -> Served {
    let _ = link.send(&Msg::Denied {
        reason: reason.clone(),
        unpaired,
    });
    Served::Denied { reason, unpaired }
}

fn failed(reason: &str) -> CallResult {
    CallResult::Failed {
        reason: reason.into(),
    }
}

/// The code's twenty rounds ([passkey]): the caller commits first and reveals first, the receiver checks each reveal
/// against its own bit before revealing its own. False as soon as a round fails (or the other side stops answering).
fn confirm_code(
    link: &mut Link,
    code: &str,
    caller: bool,
    own: &[u8; 32],
    other: &[u8; 32],
) -> bool {
    let (me, they) = if caller { ("c", "s") } else { ("s", "c") };
    for round in 0..passkey::ROUNDS {
        let bit = passkey::bit(code, round);
        let n = random16();
        let my_commit = passkey::commit(&n, me, own, other, bit);
        let theirs;
        if caller {
            let _ = link.send(&Msg::Commit { c: my_commit });
            let Some(Msg::Commit { c }) = link.read() else {
                return false;
            };
            theirs = c;
            let _ = link.send(&Msg::Reveal { n: hex(&n) });
        } else {
            let Some(Msg::Commit { c }) = link.read() else {
                return false;
            };
            theirs = c;
            let _ = link.send(&Msg::Commit { c: my_commit });
        }
        let Some(Msg::Reveal { n: revealed }) = link.read() else {
            return false;
        };
        let Some(revealed) = unhex(&revealed) else {
            return false;
        };
        if !passkey::opens(&theirs, &revealed, they, other, own, bit) {
            return false;
        }
        if !caller {
            let _ = link.send(&Msg::Reveal { n: hex(&n) });
        }
    }
    true
}

/// [name] trimmed, cut to 60 UTF-16 units without splitting a pair, or [blank] if nothing is left.
fn display_name(name: &str, blank: &str) -> String {
    let n = cut(name.trim(), 60);
    if n.is_empty() { blank } else { n }.to_string()
}

/// The longest start of [text] within [units] UTF-16 units, on a character boundary.
pub(crate) fn cut(text: &str, units: usize) -> &str {
    let mut n = 0;
    for (i, c) in text.char_indices() {
        n += c.len_utf16();
        if n > units {
            return &text[..i];
        }
    }
    text
}

/// Compares in constant time.
pub(crate) fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

fn random16() -> [u8; 16] {
    let mut b = [0u8; 16];
    getrandom::getrandom(&mut b).expect("the system's random numbers");
    b
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// Strict hex (no signs, an even length), either case.
fn unhex(t: &str) -> Option<Vec<u8>> {
    let b = t.as_bytes();
    if !b.len().is_multiple_of(2) || !b.iter().all(u8::is_ascii_hexdigit) {
        return None;
    }
    b.chunks(2)
        .map(|p| u8::from_str_radix(std::str::from_utf8(p).ok()?, 16).ok())
        .collect()
}

fn unhex32(t: &str) -> Option<[u8; 32]> {
    unhex(t)?.try_into().ok()
}

/// Six digits, `100000..=999999`, uniform.
pub fn new_code() -> String {
    loop {
        let mut b = [0u8; 4];
        getrandom::getrandom(&mut b).expect("the system's random numbers");
        let x = u32::from_le_bytes(b);
        if x < 4_294_800_000 {
            return (100_000 + x % 900_000).to_string();
        }
    }
}

/// A TV's (here the PC's) pairing code: there only while pairing is open, a new one after every try, none once a
/// phone has paired.
pub struct PairingCode {
    inner: Mutex<Codes>,
}

struct Codes {
    next: Box<dyn FnMut() -> String + Send>,
    value: Option<String>,
}

impl Default for PairingCode {
    fn default() -> Self {
        PairingCode::new()
    }
}

impl PairingCode {
    pub fn new() -> PairingCode {
        PairingCode::with_generator(Box::new(new_code))
    }

    pub fn with_generator(next: Box<dyn FnMut() -> String + Send>) -> PairingCode {
        PairingCode {
            inner: Mutex::new(Codes { next, value: None }),
        }
    }

    fn codes(&self) -> std::sync::MutexGuard<'_, Codes> {
        self.inner.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn open(&self) -> String {
        let mut c = self.codes();
        let code = (c.next)();
        c.value = Some(code.clone());
        code
    }

    pub fn close(&self) {
        self.codes().value = None;
    }

    /// The code in force, or `None` when not taking pairings.
    pub fn value(&self) -> Option<String> {
        self.codes().value.clone()
    }

    /// A try with [code] is over ([matched]: all its rounds held). True when it may pair: [code] is still in force.
    pub fn ended(&self, code: &str, matched: bool) -> bool {
        let mut c = self.codes();
        let in_force = c.value.as_deref() == Some(code);
        if in_force {
            c.value = if matched { None } else { Some((c.next)()) };
        }
        matched && in_force
    }
}

type Serve = Arc<dyn Fn(TcpStream, IpAddr) + Send + Sync>;

/// Serves accepted connections on threads of their own (`LinkGate`): [max] at a time and [per_address] from one
/// address; more are closed at once.
pub struct Gate {
    max: usize,
    per_address: usize,
    serve: Serve,
    running: Arc<Mutex<HashMap<IpAddr, usize>>>,
}

/// Frees a slot and shuts its stream down, whether `serve` returned or panicked.
struct Slot {
    running: Arc<Mutex<HashMap<IpAddr, usize>>>,
    from: IpAddr,
    stream: Option<TcpStream>,
}

impl Drop for Slot {
    fn drop(&mut self) {
        if let Some(s) = &self.stream {
            let _ = s.shutdown(Shutdown::Both);
        }
        let mut running = self.running.lock().unwrap_or_else(PoisonError::into_inner);
        if let Some(n) = running.get_mut(&self.from) {
            *n -= 1;
            if *n == 0 {
                running.remove(&self.from);
            }
        }
    }
}

impl Gate {
    pub fn new(max: usize, per_address: usize, serve: Serve) -> Gate {
        Gate {
            max,
            per_address,
            serve,
            running: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    fn running(&self) -> std::sync::MutexGuard<'_, HashMap<IpAddr, usize>> {
        self.running.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// Serves [s], or closes it (too many already); whether it is served.
    pub fn take(&self, s: TcpStream, from: IpAddr) -> bool {
        {
            let mut running = self.running();
            let all: usize = running.values().sum();
            let mine = running.entry(from).or_insert(0);
            if *mine >= self.per_address || all >= self.max {
                if *mine == 0 {
                    running.remove(&from);
                }
                drop(running);
                let _ = s.shutdown(Shutdown::Both);
                return false;
            }
            *mine += 1;
        }
        let slot = Slot {
            running: self.running.clone(),
            from,
            stream: s.try_clone().ok(),
        };
        let serve = self.serve.clone();
        // A thread that cannot start drops its closure, and with it the slot.
        thread::Builder::new()
            .name("link".into())
            .spawn(move || {
                let _slot = slot;
                serve(s, from);
            })
            .is_ok()
    }

    pub fn active(&self) -> usize {
        self.running().values().sum()
    }

    pub fn active_from(&self, ip: IpAddr) -> usize {
        self.running().get(&ip).copied().unwrap_or(0)
    }
}

/// Loopback; IPv4 private and link-local; IPv6 link-local, site-local and unique local (`Lan.isLocal`).
pub fn is_local(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(a) => a.is_loopback() || a.is_private() || a.is_link_local(),
        IpAddr::V6(a) => {
            let s = a.segments()[0];
            a.is_loopback() || s & 0xffc0 == 0xfe80 || s & 0xffc0 == 0xfec0 || s & 0xfe00 == 0xfc00
        }
    }
}

/// [ip] is on one of [own]'s networks (address and prefix length).
pub fn same_network(ip: IpAddr, own: &[(IpAddr, u8)]) -> bool {
    let x = octets(ip.to_canonical());
    own.iter().any(|&(mine, prefix)| {
        let y = octets(mine.to_canonical());
        if x.len() != y.len() || prefix == 0 {
            return false;
        }
        let bits = usize::from(prefix).min(x.len() * 8);
        (0..bits).all(|b| (x[b / 8] ^ y[b / 8]) & (0x80 >> (b % 8)) == 0)
    })
}

fn octets(ip: IpAddr) -> Vec<u8> {
    match ip {
        IpAddr::V4(a) => a.octets().to_vec(),
        IpAddr::V6(a) => a.octets().to_vec(),
    }
}

/// A home network's addresses: private ones, or any on this device's own networks.
pub fn accepts(ip: IpAddr, own: &[(IpAddr, u8)]) -> bool {
    is_local(ip) || same_network(ip, own)
}

/// This device's own addresses and their networks' prefix lengths, loopback left out; empty on error.
pub fn own_networks() -> Vec<(IpAddr, u8)> {
    let Ok(all) = if_addrs::get_if_addrs() else {
        return Vec::new();
    };
    all.into_iter()
        .filter(|i| !i.is_loopback())
        .map(|i| match i.addr {
            if_addrs::IfAddr::V4(a) => (IpAddr::V4(a.ip), a.netmask.to_bits().count_ones() as u8),
            if_addrs::IfAddr::V6(a) => (IpAddr::V6(a.ip), a.netmask.to_bits().count_ones() as u8),
        })
        .collect()
}

/// This device's private IPv4 addresses, for the advert and the QR link.
pub fn own_ipv4s() -> Vec<Ipv4Addr> {
    own_networks()
        .into_iter()
        .filter_map(|(ip, _)| match ip {
            IpAddr::V4(a) if a.is_private() => Some(a),
            _ => None,
        })
        .collect()
}

/// The address the QR link names (`Lan.ownAddress`): the first `192.168/16`, else `10/8`, else `172.16/12`, else the
/// first. Windows has no Wi-Fi-first order; Hyper-V and WSL adapters sit in `172.16/12`.
pub fn pairing_host(own: &[Ipv4Addr]) -> Option<Ipv4Addr> {
    let first = |f: fn(&Ipv4Addr) -> bool| own.iter().copied().find(f);
    first(|a| a.octets()[..2] == [192, 168])
        .or_else(|| first(|a| a.octets()[0] == 10))
        .or_else(|| first(|a| a.octets()[0] == 172 && a.octets()[1] & 0xF0 == 16))
        .or_else(|| own.first().copied())
}

/// Android's `Uri.encode(s, null)`: UTF-8 bytes, all but `A-Z a-z 0-9 _ - ! . ~ ' ( ) *` as upper-case `%XX`.
pub fn uri_encode(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"_-!.~'()*".contains(&b) {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// `Handoff.pairingLink` with `signIn = true`, the only mode the PC uses.
pub fn pairing_link(host: Ipv4Addr, port: u16, name: &str, code: &str) -> String {
    format!(
        "prism://pair?h={host}&p={port}&n={}&c={}&s=1",
        uri_encode(name),
        uri_encode(code)
    )
}

/// The longest [Server::stop] waits for the accept thread to end.
const STOP_WAIT: Duration = Duration::from_secs(1);

/// The link's listener (`Handoff.startServer`): every LAN connection served through a [Gate].
pub struct Server {
    port: u16,
    stopping: Arc<AtomicBool>,
    accept: Option<JoinHandle<()>>,
}

impl Server {
    /// On [PORT], else on a free port.
    pub fn start(peer: Arc<Peer>) -> io::Result<Server> {
        Server::start_at(peer.clone(), PORT).or_else(|_| Server::start_at(peer, 0))
    }

    /// On [port]; `0` is any free port.
    pub fn start_at(peer: Arc<Peer>, port: u16) -> io::Result<Server> {
        let listener = listen(port)?;
        let port = listener.local_addr()?.port();
        let stopping = Arc::new(AtomicBool::new(false));
        let stop = stopping.clone();
        let gate = Gate::new(
            MAX_LINKS,
            MAX_LINKS_PER_ADDRESS,
            Arc::new(move |s, ip| {
                if let Ok(mut link) = Link::new(s) {
                    peer.serve_from(&mut link, ip);
                }
            }),
        );
        let accept = thread::Builder::new()
            .name("link-accept".into())
            .spawn(move || {
                // Accept first, then look at `stopping`: the wake connection of `halt` always finds the listener open.
                loop {
                    match listener.accept() {
                        Ok((s, addr)) => {
                            if stop.load(Ordering::SeqCst) {
                                break;
                            }
                            let ip = addr.ip().to_canonical();
                            // The adapters are enumerated only when the cheap check does not settle it.
                            if !is_local(ip) && !same_network(ip, &own_networks()) {
                                continue;
                            }
                            let _ = s.set_nodelay(true);
                            gate.take(s, ip);
                        }
                        // An error: Kotlin ends the loop on one, which would silently stop the PC's server.
                        Err(_) => {
                            if stop.load(Ordering::SeqCst) {
                                break;
                            }
                            thread::sleep(Duration::from_millis(100));
                        }
                    }
                }
            })?;
        Ok(Server {
            port,
            stopping,
            accept: Some(accept),
        })
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    /// Returns once the accept thread has ended and the port is free, within [STOP_WAIT]; connections in flight
    /// run to their end. Only when no wake connection gets through in that time does it return with the thread
    /// still waiting, holding the port until its next connection: it never hangs.
    pub fn stop(mut self) {
        self.halt();
    }

    fn halt(&mut self) {
        let Some(accept) = self.accept.take() else {
            return;
        };
        self.stopping.store(true, Ordering::SeqCst);
        // Wake the blocking accept with a loopback connection, retried until the thread has ended or the wait is up.
        let wakes = [
            SocketAddr::from((Ipv4Addr::LOCALHOST, self.port)),
            SocketAddr::from((Ipv6Addr::LOCALHOST, self.port)),
        ];
        let until = Instant::now() + STOP_WAIT;
        while !accept.is_finished() {
            let left = until.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return;
            }
            let tried = Duration::from_millis(200).min(left);
            let woke = wakes
                .iter()
                .any(|a| TcpStream::connect_timeout(a, tried).is_ok());
            thread::sleep(Duration::from_millis(if woke { 5 } else { 20 }).min(left));
        }
        let _ = accept.join();
    }
}

impl Drop for Server {
    fn drop(&mut self) {
        self.halt();
    }
}

/// One listener on `[::]:port` taking IPv4 too (Windows defaults to IPv6 only); `0.0.0.0:port` without IPv6.
fn listen(port: u16) -> io::Result<TcpListener> {
    use socket2::{Domain, Protocol, Socket, Type};
    let v6 = Socket::new(Domain::IPV6, Type::STREAM, Some(Protocol::TCP))
        .and_then(|s| s.set_only_v6(false).map(|()| s));
    let (s, at) = match v6 {
        Ok(s) => (s, SocketAddr::from((Ipv6Addr::UNSPECIFIED, port))),
        Err(_) => (
            Socket::new(Domain::IPV4, Type::STREAM, Some(Protocol::TCP))?,
            SocketAddr::from((Ipv4Addr::UNSPECIFIED, port)),
        ),
    };
    #[cfg(windows)]
    exclusive(&s)?;
    s.bind(&at.into())?;
    s.listen(128)?;
    Ok(s.into())
}

/// Windows lets a socket bind a port another holds (a wildcard or one family of it) unless it asks for the port to
/// itself: without this the PC would share [PORT] with whatever holds it, and never move to a free one.
#[cfg(windows)]
fn exclusive(s: &socket2::Socket) -> io::Result<()> {
    use std::os::windows::io::AsRawSocket;
    use windows_sys::Win32::Networking::WinSock::{
        SO_EXCLUSIVEADDRUSE, SOCKET, SOL_SOCKET, setsockopt,
    };
    let on: i32 = 1;
    // SAFETY: a live socket handle, and a pointer to an i32 that outlives the call, with its length.
    let r = unsafe {
        setsockopt(
            s.as_raw_socket() as SOCKET,
            SOL_SOCKET,
            SO_EXCLUSIVEADDRUSE,
            (&raw const on).cast(),
            size_of::<i32>() as i32,
        )
    };
    if r == 0 {
        Ok(())
    } else {
        Err(io::Error::last_os_error())
    }
}

/// What the PC's pairing screen shows (`pair.md`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum PairState {
    Closed,
    Waiting,
    Asking {
        from: String,
    },
    WrongCode,
    TooManyTries,
    Paired {
        device: String,
        name: String,
    },
    /// [from] signed the PC in to [account] (`Handoff.kt:484`).
    SignedIn {
        account: String,
        from: String,
    },
}

/// The PC's side of a link: its id and pairings in the `prefs` table (store [PREFS_STORE], Android's keys and typed
/// text: `me`, `k:<device>`, `n:<device>`), its code while pairing is open.
pub struct PcLocal {
    db: Arc<Mutex<Db>>,
    name: String,
    device: String,
    clock: Clock,
    codes: PairingCode,
    state: Mutex<PairState>,
    accounts: Option<Arc<Accounts>>,
    /// The whole transfer's deadline when Bring is taken; `None`: refused as before.
    bring: Option<Duration>,
    bring_in: Mutex<Option<BringIn>>,
}

impl PcLocal {
    pub fn open(db: Arc<Mutex<Db>>, pc_name: &str) -> Result<PcLocal, DbError> {
        PcLocal::with(db, pc_name, system_clock(), PairingCode::new())
    }

    pub fn with(
        db: Arc<Mutex<Db>>,
        pc_name: &str,
        clock: Clock,
        codes: PairingCode,
    ) -> Result<PcLocal, DbError> {
        let device = {
            let db = db.lock().unwrap_or_else(PoisonError::into_inner);
            match read_pref(db.conn(), "me")?.and_then(|v| v.strip_prefix("s:").map(str::to_owned))
            {
                Some(id) => id,
                None => {
                    let id = new_uuid();
                    write_pref(db.conn(), "me", &format!("s:{id}"), clock())?;
                    id
                }
            }
        };
        Ok(PcLocal {
            db,
            name: pc_name.into(),
            device,
            clock,
            codes,
            state: Mutex::new(PairState::Closed),
            accounts: None,
            bring: None,
            bring_in: Mutex::new(None),
        })
    }

    /// Takes sign-ins into [accounts]; without them a sign-in is refused as before.
    pub fn with_accounts(mut self, accounts: Arc<Accounts>) -> PcLocal {
        self.accounts = Some(accounts);
        self
    }

    /// Takes "Bring your Prism", each transfer cut after [transfer] ([bring::TRANSFER] in the app).
    pub fn with_bring(mut self, transfer: Duration) -> PcLocal {
        self.bring = Some(transfer);
        self
    }

    /// The bring coming in, or the last one.
    pub fn bring_state(&self) -> Option<BringIn> {
        self.bring_in().clone()
    }

    fn bring_in(&self) -> std::sync::MutexGuard<'_, Option<BringIn>> {
        self.bring_in.lock().unwrap_or_else(PoisonError::into_inner)
    }

    fn set_state(&self, s: PairState) {
        *self.state.lock().unwrap_or_else(PoisonError::into_inner) = s;
    }

    /// Opens pairing: a fresh code, shown on the PC.
    pub fn open_pairing(&self) -> String {
        let code = self.codes.open();
        self.set_state(PairState::Waiting);
        code
    }

    pub fn close_pairing(&self) {
        self.codes.close();
        self.set_state(PairState::Closed);
    }

    pub fn code(&self) -> Option<String> {
        self.codes.value()
    }

    pub fn pair_state(&self) -> PairState {
        self.state
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// (device, name), sorted by lowercased name.
    pub fn paired_devices(&self) -> Result<Vec<(String, String)>, DbError> {
        let db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        let mut q = db.conn().prepare(
            "SELECT substr(k.key, 3), n.value FROM prefs k
             LEFT JOIN prefs n ON n.store = k.store AND n.key = 'n:' || substr(k.key, 3)
             WHERE k.store = ?1 AND substr(k.key, 1, 2) = 'k:'",
        )?;
        let mut rows = q
            .query_map([PREFS_STORE], |r| {
                let name: Option<String> = r.get(1)?;
                let name = name
                    .as_deref()
                    .and_then(|n| n.strip_prefix("s:"))
                    .unwrap_or(reason::ANOTHER_DEVICE)
                    .to_string();
                Ok((r.get::<_, String>(0)?, name))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        rows.sort_by_key(|(_, name)| name.to_lowercase());
        Ok(rows)
    }

    /// Deletes the pairing; no tombstone: the store never syncs.
    pub fn forget(&self, device: &str) -> Result<(), DbError> {
        let db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        db.conn().execute(
            "DELETE FROM prefs WHERE store = ?1 AND key IN (?2, ?3)",
            params![PREFS_STORE, format!("k:{device}"), format!("n:{device}")],
        )?;
        Ok(())
    }
}

impl Local for PcLocal {
    fn name(&self) -> String {
        self.name.clone()
    }

    fn device(&self) -> String {
        self.device.clone()
    }

    fn is_tv(&self) -> bool {
        true
    }

    fn secret_for(&self, device: &str) -> Option<[u8; 32]> {
        let db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        let value = read_pref(db.conn(), &format!("k:{device}")).ok()??;
        unhex32(value.strip_prefix("s:")?)
    }

    fn save_pairing(&self, device: &str, name: &str, key: &[u8; 32]) -> bool {
        let mut db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
        let now = (self.clock)();
        let saved = db
            .conn_mut()
            .transaction()
            .map_err(DbError::from)
            .and_then(|tx| {
                write_pref(&tx, &format!("k:{device}"), &format!("s:{}", hex(key)), now)?;
                write_pref(&tx, &format!("n:{device}"), &format!("s:{name}"), now)?;
                Ok(tx.commit()?)
            });
        drop(db);
        if saved.is_err() {
            // D-033: back to waiting, with a new code for the next try.
            self.open_pairing();
            return false;
        }
        self.set_state(PairState::Paired {
            device: device.into(),
            name: name.into(),
        });
        true
    }

    fn takes_pairing(&self) -> bool {
        self.code().is_some()
    }

    fn pairing_code(&self, _from: &str) -> Option<String> {
        self.code()
    }

    fn pairing_ended(&self, code: &str, matched: bool) -> bool {
        self.codes.ended(code, matched)
    }

    fn pair_event(&self, e: PairEvent) {
        self.set_state(match e {
            PairEvent::Asking { from } => PairState::Asking { from },
            PairEvent::TooManyTries { .. } => PairState::TooManyTries,
            PairEvent::WrongCode { .. } => PairState::WrongCode,
        });
    }

    fn sign_in(
        &self,
        values: &BTreeMap<String, String>,
        account: &str,
        from: &str,
    ) -> Option<String> {
        let Some(accounts) = &self.accounts else {
            return Some(reason::LATEST.into());
        };
        match accounts.sign_in(values, from) {
            Err(SignInError::NoCookie) => Some(reason::not_a_tv(&self.name())),
            Err(SignInError::Secret(_)) => Some(reason::COULDNT_SAVE_SIGN_IN.into()),
            Ok(_) => {
                self.set_state(PairState::SignedIn {
                    account: account.into(),
                    from: from.into(),
                });
                None
            }
        }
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
        let Some(transfer) = self.bring else {
            let _ = link.send(&Msg::Denied {
                reason: reason::LATEST.into(),
                unpaired: false,
            });
            return;
        };
        let begin = Begin {
            size,
            sha256: sha256.into(),
            chunks,
        };
        bring::receive(link, begin, self, from, from_tv, transfer);
    }
}

impl BringLocal for PcLocal {
    fn starting(&self, from: &str, size: i64) -> Option<String> {
        let mut state = self.bring_in();
        if let Some(now) = state.as_ref().filter(|s| !s.done && !s.failed) {
            return Some(reason::bring_busy(&now.from));
        }
        *state = Some(BringIn {
            from: from.into(),
            got: 0,
            total: size,
            done: false,
            failed: false,
            merged: None,
        });
        None
    }

    fn progress(&self, from: &str, got: i64, total: i64) {
        *self.bring_in() = Some(BringIn {
            from: from.into(),
            got,
            total,
            done: false,
            failed: false,
            merged: None,
        });
    }

    fn arrived(&self, bundle: &[u8], _from: &str) -> Option<String> {
        let Ok(content) = bundle::read_bring(bundle) else {
            return Some(reason::BRING_FAILED.into());
        };
        let merged = {
            let mut db = self.db.lock().unwrap_or_else(PoisonError::into_inner);
            merge::merge(&mut db, &content, (self.clock)() as i64)
        };
        let Ok(m) = merged else {
            return Some(reason::BRING_FAILED.into());
        };
        if let Some(s) = self.bring_in().as_mut() {
            s.merged = Some(m);
        }
        None
    }

    fn ended(&self, from: &str, ok: bool) {
        let mut state = self.bring_in();
        let (got, total, merged) = state
            .as_ref()
            .map_or((0, 0, None), |s| (s.got, s.total, s.merged));
        *state = Some(BringIn {
            from: from.into(),
            got,
            total,
            done: ok,
            failed: !ok,
            merged,
        });
    }
}

fn read_pref(conn: &rusqlite::Connection, key: &str) -> Result<Option<String>, DbError> {
    Ok(conn
        .query_row(
            "SELECT value FROM prefs WHERE store = ?1 AND key = ?2",
            params![PREFS_STORE, key],
            |r| r.get(0),
        )
        .optional()?)
}

fn write_pref(
    conn: &rusqlite::Connection,
    key: &str,
    value: &str,
    now: u64,
) -> Result<(), DbError> {
    conn.execute(
        "INSERT INTO prefs (store, key, value, changed_at, deleted) VALUES (?1, ?2, ?3, ?4, 0)
         ON CONFLICT (store, key) DO UPDATE SET value = excluded.value, changed_at = excluded.changed_at, deleted = 0",
        params![PREFS_STORE, key, value, now as i64],
    )?;
    Ok(())
}

/// A random UUID v4, lowercase 8-4-4-4-12.
fn new_uuid() -> String {
    let mut b = random16();
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    let h = hex(&b);
    format!(
        "{}-{}-{}-{}-{}",
        &h[..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..]
    )
}

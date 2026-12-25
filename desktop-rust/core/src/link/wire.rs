//! The link's wire, a port of the phone's `HandoffProtocol.kt` (`HMsg`, `HWire`, `HLink`): one JSON message per line,
//! told apart by `"t"`. Once a channel is set every line is sealed: `e:` and the sealed message in Base64.

use crate::link::crypto::{SealedChannel, VERSION};
use base64::Engine;
use base64::engine::{DecodePaddingMode, GeneralPurpose, GeneralPurposeConfig};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::cell::Cell;
use std::collections::BTreeMap;
use std::io::{self, BufRead, BufReader, Write};
use std::net::{IpAddr, Shutdown, TcpStream};
use std::sync::{Arc, Condvar, Mutex, PoisonError};
use std::time::{Duration, Instant};

/// The handshake's lines (keys, numbers, names) are well under this.
pub const PLAIN_MAX_LINE: usize = 16 * 1024;
/// Sealed lines carry whole queues and Bring chunks.
pub const SEALED_MAX_LINE: usize = 4 * 1024 * 1024;

/// Kotlin's `java.util.Base64`: standard alphabet, written with padding, read with or without.
pub const BASE64: GeneralPurpose = GeneralPurpose::new(
    &base64::alphabet::STANDARD,
    GeneralPurposeConfig::new().with_decode_padding_mode(DecodePaddingMode::Indifferent),
);

fn version() -> i32 {
    VERSION
}

/// The messages the PC takes part in (`HMsg`), fields named as on the phone.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "t", rename_all = "snake_case")]
pub enum Msg {
    Hello {
        name: String,
        device: String,
        #[serde(default = "version")]
        version: i32,
        #[serde(default)]
        key: String,
        #[serde(default)]
        nonce: String,
        #[serde(default)]
        tv: bool,
    },
    /// The receiving side's answer: who it is, its own fresh key and number.
    Challenge {
        name: String,
        device: String,
        nonce: String,
        #[serde(default)]
        key: String,
        #[serde(default)]
        tv: bool,
    },
    /// The caller's proof that it holds the pairing's key, for this connection.
    Auth {
        mac: String,
    },
    /// The receiving side's proof back.
    AuthOk {
        mac: String,
    },
    PairRequest,
    /// The receiving side is showing a code: type it on the caller.
    EnterCode,
    /// One round of confirming the code: a commitment to a fresh number and one of the code's bits.
    Commit {
        c: String,
    },
    /// The number behind the last commitment.
    Reveal {
        n: String,
    },
    Paired,
    Ok,
    Denied {
        reason: String,
        #[serde(default)]
        unpaired: bool,
    },
    /// The phone's YouTube Music sign-in.
    SignIn {
        values: BTreeMap<String, String>,
        account: String,
    },
    /// Bring: [size] bytes in [chunks] chunks, whose SHA-256 is [sha256].
    BringBegin {
        size: i64,
        sha256: String,
        chunks: i32,
    },
    /// Chunk [n] (from 0), in Base64.
    BringChunk {
        n: i32,
        data: String,
    },
    BringGot {
        n: i32,
    },
    BringEnd,
    /// Receive-only from here on: the PC answers them `Denied`, so their payloads are not read.
    Move {
        snapshot: Value,
    },
    Pull,
    Remote {
        key: Value,
        #[serde(default)]
        value: i64,
    },
    Now,
    Add {
        songs: Value,
        next: bool,
    },
    Look {
        code: String,
    },
    FollowStart {
        state: Value,
    },
}

/// The message as JSON, except a sign-in's values (the YouTube cookie): only their keys show.
impl std::fmt::Debug for Msg {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Msg::SignIn { values, account } => f
                .debug_struct("SignIn")
                .field(
                    "values",
                    &values
                        .keys()
                        .map(|k| (k, "<redacted>"))
                        .collect::<BTreeMap<_, _>>(),
                )
                .field("account", account)
                .finish(),
            other => f.write_str(&encode(other)),
        }
    }
}

/// The message on [line]; `None` for one the phone wouldn't read either.
pub fn decode(line: &str) -> Option<Msg> {
    serde_json::from_str(line).ok()
}

pub fn encode(m: &Msg) -> String {
    serde_json::to_string(m).expect("a message is always JSON")
}

/// One connection: [send] and [read] one message per line.
pub struct Link {
    reader: BufReader<TcpStream>,
    writer: TcpStream,
    channel: Option<SealedChannel>,
    /// The read timeout asked for ([Link::set_timeout]), kept to cap it by the deadline.
    timeout: Cell<Option<Duration>>,
    watch: Option<Arc<Watch>>,
}

/// A link's deadline, watched by its one helper thread.
struct Watch {
    state: Mutex<Deadline>,
    wake: Condvar,
}

struct Deadline {
    at: Option<Instant>,
    /// The link is gone: the helper thread ends.
    dropped: bool,
}

impl Link {
    pub fn new(stream: TcpStream) -> io::Result<Link> {
        Ok(Link {
            writer: stream.try_clone()?,
            reader: BufReader::new(stream),
            channel: None,
            timeout: Cell::new(None),
            watch: None,
        })
    }

    /// The other end's address, an IPv4-mapped IPv6 one as IPv4.
    pub fn peer_ip(&self) -> Option<IpAddr> {
        self.writer.peer_addr().ok().map(|a| a.ip().to_canonical())
    }

    /// Each read waits at most [d] (`HLink.timeout`).
    pub fn set_timeout(&self, d: Duration) -> io::Result<()> {
        self.reader.get_ref().set_read_timeout(Some(d))?;
        self.timeout.set(Some(d));
        Ok(())
    }

    /// Shuts the connection down [d] from now, whatever it is doing (a read trickled a byte at a time never times out
    /// on its own). Replaces the last deadline; `None` cancels it (`HLink.deadline`).
    pub fn deadline(&mut self, d: Option<Duration>) {
        let at = d.map(|d| Instant::now() + d);
        if let Some(w) = &self.watch {
            w.state.lock().unwrap_or_else(PoisonError::into_inner).at = at;
            w.wake.notify_one();
            return;
        }
        if at.is_none() {
            return;
        }
        let Ok(stream) = self.writer.try_clone() else {
            // No handle for the helper: end the connection now rather than leave it without its deadline.
            let _ = self.writer.shutdown(Shutdown::Both);
            return;
        };
        let w = Arc::new(Watch {
            state: Mutex::new(Deadline { at, dropped: false }),
            wake: Condvar::new(),
        });
        let w2 = w.clone();
        if std::thread::Builder::new()
            .spawn(move || watch(&w2, &stream))
            .is_err()
        {
            // No thread for the helper: end the connection now, as above.
            let _ = self.writer.shutdown(Shutdown::Both);
            return;
        }
        self.watch = Some(w);
    }

    /// From now on every line both ways is sealed, and lines may be up to [SEALED_MAX_LINE].
    pub fn set_channel(&mut self, channel: SealedChannel) {
        self.channel = Some(channel);
    }

    pub fn send(&mut self, m: &Msg) -> io::Result<()> {
        let text = encode(m);
        let mut line = match &mut self.channel {
            Some(ch) => format!("e:{}", BASE64.encode(ch.seal(text.as_bytes()))),
            None => text,
        };
        line.push('\n');
        self.writer.write_all(line.as_bytes())?;
        self.writer.flush()
    }

    /// The next message; `None` once the connection is over: closed, timed out, a line too long, one that isn't a
    /// message, or (once sealed) one that isn't sealed or doesn't open.
    pub fn read(&mut self) -> Option<Msg> {
        loop {
            let line = self.read_line()?;
            if line.trim().is_empty() {
                continue;
            }
            let Some(ch) = &mut self.channel else {
                return decode(&line);
            };
            let sealed = BASE64.decode(line.strip_prefix("e:")?).ok()?;
            return decode(&String::from_utf8_lossy(&ch.open(&sealed)?));
        }
    }

    /// One line without its `\n`; `None` at the end, on an error, or past the line limit.
    fn read_line(&mut self) -> Option<String> {
        let max = if self.channel.is_some() {
            SEALED_MAX_LINE
        } else {
            PLAIN_MAX_LINE
        };
        let mut buf = Vec::new();
        loop {
            self.cap_timeout()?;
            let got = self.reader.fill_buf().ok()?;
            if got.is_empty() {
                return (!buf.is_empty()).then(|| String::from_utf8_lossy(&buf).into_owned());
            }
            let (part, end) = match got.iter().position(|&b| b == b'\n') {
                Some(i) => (&got[..i], Some(i + 1)),
                None => (got, None),
            };
            buf.extend_from_slice(part);
            let used = end.unwrap_or(part.len());
            self.reader.consume(used);
            if buf.len() > max {
                return None;
            }
            if end.is_some() {
                return Some(String::from_utf8_lossy(&buf).into_owned());
            }
        }
    }
}

impl Link {
    /// Caps the next read's wait by the deadline: on Windows, shutting a socket down does not wake a read already
    /// waiting on it. `None` once the deadline has passed.
    fn cap_timeout(&mut self) -> Option<()> {
        let Some(w) = &self.watch else {
            return Some(());
        };
        let at = w.state.lock().unwrap_or_else(PoisonError::into_inner).at;
        let wait = match at {
            Some(at) => {
                let left = at
                    .checked_duration_since(Instant::now())
                    .filter(|d| !d.is_zero())?;
                Some(self.timeout.get().map_or(left, |t| t.min(left)))
            }
            None => self.timeout.get(),
        };
        self.reader.get_ref().set_read_timeout(wait).ok()
    }
}

impl Drop for Link {
    fn drop(&mut self) {
        if let Some(w) = &self.watch {
            w.state
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .dropped = true;
            w.wake.notify_one();
        }
    }
}

/// The helper thread: shuts [stream] down once the deadline passes; ends when the link is dropped.
fn watch(w: &Watch, stream: &TcpStream) {
    let mut s = w.state.lock().unwrap_or_else(PoisonError::into_inner);
    loop {
        if s.dropped {
            return;
        }
        s = match s.at {
            None => w.wake.wait(s).unwrap_or_else(PoisonError::into_inner),
            Some(at) => {
                let now = Instant::now();
                if now >= at {
                    let _ = stream.shutdown(Shutdown::Both);
                    return;
                }
                w.wake
                    .wait_timeout(s, at - now)
                    .unwrap_or_else(PoisonError::into_inner)
                    .0
            }
        };
    }
}

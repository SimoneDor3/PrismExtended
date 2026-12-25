//! "Bring your Prism" over a link, a port of the phone's `BringTransfer`: once both sides proved the pairing, every
//! line sealed, the phone sends Begin (size, SHA-256, how many chunks), numbered chunks of at most [CHUNK] bytes each
//! answered by the PC, then End. The PC holds the chunks in memory, checks the size and the hash, and only then merges
//! it in ([BringLocal::arrived]); anything else (a line that doesn't open, a chunk out of turn, too much, a dropped
//! connection) ends it with nothing changed.

use crate::link::peer::{CallResult, reason, same};
use crate::link::wire::{BASE64, Link, Msg};
use crate::sync::merge::BringMerged;
use base64::Engine;
use sha2::{Digest, Sha256};
use std::time::Duration;

/// One chunk's bytes: about 350 KB in Base64, well under the sealed line's limit.
pub const CHUNK: usize = 256 * 1024;
/// The most the PC takes.
pub const MAX_BYTES: i64 = 64 * 1024 * 1024;
/// The whole transfer, slow Wi-Fi and the merge included.
pub const TRANSFER: Duration = Duration::from_secs(15 * 60);
/// The caller's wait for the answer after `bring_end`: the receiver merges before it answers.
pub const MERGE_WAIT: Duration = Duration::from_secs(120);

pub fn chunks_for(size: i64) -> i64 {
    (size + CHUNK as i64 - 1) / CHUNK as i64
}

/// Lowercase hex.
pub fn sha256_hex(bytes: &[u8]) -> String {
    hex(&Sha256::digest(bytes))
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// What `bring_begin` announced.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Begin {
    pub size: i64,
    pub sha256: String,
    pub chunks: i32,
}

/// A phone's Prism coming in ([from]: its name), or just in ([done]) or not ([failed]: nothing here changed).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct BringIn {
    pub from: String,
    pub got: i64,
    pub total: i64,
    pub done: bool,
    pub failed: bool,
    pub merged: Option<BringMerged>,
}

/// The receiving side's hooks (the TV's `bringStarting`, `bringProgress`, `bringArrived`, `bringEnded`).
pub trait BringLocal: Send + Sync {
    /// `None` to take [size] bytes from [from], else why not.
    fn starting(&self, from: &str, size: i64) -> Option<String>;
    fn progress(&self, from: &str, got: i64, total: i64);
    /// The whole, checked bundle: `None` once merged, else why not.
    fn arrived(&self, bundle: &[u8], from: &str) -> Option<String>;
    /// Once for every bring that was taken.
    fn ended(&self, from: &str, ok: bool);
}

/// What [receive] did.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Received {
    Merged,
    /// Exactly what was sent.
    Denied {
        reason: String,
    },
    /// The link ended with no answer.
    Ended,
}

/// Calls [BringLocal::ended] once on every way out, a panic included (not ok then).
struct Ending<'a> {
    local: &'a dyn BringLocal,
    from: &'a str,
    ok: bool,
}

impl Drop for Ending<'_> {
    fn drop(&mut self) {
        self.local.ended(self.from, self.ok);
    }
}

fn deny(link: &mut Link, reason: &str) -> Received {
    let _ = link.send(&Msg::Denied {
        reason: reason.into(),
        unpaired: false,
    });
    Received::Denied {
        reason: reason.into(),
    }
}

/// The receiving side of [begin], from [from] ([from_tv]: the caller said it is a TV, which never brings its Prism).
/// Nothing reaches [BringLocal::arrived] but whole, checked bundles.
pub fn receive(
    link: &mut Link,
    begin: Begin,
    local: &dyn BringLocal,
    from: &str,
    from_tv: bool,
    transfer: Duration,
) -> Received {
    if from_tv {
        return deny(link, reason::BRING_FROM_A_PHONE);
    }
    if begin.size > MAX_BYTES {
        return deny(link, reason::BRING_TOO_BIG);
    }
    let hash_ok = begin.sha256.len() == 64 && begin.sha256.bytes().all(|b| b.is_ascii_hexdigit());
    if begin.size <= 0 || begin.chunks as i64 != chunks_for(begin.size) || !hash_ok {
        return deny(link, reason::LATEST);
    }
    if let Some(why) = local.starting(from, begin.size) {
        return deny(link, &why);
    }
    let mut ending = Ending {
        local,
        from,
        ok: false,
    };
    link.deadline(Some(transfer));
    let _ = link.send(&Msg::Ok);
    let mut buffer = Vec::new();
    let mut digest = Sha256::new();
    let mut got: i64 = 0;
    for n in 0..begin.chunks {
        // A dropped connection, a line that doesn't open, anything out of turn: the end of it, nothing kept.
        let Some(Msg::BringChunk { n: m, data }) = link.read() else {
            return Received::Ended;
        };
        if m != n {
            return Received::Ended;
        }
        let Ok(bytes) = BASE64.decode(data) else {
            return Received::Ended;
        };
        if bytes.len() > CHUNK || got + bytes.len() as i64 > begin.size {
            return deny(link, reason::BRING_TOO_BIG);
        }
        buffer.extend_from_slice(&bytes);
        digest.update(&bytes);
        got += bytes.len() as i64;
        local.progress(from, got, begin.size);
        if link.send(&Msg::BringGot { n }).is_err() {
            return Received::Ended;
        }
    }
    if link.read() != Some(Msg::BringEnd) {
        return Received::Ended;
    }
    let sum = hex(&digest.finalize());
    if got != begin.size || !same(sum.as_bytes(), begin.sha256.to_lowercase().as_bytes()) {
        return deny(link, reason::BRING_DIDNT_CHECK_OUT);
    }
    if let Some(why) = local.arrived(&buffer, from) {
        return deny(link, &why);
    }
    let _ = link.send(&Msg::Ok);
    ending.ok = true;
    Received::Merged
}

/// The calling side, once the link is sealed: [bundle], whose SHA-256 is [sha256], to [them].
pub fn send(
    link: &mut Link,
    bundle: &[u8],
    sha256: &str,
    them: &str,
    transfer: Duration,
) -> CallResult {
    let failed = || CallResult::Failed {
        reason: reason::BRING_FAILED.into(),
    };
    link.deadline(Some(transfer));
    let size = bundle.len() as i64;
    let begin = Msg::BringBegin {
        size,
        sha256: sha256.into(),
        chunks: chunks_for(size) as i32,
    };
    if link.send(&begin).is_err() {
        return failed();
    }
    match link.read() {
        Some(Msg::Ok) => {}
        Some(Msg::Denied { reason, .. }) => return CallResult::Failed { reason },
        None => return failed(),
        Some(_) => {
            return CallResult::Failed {
                reason: reason::didnt_answer(them),
            };
        }
    }
    for (n, part) in bundle.chunks(CHUNK).enumerate() {
        let n = n as i32;
        let chunk = Msg::BringChunk {
            n,
            data: BASE64.encode(part),
        };
        if link.send(&chunk).is_err() {
            return failed();
        }
        match link.read() {
            Some(Msg::BringGot { n: m }) if m == n => {}
            Some(Msg::Denied { reason, .. }) => return CallResult::Failed { reason },
            _ => return failed(),
        }
    }
    if link.send(&Msg::BringEnd).is_err() {
        return failed();
    }
    // The receiver checks it and merges it in before it answers.
    let _ = link.set_timeout(MERGE_WAIT);
    match link.read() {
        Some(Msg::Ok) => CallResult::Done { peer: None },
        Some(Msg::Denied { reason, .. }) => CallResult::Failed { reason },
        _ => failed(),
    }
}

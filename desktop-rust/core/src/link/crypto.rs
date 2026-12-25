//! The link's crypto, a port of the phone's `connect/LinkCrypto.kt` and `HandoffPeer.transcript`, byte for byte:
//! X25519, HKDF-SHA256, the proofs, the Passkey rounds and the sealed channel (AES-GCM, a counter for its nonce).

use aes_gcm::aead::Aead;
use aes_gcm::{Aes256Gcm, KeyInit, Nonce};
use hmac::{Hmac, Mac};
use sha2::Sha256;

/// The link's version, in the transcript and the hello (`Handoff.VERSION`).
pub const VERSION: i32 = 2;

/// X25519 (RFC 7748) of [scalar] and the point [u].
pub fn x25519(scalar: &[u8; 32], u: &[u8; 32]) -> [u8; 32] {
    x25519_dalek::x25519(*scalar, *u)
}

pub fn public_key(private_key: &[u8; 32]) -> [u8; 32] {
    x25519_dalek::x25519(*private_key, x25519_dalek::X25519_BASEPOINT_BYTES)
}

/// The shared secret with the other side's [public_key]; `None` for a key that would make it all zeros.
pub fn shared(private_key: &[u8; 32], public_key: &[u8; 32]) -> Option<[u8; 32]> {
    let s = x25519(private_key, public_key);
    (s != [0u8; 32]).then_some(s)
}

pub fn new_private_key() -> [u8; 32] {
    let mut k = [0u8; 32];
    getrandom::getrandom(&mut k).expect("the system's random numbers");
    k
}

fn hmac(key: &[u8], parts: &[&[u8]]) -> [u8; 32] {
    let mut m = <Hmac<Sha256> as Mac>::new_from_slice(key).expect("HMAC takes any key length");
    for p in parts {
        m.update(p);
    }
    m.finalize().into_bytes().into()
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// HKDF with SHA-256 (RFC 5869): [length] bytes of key from [ikm]. An empty [salt] means 32 zero bytes.
pub fn hkdf(ikm: &[u8], salt: &[u8], info: &str, length: usize) -> Vec<u8> {
    let prk = hmac(if salt.is_empty() { &[0u8; 32] } else { salt }, &[ikm]);
    let mut out = Vec::with_capacity(length + 32);
    let mut t: Vec<u8> = Vec::new();
    let mut i: u8 = 1;
    while out.len() < length {
        t = hmac(&prk, &[&t, info.as_bytes(), &[i]]).to_vec();
        out.extend_from_slice(&t);
        i = i.wrapping_add(1);
    }
    out.truncate(length);
    out
}

/// The pairing's key, from the key agreement and everything both sides said ([transcript]).
pub fn pairing_key(shared: &[u8], transcript: &str) -> [u8; 32] {
    hkdf(
        shared,
        b"prism-pair",
        &format!("prism-pair|{transcript}"),
        32,
    )
    .try_into()
    .expect("32 bytes")
}

/// One connection's two keys (caller to receiver, receiver to caller), from its key agreement and the pairing key.
pub fn session_keys(shared: &[u8], pairing_key: &[u8], transcript: &str) -> ([u8; 32], [u8; 32]) {
    assert!(pairing_key.len() == 32, "a pairing key is 32 bytes");
    let k = hkdf(
        shared,
        pairing_key,
        &format!("prism-session|{transcript}"),
        64,
    );
    (
        k[..32].try_into().expect("32 bytes"),
        k[32..].try_into().expect("32 bytes"),
    )
}

/// Proof of holding [pairing_key] in this connection ([side] "c" for the caller, "s" for the receiver), in hex.
pub fn proof(pairing_key: &[u8], side: &str, transcript: &str) -> String {
    assert!(pairing_key.len() == 32, "a pairing key is 32 bytes");
    hex(&hmac(
        pairing_key,
        &[format!("prism-auth|{side}|{transcript}").as_bytes()],
    ))
}

/// Everything both sides said in a handshake, which every key and proof is bound to.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Transcript {
    pub caller_device: String,
    pub receiver_device: String,
    pub caller_key: String,
    pub receiver_key: String,
    pub caller_nonce: String,
    pub receiver_nonce: String,
    pub caller_tv: bool,
    pub receiver_tv: bool,
}

impl Transcript {
    pub fn text(&self) -> String {
        format!(
            "v{VERSION}|{}|{}|{}|{}|{}|{}|{}{}",
            self.caller_device,
            self.receiver_device,
            self.caller_key,
            self.receiver_key,
            self.caller_nonce,
            self.receiver_nonce,
            u8::from(self.caller_tv),
            u8::from(self.receiver_tv),
        )
    }
}

/// Pairing by code (Bluetooth's passkey entry): the code's twenty bits confirmed one by one, each side committing to
/// a fresh random number and the bit before either reveals. [side] is "c" for the caller, "s" for the receiver.
pub mod passkey {
    use super::{hex, hmac};

    pub const ROUNDS: u32 = 20;

    /// Bit [round] of [code] (a code that isn't a number counts as 0, as on the phone).
    pub fn bit(code: &str, round: u32) -> u8 {
        ((code.parse::<i32>().unwrap_or(0) >> (round & 31)) & 1) as u8
    }

    pub fn commit(nonce: &[u8], side: &str, own: &[u8], other: &[u8], bit: u8) -> String {
        hex(&hmac(nonce, &[side.as_bytes(), b"|", own, other, &[bit]]))
    }

    /// Whether [revealed] opens the other side's [commitment] with [bit] (the bit of the code this side holds).
    pub fn opens(
        commitment: &str,
        revealed: &[u8],
        side: &str,
        theirs: &[u8],
        mine: &[u8],
        bit: u8,
    ) -> bool {
        let want = commit(revealed, side, theirs, mine, bit);
        let (a, b) = (want.as_bytes(), commitment.as_bytes());
        a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
    }
}

/// One connection's sealing: each message AES-GCM under this direction's key, its nonce the message's number. The
/// receiving side expects the numbers in order, so a message played again, dropped or swapped fails to open.
pub struct SealedChannel {
    send: Aes256Gcm,
    receive: Aes256Gcm,
    sent: u64,
    received: u64,
}

impl SealedChannel {
    pub fn new(send_key: [u8; 32], receive_key: [u8; 32]) -> Self {
        Self {
            send: Aes256Gcm::new(&send_key.into()),
            receive: Aes256Gcm::new(&receive_key.into()),
            sent: 0,
            received: 0,
        }
    }

    pub fn seal(&mut self, plain: &[u8]) -> Vec<u8> {
        let sealed = self
            .send
            .encrypt(&nonce(self.sent), plain)
            .expect("AES-GCM seals any message this size");
        self.sent += 1;
        sealed
    }

    /// The message, or `None` if it doesn't open (altered, replayed, out of order, or not for this key).
    pub fn open(&mut self, sealed: &[u8]) -> Option<Vec<u8>> {
        let plain = self.receive.decrypt(&nonce(self.received), sealed).ok()?;
        self.received += 1;
        Some(plain)
    }
}

/// The counter, big-endian, in bytes 4 to 11 of the 12-byte nonce.
fn nonce(counter: u64) -> Nonce<aes_gcm::aead::consts::U12> {
    let mut iv = [0u8; 12];
    iv[4..].copy_from_slice(&counter.to_be_bytes());
    iv.into()
}

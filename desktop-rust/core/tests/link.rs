//! Prism Connect on the PC (plan S0.5, F-009 AC-001, protocol part): the link's crypto, its wire and its mDNS
//! advertisement, held byte for byte to the phone. `tests/fixtures/link/vectors.json` is written by the Android app's
//! `app/src/test/java/com/prism/music/connect/LinkVectorsTest.kt` (`./gradlew :app:testDebugUnitTest --tests
//! "*LinkVectorsTest"`), from `connect/LinkCrypto.kt`, `HandoffPeer.kt` and `HandoffProtocol.kt` as they ship.
//!
//! The interface these tests hold `prism_core::link` to:
//! - `crypto::{x25519, public_key, shared, new_private_key}`: X25519 on `&[u8; 32]`, `shared` is `None` for an all-zero
//!   secret. `crypto::hkdf(ikm, salt, info: &str, length) -> Vec<u8>` (an empty salt means 32 zero bytes).
//!   `crypto::pairing_key(shared, transcript) -> [u8; 32]`, `crypto::session_keys(shared, pairing_key, transcript) ->
//!   (to_receiver, to_caller)`, `crypto::proof(pairing_key, side: &str, transcript) -> String` (lowercase hex).
//! - `crypto::Transcript { caller_device, receiver_device, caller_key, receiver_key, caller_nonce, receiver_nonce,
//!   caller_tv, receiver_tv }` and its `text()`, the string every key and proof is bound to.
//! - `crypto::passkey::{ROUNDS, bit(code: &str, round: u32) -> u8, commit(..) -> String, opens(..) -> bool}`.
//! - `crypto::SealedChannel::new(send_key, receive_key)`, `seal(&mut self, &[u8]) -> Vec<u8>`,
//!   `open(&mut self, &[u8]) -> Option<Vec<u8>>`.
//! - `wire::Msg` (the handshake, `ok`, `denied`, `sign_in` and `bring_*` messages, fields named as in Kotlin),
//!   `wire::{decode, encode, PLAIN_MAX_LINE, SEALED_MAX_LINE}`, and `wire::Link` over a `TcpStream`:
//!   `new(stream) -> io::Result<Link>`, `set_channel(SealedChannel)`, `send(&Msg) -> io::Result<()>`,
//!   `read() -> Option<Msg>` (None once the connection is over, as Kotlin's `HLink.read`).
//! - `mdns::Advert::new(pc_name, device, port, &[Ipv4Addr])` with `service_type()`, `instance_name()`, `port()` and
//!   `txt() -> Vec<(String, String)>`.
//!
//! The rest of AC-001 (the real phone lists the PC; pairing end to end) is the manual check and S1.2.

use prism_core::link::crypto::{self, SealedChannel, Transcript, passkey};
use prism_core::link::mdns::Advert;
use prism_core::link::wire::{self, Link, Msg};
use serde_json::Value;
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, Shutdown, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::LazyLock;
use std::thread;
use std::time::Duration;

static VECTORS: LazyLock<Value> = LazyLock::new(|| {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/link/vectors.json");
    let text = std::fs::read_to_string(&p).unwrap_or_else(|e| {
        panic!(
            "{}: {e}; run the Android LinkVectorsTest to write it",
            p.display()
        )
    });
    serde_json::from_str(&text).expect("vectors.json is JSON")
});

fn v(path: &str) -> &'static Value {
    let at = path.split('.').fold(&*VECTORS, |at, k| &at[k]);
    assert!(!at.is_null(), "vectors.json has no {path}");
    at
}

fn list(path: &str) -> &'static Vec<Value> {
    v(path)
        .as_array()
        .unwrap_or_else(|| panic!("vectors.json: {path} is not a list"))
}

fn s(x: &Value) -> &str {
    x.as_str().unwrap_or_else(|| panic!("not a string: {x}"))
}

fn unhex(x: &Value) -> Vec<u8> {
    let t = s(x);
    assert!(t.len().is_multiple_of(2), "odd hex: {t}");
    (0..t.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&t[i..i + 2], 16).unwrap())
        .collect()
}

fn key(x: &Value) -> [u8; 32] {
    unhex(x).try_into().expect("32 bytes")
}

fn hex(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// The line as JSON, without what 1.9.0 added for phone/desktop sync (M6) when it says nothing: the PC doesn't write
/// those fields, and the phone reads a missing one as exactly that.
fn json(line: &str) -> Value {
    let mut v: Value =
        { serde_json::from_str(line).unwrap_or_else(|e| panic!("not JSON ({e}): {line}")) };
    if let Some(o) = v.as_object_mut() {
        o.retain(|k, x| {
            !(k == "kind" && x == "" || (k == "sync" || k == "ack") && x == &Value::Bool(false))
        });
    }
    v
}

// ------------------------------------------------------------------------------------------------ X25519, HKDF, proofs

#[test]
fn f009_ac001_x25519_matches_kotlin() {
    let cases = list("x25519.scalar_mult");
    assert!(cases.len() >= 8);
    for c in cases {
        assert_eq!(
            hex(&crypto::x25519(&key(&c["scalar"]), &key(&c["u"]))),
            s(&c["out"]),
            "{}",
            c["name"]
        );
    }
}

#[test]
fn f009_ac001_x25519_public_keys_match_kotlin() {
    for c in list("x25519.keys") {
        assert_eq!(
            hex(&crypto::public_key(&key(&c["private"]))),
            s(&c["public"])
        );
    }
}

#[test]
fn f009_ac001_x25519_shared_secrets_match_kotlin_and_all_zero_is_refused() {
    let cases = list("x25519.shared");
    assert!(cases.iter().any(|c| c["shared"].is_null()));
    for c in cases {
        let got = crypto::shared(&key(&c["private"]), &key(&c["public"]));
        match &c["shared"] {
            Value::Null => assert!(
                got.is_none(),
                "an all-zero secret must be refused: {}",
                c["public"]
            ),
            want => assert_eq!(got.map(|k: [u8; 32]| hex(&k)).as_deref(), Some(s(want))),
        }
    }
}

#[test]
fn f009_ac001_new_private_keys_are_fresh_and_agree() {
    let (a, b) = (crypto::new_private_key(), crypto::new_private_key());
    assert_ne!(a, b);
    assert_ne!(a, [0u8; 32]);
    let ab = crypto::shared(&a, &crypto::public_key(&b)).unwrap();
    let ba = crypto::shared(&b, &crypto::public_key(&a)).unwrap();
    assert_eq!(ab, ba);
}

#[test]
fn f009_ac001_hkdf_matches_kotlin_zero_salt_included() {
    let cases = list("hkdf");
    assert!(cases.iter().any(|c| s(&c["salt"]).is_empty()));
    for c in cases {
        let length = c["length"].as_u64().unwrap() as usize;
        let okm = crypto::hkdf(&unhex(&c["ikm"]), &unhex(&c["salt"]), s(&c["info"]), length);
        assert_eq!(okm.len(), length);
        assert_eq!(hex(&okm), s(&c["okm"]), "info {}", c["info"]);
    }
}

#[test]
fn f009_ac001_transcript_string_matches_kotlin() {
    for c in list("transcript") {
        let t = Transcript {
            caller_device: s(&c["caller_device"]).into(),
            receiver_device: s(&c["receiver_device"]).into(),
            caller_key: s(&c["caller_key"]).into(),
            receiver_key: s(&c["receiver_key"]).into(),
            caller_nonce: s(&c["caller_nonce"]).into(),
            receiver_nonce: s(&c["receiver_nonce"]).into(),
            caller_tv: c["caller_tv"].as_bool().unwrap(),
            receiver_tv: c["receiver_tv"].as_bool().unwrap(),
        };
        assert_eq!(t.text(), s(&c["text"]));
    }
}

#[test]
fn f009_ac001_pairing_key_matches_kotlin() {
    for c in list("pairing_key") {
        let k = crypto::pairing_key(&unhex(&c["shared"]), s(&c["transcript"]));
        assert_eq!(hex(&k), s(&c["key"]));
    }
}

#[test]
fn f009_ac001_session_keys_match_kotlin() {
    for c in list("session_keys") {
        let (to_receiver, to_caller) = crypto::session_keys(
            &unhex(&c["shared"]),
            &unhex(&c["pairing_key"]),
            s(&c["transcript"]),
        );
        assert_eq!(hex(&to_receiver), s(&c["to_receiver"]));
        assert_eq!(hex(&to_caller), s(&c["to_caller"]));
    }
}

#[test]
fn f009_ac001_proofs_match_kotlin() {
    let cases = list("proof");
    assert!(
        cases.iter().any(|c| s(&c["side"]) == "c") && cases.iter().any(|c| s(&c["side"]) == "s")
    );
    for c in cases {
        let mac = crypto::proof(
            &unhex(&c["pairing_key"]),
            s(&c["side"]),
            s(&c["transcript"]),
        );
        assert_eq!(mac, s(&c["mac"]));
    }
}

// ------------------------------------------------------------------------------------------------ Passkey

#[test]
fn f009_ac001_passkey_rounds_and_bits_match_kotlin() {
    assert_eq!(
        passkey::ROUNDS as u64,
        v("passkey.rounds").as_u64().unwrap()
    );
    assert_eq!(passkey::ROUNDS as u64, 20);
    for c in list("passkey.bits") {
        let (code, round) = (s(&c["code"]), c["round"].as_u64().unwrap() as u32);
        assert_eq!(
            u64::from(passkey::bit(code, round)),
            c["bit"].as_u64().unwrap(),
            "code {code:?} round {round}"
        );
    }
}

#[test]
fn f009_ac001_passkey_commitments_match_kotlin() {
    for c in list("passkey.commit") {
        let got = passkey::commit(
            &unhex(&c["nonce"]),
            s(&c["side"]),
            &unhex(&c["own"]),
            &unhex(&c["other"]),
            c["bit"].as_u64().unwrap() as u8,
        );
        assert_eq!(got, s(&c["commitment"]));
    }
}

#[test]
fn f009_ac001_passkey_opens_like_kotlin() {
    let cases = list("passkey.opens");
    assert!(cases.iter().any(|c| c["opens"] == true) && cases.iter().any(|c| c["opens"] == false));
    for c in cases {
        let got = passkey::opens(
            s(&c["commitment"]),
            &unhex(&c["revealed"]),
            s(&c["side"]),
            &unhex(&c["theirs"]),
            &unhex(&c["mine"]),
            c["bit"].as_u64().unwrap() as u8,
        );
        assert_eq!(got, c["opens"].as_bool().unwrap(), "{c}");
    }
}

// ------------------------------------------------------------------------------------------------ SealedChannel

#[test]
fn f009_ac001_sealed_channel_seals_like_kotlin() {
    let sealed = v("sealed");
    let mut ch = SealedChannel::new(key(&sealed["send_key"]), key(&sealed["receive_key"]));
    let messages = list("sealed.messages");
    assert!(
        messages.len() > 256,
        "the counter's second byte must turn over"
    );
    for m in messages {
        assert_eq!(
            hex(&ch.seal(&unhex(&m["plain"]))),
            s(&m["sealed"]),
            "message {}",
            m["index"]
        );
    }
}

#[test]
fn f009_ac001_sealed_channel_opens_like_kotlin_in_order_once_unaltered() {
    let sealed = v("sealed");
    // The receiving side of the same direction.
    let mut rx = SealedChannel::new(key(&sealed["receive_key"]), key(&sealed["send_key"]));
    for st in list("sealed.open_steps") {
        let got = rx.open(&unhex(&st["sealed"]));
        match &st["plain"] {
            Value::Null => assert!(got.is_none(), "{} must not open", st["what"]),
            want => assert_eq!(
                got.map(|p: Vec<u8>| hex(&p)).as_deref(),
                Some(s(want)),
                "{}",
                st["what"]
            ),
        }
    }
}

// ------------------------------------------------------------------------------------------------ Wire

#[test]
fn f009_ac001_wire_line_limits_match_kotlin() {
    assert_eq!(
        wire::PLAIN_MAX_LINE as u64,
        v("wire.plain_max_line").as_u64().unwrap()
    );
    assert_eq!(
        wire::SEALED_MAX_LINE as u64,
        v("wire.sealed_max_line").as_u64().unwrap()
    );
    assert_eq!(wire::PLAIN_MAX_LINE, 16 * 1024);
    assert_eq!(wire::SEALED_MAX_LINE, 4 * 1024 * 1024);
}

#[test]
fn f009_ac001_wire_reads_and_writes_kotlin_messages() {
    let lines = list("wire.plain");
    assert!(lines.len() >= 19);
    for line in lines {
        let line = s(line);
        let m = wire::decode(line).unwrap_or_else(|| panic!("not read: {line}"));
        // The same JSON as Kotlin's (its "t" discriminator, every field, defaults included).
        assert_eq!(json(&wire::encode(&m)), json(line), "{m:?}");
    }
}

#[test]
fn f009_ac001_wire_decodes_like_kotlin() {
    for c in list("wire.decode") {
        let line = s(&c["line"]);
        match (&c["decoded"], wire::decode(line)) {
            (Value::Null, None) => {}
            (Value::Null, Some(m)) => panic!("{line:?} is not a message to Kotlin, read as {m:?}"),
            (want, None) => panic!("{line:?} not read; Kotlin reads {want}"),
            (want, Some(m)) => assert_eq!(json(&wire::encode(&m)), json(s(want)), "{line:?}"),
        }
    }
}

#[test]
fn f009_ac001_wire_messages_have_kotlins_fields() {
    let line = |i: usize| s(&list("wire.plain")[i]);
    match wire::decode(line(0)).unwrap() {
        Msg::Hello {
            name,
            device,
            version,
            key,
            nonce,
            tv,
        } => {
            assert_eq!(name, "Simone’s Pixel");
            assert_eq!(device, "phone-1");
            assert!(version == 2);
            assert_eq!(key.len(), 64);
            assert_eq!(nonce.len(), 32);
            assert!(!tv);
        }
        other => panic!("{other:?}"),
    }
    match wire::decode(line(2)).unwrap() {
        Msg::Challenge {
            name,
            device,
            nonce,
            key,
            tv,
        } => {
            assert_eq!(name, "Living room TV");
            assert_eq!(device, "tv-1");
            assert_eq!(nonce.len(), 32);
            assert_eq!(key.len(), 64);
            assert!(tv);
        }
        other => panic!("{other:?}"),
    }
    assert!(matches!(wire::decode(line(4)).unwrap(), Msg::Auth { mac } if mac.len() == 64));
    assert!(matches!(wire::decode(line(5)).unwrap(), Msg::AuthOk { mac } if mac.len() == 64));
    assert!(matches!(wire::decode(line(6)).unwrap(), Msg::PairRequest));
    assert!(matches!(wire::decode(line(7)).unwrap(), Msg::EnterCode));
    assert!(matches!(wire::decode(line(8)).unwrap(), Msg::Commit { c } if c.len() == 64));
    assert!(matches!(wire::decode(line(9)).unwrap(), Msg::Reveal { n } if n.len() == 32));
    assert!(matches!(wire::decode(line(10)).unwrap(), Msg::Paired));
    assert!(matches!(wire::decode(line(11)).unwrap(), Msg::Ok));
    assert!(matches!(
        wire::decode(line(12)).unwrap(),
        Msg::Denied {
            unpaired: false,
            ..
        }
    ));
    assert!(matches!(
        wire::decode(line(13)).unwrap(),
        Msg::Denied { unpaired: true, .. }
    ));
    match wire::decode(line(14)).unwrap() {
        Msg::SignIn { values, account } => {
            assert_eq!(account, "simone@example.com");
            assert_eq!(
                values.get("cookie").map(|x| x.as_str()),
                Some("s:SAPISID=abc; SID=\"q\\\"")
            );
            assert_eq!(values.get("visitor").map(|x| x.as_str()), Some("v:é😀\n"));
        }
        other => panic!("{other:?}"),
    }
    match wire::decode(line(15)).unwrap() {
        Msg::BringBegin {
            size,
            sha256,
            chunks,
        } => {
            assert!(size == 123_456_789_012);
            assert_eq!(sha256.len(), 64);
            assert!(chunks == 3);
        }
        other => panic!("{other:?}"),
    }
    assert!(matches!(
        wire::decode(line(16)).unwrap(),
        Msg::BringChunk { n: 0, .. }
    ));
    assert!(matches!(
        wire::decode(line(17)).unwrap(),
        Msg::BringGot { n: 2 }
    ));
    assert!(matches!(wire::decode(line(18)).unwrap(), Msg::BringEnd));
}

// ------------------------------------------------------------------------------------------------ Link (one connection)

/// Two ends of a loopback connection; reads give up after 10 s so a hang fails instead of blocking.
fn pair() -> (TcpStream, TcpStream) {
    let l = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let near = TcpStream::connect(l.local_addr().unwrap()).unwrap();
    let (far, _) = l.accept().unwrap();
    for x in [&near, &far] {
        x.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    }
    (near, far)
}

/// A link whose other end sends [bytes] and then nothing more.
fn fed(bytes: Vec<u8>) -> Link {
    let (near, mut far) = pair();
    thread::spawn(move || {
        let _ = far.write_all(&bytes);
        let _ = far.shutdown(Shutdown::Write);
        // Stay open for reading until the link is done, so nothing sent is cut short.
        let _ = std::io::copy(&mut far, &mut std::io::sink());
    });
    Link::new(near).unwrap()
}

fn lines_of(lines: &[&str]) -> Vec<u8> {
    lines
        .iter()
        .flat_map(|l| format!("{l}\n").into_bytes())
        .collect()
}

fn wire_keys() -> ([u8; 32], [u8; 32]) {
    let w = v("wire.sealed");
    (key(&w["send_key"]), key(&w["receive_key"]))
}

/// The side receiving what Kotlin sent with `wire.sealed.send_key`.
fn kotlin_receiver() -> SealedChannel {
    let (send, receive) = wire_keys();
    SealedChannel::new(receive, send)
}

fn sealed_lines() -> Vec<(&'static str, &'static str)> {
    list("wire.sealed.lines")
        .iter()
        .map(|l| (s(&l["line"]), s(&l["plain"])))
        .collect()
}

#[test]
fn f009_ac001_link_reads_kotlins_sealed_lines() {
    let lines = sealed_lines();
    assert!(lines.iter().all(|(l, _)| l.starts_with("e:")));
    let mut link = fed(lines_of(&lines.iter().map(|(l, _)| *l).collect::<Vec<_>>()));
    link.set_channel(kotlin_receiver());
    for (_, plain) in &lines {
        let m = link
            .read()
            .unwrap_or_else(|| panic!("sealed line not read: {plain}"));
        assert_eq!(json(&wire::encode(&m)), json(plain));
    }
    assert!(link.read().is_none(), "the connection is over");
}

/// Standard Base64 with padding, as Kotlin's `java.util.Base64` writes it.
fn base64(t: &str) -> Vec<u8> {
    const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = Vec::new();
    let (mut acc, mut bits) = (0u32, 0);
    for ch in t.bytes().filter(|&c| c != b'=') {
        let x = A.iter().position(|&a| a == ch).expect("Base64") as u32;
        acc = (acc << 6) | x;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
        }
    }
    out
}

#[test]
fn f009_ac001_link_sends_sealed_lines_kotlin_opens() {
    let (near, far) = pair();
    let (send, receive) = wire_keys();
    let mut link = Link::new(near).unwrap();
    link.set_channel(SealedChannel::new(send, receive));
    let plains: Vec<&str> = sealed_lines().iter().map(|(_, p)| *p).collect();
    for p in &plains {
        link.send(&wire::decode(p).unwrap()).unwrap();
    }
    drop(link);
    let mut opener = kotlin_receiver();
    let got: Vec<String> = BufReader::new(far).lines().map(Result::unwrap).collect();
    assert_eq!(got.len(), plains.len());
    for (line, plain) in got.iter().zip(&plains) {
        let b64 = line
            .strip_prefix("e:")
            .unwrap_or_else(|| panic!("not a sealed line: {line}"));
        let opened = opener
            .open(&base64(b64))
            .unwrap_or_else(|| panic!("doesn't open: {line}"));
        assert_eq!(json(std::str::from_utf8(&opened).unwrap()), json(plain));
    }
}

#[test]
fn f009_ac001_link_refuses_replayed_altered_and_plain_lines_once_sealed() {
    let lines = sealed_lines();
    let (first, second) = (lines[0].0, lines[1].0);

    // Played again: the connection ends.
    let mut link = fed(lines_of(&[first, first]));
    link.set_channel(kotlin_receiver());
    assert!(link.read().is_some());
    assert!(link.read().is_none(), "a replayed line was taken");

    // Out of order.
    let mut link = fed(lines_of(&[second, first]));
    link.set_channel(kotlin_receiver());
    assert!(link.read().is_none(), "a line out of order was taken");

    // Altered (one Base64 character in the middle).
    let mut altered = first.as_bytes().to_vec();
    let i = altered.len() / 2;
    altered[i] = if altered[i] == b'A' { b'B' } else { b'A' };
    let altered = String::from_utf8(altered).unwrap();
    let mut link = fed(lines_of(&[&altered, second]));
    link.set_channel(kotlin_receiver());
    assert!(link.read().is_none(), "an altered line was taken");

    // A plain message once sealed, and a sealed line that isn't Base64.
    for bad in [r#"{"t":"ok"}"#, "e:not*base64!"] {
        let mut link = fed(lines_of(&[bad, first]));
        link.set_channel(kotlin_receiver());
        assert!(link.read().is_none(), "{bad:?} was taken");
    }
}

#[test]
fn f009_ac001_link_plain_lines_skip_blanks_and_end_on_nonsense() {
    let mut link = fed(lines_of(&["", "   ", r#"{"t":"ok"}"#]));
    assert!(matches!(link.read(), Some(Msg::Ok)));
    assert!(link.read().is_none());

    let mut link = fed(lines_of(&["not a message", r#"{"t":"ok"}"#]));
    assert!(
        link.read().is_none(),
        "a line that isn't a message must end the connection"
    );
}

/// A plain hello exactly [len] bytes long (without its newline).
fn hello_of_len(len: usize) -> String {
    let (head, tail) = (r#"{"t":"hello","name":""#, r#"","device":"d"}"#);
    let line = format!("{head}{}{tail}", "a".repeat(len - head.len() - tail.len()));
    assert_eq!(line.len(), len);
    line
}

#[test]
fn f009_ac001_link_plain_line_limit_is_16_kb() {
    let mut link = fed(lines_of(&[&hello_of_len(wire::PLAIN_MAX_LINE)]));
    assert!(
        matches!(link.read(), Some(Msg::Hello { .. })),
        "a line of exactly the limit is read"
    );

    let mut link = fed(lines_of(&[
        &hello_of_len(wire::PLAIN_MAX_LINE + 1),
        r#"{"t":"ok"}"#,
    ]));
    assert!(
        link.read().is_none(),
        "a line over the limit must end the connection"
    );
}

#[test]
fn f009_ac001_link_sealed_lines_go_to_4_mb_and_no_further() {
    // A sealed sign-in far longer than a handshake line: read.
    let (near, far) = pair();
    let (send, receive) = wire_keys();
    let big = "x".repeat(200 * 1024);
    let msg = format!(r#"{{"t":"sign_in","values":{{"cookie":"{big}"}},"account":"a"}}"#);
    let sender = thread::spawn(move || {
        let mut tx = Link::new(near).unwrap();
        tx.set_channel(SealedChannel::new(send, receive));
        tx.send(&wire::decode(&msg).unwrap()).unwrap();
    });
    let mut rx = Link::new(far).unwrap();
    rx.set_channel(kotlin_receiver());
    match rx.read() {
        Some(Msg::SignIn { values, .. }) => {
            assert_eq!(values.get("cookie").map(|x| x.len()), Some(big.len()))
        }
        other => panic!("a 200 KB sealed line not read: {other:?}"),
    }
    sender.join().unwrap();

    // Over 4 MB: the connection ends (and doesn't wait for the rest).
    let mut huge = b"e:".to_vec();
    huge.extend(std::iter::repeat_n(b'A', wire::SEALED_MAX_LINE + 8));
    huge.push(b'\n');
    let mut link = fed(huge);
    link.set_channel(kotlin_receiver());
    assert!(link.read().is_none(), "a line over 4 MB was read");
}

// ------------------------------------------------------------------------------------------------ mDNS

#[test]
fn f009_ac001_mdns_advert_is_what_the_phone_looks_for() {
    let addresses = [
        Ipv4Addr::new(192, 168, 1, 20),
        Ipv4Addr::new(10, 0, 0, 5),
        Ipv4Addr::new(172, 16, 4, 9),
        Ipv4Addr::new(192, 168, 56, 1),
    ];
    let ad = Advert::new("Simone’s PC", "pc-6f1e", 45123, &addresses);
    // Handoff.kt: SERVICE = "_prismconnect._tcp", NAME_PREFIX = "Prism · ".
    assert_eq!(ad.service_type(), "_prismconnect._tcp.local.");
    assert_eq!(ad.instance_name(), "Prism · Simone’s PC");
    assert_eq!(ad.port(), 45123);
    let txt: HashMap<String, String> = ad.txt().into_iter().collect();
    assert_eq!(txt.get("id").map(String::as_str), Some("pc-6f1e"));
    assert_eq!(txt.get("v").map(String::as_str), Some("2"));
    // The PC introduces itself as a TV (plan M1: no Android change).
    assert_eq!(txt.get("tv").map(String::as_str), Some("1"));
    // At most three IPv4 addresses, comma-separated, as Handoff.register.
    assert_eq!(
        txt.get("a").map(String::as_str),
        Some("192.168.1.20,10.0.0.5,172.16.4.9")
    );
}

#[test]
fn f009_ac001_mdns_advert_edges() {
    // Names past 40 characters are cut (Handoff.register: name.take(40)).
    let long = "N".repeat(50);
    let ad = Advert::new(&long, "pc-1", 1, &[]);
    assert_eq!(ad.instance_name(), format!("Prism · {}", "N".repeat(40)));
    // No addresses: no "a" at all.
    let txt: HashMap<String, String> = ad.txt().into_iter().collect();
    assert!(!txt.contains_key("a"), "{txt:?}");
    assert_eq!(txt.get("v").map(String::as_str), Some("2"));
}

//! Awkward cases for Prism Connect on the PC (plan S0.5, F-009 AC-001, protocol part): empty, wrong, too much, twice,
//! at once and without access. The expected behaviour is Kotlin's (`connect/LinkCrypto.kt`, `HandoffProtocol.kt`
//! `HLink` and `playback/together/LineReader`, `Handoff.register`), or a standard where Kotlin leaves it open (the
//! 63-byte DNS label). Same interface as `tests/link.rs`.

use prism_core::link::crypto::{self, SealedChannel, Transcript, passkey};
use prism_core::link::mdns::Advert;
use prism_core::link::wire::{self, Link, Msg};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::io::Write;
use std::net::{Ipv4Addr, Shutdown, TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::LazyLock;
use std::thread;
use std::time::{Duration, Instant};

static VECTORS: LazyLock<Value> = LazyLock::new(|| {
    let p = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures/link/vectors.json");
    let text = std::fs::read_to_string(&p).unwrap_or_else(|e| panic!("{}: {e}", p.display()));
    serde_json::from_str(&text).expect("vectors.json is JSON")
});

fn v(path: &str) -> &'static Value {
    let at = path.split('.').fold(&*VECTORS, |at, k| &at[k]);
    assert!(!at.is_null(), "vectors.json has no {path}");
    at
}

fn s(x: &Value) -> &str {
    x.as_str().unwrap_or_else(|| panic!("not a string: {x}"))
}

fn unhex(t: &str) -> Vec<u8> {
    (0..t.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&t[i..i + 2], 16).unwrap())
        .collect()
}

fn key(t: &str) -> [u8; 32] {
    unhex(t).try_into().expect("32 bytes")
}

/// Standard Base64 with padding, as Kotlin's `java.util.Base64` writes it.
fn base64(b: &[u8]) -> String {
    const A: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::new();
    for c in b.chunks(3) {
        let n = (u32::from(c[0]) << 16)
            | (u32::from(*c.get(1).unwrap_or(&0)) << 8)
            | u32::from(*c.get(2).unwrap_or(&0));
        for i in 0..4 {
            if i <= c.len() {
                out.push(A[((n >> (18 - 6 * i)) & 63) as usize] as char);
            } else {
                out.push('=');
            }
        }
    }
    out
}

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
    (key(s(&w["send_key"])), key(s(&w["receive_key"])))
}

/// Receives what Kotlin sealed with `wire.sealed.send_key`.
fn kotlin_receiver() -> SealedChannel {
    let (send, receive) = wire_keys();
    SealedChannel::new(receive, send)
}

/// Seals [plain] as Kotlin's side would, as the [n]th message (0-based), into an `e:` line.
fn sealed_line(plain: &[u8], n: usize) -> String {
    let (send, receive) = wire_keys();
    let mut tx = SealedChannel::new(send, receive);
    for _ in 0..n {
        tx.seal(b"{\"t\":\"ok\"}");
    }
    format!("e:{}", base64(&tx.seal(plain)))
}

/// One change to a transcript field.
type Change = Box<dyn Fn(&mut Transcript)>;

fn transcript() -> Transcript {
    Transcript {
        caller_device: "phone-1".into(),
        receiver_device: "pc-1".into(),
        caller_key: "aa".repeat(32),
        receiver_key: "bb".repeat(32),
        caller_nonce: "cc".repeat(16),
        receiver_nonce: "dd".repeat(16),
        caller_tv: false,
        receiver_tv: true,
    }
}

// ------------------------------------------------------------------------------------------------ X25519 (wrong keys)

const P_LE: [u8; 32] = {
    let mut p = [0xffu8; 32];
    p[0] = 0xed;
    p[31] = 0x7f;
    p
};

#[test]
fn f009_ac001_edge_low_order_and_non_canonical_points_give_no_secret() {
    let mut p_minus_1 = P_LE;
    p_minus_1[0] = 0xec;
    let mut p_plus_1 = P_LE;
    p_plus_1[0] = 0xee;
    let bad = [
        [0u8; 32],
        p_minus_1,
        P_LE,
        p_plus_1,
        key("e0eb7a7c3b41b8ae1656e3faf19fc46ada098deb9c32b1fd866205165f49b800"),
        key("5f9c95bca3508c24b1d0b1559c83ef5b04445cc4581c8e86d8224eddd09f1157"),
    ];
    for private in [crypto::new_private_key(), [0x42u8; 32]] {
        for public in &bad {
            assert!(
                crypto::shared(&private, public).is_none(),
                "a point giving an all-zero secret was taken: {public:02x?}"
            );
        }
    }
}

#[test]
fn f009_ac001_edge_x25519_reads_u_mod_p_and_ignores_the_top_bit() {
    let k = crypto::new_private_key();
    let mut nine = [0u8; 32];
    nine[0] = 9;
    let mut p_plus_9 = P_LE;
    p_plus_9[0] = 0xf6; // 2^255 - 19 + 9
    let mut nine_top = nine;
    nine_top[31] = 0x80;
    let base = crypto::x25519(&k, &nine);
    assert_eq!(base, crypto::public_key(&k));
    assert_eq!(crypto::x25519(&k, &p_plus_9), base, "u = p + 9 is 9");
    assert_eq!(
        crypto::x25519(&k, &nine_top),
        base,
        "bit 255 of u is ignored"
    );
}

#[test]
fn f009_ac001_edge_private_keys_made_at_once_are_all_different() {
    let handles: Vec<_> = (0..8)
        .map(|_| {
            thread::spawn(|| {
                (0..250)
                    .map(|_| crypto::new_private_key())
                    .collect::<Vec<_>>()
            })
        })
        .collect();
    let mut seen = HashSet::new();
    for h in handles {
        for k in h.join().unwrap() {
            assert_ne!(k, [0u8; 32]);
            assert!(seen.insert(k), "the same private key came twice");
        }
    }
    assert_eq!(seen.len(), 2000);
}

// ------------------------------------------------------------------------------------------------ HKDF, transcript, proofs

#[test]
fn f009_ac001_edge_hkdf_empty_inputs_and_lengths() {
    assert!(crypto::hkdf(b"ikm", b"", "", 0).is_empty(), "length 0");
    assert_eq!(
        crypto::hkdf(b"", b"", "x", 32),
        crypto::hkdf(b"", &[0u8; 32], "x", 32),
        "an empty salt is 32 zero bytes"
    );
    let long = crypto::hkdf(b"ikm", b"salt", "info", 200);
    assert_eq!(long.len(), 200);
    for n in [1, 31, 32, 33, 64, 199] {
        assert_eq!(
            crypto::hkdf(b"ikm", b"salt", "info", n),
            long[..n],
            "length {n}"
        );
    }
}

#[test]
fn f009_ac001_edge_transcript_text_of_unusual_values_is_kotlins() {
    let t = Transcript {
        caller_device: String::new(),
        receiver_device: "pc · é😀|x".into(),
        caller_key: String::new(),
        receiver_key: "AB".into(),
        caller_nonce: " ".into(),
        receiver_nonce: "\n".into(),
        caller_tv: true,
        receiver_tv: true,
    };
    // HandoffPeer.transcript: "v${VERSION}|$callerDevice|...|${callerTv 1/0}${receiverTv 1/0}", VERSION = 2.
    assert_eq!(t.text(), "v2||pc · é😀|x||AB| |\n|11");
}

#[test]
fn f009_ac001_edge_every_transcript_field_binds_the_keys_and_proofs() {
    let shared = [7u8; 32];
    let base = transcript();
    let pk = crypto::pairing_key(&shared, &base.text());
    let proof = crypto::proof(&pk, "c", &base.text());
    assert_ne!(proof, crypto::proof(&pk, "s", &base.text()), "c and s");
    let changes: Vec<(&str, Change)> = vec![
        ("caller_device", Box::new(|t| t.caller_device.push('x'))),
        ("receiver_device", Box::new(|t| t.receiver_device.push('x'))),
        (
            "caller_key",
            Box::new(|t| t.caller_key.replace_range(0..2, "ab")),
        ),
        (
            "receiver_key",
            Box::new(|t| t.receiver_key.replace_range(0..2, "ab")),
        ),
        (
            "caller_nonce",
            Box::new(|t| t.caller_nonce.replace_range(0..2, "ab")),
        ),
        (
            "receiver_nonce",
            Box::new(|t| t.receiver_nonce.replace_range(0..2, "ab")),
        ),
        ("caller_tv", Box::new(|t| t.caller_tv = !t.caller_tv)),
        ("receiver_tv", Box::new(|t| t.receiver_tv = !t.receiver_tv)),
    ];
    for (field, change) in changes {
        let mut t = transcript();
        change(&mut t);
        let text = t.text();
        assert_ne!(text, base.text(), "{field}");
        assert_ne!(crypto::pairing_key(&shared, &text), pk, "{field}");
        assert_ne!(crypto::proof(&pk, "c", &text), proof, "{field}");
        let (a, b) = crypto::session_keys(&shared, &pk, &text);
        assert_ne!(
            (a, b),
            crypto::session_keys(&shared, &pk, &base.text()),
            "{field}"
        );
        assert_ne!(a, b, "the two directions share a key");
    }
}

// ------------------------------------------------------------------------------------------------ Passkey (wrong codes)

#[test]
fn f009_ac001_edge_passkey_bits_of_codes_that_are_not_six_digits() {
    // Passkey.bit: ((code.toIntOrNull() ?: 0) shr round) and 1. toIntOrNull takes a leading + or -, an Int only.
    let int_bits = |x: i32| (0..passkey::ROUNDS).map(move |r| ((x >> r) & 1) as u8);
    let cases: [(&str, i32); 9] = [
        ("-1", -1),
        ("+5", 5),
        ("-0", 0),
        ("2147483647", i32::MAX),
        ("2147483648", 0),
        ("99999999999", 0),
        (" 123456", 0),
        ("123456\n", 0),
        ("12a", 0),
    ];
    for (code, as_int) in cases {
        for (round, want) in int_bits(as_int).enumerate() {
            assert_eq!(
                passkey::bit(code, round as u32),
                want,
                "code {code:?} round {round}"
            );
        }
    }
}

#[test]
fn f009_ac001_edge_passkey_wrong_reveals_never_open() {
    let c = &v("passkey.commit")[0];
    let (nonce, side, own, other, bit) = (
        unhex(s(&c["nonce"])),
        s(&c["side"]),
        unhex(s(&c["own"])),
        unhex(s(&c["other"])),
        c["bit"].as_u64().unwrap() as u8,
    );
    let commitment = s(&c["commitment"]);
    assert!(passkey::opens(commitment, &nonce, side, &own, &other, bit));
    let other_side = if side == "c" { "s" } else { "c" };
    assert!(
        !passkey::opens(commitment, &nonce, other_side, &own, &other, bit),
        "side"
    );
    assert!(
        !passkey::opens(commitment, &nonce, side, &other, &own, bit),
        "keys swapped"
    );
    assert!(
        !passkey::opens(commitment, &[], side, &own, &other, bit),
        "empty reveal"
    );
    assert!(
        !passkey::opens(commitment, &nonce[..15], side, &own, &other, bit),
        "short reveal"
    );
    assert!(
        !passkey::opens("", &nonce, side, &own, &other, bit),
        "empty commitment"
    );
    // Kotlin compares the hex strings' bytes: another case is another commitment.
    assert!(
        !passkey::opens(&commitment.to_uppercase(), &nonce, side, &own, &other, bit),
        "upper case"
    );
    assert!(
        !passkey::opens(&commitment[..63], &nonce, side, &own, &other, bit),
        "cut short"
    );
}

// ------------------------------------------------------------------------------------------------ SealedChannel

fn channels() -> (SealedChannel, SealedChannel) {
    let (a, b) = ([1u8; 32], [2u8; 32]);
    (SealedChannel::new(a, b), SealedChannel::new(b, a))
}

#[test]
fn f009_ac001_edge_sealed_empty_and_large_messages_round_trip() {
    let (mut tx, mut rx) = channels();
    let empty = tx.seal(&[]);
    assert_eq!(empty.len(), 16, "an empty message is its tag alone");
    assert_eq!(rx.open(&empty), Some(Vec::new()));
    let big: Vec<u8> = (0..1024 * 1024).map(|i| (i % 251) as u8).collect();
    let sealed = tx.seal(&big);
    assert_eq!(sealed.len(), big.len() + 16);
    assert_eq!(rx.open(&sealed), Some(big));
}

#[test]
fn f009_ac001_edge_sealed_twice_differs_and_new_channels_start_over() {
    let (mut tx, _) = channels();
    let (one, two) = (tx.seal(b"same"), tx.seal(b"same"));
    assert_ne!(one, two, "the same message sealed twice looks the same");
    let (mut again, _) = channels();
    assert_eq!(
        again.seal(b"same"),
        one,
        "a new channel with the same keys starts at 0"
    );
}

#[test]
fn f009_ac001_edge_sealed_wrong_key_or_own_direction_never_opens() {
    let (mut tx, mut rx) = channels();
    let m = tx.seal(b"{\"t\":\"ok\"}");
    let mut stranger = SealedChannel::new([2u8; 32], [3u8; 32]);
    assert!(stranger.open(&m).is_none(), "opened with the wrong key");
    assert!(
        tx.open(&m).is_none(),
        "a message came back to its sender and opened"
    );
    assert_eq!(rx.open(&m).as_deref(), Some(&b"{\"t\":\"ok\"}"[..]));
}

#[test]
fn f009_ac001_edge_sealed_failures_do_not_use_up_the_count() {
    let (mut tx, mut rx) = channels();
    let (m0, m1) = (tx.seal(b"zero"), tx.seal(b"one"));
    for junk in [
        &[][..],
        &[0u8; 15][..],
        &[0u8; 16][..],
        &m1[..],
        &[0xffu8; 64][..],
    ] {
        assert!(rx.open(junk).is_none(), "{junk:02x?} opened");
    }
    assert_eq!(rx.open(&m0).as_deref(), Some(&b"zero"[..]));
    assert_eq!(rx.open(&m1).as_deref(), Some(&b"one"[..]));
    assert!(rx.open(&m1).is_none(), "twice");
}

// ------------------------------------------------------------------------------------------------ Wire (wrong lines)

#[test]
fn f009_ac001_edge_wire_refuses_wrong_lines_like_kotlin() {
    for line in [
        r#"{"t":"auth","mac":null}"#,
        r#"{"t":"ok"} x"#,
        r#"{"t":"ok"}{"t":"ok"}"#,
        r#"{"t":1}"#,
        r#"{"t":null}"#,
        r#"{"t":"OK"}"#,
        r#"{"t":"auth","mac":5}"#,
        r#"{"t":"hello","name":"n"}"#,
        r#""ok""#,
        "null",
        "{",
    ] {
        assert!(wire::decode(line).is_none(), "{line:?} read as a message");
    }
}

#[test]
fn f009_ac001_edge_wire_reads_what_kotlin_reads() {
    // The "t" anywhere in the object, spaces around it, escapes in strings.
    assert!(
        matches!(wire::decode(r#"{"mac":"ab","t":"auth"}"#), Some(Msg::Auth { mac }) if mac == "ab")
    );
    assert!(matches!(
        wire::decode(" \t{ \"t\" : \"ok\" } "),
        Some(Msg::Ok)
    ));
    match wire::decode(r#"{"t":"hello","name":"é😀\"\n","device":"d"}"#) {
        Some(Msg::Hello { name, .. }) => assert_eq!(name, "é😀\"\n"),
        other => panic!("{other:?}"),
    }
}

#[test]
fn f009_ac001_edge_wire_survives_deep_nesting() {
    // Within the 16 KB plain limit; it must answer (either way) and not overflow the stack.
    let depth = 8000;
    let line = format!(
        r#"{{"t":"ok","x":{}{}}}"#,
        "[".repeat(depth),
        "]".repeat(depth)
    );
    assert!(line.len() <= wire::PLAIN_MAX_LINE);
    let got = thread::spawn(move || wire::decode(&line).is_some()).join();
    assert!(got.is_ok(), "decoding a deeply nested line crashed");
    let mut link = fed(lines_of(&[&format!(
        r#"{{"t":"ok","x":{}{}}}"#,
        "{\"a\":".repeat(2000),
        "}".repeat(2000)
    )]));
    let _ = link.read();
}

#[test]
fn f009_ac001_edge_wire_encode_decode_twice_is_stable() {
    for line in v("wire.plain").as_array().unwrap() {
        let once = wire::encode(&wire::decode(s(line)).unwrap());
        let twice = wire::encode(&wire::decode(&once).unwrap());
        assert_eq!(once, twice);
    }
}

// ------------------------------------------------------------------------------------------------ Link (one connection)

#[test]
fn f009_ac001_edge_link_reads_a_last_line_without_its_newline() {
    // LineReader: at the end of the stream, what's left is a line.
    let mut link = fed(br#"{"t":"ok"}"#.to_vec());
    assert!(
        matches!(link.read(), Some(Msg::Ok)),
        "the last line without \\n was lost"
    );
    assert!(link.read().is_none());
}

#[test]
fn f009_ac001_edge_link_after_the_end_stays_ended() {
    let mut link = fed(Vec::new());
    for _ in 0..3 {
        assert!(link.read().is_none());
    }
    let mut link = fed(lines_of(&[r#"{"t":"ok"}"#]));
    assert!(link.read().is_some());
    for _ in 0..3 {
        assert!(link.read().is_none());
    }
}

/// A plain hello exactly [len] UTF-8 bytes long, its name in two-byte characters.
fn wide_hello_of_len(len: usize) -> String {
    let (head, tail) = (r#"{"t":"hello","name":""#, r#"","device":"d"}"#);
    let room = len - head.len() - tail.len();
    let name = format!("{}{}", "é".repeat(room / 2), "a".repeat(room % 2));
    let line = format!("{head}{name}{tail}");
    assert_eq!(line.len(), len);
    line
}

#[test]
fn f009_ac001_edge_link_plain_limit_counts_utf8_bytes() {
    let mut link = fed(lines_of(&[&wide_hello_of_len(wire::PLAIN_MAX_LINE)]));
    assert!(
        matches!(link.read(), Some(Msg::Hello { .. })),
        "16384 bytes is within the limit"
    );
    let over = wide_hello_of_len(wire::PLAIN_MAX_LINE + 1);
    assert!(
        over.chars().count() < wire::PLAIN_MAX_LINE,
        "fewer characters than the limit"
    );
    let mut link = fed(lines_of(&[&over, r#"{"t":"ok"}"#]));
    assert!(link.read().is_none(), "16385 bytes was read");
}

#[test]
fn f009_ac001_edge_link_sealed_line_before_the_channel_ends_it() {
    let mut link = fed(lines_of(&[
        &sealed_line(br#"{"t":"ok"}"#, 0),
        r#"{"t":"ok"}"#,
    ]));
    assert!(
        link.read().is_none(),
        "a sealed line was read before keys were agreed"
    );
}

#[test]
fn f009_ac001_edge_link_sealed_empty_blank_and_non_message_lines() {
    // Blank lines are skipped while sealed too (HLink.read: isBlank before the channel).
    let mut link = fed(lines_of(&["", "  ", &sealed_line(br#"{"t":"ok"}"#, 0)]));
    link.set_channel(kotlin_receiver());
    assert!(matches!(link.read(), Some(Msg::Ok)));

    for (what, line) in [
        ("e: alone", "e:".to_string()),
        ("e:= alone", "e:=".to_string()),
        ("sealed nonsense", sealed_line(b"not a message", 0)),
        ("sealed empty", sealed_line(b"", 0)),
        ("sealed unknown t", sealed_line(br#"{"t":"nope"}"#, 0)),
        (
            "E: upper case",
            sealed_line(br#"{"t":"ok"}"#, 0).replacen("e:", "E:", 1),
        ),
    ] {
        let mut link = fed(lines_of(&[&line, &sealed_line(br#"{"t":"ok"}"#, 0)]));
        link.set_channel(kotlin_receiver());
        assert!(link.read().is_none(), "{what} was taken");
    }
}

#[test]
fn f009_ac001_edge_link_cut_mid_line_ends_it() {
    let mut link = fed(br#"{"t":"o"#.to_vec());
    assert!(link.read().is_none());
    let mut half = sealed_line(br#"{"t":"ok"}"#, 0);
    half.truncate(half.len() / 2);
    let mut link = fed(half.into_bytes());
    link.set_channel(kotlin_receiver());
    assert!(link.read().is_none(), "half a sealed line was taken");
}

#[test]
fn f009_ac001_edge_link_read_gives_up_on_a_silent_peer() {
    let (near, far) = pair();
    near.set_read_timeout(Some(Duration::from_millis(300)))
        .unwrap();
    let mut link = Link::new(near).unwrap();
    let start = Instant::now();
    assert!(link.read().is_none());
    assert!(
        start.elapsed() < Duration::from_secs(5),
        "read waited {:?}",
        start.elapsed()
    );
    drop(far);
}

#[test]
fn f009_ac001_edge_link_send_to_a_gone_peer_fails_without_panicking() {
    let (near, far) = pair();
    let mut link = Link::new(near).unwrap();
    drop(far);
    let msg = wire::decode(&format!(
        r#"{{"t":"sign_in","values":{{"cookie":"{}"}},"account":"a"}}"#,
        "x".repeat(8 * 1024)
    ))
    .unwrap();
    let failed = (0..500).any(|_| {
        thread::sleep(Duration::from_millis(2));
        link.send(&msg).is_err()
    });
    assert!(failed, "500 sends to a closed connection all succeeded");
}

// ------------------------------------------------------------------------------------------------ Link (at once)

/// Session keys from a real agreement, as caller and receiver work them out on their own.
fn agreed_channels() -> (SealedChannel, SealedChannel) {
    let (c, r) = (crypto::new_private_key(), crypto::new_private_key());
    let t = transcript().text();
    let at_caller = crypto::shared(&c, &crypto::public_key(&r)).unwrap();
    let at_receiver = crypto::shared(&r, &crypto::public_key(&c)).unwrap();
    let (pk_c, pk_r) = (
        crypto::pairing_key(&at_caller, &t),
        crypto::pairing_key(&at_receiver, &t),
    );
    assert_eq!(crypto::proof(&pk_c, "c", &t), crypto::proof(&pk_r, "c", &t));
    let (c_to_r, r_to_c) = crypto::session_keys(&at_caller, &pk_c, &t);
    let (c_to_r2, r_to_c2) = crypto::session_keys(&at_receiver, &pk_r, &t);
    (
        SealedChannel::new(c_to_r, r_to_c),
        SealedChannel::new(r_to_c2, c_to_r2),
    )
}

fn got(n: usize) -> Msg {
    wire::decode(&format!(r#"{{"t":"bring_got","n":{n}}}"#)).unwrap()
}

fn n_of(m: Option<Msg>) -> i64 {
    match m {
        Some(Msg::BringGot { n }) => n as i64,
        other => panic!("{other:?}"),
    }
}

/// [rounds] messages each way, the two sides taking turns, past the counter's second byte.
fn ping_pong(rounds: usize) {
    let (near, far) = pair();
    let (caller_ch, receiver_ch) = agreed_channels();
    let receiver = thread::spawn(move || {
        let mut link = Link::new(far).unwrap();
        link.set_channel(receiver_ch);
        for i in 0..rounds {
            assert_eq!(n_of(link.read()), i as i64);
            link.send(&got(i + 1_000_000)).unwrap();
        }
    });
    let mut link = Link::new(near).unwrap();
    link.set_channel(caller_ch);
    for i in 0..rounds {
        link.send(&got(i)).unwrap();
        assert_eq!(n_of(link.read()), (i + 1_000_000) as i64);
    }
    receiver.join().unwrap();
}

#[test]
fn f009_ac001_edge_link_both_ways_past_256_messages() {
    ping_pong(300);
}

#[test]
fn f009_ac001_edge_links_at_once_keep_to_themselves() {
    let all: Vec<_> = (0..8).map(|_| thread::spawn(|| ping_pong(100))).collect();
    for h in all {
        h.join().expect("a link failed while others ran");
    }
}

#[test]
fn f009_ac001_edge_one_side_sends_many_before_reading() {
    let (near, far) = pair();
    let (caller_ch, receiver_ch) = agreed_channels();
    let sender = thread::spawn(move || {
        let mut link = Link::new(near).unwrap();
        link.set_channel(caller_ch);
        for i in 0..2000 {
            link.send(&got(i)).unwrap();
        }
    });
    let mut link = Link::new(far).unwrap();
    link.set_channel(receiver_ch);
    for i in 0..2000 {
        assert_eq!(n_of(link.read()), i as i64);
    }
    sender.join().unwrap();
    assert!(link.read().is_none());
}

// ------------------------------------------------------------------------------------------------ mDNS

#[test]
fn f009_ac001_edge_mdns_instance_name_fits_one_dns_label() {
    // RFC 6763 4.1.1: an instance name is at most 63 bytes of UTF-8. Handoff.register cuts at 40 characters, which
    // only fits for one-byte names.
    for name in [
        "N".repeat(40),
        "é".repeat(40),
        "電".repeat(40),
        "😀".repeat(25),
        format!("a{}", "😀".repeat(25)),
    ] {
        let ad = Advert::new(&name, "pc-1", 1, &[]);
        let inst = ad.instance_name();
        assert!(inst.len() <= 63, "{} bytes: {inst}", inst.len());
        let rest = inst
            .strip_prefix("Prism · ")
            .unwrap_or_else(|| panic!("{inst}"));
        assert!(!rest.is_empty() && name.starts_with(rest), "{inst}");
    }
}

#[test]
fn f009_ac001_edge_mdns_empty_one_and_three_addresses() {
    let ad = Advert::new("", "pc-1", 1, &[]);
    assert_eq!(ad.instance_name(), "Prism · ");
    let txt = |a: &[Ipv4Addr]| -> HashMap<String, String> {
        Advert::new("PC", "pc-1", 1, a).txt().into_iter().collect()
    };
    let one = txt(&[Ipv4Addr::new(192, 168, 1, 2)]);
    assert_eq!(one.get("a").map(String::as_str), Some("192.168.1.2"));
    let three = txt(&[
        Ipv4Addr::new(10, 0, 0, 1),
        Ipv4Addr::new(10, 0, 0, 2),
        Ipv4Addr::new(10, 0, 0, 3),
    ]);
    assert_eq!(
        three.get("a").map(String::as_str),
        Some("10.0.0.1,10.0.0.2,10.0.0.3")
    );
    // Twice: the same advert.
    let (a, b) = (
        txt(&[Ipv4Addr::new(10, 0, 0, 1)]),
        txt(&[Ipv4Addr::new(10, 0, 0, 1)]),
    );
    assert_eq!(a, b);
    // Each TXT key once.
    let keys: Vec<String> = Advert::new("PC", "pc-1", 1, &[Ipv4Addr::new(10, 0, 0, 1)])
        .txt()
        .into_iter()
        .map(|(k, _)| k)
        .collect();
    assert_eq!(
        keys.len(),
        keys.iter().collect::<HashSet<_>>().len(),
        "{keys:?}"
    );
}

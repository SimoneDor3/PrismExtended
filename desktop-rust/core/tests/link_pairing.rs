//! Plan S1.5 (F-009 AC-001, UI side): what `link::peer` adds for the PC's Pair screen: the QR link, the host
//! the QR names, Android's `Uri.encode`, and an accept loop with no poll wait.
//!
//! Interface held (plan S1.5, `link::peer`, additions only):
//! - `pairing_host(&[Ipv4Addr]) -> Option<Ipv4Addr>`, `uri_encode(&str) -> String`,
//!   `pairing_link(Ipv4Addr, u16, &str, &str) -> String`.
//! - `Server`: blocking accept; `stop` wakes it and returns within 1 s.

use prism_core::db::Db;
use prism_core::link::crypto;
use prism_core::link::peer::{
    Local, PcLocal, Peer, Server, pairing_host, pairing_link, system_clock, uri_encode,
};
use prism_core::link::wire::{Link, Msg};
use std::net::{Ipv4Addr, SocketAddr, TcpStream};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

const LINK: &str = "prism://pair?h=192.168.1.20&p=47321&n=LIVING-ROOM-PC&c=185557&s=1";

fn ip(a: u8, b: u8, c: u8, d: u8) -> Ipv4Addr {
    Ipv4Addr::new(a, b, c, d)
}

fn peer() -> Arc<Peer> {
    let db = Arc::new(Mutex::new(Db::open_in_memory().unwrap()));
    let clock = system_clock();
    let local = PcLocal::with(
        db,
        "Test PC",
        clock.clone(),
        prism_core::link::peer::PairingCode::new(),
    )
    .unwrap();
    Arc::new(Peer::with(
        Arc::new(local) as Arc<dyn Local>,
        Default::default(),
        clock,
    ))
}

#[test]
fn f009_ac001_pairing_link_is_the_phones_scheme() {
    assert_eq!(
        pairing_link(ip(192, 168, 1, 20), 47321, "LIVING-ROOM-PC", "185557"),
        LINK
    );
}

#[test]
fn f009_ac001_pairing_link_encodes_the_name_and_the_code() {
    assert_eq!(
        pairing_link(ip(10, 0, 0, 5), 1, "Simone's PC · 2", "12 3"),
        "prism://pair?h=10.0.0.5&p=1&n=Simone's%20PC%20%C2%B7%202&c=12%203&s=1"
    );
}

#[test]
fn f009_ac001_uri_encode_is_androids() {
    assert_eq!(uri_encode("Simone's PC · 2"), "Simone's%20PC%20%C2%B7%202");
    assert_eq!(uri_encode("a&b=c?#/%+"), "a%26b%3Dc%3F%23%2F%25%2B");
    assert_eq!(uri_encode("-_.!~*'()"), "-_.!~*'()");
    assert_eq!(uri_encode("aZ09"), "aZ09");
    assert_eq!(uri_encode(""), "");
}

#[test]
fn f009_ac001_uri_encode_writes_upper_case_hex_over_utf8_bytes() {
    assert_eq!(uri_encode("é"), "%C3%A9");
    assert_eq!(uri_encode("😀"), "%F0%9F%98%80");
    assert_eq!(uri_encode("\n"), "%0A");
    assert_eq!(uri_encode("\u{7f}"), "%7F");
}

#[test]
fn f009_ac001_pairing_host_prefers_192_168_then_10_then_172_16() {
    assert_eq!(
        pairing_host(&[ip(172, 17, 0, 1), ip(10, 0, 0, 5), ip(192, 168, 1, 20)]),
        Some(ip(192, 168, 1, 20))
    );
    assert_eq!(
        pairing_host(&[ip(172, 20, 1, 1), ip(10, 0, 0, 5)]),
        Some(ip(10, 0, 0, 5))
    );
    assert_eq!(pairing_host(&[ip(172, 20, 1, 1)]), Some(ip(172, 20, 1, 1)));
    assert_eq!(pairing_host(&[]), None);
}

#[test]
fn f009_ac001_pairing_host_takes_the_first_of_a_kind() {
    assert_eq!(
        pairing_host(&[ip(192, 168, 56, 1), ip(192, 168, 1, 20)]),
        Some(ip(192, 168, 56, 1))
    );
    assert_eq!(
        pairing_host(&[ip(10, 1, 1, 1), ip(10, 2, 2, 2)]),
        Some(ip(10, 1, 1, 1))
    );
}

#[test]
fn f009_ac001_pairing_host_falls_back_to_the_first_address() {
    // Not 192.168, 10 or 172.16/12: 169.254 and 172.32 are not in the ranges.
    assert_eq!(
        pairing_host(&[ip(169, 254, 3, 3), ip(172, 32, 0, 1)]),
        Some(ip(169, 254, 3, 3))
    );
    // 172.15 and 172.32 are outside 172.16/12; a real range wins over an earlier outsider.
    assert_eq!(
        pairing_host(&[ip(172, 15, 0, 1), ip(172, 31, 255, 254)]),
        Some(ip(172, 31, 255, 254))
    );
}

fn challenge_after_hello(addr: SocketAddr) -> Duration {
    let mut link = Link::new(TcpStream::connect(addr).unwrap()).unwrap();
    let private = crypto::new_private_key();
    let nonce: String = crypto::new_private_key()[..16]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let key: String = crypto::public_key(&private)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let t = Instant::now();
    link.send(&Msg::Hello {
        name: "Pixel".into(),
        device: "phone-1".into(),
        version: 2,
        key,
        nonce,
        tv: false,
    })
    .unwrap();
    assert!(matches!(link.read(), Some(Msg::Challenge { .. })));
    t.elapsed()
}

#[test]
fn f009_ac001_accept_has_no_poll_wait() {
    let server = Server::start_at(peer(), 0).expect("server");
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    for round in 0..5 {
        std::thread::sleep(Duration::from_millis(250));
        let took = challenge_after_hello(addr);
        assert!(
            took < Duration::from_millis(30),
            "round {round}: the challenge took {took:?} (a 100 ms poll adds 0 to 100 ms)"
        );
    }
    server.stop();
}

#[test]
fn f009_ac001_stop_returns_within_a_second_and_the_port_refuses() {
    let server = Server::start_at(peer(), 0).expect("server");
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    std::thread::sleep(Duration::from_millis(150));
    let t = Instant::now();
    server.stop();
    assert!(
        t.elapsed() < Duration::from_secs(1),
        "stop took {:?}",
        t.elapsed()
    );
    assert!(
        TcpStream::connect_timeout(&addr, Duration::from_secs(2)).is_err(),
        "the port refuses after stop"
    );
}

#[test]
fn f009_ac001_drop_stops_the_server_too() {
    let server = Server::start_at(peer(), 0).expect("server");
    let addr = SocketAddr::from((Ipv4Addr::LOCALHOST, server.port()));
    let t = Instant::now();
    drop(server);
    assert!(t.elapsed() < Duration::from_secs(1));
    assert!(TcpStream::connect_timeout(&addr, Duration::from_secs(2)).is_err());
}

//! The S0.5 manual check: advertises this PC as the phone looks for it, until Enter. On the phone, Settings, Devices
//! should list "Prism · <name>". `cargo run -p prism_core --example advertise -- [name]`

use prism_core::link::mdns::Advert;
use std::net::{IpAddr, UdpSocket};

fn main() {
    let name = std::env::args().nth(1).unwrap_or_else(|| "Desktop".into());
    // The address the PC reaches the network from (a UDP connect sends nothing).
    let own = UdpSocket::bind("0.0.0.0:0")
        .and_then(|s| s.connect("192.0.2.1:9").map(|_| s))
        .and_then(|s| s.local_addr());
    let addresses: Vec<_> = match own.map(|a| a.ip()) {
        Ok(IpAddr::V4(a)) => vec![a],
        _ => vec![],
    };
    let ad = Advert::new(&name, "pc-manual-check", 45123, &addresses);
    let daemon = ad.publish("prism-desktop").expect("mDNS starts");
    println!("{} on {:?}; Enter to stop", ad.instance_name(), ad.txt());
    let _ = std::io::stdin().read_line(&mut String::new());
    let _ = daemon.shutdown();
}

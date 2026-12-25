//! The PC on the home network, as the phone looks for it (`Handoff.register`): `_prismconnect._tcp`, named
//! "Prism · " and the PC's name, with TXT `id`, `v`, `tv=1` (the PC introduces itself as a TV) and `a`, its IPv4s.

use crate::link::crypto::VERSION;
use std::net::{IpAddr, Ipv4Addr};

const SERVICE: &str = "_prismconnect._tcp.local.";
const NAME_PREFIX: &str = "Prism · ";

/// "Prism · " and the first 40 characters of [pc_name] (as on the phone), cut further on a character boundary so
/// the name fits one DNS label (63 bytes).
fn instance_name(pc_name: &str) -> String {
    let mut name = format!(
        "{NAME_PREFIX}{}",
        pc_name.chars().take(40).collect::<String>()
    );
    while name.len() > 63 {
        name.pop();
    }
    name
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Advert {
    instance_name: String,
    device: String,
    port: u16,
    addresses: Vec<Ipv4Addr>,
}

impl Advert {
    pub fn new(pc_name: &str, device: &str, port: u16, addresses: &[Ipv4Addr]) -> Self {
        Self {
            instance_name: instance_name(pc_name),
            device: device.into(),
            port,
            addresses: addresses.iter().take(3).copied().collect(),
        }
    }

    pub fn service_type(&self) -> &str {
        SERVICE
    }

    pub fn instance_name(&self) -> &str {
        &self.instance_name
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn txt(&self) -> Vec<(String, String)> {
        let mut txt = vec![
            ("id".into(), self.device.clone()),
            ("v".into(), VERSION.to_string()),
            ("tv".into(), "1".into()),
        ];
        if !self.addresses.is_empty() {
            let a: Vec<String> = self.addresses.iter().map(Ipv4Addr::to_string).collect();
            txt.push(("a".into(), a.join(",")));
        }
        txt
    }

    /// Advertises the PC until the returned daemon is shut down or dropped. Its A records follow the PC's interfaces.
    pub fn publish(&self, host_name: &str) -> Result<mdns_sd::ServiceDaemon, mdns_sd::Error> {
        let daemon = mdns_sd::ServiceDaemon::new()?;
        let info = mdns_sd::ServiceInfo::new(
            SERVICE,
            &self.instance_name,
            &format!("{host_name}.local."),
            &self
                .addresses
                .iter()
                .map(|&a| IpAddr::V4(a))
                .collect::<Vec<_>>()[..],
            self.port,
            &self.txt()[..],
        )?
        .enable_addr_auto();
        daemon.register(info)?;
        Ok(daemon)
    }
}

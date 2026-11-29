//! Which of the Mac's addresses the daemon advertises to phones, in the
//! pairing link and in every `welcome`.
//!
//! Only local interface addresses are used: Tailscale is recognised by its
//! address range (100.64.0.0/10), never by asking Tailscale.

use std::net::Ipv4Addr;

/// The kinds of address, in the order phones should try them.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum AddrClass {
    /// RFC 1918: 10/8, 172.16/12, 192.168/16.
    Lan,
    /// Tailscale's CGNAT range, 100.64.0.0/10.
    Tailscale,
    /// Anything else (a public address, for example).
    Other,
}

/// True for 100.64.0.0/10, the range Tailscale assigns.
pub fn is_tailscale(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 100 && (o[1] & 0xc0) == 64
}

pub fn class(ip: Ipv4Addr) -> AddrClass {
    if ip.is_private() {
        AddrClass::Lan
    } else if is_tailscale(ip) {
        AddrClass::Tailscale
    } else {
        AddrClass::Other
    }
}

/// One IPv4 address of one interface, as `getifaddrs` reports it.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct IfaceAddr {
    pub name: String,
    pub ip: Ipv4Addr,
    pub up: bool,
    pub loopback: bool,
}

/// Whether phones can use the address at all: an up, non-loopback interface,
/// and not link-local (169.254/16), unspecified, broadcast or multicast.
pub fn usable(a: &IfaceAddr) -> bool {
    let ip = a.ip;
    a.up && !a.loopback
        && !ip.is_loopback()
        && !ip.is_link_local()
        && !ip.is_unspecified()
        && !ip.is_broadcast()
        && !ip.is_multicast()
}

/// The `ip:port` list to advertise: usable addresses, RFC 1918 LAN first
/// (`en0`, the built-in Wi-Fi or Ethernet, first among them), then
/// Tailscale, then the rest. Otherwise interface order is kept, and
/// duplicates are dropped.
pub fn advertised(ifaces: &[IfaceAddr], port: u16) -> Vec<String> {
    let mut found: Vec<(AddrClass, bool, usize, Ipv4Addr)> = ifaces
        .iter()
        .enumerate()
        .filter(|(_, a)| usable(a))
        .map(|(i, a)| (class(a.ip), a.name != "en0", i, a.ip))
        .collect();
    found.sort();
    let mut out: Vec<String> = Vec::new();
    for (_, _, _, ip) in found {
        let addr = format!("{ip}:{port}");
        if !out.contains(&addr) {
            out.push(addr);
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn a(name: &str, ip: &str, up: bool) -> IfaceAddr {
        let ip: Ipv4Addr = ip.parse().unwrap();
        IfaceAddr {
            name: name.into(),
            ip,
            up,
            loopback: ip.is_loopback(),
        }
    }

    #[test]
    fn tailscale_range() {
        assert!(is_tailscale("100.64.0.1".parse().unwrap()));
        assert!(is_tailscale("100.101.102.103".parse().unwrap()));
        assert!(is_tailscale("100.127.255.254".parse().unwrap()));
        assert!(!is_tailscale("100.63.255.255".parse().unwrap()));
        assert!(!is_tailscale("100.128.0.1".parse().unwrap()));
        assert!(!is_tailscale("10.100.64.1".parse().unwrap()));
        assert_eq!(class("172.16.0.9".parse().unwrap()), AddrClass::Lan);
        assert_eq!(class("172.32.0.9".parse().unwrap()), AddrClass::Other);
        assert_eq!(class("100.100.1.1".parse().unwrap()), AddrClass::Tailscale);
    }

    #[test]
    fn lan_first_then_tailscale_then_others() {
        let ifaces = [
            a("lo0", "127.0.0.1", true),
            a("utun4", "100.101.102.103", true),
            a("en5", "203.0.113.7", true),
            a("en7", "10.0.0.5", true),
            a("en0", "192.168.1.20", true),
            a("bridge100", "169.254.10.1", true),
            a("en8", "192.168.50.2", false),
            a("en0", "192.168.1.20", true),
        ];
        assert_eq!(
            advertised(&ifaces, 47347),
            [
                "192.168.1.20:47347",
                "10.0.0.5:47347",
                "100.101.102.103:47347",
                "203.0.113.7:47347",
            ]
        );
    }

    #[test]
    fn nothing_usable_gives_an_empty_list() {
        let ifaces = [
            a("lo0", "127.0.0.1", true),
            a("en0", "169.254.3.4", true),
            a("en1", "192.168.1.9", false),
        ];
        assert!(advertised(&ifaces, 1).is_empty());
    }
}

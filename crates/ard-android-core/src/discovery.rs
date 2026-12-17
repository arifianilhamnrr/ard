use ard_proto::{DiscoveryBeacon, DISCOVERY_PORT};
use serde::Serialize;
use std::collections::HashMap;
use std::net::UdpSocket;
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use crate::profiles;

#[derive(Debug, Clone, Serialize)]
pub struct DiscoveredHost {
    pub host_id: String,
    pub host_name: String,
    pub os_name: String,
    pub ip: String,
    pub port: u16,
    pub output_name: String,
    pub paired: bool,
}

#[derive(Debug, Clone)]
struct CachedHost {
    host: DiscoveredHost,
    seen_at: Instant,
}

fn cache() -> &'static Mutex<HashMap<String, CachedHost>> {
    static CACHE: OnceLock<Mutex<HashMap<String, CachedHost>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// Called from Android NsdManager (mDNS `_ard._tcp`) whenever a host is resolved on the local Wi-Fi.
pub fn register_mdns_host(
    host_id: String,
    host_name: String,
    os_name: String,
    ip: String,
    port: u16,
    output_name: String,
) {
    if ip.is_empty() || port == 0 {
        return;
    }
    let paired = profiles::find_paired_host(&host_id).is_some();
    if paired {
        profiles::update_paired_host_ip(&host_id, &ip, port);
    }
    let key = if !host_id.is_empty() {
        host_id.clone()
    } else {
        format!("{ip}:{port}")
    };
    let entry = DiscoveredHost {
        host_id,
        host_name,
        os_name,
        ip,
        port,
        output_name,
        paired,
    };
    cache().lock().unwrap().insert(
        key,
        CachedHost {
            host: entry,
            seen_at: Instant::now(),
        },
    );
}

/// Actively probe LAN hosts via UDP broadcast ("ARD_DISCOVER") + merge with live mDNS cache.
pub fn discover_lan_hosts(timeout_ms: u64) -> Vec<DiscoveredHost> {
    let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(250, 4000));

    // Active probe socket on ephemeral port (works even when port 48101 is busy or filtered)
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        let _ = sock.set_broadcast(true);
        let _ = sock.set_read_timeout(Some(Duration::from_millis(120)));
        let bcast_target = format!("255.255.255.255:{DISCOVERY_PORT}");
        let mut last_probe = Instant::now() - Duration::from_secs(10);
        let mut buf = [0u8; 2048];

        while Instant::now() < deadline {
            if last_probe.elapsed() >= Duration::from_millis(300) {
                let _ = sock.send_to(b"ARD_DISCOVER", &bcast_target);
                last_probe = Instant::now();
            }
            match sock.recv_from(&mut buf) {
                Ok((n, addr)) => {
                    if let Ok(beacon) = serde_json::from_slice::<DiscoveryBeacon>(&buf[..n]) {
                        let ip = addr.ip().to_string();
                        register_mdns_host(
                            beacon.host_id,
                            beacon.host_name,
                            beacon.os_name,
                            ip,
                            beacon.port,
                            beacon.output_name,
                        );
                    }
                }
                Err(_) => continue,
            }
        }
    }

    // Merge fresh entries from cache (both mDNS and UDP probe)
    let paired_ids: Vec<String> = profiles::load_paired_hosts()
        .into_iter()
        .map(|h| h.host_id)
        .collect();
    let mut guard = cache().lock().unwrap();
    guard.retain(|_, v| v.seen_at.elapsed() < Duration::from_secs(90));
    guard
        .values()
        .map(|c| {
            let mut h = c.host.clone();
            h.paired = !h.host_id.is_empty() && paired_ids.iter().any(|id| id == &h.host_id);
            h
        })
        .collect()
}

/// Auto-resolve a paired host's current IP on any Wi-Fi network using mDNS cache + fast UDP probe.
pub fn resolve_host_endpoint(host_id: &str, fallback_ip: &str, fallback_port: u16) -> (String, u16) {
    if host_id.is_empty() {
        return (fallback_ip.to_string(), fallback_port);
    }

    // 1. Check fresh live cache (populated continuously by Android NsdManager mDNS!)
    if let Some(c) = cache().lock().unwrap().get(host_id).cloned() {
        if c.seen_at.elapsed() < Duration::from_secs(30) && !c.host.ip.is_empty() {
            return (c.host.ip, c.host.port);
        }
    }

    // 2. Fire a fast 750ms active UDP discovery probe to locate the host on the current Wi-Fi
    let hosts = discover_lan_hosts(750);
    if let Some(found) = hosts.into_iter().find(|h| h.host_id == host_id) {
        return (found.ip, found.port);
    }

    // 3. Fall back to last known IP from paired_hosts.json or profile.host
    if let Some(paired) = profiles::find_paired_host(host_id) {
        if !paired.last_ip.is_empty() {
            return (paired.last_ip, paired.port);
        }
    }
    (fallback_ip.to_string(), fallback_port)
}

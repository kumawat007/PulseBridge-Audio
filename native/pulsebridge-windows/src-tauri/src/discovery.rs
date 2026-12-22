use mdns_sd::{ServiceDaemon, ServiceInfo};
use std::collections::HashMap;
use std::net::IpAddr;

pub fn get_preferred_lan_ips() -> Vec<String> {
    let mut preferred = Vec::new();
    let mut fallback = Vec::new();

    if let Ok(ifs) = local_ip_address::list_afinet_netifas() {
        for (name, ip) in ifs {
            let IpAddr::V4(v4) = ip else { continue };
            if v4.is_loopback() || v4.is_link_local() {
                continue;
            }
            let addr_str = v4.to_string();
            let lower = name.to_lowercase();
            let is_virtual = addr_str.starts_with("192.168.56.")
                || lower.contains("virtual")
                || lower.contains("vbox")
                || lower.contains("wsl")
                || lower.contains("hyper-v")
                || lower.contains("docker")
                || lower.contains("vpn")
                || lower.contains("vethernet");
            if lower.contains("wi-fi") || lower.contains("wifi") || lower.contains("wlan") {
                preferred.insert(0, addr_str);
            } else if !is_virtual {
                preferred.push(addr_str);
            } else {
                fallback.push(addr_str);
            }
        }
    }

    if let Ok(IpAddr::V4(v4)) = local_ip_address::local_ip() {
        let s = v4.to_string();
        if !v4.is_loopback() && !v4.is_link_local() && !preferred.contains(&s) && !fallback.contains(&s) {
            preferred.push(s);
        }
    }

    preferred.extend(fallback);
    if preferred.is_empty() {
        preferred.push("127.0.0.1".to_string());
    }
    preferred.dedup();
    preferred
}

pub struct MdnsAdvertiser {
    daemon: Option<ServiceDaemon>,
}

impl MdnsAdvertiser {
    pub fn start(port: u16, pin: &str) -> Self {
        let Ok(daemon) = ServiceDaemon::new() else {
            return Self { daemon: None };
        };

        let ips = get_preferred_lan_ips();
        let host_ip = ips.first().cloned().unwrap_or_else(|| "127.0.0.1".to_string());
        let host_name = format!("pulsebridge-{pin}.local.");

        let mut props = HashMap::new();
        props.insert("pin".to_string(), pin.to_string());
        props.insert("ver".to_string(), "2".to_string());

        if let Ok(service) = ServiceInfo::new(
            "_pulsebridge._udp.local.",
            &format!("PulseBridge-{pin}"),
            &host_name,
            &host_ip,
            port,
            Some(props),
        ) {
            let _ = daemon.register(service);
        }

        Self {
            daemon: Some(daemon),
        }
    }
}

impl Drop for MdnsAdvertiser {
    fn drop(&mut self) {
        if let Some(d) = self.daemon.take() {
            let _ = d.shutdown();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preferred_lan_ips_excludes_link_local_and_moves_vbox_last() {
        let ips = get_preferred_lan_ips();
        assert!(!ips.is_empty());
        for ip in &ips {
            assert!(!ip.starts_with("169.254."), "link-local leaked: {ip}");
        }
        if ips.len() > 1 {
            assert!(
                !ips[0].starts_with("192.168.56."),
                "VirtualBox 192.168.56.x should not outrank physical LAN IP: {ips:?}"
            );
        }
    }
}

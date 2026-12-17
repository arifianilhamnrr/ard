use ard_proto::{default_profiles, ConnectionProfile, PairedHost};
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;

static STORAGE_DIR: Mutex<Option<PathBuf>> = Mutex::new(None);

pub fn set_storage_dir(dir: PathBuf) {
    let _ = fs::create_dir_all(&dir);
    *STORAGE_DIR.lock().unwrap() = Some(dir);
}

fn base_dir() -> PathBuf {
    STORAGE_DIR
        .lock()
        .unwrap()
        .clone()
        .unwrap_or_else(|| PathBuf::from("/data/local/tmp"))
}

fn profiles_path() -> PathBuf {
    base_dir().join("profiles.json")
}

fn paired_hosts_path() -> PathBuf {
    base_dir().join("paired_hosts.json")
}

fn client_id_path() -> PathBuf {
    base_dir().join("client_id.txt")
}

pub fn get_or_create_client_id() -> String {
    let path = client_id_path();
    if let Ok(existing) = fs::read_to_string(&path) {
        let trimmed = existing.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    let ts = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let id = format!("tab-{ts:016x}");
    let _ = fs::write(&path, &id);
    id
}

pub fn load_profiles() -> Vec<ConnectionProfile> {
    let path = profiles_path();
    if let Ok(raw) = fs::read_to_string(&path) {
        if let Ok(list) = serde_json::from_str::<Vec<ConnectionProfile>>(&raw) {
            if !list.is_empty() {
                return list;
            }
        }
    }
    let defaults = default_profiles();
    let _ = persist_profiles(&defaults);
    defaults
}

fn persist_profiles(profiles: &[ConnectionProfile]) -> Result<(), String> {
    let path = profiles_path();
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = path.with_extension("json.tmp");
    let json = serde_json::to_string_pretty(profiles).map_err(|e| e.to_string())?;
    fs::write(&tmp, json).map_err(|e| e.to_string())?;
    fs::rename(&tmp, &path).map_err(|e| e.to_string())?;
    Ok(())
}

pub fn upsert_profile(mut profile: ConnectionProfile) -> Result<Vec<ConnectionProfile>, String> {
    let mut profiles = load_profiles();
    if profile.id.trim().is_empty() {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        profile.id = format!("profile-{ts}");
    }
    if let Some(existing) = profiles.iter_mut().find(|p| p.id == profile.id) {
        *existing = profile;
    } else {
        profiles.push(profile);
    }
    persist_profiles(&profiles)?;
    Ok(profiles)
}

pub fn delete_profile(id: &str) -> Result<Vec<ConnectionProfile>, String> {
    let mut profiles = load_profiles();
    profiles.retain(|p| p.id != id);
    if profiles.is_empty() {
        profiles = default_profiles();
    }
    persist_profiles(&profiles)?;
    Ok(profiles)
}

pub fn duplicate_profile(id: &str) -> Result<Vec<ConnectionProfile>, String> {
    let mut profiles = load_profiles();
    if let Some(src) = profiles.iter().find(|p| p.id == id).cloned() {
        let ts = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let mut copy = src;
        copy.id = format!("profile-{ts}");
        copy.name = format!("{} (Copy)", copy.name);
        profiles.push(copy);
        persist_profiles(&profiles)?;
    }
    Ok(profiles)
}

/* ===================== PAIRED HOSTS ===================== */

pub fn load_paired_hosts() -> Vec<PairedHost> {
    let path = paired_hosts_path();
    if let Ok(raw) = fs::read_to_string(&path) {
        if let Ok(list) = serde_json::from_str::<Vec<PairedHost>>(&raw) {
            return list;
        }
    }
    Vec::new()
}

fn persist_paired_hosts(hosts: &[PairedHost]) -> Result<(), String> {
    let path = paired_hosts_path();
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = path.with_extension("json.tmp");
    let json = serde_json::to_string_pretty(hosts).map_err(|e| e.to_string())?;
    fs::write(&tmp, json).map_err(|e| e.to_string())?;
    fs::rename(&tmp, &path).map_err(|e| e.to_string())?;
    Ok(())
}

pub fn upsert_paired_host(host: PairedHost) -> Result<Vec<PairedHost>, String> {
    let mut hosts = load_paired_hosts();
    if let Some(existing) = hosts.iter_mut().find(|h| h.host_id == host.host_id) {
        *existing = host;
    } else {
        hosts.push(host);
    }
    persist_paired_hosts(&hosts)?;
    Ok(hosts)
}

pub fn delete_paired_host(host_id: &str) -> Result<Vec<PairedHost>, String> {
    let mut hosts = load_paired_hosts();
    hosts.retain(|h| h.host_id != host_id);
    persist_paired_hosts(&hosts)?;
    Ok(hosts)
}

pub fn find_paired_host(host_id: &str) -> Option<PairedHost> {
    if host_id.is_empty() {
        return None;
    }
    load_paired_hosts().into_iter().find(|h| h.host_id == host_id)
}

pub fn find_paired_host_by_ip(ip: &str) -> Option<PairedHost> {
    load_paired_hosts().into_iter().find(|h| h.last_ip == ip)
}

pub fn update_paired_host_ip(host_id: &str, ip: &str, port: u16) {
    if host_id.is_empty() || ip.is_empty() {
        return;
    }
    let mut hosts = load_paired_hosts();
    let mut changed = false;
    for h in &mut hosts {
        if h.host_id == host_id && (h.last_ip != ip || h.port != port) {
            h.last_ip = ip.to_string();
            h.port = port;
            changed = true;
        }
    }
    if changed {
        let _ = persist_paired_hosts(&hosts);
    }
}

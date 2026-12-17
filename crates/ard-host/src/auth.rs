use log::{info, warn};
use serde::{Deserialize, Serialize};
use std::fs;
use std::io::Read;
use std::path::PathBuf;
use std::sync::Mutex;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairedClient {
    pub client_id: String,
    pub client_name: String,
    pub token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct HostStateFile {
    host_id: String,
    paired_clients: Vec<PairedClient>,
}

pub struct AuthManager {
    state_path: PathBuf,
    pin: String,
    require_auth_lan: bool,
    inner: Mutex<HostStateFile>,
}

fn random_bytes(len: usize) -> Vec<u8> {
    let mut buf = vec![0u8; len];
    if let Ok(mut f) = fs::File::open("/dev/urandom") {
        if f.read_exact(&mut buf).is_ok() {
            return buf;
        }
    }
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    for (i, b) in buf.iter_mut().enumerate() {
        *b = ((nanos >> ((i % 16) * 8)) ^ (i as u128 * 37)) as u8;
    }
    buf
}

fn to_hex(bytes: &[u8]) -> String {
    let mut s = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        use std::fmt::Write;
        let _ = write!(&mut s, "{b:02x}");
    }
    s
}

fn generate_pin() -> String {
    let b = random_bytes(4);
    let n = u32::from_be_bytes([b[0], b[1], b[2], b[3]]) % 10_000;
    format!("{n:04}")
}

fn default_state_path() -> PathBuf {
    let home = std::env::var("HOME").unwrap_or_else(|_| "/tmp".into());
    PathBuf::from(home).join(".config/ard/host_state.json")
}

impl AuthManager {
    pub fn load_or_init(host_name: &str, custom_pin: Option<String>, require_auth_lan: bool) -> Self {
        let state_path = default_state_path();
        let state = match fs::read_to_string(&state_path)
            .ok()
            .and_then(|raw| serde_json::from_str::<HostStateFile>(&raw).ok())
        {
            Some(s) if !s.host_id.is_empty() => s,
            _ => {
                let id_hex = to_hex(&random_bytes(8));
                let clean_name: String = host_name
                    .chars()
                    .filter(|c| c.is_ascii_alphanumeric() || *c == '-')
                    .take(12)
                    .collect();
                let prefix = if clean_name.is_empty() { "ard" } else { &clean_name };
                let s = HostStateFile {
                    host_id: format!("{prefix}-{id_hex}"),
                    paired_clients: Vec::new(),
                };
                if let Some(parent) = state_path.parent() {
                    let _ = fs::create_dir_all(parent);
                }
                if let Ok(json) = serde_json::to_string_pretty(&s) {
                    let _ = fs::write(&state_path, json);
                }
                s
            }
        };

        let pin = custom_pin.unwrap_or_else(generate_pin);
        Self {
            state_path,
            pin,
            require_auth_lan,
            inner: Mutex::new(state),
        }
    }

    pub fn host_id(&self) -> String {
        self.inner.lock().unwrap().host_id.clone()
    }

    pub fn pin(&self) -> &str {
        &self.pin
    }

    pub fn paired_count(&self) -> usize {
        self.inner.lock().unwrap().paired_clients.len()
    }

    pub fn verify_lan_token(&self, token: &str) -> bool {
        if !self.require_auth_lan {
            return true;
        }
        if token.is_empty() {
            return false;
        }
        let guard = self.inner.lock().unwrap();
        guard.paired_clients.iter().any(|c| c.token == token)
    }

    pub fn pair_client(&self, client_id: &str, client_name: &str, pin: &str) -> Result<String, String> {
        if self.require_auth_lan && pin.trim() != self.pin {
            warn!("Rejected pairing attempt from '{client_name}' (wrong PIN)");
            return Err("Invalid pairing PIN".into());
        }
        let token = to_hex(&random_bytes(24));
        let mut guard = self.inner.lock().unwrap();
        if let Some(existing) = guard
            .paired_clients
            .iter_mut()
            .find(|c| !client_id.is_empty() && c.client_id == client_id)
        {
            existing.client_name = client_name.to_string();
            existing.token = token.clone();
        } else {
            guard.paired_clients.push(PairedClient {
                client_id: client_id.to_string(),
                client_name: client_name.to_string(),
                token: token.clone(),
            });
        }
        if let Some(parent) = self.state_path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        if let Ok(json) = serde_json::to_string_pretty(&*guard) {
            let tmp = self.state_path.with_extension("json.tmp");
            if fs::write(&tmp, json).is_ok() {
                let _ = fs::rename(&tmp, &self.state_path);
            }
        }
        info!(
            "Paired client '{}' ({}) successfully (total paired: {})",
            client_name,
            client_id,
            guard.paired_clients.len()
        );
        Ok(token)
    }
}

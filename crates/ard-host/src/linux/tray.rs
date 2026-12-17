use ksni::menu::*;
use ksni::{Icon, MenuItem, Tray, TrayService};
use log::{info, warn};
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone)]
pub struct TrayStatus {
    pub host_id: String,
    pub host_name: String,
    pub port: u16,
    pub pin: String,
    pub paired_count: usize,
    pub connected_client: Option<String>,
    pub stream_summary: String,
}

#[derive(Clone)]
pub struct TrayController {
    status: Arc<Mutex<TrayStatus>>,
    handle: Option<ksni::Handle<ArdTray>>,
}

impl TrayController {
    pub fn disabled(status: TrayStatus) -> Self {
        Self {
            status: Arc::new(Mutex::new(status)),
            handle: None,
        }
    }

    pub fn spawn(
        initial: TrayStatus,
        active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>>,
    ) -> Self {
        let status = Arc::new(Mutex::new(initial));
        let tray = ArdTray {
            status: status.clone(),
            active_cancel,
        };
        let service = TrayService::new(tray);
        let handle = service.handle();
        service.spawn();
        info!("System tray icon registered (StatusNotifierItem)");
        Self {
            status,
            handle: Some(handle),
        }
    }

    pub fn update<F: FnOnce(&mut TrayStatus)>(&self, f: F) {
        {
            let mut guard = self.status.lock().unwrap();
            f(&mut guard);
        }
        if let Some(h) = &self.handle {
            h.update(|_| {});
        }
    }
}

struct ArdTray {
    status: Arc<Mutex<TrayStatus>>,
    active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>>,
}

/// Generate a crisp 32x32 ARGB32 monitor icon directly in memory (zero external asset issues).
fn make_monitor_icon(connected: bool) -> Icon {
    let size = 32usize;
    let mut data = vec![0u8; size * size * 4]; // ARGB32 big-endian per ksni spec

    let set_px = |buf: &mut [u8], x: usize, y: usize, a: u8, r: u8, g: u8, b: u8| {
        if x < size && y < size {
            let idx = (y * size + x) * 4;
            buf[idx] = a;
            buf[idx + 1] = r;
            buf[idx + 2] = g;
            buf[idx + 3] = b;
        }
    };

    // Accent color: mint green when connected, cyan when listening
    let (ar, ag, ab) = if connected {
        (0x34, 0xD3, 0x99)
    } else {
        (0x38, 0xBD, 0xF8)
    };

    // Outer display bezel (x: 2..30, y: 4..24)
    for y in 4..24 {
        for x in 2..30 {
            let corner = (x == 2 || x == 29) && (y == 4 || y == 23);
            if corner {
                continue;
            }
            let border = x == 2 || x == 3 || x == 28 || x == 29 || y == 4 || y == 5 || y == 22 || y == 23;
            if border {
                set_px(&mut data, x, y, 255, ar, ag, ab);
            } else {
                // Dark obsidian screen fill
                set_px(&mut data, x, y, 255, 0x0E, 0x14, 0x1E);
            }
        }
    }

    // Center live indicator dot inside screen
    for y in 11..17 {
        for x in 13..19 {
            let dx = x as i32 - 15;
            let dy = y as i32 - 13;
            if dx * dx + dy * dy <= 7 {
                set_px(&mut data, x, y, 255, ar, ag, ab);
            }
        }
    }

    // Stand neck & base
    for y in 24..27 {
        for x in 14..18 {
            set_px(&mut data, x, y, 255, ar, ag, ab);
        }
    }
    for y in 27..29 {
        for x in 9..23 {
            set_px(&mut data, x, y, 255, ar, ag, ab);
        }
    }

    Icon {
        width: size as i32,
        height: size as i32,
        data,
    }
}

impl Tray for ArdTray {
    fn id(&self) -> String {
        "ard-host".into()
    }

    fn title(&self) -> String {
        let s = self.status.lock().unwrap();
        if let Some(client) = &s.connected_client {
            format!("ARD Display · Connected ({client})")
        } else {
            format!("ARD Display · Listening (:{} | PIN {})", s.port, s.pin)
        }
    }

    fn icon_pixmap(&self) -> Vec<Icon> {
        let connected = self.status.lock().unwrap().connected_client.is_some();
        vec![make_monitor_icon(connected)]
    }

    fn tool_tip(&self) -> ksni::ToolTip {
        let s = self.status.lock().unwrap();
        let desc = if let Some(client) = &s.connected_client {
            format!("Connected: {client}\n{}", s.stream_summary)
        } else {
            format!(
                "Listening on port {} (USB + Wi-Fi)\nPairing PIN: {}  |  Paired: {}",
                s.port, s.pin, s.paired_count
            )
        };
        ksni::ToolTip {
            title: "ARD Display Host".into(),
            description: desc,
            ..Default::default()
        }
    }

    fn menu(&self) -> Vec<MenuItem<Self>> {
        let s = self.status.lock().unwrap().clone();
        let is_connected = s.connected_client.is_some();
        let status_label = if let Some(client) = &s.connected_client {
            format!("● Connected: {client} ({})", s.stream_summary)
        } else {
            format!("○ Listening on :{} (USB + Wi-Fi)", s.port)
        };
        let pin_for_copy = s.pin.clone();

        vec![
            StandardItem {
                label: status_label,
                enabled: false,
                ..Default::default()
            }
            .into(),
            StandardItem {
                label: format!("Copy Pairing PIN: {}", s.pin),
                activate: Box::new(move |_| {
                    if let Ok(mut child) = Command::new("wl-copy")
                        .stdin(std::process::Stdio::piped())
                        .spawn()
                    {
                        if let Some(mut stdin) = child.stdin.take() {
                            use std::io::Write;
                            let _ = stdin.write_all(pin_for_copy.as_bytes());
                        }
                        let _ = child.wait();
                    }
                    let _ = Command::new("notify-send")
                        .args([
                            "ARD Display",
                            &format!("Pairing PIN copied: {pin_for_copy}"),
                        ])
                        .spawn();
                }),
                ..Default::default()
            }
            .into(),
            StandardItem {
                label: format!("Host ID: {} ({} paired)", s.host_id, s.paired_count),
                enabled: false,
                ..Default::default()
            }
            .into(),
            MenuItem::Separator,
            StandardItem {
                label: "Disconnect Active Client".into(),
                enabled: is_connected,
                activate: Box::new(|this: &mut Self| {
                    if let Some(flag) = this.active_cancel.lock().unwrap().as_ref() {
                        flag.store(true, Ordering::SeqCst);
                    }
                }),
                ..Default::default()
            }
            .into(),
            StandardItem {
                label: "Restart ARD Host Service".into(),
                activate: Box::new(|_| {
                    let res = Command::new("systemctl")
                        .args(["--user", "restart", "ard-host.service"])
                        .spawn();
                    if res.is_err() {
                        warn!("Could not restart ard-host.service via systemctl");
                    }
                }),
                ..Default::default()
            }
            .into(),
            StandardItem {
                label: "Quit ARD Host".into(),
                activate: Box::new(|_| {
                    info!("Quit requested from system tray");
                    std::process::exit(0);
                }),
                ..Default::default()
            }
            .into(),
        ]
    }
}

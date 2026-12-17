use log::{info, warn};
use serde::Deserialize;
use std::process::Command;
use std::thread;
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Deserialize)]
pub struct HyprMonitor {
    pub name: String,
    pub width: u32,
    pub height: u32,
    pub x: i32,
    pub y: i32,
    pub scale: f32,
    #[serde(rename = "refreshRate")]
    pub refresh_rate: f32,
}

pub fn query_monitor(output_name: &str) -> Option<HyprMonitor> {
    let out = Command::new("hyprctl")
        .args(["monitors", "-j"])
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let monitors: Vec<HyprMonitor> = serde_json::from_slice(&out.stdout).ok()?;
    monitors.into_iter().find(|m| m.name == output_name)
}

pub fn ensure_headless_output(output_name: &str) -> Result<HyprMonitor, String> {
    if let Some(m) = query_monitor(output_name) {
        return Ok(m);
    }

    info!("Output {output_name} not found; creating Hyprland headless output...");
    let status = Command::new("hyprctl")
        .args(["output", "create", "headless", output_name])
        .status()
        .map_err(|e| format!("Failed to invoke hyprctl: {e}"))?;
    if !status.success() {
        return Err(format!("hyprctl output create headless {output_name} failed"));
    }

    let deadline = Instant::now() + Duration::from_secs(2);
    while Instant::now() < deadline {
        if let Some(m) = query_monitor(output_name) {
            return Ok(m);
        }
        thread::sleep(Duration::from_millis(50));
    }
    Err(format!("Timed out waiting for headless output {output_name}"))
}

/// Dynamically resize/rotate `output_name` on Hyprland while keeping its existing X/Y position.
pub fn configure_monitor(
    output_name: &str,
    width: u32,
    height: u32,
    fps: u32,
    scale: f32,
) -> Result<HyprMonitor, String> {
    let existing = ensure_headless_output(output_name)?;
    let scale = scale.clamp(0.5, 4.0);
    let pos_x = existing.x;
    let pos_y = existing.y;

    let need_change = existing.width != width
        || existing.height != height
        || (existing.refresh_rate - fps as f32).abs() > 1.0
        || (existing.scale - scale).abs() > 0.02;

    if !need_change {
        return Ok(existing);
    }

    let lua_cmd = format!(
        "hl.monitor({{ output = \"{output_name}\", mode = \"{width}x{height}@{fps}\", position = \"{pos_x}x{pos_y}\", scale = {scale:.2} }})"
    );
    let legacy_spec = format!("{output_name},{width}x{height}@{fps},{pos_x}x{pos_y},{scale:.2}");
    info!("Applying Hyprland monitor mode: {width}x{height}@{fps} pos={pos_x}x{pos_y} scale={scale:.2}");

    // Hyprland 0.57+ Lua config uses `hyprctl eval "hl.monitor(...)"`, classic uses `hyprctl keyword monitor ...`
    let eval_ok = Command::new("hyprctl")
        .args(["eval", &lua_cmd])
        .output()
        .map(|o| o.status.success() && !String::from_utf8_lossy(&o.stdout).to_lowercase().contains("unknown"))
        .unwrap_or(false);

    if !eval_ok {
        let out = Command::new("hyprctl")
            .args(["keyword", "monitor", &legacy_spec])
            .output()
            .map_err(|e| format!("Failed to run hyprctl keyword monitor: {e}"))?;
        if !out.status.success() {
            let stderr = String::from_utf8_lossy(&out.stderr);
            return Err(format!("hyprctl keyword monitor failed: {stderr}"));
        }
    }

    // Wait briefly until Hyprland reports the updated dimensions
    let deadline = Instant::now() + Duration::from_millis(800);
    while Instant::now() < deadline {
        if let Some(m) = query_monitor(output_name) {
            if m.width == width && m.height == height {
                info!("Hyprland monitor {output_name} confirmed at {}x{}@{:.0}Hz", m.width, m.height, m.refresh_rate);
                return Ok(m);
            }
        }
        thread::sleep(Duration::from_millis(20));
    }

    if let Some(m) = query_monitor(output_name) {
        warn!(
            "Monitor {} reports {}x{} after resize request {}x{}",
            output_name, m.width, m.height, width, height
        );
        return Ok(m);
    }
    Err(format!("Monitor {output_name} vanished after resize"))
}

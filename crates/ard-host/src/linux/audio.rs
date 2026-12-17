use ard_proto::{AudioConfigMsg, AudioMode, Message};
use log::{info, warn};
use std::ffi::CString;
use std::os::raw::{c_char, c_int};
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::SyncSender;
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

#[repr(C)]
struct ArdAudioCapRaw {
    _private: [u8; 0],
}

extern "C" {
    fn ard_audio_open(
        source_name: *const c_char,
        channels: c_int,
        bitrate_kbps: c_int,
    ) -> *mut ArdAudioCapRaw;
    fn ard_audio_read_opus(cap: *mut ArdAudioCapRaw, out_buf: *mut u8, out_cap: c_int) -> c_int;
    fn ard_audio_close(cap: *mut ArdAudioCapRaw);
}

struct VirtualSinkGuard {
    module_id: Option<String>,
    previous_default_sink: Option<String>,
}

impl VirtualSinkGuard {
    fn create(mode: AudioMode) -> Result<(Self, String), String> {
        let prev = Command::new("pactl")
            .arg("get-default-sink")
            .output()
            .ok()
            .filter(|o| o.status.success())
            .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_string())
            .filter(|s| !s.is_empty() && s != "ard_virtual_sink");

        // Clean any leftover ard_virtual_sink from an unclean exit
        if let Ok(out) = Command::new("pactl").args(["list", "short", "modules"]).output() {
            let txt = String::from_utf8_lossy(&out.stdout);
            for line in txt.lines() {
                if line.contains("sink_name=ard_virtual_sink") {
                    if let Some(id) = line.split_whitespace().next() {
                        let _ = Command::new("pactl").args(["unload-module", id]).output();
                    }
                }
            }
        }

        let (channels, cmap, desc) = match mode {
            AudioMode::Surround51 => (
                "6",
                "front-left,front-right,front-center,lfe,rear-left,rear-right",
                "ARD_Surround_5.1",
            ),
            AudioMode::Surround71 => (
                "8",
                "front-left,front-right,front-center,lfe,rear-left,rear-right,side-left,side-right",
                "ARD_Surround_7.1",
            ),
            _ => ("2", "front-left,front-right", "ARD_Stereo"),
        };

        let out = Command::new("pactl")
            .args([
                "load-module",
                "module-null-sink",
                "sink_name=ard_virtual_sink",
                &format!("sink_properties=device.description={desc}"),
                &format!("channels={channels}"),
                &format!("channel_map={cmap}"),
                "rate=48000",
            ])
            .output()
            .map_err(|e| format!("Failed invoking pactl: {e}"))?;

        if !out.status.success() {
            return Err(format!(
                "pactl load-module failed: {}",
                String::from_utf8_lossy(&out.stderr)
            ));
        }

        let module_id = String::from_utf8_lossy(&out.stdout).trim().to_string();
        let _ = Command::new("pactl")
            .args(["set-default-sink", "ard_virtual_sink"])
            .output();
        move_all_sink_inputs("ard_virtual_sink");
        // Small settle time so PipeWire registers ard_virtual_sink.monitor
        thread::sleep(Duration::from_millis(80));

        info!(
            "Created virtual PipeWire sink '{}' ({}ch, module={})",
            desc, channels, module_id
        );

        Ok((
            Self {
                module_id: Some(module_id),
                previous_default_sink: prev,
            },
            "ard_virtual_sink.monitor".to_string(),
        ))
    }
}

impl Drop for VirtualSinkGuard {
    fn drop(&mut self) {
        if let Some(prev) = &self.previous_default_sink {
            let _ = Command::new("pactl")
                .args(["set-default-sink", prev])
                .output();
            move_all_sink_inputs(prev);
            info!("Restored host default audio sink to '{prev}'");
        }
        if let Some(id) = &self.module_id {
            let _ = Command::new("pactl").args(["unload-module", id]).output();
        }
    }
}

fn move_all_sink_inputs(target_sink: &str) {
    if let Ok(out) = Command::new("pactl")
        .args(["list", "short", "sink-inputs"])
        .output()
    {
        for line in String::from_utf8_lossy(&out.stdout).lines() {
            if let Some(id) = line.split_whitespace().next() {
                let _ = Command::new("pactl")
                    .args(["move-sink-input", id, target_sink])
                    .output();
            }
        }
    }
}

fn default_monitor_source() -> String {
    if let Ok(out) = Command::new("pactl").arg("get-default-sink").output() {
        if out.status.success() {
            let sink = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !sink.is_empty() {
                return format!("{sink}.monitor");
            }
        }
    }
    "@DEFAULT_MONITOR@".to_string()
}

pub struct AudioStreamer {
    stop: Arc<AtomicBool>,
    join: Option<JoinHandle<()>>,
}

impl AudioStreamer {
    pub fn start(
        mode: AudioMode,
        mute_host: bool,
        tx: SyncSender<Message>,
    ) -> Result<Option<Self>, String> {
        if mode == AudioMode::Off {
            return Ok(None);
        }

        let channels = mode.channels();
        let bitrate = mode.bitrate_kbps();

        // Surround 5.1/7.1 or mute_host creates a dedicated PipeWire virtual sink (just like Sunshine!)
        let use_virtual_sink = mute_host || channels > 2;
        let (sink_guard, source_name) = if use_virtual_sink {
            match VirtualSinkGuard::create(mode) {
                Ok((g, src)) => (Some(g), src),
                Err(e) => {
                    warn!("Virtual audio sink creation failed ({e}); capturing default monitor");
                    (None, default_monitor_source())
                }
            }
        } else {
            (None, default_monitor_source())
        };

        let _ = tx.send(Message::AudioConfig(AudioConfigMsg {
            codec: "opus".into(),
            sample_rate: 48_000,
            channels,
            bitrate_kbps: bitrate,
            frame_ms: 10,
        }));

        let stop = Arc::new(AtomicBool::new(false));
        let stop_bg = stop.clone();

        let join = thread::Builder::new()
            .name("ard-audio".into())
            .spawn(move || {
                let _guard = sink_guard;
                let c_src = CString::new(source_name.as_str()).unwrap();
                let cap = unsafe {
                    ard_audio_open(c_src.as_ptr(), channels as c_int, bitrate as c_int)
                };
                if cap.is_null() {
                    warn!("Could not open PipeWire/PulseAudio source '{source_name}'");
                    return;
                }
                info!(
                    "Audio streaming active: {:?} ({}ch Opus {}kbps 10ms) from '{}'",
                    mode, channels, bitrate, source_name
                );

                let mut out_buf = vec![0u8; 4096];
                let mut seq: u32 = 0;
                let start = Instant::now();

                while !stop_bg.load(Ordering::Relaxed) {
                    let n = unsafe {
                        ard_audio_read_opus(cap, out_buf.as_mut_ptr(), out_buf.len() as c_int)
                    };
                    if n <= 0 {
                        if stop_bg.load(Ordering::Relaxed) {
                            break;
                        }
                        thread::sleep(Duration::from_millis(10));
                        continue;
                    }
                    seq = seq.wrapping_add(1);
                    let pts_us = start.elapsed().as_micros() as u64;
                    let msg = Message::AudioFrame {
                        seq,
                        pts_us,
                        data: out_buf[..n as usize].to_vec(),
                    };
                    if tx.try_send(msg).is_err() {
                        // Drop audio frame if socket is congested rather than stalling video
                    }
                }

                unsafe { ard_audio_close(cap) };
                info!("Audio streaming stopped");
            })
            .map_err(|e| e.to_string())?;

        Ok(Some(Self {
            stop,
            join: Some(join),
        }))
    }
}

impl Drop for AudioStreamer {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }
}

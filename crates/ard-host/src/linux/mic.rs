use log::{info, warn};
use std::ffi::CString;
use std::os::raw::{c_char, c_int};
use std::process::Command;
use std::sync::mpsc::{self, SyncSender, TrySendError};
use std::thread::{self, JoinHandle};

const VIRTUAL_MIC_SINK: &str = "ard_mic_sink";
const VIRTUAL_MIC_SOURCE: &str = "ard_tablet_mic";

#[repr(C)]
struct ArdMicOutRaw {
    _private: [u8; 0],
}

extern "C" {
    fn ard_mic_open(
        sink_name: *const c_char,
        sample_rate: c_int,
        channels: c_int,
    ) -> *mut ArdMicOutRaw;
    fn ard_mic_write(m: *mut ArdMicOutRaw, pcm: *const u8, len: c_int) -> c_int;
    fn ard_mic_close(m: *mut ArdMicOutRaw);
}

fn pactl_output(args: &[&str]) -> Option<String> {
    let out = Command::new("pactl").args(args).output().ok()?;
    if out.status.success() {
        Some(String::from_utf8_lossy(&out.stdout).trim().to_string())
    } else {
        None
    }
}

fn cleanup_stale_mic_modules() {
    let Some(list) = pactl_output(&["list", "short", "modules"]) else {
        return;
    };
    for line in list.lines() {
        if line.contains(VIRTUAL_MIC_SOURCE) || line.contains(VIRTUAL_MIC_SINK) {
            if let Some(id) = line.split_whitespace().next() {
                let _ = Command::new("pactl").args(["unload-module", id]).output();
            }
        }
    }
}

pub struct LinuxMicSink {
    tx: Option<SyncSender<Vec<u8>>>,
    worker: Option<JoinHandle<()>>,
    sink_mod_id: Option<String>,
    src_mod_id: Option<String>,
    prev_default_source: Option<String>,
}

impl LinuxMicSink {
    pub fn start(sample_rate: u32, channels: u8) -> Result<Self, String> {
        let rate = sample_rate.clamp(8000, 96000);
        let ch = channels.clamp(1, 2);

        cleanup_stale_mic_modules();

        let prev_default_source = pactl_output(&["get-default-source"])
            .filter(|s| !s.is_empty() && s != VIRTUAL_MIC_SOURCE && !s.contains(VIRTUAL_MIC_SINK));

        let rate_arg = format!("rate={rate}");
        let ch_arg = format!("channels={ch}");

        let sink_mod_id = pactl_output(&[
            "load-module",
            "module-null-sink",
            &format!("sink_name={VIRTUAL_MIC_SINK}"),
            "sink_properties=device.description=ARD_Mic_Feed",
            &rate_arg,
            &ch_arg,
            "format=s16le",
        ])
        .ok_or_else(|| "Failed to load PipeWire/PulseAudio module-null-sink for ARD Mic".to_string())?;

        let src_mod_id = match pactl_output(&[
            "load-module",
            "module-remap-source",
            &format!("master={VIRTUAL_MIC_SINK}.monitor"),
            &format!("source_name={VIRTUAL_MIC_SOURCE}"),
            "source_properties=device.description=ARD_Tablet_Mic",
            &rate_arg,
            &ch_arg,
            "format=s16le",
        ]) {
            Some(id) => id,
            None => {
                let _ = Command::new("pactl")
                    .args(["unload-module", &sink_mod_id])
                    .output();
                return Err(
                    "Failed to load PipeWire/PulseAudio module-remap-source for ARD Mic".into(),
                );
            }
        };

        // Route default microphone (including Waydroid & desktop apps) to ARD_Tablet_Mic
        let _ = Command::new("pactl")
            .args(["set-default-source", VIRTUAL_MIC_SOURCE])
            .output();

        let c_sink = CString::new(VIRTUAL_MIC_SINK).unwrap();
        let raw = unsafe { ard_mic_open(c_sink.as_ptr(), rate as c_int, ch as c_int) };
        if raw.is_null() {
            let _ = Command::new("pactl")
                .args(["unload-module", &src_mod_id])
                .output();
            let _ = Command::new("pactl")
                .args(["unload-module", &sink_mod_id])
                .output();
            if let Some(ref prev) = prev_default_source {
                let _ = Command::new("pactl")
                    .args(["set-default-source", prev])
                    .output();
            }
            return Err("Failed to open PulseAudio playback stream to ard_mic_sink".into());
        }

        let (tx, rx) = mpsc::sync_channel::<Vec<u8>>(16);
        let raw_addr = raw as usize;
        let worker = thread::Builder::new()
            .name("ard-mic-out".into())
            .spawn(move || {
                let ptr = raw_addr as *mut ArdMicOutRaw;
                while let Ok(pcm) = rx.recv() {
                    if !pcm.is_empty() {
                        let r = unsafe { ard_mic_write(ptr, pcm.as_ptr(), pcm.len() as c_int) };
                        if r < 0 {
                            warn!("ARD virtual mic write error");
                            break;
                        }
                    }
                }
                unsafe { ard_mic_close(ptr) };
            })
            .map_err(|e| format!("Failed to spawn mic worker thread: {e}"))?;

        info!(
            "Linux virtual microphone active: '{}' ({}Hz {}ch PCM16, default source switched)",
            VIRTUAL_MIC_SOURCE, rate, ch
        );

        Ok(Self {
            tx: Some(tx),
            worker: Some(worker),
            sink_mod_id: Some(sink_mod_id),
            src_mod_id: Some(src_mod_id),
            prev_default_source,
        })
    }

    pub fn submit_pcm16(&mut self, data: &[u8]) {
        if let Some(ref tx) = self.tx {
            match tx.try_send(data.to_vec()) {
                Ok(()) => {}
                Err(TrySendError::Full(_)) => {
                    // Drop oldest/overflow packet to preserve low latency
                }
                Err(TrySendError::Disconnected(_)) => {}
            }
        }
    }
}

impl Drop for LinuxMicSink {
    fn drop(&mut self) {
        drop(self.tx.take());
        if let Some(h) = self.worker.take() {
            let _ = h.join();
        }
        if let Some(ref prev) = self.prev_default_source {
            let _ = Command::new("pactl")
                .args(["set-default-source", prev])
                .output();
            info!("Restored host default audio source to '{}'", prev);
        }
        if let Some(ref id) = self.src_mod_id {
            let _ = Command::new("pactl").args(["unload-module", id]).output();
        }
        if let Some(ref id) = self.sink_mod_id {
            let _ = Command::new("pactl").args(["unload-module", id]).output();
        }
        info!("Linux virtual microphone '{}' stopped", VIRTUAL_MIC_SOURCE);
    }
}

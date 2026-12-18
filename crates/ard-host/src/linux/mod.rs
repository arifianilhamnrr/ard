pub mod audio;
pub mod camera;
pub mod capture;
pub mod encoder;
pub mod hyprland;
pub mod input;
pub mod mic;
pub mod tray;

use std::fs::{self, File, OpenOptions};
use std::io::Read;
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::io::AsRawFd;
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, AtomicU8, Ordering};
use std::sync::mpsc::{self, Receiver, SyncSender};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use log::{debug, info, warn};

use crate::backend::{BackendConfig, EncodedFrame, InputCommand, StreamParams, StreamSession};
use crate::linux::capture::{OwnedCapturedFrame, WaylandCapturer};
use crate::linux::encoder::VaapiEncoder;

pub use crate::linux::input::InputHandle as PlatformInputHandle;

pub fn init_environment(cfg: &BackendConfig) {
    if let Err(e) = hyprland::ensure_headless_output(&cfg.output_name) {
        warn!("Initial Hyprland headless check warning: {e}");
    }
    camera::ensure_standby_started();
}

pub fn spawn_input(cfg: &BackendConfig) -> PlatformInputHandle {
    input::spawn_input_thread(cfg.output_name.clone())
}

/// Zero-overhead Linux sysfs reader for live laptop CPU/GPU temperature, power (W), and GPU load.
pub fn read_host_telemetry() -> ard_proto::HostStatsMsg {
    let mut stats = ard_proto::HostStatsMsg::default();
    if let Ok(entries) = fs::read_dir("/sys/class/hwmon") {
        for entry in entries.flatten() {
            let dir = entry.path();
            let name = fs::read_to_string(dir.join("name"))
                .unwrap_or_default()
                .trim()
                .to_ascii_lowercase();
            if name.contains("k10temp") || name.contains("coretemp") || name.contains("zenpower") || name.contains("acpitz") {
                if let Ok(raw) = fs::read_to_string(dir.join("temp1_input")) {
                    if let Ok(mc) = raw.trim().parse::<f32>() {
                        if stats.cpu_temp_c <= 0.0 || name.contains("k10temp") || name.contains("coretemp") {
                            stats.cpu_temp_c = mc / 1000.0;
                        }
                    }
                }
            }
            if name.contains("amdgpu") || name.contains("nouveau") || name.contains("i915") || name.contains("xe") {
                if let Ok(raw) = fs::read_to_string(dir.join("temp1_input")) {
                    if let Ok(mc) = raw.trim().parse::<f32>() {
                        stats.gpu_temp_c = mc / 1000.0;
                    }
                }
                for pfile in ["power1_average", "power1_input"] {
                    if let Ok(raw) = fs::read_to_string(dir.join(pfile)) {
                        if let Ok(uw) = raw.trim().parse::<f32>() {
                            stats.power_w = uw / 1_000_000.0;
                            break;
                        }
                    }
                }
            }
        }
    }
    if let Ok(entries) = fs::read_dir("/sys/class/drm") {
        for entry in entries.flatten() {
            let busy_path = entry.path().join("device/gpu_busy_percent");
            if let Ok(raw) = fs::read_to_string(&busy_path) {
                if let Ok(pct) = raw.trim().parse::<u8>() {
                    stats.gpu_busy_pct = pct;
                    break;
                }
            }
        }
    }
    stats
}

struct WakeSignal {
    lock: Mutex<u64>,
    cv: Condvar,
}

impl WakeSignal {
    fn new() -> Self {
        Self {
            lock: Mutex::new(0),
            cv: Condvar::new(),
        }
    }

    fn generation(&self) -> u64 {
        *self.lock.lock().unwrap()
    }

    fn wake(&self) {
        let mut g = self.lock.lock().unwrap();
        *g = g.wrapping_add(1);
        self.cv.notify_all();
    }

    fn wait_timeout(&self, dur: Duration, expected_gen: u64) {
        let g = self.lock.lock().unwrap();
        if *g != expected_gen {
            return;
        }
        let _ = self.cv.wait_timeout(g, dur);
    }
}

fn should_watch_input_device(ev_name: &str) -> bool {
    let sys_path = format!("/sys/class/input/{ev_name}/device/name");
    let Ok(name) = fs::read_to_string(sys_path) else {
        return false;
    };
    let lower = name.trim().to_ascii_lowercase();
    let skip_keywords = [
        "lid switch",
        "sleep button",
        "power button",
        "video bus",
        "pc speaker",
        "hd-audio",
        "hdmi",
        "audio",
        "mic",
        "accelerometer",
        "sensor",
        "ard ",
    ];
    !skip_keywords.iter().any(|k| lower.contains(k))
}

fn open_local_input_devices() -> Vec<(String, File)> {
    let mut out = Vec::new();
    let Ok(entries) = fs::read_dir("/dev/input") else {
        return out;
    };
    for entry in entries.flatten() {
        let fname = entry.file_name();
        let Some(name_str) = fname.to_str() else {
            continue;
        };
        if !name_str.starts_with("event") {
            continue;
        }
        if !should_watch_input_device(name_str) {
            continue;
        }
        if let Ok(f) = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_NONBLOCK | libc::O_CLOEXEC)
            .open(entry.path())
        {
            out.push((name_str.to_string(), f));
        }
    }
    out
}

fn spawn_local_input_watcher(
    stop: Arc<AtomicBool>,
    epoch: Instant,
    active_until_ms: Arc<AtomicU64>,
    idle_level: Arc<AtomicU8>,
    static_streak: Arc<AtomicU32>,
    wake_sig: Arc<WakeSignal>,
) -> Option<JoinHandle<()>> {
    let initial = open_local_input_devices();
    if initial.is_empty() {
        debug!("Local /dev/input/event* watcher inactive (no readable input devices)");
        return None;
    }
    info!(
        "Local HID activity watcher active on {} input devices (instant wakeup on physical mouse/keyboard)",
        initial.len()
    );

    thread::Builder::new()
        .name("ard-local-input".into())
        .spawn(move || {
            let mut devs = initial;
            let mut last_rescan = Instant::now();
            // Linux struct input_event on 64-bit: timeval(16) + type(2) + code(2) + value(4) = 24 bytes
            let ev_size = std::mem::size_of::<libc::timeval>() + 8;
            let mut buf = vec![0u8; ev_size * 32];

            while !stop.load(Ordering::Relaxed) {
                if devs.is_empty() || last_rescan.elapsed() >= Duration::from_secs(8) {
                    let fresh = open_local_input_devices();
                    if fresh.len() != devs.len() {
                        debug!("Local input watcher rescanned: {} devices", fresh.len());
                        devs = fresh;
                    }
                    last_rescan = Instant::now();
                }

                if devs.is_empty() {
                    thread::sleep(Duration::from_millis(250));
                    continue;
                }

                let mut pfds: Vec<libc::pollfd> = devs
                    .iter()
                    .map(|(_, f)| libc::pollfd {
                        fd: f.as_raw_fd(),
                        events: libc::POLLIN,
                        revents: 0,
                    })
                    .collect();

                let rc = unsafe { libc::poll(pfds.as_mut_ptr(), pfds.len() as libc::nfds_t, 250) };
                if rc <= 0 {
                    continue;
                }

                let mut pointer_activity = false;
                let mut key_activity = false;
                let mut need_rescan = false;

                for (idx, pfd) in pfds.iter().enumerate() {
                    if (pfd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) != 0 {
                        need_rescan = true;
                        continue;
                    }
                    if (pfd.revents & libc::POLLIN) == 0 {
                        continue;
                    }
                    loop {
                        match devs[idx].1.read(&mut buf) {
                            Ok(n) if n >= ev_size => {
                                let tv_len = std::mem::size_of::<libc::timeval>();
                                for chunk in buf[..n].chunks_exact(ev_size) {
                                    let ev_type =
                                        u16::from_ne_bytes([chunk[tv_len], chunk[tv_len + 1]]);
                                    if ev_type == 2 || ev_type == 3 {
                                        pointer_activity = true;
                                    } else if ev_type == 1 {
                                        key_activity = true;
                                    }
                                }
                            }
                            _ => break,
                        }
                    }
                }

                if pointer_activity || key_activity {
                    let hold_ms = if pointer_activity { 600 } else { 400 };
                    let target = epoch.elapsed().as_millis() as u64 + hold_ms;
                    active_until_ms.fetch_max(target, Ordering::Relaxed);
                    static_streak.store(0, Ordering::Relaxed);
                    if idle_level.swap(0, Ordering::Relaxed) != 0 {
                        wake_sig.wake();
                    }
                }

                if need_rescan {
                    devs = open_local_input_devices();
                    last_rescan = Instant::now();
                }
            }
        })
        .ok()
}

struct CapturePipeline {
    stop: Arc<AtomicBool>,
    disable_dmabuf: Arc<AtomicBool>,
    active_until_ms: Arc<AtomicU64>,
    idle_level: Arc<AtomicU8>, // 0 = full FPS, 1 = cruise (24 FPS), 2 = low (6 FPS), 3 = deep static (3 FPS)
    static_streak: Arc<AtomicU32>,
    wake_sig: Arc<WakeSignal>,
    epoch: Instant,
    ready_rx: Receiver<OwnedCapturedFrame>,
    free_tx: SyncSender<usize>,
    join: Option<JoinHandle<()>>,
    input_watch_join: Option<JoinHandle<()>>,
}

impl CapturePipeline {
    fn start(
        output_name: String,
        render_node: String,
        prefer_dmabuf: bool,
        target_fps: u32,
    ) -> Result<Self, String> {
        let mut capturer = WaylandCapturer::new(&output_name, &render_node, prefer_dmabuf)?;

        let epoch = Instant::now();
        let stop = Arc::new(AtomicBool::new(false));
        let disable_dmabuf = Arc::new(AtomicBool::new(false));
        let active_until_ms = Arc::new(AtomicU64::new(1200));
        let idle_level = Arc::new(AtomicU8::new(0));
        let static_streak = Arc::new(AtomicU32::new(0));
        let wake_sig = Arc::new(WakeSignal::new());

        let (ready_tx, ready_rx) = mpsc::sync_channel::<OwnedCapturedFrame>(2);
        let (free_tx, free_rx) = mpsc::sync_channel::<usize>(2);
        let _ = free_tx.send(0);
        let _ = free_tx.send(1);

        let input_watch_join = spawn_local_input_watcher(
            stop.clone(),
            epoch,
            active_until_ms.clone(),
            idle_level.clone(),
            static_streak.clone(),
            wake_sig.clone(),
        );

        let stop_bg = stop.clone();
        let nodma_bg = disable_dmabuf.clone();
        let active_bg = active_until_ms.clone();
        let idle_bg = idle_level.clone();
        let wake_bg = wake_sig.clone();
        let free_tx_bg = free_tx.clone();
        let frame_interval = Duration::from_secs_f64(1.0 / target_fps.clamp(15, 144) as f64);

        let join = thread::Builder::new()
            .name("ard-capture".into())
            .spawn(move || {
                let mut next_tick = Instant::now();
                let mut prime_left: u32 = 2;

                while !stop_bg.load(Ordering::Relaxed) {
                    if nodma_bg.swap(false, Ordering::SeqCst) {
                        capturer.disable_dmabuf();
                    }

                    let wake_gen = wake_bg.generation();
                    let now_ms = epoch.elapsed().as_millis() as u64;
                    let is_active = prime_left > 0 || now_ms < active_bg.load(Ordering::Relaxed);
                    let level = if is_active {
                        0
                    } else {
                        idle_bg.load(Ordering::Relaxed)
                    };
                    // Use direct frame.copy() ONLY while pointer/input/heavy motion is actively firing
                    // (for locked 90Hz smoothness); use event-driven copy_with_damage() otherwise so
                    // Hyprland does ZERO redundant GPU blits when screen content hasn't changed!
                    let wait_for_damage = !is_active;

                    let desired_interval = match level {
                        0 => frame_interval,
                        1 => Duration::from_millis(42),  // ~24 FPS soft cruise
                        2 => Duration::from_millis(166), // ~6 FPS low idle
                        _ => Duration::from_millis(333), // ~3 FPS deep static idle
                    };

                    if prime_left == 0 {
                        let now = Instant::now();
                        if now < next_tick {
                            let wait_dur = (next_tick - now).min(desired_interval);
                            wake_bg.wait_timeout(wait_dur, wake_gen);
                            let now2_ms = epoch.elapsed().as_millis() as u64;
                            if now2_ms >= active_bg.load(Ordering::Relaxed)
                                && Instant::now() < next_tick
                                && !stop_bg.load(Ordering::Relaxed)
                            {
                                continue;
                            }
                        }
                        let after = Instant::now();
                        let cur_interval = if (epoch.elapsed().as_millis() as u64)
                            < active_bg.load(Ordering::Relaxed)
                        {
                            frame_interval
                        } else {
                            desired_interval
                        };
                        next_tick = if after < next_tick || after > next_tick + cur_interval * 2 {
                            after + cur_interval
                        } else {
                            next_tick + cur_interval
                        };
                    } else {
                        prime_left -= 1;
                        next_tick = Instant::now() + frame_interval;
                    }

                    if stop_bg.load(Ordering::Relaxed) {
                        break;
                    }

                    let slot = match free_rx.recv_timeout(Duration::from_millis(25)) {
                        Ok(s) => s,
                        Err(mpsc::RecvTimeoutError::Timeout) => continue,
                        Err(mpsc::RecvTimeoutError::Disconnected) => break,
                    };

                    let capture_timeout = if wait_for_damage {
                        Duration::from_millis(350)
                    } else {
                        Duration::from_millis(250)
                    };
                    match capturer.capture_into_slot(slot, wait_for_damage, capture_timeout, &stop_bg) {
                        Ok(Some(frame)) => {
                            if ready_tx.send(frame).is_err() {
                                break;
                            }
                        }
                        Ok(None) => {
                            let _ = free_tx_bg.try_send(slot);
                        }
                        Err(e) => {
                            warn!("Capture thread error: {e}");
                            let _ = free_tx_bg.try_send(slot);
                            thread::sleep(Duration::from_millis(25));
                        }
                    }
                }
            })
            .map_err(|e| e.to_string())?;

        Ok(Self {
            stop,
            disable_dmabuf,
            active_until_ms,
            idle_level,
            static_streak,
            wake_sig,
            epoch,
            ready_rx,
            free_tx,
            join: Some(join),
            input_watch_join,
        })
    }

    fn bump_active(&self, duration_ms: u64) {
        let target = self.epoch.elapsed().as_millis() as u64 + duration_ms;
        self.active_until_ms.fetch_max(target, Ordering::Relaxed);
        self.static_streak.store(0, Ordering::Relaxed);
        if self.idle_level.swap(0, Ordering::Relaxed) != 0 {
            self.wake_sig.wake();
        }
    }

    fn record_encoded_frame(&self, bytes: usize, is_keyframe: bool) {
        if is_keyframe {
            return;
        }
        // Physical mouse/touchpad/keyboard & tablet input already wake full 90Hz in <0.1ms via HID watcher.
        // Only trigger full-rate frame.copy() burst on substantial real motion (video/scroll >= 8000B),
        // letting light UI updates (typing, spinners, clocks) stay in ultra-cool event-driven copy_with_damage!
        if bytes >= 8000 {
            self.bump_active(400);
        } else {
            let now_ms = self.epoch.elapsed().as_millis() as u64;
            if now_ms < self.active_until_ms.load(Ordering::Relaxed) {
                self.static_streak.store(0, Ordering::Relaxed);
                return;
            }
            let streak = self.static_streak.fetch_add(1, Ordering::Relaxed) + 1;
            // Gentle ramp-down: full FPS -> 24 FPS (~0.5s) -> 6 FPS (~1.0s) -> 3 FPS
            if streak >= 22 {
                self.idle_level.store(3, Ordering::Relaxed); // 3 FPS deep static idle
            } else if streak >= 15 {
                self.idle_level.store(2, Ordering::Relaxed); // 6 FPS low idle
            } else if streak >= 4 {
                self.idle_level.store(1, Ordering::Relaxed); // 24 FPS soft cruise
            }
        }
    }

    fn shutdown(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        self.wake_sig.wake();
        // Drain any pending frame so capture thread isn't blocked on ready_tx.send()
        while let Ok(frame) = self.ready_rx.try_recv() {
            if let OwnedCapturedFrame::Dmabuf { slot, .. } = frame {
                let _ = self.free_tx.try_send(slot);
            }
        }
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
        if let Some(j) = self.input_watch_join.take() {
            let _ = j.join();
        }
    }
}

impl Drop for CapturePipeline {
    fn drop(&mut self) {
        self.shutdown();
    }
}

pub struct LinuxStreamSession {
    cfg: BackendConfig,
    input: PlatformInputHandle,
    pipeline: CapturePipeline,
    encoder: VaapiEncoder,
    stream_start: Instant,
}

impl LinuxStreamSession {
    pub fn new(
        cfg: BackendConfig,
        params: StreamParams,
        input: PlatformInputHandle,
    ) -> Result<Self, String> {
        hyprland::configure_monitor(
            &cfg.output_name,
            params.width,
            params.height,
            params.fps,
            params.scale,
        )?;
        input.send(InputCommand::RebindOutput);

        let encoder = VaapiEncoder::new(
            &cfg.render_node,
            params.width,
            params.height,
            params.fps,
            params.bitrate_kbps,
            params.codec,
        )?;

        let pipeline = CapturePipeline::start(
            cfg.output_name.clone(),
            cfg.render_node.clone(),
            cfg.prefer_dmabuf,
            params.fps,
        )?;

        Ok(Self {
            cfg,
            input,
            pipeline,
            encoder,
            stream_start: Instant::now(),
        })
    }
}

impl StreamSession for LinuxStreamSession {
    fn encoder_name(&self) -> String {
        self.encoder.encoder_name()
    }

    fn coded_dimensions(&self) -> (u32, u32) {
        self.encoder.coded_dimensions()
    }

    fn rotation_deg(&self) -> u16 {
        self.encoder.rotation_deg()
    }

    fn notify_input_activity(&self) {
        self.pipeline.bump_active(600);
    }

    fn reconfigure(&mut self, params: StreamParams) -> Result<(), String> {
        // Stop old 2-slot capture cleanly before resizing monitor
        self.pipeline.shutdown();

        if let Err(e) = hyprland::configure_monitor(
            &self.cfg.output_name,
            params.width,
            params.height,
            params.fps,
            params.scale,
        ) {
            warn!("Reconfigure monitor warning: {e}");
        }
        self.input.send(InputCommand::RebindOutput);

        let new_enc = VaapiEncoder::new(
            &self.cfg.render_node,
            params.width,
            params.height,
            params.fps,
            params.bitrate_kbps,
            params.codec,
        )?;
        let new_pipe = CapturePipeline::start(
            self.cfg.output_name.clone(),
            self.cfg.render_node.clone(),
            self.cfg.prefer_dmabuf,
            params.fps,
        )?;

        self.encoder = new_enc;
        self.pipeline = new_pipe;
        let (cw, ch) = self.encoder.coded_dimensions();
        info!(
            "Linux VAAPI session reconfigured to {}x{} (coded {}x{} rot={}°) @{}fps {}kbps {:?}",
            params.width,
            params.height,
            cw,
            ch,
            self.encoder.rotation_deg(),
            params.fps,
            params.bitrate_kbps,
            params.codec
        );
        Ok(())
    }

    fn next_frame(
        &mut self,
        force_idr: bool,
        wait_for_damage: bool,
        timeout: Duration,
        wake_flag: &Arc<AtomicBool>,
    ) -> Result<Option<EncodedFrame>, String> {
        if force_idr || !wait_for_damage {
            self.pipeline.bump_active(500);
        }

        let deadline = Instant::now() + timeout;
        let captured = loop {
            if wake_flag.load(Ordering::Relaxed) {
                return Ok(None);
            }
            let now = Instant::now();
            if now >= deadline {
                return Ok(None);
            }
            let wait_for = (deadline - now).min(Duration::from_millis(16));
            match self.pipeline.ready_rx.recv_timeout(wait_for) {
                Ok(frame) => break frame,
                Err(mpsc::RecvTimeoutError::Timeout) => continue,
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    return Err("Capture pipeline terminated".into());
                }
            }
        };

        let pts_us = self.stream_start.elapsed().as_micros() as i64;
        let mut dmabuf_failed_now = false;

        let encoded = match captured {
            OwnedCapturedFrame::Dmabuf { slot, bo, .. } => {
                let res = self.encoder.encode_dmabuf(&bo, pts_us, force_idr);
                // Immediately release slot back to capture thread!
                let _ = self.pipeline.free_tx.try_send(slot);
                match res {
                    Ok(pkt_opt) => pkt_opt,
                    Err(code) => {
                        warn!(
                            "Zero-copy DMA-BUF encode failed ({code}); falling back to SHM->VAAPI"
                        );
                        dmabuf_failed_now = true;
                        None
                    }
                }
            }
            OwnedCapturedFrame::Shm {
                slot,
                data,
                width,
                height,
                stride,
                drm_fourcc,
                ..
            } => {
                let _ = self.pipeline.free_tx.try_send(slot);
                match self.encoder.encode_shm(
                    &data, width, height, stride, drm_fourcc, pts_us, force_idr,
                ) {
                    Ok(pkt_opt) => pkt_opt,
                    Err(code) => {
                        debug!("SHM VAAPI encode returned {code}");
                        None
                    }
                }
            }
        };

        if dmabuf_failed_now {
            self.pipeline.disable_dmabuf.store(true, Ordering::SeqCst);
            return Ok(None);
        }

        if let Some(ref pkt) = encoded {
            self.pipeline.record_encoded_frame(pkt.data.len(), pkt.is_keyframe);
        }

        Ok(encoded.map(|pkt| EncodedFrame {
            data: pkt.data,
            is_keyframe: pkt.is_keyframe,
            pts_us: pts_us as u64,
        }))
    }
}

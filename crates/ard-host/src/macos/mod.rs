use ard_proto::{AudioConfigMsg, AudioMode, Message, VideoCodec};
use log::{info, warn};
use std::collections::VecDeque;
use std::ffi::CString;
use std::os::raw::{c_char, c_int, c_uint, c_void};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use crate::backend::{BackendConfig, EncodedFrame, InputCommand, StreamParams, StreamSession};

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

fn format_tray_fields(s: &TrayStatus) -> (String, String, String, bool) {
    let connected = s.connected_client.is_some();
    let status_line = if let Some(client) = &s.connected_client {
        if s.stream_summary.is_empty() {
            format!("● Connected: {client}")
        } else {
            format!("● Connected: {client} ({})", s.stream_summary)
        }
    } else {
        format!("○ Listening on :{} (USB + Wi-Fi)", s.port)
    };
    let host_info = format!("Host ID: {} ({} paired)", s.host_id, s.paired_count);
    (status_line, s.pin.clone(), host_info, connected)
}

#[derive(Clone)]
pub struct TrayController {
    status: Arc<Mutex<TrayStatus>>,
    active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>>,
    enabled: bool,
}

extern "C" fn on_mac_tray_disconnect(user_data: *mut c_void) {
    if user_data.is_null() {
        return;
    }
    let cancel_slot = unsafe { &*(user_data as *const Arc<Mutex<Option<Arc<AtomicBool>>>>) };
    if let Some(flag) = cancel_slot.lock().unwrap().as_ref() {
        flag.store(true, Ordering::SeqCst);
    }
}

impl TrayController {
    pub fn disabled(status: TrayStatus) -> Self {
        Self {
            status: Arc::new(Mutex::new(status)),
            active_cancel: Arc::new(Mutex::new(None)),
            enabled: false,
        }
    }

    pub fn spawn(
        initial: TrayStatus,
        active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>>,
    ) -> Self {
        Self {
            status: Arc::new(Mutex::new(initial)),
            active_cancel,
            enabled: true,
        }
    }

    pub fn update<F: FnOnce(&mut TrayStatus)>(&self, f: F) {
        let snap = {
            let mut guard = self.status.lock().unwrap();
            f(&mut guard);
            guard.clone()
        };
        if !self.enabled {
            return;
        }
        let (status_line, pin, host_info, connected) = format_tray_fields(&snap);
        let c_status = CString::new(status_line).unwrap_or_else(|_| CString::new("ARD Host").unwrap());
        let c_pin = CString::new(pin).unwrap_or_else(|_| CString::new("----").unwrap());
        let c_info = CString::new(host_info).unwrap_or_else(|_| CString::new("ARD Host").unwrap());
        unsafe {
            ard_mac_tray_update(
                c_status.as_ptr(),
                c_pin.as_ptr(),
                c_info.as_ptr(),
                if connected { 1 } else { 0 },
            );
        }
    }

    /// Runs Cocoa's NSApplication main event loop + NSStatusItem menu bar icon.
    /// Must be invoked on the process main thread on macOS.
    pub fn run_main_loop(&self) {
        if !self.enabled {
            return;
        }
        let snap = self.status.lock().unwrap().clone();
        let (status_line, pin, host_info, connected) = format_tray_fields(&snap);
        let c_status = CString::new(status_line).unwrap_or_else(|_| CString::new("ARD Host").unwrap());
        let c_pin = CString::new(pin).unwrap_or_else(|_| CString::new("----").unwrap());
        let c_info = CString::new(host_info).unwrap_or_else(|_| CString::new("ARD Host").unwrap());

        let ctx_box = Box::new(self.active_cancel.clone());
        let ctx_ptr = Box::into_raw(ctx_box) as *mut c_void;
        info!("macOS Menu Bar tray icon active (NSStatusItem)");
        unsafe {
            ard_mac_tray_init_and_run(
                c_status.as_ptr(),
                c_pin.as_ptr(),
                c_info.as_ptr(),
                if connected { 1 } else { 0 },
                on_mac_tray_disconnect,
                ctx_ptr,
            );
        }
    }
}

/* ===================== SCREENCAPTUREKIT AUDIO STREAMER ===================== */

#[repr(C)]
struct ArdMacAudioRaw {
    _private: [u8; 0],
}

type AudioCallbackFn = extern "C" fn(
    user_data: *mut c_void,
    pcm16_data: *const u8,
    len: c_int,
    pts_us: u64,
);

struct AudioCallbackCtx {
    tx: SyncSender<Message>,
    seq: AtomicU32,
    start: Instant,
}

extern "C" fn on_mac_audio_pcm16(
    user_data: *mut c_void,
    pcm16_data: *const u8,
    len: c_int,
    _pts_us: u64,
) {
    if user_data.is_null() || pcm16_data.is_null() || len <= 0 {
        return;
    }
    let ctx = unsafe { &*(user_data as *const AudioCallbackCtx) };
    let slice = unsafe { std::slice::from_raw_parts(pcm16_data, len as usize) };
    let seq = ctx.seq.fetch_add(1, Ordering::Relaxed).wrapping_add(1);
    let pts_us = ctx.start.elapsed().as_micros() as u64;
    let msg = Message::AudioFrame {
        seq,
        pts_us,
        data: slice.to_vec(),
    };
    let _ = ctx.tx.try_send(msg);
}

pub struct MacAudioStreamer {
    raw: *mut ArdMacAudioRaw,
    _ctx: Box<AudioCallbackCtx>,
}

unsafe impl Send for MacAudioStreamer {}

impl MacAudioStreamer {
    pub fn start(
        mode: AudioMode,
        mute_host: bool,
        tx: SyncSender<Message>,
    ) -> Result<Option<Self>, String> {
        if mode == AudioMode::Off {
            return Ok(None);
        }

        // ScreenCaptureKit captures 48kHz stereo system audio cleanly without any virtual audio driver.
        let _ = tx.send(Message::AudioConfig(AudioConfigMsg {
            codec: "pcm16".into(),
            sample_rate: 48_000,
            channels: 2,
            bitrate_kbps: 1536,
            frame_ms: 10,
        }));

        let ctx = Box::new(AudioCallbackCtx {
            tx,
            seq: AtomicU32::new(0),
            start: Instant::now(),
        });
        let ctx_ptr = (&*ctx as *const AudioCallbackCtx) as *mut c_void;

        let raw = unsafe {
            ard_mac_audio_create(
                48_000,
                2,
                if mute_host { 1 } else { 0 },
                on_mac_audio_pcm16,
                ctx_ptr,
            )
        };
        if raw.is_null() {
            warn!("macOS ScreenCaptureKit audio capture could not start (requires macOS 13+ & Screen Recording permission); continuing video-only.");
            return Ok(None);
        }

        info!(
            "macOS audio streaming active: {:?} -> 48kHz 2ch PCM16 (10ms, mute_host={})",
            mode, mute_host
        );
        Ok(Some(Self { raw, _ctx: ctx }))
    }
}

impl Drop for MacAudioStreamer {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { ard_mac_audio_destroy(self.raw) };
            self.raw = std::ptr::null_mut();
            info!("macOS audio streaming stopped");
        }
    }
}

/* ===================== NATIVE CMIOEXTENSION CAMERA SINK ===================== */

#[repr(C)]
struct ArdMacCameraRaw {
    _private: [u8; 0],
}

pub struct MacCameraSink {
    raw: *mut ArdMacCameraRaw,
}

unsafe impl Send for MacCameraSink {}

impl MacCameraSink {
    pub fn start(width: u32, height: u32, fps: u32, rotation_deg: u16) -> Result<Self, String> {
        let raw = unsafe {
            ard_mac_camera_create(
                width as c_int,
                height as c_int,
                fps as c_int,
                rotation_deg as c_int,
            )
        };
        if raw.is_null() {
            return Err(
                "ARD Tablet Camera CMIOExtension not active yet. Click Menu Bar -> 'Install / Enable Virtual Camera…' or run enable-macos-camera.sh."
                    .into(),
            );
        }
        info!(
            "macOS native virtual camera active ('ARD Tablet Camera', {}x{}@{}fps)",
            width, height, fps
        );
        Ok(Self { raw })
    }

    pub fn submit_h264(&mut self, data: &[u8], pts_us: u64, _is_keyframe: bool) {
        if self.raw.is_null() || data.is_empty() {
            return;
        }
        unsafe {
            ard_mac_camera_push_h264(self.raw, data.as_ptr(), data.len() as c_int, pts_us);
        }
    }
}

impl Drop for MacCameraSink {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { ard_mac_camera_destroy(self.raw) };
            self.raw = std::ptr::null_mut();
            info!("macOS native virtual camera stopped");
        }
    }
}

/* ===================== NATIVE COREAUDIO VIRTUAL MIC SINK ===================== */

#[repr(C)]
struct ArdMacMicRaw {
    _private: [u8; 0],
}

pub struct MacMicSink {
    raw: *mut ArdMacMicRaw,
}

unsafe impl Send for MacMicSink {}

impl MacMicSink {
    pub fn start(sample_rate: u32, channels: u8) -> Result<Self, String> {
        let raw = unsafe { ard_mac_mic_create(sample_rate as c_int, channels as c_int) };
        if raw.is_null() {
            return Err(
                "ARD Tablet Mic driver not installed yet. Click Menu Bar -> 'Install / Enable Virtual Mic…' or install via .pkg."
                    .into(),
            );
        }
        info!(
            "macOS native virtual microphone active ('ARD Tablet Mic', {}Hz {}ch PCM16)",
            sample_rate, channels
        );
        Ok(Self { raw })
    }

    pub fn submit_pcm16(&mut self, data: &[u8]) {
        if self.raw.is_null() || data.is_empty() {
            return;
        }
        unsafe {
            ard_mac_mic_push_pcm16(self.raw, data.as_ptr(), data.len() as c_int);
        }
    }
}

impl Drop for MacMicSink {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { ard_mac_mic_destroy(self.raw) };
            self.raw = std::ptr::null_mut();
            info!("macOS native virtual microphone stopped");
        }
    }
}

/* ===================== VIDEO + VIRTUAL DISPLAY + INPUT ===================== */

#[repr(C)]
struct ArdMacStreamRaw {
    _private: [u8; 0],
}

type FrameCallbackFn = extern "C" fn(
    user_data: *mut c_void,
    data: *const u8,
    len: c_int,
    pts_us: u64,
    is_keyframe: c_int,
);

type VoidCallbackFn = extern "C" fn(user_data: *mut c_void);

extern "C" {
    fn ard_mac_ensure_virtual_display(
        req_w: c_int,
        req_h: c_int,
        req_fps: c_int,
        req_scale: f32,
    ) -> c_uint;
    fn ard_mac_resolve_display_id(output_selector: *const c_char) -> c_uint;
    fn ard_mac_configure_display_scaled(
        display_id: c_uint,
        width: c_int,
        height: c_int,
        fps: c_int,
        scale: f32,
    );
    fn ard_mac_stream_create(
        display_id: c_uint,
        width: c_int,
        height: c_int,
        fps: c_int,
        bitrate_kbps: c_int,
        codec_id: c_int,
        cb: FrameCallbackFn,
        user_data: *mut c_void,
    ) -> *mut ArdMacStreamRaw;
    fn ard_mac_stream_force_idr(stream: *mut ArdMacStreamRaw);
    fn ard_mac_stream_destroy(stream: *mut ArdMacStreamRaw);

    fn ard_mac_audio_create(
        sample_rate: c_int,
        channels: c_int,
        mute_host: c_int,
        cb: AudioCallbackFn,
        user_data: *mut c_void,
    ) -> *mut ArdMacAudioRaw;
    fn ard_mac_audio_destroy(audio: *mut ArdMacAudioRaw);

    fn ard_mac_camera_create(
        width: c_int,
        height: c_int,
        fps: c_int,
        rot_deg: c_int,
    ) -> *mut ArdMacCameraRaw;
    fn ard_mac_camera_push_h264(
        cam: *mut ArdMacCameraRaw,
        data: *const u8,
        len: c_int,
        pts_us: u64,
    ) -> c_int;
    fn ard_mac_camera_destroy(cam: *mut ArdMacCameraRaw);

    fn ard_mac_mic_create(sample_rate: c_int, channels: c_int) -> *mut ArdMacMicRaw;
    fn ard_mac_mic_push_pcm16(mic: *mut ArdMacMicRaw, data: *const u8, len: c_int) -> c_int;
    fn ard_mac_mic_destroy(mic: *mut ArdMacMicRaw);

    fn ard_mac_tray_init_and_run(
        initial_status: *const c_char,
        initial_pin: *const c_char,
        initial_host_info: *const c_char,
        initially_connected: c_int,
        on_disconnect: VoidCallbackFn,
        disconnect_ctx: *mut c_void,
    );
    fn ard_mac_tray_update(
        status_line: *const c_char,
        pin: *const c_char,
        host_info: *const c_char,
        is_connected: c_int,
    );

    fn ard_mac_pointer_abs(display_id: c_uint, x_norm: f32, y_norm: f32);
    fn ard_mac_pointer_rel(display_id: c_uint, dx: f32, dy: f32);
    fn ard_mac_pointer_btn(
        display_id: c_uint,
        linux_btn: c_uint,
        pressed: c_int,
        drag_start: c_int,
    );
    fn ard_mac_pointer_scroll(dx: f32, dy: f32);
    fn ard_mac_key_event(evdev_keycode: c_uint, pressed: c_int);
}

#[derive(Clone)]
pub struct PlatformInputHandle {
    display_id: Arc<Mutex<u32>>,
    output_name: String,
}

impl PlatformInputHandle {
    pub fn send(&self, cmd: InputCommand) {
        let disp = *self.display_id.lock().unwrap();
        match cmd {
            InputCommand::PointerAbs { x, y } => unsafe { ard_mac_pointer_abs(disp, x, y) },
            InputCommand::PointerRel { dx, dy } => unsafe { ard_mac_pointer_rel(disp, dx, dy) },
            InputCommand::PointerBtn {
                button,
                pressed,
                drag_start,
            } => unsafe {
                ard_mac_pointer_btn(disp, button, c_int::from(pressed), c_int::from(drag_start))
            },
            InputCommand::PointerScroll { dx, dy } => unsafe { ard_mac_pointer_scroll(dx, dy) },
            InputCommand::KeyEvent { keycode, pressed } => unsafe {
                ard_mac_key_event(keycode, if pressed { 1 } else { 0 })
            },
            InputCommand::RebindOutput => {
                let new_id = resolve_display_id(&self.output_name);
                *self.display_id.lock().unwrap() = new_id;
            }
            InputCommand::Shutdown => {}
        }
    }
}

fn is_virtual_output_selector(selector: &str) -> bool {
    let s = selector.trim();
    s.is_empty()
        || s.eq_ignore_ascii_case("virtual")
        || s.eq_ignore_ascii_case("auto")
        || s.eq_ignore_ascii_case("HEADLESS-TAB")
}

fn resolve_display_id(output_name: &str) -> u32 {
    let c_sel = CString::new(output_name).unwrap_or_else(|_| CString::new("virtual").unwrap());
    unsafe { ard_mac_resolve_display_id(c_sel.as_ptr()) }
}

pub fn read_host_telemetry() -> ard_proto::HostStatsMsg {
    ard_proto::HostStatsMsg::default()
}

pub fn init_environment(cfg: &BackendConfig) {
    let disp = resolve_display_id(&cfg.output_name);
    if is_virtual_output_selector(&cfg.output_name) {
        info!(
            "macOS built-in Virtual Display active ('ARD Virtual Display', CGDirectDisplayID={}) — no BetterDisplay needed!",
            disp
        );
    } else {
        info!(
            "macOS backend initialized (selector='{}' -> CGDirectDisplayID={})",
            cfg.output_name, disp
        );
    }
    info!("Make sure Screen Recording & Accessibility permissions are granted in System Settings.");
}

pub fn spawn_input(cfg: &BackendConfig) -> PlatformInputHandle {
    let disp = resolve_display_id(&cfg.output_name);
    PlatformInputHandle {
        display_id: Arc::new(Mutex::new(disp)),
        output_name: cfg.output_name.clone(),
    }
}

struct FrameQueue {
    frames: Mutex<VecDeque<EncodedFrame>>,
    cv: Condvar,
}

extern "C" fn on_mac_encoded_frame(
    user_data: *mut c_void,
    data: *const u8,
    len: c_int,
    pts_us: u64,
    is_keyframe: c_int,
) {
    if user_data.is_null() || data.is_null() || len <= 0 {
        return;
    }
    let queue = unsafe { &*(user_data as *const FrameQueue) };
    let slice = unsafe { std::slice::from_raw_parts(data, len as usize) };
    let frame = EncodedFrame {
        data: slice.to_vec(),
        is_keyframe: is_keyframe != 0,
        pts_us,
    };
    let mut guard = queue.frames.lock().unwrap();
    // Keep queue shallow (max 2 pending frames) so latency never builds up
    while guard.len() >= 2 {
        if let Some(front) = guard.front() {
            if front.is_keyframe && !frame.is_keyframe {
                break;
            }
        }
        guard.pop_front();
    }
    guard.push_back(frame);
    queue.cv.notify_one();
}

pub struct MacStreamSession {
    cfg: BackendConfig,
    input: PlatformInputHandle,
    display_id: u32,
    codec: VideoCodec,
    raw_stream: *mut ArdMacStreamRaw,
    queue: Box<FrameQueue>,
}

unsafe impl Send for MacStreamSession {}

impl MacStreamSession {
    pub fn new(
        cfg: BackendConfig,
        params: StreamParams,
        input: PlatformInputHandle,
    ) -> Result<Self, String> {
        let display_id = resolve_display_id(&cfg.output_name);
        let queue = Box::new(FrameQueue {
            frames: Mutex::new(VecDeque::new()),
            cv: Condvar::new(),
        });

        let mut sess = Self {
            cfg,
            input,
            display_id,
            codec: params.codec,
            raw_stream: std::ptr::null_mut(),
            queue,
        };
        sess.start_stream(&params)?;
        Ok(sess)
    }

    fn start_stream(&mut self, params: &StreamParams) -> Result<(), String> {
        if !self.raw_stream.is_null() {
            unsafe { ard_mac_stream_destroy(self.raw_stream) };
            self.raw_stream = std::ptr::null_mut();
        }
        self.queue.frames.lock().unwrap().clear();

        if is_virtual_output_selector(&self.cfg.output_name) {
            self.display_id = unsafe {
                ard_mac_ensure_virtual_display(
                    params.width as c_int,
                    params.height as c_int,
                    params.fps as c_int,
                    params.scale,
                )
            };
        } else {
            self.display_id = resolve_display_id(&self.cfg.output_name);
            unsafe {
                ard_mac_configure_display_scaled(
                    self.display_id,
                    params.width as c_int,
                    params.height as c_int,
                    params.fps as c_int,
                    params.scale,
                );
            }
        }
        self.input.send(InputCommand::RebindOutput);

        let codec_id = match params.codec {
            VideoCodec::H264 => 0,
            VideoCodec::Hevc => 1,
        };
        let queue_ptr = (&*self.queue as *const FrameQueue) as *mut c_void;
        let stream = unsafe {
            ard_mac_stream_create(
                self.display_id,
                params.width as c_int,
                params.height as c_int,
                params.fps as c_int,
                params.bitrate_kbps as c_int,
                codec_id,
                on_mac_encoded_frame,
                queue_ptr,
            )
        };
        if stream.is_null() {
            return Err(format!(
                "Failed to start macOS ScreenCaptureKit + VideoToolbox stream ({}x{}@{}fps {:?}). Check Screen Recording permission!",
                params.width, params.height, params.fps, params.codec
            ));
        }
        self.raw_stream = stream;
        self.codec = params.codec;
        info!(
            "macOS VideoToolbox stream started: display={} {}x{}@{}fps {}kbps {:?} scale={:.2}",
            self.display_id, params.width, params.height, params.fps, params.bitrate_kbps, params.codec, params.scale
        );
        Ok(())
    }
}

impl StreamSession for MacStreamSession {
    fn encoder_name(&self) -> String {
        match self.codec {
            VideoCodec::H264 => "h264_videotoolbox".into(),
            VideoCodec::Hevc => "hevc_videotoolbox".into(),
        }
    }

    fn coded_dimensions(&self) -> (u32, u32) {
        (0, 0)
    }

    fn rotation_deg(&self) -> u16 {
        0
    }

    fn reconfigure(&mut self, params: StreamParams) -> Result<(), String> {
        self.start_stream(&params)
    }

    fn next_frame(
        &mut self,
        force_idr: bool,
        _wait_for_damage: bool,
        timeout: Duration,
        wake_flag: &Arc<AtomicBool>,
    ) -> Result<Option<EncodedFrame>, String> {
        if force_idr && !self.raw_stream.is_null() {
            unsafe { ard_mac_stream_force_idr(self.raw_stream) };
        }

        let deadline = Instant::now() + timeout;
        let mut guard = self.queue.frames.lock().unwrap();
        loop {
            if let Some(frame) = guard.pop_front() {
                return Ok(Some(frame));
            }
            if wake_flag.load(Ordering::Relaxed) {
                return Ok(None);
            }
            let now = Instant::now();
            if now >= deadline {
                return Ok(None);
            }
            let wait_for = (deadline - now).min(Duration::from_millis(20));
            let (g, _) = self.queue.cv.wait_timeout(guard, wait_for).unwrap();
            guard = g;
        }
    }
}

impl Drop for MacStreamSession {
    fn drop(&mut self) {
        if !self.raw_stream.is_null() {
            unsafe { ard_mac_stream_destroy(self.raw_stream) };
            self.raw_stream = std::ptr::null_mut();
        }
    }
}

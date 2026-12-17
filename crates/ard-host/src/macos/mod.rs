use ard_proto::{AudioMode, Message, VideoCodec};
use log::{info, warn};
use std::collections::VecDeque;
use std::os::raw::{c_int, c_uint, c_void};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, Condvar, Mutex};
use std::time::Duration;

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
pub struct TrayController;

impl TrayController {
    pub fn disabled(_status: TrayStatus) -> Self {
        Self
    }
    pub fn spawn(_initial: TrayStatus, _active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>>) -> Self {
        Self
    }
    pub fn update<F: FnOnce(&mut TrayStatus)>(&self, _f: F) {}
}

pub struct MacAudioStreamer;

impl MacAudioStreamer {
    pub fn start(
        mode: AudioMode,
        _mute_host: bool,
        _tx: SyncSender<Message>,
    ) -> Result<Option<Self>, String> {
        if mode != AudioMode::Off {
            warn!("macOS ScreenCaptureKit audio capture coming next; video streaming continues.");
        }
        Ok(None)
    }
}

use crate::backend::{BackendConfig, EncodedFrame, InputCommand, StreamParams, StreamSession};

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

extern "C" {
    fn ard_mac_ensure_virtual_display(
        req_w: c_int,
        req_h: c_int,
        req_fps: c_int,
        req_scale: f32,
    ) -> c_uint;
    fn ard_mac_resolve_display_id(output_selector: *const std::os::raw::c_char) -> c_uint;
    fn ard_mac_configure_display(display_id: c_uint, width: c_int, height: c_int, fps: c_int);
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

    fn ard_mac_pointer_abs(display_id: c_uint, x_norm: f32, y_norm: f32);
    fn ard_mac_pointer_rel(display_id: c_uint, dx: f32, dy: f32);
    fn ard_mac_pointer_btn(display_id: c_uint, linux_btn: c_uint, pressed: c_int);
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
            InputCommand::PointerBtn { button, pressed } => unsafe {
                ard_mac_pointer_btn(disp, button, if pressed { 1 } else { 0 })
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
    let c_sel = std::ffi::CString::new(output_name).unwrap_or_else(|_| std::ffi::CString::new("virtual").unwrap());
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
                ard_mac_configure_display(
                    self.display_id,
                    params.width as c_int,
                    params.height as c_int,
                    params.fps as c_int,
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
            "macOS VideoToolbox stream started: display={} {}x{}@{}fps {}kbps {:?}",
            self.display_id, params.width, params.height, params.fps, params.bitrate_kbps, params.codec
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

        let deadline = std::time::Instant::now() + timeout;
        let mut guard = self.queue.frames.lock().unwrap();
        loop {
            if let Some(frame) = guard.pop_front() {
                return Ok(Some(frame));
            }
            if wake_flag.load(Ordering::Relaxed) {
                return Ok(None);
            }
            let now = std::time::Instant::now();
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

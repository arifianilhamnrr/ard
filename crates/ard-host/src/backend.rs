use ard_proto::VideoCodec;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::Duration;

#[derive(Debug, Clone)]
pub struct StreamParams {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: VideoCodec,
    pub scale: f32,
}

#[derive(Debug, Clone)]
pub enum InputCommand {
    PointerAbs { x: f32, y: f32 },
    PointerRel { dx: f32, dy: f32 },
    PointerBtn {
        button: u32,
        pressed: bool,
        /// Only macOS needs this, to keep a drag from being counted as a double click.
        #[cfg_attr(not(target_os = "macos"), allow(dead_code))]
        drag_start: bool,
    },
    PointerScroll { dx: f32, dy: f32 },
    KeyEvent { keycode: u32, pressed: bool },
    RebindOutput,
    Shutdown,
}

pub struct EncodedFrame {
    pub data: Vec<u8>,
    pub is_keyframe: bool,
    pub pts_us: u64,
}

#[derive(Debug, Clone)]
pub struct BackendConfig {
    pub output_name: String,
    pub render_node: String,
    pub prefer_dmabuf: bool,
}

#[cfg(target_os = "linux")]
pub use crate::linux::{
    audio::AudioStreamer as PlatformAudioStreamer,
    camera::LinuxCameraSink as PlatformCameraSink,
    init_environment,
    mic::LinuxMicSink as PlatformMicSink,
    read_host_telemetry, spawn_input,
    tray::{TrayController, TrayStatus},
    LinuxStreamSession as PlatformSession, PlatformInputHandle,
};

#[cfg(target_os = "macos")]
pub use crate::macos::{
    init_environment, read_host_telemetry, spawn_input, MacAudioStreamer as PlatformAudioStreamer,
    MacCameraSink as PlatformCameraSink, MacMicSink as PlatformMicSink,
    MacStreamSession as PlatformSession, PlatformInputHandle, TrayController, TrayStatus,
};

pub trait StreamSession {
    fn encoder_name(&self) -> String;
    fn coded_dimensions(&self) -> (u32, u32);
    fn rotation_deg(&self) -> u16;
    fn notify_input_activity(&self) {}
    fn reconfigure(&mut self, params: StreamParams) -> Result<(), String>;
    fn next_frame(
        &mut self,
        force_idr: bool,
        wait_for_damage: bool,
        timeout: Duration,
        wake_flag: &Arc<AtomicBool>,
    ) -> Result<Option<EncodedFrame>, String>;
}

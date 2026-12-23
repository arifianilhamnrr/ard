use serde::{Deserialize, Serialize};

use crate::{AudioMode, DEFAULT_PORT, VideoCodec};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ConnectionType {
    Usb,
    Wifi,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ResolutionMode {
    MatchTablet,
    Custom,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum OrientationMode {
    Auto,
    Landscape,
    Portrait,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum TouchMode {
    Direct,
    Trackpad,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum HostProtocol {
    #[default]
    Ard,
    Sunshine,
    Vnc,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairedHost {
    pub host_id: String,
    pub host_name: String,
    #[serde(default)]
    pub os_name: String,
    pub last_ip: String,
    pub port: u16,
    pub auth_token: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ConnectionProfile {
    pub id: String,
    pub name: String,
    pub connection_type: ConnectionType,
    /// Optional paired host identity — when set on Wi-Fi profiles, client auto-resolves the host's
    /// current IP via mDNS/UDP discovery even when you switch Wi-Fi networks!
    #[serde(default)]
    pub host_id: String,
    #[serde(default)]
    pub host_name: String,
    pub host: String,
    pub port: u16,
    pub resolution_mode: ResolutionMode,
    /// Landscape width when resolution_mode == Custom (auto-swapped on portrait when orientation == Auto/Portrait)
    pub width: u32,
    /// Landscape height when resolution_mode == Custom
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: VideoCodec,
    pub orientation_mode: OrientationMode,
    pub display_scale: f32,
    pub touch_mode: TouchMode,
    #[serde(default)]
    pub audio_mode: AudioMode,
    #[serde(default = "default_audio_mute")]
    pub audio_mute_host: bool,
    /// Which server this profile talks to: ARD Host, Sunshine, or macOS Screen Sharing (VNC).
    #[serde(default)]
    pub protocol: HostProtocol,
    /// Screen Sharing account name. The password is stored separately by the Android app.
    #[serde(default)]
    pub username: String,
    /// Sunshine application to launch; `0` means the "Desktop" entry.
    #[serde(default)]
    pub app_id: u32,
    #[serde(default)]
    pub app_name: String,
    /// Screen Sharing only: which keysym stands for the Mac's Command key ("alt", "meta", "super").
    #[serde(default)]
    pub command_key: String,
}

fn default_audio_mute() -> bool {
    true
}

impl ConnectionProfile {
    /// Compute the exact target host monitor resolution (always even dimensions for YUV420 encoders)
    /// given the tablet's current physical screen dimensions (`screen_w`, `screen_h`).
    pub fn resolve_dimensions(&self, screen_w: u32, screen_h: u32) -> (u32, u32) {
        let tablet_is_portrait = screen_h > screen_w;
        let want_portrait = match self.orientation_mode {
            OrientationMode::Auto => tablet_is_portrait,
            OrientationMode::Landscape => false,
            OrientationMode::Portrait => true,
        };

        let (base_w, base_h) = match self.resolution_mode {
            ResolutionMode::MatchTablet => (screen_w.max(screen_h), screen_w.min(screen_h)),
            ResolutionMode::Custom => (self.width.max(self.height), self.width.min(self.height)),
        };

        let (w, h) = if want_portrait {
            (base_h, base_w)
        } else {
            (base_w, base_h)
        };

        // Enforce even dimensions >= 320 for H.264/HEVC NV12 VAAPI encoders
        let w = (w.max(320)) & !1;
        let h = (h.max(320)) & !1;
        (w, h)
    }
}

pub fn default_profiles() -> Vec<ConnectionProfile> {
    vec![
        ConnectionProfile {
            id: "usb-native-auto".into(),
            name: "USB Native 90Hz (Auto-Rotate)".into(),
            connection_type: ConnectionType::Usb,
            host_id: String::new(),
            host_name: String::new(),
            host: "127.0.0.1".into(),
            port: DEFAULT_PORT,
            resolution_mode: ResolutionMode::MatchTablet,
            width: 2560,
            height: 1600,
            fps: 90,
            bitrate_kbps: 45_000,
            codec: VideoCodec::Hevc,
            orientation_mode: OrientationMode::Auto,
            display_scale: 1.25,
            touch_mode: TouchMode::Direct,
            audio_mode: AudioMode::Stereo,
            audio_mute_host: true,
            protocol: HostProtocol::Ard,
            username: String::new(),
            app_id: 0,
            app_name: String::new(),
            command_key: String::new(),
        },
        ConnectionProfile {
            id: "usb-coding-landscape".into(),
            name: "USB Coding 90Hz (Landscape)".into(),
            connection_type: ConnectionType::Usb,
            host_id: String::new(),
            host_name: String::new(),
            host: "127.0.0.1".into(),
            port: DEFAULT_PORT,
            resolution_mode: ResolutionMode::MatchTablet,
            width: 2560,
            height: 1600,
            fps: 90,
            bitrate_kbps: 50_000,
            codec: VideoCodec::Hevc,
            orientation_mode: OrientationMode::Landscape,
            display_scale: 1.25,
            touch_mode: TouchMode::Trackpad,
            audio_mode: AudioMode::Stereo,
            audio_mute_host: true,
            protocol: HostProtocol::Ard,
            username: String::new(),
            app_id: 0,
            app_name: String::new(),
            command_key: String::new(),
        },
        ConnectionProfile {
            id: "usb-reading-portrait".into(),
            name: "USB Portrait 60Hz".into(),
            connection_type: ConnectionType::Usb,
            host_id: String::new(),
            host_name: String::new(),
            host: "127.0.0.1".into(),
            port: DEFAULT_PORT,
            resolution_mode: ResolutionMode::MatchTablet,
            width: 2560,
            height: 1600,
            fps: 60,
            bitrate_kbps: 25_000,
            codec: VideoCodec::Hevc,
            orientation_mode: OrientationMode::Portrait,
            display_scale: 1.25,
            touch_mode: TouchMode::Direct,
            audio_mode: AudioMode::Stereo,
            audio_mute_host: true,
            protocol: HostProtocol::Ard,
            username: String::new(),
            app_id: 0,
            app_name: String::new(),
            command_key: String::new(),
        },
        ConnectionProfile {
            id: "wifi-balanced".into(),
            name: "Wi-Fi Balanced 60Hz".into(),
            connection_type: ConnectionType::Wifi,
            host_id: String::new(),
            host_name: String::new(),
            host: "192.168.0.101".into(),
            port: DEFAULT_PORT,
            resolution_mode: ResolutionMode::Custom,
            width: 1920,
            height: 1200,
            fps: 60,
            bitrate_kbps: 15_000,
            codec: VideoCodec::Hevc,
            orientation_mode: OrientationMode::Auto,
            display_scale: 1.0,
            touch_mode: TouchMode::Direct,
            audio_mode: AudioMode::Stereo,
            audio_mute_host: true,
            protocol: HostProtocol::Ard,
            username: String::new(),
            app_id: 0,
            app_name: String::new(),
            command_key: String::new(),
        },
    ]
}

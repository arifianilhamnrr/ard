use serde::{Deserialize, Serialize};
use std::io::{self, Read, Write};
use thiserror::Error;

use crate::{MAX_PAYLOAD_LEN, WIRE_MAGIC};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum VideoCodec {
    H264,
    Hevc,
}

impl VideoCodec {
    pub fn mime_type(self) -> &'static str {
        match self {
            VideoCodec::H264 => "video/avc",
            VideoCodec::Hevc => "video/hevc",
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            VideoCodec::H264 => "h264",
            VideoCodec::Hevc => "hevc",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum AudioMode {
    Off,
    #[default]
    Stereo,
    Surround51,
    Surround71,
}

impl AudioMode {
    pub fn channels(self) -> u8 {
        match self {
            AudioMode::Off => 0,
            AudioMode::Stereo => 2,
            AudioMode::Surround51 => 6,
            AudioMode::Surround71 => 8,
        }
    }

    pub fn bitrate_kbps(self) -> u32 {
        match self {
            AudioMode::Off => 0,
            AudioMode::Stereo => 128,
            AudioMode::Surround51 => 384,
            AudioMode::Surround71 => 512,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            AudioMode::Off => "off",
            AudioMode::Stereo => "stereo",
            AudioMode::Surround51 => "surround51",
            AudioMode::Surround71 => "surround71",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioConfigMsg {
    pub codec: String, // "opus" | "pcm16"
    pub sample_rate: u32,
    pub channels: u8,
    pub bitrate_kbps: u32,
    pub frame_ms: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CameraConfigMsg {
    pub enabled: bool,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    #[serde(default)]
    pub rotation_deg: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MicConfigMsg {
    pub enabled: bool,
    pub sample_rate: u32,
    pub channels: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct HelloMsg {
    pub protocol_version: u32,
    pub client_name: String,
    #[serde(default)]
    pub client_id: String,
    #[serde(default)]
    pub auth_token: String,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: VideoCodec,
    pub scale: f32,
    #[serde(default)]
    pub audio_mode: AudioMode,
    #[serde(default = "default_true")]
    pub audio_mute_host: bool,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WelcomeMsg {
    pub protocol_version: u32,
    #[serde(default)]
    pub host_id: String,
    pub host_name: String,
    pub output_name: String,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub codec: VideoCodec,
    pub encoder_name: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairRequestMsg {
    pub client_id: String,
    pub client_name: String,
    pub pin: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PairResponseMsg {
    pub ok: bool,
    pub host_id: String,
    pub host_name: String,
    #[serde(default)]
    pub os_name: String,
    #[serde(default)]
    pub auth_token: String,
    #[serde(default)]
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ReconfigureMsg {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: VideoCodec,
    pub scale: f32,
    #[serde(default)]
    pub audio_mode: Option<AudioMode>,
    #[serde(default)]
    pub audio_mute_host: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct StreamConfigMsg {
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub codec: VideoCodec,
    pub bitrate_kbps: u32,
    #[serde(default)]
    pub coded_width: u32,
    #[serde(default)]
    pub coded_height: u32,
    #[serde(default)]
    pub rotation_deg: u16,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ErrorMsg {
    pub code: u32,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct HostStatsMsg {
    pub cpu_temp_c: f32,
    pub gpu_temp_c: f32,
    pub power_w: f32,
    pub gpu_busy_pct: u8,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveryBeacon {
    #[serde(default)]
    pub host_id: String,
    pub host_name: String,
    #[serde(default)]
    pub os_name: String,
    pub port: u16,
    pub output_name: String,
    pub version: u32,
}

pub const FRAME_FLAG_KEYFRAME: u8 = 0x01;
pub const FRAME_FLAG_CONFIG: u8 = 0x02;

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MsgType {
    Hello = 0x01,
    Welcome = 0x02,
    Reconfigure = 0x03,
    StreamConfig = 0x04,
    PairRequest = 0x05,
    PairResponse = 0x06,
    VideoFrame = 0x10,
    KeyframeReq = 0x11,
    AudioConfig = 0x12,
    AudioFrame = 0x13,
    CameraConfig = 0x14,
    CameraFrame = 0x15,
    MicConfig = 0x16,
    MicFrame = 0x17,
    PointerAbs = 0x20,
    PointerRel = 0x21,
    PointerBtn = 0x22,
    PointerScroll = 0x23,
    KeyEvent = 0x24,
    Ping = 0x30,
    Pong = 0x31,
    HostStats = 0x32,
    Error = 0x7F,
}

impl TryFrom<u8> for MsgType {
    type Error = ProtoError;
    fn try_from(v: u8) -> Result<Self, ProtoError> {
        match v {
            0x01 => Ok(Self::Hello),
            0x02 => Ok(Self::Welcome),
            0x03 => Ok(Self::Reconfigure),
            0x04 => Ok(Self::StreamConfig),
            0x05 => Ok(Self::PairRequest),
            0x06 => Ok(Self::PairResponse),
            0x10 => Ok(Self::VideoFrame),
            0x11 => Ok(Self::KeyframeReq),
            0x12 => Ok(Self::AudioConfig),
            0x13 => Ok(Self::AudioFrame),
            0x14 => Ok(Self::CameraConfig),
            0x15 => Ok(Self::CameraFrame),
            0x16 => Ok(Self::MicConfig),
            0x17 => Ok(Self::MicFrame),
            0x20 => Ok(Self::PointerAbs),
            0x21 => Ok(Self::PointerRel),
            0x22 => Ok(Self::PointerBtn),
            0x23 => Ok(Self::PointerScroll),
            0x24 => Ok(Self::KeyEvent),
            0x30 => Ok(Self::Ping),
            0x31 => Ok(Self::Pong),
            0x32 => Ok(Self::HostStats),
            0x7F => Ok(Self::Error),
            other => Err(ProtoError::UnknownMsgType(other)),
        }
    }
}

#[derive(Debug, Clone)]
pub enum Message {
    Hello(HelloMsg),
    Welcome(WelcomeMsg),
    Reconfigure(ReconfigureMsg),
    StreamConfig(StreamConfigMsg),
    PairRequest(PairRequestMsg),
    PairResponse(PairResponseMsg),
    VideoFrame {
        seq: u32,
        pts_us: u64,
        flags: u8,
        width: u32,
        height: u32,
        data: Vec<u8>,
    },
    KeyframeReq,
    AudioConfig(AudioConfigMsg),
    AudioFrame {
        seq: u32,
        pts_us: u64,
        data: Vec<u8>,
    },
    CameraConfig(CameraConfigMsg),
    CameraFrame {
        seq: u32,
        pts_us: u64,
        flags: u8,
        width: u32,
        height: u32,
        data: Vec<u8>,
    },
    MicConfig(MicConfigMsg),
    MicFrame {
        seq: u32,
        pts_us: u64,
        data: Vec<u8>,
    },
    PointerAbs {
        x: f32,
        y: f32,
    },
    PointerRel {
        dx: f32,
        dy: f32,
    },
    PointerBtn {
        button: u32,
        pressed: bool,
        /// The press starts a drag, so the host must not count it as part of a double click.
        /// Encoded as `2` in the press byte; hosts that predate it just see "pressed".
        drag_start: bool,
    },
    PointerScroll {
        dx: f32,
        dy: f32,
    },
    KeyEvent {
        keycode: u32,
        pressed: bool,
    },
    Ping(u64),
    Pong(u64),
    HostStats(HostStatsMsg),
    Error(ErrorMsg),
}

#[derive(Debug, Error)]
pub enum ProtoError {
    #[error("I/O error: {0}")]
    Io(#[from] io::Error),
    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("Invalid wire magic")]
    InvalidMagic,
    #[error("Unknown message type: 0x{0:02x}")]
    UnknownMsgType(u8),
    #[error("Payload too large: {0} bytes")]
    PayloadTooLarge(usize),
    #[error("Malformed binary payload for {0:?}")]
    MalformedPayload(MsgType),
}

pub fn write_message<W: Write>(writer: &mut W, msg: &Message) -> Result<(), ProtoError> {
    let mut header = [0u8; 8];
    header[0] = WIRE_MAGIC[0];
    header[1] = WIRE_MAGIC[1];

    match msg {
        Message::Hello(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::Hello, 0, &body)
        }
        Message::Welcome(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::Welcome, 0, &body)
        }
        Message::Reconfigure(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::Reconfigure, 0, &body)
        }
        Message::StreamConfig(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::StreamConfig, 0, &body)
        }
        Message::PairRequest(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::PairRequest, 0, &body)
        }
        Message::PairResponse(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::PairResponse, 0, &body)
        }
        Message::Error(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::Error, 0, &body)
        }
        Message::VideoFrame {
            seq,
            pts_us,
            flags,
            width,
            height,
            data,
        } => {
            let total_len = 21usize
                .checked_add(data.len())
                .ok_or(ProtoError::PayloadTooLarge(usize::MAX))?;
            if total_len > MAX_PAYLOAD_LEN {
                return Err(ProtoError::PayloadTooLarge(total_len));
            }
            header[2] = MsgType::VideoFrame as u8;
            header[3] = *flags;
            header[4..8].copy_from_slice(&(total_len as u32).to_be_bytes());

            let mut meta = [0u8; 21];
            meta[0..4].copy_from_slice(&seq.to_be_bytes());
            meta[4..12].copy_from_slice(&pts_us.to_be_bytes());
            meta[12] = *flags;
            meta[13..17].copy_from_slice(&width.to_be_bytes());
            meta[17..21].copy_from_slice(&height.to_be_bytes());

            writer.write_all(&header)?;
            writer.write_all(&meta)?;
            writer.write_all(data)?;
            Ok(())
        }
        Message::KeyframeReq => write_frame(writer, MsgType::KeyframeReq, 0, &[]),
        Message::AudioConfig(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::AudioConfig, 0, &body)
        }
        Message::AudioFrame { seq, pts_us, data } => {
            let total_len = 12usize
                .checked_add(data.len())
                .ok_or(ProtoError::PayloadTooLarge(usize::MAX))?;
            if total_len > MAX_PAYLOAD_LEN {
                return Err(ProtoError::PayloadTooLarge(total_len));
            }
            header[2] = MsgType::AudioFrame as u8;
            header[3] = 0;
            header[4..8].copy_from_slice(&(total_len as u32).to_be_bytes());
            let mut meta = [0u8; 12];
            meta[0..4].copy_from_slice(&seq.to_be_bytes());
            meta[4..12].copy_from_slice(&pts_us.to_be_bytes());
            writer.write_all(&header)?;
            writer.write_all(&meta)?;
            writer.write_all(data)?;
            Ok(())
        }
        Message::CameraConfig(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::CameraConfig, 0, &body)
        }
        Message::CameraFrame {
            seq,
            pts_us,
            flags,
            width,
            height,
            data,
        } => {
            let total_len = 21usize
                .checked_add(data.len())
                .ok_or(ProtoError::PayloadTooLarge(usize::MAX))?;
            if total_len > MAX_PAYLOAD_LEN {
                return Err(ProtoError::PayloadTooLarge(total_len));
            }
            header[2] = MsgType::CameraFrame as u8;
            header[3] = *flags;
            header[4..8].copy_from_slice(&(total_len as u32).to_be_bytes());

            let mut meta = [0u8; 21];
            meta[0..4].copy_from_slice(&seq.to_be_bytes());
            meta[4..12].copy_from_slice(&pts_us.to_be_bytes());
            meta[12] = *flags;
            meta[13..17].copy_from_slice(&width.to_be_bytes());
            meta[17..21].copy_from_slice(&height.to_be_bytes());

            writer.write_all(&header)?;
            writer.write_all(&meta)?;
            writer.write_all(data)?;
            Ok(())
        }
        Message::MicConfig(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::MicConfig, 0, &body)
        }
        Message::MicFrame { seq, pts_us, data } => {
            let total_len = 12usize
                .checked_add(data.len())
                .ok_or(ProtoError::PayloadTooLarge(usize::MAX))?;
            if total_len > MAX_PAYLOAD_LEN {
                return Err(ProtoError::PayloadTooLarge(total_len));
            }
            header[2] = MsgType::MicFrame as u8;
            header[3] = 0;
            header[4..8].copy_from_slice(&(total_len as u32).to_be_bytes());
            let mut meta = [0u8; 12];
            meta[0..4].copy_from_slice(&seq.to_be_bytes());
            meta[4..12].copy_from_slice(&pts_us.to_be_bytes());
            writer.write_all(&header)?;
            writer.write_all(&meta)?;
            writer.write_all(data)?;
            Ok(())
        }
        Message::PointerAbs { x, y } => {
            let mut body = [0u8; 8];
            body[0..4].copy_from_slice(&x.to_be_bytes());
            body[4..8].copy_from_slice(&y.to_be_bytes());
            write_frame(writer, MsgType::PointerAbs, 0, &body)
        }
        Message::PointerRel { dx, dy } => {
            let mut body = [0u8; 8];
            body[0..4].copy_from_slice(&dx.to_be_bytes());
            body[4..8].copy_from_slice(&dy.to_be_bytes());
            write_frame(writer, MsgType::PointerRel, 0, &body)
        }
        Message::PointerBtn {
            button,
            pressed,
            drag_start,
        } => {
            let mut body = [0u8; 5];
            body[0..4].copy_from_slice(&button.to_be_bytes());
            body[4] = match (*pressed, *drag_start) {
                (false, _) => 0,
                (true, false) => 1,
                (true, true) => 2,
            };
            write_frame(writer, MsgType::PointerBtn, 0, &body)
        }
        Message::PointerScroll { dx, dy } => {
            let mut body = [0u8; 8];
            body[0..4].copy_from_slice(&dx.to_be_bytes());
            body[4..8].copy_from_slice(&dy.to_be_bytes());
            write_frame(writer, MsgType::PointerScroll, 0, &body)
        }
        Message::KeyEvent { keycode, pressed } => {
            let mut body = [0u8; 5];
            body[0..4].copy_from_slice(&keycode.to_be_bytes());
            body[4] = u8::from(*pressed);
            write_frame(writer, MsgType::KeyEvent, 0, &body)
        }
        Message::Ping(ts) => write_frame(writer, MsgType::Ping, 0, &ts.to_be_bytes()),
        Message::Pong(ts) => write_frame(writer, MsgType::Pong, 0, &ts.to_be_bytes()),
        Message::HostStats(m) => {
            let body = serde_json::to_vec(m)?;
            write_frame(writer, MsgType::HostStats, 0, &body)
        }
    }
}

fn write_frame<W: Write>(
    writer: &mut W,
    msg_type: MsgType,
    flags: u8,
    body: &[u8],
) -> Result<(), ProtoError> {
    if body.len() > MAX_PAYLOAD_LEN {
        return Err(ProtoError::PayloadTooLarge(body.len()));
    }
    let mut header = [0u8; 8];
    header[0] = WIRE_MAGIC[0];
    header[1] = WIRE_MAGIC[1];
    header[2] = msg_type as u8;
    header[3] = flags;
    header[4..8].copy_from_slice(&(body.len() as u32).to_be_bytes());
    writer.write_all(&header)?;
    if !body.is_empty() {
        writer.write_all(body)?;
    }
    Ok(())
}

pub fn read_message<R: Read>(reader: &mut R) -> Result<Message, ProtoError> {
    let mut header = [0u8; 8];
    reader.read_exact(&mut header)?;
    if header[0] != WIRE_MAGIC[0] || header[1] != WIRE_MAGIC[1] {
        return Err(ProtoError::InvalidMagic);
    }
    let msg_type = MsgType::try_from(header[2])?;
    let payload_len = u32::from_be_bytes([header[4], header[5], header[6], header[7]]) as usize;
    if payload_len > MAX_PAYLOAD_LEN {
        return Err(ProtoError::PayloadTooLarge(payload_len));
    }

    let mut body = vec![0u8; payload_len];
    if payload_len > 0 {
        reader.read_exact(&mut body)?;
    }

    match msg_type {
        MsgType::Hello => Ok(Message::Hello(serde_json::from_slice(&body)?)),
        MsgType::Welcome => Ok(Message::Welcome(serde_json::from_slice(&body)?)),
        MsgType::Reconfigure => Ok(Message::Reconfigure(serde_json::from_slice(&body)?)),
        MsgType::StreamConfig => Ok(Message::StreamConfig(serde_json::from_slice(&body)?)),
        MsgType::PairRequest => Ok(Message::PairRequest(serde_json::from_slice(&body)?)),
        MsgType::PairResponse => Ok(Message::PairResponse(serde_json::from_slice(&body)?)),
        MsgType::Error => Ok(Message::Error(serde_json::from_slice(&body)?)),
        MsgType::VideoFrame => {
            if body.len() < 21 {
                return Err(ProtoError::MalformedPayload(MsgType::VideoFrame));
            }
            let seq = u32::from_be_bytes(body[0..4].try_into().unwrap());
            let pts_us = u64::from_be_bytes(body[4..12].try_into().unwrap());
            let flags = body[12];
            let width = u32::from_be_bytes(body[13..17].try_into().unwrap());
            let height = u32::from_be_bytes(body[17..21].try_into().unwrap());
            let data = body.split_off(21);
            Ok(Message::VideoFrame {
                seq,
                pts_us,
                flags,
                width,
                height,
                data,
            })
        }
        MsgType::KeyframeReq => Ok(Message::KeyframeReq),
        MsgType::AudioConfig => Ok(Message::AudioConfig(serde_json::from_slice(&body)?)),
        MsgType::AudioFrame => {
            if body.len() < 12 {
                return Err(ProtoError::MalformedPayload(MsgType::AudioFrame));
            }
            let seq = u32::from_be_bytes(body[0..4].try_into().unwrap());
            let pts_us = u64::from_be_bytes(body[4..12].try_into().unwrap());
            let data = body.split_off(12);
            Ok(Message::AudioFrame { seq, pts_us, data })
        }
        MsgType::CameraConfig => Ok(Message::CameraConfig(serde_json::from_slice(&body)?)),
        MsgType::CameraFrame => {
            if body.len() < 21 {
                return Err(ProtoError::MalformedPayload(MsgType::CameraFrame));
            }
            let seq = u32::from_be_bytes(body[0..4].try_into().unwrap());
            let pts_us = u64::from_be_bytes(body[4..12].try_into().unwrap());
            let flags = body[12];
            let width = u32::from_be_bytes(body[13..17].try_into().unwrap());
            let height = u32::from_be_bytes(body[17..21].try_into().unwrap());
            let data = body.split_off(21);
            Ok(Message::CameraFrame {
                seq,
                pts_us,
                flags,
                width,
                height,
                data,
            })
        }
        MsgType::MicConfig => Ok(Message::MicConfig(serde_json::from_slice(&body)?)),
        MsgType::MicFrame => {
            if body.len() < 12 {
                return Err(ProtoError::MalformedPayload(MsgType::MicFrame));
            }
            let seq = u32::from_be_bytes(body[0..4].try_into().unwrap());
            let pts_us = u64::from_be_bytes(body[4..12].try_into().unwrap());
            let data = body.split_off(12);
            Ok(Message::MicFrame { seq, pts_us, data })
        }
        MsgType::PointerAbs => {
            if body.len() != 8 {
                return Err(ProtoError::MalformedPayload(MsgType::PointerAbs));
            }
            Ok(Message::PointerAbs {
                x: f32::from_be_bytes(body[0..4].try_into().unwrap()),
                y: f32::from_be_bytes(body[4..8].try_into().unwrap()),
            })
        }
        MsgType::PointerRel => {
            if body.len() != 8 {
                return Err(ProtoError::MalformedPayload(MsgType::PointerRel));
            }
            Ok(Message::PointerRel {
                dx: f32::from_be_bytes(body[0..4].try_into().unwrap()),
                dy: f32::from_be_bytes(body[4..8].try_into().unwrap()),
            })
        }
        MsgType::PointerBtn => {
            if body.len() != 5 {
                return Err(ProtoError::MalformedPayload(MsgType::PointerBtn));
            }
            Ok(Message::PointerBtn {
                button: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                pressed: body[4] != 0,
                drag_start: body[4] == 2,
            })
        }
        MsgType::PointerScroll => {
            if body.len() != 8 {
                return Err(ProtoError::MalformedPayload(MsgType::PointerScroll));
            }
            Ok(Message::PointerScroll {
                dx: f32::from_be_bytes(body[0..4].try_into().unwrap()),
                dy: f32::from_be_bytes(body[4..8].try_into().unwrap()),
            })
        }
        MsgType::KeyEvent => {
            if body.len() != 5 {
                return Err(ProtoError::MalformedPayload(MsgType::KeyEvent));
            }
            Ok(Message::KeyEvent {
                keycode: u32::from_be_bytes(body[0..4].try_into().unwrap()),
                pressed: body[4] != 0,
            })
        }
        MsgType::Ping => {
            if body.len() != 8 {
                return Err(ProtoError::MalformedPayload(MsgType::Ping));
            }
            Ok(Message::Ping(u64::from_be_bytes(body[0..8].try_into().unwrap())))
        }
        MsgType::Pong => {
            if body.len() != 8 {
                return Err(ProtoError::MalformedPayload(MsgType::Pong));
            }
            Ok(Message::Pong(u64::from_be_bytes(body[0..8].try_into().unwrap())))
        }
        MsgType::HostStats => Ok(Message::HostStats(serde_json::from_slice(&body)?)),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn pointer_button_keeps_the_drag_start_flag() {
        for (pressed, drag_start, wire) in [(false, false, 0u8), (true, false, 1), (true, true, 2)] {
            let mut buf = Vec::new();
            let msg = Message::PointerBtn {
                button: 272,
                pressed,
                drag_start,
            };
            write_message(&mut buf, &msg).unwrap();
            assert_eq!(buf[12], wire);
            match read_message(&mut Cursor::new(buf)).unwrap() {
                Message::PointerBtn {
                    button,
                    pressed: p,
                    drag_start: d,
                } => assert_eq!((button, p, d), (272, pressed, drag_start)),
                other => panic!("unexpected {other:?}"),
            }
        }
    }

    #[test]
    fn roundtrip_video_and_control() {
        let msgs = vec![
            Message::Hello(HelloMsg {
                protocol_version: 1,
                client_name: "Xiaomi Tab".into(),
                client_id: "tab-01".into(),
                auth_token: "tok".into(),
                width: 2560,
                height: 1600,
                fps: 90,
                bitrate_kbps: 35000,
                codec: VideoCodec::Hevc,
                scale: 1.25,
                audio_mode: AudioMode::Stereo,
                audio_mute_host: true,
            }),
            Message::VideoFrame {
                seq: 42,
                pts_us: 1234567,
                flags: FRAME_FLAG_KEYFRAME,
                width: 2560,
                height: 1600,
                data: vec![0, 0, 0, 1, 0x40, 0x01, 0xAA],
            },
            Message::PointerAbs { x: 0.25, y: 0.75 },
            Message::KeyEvent {
                keycode: 28,
                pressed: true,
            },
            Message::Ping(999_000),
        ];

        let mut buf = Vec::new();
        for m in &msgs {
            write_message(&mut buf, m).unwrap();
        }

        let mut cur = Cursor::new(buf);
        for _ in 0..msgs.len() {
            let decoded = read_message(&mut cur).unwrap();
            match decoded {
                Message::VideoFrame { seq, width, data, .. } => {
                    assert_eq!(seq, 42);
                    assert_eq!(width, 2560);
                    assert_eq!(data.len(), 7);
                }
                _ => {}
            }
        }
    }
}

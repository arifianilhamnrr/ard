use log::{info, warn};
use std::ffi::CString;
use std::fs;
use std::os::raw::{c_char, c_int};
use std::path::Path;

#[repr(C)]
struct ArdLinuxCamRaw {
    _private: [u8; 0],
}

extern "C" {
    fn ard_cam_v4l2_open(
        dev_path: *const c_char,
        width: c_int,
        height: c_int,
        rot_deg: c_int,
    ) -> *mut ArdLinuxCamRaw;
    fn ard_cam_v4l2_push_h264(cam: *mut ArdLinuxCamRaw, data: *const u8, len: c_int) -> c_int;
    fn ard_cam_v4l2_close(cam: *mut ArdLinuxCamRaw);
}

fn find_v4l2loopback_device() -> Option<String> {
    if let Ok(entries) = fs::read_dir("/sys/class/video4linux") {
        let mut fallback: Option<String> = None;
        for entry in entries.flatten() {
            let name_path = entry.path().join("name");
            let Ok(label) = fs::read_to_string(&name_path) else {
                continue;
            };
            let lower = label.trim().to_ascii_lowercase();
            let dev = format!("/dev/{}", entry.file_name().to_string_lossy());
            if lower.contains("ard") {
                return Some(dev);
            }
            if lower.contains("loopback") || lower.contains("dummy") || lower.contains("virtual") {
                if fallback.is_none() {
                    fallback = Some(dev);
                }
            }
        }
        if fallback.is_some() {
            return fallback;
        }
    }
    if Path::new("/dev/video10").exists() {
        return Some("/dev/video10".into());
    }
    None
}

pub struct LinuxCameraSink {
    raw: *mut ArdLinuxCamRaw,
    dev_path: String,
}

unsafe impl Send for LinuxCameraSink {}

impl LinuxCameraSink {
    pub fn start(width: u32, height: u32, fps: u32, rotation_deg: u16) -> Result<Self, String> {
        let Some(dev_path) = find_v4l2loopback_device() else {
            return Err(
                "No v4l2loopback device found. Run: sudo modprobe v4l2loopback video_nr=10 card_label=\"ARD Tablet Camera\" exclusive_caps=1"
                    .into(),
            );
        };
        let c_dev = CString::new(dev_path.as_str()).map_err(|e| e.to_string())?;
        let raw = unsafe {
            ard_cam_v4l2_open(
                c_dev.as_ptr(),
                width as c_int,
                height as c_int,
                rotation_deg as c_int,
            )
        };
        if raw.is_null() {
            return Err(format!(
                "Failed to open v4l2loopback device '{dev_path}' ({width}x{height} rot={rotation_deg})"
            ));
        }
        info!(
            "Linux virtual webcam active: '{}' ({}x{}@{}fps rot={}°)",
            dev_path, width, height, fps, rotation_deg
        );
        Ok(Self { raw, dev_path })
    }

    pub fn submit_h264(&mut self, data: &[u8], _pts_us: u64, _is_keyframe: bool) {
        if self.raw.is_null() || data.is_empty() {
            return;
        }
        let r = unsafe { ard_cam_v4l2_push_h264(self.raw, data.as_ptr(), data.len() as c_int) };
        if r < 0 {
            warn!("v4l2loopback frame decode/write error on '{}'", self.dev_path);
        }
    }
}

impl Drop for LinuxCameraSink {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { ard_cam_v4l2_close(self.raw) };
            self.raw = std::ptr::null_mut();
            info!("Linux virtual webcam '{}' closed", self.dev_path);
        }
    }
}

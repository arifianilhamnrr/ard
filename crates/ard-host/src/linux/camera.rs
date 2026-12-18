use log::{info, warn};
use std::ffi::CString;
use std::fs;
use std::os::raw::{c_char, c_int};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::thread;
use std::time::Duration;

#[repr(C)]
struct ArdV4l2DeviceRaw {
    _private: [u8; 0],
}

#[repr(C)]
struct ArdLinuxCamRaw {
    _private: [u8; 0],
}

extern "C" {
    fn ard_cam_v4l2_dev_open(dev_path: *const c_char) -> *mut ArdV4l2DeviceRaw;
    fn ard_cam_v4l2_dev_push_standby(dev: *mut ArdV4l2DeviceRaw) -> c_int;
    fn ard_cam_v4l2_session_open(dev: *mut ArdV4l2DeviceRaw, rot_deg: c_int) -> *mut ArdLinuxCamRaw;
    fn ard_cam_v4l2_push_h264(cam: *mut ArdLinuxCamRaw, data: *const u8, len: c_int) -> c_int;
    fn ard_cam_v4l2_session_close(cam: *mut ArdLinuxCamRaw);
}

struct SharedV4l2Dev {
    ptr: *mut ArdV4l2DeviceRaw,
    dev_path: String,
}

unsafe impl Send for SharedV4l2Dev {}
unsafe impl Sync for SharedV4l2Dev {}

static SHARED_DEV: Mutex<Option<SharedV4l2Dev>> = Mutex::new(None);
static LIVE_ACTIVE: AtomicBool = AtomicBool::new(false);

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
    for candidate in ["/dev/video0", "/dev/video10"] {
        if Path::new(candidate).exists() {
            return Some(candidate.into());
        }
    }
    None
}

fn ensure_shared_dev() -> Result<(*mut ArdV4l2DeviceRaw, String), String> {
    let mut guard = SHARED_DEV.lock().unwrap();
    if let Some(ref existing) = *guard {
        return Ok((existing.ptr, existing.dev_path.clone()));
    }

    let Some(dev_path) = find_v4l2loopback_device() else {
        return Err(
            "No v4l2loopback device found. Run: sudo modprobe v4l2loopback devices=2 video_nr=0,10 card_label=\"ARD Tablet Camera,Iriun Webcam\" exclusive_caps=1,1 max_buffers=4"
                .into(),
        );
    };

    let c_dev = CString::new(dev_path.as_str()).map_err(|e| e.to_string())?;
    let ptr = unsafe { ard_cam_v4l2_dev_open(c_dev.as_ptr()) };
    if ptr.is_null() {
        return Err(format!(
            "Failed to open v4l2loopback MJPEG device '{dev_path}'"
        ));
    }

    info!(
        "Linux virtual webcam ready (standby MJPEG 1280x720@30fps): '{}'",
        dev_path
    );

    let raw_addr = ptr as usize;
    let _ = thread::Builder::new()
        .name("ard-cam-standby".into())
        .spawn(move || {
            let dev_ptr = raw_addr as *mut ArdV4l2DeviceRaw;
            loop {
                thread::sleep(Duration::from_millis(250));
                if !LIVE_ACTIVE.load(Ordering::Relaxed) {
                    unsafe {
                        let _ = ard_cam_v4l2_dev_push_standby(dev_ptr);
                    }
                }
            }
        });

    *guard = Some(SharedV4l2Dev {
        ptr,
        dev_path: dev_path.clone(),
    });
    Ok((ptr, dev_path))
}

/// Initialize the virtual webcam device at host startup so Waydroid/Android & Linux apps
/// immediately see ARD Tablet Camera as an active 1280x720 MJPEG capture device.
pub fn ensure_standby_started() {
    if let Err(e) = ensure_shared_dev() {
        warn!("Virtual webcam standby init skipped: {e}");
    }
}

pub struct LinuxCameraSink {
    raw: *mut ArdLinuxCamRaw,
    dev_ptr: *mut ArdV4l2DeviceRaw,
    dev_path: String,
}

unsafe impl Send for LinuxCameraSink {}

impl LinuxCameraSink {
    pub fn start(width: u32, height: u32, fps: u32, rotation_deg: u16) -> Result<Self, String> {
        let (dev_ptr, dev_path) = ensure_shared_dev()?;
        let raw = unsafe { ard_cam_v4l2_session_open(dev_ptr, rotation_deg as c_int) };
        if raw.is_null() {
            return Err(format!(
                "Failed to initialize H.264->MJPEG pipeline for '{dev_path}' ({width}x{height} rot={rotation_deg})"
            ));
        }
        LIVE_ACTIVE.store(true, Ordering::SeqCst);
        info!(
            "Linux virtual webcam live: '{}' (input {}x{}@{}fps rot={}° -> 1280x720 MJPEG)",
            dev_path, width, height, fps, rotation_deg
        );
        Ok(Self {
            raw,
            dev_ptr,
            dev_path,
        })
    }

    pub fn submit_h264(&mut self, data: &[u8], _pts_us: u64, _is_keyframe: bool) {
        if self.raw.is_null() || data.is_empty() {
            return;
        }
        let r = unsafe { ard_cam_v4l2_push_h264(self.raw, data.as_ptr(), data.len() as c_int) };
        if r < 0 {
            warn!(
                "v4l2loopback frame decode/encode error on '{}'",
                self.dev_path
            );
        }
    }
}

impl Drop for LinuxCameraSink {
    fn drop(&mut self) {
        if !self.raw.is_null() {
            unsafe { ard_cam_v4l2_session_close(self.raw) };
            self.raw = std::ptr::null_mut();
        }
        LIVE_ACTIVE.store(false, Ordering::SeqCst);
        if !self.dev_ptr.is_null() {
            unsafe {
                let _ = ard_cam_v4l2_dev_push_standby(self.dev_ptr);
            }
        }
        info!("Linux virtual webcam '{}' returned to standby", self.dev_path);
    }
}

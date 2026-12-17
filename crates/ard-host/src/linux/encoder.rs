use ard_proto::VideoCodec;
use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_void};

pub const DRM_FORMAT_XRGB8888: u32 = 0x3432_5258; // 'XR24'
pub const DRM_FORMAT_ARGB8888: u32 = 0x3432_5241; // 'AR24'
pub const DRM_FORMAT_XBGR8888: u32 = 0x3432_4258; // 'XB24'
pub const DRM_FORMAT_ABGR8888: u32 = 0x3432_4241; // 'AB24'

#[repr(C)]
struct ArdEncoderRaw {
    _private: [u8; 0],
}

#[repr(C)]
struct ArdGbmBoRaw {
    _private: [u8; 0],
}

#[repr(C)]
struct ArdXkbRaw {
    _private: [u8; 0],
}

extern "C" {
    fn ard_gbm_alloc(
        render_node: *const c_char,
        width: u32,
        height: u32,
        drm_fourcc: u32,
        prefer_linear: c_int,
        out_prime_fd: *mut c_int,
        out_stride: *mut u32,
        out_offset: *mut u32,
        out_modifier: *mut u64,
    ) -> *mut ArdGbmBoRaw;
    fn ard_gbm_free(obj: *mut ArdGbmBoRaw);

    fn ard_xkb_create(out_keymap_str: *mut *mut c_char, out_len: *mut usize) -> *mut ArdXkbRaw;
    fn ard_xkb_update_key(
        x: *mut ArdXkbRaw,
        evdev_keycode: u32,
        pressed: c_int,
        out_depressed: *mut u32,
        out_latched: *mut u32,
        out_locked: *mut u32,
        out_group: *mut u32,
    );
    fn ard_xkb_free_str(s: *mut c_char);
    fn ard_xkb_destroy(x: *mut ArdXkbRaw);

    fn ard_enc_create(
        render_node: *const c_char,
        width: c_int,
        height: c_int,
        fps: c_int,
        bitrate_kbps: c_int,
        codec_id: c_int,
    ) -> *mut ArdEncoderRaw;

    fn ard_enc_encode_dmabuf(
        e: *mut ArdEncoderRaw,
        dmabuf_fd: c_int,
        drm_fourcc: u32,
        src_w: c_int,
        src_h: c_int,
        stride: u32,
        offset: u32,
        modifier: u64,
        pts_us: i64,
        force_idr: c_int,
        out_data: *mut *mut u8,
        out_len: *mut c_int,
        out_is_keyframe: *mut c_int,
    ) -> c_int;

    fn ard_enc_encode_shm(
        e: *mut ArdEncoderRaw,
        src_data: *const u8,
        src_w: c_int,
        src_h: c_int,
        stride: c_int,
        drm_fourcc: u32,
        pts_us: i64,
        force_idr: c_int,
        out_data: *mut *mut u8,
        out_len: *mut c_int,
        out_is_keyframe: *mut c_int,
    ) -> c_int;

    fn ard_enc_get_coded_width(e: *const ArdEncoderRaw) -> c_int;
    fn ard_enc_get_coded_height(e: *const ArdEncoderRaw) -> c_int;
    fn ard_enc_get_rotation_deg(e: *const ArdEncoderRaw) -> c_int;
    fn ard_enc_destroy(e: *mut ArdEncoderRaw);
}

pub struct GbmBuffer {
    raw: *mut ArdGbmBoRaw,
    pub prime_fd: c_int,
    pub width: u32,
    pub height: u32,
    pub format: u32,
    pub stride: u32,
    pub offset: u32,
    pub modifier: u64,
}

unsafe impl Send for GbmBuffer {}
unsafe impl Sync for GbmBuffer {}

impl GbmBuffer {
    pub fn alloc(
        render_node: &str,
        width: u32,
        height: u32,
        drm_fourcc: u32,
        prefer_linear: bool,
    ) -> Option<Self> {
        let c_node = CString::new(render_node).ok()?;
        let mut prime_fd = -1;
        let mut stride = 0;
        let mut offset = 0;
        let mut modifier = 0;
        let raw = unsafe {
            ard_gbm_alloc(
                c_node.as_ptr(),
                width,
                height,
                drm_fourcc,
                if prefer_linear { 1 } else { 0 },
                &mut prime_fd,
                &mut stride,
                &mut offset,
                &mut modifier,
            )
        };
        if raw.is_null() {
            return None;
        }
        Some(Self {
            raw,
            prime_fd,
            width,
            height,
            format: drm_fourcc,
            stride,
            offset,
            modifier,
        })
    }
}

impl Drop for GbmBuffer {
    fn drop(&mut self) {
        unsafe { ard_gbm_free(self.raw) };
    }
}

pub struct XkbTracker {
    raw: *mut ArdXkbRaw,
    pub keymap_bytes: Vec<u8>,
}

impl XkbTracker {
    pub fn new() -> Result<Self, String> {
        let mut ptr: *mut c_char = std::ptr::null_mut();
        let mut len: usize = 0;
        let raw = unsafe { ard_xkb_create(&mut ptr, &mut len) };
        if raw.is_null() || ptr.is_null() || len == 0 {
            return Err("Failed to initialize libxkbcommon keymap".into());
        }
        let keymap_bytes = unsafe {
            let slice = std::slice::from_raw_parts(ptr as *const u8, len);
            let vec = slice.to_vec();
            ard_xkb_free_str(ptr);
            vec
        };
        Ok(Self { raw, keymap_bytes })
    }

    pub fn update_key(&mut self, evdev_keycode: u32, pressed: bool) -> (u32, u32, u32, u32) {
        let mut depressed = 0;
        let mut latched = 0;
        let mut locked = 0;
        let mut group = 0;
        unsafe {
            ard_xkb_update_key(
                self.raw,
                evdev_keycode,
                if pressed { 1 } else { 0 },
                &mut depressed,
                &mut latched,
                &mut locked,
                &mut group,
            );
        }
        (depressed, latched, locked, group)
    }
}

impl Drop for XkbTracker {
    fn drop(&mut self) {
        unsafe { ard_xkb_destroy(self.raw) };
    }
}

pub struct EncodedPacket {
    pub data: Vec<u8>,
    pub is_keyframe: bool,
}

pub struct VaapiEncoder {
    raw: *mut ArdEncoderRaw,
    pub width: u32,
    pub height: u32,
    pub fps: u32,
    pub bitrate_kbps: u32,
    pub codec: VideoCodec,
}

unsafe impl Send for VaapiEncoder {}

impl VaapiEncoder {
    pub fn new(
        render_node: &str,
        width: u32,
        height: u32,
        fps: u32,
        bitrate_kbps: u32,
        codec: VideoCodec,
    ) -> Result<Self, String> {
        let c_node = CString::new(render_node).map_err(|e| e.to_string())?;
        let codec_id = match codec {
            VideoCodec::H264 => 0,
            VideoCodec::Hevc => 1,
        };
        let raw = unsafe {
            ard_enc_create(
                c_node.as_ptr(),
                width as c_int,
                height as c_int,
                fps as c_int,
                bitrate_kbps as c_int,
                codec_id,
            )
        };
        if raw.is_null() {
            return Err(format!(
                "Failed to initialize VAAPI {} encoder ({}x{}@{}fps, {} kbps) on {}",
                codec.as_str(),
                width,
                height,
                fps,
                bitrate_kbps,
                render_node
            ));
        }
        Ok(Self {
            raw,
            width,
            height,
            fps,
            bitrate_kbps,
            codec,
        })
    }

    pub fn encoder_name(&self) -> String {
        match self.codec {
            VideoCodec::H264 => "h264_vaapi".into(),
            VideoCodec::Hevc => "hevc_vaapi".into(),
        }
    }

    pub fn coded_dimensions(&self) -> (u32, u32) {
        let w = unsafe { ard_enc_get_coded_width(self.raw) } as u32;
        let h = unsafe { ard_enc_get_coded_height(self.raw) } as u32;
        (w, h)
    }

    pub fn rotation_deg(&self) -> u16 {
        unsafe { ard_enc_get_rotation_deg(self.raw) as u16 }
    }

    pub fn encode_dmabuf(
        &mut self,
        bo: &GbmBuffer,
        pts_us: i64,
        force_idr: bool,
    ) -> Result<Option<EncodedPacket>, i32> {
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: c_int = 0;
        let mut is_key: c_int = 0;
        let ret = unsafe {
            ard_enc_encode_dmabuf(
                self.raw,
                bo.prime_fd,
                bo.format,
                bo.width as c_int,
                bo.height as c_int,
                bo.stride,
                bo.offset,
                bo.modifier,
                pts_us,
                if force_idr { 1 } else { 0 },
                &mut out_ptr,
                &mut out_len,
                &mut is_key,
            )
        };
        if ret < 0 {
            return Err(ret);
        }
        if out_ptr.is_null() || out_len <= 0 {
            return Ok(None);
        }
        let data = unsafe { std::slice::from_raw_parts(out_ptr, out_len as usize).to_vec() };
        Ok(Some(EncodedPacket {
            data,
            is_keyframe: is_key != 0,
        }))
    }

    pub fn encode_shm(
        &mut self,
        src_data: &[u8],
        src_w: u32,
        src_h: u32,
        stride: u32,
        drm_fourcc: u32,
        pts_us: i64,
        force_idr: bool,
    ) -> Result<Option<EncodedPacket>, i32> {
        let mut out_ptr: *mut u8 = std::ptr::null_mut();
        let mut out_len: c_int = 0;
        let mut is_key: c_int = 0;
        let ret = unsafe {
            ard_enc_encode_shm(
                self.raw,
                src_data.as_ptr(),
                src_w as c_int,
                src_h as c_int,
                stride as c_int,
                drm_fourcc,
                pts_us,
                if force_idr { 1 } else { 0 },
                &mut out_ptr,
                &mut out_len,
                &mut is_key,
            )
        };
        if ret < 0 {
            return Err(ret);
        }
        if out_ptr.is_null() || out_len <= 0 {
            return Ok(None);
        }
        let data = unsafe { std::slice::from_raw_parts(out_ptr, out_len as usize).to_vec() };
        Ok(Some(EncodedPacket {
            data,
            is_keyframe: is_key != 0,
        }))
    }
}

impl Drop for VaapiEncoder {
    fn drop(&mut self) {
        unsafe { ard_enc_destroy(self.raw) };
    }
}

#[allow(dead_code)]
fn _unused_markers(_: *const c_void, _: &CStr) {}

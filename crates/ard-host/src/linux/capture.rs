use log::{debug, info, warn};
use std::ffi::CString;
use std::os::fd::{AsFd, AsRawFd, BorrowedFd, FromRawFd, OwnedFd};
use std::ptr::NonNull;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use wayland_client::protocol::{wl_buffer, wl_output, wl_registry, wl_shm, wl_shm_pool};
use wayland_client::{Connection, Dispatch, EventQueue, Proxy, QueueHandle};
use wayland_protocols::wp::linux_dmabuf::zv1::client::{
    zwp_linux_buffer_params_v1, zwp_linux_dmabuf_v1,
};
use wayland_protocols::xdg::xdg_output::zv1::client::{zxdg_output_manager_v1, zxdg_output_v1};
use wayland_protocols_wlr::screencopy::v1::client::{
    zwlr_screencopy_frame_v1, zwlr_screencopy_manager_v1,
};

use super::encoder::{GbmBuffer, DRM_FORMAT_ARGB8888, DRM_FORMAT_XRGB8888};

pub enum OwnedCapturedFrame {
    Dmabuf {
        slot: usize,
        bo: Arc<GbmBuffer>,
        damage_pixels: u64,
        total_pixels: u64,
    },
    Shm {
        slot: usize,
        data: Vec<u8>,
        width: u32,
        height: u32,
        stride: u32,
        drm_fourcc: u32,
        damage_pixels: u64,
        total_pixels: u64,
    },
}

struct ShmBacking {
    _fd: OwnedFd,
    ptr: NonNull<u8>,
    len: usize,
    width: u32,
    height: u32,
    stride: u32,
    format: wl_shm::Format,
    drm_fourcc: u32,
    pool: wl_shm_pool::WlShmPool,
    buffer: wl_buffer::WlBuffer,
}

unsafe impl Send for ShmBacking {}

impl ShmBacking {
    fn create(
        shm: &wl_shm::WlShm,
        qh: &QueueHandle<CaptureState>,
        width: u32,
        height: u32,
        stride: u32,
        format: wl_shm::Format,
    ) -> Result<Self, String> {
        let len = (stride as usize) * (height as usize);
        let name = CString::new("ard-shm-frame").unwrap();
        let raw_fd = unsafe { libc::memfd_create(name.as_ptr(), libc::MFD_CLOEXEC) };
        if raw_fd < 0 {
            return Err("memfd_create failed".into());
        }
        let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
        if unsafe { libc::ftruncate(fd.as_raw_fd(), len as libc::off_t) } < 0 {
            return Err("ftruncate on memfd failed".into());
        }
        let ptr = unsafe {
            libc::mmap(
                std::ptr::null_mut(),
                len,
                libc::PROT_READ | libc::PROT_WRITE,
                libc::MAP_SHARED,
                fd.as_raw_fd(),
                0,
            )
        };
        if ptr == libc::MAP_FAILED {
            return Err("mmap on memfd failed".into());
        }
        let ptr = NonNull::new(ptr as *mut u8).unwrap();

        let pool = shm.create_pool(fd.as_fd(), len as i32, qh, ());
        let buffer = pool.create_buffer(0, width as i32, height as i32, stride as i32, format, qh, ());
        let drm_fourcc = wl_shm_format_to_drm(format);

        Ok(Self {
            _fd: fd,
            ptr,
            len,
            width,
            height,
            stride,
            format,
            drm_fourcc,
            pool,
            buffer,
        })
    }

    fn copy_vec(&self) -> Vec<u8> {
        unsafe { std::slice::from_raw_parts(self.ptr.as_ptr(), self.len).to_vec() }
    }
}

impl Drop for ShmBacking {
    fn drop(&mut self) {
        self.buffer.destroy();
        self.pool.destroy();
        unsafe {
            libc::munmap(self.ptr.as_ptr() as *mut libc::c_void, self.len);
        }
    }
}

struct DmabufSlot {
    bo: Arc<GbmBuffer>,
    buffer: wl_buffer::WlBuffer,
}

impl Drop for DmabufSlot {
    fn drop(&mut self) {
        self.buffer.destroy();
    }
}

fn wl_shm_format_to_drm(fmt: wl_shm::Format) -> u32 {
    match fmt {
        wl_shm::Format::Argb8888 => DRM_FORMAT_ARGB8888,
        wl_shm::Format::Xrgb8888 => DRM_FORMAT_XRGB8888,
        other => other.into(),
    }
}

#[derive(Debug, Clone, Copy)]
struct ShmSpec {
    format: wl_shm::Format,
    width: u32,
    height: u32,
    stride: u32,
}

#[derive(Debug, Clone, Copy)]
struct DmabufSpec {
    format: u32,
    width: u32,
    height: u32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FrameStatus {
    Pending,
    BufferDone,
    Ready,
    Failed,
}

struct OutputEntry {
    global_name: u32,
    output: wl_output::WlOutput,
    name: Option<String>,
    xdg_output: Option<zxdg_output_v1::ZxdgOutputV1>,
}

struct CaptureState {
    target_output_name: String,
    shm: Option<wl_shm::WlShm>,
    dmabuf: Option<zwp_linux_dmabuf_v1::ZwpLinuxDmabufV1>,
    screencopy_mgr: Option<zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1>,
    xdg_output_mgr: Option<zxdg_output_manager_v1::ZxdgOutputManagerV1>,
    outputs: Vec<OutputEntry>,

    frame_status: FrameStatus,
    shm_spec: Option<ShmSpec>,
    dmabuf_spec: Option<DmabufSpec>,
    damage_pixels: u64,
}

impl CaptureState {
    fn target_output(&self) -> Option<&wl_output::WlOutput> {
        self.outputs
            .iter()
            .find(|o| o.name.as_deref() == Some(self.target_output_name.as_str()))
            .map(|o| &o.output)
    }
}

impl Dispatch<wl_registry::WlRegistry, ()> for CaptureState {
    fn event(
        state: &mut Self,
        registry: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        match event {
            wl_registry::Event::Global {
                name,
                interface,
                version,
            } => match interface.as_str() {
                "wl_shm" => {
                    state.shm = Some(registry.bind(name, version.min(1), qh, ()));
                }
                "zwp_linux_dmabuf_v1" => {
                    state.dmabuf = Some(registry.bind(name, version.min(3), qh, ()));
                }
                "zwlr_screencopy_manager_v1" => {
                    state.screencopy_mgr = Some(registry.bind(name, version.min(3), qh, ()));
                }
                "zxdg_output_manager_v1" => {
                    let mgr: zxdg_output_manager_v1::ZxdgOutputManagerV1 =
                        registry.bind(name, version.min(3), qh, ());
                    for entry in &mut state.outputs {
                        if entry.xdg_output.is_none() {
                            let xdg = mgr.get_xdg_output(&entry.output, qh, entry.global_name);
                            entry.xdg_output = Some(xdg);
                        }
                    }
                    state.xdg_output_mgr = Some(mgr);
                }
                "wl_output" => {
                    let output: wl_output::WlOutput =
                        registry.bind(name, version.min(4), qh, name);
                    let xdg_output = state
                        .xdg_output_mgr
                        .as_ref()
                        .map(|mgr| mgr.get_xdg_output(&output, qh, name));
                    state.outputs.push(OutputEntry {
                        global_name: name,
                        output,
                        name: None,
                        xdg_output,
                    });
                }
                _ => {}
            },
            wl_registry::Event::GlobalRemove { name } => {
                state.outputs.retain(|o| o.global_name != name);
            }
            _ => {}
        }
    }
}

impl Dispatch<wl_output::WlOutput, u32> for CaptureState {
    fn event(
        state: &mut Self,
        _: &wl_output::WlOutput,
        event: wl_output::Event,
        global_name: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let wl_output::Event::Name { name } = event {
            if let Some(entry) = state.outputs.iter_mut().find(|o| o.global_name == *global_name) {
                entry.name = Some(name);
            }
        }
    }
}

impl Dispatch<zxdg_output_manager_v1::ZxdgOutputManagerV1, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &zxdg_output_manager_v1::ZxdgOutputManagerV1,
        _: zxdg_output_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zxdg_output_v1::ZxdgOutputV1, u32> for CaptureState {
    fn event(
        state: &mut Self,
        _: &zxdg_output_v1::ZxdgOutputV1,
        event: zxdg_output_v1::Event,
        global_name: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let zxdg_output_v1::Event::Name { name } = event {
            if let Some(entry) = state.outputs.iter_mut().find(|o| o.global_name == *global_name) {
                entry.name = Some(name);
            }
        }
    }
}

impl Dispatch<wl_shm::WlShm, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &wl_shm::WlShm,
        _: wl_shm::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_shm_pool::WlShmPool, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &wl_shm_pool::WlShmPool,
        _: wl_shm_pool::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_buffer::WlBuffer, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &wl_buffer::WlBuffer,
        _: wl_buffer::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwp_linux_dmabuf_v1::ZwpLinuxDmabufV1, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &zwp_linux_dmabuf_v1::ZwpLinuxDmabufV1,
        _: zwp_linux_dmabuf_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwp_linux_buffer_params_v1::ZwpLinuxBufferParamsV1, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &zwp_linux_buffer_params_v1::ZwpLinuxBufferParamsV1,
        _: zwp_linux_buffer_params_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1, ()> for CaptureState {
    fn event(
        _: &mut Self,
        _: &zwlr_screencopy_manager_v1::ZwlrScreencopyManagerV1,
        _: zwlr_screencopy_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwlr_screencopy_frame_v1::ZwlrScreencopyFrameV1, ()> for CaptureState {
    fn event(
        state: &mut Self,
        _: &zwlr_screencopy_frame_v1::ZwlrScreencopyFrameV1,
        event: zwlr_screencopy_frame_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match event {
            zwlr_screencopy_frame_v1::Event::Buffer {
                format,
                width,
                height,
                stride,
            } => {
                if let wayland_client::WEnum::Value(fmt) = format {
                    state.shm_spec = Some(ShmSpec {
                        format: fmt,
                        width,
                        height,
                        stride,
                    });
                }
            }
            zwlr_screencopy_frame_v1::Event::LinuxDmabuf {
                format,
                width,
                height,
            } => {
                state.dmabuf_spec = Some(DmabufSpec {
                    format,
                    width,
                    height,
                });
            }
            zwlr_screencopy_frame_v1::Event::BufferDone => {
                state.frame_status = FrameStatus::BufferDone;
            }
            zwlr_screencopy_frame_v1::Event::Damage { width, height, .. } => {
                state.damage_pixels = state
                    .damage_pixels
                    .saturating_add((width as u64).saturating_mul(height as u64));
            }
            zwlr_screencopy_frame_v1::Event::Ready { .. } => {
                state.frame_status = FrameStatus::Ready;
            }
            zwlr_screencopy_frame_v1::Event::Failed => {
                state.frame_status = FrameStatus::Failed;
            }
            _ => {}
        }
    }
}

pub struct WaylandCapturer {
    conn: Connection,
    queue: EventQueue<CaptureState>,
    state: CaptureState,
    render_node: String,
    use_dmabuf: bool,
    prefer_linear: bool,
    dmabuf_slots: [Option<DmabufSlot>; 2],
    shm_backing: Option<ShmBacking>,
}

impl WaylandCapturer {
    pub fn new(output_name: &str, render_node: &str, prefer_dmabuf: bool) -> Result<Self, String> {
        let conn = Connection::connect_to_env()
            .map_err(|e| format!("Failed to connect to Wayland display: {e}"))?;
        let mut queue = conn.new_event_queue::<CaptureState>();
        let qh = queue.handle();

        let mut state = CaptureState {
            target_output_name: output_name.to_string(),
            shm: None,
            dmabuf: None,
            screencopy_mgr: None,
            xdg_output_mgr: None,
            outputs: Vec::new(),
            frame_status: FrameStatus::Pending,
            shm_spec: None,
            dmabuf_spec: None,
            damage_pixels: 0,
        };

        let _registry = conn.display().get_registry(&qh, ());
        queue.roundtrip(&mut state).map_err(|e| e.to_string())?;
        queue.roundtrip(&mut state).map_err(|e| e.to_string())?;

        if state.screencopy_mgr.is_none() {
            return Err("Compositor does not expose zwlr_screencopy_manager_v1".into());
        }
        if state.shm.is_none() {
            return Err("Compositor does not expose wl_shm".into());
        }
        if state.target_output().is_none() {
            let names: Vec<_> = state
                .outputs
                .iter()
                .filter_map(|o| o.name.as_deref())
                .collect();
            return Err(format!(
                "Output '{output_name}' not found in Wayland outputs (available: {names:?})"
            ));
        }

        let use_dmabuf = prefer_dmabuf && state.dmabuf.is_some();
        info!(
            "WaylandCapturer attached to '{}' (dmabuf_2slot={})",
            output_name, use_dmabuf
        );

        Ok(Self {
            conn,
            queue,
            state,
            render_node: render_node.to_string(),
            use_dmabuf,
            prefer_linear: false,
            dmabuf_slots: [None, None],
            shm_backing: None,
        })
    }

    pub fn disable_dmabuf(&mut self) {
        if self.use_dmabuf {
            warn!("Disabling zero-copy DMA-BUF capture; switching to SHM -> VAAPI");
            self.use_dmabuf = false;
            self.dmabuf_slots = [None, None];
        }
    }

    pub fn capture_into_slot(
        &mut self,
        slot: usize,
        wait_for_damage: bool,
        timeout: Duration,
        stop_flag: &Arc<AtomicBool>,
    ) -> Result<Option<OwnedCapturedFrame>, String> {
        let qh = self.queue.handle();
        let _ = self.queue.dispatch_pending(&mut self.state);

        let mgr = self
            .state
            .screencopy_mgr
            .as_ref()
            .ok_or("Missing screencopy manager")?
            .clone();
        let output = self
            .state
            .target_output()
            .ok_or("Target output disappeared")?
            .clone();

        self.state.frame_status = FrameStatus::Pending;
        self.state.shm_spec = None;
        self.state.dmabuf_spec = None;
        self.state.damage_pixels = 0;

        let frame = mgr.capture_output(1, &output, &qh, ());
        self.conn.flush().map_err(|e| e.to_string())?;

        let spec_deadline = Instant::now() + Duration::from_millis(400);
        while self.state.frame_status == FrameStatus::Pending {
            if stop_flag.load(Ordering::Relaxed) || Instant::now() >= spec_deadline {
                frame.destroy();
                let _ = self.conn.flush();
                return Ok(None);
            }
            self.pump_events(Duration::from_millis(8))?;
            if mgr.version() < 3 && self.state.shm_spec.is_some() {
                break;
            }
        }

        if self.state.frame_status == FrameStatus::Failed {
            frame.destroy();
            return Ok(None);
        }

        let mut using_dmabuf = false;
        if self.use_dmabuf {
            if let (Some(spec), Some(dmabuf_mgr)) =
                (self.state.dmabuf_spec, self.state.dmabuf.clone())
            {
                let need_alloc = match &self.dmabuf_slots[slot] {
                    Some(s) => {
                        s.bo.width != spec.width
                            || s.bo.height != spec.height
                            || s.bo.format != spec.format
                    }
                    None => true,
                };
                if need_alloc {
                    self.dmabuf_slots[slot] = None;
                    if let Some(bo) = GbmBuffer::alloc(
                        &self.render_node,
                        spec.width,
                        spec.height,
                        spec.format,
                        self.prefer_linear,
                    ) {
                        let params = dmabuf_mgr.create_params(&qh, ());
                        let bfd = unsafe { BorrowedFd::borrow_raw(bo.prime_fd) };
                        params.add(
                            bfd,
                            0,
                            bo.offset,
                            bo.stride,
                            (bo.modifier >> 32) as u32,
                            (bo.modifier & 0xFFFF_FFFF) as u32,
                        );
                        let wl_buf = params.create_immed(
                            bo.width as i32,
                            bo.height as i32,
                            bo.format,
                            zwp_linux_buffer_params_v1::Flags::empty(),
                            &qh,
                            (),
                        );
                        params.destroy();
                        debug!(
                            "Allocated DMA-BUF slot[{}] {}x{} fourcc=0x{:08x} stride={} mod=0x{:x}",
                            slot, bo.width, bo.height, bo.format, bo.stride, bo.modifier
                        );
                        self.dmabuf_slots[slot] = Some(DmabufSlot {
                            bo: Arc::new(bo),
                            buffer: wl_buf,
                        });
                    } else {
                        warn!("GBM DMA-BUF allocation failed; falling back to wl_shm");
                        self.use_dmabuf = false;
                    }
                }
                if self.dmabuf_slots[slot].is_some() {
                    using_dmabuf = true;
                }
            }
        }

        if !using_dmabuf {
            let spec = self
                .state
                .shm_spec
                .ok_or("No shm buffer spec offered by compositor")?;
            let need_alloc = match &self.shm_backing {
                Some(b) => {
                    b.width != spec.width
                        || b.height != spec.height
                        || b.stride != spec.stride
                        || b.format != spec.format
                }
                None => true,
            };
            if need_alloc {
                self.shm_backing = None;
                let shm = self.state.shm.as_ref().unwrap().clone();
                let backing = ShmBacking::create(
                    &shm,
                    &qh,
                    spec.width,
                    spec.height,
                    spec.stride,
                    spec.format,
                )?;
                self.shm_backing = Some(backing);
            }
        }

        self.state.frame_status = FrameStatus::Pending;
        let wl_buf = if using_dmabuf {
            &self.dmabuf_slots[slot].as_ref().unwrap().buffer
        } else {
            &self.shm_backing.as_ref().unwrap().buffer
        };

        if wait_for_damage && mgr.version() >= 2 {
            frame.copy_with_damage(wl_buf);
        } else {
            frame.copy(wl_buf);
        }
        self.conn.flush().map_err(|e| e.to_string())?;

        let deadline = Instant::now() + timeout;
        while self.state.frame_status == FrameStatus::Pending {
            if stop_flag.load(Ordering::Relaxed) || Instant::now() >= deadline {
                frame.destroy();
                let _ = self.conn.flush();
                return Ok(None);
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            self.pump_events(remaining.min(Duration::from_millis(8)))?;
        }

        frame.destroy();
        let _ = self.conn.flush();

        if self.state.frame_status == FrameStatus::Failed {
            if using_dmabuf && !self.prefer_linear {
                warn!("Tiled DMA-BUF screencopy rejected by compositor; retrying with LINEAR modifier");
                self.prefer_linear = true;
                self.dmabuf_slots = [None, None];
            } else {
                self.dmabuf_slots[slot] = None;
            }
            self.shm_backing = None;
            return Ok(None);
        }

        if using_dmabuf {
            let bo = self.dmabuf_slots[slot].as_ref().unwrap().bo.clone();
            let total_pixels = (bo.width as u64) * (bo.height as u64);
            Ok(Some(OwnedCapturedFrame::Dmabuf {
                slot,
                bo,
                damage_pixels: self.state.damage_pixels,
                total_pixels,
            }))
        } else {
            let shm = self.shm_backing.as_ref().unwrap();
            let total_pixels = (shm.width as u64) * (shm.height as u64);
            Ok(Some(OwnedCapturedFrame::Shm {
                slot,
                data: shm.copy_vec(),
                width: shm.width,
                height: shm.height,
                stride: shm.stride,
                drm_fourcc: shm.drm_fourcc,
                damage_pixels: self.state.damage_pixels,
                total_pixels,
            }))
        }
    }

    fn pump_events(&mut self, wait: Duration) -> Result<(), String> {
        self.queue
            .dispatch_pending(&mut self.state)
            .map_err(|e| e.to_string())?;
        if self.state.frame_status != FrameStatus::Pending {
            return Ok(());
        }
        let _ = self.conn.flush();
        if let Some(guard) = self.queue.prepare_read() {
            let fd = guard.connection_fd().as_raw_fd();
            let mut pfd = libc::pollfd {
                fd,
                events: libc::POLLIN,
                revents: 0,
            };
            let timeout_ms = wait.as_millis().clamp(1, i32::MAX as u128) as libc::c_int;
            let rc = unsafe { libc::poll(&mut pfd, 1, timeout_ms) };
            if rc > 0 && (pfd.revents & libc::POLLIN) != 0 {
                let _ = guard.read();
            } else {
                drop(guard);
            }
        }
        self.queue
            .dispatch_pending(&mut self.state)
            .map_err(|e| e.to_string())?;
        Ok(())
    }
}

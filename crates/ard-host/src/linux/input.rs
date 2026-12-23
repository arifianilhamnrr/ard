use log::{info, warn};
use std::ffi::CString;
use std::io::Write;
use std::os::fd::{AsFd, AsRawFd, FromRawFd, OwnedFd};
use std::sync::mpsc::{self, Receiver, Sender};
use std::thread;
use std::time::Instant;

use wayland_client::protocol::{wl_keyboard, wl_output, wl_pointer, wl_registry, wl_seat};
use wayland_client::{Connection, Dispatch, Proxy, QueueHandle};
use wayland_protocols::xdg::xdg_output::zv1::client::{zxdg_output_manager_v1, zxdg_output_v1};
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::{
    zwp_virtual_keyboard_manager_v1, zwp_virtual_keyboard_v1,
};
use wayland_protocols_wlr::virtual_pointer::v1::client::{
    zwlr_virtual_pointer_manager_v1, zwlr_virtual_pointer_v1,
};

use super::encoder::XkbTracker;
use crate::backend::InputCommand;

struct InputOutputEntry {
    global_name: u32,
    output: wl_output::WlOutput,
    name: Option<String>,
    xdg_output: Option<zxdg_output_v1::ZxdgOutputV1>,
}

struct InputState {
    target_output_name: String,
    seat: Option<wl_seat::WlSeat>,
    pointer_mgr: Option<zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1>,
    keyboard_mgr: Option<zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1>,
    xdg_output_mgr: Option<zxdg_output_manager_v1::ZxdgOutputManagerV1>,
    outputs: Vec<InputOutputEntry>,
}

impl InputState {
    fn target_output(&self) -> Option<&wl_output::WlOutput> {
        self.outputs
            .iter()
            .find(|o| o.name.as_deref() == Some(self.target_output_name.as_str()))
            .map(|o| &o.output)
    }
}

impl Dispatch<wl_registry::WlRegistry, ()> for InputState {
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
                "wl_seat" => {
                    if state.seat.is_none() {
                        state.seat = Some(registry.bind(name, version.min(7), qh, ()));
                    }
                }
                "zwlr_virtual_pointer_manager_v1" => {
                    state.pointer_mgr = Some(registry.bind(name, version.min(2), qh, ()));
                }
                "zwp_virtual_keyboard_manager_v1" => {
                    state.keyboard_mgr = Some(registry.bind(name, version.min(1), qh, ()));
                }
                "zxdg_output_manager_v1" => {
                    let mgr: zxdg_output_manager_v1::ZxdgOutputManagerV1 =
                        registry.bind(name, version.min(3), qh, ());
                    for entry in &mut state.outputs {
                        if entry.xdg_output.is_none() {
                            entry.xdg_output =
                                Some(mgr.get_xdg_output(&entry.output, qh, entry.global_name));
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
                    state.outputs.push(InputOutputEntry {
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

impl Dispatch<wl_seat::WlSeat, ()> for InputState {
    fn event(
        _: &mut Self,
        _: &wl_seat::WlSeat,
        _: wl_seat::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<wl_output::WlOutput, u32> for InputState {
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

impl Dispatch<zxdg_output_manager_v1::ZxdgOutputManagerV1, ()> for InputState {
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

impl Dispatch<zxdg_output_v1::ZxdgOutputV1, u32> for InputState {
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

impl Dispatch<zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1, ()> for InputState {
    fn event(
        _: &mut Self,
        _: &zwlr_virtual_pointer_manager_v1::ZwlrVirtualPointerManagerV1,
        _: zwlr_virtual_pointer_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1, ()> for InputState {
    fn event(
        _: &mut Self,
        _: &zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1,
        _: zwlr_virtual_pointer_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1, ()> for InputState {
    fn event(
        _: &mut Self,
        _: &zwp_virtual_keyboard_manager_v1::ZwpVirtualKeyboardManagerV1,
        _: zwp_virtual_keyboard_manager_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

impl Dispatch<zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1, ()> for InputState {
    fn event(
        _: &mut Self,
        _: &zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1,
        _: zwp_virtual_keyboard_v1::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}

#[derive(Clone)]
pub struct InputHandle {
    tx: Sender<InputCommand>,
}

impl InputHandle {
    pub fn send(&self, cmd: InputCommand) {
        let _ = self.tx.send(cmd);
    }
}

pub fn spawn_input_thread(output_name: String) -> InputHandle {
    let (tx, rx) = mpsc::channel();
    thread::Builder::new()
        .name("ard-input".into())
        .spawn(move || {
            if let Err(e) = run_input_loop(&output_name, rx) {
                warn!("Virtual input thread stopped: {e}");
            }
        })
        .expect("Failed to spawn input thread");
    InputHandle { tx }
}

fn create_keymap_fd(bytes: &[u8]) -> Result<OwnedFd, String> {
    let name = CString::new("ard-xkb-keymap").unwrap();
    let raw_fd = unsafe { libc::memfd_create(name.as_ptr(), libc::MFD_CLOEXEC) };
    if raw_fd < 0 {
        return Err("memfd_create for keymap failed".into());
    }
    let fd = unsafe { OwnedFd::from_raw_fd(raw_fd) };
    let mut file = std::fs::File::from(fd);
    file.write_all(bytes).map_err(|e| e.to_string())?;
    let raw = unsafe { libc::dup(file.as_raw_fd()) };
    if raw < 0 {
        return Err("dup keymap fd failed".into());
    }
    unsafe {
        libc::lseek(raw, 0, libc::SEEK_SET);
        Ok(OwnedFd::from_raw_fd(raw))
    }
}

fn run_input_loop(output_name: &str, rx: Receiver<InputCommand>) -> Result<(), String> {
    let conn = Connection::connect_to_env().map_err(|e| e.to_string())?;
    let mut queue = conn.new_event_queue::<InputState>();
    let qh = queue.handle();

    let mut state = InputState {
        target_output_name: output_name.to_string(),
        seat: None,
        pointer_mgr: None,
        keyboard_mgr: None,
        xdg_output_mgr: None,
        outputs: Vec::new(),
    };

    let _reg = conn.display().get_registry(&qh, ());
    queue.roundtrip(&mut state).map_err(|e| e.to_string())?;
    queue.roundtrip(&mut state).map_err(|e| e.to_string())?;

    let create_pointer = |st: &InputState| -> Option<zwlr_virtual_pointer_v1::ZwlrVirtualPointerV1> {
        let mgr = st.pointer_mgr.as_ref()?;
        let seat = st.seat.as_ref();
        if let Some(out) = st.target_output() {
            if mgr.version() >= 2 {
                return Some(mgr.create_virtual_pointer_with_output(seat, Some(out), &qh, ()));
            }
        }
        Some(mgr.create_virtual_pointer(seat, &qh, ()))
    };

    let mut vptr = create_pointer(&state);
    let mut xkb = XkbTracker::new()?;
    let vkbd = match (&state.keyboard_mgr, &state.seat) {
        (Some(mgr), Some(seat)) => {
            let kb = mgr.create_virtual_keyboard(seat, &qh, ());
            let fd = create_keymap_fd(&xkb.keymap_bytes)?;
            kb.keymap(
                wl_keyboard::KeymapFormat::XkbV1.into(),
                fd.as_fd(),
                xkb.keymap_bytes.len() as u32,
            );
            Some(kb)
        }
        _ => {
            warn!("Virtual keyboard manager or seat unavailable");
            None
        }
    };

    let _ = conn.flush();
    info!(
        "Wayland virtual input ready for '{}' (pointer={}, keyboard={})",
        output_name,
        vptr.is_some(),
        vkbd.is_some()
    );

    let start = Instant::now();
    while let Ok(cmd) = rx.recv() {
        let ts_ms = start.elapsed().as_millis() as u32;
        match cmd {
            InputCommand::PointerAbs { x, y } => {
                if let Some(p) = &vptr {
                    let nx = (x.clamp(0.0, 1.0) * 65535.0) as u32;
                    let ny = (y.clamp(0.0, 1.0) * 65535.0) as u32;
                    p.motion_absolute(ts_ms, nx, ny, 65535, 65535);
                    p.frame();
                }
            }
            InputCommand::PointerRel { dx, dy } => {
                if let Some(p) = &vptr {
                    p.motion(ts_ms, dx as f64, dy as f64);
                    p.frame();
                }
            }
            // Wayland has no click count; compositors and apps derive double clicks themselves.
            InputCommand::PointerBtn { button, pressed, .. } => {
                if let Some(p) = &vptr {
                    let st = if pressed {
                        wl_pointer::ButtonState::Pressed
                    } else {
                        wl_pointer::ButtonState::Released
                    };
                    p.button(ts_ms, button, st);
                    p.frame();
                }
            }
            InputCommand::PointerScroll { dx, dy } => {
                if let Some(p) = &vptr {
                    p.axis_source(wl_pointer::AxisSource::Finger);
                    if dy.abs() > 0.001 {
                        p.axis(ts_ms, wl_pointer::Axis::VerticalScroll, dy as f64);
                    }
                    if dx.abs() > 0.001 {
                        p.axis(ts_ms, wl_pointer::Axis::HorizontalScroll, dx as f64);
                    }
                    p.frame();
                }
            }
            InputCommand::KeyEvent { keycode, pressed } => {
                if let Some(kb) = &vkbd {
                    let (dep, lat, loc, grp) = xkb.update_key(keycode, pressed);
                    kb.key(ts_ms, keycode, if pressed { 1 } else { 0 });
                    kb.modifiers(dep, lat, loc, grp);
                }
            }
            InputCommand::RebindOutput => {
                let _ = queue.roundtrip(&mut state);
                if let Some(old) = vptr.take() {
                    old.destroy();
                }
                vptr = create_pointer(&state);
            }
            InputCommand::Shutdown => break,
        }
        let _ = conn.flush();
        let _ = queue.dispatch_pending(&mut state);
    }

    if let Some(p) = vptr {
        p.destroy();
    }
    if let Some(k) = vkbd {
        k.destroy();
    }
    let _ = conn.flush();
    Ok(())
}

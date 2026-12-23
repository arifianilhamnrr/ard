mod auth;
mod backend;
#[cfg(target_os = "linux")]
mod linux;
#[cfg(target_os = "macos")]
mod macos;

use std::io::BufReader;
use std::net::{SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::os::fd::AsRawFd;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, TrySendError};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use ard_proto::{
    read_message, write_message, AudioMode, DiscoveryBeacon, ErrorMsg, Message, PairResponseMsg,
    ReconfigureMsg, StreamConfigMsg, WelcomeMsg, DEFAULT_PORT, DISCOVERY_PORT,
    FRAME_FLAG_KEYFRAME, PROTOCOL_VERSION,
};
use clap::Parser;
use log::{debug, error, info, warn};

use crate::auth::AuthManager;
use crate::backend::{
    init_environment, spawn_input, BackendConfig, InputCommand, PlatformAudioStreamer,
    PlatformCameraSink, PlatformInputHandle, PlatformMicSink, PlatformSession, StreamParams,
    StreamSession, TrayController, TrayStatus,
};

#[derive(Parser, Debug)]
#[command(
    name = "ard-host",
    about = "ARD Remote Display Host (Linux Hyprland VAAPI / macOS VideoToolbox)"
)]
struct Args {
    /// TCP bind address
    #[arg(long, default_value = "0.0.0.0")]
    bind: String,

    /// TCP listening port (also forwarded via adb reverse)
    #[arg(long, default_value_t = DEFAULT_PORT)]
    port: u16,

    /// Output name (Linux Hyprland output e.g. HEADLESS-TAB; macOS display index e.g. 0 or 1)
    #[arg(long, default_value = "HEADLESS-TAB")]
    output: String,

    /// DRM VAAPI render node (Linux only)
    #[arg(long, default_value = "/dev/dri/renderD128")]
    render_node: String,

    /// Disable automatic `adb reverse tcp:<port> tcp:<port>` watcher
    #[arg(long, default_value_t = false)]
    no_adb: bool,

    /// Disable UDP LAN auto-discovery beacon
    #[arg(long, default_value_t = false)]
    no_discovery: bool,

    /// Force wl_shm capture on Linux instead of trying zero-copy DMA-BUF first
    #[arg(long, default_value_t = false)]
    no_dmabuf: bool,

    /// Optional custom 4-digit pairing PIN (default: random 4-digit PIN shown at startup)
    #[arg(long)]
    pin: Option<String>,

    /// Disable LAN pairing authentication (allow any LAN client without pairing)
    #[arg(long, default_value_t = false)]
    no_auth: bool,

    /// Disable system tray icon
    #[arg(long, default_value_t = false)]
    no_tray: bool,
}

fn hostname_string() -> String {
    if let Ok(s) = std::fs::read_to_string("/etc/hostname") {
        let trimmed = s.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    if let Ok(out) = Command::new("hostname").output() {
        let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if !s.is_empty() {
            return s;
        }
    }
    "ard-host".into()
}

fn resolve_adb_binary() -> std::path::PathBuf {
    let mut candidates: Vec<std::path::PathBuf> = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            // Bundled inside macOS ARD Host.app/Contents/MacOS/adb or sibling binary
            candidates.push(dir.join("adb"));
            // Bundled inside macOS ARD Host.app/Contents/Resources/adb
            candidates.push(dir.join("../Resources/adb"));
            candidates.push(dir.join("../Resources/platform-tools/adb"));
        }
    }
    #[cfg(target_os = "linux")]
    {
        // On Linux, prefer distro-packaged /usr/bin/adb (matches system udev/libusb & other services)
        candidates.push(std::path::PathBuf::from("/usr/bin/adb"));
        candidates.push(std::path::PathBuf::from("/usr/local/bin/adb"));
    }
    if let Ok(home) = std::env::var("HOME") {
        let h = std::path::PathBuf::from(home);
        candidates.push(h.join("Library/Android/sdk/platform-tools/adb"));
        candidates.push(h.join("Android/Sdk/platform-tools/adb"));
        candidates.push(h.join(".local/bin/adb"));
    }
    candidates.push(std::path::PathBuf::from("/opt/homebrew/bin/adb"));
    candidates.push(std::path::PathBuf::from("/usr/local/bin/adb"));
    candidates.push(std::path::PathBuf::from("/usr/bin/adb"));

    for p in candidates {
        if p.is_file() {
            return p;
        }
    }
    std::path::PathBuf::from("adb")
}

fn spawn_adb_watcher(port: u16) {
    thread::Builder::new()
        .name("ard-adb".into())
        .spawn(move || {
            let adb = resolve_adb_binary();
            info!("ADB auto-reverse watcher using: {}", adb.display());
            // Warm up adb server once so USB devices attach immediately
            let _ = Command::new(&adb)
                .arg("start-server")
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();

            let mut active_serials: Vec<String> = Vec::new();
            let spec = format!("tcp:{port}");
            loop {
                let mut online: Vec<String> = Vec::new();
                if let Ok(out) = Command::new(&adb).arg("devices").output() {
                    if out.status.success() {
                        let txt = String::from_utf8_lossy(&out.stdout);
                        for line in txt.lines().skip(1) {
                            let mut parts = line.split_whitespace();
                            if let (Some(serial), Some("device")) = (parts.next(), parts.next()) {
                                online.push(serial.to_string());
                            }
                        }
                    }
                }

                for serial in &online {
                    let list = Command::new(&adb)
                        .args(["-s", serial, "reverse", "--list"])
                        .output();
                    let already = match list {
                        Ok(o) => String::from_utf8_lossy(&o.stdout).contains(&spec),
                        Err(_) => false,
                    };
                    if !already {
                        match Command::new(&adb)
                            .args(["-s", serial, "reverse", &spec, &spec])
                            .output()
                        {
                            Ok(o) if o.status.success() => {
                                info!("ADB reverse active ({serial}): {spec} -> {spec}");
                            }
                            Ok(o) => {
                                debug!(
                                    "adb reverse ({serial}) failed: {}",
                                    String::from_utf8_lossy(&o.stderr)
                                );
                            }
                            Err(_) => {}
                        }
                    }
                }

                for old in &active_serials {
                    if !online.contains(old) {
                        info!("ADB device detached ({old})");
                    }
                }
                active_serials = online;
                thread::sleep(Duration::from_secs(2));
            }
        })
        .ok();
}

fn spawn_discovery_service(port: u16, host_id: String, host_name: String, output_name: String) {
    let beacon = DiscoveryBeacon {
        host_id: host_id.clone(),
        host_name: host_name.clone(),
        os_name: std::env::consts::OS.to_string(),
        port,
        output_name: output_name.clone(),
        version: PROTOCOL_VERSION,
    };

    // 1. UDP discovery listener (responds immediately to "ARD_DISCOVER" probes) + periodic broadcast
    thread::Builder::new()
        .name("ard-discovery".into())
        .spawn(move || {
            let sock = match UdpSocket::bind(format!("0.0.0.0:{DISCOVERY_PORT}")) {
                Ok(s) => s,
                Err(_) => match UdpSocket::bind("0.0.0.0:0") {
                    Ok(s) => s,
                    Err(e) => {
                        warn!("Could not bind UDP discovery socket: {e}");
                        return;
                    }
                },
            };
            let _ = sock.set_broadcast(true);
            let _ = sock.set_read_timeout(Some(Duration::from_millis(400)));
            let Ok(payload) = serde_json::to_vec(&beacon) else {
                return;
            };
            let target = format!("255.255.255.255:{DISCOVERY_PORT}");
            let mut buf = [0u8; 256];
            let mut last_bcast = Instant::now() - Duration::from_secs(10);

            loop {
                if let Ok((n, src)) = sock.recv_from(&mut buf) {
                    let msg = &buf[..n];
                    if msg.starts_with(b"ARD_DISCOVER") {
                        let _ = sock.send_to(&payload, src);
                    }
                }
                if last_bcast.elapsed() >= Duration::from_secs(2) {
                    let _ = sock.send_to(&payload, &target);
                    last_bcast = Instant::now();
                }
            }
        })
        .ok();

    // 2. Native mDNS advertisement (_ard._tcp) via avahi-publish-service (Linux) or dns-sd (macOS)
    thread::Builder::new()
        .name("ard-mdns".into())
        .spawn(move || {
            let port_str = port.to_string();
            let txt_id = format!("host_id={host_id}");
            let txt_os = format!("os={}", std::env::consts::OS);
            let txt_out = format!("output={output_name}");

            #[cfg(target_os = "linux")]
            let child: Option<Child> = Command::new("avahi-publish-service")
                .args([
                    "-s",
                    &host_name,
                    "_ard._tcp",
                    &port_str,
                    &txt_id,
                    &txt_os,
                    &txt_out,
                ])
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .ok();

            #[cfg(target_os = "macos")]
            let child: Option<Child> = Command::new("dns-sd")
                .args([
                    "-R",
                    &host_name,
                    "_ard._tcp",
                    "local",
                    &port_str,
                    &txt_id,
                    &txt_os,
                    &txt_out,
                ])
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()
                .ok();

            if let Some(mut c) = child {
                info!("mDNS service published: '{host_name}._ard._tcp' (host_id={host_id})");
                let _ = c.wait();
            } else {
                debug!("mDNS publisher CLI not available; relying on UDP discovery");
            }
        })
        .ok();
}

#[cfg(target_os = "macos")]
fn setup_macos_app_logging() {
    use std::fs::OpenOptions;
    use std::os::fd::IntoRawFd;
    // When launched via Finder / Spotlight (.app bundle), stderr is not a TTY.
    // Redirect stdout & stderr to ~/Library/Logs/ard-host.log so the Menu Bar "Open Log File" shows live logs.
    if unsafe { libc::isatty(libc::STDERR_FILENO) } == 0 && std::env::var_os("ARD_NO_LOGFILE").is_none() {
        if let Ok(home) = std::env::var("HOME") {
            let log_dir = std::path::PathBuf::from(home).join("Library/Logs");
            let _ = std::fs::create_dir_all(&log_dir);
            let log_path = log_dir.join("ard-host.log");
            if let Ok(file) = OpenOptions::new().create(true).append(true).open(&log_path) {
                let fd = file.into_raw_fd();
                unsafe {
                    libc::dup2(fd, libc::STDOUT_FILENO);
                    libc::dup2(fd, libc::STDERR_FILENO);
                    if fd > 2 {
                        libc::close(fd);
                    }
                }
            }
        }
    }
}

fn main() {
    #[cfg(target_os = "macos")]
    setup_macos_app_logging();

    env_logger::Builder::from_env(env_logger::Env::default().default_filter_or("info")).init();

    // Filter out macOS LaunchServices "-psn_..." process serial arguments before clap parses CLI flags
    let filtered_args: Vec<String> = std::env::args()
        .filter(|a| !a.starts_with("-psn_"))
        .collect();
    let args = Args::parse_from(filtered_args);

    let cfg = BackendConfig {
        output_name: args.output.clone(),
        render_node: args.render_node.clone(),
        prefer_dmabuf: !args.no_dmabuf,
    };

    let host_name = hostname_string();
    let auth = Arc::new(AuthManager::load_or_init(
        &host_name,
        args.pin.clone(),
        !args.no_auth,
    ));

    let bind_addr = format!("{}:{}", args.bind, args.port);
    let listener = match TcpListener::bind(&bind_addr) {
        Ok(l) => l,
        Err(e) if e.kind() == std::io::ErrorKind::AddrInUse => {
            warn!("ARD host is already running on {bind_addr} (check the Menu Bar / Tray icon). Exiting duplicate instance.");
            return;
        }
        Err(e) => panic!("Failed to bind {bind_addr}: {e}"),
    };

    init_environment(&cfg);

    if !args.no_adb {
        spawn_adb_watcher(args.port);
    }
    if !args.no_discovery {
        spawn_discovery_service(args.port, auth.host_id(), host_name.clone(), args.output.clone());
    }

    let input = spawn_input(&cfg);

    info!(
        "ARD host listening on {} (os={}, output={})",
        bind_addr,
        std::env::consts::OS,
        args.output
    );
    info!("==================================================");
    info!("  Host Name      : {}", host_name);
    info!("  Host ID        : {}", auth.host_id());
    info!("  Pairing PIN    : {}  (enter once on tablet for Wi-Fi)", auth.pin());
    info!("  Paired Devices : {}", auth.paired_count());
    info!("==================================================");

    let active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>> = Arc::new(Mutex::new(None));
    let initial_tray = TrayStatus {
        host_id: auth.host_id(),
        host_name: host_name.clone(),
        port: args.port,
        pin: auth.pin().to_string(),
        paired_count: auth.paired_count(),
        connected_client: None,
        stream_summary: String::new(),
    };
    let tray = if args.no_tray {
        TrayController::disabled(initial_tray)
    } else {
        TrayController::spawn(initial_tray, active_cancel.clone())
    };

    let run_server = move |tray_for_server: TrayController| {
        for incoming in listener.incoming() {
            let stream = match incoming {
                Ok(s) => s,
                Err(e) => {
                    warn!("Accept error: {e}");
                    continue;
                }
            };
            let peer_addr = stream.peer_addr().ok();
            let peer = peer_addr
                .map(|a| a.to_string())
                .unwrap_or_else(|| "unknown".into());
            info!("Client connected from {peer}");

            let session_cfg = cfg.clone();
            let input_handle = input.clone();
            let auth_ref = auth.clone();
            let cancel_slot = active_cancel.clone();
            let tray_ref = tray_for_server.clone();

            thread::Builder::new()
                .name(format!("session-{peer}"))
                .spawn(move || {
                    if let Err(e) = handle_connection(
                        stream,
                        peer_addr,
                        &peer,
                        session_cfg,
                        input_handle,
                        auth_ref,
                        cancel_slot,
                        tray_ref,
                    ) {
                        warn!("Session {peer} ended with error: {e}");
                    } else {
                        info!("Session {peer} closed cleanly");
                    }
                })
                .ok();
        }
    };

    #[cfg(target_os = "macos")]
    {
        if !args.no_tray {
            let tray_bg = tray.clone();
            thread::Builder::new()
                .name("ard-server".into())
                .spawn(move || run_server(tray_bg))
                .expect("failed to spawn ARD TCP server thread");
            tray.run_main_loop();
            return;
        }
    }

    run_server(tray);
}

fn send_msg(writer: &Arc<Mutex<TcpStream>>, msg: &Message) -> Result<(), String> {
    let mut guard = writer.lock().unwrap();
    write_message(&mut *guard, msg).map_err(|e| e.to_string())
}

#[allow(clippy::too_many_arguments)]
fn handle_connection(
    stream: TcpStream,
    peer_addr: Option<SocketAddr>,
    peer: &str,
    cfg: BackendConfig,
    input: PlatformInputHandle,
    auth: Arc<AuthManager>,
    active_cancel: Arc<Mutex<Option<Arc<AtomicBool>>>>,
    tray: TrayController,
) -> Result<(), String> {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
    // Mark TCP stream as DSCP CS4 / WMM Video (AC_VI) so Wi-Fi routers prioritize stream packets
    #[cfg(unix)]
    unsafe {
        let tos: libc::c_int = 0x80; // DSCP CS4 (Video)
        let _ = libc::setsockopt(
            stream.as_raw_fd(),
            libc::IPPROTO_IP,
            libc::IP_TOS,
            (&tos as *const libc::c_int) as *const libc::c_void,
            std::mem::size_of::<libc::c_int>() as libc::socklen_t,
        );
    }

    let read_stream = stream.try_clone().map_err(|e| e.to_string())?;
    let writer = Arc::new(Mutex::new(stream));

    let mut reader = BufReader::new(read_stream);
    let first_msg = read_message(&mut reader).map_err(|e| format!("Handshake read failed: {e}"))?;

    // Handle one-time PIN pairing request without interrupting any active display stream!
    if let Message::PairRequest(req) = first_msg {
        let resp = match auth.pair_client(&req.client_id, &req.client_name, &req.pin) {
            Ok(token) => PairResponseMsg {
                ok: true,
                host_id: auth.host_id(),
                host_name: hostname_string(),
                os_name: std::env::consts::OS.to_string(),
                auth_token: token,
                message: "Paired successfully".into(),
            },
            Err(msg) => PairResponseMsg {
                ok: false,
                host_id: auth.host_id(),
                host_name: hostname_string(),
                os_name: std::env::consts::OS.to_string(),
                auth_token: String::new(),
                message: msg,
            },
        };
        send_msg(&writer, &Message::PairResponse(resp))?;
        let count = auth.paired_count();
        tray.update(|s| s.paired_count = count);
        return Ok(());
    }

    let hello = match first_msg {
        Message::Hello(h) => h,
        other => {
            let _ = send_msg(
                &writer,
                &Message::Error(ErrorMsg {
                    code: 400,
                    message: format!("Expected Hello or PairRequest, got {other:?}"),
                }),
            );
            return Err("Protocol handshake failed: expected Hello".into());
        }
    };

    // USB (127.0.0.1 loopback via adb reverse) is trusted automatically; LAN/Wi-Fi checks pairing token
    let is_loopback = peer_addr.map(|a| a.ip().is_loopback()).unwrap_or(false);
    if !is_loopback && !auth.verify_lan_token(&hello.auth_token) {
        warn!("Rejected unpaired Wi-Fi client '{}' from {}", hello.client_name, peer);
        let _ = send_msg(
            &writer,
            &Message::Error(ErrorMsg {
                code: 401,
                message: "Device not paired. Pair with 4-digit PIN shown on host first.".into(),
            }),
        );
        return Err("Unpaired LAN client rejected".into());
    }

    // Cancel any previous active stream session cleanly
    let stop = Arc::new(AtomicBool::new(false));
    {
        let mut prev = active_cancel.lock().unwrap();
        if let Some(old_stop) = prev.replace(stop.clone()) {
            info!("Replacing previous active client session");
            old_stop.store(true, Ordering::SeqCst);
        }
    }

    info!(
        "Handshake from '{}' ({}): {}x{}@{}fps {}kbps codec={:?} scale={}",
        hello.client_name,
        peer,
        hello.width,
        hello.height,
        hello.fps,
        hello.bitrate_kbps,
        hello.codec,
        hello.scale
    );

    let initial_params = StreamParams {
        width: hello.width.max(320) & !1,
        height: hello.height.max(320) & !1,
        fps: hello.fps.clamp(15, 144),
        bitrate_kbps: hello.bitrate_kbps.clamp(1000, 150_000),
        codec: hello.codec,
        scale: hello.scale.clamp(0.5, 4.0),
    };

    let mut session = PlatformSession::new(cfg.clone(), initial_params.clone(), input.clone())?;

    send_msg(
        &writer,
        &Message::Welcome(WelcomeMsg {
            protocol_version: PROTOCOL_VERSION,
            host_id: auth.host_id(),
            host_name: hostname_string(),
            output_name: cfg.output_name.clone(),
            width: initial_params.width,
            height: initial_params.height,
            fps: initial_params.fps,
            codec: initial_params.codec,
            encoder_name: session.encoder_name(),
        }),
    )?;

    let (cw, ch) = session.coded_dimensions();
    send_msg(
        &writer,
        &Message::StreamConfig(StreamConfigMsg {
            width: initial_params.width,
            height: initial_params.height,
            fps: initial_params.fps,
            codec: initial_params.codec,
            bitrate_kbps: initial_params.bitrate_kbps,
            coded_width: if cw > 0 { cw } else { initial_params.width },
            coded_height: if ch > 0 { ch } else { initial_params.height },
            rotation_deg: session.rotation_deg(),
        }),
    )?;

    let force_idr = Arc::new(AtomicBool::new(true));
    let pending_reconfig: Arc<Mutex<Option<ReconfigureMsg>>> = Arc::new(Mutex::new(None));
    let wake_capture = Arc::new(AtomicBool::new(false));
    let input_activity = Arc::new(AtomicBool::new(false));

    let reader_stop = stop.clone();
    let reader_writer = writer.clone();
    let reader_force_idr = force_idr.clone();
    let reader_reconfig = pending_reconfig.clone();
    let reader_wake = wake_capture.clone();
    let reader_input_act = input_activity.clone();
    let reader_input = input.clone();

    let _ = reader
        .get_ref()
        .set_read_timeout(Some(Duration::from_millis(250)));

    let reader_thread = thread::Builder::new()
        .name("ard-reader".into())
        .spawn(move || {
            let mut cam_sink: Option<PlatformCameraSink> = None;
            let mut mic_sink: Option<PlatformMicSink> = None;
            while !reader_stop.load(Ordering::Relaxed) {
                match read_message(&mut reader) {
                    Ok(Message::PointerAbs { x, y }) => {
                        reader_input.send(InputCommand::PointerAbs { x, y });
                        reader_input_act.store(true, Ordering::Relaxed);
                    }
                    Ok(Message::PointerRel { dx, dy }) => {
                        reader_input.send(InputCommand::PointerRel { dx, dy });
                        reader_input_act.store(true, Ordering::Relaxed);
                    }
                    Ok(Message::PointerBtn {
                        button,
                        pressed,
                        drag_start,
                    }) => {
                        reader_input.send(InputCommand::PointerBtn {
                            button,
                            pressed,
                            drag_start,
                        });
                        reader_input_act.store(true, Ordering::Relaxed);
                    }
                    Ok(Message::PointerScroll { dx, dy }) => {
                        reader_input.send(InputCommand::PointerScroll { dx, dy });
                        reader_input_act.store(true, Ordering::Relaxed);
                    }
                    Ok(Message::KeyEvent { keycode, pressed }) => {
                        reader_input.send(InputCommand::KeyEvent { keycode, pressed });
                        reader_input_act.store(true, Ordering::Relaxed);
                    }
                    Ok(Message::CameraConfig(cam_cfg)) => {
                        drop(cam_sink.take());
                        if cam_cfg.enabled {
                            match PlatformCameraSink::start(
                                cam_cfg.width,
                                cam_cfg.height,
                                cam_cfg.fps,
                                cam_cfg.rotation_deg,
                            ) {
                                Ok(sink) => {
                                    cam_sink = Some(sink);
                                }
                                Err(e) => {
                                    warn!("Virtual webcam start warning: {e}");
                                }
                            }
                        } else {
                            info!("Tablet webcam stopped by client");
                        }
                    }
                    Ok(Message::CameraFrame {
                        pts_us,
                        flags,
                        data,
                        ..
                    }) => {
                        if let Some(ref mut sink) = cam_sink {
                            sink.submit_h264(&data, pts_us, (flags & FRAME_FLAG_KEYFRAME) != 0);
                        }
                    }
                    Ok(Message::MicConfig(mic_cfg)) => {
                        drop(mic_sink.take());
                        if mic_cfg.enabled {
                            match PlatformMicSink::start(mic_cfg.sample_rate, mic_cfg.channels) {
                                Ok(sink) => {
                                    mic_sink = Some(sink);
                                }
                                Err(e) => {
                                    warn!("Virtual microphone start warning: {e}");
                                }
                            }
                        } else {
                            info!("Tablet microphone stopped by client");
                        }
                    }
                    Ok(Message::MicFrame { data, .. }) => {
                        if let Some(ref mut sink) = mic_sink {
                            sink.submit_pcm16(&data);
                        }
                    }
                    Ok(Message::Ping(ts)) => {
                        if send_msg(&reader_writer, &Message::Pong(ts)).is_err() {
                            reader_stop.store(true, Ordering::SeqCst);
                            break;
                        }
                    }
                    Ok(Message::KeyframeReq) => {
                        reader_force_idr.store(true, Ordering::SeqCst);
                        reader_wake.store(true, Ordering::SeqCst);
                    }
                    Ok(Message::Reconfigure(req)) => {
                        info!(
                            "Live reconfigure requested: {}x{}@{}fps {}kbps {:?} scale={}",
                            req.width, req.height, req.fps, req.bitrate_kbps, req.codec, req.scale
                        );
                        *reader_reconfig.lock().unwrap() = Some(req);
                        reader_wake.store(true, Ordering::SeqCst);
                    }
                    Ok(_) => {}
                    Err(ard_proto::ProtoError::Io(ref io_err))
                        if io_err.kind() == std::io::ErrorKind::WouldBlock
                            || io_err.kind() == std::io::ErrorKind::TimedOut =>
                    {
                        continue;
                    }
                    Err(e) => {
                        debug!("Reader stopped: {e}");
                        reader_stop.store(true, Ordering::SeqCst);
                        reader_wake.store(true, Ordering::SeqCst);
                        break;
                    }
                }
            }
        })
        .map_err(|e| e.to_string())?;

    // Dedicated non-blocking TCP media sender thread (handles both video & 10ms audio frames)
    let (media_tx, media_rx) = mpsc::sync_channel::<Message>(24);
    let sender_writer = writer.clone();
    let sender_stop = stop.clone();
    let sender_thread = thread::Builder::new()
        .name("ard-sender".into())
        .spawn(move || {
            while !sender_stop.load(Ordering::Relaxed) {
                match media_rx.recv_timeout(Duration::from_millis(200)) {
                    Ok(msg) => {
                        if let Err(e) = send_msg(&sender_writer, &msg) {
                            debug!("Write media frame failed: {e}");
                            sender_stop.store(true, Ordering::SeqCst);
                            break;
                        }
                    }
                    Err(mpsc::RecvTimeoutError::Timeout) => continue,
                    Err(mpsc::RecvTimeoutError::Disconnected) => break,
                }
            }
        })
        .map_err(|e| e.to_string())?;

    let mut cur_audio_mode: AudioMode = hello.audio_mode;
    let mut cur_audio_mute: bool = hello.audio_mute_host;
    let mut audio_streamer =
        match PlatformAudioStreamer::start(cur_audio_mode, cur_audio_mute, media_tx.clone()) {
            Ok(a) => a,
            Err(e) => {
                warn!("Audio start warning: {e}");
                None
            }
        };

    let client_display_name = hello.client_name.clone();
    tray.update(|s| {
        s.connected_client = Some(client_display_name.clone());
        s.stream_summary = format!(
            "{}×{}@{}Hz · audio: {}",
            initial_params.width,
            initial_params.height,
            initial_params.fps,
            cur_audio_mode.as_str()
        );
    });

    let mut cur = initial_params;
    let mut seq: u32 = 0;
    let mut prime_frames_left: u32 = 3;
    let mut next_frame_deadline = Instant::now();
    let mut last_telemetry = Instant::now() - Duration::from_secs(5);

    while !stop.load(Ordering::Relaxed) {
        if last_telemetry.elapsed() >= Duration::from_secs(2) {
            let hs = crate::backend::read_host_telemetry();
            let _ = media_tx.try_send(Message::HostStats(hs));
            last_telemetry = Instant::now();
        }
        if input_activity.swap(false, Ordering::Relaxed) {
            session.notify_input_activity();
        }
        if let Some(req) = pending_reconfig.lock().unwrap().take() {
            wake_capture.store(false, Ordering::SeqCst);
            let new_audio_mode = req.audio_mode.unwrap_or(cur_audio_mode);
            let new_audio_mute = req.audio_mute_host.unwrap_or(cur_audio_mute);
            if new_audio_mode != cur_audio_mode || new_audio_mute != cur_audio_mute {
                drop(audio_streamer.take());
                cur_audio_mode = new_audio_mode;
                cur_audio_mute = new_audio_mute;
                audio_streamer = match PlatformAudioStreamer::start(
                    cur_audio_mode,
                    cur_audio_mute,
                    media_tx.clone(),
                ) {
                    Ok(a) => a,
                    Err(e) => {
                        warn!("Audio reconfigure warning: {e}");
                        None
                    }
                };
            }

            let new_params = StreamParams {
                width: req.width.max(320) & !1,
                height: req.height.max(320) & !1,
                fps: req.fps.clamp(15, 144),
                bitrate_kbps: req.bitrate_kbps.clamp(1000, 150_000),
                codec: req.codec,
                scale: req.scale.clamp(0.5, 4.0),
            };

            let video_changed = new_params.width != cur.width
                || new_params.height != cur.height
                || new_params.fps != cur.fps
                || new_params.bitrate_kbps != cur.bitrate_kbps
                || new_params.codec != cur.codec
                || (new_params.scale - cur.scale).abs() > 0.02;

            if video_changed {
                match session.reconfigure(new_params.clone()) {
                    Ok(()) => {
                        cur = new_params;
                        force_idr.store(true, Ordering::SeqCst);
                        prime_frames_left = 3;
                        next_frame_deadline = Instant::now();
                        let (cw, ch) = session.coded_dimensions();
                        if let Err(e) = send_msg(
                            &writer,
                            &Message::StreamConfig(StreamConfigMsg {
                                width: cur.width,
                                height: cur.height,
                                fps: cur.fps,
                                codec: cur.codec,
                                bitrate_kbps: cur.bitrate_kbps,
                                coded_width: if cw > 0 { cw } else { cur.width },
                                coded_height: if ch > 0 { ch } else { cur.height },
                                rotation_deg: session.rotation_deg(),
                            }),
                        ) {
                            warn!("Failed sending StreamConfig: {e}");
                            break;
                        }
                    }
                    Err(e) => {
                        error!("Failed to reconfigure session: {e}");
                        let _ = send_msg(
                            &writer,
                            &Message::Error(ErrorMsg {
                                code: 500,
                                message: e,
                            }),
                        );
                    }
                }
            }
            tray.update(|s| {
                s.stream_summary = format!(
                    "{}×{}@{}Hz · audio: {}",
                    cur.width,
                    cur.height,
                    cur.fps,
                    cur_audio_mode.as_str()
                );
            });
            continue;
        }

        let want_idr = force_idr.swap(false, Ordering::SeqCst);
        let wait_for_damage = prime_frames_left == 0 && !want_idr;
        wake_capture.store(false, Ordering::SeqCst);

        let frame_interval = Duration::from_secs_f64(1.0 / cur.fps as f64);
        if !wait_for_damage {
            let now = Instant::now();
            if prime_frames_left == 0 && now < next_frame_deadline {
                let sleep_dur = next_frame_deadline - now;
                if sleep_dur > Duration::from_micros(500) {
                    thread::sleep(sleep_dur);
                }
            }
            next_frame_deadline = Instant::now() + frame_interval;
        }

        let timeout = if wait_for_damage {
            Duration::from_millis(200)
        } else {
            Duration::from_millis(400)
        };

        let frame = match session.next_frame(want_idr, wait_for_damage, timeout, &wake_capture) {
            Ok(Some(f)) => f,
            Ok(None) => {
                if prime_frames_left > 0 {
                    prime_frames_left = prime_frames_left.saturating_sub(1);
                }
                continue;
            }
            Err(e) => {
                warn!("Frame pipeline error: {e}");
                thread::sleep(Duration::from_millis(20));
                if want_idr {
                    force_idr.store(true, Ordering::SeqCst);
                }
                continue;
            }
        };

        seq = seq.wrapping_add(1);
        let flags = if frame.is_keyframe {
            FRAME_FLAG_KEYFRAME
        } else {
            0
        };

        let msg = Message::VideoFrame {
            seq,
            pts_us: frame.pts_us,
            flags,
            width: cur.width,
            height: cur.height,
            data: frame.data,
        };

        if frame.is_keyframe {
            if media_tx.send(msg).is_err() {
                break;
            }
        } else {
            match media_tx.try_send(msg) {
                Ok(()) => {}
                Err(TrySendError::Full(_)) => {
                    debug!("Dropped video P-frame (sender busy)");
                }
                Err(TrySendError::Disconnected(_)) => break,
            }
        }
        if prime_frames_left > 0 {
            prime_frames_left -= 1;
        }
    }

    stop.store(true, Ordering::SeqCst);
    drop(audio_streamer);
    drop(media_tx);
    let _ = sender_thread.join();
    let _ = reader_thread.join();
    tray.update(|s| {
        if s.connected_client.as_deref() == Some(client_display_name.as_str()) {
            s.connected_client = None;
            s.stream_summary.clear();
        }
    });
    Ok(())
}

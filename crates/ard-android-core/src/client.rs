use std::io::BufReader;
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use ard_proto::{
    read_message, write_message, AudioMode, ConnectionProfile, ConnectionType, HelloMsg,
    HostProtocol, Message,
    OrientationMode, PairRequestMsg, PairedHost, ReconfigureMsg, ResolutionMode, TouchMode,
    VideoCodec, FRAME_FLAG_KEYFRAME, PROTOCOL_VERSION,
};
use jni::objects::{GlobalRef, JValue};
use jni::JavaVM;
use log::{debug, info, warn};

use crate::{discovery, profiles};

struct ActiveSession {
    stop: Arc<AtomicBool>,
    writer: Arc<Mutex<TcpStream>>,
    last_rtt_ms: Arc<AtomicU32>,
}

static SESSION: Mutex<Option<ActiveSession>> = Mutex::new(None);

pub fn stop_session() {
    let prev = SESSION.lock().unwrap().take();
    if let Some(s) = prev {
        s.stop.store(true, Ordering::SeqCst);
        if let Ok(w) = s.writer.lock() {
            let _ = w.shutdown(std::net::Shutdown::Both);
        }
    }
}

pub fn send_control_or_input(msg: Message) -> bool {
    let writer = {
        let guard = SESSION.lock().unwrap();
        let Some(sess) = guard.as_ref() else {
            return false;
        };
        if sess.stop.load(Ordering::Relaxed) {
            return false;
        }
        sess.writer.clone()
    };
    let ok = if let Ok(mut w) = writer.lock() {
        write_message(&mut *w, &msg).is_ok()
    } else {
        false
    };
    ok
}

pub fn reconfigure_active(
    width: u32,
    height: u32,
    fps: u32,
    bitrate_kbps: u32,
    codec: VideoCodec,
    scale: f32,
    audio_mode: AudioMode,
    audio_mute_host: bool,
) -> bool {
    send_control_or_input(Message::Reconfigure(ReconfigureMsg {
        width: width.max(320) & !1,
        height: height.max(320) & !1,
        fps: fps.clamp(15, 144),
        bitrate_kbps: bitrate_kbps.clamp(1000, 150_000),
        codec,
        scale: scale.clamp(0.5, 4.0),
        audio_mode: Some(audio_mode),
        audio_mute_host: Some(audio_mute_host),
    }))
}

pub fn start_session(
    vm: JavaVM,
    callback: GlobalRef,
    profile: ConnectionProfile,
    screen_w: u32,
    screen_h: u32,
    client_name: String,
) {
    stop_session();

    let stop = Arc::new(AtomicBool::new(false));
    let last_rtt_ms = Arc::new(AtomicU32::new(0));
    let stop_bg = stop.clone();
    let rtt_bg = last_rtt_ms.clone();

    thread::Builder::new()
        .name("ard-client-rx".into())
        .spawn(move || {
            let result = run_client_loop(
                &vm,
                &callback,
                profile,
                screen_w,
                screen_h,
                client_name,
                stop_bg.clone(),
                rtt_bg,
            );
            let reason = match result {
                Ok(()) => "Disconnected".to_string(),
                Err(e) => e,
            };
            stop_bg.store(true, Ordering::SeqCst);
            if let Ok(mut env) = vm.attach_current_thread() {
                if let Ok(jreason) = env.new_string(&reason) {
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onDisconnected",
                        "(Ljava/lang/String;)V",
                        &[JValue::Object(&jreason)],
                    );
                }
                drop(callback);
            }
        })
        .ok();
}

fn connect_with_timeout(host: &str, port: u16, timeout: Duration) -> Result<TcpStream, String> {
    let addr_str = format!("{host}:{port}");
    let addrs: Vec<SocketAddr> = addr_str
        .to_socket_addrs()
        .map_err(|e| format!("Invalid address '{addr_str}': {e}"))?
        .collect();
    if addrs.is_empty() {
        return Err(format!("Could not resolve '{addr_str}'"));
    }
    let mut last_err = String::from("Connection failed");
    for addr in addrs {
        match TcpStream::connect_timeout(&addr, timeout) {
            Ok(s) => return Ok(s),
            Err(e) => last_err = format!("{addr}: {e}"),
        }
    }
    Err(last_err)
}

pub fn pair_with_host(
    ip: &str,
    port: u16,
    pin: &str,
    client_name: &str,
) -> Result<PairedHost, String> {
    let stream = connect_with_timeout(ip, port, Duration::from_secs(4))?;
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_secs(5)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(4)));

    let mut reader = BufReader::new(stream.try_clone().map_err(|e| e.to_string())?);
    let mut writer = stream;

    let client_id = profiles::get_or_create_client_id();
    write_message(
        &mut writer,
        &Message::PairRequest(PairRequestMsg {
            client_id,
            client_name: client_name.to_string(),
            pin: pin.trim().to_string(),
        }),
    )
    .map_err(|e| format!("Failed sending PairRequest: {e}"))?;

    match read_message(&mut reader).map_err(|e| format!("Pair response failed: {e}"))? {
        Message::PairResponse(resp) => {
            if !resp.ok {
                return Err(if resp.message.is_empty() {
                    "Pairing rejected (check PIN)".into()
                } else {
                    resp.message
                });
            }
            let paired = PairedHost {
                host_id: resp.host_id.clone(),
                host_name: resp.host_name.clone(),
                os_name: resp.os_name.clone(),
                last_ip: ip.to_string(),
                port,
                auth_token: resp.auth_token,
            };
            profiles::upsert_paired_host(paired.clone())?;

            // Ensure a ready-to-connect Wi-Fi profile exists bound to this host_id!
            let existing_profiles = profiles::load_profiles();
            let already_has = existing_profiles
                .iter()
                .any(|p| p.connection_type == ConnectionType::Wifi && p.host_id == resp.host_id);
            if !already_has {
                let wifi_profile = ConnectionProfile {
                    id: format!("wifi-{}", resp.host_id),
                    name: format!("Wi-Fi {} (Auto-IP)", resp.host_name),
                    connection_type: ConnectionType::Wifi,
                    host_id: resp.host_id,
                    host_name: resp.host_name,
                    host: ip.to_string(),
                    port,
                    resolution_mode: ResolutionMode::Custom,
                    width: 1920,
                    height: 1200,
                    fps: 60,
                    bitrate_kbps: 18_000,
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
                };
                let _ = profiles::upsert_profile(wifi_profile);
            }
            Ok(paired)
        }
        Message::Error(e) => Err(e.message),
        other => Err(format!("Unexpected pairing reply: {other:?}")),
    }
}

#[allow(clippy::too_many_arguments)]
fn run_client_loop(
    vm: &JavaVM,
    callback: &GlobalRef,
    profile: ConnectionProfile,
    screen_w: u32,
    screen_h: u32,
    client_name: String,
    stop: Arc<AtomicBool>,
    last_rtt_ms: Arc<AtomicU32>,
) -> Result<(), String> {
    // Auto-resolve paired host IP on Wi-Fi so moving across Wi-Fi networks works seamlessly!
    let (target_ip, target_port) = if profile.connection_type == ConnectionType::Wifi
        && !profile.host_id.is_empty()
    {
        discovery::resolve_host_endpoint(&profile.host_id, &profile.host, profile.port)
    } else {
        (profile.host.clone(), profile.port)
    };

    let auth_token = if !profile.host_id.is_empty() {
        profiles::find_paired_host(&profile.host_id)
            .map(|h| h.auth_token)
            .unwrap_or_default()
    } else {
        profiles::find_paired_host_by_ip(&target_ip)
            .map(|h| h.auth_token)
            .unwrap_or_default()
    };

    let stream = connect_with_timeout(&target_ip, target_port, Duration::from_secs(4))?;
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(4)));

    let reader_stream = stream.try_clone().map_err(|e| e.to_string())?;
    let writer = Arc::new(Mutex::new(stream));

    {
        let mut guard = SESSION.lock().unwrap();
        *guard = Some(ActiveSession {
            stop: stop.clone(),
            writer: writer.clone(),
            last_rtt_ms: last_rtt_ms.clone(),
        });
    }

    let (req_w, req_h) = profile.resolve_dimensions(screen_w, screen_h);
    let hello = Message::Hello(HelloMsg {
        protocol_version: PROTOCOL_VERSION,
        client_name,
        client_id: profiles::get_or_create_client_id(),
        auth_token,
        width: req_w,
        height: req_h,
        fps: profile.fps,
        bitrate_kbps: profile.bitrate_kbps,
        codec: profile.codec,
        scale: profile.display_scale,
        audio_mode: profile.audio_mode,
        audio_mute_host: profile.audio_mute_host,
    });
    {
        let mut w = writer.lock().unwrap();
        write_message(&mut *w, &hello).map_err(|e| format!("Failed sending Hello: {e}"))?;
    }

    let session_epoch = Instant::now();

    // Background ping thread every 1s to measure real RTT
    let ping_stop = stop.clone();
    let ping_writer = writer.clone();
    thread::Builder::new()
        .name("ard-ping".into())
        .spawn(move || {
            while !ping_stop.load(Ordering::Relaxed) {
                thread::sleep(Duration::from_secs(1));
                if ping_stop.load(Ordering::Relaxed) {
                    break;
                }
                let ts_us = session_epoch.elapsed().as_micros() as u64;
                if let Ok(mut w) = ping_writer.lock() {
                    if write_message(&mut *w, &Message::Ping(ts_us)).is_err() {
                        break;
                    }
                }
            }
        })
        .ok();

    let mut env = vm
        .attach_current_thread()
        .map_err(|e| format!("JNI attach failed: {e}"))?;
    let mut reader = BufReader::with_capacity(256 * 1024, reader_stream);

    let mut stat_window_start = Instant::now();
    let mut frames_in_window: u32 = 0;
    let mut bytes_in_window: u64 = 0;

    while !stop.load(Ordering::Relaxed) {
        match read_message(&mut reader) {
            Ok(Message::Welcome(w)) => {
                info!("Connected to host '{}' ({})", w.host_name, w.encoder_name);
                if let Ok(json) = serde_json::to_string(&w) {
                    if let Ok(jstr) = env.new_string(&json) {
                        let _ = env.call_method(
                            callback.as_obj(),
                            "onConnected",
                            "(Ljava/lang/String;)V",
                            &[JValue::Object(&jstr)],
                        );
                    }
                }
            }
            Ok(Message::StreamConfig(cfg)) => {
                let cw = if cfg.coded_width > 0 { cfg.coded_width } else { cfg.width };
                let ch = if cfg.coded_height > 0 { cfg.coded_height } else { cfg.height };
                info!(
                    "StreamConfig: {}x{} (coded {}x{} rot={}°) @{}fps {}kbps {:?}",
                    cfg.width, cfg.height, cw, ch, cfg.rotation_deg, cfg.fps, cfg.bitrate_kbps, cfg.codec
                );
                if let Ok(jcodec) = env.new_string(cfg.codec.as_str()) {
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onStreamConfig",
                        "(IIILjava/lang/String;IIII)V",
                        &[
                            JValue::Int(cfg.width as i32),
                            JValue::Int(cfg.height as i32),
                            JValue::Int(cfg.fps as i32),
                            JValue::Object(&jcodec),
                            JValue::Int(cfg.bitrate_kbps as i32),
                            JValue::Int(cw as i32),
                            JValue::Int(ch as i32),
                            JValue::Int(cfg.rotation_deg as i32),
                        ],
                    );
                }
            }
            Ok(Message::VideoFrame {
                pts_us,
                flags,
                width,
                height,
                data,
                ..
            }) => {
                frames_in_window += 1;
                bytes_in_window += data.len() as u64;

                let is_key = (flags & FRAME_FLAG_KEYFRAME) != 0;
                if let Ok(jbytes) = env.byte_array_from_slice(&data) {
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onVideoFrame",
                        "([BJZII)V",
                        &[
                            JValue::Object(&jbytes),
                            JValue::Long(pts_us as i64),
                            JValue::Bool(u8::from(is_key)),
                            JValue::Int(width as i32),
                            JValue::Int(height as i32),
                        ],
                    );
                    let _ = env.delete_local_ref(jbytes);
                }
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }

                let elapsed = stat_window_start.elapsed();
                if elapsed >= Duration::from_secs(1) {
                    let secs = elapsed.as_secs_f64().max(0.001);
                    let fps = (frames_in_window as f64 / secs).round() as i32;
                    let kbps = ((bytes_in_window as f64 * 8.0) / (secs * 1000.0)).round() as i32;
                    let rtt = last_rtt_ms.load(Ordering::Relaxed) as i32;
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onStats",
                        "(III)V",
                        &[JValue::Int(fps), JValue::Int(kbps), JValue::Int(rtt)],
                    );
                    stat_window_start = Instant::now();
                    frames_in_window = 0;
                    bytes_in_window = 0;
                }
            }
            Ok(Message::AudioConfig(cfg)) => {
                info!(
                    "AudioConfig: {} {}Hz {}ch {}kbps ({}ms)",
                    cfg.codec, cfg.sample_rate, cfg.channels, cfg.bitrate_kbps, cfg.frame_ms
                );
                if let Ok(jcodec) = env.new_string(&cfg.codec) {
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onAudioConfig",
                        "(Ljava/lang/String;III)V",
                        &[
                            JValue::Object(&jcodec),
                            JValue::Int(cfg.sample_rate as i32),
                            JValue::Int(cfg.channels as i32),
                            JValue::Int(cfg.frame_ms as i32),
                        ],
                    );
                }
            }
            Ok(Message::AudioFrame { pts_us, data, .. }) => {
                if let Ok(jbytes) = env.byte_array_from_slice(&data) {
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onAudioFrame",
                        "([BJ)V",
                        &[JValue::Object(&jbytes), JValue::Long(pts_us as i64)],
                    );
                    let _ = env.delete_local_ref(jbytes);
                }
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }
            }
            Ok(Message::Pong(sent_us)) => {
                let now_us = session_epoch.elapsed().as_micros() as u64;
                let rtt_ms = now_us.saturating_sub(sent_us) / 1000;
                last_rtt_ms.store(rtt_ms as u32, Ordering::Relaxed);
            }
            Ok(Message::HostStats(hs)) => {
                let _ = env.call_method(
                    callback.as_obj(),
                    "onHostStats",
                    "(FFFI)V",
                    &[
                        JValue::Float(hs.cpu_temp_c),
                        JValue::Float(hs.gpu_temp_c),
                        JValue::Float(hs.power_w),
                        JValue::Int(hs.gpu_busy_pct as i32),
                    ],
                );
                if env.exception_check().unwrap_or(false) {
                    let _ = env.exception_clear();
                }
            }
            Ok(Message::Error(err)) => {
                warn!("Host error {}: {}", err.code, err.message);
                return Err(format!("Host error: {}", err.message));
            }
            Ok(_) => {}
            Err(ard_proto::ProtoError::Io(ref io_err))
                if io_err.kind() == std::io::ErrorKind::WouldBlock
                    || io_err.kind() == std::io::ErrorKind::TimedOut =>
            {
                // Still emit periodic stats even when desktop is static (0 fps idle)
                let elapsed = stat_window_start.elapsed();
                if elapsed >= Duration::from_secs(1) {
                    let secs = elapsed.as_secs_f64().max(0.001);
                    let fps = (frames_in_window as f64 / secs).round() as i32;
                    let kbps = ((bytes_in_window as f64 * 8.0) / (secs * 1000.0)).round() as i32;
                    let rtt = last_rtt_ms.load(Ordering::Relaxed) as i32;
                    let _ = env.call_method(
                        callback.as_obj(),
                        "onStats",
                        "(III)V",
                        &[JValue::Int(fps), JValue::Int(kbps), JValue::Int(rtt)],
                    );
                    stat_window_start = Instant::now();
                    frames_in_window = 0;
                    bytes_in_window = 0;
                }
                continue;
            }
            Err(e) => {
                if stop.load(Ordering::Relaxed) {
                    return Ok(());
                }
                debug!("Stream read error: {e}");
                return Err(format!("Connection lost: {e}"));
            }
        }
    }

    Ok(())
}

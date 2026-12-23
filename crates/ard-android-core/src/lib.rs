mod client;
mod discovery;
mod moonlight;
mod profiles;

use std::path::PathBuf;

use ard_proto::{AudioMode, ConnectionProfile, Message, VideoCodec};
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jfloat, jint, jintArray, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;

fn get_string(env: &mut JNIEnv, s: JString) -> String {
    env.get_string(&s)
        .map(|js| js.into())
        .unwrap_or_default()
}

fn to_jstring(env: &JNIEnv, s: &str) -> jstring {
    env.new_string(s)
        .map(|js| js.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeInit(
    mut env: JNIEnv,
    _class: JClass,
    storage_dir: JString,
) {
    #[cfg(target_os = "android")]
    {
        android_logger::init_once(
            android_logger::Config::default()
                .with_max_level(log::LevelFilter::Info)
                .with_tag("ArdCore"),
        );
    }

    let dir = get_string(&mut env, storage_dir);
    if !dir.is_empty() {
        profiles::set_storage_dir(PathBuf::from(dir));
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeListProfiles(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let list = profiles::load_profiles();
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeSaveProfile(
    mut env: JNIEnv,
    _class: JClass,
    profile_json: JString,
) -> jstring {
    let raw = get_string(&mut env, profile_json);
    let list = match serde_json::from_str::<ConnectionProfile>(&raw) {
        Ok(p) => profiles::upsert_profile(p).unwrap_or_else(|_| profiles::load_profiles()),
        Err(_) => profiles::load_profiles(),
    };
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeDeleteProfile(
    mut env: JNIEnv,
    _class: JClass,
    profile_id: JString,
) -> jstring {
    let id = get_string(&mut env, profile_id);
    let list = profiles::delete_profile(&id).unwrap_or_else(|_| profiles::load_profiles());
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeDuplicateProfile(
    mut env: JNIEnv,
    _class: JClass,
    profile_id: JString,
) -> jstring {
    let id = get_string(&mut env, profile_id);
    let list = profiles::duplicate_profile(&id).unwrap_or_else(|_| profiles::load_profiles());
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeResolveDimensions(
    mut env: JNIEnv,
    _class: JClass,
    profile_json: JString,
    screen_w: jint,
    screen_h: jint,
) -> jintArray {
    let raw = get_string(&mut env, profile_json);
    let (w, h) = match serde_json::from_str::<ConnectionProfile>(&raw) {
        Ok(p) => p.resolve_dimensions(screen_w.max(320) as u32, screen_h.max(320) as u32),
        Err(_) => ((screen_w.max(320) as u32) & !1, (screen_h.max(320) as u32) & !1),
    };
    let arr = env.new_int_array(2).unwrap();
    let _ = env.set_int_array_region(&arr, 0, &[w as i32, h as i32]);
    arr.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeDiscoverHosts(
    env: JNIEnv,
    _class: JClass,
    timeout_ms: jint,
) -> jstring {
    let hosts = discovery::discover_lan_hosts(timeout_ms.max(250) as u64);
    let json = serde_json::to_string(&hosts).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeRegisterDiscoveredHost(
    mut env: JNIEnv,
    _class: JClass,
    host_id: JString,
    host_name: JString,
    os_name: JString,
    ip: JString,
    port: jint,
    output_name: JString,
) {
    let hid = get_string(&mut env, host_id);
    let hname = get_string(&mut env, host_name);
    let os = get_string(&mut env, os_name);
    let ip_str = get_string(&mut env, ip);
    let out = get_string(&mut env, output_name);
    discovery::register_mdns_host(hid, hname, os, ip_str, port.clamp(1, 65535) as u16, out);
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeListPairedHosts(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let list = profiles::load_paired_hosts();
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeDeletePairedHost(
    mut env: JNIEnv,
    _class: JClass,
    host_id: JString,
) -> jstring {
    let hid = get_string(&mut env, host_id);
    let list = profiles::delete_paired_host(&hid).unwrap_or_else(|_| profiles::load_paired_hosts());
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".into());
    to_jstring(&env, &json)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativePairHost(
    mut env: JNIEnv,
    _class: JClass,
    ip: JString,
    port: jint,
    pin: JString,
    client_name: JString,
) -> jstring {
    let ip_str = get_string(&mut env, ip);
    let pin_str = get_string(&mut env, pin);
    let cname = get_string(&mut env, client_name);
    let resp = match client::pair_with_host(&ip_str, port.clamp(1, 65535) as u16, &pin_str, &cname)
    {
        Ok(host) => serde_json::json!({ "ok": true, "host": host }),
        Err(msg) => serde_json::json!({ "ok": false, "message": msg }),
    };
    to_jstring(&env, &resp.to_string())
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeStartSession(
    mut env: JNIEnv,
    _class: JClass,
    profile_json: JString,
    screen_w: jint,
    screen_h: jint,
    client_name: JString,
    callback: JObject,
) -> jboolean {
    let raw = get_string(&mut env, profile_json);
    let name = get_string(&mut env, client_name);
    let Ok(profile) = serde_json::from_str::<ConnectionProfile>(&raw) else {
        return JNI_FALSE;
    };
    let Ok(vm) = env.get_java_vm() else {
        return JNI_FALSE;
    };
    let Ok(global_cb) = env.new_global_ref(callback) else {
        return JNI_FALSE;
    };

    client::start_session(
        vm,
        global_cb,
        profile,
        screen_w.max(320) as u32,
        screen_h.max(320) as u32,
        name,
    );
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeStopSession(
    _env: JNIEnv,
    _class: JClass,
) {
    client::stop_session();
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeReconfigure(
    mut env: JNIEnv,
    _class: JClass,
    width: jint,
    height: jint,
    fps: jint,
    bitrate_kbps: jint,
    codec: JString,
    scale: jfloat,
    audio_mode: JString,
    audio_mute_host: jboolean,
) -> jboolean {
    let codec_str = get_string(&mut env, codec);
    let vc = if codec_str.eq_ignore_ascii_case("h264") {
        VideoCodec::H264
    } else {
        VideoCodec::Hevc
    };
    let am_str = get_string(&mut env, audio_mode);
    let am = match am_str.as_str() {
        "off" => AudioMode::Off,
        "surround51" => AudioMode::Surround51,
        "surround71" => AudioMode::Surround71,
        _ => AudioMode::Stereo,
    };
    if client::reconfigure_active(
        width.max(320) as u32,
        height.max(320) as u32,
        fps.max(15) as u32,
        bitrate_kbps.max(1000) as u32,
        vc,
        scale,
        am,
        audio_mute_host != 0,
    ) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeRequestKeyframe(
    _env: JNIEnv,
    _class: JClass,
) {
    let _ = client::send_control_or_input(Message::KeyframeReq);
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativePointerAbs(
    _env: JNIEnv,
    _class: JClass,
    x: jfloat,
    y: jfloat,
) {
    let _ = client::send_control_or_input(Message::PointerAbs { x, y });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativePointerRel(
    _env: JNIEnv,
    _class: JClass,
    dx: jfloat,
    dy: jfloat,
) {
    let _ = client::send_control_or_input(Message::PointerRel { dx, dy });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativePointerBtn(
    _env: JNIEnv,
    _class: JClass,
    button: jint,
    pressed: jboolean,
    drag_start: jboolean,
) {
    let _ = client::send_control_or_input(Message::PointerBtn {
        button: button as u32,
        pressed: pressed != 0,
        drag_start: drag_start != 0,
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativePointerScroll(
    _env: JNIEnv,
    _class: JClass,
    dx: jfloat,
    dy: jfloat,
) {
    let _ = client::send_control_or_input(Message::PointerScroll { dx, dy });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeKeyEvent(
    _env: JNIEnv,
    _class: JClass,
    evdev_keycode: jint,
    pressed: jboolean,
) {
    let _ = client::send_control_or_input(Message::KeyEvent {
        keycode: evdev_keycode as u32,
        pressed: pressed != 0,
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeCameraConfig(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
    width: jint,
    height: jint,
    fps: jint,
    rotation_deg: jint,
) -> jboolean {
    let ok = client::send_control_or_input(Message::CameraConfig(ard_proto::CameraConfigMsg {
        enabled: enabled != 0,
        width: width.max(0) as u32,
        height: height.max(0) as u32,
        fps: fps.max(0) as u32,
        rotation_deg: (rotation_deg.rem_euclid(360)) as u16,
    }));
    u8::from(ok)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeCameraFrame(
    env: JNIEnv,
    _class: JClass,
    seq: jint,
    pts_us: jni::sys::jlong,
    is_keyframe: jboolean,
    width: jint,
    height: jint,
    data: jni::objects::JByteArray,
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return 0;
    };
    let flags = if is_keyframe != 0 {
        ard_proto::FRAME_FLAG_KEYFRAME
    } else {
        0
    };
    let ok = client::send_control_or_input(Message::CameraFrame {
        seq: seq as u32,
        pts_us: pts_us.max(0) as u64,
        flags,
        width: width.max(0) as u32,
        height: height.max(0) as u32,
        data: bytes,
    });
    u8::from(ok)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeMicConfig(
    _env: JNIEnv,
    _class: JClass,
    enabled: jboolean,
    sample_rate: jint,
    channels: jint,
) -> jboolean {
    let ok = client::send_control_or_input(Message::MicConfig(ard_proto::MicConfigMsg {
        enabled: enabled != 0,
        sample_rate: sample_rate.max(8000) as u32,
        channels: channels.clamp(1, 2) as u8,
    }));
    u8::from(ok)
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_ArdCore_nativeMicFrame(
    env: JNIEnv,
    _class: JClass,
    seq: jint,
    pts_us: jni::sys::jlong,
    data: jni::objects::JByteArray,
) -> jboolean {
    let Ok(bytes) = env.convert_byte_array(&data) else {
        return 0;
    };
    let ok = client::send_control_or_input(Message::MicFrame {
        seq: seq as u32,
        pts_us: pts_us.max(0) as u64,
        data: bytes,
    });
    u8::from(ok)
}

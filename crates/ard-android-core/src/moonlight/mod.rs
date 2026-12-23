//! JNI surface for `com.ard.client.moonlight.MoonlightBridge`, the Sunshine streaming session.
//! moonlight-common-c allows one connection per process, and so does this module.

mod crypto;

use std::ffi::{CStr, CString};
use std::os::raw::{c_char, c_int, c_uchar, c_uint};
use std::sync::{Mutex, RwLock};

use jni::objects::{GlobalRef, JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jint, jlong};
use jni::{JNIEnv, JavaVM};
use log::info;

extern "C" {
    fn ard_ml_start(
        address: *const c_char,
        app_version: *const c_char,
        gfe_version: *const c_char,
        rtsp_url: *const c_char,
        codec_mode_support: c_int,
        width: c_int,
        height: c_int,
        fps: c_int,
        bitrate_kbps: c_int,
        video_formats: c_int,
        audio_channels: c_int,
        ri_key: *const c_uchar,
        ri_key_id: c_int,
    ) -> c_int;
    fn LiStopConnection();
    fn LiInterruptConnection();
    fn LiRequestIdrFrame();
    fn LiGetLaunchUrlQueryParameters() -> *const c_char;
    fn LiGetEstimatedRttInfo(rtt: *mut u32, variance: *mut u32) -> bool;
    fn LiSendMouseMoveEvent(dx: i16, dy: i16) -> c_int;
    fn LiSendMousePositionEvent(x: i16, y: i16, width: i16, height: i16) -> c_int;
    fn LiSendMouseButtonEvent(action: c_char, button: c_int) -> c_int;
    fn LiSendHighResScrollEvent(amount: i16) -> c_int;
    fn LiSendHighResHScrollEvent(amount: i16) -> c_int;
    fn LiSendKeyboardEvent(code: i16, action: c_char, modifiers: c_char) -> c_int;
    fn LiSendUtf8TextEvent(text: *const c_char, length: c_uint) -> c_int;
}

struct Listener {
    vm: JavaVM,
    target: GlobalRef,
}

static LISTENER: RwLock<Option<Listener>> = RwLock::new(None);
/// True between a successful start and the next stop; input is dropped otherwise.
static ACTIVE: RwLock<bool> = RwLock::new(false);
/// Start and stop are not thread safe in moonlight-common-c.
static LIFECYCLE: Mutex<()> = Mutex::new(());

/// Run `f` with the Java listener from whichever native thread moonlight is calling on.
fn with_listener<T>(fallback: T, f: impl FnOnce(&mut JNIEnv, &JObject) -> jni::errors::Result<T>) -> T {
    let guard = LISTENER.read().unwrap_or_else(|e| e.into_inner());
    let Some(listener) = guard.as_ref() else {
        return fallback;
    };
    let Ok(mut env) = listener.vm.attach_current_thread_permanently() else {
        return fallback;
    };
    // Native threads never return to Java, so free local references after every call.
    let result = env.with_local_frame(16, |env| f(env, listener.target.as_obj()));
    match result {
        Ok(value) => value,
        Err(e) => {
            log::warn!("moonlight callback failed: {e}");
            let _ = env.exception_describe();
            let _ = env.exception_clear();
            fallback
        }
    }
}

fn c_str(ptr: *const c_char) -> String {
    if ptr.is_null() {
        String::new()
    } else {
        unsafe { CStr::from_ptr(ptr) }.to_string_lossy().into_owned()
    }
}

#[no_mangle]
extern "C" fn ard_ml_on_log(message: *const c_char) {
    info!(target: "Moonlight", "{}", c_str(message).trim_end());
}

#[no_mangle]
extern "C" fn ard_ml_on_stage(name: *const c_char, failed: c_int, error: c_int) {
    let name = c_str(name);
    with_listener((), |env, target| {
        let jname = env.new_string(&name)?;
        env.call_method(
            target,
            "onStage",
            "(Ljava/lang/String;ZI)V",
            &[JValue::Object(&jname), JValue::Bool(u8::from(failed != 0)), JValue::Int(error)],
        )?;
        Ok(())
    });
}

#[no_mangle]
extern "C" fn ard_ml_on_connected() {
    with_listener((), |env, target| env.call_method(target, "onConnected", "()V", &[]).map(drop));
}

#[no_mangle]
extern "C" fn ard_ml_on_terminated(error: c_int) {
    with_listener((), |env, target| {
        env.call_method(target, "onTerminated", "(I)V", &[JValue::Int(error)]).map(drop)
    });
}

#[no_mangle]
extern "C" fn ard_ml_on_connection_quality(status: c_int) {
    with_listener((), |env, target| {
        env.call_method(target, "onQuality", "(Z)V", &[JValue::Bool(u8::from(status != 0))]).map(drop)
    });
}

#[no_mangle]
extern "C" fn ard_ml_on_video_setup(format: c_int, width: c_int, height: c_int, fps: c_int) -> c_int {
    with_listener(-1, |env, target| {
        env.call_method(
            target,
            "onVideoSetup",
            "(IIII)V",
            &[JValue::Int(format), JValue::Int(width), JValue::Int(height), JValue::Int(fps)],
        )?;
        Ok(0)
    })
}

#[no_mangle]
extern "C" fn ard_ml_on_video_frame(data: *const c_uchar, length: c_int, is_idr: c_int, pts_us: u64) -> c_int {
    if data.is_null() || length <= 0 {
        return 1;
    }
    let bytes = unsafe { std::slice::from_raw_parts(data, length as usize) };
    with_listener(0, |env, target| {
        let array = env.byte_array_from_slice(bytes)?;
        let accepted = env
            .call_method(
                target,
                "onVideoFrame",
                "([BZJ)Z",
                &[JValue::Object(&array), JValue::Bool(u8::from(is_idr != 0)), JValue::Long(pts_us as jlong)],
            )?
            .z()?;
        Ok(c_int::from(accepted))
    })
}

#[no_mangle]
extern "C" fn ard_ml_on_audio_setup(
    sample_rate: c_int,
    channels: c_int,
    streams: c_int,
    coupled: c_int,
    samples_per_frame: c_int,
    mapping: *const c_uchar,
) -> c_int {
    let table = unsafe { std::slice::from_raw_parts(mapping, (channels as usize).min(8)) };
    with_listener(-1, |env, target| {
        let array = env.byte_array_from_slice(table)?;
        env.call_method(
            target,
            "onAudioSetup",
            "(IIIII[B)V",
            &[
                JValue::Int(sample_rate),
                JValue::Int(channels),
                JValue::Int(streams),
                JValue::Int(coupled),
                JValue::Int(samples_per_frame),
                JValue::Object(&array),
            ],
        )?;
        Ok(0)
    })
}

#[no_mangle]
extern "C" fn ard_ml_on_audio_packet(data: *const c_uchar, length: c_int) {
    let bytes = unsafe { std::slice::from_raw_parts(data, length.max(0) as usize) };
    with_listener((), |env, target| {
        let array = env.byte_array_from_slice(bytes)?;
        env.call_method(target, "onAudioPacket", "([B)V", &[JValue::Object(&array)]).map(drop)
    });
}

fn java_string(env: &mut JNIEnv, s: &JString) -> CString {
    let text: String = env.get_string(s).map(Into::into).unwrap_or_default();
    CString::new(text).unwrap_or_default()
}

fn when_active(f: impl FnOnce()) {
    if *ACTIVE.read().unwrap_or_else(|e| e.into_inner()) {
        f();
    }
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeLaunchQuery(
    env: JNIEnv,
    _class: JClass,
) -> jni::sys::jstring {
    let query = c_str(unsafe { LiGetLaunchUrlQueryParameters() });
    env.new_string(query).map(|s| s.into_raw()).unwrap_or(std::ptr::null_mut())
}

/// Blocks until the stream is up or has failed. Returns 0 on success.
#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeStart(
    mut env: JNIEnv,
    _class: JClass,
    address: JString,
    app_version: JString,
    gfe_version: JString,
    rtsp_url: JString,
    codec_mode_support: jint,
    width: jint,
    height: jint,
    fps: jint,
    bitrate_kbps: jint,
    video_formats: jint,
    audio_channels: jint,
    ri_key: JByteArray,
    ri_key_id: jint,
    listener: JObject,
) -> jint {
    let address = java_string(&mut env, &address);
    let app_version = java_string(&mut env, &app_version);
    let gfe_version = java_string(&mut env, &gfe_version);
    let rtsp_url = java_string(&mut env, &rtsp_url);
    let Ok(key) = env.convert_byte_array(&ri_key) else {
        return -1;
    };
    let (Ok(vm), Ok(target)) = (env.get_java_vm(), env.new_global_ref(listener)) else {
        return -1;
    };
    if key.len() != 16 {
        return -1;
    }

    let _lifecycle = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
    stop_locked();
    *LISTENER.write().unwrap_or_else(|e| e.into_inner()) = Some(Listener { vm, target });
    let status = unsafe {
        ard_ml_start(
            address.as_ptr(),
            app_version.as_ptr(),
            gfe_version.as_ptr(),
            // Older hosts omit the session URL; a null pointer tells the library to work it out.
            if rtsp_url.as_bytes().is_empty() { std::ptr::null() } else { rtsp_url.as_ptr() },
            codec_mode_support,
            width,
            height,
            fps,
            bitrate_kbps,
            video_formats,
            audio_channels,
            key.as_ptr(),
            ri_key_id,
        )
    };
    *ACTIVE.write().unwrap_or_else(|e| e.into_inner()) = status == 0;
    status
}

fn stop_locked() {
    let was_active = std::mem::replace(&mut *ACTIVE.write().unwrap_or_else(|e| e.into_inner()), false);
    if was_active {
        unsafe { LiStopConnection() };
    }
}

/// Unblock a `nativeStart` that is still connecting. Returns immediately; safe from any thread.
#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeInterrupt(
    _env: JNIEnv,
    _class: JClass,
) {
    unsafe { LiInterruptConnection() };
}

/// Must not be called from a moonlight callback thread or the Android main thread.
#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeStop(_env: JNIEnv, _class: JClass) {
    // Unblock a start that is still connecting before waiting for the lifecycle lock.
    unsafe { LiInterruptConnection() };
    let _lifecycle = LIFECYCLE.lock().unwrap_or_else(|e| e.into_inner());
    stop_locked();
    *LISTENER.write().unwrap_or_else(|e| e.into_inner()) = None;
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeRequestIdr(_env: JNIEnv, _class: JClass) {
    when_active(|| unsafe { LiRequestIdrFrame() });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeRttMs(
    _env: JNIEnv,
    _class: JClass,
) -> jint {
    let mut rtt = 0u32;
    let mut variance = 0u32;
    when_active(|| {
        if !unsafe { LiGetEstimatedRttInfo(&mut rtt, &mut variance) } {
            rtt = 0;
        }
    });
    rtt as jint
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeMouseMove(
    _env: JNIEnv,
    _class: JClass,
    dx: jint,
    dy: jint,
) {
    when_active(|| unsafe {
        LiSendMouseMoveEvent(dx as i16, dy as i16);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeMousePosition(
    _env: JNIEnv,
    _class: JClass,
    x: jint,
    y: jint,
    width: jint,
    height: jint,
) {
    when_active(|| unsafe {
        LiSendMousePositionEvent(x as i16, y as i16, width as i16, height as i16);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeMouseButton(
    _env: JNIEnv,
    _class: JClass,
    button: jint,
    down: jboolean,
) {
    // BUTTON_ACTION_PRESS / BUTTON_ACTION_RELEASE from Limelight.h
    let action = if down != 0 { 0x07 } else { 0x08 };
    when_active(|| unsafe {
        LiSendMouseButtonEvent(action, button);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeScroll(
    _env: JNIEnv,
    _class: JClass,
    vertical: jint,
    horizontal: jint,
) {
    when_active(|| unsafe {
        if vertical != 0 {
            LiSendHighResScrollEvent(vertical as i16);
        }
        if horizontal != 0 {
            LiSendHighResHScrollEvent(horizontal as i16);
        }
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeKey(
    _env: JNIEnv,
    _class: JClass,
    virtual_key: jint,
    down: jboolean,
    modifiers: jint,
) {
    // KEY_ACTION_DOWN / KEY_ACTION_UP from Limelight.h
    let action = if down != 0 { 0x03 } else { 0x04 };
    when_active(|| unsafe {
        LiSendKeyboardEvent(virtual_key as i16, action, modifiers as c_char);
    });
}

#[no_mangle]
pub extern "system" fn Java_com_ard_client_moonlight_MoonlightBridge_nativeText(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
) {
    let text = java_string(&mut env, &text);
    when_active(|| unsafe {
        LiSendUtf8TextEvent(text.as_ptr(), text.as_bytes().len() as c_uint);
    });
}

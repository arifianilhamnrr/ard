package com.ard.client.session

import android.os.Build
import android.view.SurfaceHolder
import com.ard.client.ArdCore
import com.ard.client.AudioPlayer
import com.ard.client.ConnectionProfile
import com.ard.client.StreamCallback
import com.ard.client.VideoDecoder
import com.ard.client.gesture.MouseButton
import org.json.JSONObject

private object ArdInput : RemoteInput {
    // Linux evdev button codes
    private const val BTN_LEFT = 272
    private const val BTN_RIGHT = 273
    private const val BTN_MIDDLE = 274

    override fun pointerAbs(x: Float, y: Float) = ArdCore.nativePointerAbs(x, y)
    override fun pointerRel(dx: Float, dy: Float) = ArdCore.nativePointerRel(dx, dy)

    override fun mouseButton(button: MouseButton, down: Boolean, dragStart: Boolean) {
        val code = when (button) {
            MouseButton.LEFT -> BTN_LEFT
            MouseButton.RIGHT -> BTN_RIGHT
            MouseButton.MIDDLE -> BTN_MIDDLE
        }
        ArdCore.nativePointerBtn(code, down, dragStart)
    }

    override fun scroll(dx: Float, dy: Float) = ArdCore.nativePointerScroll(dx, dy)
    override fun key(code: Int, down: Boolean) = ArdCore.nativeKeyEvent(code, down)
}

/** ARD Host: our own protocol, implemented in Rust (libard_core). */
class ArdSession(private val events: SessionEvents) : RemoteSession, StreamCallback {
    private val decoder = VideoDecoder(onNeedKeyframe = { ArdCore.nativeRequestKeyframe() })
    private val audio = AudioPlayer()

    private var profile = ConnectionProfile()
    private var screenW = 0
    private var screenH = 0
    private var requestedW = 0
    private var requestedH = 0

    @Volatile private var connected = false
    @Volatile private var stopped = false

    override val input: RemoteInput = ArdInput
    override val supportsAudio = true
    override val supportsTabletDevices = true
    override val followsScreenSize = true

    override fun setSurface(holder: SurfaceHolder?) {
        decoder.setSurface(holder?.surface)
        if (holder != null && connected) ArdCore.nativeRequestKeyframe()
    }

    override fun start(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int) {
        this.profile = profile
        screenW = screenWidth
        screenH = screenHeight
        connected = false
        stopped = false
        events.onStatus("Connecting to ${profile.host}:${profile.port}…")

        val (rawW, rawH) = ArdCore.resolveDimensions(profile, screenWidth, screenHeight)
        val (w, h) = VideoDecoder.clampForHardwareDecoder(rawW, rawH, profile.codec)
        requestedW = w
        requestedH = h
        val effective = if (w != rawW || h != rawH) {
            profile.copy(resolutionMode = "custom", width = w, height = h)
        } else {
            profile
        }
        ArdCore.nativeStartSession(
            effective.toJson(), screenWidth, screenHeight, "${Build.MANUFACTURER} ${Build.MODEL}", this,
        )
    }

    override fun update(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int) {
        // Switching to another computer is a new session; this only adjusts the running one.
        val previous = this.profile
        this.profile = profile
        screenW = screenWidth
        screenH = screenHeight
        if (!connected) return

        val (rawW, rawH) = ArdCore.resolveDimensions(profile, screenWidth, screenHeight)
        val (w, h) = VideoDecoder.clampForHardwareDecoder(rawW, rawH, profile.codec)
        val streamChanged = w != requestedW || h != requestedH || profile.copy(
            touchMode = previous.touchMode,
            orientationMode = previous.orientationMode,
        ) != previous
        if (!streamChanged) return
        requestedW = w
        requestedH = h
        if (profile.audioMode == "off") audio.release()
        ArdCore.nativeReconfigure(
            w, h, profile.fps, profile.bitrateKbps, profile.codec,
            profile.displayScale, profile.audioMode, profile.audioMuteHost,
        )
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        connected = false
        ArdCore.nativeStopSession()
        audio.release()
        decoder.release()
    }

    // ---- StreamCallback (Rust threads) ----

    override fun onConnected(welcomeJson: String) {
        if (stopped) return
        connected = true
        val hostName = runCatching { JSONObject(welcomeJson).optString("host_name", "") }.getOrDefault("")
        events.onConnected(hostName)
    }

    override fun onStreamConfig(
        width: Int,
        height: Int,
        fps: Int,
        codec: String,
        bitrateKbps: Int,
        codedWidth: Int,
        codedHeight: Int,
        rotationDeg: Int,
    ) {
        if (stopped) return
        decoder.configure(codedWidth, codedHeight, fps, codec, rotationDeg)
        events.onStreamSize(width, height, codec)
    }

    override fun onVideoFrame(data: ByteArray, ptsUs: Long, isKeyframe: Boolean, width: Int, height: Int) {
        if (!stopped) decoder.submitFrame(data, ptsUs, isKeyframe, width, height)
    }

    override fun onAudioConfig(codec: String, sampleRate: Int, channels: Int, frameMs: Int) {
        if (!stopped) audio.configure(codec, sampleRate, channels, frameMs)
    }

    override fun onAudioFrame(data: ByteArray, ptsUs: Long) {
        if (!stopped) audio.submitPacket(data, ptsUs)
    }

    override fun onStats(fps: Int, bitrateKbps: Int, rttMs: Int) {
        if (!stopped) events.onStats(fps, bitrateKbps, rttMs)
    }

    override fun onHostStats(cpuTempC: Float, gpuTempC: Float, powerW: Float, gpuBusyPct: Int) {
        if (!stopped) events.onHostStats(cpuTempC, gpuTempC, powerW, gpuBusyPct)
    }

    override fun onDisconnected(reason: String) {
        // A stop we asked for (or a restart towards another host) is not an error to show.
        if (stopped || !connected && reason == "Disconnected") return
        connected = false
        events.onDisconnected(reason)
    }
}

package com.ard.client.moonlight

/** JNI bindings to moonlight-common-c inside libard_core. One stream at a time. */
object MoonlightBridge {
    const val VIDEO_FORMAT_H264 = 0x0001
    const val VIDEO_FORMAT_H265 = 0x0100
    const val VIDEO_FORMAT_MASK_H265 = 0x0F00

    /** ServerCodecModeSupport bits. */
    const val SCM_HEVC = 0x0100

    /** Callbacks arrive on native streaming threads. */
    interface Listener {
        fun onStage(name: String, failed: Boolean, error: Int)
        fun onConnected()
        fun onTerminated(error: Int)
        fun onQuality(poor: Boolean)
        fun onVideoSetup(format: Int, width: Int, height: Int, fps: Int)

        /** Return false to ask the host for a fresh keyframe. */
        fun onVideoFrame(data: ByteArray, isIdr: Boolean, ptsUs: Long): Boolean
        fun onAudioSetup(sampleRate: Int, channels: Int, streams: Int, coupled: Int, samplesPerFrame: Int, mapping: ByteArray)
        fun onAudioPacket(data: ByteArray)
    }

    init {
        System.loadLibrary("ard_core")
    }

    @JvmStatic external fun nativeLaunchQuery(): String

    @JvmStatic external fun nativeStart(
        address: String,
        appVersion: String,
        gfeVersion: String,
        rtspUrl: String,
        codecModeSupport: Int,
        width: Int,
        height: Int,
        fps: Int,
        bitrateKbps: Int,
        videoFormats: Int,
        audioChannels: Int,
        riKey: ByteArray,
        riKeyId: Int,
        listener: Listener,
    ): Int

    @JvmStatic external fun nativeInterrupt()
    @JvmStatic external fun nativeStop()
    @JvmStatic external fun nativeRequestIdr()
    @JvmStatic external fun nativeRttMs(): Int
    @JvmStatic external fun nativeMouseMove(dx: Int, dy: Int)
    @JvmStatic external fun nativeMousePosition(x: Int, y: Int, width: Int, height: Int)
    @JvmStatic external fun nativeMouseButton(button: Int, down: Boolean)
    @JvmStatic external fun nativeScroll(vertical: Int, horizontal: Int)
    @JvmStatic external fun nativeKey(virtualKey: Int, down: Boolean, modifiers: Int)
    @JvmStatic external fun nativeText(text: String)
}

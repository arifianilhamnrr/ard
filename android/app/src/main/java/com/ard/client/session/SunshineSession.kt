package com.ard.client.session

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import com.ard.client.ArdCore
import com.ard.client.AudioPlayer
import com.ard.client.ConnectionProfile
import com.ard.client.VideoDecoder
import com.ard.client.moonlight.MoonlightBridge
import com.ard.client.moonlight.MoonlightInput
import com.ard.client.moonlight.NvHttp
import com.ard.client.moonlight.NvIdentity
import com.ard.client.moonlight.SunshineLauncher
import com.ard.client.moonlight.SunshineStore
import com.ard.client.moonlight.StreamRequest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** A Sunshine host, streamed with moonlight-common-c. */
class SunshineSession(
    private val context: Context,
    private val events: SessionEvents,
) : RemoteSession, MoonlightBridge.Listener {
    private val decoder = VideoDecoder(onNeedKeyframe = { MoonlightBridge.nativeRequestIdr() })
    private val audio = AudioPlayer()

    private val handler = Handler(Looper.getMainLooper())

    @Volatile private var profile = ConnectionProfile()
    @Volatile private var streamW = 0
    @Volatile private var streamH = 0
    @Volatile private var fps = 60
    @Volatile private var connected = false
    @Volatile private var stopped = false
    @Volatile private var generation = 0
    @Volatile private var failure = ""

    private val frames = AtomicInteger()
    private val bytes = AtomicLong()
    private var audioPts = 0L

    override val input: RemoteInput = MoonlightInput { streamW to streamH }
    override val supportsAudio = true
    override val supportsTabletDevices = false
    override val followsScreenSize = true

    private val statsTick = object : Runnable {
        override fun run() {
            if (stopped) return
            if (connected) {
                events.onStats(
                    frames.getAndSet(0),
                    (bytes.getAndSet(0) * 8 / 1000).toInt(),
                    MoonlightBridge.nativeRttMs(),
                )
            }
            handler.postDelayed(this, 1_000)
        }
    }

    override fun setSurface(holder: SurfaceHolder?) {
        decoder.setSurface(holder?.surface)
        if (holder != null && connected) MoonlightBridge.nativeRequestIdr()
    }

    override fun start(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int) {
        this.profile = profile
        stopped = false
        connected = false
        failure = ""
        val mine = ++generation
        val (w, h) = targetSize(profile, screenWidth, screenHeight)
        streamW = w
        streamH = h
        fps = profile.fps
        handler.removeCallbacks(statsTick)
        handler.post(statsTick)

        worker.execute {
            if (stopped || mine != generation) return@execute
            try {
                connect(profile, w, h)
            } catch (e: Exception) {
                if (!stopped && mine == generation) events.onDisconnected(e.message ?: "Could not reach the host")
            }
        }
    }

    private fun connect(profile: ConnectionProfile, width: Int, height: Int) {
        events.onStatus("Contacting ${profile.host}…")
        val stored = SunshineStore(context.filesDir).find(profile.host, profile.port, profile.hostId)
            ?: error("This host is not paired yet. Pair it from the home screen.")
        val identity = NvIdentity.loadOrCreate(context.filesDir)
        val http = NvHttp(
            profile.host, profile.port, identity,
            NvIdentity.parseCertificate(stored.certificate), stored.httpsPort,
        )

        events.onStatus("Starting ${profile.appName.ifEmpty { "Desktop" }}…")
        val prepared = SunshineLauncher.prepare(
            http,
            StreamRequest(
                width = width,
                height = height,
                fps = profile.fps,
                bitrateKbps = profile.bitrateKbps,
                preferHevc = profile.codec == "hevc",
                appId = profile.appId,
                appName = profile.appName,
                playAudioOnHost = !profile.audioMuteHost,
            ),
            MoonlightBridge.nativeLaunchQuery(),
        )
        if (stopped) return

        events.onStatus("Opening the video stream…")
        val status = MoonlightBridge.nativeStart(
            profile.host, prepared.info.appVersion, prepared.info.gfeVersion, prepared.sessionUrl,
            prepared.info.codecModeSupport, width, height, profile.fps, profile.bitrateKbps,
            prepared.videoFormats, 2, prepared.riKey, prepared.riKeyId, this,
        )
        if (status != 0 && !stopped) {
            error(failure.ifEmpty { "Stream setup failed ($status). Check that UDP ports 47998-48000 are open." })
        }
    }

    override fun update(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int) {
        val (w, h) = targetSize(profile, screenWidth, screenHeight)
        val previous = this.profile
        val same = w == streamW && h == streamH &&
            profile.copy(touchMode = previous.touchMode, orientationMode = previous.orientationMode) == previous
        this.profile = profile
        if (same || stopped) return
        // GameStream cannot renegotiate a running stream, so reconnect (the app keeps running).
        connected = false
        MoonlightBridge.nativeInterrupt()
        worker.execute { MoonlightBridge.nativeStop() }
        start(profile, screenWidth, screenHeight)
    }

    private fun targetSize(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int): Pair<Int, Int> {
        val (rawW, rawH) = ArdCore.resolveDimensions(profile, screenWidth, screenHeight)
        return VideoDecoder.clampForHardwareDecoder(rawW, rawH, profile.codec)
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        connected = false
        handler.removeCallbacks(statsTick)
        MoonlightBridge.nativeInterrupt()
        worker.execute {
            MoonlightBridge.nativeStop()
            audio.release()
            decoder.release()
        }
    }

    // ---- MoonlightBridge.Listener (native threads) ----

    override fun onStage(name: String, failed: Boolean, error: Int) {
        if (failed) failure = "Failed during $name (error $error)"
    }

    override fun onConnected() {
        if (stopped) return
        // Count from here, so the first reading is not inflated by frames queued during setup.
        frames.set(0)
        bytes.set(0)
        connected = true
        events.onConnected(profile.hostName.ifEmpty { profile.host })
    }

    override fun onTerminated(error: Int) {
        if (stopped) return
        connected = false
        events.onDisconnected(
            when (error) {
                0 -> "The host ended the session"
                -100 -> "No video arrived. Check the firewall for UDP ports 47998-48000."
                -101 -> "The network is too unstable for this bitrate"
                else -> "Connection lost (error $error)"
            },
        )
    }

    override fun onQuality(poor: Boolean) = Unit

    override fun onVideoSetup(format: Int, width: Int, height: Int, fps: Int) {
        val codec = if (format and MoonlightBridge.VIDEO_FORMAT_MASK_H265 != 0) "hevc" else "h264"
        streamW = width
        streamH = height
        decoder.configure(width, height, fps, codec, 0)
        events.onStreamSize(width, height, codec)
    }

    override fun onVideoFrame(data: ByteArray, isIdr: Boolean, ptsUs: Long): Boolean {
        frames.incrementAndGet()
        bytes.addAndGet(data.size.toLong())
        if (!stopped) decoder.submitFrame(data, ptsUs, isIdr, streamW, streamH)
        return true
    }

    override fun onAudioSetup(
        sampleRate: Int,
        channels: Int,
        streams: Int,
        coupled: Int,
        samplesPerFrame: Int,
        mapping: ByteArray,
    ) {
        if (!stopped && profile.audioMode != "off") {
            audio.configure("opus", sampleRate, channels, samplesPerFrame * 1000 / sampleRate.coerceAtLeast(1))
        }
    }

    override fun onAudioPacket(data: ByteArray) {
        if (stopped) return
        audioPts += 5_000
        audio.submitPacket(data, audioPts)
    }

    private companion object {
        // Connecting and stopping block, and the library allows one stream per process: a single
        // queue keeps an old session's stop ahead of the next session's start.
        val worker = Executors.newSingleThreadExecutor { Thread(it, "ard-sunshine") }
    }
}

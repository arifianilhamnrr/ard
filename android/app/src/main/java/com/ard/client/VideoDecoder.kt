package com.ard.client

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

class VideoDecoder(private val onNeedKeyframe: () -> Unit) {
    companion object {
        private const val TAG = "ArdVideoDecoder"

        /**
         * Clamps requested stream dimensions to the device's hardware H.264 decoder limits
         * (e.g. MediaTek c2.mtk.avc.decoder max 2560x1440 / 14400 macroblocks) while preserving
         * exact aspect ratio, so H.264 always runs on hardware instead of slow CPU software fallback.
         */
        fun clampForHardwareDecoder(width: Int, height: Int, codecName: String): Pair<Int, Int> {
            if (!codecName.equals("h264", ignoreCase = true)) {
                return Pair(width, height)
            }
            val caps = runCatching {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                list.codecInfos.firstOrNull { info ->
                    !info.isEncoder &&
                        !info.name.startsWith("c2.android.") &&
                        !info.name.startsWith("OMX.google.") &&
                        info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) }
                }?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
            }.getOrNull() ?: return Pair(width, height)

            val isPortrait = height > width
            var longSide = if (isPortrait) height else width
            var shortSide = if (isPortrait) width else height

            val maxLong = caps.supportedWidths.upper.coerceAtLeast(1920)
            val maxShort = caps.supportedHeights.upper.coerceAtLeast(1080)

            var scale = 1.0
            if (longSide > maxLong) {
                scale = min(scale, maxLong.toDouble() / longSide.toDouble())
            }
            if (shortSide > maxShort) {
                scale = min(scale, maxShort.toDouble() / shortSide.toDouble())
            }
            if (scale < 1.0) {
                longSide = ((longSide * scale).toInt() and 15.inv()).coerceAtLeast(640)
                shortSide = ((shortSide * scale).toInt() and 15.inv()).coerceAtLeast(360)
            }
            // Verify full area/macroblock capability too (e.g. 2560x1440 -> 14400 MB)
            while (!caps.isSizeSupported(longSide, shortSide) && longSide > 640 && shortSide > 360) {
                longSide = ((longSide * 0.94).toInt() and 15.inv()).coerceAtLeast(640)
                shortSide = ((shortSide * 0.94).toInt() and 15.inv()).coerceAtLeast(360)
            }

            val outW = if (isPortrait) shortSide else longSide
            val outH = if (isPortrait) longSide else shortSide
            if (outW != width || outH != height) {
                Log.i(TAG, "Clamped H.264 ${width}x${height} -> ${outW}x${outH} to fit hardware AVC decoder")
            }
            return Pair(outW, outH)
        }
    }
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var currentRotation: Int = 0
    private var currentMime: String = ""
    private var currentFps: Int = 60
    private var awaitingKeyframe: Boolean = true
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null

    fun setSurface(newSurface: Surface?) {
        synchronized(lock) {
            if (newSurface != null && newSurface === surface && codec != null) {
                applySurfaceFrameRate(newSurface)
                return
            }
            surface = newSurface
            if (newSurface != null && currentWidth > 0 && currentHeight > 0 && currentMime.isNotEmpty()) {
                recreateCodecLocked()
            } else if (newSurface == null) {
                releaseCodecLocked()
            }
        }
    }

    private fun applySurfaceFrameRate(surf: Surface) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && surf.isValid) {
            runCatching {
                surf.setFrameRate(
                    currentFps.toFloat(),
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && surf.isValid) {
            runCatching {
                surf.setFrameRate(currentFps.toFloat(), Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
        }
    }

    fun configure(codedWidth: Int, codedHeight: Int, fps: Int, codecName: String, rotationDeg: Int = 0) {
        val mime = if (codecName.equals("h264", ignoreCase = true)) {
            MediaFormat.MIMETYPE_VIDEO_AVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        }
        synchronized(lock) {
            val changed = codedWidth != currentWidth ||
                codedHeight != currentHeight ||
                rotationDeg != currentRotation ||
                mime != currentMime ||
                fps != currentFps
            currentWidth = codedWidth
            currentHeight = codedHeight
            currentRotation = rotationDeg
            currentFps = fps.coerceIn(15, 144)
            currentMime = mime
            if (changed || codec == null) {
                if (surface != null) {
                    recreateCodecLocked()
                }
            }
        }
    }

    private fun configureWithFallback(mc: MediaCodec, surf: Surface): Boolean {
        // Attempt 1: full low-latency hardware hints + hardware SurfaceFlinger rotation
        val fmt1 = MediaFormat.createVideoFormat(currentMime, currentWidth, currentHeight).apply {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, currentFps)
            if (currentRotation != 0) {
                setInteger(MediaFormat.KEY_ROTATION, currentRotation)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            setInteger("vendor.low-latency.enable", 1)
        }
        try {
            mc.configure(fmt1, surf, null, 0)
            return true
        } catch (_: IllegalArgumentException) {
            mc.reset()
        }

        // Attempt 2: standard format without vendor / operating-rate keys
        val fmt2 = MediaFormat.createVideoFormat(currentMime, currentWidth, currentHeight).apply {
            if (currentRotation != 0) {
                setInteger(MediaFormat.KEY_ROTATION, currentRotation)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        try {
            mc.configure(fmt2, surf, null, 0)
            return true
        } catch (_: IllegalArgumentException) {
            mc.reset()
        }

        // Attempt 3: minimal bare format
        return try {
            val fmt3 = MediaFormat.createVideoFormat(currentMime, currentWidth, currentHeight).apply {
                if (currentRotation != 0) {
                    setInteger(MediaFormat.KEY_ROTATION, currentRotation)
                }
            }
            mc.configure(fmt3, surf, null, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun recreateCodecLocked() {
        releaseCodecLocked()
        val surf = surface ?: return
        if (!surf.isValid || currentWidth <= 0 || currentHeight <= 0 || currentMime.isEmpty()) return

        applySurfaceFrameRate(surf)

        var mc: MediaCodec? = null
        try {
            mc = MediaCodec.createDecoderByType(currentMime)
            if (!configureWithFallback(mc, surf)) {
                mc.release()
                // Fallback to software Google decoder if hardware AVC rejects >14400 macroblocks (e.g. 2560x1600 H.264 on MediaTek)
                if (currentMime == MediaFormat.MIMETYPE_VIDEO_AVC) {
                    Log.w(TAG, "Hardware AVC rejected ${currentWidth}x${currentHeight}; falling back to c2.android.avc.decoder")
                    mc = MediaCodec.createByCodecName("c2.android.avc.decoder")
                    val bare = MediaFormat.createVideoFormat(currentMime, currentWidth, currentHeight).apply {
                        if (currentRotation != 0) {
                            setInteger(MediaFormat.KEY_ROTATION, currentRotation)
                        }
                    }
                    mc.configure(bare, surf, null, 0)
                } else {
                    throw IllegalArgumentException("Decoder rejected $currentMime ${currentWidth}x${currentHeight}")
                }
            }
            mc.start()

            codec = mc
            awaitingKeyframe = true
            running.set(true)

            val startedCodec = mc
            val thread = Thread({ drainLoop(startedCodec) }, "ard-decode-drain")
            thread.priority = Thread.MAX_PRIORITY
            thread.start()
            drainThread = thread

            Log.i(TAG, "MediaCodec started (${startedCodec.name}): $currentMime ${currentWidth}x${currentHeight}@${currentFps}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize MediaCodec ($currentMime ${currentWidth}x${currentHeight})", e)
            runCatching { mc?.release() }
            releaseCodecLocked()
        }
    }

    fun submitFrame(data: ByteArray, ptsUs: Long, isKeyframe: Boolean, width: Int, height: Int) {
        if (data.isEmpty()) return
        synchronized(lock) {
            val mc = codec ?: return
            if (awaitingKeyframe) {
                if (!isKeyframe) {
                    return
                }
                awaitingKeyframe = false
            }

            try {
                val inputIndex = mc.dequeueInputBuffer(10_000)
                if (inputIndex >= 0) {
                    val buf = mc.getInputBuffer(inputIndex) ?: return
                    buf.clear()
                    if (buf.capacity() < data.size) {
                        Log.w(TAG, "Frame (${data.size}B) exceeds decoder buffer (${buf.capacity()}B)")
                        mc.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0)
                        onNeedKeyframe()
                        return
                    }
                    buf.put(data)
                    val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    mc.queueInputBuffer(inputIndex, 0, data.size, ptsUs, flags)
                }
            } catch (e: Exception) {
                Log.w(TAG, "submitFrame error; recreating decoder: ${e.message}")
                recreateCodecLocked()
                onNeedKeyframe()
            }
        }
    }

    private fun drainLoop(mc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val outIndex = mc.dequeueOutputBuffer(info, 15_000)
                if (outIndex >= 0) {
                    // Render immediately for minimum latency
                    mc.releaseOutputBuffer(outIndex, true)
                }
            } catch (_: IllegalStateException) {
                break
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun releaseCodecLocked() {
        running.set(false)
        val old = codec
        codec = null
        val t = drainThread
        drainThread = null
        if (old != null) {
            try {
                old.stop()
            } catch (_: Exception) {
            }
            try {
                old.release()
            } catch (_: Exception) {
            }
        }
        try {
            t?.join(200)
        } catch (_: Exception) {
        }
    }

    fun release() {
        synchronized(lock) {
            surface = null
            releaseCodecLocked()
        }
    }
}

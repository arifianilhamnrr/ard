package com.ard.client

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency Stereo / Surround 5.1 / Surround 7.1 Audio Player using Android MediaCodec (Opus)
 * + AudioTrack (PERFORMANCE_MODE_LOW_LATENCY).
 */
class AudioPlayer {
    private val lock = Any()
    private var codec: MediaCodec? = null
    private var track: AudioTrack? = null
    private var channels: Int = 2
    private var sampleRate: Int = 48000
    private var codecName: String = ""
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null

    fun configure(codecType: String, rate: Int, ch: Int, frameMs: Int) {
        synchronized(lock) {
            releaseLocked()
            if (ch <= 0 || codecType == "off") return

            codecName = codecType
            sampleRate = rate.coerceIn(16000, 96000)
            channels = when (ch) {
                6 -> 6
                8 -> 8
                else -> 2
            }

            try {
                val channelMask = when (channels) {
                    6 -> AudioFormat.CHANNEL_OUT_5POINT1
                    8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
                    else -> AudioFormat.CHANNEL_OUT_STEREO
                }

                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(480 * channels * 2 * 4)

                val at = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build()

                at.play()
                track = at

                if (codecType.equals("opus", ignoreCase = true)) {
                    val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
                    val fmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_OPUS,
                        sampleRate,
                        channels,
                    )
                    fmt.setByteBuffer("csd-0", buildOpusHead(channels, sampleRate))
                    // Pre-skip (312 samples @ 48kHz = 6.5ms) & seek pre-roll (80ms) as LE u64 ns
                    fmt.setByteBuffer("csd-1", leLongBuffer(6_500_000L))
                    fmt.setByteBuffer("csd-2", leLongBuffer(80_000_000L))
                    mc.configure(fmt, null, null, 0)
                    mc.start()
                    codec = mc

                    running.set(true)
                    val t = Thread({ drainLoop(mc, at, channels) }, "ard-audio-out")
                    t.priority = Thread.MAX_PRIORITY
                    t.start()
                    drainThread = t
                }

                Log.i(TAG, "AudioPlayer started: $codecType ${sampleRate}Hz ${channels}ch (${frameMs}ms)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start AudioPlayer ($codecType ${channels}ch)", e)
                releaseLocked()
            }
        }
    }

    fun submitPacket(data: ByteArray, ptsUs: Long) {
        if (data.isEmpty()) return
        synchronized(lock) {
            if (codecName.equals("pcm16", ignoreCase = true)) {
                val at = track ?: return
                var off = 0
                while (off < data.size) {
                    val w = at.write(data, off, data.size - off, AudioTrack.WRITE_NON_BLOCKING)
                    if (w <= 0) break
                    off += w
                }
                return
            }
            val mc = codec ?: return
            try {
                val idx = mc.dequeueInputBuffer(5_000)
                if (idx >= 0) {
                    val buf = mc.getInputBuffer(idx) ?: return
                    buf.clear()
                    val n = data.size.coerceAtMost(buf.capacity())
                    buf.put(data, 0, n)
                    mc.queueInputBuffer(idx, 0, n, ptsUs, 0)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Audio submit error: ${e.message}")
            }
        }
    }

    private fun drainLoop(mc: MediaCodec, at: AudioTrack, ch: Int) {
        val info = MediaCodec.BufferInfo()
        var scratch = ShortArray(4096)

        while (running.get()) {
            try {
                val outIdx = mc.dequeueOutputBuffer(info, 15_000)
                if (outIdx >= 0) {
                    val outBuf = mc.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val sampleCount = info.size / 2
                        if (scratch.size < sampleCount) {
                            scratch = ShortArray(sampleCount)
                        }
                        outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(scratch, 0, sampleCount)

                        // Reorder Vorbis/Opus Mapping Family 1 channels -> Android AudioTrack channel mask
                        if (ch == 6) {
                            reorderVorbis51ToAndroid(scratch, sampleCount)
                        } else if (ch == 8) {
                            reorderVorbis71ToAndroid(scratch, sampleCount)
                        }
                        at.write(scratch, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                }
            } catch (_: IllegalStateException) {
                break
            } catch (_: Exception) {
                break
            }
        }
    }

    /** Vorbis 5.1 (FL, FC, FR, RL, RR, LFE) -> Android 5.1 (FL, FR, FC, LFE, RL, RR) */
    private fun reorderVorbis51ToAndroid(pcm: ShortArray, count: Int) {
        var i = 0
        while (i + 5 < count) {
            val fl = pcm[i]
            val fc = pcm[i + 1]
            val fr = pcm[i + 2]
            val rl = pcm[i + 3]
            val rr = pcm[i + 4]
            val lfe = pcm[i + 5]
            pcm[i] = fl
            pcm[i + 1] = fr
            pcm[i + 2] = fc
            pcm[i + 3] = lfe
            pcm[i + 4] = rl
            pcm[i + 5] = rr
            i += 6
        }
    }

    /** Vorbis 7.1 (FL, FC, FR, SL, SR, RL, RR, LFE) -> Android 7.1 (FL, FR, FC, LFE, RL, RR, SL, SR) */
    private fun reorderVorbis71ToAndroid(pcm: ShortArray, count: Int) {
        var i = 0
        while (i + 7 < count) {
            val fl = pcm[i]
            val fc = pcm[i + 1]
            val fr = pcm[i + 2]
            val sl = pcm[i + 3]
            val sr = pcm[i + 4]
            val rl = pcm[i + 5]
            val rr = pcm[i + 6]
            val lfe = pcm[i + 7]
            pcm[i] = fl
            pcm[i + 1] = fr
            pcm[i + 2] = fc
            pcm[i + 3] = lfe
            pcm[i + 4] = rl
            pcm[i + 5] = rr
            pcm[i + 6] = sl
            pcm[i + 7] = sr
            i += 8
        }
    }

    private fun buildOpusHead(ch: Int, rate: Int): ByteBuffer {
        val len = when (ch) {
            6 -> 27
            8 -> 29
            else -> 19
        }
        val buf = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("OpusHead".toByteArray(Charsets.US_ASCII))
        buf.put(1.toByte()) // version
        buf.put(ch.toByte()) // channels
        buf.putShort(312.toShort()) // pre-skip
        buf.putInt(rate) // input sample rate
        buf.putShort(0.toShort()) // output gain
        when (ch) {
            6 -> {
                buf.put(1.toByte()) // channel mapping family 1 (Vorbis)
                buf.put(4.toByte()) // streams
                buf.put(2.toByte()) // coupled streams
                buf.put(byteArrayOf(0, 4, 1, 2, 3, 5))
            }
            8 -> {
                buf.put(1.toByte())
                buf.put(5.toByte())
                buf.put(3.toByte())
                buf.put(byteArrayOf(0, 6, 1, 2, 3, 4, 5, 7))
            }
            else -> {
                buf.put(0.toByte()) // RTP/Stereo mapping family 0
            }
        }
        buf.flip()
        return buf
    }

    private fun leLongBuffer(value: Long): ByteBuffer =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value).apply { flip() }

    private fun releaseLocked() {
        running.set(false)
        val oldCodec = codec
        codec = null
        val oldTrack = track
        track = null
        val t = drainThread
        drainThread = null
        if (oldCodec != null) {
            runCatching { oldCodec.stop() }
            runCatching { oldCodec.release() }
        }
        if (oldTrack != null) {
            runCatching { oldTrack.pause() }
            runCatching { oldTrack.flush() }
            runCatching { oldTrack.release() }
        }
        runCatching { t?.join(200) }
    }

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    companion object {
        private const val TAG = "ArdAudio"
    }
}

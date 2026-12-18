package com.ard.client

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures the Android tablet's microphone at 48kHz mono PCM16 (10ms chunks = 960 bytes)
 * with hardware AEC (AcousticEchoCanceler) + NoiseSuppressor so laptop audio playing out
 * of the tablet speakers doesn't echo back into the host virtual microphone.
 */
class MicStreamer(
    private val onStateChanged: (active: Boolean, status: String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var worker: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    @SuppressLint("MissingPermission")
    fun start() {
        if (!running.compareAndSet(false, true)) return

        val sampleRate = 48000
        val channels = 1
        val frameBytes = (sampleRate / 100) * channels * 2 // 10ms = 960 bytes
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            running.set(false)
            onStateChanged(false, "Mic unsupported")
            return
        }

        val bufSize = maxOf(minBuf * 2, frameBytes * 8)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "AudioRecord creation failed", t)
            null
        }

        if (recorder == null || recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder?.release()
            running.set(false)
            onStateChanged(false, "Mic init failed")
            return
        }

        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AudioEffect setup warning: ${t.message}")
        }

        ArdCore.nativeMicConfig(true, sampleRate, channels)
        onStateChanged(true, "Live 48kHz")

        val t = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val chunk = ByteArray(frameBytes)
            var seq = 0
            try {
                recorder.startRecording()
                while (running.get()) {
                    var filled = 0
                    while (filled < frameBytes && running.get()) {
                        val n = recorder.read(chunk, filled, frameBytes - filled)
                        if (n <= 0) break
                        filled += n
                    }
                    if (!running.get()) break
                    if (filled > 0) {
                        val payload = if (filled == frameBytes) chunk else chunk.copyOf(filled)
                        val ptsUs = SystemClock.elapsedRealtimeNanos() / 1000L
                        ArdCore.nativeMicFrame(seq++, ptsUs, payload)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Mic streaming loop error: ${t.message}")
            } finally {
                runCatching { recorder.stop() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { recorder.release() }
                ArdCore.nativeMicConfig(false, sampleRate, channels)
                running.set(false)
                onStateChanged(false, "Off")
            }
        }, "ard-mic-capture")
        t.start()
        worker = t
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val t = worker
        worker = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(500) }
        }
    }

    companion object {
        private const val TAG = "ARDMic"
    }
}

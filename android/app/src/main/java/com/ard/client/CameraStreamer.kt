package com.ard.client

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-copy Front Camera -> Hardware H.264 MediaCodec streamer that runs concurrently
 * alongside StreamActivity's display decoder over the same ARD TCP connection.
 */
class CameraStreamer(
    private val context: Context,
    private val onStateChanged: (active: Boolean, status: String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var drainThread: Thread? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null

    private var activeWidth = 1280
    private var activeHeight = 720
    private var activeFps = 30
    private var activeRotationDeg = 0

    val isRunning: Boolean
        get() = running.get()

    @SuppressLint("MissingPermission")
    fun start(displayRotation: Int) {
        if (!running.compareAndSet(false, true)) return

        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (cm == null) {
            running.set(false)
            onStateChanged(false, "Camera service unavailable")
            return
        }

        val cameraId = findFrontCameraId(cm)
        if (cameraId == null) {
            running.set(false)
            onStateChanged(false, "No camera found")
            return
        }

        try {
            val chars = cm.getCameraCharacteristics(cameraId)
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_FRONT
            val dispDeg = when (displayRotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            activeRotationDeg = if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                (sensorOrient + dispDeg) % 360
            } else {
                (sensorOrient - dispDeg + 360) % 360
            }

            // Pick 1280x720 (standard 16:9 webcam) or closest supported size
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(MediaCodec::class.java)
            val chosen = sizes?.firstOrNull { it.width == 1280 && it.height == 720 }
                ?: sizes?.minByOrNull { kotlin.math.abs(it.width - 1280) + kotlin.math.abs(it.height - 720) }
            activeWidth = (chosen?.width ?: 1280) and 1.inv()
            activeHeight = (chosen?.height ?: 720) and 1.inv()
            activeFps = 30

            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, activeWidth, activeHeight).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, activeFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surf = enc.createInputSurface()
            enc.start()
            encoder = enc
            inputSurface = surf

            val ht = HandlerThread("ard-cam2").apply { start() }
            val h = Handler(ht.looper)
            bgThread = ht
            bgHandler = h

            ArdCore.nativeCameraConfig(true, activeWidth, activeHeight, activeFps, activeRotationDeg)

            drainThread = Thread({ drainEncoderLoop(enc) }, "ard-cam-enc").apply { start() }

            cm.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!running.get()) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        createCaptureSession(camera, surf, h)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        stop()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "CameraDevice error=$error")
                        camera.close()
                        stop()
                        onStateChanged(false, "Camera error $error")
                    }
                },
                h,
            )
            onStateChanged(true, "Front ${activeWidth}×${activeHeight}@${activeFps}fps")
            Log.i(TAG, "CameraStreamer starting: id=$cameraId ${activeWidth}x${activeHeight}@${activeFps}fps rot=$activeRotationDeg")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start CameraStreamer", e)
            stop()
            onStateChanged(false, "Camera init failed")
        }
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(camera: CameraDevice, surface: Surface, handler: Handler) {
        try {
            camera.createCaptureSession(
                listOf(surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (!running.get()) {
                            session.close()
                            return
                        }
                        captureSession = session
                        try {
                            val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(15, activeFps))
                            }
                            session.setRepeatingRequest(req.build(), null, handler)
                            Log.i(TAG, "Camera2 repeating capture active")
                        } catch (e: Exception) {
                            Log.e(TAG, "setRepeatingRequest failed", e)
                            stop()
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        Log.e(TAG, "CameraCaptureSession configure failed")
                        stop()
                    }
                },
                handler,
            )
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession failed", e)
            stop()
        }
    }

    private fun drainEncoderLoop(enc: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var spsPps: ByteArray? = null
        var seq = 0

        while (running.get()) {
            try {
                val outIdx = enc.dequeueOutputBuffer(info, 25_000)
                if (outIdx >= 0) {
                    val buf = enc.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val chunk = ByteArray(info.size)
                        buf.get(chunk)

                        val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            spsPps = chunk
                        } else {
                            val payload = if (isKey && spsPps != null) {
                                ByteArray(spsPps!!.size + chunk.size).also { out ->
                                    System.arraycopy(spsPps!!, 0, out, 0, spsPps!!.size)
                                    System.arraycopy(chunk, 0, out, spsPps!!.size, chunk.size)
                                }
                            } else {
                                chunk
                            }
                            seq++
                            ArdCore.nativeCameraFrame(
                                seq = seq,
                                ptsUs = info.presentationTimeUs,
                                isKeyframe = isKey,
                                width = activeWidth,
                                height = activeHeight,
                                data = payload,
                            )
                        }
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
            } catch (_: IllegalStateException) {
                break
            } catch (e: Exception) {
                if (running.get()) Log.w(TAG, "Camera encoder drain error: ${e.message}")
                break
            }
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { encoder?.signalEndOfInputStream() }
        runCatching { drainThread?.join(250) }
        drainThread = null
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { bgThread?.quitSafely() }
        bgThread = null
        bgHandler = null
        if (wasRunning) {
            ArdCore.nativeCameraConfig(false, 0, 0, 0, 0)
            onStateChanged(false, "Off")
            Log.i(TAG, "CameraStreamer stopped")
        }
    }

    private fun findFrontCameraId(cm: CameraManager): String? {
        var fallback: String? = null
        for (id in cm.cameraIdList) {
            if (fallback == null) fallback = id
            val facing = cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_FRONT) return id
        }
        return fallback
    }

    companion object {
        private const val TAG = "ArdCamera"
    }
}

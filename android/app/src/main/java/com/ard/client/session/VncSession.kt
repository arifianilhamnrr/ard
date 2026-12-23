package com.ard.client.session

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import com.ard.client.ConnectionProfile
import com.ard.client.vnc.CommandKey
import com.ard.client.vnc.CredentialStore
import com.ard.client.vnc.Dirty
import com.ard.client.vnc.RfbClient
import com.ard.client.vnc.VncInput
import kotlin.concurrent.thread

/** macOS Screen Sharing (or any VNC server), drawn onto the video surface. */
class VncSession(
    private val context: Context,
    private val profile0: ConnectionProfile,
    private val events: SessionEvents,
) : RemoteSession, RfbClient.Listener {
    @Volatile private var client: RfbClient? = null
    @Volatile private var stopped = false

    private val surfaceLock = Any()
    private var holder: SurfaceHolder? = null
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var updates = 0
    private var received = 0L
    private var statsAt = 0L

    override val input: RemoteInput = VncInput({ client }, CommandKey.byId(profile0.commandKey))
    override val supportsAudio = false
    override val supportsTabletDevices = false
    override val followsScreenSize = false

    override fun setSurface(holder: SurfaceHolder?) {
        synchronized(surfaceLock) {
            this.holder = holder
            bitmap?.let { holder?.setFixedSize(it.width, it.height) }
            draw()
        }
    }

    override fun start(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int) {
        stopped = false
        events.onStatus("Connecting to ${profile.host}:${profile.port}…")
        thread(name = "ard-vnc") {
            val password = CredentialStore(context).password(profile.id)
            val rfb = RfbClient(profile.host, profile.port, profile.username, password)
            client = rfb
            try {
                if (stopped) return@thread
                rfb.connect()
                events.onConnected(profile.hostName.ifEmpty { profile.host })
                rfb.run(this)
            } catch (e: Exception) {
                if (!stopped) {
                    events.onDisconnected(
                        when (e) {
                            is java.net.ConnectException, is java.net.SocketTimeoutException ->
                                "Cannot reach ${profile.host}. Is Screen Sharing turned on on the Mac?"
                            is java.io.EOFException -> "The computer closed the connection"
                            else -> e.message ?: "Connection lost"
                        },
                    )
                }
            } finally {
                rfb.close()
            }
        }
    }

    /** The desktop keeps its own size; only the fit on the tablet changes. */
    override fun update(profile: ConnectionProfile, screenWidth: Int, screenHeight: Int) = Unit

    override fun stop() {
        stopped = true
        client?.close()
        client = null
    }

    override fun onDesktop(name: String, width: Int, height: Int, pixels: IntArray) {
        synchronized(surfaceLock) {
            this.pixels = pixels
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            // Give the surface the desktop's own resolution so zooming stays sharp.
            val target = holder
            Handler(Looper.getMainLooper()).post {
                if (!stopped) target?.setFixedSize(width, height)
            }
        }
        events.onStreamSize(width, height, "vnc")
    }

    override fun onUpdate(rects: List<Dirty>, bytes: Int) {
        synchronized(surfaceLock) {
            val target = bitmap ?: return
            for (r in rects) {
                target.setPixels(pixels, r.y * target.width + r.x, target.width, r.x, r.y, r.width, r.height)
            }
            draw()
        }
        updates++
        received += bytes
        val now = System.currentTimeMillis()
        if (now - statsAt >= 1_000) {
            events.onStats(updates, (received * 8 / 1000).toInt(), 0)
            updates = 0
            received = 0
            statsAt = now
        }
    }

    private fun draw() {
        val target = holder ?: return
        val image = bitmap ?: return
        // A surface can disappear at any moment; a frame that cannot be drawn is simply skipped.
        val surface = target.surface?.takeIf { it.isValid } ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawBitmap(image, null, Rect(0, 0, canvas.width, canvas.height), paint)
        } finally {
            runCatching { surface.unlockCanvasAndPost(canvas) }
        }
    }
}

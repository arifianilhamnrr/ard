package com.ard.client

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import com.ard.client.gesture.GestureSettings
import com.ard.client.gesture.GestureStore
import com.ard.client.gesture.Haptic
import com.ard.client.gesture.Keys
import com.ard.client.gesture.LocalAction
import com.ard.client.session.ArdSession
import com.ard.client.session.RemoteSession
import com.ard.client.session.SessionEvents
import com.ard.client.session.SunshineSession
import com.ard.client.session.VncSession
import com.ard.client.ui.GestureEditorState
import com.ard.client.ui.HudActions
import com.ard.client.ui.HudState
import com.ard.client.ui.StreamGestureOverlay
import com.ard.client.ui.StreamHud

/** Full screen remote desktop: video surface, gesture layer and controls, for any protocol. */
class StreamActivity : ComponentActivity(), SurfaceHolder.Callback {
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var imeView: SoftKeyboardBridgeView
    private lateinit var cameraStreamer: CameraStreamer
    private lateinit var micStreamer: MicStreamer
    private lateinit var touchHandler: TouchInputHandler

    private var session: RemoteSession? = null
    private var sessionStarted = false
    private var surfaceHolder: SurfaceHolder? = null

    private var activeProfile by mutableStateOf(ConnectionProfile())
    private var allProfiles by mutableStateOf<List<ConnectionProfile>>(emptyList())
    private var stats by mutableStateOf(StreamStats())
    private var connectionStatus by mutableStateOf("Connecting…")
    private var isConnected by mutableStateOf(false)
    private var errorBanner by mutableStateOf<String?>(null)
    private var hudExpanded by mutableStateOf(false)
    private var hudBarHidden by mutableStateOf(false)
    private var gestureSettings by mutableStateOf(GestureSettings())
    private var gestureSettingsOpen by mutableStateOf(false)
    private val gestureEditor = GestureEditorState()
    private var zoomScale by mutableFloatStateOf(1f)
    private var panX = 0f
    private var panY = 0f
    private var streamW = 0
    private var streamH = 0
    private var cameraActive by mutableStateOf(false)
    private var micActive by mutableStateOf(false)
    private var resizeDebounce: Runnable? = null

    private val cameraPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startFrontCamera()
    }

    private val micPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) micStreamer.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ArdCore.nativeInit(filesDir.absolutePath)
        allProfiles = ArdCore.listProfiles()
        activeProfile = intent.getStringExtra(EXTRA_PROFILE_JSON)?.let(ConnectionProfile::fromJson)
            ?: allProfiles.firstOrNull() ?: ConnectionProfile()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyDisplayPreferences(activeProfile)

        gestureSettings = GestureStore.load(this)
        hudBarHidden = gestureSettings.startHudHidden ||
            getSharedPreferences(HUD_PREFS, MODE_PRIVATE).getBoolean("hide_fps_bar", false)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = handleBack()
        })

        cameraStreamer = CameraStreamer(this) { active, _ -> mainHandler.post { cameraActive = active } }
        micStreamer = MicStreamer { active, _ -> mainHandler.post { micActive = active } }
        touchHandler = TouchInputHandler(
            getTouchMode = { activeProfile.touchMode },
            getGestureSettings = { gestureSettings },
            input = { session?.input },
            mapToNormalized = ::mapScreenToNormalized,
            isViewZoomed = { zoomScale > 1.02f },
            onZoomPan = ::applyZoomPan,
            onLocalAction = ::performLocalAction,
            onHaptic = { kind ->
                surfaceView.performHapticFeedback(
                    if (kind == Haptic.LONG_PRESS) HapticFeedbackConstants.LONG_PRESS
                    else HapticFeedbackConstants.CLOCK_TICK,
                )
            },
        )
        session = createSession(activeProfile)

        rootContainer = FrameLayout(this).apply { setBackgroundColor(AndroidColor.BLACK) }
        surfaceView = newSurfaceView()

        // Unscaled full-screen touch receiver so pinch/zoom transforms on surfaceView never jitter coordinates
        val touchLayer = object : View(this) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (hudExpanded) hudExpanded = false
                return touchHandler.onTouchEvent(event)
            }
        }
        imeView = SoftKeyboardBridgeView(this) { session?.input }.apply {
            layoutParams = FrameLayout.LayoutParams(1, 1)
        }
        val overlay = ComposeView(this).apply {
            setContent { ArdLiquidTheme(darkTheme = true) { Overlay() } }
        }

        val fill = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        rootContainer.addView(imeView)
        rootContainer.addView(surfaceView)
        rootContainer.addView(touchLayer, FrameLayout.LayoutParams(fill))
        rootContainer.addView(overlay, FrameLayout.LayoutParams(fill))
        setContentView(rootContainer)

        enterImmersiveMode()

        // React to real layout dimension changes (e.g., tablet rotated portrait <-> landscape!)
        rootContainer.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            val newW = r - l
            val newH = b - t
            if (newW > 0 && newH > 0 && (newW != oldR - oldL || newH != oldB - oldT)) {
                updateSurfaceAspect()
                scheduleResize()
            }
        }
    }

    private fun newSurfaceView() = SurfaceView(this).apply {
        holder.addCallback(this@StreamActivity)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER,
        )
    }

    // ---------------------------------------------------------------- session

    private fun createSession(profile: ConnectionProfile): RemoteSession {
        // Events from a session that has since been replaced are ignored.
        lateinit var created: RemoteSession
        val events = object : SessionEvents {
            private fun post(action: () -> Unit) {
                mainHandler.post { if (session === created && !isDestroyed) action() }
            }

            override fun onStatus(message: String) = post { connectionStatus = message }

            override fun onConnected(hostName: String) = post {
                isConnected = true
                errorBanner = null
                connectionStatus = "Connected to $hostName"
                stats = stats.copy(hostName = hostName)
            }

            override fun onStreamSize(width: Int, height: Int, codec: String) = post {
                streamW = width
                streamH = height
                stats = stats.copy(width = width, height = height, codec = codec)
                updateSurfaceAspect()
            }

            override fun onStats(fps: Int, bitrateKbps: Int, rttMs: Int) = post {
                stats = stats.copy(fps = fps, bitrateKbps = bitrateKbps, rttMs = rttMs)
            }

            override fun onHostStats(cpuTempC: Float, gpuTempC: Float, powerW: Float, gpuBusyPct: Int) = post {
                stats = stats.copy(cpuTempC = cpuTempC, gpuTempC = gpuTempC, powerW = powerW, gpuBusyPct = gpuBusyPct)
            }

            override fun onDisconnected(reason: String) = post {
                touchHandler.cancel()
                cameraStreamer.stop()
                micStreamer.stop()
                isConnected = false
                connectionStatus = reason
                errorBanner = reason
            }
        }
        created = when (profile.protocol) {
            ConnectionProfile.PROTOCOL_SUNSHINE -> SunshineSession(applicationContext, events)
            ConnectionProfile.PROTOCOL_VNC -> VncSession(applicationContext, profile, events)
            else -> ArdSession(events)
        }
        return created
    }

    private fun startSession() {
        val current = session ?: return
        errorBanner = null
        isConnected = false
        connectionStatus = "Connecting…"
        sessionStarted = true
        val (w, h) = currentScreenSize()
        current.setSurface(surfaceHolder)
        current.start(activeProfile, w, h)
    }

    /** Stop the running session and open a fresh one (retry, or a different computer). */
    private fun restartSession(profile: ConnectionProfile) {
        touchHandler.cancel()
        cameraStreamer.stop()
        micStreamer.stop()
        session?.setSurface(null)
        session?.stop()
        activeProfile = profile
        stats = StreamStats()
        streamW = 0
        streamH = 0
        applyDisplayPreferences(profile)
        session = createSession(profile)
        sessionStarted = false
        // A surface used for drawing cannot be handed to a video decoder, so replace the view.
        // Its surfaceCreated callback starts the new session.
        val old = surfaceView
        val index = rootContainer.indexOfChild(old)
        old.holder.removeCallback(this)
        rootContainer.removeView(old)
        surfaceHolder = null
        surfaceView = newSurfaceView()
        rootContainer.addView(surfaceView, index)
        resetZoom()
    }

    private fun switchTo(profile: ConnectionProfile) {
        val same = profile.id == activeProfile.id && profile.host == activeProfile.host &&
            profile.port == activeProfile.port && profile.protocol == activeProfile.protocol
        if (same && isConnected) updateProfile(profile) else restartSession(profile)
    }

    private fun updateProfile(profile: ConnectionProfile) {
        activeProfile = profile
        applyDisplayPreferences(profile)
        val (w, h) = currentScreenSize()
        session?.update(profile, w, h)
    }

    private fun scheduleResize() {
        if (!sessionStarted || !isConnected || session?.followsScreenSize != true) return
        resizeDebounce?.let(mainHandler::removeCallbacks)
        val resize = Runnable {
            val (w, h) = currentScreenSize()
            session?.update(activeProfile, w, h)
        }
        resizeDebounce = resize
        mainHandler.postDelayed(resize, 120)
    }

    // ---------------------------------------------------------------- window

    private fun applyDisplayPreferences(profile: ConnectionProfile) {
        val lp = window.attributes
        lp.preferredRefreshRate = profile.fps.toFloat()
        val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { display }.getOrNull()
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        }
        disp?.supportedModes?.minByOrNull { kotlin.math.abs(it.refreshRate - profile.fps.toFloat()) }?.let {
            lp.preferredDisplayModeId = it.modeId
        }
        window.attributes = lp

        requestedOrientation = when (profile.orientationMode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        }
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { c ->
                c.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
    }

    private fun currentScreenSize(): Pair<Int, Int> {
        val w = rootContainer.width
        val h = rootContainer.height
        if (w > 100 && h > 100) return Pair(w, h)
        val metrics = resources.displayMetrics
        return Pair(metrics.widthPixels, metrics.heightPixels)
    }

    private fun updateSurfaceAspect() {
        val parentW = rootContainer.width
        val parentH = rootContainer.height
        if (parentW <= 0 || parentH <= 0) return

        var targetW = parentW
        var targetH = parentH
        if (streamW > 0 && streamH > 0) {
            val streamAspect = streamW.toFloat() / streamH.toFloat()
            val parentAspect = parentW.toFloat() / parentH.toFloat()
            if (kotlin.math.abs(streamAspect - parentAspect) >= 0.02f) {
                if (parentAspect > streamAspect) {
                    targetW = (parentH * streamAspect).toInt()
                } else {
                    targetH = (parentW / streamAspect).toInt()
                }
            }
        }

        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
            resetZoom()
        }
    }

    // ---------------------------------------------------------------- zoom

    private fun mapScreenToNormalized(ex: Float, ey: Float): Pair<Float, Float>? {
        val sw = surfaceView.width.toFloat()
        val sh = surfaceView.height.toFloat()
        if (sw <= 1f || sh <= 1f) return null
        val cx = surfaceView.left + sw * 0.5f
        val cy = surfaceView.top + sh * 0.5f
        val sx = (ex - cx - panX) / zoomScale + sw * 0.5f
        val sy = (ey - cy - panY) / zoomScale + sh * 0.5f
        return Pair((sx / sw).coerceIn(0f, 1f), (sy / sh).coerceIn(0f, 1f))
    }

    private fun applyZoomPan(scaleFactor: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) {
        val sw = surfaceView.width.toFloat()
        val sh = surfaceView.height.toFloat()
        val rw = rootContainer.width.toFloat()
        val rh = rootContainer.height.toFloat()
        if (sw <= 1f || sh <= 1f || rw <= 1f || rh <= 1f) return

        val cx = surfaceView.left + sw * 0.5f
        val cy = surfaceView.top + sh * 0.5f
        val oldScale = zoomScale
        val newScale = (oldScale * scaleFactor).coerceIn(1f, gestureSettings.maxZoom)
        if (newScale <= 1.02f && scaleFactor <= 1.0f) {
            resetZoom()
            return
        }

        val r = newScale / oldScale
        val rawPanX = focusX + panDx - cx - (focusX - cx - panX) * r
        val rawPanY = focusY + panDy - cy - (focusY - cy - panY) * r
        val maxPanX = ((sw * newScale - rw) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((sh * newScale - rh) * 0.5f).coerceAtLeast(0f)

        zoomScale = newScale
        panX = rawPanX.coerceIn(-maxPanX, maxPanX)
        panY = rawPanY.coerceIn(-maxPanY, maxPanY)

        surfaceView.pivotX = sw * 0.5f
        surfaceView.pivotY = sh * 0.5f
        surfaceView.scaleX = zoomScale
        surfaceView.scaleY = zoomScale
        surfaceView.translationX = panX
        surfaceView.translationY = panY
    }

    private fun resetZoom() {
        zoomScale = 1f
        panX = 0f
        panY = 0f
        surfaceView.scaleX = 1f
        surfaceView.scaleY = 1f
        surfaceView.translationX = 0f
        surfaceView.translationY = 0f
    }

    // ---------------------------------------------------------------- controls

    private fun rememberHudBarHidden(hidden: Boolean) {
        hudBarHidden = hidden
        getSharedPreferences(HUD_PREFS, MODE_PRIVATE).edit().putBoolean("hide_fps_bar", hidden).apply()
    }

    private fun performLocalAction(action: LocalAction) {
        when (action) {
            LocalAction.TOGGLE_KEYBOARD -> toggleSoftKeyboard()
            LocalAction.RESET_ZOOM -> resetZoom()
            LocalAction.TOGGLE_TOUCH_MODE -> toggleTouchMode()
            LocalAction.TOGGLE_HUD -> when {
                gestureSettingsOpen -> closeGestureSettings()
                // With the bar hidden this opens and closes the panel without bringing the bar back.
                hudBarHidden -> hudExpanded = !hudExpanded
                hudExpanded -> hudExpanded = false
                else -> rememberHudBarHidden(true)
            }
        }
    }

    private fun toggleTouchMode() {
        activeProfile = activeProfile.copy(touchMode = if (activeProfile.touchMode == "trackpad") "direct" else "trackpad")
    }

    private fun toggleSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imeView.requestFocus()
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    private fun startFrontCamera() {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { display?.rotation }.getOrNull() ?: android.view.Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        cameraStreamer.start(rotation)
    }

    private fun toggleCamera() {
        if (cameraStreamer.isRunning) {
            cameraStreamer.stop()
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startFrontCamera()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun toggleMic() {
        if (micStreamer.isRunning) {
            micStreamer.stop()
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            micStreamer.start()
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun closeGestureSettings() {
        gestureEditor.close()
        gestureSettingsOpen = false
    }

    private fun handleBack() {
        when {
            gestureEditor.dialogOpen -> gestureEditor.close()
            gestureSettingsOpen -> closeGestureSettings()
            else -> hudExpanded = !hudExpanded
        }
    }

    @androidx.compose.runtime.Composable
    private fun Overlay() {
        val current = session
        StreamHud(
            state = HudState(
                profile = activeProfile,
                stats = stats,
                connected = isConnected,
                status = connectionStatus,
                error = errorBanner,
                zoom = zoomScale,
                expanded = hudExpanded,
                barHidden = hudBarHidden,
                cornerHandle = gestureSettings.hudCornerHandle,
                supportsAudio = current?.supportsAudio == true,
                supportsTabletDevices = current?.supportsTabletDevices == true,
                cameraOn = cameraActive,
                micOn = micActive,
                profiles = allProfiles,
            ),
            actions = HudActions(
                toggleExpanded = { hudExpanded = !hudExpanded },
                showBar = { show ->
                    rememberHudBarHidden(!show)
                    if (!show) hudExpanded = false
                },
                toggleKeyboard = {
                    hudExpanded = false
                    toggleSoftKeyboard()
                },
                toggleTouchMode = ::toggleTouchMode,
                cycleOrientation = {
                    val next = when (activeProfile.orientationMode) {
                        "auto" -> "landscape"
                        "landscape" -> "portrait"
                        else -> "auto"
                    }
                    updateProfile(activeProfile.copy(orientationMode = next))
                },
                cycleAudio = {
                    val surround = activeProfile.protocol == ConnectionProfile.PROTOCOL_ARD
                    val next = when (activeProfile.audioMode) {
                        "off" -> "stereo"
                        "stereo" -> if (surround) "surround51" else "off"
                        "surround51" -> "surround71"
                        else -> "off"
                    }
                    updateProfile(activeProfile.copy(audioMode = next))
                },
                toggleCamera = ::toggleCamera,
                toggleMic = ::toggleMic,
                openGestures = {
                    hudExpanded = false
                    touchHandler.cancel()
                    gestureSettingsOpen = true
                },
                resetZoom = ::resetZoom,
                switchTo = { profile ->
                    hudExpanded = false
                    switchTo(profile)
                },
                retry = { restartSession(activeProfile) },
                exit = { finish() },
            ),
        )
        if (gestureSettingsOpen) {
            StreamGestureOverlay(
                editor = gestureEditor,
                settings = gestureSettings,
                onChange = { updated ->
                    gestureSettings = updated
                    GestureStore.save(this, updated)
                    if (zoomScale > updated.maxZoom) resetZoom()
                },
                onClose = ::closeGestureSettings,
            )
        }
    }

    // ---------------------------------------------------------------- Android callbacks

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enterImmersiveMode()
        rootContainer.post {
            updateSurfaceAspect()
            scheduleResize()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) handleBack()
            return true
        }
        val evdev = KeyMapper.androidKeyCodeToEvdev(event.keyCode)
        val input = session?.input
        if (evdev != null && input != null && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            input.key(evdev, event.action == KeyEvent.ACTION_DOWN)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceHolder = holder
        if (!sessionStarted) startSession() else session?.setSurface(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        surfaceHolder = holder
        session?.setSurface(holder)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceHolder = null
        session?.setSurface(null)
    }

    override fun onStop() {
        // Fingers lifted while we are in the background are never reported.
        touchHandler.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        resizeDebounce?.let(mainHandler::removeCallbacks)
        cameraStreamer.stop()
        micStreamer.stop()
        session?.stop()
        session = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROFILE_JSON = "extra_profile_json"
        private const val HUD_PREFS = "ard_hud_prefs"
    }
}

/** Tiny invisible View that turns Android soft keyboard commits into remote input. */
private class SoftKeyboardBridgeView(
    context: Context,
    private val input: () -> com.ard.client.session.RemoteInput?,
) : View(context) {
    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (text != null) input()?.typeText(text.toString())
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(1)) {
                    input()?.key(Keys.BACKSPACE, true)
                    input()?.key(Keys.BACKSPACE, false)
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                val evdev = KeyMapper.androidKeyCodeToEvdev(event.keyCode) ?: return super.sendKeyEvent(event)
                input()?.key(evdev, event.action == KeyEvent.ACTION_DOWN)
                return true
            }
        }
    }
}

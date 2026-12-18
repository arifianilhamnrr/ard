package com.ard.client

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

class StreamActivity : ComponentActivity(), SurfaceHolder.Callback, StreamCallback {
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var rootContainer: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var imeView: SoftKeyboardBridgeView
    private lateinit var decoder: VideoDecoder
    private lateinit var audioPlayer: AudioPlayer
    private lateinit var touchHandler: TouchInputHandler

    private var activeProfile by mutableStateOf(ConnectionProfile())
    private var allProfiles by mutableStateOf<List<ConnectionProfile>>(emptyList())
    private var stats by mutableStateOf(StreamStats())
    private var connectionStatus by mutableStateOf("Connecting...")
    private var isConnected by mutableStateOf(false)
    private var errorBanner by mutableStateOf<String?>(null)
    private var hudExpanded by mutableStateOf(false)
    private var profileMenuOpen by mutableStateOf(false)

    private var streamW = 0
    private var streamH = 0
    private var lastRequestedW = 0
    private var lastRequestedH = 0
    private var sessionStarted = false
    private var resizeDebounce: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ArdCore.nativeInit(filesDir.absolutePath)
        allProfiles = ArdCore.listProfiles()

        val profileJson = intent.getStringExtra(EXTRA_PROFILE_JSON)
        activeProfile = if (profileJson != null) {
            ConnectionProfile.fromJson(profileJson)
        } else {
            allProfiles.firstOrNull() ?: ConnectionProfile()
        }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyRefreshRate(activeProfile.fps)
        applyOrientationLock(activeProfile.orientationMode)

        decoder = VideoDecoder(onNeedKeyframe = { ArdCore.nativeRequestKeyframe() })
        audioPlayer = AudioPlayer()
        touchHandler = TouchInputHandler(
            getTouchMode = { activeProfile.touchMode },
            mapToNormalized = { x, y ->
                val sw = surfaceView.width.toFloat()
                val sh = surfaceView.height.toFloat()
                if (sw <= 1f || sh <= 1f) null
                else Pair((x / sw).coerceIn(0f, 1f), (y / sh).coerceIn(0f, 1f))
            }
        )

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(AndroidColor.BLACK)
        }

        surfaceView = object : SurfaceView(this) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (hudExpanded) hudExpanded = false
                return touchHandler.onTouchEvent(event)
            }
        }.apply {
            holder.addCallback(this@StreamActivity)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }

        imeView = SoftKeyboardBridgeView(this).apply {
            layoutParams = FrameLayout.LayoutParams(1, 1)
        }

        val overlayCompose = ComposeView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            setContent {
                ArdLiquidTheme(darkTheme = true) {
                    StreamHudOverlay()
                }
            }
        }

        rootContainer.addView(imeView)
        rootContainer.addView(surfaceView)
        rootContainer.addView(overlayCompose)
        setContentView(rootContainer)

        enterImmersiveMode()

        // React to real layout dimension changes (e.g., tablet rotated portrait <-> landscape!)
        rootContainer.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            val newW = r - l
            val newH = b - t
            val oldW = oldR - oldL
            val oldH = oldB - oldT
            if (newW > 0 && newH > 0 && (newW != oldW || newH != oldH)) {
                updateSurfaceAspect()
                scheduleLiveResizeCheck(newW, newH)
            }
        }
    }

    private fun enterImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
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

    private fun applyRefreshRate(fps: Int) {
        val lp = window.attributes
        lp.preferredRefreshRate = fps.toFloat()
        val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
        disp?.supportedModes?.minByOrNull { kotlin.math.abs(it.refreshRate - fps.toFloat()) }?.let { best ->
            lp.preferredDisplayModeId = best.modeId
        }
        window.attributes = lp
    }

    private fun applyOrientationLock(mode: String) {
        requestedOrientation = when (mode) {
            "landscape" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            "portrait" -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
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
        if (parentW <= 0 || parentH <= 0 || streamW <= 0 || streamH <= 0) return

        val streamAspect = streamW.toFloat() / streamH.toFloat()
        val parentAspect = parentW.toFloat() / parentH.toFloat()

        val targetW: Int
        val targetH: Int
        if (kotlin.math.abs(streamAspect - parentAspect) < 0.02f) {
            targetW = parentW
            targetH = parentH
        } else if (parentAspect > streamAspect) {
            targetH = parentH
            targetW = (parentH * streamAspect).toInt()
        } else {
            targetW = parentW
            targetH = (parentW / streamAspect).toInt()
        }

        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }
    }

    private fun scheduleLiveResizeCheck(screenW: Int, screenH: Int) {
        if (!sessionStarted || !isConnected) return
        resizeDebounce?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            val (rawW, rawH) = ArdCore.resolveDimensions(activeProfile, screenW, screenH)
            val (targetW, targetH) = VideoDecoder.clampForHardwareDecoder(rawW, rawH, activeProfile.codec)
            if (targetW != lastRequestedW || targetH != lastRequestedH) {
                lastRequestedW = targetW
                lastRequestedH = targetH
                ArdCore.nativeReconfigure(
                    targetW,
                    targetH,
                    activeProfile.fps,
                    activeProfile.bitrateKbps,
                    activeProfile.codec,
                    activeProfile.displayScale,
                    activeProfile.audioMode,
                    activeProfile.audioMuteHost,
                )
            }
        }
        resizeDebounce = r
        mainHandler.postDelayed(r, 120)
    }

    private fun startStreaming(profile: ConnectionProfile) {
        activeProfile = profile
        errorBanner = null
        connectionStatus = "Connecting to ${profile.host}:${profile.port}..."
        isConnected = false
        applyRefreshRate(profile.fps)
        applyOrientationLock(profile.orientationMode)

        val (sw, sh) = currentScreenSize()
        val (rawW, rawH) = ArdCore.resolveDimensions(profile, sw, sh)
        val (reqW, reqH) = VideoDecoder.clampForHardwareDecoder(rawW, rawH, profile.codec)
        lastRequestedW = reqW
        lastRequestedH = reqH
        sessionStarted = true

        val effectiveProfile = if (reqW != rawW || reqH != rawH) {
            profile.copy(resolutionMode = "custom", width = reqW, height = reqH)
        } else {
            profile
        }
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"
        ArdCore.nativeStartSession(effectiveProfile.toJson(), sw, sh, deviceName, this)
    }

    private fun applyLiveProfile(profile: ConnectionProfile) {
        val sameEndpoint = profile.host == activeProfile.host && profile.port == activeProfile.port
        activeProfile = profile
        applyRefreshRate(profile.fps)
        applyOrientationLock(profile.orientationMode)

        if (sameEndpoint && isConnected) {
            val (sw, sh) = currentScreenSize()
            val (rawW, rawH) = ArdCore.resolveDimensions(profile, sw, sh)
            val (targetW, targetH) = VideoDecoder.clampForHardwareDecoder(rawW, rawH, profile.codec)
            lastRequestedW = targetW
            lastRequestedH = targetH
            ArdCore.nativeReconfigure(
                targetW,
                targetH,
                profile.fps,
                profile.bitrateKbps,
                profile.codec,
                profile.displayScale,
                profile.audioMode,
                profile.audioMuteHost,
            )
        } else {
            ArdCore.nativeStopSession()
            startStreaming(profile)
        }
    }

    private fun cycleOrientationMode() {
        val next = when (activeProfile.orientationMode) {
            "auto" -> "landscape"
            "landscape" -> "portrait"
            else -> "auto"
        }
        val updated = activeProfile.copy(orientationMode = next)
        activeProfile = updated
        applyOrientationLock(next)
        val (sw, sh) = currentScreenSize()
        val (targetW, targetH) = ArdCore.resolveDimensions(updated, sw, sh)
        if (targetW != lastRequestedW || targetH != lastRequestedH) {
            lastRequestedW = targetW
            lastRequestedH = targetH
            ArdCore.nativeReconfigure(
                targetW,
                targetH,
                updated.fps,
                updated.bitrateKbps,
                updated.codec,
                updated.displayScale,
                updated.audioMode,
                updated.audioMuteHost,
            )
        }
    }

    private fun cycleAudioMode() {
        val next = when (activeProfile.audioMode) {
            "off" -> "stereo"
            "stereo" -> "surround51"
            "surround51" -> "surround71"
            else -> "off"
        }
        val updated = activeProfile.copy(audioMode = next)
        activeProfile = updated
        if (next == "off") {
            audioPlayer.release()
        }
        val (sw, sh) = currentScreenSize()
        val (targetW, targetH) = ArdCore.resolveDimensions(updated, sw, sh)
        ArdCore.nativeReconfigure(
            targetW,
            targetH,
            updated.fps,
            updated.bitrateKbps,
            updated.codec,
            updated.displayScale,
            updated.audioMode,
            updated.audioMuteHost,
        )
    }

    private fun toggleSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imeView.requestFocus()
        imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enterImmersiveMode()
        rootContainer.post {
            val (sw, sh) = currentScreenSize()
            updateSurfaceAspect()
            scheduleLiveResizeCheck(sw, sh)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            hudExpanded = !hudExpanded
            return true
        }
        val evdev = KeyMapper.androidKeyCodeToEvdev(event.keyCode)
        if (evdev != null && (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP)) {
            ArdCore.nativeKeyEvent(evdev, event.action == KeyEvent.ACTION_DOWN)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ---- SurfaceHolder.Callback ----
    override fun surfaceCreated(holder: SurfaceHolder) {
        decoder.setSurface(holder.surface)
        if (!sessionStarted) {
            startStreaming(activeProfile)
        } else {
            ArdCore.nativeRequestKeyframe()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        decoder.setSurface(holder.surface)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        decoder.setSurface(null)
    }

    // ---- StreamCallback (invoked from Rust thread) ----
    override fun onConnected(welcomeJson: String) {
        val obj = runCatching { JSONObject(welcomeJson) }.getOrNull()
        val hostName = obj?.optString("host_name", "") ?: ""
        val encoderName = obj?.optString("encoder_name", "") ?: ""
        mainHandler.post {
            isConnected = true
            errorBanner = null
            connectionStatus = "Connected to $hostName"
            stats = stats.copy(hostName = hostName, encoderName = encoderName)
        }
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
        streamW = width
        streamH = height
        decoder.configure(codedWidth, codedHeight, fps, codec, rotationDeg)
        mainHandler.post {
            stats = stats.copy(width = width, height = height, codec = codec)
            updateSurfaceAspect()
        }
    }

    override fun onVideoFrame(data: ByteArray, ptsUs: Long, isKeyframe: Boolean, width: Int, height: Int) {
        decoder.submitFrame(data, ptsUs, isKeyframe, width, height)
    }

    override fun onAudioConfig(codec: String, sampleRate: Int, channels: Int, frameMs: Int) {
        audioPlayer.configure(codec, sampleRate, channels, frameMs)
    }

    override fun onAudioFrame(data: ByteArray, ptsUs: Long) {
        audioPlayer.submitPacket(data, ptsUs)
    }

    override fun onStats(fps: Int, bitrateKbps: Int, rttMs: Int) {
        mainHandler.post {
            stats = stats.copy(fps = fps, bitrateKbps = bitrateKbps, rttMs = rttMs)
        }
    }

    override fun onHostStats(cpuTempC: Float, gpuTempC: Float, powerW: Float, gpuBusyPct: Int) {
        mainHandler.post {
            stats = stats.copy(
                cpuTempC = cpuTempC,
                gpuTempC = gpuTempC,
                powerW = powerW,
                gpuBusyPct = gpuBusyPct,
            )
        }
    }

    override fun onDisconnected(reason: String) {
        mainHandler.post {
            isConnected = false
            connectionStatus = reason
            errorBanner = reason
        }
    }

    override fun onDestroy() {
        resizeDebounce?.let { mainHandler.removeCallbacks(it) }
        ArdCore.nativeStopSession()
        audioPlayer.release()
        decoder.release()
        super.onDestroy()
    }

    @Composable
    private fun StreamHudOverlay() {
        val glass = LocalLiquidGlass.current
        Box(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            // Connecting / Error centered Liquid Glass card
            if (!isConnected) {
                LiquidGlassSurface(
                    modifier = Modifier.align(Alignment.Center),
                    cornerRadius = 28.dp,
                    elevated = true,
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 30.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        if (errorBanner == null) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(30.dp),
                                color = glass.accent,
                                strokeWidth = 2.5.dp,
                            )
                        } else {
                            Icon(
                                ArdIcons.WifiOff,
                                contentDescription = null,
                                tint = glass.statusDanger,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        Text(
                            text = connectionStatus,
                            color = glass.textPrimary,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (errorBanner != null) {
                                Button(
                                    onClick = { startStreaming(activeProfile) },
                                    shape = RoundedCornerShape(999.dp),
                                    modifier = Modifier.heightIn(min = 44.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = glass.accent,
                                        contentColor = glass.onAccent,
                                    ),
                                ) {
                                    Text("Retry", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                            OutlinedButton(
                                onClick = { finish() },
                                shape = RoundedCornerShape(999.dp),
                                modifier = Modifier.heightIn(min = 44.dp),
                                border = androidx.compose.foundation.BorderStroke(1.dp, glass.divider),
                            ) {
                                Text("Back", color = glass.textSecondary)
                            }
                        }
                    }
                }
            }

            // Top-right frosted Liquid Glass telemetry capsule + expandable control sheet
            Column(
                modifier = Modifier.align(Alignment.TopEnd),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LiquidGlassSurface(
                    cornerRadius = 999.dp,
                    material = GlassMaterialMode.CLEAR,
                    modifier = Modifier
                        .heightIn(min = 40.dp)
                        .clickable { hudExpanded = !hudExpanded },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(RoundedCornerShape(99.dp))
                                .background(if (isConnected) glass.statusOnline else glass.statusWarm)
                        )
                        val displayTemp = if (stats.cpuTempC > 1f) stats.cpuTempC else stats.gpuTempC
                        val tempColor = when {
                            displayTemp >= 75f -> glass.statusDanger
                            displayTemp >= 65f -> glass.statusWarm
                            else -> glass.statusOnline
                        }
                        if (isConnected) {
                            Text(
                                text = "${stats.fps} fps",
                                color = glass.textPrimary,
                                fontSize = 12.sp,
                                fontFamily = GeistMonoFontFamily,
                            )
                            if (displayTemp > 1f) {
                                Text(
                                    text = "·",
                                    color = glass.textMuted,
                                    fontSize = 12.sp,
                                )
                                Text(
                                    text = "${displayTemp.toInt()}°C",
                                    color = tempColor,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    fontFamily = GeistMonoFontFamily,
                                )
                            }
                            Text(
                                text = "· ${stats.rttMs} ms",
                                color = glass.textSecondary,
                                fontSize = 12.sp,
                                fontFamily = GeistMonoFontFamily,
                            )
                        } else {
                            Text(
                                text = "ARD",
                                color = glass.textPrimary,
                                fontSize = 12.sp,
                                fontFamily = GeistMonoFontFamily,
                            )
                        }
                        Icon(
                            imageVector = if (hudExpanded) ArdIcons.ExpandLess else ArdIcons.Tune,
                            contentDescription = "Controls",
                            tint = glass.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                AnimatedVisibility(visible = hudExpanded) {
                    LiquidGlassSurface(
                        cornerRadius = 24.dp,
                        material = GlassMaterialMode.CLEAR,
                        elevated = true,
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp).widthIn(min = 290.dp, max = 380.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            val mbps = stats.bitrateKbps / 1000f
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = activeProfile.name,
                                    color = glass.textPrimary,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    text = "${stats.width}×${stats.height} · ${stats.codec.uppercase()} · ${"%.1f".format(mbps)} Mbps",
                                    color = glass.textSecondary,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = GeistMonoFontFamily,
                                )
                                if (stats.cpuTempC > 1f || stats.gpuTempC > 1f) {
                                    val thermalParts = buildList {
                                        if (stats.cpuTempC > 1f) add("CPU ${"%.0f".format(stats.cpuTempC)}°C")
                                        if (stats.gpuTempC > 1f) add("GPU ${"%.0f".format(stats.gpuTempC)}°C")
                                        if (stats.powerW > 0.1f) add("${"%.0f".format(stats.powerW)}W")
                                        if (stats.gpuBusyPct > 0) add("Load ${stats.gpuBusyPct}%")
                                    }
                                    Text(
                                        text = thermalParts.joinToString(" · "),
                                        color = if (stats.cpuTempC >= 75f) glass.statusDanger
                                        else if (stats.cpuTempC >= 65f) glass.statusWarm
                                        else glass.statusOnline,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = GeistMonoFontFamily,
                                    )
                                }
                            }

                            HorizontalDivider(color = glass.divider)

                            // Action row 1: Orientation, Touch mode
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                HudChip(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.ScreenRotation,
                                    label = when (activeProfile.orientationMode) {
                                        "landscape" -> "Landscape"
                                        "portrait" -> "Portrait"
                                        else -> "Auto"
                                    },
                                    active = activeProfile.orientationMode == "auto",
                                    onClick = { cycleOrientationMode() },
                                )
                                HudChip(
                                    modifier = Modifier.weight(1f),
                                    icon = if (activeProfile.touchMode == "trackpad") ArdIcons.Mouse else ArdIcons.TouchApp,
                                    label = if (activeProfile.touchMode == "trackpad") "Trackpad" else "Touch",
                                    active = true,
                                    onClick = {
                                        val next = if (activeProfile.touchMode == "trackpad") "direct" else "trackpad"
                                        activeProfile = activeProfile.copy(touchMode = next)
                                    },
                                )
                            }

                            // Action row 2: Audio mode, Keyboard
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                HudChip(
                                    modifier = Modifier.weight(1f),
                                    icon = if (activeProfile.audioMode == "off") ArdIcons.VolumeOff else ArdIcons.SurroundSound,
                                    label = when (activeProfile.audioMode) {
                                        "off" -> "Muted"
                                        "surround51" -> "5.1 Audio"
                                        "surround71" -> "7.1 Audio"
                                        else -> "Stereo"
                                    },
                                    active = activeProfile.audioMode != "off",
                                    onClick = { cycleAudioMode() },
                                )
                                HudChip(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.Keyboard,
                                    label = "Keyboard",
                                    active = false,
                                    onClick = { toggleSoftKeyboard() },
                                )
                            }

                            // Action row 3: Switch profile + Disconnect
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(modifier = Modifier.weight(1f)) {
                                    HudChip(
                                        modifier = Modifier.fillMaxWidth(),
                                        icon = ArdIcons.Layers,
                                        label = "Switch Profile",
                                        active = profileMenuOpen,
                                        onClick = { profileMenuOpen = true },
                                    )
                                    DropdownMenu(
                                        expanded = profileMenuOpen,
                                        onDismissRequest = { profileMenuOpen = false },
                                        shape = RoundedCornerShape(16.dp),
                                        containerColor = MaterialTheme.colorScheme.surface,
                                    ) {
                                        allProfiles.forEach { p ->
                                            DropdownMenuItem(
                                                text = {
                                                    Column {
                                                        Text(
                                                            p.name,
                                                            color = if (p.id == activeProfile.id) glass.accent else glass.textPrimary,
                                                            style = MaterialTheme.typography.bodyMedium,
                                                            fontWeight = FontWeight.Medium,
                                                        )
                                                        Text(
                                                            "${if (p.resolutionMode == "match_tablet") "Native" else "${p.width}×${p.height}"} · ${p.fps}Hz · ${p.bitrateKbps / 1000}Mbps · ${p.orientationMode}",
                                                            color = glass.textSecondary,
                                                            style = MaterialTheme.typography.labelSmall,
                                                        )
                                                    }
                                                },
                                                onClick = {
                                                    profileMenuOpen = false
                                                    hudExpanded = false
                                                    applyLiveProfile(p)
                                                },
                                            )
                                        }
                                    }
                                }
                                HudChip(
                                    modifier = Modifier.weight(0.7f),
                                    icon = ArdIcons.PowerSettingsNew,
                                    label = "Exit",
                                    danger = true,
                                    onClick = { finish() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_PROFILE_JSON = "extra_profile_json"
    }
}

@Composable
private fun HudChip(
    modifier: Modifier = Modifier,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val bg = when {
        danger -> glass.statusDangerSoft
        active -> glass.accentSoft
        else -> glass.glassSubtle
    }
    val fg = when {
        danger -> glass.statusDanger
        active -> glass.accent
        else -> glass.textPrimary
    }
    Row(
        modifier = modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(1.dp, fg.copy(alpha = 0.28f), RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, contentDescription = label, tint = fg, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, color = fg, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    }
}

/** Tiny invisible View that bridges Android soft keyboard IME text commits into Rust evdev key events */
private class SoftKeyboardBridgeView(context: Context) : View(context) {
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
                text?.forEach { KeyMapper.sendAsciiChar(it) }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtLeast(1)) {
                    ArdCore.nativeKeyEvent(14, true) // KEY_BACKSPACE
                    ArdCore.nativeKeyEvent(14, false)
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                val evdev = KeyMapper.androidKeyCodeToEvdev(event.keyCode)
                if (evdev != null) {
                    ArdCore.nativeKeyEvent(evdev, event.action == KeyEvent.ACTION_DOWN)
                    return true
                }
                return super.sendKeyEvent(event)
            }
        }
    }
}

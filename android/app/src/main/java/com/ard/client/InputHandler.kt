package com.ard.client

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

object LinuxButtons {
    const val BTN_LEFT = 272
    const val BTN_RIGHT = 273
    const val BTN_MIDDLE = 274
}

class TouchInputHandler(
    private val getTouchMode: () -> String,
    private val getGestureSettings: () -> GestureSettings,
    private val getZoomScale: () -> Float = { 1f },
    private val mapToNormalized: (Float, Float) -> Pair<Float, Float>?,
    private val onDragArmed: () -> Unit = {},
    private val onRightClickHaptic: () -> Unit = {},
    private val onZoomPan: (scaleFactor: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) -> Unit = { _, _, _, _, _ -> },
    private val onResetZoom: () -> Unit = {},
    private val onToggleHud: () -> Unit = {},
    private val onToggleKeyboard: () -> Unit = {},
    private val onSwitchTouchMode: () -> Unit = {},
) {
    private enum class DirectGesture {
        IDLE,
        PENDING,          // 0..260ms: deciding between tap / 1-finger scroll / drag / hold
        SCROLL_1F,        // Immediate 1-finger swipe -> scroll (+ momentum fling)
        DRAG_READY,       // 260..650ms held still: move now -> drag; keep holding -> right click
        DRAG_ACTIVE,      // Left button held while moving (text select / window drag)
        RIGHT_CLICK_DONE, // Held >= 650ms still -> right click emitted
        MULTI_FINGER,     // 2 / 3 / 4 fingers (pinch, scroll, pan, swipe, or multi-finger tap)
    }

    private enum class TwoFingerMode {
        UNDECIDED,
        PINCH,
        DRAG,
    }

    companion object {
        private const val HOLD_DRAG_MS = 260L
        private const val HOLD_RIGHT_CLICK_MS = 650L
        private const val MOVE_SLOP_PX = 14.0
        private const val TRACKPAD_MOVE_SLOP_PX = 7.0
        private const val DRAG_START_SLOP_PX = 10.0
        private const val PINCH_SLOP_PX = 20.0
        private const val TWO_FINGER_DRAG_SLOP_PX = 16.0
        private const val THREE_FINGER_SWIPE_PX = 72.0
        private const val MULTI_TAP_MAX_MS = 450L
        private const val SCROLL_GAIN_1F = 0.28f
        private const val SCROLL_GAIN_2F = 0.28f
        private const val FLING_DECAY = 0.89f
        private const val FLING_INTERVAL_MS = 16L

        // Linux evdev keycodes for gesture shortcuts
        private const val KEY_ESC = 1
        private const val KEY_MINUS = 12
        private const val KEY_EQUAL = 13
        private const val KEY_TAB = 15
        private const val KEY_LEFTCTRL = 29
        private const val KEY_UP = 103
        private const val KEY_LEFT = 105
        private const val KEY_RIGHT = 106
        private const val KEY_DOWN = 108
        private const val KEY_LEFTMETA = 125
    }

    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    private var moved = false
    private var directState = DirectGesture.IDLE
    private var leftButtonDown = false

    // Trackpad-specific 1-finger flags
    private var trackpadMultiActive = false
    private var trackpadDragReady = false
    private var trackpadRightClicked = false

    // Shared multi-finger state (2 / 3 / 4 fingers)
    private var maxFingerCount = 0
    private var multiDownTime = 0L
    private var multiTapFired = false
    private var twoFingerMode = TwoFingerMode.UNDECIDED
    private var twoFingerMoved = false
    private var twoDownCx = 0f
    private var twoDownCy = 0f
    private var twoLastCx = 0f
    private var twoLastCy = 0f
    private var twoDownSpan = 0f
    private var twoLastSpan = 0f
    private var hostZoomAccum = 0f

    private var threeDownCx = 0f
    private var threeDownCy = 0f
    private var threeLastCx = 0f
    private var threeLastCy = 0f
    private var threeFingerSwiped = false

    // Smooth inertia fling for 1-finger fast scroll
    private var velScrollX = 0f
    private var velScrollY = 0f
    private var lastMoveTimeMs = 0L

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (hypot(velScrollX.toDouble(), velScrollY.toDouble()) < 0.35) {
                velScrollX = 0f
                velScrollY = 0f
                return
            }
            ArdCore.nativePointerScroll(velScrollX, velScrollY)
            velScrollX *= FLING_DECAY
            velScrollY *= FLING_DECAY
            handler.postDelayed(this, FLING_INTERVAL_MS)
        }
    }

    private fun stopFling() {
        handler.removeCallbacks(flingRunnable)
        velScrollX = 0f
        velScrollY = 0f
    }

    private val holdDragRunnable = Runnable {
        val cfg = getGestureSettings()
        if (directState == DirectGesture.PENDING && !moved && getTouchMode() == "direct") {
            directState = DirectGesture.DRAG_READY
            onDragArmed()
            if (cfg.longPressRightClick) {
                handler.postDelayed(holdRightClickRunnable, HOLD_RIGHT_CLICK_MS - HOLD_DRAG_MS)
            }
        }
    }

    private val holdRightClickRunnable = Runnable {
        val cfg = getGestureSettings()
        if (cfg.longPressRightClick &&
            (directState == DirectGesture.DRAG_READY || directState == DirectGesture.PENDING) &&
            !moved &&
            getTouchMode() == "direct"
        ) {
            directState = DirectGesture.RIGHT_CLICK_DONE
            mapToNormalized(downX, downY)?.let { (nx, ny) ->
                ArdCore.nativePointerAbs(nx, ny)
                ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, true)
                ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, false)
                onRightClickHaptic()
            }
        }
    }

    private val trackpadHoldDragRunnable = Runnable {
        val cfg = getGestureSettings()
        if (!moved && !trackpadMultiActive && !leftButtonDown && getTouchMode() == "trackpad") {
            trackpadDragReady = true
            onDragArmed()
            if (cfg.longPressRightClick) {
                handler.postDelayed(trackpadRightClickRunnable, HOLD_RIGHT_CLICK_MS - HOLD_DRAG_MS)
            }
        }
    }

    private val trackpadRightClickRunnable = Runnable {
        val cfg = getGestureSettings()
        if (cfg.longPressRightClick && trackpadDragReady && !moved && !trackpadMultiActive && getTouchMode() == "trackpad") {
            trackpadDragReady = false
            trackpadRightClicked = true
            ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, true)
            ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, false)
            onRightClickHaptic()
        }
    }

    fun onTouchEvent(event: MotionEvent): Boolean {
        val mode = getTouchMode()
        return if (mode == "trackpad") {
            handleTrackpad(event)
        } else {
            handleDirectTouch(event)
        }
    }

    private fun cancelDirectTimers() {
        handler.removeCallbacks(holdDragRunnable)
        handler.removeCallbacks(holdRightClickRunnable)
    }

    private fun cancelTrackpadTimers() {
        handler.removeCallbacks(trackpadHoldDragRunnable)
        handler.removeCallbacks(trackpadRightClickRunnable)
    }

    private fun resetMultiState() {
        maxFingerCount = 0
        multiTapFired = false
        twoFingerMode = TwoFingerMode.UNDECIDED
        twoFingerMoved = false
        hostZoomAccum = 0f
        threeFingerSwiped = false
    }

    private fun emitConfiguredScroll(dx: Float, dy: Float, baseGain: Float): Pair<Float, Float> {
        val cfg = getGestureSettings()
        val sign = if (cfg.naturalScroll) -1f else 1f
        val gain = baseGain * cfg.scrollSpeed
        val sx = dx * sign * gain
        val sy = dy * sign * gain
        ArdCore.nativePointerScroll(sx, sy)
        return Pair(sx, sy)
    }

    private fun sendKeyTap(keyCode: Int) {
        ArdCore.nativeKeyEvent(keyCode, true)
        ArdCore.nativeKeyEvent(keyCode, false)
    }

    private fun sendKeyCombo(modifier: Int, keyCode: Int) {
        ArdCore.nativeKeyEvent(modifier, true)
        ArdCore.nativeKeyEvent(keyCode, true)
        ArdCore.nativeKeyEvent(keyCode, false)
        ArdCore.nativeKeyEvent(modifier, false)
    }

    private fun emitHostZoomDelta(deltaPx: Float, cmdMode: Boolean) {
        hostZoomAccum += deltaPx
        if (cmdMode) {
            val stepPx = 46f
            while (abs(hostZoomAccum) >= stepPx) {
                val zoomIn = hostZoomAccum > 0f
                hostZoomAccum += if (zoomIn) -stepPx else stepPx
                sendKeyCombo(KEY_LEFTMETA, if (zoomIn) KEY_EQUAL else KEY_MINUS)
            }
        } else {
            val stepPx = 22f
            if (abs(hostZoomAccum) >= stepPx) {
                val steps = (hostZoomAccum / stepPx).toInt()
                hostZoomAccum -= steps * stepPx
                ArdCore.nativeKeyEvent(KEY_LEFTCTRL, true)
                ArdCore.nativePointerScroll(0f, steps * 1.25f)
                ArdCore.nativeKeyEvent(KEY_LEFTCTRL, false)
            }
        }
    }

    private fun executeTapAction(action: String, tapX: Float, tapY: Float, moveCursor: Boolean) {
        when (action) {
            GestureSettings.ACTION_NONE -> Unit
            GestureSettings.ACTION_RIGHT_CLICK -> {
                if (moveCursor) {
                    mapToNormalized(tapX, tapY)?.let { (nx, ny) -> ArdCore.nativePointerAbs(nx, ny) }
                }
                ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, true)
                ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, false)
            }
            GestureSettings.ACTION_MIDDLE_CLICK -> {
                if (moveCursor) {
                    mapToNormalized(tapX, tapY)?.let { (nx, ny) -> ArdCore.nativePointerAbs(nx, ny) }
                }
                ArdCore.nativePointerBtn(LinuxButtons.BTN_MIDDLE, true)
                ArdCore.nativePointerBtn(LinuxButtons.BTN_MIDDLE, false)
            }
            GestureSettings.ACTION_DOUBLE_CLICK -> {
                if (moveCursor) {
                    mapToNormalized(tapX, tapY)?.let { (nx, ny) -> ArdCore.nativePointerAbs(nx, ny) }
                }
                repeat(2) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                }
            }
            GestureSettings.ACTION_TOGGLE_HUD -> onToggleHud()
            GestureSettings.ACTION_TOGGLE_KEYBOARD -> onToggleKeyboard()
            GestureSettings.ACTION_RESET_ZOOM -> onResetZoom()
            GestureSettings.ACTION_SWITCH_TOUCH_MODE -> onSwitchTouchMode()
            GestureSettings.ACTION_OVERVIEW -> sendKeyCombo(KEY_LEFTCTRL, KEY_UP)
            GestureSettings.ACTION_ESCAPE -> sendKeyTap(KEY_ESC)
        }
    }

    private fun anchorTwoFingers(ev: MotionEvent) {
        if (ev.pointerCount < 2) return
        val x0 = ev.getX(0)
        val y0 = ev.getY(0)
        val x1 = ev.getX(1)
        val y1 = ev.getY(1)
        val cx = (x0 + x1) * 0.5f
        val cy = (y0 + y1) * 0.5f
        val span = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
        twoDownCx = cx
        twoDownCy = cy
        twoLastCx = cx
        twoLastCy = cy
        twoDownSpan = span
        twoLastSpan = span
        hostZoomAccum = 0f
    }

    private fun anchorThreeFingers(ev: MotionEvent) {
        if (ev.pointerCount < 3) return
        val cx = (ev.getX(0) + ev.getX(1) + ev.getX(2)) / 3f
        val cy = (ev.getY(0) + ev.getY(1) + ev.getY(2)) / 3f
        threeDownCx = cx
        threeDownCy = cy
        threeLastCx = cx
        threeLastCy = cy
    }

    private fun handleMultiPointerDown(ev: MotionEvent) {
        val count = ev.pointerCount
        if (count > maxFingerCount) {
            maxFingerCount = count
            if (count == 2) {
                multiDownTime = System.currentTimeMillis()
                twoFingerMode = TwoFingerMode.UNDECIDED
                twoFingerMoved = false
                multiTapFired = false
            }
        }
        if (count == 2) {
            anchorTwoFingers(ev)
        } else if (count == 3) {
            anchorThreeFingers(ev)
            threeFingerSwiped = false
        }
    }

    private fun handleMultiMove(ev: MotionEvent) {
        val cfg = getGestureSettings()
        if (maxFingerCount == 2 && ev.pointerCount >= 2) {
            val x0 = ev.getX(0)
            val y0 = ev.getY(0)
            val x1 = ev.getX(1)
            val y1 = ev.getY(1)
            val cx = (x0 + x1) * 0.5f
            val cy = (y0 + y1) * 0.5f
            val span = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
            val panDx = cx - twoLastCx
            val panDy = cy - twoLastCy
            val spanDeltaFromDown = abs(span - twoDownSpan).toDouble()
            val moveDeltaFromDown = hypot((cx - twoDownCx).toDouble(), (cy - twoDownCy).toDouble())

            if (twoFingerMode == TwoFingerMode.UNDECIDED) {
                if (cfg.pinchAction != GestureSettings.PINCH_NONE &&
                    spanDeltaFromDown > PINCH_SLOP_PX &&
                    spanDeltaFromDown >= moveDeltaFromDown * 0.65
                ) {
                    twoFingerMode = TwoFingerMode.PINCH
                    twoFingerMoved = true
                } else if (moveDeltaFromDown > TWO_FINGER_DRAG_SLOP_PX) {
                    twoFingerMode = TwoFingerMode.DRAG
                    twoFingerMoved = true
                } else {
                    return
                }
            }

            when (twoFingerMode) {
                TwoFingerMode.PINCH -> {
                    when (cfg.pinchAction) {
                        GestureSettings.PINCH_LOCAL_ZOOM -> {
                            val sf = if (twoLastSpan > 16f) (span / twoLastSpan).coerceIn(0.65f, 1.5f) else 1f
                            onZoomPan(sf, cx, cy, panDx, panDy)
                        }
                        GestureSettings.PINCH_HOST_CTRL_ZOOM -> {
                            emitHostZoomDelta(span - twoLastSpan, cmdMode = false)
                        }
                        GestureSettings.PINCH_HOST_CMD_ZOOM -> {
                            emitHostZoomDelta(span - twoLastSpan, cmdMode = true)
                        }
                        else -> Unit
                    }
                }
                TwoFingerMode.DRAG -> {
                    val zoomed = getZoomScale() > 1.02f
                    val sf = if (zoomed && cfg.pinchAction == GestureSettings.PINCH_LOCAL_ZOOM && twoLastSpan > 16f) {
                        (span / twoLastSpan).coerceIn(0.75f, 1.35f)
                    } else {
                        1f
                    }
                    when (cfg.twoFingerDragAction) {
                        GestureSettings.DRAG2_AUTO_PAN_OR_SCROLL -> {
                            if (zoomed) {
                                onZoomPan(sf, cx, cy, panDx, panDy)
                            } else if (hypot(panDx.toDouble(), panDy.toDouble()) > 2.0) {
                                emitConfiguredScroll(panDx, panDy, SCROLL_GAIN_2F)
                            }
                        }
                        GestureSettings.DRAG2_SCROLL -> {
                            if (hypot(panDx.toDouble(), panDy.toDouble()) > 2.0) {
                                emitConfiguredScroll(panDx, panDy, SCROLL_GAIN_2F)
                            }
                        }
                        GestureSettings.DRAG2_PAN_ZOOM -> {
                            onZoomPan(sf, cx, cy, panDx, panDy)
                        }
                        GestureSettings.DRAG2_HOST_ZOOM -> {
                            emitHostZoomDelta(-panDy, cmdMode = false)
                        }
                        else -> Unit
                    }
                }
                TwoFingerMode.UNDECIDED -> Unit
            }

            twoLastCx = cx
            twoLastCy = cy
            twoLastSpan = span
        } else if (maxFingerCount == 3 && ev.pointerCount >= 3) {
            val cx = (ev.getX(0) + ev.getX(1) + ev.getX(2)) / 3f
            val cy = (ev.getY(0) + ev.getY(1) + ev.getY(2)) / 3f
            val stepDx = cx - threeLastCx
            val stepDy = cy - threeLastCy
            val totalDx = cx - threeDownCx
            val totalDy = cy - threeDownCy

            when (cfg.threeFingerSwipeAction) {
                GestureSettings.SWIPE3_FAST_SCROLL -> {
                    if (hypot(totalDx.toDouble(), totalDy.toDouble()) > 14.0) {
                        threeFingerSwiped = true
                        multiTapFired = true
                        emitConfiguredScroll(stepDx * 1.9f, stepDy * 1.9f, SCROLL_GAIN_2F)
                    }
                }
                GestureSettings.SWIPE3_PAN_ZOOM -> {
                    if (hypot(totalDx.toDouble(), totalDy.toDouble()) > 12.0) {
                        threeFingerSwiped = true
                        multiTapFired = true
                        onZoomPan(1f, cx, cy, stepDx, stepDy)
                    }
                }
                GestureSettings.SWIPE3_WORKSPACE -> {
                    if (!threeFingerSwiped && hypot(totalDx.toDouble(), totalDy.toDouble()) > THREE_FINGER_SWIPE_PX) {
                        threeFingerSwiped = true
                        multiTapFired = true
                        if (abs(totalDx) >= abs(totalDy)) {
                            // Swipe left -> next Space/workspace; swipe right -> previous
                            sendKeyCombo(KEY_LEFTCTRL, if (totalDx < 0f) KEY_RIGHT else KEY_LEFT)
                        } else if (totalDy < 0f) {
                            // Swipe up -> Mission Control / Overview
                            sendKeyCombo(KEY_LEFTCTRL, KEY_UP)
                        } else {
                            // Swipe down -> App Expose / Overview down
                            sendKeyCombo(KEY_LEFTCTRL, KEY_DOWN)
                        }
                    }
                }
                GestureSettings.SWIPE3_HUD_AND_KEYS -> {
                    if (!threeFingerSwiped && hypot(totalDx.toDouble(), totalDy.toDouble()) > THREE_FINGER_SWIPE_PX) {
                        threeFingerSwiped = true
                        multiTapFired = true
                        if (abs(totalDy) >= abs(totalDx)) {
                            if (totalDy > 0f) onToggleHud() else onToggleKeyboard()
                        } else {
                            onResetZoom()
                        }
                    }
                }
                else -> Unit
            }

            threeLastCx = cx
            threeLastCy = cy
        }
    }

    private fun handleMultiPointerUp(ev: MotionEvent, isDirectMode: Boolean) {
        if (multiTapFired) return
        val cfg = getGestureSettings()
        val elapsed = System.currentTimeMillis() - multiDownTime
        if (elapsed > MULTI_TAP_MAX_MS) return

        when {
            maxFingerCount >= 4 && ev.pointerCount == 4 -> {
                multiTapFired = true
                executeTapAction(cfg.fourFingerTapAction, twoDownCx, twoDownCy, moveCursor = false)
            }
            maxFingerCount == 3 && ev.pointerCount == 3 && !threeFingerSwiped -> {
                multiTapFired = true
                executeTapAction(cfg.threeFingerTapAction, threeDownCx, threeDownCy, moveCursor = false)
            }
            maxFingerCount == 2 && ev.pointerCount == 2 && !twoFingerMoved -> {
                multiTapFired = true
                val moveCursor = isDirectMode && cfg.twoFingerTapMoveCursor
                executeTapAction(cfg.twoFingerTapAction, twoDownCx, twoDownCy, moveCursor = moveCursor)
            }
        }
    }

    private fun handleDirectTouch(ev: MotionEvent): Boolean {
        val cfg = getGestureSettings()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                cancelDirectTimers()
                resetMultiState()
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                downTime = System.currentTimeMillis()
                lastMoveTimeMs = downTime
                moved = false
                maxFingerCount = 1
                directState = DirectGesture.PENDING

                // IMPORTANT: Do NOT move host cursor on ACTION_DOWN!
                // If a 2nd/3rd/4th finger lands next (pinch, 2-finger right-click, 3-finger HUD),
                // the host cursor stays strictly stationary at its existing location.
                if (cfg.oneFingerScroll) {
                    handler.postDelayed(holdDragRunnable, HOLD_DRAG_MS)
                } else if (cfg.longPressRightClick) {
                    handler.postDelayed(holdRightClickRunnable, HOLD_RIGHT_CLICK_MS)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                stopFling()
                cancelDirectTimers()
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                directState = DirectGesture.MULTI_FINGER
                handleMultiPointerDown(ev)
            }

            MotionEvent.ACTION_MOVE -> {
                when (directState) {
                    DirectGesture.MULTI_FINGER -> {
                        handleMultiMove(ev)
                    }

                    DirectGesture.PENDING -> {
                        val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
                        if (dist > MOVE_SLOP_PX) {
                            moved = true
                            cancelDirectTimers()
                            if (cfg.oneFingerScroll) {
                                // Move pointer to finger spot once so scrolling targets the window under the finger
                                mapToNormalized(downX, downY)?.let { (nx, ny) ->
                                    ArdCore.nativePointerAbs(nx, ny)
                                }
                                directState = DirectGesture.SCROLL_1F
                                val dx = ev.x - lastX
                                val dy = ev.y - lastY
                                val (sx, sy) = emitConfiguredScroll(dx, dy, SCROLL_GAIN_1F)
                                velScrollX = sx
                                velScrollY = sy
                            } else {
                                // 1-finger scroll disabled -> immediate drag / text selection
                                directState = DirectGesture.DRAG_ACTIVE
                                mapToNormalized(downX, downY)?.let { (nx, ny) ->
                                    ArdCore.nativePointerAbs(nx, ny)
                                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                                    leftButtonDown = true
                                }
                                mapToNormalized(ev.x, ev.y)?.let { (nx, ny) ->
                                    ArdCore.nativePointerAbs(nx, ny)
                                }
                            }
                            lastX = ev.x
                            lastY = ev.y
                            lastMoveTimeMs = System.currentTimeMillis()
                        }
                    }

                    DirectGesture.SCROLL_1F -> {
                        val dx = ev.x - lastX
                        val dy = ev.y - lastY
                        if (hypot(dx.toDouble(), dy.toDouble()) > 1.5) {
                            val (sx, sy) = emitConfiguredScroll(dx, dy, SCROLL_GAIN_1F)
                            velScrollX = velScrollX * 0.55f + sx * 0.45f
                            velScrollY = velScrollY * 0.55f + sy * 0.45f
                            lastX = ev.x
                            lastY = ev.y
                            lastMoveTimeMs = System.currentTimeMillis()
                        }
                    }

                    DirectGesture.DRAG_READY -> {
                        val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
                        if (dist > DRAG_START_SLOP_PX) {
                            moved = true
                            cancelDirectTimers()
                            directState = DirectGesture.DRAG_ACTIVE
                            mapToNormalized(downX, downY)?.let { (nx, ny) ->
                                ArdCore.nativePointerAbs(nx, ny)
                                ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                                leftButtonDown = true
                            }
                            mapToNormalized(ev.x, ev.y)?.let { (nx, ny) ->
                                ArdCore.nativePointerAbs(nx, ny)
                            }
                            lastX = ev.x
                            lastY = ev.y
                        }
                    }

                    DirectGesture.DRAG_ACTIVE -> {
                        mapToNormalized(ev.x, ev.y)?.let { (nx, ny) ->
                            ArdCore.nativePointerAbs(nx, ny)
                        }
                        lastX = ev.x
                        lastY = ev.y
                    }

                    DirectGesture.RIGHT_CLICK_DONE, DirectGesture.IDLE -> Unit
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (directState == DirectGesture.MULTI_FINGER) {
                    handleMultiPointerUp(ev, isDirectMode = true)
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelDirectTimers()
                when (directState) {
                    DirectGesture.PENDING, DirectGesture.DRAG_READY -> {
                        // Quick tap or short tap without drag -> crisp Left Click at finger position
                        mapToNormalized(downX, downY)?.let { (nx, ny) ->
                            ArdCore.nativePointerAbs(nx, ny)
                            ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                            ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                        }
                    }
                    DirectGesture.SCROLL_1F -> {
                        val sinceMove = System.currentTimeMillis() - lastMoveTimeMs
                        if (sinceMove < 70L && hypot(velScrollX.toDouble(), velScrollY.toDouble()) > 1.6) {
                            velScrollX = velScrollX.coerceIn(-22f, 22f)
                            velScrollY = velScrollY.coerceIn(-22f, 22f)
                            handler.postDelayed(flingRunnable, FLING_INTERVAL_MS)
                        } else {
                            velScrollX = 0f
                            velScrollY = 0f
                        }
                    }
                    DirectGesture.DRAG_ACTIVE -> {
                        if (leftButtonDown) {
                            ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                            leftButtonDown = false
                        }
                    }
                    else -> {
                        if (leftButtonDown) {
                            ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                            leftButtonDown = false
                        }
                    }
                }
                directState = DirectGesture.IDLE
                resetMultiState()
            }

            MotionEvent.ACTION_CANCEL -> {
                stopFling()
                cancelDirectTimers()
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                directState = DirectGesture.IDLE
                resetMultiState()
            }
        }
        return true
    }

    private fun handleTrackpad(ev: MotionEvent): Boolean {
        val gain = 1.35f
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelTrackpadTimers()
                resetMultiState()
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                downTime = System.currentTimeMillis()
                moved = false
                maxFingerCount = 1
                trackpadMultiActive = false
                trackpadDragReady = false
                trackpadRightClicked = false
                handler.postDelayed(trackpadHoldDragRunnable, HOLD_DRAG_MS)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelTrackpadTimers()
                trackpadDragReady = false
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                trackpadMultiActive = true
                handleMultiPointerDown(ev)
            }

            MotionEvent.ACTION_MOVE -> {
                if (trackpadRightClicked) return true
                if (trackpadMultiActive) {
                    handleMultiMove(ev)
                } else {
                    val totalDist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
                    if (!moved) {
                        if (totalDist <= TRACKPAD_MOVE_SLOP_PX) return true
                        moved = true
                        cancelTrackpadTimers()
                        if (trackpadDragReady && !leftButtonDown) {
                            trackpadDragReady = false
                            ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                            leftButtonDown = true
                        }
                        lastX = ev.x
                        lastY = ev.y
                        return true
                    }
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    if (dx != 0f || dy != 0f) {
                        ArdCore.nativePointerRel(dx * gain, dy * gain)
                    }
                    lastX = ev.x
                    lastY = ev.y
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (trackpadMultiActive) {
                    handleMultiPointerUp(ev, isDirectMode = false)
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelTrackpadTimers()
                trackpadDragReady = false
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                } else if (!trackpadMultiActive && !trackpadRightClicked && !moved &&
                    (System.currentTimeMillis() - downTime) < 600
                ) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                }
                trackpadMultiActive = false
                resetMultiState()
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelTrackpadTimers()
                trackpadDragReady = false
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                trackpadMultiActive = false
                resetMultiState()
            }
        }
        return true
    }
}

object KeyMapper {
    private const val KEY_LEFTSHIFT = 42

    fun androidKeyCodeToEvdev(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_ESCAPE -> 1
        KeyEvent.KEYCODE_1 -> 2
        KeyEvent.KEYCODE_2 -> 3
        KeyEvent.KEYCODE_3 -> 4
        KeyEvent.KEYCODE_4 -> 5
        KeyEvent.KEYCODE_5 -> 6
        KeyEvent.KEYCODE_6 -> 7
        KeyEvent.KEYCODE_7 -> 8
        KeyEvent.KEYCODE_8 -> 9
        KeyEvent.KEYCODE_9 -> 10
        KeyEvent.KEYCODE_0 -> 11
        KeyEvent.KEYCODE_MINUS -> 12
        KeyEvent.KEYCODE_EQUALS -> 13
        KeyEvent.KEYCODE_DEL -> 14
        KeyEvent.KEYCODE_TAB -> 15
        KeyEvent.KEYCODE_Q -> 16
        KeyEvent.KEYCODE_W -> 17
        KeyEvent.KEYCODE_E -> 18
        KeyEvent.KEYCODE_R -> 19
        KeyEvent.KEYCODE_T -> 20
        KeyEvent.KEYCODE_Y -> 21
        KeyEvent.KEYCODE_U -> 22
        KeyEvent.KEYCODE_I -> 23
        KeyEvent.KEYCODE_O -> 24
        KeyEvent.KEYCODE_P -> 25
        KeyEvent.KEYCODE_LEFT_BRACKET -> 26
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 27
        KeyEvent.KEYCODE_ENTER -> 28
        KeyEvent.KEYCODE_CTRL_LEFT -> 29
        KeyEvent.KEYCODE_A -> 30
        KeyEvent.KEYCODE_S -> 31
        KeyEvent.KEYCODE_D -> 32
        KeyEvent.KEYCODE_F -> 33
        KeyEvent.KEYCODE_G -> 34
        KeyEvent.KEYCODE_H -> 35
        KeyEvent.KEYCODE_J -> 36
        KeyEvent.KEYCODE_K -> 37
        KeyEvent.KEYCODE_L -> 38
        KeyEvent.KEYCODE_SEMICOLON -> 39
        KeyEvent.KEYCODE_APOSTROPHE -> 40
        KeyEvent.KEYCODE_GRAVE -> 41
        KeyEvent.KEYCODE_SHIFT_LEFT -> 42
        KeyEvent.KEYCODE_BACKSLASH -> 43
        KeyEvent.KEYCODE_Z -> 44
        KeyEvent.KEYCODE_X -> 45
        KeyEvent.KEYCODE_C -> 46
        KeyEvent.KEYCODE_V -> 47
        KeyEvent.KEYCODE_B -> 48
        KeyEvent.KEYCODE_N -> 49
        KeyEvent.KEYCODE_M -> 50
        KeyEvent.KEYCODE_COMMA -> 51
        KeyEvent.KEYCODE_PERIOD -> 52
        KeyEvent.KEYCODE_SLASH -> 53
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 54
        KeyEvent.KEYCODE_ALT_LEFT -> 56
        KeyEvent.KEYCODE_SPACE -> 57
        KeyEvent.KEYCODE_CAPS_LOCK -> 58
        KeyEvent.KEYCODE_F1 -> 59
        KeyEvent.KEYCODE_F2 -> 60
        KeyEvent.KEYCODE_F3 -> 61
        KeyEvent.KEYCODE_F4 -> 62
        KeyEvent.KEYCODE_F5 -> 63
        KeyEvent.KEYCODE_F6 -> 64
        KeyEvent.KEYCODE_F7 -> 65
        KeyEvent.KEYCODE_F8 -> 66
        KeyEvent.KEYCODE_F9 -> 67
        KeyEvent.KEYCODE_F10 -> 68
        KeyEvent.KEYCODE_F11 -> 87
        KeyEvent.KEYCODE_F12 -> 88
        KeyEvent.KEYCODE_CTRL_RIGHT -> 97
        KeyEvent.KEYCODE_ALT_RIGHT -> 100
        KeyEvent.KEYCODE_MOVE_HOME -> 102
        KeyEvent.KEYCODE_DPAD_UP -> 103
        KeyEvent.KEYCODE_PAGE_UP -> 104
        KeyEvent.KEYCODE_DPAD_LEFT -> 105
        KeyEvent.KEYCODE_DPAD_RIGHT -> 106
        KeyEvent.KEYCODE_MOVE_END -> 107
        KeyEvent.KEYCODE_DPAD_DOWN -> 108
        KeyEvent.KEYCODE_PAGE_DOWN -> 109
        KeyEvent.KEYCODE_FORWARD_DEL -> 111
        KeyEvent.KEYCODE_META_LEFT -> 125
        KeyEvent.KEYCODE_META_RIGHT -> 126
        else -> null
    }

    /** Type an ASCII character coming from the Android soft keyboard IME */
    fun sendAsciiChar(ch: Char) {
        val (code, shift) = when (ch) {
            in 'a'..'z' -> (charToEvdev(ch) to false)
            in 'A'..'Z' -> (charToEvdev(ch.lowercaseChar()) to true)
            in '0'..'9' -> (charToEvdev(ch) to false)
            ' ' -> 57 to false
            '\n' -> 28 to false
            '\t' -> 15 to false
            '-' -> 12 to false
            '_' -> 12 to true
            '=' -> 13 to false
            '+' -> 13 to true
            '[' -> 26 to false
            '{' -> 26 to true
            ']' -> 27 to false
            '}' -> 27 to true
            ';' -> 39 to false
            ':' -> 39 to true
            '\'' -> 40 to false
            '"' -> 40 to true
            '`' -> 41 to false
            '~' -> 41 to true
            '\\' -> 43 to false
            '|' -> 43 to true
            ',' -> 51 to false
            '<' -> 51 to true
            '.' -> 52 to false
            '>' -> 52 to true
            '/' -> 53 to false
            '?' -> 53 to true
            '!' -> 2 to true
            '@' -> 3 to true
            '#' -> 4 to true
            '$' -> 5 to true
            '%' -> 6 to true
            '^' -> 7 to true
            '&' -> 8 to true
            '*' -> 9 to true
            '(' -> 10 to true
            ')' -> 11 to true
            else -> return
        }
        if (code == null) return
        if (shift) ArdCore.nativeKeyEvent(KEY_LEFTSHIFT, true)
        ArdCore.nativeKeyEvent(code, true)
        ArdCore.nativeKeyEvent(code, false)
        if (shift) ArdCore.nativeKeyEvent(KEY_LEFTSHIFT, false)
    }

    private fun charToEvdev(c: Char): Int? = when (c) {
        '1' -> 2; '2' -> 3; '3' -> 4; '4' -> 5; '5' -> 6
        '6' -> 7; '7' -> 8; '8' -> 9; '9' -> 10; '0' -> 11
        'q' -> 16; 'w' -> 17; 'e' -> 18; 'r' -> 19; 't' -> 20
        'y' -> 21; 'u' -> 22; 'i' -> 23; 'o' -> 24; 'p' -> 25
        'a' -> 30; 's' -> 31; 'd' -> 32; 'f' -> 33; 'g' -> 34
        'h' -> 35; 'j' -> 36; 'k' -> 37; 'l' -> 38
        'z' -> 44; 'x' -> 45; 'c' -> 46; 'v' -> 47; 'b' -> 48
        'n' -> 49; 'm' -> 50
        else -> null
    }
}

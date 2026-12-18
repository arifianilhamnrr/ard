package com.ard.client

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import kotlin.math.hypot

object LinuxButtons {
    const val BTN_LEFT = 272
    const val BTN_RIGHT = 273
    const val BTN_MIDDLE = 274
}

class TouchInputHandler(
    private val getTouchMode: () -> String,
    private val mapToNormalized: (Float, Float) -> Pair<Float, Float>?,
    private val onDragArmed: () -> Unit = {},
    private val onRightClickHaptic: () -> Unit = {},
    private val onToggleHud: () -> Unit = {},
) {
    private enum class DirectGesture {
        IDLE,
        PENDING,          // 0..260ms: deciding between tap / 1-finger scroll / hold
        SCROLL_1F,        // Immediate 1-finger swipe -> natural scroll (+ momentum fling)
        DRAG_READY,       // 260..650ms held still: move now -> drag; keep holding -> right click
        DRAG_ACTIVE,      // Left button held while moving (text select / window drag)
        RIGHT_CLICK_DONE, // Held >= 650ms still -> right click emitted
        TWO_FINGER,       // 2-finger scroll or 2-finger tap (right click)
        THREE_FINGER,     // 3-finger tap -> toggle/show FPS HUD bar
    }

    companion object {
        private const val HOLD_DRAG_MS = 260L
        private const val HOLD_RIGHT_CLICK_MS = 650L
        private const val MOVE_SLOP_PX = 14.0
        private const val DRAG_START_SLOP_PX = 10.0
        private const val SCROLL_GAIN_1F = 0.28f
        private const val SCROLL_GAIN_2F = 0.28f
        private const val FLING_DECAY = 0.89f
        private const val FLING_INTERVAL_MS = 16L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var downTime = 0L
    private var moved = false
    private var directState = DirectGesture.IDLE
    private var twoFingerActive = false
    private var twoFingerMoved = false
    private var threeFingerActive = false
    private var trackpadDragReady = false
    private var trackpadRightClicked = false
    private var lastScrollY = 0f
    private var lastScrollX = 0f
    private var leftButtonDown = false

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
        if (directState == DirectGesture.PENDING && !moved && getTouchMode() == "direct") {
            directState = DirectGesture.DRAG_READY
            onDragArmed()
            // If finger keeps staying still another ~390ms (650ms total), fire Right Click!
            handler.postDelayed(holdRightClickRunnable, HOLD_RIGHT_CLICK_MS - HOLD_DRAG_MS)
        }
    }

    private val holdRightClickRunnable = Runnable {
        if (directState == DirectGesture.DRAG_READY && !moved && getTouchMode() == "direct") {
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
        if (!moved && !twoFingerActive && !threeFingerActive && !leftButtonDown && getTouchMode() == "trackpad") {
            trackpadDragReady = true
            onDragArmed()
            handler.postDelayed(trackpadRightClickRunnable, HOLD_RIGHT_CLICK_MS - HOLD_DRAG_MS)
        }
    }

    private val trackpadRightClickRunnable = Runnable {
        if (trackpadDragReady && !moved && !twoFingerActive && !threeFingerActive && getTouchMode() == "trackpad") {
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

    private fun handleDirectTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                cancelDirectTimers()
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                downTime = System.currentTimeMillis()
                lastMoveTimeMs = downTime
                moved = false
                twoFingerMoved = false
                directState = DirectGesture.PENDING

                // Position cursor immediately without pressing BTN_LEFT yet:
                // - Fast swipe (<260ms)       -> 1-finger scroll + fling
                // - Quick tap                 -> Left Click
                // - Hold 260ms + move         -> Drag / text selection (BTN_LEFT held)
                // - Hold 650ms without moving -> Right Click!
                mapToNormalized(ev.x, ev.y)?.let { (nx, ny) ->
                    ArdCore.nativePointerAbs(nx, ny)
                }
                handler.postDelayed(holdDragRunnable, HOLD_DRAG_MS)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                stopFling()
                cancelDirectTimers()
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                if (ev.pointerCount == 3) {
                    directState = DirectGesture.THREE_FINGER
                } else if (ev.pointerCount == 2 && directState != DirectGesture.THREE_FINGER) {
                    directState = DirectGesture.TWO_FINGER
                    twoFingerMoved = false
                    lastScrollX = (ev.getX(0) + ev.getX(1)) * 0.5f
                    lastScrollY = (ev.getY(0) + ev.getY(1)) * 0.5f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                when (directState) {
                    DirectGesture.TWO_FINGER -> {
                        if (ev.pointerCount >= 2) {
                            val cx = (ev.getX(0) + ev.getX(1)) * 0.5f
                            val cy = (ev.getY(0) + ev.getY(1)) * 0.5f
                            val dx = cx - lastScrollX
                            val dy = cy - lastScrollY
                            if (hypot(dx.toDouble(), dy.toDouble()) > 3.0) {
                                twoFingerMoved = true
                                ArdCore.nativePointerScroll(-dx * SCROLL_GAIN_2F, -dy * SCROLL_GAIN_2F)
                                lastScrollX = cx
                                lastScrollY = cy
                            }
                        }
                    }

                    DirectGesture.PENDING -> {
                        val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
                        if (dist > MOVE_SLOP_PX) {
                            // Finger moved before hold timer -> enter 1-finger natural scroll!
                            moved = true
                            cancelDirectTimers()
                            directState = DirectGesture.SCROLL_1F
                            val dx = ev.x - lastX
                            val dy = ev.y - lastY
                            val sx = -dx * SCROLL_GAIN_1F
                            val sy = -dy * SCROLL_GAIN_1F
                            ArdCore.nativePointerScroll(sx, sy)
                            velScrollX = sx
                            velScrollY = sy
                            lastX = ev.x
                            lastY = ev.y
                            lastMoveTimeMs = System.currentTimeMillis()
                        }
                    }

                    DirectGesture.SCROLL_1F -> {
                        val dx = ev.x - lastX
                        val dy = ev.y - lastY
                        if (hypot(dx.toDouble(), dy.toDouble()) > 1.5) {
                            val sx = -dx * SCROLL_GAIN_1F
                            val sy = -dy * SCROLL_GAIN_1F
                            ArdCore.nativePointerScroll(sx, sy)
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
                            // User held >= 260ms and started sliding -> activate Drag / text selection!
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

                    DirectGesture.RIGHT_CLICK_DONE, DirectGesture.THREE_FINGER, DirectGesture.IDLE -> Unit
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (directState == DirectGesture.THREE_FINGER && ev.pointerCount == 3) {
                    onToggleHud()
                } else if (directState == DirectGesture.TWO_FINGER && ev.pointerCount == 2 && !twoFingerMoved) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, true)
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, false)
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelDirectTimers()
                when (directState) {
                    DirectGesture.PENDING, DirectGesture.DRAG_READY -> {
                        // Quick tap or short tap without drag -> crisp Left Click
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
            }

            MotionEvent.ACTION_CANCEL -> {
                stopFling()
                cancelDirectTimers()
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                directState = DirectGesture.IDLE
            }
        }
        return true
    }

    private fun cancelTrackpadTimers() {
        handler.removeCallbacks(trackpadHoldDragRunnable)
        handler.removeCallbacks(trackpadRightClickRunnable)
    }

    private fun handleTrackpad(ev: MotionEvent): Boolean {
        val gain = 1.35f
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelTrackpadTimers()
                downX = ev.x
                downY = ev.y
                lastX = ev.x
                lastY = ev.y
                downTime = System.currentTimeMillis()
                moved = false
                twoFingerActive = false
                twoFingerMoved = false
                threeFingerActive = false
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
                if (ev.pointerCount == 3) {
                    threeFingerActive = true
                    twoFingerActive = false
                } else if (ev.pointerCount == 2 && !threeFingerActive) {
                    twoFingerActive = true
                    twoFingerMoved = false
                    lastScrollX = (ev.getX(0) + ev.getX(1)) * 0.5f
                    lastScrollY = (ev.getY(0) + ev.getY(1)) * 0.5f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (threeFingerActive || trackpadRightClicked) return true
                if (twoFingerActive && ev.pointerCount >= 2) {
                    val cx = (ev.getX(0) + ev.getX(1)) * 0.5f
                    val cy = (ev.getY(0) + ev.getY(1)) * 0.5f
                    val dx = cx - lastScrollX
                    val dy = cy - lastScrollY
                    if (hypot(dx.toDouble(), dy.toDouble()) > 3.0) {
                        twoFingerMoved = true
                        ArdCore.nativePointerScroll(-dx * 0.3f, -dy * 0.3f)
                        lastScrollX = cx
                        lastScrollY = cy
                    }
                } else if (!twoFingerActive) {
                    val dx = ev.x - lastX
                    val dy = ev.y - lastY
                    if (hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble()) > 10.0) {
                        moved = true
                        cancelTrackpadTimers()
                        if (trackpadDragReady && !leftButtonDown) {
                            trackpadDragReady = false
                            ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                            leftButtonDown = true
                        }
                    }
                    if (dx != 0f || dy != 0f) {
                        ArdCore.nativePointerRel(dx * gain, dy * gain)
                    }
                    lastX = ev.x
                    lastY = ev.y
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (threeFingerActive && ev.pointerCount == 3) {
                    onToggleHud()
                } else if (twoFingerActive && ev.pointerCount == 2 && !twoFingerMoved) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, true)
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_RIGHT, false)
                }
            }

            MotionEvent.ACTION_UP -> {
                cancelTrackpadTimers()
                trackpadDragReady = false
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                } else if (!twoFingerActive && !threeFingerActive && !trackpadRightClicked && !moved &&
                    (System.currentTimeMillis() - downTime) < 600
                ) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, true)
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                }
                twoFingerActive = false
                threeFingerActive = false
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelTrackpadTimers()
                trackpadDragReady = false
                if (leftButtonDown) {
                    ArdCore.nativePointerBtn(LinuxButtons.BTN_LEFT, false)
                    leftButtonDown = false
                }
                twoFingerActive = false
                threeFingerActive = false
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

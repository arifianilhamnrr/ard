package com.ard.client.gesture

import kotlin.math.abs
import kotlin.math.hypot

enum class MouseButton { LEFT, MIDDLE, RIGHT }

enum class Haptic { DRAG_ARMED, LONG_PRESS }

enum class LocalAction { TOGGLE_HUD, TOGGLE_KEYBOARD, TOGGLE_TOUCH_MODE, RESET_ZOOM }

/** A finger position in view pixels. */
data class Touch(val x: Float, val y: Float)

/** Everything a gesture can cause. Positions are view pixels; the implementation maps them. */
interface GestureOutput {
    fun pointerAt(x: Float, y: Float)
    fun pointerMove(dx: Float, dy: Float)

    /** [dragStart] marks a press that begins a drag, so the host should not count it as a double click. */
    fun button(button: MouseButton, down: Boolean, dragStart: Boolean = false)
    fun scroll(dx: Float, dy: Float)
    fun key(code: Int, down: Boolean)

    fun zoomView(scale: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float)
    fun isViewZoomed(): Boolean

    fun local(action: LocalAction)
    fun haptic(kind: Haptic)
}

interface GestureClock {
    fun now(): Long
    fun postDelayed(task: Runnable, delayMs: Long)
    fun cancel(task: Runnable)
}

/**
 * Turns touches into remote input according to [GestureSettings].
 *
 * Feed it in the order Android delivers them: [down] for the first finger, [pointerDown] for every
 * extra finger, [move], [pointerUp] while the lifted finger is still in the list, then [up] for the last.
 */
class GestureEngine(
    private val settings: () -> GestureSettings,
    private val isTrackpad: () -> Boolean,
    private val out: GestureOutput,
    private val clock: GestureClock,
) {
    private enum class State {
        IDLE,
        PENDING,        // one finger down, not yet moved
        SECOND_PENDING, // second touch of a double tap, not yet moved
        DRAGGING,       // a one-finger continuous action is running
        CONSUMED,       // long press fired; ignore until the finger lifts
        MULTI,
    }

    private enum class TwoFingerMode { UNDECIDED, PINCH, DRAG }

    private data class Tap(val x: Float, val y: Float, val time: Long, val deferred: Boolean)

    private var state = State.IDLE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var holdArmed = false

    private var lastTap: Tap? = null

    // The continuous action currently running, and the mouse button it holds.
    private var dragAction = ActionType.NONE
    private var heldButton: MouseButton? = null

    private var fingerCount = 0
    private var multiStart = 0L
    private var multiFired = false
    private var twoMode = TwoFingerMode.UNDECIDED
    private var downCx = 0f
    private var downCy = 0f
    private var lastCx = 0f
    private var lastCy = 0f
    private var downSpan = 0f
    private var lastSpan = 0f
    private var hostZoomAccum = 0f

    private var flingX = 0f
    private var flingY = 0f
    private var lastScrollTime = 0L

    private val armDragTask = Runnable {
        when (state) {
            State.PENDING -> {
                val s = settings()
                if (s.binding(Gesture.HOLD_DRAG_1).type != ActionType.NONE) {
                    holdArmed = true
                    out.haptic(Haptic.DRAG_ARMED)
                }
            }
            // Tap, then keep holding: press the button now so the user feels the drag start.
            State.SECOND_PENDING -> {
                val action = doubleDragAction()
                if (buttonFor(action) != null) {
                    flushDeferredTap()
                    state = State.DRAGGING
                    startDrag(action, downX, downY, lastX, lastY)
                    out.haptic(Haptic.DRAG_ARMED)
                }
            }
            else -> Unit
        }
    }

    private val longPressTask = Runnable {
        if (state != State.PENDING) return@Runnable
        val binding = settings().binding(Gesture.LONG_PRESS_1)
        if (binding.type == ActionType.NONE) return@Runnable
        state = State.CONSUMED
        out.haptic(Haptic.LONG_PRESS)
        perform(binding, downX, downY, movePointer = !isTrackpad())
    }

    private val deferredTapTask = Runnable {
        val tap = lastTap ?: return@Runnable
        lastTap = null
        if (tap.deferred) {
            perform(settings().binding(Gesture.TAP_1), tap.x, tap.y, movePointer = !isTrackpad())
        }
    }

    private val flingTask = object : Runnable {
        override fun run() {
            if (hypot(flingX.toDouble(), flingY.toDouble()) < 0.35) {
                flingX = 0f
                flingY = 0f
                return
            }
            out.scroll(flingX, flingY)
            flingX *= FLING_DECAY
            flingY *= FLING_DECAY
            clock.postDelayed(this, FLING_INTERVAL_MS)
        }
    }

    // ---------------------------------------------------------------- input

    fun down(touch: Touch) {
        resetTouchState()
        stopFling()
        downX = touch.x
        downY = touch.y
        lastX = touch.x
        lastY = touch.y
        fingerCount = 1

        val s = settings()
        val tap = lastTap
        if (tap != null) {
            clock.cancel(deferredTapTask)
            val inTime = clock.now() - tap.time <= s.doubleTapMs
            val near = hypot((touch.x - tap.x).toDouble(), (touch.y - tap.y).toDouble()) <= DOUBLE_TAP_RADIUS_PX
            val usesSecondTap = s.binding(Gesture.DOUBLE_TAP_1).type != ActionType.NONE ||
                s.binding(Gesture.DOUBLE_TAP_DRAG_1).type != ActionType.NONE
            if (inTime && near && usesSecondTap) {
                state = State.SECOND_PENDING
                clock.postDelayed(armDragTask, s.holdDragMs.toLong())
                return
            }
            flushDeferredTap()
        }

        state = State.PENDING
        clock.postDelayed(armDragTask, s.holdDragMs.toLong())
        clock.postDelayed(longPressTask, s.longPressMs.toLong())
    }

    fun pointerDown(touches: List<Touch>) {
        clock.cancel(armDragTask)
        clock.cancel(longPressTask)
        stopFling()
        flushDeferredTap()
        if (state != State.MULTI) {
            endDrag(fling = false)
            state = State.MULTI
            multiStart = clock.now()
            multiFired = false
            twoMode = TwoFingerMode.UNDECIDED
        }
        if (touches.size > fingerCount) {
            fingerCount = touches.size
            // Another finger joined: whatever the smaller group was doing is over.
            endDrag(fling = false)
        }
        // Also re-anchor when a lifted finger comes back, or the next move would jump.
        if (touches.size == fingerCount) {
            anchor(touches)
            twoMode = TwoFingerMode.UNDECIDED
        }
    }

    fun move(touches: List<Touch>) {
        if (touches.isEmpty()) return
        val x = touches[0].x
        val y = touches[0].y
        when (state) {
            State.PENDING, State.SECOND_PENDING -> {
                val slop = if (isTrackpad()) TRACKPAD_SLOP_PX else MOVE_SLOP_PX
                if (hypot((x - downX).toDouble(), (y - downY).toDouble()) <= slop) {
                    lastX = x
                    lastY = y
                    return
                }
                clock.cancel(armDragTask)
                clock.cancel(longPressTask)
                val action = when {
                    state == State.SECOND_PENDING -> {
                        flushDeferredTap()
                        doubleDragAction()
                    }
                    holdArmed -> settings().binding(Gesture.HOLD_DRAG_1).type
                    else -> oneFingerDragAction()
                }
                state = State.DRAGGING
                startDrag(action, downX, downY, x, y)
                lastX = x
                lastY = y
            }
            State.DRAGGING -> {
                updateDrag(x, y, x - lastX, y - lastY, speed = 1f)
                lastX = x
                lastY = y
            }
            State.MULTI -> multiMove(touches)
            State.CONSUMED, State.IDLE -> Unit
        }
    }

    /** [touches] still includes the finger that is lifting. */
    fun pointerUp(touches: List<Touch>) {
        if (state != State.MULTI) return
        endDrag(fling = false)
        if (multiFired || touches.size != fingerCount) return
        if (clock.now() - multiStart > MULTI_TAP_MAX_MS) return
        val gesture = when {
            fingerCount == 2 -> if (twoMode == TwoFingerMode.UNDECIDED) Gesture.TAP_2 else return
            fingerCount == 3 -> Gesture.TAP_3
            else -> Gesture.TAP_4
        }
        multiFired = true
        val s = settings()
        val movePointer = gesture == Gesture.TAP_2 && s.twoFingerTapMovesCursor && !isTrackpad()
        perform(s.binding(gesture), downCx, downCy, movePointer)
    }

    fun up() {
        clock.cancel(armDragTask)
        clock.cancel(longPressTask)
        when (state) {
            State.PENDING -> tap()
            State.SECOND_PENDING -> doubleTap()
            State.DRAGGING -> endDrag(fling = true)
            State.MULTI -> endDrag(fling = false)
            State.CONSUMED, State.IDLE -> Unit
        }
        state = State.IDLE
    }

    fun cancel() {
        clock.cancel(armDragTask)
        clock.cancel(longPressTask)
        clock.cancel(deferredTapTask)
        lastTap = null
        stopFling()
        endDrag(fling = false)
        state = State.IDLE
    }

    // ---------------------------------------------------------------- taps

    private fun tap() {
        val s = settings()
        val single = s.binding(Gesture.TAP_1)
        val double = s.binding(Gesture.DOUBLE_TAP_1)
        // A second click right after the first *is* a double click, so no need to wait in that case.
        val immediate = double.type == ActionType.NONE ||
            (double.type == ActionType.DOUBLE_CLICK && single.type == ActionType.LEFT_CLICK)
        if (immediate) {
            perform(single, downX, downY, movePointer = !isTrackpad())
            lastTap = Tap(downX, downY, clock.now(), deferred = false)
        } else {
            lastTap = Tap(downX, downY, clock.now(), deferred = true)
            clock.postDelayed(deferredTapTask, s.doubleTapMs.toLong())
        }
    }

    private fun doubleTap() {
        val tap = lastTap ?: return
        lastTap = null
        val s = settings()
        val double = s.binding(Gesture.DOUBLE_TAP_1)
        val movePointer = !isTrackpad()
        // Always aim at the first tap: hosts only pair clicks that land on the same spot.
        when {
            tap.deferred && double.type != ActionType.NONE -> perform(double, tap.x, tap.y, movePointer)
            tap.deferred -> {
                perform(s.binding(Gesture.TAP_1), tap.x, tap.y, movePointer)
                perform(s.binding(Gesture.TAP_1), tap.x, tap.y, movePointer)
            }
            double.type == ActionType.DOUBLE_CLICK -> {
                if (movePointer) out.pointerAt(tap.x, tap.y)
                click(MouseButton.LEFT)
            }
            else -> perform(s.binding(Gesture.TAP_1), tap.x, tap.y, movePointer)
        }
    }

    private fun flushDeferredTap() {
        clock.cancel(deferredTapTask)
        val tap = lastTap ?: return
        lastTap = null
        if (tap.deferred) {
            perform(settings().binding(Gesture.TAP_1), tap.x, tap.y, movePointer = !isTrackpad())
        }
    }

    private fun perform(binding: Binding, x: Float, y: Float, movePointer: Boolean) {
        fun aim() {
            if (movePointer) out.pointerAt(x, y)
        }
        when (binding.type) {
            ActionType.LEFT_CLICK -> {
                aim()
                click(MouseButton.LEFT)
            }
            ActionType.DOUBLE_CLICK -> {
                aim()
                click(MouseButton.LEFT)
                click(MouseButton.LEFT)
            }
            ActionType.RIGHT_CLICK -> {
                aim()
                click(MouseButton.RIGHT)
            }
            ActionType.MIDDLE_CLICK -> {
                aim()
                click(MouseButton.MIDDLE)
            }
            ActionType.SHORTCUT -> binding.shortcut?.let(::sendShortcut)
            ActionType.TOGGLE_HUD -> out.local(LocalAction.TOGGLE_HUD)
            ActionType.TOGGLE_KEYBOARD -> out.local(LocalAction.TOGGLE_KEYBOARD)
            ActionType.TOGGLE_TOUCH_MODE -> out.local(LocalAction.TOGGLE_TOUCH_MODE)
            ActionType.RESET_ZOOM -> out.local(LocalAction.RESET_ZOOM)
            else -> Unit
        }
    }

    private fun click(button: MouseButton) {
        out.button(button, true)
        out.button(button, false)
    }

    private fun sendShortcut(shortcut: Shortcut) {
        val mods = shortcut.modifierKeys()
        mods.forEach { out.key(it, true) }
        out.key(shortcut.key, true)
        out.key(shortcut.key, false)
        mods.asReversed().forEach { out.key(it, false) }
    }

    // ---------------------------------------------------------------- continuous actions

    private fun oneFingerDragAction(): ActionType =
        if (isTrackpad()) ActionType.MOVE_CURSOR else settings().binding(Gesture.DRAG_1).type

    private fun doubleDragAction(): ActionType {
        val bound = settings().binding(Gesture.DOUBLE_TAP_DRAG_1).type
        return if (bound == ActionType.NONE) oneFingerDragAction() else bound
    }

    private fun buttonFor(action: ActionType): MouseButton? = when (action) {
        ActionType.DRAG_LEFT -> MouseButton.LEFT
        ActionType.DRAG_RIGHT -> MouseButton.RIGHT
        ActionType.DRAG_MIDDLE -> MouseButton.MIDDLE
        else -> null
    }

    private fun startDrag(action: ActionType, fromX: Float, fromY: Float, x: Float, y: Float, speed: Float = 1f) {
        dragAction = action
        flingX = 0f
        flingY = 0f
        val trackpad = isTrackpad()
        val button = buttonFor(action)
        when {
            button != null -> {
                if (!trackpad) out.pointerAt(fromX, fromY)
                out.button(button, true, dragStart = true)
                heldButton = button
                if (!trackpad) out.pointerAt(x, y)
            }
            action == ActionType.SCROLL || action == ActionType.PAN_OR_SCROLL -> {
                // Scrolling acts on whatever window is under the pointer, so put it under the finger.
                if (!trackpad && !(action == ActionType.PAN_OR_SCROLL && out.isViewZoomed())) {
                    out.pointerAt(fromX, fromY)
                }
                updateDrag(x, y, x - fromX, y - fromY, speed)
            }
            action == ActionType.MOVE_CURSOR -> if (!trackpad) out.pointerAt(x, y)
            else -> updateDrag(x, y, x - fromX, y - fromY, speed)
        }
    }

    private fun updateDrag(x: Float, y: Float, dx: Float, dy: Float, speed: Float) {
        if (dx == 0f && dy == 0f) return
        val trackpad = isTrackpad()
        when (dragAction) {
            ActionType.DRAG_LEFT, ActionType.DRAG_RIGHT, ActionType.DRAG_MIDDLE, ActionType.MOVE_CURSOR -> {
                if (trackpad) {
                    val gain = settings().pointerSpeed
                    out.pointerMove(dx * gain, dy * gain)
                } else {
                    out.pointerAt(x, y)
                }
            }
            ActionType.SCROLL -> scrollBy(dx * speed, dy * speed)
            ActionType.PAN_OR_SCROLL ->
                if (out.isViewZoomed()) out.zoomView(1f, x, y, dx, dy) else scrollBy(dx * speed, dy * speed)
            ActionType.PAN_VIEW -> out.zoomView(1f, x, y, dx, dy)
            ActionType.HOST_ZOOM_DRAG -> hostZoom(-dy, cmdKeys = false)
            else -> Unit
        }
    }

    private fun endDrag(fling: Boolean) {
        heldButton?.let { out.button(it, false) }
        heldButton = null
        val scrolled = dragAction == ActionType.SCROLL || dragAction == ActionType.PAN_OR_SCROLL
        dragAction = ActionType.NONE
        if (fling && scrolled &&
            clock.now() - lastScrollTime < 70L &&
            hypot(flingX.toDouble(), flingY.toDouble()) > 1.6
        ) {
            flingX = flingX.coerceIn(-22f, 22f)
            flingY = flingY.coerceIn(-22f, 22f)
            clock.postDelayed(flingTask, FLING_INTERVAL_MS)
        } else {
            flingX = 0f
            flingY = 0f
        }
    }

    private fun scrollBy(dx: Float, dy: Float) {
        val s = settings()
        val gain = (if (s.naturalScroll) -1f else 1f) * SCROLL_GAIN * s.scrollSpeed
        val sx = dx * gain
        val sy = dy * gain
        out.scroll(sx, sy)
        flingX = flingX * 0.55f + sx * 0.45f
        flingY = flingY * 0.55f + sy * 0.45f
        lastScrollTime = clock.now()
    }

    private fun stopFling() {
        clock.cancel(flingTask)
        flingX = 0f
        flingY = 0f
    }

    private fun hostZoom(deltaPx: Float, cmdKeys: Boolean) {
        hostZoomAccum += deltaPx
        if (cmdKeys) {
            while (abs(hostZoomAccum) >= CMD_ZOOM_STEP_PX) {
                val zoomIn = hostZoomAccum > 0f
                hostZoomAccum += if (zoomIn) -CMD_ZOOM_STEP_PX else CMD_ZOOM_STEP_PX
                sendShortcut(Shortcut(Shortcut.MOD_META, if (zoomIn) Keys.EQUAL else Keys.MINUS))
            }
        } else if (abs(hostZoomAccum) >= CTRL_ZOOM_STEP_PX) {
            val steps = (hostZoomAccum / CTRL_ZOOM_STEP_PX).toInt()
            hostZoomAccum -= steps * CTRL_ZOOM_STEP_PX
            out.key(Keys.LEFT_CTRL, true)
            out.scroll(0f, steps * -1.25f)
            out.key(Keys.LEFT_CTRL, false)
        }
    }

    // ---------------------------------------------------------------- multi finger

    private fun anchor(touches: List<Touch>) {
        downCx = touches.map { it.x }.average().toFloat()
        downCy = touches.map { it.y }.average().toFloat()
        lastCx = downCx
        lastCy = downCy
        downSpan = span(touches)
        lastSpan = downSpan
        hostZoomAccum = 0f
    }

    private fun span(touches: List<Touch>): Float =
        if (touches.size < 2) 0f
        else hypot((touches[1].x - touches[0].x).toDouble(), (touches[1].y - touches[0].y).toDouble()).toFloat()

    private fun multiMove(touches: List<Touch>) {
        // Ignore the tail of a gesture once some fingers have lifted.
        if (touches.size < fingerCount || fingerCount < 2) return
        val cx = touches.map { it.x }.average().toFloat()
        val cy = touches.map { it.y }.average().toFloat()
        if (fingerCount == 2) twoFingerMove(touches, cx, cy) else swipeOrDrag(cx, cy)
    }

    private fun twoFingerMove(touches: List<Touch>, cx: Float, cy: Float) {
        val s = settings()
        val span = span(touches)
        val pinch = s.binding(Gesture.PINCH_2).type
        val drag = s.binding(Gesture.DRAG_2).type
        if (twoMode == TwoFingerMode.UNDECIDED) {
            val spanDelta = abs(span - downSpan)
            val moveDelta = hypot((cx - downCx).toDouble(), (cy - downCy).toDouble()).toFloat()
            twoMode = when {
                pinch != ActionType.NONE && spanDelta > PINCH_SLOP_PX && spanDelta >= moveDelta * 0.65f ->
                    TwoFingerMode.PINCH
                moveDelta > TWO_FINGER_SLOP_PX -> TwoFingerMode.DRAG
                else -> return
            }
            multiFired = true
            if (twoMode == TwoFingerMode.DRAG) startDrag(drag, downCx, downCy, lastCx, lastCy)
        }

        val dx = cx - lastCx
        val dy = cy - lastCy
        when (twoMode) {
            TwoFingerMode.PINCH -> when (pinch) {
                ActionType.ZOOM_VIEW -> {
                    val factor = if (lastSpan > 16f) (span / lastSpan).coerceIn(0.65f, 1.5f) else 1f
                    out.zoomView(factor, cx, cy, dx, dy)
                }
                ActionType.ZOOM_CTRL_SCROLL -> hostZoom(span - lastSpan, cmdKeys = false)
                ActionType.ZOOM_CMD_KEYS -> hostZoom(span - lastSpan, cmdKeys = true)
                else -> Unit
            }
            TwoFingerMode.DRAG -> {
                val pans = dragAction == ActionType.PAN_VIEW || dragAction == ActionType.PAN_OR_SCROLL
                if (pans && pinch == ActionType.ZOOM_VIEW && out.isViewZoomed() && lastSpan > 16f) {
                    // Keep zooming while panning so the two motions blend like a photo viewer.
                    out.zoomView((span / lastSpan).coerceIn(0.75f, 1.35f), cx, cy, dx, dy)
                } else {
                    updateDrag(cx, cy, dx, dy, speed = 1f)
                }
            }
            TwoFingerMode.UNDECIDED -> Unit
        }
        lastCx = cx
        lastCy = cy
        lastSpan = span
    }

    private fun swipeOrDrag(cx: Float, cy: Float) {
        val s = settings()
        val three = fingerCount == 3
        val action = s.binding(if (three) Gesture.DRAG_3 else Gesture.DRAG_4).type
        val totalX = cx - downCx
        val totalY = cy - downCy
        val distance = hypot(totalX.toDouble(), totalY.toDouble()).toFloat()

        if (action == ActionType.SWIPES) {
            if (!multiFired && distance > SWIPE_PX) {
                multiFired = true
                val horizontal = abs(totalX) >= abs(totalY)
                val gesture = when {
                    horizontal && totalX < 0f -> if (three) Gesture.SWIPE_3_LEFT else Gesture.SWIPE_4_LEFT
                    horizontal -> if (three) Gesture.SWIPE_3_RIGHT else Gesture.SWIPE_4_RIGHT
                    totalY < 0f -> if (three) Gesture.SWIPE_3_UP else Gesture.SWIPE_4_UP
                    else -> if (three) Gesture.SWIPE_3_DOWN else Gesture.SWIPE_4_DOWN
                }
                perform(s.binding(gesture), cx, cy, movePointer = false)
            } else if (distance > MULTI_SLOP_PX) {
                lastCx = cx
                lastCy = cy
            }
            return
        }

        if (distance <= MULTI_SLOP_PX && dragAction == ActionType.NONE) return
        multiFired = true
        if (dragAction == ActionType.NONE) {
            if (action == ActionType.NONE) return
            startDrag(action, downCx, downCy, cx, cy, speed = MULTI_SCROLL_BOOST)
        } else {
            updateDrag(cx, cy, cx - lastCx, cy - lastCy, speed = MULTI_SCROLL_BOOST)
        }
        lastCx = cx
        lastCy = cy
    }

    private fun resetTouchState() {
        clock.cancel(armDragTask)
        clock.cancel(longPressTask)
        endDrag(fling = false)
        holdArmed = false
        multiFired = false
        twoMode = TwoFingerMode.UNDECIDED
        hostZoomAccum = 0f
    }

    companion object {
        const val MOVE_SLOP_PX = 14.0
        const val TRACKPAD_SLOP_PX = 7.0
        const val DOUBLE_TAP_RADIUS_PX = 70.0
        private const val PINCH_SLOP_PX = 20f
        private const val TWO_FINGER_SLOP_PX = 16f
        private const val MULTI_SLOP_PX = 24f
        private const val SWIPE_PX = 72f
        private const val MULTI_TAP_MAX_MS = 450L
        private const val SCROLL_GAIN = 0.28f
        private const val MULTI_SCROLL_BOOST = 1.9f
        private const val FLING_DECAY = 0.89f
        private const val FLING_INTERVAL_MS = 16L
        private const val CMD_ZOOM_STEP_PX = 46f
        private const val CTRL_ZOOM_STEP_PX = 22f
    }
}

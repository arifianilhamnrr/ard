package com.ard.client.gesture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Deterministic clock: tasks run only when [advance] moves time past them. */
private class FakeClock : GestureClock {
    private var time = 1_000L
    private val queue = mutableListOf<Pair<Long, Runnable>>()

    override fun now() = time
    override fun postDelayed(task: Runnable, delayMs: Long) {
        queue += (time + delayMs) to task
    }

    override fun cancel(task: Runnable) {
        queue.removeAll { it.second === task }
    }

    fun advance(ms: Long) {
        val end = time + ms
        while (true) {
            val next = queue.filter { it.first <= end }.minByOrNull { it.first } ?: break
            queue.remove(next)
            time = next.first
            next.second.run()
        }
        time = end
    }
}

private class Recorder : GestureOutput {
    val events = mutableListOf<String>()
    var zoomed = false

    override fun pointerAt(x: Float, y: Float) {
        events += "at(${x.toInt()},${y.toInt()})"
    }

    override fun pointerMove(dx: Float, dy: Float) {
        events += "move(${dx.toInt()},${dy.toInt()})"
    }

    override fun button(button: MouseButton, down: Boolean, dragStart: Boolean) {
        events += "${button.name.lowercase()}${if (down) "Down" else "Up"}${if (dragStart) "[drag]" else ""}"
    }

    override fun scroll(dx: Float, dy: Float) {
        events += "scroll(${if (dy < 0) "up" else if (dy > 0) "down" else "side"})"
    }

    override fun key(code: Int, down: Boolean) {
        events += "key$code${if (down) "+" else "-"}"
    }

    override fun zoomView(scale: Float, focusX: Float, focusY: Float, panDx: Float, panDy: Float) {
        events += if (scale != 1f) "zoom" else "pan"
    }

    override fun isViewZoomed() = zoomed
    override fun local(action: LocalAction) {
        events += action.name
    }

    override fun haptic(kind: Haptic) {
        events += "haptic:${kind.name}"
    }

    fun take(): List<String> = events.toList().also { events.clear() }
    fun clicks() = events.count { it == "leftDown" }
}

class GestureEngineTest {
    private var settings = GestureSettings()
    private var trackpad = false
    private val clock = FakeClock()
    private val out = Recorder()
    private val engine = GestureEngine({ settings }, { trackpad }, out, clock)

    private fun tap(x: Float = 100f, y: Float = 100f) {
        engine.down(Touch(x, y))
        clock.advance(40)
        engine.up()
    }

    @Test fun tapClicksImmediatelyAtTheFinger() {
        tap()
        assertEquals(listOf("at(100,100)", "leftDown", "leftUp"), out.take())
    }

    @Test fun doubleTapSendsTwoClicksOnTheSameSpot() {
        tap(100f, 100f)
        clock.advance(100)
        tap(112f, 108f)
        assertEquals(
            listOf("at(100,100)", "leftDown", "leftUp", "at(100,100)", "leftDown", "leftUp"),
            out.take(),
        )
    }

    @Test fun tapThenHoldAndDragHoldsTheLeftButton() {
        tap()
        clock.advance(100)
        out.take()

        engine.down(Touch(100f, 100f))
        clock.advance(30)
        engine.move(listOf(Touch(160f, 100f)))
        engine.move(listOf(Touch(220f, 130f)))
        engine.up()

        assertEquals(
            listOf("at(100,100)", "leftDown[drag]", "at(160,100)", "at(220,130)", "leftUp"),
            out.take(),
        )
    }

    @Test fun tapThenRestingArmsTheDragBeforeAnyMovement() {
        tap()
        clock.advance(100)
        out.take()

        engine.down(Touch(100f, 100f))
        clock.advance(2_000) // far past long press: must not right click
        assertEquals(listOf("at(100,100)", "leftDown[drag]", "at(100,100)", "haptic:DRAG_ARMED"), out.take())
        engine.move(listOf(Touch(180f, 100f)))
        engine.up()
        assertEquals(listOf("at(180,100)", "leftUp"), out.take())
    }

    @Test fun aLateSecondTapIsJustAnotherClick() {
        tap()
        clock.advance(800)
        out.take()
        engine.down(Touch(100f, 100f))
        engine.move(listOf(Touch(100f, 200f)))
        engine.up()
        assertTrue("expected a scroll, got ${out.events}", out.events.any { it.startsWith("scroll") })
        assertEquals(0, out.clicks())
    }

    @Test fun oneFingerDragScrollsNaturally() {
        engine.down(Touch(100f, 300f))
        engine.move(listOf(Touch(100f, 360f)))
        assertEquals(listOf("at(100,300)", "scroll(up)"), out.take())
    }

    @Test fun holdThenDragSelects() {
        engine.down(Touch(100f, 100f))
        clock.advance(300)
        engine.move(listOf(Touch(200f, 100f)))
        engine.up()
        assertEquals(
            listOf("haptic:DRAG_ARMED", "at(100,100)", "leftDown[drag]", "at(200,100)", "leftUp"),
            out.take(),
        )
    }

    @Test fun longPressRightClicks() {
        engine.down(Touch(100f, 100f))
        clock.advance(700)
        engine.up()
        assertEquals(
            listOf("haptic:DRAG_ARMED", "haptic:LONG_PRESS", "at(100,100)", "rightDown", "rightUp"),
            out.take(),
        )
    }

    @Test fun reboundDoubleTapDelaysTheSingleTapSoItDoesNotClickFirst() {
        settings = settings.with(Gesture.DOUBLE_TAP_1, Binding(ActionType.TOGGLE_KEYBOARD))
        tap()
        assertEquals(emptyList<String>(), out.take())
        clock.advance(80)
        tap()
        assertEquals(listOf("TOGGLE_KEYBOARD"), out.take())

        tap()
        clock.advance(500)
        assertEquals(listOf("at(100,100)", "leftDown", "leftUp"), out.take())
    }

    @Test fun twoFingerTapRightClicksWithoutMovingThePointer() {
        engine.down(Touch(100f, 100f))
        engine.pointerDown(listOf(Touch(100f, 100f), Touch(200f, 100f)))
        clock.advance(60)
        engine.pointerUp(listOf(Touch(100f, 100f), Touch(200f, 100f)))
        engine.up()
        assertEquals(listOf("rightDown", "rightUp"), out.take())
    }

    private fun swipeThree(dx: Float, dy: Float) {
        fun at(ox: Float, oy: Float) = listOf(Touch(100f + ox, 300f + oy), Touch(200f + ox, 300f + oy), Touch(300f + ox, 300f + oy))
        engine.down(at(0f, 0f)[0])
        engine.pointerDown(at(0f, 0f).take(2))
        engine.pointerDown(at(0f, 0f))
        engine.move(at(dx, dy))
        engine.pointerUp(at(dx, dy))
        engine.up()
    }

    @Test fun threeFingerSwipeSendsTheBoundShortcut() {
        swipeThree(0f, -150f)
        assertEquals(listOf("key29+", "key103+", "key103-", "key29-"), out.take())

        settings = settings.with(Gesture.SWIPE_3_UP, Binding.shortcut(Shortcut.MOD_META or Shortcut.MOD_SHIFT, 4))
        swipeThree(0f, -150f)
        assertEquals(listOf("key42+", "key125+", "key4+", "key4-", "key125-", "key42-"), out.take())
    }

    @Test fun threeFingerDragCanBeReboundToWindowDrag() {
        settings = settings.with(Gesture.DRAG_3, Binding(ActionType.DRAG_LEFT))
        swipeThree(150f, 0f)
        assertEquals(listOf("at(200,300)", "leftDown[drag]", "at(350,300)", "leftUp"), out.take())
    }

    @Test fun scrollCanBeMovedToTwoFingersWhileOneFingerDrags() {
        settings = settings.with(Gesture.DRAG_1, Binding(ActionType.DRAG_LEFT))
        engine.down(Touch(100f, 100f))
        engine.move(listOf(Touch(150f, 100f)))
        engine.up()
        assertEquals(listOf("at(100,100)", "leftDown[drag]", "at(150,100)", "leftUp"), out.take())
    }

    @Test fun pinchZoomsTheViewAndCancelReleasesHeldButtons() {
        engine.down(Touch(100f, 100f))
        engine.pointerDown(listOf(Touch(300f, 300f), Touch(400f, 300f)))
        engine.move(listOf(Touch(250f, 300f), Touch(450f, 300f)))
        assertTrue(out.take().contains("zoom"))
        engine.cancel()

        engine.down(Touch(100f, 100f))
        clock.advance(300)
        engine.move(listOf(Touch(200f, 100f)))
        out.take()
        engine.cancel()
        assertEquals(listOf("leftUp"), out.take())
    }

    @Test fun replacingALiftedFingerDoesNotJump() {
        fun two(y: Float, x2: Float = 200f) = listOf(Touch(100f, y), Touch(x2, y))
        engine.down(Touch(100f, 300f))
        engine.pointerDown(two(300f))
        engine.move(two(340f))
        engine.pointerUp(two(340f))
        out.take()

        // The second finger lands far away from where it left.
        engine.pointerDown(two(340f, x2 = 900f))
        assertEquals(emptyList<String>(), out.take())
        engine.move(two(344f, x2 = 900f)) // below the drag slop: nothing yet
        assertEquals(emptyList<String>(), out.take())
        engine.move(two(380f, x2 = 900f))
        assertTrue(out.take().contains("scroll(up)"))
        engine.pointerUp(two(380f, x2 = 900f))
        engine.up()
        assertEquals("no tap after scrolling", emptyList<String>(), out.take())
    }

    @Test fun trackpadModeMovesRelativelyAndDragsAfterATap() {
        trackpad = true
        engine.down(Touch(100f, 100f))
        engine.move(listOf(Touch(120f, 100f)))
        engine.move(listOf(Touch(140f, 100f)))
        engine.up()
        assertEquals(listOf("move(27,0)"), out.take())

        clock.advance(800)
        tap()
        clock.advance(100)
        out.take()
        engine.down(Touch(100f, 100f))
        engine.move(listOf(Touch(130f, 100f)))
        engine.move(listOf(Touch(150f, 100f)))
        engine.up()
        assertEquals(listOf("leftDown[drag]", "move(27,0)", "leftUp"), out.take())
    }

    @Test fun bindingsSurviveEncoding() {
        val binding = Binding.shortcut(Shortcut.MOD_CTRL or Shortcut.MOD_ALT, 20)
        assertEquals(binding, Binding.decode(binding.encode()))
        assertEquals("Ctrl + Alt + T", binding.label)
        assertEquals(Binding(ActionType.SCROLL), Binding.decode("scroll"))
    }

    @Test fun settingsFromVersion07AreMigrated() {
        val migrated = GestureStore.migrate(
            mapOf(
                "one_finger_scroll" to false,
                "two_finger_tap" to "overview",
                "pinch_action" to "host_cmd_zoom",
                "three_finger_swipe" to "hud_and_keys",
                "natural_scroll" to false,
            ),
        )
        assertEquals(ActionType.DRAG_LEFT, migrated.binding(Gesture.DRAG_1).type)
        assertEquals("Ctrl + ↑", migrated.binding(Gesture.TAP_2).label)
        assertEquals(ActionType.ZOOM_CMD_KEYS, migrated.binding(Gesture.PINCH_2).type)
        assertEquals(ActionType.TOGGLE_HUD, migrated.binding(Gesture.SWIPE_3_DOWN).type)
        assertEquals(false, migrated.naturalScroll)
    }
}

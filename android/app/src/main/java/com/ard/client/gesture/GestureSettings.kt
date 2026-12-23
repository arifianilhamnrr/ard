package com.ard.client.gesture

/**
 * The user's gesture map and input tuning. Pure data so the gesture engine can be unit tested;
 * persistence lives in [GestureStore].
 */
data class GestureSettings(
    /** Only the gestures the user changed; everything else falls back to [DEFAULTS]. */
    val overrides: Map<Gesture, Binding> = emptyMap(),

    val naturalScroll: Boolean = true,
    val scrollSpeed: Float = 1.0f,
    val pointerSpeed: Float = 1.35f,
    val doubleTapMs: Int = 300,
    val holdDragMs: Int = 260,
    val longPressMs: Int = 650,
    val maxZoom: Float = 4.0f,
    val twoFingerTapMovesCursor: Boolean = false,

    val hudCornerHandle: Boolean = false,
    val startHudHidden: Boolean = false,
) {
    fun binding(gesture: Gesture): Binding = overrides[gesture] ?: DEFAULTS[gesture] ?: Binding.NONE

    fun with(gesture: Gesture, binding: Binding): GestureSettings {
        val next = overrides.toMutableMap()
        if (binding == (DEFAULTS[gesture] ?: Binding.NONE)) next.remove(gesture) else next[gesture] = binding
        return copy(overrides = next)
    }

    fun coerced(): GestureSettings = copy(
        scrollSpeed = scrollSpeed.coerceIn(0.4f, 2.5f),
        pointerSpeed = pointerSpeed.coerceIn(0.6f, 3.0f),
        doubleTapMs = doubleTapMs.coerceIn(150, 600),
        holdDragMs = holdDragMs.coerceIn(120, 600),
        longPressMs = longPressMs.coerceIn(holdDragMs.coerceIn(120, 600) + 150, 1500),
        maxZoom = maxZoom.coerceIn(2.0f, 6.0f),
    )

    companion object {
        val DEFAULTS: Map<Gesture, Binding> = mapOf(
            Gesture.TAP_1 to Binding(ActionType.LEFT_CLICK),
            Gesture.DOUBLE_TAP_1 to Binding(ActionType.DOUBLE_CLICK),
            Gesture.DOUBLE_TAP_DRAG_1 to Binding(ActionType.DRAG_LEFT),
            Gesture.DRAG_1 to Binding(ActionType.SCROLL),
            Gesture.HOLD_DRAG_1 to Binding(ActionType.DRAG_LEFT),
            Gesture.LONG_PRESS_1 to Binding(ActionType.RIGHT_CLICK),
            Gesture.TAP_2 to Binding(ActionType.RIGHT_CLICK),
            Gesture.DRAG_2 to Binding(ActionType.PAN_OR_SCROLL),
            Gesture.PINCH_2 to Binding(ActionType.ZOOM_VIEW),
            Gesture.TAP_3 to Binding(ActionType.TOGGLE_HUD),
            Gesture.DRAG_3 to Binding(ActionType.SWIPES),
            Gesture.SWIPE_3_UP to Binding.shortcut(Shortcut.MOD_CTRL, Keys.UP),
            Gesture.SWIPE_3_DOWN to Binding.shortcut(Shortcut.MOD_CTRL, Keys.DOWN),
            // Content follows the fingers: swiping left brings in the next space.
            Gesture.SWIPE_3_LEFT to Binding.shortcut(Shortcut.MOD_CTRL, Keys.RIGHT),
            Gesture.SWIPE_3_RIGHT to Binding.shortcut(Shortcut.MOD_CTRL, Keys.LEFT),
            Gesture.TAP_4 to Binding(ActionType.TOGGLE_KEYBOARD),
            Gesture.DRAG_4 to Binding.NONE,
        )
    }
}

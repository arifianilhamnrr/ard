package com.ard.client.gesture

import android.content.Context
import android.content.SharedPreferences

/** Loads and saves [GestureSettings], migrating the fixed-option settings from ARD 0.7. */
object GestureStore {
    private const val PREFS_NAME = "ard_gesture_prefs"
    private const val KEY_VERSION = "schema"
    private const val BIND_PREFIX = "bind_"

    fun load(context: Context): GestureSettings {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (p.getInt(KEY_VERSION, 1) < 2 && p.all.isNotEmpty()) {
            val migrated = migrate(p.all)
            save(context, migrated)
            return migrated
        }
        return read(p)
    }

    private fun read(p: SharedPreferences): GestureSettings {
        var out = GestureSettings(
            naturalScroll = p.getBoolean("natural_scroll", true),
            scrollSpeed = p.getFloat("scroll_speed", 1.0f),
            pointerSpeed = p.getFloat("pointer_speed", 1.35f),
            doubleTapMs = p.getInt("double_tap_ms", 300),
            holdDragMs = p.getInt("hold_drag_ms", 260),
            longPressMs = p.getInt("long_press_ms", 650),
            maxZoom = p.getFloat("max_zoom", 4.0f),
            twoFingerTapMovesCursor = p.getBoolean("two_finger_tap_move_cursor", false),
            hudCornerHandle = p.getString("hud_hide_mode", "") == "corner_handle",
            startHudHidden = p.getBoolean("start_hud_hidden", false),
        ).coerced()
        for (gesture in Gesture.entries) {
            val binding = p.getString(BIND_PREFIX + gesture.key, null)?.let(Binding::decode) ?: continue
            out = out.with(gesture, binding)
        }
        return out
    }

    fun save(context: Context, s: GestureSettings) {
        val e = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        e.clear()
        e.putInt(KEY_VERSION, 2)
        e.putBoolean("natural_scroll", s.naturalScroll)
        e.putFloat("scroll_speed", s.scrollSpeed)
        e.putFloat("pointer_speed", s.pointerSpeed)
        e.putInt("double_tap_ms", s.doubleTapMs)
        e.putInt("hold_drag_ms", s.holdDragMs)
        e.putInt("long_press_ms", s.longPressMs)
        e.putFloat("max_zoom", s.maxZoom)
        e.putBoolean("two_finger_tap_move_cursor", s.twoFingerTapMovesCursor)
        e.putString("hud_hide_mode", if (s.hudCornerHandle) "corner_handle" else "truly_hidden")
        e.putBoolean("start_hud_hidden", s.startHudHidden)
        s.overrides.forEach { (gesture, binding) -> e.putString(BIND_PREFIX + gesture.key, binding.encode()) }
        e.apply()
    }

    /** Translate the 0.7 preference keys so existing users keep what they had chosen. */
    fun migrate(old: Map<String, *>): GestureSettings {
        fun string(key: String) = old[key] as? String
        fun bool(key: String, fallback: Boolean) = old[key] as? Boolean ?: fallback
        fun float(key: String, fallback: Float) = old[key] as? Float ?: fallback

        var out = GestureSettings(
            naturalScroll = bool("natural_scroll", true),
            scrollSpeed = float("scroll_speed", 1.0f),
            maxZoom = float("max_zoom", 4.0f),
            twoFingerTapMovesCursor = bool("two_finger_tap_move_cursor", false),
            hudCornerHandle = string("hud_hide_mode") == "corner_handle",
            startHudHidden = bool("start_hud_hidden", false),
        ).coerced()

        if (!bool("one_finger_scroll", true)) out = out.with(Gesture.DRAG_1, Binding(ActionType.DRAG_LEFT))
        if (!bool("long_press_right_click", true)) out = out.with(Gesture.LONG_PRESS_1, Binding.NONE)

        fun tapAction(id: String?): Binding? = when (id) {
            "none" -> Binding.NONE
            "right_click" -> Binding(ActionType.RIGHT_CLICK)
            "middle_click" -> Binding(ActionType.MIDDLE_CLICK)
            "double_click" -> Binding(ActionType.DOUBLE_CLICK)
            "toggle_hud" -> Binding(ActionType.TOGGLE_HUD)
            "toggle_keyboard" -> Binding(ActionType.TOGGLE_KEYBOARD)
            "reset_zoom" -> Binding(ActionType.RESET_ZOOM)
            "switch_touch_mode" -> Binding(ActionType.TOGGLE_TOUCH_MODE)
            "overview" -> Binding.shortcut(Shortcut.MOD_CTRL, Keys.UP)
            "escape" -> Binding.shortcut(0, Keys.ESC)
            else -> null
        }
        tapAction(string("two_finger_tap"))?.let { out = out.with(Gesture.TAP_2, it) }
        tapAction(string("three_finger_tap"))?.let { out = out.with(Gesture.TAP_3, it) }
        tapAction(string("four_finger_tap"))?.let { out = out.with(Gesture.TAP_4, it) }

        when (string("pinch_action")) {
            "host_ctrl_zoom" -> out = out.with(Gesture.PINCH_2, Binding(ActionType.ZOOM_CTRL_SCROLL))
            "host_cmd_zoom" -> out = out.with(Gesture.PINCH_2, Binding(ActionType.ZOOM_CMD_KEYS))
            "none" -> out = out.with(Gesture.PINCH_2, Binding.NONE)
        }
        when (string("two_finger_drag")) {
            "scroll" -> out = out.with(Gesture.DRAG_2, Binding(ActionType.SCROLL))
            "pan_zoom" -> out = out.with(Gesture.DRAG_2, Binding(ActionType.PAN_VIEW))
            "host_zoom" -> out = out.with(Gesture.DRAG_2, Binding(ActionType.HOST_ZOOM_DRAG))
            "none" -> out = out.with(Gesture.DRAG_2, Binding.NONE)
        }
        when (string("three_finger_swipe")) {
            "fast_scroll" -> out = out.with(Gesture.DRAG_3, Binding(ActionType.SCROLL))
            "pan_zoom" -> out = out.with(Gesture.DRAG_3, Binding(ActionType.PAN_VIEW))
            "hud_and_keys" -> out = out
                .with(Gesture.SWIPE_3_UP, Binding(ActionType.TOGGLE_KEYBOARD))
                .with(Gesture.SWIPE_3_DOWN, Binding(ActionType.TOGGLE_HUD))
                .with(Gesture.SWIPE_3_LEFT, Binding(ActionType.RESET_ZOOM))
                .with(Gesture.SWIPE_3_RIGHT, Binding(ActionType.RESET_ZOOM))
            "none" -> out = out.with(Gesture.DRAG_3, Binding.NONE)
        }
        return out
    }
}

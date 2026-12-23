package com.ard.client.gesture

/** Which family of actions a gesture can be bound to. */
enum class GestureKind {
    /** A one-off event: tap, long press, or a directional swipe. */
    DISCRETE,

    /** A continuous one-finger or two-finger movement. */
    DRAG,

    /** A continuous 3/4-finger movement; can alternatively split into directional swipes. */
    MULTI_DRAG,

    PINCH,
}

enum class GestureGroup(val title: String) {
    ONE_FINGER("1 finger"),
    TWO_FINGERS("2 fingers"),
    THREE_FINGERS("3 fingers"),
    FOUR_FINGERS("4 fingers"),
}

/** A physical touch gesture the user can rebind. */
enum class Gesture(
    val key: String,
    val title: String,
    val hint: String,
    val group: GestureGroup,
    val kind: GestureKind,
) {
    TAP_1("tap1", "Tap", "Touch once", GestureGroup.ONE_FINGER, GestureKind.DISCRETE),
    DOUBLE_TAP_1("double_tap1", "Double tap", "Tap twice quickly", GestureGroup.ONE_FINGER, GestureKind.DISCRETE),
    DOUBLE_TAP_DRAG_1(
        "double_tap_drag1", "Tap, then hold and drag",
        "Tap once, touch again and keep holding while you move", GestureGroup.ONE_FINGER, GestureKind.DRAG,
    ),
    DRAG_1("drag1", "Drag", "Slide right away (trackpad mode always moves the cursor)", GestureGroup.ONE_FINGER, GestureKind.DRAG),
    HOLD_DRAG_1("hold_drag1", "Hold, then drag", "Rest briefly, then slide", GestureGroup.ONE_FINGER, GestureKind.DRAG),
    LONG_PRESS_1("long_press1", "Long press", "Hold still", GestureGroup.ONE_FINGER, GestureKind.DISCRETE),

    TAP_2("tap2", "Tap", "Tap with two fingers", GestureGroup.TWO_FINGERS, GestureKind.DISCRETE),
    DRAG_2("drag2", "Drag", "Move two fingers together", GestureGroup.TWO_FINGERS, GestureKind.DRAG),
    PINCH_2("pinch2", "Pinch", "Spread or close two fingers", GestureGroup.TWO_FINGERS, GestureKind.PINCH),

    TAP_3("tap3", "Tap", "Tap with three fingers", GestureGroup.THREE_FINGERS, GestureKind.DISCRETE),
    DRAG_3("drag3", "Drag", "Move three fingers", GestureGroup.THREE_FINGERS, GestureKind.MULTI_DRAG),
    SWIPE_3_UP("swipe3_up", "Swipe up", "Three fingers up", GestureGroup.THREE_FINGERS, GestureKind.DISCRETE),
    SWIPE_3_DOWN("swipe3_down", "Swipe down", "Three fingers down", GestureGroup.THREE_FINGERS, GestureKind.DISCRETE),
    SWIPE_3_LEFT("swipe3_left", "Swipe left", "Three fingers left", GestureGroup.THREE_FINGERS, GestureKind.DISCRETE),
    SWIPE_3_RIGHT("swipe3_right", "Swipe right", "Three fingers right", GestureGroup.THREE_FINGERS, GestureKind.DISCRETE),

    TAP_4("tap4", "Tap", "Tap with four fingers", GestureGroup.FOUR_FINGERS, GestureKind.DISCRETE),
    DRAG_4("drag4", "Drag", "Move four fingers", GestureGroup.FOUR_FINGERS, GestureKind.MULTI_DRAG),
    SWIPE_4_UP("swipe4_up", "Swipe up", "Four fingers up", GestureGroup.FOUR_FINGERS, GestureKind.DISCRETE),
    SWIPE_4_DOWN("swipe4_down", "Swipe down", "Four fingers down", GestureGroup.FOUR_FINGERS, GestureKind.DISCRETE),
    SWIPE_4_LEFT("swipe4_left", "Swipe left", "Four fingers left", GestureGroup.FOUR_FINGERS, GestureKind.DISCRETE),
    SWIPE_4_RIGHT("swipe4_right", "Swipe right", "Four fingers right", GestureGroup.FOUR_FINGERS, GestureKind.DISCRETE),
    ;

    /** Swipe entries only apply while the matching 3/4-finger drag is set to [ActionType.SWIPES]. */
    val swipeParent: Gesture?
        get() = when (this) {
            SWIPE_3_UP, SWIPE_3_DOWN, SWIPE_3_LEFT, SWIPE_3_RIGHT -> DRAG_3
            SWIPE_4_UP, SWIPE_4_DOWN, SWIPE_4_LEFT, SWIPE_4_RIGHT -> DRAG_4
            else -> null
        }
}

enum class ActionType(val id: String, val title: String, val kinds: Set<GestureKind>) {
    NONE("none", "Off", GestureKind.entries.toSet()),

    LEFT_CLICK("left_click", "Left click", setOf(GestureKind.DISCRETE)),
    DOUBLE_CLICK("double_click", "Double click", setOf(GestureKind.DISCRETE)),
    RIGHT_CLICK("right_click", "Right click", setOf(GestureKind.DISCRETE)),
    MIDDLE_CLICK("middle_click", "Middle click", setOf(GestureKind.DISCRETE)),
    SHORTCUT("shortcut", "Keyboard shortcut…", setOf(GestureKind.DISCRETE)),
    TOGGLE_KEYBOARD("toggle_keyboard", "Show/hide keyboard", setOf(GestureKind.DISCRETE)),
    TOGGLE_HUD("toggle_hud", "Show/hide controls", setOf(GestureKind.DISCRETE)),
    TOGGLE_TOUCH_MODE("toggle_touch_mode", "Switch touch/trackpad", setOf(GestureKind.DISCRETE)),
    RESET_ZOOM("reset_zoom", "Reset zoom", setOf(GestureKind.DISCRETE)),

    SWIPES("swipes", "Swipe shortcuts", setOf(GestureKind.MULTI_DRAG)),
    SCROLL("scroll", "Scroll", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    DRAG_LEFT("drag_left", "Drag (select / move)", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    DRAG_RIGHT("drag_right", "Right-button drag", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    DRAG_MIDDLE("drag_middle", "Middle-button drag", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    MOVE_CURSOR("move_cursor", "Move cursor", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    PAN_OR_SCROLL("pan_or_scroll", "Pan if zoomed, else scroll", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    PAN_VIEW("pan_view", "Pan zoomed view", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),
    HOST_ZOOM_DRAG("host_zoom", "Zoom on computer", setOf(GestureKind.DRAG, GestureKind.MULTI_DRAG)),

    ZOOM_VIEW("zoom_view", "Zoom the view", setOf(GestureKind.PINCH)),
    ZOOM_CTRL_SCROLL("zoom_ctrl_scroll", "Ctrl + scroll on computer", setOf(GestureKind.PINCH)),
    ZOOM_CMD_KEYS("zoom_cmd_keys", "Cmd + / − on computer", setOf(GestureKind.PINCH)),
    ;

    companion object {
        fun byId(id: String): ActionType? = entries.firstOrNull { it.id == id }
        fun forKind(kind: GestureKind): List<ActionType> = entries.filter { kind in it.kinds }
    }
}

/** A keyboard chord. [key] is a Linux evdev code; [modifiers] is a bit set of MOD_*. */
data class Shortcut(val modifiers: Int, val key: Int) {
    val label: String
        get() = buildList {
            if (modifiers and MOD_CTRL != 0) add("Ctrl")
            if (modifiers and MOD_ALT != 0) add("Alt")
            if (modifiers and MOD_SHIFT != 0) add("Shift")
            if (modifiers and MOD_META != 0) add("Cmd")
            add(Keys.label(key))
        }.joinToString(" + ")

    /** Evdev codes of the held modifiers, in press order. */
    fun modifierKeys(): List<Int> = buildList {
        if (modifiers and MOD_CTRL != 0) add(Keys.LEFT_CTRL)
        if (modifiers and MOD_ALT != 0) add(Keys.LEFT_ALT)
        if (modifiers and MOD_SHIFT != 0) add(Keys.LEFT_SHIFT)
        if (modifiers and MOD_META != 0) add(Keys.LEFT_META)
    }

    companion object {
        const val MOD_CTRL = 1
        const val MOD_SHIFT = 2
        const val MOD_ALT = 4
        const val MOD_META = 8

        /** Ready-made chords offered in the editor. */
        val PRESETS: List<Pair<String, Shortcut>> = listOf(
            "Copy (Mac)" to Shortcut(MOD_META, Keys.C),
            "Paste (Mac)" to Shortcut(MOD_META, Keys.V),
            "Undo (Mac)" to Shortcut(MOD_META, Keys.Z),
            "Copy" to Shortcut(MOD_CTRL, Keys.C),
            "Paste" to Shortcut(MOD_CTRL, Keys.V),
            "Undo" to Shortcut(MOD_CTRL, Keys.Z),
            "Mission Control" to Shortcut(MOD_CTRL, Keys.UP),
            "App windows" to Shortcut(MOD_CTRL, Keys.DOWN),
            "Previous space" to Shortcut(MOD_CTRL, Keys.LEFT),
            "Next space" to Shortcut(MOD_CTRL, Keys.RIGHT),
            "Spotlight" to Shortcut(MOD_META, Keys.SPACE),
            "App switcher" to Shortcut(MOD_META, Keys.TAB),
            "Close window" to Shortcut(MOD_META, Keys.W),
            "Escape" to Shortcut(0, Keys.ESC),
        )
    }
}

/** What a gesture does. [shortcut] is only set for [ActionType.SHORTCUT]. */
data class Binding(val type: ActionType, val shortcut: Shortcut? = null) {
    val label: String
        get() = if (type == ActionType.SHORTCUT) shortcut?.label ?: "Not set" else type.title

    fun encode(): String =
        if (type == ActionType.SHORTCUT && shortcut != null) {
            "${type.id}:${shortcut.modifiers}:${shortcut.key}"
        } else {
            type.id
        }

    companion object {
        val NONE = Binding(ActionType.NONE)

        fun shortcut(modifiers: Int, key: Int) = Binding(ActionType.SHORTCUT, Shortcut(modifiers, key))

        fun decode(raw: String): Binding? {
            val parts = raw.split(':')
            val type = ActionType.byId(parts[0]) ?: return null
            if (type != ActionType.SHORTCUT) return Binding(type)
            val mods = parts.getOrNull(1)?.toIntOrNull() ?: return null
            val key = parts.getOrNull(2)?.toIntOrNull() ?: return null
            return Binding(type, Shortcut(mods, key))
        }
    }
}

/** Linux evdev key codes used on the wire; other protocols translate from these. */
object Keys {
    const val ESC = 1
    const val MINUS = 12
    const val EQUAL = 13
    const val BACKSPACE = 14
    const val TAB = 15
    const val W = 17
    const val ENTER = 28
    const val LEFT_CTRL = 29
    const val LEFT_SHIFT = 42
    const val Z = 44
    const val C = 46
    const val V = 47
    const val LEFT_ALT = 56
    const val SPACE = 57
    const val UP = 103
    const val LEFT = 105
    const val RIGHT = 106
    const val DOWN = 108
    const val LEFT_META = 125

    /** Every key offered by the shortcut editor, grouped in the order shown. */
    val PICKABLE: List<Pair<String, List<Pair<String, Int>>>> = listOf(
        "Letters" to listOf(
            "A" to 30, "B" to 48, "C" to 46, "D" to 32, "E" to 18, "F" to 33, "G" to 34, "H" to 35, "I" to 23,
            "J" to 36, "K" to 37, "L" to 38, "M" to 50, "N" to 49, "O" to 24, "P" to 25, "Q" to 16, "R" to 19,
            "S" to 31, "T" to 20, "U" to 22, "V" to 47, "W" to 17, "X" to 45, "Y" to 21, "Z" to 44,
        ),
        "Numbers" to listOf(
            "1" to 2, "2" to 3, "3" to 4, "4" to 5, "5" to 6, "6" to 7, "7" to 8, "8" to 9, "9" to 10, "0" to 11,
        ),
        "Navigation" to listOf(
            "Esc" to ESC, "Tab" to TAB, "Enter" to ENTER, "Space" to SPACE, "Backspace" to BACKSPACE,
            "Delete" to 111, "↑" to UP, "↓" to DOWN, "←" to LEFT, "→" to RIGHT,
            "Home" to 102, "End" to 107, "Page Up" to 104, "Page Down" to 109,
        ),
        "Function" to listOf(
            "F1" to 59, "F2" to 60, "F3" to 61, "F4" to 62, "F5" to 63, "F6" to 64,
            "F7" to 65, "F8" to 66, "F9" to 67, "F10" to 68, "F11" to 87, "F12" to 88,
        ),
        "Symbols" to listOf(
            "-" to MINUS, "=" to EQUAL, "[" to 26, "]" to 27, ";" to 39, "'" to 40,
            "`" to 41, "\\" to 43, "," to 51, "." to 52, "/" to 53,
        ),
    )

    private val labels: Map<Int, String> by lazy {
        PICKABLE.flatMap { it.second }.associate { (label, code) -> code to label }
    }

    fun label(code: Int): String = labels[code] ?: "Key $code"
}

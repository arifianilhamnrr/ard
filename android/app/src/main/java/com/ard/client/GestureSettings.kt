package com.ard.client

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Dynamic user-configurable gesture, zoom, scroll, and HUD visibility settings.
 * Stored in SharedPreferences so changes apply immediately both in MainActivity and live inside StreamActivity.
 */
data class GestureSettings(
    // Pinch (2-finger spread/pinch)
    val pinchAction: String = PINCH_LOCAL_ZOOM,
    val maxZoom: Float = 4.0f,

    // 1-finger touch & scroll behavior
    val oneFingerScroll: Boolean = true,
    val longPressRightClick: Boolean = true,
    val naturalScroll: Boolean = true,
    val scrollSpeed: Float = 1.0f,

    // Multi-finger tap actions
    val twoFingerTapAction: String = ACTION_RIGHT_CLICK,
    val twoFingerTapMoveCursor: Boolean = false, // Default FALSE: keeps cursor at exact spot!
    val threeFingerTapAction: String = ACTION_TOGGLE_HUD,
    val fourFingerTapAction: String = ACTION_TOGGLE_KEYBOARD,

    // Multi-finger drag / swipe actions
    val twoFingerDragAction: String = DRAG2_AUTO_PAN_OR_SCROLL,
    val threeFingerSwipeAction: String = SWIPE3_WORKSPACE,

    // FPS HUD bar hide behavior
    val hudHideMode: String = HUD_HIDE_TRULY_HIDDEN,
    val startHudHidden: Boolean = false,
) {
    companion object {
        private const val PREFS_NAME = "ard_gesture_prefs"

        // Tap actions
        const val ACTION_NONE = "none"
        const val ACTION_RIGHT_CLICK = "right_click"
        const val ACTION_MIDDLE_CLICK = "middle_click"
        const val ACTION_DOUBLE_CLICK = "double_click"
        const val ACTION_TOGGLE_HUD = "toggle_hud"
        const val ACTION_TOGGLE_KEYBOARD = "toggle_keyboard"
        const val ACTION_RESET_ZOOM = "reset_zoom"
        const val ACTION_SWITCH_TOUCH_MODE = "switch_touch_mode"
        const val ACTION_OVERVIEW = "overview"
        const val ACTION_ESCAPE = "escape"

        // Pinch actions
        const val PINCH_LOCAL_ZOOM = "local_zoom"
        const val PINCH_HOST_CTRL_ZOOM = "host_ctrl_zoom"
        const val PINCH_HOST_CMD_ZOOM = "host_cmd_zoom"
        const val PINCH_NONE = "none"

        // 2-finger drag actions
        const val DRAG2_AUTO_PAN_OR_SCROLL = "auto_pan_or_scroll"
        const val DRAG2_SCROLL = "scroll"
        const val DRAG2_PAN_ZOOM = "pan_zoom"
        const val DRAG2_HOST_ZOOM = "host_zoom"
        const val DRAG2_NONE = "none"

        // 3-finger swipe actions
        const val SWIPE3_WORKSPACE = "workspace"
        const val SWIPE3_FAST_SCROLL = "fast_scroll"
        const val SWIPE3_PAN_ZOOM = "pan_zoom"
        const val SWIPE3_HUD_AND_KEYS = "hud_and_keys"
        const val SWIPE3_NONE = "none"

        // HUD hide modes
        const val HUD_HIDE_TRULY_HIDDEN = "truly_hidden"
        const val HUD_HIDE_CORNER_HANDLE = "corner_handle"

        val TAP_ACTION_OPTIONS: List<Pair<String, String>> = listOf(
            ACTION_RIGHT_CLICK to "Right Click",
            ACTION_MIDDLE_CLICK to "Middle Click",
            ACTION_DOUBLE_CLICK to "Double Click",
            ACTION_TOGGLE_HUD to "Toggle HUD",
            ACTION_TOGGLE_KEYBOARD to "Keyboard",
            ACTION_RESET_ZOOM to "Reset Zoom",
            ACTION_SWITCH_TOUCH_MODE to "Touch/Trackpad",
            ACTION_OVERVIEW to "Overview",
            ACTION_ESCAPE to "Esc",
            ACTION_NONE to "Off",
        )

        val PINCH_OPTIONS: List<Pair<String, String>> = listOf(
            PINCH_LOCAL_ZOOM to "Screen Zoom",
            PINCH_HOST_CTRL_ZOOM to "Host Ctrl+Scroll",
            PINCH_HOST_CMD_ZOOM to "Host Cmd +/-",
            PINCH_NONE to "Off",
        )

        val DRAG2_OPTIONS: List<Pair<String, String>> = listOf(
            DRAG2_AUTO_PAN_OR_SCROLL to "Pan if Zoomed / Scroll",
            DRAG2_SCROLL to "Always Scroll",
            DRAG2_PAN_ZOOM to "Pan Zoom Only",
            DRAG2_HOST_ZOOM to "Host Zoom",
            DRAG2_NONE to "Off",
        )

        val SWIPE3_OPTIONS: List<Pair<String, String>> = listOf(
            SWIPE3_WORKSPACE to "Spaces / Overview",
            SWIPE3_FAST_SCROLL to "Fast Scroll",
            SWIPE3_PAN_ZOOM to "Pan Zoom",
            SWIPE3_HUD_AND_KEYS to "HUD & Keys",
            SWIPE3_NONE to "Off",
        )

        val HUD_HIDE_OPTIONS: List<Pair<String, String>> = listOf(
            HUD_HIDE_TRULY_HIDDEN to "Truly Hidden (No Corner)",
            HUD_HIDE_CORNER_HANDLE to "Top-Right Handle",
        )

        fun load(context: Context): GestureSettings {
            val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return GestureSettings(
                pinchAction = p.getString("pinch_action", PINCH_LOCAL_ZOOM) ?: PINCH_LOCAL_ZOOM,
                maxZoom = p.getFloat("max_zoom", 4.0f).coerceIn(2.0f, 6.0f),
                oneFingerScroll = p.getBoolean("one_finger_scroll", true),
                longPressRightClick = p.getBoolean("long_press_right_click", true),
                naturalScroll = p.getBoolean("natural_scroll", true),
                scrollSpeed = p.getFloat("scroll_speed", 1.0f).coerceIn(0.4f, 2.5f),
                twoFingerTapAction = p.getString("two_finger_tap", ACTION_RIGHT_CLICK) ?: ACTION_RIGHT_CLICK,
                twoFingerTapMoveCursor = p.getBoolean("two_finger_tap_move_cursor", false),
                threeFingerTapAction = p.getString("three_finger_tap", ACTION_TOGGLE_HUD) ?: ACTION_TOGGLE_HUD,
                fourFingerTapAction = p.getString("four_finger_tap", ACTION_TOGGLE_KEYBOARD) ?: ACTION_TOGGLE_KEYBOARD,
                twoFingerDragAction = p.getString("two_finger_drag", DRAG2_AUTO_PAN_OR_SCROLL) ?: DRAG2_AUTO_PAN_OR_SCROLL,
                threeFingerSwipeAction = p.getString("three_finger_swipe", SWIPE3_WORKSPACE) ?: SWIPE3_WORKSPACE,
                hudHideMode = p.getString("hud_hide_mode", HUD_HIDE_TRULY_HIDDEN) ?: HUD_HIDE_TRULY_HIDDEN,
                startHudHidden = p.getBoolean("start_hud_hidden", false),
            )
        }

        fun save(context: Context, s: GestureSettings) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("pinch_action", s.pinchAction)
                .putFloat("max_zoom", s.maxZoom)
                .putBoolean("one_finger_scroll", s.oneFingerScroll)
                .putBoolean("long_press_right_click", s.longPressRightClick)
                .putBoolean("natural_scroll", s.naturalScroll)
                .putFloat("scroll_speed", s.scrollSpeed)
                .putString("two_finger_tap", s.twoFingerTapAction)
                .putBoolean("two_finger_tap_move_cursor", s.twoFingerTapMoveCursor)
                .putString("three_finger_tap", s.threeFingerTapAction)
                .putString("four_finger_tap", s.fourFingerTapAction)
                .putString("two_finger_drag", s.twoFingerDragAction)
                .putString("three_finger_swipe", s.threeFingerSwipeAction)
                .putString("hud_hide_mode", s.hudHideMode)
                .putBoolean("start_hud_hidden", s.startHudHidden)
                .apply()
        }
    }
}

@Composable
fun GestureSettingsSheetContent(
    initial: GestureSettings,
    onUpdate: (GestureSettings) -> Unit,
    onDismiss: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    var cfg by remember(initial) { mutableStateOf(initial) }

    fun apply(next: GestureSettings) {
        cfg = next
        onUpdate(next)
    }

    LiquidGlassSurface(
        cornerRadius = 24.dp,
        material = GlassMaterialMode.FROSTED,
        elevated = true,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 580.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Sticky Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = "Gestures, Zoom & HUD",
                        color = glass.textPrimary,
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Text(
                        text = "Changes apply live immediately",
                        color = glass.textMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GesturePillButton(
                        label = "Reset",
                        accent = false,
                        onClick = { apply(GestureSettings()) },
                    )
                    GesturePillButton(
                        label = "Done",
                        accent = true,
                        onClick = onDismiss,
                    )
                }
            }

            HorizontalDivider(color = glass.divider)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // --- Pinch & Zoom ---
                GestureSection("Pinch Gesture (2 Fingers)") {
                    GestureChipRow(
                        options = GestureSettings.PINCH_OPTIONS,
                        selected = cfg.pinchAction,
                        onSelect = { apply(cfg.copy(pinchAction = it)) },
                    )
                    if (cfg.pinchAction == GestureSettings.PINCH_LOCAL_ZOOM) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Max Zoom Level",
                                color = glass.textSecondary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                text = "${"%.1f".format(cfg.maxZoom)}×",
                                color = glass.accent,
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = GeistMonoFontFamily,
                            )
                        }
                        Slider(
                            value = cfg.maxZoom,
                            onValueChange = { apply(cfg.copy(maxZoom = (it * 2f).roundToInt() / 2f)) },
                            valueRange = 2.0f..6.0f,
                            steps = 7,
                            modifier = Modifier.height(26.dp),
                            colors = SliderDefaults.colors(
                                thumbColor = glass.accent,
                                activeTrackColor = glass.accent,
                                inactiveTrackColor = glass.glassSubtle,
                            ),
                        )
                    }
                }

                HorizontalDivider(color = glass.divider)

                // --- 1-Finger Touch & Scroll ---
                GestureSection("1-Finger Touch & Scroll") {
                    GestureToggleRow(
                        title = "1-Finger Drag to Scroll",
                        subtitle = if (cfg.oneFingerScroll) {
                            "Swipe scrolls · Hold 0.26s then slide to drag"
                        } else {
                            "Swipe drags/selects immediately (use 2 fingers to scroll)"
                        },
                        checked = cfg.oneFingerScroll,
                        onCheckedChange = { apply(cfg.copy(oneFingerScroll = it)) },
                    )
                    GestureToggleRow(
                        title = "Long-Press Right Click",
                        subtitle = "Hold 1 finger still (0.65s) to right-click",
                        checked = cfg.longPressRightClick,
                        onCheckedChange = { apply(cfg.copy(longPressRightClick = it)) },
                    )
                    GestureToggleRow(
                        title = "Natural Scroll Direction",
                        subtitle = if (cfg.naturalScroll) "Content follows finger movement" else "Classic inverted wheel direction",
                        checked = cfg.naturalScroll,
                        onCheckedChange = { apply(cfg.copy(naturalScroll = it)) },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Scroll Speed",
                            color = glass.textSecondary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = "${(cfg.scrollSpeed * 100).roundToInt()}%",
                            color = glass.accent,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = GeistMonoFontFamily,
                        )
                    }
                    Slider(
                        value = cfg.scrollSpeed,
                        onValueChange = { apply(cfg.copy(scrollSpeed = (it * 10f).roundToInt() / 10f)) },
                        valueRange = 0.4f..2.5f,
                        modifier = Modifier.height(26.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = glass.accent,
                            activeTrackColor = glass.accent,
                            inactiveTrackColor = glass.glassSubtle,
                        ),
                    )
                }

                HorizontalDivider(color = glass.divider)

                // --- 2-Finger Gestures ---
                GestureSection("2-Finger Tap Action") {
                    GestureChipRow(
                        options = GestureSettings.TAP_ACTION_OPTIONS,
                        selected = cfg.twoFingerTapAction,
                        onSelect = { apply(cfg.copy(twoFingerTapAction = it)) },
                    )
                    GestureToggleRow(
                        title = "Keep Cursor Stationary on 2-Finger Tap",
                        subtitle = if (!cfg.twoFingerTapMoveCursor) {
                            "Cursor stays at its current position (great for right-click)"
                        } else {
                            "Moves cursor to tap point before clicking"
                        },
                        checked = !cfg.twoFingerTapMoveCursor,
                        onCheckedChange = { keepStill -> apply(cfg.copy(twoFingerTapMoveCursor = !keepStill)) },
                    )
                }

                GestureSection("2-Finger Drag / Scroll") {
                    GestureChipRow(
                        options = GestureSettings.DRAG2_OPTIONS,
                        selected = cfg.twoFingerDragAction,
                        onSelect = { apply(cfg.copy(twoFingerDragAction = it)) },
                    )
                }

                HorizontalDivider(color = glass.divider)

                // --- 3-Finger & 4-Finger Gestures ---
                GestureSection("3-Finger Tap Action") {
                    GestureChipRow(
                        options = GestureSettings.TAP_ACTION_OPTIONS,
                        selected = cfg.threeFingerTapAction,
                        onSelect = { apply(cfg.copy(threeFingerTapAction = it)) },
                    )
                }

                GestureSection("3-Finger Swipe Action") {
                    GestureChipRow(
                        options = GestureSettings.SWIPE3_OPTIONS,
                        selected = cfg.threeFingerSwipeAction,
                        onSelect = { apply(cfg.copy(threeFingerSwipeAction = it)) },
                    )
                }

                GestureSection("4-Finger Tap Action") {
                    GestureChipRow(
                        options = GestureSettings.TAP_ACTION_OPTIONS,
                        selected = cfg.fourFingerTapAction,
                        onSelect = { apply(cfg.copy(fourFingerTapAction = it)) },
                    )
                }

                HorizontalDivider(color = glass.divider)

                // --- FPS HUD Bar Visibility ---
                GestureSection("Hidden FPS Bar Behavior") {
                    GestureChipRow(
                        options = GestureSettings.HUD_HIDE_OPTIONS,
                        selected = cfg.hudHideMode,
                        onSelect = { apply(cfg.copy(hudHideMode = it)) },
                    )
                    Text(
                        text = if (cfg.hudHideMode == GestureSettings.HUD_HIDE_TRULY_HIDDEN) {
                            "Zero corner tap area when hidden — corners stay 100% clickable. Use Back gesture or your Toggle HUD gesture to open controls."
                        } else {
                            "Shows a slim handle at the top-right corner when hidden."
                        },
                        color = glass.textMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    GestureToggleRow(
                        title = "Start Stream with HUD Hidden",
                        subtitle = "Automatically hide the FPS pill on connect",
                        checked = cfg.startHudHidden,
                        onCheckedChange = { apply(cfg.copy(startHudHidden = it)) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GestureSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            color = glass.textPrimary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        content()
    }
}

@Composable
private fun GestureChipRow(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { (id, label) ->
            val isSelected = selected == id
            val src = remember { MutableInteractionSource() }
            LiquidInnerSurface(
                cornerRadius = 999.dp,
                accentSelected = isSelected,
                interactionSource = src,
                modifier = Modifier
                    .height(30.dp)
                    .clickable(
                        interactionSource = src,
                        indication = null,
                        onClick = { onSelect(id) },
                    ),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (isSelected) glass.onAccent else glass.textSecondary,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun GestureToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(glass.glassSubtle.copy(alpha = 0.55f))
            .border(0.6.dp, glass.hairline.copy(alpha = 0.25f), RoundedCornerShape(12.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 10.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = title,
                color = glass.textPrimary,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = subtitle,
                color = glass.textMuted,
                style = MaterialTheme.typography.labelSmall,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun GesturePillButton(
    label: String,
    accent: Boolean,
    onClick: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val src = remember { MutableInteractionSource() }
    LiquidInnerSurface(
        cornerRadius = 999.dp,
        accentSelected = accent,
        interactionSource = src,
        modifier = Modifier
            .height(32.dp)
            .clickable(
                interactionSource = src,
                indication = null,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = if (accent) glass.onAccent else glass.textSecondary,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

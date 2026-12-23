package com.ard.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.ard.client.LocalLiquidGlass
import com.ard.client.gesture.ActionType
import com.ard.client.gesture.Binding
import com.ard.client.gesture.Gesture
import com.ard.client.gesture.GestureGroup
import com.ard.client.gesture.GestureSettings
import com.ard.client.gesture.Keys
import com.ard.client.gesture.Shortcut
import kotlin.math.roundToInt

/** Which dialog the gesture page has open. Held by the caller so dialogs can cover the whole screen. */
@Stable
class GestureEditorState {
    var editing by mutableStateOf<Gesture?>(null)
    var confirmReset by mutableStateOf(false)
    val dialogOpen get() = editing != null || confirmReset

    fun close() {
        editing = null
        confirmReset = false
    }
}

/**
 * Every gesture with its current action, plus feel and behaviour settings. Used both on the home
 * screen and on top of a running stream; pair it with [GestureSettingsDialogs] at the screen root.
 */
@Composable
fun GestureSettingsScreen(
    state: GestureEditorState,
    settings: GestureSettings,
    onChange: (GestureSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    val apply: (GestureSettings) -> Unit = { onChange(it.coerced()) }

    BoxWithConstraints(modifier.fillMaxSize()) {
        if (maxWidth >= 820.dp) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(
                    Modifier.weight(1.35f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    BindingList(settings) { state.editing = it }
                }
                Column(
                    Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Tuning(settings, apply) { state.confirmReset = true }
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BindingList(settings) { state.editing = it }
                Tuning(settings, apply) { state.confirmReset = true }
            }
        }
    }
}

@Composable
fun GestureSettingsDialogs(
    state: GestureEditorState,
    settings: GestureSettings,
    onChange: (GestureSettings) -> Unit,
) {
    val apply: (GestureSettings) -> Unit = { onChange(it.coerced()) }
    state.editing?.let { gesture ->
        ActionPicker(
            gesture = gesture,
            current = settings.binding(gesture),
            onPick = {
                apply(settings.with(gesture, it))
                state.close()
            },
            onDismiss = state::close,
        )
    }

    if (state.confirmReset) {
        Modal(
            title = "Reset all gestures?",
            onDismiss = state::close,
            maxWidth = 420,
            footer = {
                ArdButton("Cancel", state::close)
                ArdButton("Reset", {
                    apply(GestureSettings())
                    state.close()
                }, kind = ButtonKind.DANGER)
            },
        ) {
            Text(
                "Every gesture and slider goes back to its default.",
                color = LocalLiquidGlass.current.textSecondary,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun BindingList(settings: GestureSettings, onEdit: (Gesture) -> Unit) {
    val glass = LocalLiquidGlass.current
    for (group in GestureGroup.entries) {
        val visible = Gesture.entries.filter { gesture ->
            gesture.group == group &&
                (gesture.swipeParent == null || settings.binding(gesture.swipeParent!!).type == ActionType.SWIPES)
        }
        Panel(Modifier.fillMaxWidth()) {
            Text(
                group.title,
                color = glass.textSecondary,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 4.dp),
            )
            visible.forEachIndexed { index, gesture ->
                if (index > 0) HorizontalDivider(color = glass.divider, modifier = Modifier.padding(horizontal = 16.dp))
                GestureRow(gesture, settings.binding(gesture)) { onEdit(gesture) }
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@Composable
private fun GestureRow(gesture: Gesture, binding: Binding, onClick: () -> Unit) {
    val glass = LocalLiquidGlass.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(gesture.title, color = glass.textPrimary, style = MaterialTheme.typography.bodyMedium)
            Text(gesture.hint, color = glass.textMuted, style = MaterialTheme.typography.labelSmall)
        }
        val off = binding.type == ActionType.NONE
        Box(
            Modifier
                .widthIn(max = 220.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (off) glass.innerFill else glass.accentSoft)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Text(
                binding.label,
                color = if (off) glass.textMuted else glass.accent,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun Tuning(s: GestureSettings, apply: (GestureSettings) -> Unit, onReset: () -> Unit) {
    fun tenth(v: Float) = (v * 10).roundToInt() / 10f
    fun step(v: Float, size: Int) = (v / size).roundToInt() * size

    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Section("Scrolling and pointer") {
                ToggleRow("Natural scrolling", "Content follows your fingers", s.naturalScroll) {
                    apply(s.copy(naturalScroll = it))
                }
                SliderRow("Scroll speed", "${(s.scrollSpeed * 100).roundToInt()}%", s.scrollSpeed, 0.4f..2.5f) {
                    apply(s.copy(scrollSpeed = tenth(it)))
                }
                SliderRow("Trackpad pointer speed", "${tenth(s.pointerSpeed)}×", s.pointerSpeed, 0.6f..3.0f) {
                    apply(s.copy(pointerSpeed = tenth(it)))
                }
                SliderRow("Maximum zoom", "${tenth(s.maxZoom)}×", s.maxZoom, 2f..6f) {
                    apply(s.copy(maxZoom = (it * 2).roundToInt() / 2f))
                }
            }
        }
    }
    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Section("Timing") {
                SliderRow("Double-tap window", "${s.doubleTapMs} ms", s.doubleTapMs.toFloat(), 150f..600f) {
                    apply(s.copy(doubleTapMs = step(it, 10)))
                }
                SliderRow("Hold before dragging", "${s.holdDragMs} ms", s.holdDragMs.toFloat(), 120f..600f) {
                    apply(s.copy(holdDragMs = step(it, 10)))
                }
                SliderRow("Long press", "${s.longPressMs} ms", s.longPressMs.toFloat(), 300f..1500f) {
                    apply(s.copy(longPressMs = step(it, 10)))
                }
            }
        }
    }
    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Section("Behaviour") {
                ToggleRow(
                    "Two-finger tap moves the pointer",
                    "Off: clicks where the pointer already is",
                    s.twoFingerTapMovesCursor,
                ) { apply(s.copy(twoFingerTapMovesCursor = it)) }
                ToggleRow("Start with the status bar hidden", "", s.startHudHidden) {
                    apply(s.copy(startHudHidden = it))
                }
                ToggleRow(
                    "Corner handle when hidden",
                    "Off: the corner stays clickable; use Back or a gesture",
                    s.hudCornerHandle,
                ) { apply(s.copy(hudCornerHandle = it)) }
            }
            ArdButton("Reset to defaults", onReset, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun ActionPicker(
    gesture: Gesture,
    current: Binding,
    onPick: (Binding) -> Unit,
    onDismiss: () -> Unit,
) {
    var editingShortcut by remember { mutableStateOf(current.type == ActionType.SHORTCUT) }
    if (editingShortcut) {
        ShortcutEditor(
            title = "${gesture.group.title} · ${gesture.title}",
            initial = current.shortcut,
            onPick = { onPick(Binding(ActionType.SHORTCUT, it)) },
            onBack = { editingShortcut = false },
            onDismiss = onDismiss,
        )
        return
    }
    val glass = LocalLiquidGlass.current
    Modal(
        title = "${gesture.group.title} · ${gesture.title}",
        subtitle = gesture.hint,
        onDismiss = onDismiss,
        maxWidth = 440,
        footer = { ArdButton("Cancel", onDismiss) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (type in ActionType.forKind(gesture.kind)) {
                val selected = type == current.type
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (selected) glass.accentSoft else glass.innerFill)
                        .clickable {
                            if (type == ActionType.SHORTCUT) editingShortcut = true else onPick(Binding(type))
                        }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        type.title,
                        color = if (selected) glass.accent else glass.textPrimary,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    if (selected) Text("✓", color = glass.accent, style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }
}

@Composable
private fun ShortcutEditor(
    title: String,
    initial: Shortcut?,
    onPick: (Shortcut) -> Unit,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
) {
    var modifiers by remember { mutableIntStateOf(initial?.modifiers ?: 0) }
    var key by remember { mutableStateOf(initial?.key) }
    val preview = key?.let { Shortcut(modifiers, it).label } ?: "Choose a key"

    Modal(
        title = title,
        subtitle = "Keyboard shortcut: $preview",
        onDismiss = onDismiss,
        maxWidth = 620,
        footer = {
            ArdButton("Other actions", onBack)
            ArdButton(
                "Use shortcut",
                { key?.let { onPick(Shortcut(modifiers, it)) } },
                kind = ButtonKind.PRIMARY,
                enabled = key != null,
            )
        },
    ) {
        Section("Hold") {
            ChoiceRow {
                listOf(
                    "Cmd / Super / Win" to Shortcut.MOD_META,
                    "Ctrl" to Shortcut.MOD_CTRL,
                    "Alt / Option" to Shortcut.MOD_ALT,
                    "Shift" to Shortcut.MOD_SHIFT,
                ).forEach { (label, bit) ->
                    Chip(label, modifiers and bit != 0, { modifiers = modifiers xor bit })
                }
            }
        }
        Section("Ready made") {
            ChoiceRow {
                Shortcut.PRESETS.forEach { (label, preset) ->
                    Chip(label, key == preset.key && modifiers == preset.modifiers, {
                        modifiers = preset.modifiers
                        key = preset.key
                    })
                }
            }
        }
        Keys.PICKABLE.forEach { (group, keys) ->
            Section(group) {
                ChoiceRow {
                    keys.forEach { (label, code) ->
                        Chip(label, key == code, { key = code }, Modifier.widthIn(min = 52.dp))
                    }
                }
            }
        }
    }
}

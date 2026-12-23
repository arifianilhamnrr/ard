package com.ard.client.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ard.client.ArdIcons
import com.ard.client.ConnectionProfile
import com.ard.client.GeistMonoFontFamily
import com.ard.client.LocalLiquidGlass
import com.ard.client.StreamStats

/** Everything the on-stream controls show. */
data class HudState(
    val profile: ConnectionProfile,
    val stats: StreamStats,
    val connected: Boolean,
    val status: String,
    val error: String?,
    val zoom: Float,
    val expanded: Boolean,
    val barHidden: Boolean,
    val cornerHandle: Boolean,
    val supportsAudio: Boolean,
    val supportsTabletDevices: Boolean,
    val cameraOn: Boolean,
    val micOn: Boolean,
    val profiles: List<ConnectionProfile>,
)

class HudActions(
    val toggleExpanded: () -> Unit,
    val showBar: (Boolean) -> Unit,
    val toggleKeyboard: () -> Unit,
    val toggleTouchMode: () -> Unit,
    val cycleOrientation: () -> Unit,
    val cycleAudio: () -> Unit,
    val toggleCamera: () -> Unit,
    val toggleMic: () -> Unit,
    val openGestures: () -> Unit,
    val resetZoom: () -> Unit,
    val switchTo: (ConnectionProfile) -> Unit,
    val retry: () -> Unit,
    val exit: () -> Unit,
)

@Composable
fun StreamHud(state: HudState, actions: HudActions) {
    Box(Modifier.fillMaxSize().padding(12.dp)) {
        if (!state.connected) ConnectionCard(state, actions, Modifier.align(Alignment.Center))

        Column(
            modifier = Modifier.align(Alignment.TopEnd),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!state.barHidden) {
                StatusPill(state, actions.toggleExpanded)
            } else if (state.cornerHandle && !state.expanded) {
                Box(
                    Modifier
                        .size(width = 56.dp, height = 28.dp)
                        .clickable {
                            actions.showBar(true)
                            actions.toggleExpanded()
                        },
                    contentAlignment = Alignment.TopEnd,
                ) {
                    Box(Modifier.size(width = 28.dp, height = 4.dp).clip(RoundedCornerShape(2.dp)).background(Color.White.copy(alpha = 0.35f)))
                }
            }
            AnimatedVisibility(visible = state.expanded) { ControlPanel(state, actions) }
        }
    }
}

@Composable
private fun ConnectionCard(state: HudState, actions: HudActions, modifier: Modifier) {
    val glass = LocalLiquidGlass.current
    Panel(modifier.widthIn(max = 420.dp), color = glass.deepSurface.copy(alpha = 0.96f)) {
        Column(
            Modifier.padding(24.dp).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (state.error == null) {
                CircularProgressIndicator(Modifier.size(30.dp), color = glass.accent, strokeWidth = 3.dp)
            } else {
                Icon(ArdIcons.WifiOff, contentDescription = null, tint = glass.statusDanger, modifier = Modifier.size(30.dp))
            }
            Text(
                state.error ?: state.status,
                color = glass.textPrimary,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ArdButton("Back", actions.exit)
                if (state.error != null) ArdButton("Retry", actions.retry, kind = ButtonKind.PRIMARY)
            }
        }
    }
}

@Composable
private fun StatusPill(state: HudState, onClick: () -> Unit) {
    val glass = LocalLiquidGlass.current
    val stats = state.stats
    val temperature = if (stats.cpuTempC > 1f) stats.cpuTempC else stats.gpuTempC
    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(glass.deepSurface.copy(alpha = 0.82f))
            .border(1.dp, glass.divider, RoundedCornerShape(999.dp))
            .clickable(role = Role.Button, onClickLabel = "Stream controls", onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusDot(if (state.connected) glass.statusOnline else glass.statusWarm)
        val parts = buildList {
            if (state.connected) {
                add("${stats.fps} fps")
                if (temperature > 1f) add("${temperature.toInt()}°C")
                if (stats.rttMs > 0) add("${stats.rttMs} ms")
                if (state.zoom > 1.02f) add("${"%.1f".format(state.zoom)}×")
            } else {
                add("Offline")
            }
        }
        Text(parts.joinToString("  "), color = glass.textPrimary, style = MaterialTheme.typography.labelSmall, fontFamily = GeistMonoFontFamily)
        Icon(
            if (state.expanded) ArdIcons.ExpandLess else ArdIcons.Tune,
            contentDescription = "Controls",
            tint = glass.textSecondary,
            modifier = Modifier.size(16.dp),
        )
    }
}

private data class Tile(
    val icon: ImageVector,
    val label: String,
    val active: Boolean = false,
    val danger: Boolean = false,
    val onClick: () -> Unit,
)

@Composable
private fun ControlPanel(state: HudState, actions: HudActions) {
    val glass = LocalLiquidGlass.current
    val profile = state.profile
    val stats = state.stats
    var choosingProfile by remember { mutableStateOf(false) }

    Panel(
        Modifier
            .width(376.dp)
            // Swallow taps between the tiles so they do not reach the remote desktop.
            .clickable(remember { MutableInteractionSource() }, indication = null) {},
        color = glass.deepSurface.copy(alpha = 0.96f),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text(profile.name, color = glass.textPrimary, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val codec = if (stats.codec == "vnc") "Screen Sharing" else stats.codec.uppercase()
                Text(
                    "${stats.width}×${stats.height} · $codec · ${"%.1f".format(stats.bitrateKbps / 1000f)} Mbps",
                    color = glass.textSecondary,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = GeistMonoFontFamily,
                )
                if (stats.cpuTempC > 1f || stats.gpuTempC > 1f) {
                    val thermals = buildList {
                        if (stats.cpuTempC > 1f) add("CPU ${stats.cpuTempC.toInt()}°C")
                        if (stats.gpuTempC > 1f) add("GPU ${stats.gpuTempC.toInt()}°C")
                        if (stats.powerW > 0.1f) add("${stats.powerW.toInt()} W")
                        if (stats.gpuBusyPct > 0) add("GPU load ${stats.gpuBusyPct}%")
                    }
                    Text(thermals.joinToString(" · "), color = glass.textMuted, style = MaterialTheme.typography.labelSmall, fontFamily = GeistMonoFontFamily)
                }
            }

            if (choosingProfile) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.profiles.forEach { p ->
                        ArdButton(
                            p.name,
                            {
                                choosingProfile = false
                                actions.switchTo(p)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            kind = if (p.id == profile.id) ButtonKind.PRIMARY else ButtonKind.SECONDARY,
                        )
                    }
                    ArdButton("Back", { choosingProfile = false }, modifier = Modifier.fillMaxWidth())
                }
                return@Column
            }

            val trackpad = profile.touchMode == "trackpad"
            val tiles = buildList {
                add(Tile(ArdIcons.Keyboard, "Keyboard", onClick = actions.toggleKeyboard))
                add(Tile(if (trackpad) ArdIcons.Mouse else ArdIcons.TouchApp, if (trackpad) "Trackpad" else "Direct touch", onClick = actions.toggleTouchMode))
                add(
                    Tile(
                        ArdIcons.ScreenRotation,
                        when (profile.orientationMode) {
                            "landscape" -> "Landscape"
                            "portrait" -> "Portrait"
                            else -> "Auto rotate"
                        },
                        onClick = actions.cycleOrientation,
                    ),
                )
                if (state.supportsAudio) {
                    val label = when (profile.audioMode) {
                        "off" -> "Muted"
                        "surround51" -> "5.1 sound"
                        "surround71" -> "7.1 sound"
                        else -> "Stereo"
                    }
                    add(Tile(if (profile.audioMode == "off") ArdIcons.VolumeOff else ArdIcons.SurroundSound, label, active = profile.audioMode != "off", onClick = actions.cycleAudio))
                }
                if (state.supportsTabletDevices) {
                    add(Tile(if (state.cameraOn) ArdIcons.Videocam else ArdIcons.VideocamOff, if (state.cameraOn) "Camera on" else "Camera", active = state.cameraOn, onClick = actions.toggleCamera))
                    add(Tile(if (state.micOn) ArdIcons.Mic else ArdIcons.MicOff, if (state.micOn) "Mic on" else "Mic", active = state.micOn, onClick = actions.toggleMic))
                }
                add(Tile(ArdIcons.Tune, "Gestures", onClick = actions.openGestures))
                if (state.zoom > 1.02f) add(Tile(ArdIcons.ZoomIn, "Reset zoom", active = true, onClick = actions.resetZoom))
                add(
                    Tile(
                        if (state.barHidden) ArdIcons.Visibility else ArdIcons.VisibilityOff,
                        if (state.barHidden) "Show bar" else "Hide bar",
                        onClick = { actions.showBar(state.barHidden) },
                    ),
                )
                if (state.profiles.size > 1) add(Tile(ArdIcons.Layers, "Switch", onClick = { choosingProfile = true }))
                add(Tile(ArdIcons.PowerSettingsNew, "Disconnect", danger = true, onClick = actions.exit))
            }
            tiles.chunked(3).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { tile -> HudTile(tile, Modifier.weight(1f)) }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun HudTile(tile: Tile, modifier: Modifier) {
    val glass = LocalLiquidGlass.current
    val background = when {
        tile.danger -> glass.statusDangerSoft
        tile.active -> glass.accentSoft
        else -> glass.innerFill
    }
    val color = when {
        tile.danger -> glass.statusDanger
        tile.active -> glass.accent
        else -> glass.textPrimary
    }
    Column(
        modifier = modifier
            .height(72.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(background)
            .clickable(role = Role.Button, onClick = tile.onClick)
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Icon(tile.icon, contentDescription = null, tint = color, modifier = Modifier.size(22.dp))
        Text(tile.label, color = color, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

/** The gesture page as an overlay on a running stream. */
@Composable
fun StreamGestureOverlay(
    editor: GestureEditorState,
    settings: com.ard.client.gesture.GestureSettings,
    onChange: (com.ard.client.gesture.GestureSettings) -> Unit,
    onClose: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Box(
        Modifier
            .fillMaxSize()
            .background(glass.dialogScrim)
            .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClose)
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Panel(
            Modifier
                .widthIn(max = 1040.dp)
                .fillMaxSize()
                .clickable(remember { MutableInteractionSource() }, indication = null) {},
            color = glass.canvasBase,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Gestures", color = glass.textPrimary, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                ArdButton("Done", onClose, kind = ButtonKind.PRIMARY)
            }
            HorizontalDivider(color = glass.divider)
            GestureSettingsScreen(editor, settings, onChange, Modifier.weight(1f).padding(14.dp))
        }
    }
    GestureSettingsDialogs(editor, settings, onChange)
}

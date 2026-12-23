package com.ard.client.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ard.client.ConnectionProfile
import com.ard.client.ConnectionProfile.Companion.PROTOCOL_ARD
import com.ard.client.ConnectionProfile.Companion.PROTOCOL_SUNSHINE
import com.ard.client.ConnectionProfile.Companion.PROTOCOL_VNC
import com.ard.client.LocalLiquidGlass
import com.ard.client.PairedHost
import com.ard.client.vnc.CommandKey
import kotlin.math.abs
import kotlin.math.roundToInt

fun protocolTitle(protocol: String): String = when (protocol) {
    PROTOCOL_SUNSHINE -> "Sunshine"
    PROTOCOL_VNC -> "Mac Screen Sharing"
    else -> "ARD Host"
}

private fun protocolDescription(protocol: String): String = when (protocol) {
    PROTOCOL_SUNSHINE -> "Pair with a PIN. Low-latency streaming from a Sunshine server on Windows, Linux or macOS."
    PROTOCOL_VNC -> "Built into macOS, nothing to install. Log in with your Mac account to see and control the screen."
    else -> "The ARD app for Linux or macOS. Use the tablet as a second display over USB or Wi-Fi."
}

/** Sensible starting values for a new connection of each kind. */
fun newProfile(protocol: String): ConnectionProfile = when (protocol) {
    PROTOCOL_SUNSHINE -> ConnectionProfile(
        name = "Sunshine", protocol = protocol, connectionType = "wifi", host = "", port = 47989,
        fps = 60, bitrateKbps = 20_000, codec = "hevc", displayScale = 1.0f, audioMuteHost = true,
    )
    PROTOCOL_VNC -> ConnectionProfile(
        name = "My Mac", protocol = protocol, connectionType = "wifi", host = "", port = 5900,
        audioMode = "off", touchMode = "direct",
    )
    else -> ConnectionProfile()
}

@Composable
fun ProtocolPicker(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val glass = LocalLiquidGlass.current
    Modal(
        title = "Add a connection",
        onDismiss = onDismiss,
        maxWidth = 520,
        footer = { ArdButton("Cancel", onDismiss) },
    ) {
        for (protocol in listOf(PROTOCOL_ARD, PROTOCOL_SUNSHINE, PROTOCOL_VNC)) {
            Panel(Modifier.fillMaxWidth(), color = glass.innerFill) {
                Column(
                    Modifier.padding(16.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(protocolTitle(protocol), color = glass.textPrimary, style = MaterialTheme.typography.titleMedium)
                    Text(protocolDescription(protocol), color = glass.textSecondary, style = MaterialTheme.typography.bodySmall)
                    ArdButton("Choose ${protocolTitle(protocol)}", { onPick(protocol) }, kind = ButtonKind.PRIMARY)
                }
            }
        }
    }
}

/** Create or edit one connection. Only the settings the protocol actually honours are shown. */
@Composable
fun ConnectionEditor(
    initial: ConnectionProfile,
    initialPassword: String,
    pairedHosts: List<PairedHost>,
    sunshinePaired: (ConnectionProfile) -> Boolean,
    onPairSunshine: (ConnectionProfile) -> Unit,
    onPairArd: (ConnectionProfile) -> Unit,
    onSave: (ConnectionProfile, password: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val protocol = initial.protocol
    var draft by remember(initial) { mutableStateOf(initial) }
    var portText by remember(initial) { mutableStateOf(initial.port.toString()) }
    var widthText by remember(initial) { mutableStateOf(initial.width.toString()) }
    var heightText by remember(initial) { mutableStateOf(initial.height.toString()) }
    var password by remember(initial) { mutableStateOf(initialPassword) }

    fun result(): ConnectionProfile {
        val fallbackPort = newProfile(protocol).port
        return draft.copy(
            name = draft.name.ifBlank { protocolTitle(protocol) },
            host = draft.host.trim().ifEmpty { if (protocol == PROTOCOL_ARD) "127.0.0.1" else "" },
            port = portText.toIntOrNull()?.coerceIn(1, 65535) ?: fallbackPort,
            username = draft.username.trim(),
            width = widthText.toIntOrNull()?.coerceIn(640, 4096) ?: 1920,
            height = heightText.toIntOrNull()?.coerceIn(480, 4096) ?: 1200,
        )
    }

    val complete = protocol == PROTOCOL_ARD || draft.host.isNotBlank()

    Modal(
        title = if (initial.id.isEmpty()) "New ${protocolTitle(protocol)} connection" else "Edit ${initial.name}",
        onDismiss = onDismiss,
        maxWidth = 620,
        footer = {
            ArdButton("Cancel", onDismiss)
            ArdButton("Save", { onSave(result(), password) }, kind = ButtonKind.PRIMARY, enabled = complete)
        },
    ) {
        Field("Name", draft.name, { draft = draft.copy(name = it) }, Modifier.fillMaxWidth())

        if (protocol == PROTOCOL_ARD) {
            Section("Link") {
                ChoiceRow {
                    Chip("USB cable", draft.connectionType == "usb", {
                        draft = draft.copy(connectionType = "usb", hostId = "", hostName = "", host = "127.0.0.1")
                    })
                    Chip("Wi-Fi", draft.connectionType == "wifi", {
                        val first = pairedHosts.firstOrNull()
                        draft = if (draft.host == "127.0.0.1" && first != null) {
                            portText = first.port.toString()
                            draft.copy(connectionType = "wifi", hostId = first.hostId, hostName = first.hostName, host = first.lastIp)
                        } else {
                            draft.copy(connectionType = "wifi", host = if (draft.host == "127.0.0.1") "" else draft.host)
                        }
                    })
                }
            }
            if (draft.connectionType == "wifi" && pairedHosts.isNotEmpty()) {
                Section("Paired computer", hint = "A paired computer is found again after its IP address changes.") {
                    ChoiceRow {
                        pairedHosts.forEach { ph ->
                            Chip(ph.hostName, draft.hostId == ph.hostId, {
                                portText = ph.port.toString()
                                draft = draft.copy(hostId = ph.hostId, hostName = ph.hostName, host = ph.lastIp)
                            })
                        }
                        Chip("Other address", draft.hostId.isEmpty(), { draft = draft.copy(hostId = "", hostName = "") })
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Field(
                if (protocol == PROTOCOL_ARD) "Host address" else "Computer address",
                draft.host,
                { draft = draft.copy(host = it) },
                Modifier.weight(2.4f),
                placeholder = "192.168.1.10",
                mono = true,
            )
            Field("Port", portText, { portText = it.filter(Char::isDigit) }, Modifier.weight(1f), keyboard = KeyboardType.Number, mono = true)
        }

        if (protocol == PROTOCOL_ARD && draft.connectionType == "wifi" && draft.hostId.isEmpty()) {
            ArdButton("Pair this computer with its PIN", { onPairArd(result()) })
        }

        if (protocol == PROTOCOL_SUNSHINE) {
            val paired = sunshinePaired(result())
            Section("Pairing") {
                Text(
                    if (paired) "Paired. The tablet's certificate is trusted by this computer."
                    else "Not paired yet. You will type a PIN into Sunshine's web page once.",
                    color = if (paired) glass.statusOnline else glass.statusWarm,
                    style = MaterialTheme.typography.bodySmall,
                )
                ArdButton(
                    if (paired) "Pair again" else "Pair with PIN",
                    { onPairSunshine(result()) },
                    kind = if (paired) ButtonKind.SECONDARY else ButtonKind.PRIMARY,
                    enabled = draft.host.isNotBlank(),
                )
            }
            Field(
                "App to start",
                draft.appName,
                { draft = draft.copy(appName = it, appId = 0) },
                Modifier.fillMaxWidth(),
                placeholder = "Desktop",
            )
        }

        if (protocol == PROTOCOL_VNC) {
            Section(
                "Mac account",
                hint = "On the Mac: System Settings → General → Sharing → turn on Screen Sharing (or Remote Management). " +
                    "Leave the user name empty only if you set a VNC viewer password there.",
            ) {
                Field("User name", draft.username, { draft = draft.copy(username = it) }, Modifier.fillMaxWidth())
                Field("Password", password, { password = it }, Modifier.fillMaxWidth(), password = true)
            }
            Section("Command key is sent as", hint = "If ⌘ shortcuts act like Option (or nothing), pick another.") {
                ChoiceRow {
                    CommandKey.entries.forEach { key ->
                        Chip(key.title, draft.commandKey == key.id, { draft = draft.copy(commandKey = key.id) })
                    }
                }
            }
        } else {
            Section("Resolution") {
                ChoiceRow {
                    Chip("Match the tablet", draft.resolutionMode == "match_tablet", { draft = draft.copy(resolutionMode = "match_tablet") })
                    Chip("Custom", draft.resolutionMode == "custom", { draft = draft.copy(resolutionMode = "custom") })
                }
                if (draft.resolutionMode == "custom") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Field("Width", widthText, { widthText = it.filter(Char::isDigit) }, Modifier.weight(1f), keyboard = KeyboardType.Number, mono = true)
                        Field("Height", heightText, { heightText = it.filter(Char::isDigit) }, Modifier.weight(1f), keyboard = KeyboardType.Number, mono = true)
                    }
                }
            }
        }

        Section("Orientation") {
            ChoiceRow {
                listOf("auto" to "Follow the tablet", "landscape" to "Landscape", "portrait" to "Portrait").forEach { (id, label) ->
                    Chip(label, draft.orientationMode == id, { draft = draft.copy(orientationMode = id) })
                }
            }
        }

        if (protocol != PROTOCOL_VNC) {
            Section("Frame rate") {
                ChoiceRow {
                    listOf(30, 48, 60, 90).forEach { rate ->
                        Chip("$rate fps", draft.fps == rate, { draft = draft.copy(fps = rate) })
                    }
                }
            }
            SliderRow(
                "Bitrate",
                "${(draft.bitrateKbps / 1000f).roundToInt()} Mbps",
                (draft.bitrateKbps / 1000f).coerceIn(2f, 80f),
                2f..80f,
            ) { draft = draft.copy(bitrateKbps = it.roundToInt() * 1000) }
            Section("Video codec") {
                ChoiceRow {
                    Chip("HEVC", draft.codec == "hevc", { draft = draft.copy(codec = "hevc") })
                    Chip("H.264", draft.codec == "h264", { draft = draft.copy(codec = "h264") })
                }
            }
        }

        if (protocol == PROTOCOL_ARD) {
            Section("Display scale") {
                ChoiceRow {
                    listOf(1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                        Chip("$s×", abs(draft.displayScale - s) < 0.05f, { draft = draft.copy(displayScale = s) })
                    }
                }
            }
        }

        if (protocol != PROTOCOL_VNC) {
            Section("Sound on the tablet") {
                ChoiceRow {
                    val modes = if (protocol == PROTOCOL_ARD) {
                        listOf("off" to "Off", "stereo" to "Stereo", "surround51" to "5.1", "surround71" to "7.1")
                    } else {
                        listOf("off" to "Off", "stereo" to "Stereo")
                    }
                    modes.forEach { (id, label) ->
                        Chip(label, draft.audioMode == id, { draft = draft.copy(audioMode = id) })
                    }
                }
                if (draft.audioMode != "off") {
                    ToggleRow("Mute the computer while streaming", "", draft.audioMuteHost) {
                        draft = draft.copy(audioMuteHost = it)
                    }
                }
            }
        }

        Section("Touch", hint = "Direct: the pointer goes where you touch. Trackpad: your finger nudges it.") {
            ChoiceRow {
                Chip("Direct touch", draft.touchMode == "direct", { draft = draft.copy(touchMode = "direct") })
                Chip("Trackpad", draft.touchMode == "trackpad", { draft = draft.copy(touchMode = "trackpad") })
            }
        }
    }
}

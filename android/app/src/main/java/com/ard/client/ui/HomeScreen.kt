package com.ard.client.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ard.client.ArdCore
import com.ard.client.ArdIcons
import com.ard.client.ConnectionProfile
import com.ard.client.ConnectionProfile.Companion.PROTOCOL_ARD
import com.ard.client.ConnectionProfile.Companion.PROTOCOL_SUNSHINE
import com.ard.client.ConnectionProfile.Companion.PROTOCOL_VNC
import com.ard.client.DiscoveredHost
import com.ard.client.GeistMonoFontFamily
import com.ard.client.LiquidBackdropContainer
import com.ard.client.LiquidGlassSurface
import com.ard.client.LocalLiquidGlass
import com.ard.client.NearbyServer
import com.ard.client.gesture.GestureSettings
import com.ard.client.gesture.GestureStore
import com.ard.client.moonlight.SunshineStore
import com.ard.client.vnc.CredentialStore
import kotlin.concurrent.thread
import kotlinx.coroutines.launch

private enum class Page(val title: String, val icon: ImageVector) {
    CONNECTIONS("Connections", ArdIcons.Monitor),
    GESTURES("Gestures", ArdIcons.TouchApp),
}

@Composable
fun HomeScreen(
    versionLabel: String,
    screenSummary: String,
    deviceName: String,
    mdnsTick: Int,
    nearby: List<NearbyServer>,
    onConnect: (ConnectionProfile) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    fun toast(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    val sunshineStore = remember { SunshineStore(context.filesDir) }
    val credentials = remember { CredentialStore(context) }

    var page by remember { mutableStateOf(Page.CONNECTIONS) }
    var profiles by remember { mutableStateOf(ArdCore.listProfiles()) }
    var pairedHosts by remember { mutableStateOf(ArdCore.listPairedHosts()) }
    var discovered by remember { mutableStateOf<List<DiscoveredHost>>(emptyList()) }
    var sunshineHosts by remember { mutableStateOf(sunshineStore.list()) }
    var scanning by remember { mutableStateOf(false) }
    var gestures by remember { mutableStateOf(GestureStore.load(context)) }
    val gestureEditor = remember { GestureEditorState() }
    fun updateGestures(next: GestureSettings) {
        gestures = next
        GestureStore.save(context, next)
    }

    var choosingProtocol by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ConnectionProfile?>(null) }
    var ardPairing by remember { mutableStateOf<PairDraft?>(null) }
    var sunshinePairing by remember { mutableStateOf<ConnectionProfile?>(null) }
    var connectAfterPairing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ConnectionProfile?>(null) }

    fun scan(durationMs: Int) {
        if (scanning) return
        scanning = true
        thread(name = "ard-lan-scan") {
            discovered = ArdCore.discoverHosts(durationMs)
            pairedHosts = ArdCore.listPairedHosts()
            scanning = false
        }
    }

    LaunchedEffect(page) {
        if (page == Page.GESTURES) gestures = GestureStore.load(context)
    }

    LaunchedEffect(mdnsTick) {
        if (mdnsTick == 0) {
            scan(1200)
        } else {
            thread(name = "ard-mdns-sync") {
                discovered = ArdCore.discoverHosts(260)
                pairedHosts = ArdCore.listPairedHosts()
            }
        }
    }

    fun save(profile: ConnectionProfile, password: String? = null): ConnectionProfile {
        val named = if (profile.id.isEmpty()) profile.copy(id = "profile-${System.currentTimeMillis()}") else profile
        profiles = ArdCore.saveProfile(named)
        if (password != null && named.protocol == PROTOCOL_VNC) credentials.setPassword(named.id, password)
        return named
    }

    fun sunshinePaired(p: ConnectionProfile) =
        sunshineHosts.any { (p.hostId.isNotEmpty() && it.uniqueId == p.hostId) || (it.address == p.host && it.httpPort == p.port) }

    fun connect(profile: ConnectionProfile) {
        if (profile.protocol == PROTOCOL_SUNSHINE && !sunshinePaired(profile)) {
            connectAfterPairing = true
            sunshinePairing = profile
        } else {
            onConnect(profile)
        }
    }

    // Servers on the network that no saved connection points at yet.
    val knownAddresses = profiles.map { it.protocol to it.host }.toSet()
    val newServers = nearby.filter { (it.protocol to it.address) !in knownAddresses }
    val newArdHosts = discovered.filter { !it.paired }

    val wide = LocalConfiguration.current.screenWidthDp >= 840

    LiquidBackdropContainer(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val body: @Composable (Modifier) -> Unit = { modifier ->
                when (page) {
                    Page.CONNECTIONS -> ConnectionsPage(
                        modifier = modifier,
                        profiles = profiles,
                        newArdHosts = newArdHosts,
                        newServers = newServers,
                        scanning = scanning,
                        sunshinePaired = ::sunshinePaired,
                        onScan = { scan(1800) },
                        onAdd = { choosingProtocol = true },
                        onConnect = ::connect,
                        onEdit = { editing = it },
                        onDuplicate = {
                            profiles = ArdCore.duplicateProfile(it.id)
                            toast("Connection duplicated")
                        },
                        onDelete = { deleting = it },
                        onPairArd = { ardPairing = PairDraft(it.hostName, it.ip, it.port) },
                        onSetUp = { server ->
                            editing = newProfile(server.protocol).copy(name = server.name, host = server.address, port = server.port)
                        },
                    )
                    Page.GESTURES -> GesturesPage(modifier, gestureEditor, gestures, ::updateGestures)
                }
            }

            if (wide) {
                Row(Modifier.fillMaxSize().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    NavigationColumn(versionLabel, screenSummary, page) { page = it }
                    body(Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    NavigationBarRow(versionLabel, page) { page = it }
                    body(Modifier.weight(1f).fillMaxWidth())
                }
            }

            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(16.dp))
        }

        // ---- dialogs ----

        if (gestureEditor.dialogOpen) BackHandler { gestureEditor.close() }
        GestureSettingsDialogs(gestureEditor, gestures, ::updateGestures)

        if (choosingProtocol) {
            BackHandler { choosingProtocol = false }
            ProtocolPicker(
                onPick = {
                    choosingProtocol = false
                    editing = newProfile(it)
                },
                onDismiss = { choosingProtocol = false },
            )
        }

        editing?.let { draft ->
            BackHandler { editing = null }
            ConnectionEditor(
                initial = draft,
                initialPassword = remember(draft.id) { if (draft.id.isEmpty()) "" else credentials.password(draft.id) },
                pairedHosts = pairedHosts,
                sunshinePaired = ::sunshinePaired,
                onPairSunshine = {
                    connectAfterPairing = false
                    sunshinePairing = it
                },
                onPairArd = { ardPairing = PairDraft(it.hostName, it.host, it.port) },
                onSave = { profile, password ->
                    save(profile, password)
                    editing = null
                    toast("Connection saved")
                },
                onDismiss = { editing = null },
            )
        }

        ardPairing?.let { draft ->
            BackHandler { ardPairing = null }
            ArdPairDialog(
                initial = draft,
                deviceName = deviceName,
                onDismiss = { ardPairing = null },
                onPaired = { message ->
                    ardPairing = null
                    editing = null
                    pairedHosts = ArdCore.listPairedHosts()
                    profiles = ArdCore.listProfiles()
                    scan(800)
                    toast(message)
                },
            )
        }

        sunshinePairing?.let { draft ->
            BackHandler { sunshinePairing = null }
            SunshinePairDialog(
                address = draft.host,
                port = draft.port,
                deviceName = deviceName,
                onDismiss = { sunshinePairing = null },
                onPaired = { host ->
                    sunshinePairing = null
                    editing = null
                    sunshineHosts = sunshineStore.list()
                    val name = draft.name.takeUnless { it.isBlank() || it == "Sunshine" } ?: host.name
                    val saved = save(draft.copy(name = name, hostId = host.uniqueId, hostName = host.name))
                    toast("Paired with ${host.name}")
                    if (connectAfterPairing) onConnect(saved)
                },
            )
        }

        deleting?.let { profile ->
            BackHandler { deleting = null }
            val glass = LocalLiquidGlass.current
            Modal(
                title = "Delete ${profile.name}?",
                onDismiss = { deleting = null },
                maxWidth = 440,
                footer = {
                    ArdButton("Cancel", { deleting = null })
                    ArdButton("Delete", {
                        profiles = ArdCore.deleteProfile(profile.id)
                        credentials.setPassword(profile.id, "")
                        // Forget the pairing too once nothing else uses that computer.
                        val stillUsed = profiles.any { it.hostId == profile.hostId && it.protocol == profile.protocol }
                        if (profile.hostId.isNotEmpty() && !stillUsed) {
                            if (profile.protocol == PROTOCOL_ARD) pairedHosts = ArdCore.deletePairedHost(profile.hostId)
                            if (profile.protocol == PROTOCOL_SUNSHINE) {
                                sunshineStore.remove(profile.hostId)
                                sunshineHosts = sunshineStore.list()
                            }
                        }
                        deleting = null
                        toast("Connection deleted")
                    }, kind = ButtonKind.DANGER)
                },
            ) {
                Text(
                    "This removes the saved connection. If no other connection uses this computer, its pairing is forgotten too.",
                    color = glass.textSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun Brand(versionLabel: String) {
    val glass = LocalLiquidGlass.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(glass.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            Icon(ArdIcons.Monitor, contentDescription = null, tint = glass.accent, modifier = Modifier.size(22.dp))
        }
        Column {
            Text("ARD Display", color = glass.textPrimary, style = MaterialTheme.typography.titleLarge)
            Text(versionLabel, color = glass.textMuted, style = MaterialTheme.typography.labelSmall, fontFamily = GeistMonoFontFamily)
        }
    }
}

@Composable
private fun NavItem(page: Page, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val glass = LocalLiquidGlass.current
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) glass.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val color = if (selected) glass.accent else glass.textSecondary
        Icon(page.icon, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
        Text(page.title, color = color, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun NavigationColumn(versionLabel: String, screenSummary: String, page: Page, onSelect: (Page) -> Unit) {
    val glass = LocalLiquidGlass.current
    LiquidGlassSurface(cornerRadius = 24.dp, modifier = Modifier.width(232.dp).fillMaxHeight()) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Brand(versionLabel)
            Spacer(Modifier.height(14.dp))
            Page.entries.forEach { NavItem(it, it == page, Modifier.fillMaxWidth()) { onSelect(it) } }
            Spacer(Modifier.weight(1f))
            Text("This tablet", color = glass.textMuted, style = MaterialTheme.typography.labelSmall)
            Text(screenSummary, color = glass.textSecondary, style = MaterialTheme.typography.labelSmall, fontFamily = GeistMonoFontFamily)
        }
    }
}

@Composable
private fun NavigationBarRow(versionLabel: String, page: Page, onSelect: (Page) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Brand(versionLabel)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Page.entries.forEach { NavItem(it, it == page) { onSelect(it) } }
        }
    }
}

@Composable
private fun PageTitle(title: String, subtitle: String) {
    val glass = LocalLiquidGlass.current
    Column {
        Text(title, color = glass.textPrimary, style = MaterialTheme.typography.headlineSmall)
        Text(subtitle, color = glass.textMuted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun GesturesPage(
    modifier: Modifier,
    editor: GestureEditorState,
    settings: GestureSettings,
    onChange: (GestureSettings) -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        PageTitle("Gestures", "Tap a gesture to choose what it does. Changes are saved right away.")
        GestureSettingsScreen(editor, settings, onChange, Modifier.weight(1f))
    }
}

@Composable
private fun ConnectionsPage(
    modifier: Modifier,
    profiles: List<ConnectionProfile>,
    newArdHosts: List<DiscoveredHost>,
    newServers: List<NearbyServer>,
    scanning: Boolean,
    sunshinePaired: (ConnectionProfile) -> Boolean,
    onScan: () -> Unit,
    onAdd: () -> Unit,
    onConnect: (ConnectionProfile) -> Unit,
    onEdit: (ConnectionProfile) -> Unit,
    onDuplicate: (ConnectionProfile) -> Unit,
    onDelete: (ConnectionProfile) -> Unit,
    onPairArd: (DiscoveredHost) -> Unit,
    onSetUp: (NearbyServer) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val buttons: @Composable () -> Unit = {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ArdButton(if (scanning) "Scanning" else "Scan", onScan, icon = ArdIcons.WifiFind, busy = scanning)
                    ArdButton("Add connection", onAdd, kind = ButtonKind.PRIMARY, icon = ArdIcons.Add)
                }
            }
            if (maxWidth >= 560.dp) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { PageTitle("Connections", "${profiles.size} saved") }
                    buttons()
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PageTitle("Connections", "${profiles.size} saved")
                    buttons()
                }
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 280.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (newArdHosts.isNotEmpty() || newServers.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Panel(Modifier.fillMaxWidth()) {
                        Text(
                            "Found on this network",
                            color = glass.textSecondary,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.padding(start = 16.dp, top = 14.dp, bottom = 6.dp),
                        )
                        newArdHosts.forEach { host ->
                            FoundRow(host.hostName, "ARD Host · ${host.ip}:${host.port}", "Pair") { onPairArd(host) }
                        }
                        newServers.forEach { server ->
                            FoundRow(server.name, "${protocolTitle(server.protocol)} · ${server.address}", "Set up") { onSetUp(server) }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
            if (profiles.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "No connections yet. Add one to get started.",
                        color = glass.textMuted,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            items(profiles, key = { it.id }) { profile ->
                ConnectionCard(
                    profile = profile,
                    needsPairing = profile.protocol == PROTOCOL_SUNSHINE && !sunshinePaired(profile),
                    onConnect = { onConnect(profile) },
                    onEdit = { onEdit(profile) },
                    onDuplicate = { onDuplicate(profile) },
                    onDelete = { onDelete(profile) },
                )
            }
        }
    }
}

@Composable
private fun FoundRow(name: String, detail: String, action: String, onClick: () -> Unit) {
    val glass = LocalLiquidGlass.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        StatusDot(glass.statusOnline)
        Column(Modifier.weight(1f)) {
            Text(name, color = glass.textPrimary, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = glass.textMuted, style = MaterialTheme.typography.labelSmall, fontFamily = GeistMonoFontFamily)
        }
        ArdButton(action, onClick)
    }
}

@Composable
private fun ConnectionCard(
    profile: ConnectionProfile,
    needsPairing: Boolean,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    var menuOpen by remember { mutableStateOf(false) }

    val usb = profile.protocol == PROTOCOL_ARD && profile.connectionType == "usb"
    val where = when {
        usb -> "USB cable"
        profile.hostId.isNotEmpty() && profile.hostName.isNotEmpty() -> profile.hostName
        else -> profile.host
    }
    val resolution = if (profile.resolutionMode == "match_tablet") "Native" else "${profile.width}×${profile.height}"
    val detail = when (profile.protocol) {
        PROTOCOL_VNC -> profile.username.ifEmpty { "VNC password" }
        else -> "$resolution · ${profile.fps} fps · ${profile.bitrateKbps / 1000} Mbps · ${profile.codec.uppercase()}"
    }

    Panel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (profile.protocol) {
                    PROTOCOL_SUNSHINE -> Badge("Sunshine", glass.statusWarm, glass.statusWarmSoft)
                    PROTOCOL_VNC -> Badge("Mac screen", glass.statusOnline, glass.statusOnlineSoft)
                    else -> Badge("ARD Host", glass.accent, glass.accentSoft)
                }
                Spacer(Modifier.weight(1f))
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(ArdIcons.MoreHoriz, contentDescription = "Options for ${profile.name}", tint = glass.textSecondary)
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        shape = RoundedCornerShape(14.dp),
                        containerColor = glass.glassElevatedTop,
                    ) {
                        DropdownMenuItem(
                            text = { Text("Edit", color = glass.textPrimary) },
                            leadingIcon = { Icon(ArdIcons.Edit, contentDescription = null, tint = glass.textSecondary) },
                            onClick = { menuOpen = false; onEdit() },
                        )
                        DropdownMenuItem(
                            text = { Text("Duplicate", color = glass.textPrimary) },
                            leadingIcon = { Icon(ArdIcons.ContentCopy, contentDescription = null, tint = glass.textSecondary) },
                            onClick = { menuOpen = false; onDuplicate() },
                        )
                        DropdownMenuItem(
                            text = { Text("Delete", color = glass.statusDanger) },
                            leadingIcon = { Icon(ArdIcons.DeleteOutline, contentDescription = null, tint = glass.statusDanger) },
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }
            Column {
                Text(profile.name, color = glass.textPrimary, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(where, color = glass.textSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detail, color = glass.textMuted, style = MaterialTheme.typography.labelSmall, fontFamily = GeistMonoFontFamily, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            ArdButton(
                if (needsPairing) "Pair and connect" else "Connect",
                onConnect,
                modifier = Modifier.fillMaxWidth(),
                kind = ButtonKind.PRIMARY,
                icon = ArdIcons.PlayArrow,
            )
        }
    }
}

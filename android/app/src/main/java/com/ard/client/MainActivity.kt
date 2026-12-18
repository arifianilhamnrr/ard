package com.ard.client

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import kotlin.concurrent.thread
import kotlin.math.roundToInt

private const val APP_VERSION_LABEL = "v0.5.3"

class MainActivity : ComponentActivity() {
    private var discoveryHelper: LanDiscoveryHelper? = null
    private var refreshTick by mutableIntStateOf(0)
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ArdCore.nativeInit(filesDir.absolutePath)

        discoveryHelper = LanDiscoveryHelper(this) {
            mainHandler.post { refreshTick++ }
        }

        val dm = resources.displayMetrics
        val maxRefresh = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.supportedModes?.maxOfOrNull { it.refreshRate }?.roundToInt() ?: 60
        } else {
            60
        }
        val physicalSummary = "${dm.widthPixels}×${dm.heightPixels} · ${maxRefresh}Hz"
        val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}"

        setContent {
            ArdLiquidTheme {
                ProfileManagerScreen(
                    screenSummary = physicalSummary,
                    deviceName = deviceName,
                    mdnsTick = refreshTick,
                    onConnect = { profile ->
                        val intent = Intent(this, StreamActivity::class.java).apply {
                            putExtra(StreamActivity.EXTRA_PROFILE_JSON, profile.toJson())
                        }
                        startActivity(intent)
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        discoveryHelper?.start()
    }

    override fun onStop() {
        discoveryHelper?.stop()
        super.onStop()
    }
}

private data class PairDraft(
    val hostName: String = "",
    val ip: String = "",
    val port: Int = 48100,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileManagerScreen(
    screenSummary: String,
    deviceName: String,
    mdnsTick: Int,
    onConnect: (ConnectionProfile) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var profiles by remember { mutableStateOf(ArdCore.listProfiles()) }
    var pairedHosts by remember { mutableStateOf(ArdCore.listPairedHosts()) }
    var discoveredHosts by remember { mutableStateOf<List<DiscoveredHost>>(emptyList()) }
    var editingProfile by remember { mutableStateOf<ConnectionProfile?>(null) }
    var pairDraft by remember { mutableStateOf<PairDraft?>(null) }
    var scanning by remember { mutableStateOf(false) }

    val config = LocalConfiguration.current
    val isExpandedTablet = config.screenWidthDp >= 840

    fun scanLan(durationMs: Int = 1600) {
        if (scanning) return
        scanning = true
        thread(name = "ard-lan-scan") {
            val found = ArdCore.discoverHosts(durationMs)
            discoveredHosts = found
            pairedHosts = ArdCore.listPairedHosts()
            scanning = false
        }
    }

    LaunchedEffect(mdnsTick) {
        if (mdnsTick == 0) {
            scanLan(1200)
        } else {
            thread(name = "ard-mdns-sync") {
                discoveredHosts = ArdCore.discoverHosts(260)
                pairedHosts = ArdCore.listPairedHosts()
            }
        }
    }

    LiquidBackdropContainer(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = {
                SnackbarHost(snackbarHostState) { data ->
                    LiquidGlassSurface(
                        cornerRadius = 18.dp,
                        elevated = true,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = data.visuals.message,
                            color = glass.textPrimary,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 13.dp),
                        )
                    }
                }
            },
            floatingActionButton = {
                LiquidGlassSurface(
                    cornerRadius = 999.dp,
                    elevated = true,
                    accentTinted = true,
                    interactive = true,
                    modifier = Modifier
                        .height(54.dp)
                        .clickable { editingProfile = ConnectionProfile() },
                ) {
                    Row(
                        modifier = Modifier
                            .padding(horizontal = 22.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            ArdIcons.Add,
                            contentDescription = "New Profile",
                            tint = glass.onAccent,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = "New Profile",
                            color = glass.onAccent,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            },
        ) { innerPadding ->
            if (isExpandedTablet) {
                // Expanded Landscape Tablet: Real AGSL Liquid Glass Left Rail + Spacious 2-Column Profiles Workspace
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(horizontal = 22.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    LiquidGlassSurface(
                        cornerRadius = 28.dp,
                        modifier = Modifier
                            .width(316.dp)
                            .fillMaxHeight(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(20.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(18.dp),
                        ) {
                            BrandIdentityBlock(screenSummary = screenSummary)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                GlassActionPill(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.WifiFind,
                                    label = if (scanning) "Scanning" else "Scan",
                                    loading = scanning,
                                    onClick = { scanLan(1800) },
                                )
                                GlassActionPill(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.PhonelinkLock,
                                    label = "Pair IP",
                                    onClick = { pairDraft = PairDraft() },
                                )
                            }

                            HorizontalDivider(color = glass.divider)

                            HostsSectionContent(
                                discoveredHosts = discoveredHosts,
                                pairedHosts = pairedHosts,
                                onPair = { host ->
                                    pairDraft = PairDraft(host.hostName, host.ip, host.port)
                                },
                                onUnpair = { hostId ->
                                    pairedHosts = ArdCore.deletePairedHost(hostId)
                                    discoveredHosts = discoveredHosts.map {
                                        if (it.hostId == hostId) it.copy(paired = false) else it
                                    }
                                    scope.launch { snackbarHostState.showSnackbar("Host unpaired") }
                                },
                            )
                        }
                    }

                    // Right Workspace
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Display Profiles",
                                color = glass.textPrimary,
                                style = MaterialTheme.typography.titleLarge,
                            )
                            Text(
                                text = "${profiles.size} saved",
                                color = glass.textSecondary,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }

                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            contentPadding = PaddingValues(bottom = 92.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(profiles, key = { it.id }) { profile ->
                                LiquidProfileCard(
                                    profile = profile,
                                    onConnect = { onConnect(profile) },
                                    onEdit = { editingProfile = profile },
                                    onDuplicate = {
                                        profiles = ArdCore.duplicateProfile(profile.id)
                                        scope.launch { snackbarHostState.showSnackbar("Profile duplicated") }
                                    },
                                    onDelete = {
                                        profiles = ArdCore.deleteProfile(profile.id)
                                        scope.launch { snackbarHostState.showSnackbar("Profile removed") }
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                // Compact / Portrait Tablet (9:16): Calm Floating Glass Header + Hosts Panel + Rounded Cards
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LiquidGlassSurface(
                        cornerRadius = 26.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            BrandIdentityBlock(screenSummary = screenSummary)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                GlassActionPill(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.WifiFind,
                                    label = if (scanning) "Scanning..." else "Scan Wi-Fi",
                                    loading = scanning,
                                    onClick = { scanLan(1800) },
                                )
                                GlassActionPill(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.PhonelinkLock,
                                    label = "Pair IP",
                                    onClick = { pairDraft = PairDraft() },
                                )
                            }
                        }
                    }

                    if (discoveredHosts.isNotEmpty() || pairedHosts.isNotEmpty()) {
                        LiquidGlassSurface(
                            cornerRadius = 24.dp,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Box(modifier = Modifier.padding(16.dp)) {
                                HostsSectionContent(
                                    discoveredHosts = discoveredHosts,
                                    pairedHosts = pairedHosts,
                                    onPair = { host ->
                                        pairDraft = PairDraft(host.hostName, host.ip, host.port)
                                    },
                                    onUnpair = { hostId ->
                                        pairedHosts = ArdCore.deletePairedHost(hostId)
                                        discoveredHosts = discoveredHosts.map {
                                            if (it.hostId == hostId) it.copy(paired = false) else it
                                        }
                                        scope.launch { snackbarHostState.showSnackbar("Host unpaired") }
                                    },
                                )
                            }
                        }
                    }

                    LazyVerticalGrid(
                        columns = GridCells.Fixed(1),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        contentPadding = PaddingValues(bottom = 92.dp),
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        items(profiles, key = { it.id }) { profile ->
                            LiquidProfileCard(
                                profile = profile,
                                onConnect = { onConnect(profile) },
                                onEdit = { editingProfile = profile },
                                onDuplicate = {
                                    profiles = ArdCore.duplicateProfile(profile.id)
                                    scope.launch { snackbarHostState.showSnackbar("Profile duplicated") }
                                },
                                onDelete = {
                                    profiles = ArdCore.deleteProfile(profile.id)
                                    scope.launch { snackbarHostState.showSnackbar("Profile removed") }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    editingProfile?.let { draft ->
        ProfileEditorSheet(
            initial = draft,
            pairedHosts = pairedHosts,
            onDismiss = { editingProfile = null },
            onSave = { updated ->
                profiles = ArdCore.saveProfile(updated)
                editingProfile = null
                scope.launch { snackbarHostState.showSnackbar("Profile saved") }
            },
        )
    }

    pairDraft?.let { draft ->
        PairPinDialog(
            initial = draft,
            deviceName = deviceName,
            onDismiss = { pairDraft = null },
            onPaired = { msg ->
                pairDraft = null
                pairedHosts = ArdCore.listPairedHosts()
                profiles = ArdCore.listProfiles()
                scanLan(800)
                scope.launch { snackbarHostState.showSnackbar(msg) }
            },
        )
    }
}

@Composable
private fun BrandIdentityBlock(screenSummary: String) {
    val glass = LocalLiquidGlass.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(glass.accentSoft)
                .border(1.dp, glass.accent.copy(alpha = 0.35f), RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                ArdIcons.Monitor,
                contentDescription = null,
                tint = glass.accent,
                modifier = Modifier.size(22.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "ARD Display",
                    color = glass.textPrimary,
                    style = MaterialTheme.typography.headlineSmall,
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(glass.glassSubtle)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = APP_VERSION_LABEL,
                        color = glass.textSecondary,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = GeistMonoFontFamily,
                    )
                }
            }
            Text(
                text = screenSummary,
                color = glass.textSecondary,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = GeistMonoFontFamily,
            )
        }
    }
}

@Composable
private fun GlassActionPill(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    loading: Boolean = false,
    onClick: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    // Inner control inside the glass rail (obeys DESIGN.md §1.3: no glass-on-glass)
    LiquidInnerSurface(
        cornerRadius = 999.dp,
        interactionSource = interactionSource,
        modifier = modifier
            .heightIn(min = 44.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = !loading,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = glass.accent,
                )
            } else {
                Icon(icon, contentDescription = null, tint = glass.accent, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(7.dp))
            Text(
                text = label,
                color = glass.textPrimary,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun HostsSectionContent(
    discoveredHosts: List<DiscoveredHost>,
    pairedHosts: List<PairedHost>,
    onPair: (DiscoveredHost) -> Unit,
    onUnpair: (String) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Wi-Fi Hosts",
                color = glass.textPrimary,
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = "${pairedHosts.size} paired · ${discoveredHosts.size} online",
                color = glass.textMuted,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = GeistMonoFontFamily,
            )
        }

        if (discoveredHosts.isEmpty() && pairedHosts.isEmpty()) {
            Text(
                text = "No wireless hosts found yet. Start ard-host on Linux or macOS, or connect via USB cable.",
                color = glass.textMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        discoveredHosts.forEachIndexed { idx, host ->
            if (idx > 0) HorizontalDivider(color = glass.divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(glass.statusOnline)
                        )
                        Text(
                            text = host.hostName,
                            color = glass.textPrimary,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (host.osName.isNotEmpty()) {
                            Text(
                                text = host.osName.uppercase(),
                                color = glass.textMuted,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = GeistMonoFontFamily,
                            )
                        }
                    }
                    Text(
                        text = "${host.ip}:${host.port}",
                        color = glass.textSecondary,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = GeistMonoFontFamily,
                    )
                }

                if (host.paired) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(glass.statusOnlineSoft)
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "Paired",
                                color = glass.statusOnline,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        IconButton(
                            onClick = { onUnpair(host.hostId) },
                            modifier = Modifier.size(44.dp),
                        ) {
                            Icon(
                                ArdIcons.LinkOff,
                                contentDescription = "Unpair",
                                tint = glass.textMuted,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(glass.statusWarmSoft)
                            .border(1.dp, glass.statusWarm.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                            .clickable { onPair(host) }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Pair PIN",
                            color = glass.statusWarm,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }

        val onlineIds = discoveredHosts.map { it.hostId }.toSet()
        pairedHosts.filter { it.hostId !in onlineIds }.forEach { ph ->
            HorizontalDivider(color = glass.divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "${ph.hostName} (${ph.osName.uppercase()})",
                        color = glass.textSecondary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Auto-IP ready · last ${ph.lastIp}",
                        color = glass.textMuted,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = GeistMonoFontFamily,
                    )
                }
                IconButton(
                    onClick = { onUnpair(ph.hostId) },
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        ArdIcons.LinkOff,
                        contentDescription = "Unpair",
                        tint = glass.textMuted,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun LiquidProfileCard(
    profile: ConnectionProfile,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    var menuOpen by remember { mutableStateOf(false) }

    val isUsb = profile.connectionType == "usb"
    val resLabel = if (profile.resolutionMode == "match_tablet") "Native" else "${profile.width}×${profile.height}"
    val orientLabel = when (profile.orientationMode) {
        "landscape" -> "Landscape"
        "portrait" -> "Portrait"
        else -> "Auto-Rotate"
    }
    val audioLabel = when (profile.audioMode) {
        "off" -> "Muted"
        "surround51" -> "5.1 Surround"
        "surround71" -> "7.1 Surround"
        else -> "Stereo"
    }
    val endpointLabel = when {
        isUsb -> "USB · 127.0.0.1"
        profile.hostId.isNotEmpty() -> "Auto-IP · ${profile.hostName.ifEmpty { profile.hostId }}"
        else -> "Wi-Fi · ${profile.host}"
    }

    LiquidGlassSurface(
        cornerRadius = 28.dp,
        interactive = true,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top row: Transport capsule + Overflow actions menu (clean, zero clutter)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isUsb) glass.statusOnlineSoft else glass.accentSoft)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = if (isUsb) "USB" else "WI-FI",
                            color = if (isUsb) glass.statusOnline else glass.accent,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = GeistMonoFontFamily,
                        )
                    }
                    Text(
                        text = endpointLabel,
                        color = glass.textSecondary,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = GeistMonoFontFamily,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Box {
                    IconButton(
                        onClick = { menuOpen = true },
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            ArdIcons.MoreHoriz,
                            contentDescription = "Profile options",
                            tint = glass.textSecondary,
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        shape = RoundedCornerShape(16.dp),
                        containerColor = MaterialTheme.colorScheme.surface,
                    ) {
                        DropdownMenuItem(
                            text = { Text("Edit Profile", color = glass.textPrimary) },
                            leadingIcon = { Icon(ArdIcons.Edit, contentDescription = null, tint = glass.accent) },
                            onClick = { menuOpen = false; onEdit() },
                        )
                        DropdownMenuItem(
                            text = { Text("Duplicate", color = glass.textPrimary) },
                            leadingIcon = { Icon(ArdIcons.ContentCopy, contentDescription = null, tint = glass.textSecondary) },
                            onClick = { menuOpen = false; onDuplicate() },
                        )
                        HorizontalDivider(color = glass.divider)
                        DropdownMenuItem(
                            text = { Text("Delete", color = glass.statusDanger) },
                            leadingIcon = { Icon(ArdIcons.DeleteOutline, contentDescription = null, tint = glass.statusDanger) },
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }

            // Title & primary technical spec line
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = profile.name,
                    color = glass.textPrimary,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$resLabel · ${profile.fps}Hz · ${profile.bitrateKbps / 1000} Mbps · ${profile.codec.uppercase()}",
                    color = glass.textSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = GeistMonoFontFamily,
                )
            }

            // Calm translucent capability pills
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FrostedTag(orientLabel)
                FrostedTag(audioLabel)
                FrostedTag(if (profile.touchMode == "trackpad") "Trackpad" else "Direct Touch")
                FrostedTag("${profile.displayScale}×")
            }

            // Footer: Primary Connect inner accent capsule (no glass-on-glass inside card)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val connectInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                LiquidInnerSurface(
                    cornerRadius = 999.dp,
                    accentSelected = true,
                    interactionSource = connectInteraction,
                    modifier = Modifier
                        .heightIn(min = 44.dp)
                        .clickable(
                            interactionSource = connectInteraction,
                            indication = null,
                            onClick = onConnect,
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            ArdIcons.PlayArrow,
                            contentDescription = null,
                            tint = glass.onAccent,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Connect",
                            color = glass.onAccent,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FrostedTag(text: String) {
    val glass = LocalLiquidGlass.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(glass.innerFill)
            .border(0.75.dp, glass.hairline.copy(alpha = 0.42f), RoundedCornerShape(999.dp))
            .padding(horizontal = 11.dp, vertical = 5.dp),
    ) {
        Text(
            text = text,
            color = glass.textSecondary,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = GeistMonoFontFamily,
        )
    }
}

@Composable
private fun PairPinDialog(
    initial: PairDraft,
    deviceName: String,
    onDismiss: () -> Unit,
    onPaired: (String) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    var ip by remember { mutableStateOf(initial.ip) }
    var portStr by remember { mutableStateOf(initial.port.toString()) }
    var pin by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val handler = remember { Handler(Looper.getMainLooper()) }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        LiquidGlassSurface(
            cornerRadius = 28.dp,
            elevated = true,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(22.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    text = if (initial.hostName.isNotEmpty()) "Pair with ${initial.hostName}" else "Pair Wireless Host",
                    color = glass.textPrimary,
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = "Enter the 4-digit PIN from ard-host (visible in the laptop tray menu). Future Wi-Fi IP changes resolve automatically.",
                    color = glass.textSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = ip,
                        onValueChange = { ip = it },
                        label = { Text("Host IP") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.weight(2f),
                    )
                    OutlinedTextField(
                        value = portStr,
                        onValueChange = { portStr = it.filter(Char::isDigit) },
                        label = { Text("Port") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }

                OutlinedTextField(
                    value = pin,
                    onValueChange = { if (it.length <= 6) pin = it.filter(Char::isDigit) },
                    label = { Text("4-Digit PIN") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )

                errorMsg?.let { err ->
                    Text(err, color = glass.statusDanger, style = MaterialTheme.typography.bodySmall)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onDismiss,
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 44.dp),
                    ) {
                        Text("Cancel", color = glass.textSecondary)
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = !busy && ip.isNotBlank() && pin.isNotBlank(),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.heightIn(min = 44.dp),
                        onClick = {
                            busy = true
                            errorMsg = null
                            val p = portStr.toIntOrNull() ?: 48100
                            thread(name = "ard-pair") {
                                val (ok, msg) = ArdCore.pairHost(ip.trim(), p, pin.trim(), deviceName)
                                handler.post {
                                    busy = false
                                    if (ok) onPaired(msg) else errorMsg = msg
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = glass.accent,
                            contentColor = glass.onAccent,
                        ),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = glass.onAccent,
                            )
                        } else {
                            Text("Pair Host", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileEditorSheet(
    initial: ConnectionProfile,
    pairedHosts: List<PairedHost>,
    onDismiss: () -> Unit,
    onSave: (ConnectionProfile) -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var name by remember { mutableStateOf(initial.name) }
    var connectionType by remember { mutableStateOf(initial.connectionType) }
    var hostId by remember { mutableStateOf(initial.hostId) }
    var hostName by remember { mutableStateOf(initial.hostName) }
    var host by remember { mutableStateOf(initial.host) }
    var port by remember { mutableStateOf(initial.port.toString()) }
    var resolutionMode by remember { mutableStateOf(initial.resolutionMode) }
    var widthStr by remember { mutableStateOf(initial.width.toString()) }
    var heightStr by remember { mutableStateOf(initial.height.toString()) }
    var fps by remember { mutableStateOf(initial.fps) }
    var bitrateMbps by remember { mutableStateOf((initial.bitrateKbps / 1000f).coerceIn(2f, 80f)) }
    var codec by remember { mutableStateOf(initial.codec) }
    var orientationMode by remember { mutableStateOf(initial.orientationMode) }
    var scale by remember { mutableStateOf(initial.displayScale) }
    var touchMode by remember { mutableStateOf(initial.touchMode) }
    var audioMode by remember { mutableStateOf(initial.audioMode) }
    var audioMuteHost by remember { mutableStateOf(initial.audioMuteHost) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = glass.textPrimary,
        scrimColor = Color(0x66060C14),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .padding(bottom = 28.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (initial.id.isEmpty()) "New Display Profile" else "Edit Profile",
                    color = glass.textPrimary,
                    style = MaterialTheme.typography.titleLarge,
                )
                Button(
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.heightIn(min = 44.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = glass.accent,
                        contentColor = glass.onAccent,
                    ),
                    onClick = {
                        onSave(
                            initial.copy(
                                name = name.ifBlank { "Unnamed Profile" },
                                connectionType = connectionType,
                                hostId = if (connectionType == "wifi") hostId else "",
                                hostName = if (connectionType == "wifi") hostName else "",
                                host = host.trim().ifEmpty { "127.0.0.1" },
                                port = port.toIntOrNull()?.coerceIn(1, 65535) ?: 48100,
                                resolutionMode = resolutionMode,
                                width = widthStr.toIntOrNull()?.coerceIn(640, 4096) ?: 1920,
                                height = heightStr.toIntOrNull()?.coerceIn(480, 4096) ?: 1200,
                                fps = fps,
                                bitrateKbps = bitrateMbps.roundToInt() * 1000,
                                codec = codec,
                                orientationMode = orientationMode,
                                displayScale = scale,
                                touchMode = touchMode,
                                audioMode = audioMode,
                                audioMuteHost = audioMuteHost,
                            )
                        )
                    },
                ) {
                    Text("Save", style = MaterialTheme.typography.labelLarge)
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Profile Name") },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            SheetSection("Connection") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChoiceChip("USB Cable", connectionType == "usb") {
                        connectionType = "usb"
                        hostId = ""
                        hostName = ""
                        host = "127.0.0.1"
                    }
                    GlassChoiceChip("Wi-Fi LAN", connectionType == "wifi") {
                        connectionType = "wifi"
                        if (host == "127.0.0.1") {
                            val first = pairedHosts.firstOrNull()
                            if (first != null) {
                                hostId = first.hostId
                                hostName = first.hostName
                                host = first.lastIp
                                port = first.port.toString()
                            } else {
                                host = "192.168.0.101"
                            }
                        }
                    }
                }
            }

            if (connectionType == "wifi" && pairedHosts.isNotEmpty()) {
                SheetSection("Paired Host (Auto-IP)") {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        pairedHosts.forEach { ph ->
                            GlassChoiceChip("${ph.hostName} · Auto-IP", hostId == ph.hostId) {
                                hostId = ph.hostId
                                hostName = ph.hostName
                                host = ph.lastIp
                                port = ph.port.toString()
                            }
                        }
                        GlassChoiceChip("Manual IP", hostId.isEmpty()) {
                            hostId = ""
                            hostName = ""
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text(if (hostId.isNotEmpty()) "Fallback IP" else "Host IP") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.weight(2f),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit) },
                    label = { Text("Port") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }

            SheetSection("Resolution & Orientation") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChoiceChip("Match Tablet Native", resolutionMode == "match_tablet") {
                        resolutionMode = "match_tablet"
                    }
                    GlassChoiceChip("Custom", resolutionMode == "custom") {
                        resolutionMode = "custom"
                    }
                }
                if (resolutionMode == "custom") {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = widthStr,
                            onValueChange = { widthStr = it.filter(Char::isDigit) },
                            label = { Text("Width") },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = heightStr,
                            onValueChange = { heightStr = it.filter(Char::isDigit) },
                            label = { Text("Height") },
                            singleLine = true,
                            shape = RoundedCornerShape(16.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChoiceChip("Auto-Rotate", orientationMode == "auto") { orientationMode = "auto" }
                    GlassChoiceChip("Landscape", orientationMode == "landscape") { orientationMode = "landscape" }
                    GlassChoiceChip("Portrait", orientationMode == "portrait") { orientationMode = "portrait" }
                }
            }

            SheetSection("Refresh Rate & Bitrate (${bitrateMbps.roundToInt()} Mbps)") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30, 48, 60, 90).forEach { rate ->
                        GlassChoiceChip("${rate}Hz", fps == rate) { fps = rate }
                    }
                }
                Slider(
                    value = bitrateMbps,
                    onValueChange = { bitrateMbps = it },
                    valueRange = 2f..80f,
                    colors = SliderDefaults.colors(
                        thumbColor = glass.accent,
                        activeTrackColor = glass.accent,
                        inactiveTrackColor = glass.glassSubtle,
                    ),
                )
            }

            SheetSection("Codec & Host Display Scale") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChoiceChip("HEVC (H.265)", codec == "hevc") { codec = "hevc" }
                    GlassChoiceChip("H.264", codec == "h264") { codec = "h264" }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                        GlassChoiceChip("${s}×", kotlin.math.abs(scale - s) < 0.05f) { scale = s }
                    }
                }
            }

            SheetSection("Audio Output") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChoiceChip("Off", audioMode == "off") { audioMode = "off" }
                    GlassChoiceChip("Stereo", audioMode == "stereo") { audioMode = "stereo" }
                    GlassChoiceChip("5.1", audioMode == "surround51") { audioMode = "surround51" }
                    GlassChoiceChip("7.1", audioMode == "surround71") { audioMode = "surround71" }
                }
                if (audioMode != "off") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Mute laptop speakers while streaming",
                            color = glass.textSecondary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Switch(
                            checked = audioMuteHost,
                            onCheckedChange = { audioMuteHost = it },
                        )
                    }
                }
            }

            SheetSection("Input Mode") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassChoiceChip("Direct Touch", touchMode == "direct") { touchMode = "direct" }
                    GlassChoiceChip("Trackpad", touchMode == "trackpad") { touchMode = "trackpad" }
                }
            }
        }
    }
}

@Composable
private fun SheetSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            color = glass.textSecondary,
            style = MaterialTheme.typography.labelLarge,
        )
        content()
    }
}

@Composable
private fun GlassChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val bg = if (selected) glass.accentSoft else glass.glassSubtle
    val border = if (selected) glass.accent else glass.divider
    val fg = if (selected) glass.accent else glass.textSecondary
    Box(
        modifier = Modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label, color = fg, style = MaterialTheme.typography.labelMedium)
    }
}

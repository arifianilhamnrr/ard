package com.ard.client

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import kotlin.concurrent.thread
import kotlin.math.roundToInt

private const val APP_VERSION_LABEL = "v0.7.1"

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
    var gestureSettingsOpen by remember { mutableStateOf(false) }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var gestureSettings by remember { mutableStateOf(GestureSettings.load(ctx)) }
    var scanning by remember { mutableStateOf(false) }

    val config = LocalConfiguration.current
    val isExpandedTablet = config.screenWidthDp >= 780
    val hasModalOpen = editingProfile != null || pairDraft != null || gestureSettingsOpen

    val bgBlurDp by animateDpAsState(
        targetValue = if (hasModalOpen) 14.dp else 0.dp,
        animationSpec = tween(220),
        label = "modalBgBlur",
    )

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
        val scaffoldBlurMod = if (bgBlurDp > 0.5.dp) {
            Modifier.blur(bgBlurDp, BlurredEdgeTreatment.Unbounded)
        } else {
            Modifier
        }

        Scaffold(
            modifier = Modifier.fillMaxSize().then(scaffoldBlurMod),
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = {
                SnackbarHost(snackbarHostState) { data ->
                    LiquidGlassSurface(
                        cornerRadius = 999.dp,
                        material = GlassMaterialMode.FROSTED,
                        elevated = true,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = data.visuals.message,
                            color = glass.textPrimary,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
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
                        .height(40.dp)
                        .clickable { editingProfile = ConnectionProfile() },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 15.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            ArdIcons.Add,
                            contentDescription = "New Profile",
                            tint = glass.onAccent,
                            modifier = Modifier.size(16.dp),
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
                // Landscape Tablet: Slim Liquid Glass Left Rail + Airy 3-Column Adaptive Profile Grid
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    LiquidGlassSurface(
                        cornerRadius = 22.dp,
                        modifier = Modifier
                            .width(244.dp)
                            .fillMaxHeight(),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(14.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            BrandIdentityBlock(screenSummary = screenSummary)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                GlassActionPill(
                                    modifier = Modifier.weight(1f),
                                    icon = ArdIcons.WifiFind,
                                    label = if (scanning) "Scan…" else "Scan",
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

                            GlassActionPill(
                                modifier = Modifier.fillMaxWidth(),
                                icon = ArdIcons.Tune,
                                label = "Gestures, Zoom & HUD",
                                onClick = {
                                    gestureSettings = GestureSettings.load(ctx)
                                    gestureSettingsOpen = true
                                },
                            )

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
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 2.dp),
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
                                fontFamily = GeistMonoFontFamily,
                            )
                        }

                        LazyVerticalGrid(
                            columns = GridCells.Adaptive(minSize = 232.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            contentPadding = PaddingValues(bottom = 72.dp),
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
                // Portrait Tablet: Compact Floating Glass Header + 2-Column Adaptive Grid
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LiquidGlassSurface(
                        cornerRadius = 20.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BrandIdentityBlock(screenSummary = screenSummary)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassActionPill(
                                    icon = ArdIcons.WifiFind,
                                    label = if (scanning) "Scan…" else "Scan",
                                    loading = scanning,
                                    onClick = { scanLan(1800) },
                                )
                                GlassActionPill(
                                    icon = ArdIcons.PhonelinkLock,
                                    label = "Pair",
                                    onClick = { pairDraft = PairDraft() },
                                )
                                GlassActionPill(
                                    icon = ArdIcons.Tune,
                                    label = "Gestures",
                                    onClick = {
                                        gestureSettings = GestureSettings.load(ctx)
                                        gestureSettingsOpen = true
                                    },
                                )
                            }
                        }
                    }

                    if (discoveredHosts.isNotEmpty() || pairedHosts.isNotEmpty()) {
                        LiquidGlassSurface(
                            cornerRadius = 20.dp,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Box(modifier = Modifier.padding(12.dp)) {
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
                        columns = GridCells.Adaptive(minSize = 232.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        contentPadding = PaddingValues(bottom = 72.dp),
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

        // In-composition Frosted Liquid Glass Overlay for Profile Editor (retains real AGSL lens + GPU backdrop blur!)
        AnimatedVisibility(
            visible = editingProfile != null,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(220)),
            exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.96f, animationSpec = tween(140)),
        ) {
            editingProfile?.let { draft ->
                BackHandler { editingProfile = null }
                FrostedModalOverlay(onDismiss = { editingProfile = null }) {
                    ProfileEditorContent(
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
            }
        }

        // In-composition Frosted Liquid Glass Overlay for Wi-Fi PIN Pairing
        AnimatedVisibility(
            visible = pairDraft != null,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(220)),
            exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.96f, animationSpec = tween(140)),
        ) {
            pairDraft?.let { draft ->
                BackHandler { pairDraft = null }
                FrostedModalOverlay(onDismiss = { pairDraft = null }) {
                    PairPinContent(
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
        }

        // In-composition Frosted Liquid Glass Overlay for Gestures, Zoom & HUD Settings
        AnimatedVisibility(
            visible = gestureSettingsOpen,
            enter = fadeIn(tween(180)) + scaleIn(initialScale = 0.94f, animationSpec = tween(220)),
            exit = fadeOut(tween(140)) + scaleOut(targetScale = 0.96f, animationSpec = tween(140)),
        ) {
            BackHandler { gestureSettingsOpen = false }
            FrostedModalOverlay(onDismiss = { gestureSettingsOpen = false }) {
                GestureSettingsSheetContent(
                    initial = gestureSettings,
                    onUpdate = { updated ->
                        gestureSettings = updated
                        GestureSettings.save(ctx, updated)
                    },
                    onDismiss = { gestureSettingsOpen = false },
                )
            }
        }
    }
}

@Composable
private fun FrostedModalOverlay(
    onDismiss: () -> Unit,
    content: @Composable () -> Unit,
) {
    val glass = LocalLiquidGlass.current
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(glass.dialogScrim)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss,
            )
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .widthIn(min = 320.dp, max = 460.dp)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                ),
        ) {
            content()
        }
    }
}

@Composable
private fun BrandIdentityBlock(screenSummary: String) {
    val glass = LocalLiquidGlass.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(glass.accentSoft)
                .border(1.dp, glass.accent.copy(alpha = 0.40f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                ArdIcons.Monitor,
                contentDescription = null,
                tint = glass.accent,
                modifier = Modifier.size(18.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                        .padding(horizontal = 6.dp, vertical = 2.dp),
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
                color = glass.textMuted,
                style = MaterialTheme.typography.labelSmall,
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
    val interactionSource = remember { MutableInteractionSource() }
    LiquidInnerSurface(
        cornerRadius = 999.dp,
        interactionSource = interactionSource,
        modifier = modifier
            .height(34.dp)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = !loading,
                onClick = onClick,
            ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.6.dp,
                    color = glass.accent,
                )
            } else {
                Icon(icon, contentDescription = null, tint = glass.accent, modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(5.dp))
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
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                text = "No wireless hosts found yet. Start ARD Host on Linux/macOS, or plug USB.",
                color = glass.textMuted,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        discoveredHosts.forEachIndexed { idx, host ->
            if (idx > 0) HorizontalDivider(color = glass.divider)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(glass.statusOnline)
                        )
                        Text(
                            text = host.hostName,
                            color = glass.textPrimary,
                            style = MaterialTheme.typography.bodySmall,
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
                                .padding(horizontal = 7.dp, vertical = 3.dp),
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
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(
                                ArdIcons.LinkOff,
                                contentDescription = "Unpair",
                                tint = glass.textMuted,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .height(28.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(glass.statusWarmSoft)
                            .border(0.8.dp, glass.statusWarm.copy(alpha = 0.45f), RoundedCornerShape(999.dp))
                            .clickable { onPair(host) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "Pair PIN",
                            color = glass.statusWarm,
                            style = MaterialTheme.typography.labelMedium,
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
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        text = "${ph.hostName} (${ph.osName.uppercase()})",
                        color = glass.textSecondary,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Auto-IP · ${ph.lastIp}",
                        color = glass.textMuted,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = GeistMonoFontFamily,
                    )
                }
                IconButton(
                    onClick = { onUnpair(ph.hostId) },
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(
                        ArdIcons.LinkOff,
                        contentDescription = "Unpair",
                        tint = glass.textMuted,
                        modifier = Modifier.size(15.dp),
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
        else -> "Auto"
    }
    val audioLabel = when (profile.audioMode) {
        "off" -> "Muted"
        "surround51" -> "5.1"
        "surround71" -> "7.1"
        else -> "Stereo"
    }
    val endpointLabel = when {
        isUsb -> "127.0.0.1"
        profile.hostId.isNotEmpty() -> profile.hostName.ifEmpty { profile.hostId }
        else -> profile.host
    }

    LiquidGlassSurface(
        cornerRadius = 20.dp,
        interactive = true,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(13.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (isUsb) glass.statusOnlineSoft else glass.accentSoft)
                            .padding(horizontal = 7.dp, vertical = 2.dp),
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
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            ArdIcons.MoreHoriz,
                            contentDescription = "Profile options",
                            tint = glass.textSecondary,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                        shape = RoundedCornerShape(14.dp),
                        containerColor = Color(0xEB1B2130),
                    ) {
                        DropdownMenuItem(
                            text = { Text("Edit Profile", color = glass.textPrimary, style = MaterialTheme.typography.bodySmall) },
                            leadingIcon = { Icon(ArdIcons.Edit, contentDescription = null, tint = glass.accent, modifier = Modifier.size(16.dp)) },
                            onClick = { menuOpen = false; onEdit() },
                        )
                        DropdownMenuItem(
                            text = { Text("Duplicate", color = glass.textPrimary, style = MaterialTheme.typography.bodySmall) },
                            leadingIcon = { Icon(ArdIcons.ContentCopy, contentDescription = null, tint = glass.textSecondary, modifier = Modifier.size(16.dp)) },
                            onClick = { menuOpen = false; onDuplicate() },
                        )
                        HorizontalDivider(color = glass.divider)
                        DropdownMenuItem(
                            text = { Text("Delete", color = glass.statusDanger, style = MaterialTheme.typography.bodySmall) },
                            leadingIcon = { Icon(ArdIcons.DeleteOutline, contentDescription = null, tint = glass.statusDanger, modifier = Modifier.size(16.dp)) },
                            onClick = { menuOpen = false; onDelete() },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = profile.name,
                    color = glass.textPrimary,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$resLabel · ${profile.fps}Hz · ${profile.bitrateKbps / 1000}M · ${profile.codec.uppercase()}",
                    color = glass.textSecondary,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = GeistMonoFontFamily,
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                FrostedTag(orientLabel)
                FrostedTag(audioLabel)
                FrostedTag(if (profile.touchMode == "trackpad") "Trackpad" else "Touch")
                FrostedTag("${profile.displayScale}×")
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val connectInteraction = remember { MutableInteractionSource() }
                LiquidInnerSurface(
                    cornerRadius = 999.dp,
                    accentSelected = true,
                    interactionSource = connectInteraction,
                    modifier = Modifier
                        .height(32.dp)
                        .clickable(
                            interactionSource = connectInteraction,
                            indication = null,
                            onClick = onConnect,
                        ),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        Icon(
                            ArdIcons.PlayArrow,
                            contentDescription = null,
                            tint = glass.onAccent,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(4.dp))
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
            .border(0.6.dp, glass.hairline.copy(alpha = 0.36f), RoundedCornerShape(999.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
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
private fun CompactGlassField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    keyboardType: KeyboardType = KeyboardType.Text,
    mono: Boolean = false,
) {
    val glass = LocalLiquidGlass.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            color = glass.textMuted,
            style = MaterialTheme.typography.labelSmall,
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(Color(0x1CFFFFFF))
                .border(0.8.dp, glass.hairline.copy(alpha = 0.45f), RoundedCornerShape(11.dp))
                .padding(horizontal = 11.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                cursorBrush = SolidColor(glass.accent),
                textStyle = TextStyle(
                    color = glass.textPrimary,
                    fontSize = 12.5.sp,
                    fontFamily = if (mono) GeistMonoFontFamily else GeistFontFamily,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun PairPinContent(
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

    LiquidGlassSurface(
        cornerRadius = 24.dp,
        material = GlassMaterialMode.FROSTED,
        elevated = true,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .padding(18.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Text(
                text = if (initial.hostName.isNotEmpty()) "Pair with ${initial.hostName}" else "Pair Wireless Host",
                color = glass.textPrimary,
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "Enter the 4-digit PIN from the ARD Host tray menu. Wi-Fi IP changes resolve automatically.",
                color = glass.textSecondary,
                style = MaterialTheme.typography.bodySmall,
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactGlassField(
                    value = ip,
                    onValueChange = { ip = it },
                    label = "Host IP",
                    mono = true,
                    modifier = Modifier.weight(2f),
                )
                CompactGlassField(
                    value = portStr,
                    onValueChange = { portStr = it.filter(Char::isDigit) },
                    label = "Port",
                    keyboardType = KeyboardType.Number,
                    mono = true,
                    modifier = Modifier.weight(1f),
                )
            }

            CompactGlassField(
                value = pin,
                onValueChange = { if (it.length <= 6) pin = it.filter(Char::isDigit) },
                label = "4-Digit PIN",
                keyboardType = KeyboardType.Number,
                mono = true,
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
                val cancelSrc = remember { MutableInteractionSource() }
                LiquidInnerSurface(
                    cornerRadius = 999.dp,
                    interactionSource = cancelSrc,
                    modifier = Modifier
                        .height(34.dp)
                        .clickable(
                            interactionSource = cancelSrc,
                            indication = null,
                            enabled = !busy,
                            onClick = onDismiss,
                        ),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", color = glass.textSecondary, style = MaterialTheme.typography.labelLarge)
                    }
                }
                Spacer(Modifier.width(8.dp))
                val pairEnabled = !busy && ip.isNotBlank() && pin.isNotBlank()
                val pairSrc = remember { MutableInteractionSource() }
                LiquidInnerSurface(
                    cornerRadius = 999.dp,
                    accentSelected = pairEnabled,
                    interactionSource = pairSrc,
                    modifier = Modifier
                        .height(34.dp)
                        .clickable(
                            interactionSource = pairSrc,
                            indication = null,
                            enabled = pairEnabled,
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
                        ),
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.8.dp,
                                color = glass.onAccent,
                            )
                        } else {
                            Text(
                                "Pair Host",
                                color = if (pairEnabled) glass.onAccent else glass.textMuted,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileEditorContent(
    initial: ConnectionProfile,
    pairedHosts: List<PairedHost>,
    onDismiss: () -> Unit,
    onSave: (ConnectionProfile) -> Unit,
) {
    val glass = LocalLiquidGlass.current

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

    LiquidGlassSurface(
        cornerRadius = 24.dp,
        material = GlassMaterialMode.FROSTED,
        elevated = true,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 560.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Sticky frosted header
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
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val cancelSrc = remember { MutableInteractionSource() }
                    LiquidInnerSurface(
                        cornerRadius = 999.dp,
                        interactionSource = cancelSrc,
                        modifier = Modifier
                            .height(32.dp)
                            .clickable(
                                interactionSource = cancelSrc,
                                indication = null,
                                onClick = onDismiss,
                            ),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Cancel", color = glass.textSecondary, style = MaterialTheme.typography.labelLarge)
                        }
                    }

                    val saveSrc = remember { MutableInteractionSource() }
                    LiquidInnerSurface(
                        cornerRadius = 999.dp,
                        accentSelected = true,
                        interactionSource = saveSrc,
                        modifier = Modifier
                            .height(32.dp)
                            .clickable(
                                interactionSource = saveSrc,
                                indication = null,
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
                            ),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Save", color = glass.onAccent, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            HorizontalDivider(color = glass.divider)

            // Scrollable compact frosted form body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                CompactGlassField(
                    value = name,
                    onValueChange = { name = it },
                    label = "Profile Name",
                    modifier = Modifier.fillMaxWidth(),
                )

                SheetSection("Connection") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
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

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactGlassField(
                        value = host,
                        onValueChange = { host = it },
                        label = if (hostId.isNotEmpty()) "Fallback IP" else "Host IP",
                        mono = true,
                        modifier = Modifier.weight(2f),
                    )
                    CompactGlassField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        label = "Port",
                        keyboardType = KeyboardType.Number,
                        mono = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                SheetSection("Resolution & Orientation") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassChoiceChip("Match Tablet", resolutionMode == "match_tablet") {
                            resolutionMode = "match_tablet"
                        }
                        GlassChoiceChip("Custom", resolutionMode == "custom") {
                            resolutionMode = "custom"
                        }
                    }
                    if (resolutionMode == "custom") {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactGlassField(
                                value = widthStr,
                                onValueChange = { widthStr = it.filter(Char::isDigit) },
                                label = "Width",
                                keyboardType = KeyboardType.Number,
                                mono = true,
                                modifier = Modifier.weight(1f),
                            )
                            CompactGlassField(
                                value = heightStr,
                                onValueChange = { heightStr = it.filter(Char::isDigit) },
                                label = "Height",
                                keyboardType = KeyboardType.Number,
                                mono = true,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassChoiceChip("Auto-Rotate", orientationMode == "auto") { orientationMode = "auto" }
                        GlassChoiceChip("Landscape", orientationMode == "landscape") { orientationMode = "landscape" }
                        GlassChoiceChip("Portrait", orientationMode == "portrait") { orientationMode = "portrait" }
                    }
                }

                SheetSection("Refresh Rate & Bitrate (${bitrateMbps.roundToInt()} Mbps)") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(30, 48, 60, 90).forEach { rate ->
                            GlassChoiceChip("${rate}Hz", fps == rate) { fps = rate }
                        }
                    }
                    Slider(
                        value = bitrateMbps,
                        onValueChange = { bitrateMbps = it },
                        valueRange = 2f..80f,
                        modifier = Modifier.height(28.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = glass.accent,
                            activeTrackColor = glass.accent,
                            inactiveTrackColor = glass.glassSubtle,
                        ),
                    )
                }

                SheetSection("Codec & Display Scale") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassChoiceChip("HEVC", codec == "hevc") { codec = "hevc" }
                        GlassChoiceChip("H.264", codec == "h264") { codec = "h264" }
                        Spacer(Modifier.width(4.dp))
                        listOf(1.0f, 1.25f, 1.5f, 2.0f).forEach { s ->
                            GlassChoiceChip("${s}×", kotlin.math.abs(scale - s) < 0.05f) { scale = s }
                        }
                    }
                }

                SheetSection("Audio Output") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Switch(
                                checked = audioMuteHost,
                                onCheckedChange = { audioMuteHost = it },
                            )
                        }
                    }
                }

                SheetSection("Input Mode") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassChoiceChip("Direct Touch", touchMode == "direct") { touchMode = "direct" }
                        GlassChoiceChip("Trackpad", touchMode == "trackpad") { touchMode = "trackpad" }
                    }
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
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = title,
            color = glass.textSecondary,
            style = MaterialTheme.typography.labelMedium,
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
    val src = remember { MutableInteractionSource() }
    LiquidInnerSurface(
        cornerRadius = 999.dp,
        accentSelected = selected,
        interactionSource = src,
        modifier = Modifier
            .height(30.dp)
            .clickable(
                interactionSource = src,
                indication = null,
                onClick = onClick,
            ),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                color = if (selected) glass.onAccent else glass.textSecondary,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

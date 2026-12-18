package com.ard.client

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val GeistFontFamily = FontFamily(
    Font(R.font.geist_regular, FontWeight.Normal),
    Font(R.font.geist_medium, FontWeight.Medium),
    Font(R.font.geist_semibold, FontWeight.SemiBold),
)

val GeistMonoFontFamily = FontFamily(
    Font(R.font.geist_mono_regular, FontWeight.Normal),
    Font(R.font.geist_mono_medium, FontWeight.Medium),
)

@Immutable
data class LiquidGlassColors(
    val isDark: Boolean,
    val canvasBase: Color,
    val deepSurface: Color,
    val opaqueGlass: Color,
    val innerFill: Color,
    val innerFillPressed: Color,
    val hairline: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentGlassTint: Color,
    val accentChipTint: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val statusOnline: Color,
    val statusOnlineSoft: Color,
    val statusWarm: Color,
    val statusWarmSoft: Color,
    val statusDanger: Color,
    val statusDangerSoft: Color,
    val dialogScrim: Color,
    // Kept for backwards compatibility with StreamActivity / subcomponents
    val glassSubtle: Color,
    val glassElevatedTop: Color,
)

/**
 * Exact semantic palette from Remote-TV DESIGN.md §3.1 (Living Room Night + Deep Zinc + Signal Blue).
 */
private val LivingRoomNightGlass = LiquidGlassColors(
    isDark = true,
    canvasBase = Color(0xFF0B0B0E),
    deepSurface = Color(0xFF16161A),
    opaqueGlass = Color(0xFF2A2A2E),
    innerFill = Color(0x14FFFFFF),
    innerFillPressed = Color(0x26FFFFFF),
    hairline = Color(0x40FFFFFF),
    divider = Color(0x26FFFFFF),
    textPrimary = Color(0xFFFFFFFF),
    textSecondary = Color(0xB8FFFFFF),
    textMuted = Color(0x88FFFFFF),
    accent = Color(0xFF4A8FE7),
    accentGlassTint = Color(0x4C4A8FE7),
    accentChipTint = Color(0x664A8FE7),
    accentSoft = Color(0x2E4A8FE7),
    onAccent = Color(0xFFFFFFFF),
    statusOnline = Color(0xFF3FB37F),
    statusOnlineSoft = Color(0x2B3FB37F),
    statusWarm = Color(0xFFE0A43A),
    statusWarmSoft = Color(0x2BE0A43A),
    statusDanger = Color(0xFFE5534B),
    statusDangerSoft = Color(0x2BE5534B),
    dialogScrim = Color(0x52000000),
    glassSubtle = Color(0x14FFFFFF),
    glassElevatedTop = Color(0xCC1E1E24),
)

/**
 * Exact light palette from Remote-TV DESIGN.md §3.2 (Paper Mist + Dark Ink + Signal Blue).
 */
private val PaperMistGlass = LiquidGlassColors(
    isDark = false,
    canvasBase = Color(0xFFEEF0F4),
    deepSurface = Color(0xFFF6F7FA),
    opaqueGlass = Color(0xFFF2F2F6),
    innerFill = Color(0x12000000),
    innerFillPressed = Color(0x22000000),
    hairline = Color(0x33000000),
    divider = Color(0x20000000),
    textPrimary = Color(0xDE000000),
    textSecondary = Color(0x99000000),
    textMuted = Color(0x73000000),
    accent = Color(0xFF2E74D1),
    accentGlassTint = Color(0x4C4A8FE7),
    accentChipTint = Color(0x664A8FE7),
    accentSoft = Color(0x224A8FE7),
    onAccent = Color(0xFFFFFFFF),
    statusOnline = Color(0xFF1F8F5F),
    statusOnlineSoft = Color(0x221F8F5F),
    statusWarm = Color(0xFFB87E1E),
    statusWarmSoft = Color(0x22B87E1E),
    statusDanger = Color(0xFFC73C35),
    statusDangerSoft = Color(0x22C73C35),
    dialogScrim = Color(0x52000000),
    glassSubtle = Color(0x12000000),
    glassElevatedTop = Color(0xE0F2F2F6),
)

val LocalLiquidGlass = staticCompositionLocalOf { LivingRoomNightGlass }

private val ArdTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.5).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.1).sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 21.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

@Composable
fun ArdLiquidTheme(
    darkTheme: Boolean = true, // Dark-first per DESIGN.md §1.4 ("Gelap lebih dulu")
    content: @Composable () -> Unit,
) {
    val glass = if (darkTheme) LivingRoomNightGlass else PaperMistGlass
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = glass.accent,
            onPrimary = glass.onAccent,
            secondary = glass.statusOnline,
            background = glass.canvasBase,
            surface = glass.deepSurface,
            surfaceVariant = glass.opaqueGlass,
            onBackground = glass.textPrimary,
            onSurface = glass.textPrimary,
            onSurfaceVariant = glass.textSecondary,
            outline = glass.divider,
            error = glass.statusDanger,
        )
    } else {
        lightColorScheme(
            primary = glass.accent,
            onPrimary = glass.onAccent,
            secondary = glass.statusOnline,
            background = glass.canvasBase,
            surface = glass.deepSurface,
            surfaceVariant = glass.opaqueGlass,
            onBackground = glass.textPrimary,
            onSurface = glass.textPrimary,
            onSurfaceVariant = glass.textSecondary,
            outline = glass.divider,
            error = glass.statusDanger,
        )
    }

    CompositionLocalProvider(LocalLiquidGlass provides glass) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ArdTypography,
            content = content,
        )
    }
}

/**
 * Hosts the organic ambient backdrop inside a shared hardware [RenderNode] so every
 * [LiquidGlassSurface] above it performs real-time AGSL SDF refraction, chromatic dispersion,
 * vibrancy saturation, and dual-lobe specular rim lighting.
 */
@Composable
fun LiquidBackdropContainer(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val backdropState = remember(glass.isDark) { LiquidBackdropState(glass.isDark) }

    CompositionLocalProvider(LocalLiquidBackdrop provides backdropState) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .drawBehind {
                    val w = size.width.toInt()
                    val h = size.height.toInt()
                    if (w <= 0 || h <= 0) return@drawBehind
                    drawIntoCanvas { canvas ->
                        val native = canvas.nativeCanvas
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && native.isHardwareAccelerated) {
                            val node = backdropState.ensureRecorded(w, h, glass.isDark)
                            if (node != null) {
                                native.drawRenderNode(node)
                                return@drawIntoCanvas
                            }
                        }
                        drawOrganicAmbientBackdrop(native, size.width, size.height, glass.isDark)
                    }
                },
            content = content,
        )
    }
}

/**
 * True Liquid Glass container matching Remote-TV (`LiquidGlass`) & QWEA0/Liquid-Glass-Android:
 *  - On API 33+ with [LocalLiquidBackdrop]: full AGSL optical lens shader (6px crisp blur,
 *    48px bevel, 160px inward refraction, 0.10 RGB dispersion, 140% vibrancy, adaptive tint,
 *    dual-lobe 30°/210° specular rim highlight, zero Material drop shadow).
 *  - On API 29-32 or overlays over video SurfaceView (StreamActivity): Tier B Frosted surface
 *    with Remote-TV's dual symmetric specular rim lobes (`FrostedRimPainter` port).
 */
@Composable
fun LiquidGlassSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 28.dp,
    shape: Shape = RoundedCornerShape(cornerRadius),
    material: GlassMaterialMode = GlassMaterialMode.REGULAR,
    elevated: Boolean = false,
    accentTinted: Boolean = false,
    interactive: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
    blurAmount: Float = if (elevated) 0.18f else 0.0625f,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val useRealLens = LocalLiquidBackdrop.current != null && LiquidGlassShaders.isLensSupported()

    if (useRealLens) {
        val mediumTint = if (accentTinted) glass.accentGlassTint else Color.Transparent

        // Never apply Modifier.shadow() behind an AGSL RenderNode lens (DESIGN.md §5.3)
        Box(
            modifier = modifier
                .liquidGlassLens(
                    cornerRadius = cornerRadius,
                    material = material,
                    blurAmount = blurAmount,
                    glassTint = mediumTint,
                    interactive = interactive,
                    interactionSource = interactionSource,
                )
                .clip(shape),
            content = content,
        )
    } else {
        // Tier B Frosted fallback (StreamActivity over SurfaceView or API 29-32)
        val fillColor = when {
            accentTinted -> glass.accent.copy(alpha = 0.72f)
            material == GlassMaterialMode.CLEAR -> Color(0x6E101116)
            elevated -> Color(0xD81B1C22)
            else -> Color(0xB816171C)
        }
        val spec = if (material == GlassMaterialMode.CLEAR) 0.78f else 0.68f
        Box(
            modifier = modifier
                .clip(shape)
                .background(fillColor)
                .drawWithContent {
                    drawContent()
                    val r = minOf(cornerRadius.toPx(), minOf(size.width, size.height) * 0.5f)
                    val rimBrush = Brush.sweepGradient(
                        0.00f to Color.White.copy(alpha = spec),
                        0.16f to Color.White.copy(alpha = spec * 0.12f),
                        0.34f to Color.White.copy(alpha = spec * 0.12f),
                        0.50f to Color.White.copy(alpha = spec),
                        0.66f to Color.White.copy(alpha = spec * 0.12f),
                        0.84f to Color.White.copy(alpha = spec * 0.12f),
                        1.00f to Color.White.copy(alpha = spec),
                    )
                    drawRoundRect(
                        brush = rimBrush,
                        topLeft = Offset(0.75f, 0.75f),
                        size = Size(size.width - 1.5f, size.height - 1.5f),
                        cornerRadius = CornerRadius(r, r),
                        style = Stroke(width = 1.5f),
                    )
                },
            content = content,
        )
    }
}

/**
 * Inner control surface for buttons/pills/chips sitting *inside* a [LiquidGlassSurface] panel
 * (strictly obeying Remote-TV DESIGN.md §1.3 & §8.2: no glass stacked on top of glass).
 */
@Composable
fun LiquidInnerSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 999.dp,
    accentSelected: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val pressed = interactionSource?.collectIsPressedAsState()?.value ?: false
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 400f),
        label = "innerPress",
    )
    val shape = RoundedCornerShape(cornerRadius)
    val fill = when {
        accentSelected -> glass.accentChipTint
        pressed -> glass.innerFillPressed
        else -> glass.innerFill
    }
    val borderColor = if (accentSelected) glass.accent.copy(alpha = 0.72f) else glass.hairline.copy(alpha = 0.45f)

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(fill)
            .border(1.dp, borderColor, shape),
        content = content,
    )
}

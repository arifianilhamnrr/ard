package com.ard.client

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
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

/** Arctic Dusk: cool blue-grey night (DESIGN.md). Text stays at least 4.5:1 on every surface. */
private val ArcticDuskGlass = LiquidGlassColors(
    isDark = true,
    canvasBase = Color(0xFF0E141D),
    deepSurface = Color(0xFF17202C),
    opaqueGlass = Color(0xFF1E2938),
    innerFill = Color(0x14E6F0FF),
    innerFillPressed = Color(0x29E6F0FF),
    hairline = Color(0x3DD4E4FF),
    divider = Color(0x1FD4E4FF),
    textPrimary = Color(0xFFF1F6FB),
    textSecondary = Color(0xFFC0D0E3),
    textMuted = Color(0xFF90A5BD),
    accent = Color(0xFF5B9BEA),
    accentGlassTint = Color(0x4C5B9BEA),
    accentChipTint = Color(0x665B9BEA),
    accentSoft = Color(0x335B9BEA),
    onAccent = Color(0xFF06111F),
    statusOnline = Color(0xFF6FCFAB),
    statusOnlineSoft = Color(0x2E6FCFAB),
    statusWarm = Color(0xFFE0B36A),
    statusWarmSoft = Color(0x2EE0B36A),
    statusDanger = Color(0xFFEC8C8C),
    statusDangerSoft = Color(0x2EEC8C8C),
    dialogScrim = Color(0xB3080C12),
    glassSubtle = Color(0x14E6F0FF),
    glassElevatedTop = Color(0xF21B2534),
)

/** Glacial Mist: the light counterpart. */
private val GlacialMistGlass = LiquidGlassColors(
    isDark = false,
    canvasBase = Color(0xFFE8EEF6),
    deepSurface = Color(0xFFF5F8FC),
    opaqueGlass = Color(0xFFFFFFFF),
    innerFill = Color(0x0F17324F),
    innerFillPressed = Color(0x1F17324F),
    hairline = Color(0x2E17324F),
    divider = Color(0x1A17324F),
    textPrimary = Color(0xFF122131),
    textSecondary = Color(0xFF395069),
    textMuted = Color(0xFF536B85),
    accent = Color(0xFF2D6CA6),
    accentGlassTint = Color(0x4C2D6CA6),
    accentChipTint = Color(0x332D6CA6),
    accentSoft = Color(0x1F2D6CA6),
    onAccent = Color(0xFFF7FBFF),
    statusOnline = Color(0xFF237A62),
    statusOnlineSoft = Color(0x22237A62),
    statusWarm = Color(0xFF8A5F17),
    statusWarmSoft = Color(0x22996B1B),
    statusDanger = Color(0xFFB64343),
    statusDangerSoft = Color(0x22B64343),
    dialogScrim = Color(0x8A0E1A2A),
    glassSubtle = Color(0x0F17324F),
    glassElevatedTop = Color(0xF7FFFFFF),
)

val LocalLiquidGlass = staticCompositionLocalOf { ArcticDuskGlass }

private val ArdTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp,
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
    titleSmall = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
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
        fontSize = 14.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = GeistFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
)

@Composable
fun ArdLiquidTheme(
    darkTheme: Boolean = true, // Dark-first per DESIGN.md §1.4 ("Gelap lebih dulu")
    content: @Composable () -> Unit,
) {
    val glass = if (darkTheme) ArcticDuskGlass else GlacialMistGlass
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
    cornerRadius: Dp = 22.dp,
    shape: Shape = RoundedCornerShape(cornerRadius),
    material: GlassMaterialMode = GlassMaterialMode.REGULAR,
    elevated: Boolean = false,
    accentTinted: Boolean = false,
    interactive: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
    blurAmount: Float = when {
        material == GlassMaterialMode.FROSTED -> 0.42f
        elevated -> 0.18f
        else -> 0.0625f
    },
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val useRealLens = LocalLiquidBackdrop.current != null && LiquidGlassShaders.isLensSupported()

    if (useRealLens) {
        val mediumTint = if (accentTinted) glass.accentGlassTint else Color.Transparent
        val frostedVeil = if (material == GlassMaterialMode.FROSTED) {
            Modifier.background(
                Brush.verticalGradient(
                    colors = listOf(
                        glass.glassElevatedTop,
                        glass.deepSurface.copy(alpha = 0.92f),
                    )
                )
            )
        } else {
            Modifier
        }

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
                .clip(shape)
                .then(frostedVeil),
            content = content,
        )
    } else {
        // Layered Frosted Liquid Glass (for StreamActivity FPS bar & HUD over video SurfaceView, or API 29-32)
        val fillBrush = when {
            accentTinted -> Brush.verticalGradient(
                listOf(glass.accent.copy(alpha = 0.78f), glass.accent.copy(alpha = 0.64f))
            )
            material == GlassMaterialMode.FROSTED || elevated -> Brush.verticalGradient(
                listOf(glass.glassElevatedTop, glass.deepSurface.copy(alpha = 0.95f))
            )
            material == GlassMaterialMode.CLEAR -> Brush.verticalGradient(
                listOf(glass.deepSurface.copy(alpha = 0.55f), glass.deepSurface.copy(alpha = 0.45f))
            )
            else -> Brush.verticalGradient(
                listOf(glass.opaqueGlass.copy(alpha = 0.72f), glass.deepSurface.copy(alpha = 0.66f))
            )
        }
        val topSheen = Brush.verticalGradient(
            0.00f to Color(0x12FFFFFF),
            0.35f to Color(0x04FFFFFF),
            1.00f to Color.Transparent,
        )
        val spec = if (glass.isDark) 0.30f else 0.85f
        Box(
            modifier = modifier
                .clip(shape)
                .background(fillBrush)
                .background(topSheen)
                .drawWithContent {
                    drawContent()
                    val r = minOf(cornerRadius.toPx(), minOf(size.width, size.height) * 0.5f)
                    val rimBrush = Brush.sweepGradient(
                        0.00f to Color.White.copy(alpha = spec),
                        0.16f to Color.White.copy(alpha = spec * 0.16f),
                        0.34f to Color.White.copy(alpha = spec * 0.16f),
                        0.50f to Color.White.copy(alpha = spec * 0.92f),
                        0.66f to Color.White.copy(alpha = spec * 0.16f),
                        0.84f to Color.White.copy(alpha = spec * 0.16f),
                        1.00f to Color.White.copy(alpha = spec),
                    )
                    drawRoundRect(
                        brush = rimBrush,
                        topLeft = Offset(0.75f, 0.75f),
                        size = Size(size.width - 1.5f, size.height - 1.5f),
                        cornerRadius = CornerRadius(r, r),
                        style = Stroke(width = 1.4f),
                    )
                },
            content = content,
        )
    }
}

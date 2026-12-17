package com.ard.client

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Immutable
data class LiquidGlassColors(
    val isDark: Boolean,
    val canvasFallbackTop: Color,
    val canvasFallbackMid: Color,
    val canvasFallbackBottom: Color,
    val glassFillTop: Color,
    val glassFillBottom: Color,
    val glassElevatedTop: Color,
    val glassElevatedBottom: Color,
    val glassSubtle: Color,
    val glassPressed: Color,
    val lensTint: Color,
    val lensElevatedTint: Color,
    val lensAccentTint: Color,
    val rimStart: Color,
    val rimMid: Color,
    val rimEnd: Color,
    val topSheen: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val accentSoft: Color,
    val onAccent: Color,
    val statusOnline: Color,
    val statusOnlineSoft: Color,
    val statusWarm: Color,
    val statusWarmSoft: Color,
    val statusDanger: Color,
    val statusDangerSoft: Color,
    val shadowAmbient: Color,
)

private val ArcticDuskGlass = LiquidGlassColors(
    isDark = true,
    canvasFallbackTop = Color(0xFF0A1628),
    canvasFallbackMid = Color(0xFF10243E),
    canvasFallbackBottom = Color(0xFF163252),
    glassFillTop = Color(0x9416263A),
    glassFillBottom = Color(0x78101E30),
    glassElevatedTop = Color(0xBD1B2F47),
    glassElevatedBottom = Color(0xA8132234),
    glassSubtle = Color(0x4D233B57),
    glassPressed = Color(0x73325275),
    // Subtle translucent cool glass medium so crisp refraction & chromatic rim stay vivid
    lensTint = Color(0x2624538A),
    lensElevatedTint = Color(0x471B3E6B),
    lensAccentTint = Color(0x701C7CE8),
    rimStart = Color(0x75E6F2FF),
    rimMid = Color(0x22B4CEE8),
    rimEnd = Color(0x4D94B8DC),
    topSheen = Color(0x26FFFFFF),
    divider = Color(0x2EBBD3EB),
    textPrimary = Color(0xFFF4F8FC),
    textSecondary = Color(0xFFC2D4E8),
    textMuted = Color(0xFF93ADC7),
    accent = Color(0xFF5FA4E8),
    accentSoft = Color(0x335FA4E8),
    onAccent = Color(0xFFF6FAFF),
    statusOnline = Color(0xFF6DD1B5),
    statusOnlineSoft = Color(0x2B6DD1B5),
    statusWarm = Color(0xFFE3C17A),
    statusWarmSoft = Color(0x2BE3C17A),
    statusDanger = Color(0xFFE58C8C),
    statusDangerSoft = Color(0x2BE58C8C),
    shadowAmbient = Color(0x42040A14),
)

private val GlacialMistGlass = LiquidGlassColors(
    isDark = false,
    canvasFallbackTop = Color(0xFFDCE9F7),
    canvasFallbackMid = Color(0xFFC5DAF0),
    canvasFallbackBottom = Color(0xFFA5C3E2),
    glassFillTop = Color(0xA8F7FBFF),
    glassFillBottom = Color(0x8AE6F0FA),
    glassElevatedTop = Color(0xD4FAFCFF),
    glassElevatedBottom = Color(0xC2ECF3FB),
    glassSubtle = Color(0x5CC8DBEE),
    glassPressed = Color(0x88B3CCE4),
    lensTint = Color(0x2EF2F8FF),
    lensElevatedTint = Color(0x5CF6FAFF),
    lensAccentTint = Color(0x821A73D9),
    rimStart = Color(0xF5FFFFFF),
    rimMid = Color(0x558CAACA),
    rimEnd = Color(0xCCFFFFFF),
    topSheen = Color(0x66FFFFFF),
    divider = Color(0x30486584),
    textPrimary = Color(0xFF0E1D2D),
    textSecondary = Color(0xFF2F4863),
    textMuted = Color(0xFF4A647F),
    accent = Color(0xFF1F66AE),
    accentSoft = Color(0x261F66AE),
    onAccent = Color(0xFFF8FCFF),
    statusOnline = Color(0xFF1B775F),
    statusOnlineSoft = Color(0x241B775F),
    statusWarm = Color(0xFF966614),
    statusWarmSoft = Color(0x24966614),
    statusDanger = Color(0xFFB53D3D),
    statusDangerSoft = Color(0x24B53D3D),
    shadowAmbient = Color(0x221B324D),
)

val LocalLiquidGlass = staticCompositionLocalOf { ArcticDuskGlass }

private val ArdTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.4).sp,
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 19.sp,
        lineHeight = 25.sp,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.1).sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
    ),
)

@Composable
fun ArdLiquidTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val glass = if (darkTheme) ArcticDuskGlass else GlacialMistGlass
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = glass.accent,
            onPrimary = glass.onAccent,
            secondary = glass.statusOnline,
            background = glass.canvasFallbackTop,
            surface = Color(0xFF142336),
            surfaceVariant = Color(0xFF1D3149),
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
            background = glass.canvasFallbackTop,
            surface = Color(0xFFF3F8FD),
            surfaceVariant = Color(0xFFDFECF8),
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
 * Hosts the CRISP, unblurred scenic backdrop + layered cool blue/teal glacial curves inside
 * a shared hardware RenderNode so every [LiquidGlassSurface] and [LiquidGlassPill] above it
 * performs real-time AGSL SDF refraction, chromatic dispersion, and tilt-reactive specular rim lighting.
 */
@Composable
fun LiquidBackdropContainer(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val bgRes = if (glass.isDark) R.drawable.bg_scenery_dark else R.drawable.bg_scenery_light
    val bitmap = rememberDecodedSceneryBitmap(bgRes)
    val backdropState = remember(glass.isDark) { LiquidBackdropState(glass.isDark) }

    BindLiquidLightSensor(backdropState)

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
                            val node = backdropState.ensureRecorded(w, h, bitmap, glass.isDark)
                            if (node != null) {
                                native.drawRenderNode(node)
                                return@drawIntoCanvas
                            }
                        }
                        drawCrispBackdropContent(native, size.width, size.height, bitmap, glass.isDark)
                    }
                },
            content = content,
        )
    }
}

/**
 * True iOS 26 Liquid Glass container powered by the AGSL optical lens shader (API 33+):
 *  - Real SDF edge bending & gravitational-lens rim compression ring
 *  - Physical RGB chromatic dispersion along the bevel normal
 *  - Dual-lobe directional specular rim highlights (tilts with gravity sensor)
 *  - Apple vibrancy curve + subtle translucent tint for crisp readability
 *  - Graceful frosted fallback on Android 10–12 (API 29–32)
 */
@Composable
fun LiquidGlassSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 24.dp,
    shape: Shape = RoundedCornerShape(cornerRadius),
    elevated: Boolean = false,
    accentTinted: Boolean = false,
    interactive: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
    blurRadius: Dp = if (elevated) 16.dp else 10.dp,
    refractionHeight: Dp = if (elevated) 62.dp else 78.dp,
    dispersion: Float = if (elevated) 0.16f else 0.22f,
    shadowElevation: Dp = if (elevated) 14.dp else 8.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val glass = LocalLiquidGlass.current
    val useRealLens = LocalLiquidBackdrop.current != null && LiquidGlassShaders.isLensSupported()

    if (useRealLens) {
        val mediumTint = when {
            accentTinted -> glass.lensAccentTint
            elevated -> glass.lensElevatedTint
            else -> glass.lensTint
        }
        val surfaceTint = when {
            accentTinted -> Color.Transparent
            elevated -> if (glass.isDark) Color(0x40102542) else Color(0x52F5FAFF)
            else -> if (glass.isDark) Color(0x260F2442) else Color(0x28F4FAFF)
        }
        val dimAmt = if (glass.isDark && !accentTinted) (if (elevated) 0.12f else 0.05f) else 0.0f

        // IMPORTANT: Do NOT apply Modifier.shadow() behind a real AGSL RenderNode lens — Compose's
        // shadow draws an opaque dark fill inside the shape that turns translucent glass black!
        Box(
            modifier = modifier
                .liquidGlassLens(
                    cornerRadius = cornerRadius,
                    blurRadius = blurRadius,
                    bevelWidthDp = if (elevated) 26.dp else 30.dp,
                    refractionHeightDp = refractionHeight,
                    dispersion = dispersion,
                    specStrength = if (glass.isDark) 1.05f else 1.25f,
                    glassTint = mediumTint,
                    tintColor = surfaceTint,
                    adaptiveTint = false,
                    dimAmount = dimAmt,
                    saturation = 1.30f,
                    interactive = interactive,
                    interactionSource = interactionSource,
                )
                .clip(shape),
            content = content,
        )
    } else {
        // Fallback for API 29-32 or contexts without a backdrop node (e.g. StreamActivity over SurfaceView)
        val fillBrush = Brush.verticalGradient(
            colors = when {
                accentTinted -> listOf(glass.accent.copy(alpha = 0.88f), glass.accent.copy(alpha = 0.78f))
                elevated -> listOf(glass.glassElevatedTop, glass.glassElevatedBottom)
                else -> listOf(glass.glassFillTop, glass.glassFillBottom)
            }
        )
        val rimBrush = Brush.linearGradient(
            colors = listOf(glass.rimStart, glass.rimMid, glass.rimEnd),
            start = Offset.Zero,
            end = Offset(900f, 900f),
        )
        val sheenBrush = Brush.verticalGradient(
            0.0f to glass.topSheen,
            0.22f to Color.Transparent,
        )
        Box(
            modifier = modifier
                .shadow(
                    elevation = shadowElevation,
                    shape = shape,
                    ambientColor = glass.shadowAmbient,
                    spotColor = glass.shadowAmbient,
                )
                .clip(shape)
                .background(fillBrush)
                .background(sheenBrush)
                .border(width = 1.dp, brush = rimBrush, shape = shape),
            content = content,
        )
    }
}

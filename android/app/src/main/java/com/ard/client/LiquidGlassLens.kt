package com.ard.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Real iOS 26 Liquid Glass 2.0 AGSL optical lens renderer for Jetpack Compose (API 33+),
 * faithfully modeled on QWEA0/Liquid-Glass-Android (MIT):
 *  - Real-time rounded-box SDF with 1.5px anti-aliased edge coverage
 *  - Inverse-power gravitational-lens bevel profile ((1 + 4t)^-p) compressing the rim
 *  - Physical RGB chromatic dispersion along the SDF outward normal
 *  - Touch-driven liquid magnification bubble + press response
 *  - Apple nonlinear vibrancy saturation curve + per-pixel adaptive tint
 *  - Dual-lobe directional specular rim highlight (30° / 210° + inner lit glow) driven by gravity sensor
 */
object LiquidGlassShaders {
    private const val TAG = "ArdLiquidGlass"

    @Volatile
    var shaderBroken: Boolean = false
        private set

    fun isLensSupported(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !shaderBroken

    internal fun markBroken(t: Throwable) {
        Log.e(TAG, "AGSL Liquid Glass shader failed; falling back to frosted surface", t)
        shaderBroken = true
    }

    const val DEFAULT_LIGHT_X = 0.866f
    const val DEFAULT_LIGHT_Y = 0.500f

    const val LENS_AGSL = """
        uniform shader content;
        uniform float  margin;
        uniform float2 viewSize;
        uniform float4 shape1;
        uniform float4 radii1;
        uniform float  rimSoft;
        uniform float  bevel;
        uniform float  refractPx;
        uniform float  falloff;
        uniform float2 sampleLo;
        uniform float2 sampleHi;
        uniform float  dispersion;
        uniform float2 lightDir;
        uniform float  specStrength;
        uniform float  rimBandMax;
        uniform float4 tintColor;
        uniform float  adaptiveTint;
        uniform float4 glassTint;
        uniform float  dimAmount;
        uniform float  satFactor;
        uniform float  press;
        uniform float2 touchPos;
        uniform float  touchAmp;

        float sdRoundedBox4(float2 p, float2 b, float4 r) {
            float rx = (p.x > 0.0) ? ((p.y > 0.0) ? r.z : r.y) : ((p.y > 0.0) ? r.w : r.x);
            float2 q = abs(p) - b + rx;
            return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - rx;
        }

        float lensSDF(float2 p) {
            return sdRoundedBox4(p - shape1.xy, shape1.zw, radii1);
        }

        half4 main(float2 coord) {
            float2 p = coord - float2(margin, margin);
            if (p.x < 0.0 || p.y < 0.0 || p.x > viewSize.x || p.y > viewSize.y) {
                return half4(0.0);
            }
            float d = lensSDF(p);

            // 1.5px anti-aliased SDF coverage; outside shape is fully transparent
            float cov = clamp(0.5 - d / 1.5, 0.0, 1.0);
            if (cov <= 0.004) {
                return half4(0.0);
            }

            // Screen-space outward normal via numerical SDF gradient
            float2 n = float2(
                lensSDF(p + float2(1.0, 0.0)) - lensSDF(p - float2(1.0, 0.0)),
                lensSDF(p + float2(0.0, 1.0)) - lensSDF(p - float2(0.0, 1.0))
            );
            float nLen = length(n);
            if (nLen > 0.0001) {
                n = n / nLen;
            } else {
                n = float2(0.0, -1.0);
            }

            // Gravitational-lens inverse-power bevel profile (iOS 26 compressed rim ring)
            float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
            float edge = 1.0 - t;
            float slope;
            if (falloff > 0.001) {
                float gB = pow(5.0, -falloff);
                slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);
            } else {
                slope = edge * edge;
            }

            // Inward optical refraction along normal (matching iOS 26)
            float refr = refractPx * (1.0 + 0.55 * press);
            float2 offset = n * (-1.0 * slope * refr);

            // Touch-driven liquid magnification bubble under finger
            if (touchAmp > 0.001) {
                float2 tp = p - touchPos;
                float tr = length(tp);
                float sigma = max(max(shape1.z, shape1.w), 1.0);
                float bump = touchAmp * exp(-(tr * tr) / (sigma * sigma * 0.30));
                if (tr > 1.0) {
                    offset -= (tp / tr) * (bump * refr * 0.45);
                }
            }

            // Physical RGB chromatic dispersion along bevel normal
            float2 cR = clamp(coord + offset * (1.0 - dispersion * slope), sampleLo, sampleHi);
            float2 cG = clamp(coord + offset, sampleLo, sampleHi);
            float2 cB = clamp(coord + offset * (1.0 + dispersion * slope), sampleLo, sampleHi);

            float3 col;
            if (rimSoft > 0.01 && slope > 0.001) {
                float2 sm = n * (rimSoft * slope);
                float2 cR1 = clamp(cR - sm, sampleLo, sampleHi);
                float2 cR2 = clamp(cR + sm, sampleLo, sampleHi);
                float2 cG1 = clamp(cG - sm, sampleLo, sampleHi);
                float2 cG2 = clamp(cG + sm, sampleLo, sampleHi);
                float2 cB1 = clamp(cB - sm, sampleLo, sampleHi);
                float2 cB2 = clamp(cB + sm, sampleLo, sampleHi);
                col = float3(
                    (content.eval(cR).r + content.eval(cR1).r + content.eval(cR2).r) / 3.0,
                    (content.eval(cG).g + content.eval(cG1).g + content.eval(cG2).g) / 3.0,
                    (content.eval(cB).b + content.eval(cB1).b + content.eval(cB2).b) / 3.0
                );
            } else {
                col = float3(
                    content.eval(cR).r,
                    content.eval(cG).g,
                    content.eval(cB).b
                );
            }

            // Nonlinear Apple vibrancy saturation curve (protects highlights & already-vivid hues)
            float lum = dot(col, float3(0.2126, 0.7152, 0.0722));
            if (satFactor <= 1.0) {
                col = mix(float3(lum), col, satFactor);
            } else {
                float satNow = max(col.r, max(col.g, col.b)) - min(col.r, min(col.g, col.b));
                float room = 1.0 - smoothstep(0.2, 0.85, satNow);
                float hl = 1.0 - smoothstep(0.75, 0.98, lum);
                float amount = 1.0 + (satFactor - 1.0) * mix(0.3, 1.0, room * hl);
                col = clamp(mix(float3(lum), col, amount), float3(0.0), float3(1.0));
            }

            // Per-pixel adaptive tint or explicit frosted tint + subtle readability dim
            if (adaptiveTint > 0.5) {
                float lumT = dot(col, float3(0.2126, 0.7152, 0.0722));
                float e = smoothstep(0.35, 0.75, lumT);
                col = mix(col, float3(1.0 - e), 0.14 + 0.08 * e);
            } else if (tintColor.a > 0.002) {
                col = mix(col, tintColor.rgb, tintColor.a);
            }
            col = col * (1.0 - dimAmount);

            // Colored optical medium (absorption + subtle cool scatter before surface reflection)
            if (glassTint.a > 0.002) {
                float lumTint = dot(col, float3(0.2126, 0.7152, 0.0722));
                float3 absorbed = col * mix(float3(1.0), glassTint.rgb, 0.80);
                float3 scattered = glassTint.rgb * (0.36 * (1.0 - lumTint));
                col = mix(col, clamp(absorbed + scattered, float3(0.0), float3(1.0)), glassTint.a);
            }

            // Dual-lobe directional specular highlight (30° lit side + 210° internal reflection)
            float facing = dot(n, -lightDir);
            float lobeF = pow(max(facing, 0.0), 4.5);
            float lobeB = pow(max(-facing, 0.0), 4.5);

            float bandW = clamp(bevel * 0.30, 2.0, rimBandMax);
            float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);
            float glow = glowIn * pow(clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0), 1.5) * cov;
            float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;
            float spec = (hair * 0.78 * (lobeF + lobeB) + glow * 0.14 * lobeF)
                         * specStrength * (1.0 - 0.30 * press);
            col += float3(spec);

            col = clamp(col, float3(0.0), float3(1.0));
            return half4(half3(col * cov), half(cov));
        }
    """
}

@Stable
class LiquidBackdropState(
    val isDark: Boolean,
) {
    var widthPx: Int = 0
        private set
    var heightPx: Int = 0
        private set
    private var recordedBitmap: Bitmap? = null
    private var recordedDark: Boolean = isDark
    var lightX by mutableFloatStateOf(LiquidGlassShaders.DEFAULT_LIGHT_X)
    var lightY by mutableFloatStateOf(LiquidGlassShaders.DEFAULT_LIGHT_Y)
    var revision by mutableIntStateOf(0)

    val backdropNode: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        RenderNode("ArdLiquidBackdrop")
    } else {
        null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun ensureRecorded(width: Int, height: Int, bitmap: Bitmap?, isDark: Boolean): RenderNode? {
        val node = backdropNode as? RenderNode ?: return null
        if (width <= 0 || height <= 0) return null
        if (widthPx == width && heightPx == height && recordedBitmap === bitmap && recordedDark == isDark && node.hasDisplayList()) {
            return node
        }
        widthPx = width
        heightPx = height
        recordedBitmap = bitmap
        recordedDark = isDark
        node.setPosition(0, 0, width, height)
        val c: Canvas = node.beginRecording(width, height)
        try {
            drawCrispBackdropContent(c, width.toFloat(), height.toFloat(), bitmap, isDark)
        } finally {
            node.endRecording()
        }
        return node
    }
}

val LocalLiquidBackdrop = compositionLocalOf<LiquidBackdropState?> { null }

/**
 * Draws the crisp, luminous cool sapphire-blue & glacial-teal scenic backdrop + sculpted
 * architectural light spheres (modeled directly on QWEA0/Liquid-Glass-Android's showcase)
 * so real AGSL SDF refraction, rim compression, and RGB chromatic dispersion read vividly.
 */
internal fun drawCrispBackdropContent(
    canvas: Canvas,
    w: Float,
    h: Float,
    bitmap: Bitmap?,
    isDark: Boolean,
) {
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = LinearGradient(
            0f, 0f, w * 0.45f, h,
            if (isDark) intArrayOf(0xFF0A2458.toInt(), 0xFF123A7E.toInt(), 0xFF174B94.toInt())
            else intArrayOf(0xFFD5E6FA.toInt(), 0xFFB8D4F4.toInt(), 0xFF94BCE8.toInt()),
            floatArrayOf(0f, 0.50f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawRect(0f, 0f, w, h, bgPaint)

    if (bitmap != null && !bitmap.isRecycled) {
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        val scale = maxOf(w / bw, h / bh)
        val dw = bw * scale
        val dh = bh * scale
        val left = (w - dw) * 0.5f
        val top = (h - dh) * 0.5f
        val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = if (isDark) 175 else 210
        }
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + dw, top + dh), bmpPaint)
    }

    // Luminous sculpted cobalt-sapphire sphere (upper-right, crisp edge so glass rims bend it dramatically)
    val r1 = maxOf(w, h) * 0.46f
    val cx1 = w * 0.72f
    val cy1 = h * 0.28f
    val sphere1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx1 - r1 * 0.25f, cy1 - r1 * 0.22f, r1 * 1.15f,
            if (isDark) intArrayOf(0xE063A4F5.toInt(), 0xCC2C6FD1.toInt(), 0xAA133B82.toInt())
            else intArrayOf(0xEB8BC1FA.toInt(), 0xD44C8CE0.toInt(), 0xB82A67BA.toInt()),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(cx1, cy1, r1, sphere1)

    val rim1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(w, h) * 0.0055f
        color = if (isDark) 0x80BFE0FF.toInt() else 0xB8FFFFFF.toInt()
    }
    canvas.drawCircle(cx1, cy1, r1, rim1)

    // Sculpted glacial aqua-teal sphere (lower-left, matching QWEA0/Liquid-Glass-Android calm contrast)
    val r2 = maxOf(w, h) * 0.44f
    val cx2 = w * 0.16f
    val cy2 = h * 0.84f
    val sphere2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx2 + r2 * 0.18f, cy2 - r2 * 0.24f, r2 * 1.1f,
            if (isDark) intArrayOf(0xE041C7C4.toInt(), 0xCC229A9F.toInt(), 0xB011576C.toInt())
            else intArrayOf(0xEB6CDCD6.toInt(), 0xCC3CB3B8.toInt(), 0xB0258194.toInt()),
            floatArrayOf(0f, 0.60f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(cx2, cy2, r2, sphere2)

    val rim2 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(w, h) * 0.005f
        color = if (isDark) 0x7AB8FAFC.toInt() else 0xB0F0FFFF.toInt()
    }
    canvas.drawCircle(cx2, cy2, r2, rim2)

    // Soft silver-blue atmospheric arc across top-left for left rail glass refraction
    val r3 = maxOf(w, h) * 0.30f
    val cx3 = w * 0.08f
    val cy3 = h * 0.14f
    val sphere3 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            cx3, cy3, r3,
            if (isDark) intArrayOf(0xA64B89D9.toInt(), 0x55225699.toInt(), 0x00102A54)
            else intArrayOf(0xB8FFFFFF.toInt(), 0x66A9CEF4.toInt(), 0x008BB8E6),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(cx3, cy3, r3, sphere3)

    // Subtle crisp glass horizon band so cards at every scroll position cross rich contrast edges
    val bandPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = maxOf(w, h) * 0.0035f
        color = if (isDark) 0x45A8D4FF else 0x70FFFFFF
    }
    canvas.drawCircle(w * 0.45f, h * 0.55f, maxOf(w, h) * 0.34f, bandPaint)
}

/**
 * Gravity-sensor light direction controller (ported from QWEA0/Liquid-Glass-Android LightSourceController)
 * so tilting the tablet subtly shifts the iOS 26 dual-lobe specular glass rim highlights.
 */
@Composable
fun BindLiquidLightSensor(state: LiquidBackdropState) {
    val context = LocalContext.current
    DisposableEffect(context, state) {
        val sm = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || sensor == null) {
            onDispose { }
        } else {
            var curX = LiquidGlassShaders.DEFAULT_LIGHT_X
            var curY = LiquidGlassShaders.DEFAULT_LIGHT_Y
            var lastX = curX
            var lastY = curY
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    val gx = event.values[0]
                    val gy = event.values[1]
                    val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching { context.display.rotation }.getOrNull() ?: Surface.ROTATION_0
                    } else {
                        Surface.ROTATION_0
                    }
                    val ux: Float
                    val uy: Float
                    when (rot) {
                        Surface.ROTATION_90 -> { ux = -gy; uy = gx }
                        Surface.ROTATION_180 -> { ux = -gx; uy = -gy }
                        Surface.ROTATION_270 -> { ux = gy; uy = -gx }
                        else -> { ux = gx; uy = gy }
                    }
                    val planar = sqrt(ux * ux + uy * uy)
                    val tilt = (planar / SensorManager.GRAVITY_EARTH).coerceIn(0f, 1f)
                    var tx = LiquidGlassShaders.DEFAULT_LIGHT_X
                    var ty = LiquidGlassShaders.DEFAULT_LIGHT_Y
                    if (planar > 0.5f) {
                        val inv = 1f / planar
                        val sx = -ux * inv
                        val sy = uy * inv
                        tx = sx * tilt + LiquidGlassShaders.DEFAULT_LIGHT_X * (1f - tilt)
                        ty = sy * tilt + LiquidGlassShaders.DEFAULT_LIGHT_Y * (1f - tilt)
                    }
                    val len = sqrt(tx * tx + ty * ty)
                    if (len > 1e-4f) {
                        tx /= len
                        ty /= len
                    }
                    curX += (tx - curX) * 0.14f
                    curY += (ty - curY) * 0.14f
                    val nLen = sqrt(curX * curX + curY * curY)
                    if (nLen > 1e-4f) {
                        curX /= nLen
                        curY /= nLen
                    }
                    if (abs(curX - lastX) > 0.012f || abs(curY - lastY) > 0.012f) {
                        lastX = curX
                        lastY = curY
                        state.lightX = (curX * 100f).roundToInt() / 100f
                        state.lightY = (curY * 100f).roundToInt() / 100f
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
            onDispose {
                sm.unregisterListener(listener)
            }
        }
    }
}

@Composable
fun rememberDecodedSceneryBitmap(@DrawableRes resId: Int): Bitmap? {
    val context = LocalContext.current
    return remember(resId) {
        runCatching {
            BitmapFactory.decodeResource(context.resources, resId)
        }.getOrNull()
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class ComposeLensNodeHolder {
    val renderNode = RenderNode("ArdGlassLens")
    var shader: RuntimeShader? = null
    var lastEffectKey: String? = null
}

/**
 * Applies the real QWEA0/Liquid-Glass-Android AGSL optical lens shader behind a Compose surface
 * by sampling [LocalLiquidBackdrop]'s hardware [RenderNode] at this node's live root position.
 *
 * Includes:
 * - Adaptive bevel/refraction scaling for both small pills and large cards
 * - Real gravitational-lens rim refraction + physical RGB dispersion
 * - Dual-lobe specular edge highlight reacting to device tilt
 * - Optional interactive touch liquid bubble + gentle press scale
 */
fun Modifier.liquidGlassLens(
    cornerRadius: Dp,
    blurRadius: Dp = 14.dp,
    bevelWidthDp: Dp = 22.dp,
    refractionHeightDp: Dp = 44.dp,
    dispersion: Float = 0.14f,
    specStrength: Float = 1.0f,
    glassTint: Color = Color.Transparent,
    tintColor: Color = Color.Transparent,
    adaptiveTint: Boolean = true,
    dimAmount: Float = 0.0f,
    saturation: Float = 1.24f,
    interactive: Boolean = false,
    interactionSource: MutableInteractionSource? = null,
): Modifier = composed {
    val backdrop = LocalLiquidBackdrop.current
    if (backdrop == null || !LiquidGlassShaders.isLensSupported()) {
        return@composed this
    }

    val density = LocalDensity.current
    val holder = remember { ComposeLensNodeHolder() }
    var posInRoot by remember { mutableStateOf(Offset.Zero) }
    var touchLocal by remember { mutableStateOf(Offset.Zero) }
    var pointerDown by remember { mutableStateOf(false) }

    val pressedFromSource = interactionSource?.collectIsPressedAsState()?.value ?: false
    val isPressed = interactive && (pointerDown || pressedFromSource)
    val pressAnim by animateFloatAsState(
        targetValue = if (isPressed) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
        label = "liquidPress",
    )

    val scaleMod = if (interactive) {
        Modifier
            .graphicsLayer {
                val s = 1f - 0.025f * pressAnim
                scaleX = s
                scaleY = s
            }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val ev = awaitPointerEvent(PointerEventPass.Initial)
                        val change = ev.changes.firstOrNull()
                        if (change != null) {
                            touchLocal = change.position
                            pointerDown = ev.changes.any { it.pressed }
                        }
                    }
                }
            }
    } else {
        Modifier
    }

    val blurPx = with(density) { blurRadius.toPx() }
    val cornerPx = with(density) { cornerRadius.toPx() }
    val rawBevelPx = with(density) { bevelWidthDp.toPx() }
    val rawRefractPx = with(density) { refractionHeightDp.toPx() }
    val smallRefPx = with(density) { 110.dp.toPx() }

    // Subscribe to live light angle & backdrop revision
    val lightX = backdrop.lightX
    val lightY = backdrop.lightY
    val backdropRev = backdrop.revision

    this
        .then(scaleMod)
        .onGloballyPositioned { coords ->
            posInRoot = coords.positionInRoot()
        }
        .drawBehind {
            // Subscribe to live light angle & backdrop revision
            val w = size.width.roundToInt()
            val h = size.height.roundToInt()
            if (w <= 2 || h <= 2 || backdrop.widthPx <= 0 || backdrop.heightPx <= 0) return@drawBehind
            val bgNode = backdrop.backdropNode as? RenderNode ?: return@drawBehind
            if (!bgNode.hasDisplayList()) return@drawBehind

            val shortSide = min(w, h).toFloat()
            val effCorner = min(cornerPx, shortSide * 0.5f)
            // Exact adaptiveLensScale policy from QWEA0/Liquid-Glass-Android
            val effBevel = min(rawBevelPx, shortSide * 0.30f).coerceAtLeast(6f)
            val smallScale = min(1f, shortSide / smallRefPx)
            val effRefract = min(rawRefractPx * smallScale, shortSide * 0.68f)
            val rimBandMax = min(with(density) { 6.dp.toPx() }, shortSide * 0.06f).coerceAtLeast(2f)
            val margin = (blurPx * 2.2f).roundToInt().coerceIn(8, 72)

            val recW = w + 2 * margin
            val recH = h + 2 * margin
            val pressQ = (pressAnim * 50f).roundToInt() / 50f
            val txQ = if (pressQ > 0.01f) (touchLocal.x / 4f).roundToInt() * 4f else w * 0.5f
            val tyQ = if (pressQ > 0.01f) (touchLocal.y / 4f).roundToInt() * 4f else h * 0.5f

            val effectKey = "$w:$h:$margin:${effCorner.roundToInt()}:${blurPx.roundToInt()}:" +
                "${lightX}:${lightY}:${pressQ}:${txQ.roundToInt()}:${tyQ.roundToInt()}:" +
                "${glassTint.toArgb()}:${tintColor.toArgb()}:${adaptiveTint}:${dimAmount}:${specStrength}"

            if (holder.lastEffectKey != effectKey) {
                try {
                    val sh = holder.shader ?: RuntimeShader(LiquidGlassShaders.LENS_AGSL).also {
                        holder.shader = it
                    }
                    sh.setFloatUniform("margin", margin.toFloat())
                    sh.setFloatUniform("viewSize", w.toFloat(), h.toFloat())
                    sh.setFloatUniform("shape1", w * 0.5f, h * 0.5f, w * 0.5f, h * 0.5f)
                    sh.setFloatUniform("radii1", effCorner, effCorner, effCorner, effCorner)
                    sh.setFloatUniform("rimSoft", 2.2f)
                    sh.setFloatUniform("bevel", effBevel)
                    sh.setFloatUniform("refractPx", effRefract)
                    sh.setFloatUniform("falloff", 2.0f)
                    sh.setFloatUniform("sampleLo", margin + 1f, margin + 1f)
                    sh.setFloatUniform("sampleHi", margin + w - 1f, margin + h - 1f)
                    sh.setFloatUniform("dispersion", dispersion)
                    sh.setFloatUniform("lightDir", lightX, lightY)
                    sh.setFloatUniform("specStrength", specStrength)
                    sh.setFloatUniform("rimBandMax", rimBandMax)

                    val tc = tintColor.toArgb()
                    sh.setFloatUniform(
                        "tintColor",
                        AndroidColor.red(tc) / 255f,
                        AndroidColor.green(tc) / 255f,
                        AndroidColor.blue(tc) / 255f,
                        AndroidColor.alpha(tc) / 255f,
                    )
                    sh.setFloatUniform("adaptiveTint", if (adaptiveTint) 1f else 0f)

                    val gc = glassTint.toArgb()
                    sh.setFloatUniform(
                        "glassTint",
                        AndroidColor.red(gc) / 255f,
                        AndroidColor.green(gc) / 255f,
                        AndroidColor.blue(gc) / 255f,
                        AndroidColor.alpha(gc) / 255f,
                    )
                    sh.setFloatUniform("dimAmount", dimAmount)
                    sh.setFloatUniform("satFactor", saturation)
                    sh.setFloatUniform("press", pressQ)
                    sh.setFloatUniform("touchPos", txQ, tyQ)
                    sh.setFloatUniform("touchAmp", pressQ * 0.85f)

                    val lensEffect = RenderEffect.createRuntimeShaderEffect(sh, "content")
                    val chained = if (blurPx > 0.5f) {
                        RenderEffect.createChainEffect(
                            lensEffect,
                            RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP),
                        )
                    } else {
                        lensEffect
                    }
                    holder.renderNode.setRenderEffect(chained)
                    holder.lastEffectKey = effectKey
                } catch (t: Throwable) {
                    LiquidGlassShaders.markBroken(t)
                    return@drawBehind
                }
            }

            // Use backdropRev so Compose redraws when backdrop resizes/theme flips
            if (backdropRev < 0) return@drawBehind

            val node = holder.renderNode
            node.setPosition(-margin, -margin, w + margin, h + margin)
            val recCanvas = node.beginRecording(recW, recH)
            try {
                // Clamp backdrop origin when inside dialogs whose root origin starts at (0,0)
                val ox = posInRoot.x.coerceIn(0f, (backdrop.widthPx - w).coerceAtLeast(0).toFloat())
                val oy = posInRoot.y.coerceIn(0f, (backdrop.heightPx - h).coerceAtLeast(0).toFloat())
                recCanvas.translate(margin - ox, margin - oy)
                recCanvas.drawRenderNode(bgNode)
            } finally {
                node.endRecording()
            }

            drawIntoCanvas { canvas ->
                val native = canvas.nativeCanvas
                if (native.isHardwareAccelerated) {
                    native.drawRenderNode(node)
                }
            }
        }
}

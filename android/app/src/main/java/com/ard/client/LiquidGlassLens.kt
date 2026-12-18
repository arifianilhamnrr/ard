package com.ard.client

import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Glass material presets matching QWEA0/Liquid-Glass-Android & Remote-TV DESIGN.md §2.1.
 */
enum class GlassMaterialMode(
    val blurScale: Float,
    val dimAmount: Float,
    val adaptiveTint: Boolean,
    val baseTint: Color,
    val specBoost: Float,
) {
    /** Regular: crisp optical blur + per-pixel luminance adaptive tint. */
    REGULAR(
        blurScale = 1.0f,
        dimAmount = 0.0f,
        adaptiveTint = true,
        baseTint = Color(0x24FFFFFF),
        specBoost = 1.0f,
    ),

    /** Frosted: heavier milky frost blur for dialogs, editors, and floating controls. */
    FROSTED(
        blurScale = 2.4f,
        dimAmount = 0.08f,
        adaptiveTint = false,
        baseTint = Color(0x22DCE8FF),
        specBoost = 1.15f,
    ),

    /** Clear: high-transparency lens for overlays over video / media. */
    CLEAR(
        blurScale = 0.45f,
        dimAmount = 0.14f,
        adaptiveTint = false,
        baseTint = Color(0x1CFFFFFF),
        specBoost = 1.25f,
    ),
}

/**
 * True Liquid Glass 2.0 AGSL optical lens renderer (API 33+), aligned 1:1 with
 * QWEA0/Liquid-Glass-Android (`GlassLensRenderer.kt`) and Remote-TV (`liquid_lens.frag`):
 *  - Rounded-box SDF with 1.5px anti-aliased edge coverage
 *  - Inverse-power gravitational-lens bevel profile ((1 + 4t)^-2) compressing the rim
 *  - 160px inward optical refraction + 0.10 RGB chromatic dispersion
 *  - Non-linear vibrancy saturation curve (140%)
 *  - Per-pixel luminance-adaptive tint (Regular) or fixed subtle sheen + dim (Clear)
 *  - Dual symmetric specular rim lobes (30° / 210°) + inner facing glow
 *  - Touch-driven liquid press bulge + spring pressScale (0.95)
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

    // Fixed top-left 30° world light (matching Remote-TV DESIGN.md §2 & §10)
    const val DEFAULT_LIGHT_X = 0.866f
    const val DEFAULT_LIGHT_Y = 0.500f

    const val LENS_AGSL = """
        uniform shader content;
        uniform float  margin;
        uniform float2 viewSize;
        uniform float4 shape1;
        uniform float4 radii1;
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

            // 1.5px anti-aliased SDF coverage; outside shape is completely transparent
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
            n = (nLen > 0.0001) ? (n / nLen) : float2(0.0, -1.0);

            // Gravitational-lens inverse-power bevel profile (iOS 26 compressed rim mirror)
            float t = clamp(-d / max(bevel, 1.0), 0.0, 1.0);
            float edge = 1.0 - t;
            float slope;
            if (falloff > 0.001) {
                float gB = pow(5.0, -falloff);
                slope = (pow(1.0 + 4.0 * t, -falloff) - gB) / (1.0 - gB);
            } else {
                slope = edge * edge;
            }

            // Inward refraction along normal + press boost (+60%)
            float refr = refractPx * (1.0 + 0.6 * press);
            float2 offset = -n * (slope * refr);

            // Touch-driven liquid magnification bulge under finger
            if (touchAmp > 0.001) {
                float2 tp = p - touchPos;
                float tr = length(tp);
                float sigma = max(max(shape1.z, shape1.w), 1.0);
                float bump = touchAmp * exp(-(tr * tr) / (sigma * sigma * 0.30));
                if (tr > 1.0) {
                    offset -= (tp / tr) * (bump * refr * 0.5);
                }
            }

            // Physical RGB chromatic dispersion along bevel normal
            float2 cR = clamp(coord + offset * (1.0 - dispersion * slope), sampleLo, sampleHi);
            float2 cG = clamp(coord + offset, sampleLo, sampleHi);
            float2 cB = clamp(coord + offset * (1.0 + dispersion * slope), sampleLo, sampleHi);

            float3 col = float3(
                content.eval(cR).r,
                content.eval(cG).g,
                content.eval(cB).b
            );

            // Nonlinear vibrancy saturation curve (boosts muted hues, protects highlights)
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

            // Per-pixel adaptive tint (Regular) or fixed tint (Clear) + Clear dimming layer
            if (adaptiveTint > 0.5) {
                float lumT = dot(col, float3(0.2126, 0.7152, 0.0722));
                float e = smoothstep(0.35, 0.75, lumT);
                col = mix(col, float3(1.0 - e), 0.14 + 0.08 * e);
            } else if (tintColor.a > 0.002) {
                col = mix(col, tintColor.rgb, tintColor.a);
            }
            col = col * (1.0 - dimAmount);

            // Colored optical medium (absorption + scatter before surface reflection)
            if (glassTint.a > 0.002) {
                float lumTint = dot(col, float3(0.2126, 0.7152, 0.0722));
                float3 absorbed = col * mix(float3(1.0), glassTint.rgb, 0.85);
                float3 scattered = glassTint.rgb * (0.38 * (1.0 - lumTint));
                col = mix(col, clamp(absorbed + scattered, float3(0.0), float3(1.0)), glassTint.a);
            }

            // Dual symmetric specular rim lobes (30° lit side + 210° internal reflection)
            float facing = dot(n, -lightDir);
            float lobeF = pow(max(facing, 0.0), 4.5);
            float lobeB = pow(max(-facing, 0.0), 4.5);

            float bandW = clamp(bevel * 0.3, 2.0, rimBandMax);
            float glowIn = clamp((-d - 1.0) / 2.0, 0.0, 1.0);
            float glow = glowIn * pow(clamp(1.0 - (-d - 3.0) / bandW, 0.0, 1.0), 1.5) * cov;
            float hair = clamp(1.0 - abs(d + 1.0) / 2.0, 0.0, 1.0) * cov;
            float spec = (hair * 0.70 * (lobeF + lobeB) + glow * 0.10 * lobeF)
                         * specStrength * (1.0 - 0.35 * press);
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
    private var recordedDark: Boolean = isDark

    val backdropNode: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        RenderNode("ArdLiquidBackdrop")
    } else {
        null
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun ensureRecorded(width: Int, height: Int, isDark: Boolean): RenderNode? {
        val node = backdropNode as? RenderNode ?: return null
        if (width <= 0 || height <= 0) return null
        if (widthPx == width && heightPx == height && recordedDark == isDark && node.hasDisplayList()) {
            return node
        }
        widthPx = width
        heightPx = height
        recordedDark = isDark
        node.setPosition(0, 0, width, height)
        val c: Canvas = node.beginRecording(width, height)
        try {
            drawOrganicAmbientBackdrop(c, width.toFloat(), height.toFloat(), isDark)
        } finally {
            node.endRecording()
        }
        return node
    }
}

val LocalLiquidBackdrop = compositionLocalOf<LiquidBackdropState?> { null }

/**
 * Rich, high-detail organic ambient backdrop ported directly from Remote-TV (`AmbientBackdrop`)
 * so every Liquid Glass bevel visibly bends luminous orbs & crisp architectural curves.
 * "Refraction is invisible over a flat colour or a smooth gradient." (DESIGN.md §1)
 */
internal fun drawOrganicAmbientBackdrop(
    canvas: Canvas,
    w: Float,
    h: Float,
    isDark: Boolean,
) {
    // 1. Living Room Night (#0B0B0E) or Paper Mist (#EEF0F4) base canvas
    val basePaint = Paint().apply {
        color = if (isDark) 0xFF0B0B0E.toInt() else 0xFFEEF0F4.toInt()
    }
    canvas.drawRect(0f, 0f, w, h, basePaint)

    val longest = maxOf(w, h)

    // 2. Luminous organic orbs (Signal Blue, Link Green, Amber, Deep Cobalt)
    data class Orb(val cx: Float, val cy: Float, val r: Float, val color: Int)
    val orbs = listOf(
        Orb(w * 0.20f, h * 0.22f, longest * 0.44f, if (isDark) 0x854A8FE7.toInt() else 0x6E4A8FE7),
        Orb(w * 0.82f, h * 0.30f, longest * 0.38f, if (isDark) 0x6E3FB37F else 0x5A3FB37F),
        Orb(w * 0.36f, h * 0.78f, longest * 0.42f, if (isDark) 0x5AE0A43A else 0x45E0A43A),
        Orb(w * 0.76f, h * 0.82f, longest * 0.36f, if (isDark) 0x7A2E5A9E else 0x5E8AB4F8),
    )

    for (orb in orbs) {
        val transparent = orb.color and 0x00FFFFFF
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                orb.cx, orb.cy, orb.r,
                intArrayOf(orb.color, transparent),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(orb.cx, orb.cy, orb.r, paint)
    }

    // 3. Sculpted luminous focus spheres (gives crisp optical edges that refract dramatically on glass rims)
    val discPaint1 = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = RadialGradient(
            w * 0.70f, h * 0.22f, longest * 0.24f,
            if (isDark) intArrayOf(0x665EA8FF, 0x332A65B8, 0x00102038)
            else intArrayOf(0x755EA8FF, 0x3A2A65B8, 0x0090B8E8),
            floatArrayOf(0f, 0.72f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    canvas.drawCircle(w * 0.72f, h * 0.24f, longest * 0.20f, discPaint1)

    val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (longest * 0.0022f).coerceIn(2f, 4.5f)
        color = if (isDark) 0x38FFFFFF else 0x30000000
    }
    canvas.drawCircle(w * 0.72f, h * 0.24f, longest * 0.20f, ringPaint)
    canvas.drawCircle(w * 0.22f, h * 0.76f, longest * 0.24f, ringPaint)

    // 4. Crisp architectural bezier horizon arcs (exact Remote-TV AmbientBackdrop)
    val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = (longest * 0.0016f).coerceIn(1.5f, 3.0f)
        color = if (isDark) 0x26FFFFFF else 0x20000000
    }
    for (i in 0 until 6) {
        val y = h * (0.14f + i * 0.145f)
        val path = Path().apply {
            moveTo(-40f, y)
            quadTo(
                w * 0.5f,
                y + if (i % 2 == 0) -longest * 0.045f else longest * 0.045f,
                w + 40f,
                y - longest * 0.015f,
            )
        }
        canvas.drawPath(path, linePaint)
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private class ComposeLensNodeHolder {
    val renderNode = RenderNode("ArdGlassLens")
    var shader: RuntimeShader? = null
    var lastEffectKey: String? = null
}

/**
 * Applies the authentic QWEA0/Liquid-Glass-Android + Remote-TV AGSL optical lens pipeline
 * behind a Compose surface by sampling [LocalLiquidBackdrop]'s hardware [RenderNode].
 *
 * Uses exact reference optical calibration:
 * - Blur radius: `(isLight ? 12 : 4) + 0.0625 * 32` px × `material.blurScale` (~6px Dark Regular)
 * - Bevel: 48px (clamped to 0.30 × shortSide)
 * - Refraction: 160px inward (clamped to 0.70 × shortSide, quadratic scale below 110dp)
 * - Falloff: 2.0 (gravitational-lens inverse-power)
 * - Dispersion: 0.10, Saturation: 1.40
 */
fun Modifier.liquidGlassLens(
    cornerRadius: Dp,
    material: GlassMaterialMode = GlassMaterialMode.REGULAR,
    blurAmount: Float = 0.0625f,
    bevelPx: Float = 48f,
    refractionPx: Float = 160f,
    dispersion: Float = 0.10f,
    glassTint: Color = Color.Transparent,
    saturation: Float = 1.40f,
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
        animationSpec = spring(dampingRatio = 0.75f, stiffness = 400f),
        label = "liquidPress",
    )

    val scaleMod = if (interactive) {
        Modifier
            .graphicsLayer {
                val s = 1f - 0.05f * pressAnim // Exact pressScale = 0.95 from DESIGN.md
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

    val cornerPx = with(density) { cornerRadius.toPx() }
    val smallRefPx = with(density) { 110.dp.toPx() }
    val isOverLight = !backdrop.isDark

    // Exact QWEA0/Remote-TV blur formula: (overLight ? 12 : 4) + blurAmount * 32, scaled by material
    val blurPx = (((if (isOverLight) 12f else 4f) + blurAmount * 32f) * material.blurScale)
        .coerceIn(0f, 52f)

    this
        .then(scaleMod)
        .onGloballyPositioned { coords ->
            posInRoot = coords.positionInRoot()
        }
        .drawBehind {
            val w = size.width.roundToInt()
            val h = size.height.roundToInt()
            if (w <= 2 || h <= 2 || backdrop.widthPx <= 0 || backdrop.heightPx <= 0) return@drawBehind
            val bgNode = backdrop.backdropNode as? RenderNode ?: return@drawBehind
            if (!bgNode.hasDisplayList()) return@drawBehind

            val shortSide = min(w, h).toFloat()
            val effCorner = min(cornerPx, shortSide * 0.5f)

            // Exact adaptiveLensScale policy from QWEA0/Liquid-Glass-Android (LiquidGlassView.kt)
            val effBevel = min(bevelPx, shortSide * 0.30f).coerceAtLeast(6f)
            val smallRatio = min(1f, shortSide / smallRefPx)
            val effRefract = min(refractionPx * smallRatio * smallRatio, shortSide * 0.70f)
            val rimBandMax = min(6f, shortSide * 0.05f).coerceAtLeast(2f)
            val margin = (blurPx * 2.5f).roundToInt().coerceIn(8, 48)

            val recW = w + 2 * margin
            val recH = h + 2 * margin
            val pressQ = (pressAnim * 100f).roundToInt() / 100f
            val txQ = if (pressQ > 0.01f) (touchLocal.x / 2f).roundToInt() * 2f else w * 0.5f
            val tyQ = if (pressQ > 0.01f) (touchLocal.y / 2f).roundToInt() * 2f else h * 0.5f

            val tintCol = if (material.adaptiveTint) {
                Color.Transparent
            } else if (isOverLight) {
                Color(0x33000000)
            } else {
                material.baseTint
            }

            val effectKey = "$w:$h:$margin:${effCorner.roundToInt()}:${(blurPx * 2).roundToInt()}:" +
                "${pressQ}:${txQ.roundToInt()}:${tyQ.roundToInt()}:" +
                "${glassTint.toArgb()}:${tintCol.toArgb()}:${material.name}"

            if (holder.lastEffectKey != effectKey) {
                try {
                    val sh = holder.shader ?: RuntimeShader(LiquidGlassShaders.LENS_AGSL).also {
                        holder.shader = it
                    }
                    sh.setFloatUniform("margin", margin.toFloat())
                    sh.setFloatUniform("viewSize", w.toFloat(), h.toFloat())
                    sh.setFloatUniform("shape1", w * 0.5f, h * 0.5f, w * 0.5f, h * 0.5f)
                    sh.setFloatUniform("radii1", effCorner, effCorner, effCorner, effCorner)
                    sh.setFloatUniform("bevel", effBevel)
                    sh.setFloatUniform("refractPx", effRefract)
                    sh.setFloatUniform("falloff", 2.0f)
                    sh.setFloatUniform("sampleLo", margin + 1f, margin + 1f)
                    sh.setFloatUniform("sampleHi", margin + w - 1f, margin + h - 1f)
                    sh.setFloatUniform("dispersion", dispersion)
                    sh.setFloatUniform(
                        "lightDir",
                        LiquidGlassShaders.DEFAULT_LIGHT_X,
                        LiquidGlassShaders.DEFAULT_LIGHT_Y,
                    )
                    sh.setFloatUniform("specStrength", material.specBoost)
                    sh.setFloatUniform("rimBandMax", rimBandMax)

                    val tc = tintCol.toArgb()
                    sh.setFloatUniform(
                        "tintColor",
                        AndroidColor.red(tc) / 255f,
                        AndroidColor.green(tc) / 255f,
                        AndroidColor.blue(tc) / 255f,
                        AndroidColor.alpha(tc) / 255f,
                    )
                    sh.setFloatUniform("adaptiveTint", if (material.adaptiveTint) 1f else 0f)

                    val gc = glassTint.toArgb()
                    sh.setFloatUniform(
                        "glassTint",
                        AndroidColor.red(gc) / 255f,
                        AndroidColor.green(gc) / 255f,
                        AndroidColor.blue(gc) / 255f,
                        AndroidColor.alpha(gc) / 255f,
                    )
                    sh.setFloatUniform("dimAmount", material.dimAmount)
                    sh.setFloatUniform("satFactor", saturation)
                    sh.setFloatUniform("press", pressQ)
                    sh.setFloatUniform("touchPos", txQ, tyQ)
                    sh.setFloatUniform("touchAmp", pressQ)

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

            val node = holder.renderNode
            node.setPosition(-margin, -margin, w + margin, h + margin)
            val recCanvas = node.beginRecording(recW, recH)
            try {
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

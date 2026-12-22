// SPDX-License-Identifier: Apache-2.0
/*
 * ROM-native single-pass HyperLight & Kyant0 Region Glass for SystemUI Compose & Views:
 *   - ZERO per-element SurfaceControls (uses native HWUI BackgroundBlurDrawable + SkiaRenderEngine
 *     single-pass BlurRegion post-process, taking 1 backdrop snapshot per frame across all elements).
 *   - Supports dual styles: Kyant0 optical liquid glass ("kyant") and HyperLight soft/liquid glass
 *     ("hyperlight") with full Prism parameter freedom.
 */
package com.android.systemui.prism

import android.graphics.Color as AndroidColor
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.IBinder
import android.util.Log
import android.view.SurfaceControl
import android.view.View
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.WeakHashMap
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Visibility & alpha hooks provided by SystemUI containers (e.g. [QSFragmentCompose]) so
 * `BackgroundBlurDrawable` regions immediately deactivate when the container collapses,
 * preventing any region from ever leaking onto the lockscreen.
 */
val LocalSystemUiGlassVisible = compositionLocalOf { true }
val LocalSystemUiGlassAlpha = compositionLocalOf<() -> Float> { { 1f } }

private const val REGION_GLASS_MAGIC = 170184.0f

// Single-pass dual-style (Kyant0 + HyperLight) AGSL shader executed by SkiaRenderEngine
// for every BlurRegion on the window, sharing ONE backdrop snapshot & ONE downsampled blur pass.
internal val PRISM_REGION_GLASS_SHADER = """
    uniform shader inLayer;
    uniform float4 regionRect;  // (left, top, width, height) written per-region by SkiaRenderEngine
    uniform float4 regionMeta;  // (cornerRadiusPx, alpha, blurRadiusPx, styleMode: 0=kyant, 1=hyperlight)
    uniform float4 optics;      // (refractionAmountPx NEGATIVE, refractionHeightPx, depthEffect, chromatic)
    uniform float4 lightSat;    // (cos(angle), sin(angle), saturation, brightness)
    uniform float4 tintColor;   // (tintR, tintG, tintB, tintA)
    uniform float4 hlCore;      // (softGlow, reflection, directionalLight, burn)
    uniform float4 hlBorder;    // (edgeHighlight, borderThicknessPx, dynamicBorder, innerTintA)
    uniform float4 innerTint;   // (innerR, innerG, innerB, innerA)
    uniform float4 misc;        // (darkMode 0/1, normalWidthPx, bloomWidthPx, blendStrength)
    uniform float4 reserved;    // future: touch glow / optical margin

    float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
        float outside = length(max(cornerCoord, 0.0)) - radius;
        float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
        return outside + inside;
    }

    float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
        float2 sgn = float2(coord.x >= 0.0 ? 1.0 : -1.0, coord.y >= 0.0 ? 1.0 : -1.0);
        if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
            float2 clamped = max(cornerCoord, 0.0);
            float len = length(clamped);
            return sgn * (len > 0.0001 ? (clamped / len) : float2(0.0, 1.0));
        } else {
            float gradX = step(cornerCoord.y, cornerCoord.x);
            return sgn * float2(gradX, 1.0 - gradX);
        }
    }

    float circleMap(float x) {
        float c = clamp(x, 0.0, 0.9995);
        return 1.0 - sqrt(1.0 - c * c);
    }

    float3 blendOverlay(float3 b, float3 s) {
        return float3(
            b.r < 0.5 ? 2.0 * b.r * s.r : 1.0 - 2.0 * (1.0 - b.r) * (1.0 - s.r),
            b.g < 0.5 ? 2.0 * b.g * s.g : 1.0 - 2.0 * (1.0 - b.g) * (1.0 - s.g),
            b.b < 0.5 ? 2.0 * b.b * s.b : 1.0 - 2.0 * (1.0 - b.b) * (1.0 - s.b));
    }

    float3 blendColorDodge(float3 b, float3 s) {
        return float3(
            b.r <= 0.0 ? 0.0 : (s.r >= 1.0 ? 1.0 : min(1.0, b.r / (1.0 - s.r))),
            b.g <= 0.0 ? 0.0 : (s.g >= 1.0 ? 1.0 : min(1.0, b.g / (1.0 - s.g))),
            b.b <= 0.0 ? 0.0 : (s.b >= 1.0 ? 1.0 : min(1.0, b.b / (1.0 - s.b))));
    }

    float3 blendColorBurn(float3 b, float3 s) {
        return float3(
            b.r >= 1.0 ? 1.0 : (s.r <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b.r) / s.r)),
            b.g >= 1.0 ? 1.0 : (s.g <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b.g) / s.g)),
            b.b >= 1.0 ? 1.0 : (s.b <= 0.0 ? 0.0 : 1.0 - min(1.0, (1.0 - b.b) / s.b)));
    }

    float3 applyBlendLayer(float3 base, float4 color, int mode) {
        float3 blended = color.rgb;
        if (mode == 1) blended = blendOverlay(base, color.rgb);
        else if (mode == 2) blended = blendColorDodge(base, color.rgb);
        else if (mode == 3) blended = blendColorBurn(base, color.rgb);
        return mix(base, blended, color.a);
    }

    // HyperLight public highlight-glass palette, independently interpreted:
    // light: overlay #E6747474 -> color-dodge #99525252 -> src-over #33D1D1D1
    // dark:  color-burn #C7CCCCCC -> src-over #2E525252
    float3 hyperLightPalette(float3 base, float darkMode, float strength) {
        float3 c = base;
        if (darkMode >= 0.5) {
            c = applyBlendLayer(c, float4(0.80, 0.80, 0.80, 0.78 * strength), 3);
            c = applyBlendLayer(c, float4(0.322, 0.322, 0.322, 0.18 * strength), 0);
        } else {
            c = applyBlendLayer(c, float4(0.455, 0.455, 0.455, 0.90 * strength), 1);
            c = applyBlendLayer(c, float4(0.322, 0.322, 0.322, 0.60 * strength), 2);
            c = applyBlendLayer(c, float4(0.82, 0.82, 0.82, 0.20 * strength), 0);
        }
        return c;
    }

    half4 main(float2 coord) {
        float2 origin = regionRect.xy;
        float2 size = max(regionRect.zw, float2(2.0));
        float2 halfSize = max(size * 0.5, float2(1.0));
        float radius = min(regionMeta.x, min(halfSize.x, halfSize.y));
        float styleMode = regionMeta.w;

        float refractionAmount = optics.x; // NEGATIVE per Kyant0 Lens.kt:49
        float refractionHeight = clamp(optics.y, 4.0, min(halfSize.x, halfSize.y) * 0.92);
        float depthEffect = clamp(optics.z, 0.0, 1.0);
        float chromatic = clamp(optics.w, 0.0, 1.0);

        float2 lightNormal = normalize(lightSat.xy);
        float saturation = lightSat.z;
        float brightness = lightSat.w;

        float2 localCoord = coord - origin;
        float2 centeredCoord = localCoord - halfSize;
        float sd = sdRoundedRect(centeredCoord, halfSize, radius);
        float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
        float2 sdGrad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
        float insideDist = max(-sd, 0.0);

        // Refraction: intentionally NOT clamped to the glass rect. The child shader
        // samples the full shared blurred backdrop, so edge pixels are real content
        // instead of stretched edge texels.
        float2 sampleCoord = coord;
        float displacement = 0.0;
        float2 radial = length(centeredCoord) > 0.001
            ? (centeredCoord / length(centeredCoord)) : float2(0.0, -1.0);
        float2 rawGrad = sdGrad + depthEffect * radial;
        float2 refractionGrad = length(rawGrad) > 0.0001 ? normalize(rawGrad) : sdGrad;
        if (-sd < refractionHeight && abs(refractionAmount) >= 0.1) {
            displacement = circleMap(1.0 - insideDist / refractionHeight) * refractionAmount;
            sampleCoord = coord + displacement * refractionGrad;
        }

        half4 backdrop;
        if (chromatic > 0.002 && abs(displacement) > 0.25) {
            float dispersionIntensity = chromatic
                * ((centeredCoord.x * centeredCoord.y) / max(halfSize.x * halfSize.y, 1.0));
            float2 disp = displacement * refractionGrad * dispersionIntensity;
            half4 red    = inLayer.eval(sampleCoord + disp);
            half4 orange = inLayer.eval(sampleCoord + disp * (2.0 / 3.0));
            half4 yellow = inLayer.eval(sampleCoord + disp * (1.0 / 3.0));
            half4 green  = inLayer.eval(sampleCoord);
            half4 cyan   = inLayer.eval(sampleCoord - disp * (1.0 / 3.0));
            half4 blue   = inLayer.eval(sampleCoord - disp * (2.0 / 3.0));
            half4 purple = inLayer.eval(sampleCoord - disp);
            backdrop = half4(0.0);
            backdrop.r = (red.r + orange.r + yellow.r) / half(3.5) + purple.r / half(7.0);
            backdrop.g = orange.g / half(7.0) + (yellow.g + green.g + cyan.g) / half(3.5);
            backdrop.b = (cyan.b + blue.b + purple.b) / half(3.0);
            backdrop.a = (red.a + orange.a + yellow.a + green.a + cyan.a + blue.a + purple.a) / half(7.0);
        } else {
            backdrop = inLayer.eval(sampleCoord);
        }

        float3 color = float3(backdrop.rgb);
        color = mix(float3(dot(color, float3(0.213, 0.715, 0.072))), color, saturation);

        float darkMode = misc.x;
        float normalWidth = max(misc.y, 1.0);
        float bloomWidth = max(misc.z, 0.8);
        float blendStrength = clamp(misc.w, 0.0, 1.0);
        float dynamicBorder = hlBorder.z;
        float edgeHighlight = clamp(hlBorder.x, 0.0, 1.0);

        if (styleMode >= 0.5) {
            // HyperLight: public highlight-glass palette + soft glow + dual-light bloom.
            color = hyperLightPalette(color, darkMode, blendStrength);
            color = clamp(color * brightness, float3(0.0), float3(1.0));

            float2 normPos = centeredCoord / max(halfSize, float2(1.0));
            float radialGlow = clamp(1.0 - length(normPos * float2(0.85, 1.0)) * 0.72, 0.0, 1.0);
            color += float3(0.10 * hlCore.x * radialGlow);

            float sheen = clamp(dot(normPos, -lightNormal) * 0.5 + 0.5, 0.0, 1.0);
            color += float3(0.10 * hlCore.y * smoothstep(0.25, 1.0, sheen));

            color = mix(color, float3(tintColor.rgb), clamp(tintColor.a, 0.0, 1.0));
            float centerMask = clamp(1.0 - length(normPos), 0.0, 1.0);
            color = mix(color, float3(innerTint.rgb),
                        clamp(innerTint.a, 0.0, 1.0) * (0.35 + 0.65 * centerMask));

            float burn = clamp(hlCore.w, 0.0, 1.0);
            color = clamp(color + float3(burn * 0.35 * smoothstep(0.38, 1.0, color)),
                          float3(0.0), float3(1.0));

            float2 light2 = dynamicBorder >= 0.5
                ? float2(lightNormal.x * 0.85 - lightNormal.y * 0.53,
                         lightNormal.x * 0.53 + lightNormal.y * 0.85)
                : float2(0.47, 0.88);
            float rim = 1.0 - smoothstep(0.0, normalWidth * 1.35, insideDist);
            float bloom = 1.0 - smoothstep(0.0, max(bloomWidth * 4.0, normalWidth * 1.8), insideDist);
            float lobe1 = pow(max(dot(sdGrad, lightNormal), 0.0), 1.2) * 0.60;
            float lobe2 = pow(max(dot(sdGrad, light2), 0.0), 1.6) * 0.35;
            float rimIntensity = clamp(hlCore.z, 0.0, 1.0)
                * (rim * (lobe1 + lobe2) + bloom * 0.05);
            color += float3(rimIntensity);
            color += float3(reserved.x * 0.02 * rim);
        } else {
            // Kyant0: vibrancy + flat tint + directional edge highlight.
            color = mix(color, float3(tintColor.rgb), clamp(tintColor.a, 0.0, 1.0));
            float rim = 1.0 - smoothstep(0.0, max(normalWidth * 1.9, 2.0), insideDist);
            float lobe = pow(abs(dot(sdGrad, lightNormal)), 1.0);
            color += float3(edgeHighlight * lobe * rim * 0.72);
        }

        color = clamp(color, float3(0.0), float3(1.0));
        return half4(half3(color), half(1.0));
    }
""".trimIndent()

// Foreground luminous specular border (drawn crisp on top of content with BlendMode.Plus).
private val KYANT_HIGHLIGHT_BORDER_SHADER = """
    uniform float2 size;
    uniform float radius;
    uniform float angle;
    uniform float intensityScale;
    uniform float dynamicBorder;

    float2 gradSdRoundedRect(float2 coord, float2 halfSize, float r) {
        float2 cornerCoord = abs(coord) - (halfSize - float2(r));
        float2 sgn = float2(coord.x >= 0.0 ? 1.0 : -1.0, coord.y >= 0.0 ? 1.0 : -1.0);
        if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
            float2 clamped = max(cornerCoord, 0.0);
            float len = length(clamped);
            return sgn * (len > 0.0001 ? (clamped / len) : float2(0.0, 1.0));
        } else {
            float gradX = step(cornerCoord.y, cornerCoord.x);
            return sgn * float2(gradX, 1.0 - gradX);
        }
    }

    half4 main(float2 coord) {
        float2 halfSize = max(size * 0.5, float2(1.0));
        float2 centeredCoord = coord - halfSize;
        float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
        float2 grad = gradSdRoundedRect(centeredCoord, halfSize, gradRadius);
        float2 normal = float2(cos(angle), sin(angle));
        float angular = dynamicBorder >= 0.5 ? abs(dot(grad, normal)) : 0.72;
        float intensity = angular * intensityScale;
        return half4(1.0, 1.0, 1.0, 1.0) * half(clamp(intensity, 0.0, 1.0));
    }
""".trimIndent()

/**
 * Registers the single-pass Region Glass shader ONCE on a host window's [SurfaceControl].
 * Zero child SurfaceControls are created; SkiaRenderEngine executes the shader once per
 * active HWUI [BackgroundBlurDrawable] region from a single backdrop snapshot.
 */
internal object PrismWindowRegionGlass {
    private const val TAG = "PrismWindowRegionGlass"
    @Volatile private var sharedToken: IBinder? = null
    private val attachedStamps = WeakHashMap<SurfaceControl, Long>()

    private fun ensureToken(): IBinder? {
        sharedToken?.let { return it }
        synchronized(this) {
            sharedToken?.let { return it }
            return runCatching {
                SurfaceControl.registerShader("PrismRegionGlass", PRISM_REGION_GLASS_SHADER)
            }.onFailure {
                Log.w(TAG, "Failed to register PrismRegionGlass AGSL shader", it)
            }.getOrNull()?.also { sharedToken = it }
        }
    }

    fun syncWindow(hostView: View, params: PrismGlassParams) {
        if (!hostView.isAttachedToWindow) return
        val windowSc = hostView.viewRootImpl?.surfaceControl ?: return
        if (!windowSc.isValid) return
        val density = hostView.resources.displayMetrics.density
        val darkMode = (hostView.context.resources.configuration.uiMode
            and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val stamp = 31L * params.hashCode() + (density * 100f).roundToInt() +
            (if (darkMode) 7L else 0L)
        synchronized(attachedStamps) {
            if (attachedStamps[windowSc] == stamp) return
        }
        val token = ensureToken() ?: return
        val uniforms = buildRegionUniforms(params, density, darkMode)
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                tx.setPostProcess(
                    windowSc,
                    token,
                    uniforms,
                    SurfaceControl.Transaction.SAMPLE_BEHIND,
                ).apply()
            }
            synchronized(attachedStamps) { attachedStamps[windowSc] = stamp }
        }.onFailure {
            Log.w(TAG, "Failed to bind PrismRegionGlass on window SurfaceControl", it)
        }
    }

    fun isBound(hostView: View): Boolean {
        val windowSc = hostView.viewRootImpl?.surfaceControl ?: return false
        synchronized(attachedStamps) { return attachedStamps.containsKey(windowSc) }
    }

    fun clearWindow(hostView: View) {
        val windowSc = hostView.viewRootImpl?.surfaceControl ?: return
        synchronized(attachedStamps) { attachedStamps.remove(windowSc) }
        runCatching {
            SurfaceControl.Transaction().use { tx ->
                tx.setPostProcess(
                    windowSc,
                    null,
                    null,
                    SurfaceControl.Transaction.SAMPLE_BEHIND,
                ).apply()
            }
        }.onFailure {
            Log.w(TAG, "Failed to clear PrismRegionGlass post-process", it)
        }
    }

    private fun buildRegionUniforms(
        params: PrismGlassParams,
        density: Float,
        darkMode: Boolean,
    ): ByteArray {
        val isHl = params.isHyperLight
        val refractionHeightPx = (params.refractionHeightDp * density)
            .coerceIn(6f * density, 64f * density)
        // Kyant0 Lens demo uses up to 48dp; the old 42dp * 0.42 default was almost invisible.
        val refractionAmountPx = -(48f * density * params.refraction)
            .coerceIn(0f, 64f * density)
        val angleRad = Math.toRadians(params.lightAngleDeg.toDouble())
        val baseTint = params.tint
        val tintAlpha = if (baseTint == null) {
            if (isHl) 0f else 0.05f
        } else {
            (AndroidColor.alpha(baseTint) / 255f).coerceIn(0f, 0.45f)
        }
        val tintR = if (baseTint == null) 1f else AndroidColor.red(baseTint) / 255f
        val tintG = if (baseTint == null) 1f else AndroidColor.green(baseTint) / 255f
        val tintB = if (baseTint == null) 1f else AndroidColor.blue(baseTint) / 255f
        val inner = if (isHl) params.innerTint else null
        val innerAlpha = if (inner == null) 0f else
            (AndroidColor.alpha(inner) / 255f).coerceIn(0f, 1f)
        val innerR = if (inner == null) 1f else AndroidColor.red(inner) / 255f
        val innerG = if (inner == null) 1f else AndroidColor.green(inner) / 255f
        val innerB = if (inner == null) 1f else AndroidColor.blue(inner) / 255f

        return ByteBuffer.allocate(160).order(ByteOrder.nativeOrder())
            // regionRect (0..3): magic in x tells SkiaRenderEngine to run per-BlurRegion
            .putFloat(REGION_GLASS_MAGIC)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            // regionMeta (4..7): w = styleMode (0 = Kyant0, 1 = HyperLight)
            .putFloat(0f)
            .putFloat(1f)
            .putFloat(0f)
            .putFloat(if (isHl) 1f else 0f)
            // optics (8..11)
            .putFloat(refractionAmountPx)
            .putFloat(refractionHeightPx)
            .putFloat(params.depthEffect.coerceIn(0f, 1f))
            .putFloat(params.chromatic.coerceIn(0f, 0.5f))
            // lightSat (12..15)
            .putFloat(cos(angleRad).toFloat())
            .putFloat(sin(angleRad).toFloat())
            .putFloat(params.saturation.coerceIn(0.5f, 2f))
            .putFloat(params.brightness.coerceIn(0.6f, 1.6f))
            // tintColor (16..19)
            .putFloat(tintR)
            .putFloat(tintG)
            .putFloat(tintB)
            .putFloat(tintAlpha)
            // hlCore (20..23)
            .putFloat(params.softGlow.coerceIn(0f, 1f))
            .putFloat(params.reflection.coerceIn(0f, 1f))
            .putFloat(params.directionalLight.coerceIn(0f, 1f))
            .putFloat(params.burn.coerceIn(0f, 1f))
            // hlBorder (24..27)
            .putFloat(params.edgeHighlight.coerceIn(0f, 1f))
            .putFloat((if (isHl) params.borderThicknessDp else 0.75f) * density)
            .putFloat(if (params.dynamicBorder) 1f else 0f)
            .putFloat(innerAlpha)
            // innerTint (28..31)
            .putFloat(innerR)
            .putFloat(innerG)
            .putFloat(innerB)
            .putFloat(innerAlpha)
            // misc (32..35): darkMode, normalWidthPx, bloomWidthPx, blendStrength
            .putFloat(if (darkMode) 1f else 0f)
            .putFloat((if (isHl) params.borderThicknessDp else 0.75f) * density)
            .putFloat(0.8f * density)
            .putFloat(if (isHl) params.blendStrength.coerceIn(0f, 1f) else 0f)
            // reserved (36..39)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            .putFloat(0f)
            .array()
    }
}

@Composable
internal fun rememberPrismQsGlassParams(): PrismGlassParams? {
    var params by remember { mutableStateOf(PrismGlassConfig.paramsForQs()) }
    DisposableEffect(Unit) {
        val listener = { params = PrismGlassConfig.paramsForQs() }
        PrismGlassConfig.registerListener(listener)
        onDispose { PrismGlassConfig.unregisterListener(listener) }
    }
    return params
}

@Composable
internal fun rememberPrismVolumeGlassParams(): PrismGlassParams? {
    var params by remember { mutableStateOf(PrismGlassConfig.paramsForVolumePanel()) }
    DisposableEffect(Unit) {
        val listener = { params = PrismGlassConfig.paramsForVolumePanel() }
        PrismGlassConfig.registerListener(listener)
        onDispose { PrismGlassConfig.unregisterListener(listener) }
    }
    return params
}

@Composable
internal fun rememberPrismPowerMenuGlassParams(): PrismGlassParams? {
    var params by remember { mutableStateOf(PrismGlassConfig.paramsForPowerMenu()) }
    DisposableEffect(Unit) {
        val listener = { params = PrismGlassConfig.paramsForPowerMenu() }
        PrismGlassConfig.registerListener(listener)
        onDispose { PrismGlassConfig.unregisterListener(listener) }
    }
    return params
}

/**
 * ROM-native single-pass HyperLight & Kyant0 liquid-glass modifier for SystemUI Compose elements
 * (QS tiles, brightness slider, volume panel, power menu):
 * uses Android's native HWUI [BackgroundBlurDrawable] (RenderThread-synced coordinates, zero
 * extra SurfaceControls, zero lockscreen leaks, 120Hz native speed) backed by SkiaRenderEngine's
 * single-pass Region Glass AGSL shader.
 */
internal fun Modifier.prismQsElementGlass(shape: Shape): Modifier = composed {
    val params = rememberPrismQsGlassParams() ?: return@composed this
    prismSurfaceGlass(shape = shape, params = params)
}

internal fun Modifier.prismSurfaceGlass(
    shape: Shape,
    params: PrismGlassParams?,
    cornerRadiusOverrideDp: Float? = null,
): Modifier = composed {
    val hostView = LocalView.current
    if (params == null) {
        // Glass was disabled/removed: drop the window post-process instead of leaving an
        // inert (or, on an old RenderEngine, full-window) shader attached to the layer.
        LaunchedEffect(hostView) { PrismWindowRegionGlass.clearWindow(hostView) }
        return@composed this
    }
    val glassVisible = LocalSystemUiGlassVisible.current
    val alphaProvider = LocalSystemUiGlassAlpha.current
    val densityObj = LocalDensity.current
    val density = densityObj.density

    val drawableHolder = remember(hostView) {
        object {
            var drawable: BackgroundBlurDrawable? = null
            fun getOrCreate(): BackgroundBlurDrawable? {
                drawable?.let { return it }
                return runCatching {
                    hostView.viewRootImpl?.createBackgroundBlurDrawable()?.apply {
                        setColor(AndroidColor.TRANSPARENT)
                        setVisible(false, false)
                        alpha = 0
                    }
                }.getOrNull()?.also { drawable = it }
            }
            fun hide() {
                drawable?.let {
                    it.setVisible(false, false)
                    it.alpha = 0
                }
            }
        }
    }

    LaunchedEffect(hostView, params) {
        PrismWindowRegionGlass.syncWindow(hostView, params)
    }

    LaunchedEffect(glassVisible, drawableHolder) {
        if (!glassVisible) {
            drawableHolder.hide()
        }
    }

    DisposableEffect(drawableHolder) {
        onDispose {
            drawableHolder.hide()
        }
    }

    fun resolveRadiusPx(w: Float, h: Float): Float {
        if (cornerRadiusOverrideDp != null) {
            return min(cornerRadiusOverrideDp * density, min(w, h) * 0.5f)
        }
        if (shape is CornerBasedShape) {
            return shape.topStart.toPx(Size(w, h), densityObj).coerceIn(0f, min(w, h) * 0.5f)
        }
        return min(params.cornerRadiusDp * density, min(w, h) * 0.5f)
    }

    this.drawWithContent {
        val w = size.width
        val h = size.height
        val liveAlpha = if (glassVisible) {
            (alphaProvider() * effectiveViewAlpha(hostView)).coerceIn(0f, 1f)
        } else {
            0f
        }
        if (liveAlpha > 0.02f && w > 4f && h > 4f) {
            val bd = drawableHolder.getOrCreate()
            if (bd != null) {
                if (!PrismWindowRegionGlass.isBound(hostView)) {
                    PrismWindowRegionGlass.syncWindow(hostView, params)
                }
                val blurPx = (params.blurRadiusDp * density).roundToInt().coerceIn(1, 64)
                val rPx = resolveRadiusPx(w, h)
                bd.setBlurRadius(blurPx)
                bd.setCornerRadius(rPx)
                bd.setBounds(0, 0, w.roundToInt(), h.roundToInt())
                bd.alpha = (liveAlpha * 255f).roundToInt().coerceIn(1, 255)
                bd.setVisible(true, false)
                bd.draw(drawContext.canvas.nativeCanvas)
            }
        } else {
            drawableHolder.hide()
        }
        // Foreground content (icons, text, slider thumb) is ALWAYS drawn sharp on top.
        // The optical rim is rendered once by the SF Region Glass shader; a second
        // per-tile RuntimeShader stroke only adds UI-thread/GPU cost and a hard edge.
        drawContent()
    }
}

private fun effectiveViewAlpha(view: View): Float {
    if (!view.isShown) return 0f
    var a = view.alpha
    var p = view.parent
    while (p is View && a > 0.01f) {
        if (p.visibility != View.VISIBLE) return 0f
        a *= p.alpha
        p = p.parent
    }
    return a.coerceIn(0f, 1f)
}

/**
 * Optical liquid glass for individual notification cards (`NotificationBackgroundView`),
 * drawing the matching Kyant0 / HyperLight highlight border and syncing window Region Glass.
 */
object PrismNotificationGlass {
    private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        blendMode = android.graphics.BlendMode.PLUS
    }

    @JvmStatic
    fun isEnabled(): Boolean = PrismGlassConfig.qsEnabled()

    @JvmStatic
    fun cardAlphaScale(): Float = if (PrismGlassConfig.qsEnabled()) 0.48f else 1f

    @JvmStatic
    fun drawCardOverlay(
        view: View,
        canvas: android.graphics.Canvas,
        bounds: android.graphics.Rect?,
        cornerRadii: FloatArray?,
    ) {
        val params = PrismGlassConfig.paramsForQs()
        if (params == null || bounds == null || bounds.isEmpty) {
            view.setBackdropRenderEffect(null)
            return
        }
        val density = view.resources.displayMetrics.density
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val rPx = cornerRadii?.firstOrNull()?.takeIf { it > 0f }
            ?: min(params.cornerRadiusDp * density, min(w, h) * 0.5f)
        val strength = if (params.isHyperLight) params.directionalLight else params.edgeHighlight
        if (strength > 0.01f && w > 2f && h > 2f) {
            runCatching {
                val sh = RuntimeShader(KYANT_HIGHLIGHT_BORDER_SHADER)
                sh.setFloatUniform("size", w, h)
                sh.setFloatUniform("radius", rPx)
                sh.setFloatUniform("angle", Math.toRadians(params.lightAngleDeg.toDouble()).toFloat())
                sh.setFloatUniform("intensityScale", (strength * 0.55f).coerceIn(0f, 0.80f))
                sh.setFloatUniform("dynamicBorder", if (params.isHyperLight && !params.dynamicBorder) 0f else 1f)
                borderPaint.shader = sh
                borderPaint.strokeWidth = (if (params.isHyperLight) params.borderThicknessDp else 0.75f) * density
                canvas.save()
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.drawRoundRect(0f, 0f, w, h, rPx, rPx, borderPaint)
                canvas.restore()
            }
        }
    }
}

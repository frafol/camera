package it.frafol.camera.tuning

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import it.frafol.camera.CaptureMode
import it.frafol.camera.EdgeEnhanceMode
import it.frafol.camera.LensType
import it.frafol.camera.NoiseReductionSetting
import it.frafol.camera.tr
import kotlin.math.abs
import kotlin.math.pow

enum class TuningLens(val labelKey: String) {
    ULTRAWIDE("0.5x ultrawide"), MAIN("1x main"), TELE("Telephoto"), FRONT("Front camera");
    val label: String get() = tr(labelKey)
}

enum class TuningMode(val labelKey: String) {
    PHOTO("Photo"), NIGHT("Night"), PORTRAIT("Portrait"), VIDEO("Video");
    val label: String get() = tr(labelKey)
}

enum class AntiBanding(val labelKey: String, val camera2Mode: Int) {
    AUTO("Auto", android.hardware.camera2.CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO),
    OFF("Off", android.hardware.camera2.CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF),
    HZ_50("50 Hz", android.hardware.camera2.CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_50HZ),
    HZ_60("60 Hz", android.hardware.camera2.CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_60HZ);
    val label: String get() = tr(labelKey)
}

enum class MeteringMode(val labelKey: String) {
    MATRIX("Matrix"), CENTER("Center-weighted"), SPOT("Spot");
    val label: String get() = tr(labelKey)
}

/**
 * One lens+mode tuning slot. Neutral defaults reproduce the previous output exactly
 * and skip all extra processing. Ranges are enforced by [sanitized].
 */
data class TuningValues(
    val saturation: Float = 0f, val vibrance: Float = 0f, val contrast: Float = 0f,
    val brightness: Float = 0f, val gamma: Float = 0f, val highlights: Float = 0f,
    val shadows: Float = 0f, val blackPoint: Float = 0f, val whitePoint: Float = 0f,
    val curveShadow: Float = 0.25f, val curveMid: Float = 0.5f, val curveHighlight: Float = 0.75f,
    val warmth: Float = 0f, val tint: Float = 0f,
    val wbKelvin: Int = 0, val wbR: Float = 1f, val wbG: Float = 1f, val wbB: Float = 1f,
    val sharpness: Float = 0f, val sharpRadius: Float = 1f,
    val lumaNr: Float = 0f, val chromaNr: Float = 0f,
    val ispEdge: EdgeEnhanceMode = EdgeEnhanceMode.DEVICE_DEFAULT,
    val ispNoise: NoiseReductionSetting = NoiseReductionSetting.DEVICE_DEFAULT,
    val vignette: Float = 0f, val grain: Float = 0f, val fade: Float = 0f,
    val mergedFrames: Int = 1, val hdrStrength: Float = 1f,
    val nightExposureEv: Float = 0f, val nightFrames: Int = 0,
    val antiBanding: AntiBanding = AntiBanding.AUTO, val hotPixel: Boolean = true,
    val aeMetering: MeteringMode = MeteringMode.MATRIX, val afMetering: MeteringMode = MeteringMode.MATRIX
) {
    val isNeutral: Boolean get() = this == TuningValues()
    val toneActive: Boolean get() = abs(contrast) > EPS || abs(brightness) > EPS || abs(gamma) > EPS ||
        abs(highlights) > EPS || abs(shadows) > EPS || abs(blackPoint) > EPS || abs(whitePoint) > EPS ||
        abs(curveShadow - 0.25f) > EPS || abs(curveMid - 0.5f) > EPS || abs(curveHighlight - 0.75f) > EPS || fade > EPS
    val colorActive: Boolean get() = abs(saturation) > EPS || abs(vibrance) > EPS || abs(warmth) > EPS ||
        abs(tint) > EPS || wbKelvin > 0 || abs(wbR - 1f) > EPS || abs(wbG - 1f) > EPS || abs(wbB - 1f) > EPS
    val detailActive: Boolean get() = abs(sharpness) > EPS || lumaNr > EPS || chromaNr > EPS
    val effectsActive: Boolean get() = vignette > EPS || grain > EPS
    val bakeActive: Boolean get() = toneActive || colorActive || detailActive || effectsActive

    fun sanitized(): TuningValues = copy(
        saturation = saturation.coerceIn(-1f, 1f), vibrance = vibrance.coerceIn(-1f, 1f),
        contrast = contrast.coerceIn(-1f, 1f), brightness = brightness.coerceIn(-1f, 1f),
        gamma = gamma.coerceIn(-1f, 1f), highlights = highlights.coerceIn(-1f, 1f),
        shadows = shadows.coerceIn(-1f, 1f), blackPoint = blackPoint.coerceIn(0f, 0.5f),
        whitePoint = whitePoint.coerceIn(0f, 0.5f),
        curveShadow = curveShadow.coerceIn(0f, 0.6f), curveMid = curveMid.coerceIn(0.2f, 0.8f),
        curveHighlight = curveHighlight.coerceIn(0.4f, 1f),
        warmth = warmth.coerceIn(-1f, 1f), tint = tint.coerceIn(-1f, 1f),
        wbKelvin = if (wbKelvin == 0) 0 else wbKelvin.coerceIn(2000, 10000),
        wbR = wbR.coerceIn(0.5f, 2f), wbG = wbG.coerceIn(0.5f, 2f), wbB = wbB.coerceIn(0.5f, 2f),
        sharpness = sharpness.coerceIn(-1f, 2f), sharpRadius = sharpRadius.coerceIn(0.5f, 3f),
        lumaNr = lumaNr.coerceIn(0f, 1f), chromaNr = chromaNr.coerceIn(0f, 1f),
        vignette = vignette.coerceIn(0f, 1f), grain = grain.coerceIn(0f, 1f), fade = fade.coerceIn(0f, 1f),
        mergedFrames = mergedFrames.coerceIn(1, 15), hdrStrength = hdrStrength.coerceIn(0f, 2f),
        nightExposureEv = nightExposureEv.coerceIn(-2f, 2f), nightFrames = nightFrames.coerceIn(0, 30)
    )

    /** Compact key=value encoding (own format, no JSON dependency in unit tests). */
    fun encode(): String = listOf(
        saturation, vibrance, contrast, brightness, gamma, highlights, shadows, blackPoint, whitePoint,
        curveShadow, curveMid, curveHighlight, warmth, tint, wbR, wbG, wbB, sharpness, sharpRadius,
        lumaNr, chromaNr, vignette, grain, fade, hdrStrength, nightExposureEv
    ).joinToString(",") + "|$wbKelvin|$mergedFrames|$nightFrames|${ispEdge.name}|${ispNoise.name}|" +
        "${antiBanding.name}|$hotPixel|${aeMetering.name}|${afMetering.name}"

    companion object {
        const val EPS = 0.001f
        fun decode(s: String?): TuningValues {
            if (s.isNullOrBlank()) return TuningValues()
            return try {
                val p = s.split("|"); val f = p[0].split(",").map { it.toFloat() }
                TuningValues(
                    saturation = f[0], vibrance = f[1], contrast = f[2], brightness = f[3], gamma = f[4],
                    highlights = f[5], shadows = f[6], blackPoint = f[7], whitePoint = f[8],
                    curveShadow = f[9], curveMid = f[10], curveHighlight = f[11], warmth = f[12], tint = f[13],
                    wbR = f[14], wbG = f[15], wbB = f[16], sharpness = f[17], sharpRadius = f[18],
                    lumaNr = f[19], chromaNr = f[20], vignette = f[21], grain = f[22], fade = f[23],
                    hdrStrength = f[24], nightExposureEv = f[25],
                    wbKelvin = p[1].toInt(), mergedFrames = p[2].toInt(), nightFrames = p[3].toInt(),
                    ispEdge = EdgeEnhanceMode.valueOf(p[4]), ispNoise = NoiseReductionSetting.valueOf(p[5]),
                    antiBanding = AntiBanding.valueOf(p[6]), hotPixel = p[7].toBoolean(),
                    aeMetering = MeteringMode.valueOf(p[8]), afMetering = MeteringMode.valueOf(p[9])
                ).sanitized()
            } catch (_: Exception) { TuningValues() }
        }

        /** Pro look migration: values are copied, never removed from Pro mode. */
        fun fromProLook(brightness: Float, contrast: Float, saturation: Float, warmth: Float,
                        tint: Float, fade: Float, vignette: Float, grain: Float) = TuningValues(
            brightness = brightness, contrast = contrast, saturation = saturation, warmth = warmth,
            tint = tint, fade = fade, vignette = vignette, grain = grain
        ).sanitized()
    }
}

/** Pure colour/tone math shared by preview matrix, photo baker and unit tests. */
object TuningMath {
    /** 256-entry tone LUT: black/white points, curve points, gamma, contrast, brightness, highlights/shadows, fade. */
    fun toneLut(v: TuningValues): IntArray {
        val pts = arrayOf(
            0f to v.blackPoint * 0.5f, 0.25f to v.curveShadow, 0.5f to v.curveMid,
            0.75f to v.curveHighlight, 1f to 1f - v.whitePoint * 0.5f
        )
        return IntArray(256) { i ->
            var x = i / 255f
            // piecewise-linear curve through the editor points (monotonic-enforced)
            var y = x
            for (k in 0 until pts.size - 1) {
                val (x0, y0) = pts[k]; val (x1, y1) = pts[k + 1]
                if (x in x0..x1) { y = y0 + (y1 - y0) * ((x - x0) / (x1 - x0).coerceAtLeast(1e-6f)); break }
            }
            x = y.coerceIn(0f, 1f)
            if (abs(v.gamma) > TuningValues.EPS) x = x.pow(1f / (1f + v.gamma).coerceAtLeast(0.2f))
            x += v.shadows * 0.25f * (1f - x) * (1f - x) + v.highlights * 0.25f * x * x
            x = (x - 0.5f) * (1f + v.contrast) + 0.5f + v.brightness * 0.25f
            x = x * (1f - v.fade * 0.5f) + v.fade * 0.18f
            (x.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        }
    }

    /** Kelvin -> approximate RGB gains relative to 5500K (Tanner Helland approximation, normalized). */
    fun kelvinGains(kelvin: Int): FloatArray {
        if (kelvin <= 0) return floatArrayOf(1f, 1f, 1f)
        fun rgb(k: Int): DoubleArray {
            val t = k / 100.0
            val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
            val g = if (t <= 66) 99.4708025861 * kotlin.math.ln(t) - 161.1195681661
                    else 288.1221695283 * (t - 60).pow(-0.0755148492)
            val b = when { t >= 66 -> 255.0; t <= 19 -> 0.0; else -> 138.5177312231 * kotlin.math.ln(t - 10) - 305.0447927307 }
            return doubleArrayOf(r.coerceIn(0.0, 255.0), g.coerceIn(0.0, 255.0), b.coerceIn(0.0, 255.0))
        }
        val ref = rgb(5500); val cur = rgb(kelvin.coerceIn(2000, 10000))
        // To neutralize light of this temperature, boost what the illuminant lacks.
        return FloatArray(3) { (ref[it] / cur[it].coerceAtLeast(1.0)).toFloat().coerceIn(0.4f, 2.5f) }
    }

    /** Applies colour (not tone) to one pixel; channels 0..255. */
    fun applyColor(v: TuningValues, rIn: Int, gIn: Int, bIn: Int): IntArray {
        var r = rIn / 255f; var g = gIn / 255f; var b = bIn / 255f
        val kg = kelvinGains(v.wbKelvin)
        r *= kg[0] * v.wbR * (1f + 0.25f * v.warmth)
        g *= kg[1] * v.wbG * (1f + 0.12f * v.tint)
        b *= kg[2] * v.wbB * (1f - 0.25f * v.warmth)
        val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val maxC = maxOf(r, g, b); val minC = minOf(r, g, b)
        val satAmount = 1f + v.saturation + v.vibrance * (1f - (maxC - minC).coerceIn(0f, 1f))
        r = luma + (r - luma) * satAmount; g = luma + (g - luma) * satAmount; b = luma + (b - luma) * satAmount
        // Round to nearest (as toneLut does): truncating turned neutral
        // 128 into 127 through float error, so neutral was not identity.
        return intArrayOf(
            (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt(),
            (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt(),
            (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        )
    }

    /** 4x5 colour matrix values (row-major) approximating colour+tone slope for live preview. */
    fun previewMatrix(v: TuningValues): FloatArray {
        val kg = kelvinGains(v.wbKelvin)
        val gr = kg[0] * v.wbR * (1f + 0.25f * v.warmth)
        val gg = kg[1] * v.wbG * (1f + 0.12f * v.tint)
        val gb = kg[2] * v.wbB * (1f - 0.25f * v.warmth)
        val s = (1f + v.saturation + v.vibrance * 0.6f).coerceIn(0f, 2.5f)
        val c = (1f + v.contrast).coerceIn(0.2f, 2.2f)
        val lift = (v.brightness * 0.25f + v.fade * 0.18f + v.blackPoint * 0.5f) * 255f
        val lr = 0.2126f; val lg = 0.7152f; val lb = 0.0722f
        fun row(gain: Float, self: Float) = floatArrayOf(
            gain * c * (lr * (1 - s) + if (self == lr) s else 0f),
            gain * c * (lg * (1 - s) + if (self == lg) s else 0f),
            gain * c * (lb * (1 - s) + if (self == lb) s else 0f), 0f, lift - 127.5f * (c - 1f)
        )
        return row(gr, lr) + row(gg, lg) + row(gb, lb) + floatArrayOf(0f, 0f, 0f, 1f, 0f)
    }
}

/** Persistent per-lens/per-mode tuning slots plus named looks. */
class ImageTuningStore(context: Context) {
    private val prefs = context.getSharedPreferences("image_tuning_v1", Context.MODE_PRIVATE)
    var version by mutableIntStateOf(0); private set
    private val cache = HashMap<String, TuningValues>()

    private fun key(lens: TuningLens, mode: TuningMode) = "${lens.name}.${mode.name}"
    fun get(lens: TuningLens, mode: TuningMode): TuningValues =
        cache.getOrPut(key(lens, mode)) { TuningValues.decode(prefs.getString(key(lens, mode), null)) }

    fun set(lens: TuningLens, mode: TuningMode, values: TuningValues) {
        val v = values.sanitized(); cache[key(lens, mode)] = v
        prefs.edit().putString(key(lens, mode), v.encode()).apply(); version++
    }
    fun copyToAll(lens: TuningLens, mode: TuningMode) {
        val v = get(lens, mode)
        for (l in TuningLens.entries) for (m in TuningMode.entries) set(l, m, v)
    }
    fun resetSlot(lens: TuningLens, mode: TuningMode) = set(lens, mode, TuningValues())
    fun resetAll() { for (l in TuningLens.entries) for (m in TuningMode.entries) set(l, m, TuningValues()) }

    fun lookNames(): List<String> = prefs.getStringSet("looks", emptySet())!!.sorted()
    fun saveLook(name: String, values: TuningValues) {
        val names = prefs.getStringSet("looks", emptySet())!!.toMutableSet(); names += name
        prefs.edit().putStringSet("looks", names).putString("look.$name", values.encode()).apply(); version++
    }
    fun look(name: String): TuningValues = TuningValues.decode(prefs.getString("look.$name", null))
    fun deleteLook(name: String) {
        val names = prefs.getStringSet("looks", emptySet())!!.toMutableSet(); names -= name
        prefs.edit().putStringSet("looks", names).remove("look.$name").apply(); version++
    }

    /** One-time Pro look migration into a named look + main/photo slot when still neutral. */
    fun migrateProLook(pro: it.frafol.camera.ProControls) {
        if (prefs.getBoolean("proMigrated", false)) return
        prefs.edit().putBoolean("proMigrated", true).apply()
        if (!pro.lookActive) return
        val v = TuningValues.fromProLook(pro.brightness, pro.contrast, pro.saturation, pro.warmth, pro.tint, pro.fade, pro.vignette, pro.grain)
        saveLook(tr("Pro look (migrated)"), v)
        if (get(TuningLens.MAIN, TuningMode.PHOTO).isNeutral) set(TuningLens.MAIN, TuningMode.PHOTO, v)
    }

    companion object {
        fun lensOf(front: Boolean, lens: LensType): TuningLens = when {
            front -> TuningLens.FRONT
            lens == LensType.ULTRAWIDE -> TuningLens.ULTRAWIDE
            lens == LensType.TELEPHOTO -> TuningLens.TELE
            else -> TuningLens.MAIN
        }
        fun modeOf(mode: CaptureMode): TuningMode = when (mode) {
            CaptureMode.NIGHT, CaptureMode.LONG_EXPOSURE -> TuningMode.NIGHT
            CaptureMode.PORTRAIT -> TuningMode.PORTRAIT
            CaptureMode.VIDEO, CaptureMode.LIVE, CaptureMode.HORIZON_LOCK, CaptureMode.DUAL_RECORDING, CaptureMode.CINEMATIC -> TuningMode.VIDEO
            else -> TuningMode.PHOTO
        }
    }
}

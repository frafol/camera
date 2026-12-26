package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.camera2.CameraCharacteristics
import android.net.Uri
import it.frafol.camera.AppLog as Log
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Hardware limits of the active camera for the manual controls. */
data class ProRanges(
    val isoMin: Int,
    val isoMax: Int,
    val exposureMinNs: Long,
    val exposureMaxNs: Long,
    val minFocusDiopters: Float,
    val manualSensor: Boolean
) {
    companion object {
        val DEFAULT = ProRanges(50, 3200, 1_000_000L, 1_000_000_000L, 0f, false)

        @OptIn(ExperimentalCamera2Interop::class)
        fun from(camera: Camera?): ProRanges {
            if (camera == null) return DEFAULT
            return try {
                val characteristics = Camera2CameraInfo.from(camera.cameraInfo).let {
                    CameraCharacteristicsAdapter(
                        it.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                        it.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                        it.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                        it.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    )
                }
                fromCharacteristics(characteristics)
            } catch (t: Throwable) {
                Log.w("ProMode", "ranges failed", t)
                DEFAULT
            }
        }

        fun fromCamera2(context: Context, cameraId: String?): ProRanges {
            if (cameraId == null) return DEFAULT
            return try {
                val chars = (context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager)
                    .getCameraCharacteristics(cameraId)
                fromCharacteristics(
                    CameraCharacteristicsAdapter(
                        chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE),
                        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE),
                        chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                        chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    )
                )
            } catch (t: Throwable) {
                Log.w("ProMode", "Camera2 ranges failed", t)
                DEFAULT
            }
        }

        private data class CameraCharacteristicsAdapter(
            val iso: android.util.Range<Int>?,
            val exposure: android.util.Range<Long>?,
            val focus: Float,
            val capabilities: IntArray?
        )

        private fun fromCharacteristics(chars: CameraCharacteristicsAdapter): ProRanges {
            val manual = chars.iso != null && chars.exposure != null &&
                chars.capabilities?.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
                ) == true
            if (chars.iso == null || chars.exposure == null) {
                return DEFAULT.copy(minFocusDiopters = chars.focus, manualSensor = manual)
            }
            return ProRanges(
                isoMin = chars.iso.lower,
                isoMax = min(chars.iso.upper, 6400),
                exposureMinNs = chars.exposure.lower,
                exposureMaxNs = min(chars.exposure.upper, 4_000_000_000L),
                minFocusDiopters = chars.focus,
                manualSensor = manual
            )
        }
    }
}

/** A named look: [brightness, contrast, saturation, warmth, tint, fade, vignette, grain]. */
private class LookPreset(val name: String, val v: FloatArray)

private val LOOK_PRESETS = listOf(
    LookPreset("Neutral", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
    LookPreset("Vivid", floatArrayOf(0.02f, 0.18f, 0.35f, 0.05f, 0f, 0f, 0.10f, 0f)),
    LookPreset("Cinema", floatArrayOf(-0.03f, 0.22f, -0.12f, -0.10f, 0.05f, 0.12f, 0.25f, 0.15f)),
    LookPreset("Warm", floatArrayOf(0.02f, 0.05f, 0.08f, 0.45f, 0.05f, 0f, 0.08f, 0f)),
    LookPreset("Cool", floatArrayOf(0f, 0.06f, 0f, -0.45f, -0.05f, 0f, 0.08f, 0f)),
    LookPreset("Matte", floatArrayOf(0.02f, -0.10f, -0.10f, 0.05f, 0f, 0.35f, 0f, 0.10f)),
    LookPreset("Mono", floatArrayOf(0f, 0.25f, -1f, 0f, 0f, 0.04f, 0.20f, 0.25f)),
    LookPreset("Noir", floatArrayOf(-0.05f, 0.45f, -1f, 0f, 0f, 0f, 0.45f, 0.35f))
)

/**
 * State of the Pro mode: manual controls, look editor and analysis tools. Persisted in SharedPreferences.
 * The look is shown live on the preview (a hardware layer colour filter) and baked into the saved photo
 * by [ProLookBaker].
 */
class ProControls(context: Context) {
    private val prefs = context.getSharedPreferences("pro_mode_v1", Context.MODE_PRIVATE)

    // Manual exposure / focus
    var manualExposure by mutableStateOf(prefs.getBoolean("manualExposure", false))
    var iso by mutableIntStateOf(prefs.getInt("iso", 200))
    var exposureNs by mutableStateOf(prefs.getLong("exposureNs", 10_000_000L))
    var manualFocus by mutableStateOf(prefs.getBoolean("manualFocus", false))
    var focusRatio by mutableStateOf(prefs.getFloat("focusRatio", 0.3f))

    // Look (all -1..1 except fade/vignette/grain 0..1)
    var brightness by mutableStateOf(prefs.getFloat("brightness", 0f))
    var contrast by mutableStateOf(prefs.getFloat("contrast", 0f))
    var saturation by mutableStateOf(prefs.getFloat("saturation", 0f))
    var warmth by mutableStateOf(prefs.getFloat("warmth", 0f))
    var tint by mutableStateOf(prefs.getFloat("tint", 0f))
    var fade by mutableStateOf(prefs.getFloat("fade", 0f))
    var vignette by mutableStateOf(prefs.getFloat("vignette", 0f))
    var grain by mutableStateOf(prefs.getFloat("grain", 0f))
    var bakeLook by mutableStateOf(prefs.getBoolean("bakeLook", true))

    // Analysis tools
    var showHistogram by mutableStateOf(prefs.getBoolean("showHistogram", true))
    var showZebra by mutableStateOf(prefs.getBoolean("showZebra", false))
    var showPeaking by mutableStateOf(prefs.getBoolean("showPeaking", false))
    var panelExpanded by mutableStateOf(prefs.getBoolean("panelExpanded", true))

    val lookActive: Boolean
        get() = abs(brightness) > 0.001f || abs(contrast) > 0.001f || abs(saturation) > 0.001f ||
            abs(warmth) > 0.001f || abs(tint) > 0.001f || fade > 0.001f || vignette > 0.001f || grain > 0.001f

    /** Changes whenever any look value changes (used to restart the live preview filter). */
    fun lookKey(): List<Float> = listOf(brightness, contrast, saturation, warmth, tint, fade, vignette, grain)

    fun applyPreset(index: Int) {
        val v = LOOK_PRESETS.getOrNull(index)?.v ?: return
        brightness = v[0]; contrast = v[1]; saturation = v[2]; warmth = v[3]
        tint = v[4]; fade = v[5]; vignette = v[6]; grain = v[7]
        save()
    }

    fun resetLook() = applyPreset(0)

    /** Colour matrix for brightness/contrast/saturation/white balance/tint/fade. Vignette and grain are separate. */
    fun colorMatrix(): ColorMatrix = buildLookMatrix(brightness, contrast, saturation, warmth, tint, fade)

    fun colorMatrixValues(): FloatArray = colorMatrix().getArray().copyOf()

    fun save() {
        prefs.edit()
            .putBoolean("manualExposure", manualExposure).putInt("iso", iso).putLong("exposureNs", exposureNs)
            .putBoolean("manualFocus", manualFocus).putFloat("focusRatio", focusRatio)
            .putFloat("brightness", brightness).putFloat("contrast", contrast).putFloat("saturation", saturation)
            .putFloat("warmth", warmth).putFloat("tint", tint).putFloat("fade", fade)
            .putFloat("vignette", vignette).putFloat("grain", grain).putBoolean("bakeLook", bakeLook)
            .putBoolean("showHistogram", showHistogram).putBoolean("showZebra", showZebra).putBoolean("showPeaking", showPeaking).putBoolean("panelExpanded", panelExpanded)
            .apply()
    }
}

fun buildLookMatrix(
    brightness: Float, contrast: Float, saturation: Float, warmth: Float, tint: Float, fade: Float
): ColorMatrix {
    val m = ColorMatrix()
    m.setSaturation((1f + saturation).coerceIn(0f, 2f))
    // White balance and tint as per-channel gains
    val gains = ColorMatrix(floatArrayOf(
        1f + 0.25f * warmth, 0f, 0f, 0f, 0f,
        0f, 1f - 0.15f * tint, 0f, 0f, 0f,
        0f, 0f, 1f - 0.25f * warmth, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    ))
    m.postConcat(gains)
    // Contrast around mid grey + brightness
    val s = (1f + contrast).coerceIn(0.2f, 2.2f)
    val t = 255f * (0.5f * (1f - s) + brightness * 0.5f)
    m.postConcat(ColorMatrix(floatArrayOf(
        s, 0f, 0f, 0f, t,
        0f, s, 0f, 0f, t,
        0f, 0f, s, 0f, t,
        0f, 0f, 0f, 1f, 0f
    )))
    // Fade lifts the blacks
    if (fade > 0.001f) {
        val f = 1f - fade * 0.8f
        val lift = 255f * fade * 0.16f
        m.postConcat(ColorMatrix(floatArrayOf(
            f, 0f, 0f, 0f, lift,
            0f, f, 0f, 0f, lift,
            0f, 0f, f, 0f, lift,
            0f, 0f, 0f, 1f, 0f
        )))
    }
    return m
}

private fun findTextureView(v: View?): TextureView? {
    if (v == null) return null
    if (v is TextureView) return v
    if (v is ViewGroup) {
        for (i in 0 until v.childCount) findTextureView(v.getChildAt(i))?.let { return it }
    }
    return null
}

/** Sets (or clears) the live look on the preview views. Hardware layer + colour filter: costs nothing per frame. */
fun applyLiveLook(pro: ProControls?, vararg views: View?) {
    val paint = if (pro != null && pro.lookActive) Paint().apply { colorFilter = ColorMatrixColorFilter(pro.colorMatrix()) } else null
    for (v in views) {
        if (v == null) continue
        if (paint != null) v.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
        else if (v.layerType != View.LAYER_TYPE_NONE) v.setLayerType(View.LAYER_TYPE_NONE, null)
    }
}

/** Applies the Pro look to an already saved photo (vignette, grain, colour matrix). Keeps the EXIF orientation. */
object ProLookBaker {
    private const val TAG = "ProLookBaker"

    fun bake(context: Context, uri: Uri, pro: ProControls, jpegQuality: Int): Boolean {
        return try {
            val resolver = context.contentResolver
            val orientation = resolver.openInputStream(uri)?.use {
                androidx.exifinterface.media.ExifInterface(it).getAttributeInt(
                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
                )
            } ?: androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
            val src = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return false
            val rot = when (orientation) {
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            val upright = if (rot != 0f) {
                val mx = Matrix().apply { postRotate(rot) }
                Bitmap.createBitmap(src, 0, 0, src.width, src.height, mx, true).also { if (it !== src) src.recycle() }
            } else src
            val out = if (upright.isMutable) upright else upright.copy(Bitmap.Config.ARGB_8888, true).also { upright.recycle() }
            val w = out.width
            val h = out.height
            val canvas = AndroidCanvas(out)
            // Colour grade: draw the bitmap onto itself through the filter
            val tmp = out.copy(Bitmap.Config.ARGB_8888, false)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = ColorMatrixColorFilter(pro.colorMatrix()) }
            canvas.drawBitmap(tmp, 0f, 0f, paint)
            tmp.recycle()
            if (pro.vignette > 0.001f) {
                val r = sqrt((w * w + h * h).toDouble()).toFloat() * 0.5f
                val vp = Paint().apply {
                    shader = RadialGradient(
                        w / 2f, h / 2f, r,
                        intArrayOf(0x00000000, 0x00000000, ((pro.vignette * 0.85f * 255f).toInt() shl 24)),
                        floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), vp)
            }
            if (pro.grain > 0.001f) addGrain(out, pro.grain)
            resolver.openOutputStream(uri, "wt")?.use { os ->
                out.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(70, 100), os)
            } ?: return false
            out.recycle()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "bake failed", t)
            false
        }
    }

    private fun addGrain(bmp: Bitmap, amount: Float) {
        val w = bmp.width
        val h = bmp.height
        val row = IntArray(w)
        val rnd = java.util.Random(7)
        val a = (amount * 26f).toInt()
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val n = (rnd.nextInt(2 * a + 1) - a)
                val r = (((p shr 16) and 0xFF) + n).coerceIn(0, 255)
                val g = (((p shr 8) and 0xFF) + n).coerceIn(0, 255)
                val b = ((p and 0xFF) + n).coerceIn(0, 255)
                row[x] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
            }
            bmp.setPixels(row, 0, w, 0, y, w, 1)
        }
    }
}

// ----------------------------------------------------------------------------------------------------
// Analysis overlay: histogram, zebra and focus peaking computed on a small copy of the preview
// ----------------------------------------------------------------------------------------------------

private class AnalysisResult(val hist: IntArray, val zebra: Bitmap?, val peaking: Bitmap?, val aspect: Float)

private fun analyse(src: Bitmap, wantZebra: Boolean, wantPeaking: Boolean): AnalysisResult {
    val w = src.width
    val h = src.height
    val px = IntArray(w * h)
    src.getPixels(px, 0, w, 0, 0, w, h)
    val lum = IntArray(w * h)
    val hist = IntArray(64)
    for (i in px.indices) {
        val p = px[i]
        val l = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        lum[i] = l
        hist[l shr 2]++
    }
    var zebra: Bitmap? = null
    if (wantZebra) {
        val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            // Diagonal stripes on blown-out pixels
            if (lum[y * w + x] >= 245 && ((x + y) / 2) % 2 == 0) out[y * w + x] = 0xCCFF3B30.toInt()
        }
        zebra = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
    var peaking: Bitmap? = null
    if (wantPeaking) {
        val out = IntArray(w * h)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val gx = lum[y * w + x + 1] - lum[y * w + x - 1]
            val gy = lum[(y + 1) * w + x] - lum[(y - 1) * w + x]
            if (abs(gx) + abs(gy) > 70) out[y * w + x] = 0xFF39FF14.toInt()
        }
        peaking = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
    return AnalysisResult(hist, zebra, peaking, w.toFloat() / h)
}

@Composable
fun ProAnalysisOverlay(
    previewView: View,
    camera2View: () -> View?,
    origin: Offset,
    pro: ProControls,
    modifier: Modifier = Modifier
) {
    var result by remember { mutableStateOf<AnalysisResult?>(null) }
    var viewW by remember { mutableIntStateOf(0) }
    var viewH by remember { mutableIntStateOf(0) }
    val needed = pro.showHistogram || pro.showZebra || pro.showPeaking
    LaunchedEffect(needed) {
        if (!needed) { result = null; return@LaunchedEffect }
        while (isActive) {
            val tv = findTextureView(camera2View()) ?: findTextureView(previewView)
            if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                viewW = tv.width
                viewH = tv.height
                val bw = 144
                val bh = max(8, (bw.toFloat() * tv.height / tv.width).roundToInt())
                val bmp = try { tv.getBitmap(bw, bh) } catch (_: Throwable) { null }
                if (bmp != null) {
                    val wz = pro.showZebra
                    val wp = pro.showPeaking
                    result = withContext(Dispatchers.Default) { analyse(bmp, wz, wp) }
                    bmp.recycle()
                }
            }
            delay(180)
        }
    }
    val r = result ?: return
    val density = LocalDensity.current
    Box(modifier.fillMaxSize()) {
        if (viewW > 0 && viewH > 0 && (r.zebra != null || r.peaking != null)) {
            Box(
                Modifier
                    .offset { IntOffset(origin.x.roundToInt(), origin.y.roundToInt()) }
                    .size(with(density) { viewW.toDp() }, with(density) { viewH.toDp() })
            ) {
                r.peaking?.let {
                    Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.None)
                }
                r.zebra?.let {
                    Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds, filterQuality = FilterQuality.None)
                }
            }
        }
        if (pro.showHistogram) {
            val peak = max(1, r.hist.max())
            Canvas(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 14.dp, top = 120.dp)
                    .size(width = 112.dp, height = 52.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x66000000))
            ) {
                val bw = size.width / r.hist.size
                r.hist.forEachIndexed { i, c ->
                    // sqrt keeps small values visible
                    val hh = sqrt(c.toFloat() / peak) * size.height
                    drawRect(
                        Color.White.copy(alpha = 0.85f),
                        topLeft = Offset(i * bw, size.height - hh),
                        size = Size(bw * 0.9f, hh)
                    )
                }
            }
        }
    }
}

// ----------------------------------------------------------------------------------------------------
// HUD
// ----------------------------------------------------------------------------------------------------

private val SHUTTER_STOPS_NS = longArrayOf(
    250_000L, 500_000L, 1_000_000L, 2_000_000L, 4_000_000L, 8_000_000L, 16_666_667L, 33_333_333L,
    66_666_667L, 125_000_000L, 250_000_000L, 500_000_000L, 1_000_000_000L, 2_000_000_000L, 4_000_000_000L
)

private fun shutterLabel(ns: Long): String =
    if (ns >= 1_000_000_000L) "${ns / 1_000_000_000L}s" else "1/${(1_000_000_000.0 / ns).roundToInt()}"

private enum class ProTab(val title: String) { MANUAL("Manual"), LOOK("Look"), TOOLS("Tools"), FORMAT("Format") }

@Composable
fun ProHudControls(
    pro: ProControls,
    ranges: ProRanges,
    settings: CameraSettingsState,
    onManualChanged: () -> Unit,
    onFormatChanged: () -> Unit,
    onHaptic: () -> Unit,
    liveMode: Boolean = false
) {
    var tab by remember { mutableStateOf(ProTab.MANUAL) }
    val expanded = liveMode || pro.panelExpanded
    val glass = LocalLiquidGlass.current
    val shape = RoundedCornerShape(18.dp)
    val primary = MaterialTheme.colorScheme.primary
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (glass) Modifier.liquidGlass(shape) else Modifier.clip(shape).background(Color(0xB51B1B22)))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (!liveMode) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                IconButton(onClick = { pro.panelExpanded = !pro.panelExpanded; pro.save(); onHaptic() }) {
                    Icon(
                        if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
                        contentDescription = tr(if (expanded) "Hide Pro controls" else "Show Pro controls"),
                        tint = Color.White
                    )
                }
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically()
        ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ProTab.entries.filter { !liveMode || it == ProTab.MANUAL || it == ProTab.LOOK }.forEach { t ->
                val sel = t == tab
                Box(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .background(if (sel) primary.copy(alpha = if (glass) 0.45f else 1f) else Color.White.copy(alpha = 0.08f))
                        .clickable { tab = t; onHaptic() }
                        .padding(vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        tr(t.title), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        color = if (sel && !glass) MaterialTheme.colorScheme.onPrimary else Color.White
                    )
                }
            }
        }
        when (tab) {
            ProTab.MANUAL -> ManualTab(pro, ranges, onManualChanged)
            ProTab.LOOK -> LookTab(pro, onHaptic)
            ProTab.TOOLS -> if (!liveMode) ToolsTab(pro, settings)
            ProTab.FORMAT -> if (!liveMode) FormatTab(settings, onFormatChanged)
        }
        }
        }
    }
}

@Composable
private fun ProSlider(label: String, valueText: String, value: Float, range: ClosedFloatingPointRange<Float>, enabled: Boolean = true, onChange: (Float) -> Unit, onDone: () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = Color.White.copy(alpha = if (enabled) 0.85f else 0.4f), fontSize = 11.sp, fontWeight = FontWeight.Medium)
            Text(valueText, color = MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.4f), fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            onValueChangeFinished = onDone,
            valueRange = range,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().height(26.dp),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = Color.White.copy(alpha = 0.18f)
            )
        )
    }
}

@Composable
private fun ProToggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ManualTab(pro: ProControls, ranges: ProRanges, onChanged: () -> Unit) {
    var tick by remember { mutableIntStateOf(0) }  // forces recomposition of local text on slider drags
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ProToggle(tr("Manual exposure (ISO + shutter)"), pro.manualExposure && ranges.manualSensor) {
            if (ranges.manualSensor) { pro.manualExposure = it; pro.save(); onChanged() }
        }
        if (!ranges.manualSensor) {
            Text(tr("This camera does not expose manual sensor control"), color = Color.White.copy(alpha = 0.5f), fontSize = 10.sp)
        }
        val on = pro.manualExposure && ranges.manualSensor
        val isoMin = ranges.isoMin.coerceAtLeast(1)
        val isoMax = max(ranges.isoMax, isoMin + 1)
        ProSlider(
            "ISO", pro.iso.toString(),
            ln(pro.iso.coerceIn(isoMin, isoMax).toFloat()),
            ln(isoMin.toFloat())..ln(isoMax.toFloat()), enabled = on,
            onChange = { pro.iso = kotlin.math.exp(it).roundToInt().coerceIn(isoMin, isoMax); tick++; onChanged() },
            onDone = { pro.save() }
        )
        val stops = SHUTTER_STOPS_NS.filter { it in ranges.exposureMinNs..ranges.exposureMaxNs }.ifEmpty { SHUTTER_STOPS_NS.toList() }
        val idx = stops.indices.minByOrNull { abs(stops[it] - pro.exposureNs) } ?: 0
        ProSlider(
            tr("Shutter"), shutterLabel(stops[idx]), idx.toFloat(), 0f..max(1, stops.size - 1).toFloat(), enabled = on,
            onChange = { pro.exposureNs = stops[it.roundToInt().coerceIn(0, stops.size - 1)]; tick++; onChanged() },
            onDone = { pro.save() }
        )
        ProToggle(tr("Manual focus"), pro.manualFocus && ranges.minFocusDiopters > 0f) {
            if (ranges.minFocusDiopters > 0f) { pro.manualFocus = it; pro.save(); onChanged() }
        }
        ProSlider(
            tr("Focus"), if (pro.focusRatio < 0.02f) "∞" else String.format(java.util.Locale.US, "%.0f cm", 100f / (pro.focusRatio * ranges.minFocusDiopters).coerceAtLeast(0.01f)),
            pro.focusRatio, 0f..1f, enabled = pro.manualFocus && ranges.minFocusDiopters > 0f,
            onChange = { pro.focusRatio = it; tick++; onChanged() },
            onDone = { pro.save() }
        )
    }
}

@Composable
private fun LookTab(pro: ProControls, onHaptic: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            LOOK_PRESETS.forEachIndexed { i, p ->
                Box(
                    Modifier.clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.12f))
                        .clickable { pro.applyPreset(i); onHaptic() }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                ) { Text(tr(p.name), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        fun fmt(v: Float) = String.format(java.util.Locale.US, "%+.0f", v * 100f)
        ProSlider(tr("Brightness"), fmt(pro.brightness), pro.brightness, -0.5f..0.5f, onChange = { pro.brightness = it }, onDone = { pro.save() })
        ProSlider(tr("Contrast"), fmt(pro.contrast), pro.contrast, -0.5f..0.6f, onChange = { pro.contrast = it }, onDone = { pro.save() })
        ProSlider(tr("Saturation"), fmt(pro.saturation), pro.saturation, -1f..1f, onChange = { pro.saturation = it }, onDone = { pro.save() })
        ProSlider(tr("Warmth"), fmt(pro.warmth), pro.warmth, -1f..1f, onChange = { pro.warmth = it }, onDone = { pro.save() })
        ProSlider(tr("Tint"), fmt(pro.tint), pro.tint, -1f..1f, onChange = { pro.tint = it }, onDone = { pro.save() })
        ProSlider(tr("Fade"), fmt(pro.fade), pro.fade, 0f..1f, onChange = { pro.fade = it }, onDone = { pro.save() })
        ProSlider(tr("Vignette"), fmt(pro.vignette), pro.vignette, 0f..1f, onChange = { pro.vignette = it }, onDone = { pro.save() })
        ProSlider(tr("Grain"), fmt(pro.grain), pro.grain, 0f..1f, onChange = { pro.grain = it }, onDone = { pro.save() })
        ProToggle(tr("Apply look to saved photos"), pro.bakeLook) { pro.bakeLook = it; pro.save() }
    }
}

@Composable
private fun ToolsTab(pro: ProControls, settings: CameraSettingsState) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ProToggle(tr("Histogram"), pro.showHistogram) { pro.showHistogram = it; pro.save() }
        ProToggle(tr("Zebra (blown highlights)"), pro.showZebra) { pro.showZebra = it; pro.save() }
        ProToggle(tr("Focus peaking"), pro.showPeaking) { pro.showPeaking = it; pro.save() }
        ProToggle(tr("Horizon level"), settings.horizonLevelEnabled) { settings.horizonLevelEnabled = it; settings.save() }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            GridStyle.entries.forEach { g ->
                val sel = settings.gridStyle == g
                Box(
                    Modifier.clip(RoundedCornerShape(50))
                        .background(if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.12f))
                        .clickable { settings.gridStyle = g; settings.save() }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                ) { Text(g.label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
    }
}

@Composable
private fun FormatTab(settings: CameraSettingsState, onChanged: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            PhotoAspectRatio.entries.forEach { a ->
                val sel = settings.photoAspectRatio == a
                Box(
                    Modifier.clip(RoundedCornerShape(50))
                        .background(if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.12f))
                        .clickable { settings.photoAspectRatio = a; settings.save(); onChanged() }
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                ) { Text(a.label, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        ProSlider(
            tr("JPEG quality"), "${settings.jpegQuality}%", settings.jpegQuality.toFloat(), 75f..100f,
            onChange = { settings.jpegQuality = it.roundToInt() }, onDone = { settings.save(); onChanged() }
        )
        ProToggle(tr("High resolution (full sensor)"), settings.highResolution) { settings.highResolution = it; settings.save(); onChanged() }
        Text(tr("RAW/DNG is not available yet"), color = Color.White.copy(alpha = 0.45f), fontSize = 10.sp)
    }
}

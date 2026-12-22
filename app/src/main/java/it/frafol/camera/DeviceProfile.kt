package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.os.Build
import it.frafol.camera.AppLog as Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Optional still-photo tuning for one lens ("lensTuning" in the profile JSON, key = ULTRAWIDE / WIDE / TELEPHOTO).
 * Only affects photos taken through the direct Camera2 path.
 *  - stillMaxMegapixels: caps the JPEG size (e.g. 13 picks the binned 12.5 MP stream instead of a 50 MP one).
 *  - noiseReduction / edgeMode: per-lens override of the ISP modes (OFF, MINIMAL, FAST, HIGH_QUALITY).
 *  - photoPreviewVideoDefaults: let the HAL keep its tuned video preview defaults in Photo mode.
 *  - multiFrame: number of shots merged into one (1 = single shot).
 *  - postSharpen: sharpening applied after merging (0..1.5).
 *  - colorBoostExtra: extra color boost for this lens.
 */
data class StillLensTuning(
    val maxMegapixels: Float = 0f,
    val noiseReductionMode: Int? = null,
    val edgeMode: Int? = null,
    val multiFrame: Int = 1,
    val sharpen: Float = 0f,
    val colorBoostExtra: Float = 0f,
    val photoPreviewVideoDefaults: Boolean = false
)

/**
 * Phone profile: all "phone-specific" values live in a JSON file
 * inside app/src/main/assets/device_profiles/. To support a new phone just add
 * a new .json file (no code changes). If no profile matches,
 * _fallback.json is used, designed to work on any device.
 */
data class DeviceProfile(
    val id: String,
    val name: String,
    val isFallback: Boolean,
    /**
     * true/false = force the Camera2 + OpenGL engine with physical sensors on/off.
     * null ("auto", the default) = decided from what the hardware exposes (see [useCamera2Engine60]).
     */
    val camera2PhysicalEngine60: Boolean?,
    /** true = converts the HAL zoom range to the optical factors reported for detected sensors. */
    val zoomCalibration: Boolean,
    /** Optical factor of the ultra-wide. 0 = auto-detected from the hardware. */
    val ultraWideFactor: Float,
    /** Optical factor of the telephoto. 0 = auto-detected from the hardware. */
    val telephotoFactor: Float,
    /** Preferred lens for macro. null = chosen automatically from the hardware. */
    val macroLens: LensType?,
    /** Lenses the phone definitely has (from the JSON). Empty = only what the hardware exposes. */
    val declaredLenses: Set<LensType>,
    /** Explicit physical Camera2 IDs per lens (optional, from the JSON). */
    val physicalIds: Map<LensType, String>,
    val tuning: JSONObject,
    val defaults: JSONObject,
    val disabledModes: Set<String>,
    val lensTuning: Map<LensType, StillLensTuning> = emptyMap()
) {
    fun defInt(key: String, fallback: Int): Int = if (defaults.has(key)) defaults.optInt(key, fallback) else fallback
    fun defFloat(key: String, fallback: Float): Float =
        if (defaults.has(key)) defaults.optDouble(key, fallback.toDouble()).toFloat() else fallback
    fun defBool(key: String, fallback: Boolean): Boolean =
        if (defaults.has(key)) defaults.optBoolean(key, fallback) else fallback

    /** Index (ordinal) of the enum given by name in the profile, or the fallback one. */
    fun <E : Enum<E>> defEnumOrdinal(key: String, entries: List<E>, fallback: E): Int {
        val name = defaults.optString(key, "")
        return entries.firstOrNull { it.name == name }?.ordinal ?: fallback.ordinal
    }

    fun tuneFloat(key: String, fallback: Float): Float =
        if (tuning.has(key)) tuning.optDouble(key, fallback.toDouble()).toFloat() else fallback
    fun tuneInt(key: String, fallback: Int): Int = if (tuning.has(key)) tuning.optInt(key, fallback) else fallback
    fun tuneBool(key: String, fallback: Boolean): Boolean =
        if (tuning.has(key)) tuning.optBoolean(key, fallback) else fallback

    /**
     * Whether the Camera2 + OpenGL physical-sensor engine (60 FPS, seamless lens switching) is used.
     * An explicit profile value wins; otherwise it is auto-detected from the camera hardware.
     */
    fun useCamera2Engine60(plan: BackCameraPlan): Boolean =
        camera2PhysicalEngine60 ?: (plan.physicalEngineReady || (plan.logicalId == null && plan.lenses.size >= 2))

    fun isModeEnabled(mode: CaptureMode): Boolean = mode.name !in disabledModes
}

object DeviceProfiles {
    private const val TAG = "DeviceProfiles"
    private const val DIR = "device_profiles"
    private const val FALLBACK_FILE = "_fallback.json"

    @Volatile private var cached: DeviceProfile? = null

    fun resolve(context: Context): DeviceProfile {
        cached?.let { return it }
        val resolved = synchronized(this) {
            cached ?: pick(context).also { cached = it }
        }
        Log.i(TAG, "Active profile: ${resolved.id} (${resolved.name}) for ${Build.MANUFACTURER} ${Build.MODEL}")
        return resolved
    }

    private fun pick(context: Context): DeviceProfile {
        val assets = context.assets
        val files = try { assets.list(DIR)?.toList().orEmpty() } catch (_: Exception) { emptyList() }
        for (file in files.filter { it.endsWith(".json") && it != FALLBACK_FILE }.sorted()) {
            val json = readJson(context, "$DIR/$file") ?: continue
            if (matches(json.optJSONObject("match"))) return parse(json, isFallback = false)
        }
        val fallback = readJson(context, "$DIR/$FALLBACK_FILE")
        return if (fallback != null) parse(fallback, isFallback = true) else hardcodedFallback()
    }

    private fun readJson(context: Context, path: String): JSONObject? = try {
        JSONObject(context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() })
    } catch (e: Exception) {
        Log.w(TAG, "Profile $path not readable", e)
        null
    }

    private fun JSONArray?.toLowerList(): List<String> {
        if (this == null) return emptyList()
        return (0 until length()).map { optString(it, "").lowercase(Locale.ROOT) }.filter { it.isNotBlank() }
    }

    private fun matches(match: JSONObject?): Boolean {
        if (match == null) return false
        val manufacturers = match.optJSONArray("manufacturers").toLowerList()
        val modelContains = match.optJSONArray("modelContains").toLowerList()
        val modelPrefixes = match.optJSONArray("modelPrefixes").toLowerList()
        val devices = match.optJSONArray("devices").toLowerList()
        if (modelContains.isEmpty() && modelPrefixes.isEmpty() && devices.isEmpty()) return false

        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
        if (manufacturers.isNotEmpty() && manufacturers.none { manufacturer.contains(it) }) return false

        val model = Build.MODEL.orEmpty().lowercase(Locale.ROOT)
        val device = Build.DEVICE.orEmpty().lowercase(Locale.ROOT)
        val product = Build.PRODUCT.orEmpty().lowercase(Locale.ROOT)
        return modelContains.any { model.contains(it) } ||
            modelPrefixes.any { model.startsWith(it) } ||
            devices.any { it == device || it == product }
    }

    private fun parse(json: JSONObject, isFallback: Boolean): DeviceProfile {
        val engine = json.optJSONObject("engine") ?: JSONObject()
        val lenses = json.optJSONObject("lenses") ?: JSONObject()
        val ui = json.optJSONObject("ui") ?: JSONObject()
        val macro = lenses.optString("macroLens", "").let { name -> LensType.entries.firstOrNull { it.name == name } }
        return DeviceProfile(
            id = json.optString("id", "sconosciuto"),
            name = json.optString("name", tr("Device")),
            isFallback = isFallback,
            camera2PhysicalEngine60 = engine.opt("camera2PhysicalEngine60fps").let { v ->
                if (v is Boolean) v else null  // missing or "auto" -> detect from hardware
            },
            zoomCalibration = engine.optBoolean("zoomCalibration", false),
            ultraWideFactor = lenses.optDouble("ultraWideFactor", 0.0).toFloat(),
            telephotoFactor = lenses.optDouble("telephotoFactor", 0.0).toFloat(),
            macroLens = macro,
            declaredLenses = lenses.optJSONArray("declared").toLowerList()
                .mapNotNull { n -> LensType.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == n } }.toSet(),
            physicalIds = lenses.optJSONObject("physicalIds")?.let { o ->
                LensType.entries.mapNotNull { lt -> o.optString(lt.name, "").takeIf { it.isNotBlank() }?.let { lt to it } }.toMap()
            }.orEmpty(),
            tuning = json.optJSONObject("tuning") ?: JSONObject(),
            defaults = json.optJSONObject("defaults") ?: JSONObject(),
            disabledModes = ui.optJSONArray("disabledModes").toLowerList().map { it.uppercase(Locale.ROOT) }.toSet(),
            lensTuning = json.optJSONObject("lensTuning")?.let { o ->
                LensType.entries.mapNotNull { lt -> o.optJSONObject(lt.name)?.let { lt to parseStillTuning(it) } }.toMap()
            }.orEmpty()
        )
    }

    private fun parseStillTuning(o: JSONObject): StillLensTuning = StillLensTuning(
        maxMegapixels = o.optDouble("stillMaxMegapixels", 0.0).toFloat().coerceAtLeast(0f),
        noiseReductionMode = when (o.optString("noiseReduction", "").uppercase(Locale.ROOT)) {
            "OFF" -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
            "MINIMAL" -> CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
            "FAST" -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            "HIGH_QUALITY" -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            else -> null
        },
        edgeMode = when (o.optString("edgeMode", "").uppercase(Locale.ROOT)) {
            "OFF" -> CaptureRequest.EDGE_MODE_OFF
            "FAST", "NATURAL" -> CaptureRequest.EDGE_MODE_FAST
            "HIGH_QUALITY" -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
            else -> null
        },
        multiFrame = o.optInt("multiFrame", 1).coerceIn(1, 6),
        sharpen = o.optDouble("postSharpen", 0.0).toFloat().coerceIn(0f, 1.5f),
        colorBoostExtra = o.optDouble("colorBoostExtra", 0.0).toFloat().coerceIn(0f, 1f),
        photoPreviewVideoDefaults = o.optBoolean("photoPreviewVideoDefaults", false)
    )

    private fun hardcodedFallback() = DeviceProfile(
        id = "fallback", name = tr("Generic profile"), isFallback = true,
        camera2PhysicalEngine60 = null, zoomCalibration = false,
        ultraWideFactor = 0f, telephotoFactor = 0f, macroLens = null,
        declaredLenses = emptySet(), physicalIds = emptyMap(),
        tuning = JSONObject(), defaults = JSONObject(), disabledModes = emptySet()
    )
}

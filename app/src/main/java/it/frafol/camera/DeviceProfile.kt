package it.frafol.camera

import android.content.Context
import android.os.Build
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Profilo di un telefono: tutti i valori "specifici per quel telefono" vivono in un file JSON
 * dentro app/src/main/assets/device_profiles/. Per supportare un nuovo telefono basta aggiungere
 * un nuovo file .json (nessuna modifica al codice). Se nessun profilo corrisponde viene usato
 * _fallback.json, pensato per funzionare su qualunque dispositivo.
 */
data class DeviceProfile(
    val id: String,
    val name: String,
    val isFallback: Boolean,
    /** true = usa il motore Camera2 + OpenGL con sensori fisici per il video a 60 FPS. */
    val camera2PhysicalEngine60: Boolean,
    /** true = converte lo zoom reale dell'HAL nella scala nominale dei sensori (0.5x/1x/3x). */
    val zoomCalibration: Boolean,
    /** Fattore ottico dell'ultra-wide. 0 = rilevato automaticamente dall'hardware. */
    val ultraWideFactor: Float,
    /** Fattore ottico del tele. 0 = rilevato automaticamente dall'hardware. */
    val telephotoFactor: Float,
    /** Lente preferita per la macro. null = scelta automatica dall'hardware. */
    val macroLens: LensType?,
    /** Lenti che il telefono ha di sicuro (dal JSON). Vuoto = solo cio' che l'hardware espone. */
    val declaredLenses: Set<LensType>,
    /** ID Camera2 fisici espliciti per lente (opzionale, dal JSON). */
    val physicalIds: Map<LensType, String>,
    val tuning: JSONObject,
    val defaults: JSONObject,
    val disabledModes: Set<String>
) {
    fun defInt(key: String, fallback: Int): Int = if (defaults.has(key)) defaults.optInt(key, fallback) else fallback
    fun defFloat(key: String, fallback: Float): Float =
        if (defaults.has(key)) defaults.optDouble(key, fallback.toDouble()).toFloat() else fallback
    fun defBool(key: String, fallback: Boolean): Boolean =
        if (defaults.has(key)) defaults.optBoolean(key, fallback) else fallback

    /** Indice (ordinal) dell'enum indicato per nome nel profilo, oppure quello di fallback. */
    fun <E : Enum<E>> defEnumOrdinal(key: String, entries: List<E>, fallback: E): Int {
        val name = defaults.optString(key, "")
        return entries.firstOrNull { it.name == name }?.ordinal ?: fallback.ordinal
    }

    fun tuneFloat(key: String, fallback: Float): Float =
        if (tuning.has(key)) tuning.optDouble(key, fallback.toDouble()).toFloat() else fallback
    fun tuneInt(key: String, fallback: Int): Int = if (tuning.has(key)) tuning.optInt(key, fallback) else fallback
    fun tuneBool(key: String, fallback: Boolean): Boolean =
        if (tuning.has(key)) tuning.optBoolean(key, fallback) else fallback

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
        Log.i(TAG, "Profilo attivo: ${resolved.id} (${resolved.name}) per ${Build.MANUFACTURER} ${Build.MODEL}")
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
        Log.w(TAG, "Profilo $path non leggibile", e)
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
            name = json.optString("name", "Dispositivo"),
            isFallback = isFallback,
            camera2PhysicalEngine60 = engine.optBoolean("camera2PhysicalEngine60fps", false),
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
            disabledModes = ui.optJSONArray("disabledModes").toLowerList().map { it.uppercase(Locale.ROOT) }.toSet()
        )
    }

    private fun hardcodedFallback() = DeviceProfile(
        id = "fallback", name = "Profilo universale", isFallback = true,
        camera2PhysicalEngine60 = false, zoomCalibration = false,
        ultraWideFactor = 0f, telephotoFactor = 0f, macroLens = null,
        declaredLenses = emptySet(), physicalIds = emptyMap(),
        tuning = JSONObject(), defaults = JSONObject(), disabledModes = emptySet()
    )
}

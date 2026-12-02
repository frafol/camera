package it.frafol.camera

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicInteger

/** A language the user can pick. [code] is an ISO 639-1 code (or a Google Translate code like zh-CN). */
data class AppLanguage(val code: String, val nativeName: String)

/**
 * Lightweight translation system.
 *
 * - The source language is English: the English text IS the key, so `tr("Settings")` works even with no file at all.
 * - Bundled languages live in `assets/lang/<code>.json` (a flat `{"English text": "Translated text"}` object).
 * - Any other language is "downloaded" on first use: every string is machine-translated with a free service
 *   and saved to `filesDir/lang/<code>.json`, so it works offline from then on.
 * - Placeholders are written as `{0}`, `{1}`, ... and must be kept by every translation.
 */
object I18n {
    private const val TAG = "I18n"
    private const val PREFS = "i18n"
    private const val KEY_LANG = "language"
    private const val KEY_SETUP_DONE = "setup_done"
    const val DEFAULT = "en"

    /** Languages offered in the picker. Bundled ones work instantly, the others are downloaded on demand. */
    val LANGUAGES: List<AppLanguage> = listOf(
        AppLanguage("en", "English"),
        AppLanguage("it", "Italiano"),
        AppLanguage("es", "Español"),
        AppLanguage("fr", "Français"),
        AppLanguage("de", "Deutsch"),
        AppLanguage("pt", "Português"),
        AppLanguage("nl", "Nederlands"),
        AppLanguage("pl", "Polski"),
        AppLanguage("ro", "Română"),
        AppLanguage("ru", "Русский"),
        AppLanguage("uk", "Українська"),
        AppLanguage("tr", "Türkçe"),
        AppLanguage("ar", "العربية"),
        AppLanguage("hi", "हिन्दी"),
        AppLanguage("id", "Bahasa Indonesia"),
        AppLanguage("vi", "Tiếng Việt"),
        AppLanguage("zh-CN", "中文 (简体)"),
        AppLanguage("ja", "日本語"),
        AppLanguage("ko", "한국어"),
    )

    private var revision by mutableIntStateOf(0)
    @Volatile private var table: Map<String, String> = emptyMap()

    /** Currently active language code (observable from Compose). */
    var current by mutableStateOf(DEFAULT)
        private set

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun downloadedFile(context: Context, code: String) = File(File(context.filesDir, "lang"), "$code.json")

    fun isSetupDone(context: Context): Boolean = prefs(context).getBoolean(KEY_SETUP_DONE, false)
    fun setSetupDone(context: Context, done: Boolean) = prefs(context).edit().putBoolean(KEY_SETUP_DONE, done).apply()

    /** Loads the saved language (English when nothing was saved yet). Call once at startup. */
    fun init(context: Context) {
        val saved = prefs(context).getString(KEY_LANG, DEFAULT) ?: DEFAULT
        if (!applyFromStorage(context, saved)) applyFromStorage(context, DEFAULT)
    }

    fun isAvailableOffline(context: Context, code: String): Boolean =
        code == DEFAULT || bundledCodes(context).contains(code) || downloadedFile(context, code).exists()

    private fun bundledCodes(context: Context): Set<String> = try {
        context.assets.list("lang").orEmpty().filter { it.endsWith(".json") }.map { it.removeSuffix(".json") }.toSet()
    } catch (_: Exception) { emptySet() }

    private fun readTable(text: String): Map<String, String> {
        val json = JSONObject(text)
        val out = HashMap<String, String>(json.length())
        for (key in json.keys()) out[key] = json.optString(key, key)
        return out
    }

    private fun applyFromStorage(context: Context, code: String): Boolean {
        val loaded: Map<String, String>? = try {
            when {
                code == DEFAULT -> emptyMap() // English = the keys themselves
                downloadedFile(context, code).exists() -> readTable(downloadedFile(context, code).readText(Charsets.UTF_8))
                bundledCodes(context).contains(code) ->
                    readTable(context.assets.open("lang/$code.json").bufferedReader(Charsets.UTF_8).use { it.readText() })
                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cannot load language $code", e)
            null
        }
        if (loaded == null) return false
        table = loaded
        current = code
        revision++
        return true
    }

    /** Switches to a language that is already available offline. Returns false when it still has to be downloaded. */
    fun select(context: Context, code: String): Boolean {
        if (!isAvailableOffline(context, code)) return false
        if (!applyFromStorage(context, code)) return false
        prefs(context).edit().putString(KEY_LANG, code).apply()
        return true
    }

    /**
     * Machine-translates the whole English catalogue to [code], stores it and activates it.
     * [onProgress] receives a value in 0f..1f. Returns false when the network failed (nothing is saved).
     */
    suspend fun downloadAndSelect(context: Context, code: String, onProgress: (Float) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val keys = JSONObject(
                    context.assets.open("lang/en.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
                ).keys().asSequence().toList()
                val done = AtomicInteger(0)
                val gate = Semaphore(4)
                val lastUi = java.util.concurrent.atomic.AtomicLong(0)
                val total = keys.size
                var failures = 0
                val results = coroutineScope {
                    keys.map { key ->
                        async {
                            gate.withPermit {
                                val translated = try { Translator.translate(key, code) } catch (_: Throwable) { null }
                                val n = done.incrementAndGet()
                                val now = System.currentTimeMillis()
                                if (n == total || now - lastUi.get() > 150) {
                                    lastUi.set(now)
                                    val p = (n.toFloat() / total).coerceIn(0f, 1f)
                                    withContext(Dispatchers.Main) { try { onProgress(p) } catch (_: Throwable) {} }
                                }
                                key to translated
                            }
                        }
                    }.awaitAll()
                }
                val json = JSONObject()
                for ((key, translated) in results) {
                    if (translated == null) failures++ else json.put(key, translated)
                }
                // If most strings failed the network is the problem: do not save a useless half-empty language.
                if (failures > keys.size / 4) return@withContext false
                val file = downloadedFile(context, code)
                file.parentFile?.mkdirs()
                file.writeText(json.toString(1), Charsets.UTF_8)
                withContext(Dispatchers.Main) { select(context.applicationContext, code) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Language download failed for $code", e)
                false
            }
        }

    /** Deletes a downloaded language (bundled ones cannot be deleted). */
    fun deleteDownloaded(context: Context, code: String) {
        downloadedFile(context, code).delete()
        if (current == code) select(context, DEFAULT)
    }

    fun t(key: String, args: Array<out Any?>): String {
        @Suppress("UNUSED_VARIABLE") val observe = revision // makes Compose recompose when the language changes
        var text = table[key] ?: key
        for (i in args.indices) text = text.replace("{$i}", args[i]?.toString() ?: "")
        return text
    }
}

/** Translates an English UI string (the string itself is the key). `{0}`, `{1}`... are replaced by [args]. */
fun tr(key: String, vararg args: Any?): String = I18n.t(key, args)

/**
 * Free machine translation.
 * Primary: the public Google Translate web endpoint (no API key, unofficial, may change or be rate limited).
 * Fallback: MyMemory (free, ~500 chars per request). To use another service just change [translate].
 */
object Translator {
    private val placeholder = Regex("\\{\\d+}")

    fun translate(text: String, target: String): String? {
        if (text.isBlank()) return text
        val raw = viaGoogle(text, target) ?: viaMyMemory(text, target) ?: return null
        val fixed = raw.replace(Regex("\\{\\s*(\\d+)\\s*}"), "{$1}")
        // A translation that lost or invented placeholders would crash/mislead: keep the English text instead.
        val a = placeholder.findAll(text).map { it.value }.sorted().toList()
        val b = placeholder.findAll(fixed).map { it.value }.sorted().toList()
        return if (a == b) fixed else text
    }

    private fun viaGoogle(text: String, target: String): String? = try {
        val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=${enc(target)}&dt=t&q=${enc(text)}")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        if (conn.responseCode != 200) null else {
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parts = org.json.JSONArray(body).getJSONArray(0)
            buildString { for (i in 0 until parts.length()) append(parts.getJSONArray(i).optString(0, "")) }
                .takeIf { it.isNotBlank() }
        }
    } catch (_: Exception) { null }

    private fun viaMyMemory(text: String, target: String): String? = try {
        if (text.length > 480) null else {
            val url = URL("https://api.mymemory.translated.net/get?q=${enc(text)}&langpair=en%7C${enc(target)}")
            val conn = (url.openConnection() as HttpURLConnection).apply { connectTimeout = 8000; readTimeout = 8000 }
            if (conn.responseCode != 200) null else {
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                JSONObject(body).getJSONObject("responseData").optString("translatedText", "").takeIf { it.isNotBlank() }
            }
        }
    } catch (_: Exception) { null }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

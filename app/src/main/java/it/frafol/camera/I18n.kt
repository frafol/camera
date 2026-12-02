package it.frafol.camera

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/** A language bundled in the APK. [code] is an ISO language code (zh-CN for Simplified Chinese). */
data class AppLanguage(val code: String, val nativeName: String)

/**
 * Offline translation catalogue.
 *
 * English is the source language: its text is the key used by tr(). Every other language is bundled
 * in assets/lang/<code>.json, so choosing a language never needs a network connection.
 */
object I18n {
    private const val PREFS = "i18n"
    private const val KEY_LANG = "language"
    private const val KEY_SETUP_DONE = "setup_done"
    const val DEFAULT = "en"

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

    /** Currently selected language (observable from Compose). */
    var current by mutableStateOf(DEFAULT)
        private set

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isSetupDone(context: Context): Boolean = prefs(context).getBoolean(KEY_SETUP_DONE, false)
    fun setSetupDone(context: Context, done: Boolean) = prefs(context).edit().putBoolean(KEY_SETUP_DONE, done).apply()

    /** Load the previously selected language (English on first launch). */
    fun init(context: Context) {
        val saved = prefs(context).getString(KEY_LANG, DEFAULT) ?: DEFAULT
        if (!selectInternal(context, saved)) selectInternal(context, DEFAULT)
    }

    /** All offered languages must be present in the APK. */
    fun isAvailableOffline(context: Context, code: String): Boolean =
        code == DEFAULT || LANGUAGES.any { it.code == code } && bundledCodes(context).contains(code)

    private fun bundledCodes(context: Context): Set<String> = try {
        context.assets.list("lang").orEmpty()
            .filter { it.endsWith(".json") }
            .map { it.removeSuffix(".json") }
            .toSet()
    } catch (_: Exception) {
        emptySet()
    }

    private fun readTable(context: Context, code: String): Map<String, String>? = try {
        val jsonText = context.assets.open("lang/$code.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val json = JSONObject(jsonText)
        buildMap(json.length()) {
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                put(key, json.optString(key, key))
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun selectInternal(context: Context, code: String): Boolean {
        val loaded = if (code == DEFAULT) emptyMap() else readTable(context, code) ?: return false
        table = loaded
        current = code
        revision++
        return true
    }

    /** Select a bundled language. Returns false only if its catalogue is missing or invalid. */
    fun select(context: Context, code: String): Boolean {
        if (code != DEFAULT && code !in LANGUAGES.map { it.code }) return false
        if (!selectInternal(context.applicationContext, code)) return false
        prefs(context).edit().putString(KEY_LANG, code).apply()
        return true
    }

    fun t(key: String, args: Array<out Any?>): String {
        @Suppress("UNUSED_VARIABLE") val observe = revision
        var text = table[key] ?: key
        for (i in args.indices) text = text.replace("{$i}", args[i]?.toString() ?: "")
        return text
    }
}

/** Translate an English UI string (the string itself is the key). */
fun tr(key: String, vararg args: Any?): String = I18n.t(key, args)

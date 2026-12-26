package it.frafol.camera.config

/** Parsed .camcfg document. Values are already type/range validated against the registry. */
data class ConfigDocument(
    val name: String,
    val author: String?,
    val description: String?,
    val appVersion: String,
    val createdAt: String,
    val phoneModel: String,
    val deviceProfileId: String,
    val schemaVersion: Int,
    val values: Map<String, ConfigValue>,
    /** Keys present in the file but unknown or invalid; never applied. */
    val ignoredKeys: List<String>
)

class ConfigFormatException(message: String) : Exception(message)

/**
 * Versioned, human-readable JSON (.camcfg). Hand-written writer/parser: no new
 * dependency, and the same code runs in JVM unit tests. Files are untrusted:
 * size-capped by callers, unknown keys ignored, every value validated.
 */
object ConfigFormat {
    const val SCHEMA_VERSION = 1
    const val MAX_BYTES = 512 * 1024
    const val EXTENSION = "camcfg"

    fun serialize(
        name: String, author: String?, description: String?, appVersion: String,
        createdAtIso: String, phoneModel: String, deviceProfileId: String,
        values: Map<String, ConfigValue>
    ): String {
        val sb = StringBuilder()
        sb.append("{\n")
        fun field(k: String, v: String?, comma: Boolean = true) {
            if (v == null) return
            sb.append("  ").append(quote(k)).append(": ").append(quote(v)).append(if (comma) ",\n" else "\n")
        }
        sb.append("  \"schemaVersion\": ").append(SCHEMA_VERSION).append(",\n")
        field("appVersion", appVersion)
        field("createdAt", createdAtIso)
        field("name", name)
        field("author", author?.takeIf { it.isNotBlank() })
        field("description", description?.takeIf { it.isNotBlank() })
        field("phoneModel", phoneModel)
        field("deviceProfileId", deviceProfileId)
        sb.append("  \"settings\": {\n")
        val sections = ConfigRegistry.SECTIONS.filter { sec -> values.keys.any { ConfigRegistry.find(it)?.section == sec } }
        sections.forEachIndexed { si, sec ->
            sb.append("    ").append(quote(sec)).append(": {\n")
            val items = ConfigRegistry.entries.filter { it.section == sec && it.key in values }
            items.forEachIndexed { i, e ->
                sb.append("      ").append(quote(e.key)).append(": ").append(valueJson(values.getValue(e.key)))
                sb.append(if (i < items.lastIndex) ",\n" else "\n")
            }
            sb.append("    }").append(if (si < sections.lastIndex) ",\n" else "\n")
        }
        sb.append("  }\n}\n")
        return sb.toString()
    }

    private fun valueJson(v: ConfigValue): String = when (v) {
        is ConfigValue.Bool -> v.value.toString()
        is ConfigValue.IntV -> v.value.toString()
        is ConfigValue.LongV -> v.value.toString()
        is ConfigValue.FloatV -> v.value.toString()
        is ConfigValue.EnumV -> quote(v.name)
    }

    private fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n")
            '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }

    fun parse(text: String): ConfigDocument {
        if (text.length > MAX_BYTES) throw ConfigFormatException("File too large")
        val root = JsonParser(text).parse() as? Map<*, *> ?: throw ConfigFormatException("Not a config file")
        val schema = (root["schemaVersion"] as? Number)?.toInt() ?: throw ConfigFormatException("Missing schema version")
        if (schema > SCHEMA_VERSION) throw ConfigFormatException("Config was made by a newer app version")
        if (schema < 1) throw ConfigFormatException("Invalid schema version")
        val settings = root["settings"] as? Map<*, *> ?: throw ConfigFormatException("Missing settings")
        val values = linkedMapOf<String, ConfigValue>()
        val ignored = mutableListOf<String>()
        for ((secKey, secVal) in settings) {
            val section = secKey as? String ?: continue
            val obj = secVal as? Map<*, *> ?: continue
            for ((k, raw) in obj) {
                val key = k as? String ?: continue
                val entry = ConfigRegistry.find(key)
                if (entry == null || entry.section != section) { ignored += key; continue }
                val value = coerce(entry, raw)
                if (value == null || entry.validate(value) != null) ignored += key else values[key] = value
            }
        }
        fun str(k: String) = (root[k] as? String)?.take(200)
        return ConfigDocument(
            name = str("name")?.takeIf { it.isNotBlank() } ?: "Config",
            author = str("author"), description = str("description"),
            appVersion = str("appVersion") ?: "", createdAt = str("createdAt") ?: "",
            phoneModel = str("phoneModel") ?: "", deviceProfileId = str("deviceProfileId") ?: "",
            schemaVersion = schema, values = values, ignoredKeys = ignored
        )
    }

    private fun coerce(entry: ConfigEntry, raw: Any?): ConfigValue? = when (entry.type) {
        ConfigType.Bool -> (raw as? Boolean)?.let { ConfigValue.Bool(it) }
        is ConfigType.IntIn -> (raw as? Number)?.let {
            val d = it.toDouble(); if (d == d.toInt().toDouble()) ConfigValue.IntV(d.toInt()) else null
        }
        is ConfigType.LongIn -> (raw as? Number)?.let { ConfigValue.LongV(it.toLong()) }
        is ConfigType.FloatIn -> (raw as? Number)?.let { ConfigValue.FloatV(it.toFloat()) }
        is ConfigType.EnumNames -> (raw as? String)?.let { ConfigValue.EnumV(it) }
    }
}

/** Minimal strict JSON parser (objects, arrays, strings, numbers, booleans, null). */
internal class JsonParser(private val s: String) {
    private var i = 0
    fun parse(): Any? {
        val v = value(0); ws()
        if (i != s.length) throw ConfigFormatException("Trailing data")
        return v
    }
    private fun ws() { while (i < s.length && s[i] in " \t\r\n") i++ }
    private fun value(depth: Int): Any? {
        if (depth > 32) throw ConfigFormatException("Too deeply nested")
        ws(); if (i >= s.length) throw ConfigFormatException("Unexpected end")
        return when (s[i]) {
            '{' -> obj(depth); '[' -> arr(depth); '"' -> string()
            't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
            else -> number()
        }
    }
    private fun lit(word: String, v: Any?): Any? {
        if (!s.startsWith(word, i)) throw ConfigFormatException("Invalid literal")
        i += word.length; return v
    }
    private fun obj(depth: Int): Map<String, Any?> {
        i++; val map = linkedMapOf<String, Any?>(); ws()
        if (i < s.length && s[i] == '}') { i++; return map }
        while (true) {
            ws(); val k = string(); ws()
            if (i >= s.length || s[i] != ':') throw ConfigFormatException("Expected ':'")
            i++; map[k] = value(depth + 1); ws()
            if (i >= s.length) throw ConfigFormatException("Unexpected end")
            when (s[i]) { ',' -> i++; '}' -> { i++; return map }; else -> throw ConfigFormatException("Expected ',' or '}'") }
        }
    }
    private fun arr(depth: Int): List<Any?> {
        i++; val list = mutableListOf<Any?>(); ws()
        if (i < s.length && s[i] == ']') { i++; return list }
        while (true) {
            list += value(depth + 1); ws()
            if (i >= s.length) throw ConfigFormatException("Unexpected end")
            when (s[i]) { ',' -> i++; ']' -> { i++; return list }; else -> throw ConfigFormatException("Expected ',' or ']'") }
        }
    }
    private fun string(): String {
        if (s[i] != '"') throw ConfigFormatException("Expected string")
        i++; val sb = StringBuilder()
        while (i < s.length) {
            val c = s[i++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (i >= s.length) break
                    when (val e = s[i++]) {
                        '"' -> sb.append('"'); '\\' -> sb.append('\\'); '/' -> sb.append('/')
                        'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                        'r' -> sb.append('\r'); 't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > s.length) throw ConfigFormatException("Bad unicode escape")
                            sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: throw ConfigFormatException("Bad unicode escape"))
                            i += 4
                        }
                        else -> throw ConfigFormatException("Bad escape")
                    }
                }
                else -> sb.append(c)
            }
        }
        throw ConfigFormatException("Unterminated string")
    }
    private fun number(): Double {
        val start = i
        if (i < s.length && s[i] == '-') i++
        while (i < s.length && s[i] in "0123456789.eE+-") i++
        return s.substring(start, i).toDoubleOrNull() ?: throw ConfigFormatException("Invalid number")
    }
}

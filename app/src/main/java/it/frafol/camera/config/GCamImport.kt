package it.frafol.camera.config

enum class MappingQuality { EXACT, APPROXIMATE }

/** One verified GCam key mapping. [convert] returns null when the value cannot be converted safely. */
class GCamMapping(
    val gcamKeyPattern: Regex,
    val targetKey: String,
    val quality: MappingQuality,
    val noteKey: String,
    val convert: (String) -> ConfigValue?
)

data class GCamImportResult(
    val values: Map<String, ConfigValue>,
    val quality: Map<String, MappingQuality>,
    val notes: Map<String, String>,
    val ignoredKeys: List<String>
)

/**
 * GCam XML (SharedPreferences <map>) import.
 *
 * Only keys whose meaning AND scale were verified from real config files or mod
 * documentation are mapped (see README table). Everything else is listed as
 * ignored: libgcam patch indices (BSG pref_lib_* ~3000/60000, LMC hex ARM
 * patches, OFF sentinels) have no documented scale and are never guessed.
 * Referenced .so/LUT/files are never loaded.
 */
object GCamImport {
    private fun floatKey(v: String): Float? = v.toFloatOrNull()
    private fun scaled(v: String): ConfigValue? =
        floatKey(v)?.let { ConfigValue.FloatV(((it - 1f)).coerceIn(-1f, 1f)) }
    private fun bool01(v: String): ConfigValue? = when (v.trim()) {
        "1", "true" -> ConfigValue.Bool(true); "0", "false" -> ConfigValue.Bool(false); else -> null
    }

    val mappings: List<GCamMapping> = listOf(
        // --- Exact: stock Google keys present in every mod ---
        GCamMapping(Regex("pref_qjpg_key|pref_quality_jpg_key"), "jpegQuality", MappingQuality.EXACT, "JPEG quality (%)") { v ->
            v.toIntOrNull()?.takeIf { it in 70..100 }?.let { ConfigValue.IntV(it) }
        },
        GCamMapping(Regex("pref_camera_hdr_plus_key"), "ultraHdr", MappingQuality.EXACT, "HDR+ on/auto/off") { v ->
            when (v.trim().lowercase()) { "on", "auto" -> ConfigValue.Bool(true); "off" -> ConfigValue.Bool(false); else -> null }
        },
        GCamMapping(Regex("pref_video_resolution"), "lastVideoRes", MappingQuality.EXACT, "Video resolution") { v ->
            when (v.trim()) {
                "RES_2160P" -> ConfigValue.EnumV("UHD_4K"); "RES_1080P" -> ConfigValue.EnumV("FHD_1080")
                "RES_720P" -> ConfigValue.EnumV("HD_720"); else -> null
            }
        },
        GCamMapping(Regex("pref_video_fps_(p2018|cm|4k)_key"), "lastFps", MappingQuality.EXACT, "Video frame rate") { v ->
            when (v.trim()) { "FPS_60" -> ConfigValue.EnumV("FPS_60"); "FPS_30" -> ConfigValue.EnumV("FPS_30"); else -> null }
        },
        GCamMapping(Regex("pref_video_aspect_ratio"), "videoAspectRatio", MappingQuality.EXACT, "Video aspect ratio") { v ->
            when (v.trim()) {
                "SIXTEEN_BY_NINE" -> ConfigValue.EnumV("RATIO_16_9")
                "FOUR_BY_THREE" -> ConfigValue.EnumV("RATIO_4_3"); else -> null
            }
        },
        GCamMapping(Regex("pref_camera_picturesize_back_key"), "photoAspectRatio", MappingQuality.EXACT, "Derived from picture size") { v ->
            val m = Regex("(\\d+)x(\\d+)").matchEntire(v.trim()) ?: return@GCamMapping null
            val w = m.groupValues[1].toDouble(); val h = m.groupValues[2].toDouble()
            if (h <= 0) null else {
                val r = maxOf(w, h) / minOf(w, h)
                when {
                    kotlin.math.abs(r - 16.0 / 9) < 0.06 -> ConfigValue.EnumV("RATIO_16_9")
                    kotlin.math.abs(r - 4.0 / 3) < 0.06 -> ConfigValue.EnumV("RATIO_4_3")
                    else -> null
                }
            }
        },
        GCamMapping(Regex("pref_audio_zoom_key|pref_imax_audio_enabled_key"), "audioEnabled", MappingQuality.APPROXIMATE, "Audio zoom flag, not a microphone switch") { bool01(it) },
        // --- Exact scale: AGC (BigKaka) float lib values, 1.0 = neutral. Applies to Pro look. ---
        GCamMapping(Regex("lib_saturation2?_key_p\\d+_\\d+"), "saturation", MappingQuality.EXACT, "Pro look saturation (AGC float, 1.0 neutral)") { scaled(it) },
        GCamMapping(Regex("lib_sharpness\\d?_key_p\\d+_\\d+"), "edgeMode", MappingQuality.APPROXIMATE, "Sharpness mapped to edge enhancement") { v ->
            floatKey(v)?.let {
                when {
                    it < 0.9f -> ConfigValue.EnumV("OFF"); it <= 1.15f -> ConfigValue.EnumV("NATURAL")
                    else -> ConfigValue.EnumV("HIGH_QUALITY")
                }
            }
        },
        // --- Approximate: documented direction, anchored scale ---
        GCamMapping(Regex("lib_contrast_2_key_p\\d+_\\d+"), "contrast", MappingQuality.APPROXIMATE, "Pro look contrast (AGC contrast2, anchored at 0.46)") { v ->
            floatKey(v)?.let { ConfigValue.FloatV(((it - 0.46f) / 0.46f).coerceIn(-1f, 1f)) }
        },
        GCamMapping(Regex("lib_(denoise|luma_[ab]|chroma_[ab])_key(_p\\d+_\\d+)?"), "noiseReduction", MappingQuality.APPROXIMATE, "Denoise strength mapped to noise reduction mode") { v ->
            floatKey(v)?.let {
                when {
                    it < 0.9f -> ConfigValue.EnumV("MINIMAL"); it <= 1.1f -> ConfigValue.EnumV("FAST")
                    else -> ConfigValue.EnumV("HIGH_QUALITY")
                }
            }
        },
        GCamMapping(Regex("lib_saturation2?_key"), "saturation", MappingQuality.APPROXIMATE, "Pro look saturation (legacy integer, /1000)") { v ->
            // Legacy 7.x/8.1 integer steps of 125 (1000 = 1.0). Hex/OFF patch values never match.
            v.toIntOrNull()?.takeIf { it in 375..2000 && it % 125 == 0 }
                ?.let { ConfigValue.FloatV((it / 1000f - 1f).coerceIn(-1f, 1f)) }
        },
        GCamMapping(Regex("pref_camera_grid_lines_mode"), "gridStyle", MappingQuality.APPROXIMATE, "Grid on/off; exact style unknown") { v ->
            v.toIntOrNull()?.let { ConfigValue.EnumV(if (it == 0) "NONE" else "THIRDS") }
        },
        GCamMapping(Regex("pref_exposure_option_available_key"), "evCompensation", MappingQuality.APPROXIMATE, "Exposure compensation (EV)") { v ->
            v.trim().removePrefix("+").toFloatOrNull()?.takeIf { it in -3f..3f }?.let { ConfigValue.FloatV(it) }
        }
    )

    /** Parses a SharedPreferences <map> document. DTDs/entities are rejected outright. */
    fun parseXml(text: String): Map<String, String> {
        if (text.length > ConfigFormat.MAX_BYTES) throw ConfigFormatException("File too large")
        val lower = text.lowercase()
        if ("<!doctype" in lower || "<!entity" in lower) throw ConfigFormatException("XML with DTD is not accepted")
        if ("<map" !in lower) throw ConfigFormatException("Not a GCam config file")
        val out = linkedMapOf<String, String>()
        val entry = Regex(
            "<(string|int|long|float|boolean)\\s+name=\"([^\"]+)\"(?:\\s+value=\"([^\"]*)\")?\\s*(?:/>|>([^<]*)</\\1>)"
        )
        for (m in entry.findAll(text)) {
            val name = m.groupValues[2]
            val value = m.groupValues[3].ifEmpty { m.groupValues[4] }
            if (name.length <= 200 && value.length <= 500) out[name] = unescape(value)
        }
        if (out.isEmpty()) throw ConfigFormatException("No settings found in file")
        return out
    }

    private fun unescape(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&amp;", "&")

    fun convert(entries: Map<String, String>): GCamImportResult {
        val values = linkedMapOf<String, ConfigValue>()
        val quality = linkedMapOf<String, MappingQuality>()
        val notes = linkedMapOf<String, String>()
        val ignored = mutableListOf<String>()
        // Prefer main-lens/profile-0 values when several lenses repeat a key.
        val sorted = entries.entries.sortedBy { (k, _) ->
            when {
                k.endsWith("_p0_0") || k.endsWith("_0") -> 0
                "_front" in k || "_wide" in k || "_tele" in k -> 2
                else -> 1
            }
        }
        for ((key, raw) in sorted) {
            val mapping = mappings.firstOrNull { it.gcamKeyPattern.matches(key) }
            val converted = mapping?.convert?.invoke(raw)
            val entry = mapping?.let { ConfigRegistry.find(it.targetKey) }
            if (mapping == null || converted == null || entry == null || entry.validate(converted) != null) {
                ignored += key
            } else if (mapping.targetKey !in values) {
                values[mapping.targetKey] = converted
                quality[mapping.targetKey] = mapping.quality
                notes[mapping.targetKey] = mapping.noteKey
            }
        }
        return GCamImportResult(values, quality, notes, ignored.distinct().sorted())
    }
}

package it.frafol.camera.config

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader

enum class MappingQuality { EXACT, APPROXIMATE }

enum class ImportSourceDevice { SAME_DEVICE, DIFFERENT_DEVICE, UNKNOWN_DEVICE }

enum class GCamIssueKind {
    UNKNOWN_KEY,
    RECOGNIZED_UNSUPPORTED,
    INVALID_VALUE,
    HARDWARE_INCOMPATIBLE,
    UNSUPPORTED_ELEMENT,
    DUPLICATE_KEY,
    AMBIGUOUS_KEY
}

data class GCamImportIssue(
    val key: String,
    val kind: GCamIssueKind,
    val reasonKey: String,
    val originalValue: String? = null
)

data class GCamConvertedSetting(
    val sourceKey: String,
    val targetKey: String,
    val originalValue: String,
    val convertedValue: ConfigValue,
    val quality: MappingQuality,
    val reasonKey: String,
    val warningKey: String? = null,
    val hardwareChecked: Boolean = false,
    val hardwareCompatible: Boolean = true,
    val hardwareReasonKey: String? = null
)

data class GCamParsedDocument(
    val entries: Map<String, String>,
    val issues: List<GCamImportIssue> = emptyList(),
    val ambiguousKeys: Set<String> = emptySet()
)

data class GCamImportResult(
    val converted: List<GCamConvertedSetting>,
    val issues: List<GCamImportIssue>,
    val sourceDevice: ImportSourceDevice = ImportSourceDevice.UNKNOWN_DEVICE
) {
    val values: Map<String, ConfigValue> get() = converted.associate { it.targetKey to it.convertedValue }
    val quality: Map<String, MappingQuality> get() = converted.associate { it.targetKey to it.quality }
    val notes: Map<String, String> get() = converted.associate { it.targetKey to it.reasonKey }
    val warnings: Map<String, String> get() =
        converted.mapNotNull { c -> c.warningKey?.let { c.targetKey to it } }.toMap()
    val ignoredKeys: List<String> get() = issues.map { it.key }.distinct().sorted()
    val exactCount: Int get() = converted.count { it.quality == MappingQuality.EXACT }
    val approximateCount: Int get() = converted.count { it.quality == MappingQuality.APPROXIMATE }
    val unsupportedCount: Int get() = issues.count {
        it.kind == GCamIssueKind.RECOGNIZED_UNSUPPORTED || it.kind == GCamIssueKind.UNKNOWN_KEY ||
            it.kind == GCamIssueKind.UNSUPPORTED_ELEMENT
    }
    val invalidCount: Int get() = issues.count {
        it.kind == GCamIssueKind.INVALID_VALUE || it.kind == GCamIssueKind.AMBIGUOUS_KEY
    }
}

/** One semantically verified GCam key mapping. Null means the value is invalid for that mapping. */
class GCamMapping(
    val gcamKeyPattern: Regex,
    val targetKey: String,
    val quality: MappingQuality,
    val noteKey: String,
    val warningKey: String? = null,
    val convert: (String) -> ConfigValue?
)

/**
 * GCam XML (SharedPreferences <map>) import.
 *
 * Conversion is deliberately conservative: a key is mapped only when its
 * meaning, value type and scale are known and the destination is a real
 * registry setting. Similar names are not treated as equivalents. In
 * particular HDR+ is not Ultra HDR, Audio Zoom / IMAX audio is not the
 * microphone switch, an exposure-option availability flag is not EV, and
 * AGC profile/lens indices are not guessed as main-lens Photo tuning.
 * Proprietary patch indices, hex ARM patches, OFF sentinels, libraries,
 * LUTs and external paths are reported, never loaded or applied.
 */
object GCamImport {
    const val MAX_ELEMENTS = 5_000
    const val MAX_KEY_LENGTH = 200
    const val MAX_VALUE_LENGTH = 4_096

    private fun bool01(v: String): ConfigValue? = when (v.trim().lowercase()) {
        "1", "true" -> ConfigValue.Bool(true)
        "0", "false" -> ConfigValue.Bool(false)
        else -> null
    }

    val mappings: List<GCamMapping> = listOf(
        GCamMapping(
            Regex("pref_qjpg_key|pref_quality_jpg_key"), "jpegQuality", MappingQuality.EXACT,
            "JPEG quality (%)"
        ) { v -> v.trim().toIntOrNull()?.takeIf { it in 70..100 }?.let { ConfigValue.IntV(it) } },
        GCamMapping(
            Regex("pref_video_resolution"), "lastVideoRes", MappingQuality.EXACT,
            "Video resolution"
        ) { v ->
            when (v.trim()) {
                "RES_2160P" -> ConfigValue.EnumV("UHD_4K")
                "RES_1080P" -> ConfigValue.EnumV("FHD_1080")
                "RES_720P" -> ConfigValue.EnumV("HD_720")
                else -> null
            }
        },
        GCamMapping(
            Regex("pref_video_fps_(p2018|cm|4k)_key"), "lastFps", MappingQuality.EXACT,
            "Video frame rate"
        ) { v ->
            when (v.trim()) {
                "FPS_60" -> ConfigValue.EnumV("FPS_60")
                "FPS_30" -> ConfigValue.EnumV("FPS_30")
                "FPS_AUTO" -> ConfigValue.EnumV("AUTO")
                else -> null
            }
        },
        GCamMapping(
            Regex("pref_video_aspect_ratio"), "videoAspectRatio", MappingQuality.EXACT,
            "Video aspect ratio"
        ) { v ->
            when (v.trim()) {
                "SIXTEEN_BY_NINE" -> ConfigValue.EnumV("RATIO_16_9")
                "FOUR_BY_THREE" -> ConfigValue.EnumV("RATIO_4_3")
                else -> null
            }
        },
        GCamMapping(
            Regex("pref_camera_picturesize_back_key"), "photoAspectRatio", MappingQuality.APPROXIMATE,
            "Derived from picture size",
            "Picture size does not prove the selected aspect-ratio setting."
        ) { v ->
            val m = Regex("(\\d+)x(\\d+)").matchEntire(v.trim()) ?: return@GCamMapping null
            val w = m.groupValues[1].toDoubleOrNull() ?: return@GCamMapping null
            val h = m.groupValues[2].toDoubleOrNull() ?: return@GCamMapping null
            if (w <= 0.0 || h <= 0.0) null else {
                val r = maxOf(w, h) / minOf(w, h)
                when {
                    kotlin.math.abs(r - 16.0 / 9.0) < 0.06 -> ConfigValue.EnumV("RATIO_16_9")
                    kotlin.math.abs(r - 4.0 / 3.0) < 0.06 -> ConfigValue.EnumV("RATIO_4_3")
                    else -> null
                }
            }
        },
        GCamMapping(
            Regex("pref_video_stabilization_key"), "videoStabilization", MappingQuality.APPROXIMATE,
            "Video stabilization on/off",
            "GCam stabilization does not identify optical versus electronic stabilization here."
        ) { v ->
            when (v.trim().lowercase()) {
                "1", "true" -> ConfigValue.EnumV("AUTO")
                "0", "false" -> ConfigValue.EnumV("OFF")
                else -> null
            }
        },
        GCamMapping(
            Regex("pref_camera_raw_output_key"), "rawJpeg", MappingQuality.APPROXIMATE,
            "RAW output alongside JPEG",
            "GCam RAW output and this app's RAW + JPEG capture are not identical pipelines."
        ) { bool01(it) },
        GCamMapping(
            Regex("pref_camera_sounds_key"), "shutterSound", MappingQuality.APPROXIMATE,
            "Camera sounds",
            "GCam camera sounds can include sounds other than the shutter."
        ) { bool01(it) },
        GCamMapping(
            Regex("pref_volume_key_action"), "volumeKeyAction", MappingQuality.EXACT,
            "Volume key action"
        ) { v ->
            when (v.trim().lowercase()) {
                "shutter" -> ConfigValue.EnumV("SHUTTER")
                "zoom" -> ConfigValue.EnumV("ZOOM")
                else -> null
            }
        },
        GCamMapping(
            Regex("pref_camera_grid_lines_mode"), "gridStyle", MappingQuality.APPROXIMATE,
            "Grid on/off; exact style unknown",
            "Only off and the first grid mode are converted; other grid styles are not guessed."
        ) { v ->
            when (v.trim()) {
                "0" -> ConfigValue.EnumV("NONE")
                "1" -> ConfigValue.EnumV("THIRDS")
                else -> null
            }
        },
        // Legacy lib-patcher saturation has a documented integer scale in
        // existing fixtures (steps of 125, 1000 = neutral). It has no
        // profile/lens suffix, so it is kept approximate and explicitly
        // warned as main-lens Photo rather than presented as exact.
        GCamMapping(
            Regex("lib_saturation2?_key"), "tuning.MAIN.PHOTO.saturation", MappingQuality.APPROXIMATE,
            "Image tuning saturation, main lens photo (legacy integer, /1000)",
            "Legacy saturation has no lens or mode index; main-lens Photo is an approximation."
        ) { v ->
            v.trim().toIntOrNull()?.takeIf { it in 375..2000 && it % 125 == 0 }
                ?.let { ConfigValue.FloatV(it / 1000f - 1f) }
        }
    )

    private data class UnsupportedRule(val pattern: Regex, val reasonKey: String)

    private val unsupportedRules = listOf(
        UnsupportedRule(
            Regex("pref_camera_hdr_plus_key|pref_e_hdrplus_key|pref_camera_hdrplus_.*"),
            "HDR+ computational capture has no verified equivalent here and is not Ultra HDR."
        ),
        UnsupportedRule(
            Regex("pref_audio_zoom_key|camera\\.audio_zoom|cam_config\\.enable_audio_zoom"),
            "Audio Zoom is not the microphone recording switch."
        ),
        UnsupportedRule(
            Regex("pref_imax_audio_enabled_key|camera\\.enable_imax.*"),
            "IMAX audio does not prove that microphone recording is enabled or disabled."
        ),
        UnsupportedRule(
            Regex("pref_exposure_option_available_key|.*_option_available_key"),
            "This is an option-availability flag, not a verified setting value."
        ),
        UnsupportedRule(
            Regex("lib_(saturation2?|sharpness\\d?|contrast(_\\d)?|denoise|luma_[ab]|chroma_[ab])_key_p\\d+_\\d+"),
            "AGC profile and lens indices cannot be identified reliably from this file."
        ),
        UnsupportedRule(
            Regex("lib_(sharpness\\d?|contrast(_\\d)?|denoise|luma_[ab]|chroma_[ab])_key(_.*)?"),
            "This lib-patcher value has no verified scale and lens/mode destination here."
        ),
        UnsupportedRule(
            Regex("pref_lib_.*|ptchr_.*|lib_.*"),
            "Proprietary lib-patcher indices and patch values are not photographic settings here."
        ),
        UnsupportedRule(
            Regex(".*(timer|autotimer).*"),
            "No verified persisted GCam timer value is available in this format."
        ),
        UnsupportedRule(
            Regex(".*(awb|cct|white_?balance|warmth).*"),
            "No verified white-balance or colour-temperature scale is available for this key."
        ),
        UnsupportedRule(
            Regex(".*distortion.*"),
            "No verified distortion-correction value is available for this key."
        )
    )

    private fun unsupportedReason(key: String, raw: String): String? {
        val value = raw.trim()
        if (value.equals("OFF", ignoreCase = true) &&
            (key.startsWith("lib_") || key.startsWith("ptchr_") || key.startsWith("pref_lib_"))
        ) return "Proprietary OFF patch sentinels are not photographic settings here."
        if (value.contains(".so", ignoreCase = true) || value.contains(".lut", ignoreCase = true) ||
            value.contains(".cube", ignoreCase = true) || value.startsWith("/") ||
            value.contains("://")
        ) return "Referenced libraries, LUTs and external files are never loaded."
        return unsupportedRules.firstOrNull { it.pattern.matches(key) }?.reasonKey
    }

    /**
     * Structural SharedPreferences XML parser. DTDs are rejected before
     * parsing, external entities are never resolved, and malformed or
     * incomplete documents fail instead of yielding a partial import.
     */
    fun parseDocument(text: String): GCamParsedDocument {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > ConfigFormat.MAX_BYTES) throw ConfigFormatException("File too large")
        val lower = text.lowercase()
        if ("<!doctype" in lower || "<!entity" in lower) {
            throw ConfigFormatException("XML with DTD is not accepted")
        }
        val clean = text.removePrefix("\uFEFF")
        val parser = try {
            val factory = XmlPullParserFactory.newInstance()
            factory.isNamespaceAware = false
            runCatching {
                factory.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            }
            factory.newPullParser()
        } catch (e: Exception) {
            throw ConfigFormatException("Invalid config file")
        }

        val entries = linkedMapOf<String, String>()
        val issues = mutableListOf<GCamImportIssue>()
        val ambiguous = linkedSetOf<String>()
        var elementCount = 0
        var sawRoot = false
        var finishedRoot = false

        fun addEntry(key: String, value: String) {
            if (key.isBlank() || key.length > MAX_KEY_LENGTH) {
                issues += GCamImportIssue(
                    key.take(MAX_KEY_LENGTH), GCamIssueKind.INVALID_VALUE,
                    "Setting key is empty or too long.", value.take(120)
                )
                return
            }
            if (value.length > MAX_VALUE_LENGTH) {
                issues += GCamImportIssue(
                    key, GCamIssueKind.INVALID_VALUE,
                    "Setting value is too long.", value.take(120)
                )
                return
            }
            val previous = entries[key]
            if (previous == null) {
                entries[key] = value
            } else {
                val differs = previous != value
                if (differs) ambiguous += key
                issues += GCamImportIssue(
                    key,
                    if (differs) GCamIssueKind.AMBIGUOUS_KEY else GCamIssueKind.DUPLICATE_KEY,
                    if (differs) {
                        "Duplicate key has different values, so neither value is imported."
                    } else {
                        "Duplicate key has the same value; it is imported once."
                    },
                    value
                )
            }
        }

        fun skipSubtree() {
            var depth = 1
            while (depth > 0) {
                when (parser.next()) {
                    XmlPullParser.START_TAG -> depth++
                    XmlPullParser.END_TAG -> depth--
                    XmlPullParser.END_DOCUMENT ->
                        throw ConfigFormatException("Invalid config file")
                }
            }
        }

        try {
            parser.setInput(StringReader(clean))
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        elementCount++
                        if (elementCount > MAX_ELEMENTS) {
                            throw ConfigFormatException("Too many settings in file")
                        }
                        val tag = parser.name ?: throw ConfigFormatException("Invalid config file")
                        if (!sawRoot) {
                            if (tag != "map") throw ConfigFormatException("Not a GCam config file")
                            sawRoot = true
                            event = parser.next()
                            continue
                        }
                        if (finishedRoot) throw ConfigFormatException("Invalid config file")

                        val attrs = linkedMapOf<String, String>()
                        for (i in 0 until parser.attributeCount) {
                            val name = parser.getAttributeName(i)
                                ?: throw ConfigFormatException("Invalid config file")
                            val value = parser.getAttributeValue(i) ?: ""
                            if (attrs.put(name, value) != null) {
                                throw ConfigFormatException("Invalid config file")
                            }
                        }
                        val key = attrs["name"].orEmpty()
                        val supported = tag in setOf("string", "int", "long", "float", "boolean")
                        if (!supported) {
                            issues += GCamImportIssue(
                                key.ifBlank { tag }, GCamIssueKind.UNSUPPORTED_ELEMENT,
                                "Unsupported XML element.", tag
                            )
                            skipSubtree()
                            event = parser.next()
                            continue
                        }
                        val extraAttrs = attrs.keys - setOf("name", "value")
                        if (key.isBlank() || extraAttrs.isNotEmpty()) {
                            issues += GCamImportIssue(
                                key.ifBlank { tag }, GCamIssueKind.INVALID_VALUE,
                                "Setting element has missing or unsupported attributes.", tag
                            )
                            skipSubtree()
                            event = parser.next()
                            continue
                        }

                        if (tag == "string") {
                            if ("value" in attrs) {
                                issues += GCamImportIssue(
                                    key, GCamIssueKind.INVALID_VALUE,
                                    "String setting must not also have a value attribute.",
                                    attrs["value"]
                                )
                                skipSubtree()
                                event = parser.next()
                                continue
                            }
                            val value = StringBuilder()
                            var validString = true
                            var inner = parser.next()
                            while (inner != XmlPullParser.END_TAG) {
                                when (inner) {
                                    XmlPullParser.TEXT, XmlPullParser.CDSECT ->
                                        value.append(parser.text.orEmpty())
                                    XmlPullParser.START_TAG -> {
                                        validString = false
                                        issues += GCamImportIssue(
                                            key, GCamIssueKind.INVALID_VALUE,
                                            "String setting contains a nested element.",
                                            parser.name
                                        )
                                        skipSubtree()
                                    }
                                    XmlPullParser.END_DOCUMENT ->
                                        throw ConfigFormatException("Invalid config file")
                                }
                                inner = parser.next()
                            }
                            if (validString) addEntry(key, value.toString())
                        } else {
                            val raw = attrs["value"]
                            if (raw == null) {
                                issues += GCamImportIssue(
                                    key, GCamIssueKind.INVALID_VALUE,
                                    "Typed setting is missing its value attribute.", tag
                                )
                                skipSubtree()
                                event = parser.next()
                                continue
                            }
                            val valid = when (tag) {
                                "int" -> raw.toIntOrNull() != null
                                "long" -> raw.toLongOrNull() != null
                                "float" -> raw.toFloatOrNull()?.isFinite() == true
                                "boolean" -> raw == "true" || raw == "false"
                                else -> false
                            }
                            var validTyped = valid
                            if (!valid) {
                                issues += GCamImportIssue(
                                    key, GCamIssueKind.INVALID_VALUE,
                                    "Typed setting value does not match its XML type.", raw
                                )
                            }
                            // Typed SharedPreferences elements are normally
                            // empty. Consume through their end tag and
                            // reject nested markup/text instead of guessing.
                            var inner = parser.next()
                            while (inner != XmlPullParser.END_TAG) {
                                if (inner == XmlPullParser.START_TAG) {
                                    validTyped = false
                                    issues += GCamImportIssue(
                                        key, GCamIssueKind.INVALID_VALUE,
                                        "Typed setting contains a nested element.", parser.name
                                    )
                                    skipSubtree()
                                } else if ((inner == XmlPullParser.TEXT || inner == XmlPullParser.CDSECT) &&
                                    parser.text.orEmpty().isNotBlank()
                                ) {
                                    validTyped = false
                                    issues += GCamImportIssue(
                                        key, GCamIssueKind.INVALID_VALUE,
                                        "Typed setting contains unexpected text.",
                                        parser.text?.take(120)
                                    )
                                } else if (inner == XmlPullParser.END_DOCUMENT) {
                                    throw ConfigFormatException("Invalid config file")
                                }
                                inner = parser.next()
                            }
                            if (validTyped) addEntry(key, raw)
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "map" && sawRoot) finishedRoot = true
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                        if (parser.text.orEmpty().isNotBlank()) {
                            throw ConfigFormatException("Invalid config file")
                        }
                    }
                    XmlPullParser.DOCDECL -> throw ConfigFormatException("XML with DTD is not accepted")
                }
                event = parser.next()
            }
        } catch (e: ConfigFormatException) {
            throw e
        } catch (e: Exception) {
            throw ConfigFormatException("Invalid config file")
        }
        if (!sawRoot || !finishedRoot) throw ConfigFormatException("Not a GCam config file")
        return GCamParsedDocument(entries, issues, ambiguous)
    }

    /** Compatibility helper: first value wins for duplicates. */
    fun parseXml(text: String): Map<String, String> = parseDocument(text).entries

    fun convert(entries: Map<String, String>): GCamImportResult =
        convert(GCamParsedDocument(entries), null)

    fun convert(document: GCamParsedDocument, targets: ConfigTargets?): GCamImportResult {
        val converted = mutableListOf<GCamConvertedSetting>()
        val issues = document.issues.toMutableList()
        val claimedTargets = mutableMapOf<String, String>()

        for ((key, raw) in document.entries) {
            if (key in document.ambiguousKeys) continue
            val mapping = mappings.firstOrNull { it.gcamKeyPattern.matches(key) }
            if (mapping == null) {
                val unsupported = unsupportedReason(key, raw)
                issues += GCamImportIssue(
                    key,
                    if (unsupported != null) {
                        GCamIssueKind.RECOGNIZED_UNSUPPORTED
                    } else {
                        GCamIssueKind.UNKNOWN_KEY
                    },
                    unsupported ?: "Unknown GCam key; no verified mapping is available.",
                    raw.take(120)
                )
                continue
            }
            val value = mapping.convert(raw)
            val entry = ConfigRegistry.find(mapping.targetKey)
            if (value == null || entry == null || entry.validate(value) != null) {
                issues += GCamImportIssue(
                    key, GCamIssueKind.INVALID_VALUE,
                    entry?.validate(value ?: entry.defaultValue)
                        ?: "Value cannot be converted safely for this setting.",
                    raw.take(120)
                )
                continue
            }
            val previousSource = claimedTargets[mapping.targetKey]
            if (previousSource != null) {
                issues += GCamImportIssue(
                    key, GCamIssueKind.AMBIGUOUS_KEY,
                    "Another GCam key already supplies this setting; this value is not imported.",
                    raw.take(120)
                )
                continue
            }
            claimedTargets[mapping.targetKey] = key
            val hardwareReason = targets?.let { entry.unsupportedReason(it, value) }
            if (hardwareReason != null) {
                issues += GCamImportIssue(
                    key, GCamIssueKind.HARDWARE_INCOMPATIBLE, hardwareReason, raw.take(120)
                )
            }
            converted += GCamConvertedSetting(
                sourceKey = key,
                targetKey = mapping.targetKey,
                originalValue = raw,
                convertedValue = value,
                quality = mapping.quality,
                reasonKey = mapping.noteKey,
                warningKey = mapping.warningKey,
                hardwareChecked = targets != null,
                hardwareCompatible = hardwareReason == null,
                hardwareReasonKey = hardwareReason
            )
        }
        return GCamImportResult(
            converted = converted.sortedBy { it.targetKey },
            issues = issues.sortedWith(compareBy<GCamImportIssue> { it.key }.thenBy { it.kind.name }),
            sourceDevice = ImportSourceDevice.UNKNOWN_DEVICE
        )
    }
}

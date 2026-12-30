package it.frafol.camera

import it.frafol.camera.config.*
import org.junit.Assert.*
import org.junit.Test

class ConfigSystemTest {
    private fun doc(values: Map<String, ConfigValue>) = ConfigFormat.serialize(
        "Test", "Author", "Desc", "1.6.0", "2026-12-26T00:00:00Z", "Phone X", "profile_x", values
    )

    @Test fun roundTripPreservesValuesAndEnumsByName() {
        val values = mapOf(
            "jpegQuality" to ConfigValue.IntV(95),
            "gridStyle" to ConfigValue.EnumV("THIRDS"),
            "saturation" to ConfigValue.FloatV(0.25f),
            "ultraHdr" to ConfigValue.Bool(true),
            "exposureNs" to ConfigValue.LongV(20_000_000L)
        )
        val text = doc(values)
        assertTrue(text.contains("\"THIRDS\""))
        val parsed = ConfigFormat.parse(text)
        assertEquals(values, parsed.values)
        assertEquals("profile_x", parsed.deviceProfileId)
        assertTrue(parsed.ignoredKeys.isEmpty())
    }

    @Test fun horizonDualAndTimerRoundTrip() {
        val values = mapOf(
            "timerSeconds" to ConfigValue.IntV(5),
            "horizonMaxRoll" to ConfigValue.EnumV("DEG_20"),
            "dualPipCorner" to ConfigValue.EnumV("BOTTOM_LEFT"),
            "dualPipSize" to ConfigValue.EnumV("LARGE"),
            "dualMainFront" to ConfigValue.Bool(true)
        )
        val parsed = ConfigFormat.parse(doc(values))
        assertEquals(values, parsed.values)
        assertTrue(parsed.ignoredKeys.isEmpty())
        // Registry defaults for the new entries are valid.
        for (key in values.keys) {
            val entry = ConfigRegistry.find(key)
            assertTrue(key, entry != null)
            assertNull(key, entry!!.validate(entry.defaultValue))
        }
    }

    @Test fun partialExportContainsOnlySelected() {
        val parsed = ConfigFormat.parse(doc(mapOf("jpegQuality" to ConfigValue.IntV(90))))
        assertEquals(setOf("jpegQuality"), parsed.values.keys)
    }

    @Test fun unknownAndOutOfRangeKeysAreIgnored() {
        val text = """{"schemaVersion":1,"name":"x","settings":{"photo":{"jpegQuality":500,"nope":1,"gridStyle":"BOGUS"}}}"""
        val parsed = ConfigFormat.parse(text)
        assertTrue(parsed.values.isEmpty())
        assertEquals(setOf("jpegQuality", "nope", "gridStyle"), parsed.ignoredKeys.toSet())
    }

    @Test(expected = ConfigFormatException::class)
    fun oversizedFileRejected() { ConfigFormat.parse(" ".repeat(ConfigFormat.MAX_BYTES + 1)) }

    @Test(expected = ConfigFormatException::class)
    fun newerSchemaRejected() { ConfigFormat.parse("""{"schemaVersion":99,"settings":{}}""") }

    @Test(expected = ConfigFormatException::class)
    fun invalidJsonRejected() { ConfigFormat.parse("{not json") }

    @Test fun registryHasNoSensitiveKeys() {
        val banned = listOf("port", "url", "token", "address", "path", "log", "update", "setup", "language")
        // "log" here means diagnostic logs. These two keys are the LOG video
        // profile (preview LUT / exposure lock), not log data, so they are
        // allowlisted by exact name; any other log* key still fails.
        val logProfileKeys = setOf("logPreviewLut", "logLockExposureIsoWb")
        for (e in ConfigRegistry.entries) {
            if (e.key in logProfileKeys) continue
            assertFalse(e.key, banned.any { e.key.lowercase() == it || e.key.lowercase().startsWith(it) && it != "port" })
        }
        assertEquals(ConfigRegistry.entries.size, ConfigRegistry.entries.map { it.key }.distinct().size)
        for (e in ConfigRegistry.entries) assertNull(e.key, e.validate(e.defaultValue))
    }

    @Test fun gcamAgcFixtureMapsVerifiedKeys() {
        val xml = """<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map>
            <string name="pref_qjpg_key">97</string>
            <string name="pref_camera_hdr_plus_key">on</string>
            <string name="pref_video_resolution">RES_2160P</string>
            <float name="lib_saturation_key_p0_0" value="1.25" />
            <float name="lib_contrast_2_key_p0_0" value="0.46" />
            <int name="pref_lib_saturation_key" value="3011" />
            <string name="lib_sharpness_key">08FEE7D2</string>
            </map>"""
        val result = GCamImport.convert(GCamImport.parseXml(xml))
        assertEquals(ConfigValue.IntV(97), result.values["jpegQuality"])
        assertFalse("ultraHdr" in result.values)
        assertEquals(ConfigValue.EnumV("UHD_4K"), result.values["lastVideoRes"])
        assertFalse("tuning.MAIN.PHOTO.saturation" in result.values)
        assertFalse("tuning.MAIN.PHOTO.contrast" in result.values)
        assertTrue(result.issues.any {
            it.key == "pref_camera_hdr_plus_key" && it.kind == GCamIssueKind.RECOGNIZED_UNSUPPORTED
        })
        assertTrue(result.issues.any {
            it.key == "lib_saturation_key_p0_0" && it.kind == GCamIssueKind.RECOGNIZED_UNSUPPORTED
        })
        assertTrue("pref_lib_saturation_key" in result.ignoredKeys)
        assertTrue("lib_sharpness_key" in result.ignoredKeys)
    }

    @Test fun gcamBsgLmcFixtureIgnoresPatchIndices() {
        val xml = """<map>
            <string name="pref_camera_picturesize_back_key">4608x3456</string>
            <string name="pref_video_fps_4k_key">FPS_30</string>
            <int name="lib_saturation_key" value="1250" />
            <string name="ptchr_saturation_key">OFF</string>
            <string name="pref_some_lib_path">/data/local/tmp/libfoo.so</string>
            </map>"""
        val result = GCamImport.convert(GCamImport.parseXml(xml))
        assertEquals(ConfigValue.EnumV("RATIO_4_3"), result.values["photoAspectRatio"])
        assertEquals(ConfigValue.EnumV("FPS_30"), result.values["lastFps"])
        assertEquals(0.25f, (result.values["tuning.MAIN.PHOTO.saturation"] as ConfigValue.FloatV).value, 0.001f)
        assertEquals(MappingQuality.APPROXIMATE, result.quality["tuning.MAIN.PHOTO.saturation"])
        assertTrue("ptchr_saturation_key" in result.ignoredKeys)
        assertTrue("pref_some_lib_path" in result.ignoredKeys)
    }

    @Test(expected = ConfigFormatException::class)
    fun gcamDtdRejected() {
        GCamImport.parseXml("""<!DOCTYPE map [<!ENTITY x "y">]><map></map>""")
    }
}

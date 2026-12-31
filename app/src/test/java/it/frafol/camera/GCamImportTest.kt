package it.frafol.camera

import it.frafol.camera.config.*
import org.junit.Assert.*
import org.junit.Test

class GCamImportTest {
    private fun convert(xml: String) = GCamImport.convert(GCamImport.parseDocument(xml), null)

    @Test fun parserHandlesDeclarationBomAttributesCdataEntitiesAndComments() {
        val xml = "\uFEFF<?xml version='1.0' encoding='utf-8' standalone='yes'?>\n" +
            "<!-- <string name=\"pref_qjpg_key\">70</string> -->\n<map>\n" +
            "<string name='pref_qjpg_key'>97</string>\n" +
            "<int value='3' name='timer_like'/>\n" +
            "<long name='long_value' value='42'/>\n" +
            "<float name='float_value' value='1.5'/>\n" +
            "<boolean name='bool_value' value='true'/>\n" +
            "<string name='cdata'><![CDATA[line one\nline <two>]]></string>\n" +
            "<string name='entity'>A &#x26; B &#38; C</string>\n</map>"
        val doc = GCamImport.parseDocument(xml)
        assertEquals("97", doc.entries["pref_qjpg_key"])
        assertEquals("3", doc.entries["timer_like"])
        assertEquals("42", doc.entries["long_value"])
        assertEquals("1.5", doc.entries["float_value"])
        assertEquals("true", doc.entries["bool_value"])
        assertEquals("line one\nline <two>", doc.entries["cdata"])
        assertEquals("A & B & C", doc.entries["entity"])
    }

    @Test fun parserReportsUnsupportedElementsAndDuplicates() {
        val doc = GCamImport.parseDocument(
            """<map>
                <set name="some_set"><string>one</string></set>
                <string name="pref_qjpg_key">90</string>
                <string name="pref_qjpg_key">95</string>
                <string name="pref_video_resolution">RES_1080P</string>
                <string name="pref_video_resolution">RES_1080P</string>
            </map>"""
        )
        assertTrue(doc.issues.any { it.kind == GCamIssueKind.UNSUPPORTED_ELEMENT && it.key == "some_set" })
        assertTrue("pref_qjpg_key" in doc.ambiguousKeys)
        val result = GCamImport.convert(doc, null)
        assertFalse("jpegQuality" in result.values)
        assertEquals(ConfigValue.EnumV("FHD_1080"), result.values["lastVideoRes"])
    }

    @Test(expected = ConfigFormatException::class)
    fun parserRejectsWrongRoot() { GCamImport.parseDocument("<settings></settings>") }

    @Test(expected = ConfigFormatException::class)
    fun parserRejectsMalformedXml() { GCamImport.parseDocument("<map><string name=\"x\">oops</map>") }

    @Test(expected = ConfigFormatException::class)
    fun parserRejectsExternalEntityDtd() {
        GCamImport.parseDocument(
            """<!DOCTYPE map [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><map><string name="x">&xxe;</string></map>"""
        )
    }

    @Test(expected = ConfigFormatException::class)
    fun parserRejectsOversizedDocument() {
        GCamImport.parseDocument("<map><!--" + "x".repeat(ConfigFormat.MAX_BYTES) + "--></map>")
    }

    @Test(expected = ConfigFormatException::class)
    fun parserRejectsTooManyElements() {
        val body = (0..GCamImport.MAX_ELEMENTS).joinToString("") {
            "<int name=\"k$it\" value=\"1\"/>"
        }
        GCamImport.parseDocument("<map>$body</map>")
    }

    @Test fun parserRejectsTypedValueMismatchWithoutLosingReport() {
        val result = convert(
            """<map><boolean name="pref_camera_sounds_key" value="yes"/>
            <float name="bad_float" value="NaN"/></map>"""
        )
        assertTrue(result.values.isEmpty())
        assertEquals(2, result.invalidCount)
    }

    @Test fun falseSemanticMappingsAreUnsupported() {
        val result = convert(
            """<map>
            <string name="pref_camera_hdr_plus_key">on</string>
            <string name="pref_audio_zoom_key">1</string>
            <string name="pref_imax_audio_enabled_key">1</string>
            <string name="pref_exposure_option_available_key">1</string>
            </map>"""
        )
        assertTrue(result.values.isEmpty())
        assertEquals(4, result.unsupportedCount)
        assertTrue(result.issues.all { it.kind == GCamIssueKind.RECOGNIZED_UNSUPPORTED })
    }

    @Test fun agcIndexedTuningIsNotGuessedAsMainPhoto() {
        val result = convert(
            """<map>
            <float name="lib_saturation_key_p0_0" value="1.25"/>
            <float name="lib_sharpness_key_p1_2" value="1.2"/>
            <float name="lib_contrast_2_key_p0_0" value="0.46"/>
            <float name="lib_denoise_key_p0_0" value="1.2"/>
            <float name="lib_luma_a_key_p0_0" value="1.2"/>
            <float name="lib_chroma_b_key_p0_0" value="1.2"/>
            </map>"""
        )
        assertTrue(result.values.isEmpty())
        assertEquals(6, result.unsupportedCount)
    }

    @Test fun exactAndApproximateMappingsKeepMetadata() {
        val result = convert(
            """<map>
            <string name="pref_qjpg_key">97</string>
            <string name="pref_video_fps_4k_key">FPS_AUTO</string>
            <string name="pref_volume_key_action">zoom</string>
            <string name="pref_camera_grid_lines_mode">1</string>
            <int name="lib_saturation_key" value="1250"/>
            </map>"""
        )
        assertEquals(MappingQuality.EXACT, result.quality["jpegQuality"])
        assertEquals(ConfigValue.EnumV("AUTO"), result.values["lastFps"])
        assertEquals(ConfigValue.EnumV("ZOOM"), result.values["volumeKeyAction"])
        assertEquals(MappingQuality.APPROXIMATE, result.quality["gridStyle"])
        assertEquals(0.25f, (result.values["tuning.MAIN.PHOTO.saturation"] as ConfigValue.FloatV).value, 0.001f)
        assertTrue(result.converted.all { ConfigRegistry.find(it.targetKey) != null })
        assertTrue(result.converted.first { it.targetKey == "gridStyle" }.warningKey != null)
    }

    @Test fun invalidValuesAreNotClampedOrGuessed() {
        val result = convert(
            """<map>
            <string name="pref_qjpg_key">101</string>
            <string name="pref_camera_grid_lines_mode">3</string>
            <int name="lib_saturation_key" value="2600"/>
            <string name="pref_camera_sounds_key">maybe</string>
            </map>"""
        )
        assertTrue(result.values.isEmpty())
        assertEquals(4, result.invalidCount)
    }

    @Test fun proprietaryPatchValuesAreUnsupported() {
        val result = convert(
            """<map>
            <int name="pref_lib_saturation_key" value="3011"/>
            <string name="lib_sharpness_key">08FEE7D2</string>
            <string name="ptchr_saturation_key">OFF</string>
            <string name="pref_some_lib_path">/data/local/tmp/libfoo.so</string>
            </map>"""
        )
        assertTrue(result.values.isEmpty())
        assertEquals(4, result.unsupportedCount)
    }

    @Test fun zeroImportableSettingsStillReturnsFullReport() {
        val result = convert("<map><string name=\"unknown_key\">1</string></map>")
        assertTrue(result.values.isEmpty())
        assertEquals(1, result.issues.size)
        assertEquals(ImportSourceDevice.UNKNOWN_DEVICE, result.sourceDevice)
    }

    @Test fun checklistPreselectionHonoursPreferencesAndHardware() {
        val values = mapOf(
            "jpegQuality" to ConfigValue.IntV(97),
            "gridStyle" to ConfigValue.EnumV("THIRDS"),
            "noiseReduction" to ConfigValue.EnumV("FAST"),
            "lastVideoRes" to ConfigValue.EnumV("UHD_4K")
        )
        val quality = mapOf(
            "jpegQuality" to MappingQuality.EXACT,
            "gridStyle" to MappingQuality.APPROXIMATE,
            "noiseReduction" to MappingQuality.EXACT,
            "lastVideoRes" to MappingQuality.EXACT
        )
        val disabled = setOf("lastVideoRes")
        val defaults = GCamChecklistPolicy.initialSelection(
            values, disabled, quality, ImportSourceDevice.UNKNOWN_DEVICE,
            preselectApproximate = false,
            preselectDeviceSpecificWhenSourceUnknown = false,
            deviceSpecific = { it == "noiseReduction" }
        )
        assertEquals(setOf("jpegQuality"), defaults)

        val optedIn = GCamChecklistPolicy.initialSelection(
            values, disabled, quality, ImportSourceDevice.UNKNOWN_DEVICE,
            preselectApproximate = true,
            preselectDeviceSpecificWhenSourceUnknown = true,
            deviceSpecific = { it == "noiseReduction" }
        )
        assertEquals(setOf("jpegQuality", "gridStyle", "noiseReduction"), optedIn)
        assertEquals(optedIn, GCamChecklistPolicy.selectAll(values, disabled))

        val differentDevice = GCamChecklistPolicy.initialSelection(
            values, disabled, quality, ImportSourceDevice.DIFFERENT_DEVICE,
            preselectApproximate = true,
            preselectDeviceSpecificWhenSourceUnknown = true,
            deviceSpecific = { it == "noiseReduction" }
        )
        assertEquals(setOf("jpegQuality", "gridStyle"), differentDevice)
    }

    @Test fun importerPreferencesUseDedicatedNamespace() {
        assertEquals("gcam_import_preferences_v1", GCamImportPreferences.NAMESPACE)
        assertFalse(ConfigRegistry.entries.any { it.key.contains("gcam", ignoreCase = true) })
    }
}

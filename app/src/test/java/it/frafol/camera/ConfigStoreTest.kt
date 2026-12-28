package it.frafol.camera

import it.frafol.camera.config.ConfigFileNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigStoreTest {

    @Test
    fun encodingIsCollisionFree() {
        // The old sanitizing mapped all of these to the same file.
        val names = listOf("A/B", "A_B", "A:B", "A%B", "A%2FB", "Café", "Caf_", "日本", "___", ".undo-backup")
        val encoded = names.map { ConfigFileNames.encode(it) }
        assertEquals(names.size, encoded.distinct().size)
        assertNotEquals(ConfigFileNames.encode("A/B"), ConfigFileNames.encode("A_B"))
        assertNotEquals(ConfigFileNames.encode("A%2FB"), ConfigFileNames.encode("A/B"))
    }

    @Test
    fun safeNamesKeepHistoricalFileName() {
        // Backward compatible: existing presets keep their file name.
        assertEquals("My Config", ConfigFileNames.encode("My Config"))
        assertEquals("Night-2_x", ConfigFileNames.encode("Night-2_x"))
        assertEquals(ConfigFileNames.legacy("My Config"), ConfigFileNames.encode("My Config"))
        assertEquals("Config", ConfigFileNames.encode("   "))
    }

    @Test
    fun overwriteConfirmationRules() {
        val existing = listOf("Day", "Night")
        assertTrue(ConfigFileNames.needsOverwriteConfirmation(existing, "Day"))
        assertTrue(ConfigFileNames.needsOverwriteConfirmation(existing, " day "))
        assertFalse(ConfigFileNames.needsOverwriteConfirmation(existing, "Sunset"))
        // Renaming a preset onto its own name is not an overwrite.
        assertFalse(ConfigFileNames.needsOverwriteConfirmation(existing, "Day", excluding = "Day"))
        assertTrue(ConfigFileNames.needsOverwriteConfirmation(existing, "Night", excluding = "Day"))
    }
}

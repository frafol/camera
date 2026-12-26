package it.frafol.camera

import it.frafol.camera.config.ConfigRegistry
import it.frafol.camera.config.ConfigValue
import it.frafol.camera.tuning.TuningMath
import it.frafol.camera.tuning.TuningValues
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class ImageTuningTest {
    @Test fun neutralIsIdentity() {
        val lut = TuningMath.toneLut(TuningValues())
        for (i in 0..255) assertEquals(i, lut[i])
        assertArrayEquals(intArrayOf(10, 128, 250), TuningMath.applyColor(TuningValues(), 10, 128, 250))
        assertTrue(TuningValues().isNeutral && !TuningValues().bakeActive)
    }
    @Test fun curveAndToneDirection() {
        val bright = TuningMath.toneLut(TuningValues(curveMid = 0.7f))
        assertTrue(bright[128] > 128)
        val dark = TuningMath.toneLut(TuningValues(gamma = -0.5f, shadows = -0.5f))
        assertTrue(dark[64] < 64)
        val faded = TuningMath.toneLut(TuningValues(fade = 1f))
        assertTrue(faded[0] > 0 && faded[255] < 255)
        val lut = TuningMath.toneLut(TuningValues(contrast = 0.5f, blackPoint = 0.2f, whitePoint = 0.2f))
        for (i in 1..255) assertTrue(lut[i] >= lut[i - 1] - 1)
    }
    @Test fun kelvinGainsDirection() {
        val warm = TuningMath.kelvinGains(3200) // tungsten light: boost blue
        assertTrue(warm[2] > warm[0])
        val cool = TuningMath.kelvinGains(7500) // shade: boost red
        assertTrue(cool[0] > cool[2])
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), TuningMath.kelvinGains(0), 0.001f)
    }
    @Test fun saturationAndVibrance() {
        val grey = TuningMath.applyColor(TuningValues(saturation = -1f), 200, 50, 50)
        assertTrue(abs(grey[0] - grey[1]) < 3)
        val vivid = TuningMath.applyColor(TuningValues(saturation = 0.5f), 150, 100, 100)
        assertTrue(vivid[0] > 150)
    }
    @Test fun rangesSanitized() {
        val v = TuningValues(saturation = 5f, wbKelvin = 500, mergedFrames = 99, curveMid = 2f).sanitized()
        assertEquals(1f, v.saturation); assertEquals(2000, v.wbKelvin)
        assertEquals(15, v.mergedFrames); assertEquals(0.8f, v.curveMid)
    }
    @Test fun encodeRoundTripAndMigration() {
        val v = TuningValues(saturation = 0.3f, wbKelvin = 4200, mergedFrames = 7, grain = 0.2f)
        assertEquals(v, TuningValues.decode(v.encode()))
        assertEquals(TuningValues(), TuningValues.decode("garbage"))
        val migrated = TuningValues.fromProLook(0.1f, 0.2f, 0.3f, 0.4f, 0f, 0.1f, 0.2f, 0.1f)
        assertEquals(0.3f, migrated.saturation); assertEquals(0.4f, migrated.warmth)
    }
    @Test fun registryCoversEveryTuningParameter() {
        val tuning = ConfigRegistry.entries.filter { it.section == "tuning" }
        assertEquals(16 * 35, tuning.size)
        val sat = ConfigRegistry.find("tuning.MAIN.PHOTO.saturation")!!
        assertNull(sat.validate(ConfigValue.FloatV(0.5f)))
        assertNotNull(sat.validate(ConfigValue.FloatV(2f)))
        assertNotNull(ConfigRegistry.find("tuning.TELE.NIGHT.nightFrames"))
        assertTrue(tuning.filter { it.key.contains(".MAIN.") }.none { it.deviceSpecific })
        assertTrue(tuning.filter { it.key.contains(".TELE.") }.all { it.deviceSpecific })
    }
}

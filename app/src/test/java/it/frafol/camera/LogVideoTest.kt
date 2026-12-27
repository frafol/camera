package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LogVideoTest {

    @Test
    fun logCurveEndpointsAndInverse() {
        assertEquals(LogCurve.BLACK, LogCurve.logEncode(0.0), 1e-12)
        assertEquals(LogCurve.WHITE, LogCurve.logEncode(1.0), 1e-12)
        for (x in listOf(0.0, 0.001, 0.01, 0.05, 0.18, 0.5, 0.9, 1.0)) {
            assertEquals(x, LogCurve.logDecode(LogCurve.logEncode(x)), 1e-10)
        }
    }

    @Test
    fun logCurveIsMonotonicAndLiftsShadows() {
        var previous = -1.0
        for (i in 0..100) {
            val y = LogCurve.logEncode(i / 100.0)
            assertTrue(y > previous)
            previous = y
        }
        // 18% grey sits well above linear, highlights are compressed.
        assertTrue(LogCurve.logEncode(0.18) > 0.45)
        assertTrue(LogCurve.logEncode(0.9) < 0.915)
    }

    @Test
    fun hlgInverseMatchesBt2100() {
        assertEquals(0.0, LogCurve.hlgInverse(0.0), 1e-12)
        assertEquals(1.0 / 12.0, LogCurve.hlgInverse(0.5), 1e-12)
        assertEquals(1.0, LogCurve.hlgInverse(1.0), 1e-6)
        for (x in listOf(0.0, 0.01, 1.0 / 12.0, 0.18, 0.5, 1.0)) {
            assertEquals(x, LogCurve.hlgInverse(LogCurve.hlgEncode(x)), 1e-9)
        }
    }

    @Test
    fun lutMapsLogBlackWhiteAndGrey() {
        val black = LogCurve.lutRgb(LogCurve.BLACK, LogCurve.BLACK, LogCurve.BLACK)
        black.forEach { assertEquals(0.0, it, 1e-9) }
        val white = LogCurve.lutRgb(LogCurve.WHITE, LogCurve.WHITE, LogCurve.WHITE)
        white.forEach { assertEquals(1.0, it, 1e-6) }
        val greyCode = LogCurve.logEncode(0.18)
        val grey = LogCurve.lutRgb(greyCode, greyCode, greyCode)
        grey.forEach { assertEquals(LogCurve.rec709Encode(0.18), it, 1e-6) }
    }

    @Test
    fun cubeTextIsWellFormed() {
        val cube = LogCurve.cubeText(5)
        val lines = cube.lines().filter { it.isNotBlank() }
        assertTrue(lines.any { it == "LUT_3D_SIZE 5" })
        assertTrue(lines.any { it.startsWith("DOMAIN_MIN") })
        assertTrue(lines.any { it.startsWith("DOMAIN_MAX") })
        val samples = lines.filter { it.first().isDigit() }
        assertEquals(125, samples.size)
        samples.forEach { line ->
            val values = line.split(" ").map { it.toDouble() }
            assertEquals(3, values.size)
            values.forEach { assertTrue(it in 0.0..1.0) }
        }
    }

    @Test
    fun flatTonemapIsMonotonicWithLiftedBlack() {
        val points = LogCurve.flatTonemapPoints(64)
        assertEquals(128, points.size)
        assertEquals(0f, points[0], 0f)
        assertEquals(LogCurve.BLACK.toFloat(), points[1], 1e-6f)
        assertEquals(1f, points[points.size - 2], 0f)
        assertEquals(LogCurve.WHITE.toFloat(), points[points.size - 1], 1e-6f)
        for (i in 1 until 64) {
            assertTrue(points[i * 2] > points[(i - 1) * 2])
            assertTrue(points[i * 2 + 1] > points[(i - 1) * 2 + 1])
        }
        // Small HAL budgets still produce a valid two-point curve.
        assertEquals(4, LogCurve.flatTonemapPoints(1).size)
    }

    @Test
    fun log10RequiresWholeChain() {
        assertTrue(LogVideoSupport.log10Rule(33, true, true, true, true))
        assertFalse(LogVideoSupport.log10Rule(32, true, true, true, true))
        assertFalse(LogVideoSupport.log10Rule(33, false, true, true, true))
        assertFalse(LogVideoSupport.log10Rule(33, true, false, true, true))
        assertFalse(LogVideoSupport.log10Rule(33, true, true, false, true))
        assertFalse(LogVideoSupport.log10Rule(33, true, true, true, false))
    }

    @Test
    fun flatRequiresContrastCurvePoints() {
        assertTrue(LogVideoSupport.flatRule(true, 2))
        assertTrue(LogVideoSupport.flatRule(true, 256))
        assertFalse(LogVideoSupport.flatRule(false, 256))
        assertFalse(LogVideoSupport.flatRule(true, 1))
        assertTrue(abs(LogCurve.BLACK - 0.08) < 1e-12)
    }
}

package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StarsAstroTest {

    @Test fun gmstAtJ2000() {
        // 2000-01-01 12:00 TT ~ 946728000000 ms UTC; GMST ~ 280.46 deg.
        assertEquals(280.46, StarsAstro.gmstDeg(946728000000L), 0.05)
    }

    @Test fun polarisAltitudeEqualsLatitude() {
        // Polaris dec +89.26: altitude stays near observer latitude at any hour angle.
        for (lst in listOf(0.0, 90.0, 180.0, 270.0)) {
            val altAz = StarsAstro.equatorialToAltAz(2.53, 89.26, 40.85, lst)
            assertEquals(40.85, altAz.altitudeDeg, 1.0)
        }
    }

    @Test fun starOnMeridianSouthOfObserver() {
        // Dec 0 star culminating (HA=0) at lat 40.85 (Naples): alt = 90-40.85, az = 180.
        val lst = 5.0 * 15.0
        val altAz = StarsAstro.equatorialToAltAz(5.0, 0.0, 40.85, lst)
        assertEquals(49.15, altAz.altitudeDeg, 0.01)
        assertEquals(180.0, altAz.azimuthDeg, 0.01)
    }

    @Test fun risingStarInEast() {
        // Equatorial star 6h before culmination at equator: on horizon, due east.
        val altAz = StarsAstro.equatorialToAltAz(6.0, 0.0, 0.0, 0.0)
        assertEquals(0.0, altAz.altitudeDeg, 0.01)
        assertEquals(90.0, altAz.azimuthDeg, 0.01)
    }

    @Test fun projectionCenterAndEdges() {
        val center = StarsAstro.project(StarsAstro.Vec3(0.0, 0.0, -1.0), 1000f, 2000f, 800f, 800f)
        assertTrue(center.inFront)
        assertEquals(500f, center.x, 0.01f)
        assertEquals(1000f, center.y, 0.01f)
        // 45 deg to the right: x = cx + fx.
        val right = StarsAstro.project(StarsAstro.Vec3(1.0, 0.0, -1.0), 1000f, 2000f, 800f, 800f)
        assertEquals(1300f, right.x, 0.01f)
        // Behind the camera.
        assertFalse(StarsAstro.project(StarsAstro.Vec3(0.0, 0.0, 1.0), 1000f, 2000f, 800f, 800f).inFront)
    }

    @Test fun declinationRotation() {
        // True north seen in a magnetic frame with +10 deg declination: azimuth -10.
        val v = StarsAstro.trueToMagneticEnu(StarsAstro.Vec3(0.0, 1.0, 0.0), 10.0)
        assertEquals(-0.17365, v.x, 0.0001)
        assertEquals(0.98481, v.y, 0.0001)
    }

    @Test fun focalPixelsKnownCamera() {
        // 24mm-equivalent main camera: focal 6.0mm, sensor 8.0x6.0mm (portrait 6x8),
        // 4:3 stream filling 1080x2400. Crop width = 6mm, dispW = 2400*0.75=1800,
        // fx = 6/6*1800 = 1800px.
        val fx = StarsAstro.focalPixels(6.0f, 8.0f, 6.0f, 0.75f, 1080f, 2400f)
        assertEquals(1800f, fx, 1f)
    }

    @Test fun sunAtDecemberSolstice() {
        // 2026-12-21 12:00 UTC: Sun dec about -23.44, RA about 18h.
        val rd = StarsAstro.sunRaDec(1797854400000L)
        assertEquals(-23.44, rd.decDeg, 0.3)
        assertTrue(abs(rd.raHours - 18.0) < 0.3)
    }

    @Test fun planetPositionsPlausible() {
        // Saturn in late Dec 2026 is in Pisces (RA ~0h, dec ~0..+5).
        val saturn = StarsAstro.planetRaDec("Saturn", 1798291200000L)!!
        assertTrue(saturn.raHours in 23.0..24.0 || saturn.raHours in 0.0..1.5)
        assertTrue(saturn.decDeg in -5.0..8.0)
    }

    @Test fun centerSelectionHysteresis() {
        val radius = 150f
        val a = StarsAstro.CenterCandidate("a", 100f)
        val b = StarsAstro.CenterCandidate("b", 90f)
        // b slightly closer but not clearly: keep a.
        assertEquals("a", StarsAstro.selectCenter(listOf(a, b), "a", radius))
        // b clearly closer: switch.
        assertEquals("b", StarsAstro.selectCenter(
            listOf(a, StarsAstro.CenterCandidate("b", 60f)), "a", radius))
        // Current left the area: switch to the one inside.
        assertEquals("b", StarsAstro.selectCenter(
            listOf(StarsAstro.CenterCandidate("a", 300f), b), "a", radius))
        // Nothing inside radius: none.
        assertNull(StarsAstro.selectCenter(
            listOf(StarsAstro.CenterCandidate("a", 200f)), null, radius))
    }

    @Test fun catalogParsing() {
        val stars = StarsCatalog.parseStars(sequenceOf(
            "# comment",
            "6.752481\t-16.71612\t-1.44\t0.009\tA0m...\tCMa\tAlp\t9\tSirius",
            "bad line"
        ))
        assertEquals(1, stars.size)
        assertEquals("Sirius", stars[0].name)
        val cons = StarsCatalog.parseConstellations(sequenceOf(
            "Cap\tCapricornus\t21.0\t-20.0\t20.0,-15.0;21.0,-20.0|21.0,-20.0;22.0,-18.0"
        ))
        assertEquals(1, cons.size)
        assertEquals(2, cons[0].lines.size)
    }
}

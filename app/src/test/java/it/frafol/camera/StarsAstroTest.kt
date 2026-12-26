package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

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

    @Test fun zenithDampingEngagesOnlyPointingUp() {
        assertEquals(1.0, StarsAstro.zenithDampingFactor(0.0), 1e-9)
        assertEquals(1.0, StarsAstro.zenithDampingFactor(70.0), 1e-9)
        assertTrue(StarsAstro.zenithDampingFactor(80.0) < 0.7)
        assertEquals(0.22, StarsAstro.zenithDampingFactor(85.0), 1e-9)
        assertEquals(0.22, StarsAstro.zenithDampingFactor(90.0), 1e-9)
        // Monotonic: no step the map could jump on.
        var prev = 1.0
        for (alt in 70..90) {
            val f = StarsAstro.zenithDampingFactor(alt.toDouble())
            assertTrue(f <= prev + 1e-9)
            prev = f
        }
    }

    @Test fun quaternionBlendSignContinuity() {
        // q and -q are the same rotation: blending must stay put, not spin around.
        val q = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f)
        val neg = floatArrayOf(-0.5f, -0.5f, -0.5f, -0.5f)
        val blended = StarsAstro.blendQuaternions(q, neg, 0.5f)
        for (i in 0..3) assertEquals(q[i].toDouble(), blended[i].toDouble(), 1e-6)
    }

    @Test fun cameraAltitudeAtZenith() {
        // Rotation about the device x axis: 90 deg = upright, camera at the
        // horizon; 180 deg = screen face-down, camera pointing at the zenith.
        fun pitchQ(deg: Double): FloatArray {
            val half = deg * StarsAstro.DEG / 2
            return floatArrayOf(cos(half).toFloat(), sin(half).toFloat(), 0f, 0f)
        }
        assertEquals(0.0, StarsAstro.cameraAltitudeDeg(pitchQ(90.0)), 0.01)
        assertEquals(45.0, StarsAstro.cameraAltitudeDeg(pitchQ(135.0)), 0.01)
        assertEquals(90.0, StarsAstro.cameraAltitudeDeg(pitchQ(180.0)), 0.01)
    }

    @Test fun projectionContinuousAcrossZenith() {
        // Sweep the camera through the zenith (pitch 170 -> 190 deg, camera
        // altitude 80 -> 90 -> 80) tracking a
        // star near the zenith: projected position must move smoothly, with no
        // flip or jump, the whole way across.
        val starEnu = StarsAstro.altAzToEnu(StarsAstro.AltAz(88.0, 10.0))
        var prevX = Float.NaN; var prevY = Float.NaN
        for (alt in 170..190) {
            val half = alt * StarsAstro.DEG / 2
            val q = floatArrayOf(cos(half).toFloat(), sin(half).toFloat(), 0f, 0f)
            val dev = StarsAstro.worldToDevice(starEnu, StarsAstro.quaternionToMatrix(q))
            val p = StarsAstro.project(dev, 1080f, 2400f, 900f, 900f)
            assertTrue("alt=$alt in front", p.inFront)
            assertTrue(p.x.isFinite() && p.y.isFinite())
            if (!prevX.isNaN()) {
                val jump = hypot((p.x - prevX).toDouble(), (p.y - prevY).toDouble())
                assertTrue("alt=$alt jump=$jump", jump < 80.0)
            }
            prevX = p.x; prevY = p.y
        }
    }

    @Test fun nearPlaneDirectionsNotProjected() {
        // Almost parallel to the camera plane: coordinates would explode.
        assertFalse(StarsAstro.project(
            StarsAstro.Vec3(1.0, 0.0, -0.01), 1080f, 2400f, 900f, 900f).inFront)
        assertTrue(StarsAstro.project(
            StarsAstro.Vec3(0.1, 0.0, -1.0), 1080f, 2400f, 900f, 900f).inFront)
    }

    @Test fun segmentChordsRejected() {
        assertTrue(StarsAstro.shouldDrawSegment(100f, 100f, 300f, 400f, 1080f, 2400f))
        // Chord streaking far beyond the screen diagonal.
        assertFalse(StarsAstro.shouldDrawSegment(-5000f, 0f, 5000f, 2400f, 1080f, 2400f))
        assertFalse(StarsAstro.shouldDrawSegment(Float.NaN, 0f, 10f, 10f, 1080f, 2400f))
    }
}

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
            listOf(a, StarsAstro.CenterCandidate("b", 50f)), "a", radius))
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

    @Test fun labelDwellStopsZenithNameJumping() {
        // Field video: names jumped ACQUARIO -> Markab -> CRATERE within
        // seconds pointing up. A rival must win continuously for the dwell
        // time, and a shown name is kept for the minimum show time.
        val sel = StarsAstro.CenterLabelSelector()
        fun c(id: String, d: Float) = StarsAstro.CenterCandidate(id, d)
        assertEquals(null, sel.update(listOf(c("con:AQR", 20f)), 160f, 0L))
        assertEquals(null, sel.update(listOf(c("con:AQR", 20f)), 160f, 200L))
        assertEquals("con:AQR", sel.update(listOf(c("con:AQR", 20f)), 160f, 300L))
        // Rival much closer, but shown name is inside its minimum show time.
        assertEquals("con:AQR", sel.update(
            listOf(c("con:AQR", 150f), c("star:Markab", 10f)), 160f, 600L))
        // Rival keeps winning past min-show: still needs its own dwell.
        assertEquals("con:AQR", sel.update(
            listOf(c("con:AQR", 150f), c("star:Markab", 10f)), 160f, 1_300L))
        assertEquals("con:AQR", sel.update(
            listOf(c("con:AQR", 150f), c("star:Markab", 10f)), 160f, 1_500L))
        assertEquals("star:Markab", sel.update(
            listOf(c("con:AQR", 150f), c("star:Markab", 10f)), 160f, 1_600L))
        // One-frame dropout does not blank the label; sustained absence does.
        assertEquals("star:Markab", sel.update(emptyList(), 160f, 4_500L))
        assertEquals(null, sel.update(emptyList(), 160f, 5_000L))
    }

    @Test fun centerRadiusShrinksNearZenith() {
        assertEquals(1f, StarsAstro.centerRadiusScale(30.0), 0.001f)
        assertEquals(1f, StarsAstro.centerRadiusScale(60.0), 0.001f)
        assertTrue(StarsAstro.centerRadiusScale(75.0) < 0.95f)
        assertEquals(0.80f, StarsAstro.centerRadiusScale(90.0), 0.001f)
    }

    @Test fun figureDistanceUsesNearestSegmentNotGeometricCenter() {
        // Figure line passes through screen center (540,1200) while its
        // geometric center is far off-screen: distance must be ~0.
        val lines = listOf(listOf(0f to 1200f, 1080f to 1200f))
        assertEquals(0f, StarsAstro.nearestFigureDistancePx(540f, 1200f, lines), 0.01f)
        assertEquals(100f, StarsAstro.nearestFigureDistancePx(540f, 1300f, lines), 0.01f)
        // Broken polyline: null vertex splits segments, no phantom chord.
        val broken = listOf(listOf(0f to 0f, null, 1080f to 2400f))
        assertTrue(StarsAstro.nearestFigureDistancePx(540f, 1200f, broken) > 500f)
    }

    @Test fun tapSelectsNearestWithin64dpOnly() {
        assertEquals(1, StarsAstro.nearestTapIndex(listOf(300f, 40f, 90f), 168f))
        assertEquals(null, StarsAstro.nearestTapIndex(listOf(300f, 400f), 168f))
        assertEquals(null, StarsAstro.nearestTapIndex(emptyList(), 168f))
    }

    @Test fun preciseStarTapSelectsThenSecondTapSearches() {
        val cands = listOf(
            StarsAstro.TapCandidate("star:vega", StarsAstro.TapKind.STAR, 20f),
            // Constellation line passes even closer under the finger: the
            // precise star must still win over the figure.
            StarsAstro.TapCandidate("con:Lyr", StarsAstro.TapKind.CONSTELLATION, 0f)
        )
        val first = StarsAstro.resolveTap(cands, 74f, 168f, null)
        assertEquals(StarsAstro.TapActionType.SELECT, first.type)
        assertEquals("star:vega", first.id)
        val second = StarsAstro.resolveTap(cands, 74f, 168f, "star:vega")
        assertEquals(StarsAstro.TapActionType.OPEN_SEARCH, second.type)
        assertEquals("star:vega", second.id)
        // Tapping a different precise star moves the selection, no search.
        val other = StarsAstro.resolveTap(
            listOf(StarsAstro.TapCandidate("star:deneb", StarsAstro.TapKind.STAR, 10f)),
            74f, 168f, "star:vega"
        )
        assertEquals(StarsAstro.TapActionType.SELECT, other.type)
        assertEquals("star:deneb", other.id)
    }

    @Test fun tapElsewhereInConstellationSearchesConstellation() {
        // Star 120px away is not a precise tap; figure under finger wins.
        val cands = listOf(
            StarsAstro.TapCandidate("star:vega", StarsAstro.TapKind.STAR, 120f),
            StarsAstro.TapCandidate("con:Lyr", StarsAstro.TapKind.CONSTELLATION, 30f)
        )
        val action = StarsAstro.resolveTap(cands, 74f, 168f, "star:vega")
        assertEquals(StarsAstro.TapActionType.OPEN_SEARCH, action.type)
        assertEquals("con:Lyr", action.id)
    }

    @Test fun tapEmptySkyClearsSelection() {
        val cands = listOf(
            StarsAstro.TapCandidate("star:vega", StarsAstro.TapKind.STAR, 400f),
            StarsAstro.TapCandidate("con:Lyr", StarsAstro.TapKind.CONSTELLATION, 300f)
        )
        assertEquals(
            StarsAstro.TapActionType.CLEAR,
            StarsAstro.resolveTap(cands, 74f, 168f, "star:vega").type
        )
        assertEquals(
            StarsAstro.TapActionType.CLEAR,
            StarsAstro.resolveTap(emptyList(), 74f, 168f, null).type
        )
    }

    @Test fun starDesignationProperBayerFlamsteedUnnamed() {
        assertEquals("Vega", StarsAstro.starDesignation("Vega", "Alp", "3", "Lyr"))
        assertEquals("\u03b1 Lyr", StarsAstro.starDesignation("", "Alp", "3", "Lyr"))
        assertEquals("\u03b1\u00b9 Cen", StarsAstro.starDesignation("", "Alp-1", "", "Cen"))
        assertEquals("\u03bc Ori", StarsAstro.starDesignation("", "Mu", "", "Ori"))
        assertEquals("58 Ori", StarsAstro.starDesignation("", "", "58", "Ori"))
        assertEquals("", StarsAstro.starDesignation("", "", "", "Ori"))
    }

    @Test fun segmentsAndArtworkClippedToViewport() {
        val seg = StarsAstro.clipSegmentToRect(-500f, 1200f, 1500f, 1200f, 1080f, 2400f)!!
        assertEquals(0f, seg.ax, 0.01f)
        assertEquals(1080f, seg.bx, 0.01f)
        assertEquals(null, StarsAstro.clipSegmentToRect(-500f, -500f, -100f, -100f, 1080f, 2400f))
        val poly = StarsAstro.clipPolygonToRect(
            listOf(-500f to 0f, 1500f to 0f, 1500f to 3000f, -500f to 3000f), 1080f, 2400f
        )
        assertTrue(poly.isNotEmpty())
        assertTrue(poly.all { it.first in 0f..1080f && it.second in 0f..2400f })
    }

    private fun axisAngle(ax: Double, ay: Double, az: Double, deg: Double): FloatArray {
        val half = deg * StarsAstro.DEG / 2
        val s = sin(half)
        return floatArrayOf(cos(half).toFloat(), (ax * s).toFloat(),
            (ay * s).toFloat(), (az * s).toFloat())
    }

    @Test fun quaternionProductMatchesMatrixComposition() {
        val a = axisAngle(0.0, 0.0, 1.0, 40.0)
        val b = axisAngle(1.0, 0.0, 0.0, -70.0)
        val ab = StarsAstro.quaternionToMatrix(StarsAstro.multiplyQuaternions(a, b))
        val ma = StarsAstro.quaternionToMatrix(a)
        val mb = StarsAstro.quaternionToMatrix(b)
        for (r in 0..2) for (c in 0..2) {
            var expected = 0f
            for (k in 0..2) expected += ma[r * 3 + k] * mb[k * 3 + c]
            assertEquals(expected, ab[r * 3 + c], 1e-5f)
        }
    }

    @Test fun magneticStepCannotFlipGameAlignedMap() {
        // Simulate: phone pointing up, magnetic heading steps 120 degrees in
        // one sample (indoor interference). Game-aligned orientation must
        // move by at most the capped drift correction, not flip.
        val align = StarsAstro.GameAlignment()
        val game = axisAngle(1.0, 0.0, 0.0, 175.0) // camera near zenith
        val magnetic = axisAngle(0.0, 0.0, 1.0, 30.0)
        val first = align.update(game, magnetic, 16.0)!!
        assertEquals(0.0, StarsAstro.quaternionAngleDeg(first, magnetic), 0.1)
        val flippedMagnetic = StarsAstro.multiplyQuaternions(
            axisAngle(0.0, 0.0, 1.0, 120.0), magnetic
        )
        var out = first
        repeat(220) { out = align.update(game, flippedMagnetic, 16.0)!! }
        assertTrue(align.isLocked)
        assertTrue(
            "moved ${StarsAstro.quaternionAngleDeg(first, out)} deg",
            StarsAstro.quaternionAngleDeg(first, out) < 2.0
        )
    }

    @Test fun orientationFilterRejectsSingleStepOutlier() {
        val filter = StarsAstro.OrientationFilter()
        val base = axisAngle(1.0, 0.0, 0.0, 170.0)
        filter.update(base, 0L)
        val jumped = StarsAstro.multiplyQuaternions(
            axisAngle(0.0, 0.0, 1.0, 90.0), base
        )
        // One bad sample: held.
        val held = filter.update(jumped, 20L)
        assertTrue(StarsAstro.quaternionAngleDeg(base, held) < 5.0)
        // Back to normal: no snap.
        val back = filter.update(base, 40L)
        assertTrue(StarsAstro.quaternionAngleDeg(base, back) < 5.0)
    }
}

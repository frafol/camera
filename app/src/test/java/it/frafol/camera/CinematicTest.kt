package it.frafol.camera

import android.os.PowerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicTest {

    @Test
    fun stillSubjectMaskIsHeavilySmoothed() {
        val prev = FloatArray(100) { 0f }
        val next = FloatArray(100) { 1f }
        val out = CinematicMath.smoothMask(prev, next)
        // Mean diff 1.0 would be a scene change; use a small jitter instead.
        val prev2 = FloatArray(100) { 0.5f }
        val jitter = FloatArray(100) { 0.56f }
        val out2 = CinematicMath.smoothMask(prev2, jitter)
        assertTrue(out[0] > 0f)
        // Still subject: only ~35-40% of the jitter passes through.
        assertTrue(out2[0] < 0.53f)
    }

    @Test
    fun movingSubjectMaskTracksFaster() {
        val prev = FloatArray(100) { if (it < 50) 1f else 0f }
        val moved = FloatArray(100) { if (it in 25..74) 1f else 0f }
        val out = CinematicMath.smoothMask(prev.copyOf(), moved)
        // Newly covered area rises well above the still-subject weight.
        assertTrue(out[60] > 0.55f)
    }

    @Test
    fun sizeChangeResetsSmoothing() {
        val out = CinematicMath.smoothMask(FloatArray(10) { 1f }, FloatArray(20) { 0.25f })
        assertEquals(20, out.size)
        assertEquals(0.25f, out[0], 0.001f)
    }

    @Test
    fun severeThermalForcesMinimalQuality() {
        val q = CinematicMath.qualityFor(
            CinematicMath.Quality.FULL, 15f, PowerManager.THERMAL_STATUS_SEVERE, 30f
        )
        assertEquals(CinematicMath.Quality.MINIMAL, q)
    }

    @Test
    fun slowMaskDegradesInsteadOfDroppingFrames() {
        val q = CinematicMath.qualityFor(
            CinematicMath.Quality.FULL, 9f, PowerManager.THERMAL_STATUS_NONE, 70f
        )
        assertEquals(CinematicMath.Quality.REDUCED, q)
        val q2 = CinematicMath.qualityFor(
            CinematicMath.Quality.REDUCED, 9f, PowerManager.THERMAL_STATUS_NONE, 70f
        )
        assertEquals(CinematicMath.Quality.MINIMAL, q2)
    }

    @Test
    fun healthyMaskRecoversFullQuality() {
        val q = CinematicMath.qualityFor(
            CinematicMath.Quality.MINIMAL, 15f, PowerManager.THERMAL_STATUS_NONE, 30f
        )
        assertEquals(CinematicMath.Quality.FULL, q)
    }

    @Test
    fun analysisOfferRateTargetsFifteenPerSecond() {
        // 30 fps capture, one analysis frame every 2 frames = 15 offers/s,
        // inside the 12-15 mask updates/s acceptance band.
        assertEquals(15f, 30f / CinematicMath.ANALYSIS_EVERY_N_FRAMES, 0.001f)
        assertTrue(CinematicMath.MIN_MASK_UPDATES_PER_SEC >= 12f)
    }

    @Test
    fun droppedFrameThreshold() {
        assertFalse(CinematicMath.isDroppedFrame(33_333_333L))
        assertTrue(CinematicMath.isDroppedFrame(66_666_666L))
    }

    @Test
    fun blurRadiusScalesWithIntensity() {
        assertEquals(0f, CinematicMath.blurRadiusPx(0f, 1080), 0.001f)
        assertTrue(CinematicMath.blurRadiusPx(1f, 1080) > CinematicMath.blurRadiusPx(0.5f, 1080))
    }
}

package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class HorizonDualTest {

    @Test fun cropScaleIsOneWhenLevel() {
        assertEquals(1f, HorizonMath.cropScale(1080, 1920, 0f), 0.0001f)
        assertEquals(1f, HorizonMath.cropScale(1920, 1080, 0f), 0.0001f)
    }

    @Test fun cropScaleCoversRotatedCorners() {
        // For every roll, the rotated output corners must stay inside the
        // source rectangle scaled by cropScale (no black corners).
        for ((w, h) in listOf(1080 to 1920, 1920 to 1080, 1080 to 1440, 720 to 1280)) {
            for (roll in listOf(5f, 10f, 20f, 30f, -30f)) {
                val s = HorizonMath.cropScale(w, h, roll)
                val rad = Math.toRadians(kotlin.math.abs(roll).toDouble())
                val cornerX = (w / 2.0) * cos(rad) + (h / 2.0) * sin(rad)
                val cornerY = (w / 2.0) * sin(rad) + (h / 2.0) * cos(rad)
                assertTrue("x w=$w h=$h roll=$roll", cornerX <= s * w / 2.0 + 0.01)
                assertTrue("y w=$w h=$h roll=$roll", cornerY <= s * h / 2.0 + 0.01)
                assertTrue(s >= 1f)
            }
        }
    }

    @Test fun cropScaleGrowsWithRollAndClampsAt30() {
        val s10 = HorizonMath.cropScale(1080, 1920, 10f)
        val s20 = HorizonMath.cropScale(1080, 1920, 20f)
        val s30 = HorizonMath.cropScale(1080, 1920, 30f)
        assertTrue(s10 < s20 && s20 < s30)
        // Beyond the hard limit the crop stops growing.
        assertEquals(s30, HorizonMath.cropScale(1080, 1920, 45f), 0.0001f)
        assertEquals(s30, HorizonMath.cropScale(1080, 1920, -45f), 0.0001f)
    }

    @Test fun clampRollRespectsLimit() {
        assertEquals(30f, HorizonMath.clampRoll(80f), 0.0001f)
        assertEquals(-10f, HorizonMath.clampRoll(-80f, 10f), 0.0001f)
        assertEquals(0f, HorizonMath.clampRoll(Float.NaN), 0.0001f)
        // A setting above the hard limit is still clamped to 30.
        assertEquals(30f, HorizonMath.clampRoll(80f, 90f), 0.0001f)
    }

    @Test fun rollFromUpVectorSignConvention() {
        // Upright.
        assertEquals(0f, HorizonMath.rollFromUpVector(0f, 1f, 0f)!!, 0.001f)
        // Clockwise roll by theta: up = (-sin, cos, 0) -> +theta.
        val theta = Math.toRadians(20.0)
        val roll = HorizonMath.rollFromUpVector(
            (-sin(theta)).toFloat(), cos(theta).toFloat(), 0f
        )!!
        assertEquals(20f, roll, 0.01f)
        // Counter-clockwise gives the opposite sign.
        val rollCcw = HorizonMath.rollFromUpVector(
            sin(theta).toFloat(), cos(theta).toFloat(), 0f
        )!!
        assertEquals(-20f, rollCcw, 0.01f)
    }

    @Test fun rollIsNullNearZenith() {
        assertNull(HorizonMath.rollFromUpVector(0.01f, 0.02f, 0.999f))
        assertNull(HorizonMath.rollFromUpVector(0.01f, -0.02f, -0.999f))
        assertNull(HorizonMath.rollFromUpVector(Float.NaN, 1f, 0f))
    }

    @Test fun rollRelativeToBucketHandlesLandscape() {
        assertEquals(0f, HorizonMath.rollRelativeToBucket(90f), 0.001f)
        assertEquals(10f, HorizonMath.rollRelativeToBucket(100f), 0.001f)
        assertEquals(-10f, HorizonMath.rollRelativeToBucket(-100f), 0.001f)
        assertEquals(0f, HorizonMath.rollRelativeToBucket(180f), 0.001f)
        assertEquals(15f, HorizonMath.rollRelativeToBucket(15f), 0.001f)
    }

    @Test fun smoothRollTakesShortWayAcrossSeam() {
        val smoothed = HorizonMath.smoothRoll(179f, -179f, 0.5f)
        assertEquals(180f, kotlin.math.abs(smoothed), 0.01f)
        assertEquals(5f, HorizonMath.smoothRoll(0f, 10f, 0.5f), 0.001f)
    }

    @Test fun pipRectStaysInsideFrameForEveryCornerAndSize() {
        for ((w, h) in listOf(1080 to 1920, 720 to 1280, 1080 to 1440)) {
            for (corner in DualPipCorner.entries) {
                for (size in DualPipSize.entries) {
                    val rect = DualPipLayout.pipRect(w, h, corner, size)
                    assertTrue(rect.left >= 0 && rect.top >= 0)
                    assertTrue(rect.right <= w && rect.bottom <= h)
                    assertTrue(rect.width > 0 && rect.height > 0)
                }
            }
        }
    }

    @Test fun pipRectCornerPositions() {
        val tl = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_LEFT, DualPipSize.MEDIUM)
        val tr = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        val bl = DualPipLayout.pipRect(1080, 1920, DualPipCorner.BOTTOM_LEFT, DualPipSize.MEDIUM)
        val br = DualPipLayout.pipRect(1080, 1920, DualPipCorner.BOTTOM_RIGHT, DualPipSize.MEDIUM)
        assertEquals(tl.top, tr.top)
        assertEquals(bl.bottom, br.bottom)
        assertTrue(tl.left < tr.left)
        assertTrue(tl.top < bl.top)
        // Same normalized layout at recorder and preview sizes.
        val preview = DualPipLayout.pipRect(540, 960, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        assertEquals(
            tr.left.toFloat() / 1080f, preview.left.toFloat() / 540f, 0.01f
        )
    }

    @Test fun pipSizeOrdering() {
        val small = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.SMALL)
        val medium = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.MEDIUM)
        val large = DualPipLayout.pipRect(1080, 1920, DualPipCorner.TOP_RIGHT, DualPipSize.LARGE)
        assertTrue(small.width < medium.width && medium.width < large.width)
    }

    @Test fun swapFlipsMainCamera() {
        assertTrue(DualPipLayout.mainIsFrontAfterSwap(false))
        assertTrue(!DualPipLayout.mainIsFrontAfterSwap(true))
        // Swapping twice returns to the original layout.
        assertEquals(false, DualPipLayout.mainIsFrontAfterSwap(
            DualPipLayout.mainIsFrontAfterSwap(false)))
    }

    @Test fun dualRecordSizeIsCappedAt1080p() {
        assertEquals(1080 to 1920, DualPipLayout.cappedRecordSize(2160))
        assertEquals(1080 to 1920, DualPipLayout.cappedRecordSize(1080))
        assertEquals(720 to 1280, DualPipLayout.cappedRecordSize(720))
    }

    @Test fun photoTimerOptionsAndNormalize() {
        assertEquals(listOf(0, 3, 5, 10), PhotoTimer.OPTIONS)
        assertEquals(0, PhotoTimer.normalize(0))
        assertEquals(0, PhotoTimer.normalize(-5))
        assertEquals(3, PhotoTimer.normalize(3))
        assertEquals(3, PhotoTimer.normalize(4))
        assertEquals(5, PhotoTimer.normalize(7))
        assertEquals(10, PhotoTimer.normalize(30))
        assertTrue(PhotoTimer.isValid(5))
        assertTrue(!PhotoTimer.isValid(7))
    }

    @Test fun photoTimerAppliesToPhotoAndPortraitOnly() {
        assertEquals(5, PhotoTimer.effectiveSeconds(CaptureMode.PHOTO, 5))
        assertEquals(10, PhotoTimer.effectiveSeconds(CaptureMode.PORTRAIT, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.VIDEO, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.HORIZON_LOCK, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.DUAL_RECORDING, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.NIGHT, 10))
        assertEquals(0, PhotoTimer.effectiveSeconds(CaptureMode.PHOTO, 0))
    }

    @Test fun photoTimerCountdownSequence() {
        assertEquals(listOf(3, 2, 1), PhotoTimer.countdownSequence(3))
        assertEquals((10 downTo 1).toList(), PhotoTimer.countdownSequence(10))
        assertEquals(emptyList<Int>(), PhotoTimer.countdownSequence(0))
    }

    @Test fun videoLikeModes() {
        assertTrue(CaptureMode.VIDEO.isVideoLike)
        assertTrue(CaptureMode.HORIZON_LOCK.isVideoLike)
        assertTrue(CaptureMode.DUAL_RECORDING.isVideoLike)
        assertTrue(!CaptureMode.PHOTO.isVideoLike)
        assertTrue(!CaptureMode.LIVE.isVideoLike)
    }
}

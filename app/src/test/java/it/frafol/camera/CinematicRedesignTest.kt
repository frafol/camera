package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CinematicRedesignTest {
    private fun rectMask(
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        value: Float = 1f
    ): FloatArray {
        val out = FloatArray(width * height)
        for (y in top until bottom) for (x in left until right) {
            out[y * width + x] = value
        }
        return out
    }

    @Test
    fun letterboxPreservesPortraitAspectInSquareModel() {
        val box = CinematicRedesign.letterbox(144, 256, 256, 256)
        assertEquals(144, box.content.width)
        assertEquals(256, box.content.height)
        assertEquals(56, box.content.left)
        assertEquals(0, box.content.top)
    }

    @Test
    fun aspectModelSizeUsesRealCropAspect() {
        assertEquals(
            288 to 512,
            CinematicRedesign.aspectModelSize(1080, 1920, 512, 32, 128)
        )
        assertEquals(
            512 to 288,
            CinematicRedesign.aspectModelSize(1920, 1080, 512, 32, 128)
        )
        val crop = CinematicRedesign.aspectModelSize(200, 180, 512, 32, 128)
        assertTrue(abs(crop.first.toFloat() / crop.second - 200f / 180f) < 0.12f)
    }

    @Test
    fun trackerKeepsIdentityAcrossMotionAndOcclusion() {
        val tracker = CinematicRedesign.SubjectTracker()
        val w = 100; val h = 100
        fun frame(leftA: Int, leftB: Int): FloatArray {
            val a = rectMask(w, h, leftA, 30, leftA + 18, 75)
            val b = rectMask(w, h, leftB, 30, leftB + 18, 75)
            return FloatArray(w * h) { maxOf(a[it], b[it]) }
        }
        val first = tracker.update(frame(15, 65), w, h, tapX = 0.24f, tapY = 0.5f)
        assertTrue(first.found)
        assertTrue(first.state.centroidX < 0.4f)
        val moved = tracker.update(frame(25, 60), w, h)
        assertTrue(moved.found)
        assertEquals(first.state.identity, moved.state.identity)
        assertTrue(moved.state.centroidX in 0.28f..0.42f)
        // Occluded: only the other person visible, identity must not jump.
        val occluded = tracker.update(
            rectMask(w, h, 60, 30, 78, 75), w, h
        )
        assertFalse(occluded.found)
        assertEquals(first.state.identity, occluded.state.identity)
        // Re-entry near predicted position reacquires same identity.
        val back = tracker.update(frame(30, 62), w, h)
        assertTrue(back.found)
        assertEquals(first.state.identity, back.state.identity)
    }

    @Test
    fun promptRegionSelectsObjectByColourAndDepth() {
        val w = 80; val h = 60
        val argb = IntArray(w * h) { 0xFF808080.toInt() }
        val depth = FloatArray(w * h) { 0.25f }
        for (y in 20 until 42) for (x in 30 until 52) {
            argb[y * w + x] = 0xFFC02020.toInt()
            depth[y * w + x] = 0.8f
        }
        val mask = CinematicRedesign.promptRegionMask(
            argb, w, h, 0.51f, 0.52f, depth
        )
        assertTrue(mask[31 * w + 41] > 0.7f)
        assertEquals(0f, mask[5 * w + 5], 0.001f)
        val area = CinematicMath.subjectStats(mask).areaFraction
        assertTrue(area in 0.05f..0.25f)
    }

    @Test
    fun flowAlignsMovingMaskWithoutGhost() {
        val w = 96; val h = 64
        fun luma(left: Int): FloatArray {
            val out = FloatArray(w * h) { 0.15f }
            for (y in 18 until 46) for (x in left until left + 22) {
                out[y * w + x] = 0.9f
            }
            return out
        }
        val centerMask = rectMask(w, h, 40, 18, 62, 46)
        val pastMask = rectMask(w, h, 34, 18, 56, 46)
        val futureMask = rectMask(w, h, 46, 18, 68, 46)
        val window = listOf(
            CinematicRedesign.TemporalFrame(pastMask, luma(34), w, h, 0),
            CinematicRedesign.TemporalFrame(centerMask, luma(40), w, h, 33_000),
            CinematicRedesign.TemporalFrame(futureMask, luma(46), w, h, 66_000)
        )
        val out = CinematicRedesign.flowAlignedBidirectionalMask(window, 1)
        assertTrue(out[32 * w + 51] > 0.8f)
        // No ghost at past-only or future-only positions.
        assertTrue(out[32 * w + 36] < 0.35f)
        assertTrue(out[32 * w + 66] < 0.35f)
        val flicker = CinematicRedesign.compensatedFlicker(
            pastMask, centerMask, luma(34), luma(40), w, h
        )
        assertTrue(flicker < 0.08f)
    }

    @Test
    fun trimapTilesAndCropMergeOnlyUncertainBand() {
        val w = 120; val h = 90
        val base = FloatArray(w * h) { 0.02f }
        for (y in 25 until 65) for (x in 40 until 80) {
            base[y * w + x] = if (x in 48 until 72) 0.98f else 0.5f
        }
        val trimap = CinematicRedesign.trimap(base)
        assertEquals(
            CinematicRedesign.TrimapClass.FOREGROUND,
            trimap[45 * w + 60]
        )
        assertEquals(
            CinematicRedesign.TrimapClass.UNKNOWN,
            trimap[45 * w + 44]
        )
        val tiles = CinematicRedesign.uncertainTiles(base, w, h, 64, 2)
        assertTrue(tiles.isNotEmpty())
        val rect = CinematicRedesign.Rect(40, 25, 80, 65)
        val refined = FloatArray(rect.width * rect.height) { 0.9f }
        val merged = CinematicRedesign.mergeRefinedCrop(
            base, w, h, refined, rect.width, rect.height, rect
        )
        // Confident interior barely moves; uncertain edge is refined.
        assertTrue(merged[45 * w + 60] > 0.95f)
        assertTrue(merged[45 * w + 44] > 0.55f)
        assertEquals(0.02f, merged[5 * w + 5], 0.001f)
    }

    @Test
    fun guidedFilterSnapsMatteToImageEdge() {
        val w = 64; val h = 32
        val guide = FloatArray(w * h) { if (it % w < 32) 0.1f else 0.9f }
        val input = FloatArray(w * h) {
            val x = it % w
            when {
                x < 26 -> 0f
                x > 38 -> 1f
                else -> (x - 26) / 12f
            }
        }
        val out = CinematicRedesign.guidedFilter(guide, input, w, h, 4, 0.0005f)
        assertTrue(out[16 * w + 29] < input[16 * w + 29])
        assertTrue(out[16 * w + 35] > input[16 * w + 35])
    }

    @Test
    fun depthAlignmentFocusAndCoc() {
        val depth = FloatArray(100) { it / 100f }
        val mask = FloatArray(100) { if (it in 60 until 80) 1f else 0f }
        val focus = CinematicRedesign.focusDisparity(depth, mask)
        assertTrue(focus in 0.65f..0.75f)
        val coc = CinematicRedesign.circleOfConfusion(depth, mask, focus, 1.4f)
        // Subject pinned sharp; far background blurred; same-depth
        // background nearly sharp.
        assertTrue(coc[70] < 0.05f)
        assertTrue(coc[5] > 0.7f)
        assertTrue(coc[72] < 0.05f)
        val stoppedDown = CinematicRedesign.circleOfConfusion(
            depth, mask, focus, 16f
        )
        assertTrue(stoppedDown[5] < coc[5] * 0.25f)
        val (aligned, alignment) = CinematicRedesign.alignDepth(
            FloatArray(100) { it / 50f },
            CinematicRedesign.normaliseDepth(depth)
        )
        assertTrue(alignment.scale in 0.72f..1.38f)
        assertTrue(aligned.all { it in 0f..1f })
    }

    @Test
    fun apertureMappingRoundTrips() {
        for (f in listOf(1.4f, 2.8f, 5.6f, 16f)) {
            val intensity = CinematicRedesign.apertureToIntensity(f)
            val back = CinematicRedesign.intensityToAperture(intensity)
            assertEquals(f, back, 0.05f)
        }
        assertTrue(
            CinematicRedesign.apertureToMaxCocPx(1.4f) >
                CinematicRedesign.apertureToMaxCocPx(16f) * 8f
        )
    }

    @Test
    fun rackFocusMovesSmoothlyWithoutJump() {
        val rack = CinematicRedesign.RackFocus(0.3f)
        var previous = rack.value
        repeat(30) {
            val value = rack.update(0.8f)
            assertTrue(abs(value - previous) < 0.08f)
            previous = value
        }
        assertTrue(rack.value > 0.72f)
    }

    @Test
    fun metricsIoUBoundaryAndEmptyRoom() {
        val w = 40; val h = 40
        val truth = rectMask(w, h, 10, 10, 30, 30)
        val predicted = rectMask(w, h, 11, 10, 31, 30)
        assertTrue(CinematicRedesign.maskIoU(predicted, truth) > 0.85f)
        val (f1, distance) = CinematicRedesign.boundaryMetrics(
            predicted, truth, w, h, tolerancePx = 2
        )
        assertTrue(f1 > 0.9f)
        assertTrue(distance < 1.5f)
        assertEquals(
            1f,
            CinematicRedesign.maskIoU(FloatArray(16), FloatArray(16)),
            0.001f
        )
    }

    @Test
    fun depthModelPinnedAndLicensedSmallOnly() {
        assertEquals(27_258_801L, CinematicDepth.MODEL_BYTES)
        assertEquals(64, CinematicDepth.MODEL_SHA256.length)
        assertTrue(CinematicDepth.MODEL_URL.contains("/resolve/4472b736"))
        assertTrue(CinematicDepth.MODEL_URL.endsWith("model_quantized.onnx"))
        assertTrue(CinematicDepth.MODEL_NAME.contains("Small"))
    }

    @Test
    fun packedMaskCarriesLayersFlipped() {
        val mask = floatArrayOf(1f, 0f, 0f, 0f)
        val coc = floatArrayOf(0f, 1f, 0f, 0f)
        val bytes = CinematicMath.packedMaskToGlBytes(
            mask, coc, null, null, 2, 2
        )
        // Top row of mask becomes last GL row.
        assertEquals(255.toByte(), bytes[8])
        assertEquals(0.toByte(), bytes[9])
        assertEquals(255.toByte(), bytes[13])
    }
}

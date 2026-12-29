package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CinematicTwoStageTest {
    @Test
    fun previewQueueOnlyReturnsExactTimestamp() {
        val queue = CinematicTwoStage.PreviewFrameQueue<String>(4)
        queue.offer(100L, 1, "a")
        queue.offer(133L, 1, "b")
        queue.offer(166L, 1, "c")
        assertNull(queue.takeExact(150L, 1))
        assertEquals("b", queue.takeExact(133L, 1)?.value)
        assertNull(queue.takeExact(133L, 1))
        assertEquals(listOf(100L, 166L), queue.timestamps())
    }

    @Test
    fun previewQueueEvictsOldestBeyondFour() {
        val queue = CinematicTwoStage.PreviewFrameQueue<Int>(4)
        val evicted = mutableListOf<Int>()
        for (i in 0 until 6) {
            evicted += queue.offer(i * 33L, 7, i).map { it.value }
        }
        assertEquals(listOf(0, 1), evicted)
        assertEquals(4, queue.size)
        assertNull(queue.takeExact(0L, 7))
        assertEquals(5, queue.takeExact(165L, 7)?.value)
    }

    @Test
    fun bidirectionalFillsOneFrameHoleFromBothSides() {
        val w = 8
        val h = 8
        fun frame(value: Float, ts: Long) = CinematicTwoStage.MaskFrame(
            FloatArray(w * h) { value }, w, h, ts
        )
        val window = listOf(
            frame(0.95f, 0), frame(0.95f, 33), frame(0.05f, 66),
            frame(0.95f, 99), frame(0.95f, 132)
        )
        val out = CinematicTwoStage.bidirectionalMask(window, 2)
        assertTrue(out.all { it > 0.55f })
    }

    @Test
    fun bidirectionalEmptyRoomStaysEmpty() {
        val w = 16
        val h = 16
        val window = (0 until 5).map { i ->
            CinematicTwoStage.MaskFrame(
                FloatArray(w * h) { 0.03f }, w, h, i * 33L
            )
        }
        val out = CinematicTwoStage.bidirectionalMask(window, 2)
        assertTrue(out.all { it == 0f })
    }

    @Test
    fun bidirectionalFastMoveDoesNotDragGhost() {
        val w = 12
        val h = 4
        fun frame(left: Boolean, ts: Long): CinematicTwoStage.MaskFrame {
            val mask = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val inside = if (left) x < 4 else x >= 8
                mask[y * w + x] = if (inside) 0.97f else 0.02f
            }
            return CinematicTwoStage.MaskFrame(mask, w, h, ts)
        }
        // Centre is the first frame after a fast move to the right.
        val window = listOf(
            frame(true, 0), frame(true, 33), frame(false, 66),
            frame(false, 99), frame(false, 132)
        )
        val out = CinematicTwoStage.bidirectionalMask(window, 2)
        // Old left position must not remain a solid ghost.
        assertTrue(out[0] < 0.35f)
        assertTrue(out[w - 1] > 0.8f)
    }

    @Test
    fun tapSelectsOnlyOneOfTwoPeople() {
        val w = 40
        val h = 20
        val mask = FloatArray(w * h)
        for (y in 4 until 16) {
            for (x in 4 until 12) mask[y * w + x] = 0.95f
            for (x in 28 until 36) mask[y * w + x] = 0.95f
        }
        val left = CinematicTwoStage.selectSubject(mask, w, h, 0.20f, 0.5f)
        assertTrue(left.found)
        assertTrue(left.mask[10 * w + 8] > 0.9f)
        assertEquals(0f, left.mask[10 * w + 32], 0.001f)

        val right = CinematicTwoStage.selectSubject(mask, w, h, 0.80f, 0.5f)
        assertTrue(right.found)
        assertEquals(0f, right.mask[10 * w + 8], 0.001f)
        assertTrue(right.mask[10 * w + 32] > 0.9f)
    }

    @Test
    fun tapNearSubjectStillSelectsItAndNoiseIsRejected() {
        val w = 40
        val h = 20
        val mask = FloatArray(w * h)
        for (y in 4 until 16) for (x in 16 until 24) mask[y * w + x] = 0.9f
        mask[2 * w + 2] = 0.99f
        val selected = CinematicTwoStage.selectSubject(mask, w, h, 0.62f, 0.5f)
        assertTrue(selected.found)
        assertTrue(selected.mask[10 * w + 20] > 0.85f)
        assertEquals(0f, selected.mask[2 * w + 2], 0.001f)

        val noiseOnly = FloatArray(w * h)
        noiseOnly[10 * w + 20] = 0.99f
        assertFalse(
            CinematicTwoStage.selectSubject(noiseOnly, w, h, 0.5f, 0.5f).found
        )
    }

    @Test
    fun fusionFillsPrimaryCollapseFromSecondary() {
        // MODNet collapsed (empty), Selfie still sees the legs.
        val primary = FloatArray(4 * 4)
        val secondary = FloatArray(2 * 2) { 0.9f }
        val fused = CinematicTwoStage.fuseMax(primary, 4, 4, secondary, 2, 2)
        assertTrue(fused.all { it > 0.85f })
        // Primary detail is never lowered by the secondary.
        val detailed = FloatArray(4 * 4) { 0.95f }
        val kept = CinematicTwoStage.fuseMax(
            detailed, 4, 4, FloatArray(2 * 2), 2, 2
        )
        assertTrue(kept.all { it == 0.95f })
    }

    @Test
    fun renderPercentAndFrameEstimate() {
        assertEquals(0, CinematicTwoStage.renderPercent(0, 300))
        assertEquals(50, CinematicTwoStage.renderPercent(150, 300))
        assertEquals(100, CinematicTwoStage.renderPercent(400, 300))
        assertEquals(300L, CinematicTwoStage.estimatedFrames(10_000_000L, 30f))
    }

    @Test
    fun previewCleanupRemovesBeddingBlobKeepsPerson() {
        val w = 100
        val h = 100
        val mask = FloatArray(w * h)
        // Person: solid component, 20x40.
        for (y in 20 until 60) for (x in 40 until 60) mask[y * w + x] = 0.95f
        // Bedding blob: small soft component away from the person.
        for (y in 80 until 86) for (x in 5 until 15) mask[y * w + x] = 0.55f
        // Soft furniture wash with no solid core.
        for (y in 70 until 95) for (x in 70 until 95) mask[y * w + x] = 0.35f
        val cleaned = CinematicTwoStage.cleanPreviewMask(mask, w, h)
        assertTrue(cleaned.found)
        assertTrue(cleaned.mask[40 * w + 50] > 0.9f)
        assertEquals(0f, cleaned.mask[82 * w + 10], 0.001f)
        assertEquals(0f, cleaned.mask[82 * w + 82], 0.001f)
        // No-seed selection goes through the same cleanup.
        val noSeed = CinematicTwoStage.selectSubject(
            mask, w, h, null, null, previewCleanup = true
        )
        assertTrue(noSeed.found)
        assertEquals(0f, noSeed.mask[82 * w + 10], 0.001f)
    }

    @Test
    fun previewCleanupKeepsTwoPeopleAndRejectsSoftNoise() {
        val w = 100
        val h = 100
        val mask = FloatArray(w * h)
        for (y in 20 until 60) {
            for (x in 10 until 28) mask[y * w + x] = 0.95f
            for (x in 70 until 88) mask[y * w + x] = 0.92f
        }
        val cleaned = CinematicTwoStage.cleanPreviewMask(mask, w, h)
        assertTrue(cleaned.found)
        assertTrue(cleaned.mask[40 * w + 18] > 0.9f)
        assertTrue(cleaned.mask[40 * w + 78] > 0.9f)

        val noise = FloatArray(w * h) { 0.30f }
        assertFalse(CinematicTwoStage.cleanPreviewMask(noise, w, h).found)
        assertTrue(
            CinematicMath.subjectWeak(CinematicMath.subjectStats(noise))
        )
    }

    @Test
    fun previewCalibrationSuppressesSoftBand() {
        val mask = floatArrayOf(0.10f, 0.35f, 0.60f, 0.95f)
        val out = CinematicMath.calibratePreviewMask(mask)
        assertEquals(0f, out[0], 0.001f)
        assertTrue(out[1] < 0.30f)
        // Moving subject mid-probabilities must survive calibration.
        assertTrue(out[2] > 0.55f)
        assertTrue(out[3] > 0.95f)
    }

    @Test
    fun previewCleanupKeepsFragmentedMovingSubject() {
        val w = 100
        val h = 100
        val mask = FloatArray(w * h)
        // Torso.
        for (y in 20 until 60) for (x in 40 until 60) mask[y * w + x] = 0.90f
        // Moving arm: diagonal, lower probability, separated by a
        // two-texel gap from the torso (motion fragmentation).
        for (i in 0 until 14) {
            mask[(30 + i) * w + 62 + i] = 0.55f
            mask[(30 + i) * w + 63 + i] = 0.55f
        }
        // Distant bedding blob must still be removed.
        for (y in 85 until 91) for (x in 5 until 15) mask[y * w + x] = 0.55f
        val cleaned = CinematicTwoStage.cleanPreviewMask(mask, w, h)
        assertTrue(cleaned.found)
        assertTrue(cleaned.mask[40 * w + 50] > 0.85f)
        assertTrue(cleaned.mask[36 * w + 68] > 0.4f)
        assertEquals(0f, cleaned.mask[87 * w + 10], 0.001f)
    }

    @Test
    fun offlineNoSeedMaskIsNotPreviewCleaned() {
        val w = 40
        val h = 40
        val mask = FloatArray(w * h)
        for (y in 10 until 30) for (x in 10 until 30) mask[y * w + x] = 0.9f
        // Small fused-matte detail far from the torso: offline render
        // keeps the authoritative matte, preview cleanup would drop it.
        mask[2 * w + 2] = 0.8f
        val selected = CinematicTwoStage.selectSubject(mask, w, h, null, null)
        assertTrue(selected.found)
        assertEquals(0.8f, selected.mask[2 * w + 2], 0.001f)
    }
}

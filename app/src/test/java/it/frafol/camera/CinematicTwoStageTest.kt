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
    fun maskToGlBytesFlipsRowsForGlUpload() {
        // Asymmetric matte: head (narrow) at top, torso (wide) at
        // bottom, bitmap order. GL v=0 is frame bottom, so the
        // first uploaded row must be the mask's last row. The
        // offline renderer uploaded unflipped and rendered the
        // silhouette vertically flipped (field report 2026-12-29).
        val w = 4
        val h = 3
        val mask = floatArrayOf(
            0f, 1f, 1f, 0f, // top: head
            0f, 0.5f, 0.5f, 0f, // neck
            1f, 1f, 1f, 1f // bottom: torso
        )
        val bytes = CinematicMath.maskToGlBytes(mask, w, h)
        assertEquals(w * h, bytes.size)
        // First GL row (frame bottom) = torso, fully subject.
        for (x in 0 until w) assertEquals(255, bytes[x].toInt() and 0xFF)
        // Last GL row (frame top) = head, subject only in middle.
        assertEquals(0, bytes[2 * w].toInt() and 0xFF)
        assertEquals(255, bytes[2 * w + 1].toInt() and 0xFF)
        assertEquals(255, bytes[2 * w + 2].toInt() and 0xFF)
        assertEquals(0, bytes[2 * w + 3].toInt() and 0xFF)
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

    @Test
    fun offlineWindowRendersOldestOnceLookaheadArrives() {
        val lookahead = CinematicTwoStage.POST_LOOKAHEAD_FRAMES
        // Not enough future context yet: wait, do not render newest.
        assertNull(
            CinematicTwoStage.nextOfflineRenderIndex(
                List(lookahead) { false }, force = false
            )
        )
        // Oldest frame now has full future context.
        assertEquals(
            0,
            CinematicTwoStage.nextOfflineRenderIndex(
                List(lookahead + 1) { false }, force = false
            )
        )
        // Rendered past context is skipped, order stays oldest-first.
        assertEquals(
            2,
            CinematicTwoStage.nextOfflineRenderIndex(
                listOf(true, true, false, false, false, false),
                force = false
            )
        )
        // EOS force renders the tail with partial future context.
        assertEquals(
            0,
            CinematicTwoStage.nextOfflineRenderIndex(
                listOf(false), force = true
            )
        )
        assertNull(
            CinematicTwoStage.nextOfflineRenderIndex(
                listOf(true, true), force = true
            )
        )
        // Recycling keeps lookahead past frames, never unrendered ones.
        assertEquals(
            1,
            CinematicTwoStage.offlineRecycleCount(
                listOf(true, true, true, true, false), force = false
            )
        )
        assertEquals(
            0,
            CinematicTwoStage.offlineRecycleCount(
                listOf(false, false), force = false
            )
        )
        assertEquals(
            2,
            CinematicTwoStage.offlineRecycleCount(
                listOf(true, true, true, true, true), force = false
            )
        )
        assertEquals(
            3,
            CinematicTwoStage.offlineRecycleCount(
                listOf(true, true, true), force = true
            )
        )
    }

    @Test
    fun offlineSlotPoolSimulationNeverExhaustsOrDropsFrames() {
        // Simulates the service loop: decoder produces a frame only
        // when a slot is free (backpressure flush first), each frame
        // is masked into its slot, flushReady renders oldest-first
        // through a capacity-limited encoder that must be drained
        // before queueing another frame, EOS force-flushes the tail.
        // Regression: the old centre choice exhausted the pool at
        // frame 7 and rendered out of order.
        class FakeSlot(var frame: Int = -1, var rendered: Boolean = false)

        for (total in listOf(1, 2, 3, 4, 7, 8, 30, 300, 3000)) {
            val pool = ArrayDeque<FakeSlot>()
            repeat(CinematicTwoStage.POST_SLOT_POOL_SIZE) {
                pool.addLast(FakeSlot())
            }
            val window = ArrayDeque<FakeSlot>()
            val order = mutableListOf<Int>()
            var encoderQueued = 0
            val encoderCapacity = 2
            var encoderDrains = 0
            var maxWindow = 0

            fun flush(force: Boolean) {
                while (true) {
                    val flags = window.map { it.rendered }
                    val index = CinematicTwoStage
                        .nextOfflineRenderIndex(flags, force)
                    if (index != null) {
                        // Drain-before-swap contract of renderSlot.
                        if (encoderQueued >= encoderCapacity) {
                            encoderQueued = 0
                            encoderDrains++
                        }
                        val slot = window.elementAt(index)
                        slot.rendered = true
                        order += slot.frame
                        encoderQueued++
                        assertTrue(encoderQueued <= encoderCapacity)
                        continue
                    }
                    val recycle = CinematicTwoStage
                        .offlineRecycleCount(flags, force)
                    repeat(recycle) { pool.addLast(window.removeFirst()) }
                    break
                }
            }

            for (frame in 0 until total) {
                // Decoder backpressure: flush before releasing the
                // next decoded frame; a slot must be available.
                if (pool.isEmpty()) flush(force = false)
                assertTrue(
                    "pool exhausted at frame $frame of $total",
                    pool.isNotEmpty()
                )
                val slot = pool.removeFirst()
                slot.frame = frame
                slot.rendered = false
                window.addLast(slot)
                if (window.size > maxWindow) maxWindow = window.size
                flush(force = false)
            }
            flush(force = true)

            assertEquals(
                "every frame rendered exactly once, in order",
                (0 until total).toList(), order
            )
            assertTrue(window.isEmpty())
            assertEquals(
                CinematicTwoStage.POST_SLOT_POOL_SIZE, pool.size
            )
            assertTrue(
                "window stays bounded by past+centre+future",
                maxWindow <= CinematicTwoStage.POST_LOOKAHEAD_FRAMES * 2 + 1
            )
            if (total > encoderCapacity) {
                assertTrue("encoder was drained", encoderDrains > 0)
            }
        }
    }
}

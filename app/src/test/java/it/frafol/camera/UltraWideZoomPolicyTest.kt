package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UltraWideZoomPolicyTest {
    private fun route(
        enabled: Boolean = true, supported: Boolean = true,
        native: Boolean = true, zoom: Float, alternative: Boolean = false
    ) = UltraWideZoomPolicy.route(enabled, supported, native, zoom, alternative)

    @Test
    fun offIsNativeIdentical() {
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(enabled = false, zoom = 0.6f))
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(enabled = false, zoom = 3f))
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(supported = false, zoom = 0.6f))
    }

    @Test
    fun alternativeOnlyBelowOne() {
        assertEquals(UltraWideZoomPolicy.Route.ULTRA_WIDE_ALTERNATIVE, route(zoom = 0.6f))
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(zoom = 1f))
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(zoom = 3f))
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(zoom = 10f))
    }

    @Test
    fun crossingOneHasHysteresis() {
        assertEquals(
            UltraWideZoomPolicy.Route.ULTRA_WIDE_ALTERNATIVE,
            route(zoom = 1.0f, alternative = true)
        )
        assertEquals(
            UltraWideZoomPolicy.Route.NATIVE,
            route(zoom = 1.02f, alternative = true)
        )
        assertEquals(UltraWideZoomPolicy.Route.NATIVE, route(zoom = 0.995f))
    }

    private fun spec(kind: String, w: Int, h: Int, format: String) =
        UltraWideZoomPolicy.OutputSpec(kind, w, h, format)

    @Test
    fun sessionCandidatesShrinkStillThenPreviewWithoutParamsFirst() {
        val preview = spec("PREVIEW_RECORD", 1920, 1440, "PRIVATE")
        val still = spec("STILL_JPEG", 4000, 3000, "JPEG")
        val candidates = UltraWideZoomPolicy.sessionCandidates(
            logicalId = "4", physicalId = "2",
            preferredPreview = preview,
            availablePreview = listOf(
                preview,
                spec("PREVIEW_RECORD", 1280, 960, "PRIVATE"),
                spec("PREVIEW_RECORD", 640, 480, "PRIVATE")
            ),
            preferredStill = still,
            availableStill = listOf(
                still,
                spec("STILL_JPEG", 1920, 1440, "JPEG"),
                spec("STILL_JPEG", 1280, 960, "JPEG")
            )
        )
        assertEquals(listOf(preview, still), candidates.first().outputs)
        assertTrue(!candidates.first().sessionParameters)
        // Second candidate keeps preview, shrinks JPEG.
        assertEquals(preview, candidates[1].outputs[0])
        assertTrue(candidates[1].outputs[1].area < still.area)
        // A smaller-preview candidate exists; params variant is last.
        assertTrue(candidates.any { it.outputs[0].width == 1280 })
        assertTrue(candidates.last().sessionParameters)
        assertTrue(candidates.size <= 8)
    }

    @Test
    fun rejectedCombinationIsNeverRetried() {
        val preview = spec("PREVIEW_RECORD", 1920, 1080, "PRIVATE")
        val rejected = UltraWideZoomPolicy.SessionCandidate(listOf(preview))
            .key("4", "2")
        val candidates = UltraWideZoomPolicy.sessionCandidates(
            logicalId = "4", physicalId = "2",
            preferredPreview = preview,
            availablePreview = listOf(
                preview, spec("PREVIEW_RECORD", 1280, 720, "PRIVATE")
            ),
            preferredStill = null,
            availableStill = emptyList(),
            rejectedKeys = setOf(rejected)
        )
        assertTrue(candidates.none { it.key("4", "2") == rejected })
        assertEquals(1280, candidates.first().outputs[0].width)
    }

    @Test
    fun sessionAttemptBudgetIsBounded() {
        assertEquals(1_200L, UltraWideZoomPolicy.attemptTimeoutMs(0L))
        assertEquals(400L, UltraWideZoomPolicy.attemptTimeoutMs(2_600L))
        assertEquals(0L, UltraWideZoomPolicy.attemptTimeoutMs(2_700L))
        assertEquals(0L, UltraWideZoomPolicy.attemptTimeoutMs(10_000L))
    }

    @Test
    fun noNativePathUnchanged() {
        assertEquals(
            UltraWideZoomPolicy.Route.EXISTING_PHYSICAL,
            route(native = false, zoom = 0.6f)
        )
        assertEquals(
            UltraWideZoomPolicy.Route.EXISTING_PHYSICAL,
            route(enabled = false, native = false, zoom = 3f)
        )
    }
}

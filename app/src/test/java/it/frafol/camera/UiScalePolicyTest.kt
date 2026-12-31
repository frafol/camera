package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UiScalePolicyTest {

    @Test
    fun standardIsDefaultAndOnlyIncreasesAreSelectable() {
        assertEquals(1.0f, UiScalePolicy.normalize(Float.NaN), 0f)
        assertEquals(1.0f, UiScalePolicy.normalize(0.5f), 0f)
        assertEquals(1.0f, UiScalePolicy.normalize(1.04f), 0f)
        assertEquals(1.1f, UiScalePolicy.normalize(1.06f), 0f)
        assertEquals(1.3f, UiScalePolicy.normalize(2f), 0f)
        assertEquals(listOf(100, 110, 120, 130), UiScalePolicy.OPTIONS.map(UiScalePolicy::percent))
    }

    @Test
    fun densityUsesStableNominalDpiNotSystemDisplaySize() {
        // 480 dpi nominal phone: standard density is 3.0 regardless of the
        // density Android currently reports for an enlarged display size.
        assertEquals(3.0f, UiScalePolicy.density(480, 1.0f)!!, 0.0001f)
        assertEquals(3.6f, UiScalePolicy.density(480, 1.2f)!!, 0.0001f)
        assertNull(UiScalePolicy.density(0, 1.0f))
        assertNull(UiScalePolicy.density(-1, 1.0f))
    }

    @Test
    fun systemWidthDpConvertsThroughPixels() {
        // Enlarged display size: Android reports 320dp at density 3.375 on a
        // 1080px-wide phone whose stable density is 3.0. In fixed dp the
        // panel is still the full 360dp, not a shrunken 320dp.
        assertEquals(360f, UiScalePolicy.widthDp(320, 3.375f, 3.0f), 0.001f)
        // App scale 120%: same pixels, fewer fixed dp across the screen.
        assertEquals(300f, UiScalePolicy.widthDp(320, 3.375f, 3.6f), 0.001f)
        assertEquals(320f, UiScalePolicy.widthDp(320, 0f, 3.0f), 0f)
    }
}

package it.frafol.camera

import org.junit.Assert.assertEquals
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

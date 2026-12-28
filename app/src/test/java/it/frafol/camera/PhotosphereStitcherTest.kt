package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class PhotosphereStitcherTest {

    @Test
    fun retryWidthsHalveDownToFloor() {
        // The three quality settings, then clamping at both ends.
        assertEquals(listOf(4096, 2048), PhotosphereStitcher.retryWidths(4096))
        assertEquals(listOf(6144, 3072, 2048), PhotosphereStitcher.retryWidths(6144))
        assertEquals(listOf(8192, 4096, 2048), PhotosphereStitcher.retryWidths(8192))
        assertEquals(listOf(2048), PhotosphereStitcher.retryWidths(2048))
        assertEquals(listOf(2048), PhotosphereStitcher.retryWidths(1024))
        assertEquals(listOf(8192, 4096, 2048), PhotosphereStitcher.retryWidths(16384))
        // Non-power-of-two requests still end exactly at the floor.
        assertEquals(listOf(5000, 2500, 2048), PhotosphereStitcher.retryWidths(5000))
        assertEquals(listOf(3000, 2048), PhotosphereStitcher.retryWidths(3000))
    }
}

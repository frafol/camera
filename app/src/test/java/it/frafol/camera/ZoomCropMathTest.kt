package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomCropMathTest {

    @Test
    fun ratioOneIsFullFrame() {
        assertEquals(
            ZoomCropMath.CropRect(0, 0, 4000, 3000),
            ZoomCropMath.centeredCrop(4000, 3000, 1f)
        )
    }

    @Test
    fun ratioTwoIsCenteredHalf() {
        assertEquals(
            ZoomCropMath.CropRect(1000, 750, 2000, 1500),
            ZoomCropMath.centeredCrop(4000, 3000, 2f)
        )
    }

    @Test
    fun subOneClampsToFullFrame() {
        assertEquals(
            ZoomCropMath.CropRect(0, 0, 4000, 3000),
            ZoomCropMath.centeredCrop(4000, 3000, 0.5f)
        )
    }

    @Test
    fun extremeRatioStaysInsideArray() {
        val crop = ZoomCropMath.centeredCrop(4000, 3000, 100f)
        assertEquals(40, crop.width)
        assertEquals(30, crop.height)
        assertEquals(1980, crop.left)
        assertEquals(1485, crop.top)
    }
}

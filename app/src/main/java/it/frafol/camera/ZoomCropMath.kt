package it.frafol.camera

/**
 * Centered SCALER_CROP_REGION math for API 28/29, where
 * CONTROL_ZOOM_RATIO (API 30+) does not exist. Digital zoom there is a
 * center crop of the sensor active array: at ratio r the crop keeps the
 * middle 1/r of each dimension. Ratios below 1 cannot widen past the
 * active array, so they clamp to the full frame.
 */
object ZoomCropMath {
    data class CropRect(val left: Int, val top: Int, val width: Int, val height: Int)

    fun centeredCrop(activeWidth: Int, activeHeight: Int, ratio: Float): CropRect {
        val r = ratio.coerceAtLeast(1f)
        val width = (activeWidth / r).toInt().coerceIn(1, activeWidth)
        val height = (activeHeight / r).toInt().coerceIn(1, activeHeight)
        return CropRect(
            left = (activeWidth - width) / 2,
            top = (activeHeight - height) / 2,
            width = width,
            height = height
        )
    }
}

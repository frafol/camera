package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class LensType(val label: String, val zoomFactor: Float) {
    ULTRAWIDE("0.5x", 0.5f),
    WIDE("1x", 1.0f),
    TELEPHOTO("3x", 3.0f)
}

data class CameraLens(
    val id: String,
    val zoomFactor: Float,
    val label: String,
    val type: LensType,
    val focalLength: Float,
    val minFocusDiopters: Float,
    /** Physical sensor diagonal in millimetres, used to normalize focal lengths across sensor sizes. */
    val sensorDiagonalMm: Float = 0f
)

data class BackCameraPlan(
    val logicalId: String?,
    val logicalMinZoom: Float,
    val logicalMaxZoom: Float,
    val lenses: List<CameraLens> = emptyList(),
    val lensIds: Map<LensType, String>,
    val lensZoomFactors: Map<LensType, Float> = emptyMap(),
    val physicalParentId: String? = null,
    val macroLens: LensType = LensType.ULTRAWIDE,
    val macroMinFocusDiopters: Float = 0f,
    val report: String
) {
    val continuousZoom: Boolean get() = logicalId != null
}

private data class BackInfo(
    val id: String,
    val focal: Float,
    val minZoom: Float,
    val maxZoom: Float,
    val minFocusDiopters: Float,
    val physical: Set<String>,
    val megaPixels: Float,
    val isDedicatedMacro: Boolean
)

object MultiCameraHelper {
    private const val TAG = "MultiCameraHelper"

    fun formatZoomLabel(factor: Float): String {
        val r = (factor * 10f).roundToInt() / 10f
        return if (r == r.toInt().toFloat()) "${r.toInt()}x" else "${r}x"
    }

    private fun zoomRange(c: CameraCharacteristics): Pair<Float, Float> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { return it.lower to it.upper }
        }
        val max = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        return 1f to max
    }

    private fun estimateMegaPixels(c: CameraCharacteristics): Float {
        val array = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return 0f
        return (array.width.toLong() * array.height.toLong()) / 1_000_000f
    }

    /** Ignore ToF/depth-only modules: they are useful for depth maps, not zoom lenses. */
    private fun isDepthOnlyCamera(c: CameraCharacteristics): Boolean {
        val capabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
        return CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in capabilities &&
            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in capabilities
    }

    /**
     * Physical focal lengths cannot be compared directly across phone cameras: the
     * ultra-wide, main and periscope sensors have different physical dimensions.
     * Normalize each focal length by its sensor diagonal to estimate the relative
     * field-of-view/zoom factor (Camera2 reports focal length in physical mm).
     */
    private fun sensorDiagonalMm(c: CameraCharacteristics): Float {
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val diagonal = sqrt(size.width * size.width + size.height * size.height)
        return diagonal.takeIf { it.isFinite() && it > 0f } ?: 0f
    }

    /**
     * Equivalent focal length per sensor diagonal. Prefer the physical sensor size;
     * if a vendor withholds it, use Camera2's intrinsic calibration (pixel units)
     * normalized by the pixel-array diagonal. This avoids mistaking a raw 1.8/6.7 mm
     * focal-length ratio for the actual ~0.5x field-of-view ratio on phones such as S20 Ultra.
     */
    private fun normalizedFocal(
        focal: Float,
        diagonalMm: Float,
        intrinsic: FloatArray?,
        pixelArray: Size?
    ): Float {
        if (diagonalMm > 0f) return focal / diagonalMm
        if (intrinsic != null && intrinsic.size >= 2 && pixelArray != null &&
            intrinsic[0] > 0f && intrinsic[1] > 0f && pixelArray.width > 0 && pixelArray.height > 0
        ) {
            val focalPixels = sqrt(intrinsic[0] * intrinsic[1])
            val diagonalPixels = sqrt(
                pixelArray.width.toFloat() * pixelArray.width +
                    pixelArray.height.toFloat() * pixelArray.height
            )
            if (diagonalPixels > 0f && focalPixels.isFinite() && diagonalPixels.isFinite()) {
                return focalPixels / diagonalPixels
            }
        }
        return 0f
    }

    private fun normalizedFocal(c: CameraCharacteristics, focal: Float): Float = normalizedFocal(
        focal = focal,
        diagonalMm = sensorDiagonalMm(c),
        intrinsic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
            c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) else null,
        pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
    )

    private fun lensTypeFromFactor(factor: Float): LensType = when {
        factor < 0.88f -> LensType.ULTRAWIDE
        factor > 1.35f -> LensType.TELEPHOTO
        else -> LensType.WIDE
    }

    fun analyze(
        context: Context,
        availableCameraInfos: List<CameraInfo> = emptyList(),
        profile: DeviceProfile? = null,
        excludedIds: Set<String> = emptySet()
    ): BackCameraPlan {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val report = StringBuilder()
        val backs = mutableListOf<BackInfo>()

        // Camera2 is the source of truth for logical multi-camera groups. Do not
        // require the logical ID to also appear in CameraX's initial selector list:
        // some OEM CameraX extensions expose only a subset while Camera2 still
        // reports the logical parent and its physical children.
        val cameraXBackIds = availableCameraInfos.mapNotNull { info ->
            try {
                val c2 = Camera2CameraInfo.from(info)
                if (c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    c2.cameraId
                } else null
            } catch (_: Exception) { null }
        }.toSet()

        try {
            report.append("Visible Camera2 IDs: ${manager.cameraIdList.joinToString()}\n")
            report.append("CameraX back IDs: ${cameraXBackIds.joinToString().ifBlank { "none" }}\n")
            for (id in manager.cameraIdList) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                    if (isDepthOnlyCamera(c)) {
                        report.append("• ID $id: depth-only camera ignored for zoom-lens selection\n")
                        continue
                    }
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val (zMin, zMax) = zoomRange(c)
                    val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val phys = c.physicalCameraIds
                    val mp = estimateMegaPixels(c)
                    val isMacro = phys.isEmpty() && mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f
                    val sensorSize = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        ?.filter { it.upper >= 30 }
                        ?.joinToString { "${it.lower}-${it.upper}" }
                        .orEmpty()

                    backs += BackInfo(id, focal, zMin, zMax, minFocus, phys, mp, isMacro)
                    val minDistCm = if (minFocus > 0.01f) String.format(Locale.US, "%.1f cm", 100f / minFocus) else tr("fixed focus")
                    val sensorSizeLabel = sensorSize?.let {
                        String.format(Locale.US, "%.1f×%.1f mm", it.width, it.height)
                    } ?: "? mm"
                    report.append(
                        String.format(
                            Locale.US,
                            "• ID %s: %.1f MP, focal %.2f mm, sensor %s, zoom %.1f–%.1fx, AE FPS [%s], minFocus %s, physical [%s]\n",
                            id, mp, focal, sensorSizeLabel, zMin, zMax, fpsRanges.ifBlank { "?" }, minDistCm, phys.joinToString()
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "ID $id not readable", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera2 scan error", e)
        }

        val logicalCandidates = backs.filter { info ->
            info.id !in excludedIds &&
                info.physical.size >= 2 &&
                info.minZoom < 0.95f
        }
        report.append(
            "Camera2 logical candidates: " +
                (logicalCandidates.joinToString { candidate ->
                    "${candidate.id} [physical=${candidate.physical.joinToString()}]"
                }.ifBlank { "none" }) + "\n"
        )
        val logical = logicalCandidates.maxByOrNull {
            it.maxZoom / it.minZoom.coerceAtLeast(0.1f)
        }

        data class RawSensor(
            val id: String,
            val focal: Float,
            val intrinsic: Float,
            val mp: Float,
            val diopters: Float,
            val sensorDiagonalMm: Float,
            val normalizedFocal: Float
        )
        val rawSensors = mutableListOf<RawSensor>()
        var physicalParentId: String? = null

        if (logical != null && availableCameraInfos.isNotEmpty()) {
            val logicalInfo = availableCameraInfos.firstOrNull { info ->
                try { Camera2CameraInfo.from(info).cameraId == logical.id } catch (_: Exception) { false }
            }
            logicalInfo?.physicalCameraInfos.orEmpty().forEach { physicalInfo ->
                try {
                    val c2 = Camera2CameraInfo.from(physicalInfo)
                    val id = c2.cameraId
                    val capabilities = c2.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    if (capabilities != null &&
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT in capabilities &&
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE !in capabilities
                    ) return@forEach
                    val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                        ?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000f } ?: 0f
                    val diopters = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val physicalSize = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    val diagonal = physicalSize?.let {
                        sqrt(it.width * it.width + it.height * it.height)
                    } ?: 0f
                    val pixelArray = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                    val intrinsic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                        c2.getCameraCharacteristic(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) else null
                    val normalized = normalizedFocal(focal, diagonal, intrinsic, pixelArray)
                    if (focal > 0f && !(mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f)) {
                        rawSensors += RawSensor(id, focal, physicalInfo.intrinsicZoomRatio, mp, diopters, diagonal, normalized)
                    }
                } catch (_: Exception) {}
            }
            if (rawSensors.size >= 2) physicalParentId = logical.id
        }

        if (rawSensors.size < 2 && logical != null && logical.physical.size >= 2) {
            rawSensors.clear()
            logical.physical.forEach { pid ->
                try {
                    val c = manager.getCameraCharacteristics(pid)
                    if (isDepthOnlyCamera(c)) return@forEach
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = estimateMegaPixels(c)
                    val diopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val diagonal = sensorDiagonalMm(c)
                    val normalized = normalizedFocal(c, focal)
                    if (focal > 0f && !(mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f)) {
                        rawSensors += RawSensor(pid, focal, 0f, mp, diopters, diagonal, normalized)
                    }
                } catch (_: Exception) {}
            }
            if (rawSensors.size >= 2) physicalParentId = logical.id
        }

        if (rawSensors.size < 2) {
            rawSensors.clear()
            physicalParentId = null
            backs.filter {
                it.id !in excludedIds &&
                    it.focal > 0f && !it.isDedicatedMacro && it.physical.isEmpty()
            }.forEach { b ->
                try {
                    val characteristics = manager.getCameraCharacteristics(b.id)
                    rawSensors += RawSensor(
                        b.id, b.focal, 0f, b.megaPixels, b.minFocusDiopters,
                        sensorDiagonalMm(characteristics), normalizedFocal(characteristics, b.focal)
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "Could not read sensor characteristics for ${b.id}", e)
                }
            }
        }

        if (rawSensors.isEmpty()) {
            backs.filter { it.id !in excludedIds && it.focal > 0f && !it.isDedicatedMacro }
                .maxByOrNull { it.megaPixels }?.let { b ->
                    try {
                        val characteristics = manager.getCameraCharacteristics(b.id)
                        rawSensors += RawSensor(
                            b.id, b.focal, 1f, b.megaPixels, b.minFocusDiopters,
                            sensorDiagonalMm(characteristics), normalizedFocal(characteristics, b.focal)
                        )
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not read fallback sensor characteristics for ${b.id}", e)
                    }
                }
        }

        // Main/wide lenses are usually the highest-resolution camera in the normal
        // focal-length band. Extend the band to cover high-resolution 1/1.3-inch
        // sensors whose reported physical focal length can be above 6.5 mm.
        val wideSensor = rawSensors
            .filter { it.focal in 2.8f..8.5f }
            .maxByOrNull { it.mp }
            ?: rawSensors.maxByOrNull { it.mp }
        val wideFocal = wideSensor?.focal ?: 0f
        val wideNormalizedFocal = wideSensor?.normalizedFocal ?: 0f
        val ratiosInformative = rawSensors.any { it.intrinsic > 0f && it.intrinsic.isFinite() && (it.intrinsic < 0.88f || it.intrinsic > 1.28f) }

        val detectedLenses = rawSensors.map { s ->
            val normalizedFactor = if (wideNormalizedFocal > 0f && s.normalizedFocal > 0f) {
                s.normalizedFocal / wideNormalizedFocal
            } else 0f
            val rawFactor = when {
                s.id == wideSensor?.id -> 1.0f
                normalizedFactor > 0f && normalizedFactor.isFinite() -> normalizedFactor
                ratiosInformative && s.intrinsic > 0f && s.intrinsic.isFinite() -> s.intrinsic
                wideFocal > 0f && s.focal > 0f -> s.focal / wideFocal
                else -> 1.0f
            }.coerceAtLeast(0.1f)

            val type = lensTypeFromFactor(rawFactor)
            val finalFactor = when {
                type == LensType.ULTRAWIDE && TransitionTuning.ultraFactor > 0f -> TransitionTuning.ultraFactor
                type == LensType.TELEPHOTO && TransitionTuning.teleFactor > 0f && rawFactor < 4.0f -> TransitionTuning.teleFactor
                else -> (rawFactor * 10f).roundToInt() / 10f
            }
            CameraLens(
                id = s.id,
                zoomFactor = finalFactor,
                label = formatZoomLabel(finalFactor),
                type = type,
                focalLength = s.focal,
                minFocusDiopters = s.diopters,
                sensorDiagonalMm = s.sensorDiagonalMm
            )
        }
            .sortedBy { it.zoomFactor }
            .fold(mutableListOf<CameraLens>()) { acc, lens ->
                if (acc.none { abs(it.zoomFactor - lens.zoomFactor) < 0.08f }) acc.add(lens)
                acc
            }

        val lensIds = mutableMapOf<LensType, String>()
        val lensZoomFactors = mutableMapOf<LensType, Float>()
        detectedLenses.forEach { lens ->
            if (!lensIds.containsKey(lens.type)) {
                lensIds[lens.type] = lens.id
                lensZoomFactors[lens.type] = lens.zoomFactor
            }
        }

        if (profile != null && profile.physicalIds.isNotEmpty()) {
            lensIds.putAll(profile.physicalIds)
            if (physicalParentId == null && profile.physicalIds.size >= 2 && logical != null) physicalParentId = logical.id
        }

        var bestMacroLens = if (lensIds.containsKey(LensType.ULTRAWIDE)) LensType.ULTRAWIDE else LensType.WIDE
        var bestDiopters = 0f
        detectedLenses.forEach { lens ->
            if (lens.minFocusDiopters > bestDiopters) {
                bestDiopters = lens.minFocusDiopters
                bestMacroLens = lens.type
            }
        }
        if (bestDiopters <= 0f) {
            bestDiopters = backs.firstOrNull { it.id == logical?.id }?.minFocusDiopters ?: 10f
        }

        if (detectedLenses.isNotEmpty()) {
            report.append("Detected lenses: ")
                .append(detectedLenses.joinToString { lens ->
                    val sensorSize = lens.sensorDiagonalMm.takeIf { it > 0f }
                        ?.let { String.format(Locale.US, " sensor-diag %.1f mm", it) }.orEmpty()
                    val fps = try {
                        manager.getCameraCharacteristics(lens.id)
                            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                            ?.filter { it.upper >= 30 }
                            ?.joinToString { "${it.lower}-${it.upper}" }
                            .orEmpty()
                    } catch (_: Exception) { "" }
                    String.format(
                        Locale.US,
                        "%s ID=%s (%.2f mm%s, AE FPS [%s])",
                        lens.label, lens.id, lens.focalLength, sensorSize, fps.ifBlank { "n/a" }
                    )
                })
                .append('\n')
        }

        return BackCameraPlan(
            logicalId = logical?.id,
            logicalMinZoom = logical?.minZoom ?: 1f,
            logicalMaxZoom = logical?.maxZoom ?: 1f,
            lenses = detectedLenses,
            lensIds = lensIds,
            lensZoomFactors = lensZoomFactors,
            physicalParentId = physicalParentId,
            macroLens = bestMacroLens,
            macroMinFocusDiopters = bestDiopters,
            report = report.toString().trimEnd()
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun buildSelectorForLens(cameraId: String?, physicalCameraId: String? = null): CameraSelector {
        if (cameraId == null) return CameraSelector.DEFAULT_BACK_CAMERA
        val builder = CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .addCameraFilter { infos ->
                infos.filter { info ->
                    try { Camera2CameraInfo.from(info).cameraId == cameraId } catch (_: Exception) { false }
                }
            }
        if (physicalCameraId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setPhysicalCameraId(physicalCameraId)
        }
        return builder.build()
    }
}
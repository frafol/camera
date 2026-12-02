package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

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
    val cameraXAvailable: Boolean = true
)

data class BackCameraPlan(
    val logicalId: String?,
    val logicalMinZoom: Float,
    val logicalMaxZoom: Float,
    val lenses: List<CameraLens> = emptyList(),
    val lensIds: Map<LensType, String>,
    val lensZoomFactors: Map<LensType, Float> = emptyMap(),
    val logicalCoveredLensIds: Set<String> = emptySet(),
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
    val isAuxiliaryOrDepth: Boolean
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

    private fun isDepthOrLowResAux(c: CameraCharacteristics, mp: Float, physicalCount: Int): Boolean {
        if (physicalCount > 0) return false
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val hasBackward = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
        val hasDepth = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)
        if (hasDepth && !hasBackward) return true
        return mp > 0f && mp < 6.0f
    }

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
            for (id in manager.cameraIdList) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val (zMin, zMax) = zoomRange(c)
                    val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val phys = c.physicalCameraIds
                    val mp = estimateMegaPixels(c)
                    val isAux = isDepthOrLowResAux(c, mp, phys.size)

                    backs += BackInfo(id, focal, zMin, zMax, minFocus, phys, mp, isAux)
                    val minDistCm = if (minFocus > 0.01f) String.format(Locale.US, "%.1f cm", 100f / minFocus) else tr("fixed focus")
                    report.append(
                        String.format(
                            Locale.US,
                            "• ID %s: %.1f MP, focal %.2f mm, zoom %.1f–%.1fx, minFocus %s, physical [%s]\n",
                            id, mp, focal, zMin, zMax, minDistCm, phys.joinToString()
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "ID $id not readable", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera2 scan error", e)
        }

        val hasStandardSensors = backs.any { !it.isAuxiliaryOrDepth && it.megaPixels >= 6.0f }

        val logicalCandidates = backs.filter { info ->
            info.id !in excludedIds &&
                info.physical.size >= 2 &&
                (cameraXBackIds.isEmpty() || info.id in cameraXBackIds)
        }
        val logical = logicalCandidates
            .filter { it.minZoom < 0.95f }
            .maxByOrNull { it.maxZoom / it.minZoom.coerceAtLeast(0.1f) }
            ?: logicalCandidates.maxByOrNull { it.physical.size * 100f + (it.maxZoom / it.minZoom.coerceAtLeast(0.1f)) }

        data class RawSensor(
            val id: String,
            val focal: Float,
            val intrinsic: Float,
            val mp: Float,
            val diopters: Float,
            val inPrimaryLogical: Boolean
        )
        val rawSensors = mutableListOf<RawSensor>()
        var physicalParentId: String? = null

        fun addSensorIfDistinct(candidate: RawSensor) {
            if (candidate.focal <= 0f) return
            if (rawSensors.any { it.id == candidate.id }) return
            if (rawSensors.any { abs(it.focal - candidate.focal) < 0.15f && abs(it.mp - candidate.mp) < 1.5f }) return
            rawSensors += candidate
        }

        if (logical != null && availableCameraInfos.isNotEmpty()) {
            val logicalInfo = availableCameraInfos.firstOrNull { info ->
                try { Camera2CameraInfo.from(info).cameraId == logical.id } catch (_: Exception) { false }
            }
            logicalInfo?.physicalCameraInfos.orEmpty().forEach { physicalInfo ->
                try {
                    val c2 = Camera2CameraInfo.from(physicalInfo)
                    val id = c2.cameraId
                    val c = manager.getCameraCharacteristics(id)
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = estimateMegaPixels(c)
                    val diopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (!hasStandardSensors || !isDepthOrLowResAux(c, mp, 0)) {
                        addSensorIfDistinct(RawSensor(id, focal, physicalInfo.intrinsicZoomRatio, mp, diopters, inPrimaryLogical = true))
                    }
                } catch (_: Exception) {}
            }
            if (rawSensors.size >= 2) physicalParentId = logical.id
        }

        if (logical != null && logical.physical.size >= 2) {
            logical.physical.forEach { pid ->
                try {
                    val c = manager.getCameraCharacteristics(pid)
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = estimateMegaPixels(c)
                    val diopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (!hasStandardSensors || !isDepthOrLowResAux(c, mp, 0)) {
                        addSensorIfDistinct(RawSensor(pid, focal, 0f, mp, diopters, inPrimaryLogical = true))
                    }
                } catch (_: Exception) {}
            }
            if (rawSensors.size >= 2 && physicalParentId == null) physicalParentId = logical.id
        }

        for (otherLogical in logicalCandidates) {
            if (otherLogical.id == logical?.id) continue
            otherLogical.physical.forEach { pid ->
                try {
                    val c = manager.getCameraCharacteristics(pid)
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = estimateMegaPixels(c)
                    val diopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (!hasStandardSensors || !isDepthOrLowResAux(c, mp, 0)) {
                        addSensorIfDistinct(RawSensor(pid, focal, 0f, mp, diopters, inPrimaryLogical = false))
                    }
                } catch (_: Exception) {}
            }
        }

        backs.filter {
            it.id !in excludedIds &&
                it.focal > 0f &&
                it.physical.isEmpty() &&
                (!hasStandardSensors || !it.isAuxiliaryOrDepth)
        }.forEach { b ->
            addSensorIfDistinct(RawSensor(b.id, b.focal, 0f, b.megaPixels, b.minFocusDiopters, inPrimaryLogical = logical == null))
        }

        if (rawSensors.isEmpty()) {
            backs.filter { it.id !in excludedIds && it.focal > 0f }
                .maxByOrNull { it.megaPixels }?.let { b ->
                    rawSensors += RawSensor(b.id, b.focal, 1f, b.megaPixels, b.minFocusDiopters, inPrimaryLogical = true)
                }
        }

        val wideSensor = rawSensors
            .filter { it.focal in 2.8f..9.5f }
            .maxByOrNull { it.mp }
            ?: rawSensors.maxByOrNull { it.mp }
        val wideFocal = wideSensor?.focal ?: 0f
        val ratiosInformative = rawSensors.any { it.intrinsic > 0f && it.intrinsic.isFinite() && (it.intrinsic < 0.88f || it.intrinsic > 1.28f) }

        val detectedLenses = rawSensors.map { s ->
            val rawFactor = when {
                s.id == wideSensor?.id -> 1.0f
                ratiosInformative && s.intrinsic > 0f && s.intrinsic.isFinite() -> s.intrinsic
                wideFocal > 0f && s.focal > 0f -> s.focal / wideFocal
                else -> 1.0f
            }.coerceAtLeast(0.1f)

            val type = lensTypeFromFactor(rawFactor)
            val finalFactor = when {
                type == LensType.ULTRAWIDE && TransitionTuning.ultraFactor > 0f -> TransitionTuning.ultraFactor
                type == LensType.ULTRAWIDE -> {
                    val logicalMin = logical?.minZoom ?: 0f
                    when {
                        logicalMin in 0.45f..0.75f -> (logicalMin * 10f).roundToInt() / 10f
                        rawFactor < 0.45f -> 0.5f
                        else -> (rawFactor * 10f).roundToInt() / 10f
                    }
                }
                type == LensType.TELEPHOTO && TransitionTuning.teleFactor > 0f && rawFactor < 5.5f -> TransitionTuning.teleFactor
                else -> (rawFactor * 10f).roundToInt() / 10f
            }
            CameraLens(
                id = s.id,
                zoomFactor = finalFactor,
                label = formatZoomLabel(finalFactor),
                type = type,
                focalLength = s.focal,
                minFocusDiopters = s.diopters,
                cameraXAvailable = cameraXBackIds.isEmpty() || s.id in cameraXBackIds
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

        val logicalCoveredIds = if (logical != null) {
            rawSensors.filter { it.inPrimaryLogical }.map { it.id }.toSet() + logical.physical
        } else {
            emptySet()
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

        return BackCameraPlan(
            logicalId = logical?.id,
            logicalMinZoom = logical?.minZoom ?: 1f,
            logicalMaxZoom = logical?.maxZoom ?: 1f,
            lenses = detectedLenses,
            lensIds = lensIds,
            lensZoomFactors = lensZoomFactors,
            logicalCoveredLensIds = logicalCoveredIds,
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
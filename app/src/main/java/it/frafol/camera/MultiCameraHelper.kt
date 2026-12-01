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

enum class LensType(val label: String, val zoomFactor: Float) {
    ULTRAWIDE("0.5x", 0.5f),
    WIDE("1x", 1.0f),
    TELEPHOTO("3x", 3.0f)
}

data class BackCameraPlan(
    val logicalId: String?,
    val logicalMinZoom: Float,
    val logicalMaxZoom: Float,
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

    private fun lensTypeFromIntrinsicRatio(ratio: Float): LensType = when {
        ratio < 0.88f -> LensType.ULTRAWIDE
        ratio > 1.28f -> LensType.TELEPHOTO
        else -> LensType.WIDE
    }

    fun analyze(
        context: Context,
        availableCameraInfos: List<CameraInfo> = emptyList(),
        profile: DeviceProfile? = null
    ): BackCameraPlan {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val report = StringBuilder()
        val backs = mutableListOf<BackInfo>()

        try {
            report.append("ID Camera2 visibili: ${manager.cameraIdList.joinToString()}\n")
            for (id in manager.cameraIdList) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val (zMin, zMax) = zoomRange(c)
                    val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val phys = c.physicalCameraIds
                    val mp = estimateMegaPixels(c)
                    val isMacro = phys.isEmpty() && mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f

                    backs += BackInfo(id, focal, zMin, zMax, minFocus, phys, mp, isMacro)
                    val minDistCm = if (minFocus > 0.01f) String.format(Locale.ITALIAN, "%.1f cm", 100f / minFocus) else "fuoco fisso"
                    report.append(
                        String.format(
                            Locale.ITALIAN,
                            "• ID %s: %.1f MP, focale %.2f mm, zoom %.1f–%.1fx, minFocus %s, fisici [%s]\n",
                            id, mp, focal, zMin, zMax, minDistCm, phys.joinToString()
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "ID $id non leggibile", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Errore scansione Camera2", e)
        }

        val logical = backs.filter { it.physical.size >= 2 }
            .maxByOrNull { it.maxZoom / it.minZoom.coerceAtLeast(0.1f) }

        val lensIds = mutableMapOf<LensType, String>()
        val lensZoomFactors = mutableMapOf<LensType, Float>()
        var physicalParentId: String? = null
        var physicalRatiosInformative = false

        if (logical != null && availableCameraInfos.isNotEmpty()) {
            val logicalInfo = availableCameraInfos.firstOrNull { info ->
                try { Camera2CameraInfo.from(info).cameraId == logical.id } catch (_: Exception) { false }
            }

            val physicalSpecs = logicalInfo?.physicalCameraInfos.orEmpty().mapNotNull { physicalInfo ->
                try {
                    val camera2Info = Camera2CameraInfo.from(physicalInfo)
                    val id = camera2Info.cameraId
                    val focal = camera2Info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.minOrNull() ?: 0f
                    val mp = camera2Info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                        ?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000f } ?: 0f
                    if (mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f) return@mapNotNull null
                    Triple(id, focal, physicalInfo.intrinsicZoomRatio)
                } catch (e: Exception) {
                    null
                }
            }

            if (physicalSpecs.size >= 2) {
                val ratiosAreInformative = physicalSpecs.any { it.third < 0.88f || it.third > 1.28f }
                physicalRatiosInformative = ratiosAreInformative
                if (ratiosAreInformative) {
                    physicalSpecs.forEach { (id, _, intrinsic) ->
                        val type = lensTypeFromIntrinsicRatio(intrinsic)
                        if (lensIds[type] == null) lensIds[type] = id
                    }
                } else {
                    physicalSpecs.forEach { (id, focal, _) ->
                        val type = when {
                            focal > 0f && focal < 2.8f -> LensType.ULTRAWIDE
                            focal > 6.5f -> LensType.TELEPHOTO
                            else -> LensType.WIDE
                        }
                        if (!lensIds.containsKey(type)) lensIds[type] = id
                    }
                }

                if (lensIds.size >= 2) {
                    physicalParentId = logical.id
                    val wideFocal = physicalSpecs.firstOrNull { it.first == lensIds[LensType.WIDE] }?.second ?: 0f
                    lensIds.forEach { (type, physicalId) ->
                        val spec = physicalSpecs.firstOrNull { it.first == physicalId }
                        val factor = when {
                            spec == null -> type.zoomFactor
                            physicalRatiosInformative && spec.third > 0f && spec.third.isFinite() -> spec.third
                            wideFocal > 0f && spec.second > 0f -> spec.second / wideFocal
                            else -> type.zoomFactor
                        }
                        lensZoomFactors[type] = factor.coerceAtLeast(0.1f)
                    }
                }
            }
        }

        if (physicalParentId == null && logical != null && logical.physical.size >= 2) {
            try {
                val specs = logical.physical.mapNotNull { pid ->
                    try {
                        val c = manager.getCameraCharacteristics(pid)
                        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                        val mp = estimateMegaPixels(c)
                        if (f <= 0f || (mp > 0f && mp <= 5.2f && f in 1.7f..3.0f)) null else pid to f
                    } catch (_: Exception) { null }
                }
                if (specs.size >= 2) {
                    specs.forEach { (pid, focal) ->
                        val type = when {
                            focal < 2.8f -> LensType.ULTRAWIDE
                            focal > 6.5f -> LensType.TELEPHOTO
                            else -> LensType.WIDE
                        }
                        if (!lensIds.containsKey(type)) lensIds[type] = pid
                    }
                    if (lensIds.size >= 2) physicalParentId = logical.id
                }
            } catch (_: Exception) {}
        }

        if (physicalParentId == null) {
            for (camera in backs.filter { it.focal > 0f && !it.isDedicatedMacro && it.id != logical?.id }
                .sortedBy { it.focal }) {
                when {
                    camera.focal < 2.8f -> if (!lensIds.containsKey(LensType.ULTRAWIDE)) lensIds[LensType.ULTRAWIDE] = camera.id
                    camera.focal <= 6.5f -> if (!lensIds.containsKey(LensType.WIDE)) lensIds[LensType.WIDE] = camera.id
                    else -> if (!lensIds.containsKey(LensType.TELEPHOTO)) lensIds[LensType.TELEPHOTO] = camera.id
                }
            }
        }

        if (!lensIds.containsKey(LensType.WIDE)) {
            backs.filter { it.focal > 0f && !it.isDedicatedMacro }.maxByOrNull { it.megaPixels }
                ?.let { lensIds[LensType.WIDE] = it.id }
        }

        if (profile != null && profile.physicalIds.isNotEmpty()) {
            lensIds.putAll(profile.physicalIds)
            if (physicalParentId == null && profile.physicalIds.size >= 2 && logical != null) physicalParentId = logical.id
        }

        if (lensZoomFactors.isEmpty() && lensIds.isNotEmpty()) {
            val wideFocal = backs.firstOrNull { it.id == lensIds[LensType.WIDE] }?.focal
                ?: backs.maxOfOrNull { it.focal }
                ?: 0f
            lensIds.forEach { (type, id) ->
                val focal = backs.firstOrNull { it.id == id }?.focal ?: 0f
                val factor = if (wideFocal > 0f && focal > 0f) focal / wideFocal else type.zoomFactor
                lensZoomFactors[type] = factor.coerceAtLeast(0.1f)
            }
        }

        var bestMacroLens = if (lensIds.containsKey(LensType.ULTRAWIDE)) LensType.ULTRAWIDE else LensType.WIDE
        var bestDiopters = 0f
        lensIds.forEach { (type, id) ->
            val diopters = backs.firstOrNull { it.id == id }?.minFocusDiopters ?: 0f
            if (diopters > bestDiopters) {
                bestDiopters = diopters
                bestMacroLens = type
            }
        }
        if (bestDiopters <= 0f) {
            bestDiopters = backs.firstOrNull { it.id == logical?.id }?.minFocusDiopters ?: 10f
        }

        return BackCameraPlan(
            logicalId = logical?.id,
            logicalMinZoom = logical?.minZoom ?: 1f,
            logicalMaxZoom = logical?.maxZoom ?: 1f,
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
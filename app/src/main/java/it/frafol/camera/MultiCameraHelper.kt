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

/** Rappresenta una singola lente fisica reale esposta dal dispositivo (es. 0.6x, 1x, 3x, 5x). */
data class CameraLens(
    val id: String,
    val zoomFactor: Float,
    val label: String,
    val type: LensType,
    val focalLength: Float,
    val minFocusDiopters: Float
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

    private fun lensTypeFromFactor(factor: Float): LensType = when {
        factor < 0.88f -> LensType.ULTRAWIDE
        factor > 1.35f -> LensType.TELEPHOTO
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

        val cameraXBackIds = availableCameraInfos.mapNotNull { info ->
            try {
                val c2 = Camera2CameraInfo.from(info)
                if (c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    c2.cameraId
                } else null
            } catch (_: Exception) { null }
        }.toSet()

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

        val logical = backs.filter { info ->
            info.physical.size >= 2 &&
                info.minZoom < 0.95f &&
                (cameraXBackIds.isEmpty() || info.id in cameraXBackIds)
        }.maxByOrNull { it.maxZoom / it.minZoom.coerceAtLeast(0.1f) }

        // Raccoglie tutti i sensori fisici grezzi: (id, focalMm, intrinsicRatio, megaPixels, minFocusDiopters)
        data class RawSensor(val id: String, val focal: Float, val intrinsic: Float, val mp: Float, val diopters: Float)
        val rawSensors = mutableListOf<RawSensor>()
        var physicalParentId: String? = null

        // 1) Sensori fisici esposti dalla camera logica tramite CameraX
        if (logical != null && availableCameraInfos.isNotEmpty()) {
            val logicalInfo = availableCameraInfos.firstOrNull { info ->
                try { Camera2CameraInfo.from(info).cameraId == logical.id } catch (_: Exception) { false }
            }
            logicalInfo?.physicalCameraInfos.orEmpty().forEach { physicalInfo ->
                try {
                    val c2 = Camera2CameraInfo.from(physicalInfo)
                    val id = c2.cameraId
                    val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                        ?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000f } ?: 0f
                    val diopters = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (focal > 0f && !(mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f)) {
                        rawSensors += RawSensor(id, focal, physicalInfo.intrinsicZoomRatio, mp, diopters)
                    }
                } catch (_: Exception) {}
            }
            if (rawSensors.size >= 2) physicalParentId = logical.id
        }

        // 2) Fallback Camera2 sui physicalCameraIds della camera logica
        if (rawSensors.size < 2 && logical != null && logical.physical.size >= 2) {
            rawSensors.clear()
            logical.physical.forEach { pid ->
                try {
                    val c = manager.getCameraCharacteristics(pid)
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = estimateMegaPixels(c)
                    val diopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (focal > 0f && !(mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f)) {
                        rawSensors += RawSensor(pid, focal, 0f, mp, diopters)
                    }
                } catch (_: Exception) {}
            }
            if (rawSensors.size >= 2) physicalParentId = logical.id
        }

        // 3) Sensori standalone esposti direttamente in cameraIdList (es. Moto G62 5G, Xiaomi, ecc.)
        if (rawSensors.size < 2) {
            rawSensors.clear()
            physicalParentId = null
            backs.filter {
                it.focal > 0f && !it.isDedicatedMacro && it.physical.isEmpty() &&
                    (cameraXBackIds.isEmpty() || it.id in cameraXBackIds)
            }.forEach { b ->
                rawSensors += RawSensor(b.id, b.focal, 0f, b.megaPixels, b.minFocusDiopters)
            }
        }

        if (rawSensors.isEmpty()) {
            backs.filter { it.focal > 0f && !it.isDedicatedMacro }.maxByOrNull { it.megaPixels }?.let { b ->
                rawSensors += RawSensor(b.id, b.focal, 1f, b.megaPixels, b.minFocusDiopters)
            }
        }

        // Identifica il sensore principale 1x (focale standard 2.8-6.5mm con risoluzione maggiore)
        val wideSensor = rawSensors
            .filter { it.focal in 2.8f..6.5f }
            .maxByOrNull { it.mp }
            ?: rawSensors.maxByOrNull { it.mp }
        val wideFocal = wideSensor?.focal ?: 0f
        val ratiosInformative = rawSensors.any { it.intrinsic > 0f && it.intrinsic.isFinite() && (it.intrinsic < 0.88f || it.intrinsic > 1.28f) }

        // Costruisce la lista completa di tutte le lenti reali senza limiti di numero
        val detectedLenses = rawSensors.map { s ->
            val rawFactor = when {
                s.id == wideSensor?.id -> 1.0f
                ratiosInformative && s.intrinsic > 0f && s.intrinsic.isFinite() -> s.intrinsic
                wideFocal > 0f && s.focal > 0f -> s.focal / wideFocal
                else -> 1.0f
            }.coerceAtLeast(0.1f)

            val type = lensTypeFromFactor(rawFactor)
            // Applica eventuale fattore esatto del profilo dispositivo per ultrawide/tele principali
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
                minFocusDiopters = s.diopters
            )
        }
            .sortedBy { it.zoomFactor }
            // Evita duplicati con lo stesso identico fattore di zoom (es. due sensori 1x)
            .fold(mutableListOf<CameraLens>()) { acc, lens ->
                if (acc.none { abs(it.zoomFactor - lens.zoomFactor) < 0.08f }) acc.add(lens)
                acc
            }

        // Mappa di compatibilita per LensType (per profilo, macro e impostazioni)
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
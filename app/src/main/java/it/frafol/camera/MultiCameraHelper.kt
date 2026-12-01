package it.frafol.camera

import android.content.Context
import android.graphics.SurfaceTexture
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

    private fun hasValidPreviewStream(c: CameraCharacteristics): Boolean {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)
        return !sizes.isNullOrEmpty()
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
                    if (!hasValidPreviewStream(c)) {
                        report.append("• ID $id: scartato (nessuno stream preview valido)\n")
                        continue
                    }
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val (zMin, zMax) = zoomRange(c)
                    val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val phys = c.physicalCameraIds
                    val mp = estimateMegaPixels(c)
                    // Sensore macro dedicato: bassa risoluzione (<= 5 MP, es. 2MP) e focale corta/media
                    val isMacro = phys.isEmpty() && mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f

                    backs += BackInfo(id, focal, zMin, zMax, minFocus, phys, mp, isMacro)
                    val minDistCm = if (minFocus > 0.01f) String.format(Locale.ITALIAN, "%.1f cm", 100f / minFocus) else "fuoco fisso"
                    val tagMacro = if (isMacro) " [MACRO]" else ""
                    report.append(
                        String.format(
                            Locale.ITALIAN,
                            "• ID %s: %.1f MP, focale %.2f mm, zoom %.1f–%.1fx, minFocus %s, fisici [%s]%s\n",
                            id, mp, focal, zMin, zMax, minDistCm, phys.joinToString(), tagMacro
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "ID $id non leggibile", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Errore scansione Camera2", e)
        }

        val standaloneBacks = backs.filter { it.physical.isEmpty() }
        val usableStandalones = standaloneBacks.filter { !it.isDedicatedMacro && it.focal > 0f }

        // Usa una camera logica SOLO se i sensori fisici NON sono già esposti come ID standalone
        // (evita le camere virtuali Motorola/Qualcomm come Camera 4 che falliscono con max_buffer=0)
        val logicalCandidate = backs.filter { it.physical.size >= 2 }
            .maxByOrNull { it.maxZoom / it.minZoom.coerceAtLeast(0.1f) }
        val logical = if (usableStandalones.size >= 2) null else logicalCandidate

        val lensIds = mutableMapOf<LensType, String>()
        val lensZoomFactors = mutableMapOf<LensType, Float>()
        var physicalParentId: String? = null

        // 1) Se esiste una camera logica effettivamente necessaria (sensori fisici nascosti da cameraIdList)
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
                    if (mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f) return@mapNotNull null // escludi macro 2MP
                    Triple(id, focal, physicalInfo.intrinsicZoomRatio)
                } catch (e: Exception) {
                    null
                }
            }

            if (physicalSpecs.size >= 2) {
                val ratiosAreInformative = physicalSpecs.any { it.third < 0.88f || it.third > 1.28f }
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
                            ratiosAreInformative && spec.third > 0f && spec.third.isFinite() -> spec.third
                            wideFocal > 0f && spec.second > 0f -> spec.second / wideFocal
                            else -> type.zoomFactor
                        }
                        lensZoomFactors[type] = factor.coerceAtLeast(0.1f)
                    }
                }
            }
        }

        // 2) Rilevamento diretto dai sensori standalone esposti (es. Moto G62 5G, Xiaomi, Nothing, ASUS)
        if (physicalParentId == null && lensIds.isEmpty()) {
            // La camera principale (WIDE 1x) è quella con risoluzione maggiore o focale standard (3.0 - 6.5 mm)
            val mainWide = usableStandalones
                .filter { it.focal in 3.0f..6.5f }
                .maxByOrNull { it.megaPixels }
                ?: usableStandalones.maxByOrNull { it.megaPixels }

            if (mainWide != null) {
                lensIds[LensType.WIDE] = mainWide.id
                // Ultrawide: focale nettamente inferiore alla principale (< 75% della focale wide)
                usableStandalones
                    .filter { it.id != mainWide.id && it.focal < mainWide.focal * 0.75f }
                    .minByOrNull { it.focal }
                    ?.let { lensIds[LensType.ULTRAWIDE] = it.id }

                // Telephoto: focale nettamente superiore alla principale (> 1.4x della focale wide)
                usableStandalones
                    .filter { it.id != mainWide.id && it.focal > mainWide.focal * 1.4f }
                    .maxByOrNull { it.focal }
                    ?.let { lensIds[LensType.TELEPHOTO] = it.id }
            }
        }

        // 3) Override opzionale da profilo JSON dispositivo
        if (profile != null && profile.physicalIds.isNotEmpty()) {
            lensIds.clear()
            lensIds.putAll(profile.physicalIds)
            if (physicalParentId == null && profile.physicalIds.size >= 2 && logical != null) {
                physicalParentId = logical.id
            }
        }

        // Calcolo fattori zoom ottici reali (es. 1.66 / 4.27 = 0.39x -> arrotondato o esatto)
        if (lensZoomFactors.isEmpty() && lensIds.isNotEmpty()) {
            val wideFocal = backs.firstOrNull { it.id == lensIds[LensType.WIDE] }?.focal
                ?: backs.maxOfOrNull { it.focal }
                ?: 0f
            lensIds.forEach { (type, id) ->
                val focal = backs.firstOrNull { it.id == id }?.focal ?: 0f
                val factor = when {
                    type == LensType.WIDE -> 1.0f
                    wideFocal > 0f && focal > 0f -> (focal / wideFocal).coerceAtLeast(0.1f)
                    else -> type.zoomFactor
                }
                lensZoomFactors[type] = factor
            }
        }

        // Rileva la lente migliore per Macro (preferendo l'ultrawide con autofocus se presente)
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
            bestDiopters = backs.firstOrNull { it.id == lensIds[bestMacroLens] }?.minFocusDiopters ?: 10f
        }

        val activeLogical = logical ?: backs.firstOrNull { it.id == lensIds[LensType.WIDE] }
        val plan = BackCameraPlan(
            logicalId = activeLogical?.id,
            logicalMinZoom = activeLogical?.minZoom ?: 1f,
            logicalMaxZoom = activeLogical?.maxZoom ?: 1f,
            lensIds = lensIds,
            lensZoomFactors = lensZoomFactors,
            physicalParentId = physicalParentId,
            macroLens = bestMacroLens,
            macroMinFocusDiopters = bestDiopters,
            report = report.toString().trimEnd()
        )
        Log.d(
            TAG,
            "Piano sensori: continuousZoom=${plan.continuousZoom} logical=${plan.logicalId} lensIds=$lensIds factors=$lensZoomFactors"
        )
        return plan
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
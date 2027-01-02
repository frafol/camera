package it.frafol.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.os.Build
import it.frafol.camera.AppLog as Log
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.atan

enum class LensType(val label: String, val zoomFactor: Float) {
    ULTRAWIDE("Wide angle", 0.5f),
    WIDE("Main", 1.0f),
    TELEPHOTO("Telephoto", 3.0f)
}

data class CameraLens(
    val id: String,
    /** Optical/display factor shown to the user and used by direct physical routing. */
    val zoomFactor: Float,
    val label: String,
    val type: LensType,
    val focalLength: Float,
    val minFocusDiopters: Float,
    /** HAL max zoom ratio advertised for this lens ID (1 = no digital range). */
    val halMaxZoomRatio: Float = 1f,
    /**
     * Optical factor of the sensor itself. zoomFactor may later become
     * the measured HAL switch threshold (e.g. 10x for a 9.7x sensor);
     * GL crop denominators must use the optical factor, or framing
     * jumps at the switch.
     */
    val opticalZoomFactor: Float = zoomFactor
)

data class BackCameraPlan(
    val logicalId: String?,
    val logicalMinZoom: Float,
    val logicalMaxZoom: Float,
    val lenses: List<CameraLens> = emptyList(),
    val lensIds: Map<LensType, String>,
    val lensZoomFactors: Map<LensType, Float> = emptyMap(),
    val physicalParentId: String? = null,
    /** Physical sensor IDs reported as children of the logical camera, usable with CameraX physical selection. */
    val logicalPhysicalIds: Set<String> = emptySet(),
    val macroLens: LensType = LensType.ULTRAWIDE,
    val macroMinFocusDiopters: Float = 0f,
    /**
     * True when the Camera2 + OpenGL engine can really drive the physical sensors on this hardware:
     * at least two distinct lenses whose IDs can be opened directly by Camera2 (they are listed in
     * CameraManager.cameraIdList) and that advertise a 60 fps AE range. Computed from the hardware,
     * no device profile needed.
     */
    val physicalEngineReady: Boolean = false,
    /** True when at least two distinct rear lens IDs are directly openable through CameraManager. */
    val photoEngineReady: Boolean = false,
    /** Lenses in use that Android does not list: only Camera2 can open them, CameraX cannot bind them. */
    val hiddenIds: Set<String> = emptySet(),
    /** Unlisted logical camera covering every lens: native switching, reachable only through Camera2. */
    val hiddenLogicalId: String? = null,
    val hiddenLogicalSupports60: Boolean = false,
    /**
     * Experimental UW alternative criterion (its own, not photoEngineReady):
     * logical camera is openable (in cameraIdList), the ultra-wide lens is
     * a physical child of it, and a wide lens exists. Session support is
     * verified with isSessionConfigurationSupported when the session is
     * created; failure is session-only with a Settings reason.
     */
    val ultraWideAlternativeReady: Boolean = false,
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
    val isDedicatedMacro: Boolean,
    /** 35mm-equivalent focal length (0 = sensor size unknown). */
    val equivFocal: Float,
    val supports60: Boolean,
    val supportsPhoto: Boolean
)

object MultiCameraHelper {
    private const val TAG = "MultiCameraHelper"

    /** The hidden-ID scan is enabled only in the it.frafol.camera build; other packages are unchanged. */
    private val hiddenScanEnabled = BuildConfig.APPLICATION_ID == "it.frafol.camera"
    private const val MAX_PROBED_ID = 127

    /** Same optics and sensor = same physical lens exposed under a second ID. */
    private fun lensSignature(c: CameraCharacteristics): String = listOf(
        c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull(),
        c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE),
        c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.minOrNull()
    ).joinToString("|")

    /** Asks for the characteristics of IDs missing from cameraIdList and keeps the new rear lenses. */
    private fun probeHiddenLenses(manager: CameraManager): List<Pair<String, CameraCharacteristics>> {
        if (!hiddenScanEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
        val listed = try { manager.cameraIdList.toList() } catch (_: Exception) { return emptyList() }
        val known = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        listed.forEach { id ->
            try {
                val c = manager.getCameraCharacteristics(id)
                known += id
                known += c.physicalCameraIds
                seen += lensSignature(c)
                c.physicalCameraIds.forEach { seen += lensSignature(manager.getCameraCharacteristics(it)) }
            } catch (_: Exception) {}
        }
        val found = mutableListOf<Pair<String, CameraCharacteristics>>()
        for (n in 0..MAX_PROBED_ID) {
            val id = n.toString()
            if (id in known) continue
            try {
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                if (isAuxiliarySensor(c) || !supportsPhoto(c) || c.physicalCameraIds.isNotEmpty()) continue
                if (seen.add(lensSignature(c))) found += id to c
            } catch (_: Exception) {}
        }
        return found
    }

    /**
     * Diagnostics only: unlisted rear logical cameras (groups of sensors), candidates for native lens
     * switching. Characteristics being readable does not prove that the camera can be opened.
     */
    private fun hiddenLogicalReport(manager: CameraManager): String {
        if (!hiddenScanEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return ""
        val listed = try { manager.cameraIdList.toSet() } catch (_: Exception) { return "" }
        val out = StringBuilder()
        for (n in 0..MAX_PROBED_ID) {
            val id = n.toString()
            if (id in listed) continue
            try {
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                if (c.physicalCameraIds.size < 2) continue
                val (zMin, zMax) = zoomRange(c)
                val sensors = c.physicalCameraIds.joinToString { pid ->
                    val focal = try { equivalentFocal(manager.getCameraCharacteristics(pid)) } catch (_: Exception) { 0f }
                    String.format(Locale.US, "%s (eq. %.1f mm)", pid, focal)
                }
                out.append(String.format(Locale.US, "• ID %s (hidden logical): zoom %.2f–%.2fx, physical [%s]\n", id, zMin, zMax, sensors))
            } catch (_: Exception) {}
        }
        return if (out.isEmpty()) "Hidden logical cameras: none\n" else out.toString()
    }

    /** An unlisted rear logical camera that contains every lens in use and whose zoom range reaches them all. */
    private fun findHiddenLogical(
        manager: CameraManager,
        lensIds: Set<String>,
        lensFactors: List<Float>,
        excludedIds: Set<String>
    ): Pair<String, CameraCharacteristics>? {
        if (!hiddenScanEnabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.P || lensIds.size < 2) return null
        val listed = try { manager.cameraIdList.toSet() } catch (_: Exception) { return null }
        val minFactor = lensFactors.minOrNull() ?: return null
        val maxFactor = lensFactors.maxOrNull() ?: return null
        val found = mutableListOf<Pair<String, CameraCharacteristics>>()
        for (n in 0..MAX_PROBED_ID) {
            val id = n.toString()
            if (id in listed || id in excludedIds) continue
            try {
                val c = manager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                if (!c.physicalCameraIds.containsAll(lensIds) || !supportsPhoto(c)) continue
                val (zMin, zMax) = zoomRange(c)
                if (zMin <= minFactor * 1.10f && zMax >= maxFactor * 0.90f) found += id to c
            } catch (_: Exception) {}
        }
        // Fewest extra sensors (depth, mono) first
        return found.minByOrNull { it.second.physicalCameraIds.size }
    }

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

    /**
     * Focal length in 35mm-equivalent terms. The raw focal length (mm) is NOT comparable between sensors of
     * different size (e.g. a 1/1.3" main and a 1/2.5" ultra-wide), so zoom factors must be derived from this.
     */
    private fun equivalentFocal(c: CameraCharacteristics): Float {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: return 0f
        val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
        val diag = Math.hypot(size.width.toDouble(), size.height.toDouble()).toFloat()
        if (focal <= 0f || diag <= 0.5f) return 0f
        return focal * 43.27f / diag
    }

    /**
     * 60 FPS evidence for this exact camera, evaluated per recorder size.
     * An AE range advertising 60 is not enough when that size's minimum
     * frame duration exceeds 16.7 ms (CameraCapabilityPolicy vetoes it);
     * a 4K size capped at 33 ms therefore does not count, while a 1080p
     * size at 16.7 ms on the same camera does.
     */
    private fun supports60(id: String, c: CameraCharacteristics): Boolean {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        val aeMax = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.maxOfOrNull { it.upper } ?: 0
        val previewSize = try {
            map.getOutputSizes(SurfaceTexture::class.java)
                ?.filter { it.width * 9 == it.height * 16 && it.height <= 1080 }
                ?.maxByOrNull { it.height }
        } catch (_: Exception) { null }
        val previewDuration = previewSize?.let { size ->
            try { map.getOutputMinFrameDuration(SurfaceTexture::class.java, size) }
            catch (_: Exception) { 0L }
        } ?: 0L
        val recorderSizes = try {
            map.getOutputSizes(MediaRecorder::class.java)
                ?.filter { it.width * 9 == it.height * 16 && it.height in setOf(720, 1080, 2160) }
                .orEmpty()
        } catch (_: Exception) { emptyList() }
        return recorderSizes.any { size ->
            val recorderDuration = try {
                map.getOutputMinFrameDuration(MediaRecorder::class.java, size)
            } catch (_: Exception) { 0L }
            val highSpeedMax = try {
                if (map.highSpeedVideoSizes?.contains(size) == true) {
                    map.getHighSpeedVideoFpsRangesFor(size).maxOfOrNull { it.upper } ?: 0
                } else 0
            } catch (_: Exception) { 0 }
            CameraCapabilityPolicy.supportsVideoFps(
                CameraCapabilityPolicy.VideoEvidence(
                    aeMaxFps = aeMax,
                    highSpeedMaxFps = highSpeedMax,
                    camcorderProfileMaxFps = VideoCapabilityProbe.profileMaxFps(id, size),
                    recorderMinFrameDurationNs = recorderDuration,
                    previewMinFrameDurationNs = previewDuration,
                    encoderSupportsFormat = VideoCapabilityProbe.encoderSupports(size, 60)
                ),
                targetFps = 60
            )
        }
    }

    /** A still-photo sensor must expose both a JPEG output and a preview SurfaceTexture output. */
    private fun supportsPhoto(c: CameraCharacteristics): Boolean = try {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return false
        !map.getOutputSizes(ImageFormat.JPEG).isNullOrEmpty() &&
            !map.getOutputSizes(SurfaceTexture::class.java).isNullOrEmpty()
    } catch (_: Exception) { false }

    /** Depth/ToF, monochrome and other non-RGB auxiliary sensors are not real lenses. */
    private fun isAuxiliarySensor(c: CameraCharacteristics): Boolean {
        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return false
        if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) return true
        // REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME = 12 (API 29)
        return caps.contains(12)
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
            report.append(tr("Visible Camera2 IDs: {0}", manager.cameraIdList.joinToString()) + "\n")
            for (id in manager.cameraIdList) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                    if (isAuxiliarySensor(c)) {
                        report.append("• ID $id: ${tr("auxiliary sensor (depth/mono), ignored")}\n")
                        continue
                    }
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val (zMin, zMax) = zoomRange(c)
                    val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val phys = c.physicalCameraIds
                    val mp = estimateMegaPixels(c)
                    val isMacro = phys.isEmpty() && mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f

                    val equiv = equivalentFocal(c)
                    backs += BackInfo(id, focal, zMin, zMax, minFocus, phys, mp, isMacro, equiv, supports60(id, c), supportsPhoto(c))
                    val minDistCm = if (minFocus > 0.01f) String.format(Locale.US, "%.1f cm", 100f / minFocus) else tr("fixed focus")
                    report.append(
                        String.format(
                            Locale.US,
                            "• ID %s: %.1f MP, focal %.2f mm (eq. %.1f mm), zoom %.1f–%.1fx, minFocus %s, physical [%s]\n",
                            id, mp, focal, equiv, zMin, zMax, minDistCm, phys.joinToString()
                        )
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "ID $id not readable", e)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Camera2 scan error", e)
        }

        report.append(hiddenLogicalReport(manager))

        val hiddenBacks = probeHiddenLenses(manager).mapNotNull { (id, c) ->
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
            val mp = estimateMegaPixels(c)
            // Same filters used for listed lenses: no unknown optics, no dedicated macro
            if (focal <= 0f || (mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f) || id in excludedIds) return@mapNotNull null
            val (zMin, zMax) = zoomRange(c)
            val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            report.append(String.format(Locale.US, "• ID %s (hidden): %.1f MP, focal %.2f mm (eq. %.1f mm)\n", id, mp, focal, equivalentFocal(c)))
            BackInfo(id, focal, zMin, zMax, minFocus, emptySet(), mp, false, equivalentFocal(c), supports60(id, c), true)
        }

        val logical = backs.filter { info ->
            info.id !in excludedIds &&
                info.physical.size >= 2 &&
                (cameraXBackIds.isEmpty() || info.id in cameraXBackIds)
        }.maxByOrNull { it.maxZoom / it.minZoom.coerceAtLeast(0.1f) }

        data class RawSensor(
            val id: String, val focal: Float, val intrinsic: Float, val mp: Float, val diopters: Float,
            val equiv: Float = 0f, val halMaxZoom: Float = 1f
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
                    val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                        ?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000f } ?: 0f
                    val diopters = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    val equiv = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.let { sz ->
                        val d = Math.hypot(sz.width.toDouble(), sz.height.toDouble()).toFloat()
                        if (focal > 0f && d > 0.5f) focal * 43.27f / d else 0f
                    } ?: 0f
                    if (focal > 0f && !(mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f)) {
                        val halMax = try {
                            manager.getCameraCharacteristics(id)
                                .let { zoomRange(it).second }
                        } catch (_: Exception) { 1f }
                        rawSensors += RawSensor(
                            id, focal, physicalInfo.intrinsicZoomRatio, mp,
                            diopters, equiv, halMax
                        )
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
                    val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f
                    val mp = estimateMegaPixels(c)
                    val diopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (isAuxiliarySensor(c)) return@forEach
                    if (focal > 0f && !(mp > 0f && mp <= 5.2f && focal in 1.7f..3.0f)) {
                        rawSensors += RawSensor(
                            pid, focal, 0f, mp, diopters,
                            equivalentFocal(c), zoomRange(c).second
                        )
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
                    it.focal > 0f && !it.isDedicatedMacro && it.physical.isEmpty() &&
                    (cameraXBackIds.isEmpty() || it.id in cameraXBackIds)
            }.forEach { b ->
                rawSensors += RawSensor(
                    b.id, b.focal, 0f, b.megaPixels, b.minFocusDiopters,
                    b.equivFocal, b.maxZoom
                )
            }
            // Some phones (Samsung) expose the main camera only as an ID that also lists physical sensors,
            // while the other lenses are separate IDs. If no standard-wide sensor was found, that ID is the wide.
            fun wideish(s: RawSensor) =
                if (s.equiv > 0f) s.equiv in 20f..36f else s.focal in 2.8f..6.5f
            if (rawSensors.none { wideish(it) }) {
                backs.filter {
                    it.id !in excludedIds && it.focal > 0f && !it.isDedicatedMacro && it.physical.isNotEmpty() &&
                        (cameraXBackIds.isEmpty() || it.id in cameraXBackIds)
                }.forEach { b ->
                    rawSensors += RawSensor(
                    b.id, b.focal, 0f, b.megaPixels, b.minFocusDiopters,
                    b.equivFocal, b.maxZoom
                )
                }
            }
        }

        if (rawSensors.isEmpty()) {
            backs.filter { it.id !in excludedIds && it.focal > 0f && !it.isDedicatedMacro }
                .maxByOrNull { it.megaPixels }?.let { b ->
                    rawSensors += RawSensor(
                    b.id, b.focal, 1f, b.megaPixels, b.minFocusDiopters,
                    b.equivFocal, b.maxZoom
                )
                }
        }

        hiddenBacks.forEach { b ->
            if (rawSensors.none { it.id == b.id }) {
                rawSensors += RawSensor(
                    b.id, b.focal, 0f, b.megaPixels, b.minFocusDiopters,
                    b.equivFocal, b.maxZoom
                )
            }
        }
        backs += hiddenBacks

        val allHaveEquiv = rawSensors.isNotEmpty() && rawSensors.all { it.equiv > 0f }
        val wideSensor = (if (allHaveEquiv) rawSensors.filter { it.equiv in 20f..36f } else emptyList())
            .maxByOrNull { it.mp }
            ?: rawSensors.filter { it.focal in 2.8f..6.5f }.maxByOrNull { it.mp }
            ?: rawSensors.maxByOrNull { it.mp }
        val wideFocal = wideSensor?.focal ?: 0f
        val wideEquiv = wideSensor?.equiv ?: 0f
        val ratiosInformative = rawSensors.any { it.intrinsic > 0f && it.intrinsic.isFinite() && (it.intrinsic < 0.88f || it.intrinsic > 1.28f) }

        val detectedTypes = rawSensors.map { s ->
            val factor = when {
                s.id == wideSensor?.id -> 1.0f
                ratiosInformative && s.intrinsic > 0f && s.intrinsic.isFinite() -> s.intrinsic
                wideEquiv > 0f && s.equiv > 0f -> s.equiv / wideEquiv
                wideFocal > 0f && s.focal > 0f -> s.focal / wideFocal
                else -> 1.0f
            }.coerceAtLeast(0.1f)
            s.id to lensTypeFromFactor(factor)
        }.toMap()
        val telephotoCount = detectedTypes.values.count { it == LensType.TELEPHOTO }

        val detectedLensesRaw = rawSensors.distinctBy { it.id }.map { s ->
            val rawFactor = when {
                s.id == wideSensor?.id -> 1.0f
                ratiosInformative && s.intrinsic > 0f && s.intrinsic.isFinite() -> s.intrinsic
                // Same field-of-view scale for every sensor (35mm equivalent), not raw mm
                wideEquiv > 0f && s.equiv > 0f -> s.equiv / wideEquiv
                wideFocal > 0f && s.focal > 0f -> s.focal / wideFocal
                else -> 1.0f
            }.coerceAtLeast(0.1f)

            val type = lensTypeFromFactor(rawFactor)
            val finalFactor = when {
                type == LensType.ULTRAWIDE && TransitionTuning.ultraFactor > 0f -> TransitionTuning.ultraFactor
                // A manual calibration cannot represent multiple telephoto sensors. In that case
                // keep each sensor's independently detected optical factor and expose every lens.
                type == LensType.TELEPHOTO && telephotoCount == 1 && TransitionTuning.teleFactor > 0f -> TransitionTuning.teleFactor
                else -> (rawFactor * 10f).roundToInt() / 10f
            }
            CameraLens(
                id = s.id,
                zoomFactor = finalFactor,
                label = formatZoomLabel(finalFactor),
                type = type,
                focalLength = s.focal,
                minFocusDiopters = s.diopters,
                halMaxZoomRatio = s.halMaxZoom.coerceAtLeast(1f),
                opticalZoomFactor = finalFactor
            )
        }
            .sortedWith(compareBy<CameraLens> { it.zoomFactor }
                .thenBy { l -> backs.firstOrNull { it.id == l.id }?.physical?.isNotEmpty() == true })
        // Keep separate physical sensors even when they share an optical factor; some phones have
        // more than one telephoto sensor with a similar field of view.
        val detectedLenses = detectedLensesRaw.map { lens ->
            val peers = detectedLensesRaw.filter { abs(it.zoomFactor - lens.zoomFactor) < 0.08f }
            if (peers.size <= 1) lens else lens.copy(label = "${lens.label} · ${peers.indexOf(lens) + 1}")
        }

        // Optical diagnostics: explain every label from first principles.
        // A 2.8x/9.7x label comes from focal length + sensor size (35mm
        // equivalent ratio vs the wide sensor, or CameraX intrinsic ratio),
        // NOT from a nominal HAL switch threshold. FOV is computed from the
        // physical sensor size; the active array shows what the HAL actually
        // reads out. No threshold is inferred from these numbers.
        report.append("\n" + tr("Optical factors (focal/sensor/FOV, no inferred HAL thresholds):") + "\n")
        detectedLenses.forEach { lens ->
            val raw = rawSensors.firstOrNull { it.id == lens.id }
            val c = try { manager.getCameraCharacteristics(lens.id) } catch (_: Exception) { null }
            val physSize = c?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val active = c?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            val pixel = c?.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            fun fovDeg(sizeMm: Float?): Double =
                if (sizeMm != null && sizeMm > 0f && lens.focalLength > 0f) {
                    Math.toDegrees(2.0 * atan((sizeMm / (2f * lens.focalLength)).toDouble()))
                } else 0.0
            val diagMm = physSize?.let { Math.hypot(it.width.toDouble(), it.height.toDouble()).toFloat() }
            val line = String.format(
                Locale.US,
                "• lens %s id=%s factor=%.1fx focal=%.2fmm equiv=%.1fmm intrinsic=%.2f " +
                    "sensor=%.2fx%.2fmm activeArray=%s pixelArray=%s FOV h=%.1f v=%.1f diag=%.1f deg\n",
                lens.label, lens.id, lens.zoomFactor, lens.focalLength,
                raw?.equiv ?: 0f, raw?.intrinsic ?: 0f,
                physSize?.width ?: 0f, physSize?.height ?: 0f,
                active?.let { "${it.width()}x${it.height()}@${it.left},${it.top}" } ?: "?",
                pixel?.let { "${it.width}x${it.height}" } ?: "?",
                fovDeg(physSize?.width), fovDeg(physSize?.height), fovDeg(diagMm)
            )
            report.append(line)
            Log.i(TAG, line.trim())
        }
        logical?.let {
            val line = "Logical camera ${it.id}: zoomRange=${it.minZoom}-${it.maxZoom} " +
                "physical=${it.physical} (active physical ID is reported per capture result)"
            report.append(line).append('\n')
            Log.i(TAG, line)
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

        // Photo and high-frame-rate video have different hardware requirements.
        // A sensor can be directly openable (enough for a JPEG capture) without exposing a 60 fps range.
        val listedIds = try { manager.cameraIdList.toSet() } catch (_: Exception) { emptySet() }
        // lensIds keeps only the first sensor per LensType for legacy callers;
        // readiness must include every detected sensor (for example both a
        // 3x and a 10x telephoto), otherwise the second telephoto is ignored.
        val distinctLensIds = detectedLenses.map { it.id }.distinct()
            .ifEmpty { lensIds.values.distinct() }
        val usedHiddenIds = hiddenBacks.map { it.id }.filter { hidden -> detectedLenses.any { it.id == hidden } }.toSet()
        // Only IDs in cameraIdList can be opened with openCamera().
        // Physical children of a logical camera that are absent from
        // cameraIdList are NOT direct-open candidates: they are reached
        // through the logical camera (native HAL switching, or an
        // OutputConfiguration physical ID on the logical session).
        // Hidden-scan IDs are kept: that scan exists to find unlisted
        // standalone lenses Camera2 can open, with CameraX fallback.
        val openableIds = listedIds + usedHiddenIds
        val listedLensIds = distinctLensIds.filter { it in openableIds }
        fun characteristics(id: String) = try {
            manager.getCameraCharacteristics(id)
        } catch (_: Exception) { null }
        val photoIds = listedLensIds.filter { id ->
            backs.firstOrNull { it.id == id }?.supportsPhoto
                ?: characteristics(id)?.let { supportsPhoto(it) } == true
        }
        val photoEngineReady = distinctLensIds.size >= 2 && photoIds.size == distinctLensIds.size
        val ids60 = listedLensIds.filter { id ->
            backs.firstOrNull { it.id == id }?.supports60
                ?: characteristics(id)?.let { supports60(id, it) } == true
        }
        val wideSupports60 = detectedLenses.firstOrNull { it.type == LensType.WIDE }
            ?.id?.let { it in ids60 } ?: false
        // Only the wide sensor must sustain 60 for the direct engine to be
        // useful; zoom switching already downgrades honestly per lens when
        // an ultra-wide/telephoto cannot. Requiring two 60 FPS sensors hid
        // the mode on phones whose main camera records 4K60.
        val physicalEngineReady = distinctLensIds.size >= 2 &&
            listedLensIds.size == distinctLensIds.size && wideSupports60
        report.append("\n" + tr("Camera2 direct photo:") + " ")
            .append(if (photoEngineReady) "OK (JPEG + preview IDs ${photoIds.joinToString()})" else
                tr("not available") + " (lenses ${distinctLensIds.joinToString()}, JPEG + preview ${photoIds.joinToString()})")
            .append("\n" + tr("Camera2 60 fps video:") + " ")
            .append(if (physicalEngineReady) "OK (IDs ${ids60.joinToString()})" else
                tr("not available") + " (60fps ${ids60.joinToString()})")
            .append('\n')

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

        // Needed only when the visible logical camera cannot reach every lens by itself
        val visibleCovers = logical != null && usedHiddenIds.isEmpty() &&
            logical.minZoom <= (detectedLenses.minOfOrNull { it.zoomFactor } ?: 1f) * 1.10f &&
            logical.maxZoom >= (detectedLenses.maxOfOrNull { it.zoomFactor } ?: 1f) * 0.90f
        val hiddenLogical = if (visibleCovers) null else findHiddenLogical(
            manager, distinctLensIds.toSet(), detectedLenses.map { it.zoomFactor }, excludedIds
        )
        hiddenLogical?.let { report.append(tr("Native switching: hidden logical ID {0}", it.first) + "\n") }

        // For the Motorola package only, use Camera2 on the visible logical camera as well.
        // If Camera2 cannot open it, the existing CameraX fallback remains available.
        val camera2Logical = logical?.takeIf {
            BuildConfig.APPLICATION_ID == "com.motorola.camera3" && visibleCovers && distinctLensIds.size >= 2
        }
        camera2Logical?.let { report.append(tr("Camera2 engine on logical ID {0}", it.id) + "\n") }

        val ultraWideLens = detectedLenses.firstOrNull {
            it.type == LensType.ULTRAWIDE && it.zoomFactor < 0.9f
        }
        val ultraWideAlternativeReady = logical != null &&
            logical.id in listedIds &&
            ultraWideLens != null &&
            ultraWideLens.id in logical.physical &&
            detectedLenses.any { it.type == LensType.WIDE }
        return BackCameraPlan(
            hiddenLogicalId = hiddenLogical?.first ?: camera2Logical?.id,
            hiddenLogicalSupports60 = hiddenLogical?.second?.let { supports60(hiddenLogical.first, it) }
                ?: (camera2Logical?.supports60 == true),
            logicalId = logical?.id,
            logicalMinZoom = logical?.minZoom ?: 1f,
            logicalMaxZoom = logical?.maxZoom ?: 1f,
            lenses = detectedLenses,
            lensIds = lensIds,
            lensZoomFactors = lensZoomFactors,
            physicalParentId = physicalParentId,
            logicalPhysicalIds = logical?.physical.orEmpty(),
            macroLens = bestMacroLens,
            macroMinFocusDiopters = bestDiopters,
            physicalEngineReady = physicalEngineReady,
            photoEngineReady = photoEngineReady,
            hiddenIds = usedHiddenIds,
            ultraWideAlternativeReady = ultraWideAlternativeReady,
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

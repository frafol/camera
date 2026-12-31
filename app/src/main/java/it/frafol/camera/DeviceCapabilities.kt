package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.os.Build
import android.media.AudioManager
import android.media.MediaCodecList
import android.media.MediaRecorder
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.util.Size
import it.frafol.camera.AppLog as Log

/**
 * What the hardware really EXPOSES (Camera2): the UI shows only the buttons and the
 * settings that make sense on this phone. Computed only once at startup.
 */
data class DeviceCapabilities(
    val hasFrontCamera: Boolean,
    val hasFlash: Boolean,
    val flashCameraIds: Set<String> = emptySet(),
    val hasUltraWide: Boolean,
    val hasTelephoto: Boolean,
    val macroCapable: Boolean,
    val supports60fps: Boolean,
    /** Exact resolutions with credible 60 FPS evidence on at least one rear sensor. */
    val video60Resolutions: Set<VideoRes> = emptySet(),
    /** Rear camera IDs with credible 60 FPS evidence at any supported resolution. */
    val video60CameraIds: Set<String> = emptySet(),
    /** Exact camera x resolution pairs with credible 60 FPS evidence. */
    val video60Formats: Set<Pair<String, VideoRes>> = emptySet(),
    val supports30fps: Boolean,
    val supportedResolutions: Set<VideoRes>,
    val edgeModes: Set<Int>,
    val noiseModes: Set<Int>,
    val shadingModes: Set<Int>,
    val distortionModes: Set<Int>,
    val awbModes: Set<Int>,
    val effectModes: Set<Int>,
    val opticalStabilization: Boolean,
    val electronicStabilization: Boolean,
    val aeLockAvailable: Boolean,
    val evMin: Float,
    val evMax: Float,
    val hevcEncoder: Boolean,
    val unprocessedAudio: Boolean,
    /** Game/rotation-vector sensor present: Horizon Lock can track roll. */
    val horizonLockSupported: Boolean = false,
    /** HAL guarantees a front+rear concurrent streaming set: Dual recording. */
    val dualRecordingSupported: Boolean = false,
    val dualFrontCameraId: String? = null,
    /** Rear IDs that can stream together with [dualFrontCameraId]. */
    val dualRearCameraIds: Set<String> = emptySet(),
    /** Translation key explaining why Dual recording is unavailable, when it is. */
    val dualUnavailableReasonKey: String? = null,
    /** Native high-speed formats (fixed 120/240 ranges); empty = interpolated fallback. */
    val slowMotionFormats: List<SlowMotionFormat> = emptyList(),
    /** RAW capability + RAW_SENSOR sizes on the main camera: RAW + JPEG can be offered. */
    val rawJpegSupported: Boolean = false,
    /** Preview + still + 720p/1080p encoder stream sizes exist: Motion Photo can be offered. */
    val motionPhotoSupported: Boolean = false,
    /** Camera IDs exposing DYNAMIC_RANGE_TEN_BIT + HLG10 (API 33+). */
    val log10CameraIds: Set<String> = emptySet(),
    /** Camera IDs exposing TONEMAP_MODE_CONTRAST_CURVE with curve points. */
    val flatCameraIds: Set<String> = emptySet(),
    /** HEVC Main10 encoder exists for at least 1080p30. */
    val hevcMain10Encoder: Boolean = false,
    /** Recordable RGB10_A2 EGL config exists. */
    val egl10Supported: Boolean = false
) {
    /** Any-camera evidence at this resolution; prefer the exact overload. */
    fun supports60(resolution: VideoRes): Boolean =
        if (video60Resolutions.isEmpty()) supports60fps else resolution in video60Resolutions

    /** Exact lens/path evidence: this camera at this resolution. */
    fun supports60(resolution: VideoRes, cameraId: String?): Boolean =
        cameraId != null && (cameraId to resolution) in video60Formats

    fun nativeSlowMotion(rate: SlowMotionRate): Boolean =
        slowMotionFormats.any { it.fps == rate.fps }

    fun isModeAvailable(mode: CaptureMode, profile: DeviceProfile): Boolean {
        if (!profile.isModeEnabled(mode)) return false
        return when (mode) {
            CaptureMode.MACRO -> macroCapable
            CaptureMode.HDR -> evMax >= 1f && evMin <= -1f
            CaptureMode.LIVE -> true
            // Honest gating: no roll sensor, no Horizon Lock; no concurrent
            // front+rear set from the HAL, no Dual recording (never faked).
            CaptureMode.HORIZON_LOCK -> horizonLockSupported
            CaptureMode.DUAL_RECORDING -> dualRecordingSupported
            else -> true
        }
    }

    /** Flash on this exact camera id (logical ids match when a physical child has the LED). */
    fun hasFlashFor(cameraId: String?): Boolean = cameraId != null && cameraId in flashCameraIds

    fun supportsEdge(mode: EdgeEnhanceMode) = mode.camera2Mode < 0 || mode.camera2Mode in edgeModes
    fun supportsNoise(mode: NoiseReductionSetting) = mode.camera2Mode < 0 || mode.camera2Mode in noiseModes
    fun supportsAwb(preset: AwbPreset) = preset.mode in awbModes

    fun supportsColorProfile(profile: ColorProfileSetting): Boolean = when (profile) {
        ColorProfileSetting.NATURAL -> true
        ColorProfileSetting.MONO -> CaptureRequest.CONTROL_EFFECT_MODE_MONO in effectModes
    }

    /** Profiles whose whole chain really exists on this phone. */
    fun availableVideoColorProfiles(): List<VideoColorProfile> = buildList {
        add(VideoColorProfile.OFF)
        if (log10CameraIds.isNotEmpty() && hevcMain10Encoder && egl10Supported) {
            add(VideoColorProfile.LOG10)
        }
        if (flatCameraIds.isNotEmpty()) add(VideoColorProfile.FLAT8)
    }

    fun supportsVideoColorProfile(profile: VideoColorProfile, cameraId: String?): Boolean =
        when (profile) {
            VideoColorProfile.OFF -> true
            VideoColorProfile.LOG10 -> cameraId != null && cameraId in log10CameraIds &&
                hevcMain10Encoder && egl10Supported
            VideoColorProfile.FLAT8 -> cameraId != null && cameraId in flatCameraIds
        }

    fun supportsStabilization(setting: StabilizationSetting): Boolean = when (setting) {
        StabilizationSetting.AUTO -> true
        StabilizationSetting.OFF -> opticalStabilization || electronicStabilization
        StabilizationSetting.OPTICAL -> opticalStabilization
        StabilizationSetting.ELECTRONIC -> electronicStabilization
    }

    companion object {
        private const val TAG = "DeviceCapabilities"

        /** Pure RAW gating rule, unit-tested. */
        fun rawRule(hasRawCapability: Boolean, rawSensorSizeCount: Int): Boolean =
            hasRawCapability && rawSensorSizeCount > 0

        private fun IntArray?.asIntSet(): Set<Int> = this?.toSet() ?: emptySet()

        fun probe(context: Context, plan: BackCameraPlan, profile: DeviceProfile): DeviceCapabilities {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var hasFront = false
            var mainBackId: String? = plan.logicalId ?: plan.lensIds[LensType.WIDE]
            try {
                for (id in manager.cameraIdList) {
                    val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
                    if (facing == CameraCharacteristics.LENS_FACING_FRONT) hasFront = true
                    if (mainBackId == null && facing == CameraCharacteristics.LENS_FACING_BACK) mainBackId = id
                }
            } catch (e: Exception) {
                Log.w(TAG, tr("Camera scan failed"), e)
            }

            val main: CameraCharacteristics? = try {
                mainBackId?.let { manager.getCameraCharacteristics(it) }
            } catch (_: Exception) { null }

            // Close focus: any rear sensor (logical or physical) that focuses within ~12 cm
            val idsToCheck = buildSet {
                mainBackId?.let { add(it) }
                addAll(plan.lensIds.values)
            }
            val macroByHardware = plan.macroMinFocusDiopters >= 8f || idsToCheck.any { id ->
                try {
                    val c = manager.getCameraCharacteristics(id)
                    (c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) >= 8f
                } catch (_: Exception) { false }
            }

            val fpsRanges = main?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            val fps30 = fpsRanges?.any { it.upper >= 30 } != false

            // 60 FPS is a camera x resolution property, not one AE-range boolean.
            // Some HALs cap CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES at 30 while
            // exposing a 16.7 ms recorder/PRIVATE stream and a 60 FPS
            // CamcorderProfile (the stock-camera 4K60 path). Probe logical,
            // every detected physical sensor (including a second telephoto),
            // physical children and the front camera, then keep the exact
            // resolutions that have credible evidence.
            val videoIds = buildSet {
                addAll(idsToCheck)
                addAll(plan.lenses.map { it.id })
                try {
                    for (id in manager.cameraIdList) {
                        val c = manager.getCameraCharacteristics(id)
                        add(id)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            addAll(c.physicalCameraIds)
                        }
                    }
                } catch (_: Exception) {}
            }
            val video60Resolutions = mutableSetOf<VideoRes>()
            val video60CameraIds = mutableSetOf<String>()
            val video60Formats = mutableSetOf<Pair<String, VideoRes>>()
            val resolutions = mutableSetOf<VideoRes>()
            val matrixLog = mutableListOf<String>()
            for (id in videoIds) {
                val c = try { manager.getCameraCharacteristics(id) } catch (_: Exception) { continue }
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
                val recorderSizes = try {
                    map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
                } catch (_: Exception) { emptyList() }
                val privateSizes = try {
                    map.getOutputSizes(ImageFormat.PRIVATE)?.toList().orEmpty()
                } catch (_: Exception) { emptyList() }
                val previewSizes = try {
                    map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                } catch (_: Exception) { emptyList() }
                val aeMax = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.maxOfOrNull { it.upper } ?: 0
                for (res in VideoRes.entries) {
                    val (w, h) = when (res) {
                        VideoRes.HD_720 -> 1280 to 720
                        VideoRes.FHD_1080 -> 1920 to 1080
                        VideoRes.UHD_4K -> 3840 to 2160
                    }
                    val exact = listOf(Size(w, h), Size(h, w))
                    val recorderSize = exact.firstOrNull { it in recorderSizes }
                    val privateSize = exact.firstOrNull { it in privateSizes }
                    if (facing == CameraCharacteristics.LENS_FACING_BACK &&
                        (recorderSize != null || privateSize != null)
                    ) resolutions += res
                    if (recorderSize == null && privateSize == null) continue
                    fun duration(klass: Class<*>, size: Size?): Long? = size?.let {
                        try {
                            map.getOutputMinFrameDuration(klass, it).takeIf { d -> d > 0L }
                        } catch (_: Exception) { null }
                    }
                    fun duration(format: Int, size: Size?): Long? = size?.let {
                        try {
                            map.getOutputMinFrameDuration(format, it).takeIf { d -> d > 0L }
                        } catch (_: Exception) { null }
                    }
                    val recorderDuration = duration(MediaRecorder::class.java, recorderSize)
                        ?: duration(ImageFormat.PRIVATE, privateSize)
                    val previewDuration = listOfNotNull(
                        duration(ImageFormat.PRIVATE, privateSize),
                        previewSizes.filter {
                            maxOf(it.width, it.height) <= 1920 &&
                                minOf(it.width, it.height) <= 1080
                        }.mapNotNull { duration(SurfaceTexture::class.java, it) }.minOrNull()
                    ).minOrNull()
                    val highSpeedMax = try {
                        exact.maxOfOrNull { size ->
                            map.getHighSpeedVideoFpsRangesFor(size).maxOfOrNull { it.upper } ?: 0
                        } ?: 0
                    } catch (_: Exception) { 0 }
                    val profileMax = VideoCapabilityProbe.profileMaxFps(id, Size(w, h))
                    val evidence = CameraCapabilityPolicy.VideoEvidence(
                        aeMaxFps = aeMax,
                        highSpeedMaxFps = highSpeedMax,
                        camcorderProfileMaxFps = profileMax,
                        recorderMinFrameDurationNs = recorderDuration,
                        previewMinFrameDurationNs = previewDuration,
                        encoderSupportsFormat = VideoCapabilityProbe.encoderSupports(Size(w, h), 60)
                    )
                    val supports = CameraCapabilityPolicy.supportsVideoFps(evidence, 60)
                    matrixLog += "$id/${res.name}:60=$supports ae=$aeMax hs=$highSpeedMax " +
                        "profile=$profileMax recDur=$recorderDuration prevDur=$previewDuration " +
                        "encoder=${evidence.encoderSupportsFormat}"
                    if (supports && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        video60Resolutions += res
                        video60CameraIds += id
                        video60Formats += id to res
                    }
                }
            }
            if (resolutions.isEmpty()) {
                resolutions += VideoRes.FHD_1080
                resolutions += VideoRes.HD_720
            }
            val fps60 = video60Resolutions.isNotEmpty()
            Log.i(TAG, "Video 60 capability matrix: ${matrixLog.joinToString(" | ")}")

            val evStep = main?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
            val evRange = main?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            // EV range limited to +-3 for comfortable finger control
            val evMin = if (evRange != null && evStep > 0f) (evRange.lower * evStep).coerceAtLeast(-3f) else 0f
            val evMax = if (evRange != null && evStep > 0f) (evRange.upper * evStep).coerceAtMost(3f) else 0f

            val ois = main?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                ?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            val eis = main?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
                ?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

            val hevc = try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                    info.isEncoder && info.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) }
                }
            } catch (_: Exception) { false }

            val unprocessed = try {
                (context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
                    ?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            } catch (_: Exception) { false }

            // Flash is per lens: the main camera may have the LED while the ultra-wide or
            // tele does not (and some logical cameras report no flash although a physical
            // child has one). Probe every back camera plus physical children.
            val flashIds = buildSet {
                try {
                    for (id in manager.cameraIdList) {
                        val c = manager.getCameraCharacteristics(id)
                        if (c.get(CameraCharacteristics.LENS_FACING) !=
                            CameraCharacteristics.LENS_FACING_BACK) continue
                        val own = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                        val child = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                            c.physicalCameraIds.any { childId ->
                                try {
                                    manager.getCameraCharacteristics(childId)
                                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                                } catch (_: Exception) { false }
                            }
                        } else false
                        if (own || child) add(id)
                    }
                } catch (_: Exception) {}
            }

            val dualProbe = DualCameraCapability.probe(context)

            // RAW + JPEG gating: REQUEST_AVAILABLE_CAPABILITIES_RAW plus real
            // RAW_SENSOR output sizes (CameraX does the DNG pairing/writing).
            val rawSupported = try {
                val capsArr = main?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val hasRawCap = capsArr?.contains(
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW
                ) == true
                val rawSizes = main?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR)
                hasRawCap && !rawSizes.isNullOrEmpty()
            } catch (_: Exception) { false }

            // Motion Photo gating: the HAL must expose a 720p+ private/encoder
            // stream next to JPEG stills; the real preview+still+encoder
            // combination is verified at bind time and the toggle hides if
            // binding it fails.
            val motionSupported = try {
                val map = main?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val privSizes = map?.getOutputSizes(android.graphics.ImageFormat.PRIVATE)
                val jpegSizes = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                !jpegSizes.isNullOrEmpty() && privSizes?.any {
                    maxOf(it.width, it.height) >= 1280 && minOf(it.width, it.height) >= 720
                } == true
            } catch (_: Exception) { false }

            // LOG/Flat support is per camera ID: a logical camera may expose
            // HLG10 while a physical ultra-wide/tele does not, and the UI and
            // lens switching must know the difference.
            val log10Ids = mutableSetOf<String>()
            val flatIds = mutableSetOf<String>()
            try {
                for (id in manager.cameraIdList) {
                    val c = manager.getCameraCharacteristics(id)
                    val toneModes = c.get(
                        CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES
                    )?.toSet().orEmpty()
                    val maxCurvePoints = c.get(
                        CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS
                    ) ?: 0
                    if (LogVideoSupport.flatRule(
                            CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE in toneModes,
                            maxCurvePoints
                        )
                    ) {
                        flatIds += id
                    }
                    if (Build.VERSION.SDK_INT >= 33) {
                        val capsArr = c.get(
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES
                        )
                        val profiles = c.get(
                            CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES
                        )
                        val hasTenBit = capsArr?.contains(
                            CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT
                        ) == true
                        val hasHlg10 = profiles?.supportedProfiles
                            ?.contains(DynamicRangeProfiles.HLG10) == true
                        if (hasTenBit && hasHlg10) log10Ids += id
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "LOG/Flat capability probe failed", e)
            }
            val main10Encoder = LogVideoSupport.supportsHevcMain10(1080, 1920, 30)
            val egl10 = LogVideoSupport.hasEgl10Config()
            if (log10Ids.isNotEmpty()) {
                Log.i(
                    TAG,
                    "LOG10 cameras=$log10Ids main10Encoder=$main10Encoder egl10=$egl10 flat=$flatIds"
                )
            }

            return DeviceCapabilities(
                hasFrontCamera = hasFront,
                hasFlash = flashIds.isNotEmpty(),
                flashCameraIds = flashIds,
                hasUltraWide = plan.lensIds.containsKey(LensType.ULTRAWIDE) ||
                    (plan.continuousZoom && plan.logicalMinZoom < 0.9f),
                hasTelephoto = plan.lensIds.containsKey(LensType.TELEPHOTO),
                macroCapable = profile.macroLens != null || macroByHardware,
                supports60fps = fps60,
                video60Resolutions = video60Resolutions,
                video60CameraIds = video60CameraIds,
                video60Formats = video60Formats,
                supports30fps = fps30,
                supportedResolutions = resolutions,
                edgeModes = main?.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES).asIntSet(),
                noiseModes = main?.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES).asIntSet(),
                shadingModes = main?.get(CameraCharacteristics.SHADING_AVAILABLE_MODES).asIntSet(),
                distortionModes = main?.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES).asIntSet(),
                awbModes = main?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES).asIntSet(),
                effectModes = main?.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS).asIntSet(),
                opticalStabilization = ois,
                electronicStabilization = eis,
                aeLockAvailable = main?.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true,
                evMin = evMin,
                evMax = evMax,
                hevcEncoder = hevc,
                unprocessedAudio = unprocessed,
                horizonLockSupported = HorizonRollTracker.isAvailable(context),
                dualRecordingSupported = dualProbe.supported,
                dualFrontCameraId = dualProbe.frontId,
                dualRearCameraIds = dualProbe.rearIds,
                dualUnavailableReasonKey = dualProbe.reasonKey,
                slowMotionFormats = probeSlowMotionFormats(context, idsToCheck),
                rawJpegSupported = rawSupported,
                motionPhotoSupported = motionSupported,
                log10CameraIds = log10Ids,
                flatCameraIds = flatIds,
                hevcMain10Encoder = main10Encoder,
                egl10Supported = egl10
            ).also { Log.i(TAG, "Detected capabilities: $it") }
        }
    }
}

package it.frafol.camera.config

import android.content.Context
import it.frafol.camera.*

/** Values exchanged with a config file. Enums travel by NAME, never by ordinal. */
sealed interface ConfigValue {
    data class Bool(val value: Boolean) : ConfigValue
    data class IntV(val value: Int) : ConfigValue
    data class LongV(val value: Long) : ConfigValue
    data class FloatV(val value: Float) : ConfigValue
    data class EnumV(val name: String) : ConfigValue
    fun display(): String = when (this) {
        is Bool -> if (value) tr("On") else tr("Off")
        is IntV -> value.toString()
        is LongV -> value.toString()
        is FloatV -> if (value == value.toInt().toFloat()) value.toInt().toString() else "%.3f".format(value).trimEnd('0').trimEnd('.')
        is EnumV -> name
    }
}

sealed interface ConfigType {
    data object Bool : ConfigType
    data class IntIn(val range: IntRange) : ConfigType
    data class LongIn(val range: LongRange) : ConfigType
    data class FloatIn(val range: ClosedFloatingPointRange<Float>) : ConfigType
    data class EnumNames(val names: List<String>) : ConfigType
}

/** Live objects a config reads from / writes to. Applying never restarts the app. */
class ConfigTargets(
    val context: Context,
    val settings: CameraSettingsState,
    val pro: ProControls,
    val caps: DeviceCapabilities,
    val profile: DeviceProfile,
    val live: () -> LiveStreamSettings,
    val setLive: (LiveStreamSettings) -> Unit,
    val tuning: it.frafol.camera.tuning.ImageTuningStore? = null
)

class ConfigEntry(
    val section: String,
    val key: String,
    val labelKey: String,
    val type: ConfigType,
    val defaultValue: ConfigValue,
    val deviceSpecific: Boolean,
    val get: (ConfigTargets) -> ConfigValue,
    val set: (ConfigTargets, ConfigValue) -> Unit
) {
    /** Null when [value] is acceptable, otherwise a user-facing reason key. */
    fun validate(value: ConfigValue): String? = when (val t = type) {
        ConfigType.Bool -> if (value is ConfigValue.Bool) null else "Wrong value type"
        is ConfigType.IntIn -> when {
            value !is ConfigValue.IntV -> "Wrong value type"
            value.value !in t.range -> "Value out of range"
            else -> null
        }
        is ConfigType.LongIn -> when {
            value !is ConfigValue.LongV -> "Wrong value type"
            value.value !in t.range -> "Value out of range"
            else -> null
        }
        is ConfigType.FloatIn -> when {
            value !is ConfigValue.FloatV -> "Wrong value type"
            !value.value.isFinite() || value.value !in t.range -> "Value out of range"
            else -> null
        }
        is ConfigType.EnumNames -> when {
            value !is ConfigValue.EnumV -> "Wrong value type"
            value.name !in t.names -> "Unsupported value on this phone"
            else -> null
        }
    }

    /** Hardware support check beyond the static range; null when supported. */
    fun unsupportedReason(t: ConfigTargets, value: ConfigValue): String? {
        if (validate(value) != null) return "Value out of range"
        val caps = t.caps
        val enumName = (value as? ConfigValue.EnumV)?.name
        val bool = (value as? ConfigValue.Bool)?.value
        val tuningParts = key.split('.')
        if (tuningParts.size == 4 && tuningParts[0] == "tuning") {
            val lensReason = when (tuningParts[1]) {
                "ULTRAWIDE" -> if (!caps.hasUltraWide) "Not supported on this phone" else null
                "TELE" -> if (!caps.hasTelephoto) "Not supported on this phone" else null
                "FRONT" -> if (!caps.hasFrontCamera) "Not supported on this phone" else null
                else -> null
            }
            if (lensReason != null) return lensReason
            return when (tuningParts[3]) {
                "ispEdge" -> {
                    val mode = enumName?.let { runCatching { EdgeEnhanceMode.valueOf(it) }.getOrNull() }
                    if (mode == null || (caps.edgeModes.isNotEmpty() && !caps.supportsEdge(mode))) {
                        "Not supported on this phone"
                    } else null
                }
                "ispNoise" -> {
                    val mode = enumName?.let { runCatching { NoiseReductionSetting.valueOf(it) }.getOrNull() }
                    if (mode == null || (caps.noiseModes.isNotEmpty() && !caps.supportsNoise(mode))) {
                        "Not supported on this phone"
                    } else null
                }
                else -> null
            }
        }
        return when (key) {
            "edgeMode" -> if (caps.edgeModes.isNotEmpty() && !caps.supportsEdge(EdgeEnhanceMode.valueOf(enumName!!))) "Not supported on this phone" else null
            "noiseReduction" -> if (caps.noiseModes.isNotEmpty() && !caps.supportsNoise(NoiseReductionSetting.valueOf(enumName!!))) "Not supported on this phone" else null
            "videoCodec", "timelapseCodec" -> if (enumName == "HEVC" && !caps.hevcEncoder) "Not supported on this phone" else null
            "awbMode" -> if (!caps.supportsAwb(AwbPreset.valueOf(enumName!!))) "Not supported on this phone" else null
            "colorProfile" -> if (!caps.supportsColorProfile(ColorProfileSetting.valueOf(enumName!!))) "Not supported on this phone" else null
            "videoStabilization" -> if (!caps.supportsStabilization(StabilizationSetting.valueOf(enumName!!))) "Not supported on this phone" else null
            "videoColorProfile" -> if (VideoColorProfile.valueOf(enumName!!) !in caps.availableVideoColorProfiles()) "Not supported on this phone" else null
            "audioSource" -> if (enumName == "UNPROCESSED" && !caps.unprocessedAudio) "Not supported on this phone" else null
            "lastVideoRes", "liveResolution" ->
                if (caps.supportedResolutions.none { it.name == enumName }) "Not supported on this phone" else null
            "lastFps" -> when (enumName) {
                "FPS_60" -> if (!caps.supports60fps) "Not supported on this phone" else null
                "FPS_30" -> if (!caps.supports30fps) "Not supported on this phone" else null
                else -> null
            }
            "liveFps" -> if ((value as ConfigValue.IntV).value >= 60 && !caps.supports60fps) "Not supported on this phone" else null
            "rawJpeg" -> if (bool == true && !caps.rawJpegSupported) "Not supported on this phone" else null
            "motionPhoto" -> if (bool == true && !caps.motionPhotoSupported) "Not supported on this phone" else null
            "distortionCorrection" ->
                if (bool == true && caps.distortionModes.isNotEmpty() &&
                    android.hardware.camera2.CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY !in caps.distortionModes
                ) "Not supported on this phone" else null
            "shadingCorrection" ->
                if (bool == true && caps.shadingModes.isNotEmpty() &&
                    android.hardware.camera2.CaptureRequest.SHADING_MODE_HIGH_QUALITY !in caps.shadingModes
                ) "Not supported on this phone" else null
            "evCompensation" -> {
                val ev = (value as ConfigValue.FloatV).value
                if (caps.evMax <= caps.evMin || ev !in caps.evMin..caps.evMax) {
                    "Not supported on this phone"
                } else null
            }
            else -> null
        }
    }
}

private fun entry(
    section: String, key: String, label: String, type: ConfigType, default: ConfigValue,
    deviceSpecific: Boolean = false,
    get: (ConfigTargets) -> ConfigValue, set: (ConfigTargets, ConfigValue) -> Unit
) = ConfigEntry(section, key, label, type, default, deviceSpecific, get, set)

/**
 * The single registry of exportable settings, used by export, import and tests.
 * Deliberately absent (never exported): live port and any stream URL/token/address,
 * Camera Link pairing state (session code, trusted device ids/names and token
 * hashes), updater state, diagnostic logs, setup/language state, learned
 * calibration data (sub-one zoom guard), file paths and personal data.
 */
object ConfigRegistry {
    val SECTIONS = listOf("photo", "video", "pro", "interface", "live", "transition", "tuning")
    fun sectionLabel(section: String): String = tr(
        when (section) {
            "photo" -> "Photo"; "video" -> "Video"; "pro" -> "Pro & Color"
            "interface" -> "Interface"; "live" -> "Live"; "tuning" -> "Image tuning"; else -> "Transition tuning"
        }
    )

    val entries: List<ConfigEntry> = listOf(
        entry("photo", "photoAspectRatio", "Photo aspect ratio", ConfigType.EnumNames(PhotoAspectRatio.entries.map { it.name }), ConfigValue.EnumV("RATIO_4_3"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.photoAspectRatio.name) }, set = { t, it -> t.settings.photoAspectRatio = PhotoAspectRatio.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "photoPriority", "Capture priority", ConfigType.EnumNames(PhotoCapturePriority.entries.map { it.name }), ConfigValue.EnumV("MAX_QUALITY"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.photoPriority.name) }, set = { t, it -> t.settings.photoPriority = PhotoCapturePriority.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "edgeMode", "Edge enhancement", ConfigType.EnumNames(EdgeEnhanceMode.entries.map { it.name }), ConfigValue.EnumV("DEVICE_DEFAULT"), deviceSpecific = true,
            get = { t -> ConfigValue.EnumV(t.settings.edgeMode.name) }, set = { t, it -> t.settings.edgeMode = EdgeEnhanceMode.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "noiseReduction", "Noise reduction", ConfigType.EnumNames(NoiseReductionSetting.entries.map { it.name }), ConfigValue.EnumV("DEVICE_DEFAULT"), deviceSpecific = true,
            get = { t -> ConfigValue.EnumV(t.settings.noiseReduction.name) }, set = { t, it -> t.settings.noiseReduction = NoiseReductionSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "portraitLighting", "Portrait lighting", ConfigType.EnumNames(PortraitLightingMode.entries.map { it.name }), ConfigValue.EnumV("NATURAL"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.portraitLighting.name) }, set = { t, it -> t.settings.portraitLighting = PortraitLightingMode.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "macroPeakingColor", "Focus peaking color", ConfigType.EnumNames(PeakingColor.entries.map { it.name }), ConfigValue.EnumV("RED"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.macroPeakingColor.name) }, set = { t, it -> t.settings.macroPeakingColor = PeakingColor.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "photoEnhanceStrength", "Enhance strength", ConfigType.EnumNames(EnhanceStrength.entries.map { it.name }), ConfigValue.EnumV("MEDIUM"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.photoEnhanceStrength.name) }, set = { t, it -> t.settings.photoEnhanceStrength = EnhanceStrength.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "colorBoost", "Color boost", ConfigType.EnumNames(ColorBoost.entries.map { it.name }), ConfigValue.EnumV("OFF"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.colorBoost.name) }, set = { t, it -> t.settings.colorBoost = ColorBoost.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "burstLength", "Burst length", ConfigType.EnumNames(BurstLength.entries.map { it.name }), ConfigValue.EnumV("TEN"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.burstLength.name) }, set = { t, it -> t.settings.burstLength = BurstLength.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "longExposureStyle", "Long exposure style", ConfigType.EnumNames(LongExposureStyle.entries.map { it.name }), ConfigValue.EnumV("SMOOTH"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.longExposureStyle.name) }, set = { t, it -> t.settings.longExposureStyle = LongExposureStyle.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "longExposureLength", "Long exposure length", ConfigType.EnumNames(LongExposureLength.entries.map { it.name }), ConfigValue.EnumV("MEDIUM"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.longExposureLength.name) }, set = { t, it -> t.settings.longExposureLength = LongExposureLength.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "distortionCorrection", "Distortion correction", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.distortionCorrection) }, set = { t, it -> t.settings.distortionCorrection = (it as ConfigValue.Bool).value }),
        entry("photo", "shadingCorrection", "Shading correction", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.shadingCorrection) }, set = { t, it -> t.settings.shadingCorrection = (it as ConfigValue.Bool).value }),
        entry("photo", "ultraHdr", "Ultra HDR", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.ultraHdr) }, set = { t, it -> t.settings.ultraHdr = (it as ConfigValue.Bool).value }),
        entry("photo", "motionPhoto", "Motion Photo", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.motionPhoto) }, set = { t, it -> t.settings.motionPhoto = (it as ConfigValue.Bool).value }),
        // Experimental multi-camera switch (default off). Hardware
        // dependent, hence deviceSpecific: it is not preselected when a
        // config from another phone is imported. The legacy ultra-wide
        // GL crop key is deliberately not exported; it only exists for
        // migration/rollback inside CameraSettingsState. Setting goes
        // through updateExperimentalAdaptiveMultiCamera so importing "off"
        // also clears the legacy experiment, like the settings switch.
        entry("photo", "experimentalAdaptiveMultiCamera", "Multi-Camera Switch (experimental)", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.experimentalAdaptiveMultiCamera) }, set = { t, it -> t.settings.updateExperimentalAdaptiveMultiCamera((it as ConfigValue.Bool).value) }),
        entry("photo", "forceAdaptiveMultiCamera", "Force Multi-Camera Switch", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.forceAdaptiveMultiCamera) }, set = { t, it -> t.settings.forceAdaptiveMultiCamera = (it as ConfigValue.Bool).value }),
        entry("photo", "highResolutionAdaptivePreview", "High-resolution preview (multi-camera)", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.highResolutionAdaptivePreview) }, set = { t, it -> t.settings.highResolutionAdaptivePreview = (it as ConfigValue.Bool).value }),
        entry("photo", "adaptiveLensCrossfade", "Crossfade on lens change (multi-camera)", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.adaptiveLensCrossfade) }, set = { t, it -> t.settings.adaptiveLensCrossfade = (it as ConfigValue.Bool).value }),
        entry("photo", "adaptiveLensCrossfadeMs", "Crossfade duration (ms)", ConfigType.IntIn(AdaptiveSourceTransitionPolicy.MIN_CROSSFADE_MS..AdaptiveSourceTransitionPolicy.MAX_CROSSFADE_MS), ConfigValue.IntV(AdaptiveSourceTransitionPolicy.DEFAULT_CROSSFADE_MS), deviceSpecific = true,
            get = { t -> ConfigValue.IntV(AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs(t.settings.adaptiveLensCrossfadeMs)) }, set = { t, it -> t.settings.adaptiveLensCrossfadeMs = AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs((it as ConfigValue.IntV).value) }),
        entry("photo", "rawJpeg", "RAW + JPEG", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.rawJpeg) }, set = { t, it -> t.settings.rawJpeg = (it as ConfigValue.Bool).value }),
        entry("photo", "highResolution", "High resolution", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(t.settings.highResolution) }, set = { t, it -> t.settings.highResolution = (it as ConfigValue.Bool).value }),
        entry("photo", "macroFocusPeaking", "Macro focus peaking", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.macroFocusPeaking) }, set = { t, it -> t.settings.macroFocusPeaking = (it as ConfigValue.Bool).value }),
        entry("photo", "mirrorFrontPhoto", "Mirror front photo", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.mirrorFrontPhoto) }, set = { t, it -> t.settings.mirrorFrontPhoto = (it as ConfigValue.Bool).value }),
        entry("photo", "photoEnhance", "Photo enhance", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.photoEnhance) }, set = { t, it -> t.settings.photoEnhance = (it as ConfigValue.Bool).value }),
        entry("photo", "smartDenoise", "Smart denoise", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.smartDenoise) }, set = { t, it -> t.settings.smartDenoise = (it as ConfigValue.Bool).value }),
        entry("photo", "neuralDenoise", "Neural denoise", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.neuralDenoise) }, set = { t, it -> t.settings.neuralDenoise = (it as ConfigValue.Bool).value }),
        entry("photo", "multiFrameStills", "Multi-frame stills", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.multiFrameStills) }, set = { t, it -> t.settings.multiFrameStills = (it as ConfigValue.Bool).value }),
        entry("photo", "documentColor", "Document color", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.documentColor) }, set = { t, it -> t.settings.documentColor = (it as ConfigValue.Bool).value }),
        entry("photo", "jpegQuality", "JPEG quality", ConfigType.IntIn(70..100), ConfigValue.IntV(100), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.settings.jpegQuality) }, set = { t, it -> t.settings.jpegQuality = (it as ConfigValue.IntV).value }),
        entry("photo", "timerSeconds", "Timer (seconds)", ConfigType.IntIn(0..30), ConfigValue.IntV(0), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(PhotoTimer.normalize(t.settings.timerSeconds)) },
            set = { t, it -> t.settings.timerSeconds = PhotoTimer.normalize((it as ConfigValue.IntV).value) }),
        entry("photo", "portraitAperture", "Portrait aperture", ConfigType.FloatIn(1.4f..16f), ConfigValue.FloatV(2.0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.settings.portraitAperture) }, set = { t, it -> t.settings.portraitAperture = (it as ConfigValue.FloatV).value }),
        entry("photo", "portraitBlurStrength", "Portrait blur", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0.72f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.settings.portraitBlurStrength) }, set = { t, it -> t.settings.portraitBlurStrength = (it as ConfigValue.FloatV).value }),
        entry("photo", "macroDefaultZoom", "Macro default zoom", ConfigType.FloatIn(1.0f..3.0f), ConfigValue.FloatV(1.5f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(t.settings.macroDefaultZoom) }, set = { t, it -> t.settings.macroDefaultZoom = (it as ConfigValue.FloatV).value }),
        entry("video", "videoAspectRatio", "Video aspect ratio", ConfigType.EnumNames(VideoAspectRatio.entries.map { it.name }), ConfigValue.EnumV("RATIO_16_9"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.videoAspectRatio.name) }, set = { t, it -> t.settings.videoAspectRatio = VideoAspectRatio.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "lastVideoRes", "Video resolution", ConfigType.EnumNames(VideoRes.entries.map { it.name }), ConfigValue.EnumV("FHD_1080"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.lastVideoRes.name) }, set = { t, it -> t.settings.lastVideoRes = VideoRes.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "lastFps", "Video frame rate", ConfigType.EnumNames(TargetFps.entries.map { it.name }), ConfigValue.EnumV("FPS_30"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.lastFps.name) }, set = { t, it -> t.settings.lastFps = TargetFps.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "videoCodec", "Video codec", ConfigType.EnumNames(VideoCodecSetting.entries.map { it.name }), ConfigValue.EnumV("H264"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.videoCodec.name) }, set = { t, it -> t.settings.videoCodec = VideoCodecSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "videoBitrateMode", "Video bitrate", ConfigType.EnumNames(VideoBitrateSetting.entries.map { it.name }), ConfigValue.EnumV("AUTO"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.videoBitrateMode.name) }, set = { t, it -> t.settings.videoBitrateMode = VideoBitrateSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "videoStabilization", "Stabilization", ConfigType.EnumNames(StabilizationSetting.entries.map { it.name }), ConfigValue.EnumV("AUTO"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.videoStabilization.name) }, set = { t, it -> t.settings.videoStabilization = StabilizationSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "audioSource", "Audio source", ConfigType.EnumNames(AudioSourceSetting.entries.map { it.name }), ConfigValue.EnumV("CAMCORDER"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.audioSource.name) }, set = { t, it -> t.settings.audioSource = AudioSourceSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "videoDenoiseStrength", "Video denoise strength", ConfigType.EnumNames(EnhanceStrength.entries.map { it.name }), ConfigValue.EnumV("MEDIUM"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.videoDenoiseStrength.name) }, set = { t, it -> t.settings.videoDenoiseStrength = EnhanceStrength.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "audioEnabled", "Record audio", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.audioEnabled) }, set = { t, it -> t.settings.audioEnabled = (it as ConfigValue.Bool).value }),
        entry("video", "lockAeDuringRec", "Lock exposure while recording", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.lockAeDuringRec) }, set = { t, it -> t.settings.lockAeDuringRec = (it as ConfigValue.Bool).value }),
        entry("video", "videoDenoise", "Video denoise", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.videoDenoise) }, set = { t, it -> t.settings.videoDenoise = (it as ConfigValue.Bool).value }),
        entry("video", "videoStylePreview", "Video style preview", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.videoStylePreview) }, set = { t, it -> t.settings.videoStylePreview = (it as ConfigValue.Bool).value }),
        entry("video", "audioBitrate", "Audio bitrate", ConfigType.IntIn(32000..512000), ConfigValue.IntV(192000), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.settings.audioBitrate) }, set = { t, it -> t.settings.audioBitrate = (it as ConfigValue.IntV).value }),
        entry("video", "audioSampleRate", "Audio sample rate", ConfigType.IntIn(8000..96000), ConfigValue.IntV(48000), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.settings.audioSampleRate) }, set = { t, it -> t.settings.audioSampleRate = (it as ConfigValue.IntV).value }),
        entry("video", "horizonMaxRoll", "Horizon Lock maximum angle", ConfigType.EnumNames(HorizonMaxRoll.entries.map { it.name }), ConfigValue.EnumV("FULL_360"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.horizonMaxRoll.name) }, set = { t, it -> t.settings.horizonMaxRoll = HorizonMaxRoll.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "dualPipCorner", "Dual recording PiP corner", ConfigType.EnumNames(DualPipCorner.entries.map { it.name }), ConfigValue.EnumV("TOP_RIGHT"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.dualPipCorner.name) }, set = { t, it -> t.settings.dualPipCorner = DualPipCorner.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "dualPipSize", "Dual recording PiP size", ConfigType.EnumNames(DualPipSize.entries.map { it.name }), ConfigValue.EnumV("MEDIUM"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.dualPipSize.name) }, set = { t, it -> t.settings.dualPipSize = DualPipSize.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "dualMainFront", "Dual recording front camera fullscreen", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.dualMainFront) }, set = { t, it -> t.settings.dualMainFront = (it as ConfigValue.Bool).value }),
        entry("photo", "photosphereQuality", "Photosphere quality", ConfigType.EnumNames(PhotosphereQuality.entries.map { it.name }), ConfigValue.EnumV("HIGH"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.photosphereQuality.name) }, set = { t, it -> t.settings.photosphereQuality = PhotosphereQuality.valueOf((it as ConfigValue.EnumV).name) }),
        entry("photo", "photosphereCoverage", "Photosphere coverage", ConfigType.EnumNames(PhotosphereCoverageSetting.entries.map { it.name }), ConfigValue.EnumV("FULL"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.photosphereCoverage.name) }, set = { t, it -> t.settings.photosphereCoverage = PhotosphereCoverageSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "timelapseInterval", "Timelapse interval", ConfigType.EnumNames(TimelapseInterval.entries.map { it.name }), ConfigValue.EnumV("ONE_SECOND"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.timelapseInterval.name) }, set = { t, it -> t.settings.timelapseInterval = TimelapseInterval.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "timelapseMaxDuration", "Timelapse maximum duration", ConfigType.EnumNames(TimelapseMaxDuration.entries.map { it.name }), ConfigValue.EnumV("OFF"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.timelapseMaxDuration.name) }, set = { t, it -> t.settings.timelapseMaxDuration = TimelapseMaxDuration.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "timelapseCodec", "Timelapse codec", ConfigType.EnumNames(TimelapseCodec.entries.map { it.name }), ConfigValue.EnumV("H264"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.timelapseCodec.name) }, set = { t, it -> t.settings.timelapseCodec = TimelapseCodec.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "timelapseAdaptiveExposure", "Timelapse adaptive exposure", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.timelapseAdaptiveExposure) }, set = { t, it -> t.settings.timelapseAdaptiveExposure = (it as ConfigValue.Bool).value }),
        entry("video", "timelapseStyle", "Timelapse style", ConfigType.EnumNames(TimelapseStyle.entries.map { it.name }), ConfigValue.EnumV("TIMELAPSE"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.timelapseStyle.name) }, set = { t, it -> t.settings.timelapseStyle = TimelapseStyle.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "slowMotionRate", "Slow motion rate", ConfigType.EnumNames(SlowMotionRate.entries.map { it.name }), ConfigValue.EnumV("FPS_120"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.slowMotionRate.name) }, set = { t, it -> t.settings.slowMotionRate = SlowMotionRate.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "videoColorProfile", "Video color profile", ConfigType.EnumNames(VideoColorProfile.entries.map { it.name }), ConfigValue.EnumV("OFF"), deviceSpecific = true,
            get = { t -> ConfigValue.EnumV(t.settings.videoColorProfile.name) }, set = { t, it -> t.settings.videoColorProfile = VideoColorProfile.valueOf((it as ConfigValue.EnumV).name) }),
        entry("video", "logPreviewLut", "LOG preview LUT", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.logPreviewLut) }, set = { t, it -> t.settings.logPreviewLut = (it as ConfigValue.Bool).value }),
        entry("video", "logLockExposureIsoWb", "Lock exposure ISO and white balance", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.logLockExposureIsoWb) }, set = { t, it -> t.settings.logLockExposureIsoWb = (it as ConfigValue.Bool).value }),
        entry("video", "cinematicBlurIntensity", "Cinematic background blur", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0.45f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.settings.cinematicBlurIntensity) }, set = { t, it -> t.settings.cinematicBlurIntensity = (it as ConfigValue.FloatV).value }),
        entry("video", "cinematicAperture", "Cinematic aperture", ConfigType.FloatIn(1.4f..16f), ConfigValue.FloatV(2.8f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.settings.cinematicAperture) }, set = { t, it ->
                t.settings.cinematicAperture = (it as ConfigValue.FloatV).value
                t.settings.cinematicBlurIntensity =
                    CinematicRedesign.apertureToIntensity(t.settings.cinematicAperture)
            }),
        entry("video", "cinematicPreviewEffect", "Cinematic preview effect", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.cinematicPreviewEffect) }, set = { t, it -> t.settings.cinematicPreviewEffect = (it as ConfigValue.Bool).value }),
        entry("video", "cinematicDebugEnabled", "Cinematic debug overlay", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.cinematicDebugEnabled) }, set = { t, it -> t.settings.cinematicDebugEnabled = (it as ConfigValue.Bool).value }),
        entry("video", "cinematicDebugView", "Cinematic debug view", ConfigType.IntIn(0..5), ConfigValue.IntV(0), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.settings.cinematicDebugView) }, set = { t, it -> t.settings.cinematicDebugView = (it as ConfigValue.IntV).value.coerceIn(0, 5) }),
        entry("video", "hyperlapseSpeed", "Hyperlapse speed", ConfigType.EnumNames(HyperlapseSpeed.entries.map { it.name }), ConfigValue.EnumV("X2"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.hyperlapseSpeed.name) }, set = { t, it -> t.settings.hyperlapseSpeed = HyperlapseSpeed.valueOf((it as ConfigValue.EnumV).name) }),
        entry("pro", "manualExposure", "Manual exposure", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.pro.manualExposure) }, set = { t, it -> t.pro.manualExposure = (it as ConfigValue.Bool).value }),
        entry("pro", "manualFocus", "Manual focus", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.pro.manualFocus) }, set = { t, it -> t.pro.manualFocus = (it as ConfigValue.Bool).value }),
        entry("pro", "bakeLook", "Bake look into photo", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.pro.bakeLook) }, set = { t, it -> t.pro.bakeLook = (it as ConfigValue.Bool).value }),
        entry("pro", "showHistogram", "Histogram", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.pro.showHistogram) }, set = { t, it -> t.pro.showHistogram = (it as ConfigValue.Bool).value }),
        entry("pro", "showZebra", "Zebra", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.pro.showZebra) }, set = { t, it -> t.pro.showZebra = (it as ConfigValue.Bool).value }),
        entry("pro", "showPeaking", "Focus peaking", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.pro.showPeaking) }, set = { t, it -> t.pro.showPeaking = (it as ConfigValue.Bool).value }),
        entry("pro", "iso", "ISO", ConfigType.IntIn(25..6400), ConfigValue.IntV(200), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.pro.iso) }, set = { t, it -> t.pro.iso = (it as ConfigValue.IntV).value }),
        entry("pro", "exposureNs", "Exposure time (ns)", ConfigType.LongIn(100000L..4000000000L), ConfigValue.LongV(10000000L), deviceSpecific = false,
            get = { t -> ConfigValue.LongV(t.pro.exposureNs) }, set = { t, it -> t.pro.exposureNs = (it as ConfigValue.LongV).value }),
        entry("pro", "focusRatio", "Focus position", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0.3f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.focusRatio) }, set = { t, it -> t.pro.focusRatio = (it as ConfigValue.FloatV).value }),
        entry("pro", "brightness", "Brightness", ConfigType.FloatIn(-1f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.brightness) }, set = { t, it -> t.pro.brightness = (it as ConfigValue.FloatV).value }),
        entry("pro", "contrast", "Contrast", ConfigType.FloatIn(-1f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.contrast) }, set = { t, it -> t.pro.contrast = (it as ConfigValue.FloatV).value }),
        entry("pro", "saturation", "Saturation", ConfigType.FloatIn(-1f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.saturation) }, set = { t, it -> t.pro.saturation = (it as ConfigValue.FloatV).value }),
        entry("pro", "warmth", "Warmth", ConfigType.FloatIn(-1f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.warmth) }, set = { t, it -> t.pro.warmth = (it as ConfigValue.FloatV).value }),
        entry("pro", "tint", "Tint", ConfigType.FloatIn(-1f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.tint) }, set = { t, it -> t.pro.tint = (it as ConfigValue.FloatV).value }),
        entry("pro", "fade", "Fade", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.fade) }, set = { t, it -> t.pro.fade = (it as ConfigValue.FloatV).value }),
        entry("pro", "vignette", "Vignette", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.vignette) }, set = { t, it -> t.pro.vignette = (it as ConfigValue.FloatV).value }),
        entry("pro", "grain", "Grain", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.pro.grain) }, set = { t, it -> t.pro.grain = (it as ConfigValue.FloatV).value }),
        entry("pro", "evCompensation", "Exposure compensation", ConfigType.FloatIn(-3f..3f), ConfigValue.FloatV(0f), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(t.settings.evCompensation) }, set = { t, it -> t.settings.evCompensation = (it as ConfigValue.FloatV).value }),
        entry("pro", "awbMode", "White balance", ConfigType.EnumNames(AwbPreset.entries.map { it.name }), ConfigValue.EnumV("AUTO"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.awbMode.name) }, set = { t, it -> t.settings.awbMode = AwbPreset.valueOf((it as ConfigValue.EnumV).name) }),
        entry("pro", "colorProfile", "Color profile", ConfigType.EnumNames(ColorProfileSetting.entries.map { it.name }), ConfigValue.EnumV("NATURAL"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.colorProfile.name) }, set = { t, it -> t.settings.colorProfile = ColorProfileSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("interface", "gridStyle", "Grid", ConfigType.EnumNames(GridStyle.entries.map { it.name }), ConfigValue.EnumV("NONE"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.gridStyle.name) }, set = { t, it -> t.settings.gridStyle = GridStyle.valueOf((it as ConfigValue.EnumV).name) }),
        entry("interface", "zoomBadgeMode", "Zoom badge", ConfigType.EnumNames(ZoomBadgeMode.entries.map { it.name }), ConfigValue.EnumV("ALWAYS"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.zoomBadgeMode.name) }, set = { t, it -> t.settings.zoomBadgeMode = ZoomBadgeMode.valueOf((it as ConfigValue.EnumV).name) }),
        entry("interface", "hapticIntensity", "Haptics", ConfigType.EnumNames(HapticIntensity.entries.map { it.name }), ConfigValue.EnumV("MEDIUM"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.hapticIntensity.name) }, set = { t, it -> t.settings.hapticIntensity = HapticIntensity.valueOf((it as ConfigValue.EnumV).name) }),
        entry("interface", "volumeKeyAction", "Volume keys", ConfigType.EnumNames(VolumeKeyAction.entries.map { it.name }), ConfigValue.EnumV("SHUTTER"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.volumeKeyAction.name) }, set = { t, it -> t.settings.volumeKeyAction = VolumeKeyAction.valueOf((it as ConfigValue.EnumV).name) }),
        entry("interface", "filePrefix", "File name prefix", ConfigType.EnumNames(FilePrefixSetting.entries.map { it.name }), ConfigValue.EnumV("CAMERA"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.settings.filePrefix.name) }, set = { t, it -> t.settings.filePrefix = FilePrefixSetting.valueOf((it as ConfigValue.EnumV).name) }),
        entry("interface", "uiScale", "Interface size", ConfigType.FloatIn(UiScalePolicy.STANDARD..UiScalePolicy.MAX), ConfigValue.FloatV(UiScalePolicy.STANDARD), deviceSpecific = false,
            get = { t -> ConfigValue.FloatV(UiScalePolicy.normalize(t.settings.uiScale)) }, set = { t, it -> t.settings.uiScale = UiScalePolicy.normalize((it as ConfigValue.FloatV).value) }),
        entry("interface", "horizonLevelEnabled", "Horizon level", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.horizonLevelEnabled) }, set = { t, it -> t.settings.horizonLevelEnabled = (it as ConfigValue.Bool).value }),
        entry("interface", "maxScreenBrightness", "Maximum screen brightness", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.maxScreenBrightness) }, set = { t, it -> t.settings.maxScreenBrightness = (it as ConfigValue.Bool).value }),
        entry("interface", "shutterSound", "Shutter sound", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.shutterSound) }, set = { t, it -> t.settings.shutterSound = (it as ConfigValue.Bool).value }),
        entry("interface", "showEvHud", "Exposure HUD", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.showEvHud) }, set = { t, it -> t.settings.showEvHud = (it as ConfigValue.Bool).value }),
        entry("interface", "qrScan", "QR scanning", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.qrScan) }, set = { t, it -> t.settings.qrScan = (it as ConfigValue.Bool).value }),
        entry("interface", "liquidGlass", "Liquid glass", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.liquidGlass) }, set = { t, it -> t.settings.liquidGlass = (it as ConfigValue.Bool).value }),
        entry("interface", "liquidGlassMotion", "Liquid glass motion", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.settings.liquidGlassMotion) }, set = { t, it -> t.settings.liquidGlassMotion = (it as ConfigValue.Bool).value }),
        entry("live", "liveResolution", "Live resolution", ConfigType.EnumNames(LiveStreamResolution.entries.map { it.name }), ConfigValue.EnumV("FHD_1080"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.live().resolution.name) }, set = { t, it -> t.setLive(t.live().copy(resolution = LiveStreamResolution.valueOf((it as ConfigValue.EnumV).name))) }),
        entry("live", "liveConnectionMode", "Live connection", ConfigType.EnumNames(LiveConnectionMode.entries.map { it.name }), ConfigValue.EnumV("WIFI"), deviceSpecific = false,
            get = { t -> ConfigValue.EnumV(t.live().connectionMode.name) }, set = { t, it -> t.setLive(t.live().copy(connectionMode = LiveConnectionMode.valueOf((it as ConfigValue.EnumV).name))) }),
        entry("live", "liveFps", "Live frame rate", ConfigType.IntIn(15..60), ConfigValue.IntV(30), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.live().fps) }, set = { t, it -> t.setLive(t.live().copy(fps = (it as ConfigValue.IntV).value)) }),
        entry("live", "liveBitrateBps", "Live bitrate", ConfigType.IntIn(1000000..50000000), ConfigValue.IntV(10000000), deviceSpecific = false,
            get = { t -> ConfigValue.IntV(t.live().bitrateBps) }, set = { t, it -> t.setLive(t.live().copy(bitrateBps = (it as ConfigValue.IntV).value)) }),
        entry("live", "liveAudioEnabled", "Live audio", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.live().audioEnabled) }, set = { t, it -> t.setLive(t.live().copy(audioEnabled = (it as ConfigValue.Bool).value)) }),
        entry("live", "liveLowLatency", "Live low latency", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = false,
            get = { t -> ConfigValue.Bool(t.live().lowLatency) }, set = { t, it -> t.setLive(t.live().copy(lowLatency = (it as ConfigValue.Bool).value)) }),
        entry("transition", "blurMax", "Blur maximum", ConfigType.FloatIn(0f..0.25f), ConfigValue.FloatV(0f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.blurMax) }, set = { t, it -> TransitionTuning.blurMax = (it as ConfigValue.FloatV).value }),
        entry("transition", "blurInMs", "Blur ramp (ms)", ConfigType.FloatIn(0f..400f), ConfigValue.FloatV(140f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.blurInMs) }, set = { t, it -> TransitionTuning.blurInMs = (it as ConfigValue.FloatV).value }),
        entry("transition", "gapZoomMs", "Gap zoom (ms)", ConfigType.FloatIn(100f..1000f), ConfigValue.FloatV(450f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.gapZoomMs) }, set = { t, it -> TransitionTuning.gapZoomMs = (it as ConfigValue.FloatV).value }),
        entry("transition", "revealMs", "Reveal (ms)", ConfigType.FloatIn(100f..900f), ConfigValue.FloatV(380f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.revealMs) }, set = { t, it -> TransitionTuning.revealMs = (it as ConfigValue.FloatV).value }),
        entry("transition", "colorMatch", "Color match", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(1f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.colorMatch) }, set = { t, it -> TransitionTuning.colorMatch = (it as ConfigValue.FloatV).value }),
        entry("transition", "ultraFactor", "Ultrawide factor", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0.5f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.ultraFactor) }, set = { t, it -> TransitionTuning.ultraFactor = (it as ConfigValue.FloatV).value }),
        entry("transition", "teleFactor", "Telephoto factor", ConfigType.FloatIn(0f..5f), ConfigValue.FloatV(3.0f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.teleFactor) }, set = { t, it -> TransitionTuning.teleFactor = (it as ConfigValue.FloatV).value }),
        entry("transition", "zoomStiffness", "Zoom stiffness", ConfigType.FloatIn(80f..320f), ConfigValue.FloatV(195f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.zoomStiffness) }, set = { t, it -> TransitionTuning.zoomStiffness = (it as ConfigValue.FloatV).value }),
        entry("transition", "zoomDamping", "Zoom damping", ConfigType.FloatIn(0.75f..1.15f), ConfigValue.FloatV(1.0f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.zoomDamping) }, set = { t, it -> TransitionTuning.zoomDamping = (it as ConfigValue.FloatV).value }),
        entry("transition", "pinchSensitivity", "Pinch sensitivity", ConfigType.FloatIn(0.5f..2.0f), ConfigValue.FloatV(1.0f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.pinchSensitivity) }, set = { t, it -> TransitionTuning.pinchSensitivity = (it as ConfigValue.FloatV).value }),
        entry("transition", "glSharpen", "GL sharpening", ConfigType.FloatIn(0f..1f), ConfigValue.FloatV(0.35f), deviceSpecific = true,
            get = { t -> ConfigValue.FloatV(TransitionTuning.glSharpen) }, set = { t, it -> TransitionTuning.glSharpen = (it as ConfigValue.FloatV).value }),
        entry("transition", "settleFrames", "Settle frames", ConfigType.IntIn(1..15), ConfigValue.IntV(4), deviceSpecific = true,
            get = { t -> ConfigValue.IntV(TransitionTuning.settleFrames) }, set = { t, it -> TransitionTuning.settleFrames = (it as ConfigValue.IntV).value }),
        entry("transition", "lookAhead", "Look ahead", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(TransitionTuning.lookAhead) }, set = { t, it -> TransitionTuning.lookAhead = (it as ConfigValue.Bool).value }),
        entry("transition", "zoomCalibration", "Zoom calibration", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(TransitionTuning.zoomCalibration) }, set = { t, it -> TransitionTuning.zoomCalibration = (it as ConfigValue.Bool).value }),
        entry("transition", "subFrameZoomInterp", "Sub-frame zoom interpolation", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(TransitionTuning.subFrameZoomInterp) }, set = { t, it -> TransitionTuning.subFrameZoomInterp = (it as ConfigValue.Bool).value }),
        entry("transition", "performanceMode", "Performance mode", ConfigType.Bool, ConfigValue.Bool(false), deviceSpecific = true,
            get = { t -> ConfigValue.Bool(TransitionTuning.performanceMode) }, set = { t, it -> TransitionTuning.performanceMode = (it as ConfigValue.Bool).value })
    ) + tuningEntries()

    /** Every image-tuning parameter, per lens and per mode: tuning.<lens>.<mode>.<param>. */
    private fun tuningEntries(): List<ConfigEntry> {
        val out = mutableListOf<ConfigEntry>()
        for (lens in it.frafol.camera.tuning.TuningLens.entries) for (mode in it.frafol.camera.tuning.TuningMode.entries) {
            fun f(param: String, label: String, range: ClosedFloatingPointRange<Float>, def: Float,
                  get: (it.frafol.camera.tuning.TuningValues) -> Float,
                  set: (it.frafol.camera.tuning.TuningValues, Float) -> it.frafol.camera.tuning.TuningValues) {
                out += entry("tuning", "tuning.${lens.name}.${mode.name}.$param", label, ConfigType.FloatIn(range), ConfigValue.FloatV(def), deviceSpecific = lens != it.frafol.camera.tuning.TuningLens.MAIN,
                    get = { t -> ConfigValue.FloatV(t.tuning?.let { s -> get(s.get(lens, mode)) } ?: def) },
                    set = { t, it2 -> t.tuning?.let { s -> s.set(lens, mode, set(s.get(lens, mode), (it2 as ConfigValue.FloatV).value)) } })
            }
            fun i(param: String, label: String, range: IntRange, def: Int,
                  get: (it.frafol.camera.tuning.TuningValues) -> Int,
                  set: (it.frafol.camera.tuning.TuningValues, Int) -> it.frafol.camera.tuning.TuningValues) {
                out += entry("tuning", "tuning.${lens.name}.${mode.name}.$param", label, ConfigType.IntIn(range), ConfigValue.IntV(def), deviceSpecific = lens != it.frafol.camera.tuning.TuningLens.MAIN,
                    get = { t -> ConfigValue.IntV(t.tuning?.let { s -> get(s.get(lens, mode)) } ?: def) },
                    set = { t, it2 -> t.tuning?.let { s -> s.set(lens, mode, set(s.get(lens, mode), (it2 as ConfigValue.IntV).value)) } })
            }
            fun e(param: String, label: String, names: List<String>, def: String,
                  get: (it.frafol.camera.tuning.TuningValues) -> String,
                  set: (it.frafol.camera.tuning.TuningValues, String) -> it.frafol.camera.tuning.TuningValues) {
                out += entry("tuning", "tuning.${lens.name}.${mode.name}.$param", label, ConfigType.EnumNames(names), ConfigValue.EnumV(def), deviceSpecific = lens != it.frafol.camera.tuning.TuningLens.MAIN,
                    get = { t -> ConfigValue.EnumV(t.tuning?.let { s -> get(s.get(lens, mode)) } ?: def) },
                    set = { t, it2 -> t.tuning?.let { s -> s.set(lens, mode, set(s.get(lens, mode), (it2 as ConfigValue.EnumV).name)) } })
            }
            f("saturation", "Saturation", -1f..1f, 0f, { it.saturation }, { v, x -> v.copy(saturation = x) })
            f("vibrance", "Vibrance", -1f..1f, 0f, { it.vibrance }, { v, x -> v.copy(vibrance = x) })
            f("contrast", "Contrast", -1f..1f, 0f, { it.contrast }, { v, x -> v.copy(contrast = x) })
            f("brightness", "Brightness", -1f..1f, 0f, { it.brightness }, { v, x -> v.copy(brightness = x) })
            f("gamma", "Gamma", -1f..1f, 0f, { it.gamma }, { v, x -> v.copy(gamma = x) })
            f("highlights", "Highlights", -1f..1f, 0f, { it.highlights }, { v, x -> v.copy(highlights = x) })
            f("shadows", "Shadows", -1f..1f, 0f, { it.shadows }, { v, x -> v.copy(shadows = x) })
            f("blackPoint", "Black point", 0f..0.5f, 0f, { it.blackPoint }, { v, x -> v.copy(blackPoint = x) })
            f("whitePoint", "White point", 0f..0.5f, 0f, { it.whitePoint }, { v, x -> v.copy(whitePoint = x) })
            f("curveShadow", "Tone curve shadows", 0f..0.6f, 0.25f, { it.curveShadow }, { v, x -> v.copy(curveShadow = x) })
            f("curveMid", "Tone curve midtones", 0.2f..0.8f, 0.5f, { it.curveMid }, { v, x -> v.copy(curveMid = x) })
            f("curveHighlight", "Tone curve highlights", 0.4f..1f, 0.75f, { it.curveHighlight }, { v, x -> v.copy(curveHighlight = x) })
            f("warmth", "Warmth", -1f..1f, 0f, { it.warmth }, { v, x -> v.copy(warmth = x) })
            f("tint", "Tint", -1f..1f, 0f, { it.tint }, { v, x -> v.copy(tint = x) })
            i("wbKelvin", "White balance (Kelvin, 0 = auto)", 0..10000, 0, { it.wbKelvin }, { v, x -> v.copy(wbKelvin = x) })
            f("wbR", "Red gain", 0.5f..2f, 1f, { it.wbR }, { v, x -> v.copy(wbR = x) })
            f("wbG", "Green gain", 0.5f..2f, 1f, { it.wbG }, { v, x -> v.copy(wbG = x) })
            f("wbB", "Blue gain", 0.5f..2f, 1f, { it.wbB }, { v, x -> v.copy(wbB = x) })
            f("sharpness", "Sharpness", -1f..2f, 0f, { it.sharpness }, { v, x -> v.copy(sharpness = x) })
            f("sharpRadius", "Sharpness radius", 0.5f..3f, 1f, { it.sharpRadius }, { v, x -> v.copy(sharpRadius = x) })
            f("lumaNr", "Luma noise reduction", 0f..1f, 0f, { it.lumaNr }, { v, x -> v.copy(lumaNr = x) })
            f("chromaNr", "Chroma noise reduction", 0f..1f, 0f, { it.chromaNr }, { v, x -> v.copy(chromaNr = x) })
            e("ispEdge", "ISP edge mode", EdgeEnhanceMode.entries.map { it.name }, "DEVICE_DEFAULT", { it.ispEdge.name }, { v, x -> v.copy(ispEdge = EdgeEnhanceMode.valueOf(x)) })
            e("ispNoise", "ISP noise mode", NoiseReductionSetting.entries.map { it.name }, "DEVICE_DEFAULT", { it.ispNoise.name }, { v, x -> v.copy(ispNoise = NoiseReductionSetting.valueOf(x)) })
            f("vignette", "Vignette", 0f..1f, 0f, { it.vignette }, { v, x -> v.copy(vignette = x) })
            f("grain", "Grain", 0f..1f, 0f, { it.grain }, { v, x -> v.copy(grain = x) })
            f("fade", "Fade", 0f..1f, 0f, { it.fade }, { v, x -> v.copy(fade = x) })
            i("mergedFrames", "Merged frames", 1..15, 1, { it.mergedFrames }, { v, x -> v.copy(mergedFrames = x) })
            f("hdrStrength", "HDR strength", 0f..2f, 1f, { it.hdrStrength }, { v, x -> v.copy(hdrStrength = x) })
            f("nightExposureEv", "Night exposure (EV)", -2f..2f, 0f, { it.nightExposureEv }, { v, x -> v.copy(nightExposureEv = x) })
            i("nightFrames", "Night frames (0 = auto)", 0..30, 0, { it.nightFrames }, { v, x -> v.copy(nightFrames = x) })
            e("antiBanding", "Anti-banding", it.frafol.camera.tuning.AntiBanding.entries.map { it.name }, "AUTO", { it.antiBanding.name }, { v, x -> v.copy(antiBanding = it.frafol.camera.tuning.AntiBanding.valueOf(x)) })
            out += entry("tuning", "tuning.${lens.name}.${mode.name}.hotPixel", "Hot pixel correction", ConfigType.Bool, ConfigValue.Bool(true), deviceSpecific = lens != it.frafol.camera.tuning.TuningLens.MAIN,
                get = { t -> ConfigValue.Bool(t.tuning?.get(lens, mode)?.hotPixel ?: true) },
                set = { t, it2 -> t.tuning?.let { s -> s.set(lens, mode, s.get(lens, mode).copy(hotPixel = (it2 as ConfigValue.Bool).value)) } })
            e("aeMetering", "AE metering", it.frafol.camera.tuning.MeteringMode.entries.map { it.name }, "MATRIX", { it.aeMetering.name }, { v, x -> v.copy(aeMetering = it.frafol.camera.tuning.MeteringMode.valueOf(x)) })
            e("afMetering", "AF metering", it.frafol.camera.tuning.MeteringMode.entries.map { it.name }, "MATRIX", { it.afMetering.name }, { v, x -> v.copy(afMetering = it.frafol.camera.tuning.MeteringMode.valueOf(x)) })
        }
        return out
    }
    private val byKey = entries.associateBy { it.key }
    fun find(key: String): ConfigEntry? = byKey[key]

    fun snapshot(t: ConfigTargets, keys: Set<String>? = null): Map<String, ConfigValue> =
        entries.filter { keys == null || it.key in keys }.associate { it.key to it.get(t) }

    /**
     * Atomically applies [values] (already validated): every setter runs, then all
     * stores persist and sanitize() re-checks hardware limits.
     */
    fun apply(t: ConfigTargets, values: Map<String, ConfigValue>) {
        // Live values must land as one copy, not field by field through stale reads.
        var live = t.live()
        var liveChanged = false
        for ((key, value) in values) {
            val e = byKey[key] ?: continue
            if (e.section == "live") {
                live = when (key) {
                    "liveResolution" -> live.copy(resolution = LiveStreamResolution.valueOf((value as ConfigValue.EnumV).name))
                    "liveConnectionMode" -> live.copy(connectionMode = LiveConnectionMode.valueOf((value as ConfigValue.EnumV).name))
                    "liveFps" -> live.copy(fps = (value as ConfigValue.IntV).value)
                    "liveBitrateBps" -> live.copy(bitrateBps = (value as ConfigValue.IntV).value)
                    "liveAudioEnabled" -> live.copy(audioEnabled = (value as ConfigValue.Bool).value)
                    "liveLowLatency" -> live.copy(lowLatency = (value as ConfigValue.Bool).value)
                    else -> live
                }
                liveChanged = true
            } else {
                e.set(t, value)
            }
        }
        if (liveChanged) t.setLive(LiveStreamSettings.supported(live, t.caps))
        t.settings.sanitize(t.caps)
        t.settings.save()
        t.pro.save()
        TransitionTuning.save(t.context)
    }
}

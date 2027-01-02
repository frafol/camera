package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class PhotoAspectRatio(private val labelKey: String, val ratioValue: Float) {
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_16_9("16:9", 16f / 9f);
    val label: String get() = tr(labelKey)
}

enum class VideoAspectRatio(private val labelKey: String, val portraitRatio: Float) {
    RATIO_16_9("16:9", 9f / 16f),
    RATIO_4_3("4:3", 3f / 4f);
    val label: String get() = tr(labelKey)
}

enum class PhotosphereQuality(private val labelKey: String, val outputWidth: Int) {
    STANDARD("Standard 4096", 4096),
    HIGH("High 6144", 6144),
    MAX("Max 8192", 8192);
    val label: String get() = tr(labelKey)
}

enum class PhotosphereCoverageSetting(private val labelKey: String, val coverage: PhotosphereMath.Coverage) {
    FULL("Full sphere", PhotosphereMath.Coverage.FULL),
    QUICK("Quick sphere", PhotosphereMath.Coverage.QUICK);
    val label: String get() = tr(labelKey)
}

enum class PhotoCapturePriority(private val labelKey: String) {
    MAX_QUALITY("Max Quality"),
    LOW_LATENCY("Fast Shot");
    val label: String get() = tr(labelKey)
}

enum class ColorBoost(private val labelKey: String, val amount: Float) {
    OFF("Off", 0f),
    NATURAL("Natural", 0.8f),
    VIVID("Vivid", 1.3f);
    val label: String get() = tr(labelKey)
}

enum class BurstLength(private val labelKey: String, val count: Int) {
    SIX("6 photos", 6),
    TEN("10 photos", 10),
    TWENTY("20 photos", 20);
    val label: String get() = tr(labelKey)
}

enum class LongExposureStyle(private val labelKey: String) {
    SMOOTH("Smooth"),
    TRAILS("Light trails");
    val label: String get() = tr(labelKey)
}

enum class LongExposureLength(private val labelKey: String, val frames: Int) {
    SHORT("Short (8 frames)", 8),
    MEDIUM("Medium (16 frames)", 16),
    LONG("Long (30 frames)", 30);
    val label: String get() = tr(labelKey)
}

enum class EdgeEnhanceMode(private val labelKey: String, val camera2Mode: Int) {
    /** Do not set anything: the phone's own tuned pipeline decides (this is what keeps the stock colors). */
    DEVICE_DEFAULT("Device default", -1),
    OFF("Off", CaptureRequest.EDGE_MODE_OFF),
    NATURAL("Natural", CaptureRequest.EDGE_MODE_FAST),
    HIGH_QUALITY("High Quality", CaptureRequest.EDGE_MODE_HIGH_QUALITY);
    val label: String get() = tr(labelKey)
}

enum class NoiseReductionSetting(private val labelKey: String, val camera2Mode: Int) {
    /** Do not set anything: the phone's own tuned pipeline decides. */
    DEVICE_DEFAULT("Device default", -1),
    OFF("Off", CaptureRequest.NOISE_REDUCTION_MODE_OFF),
    MINIMAL("Minimal", CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL),
    FAST("Fast", CaptureRequest.NOISE_REDUCTION_MODE_FAST),
    HIGH_QUALITY("High Quality", CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
    val label: String get() = tr(labelKey)
}

/** Strength of the automatic photo enhancement / video denoise. [factor] 1.0 = default. */
enum class EnhanceStrength(private val labelKey: String, val factor: Float) {
    LIGHT("Light", 0.6f),
    MEDIUM("Medium", 1.0f),
    STRONG("Strong", 1.4f);
    val label: String get() = tr(labelKey)
}

enum class PortraitLightingMode(private val labelKey: String) {
    NATURAL("Natural"),
    STUDIO("Studio"),
    CONTOUR("Contour");
    val label: String get() = tr(labelKey)
}

enum class PeakingColor(private val labelKey: String, val argb: Long) {
    RED("Red", 0xFFFF3B30),
    GREEN("Green", 0xFF34C759),
    YELLOW("Yellow", 0xFFFFD60A),
    CYAN("Cyan", 0xFF32ADE6);
    val label: String get() = tr(labelKey)
}

enum class VideoCodecSetting(private val labelKey: String, val encoder: Int, val mime: String) {
    H264("H.264", MediaRecorder.VideoEncoder.H264, "video/avc"),
    HEVC("H.265 HEVC", MediaRecorder.VideoEncoder.HEVC, "video/hevc");
    val label: String get() = tr(labelKey)
}

enum class VideoBitrateSetting(private val labelKey: String, val bps: Int) {
    AUTO("Auto", 0),
    STANDARD("20 Mbps", 20_000_000),
    HIGH("50 Mbps", 50_000_000),
    EXTREME("100 Mbps", 100_000_000);
    val label: String get() = tr(labelKey)
}

enum class StabilizationSetting(private val labelKey: String) {
    AUTO("Auto (OIS/EIS)"),
    OPTICAL("Optical only (OIS)"),
    ELECTRONIC("Electronic (EIS)"),
    OFF("Disabled");
    val label: String get() = tr(labelKey)
}

enum class AudioSourceSetting(private val labelKey: String, val source: Int) {
    CAMCORDER("Camcorder", MediaRecorder.AudioSource.CAMCORDER),
    MIC("Microphone", MediaRecorder.AudioSource.MIC),
    VOICE("Voice", MediaRecorder.AudioSource.VOICE_RECOGNITION),
    UNPROCESSED("Raw", MediaRecorder.AudioSource.UNPROCESSED);
    val label: String get() = tr(labelKey)
}

enum class AwbPreset(private val labelKey: String, val mode: Int) {
    AUTO("Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("5500K Sunny", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("6500K Cloudy", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    TUNGSTEN("3200K Tungsten", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("4000K Fluoresc.", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    SHADE("7500K Shade", CaptureRequest.CONTROL_AWB_MODE_SHADE);
    val label: String get() = tr(labelKey)
}

/** Only profiles that can really be applied via Camera2 (EFFECT_MODE). No "fake" profiles. */
enum class ColorProfileSetting(private val labelKey: String, val effectMode: Int) {
    NATURAL("Natural", CaptureRequest.CONTROL_EFFECT_MODE_OFF),
    MONO("Black & White", CaptureRequest.CONTROL_EFFECT_MODE_MONO);
    val label: String get() = tr(labelKey)
}

enum class GridStyle(private val labelKey: String) {
    NONE("None"),
    THIRDS("3x3"),
    FOUR_BY_FOUR("4x4"),
    GOLDEN("Golden Ratio"),
    DIAGONALS("Diagonals");
    val label: String get() = tr(labelKey)
}

enum class ZoomBadgeMode(private val labelKey: String) {
    ALWAYS("Always"),
    WHILE_ZOOMING("Only while zooming"),
    HIDDEN("Hidden");
    val label: String get() = tr(labelKey)
}

enum class HapticIntensity(private val labelKey: String, val durationMs: Long) {
    OFF("Off", 0L),
    LIGHT("Light", 10L),
    MEDIUM("Medium", 18L),
    STRONG("Strong", 32L);
    val label: String get() = tr(labelKey)
}

enum class VolumeKeyAction(private val labelKey: String) {
    SHUTTER("Shutter / REC"),
    ZOOM("Zoom +/-"),
    DISABLED("Disabled");
    val label: String get() = tr(labelKey)
}

enum class FilePrefixSetting(private val labelKey: String, val photoPrefix: String, val videoPrefix: String) {
    CAMERA("CAMERA_", "CAMERA", "CAMERA"),
    STANDARD("IMG / VID", "IMG", "VID"),
    CAM("CAM_", "CAM", "CAM");
    val label: String get() = tr(labelKey)
}

/**
 * Centralized, persistent state of all app settings.
 * Default values (first install and "Reset") come from the phone's profile
 * (assets/device_profiles/NAME.json); values saved by the user always take precedence.
 */
class CameraSettingsState(private val context: Context, private val profile: DeviceProfile) {
    private val prefs = context.getSharedPreferences("camera_settings_v1", Context.MODE_PRIVATE)

    private inline fun <reified E : Enum<E>> enumPref(key: String, fallback: E): E {
        val entries = enumValues<E>().toList()
        return entries.getOrElse(prefs.getInt(key, profile.defEnumOrdinal(key, entries, fallback))) { fallback }
    }

    // ---- PHOTO SECTION ----
    var photoAspectRatio by mutableStateOf(enumPref("photoAspectRatio", PhotoAspectRatio.RATIO_4_3))
    var videoAspectRatio by mutableStateOf(enumPref("videoAspectRatio", VideoAspectRatio.RATIO_16_9))
    // Last used video choices (restored on next launch)
    var lastVideoRes by mutableStateOf(enumPref("lastVideoRes", VideoRes.FHD_1080))
    // "Auto" was removed from the UI (it did nothing different from 30 FPS): old saved Auto becomes 30 FPS
    var lastFps by mutableStateOf(enumPref("lastFps", TargetFps.FPS_30).let { if (it == TargetFps.AUTO) TargetFps.FPS_30 else it })
    var jpegQuality by mutableIntStateOf(prefs.getInt("jpegQuality", profile.defInt("jpegQuality", 100)).coerceIn(70, 100))
    var photoPriority by mutableStateOf(enumPref("photoPriority", PhotoCapturePriority.MAX_QUALITY))
    var edgeMode by mutableStateOf(enumPref("edgeModeV2", EdgeEnhanceMode.DEVICE_DEFAULT))
    var noiseReduction by mutableStateOf(enumPref("noiseReductionV2", NoiseReductionSetting.DEVICE_DEFAULT))
    var distortionCorrection by mutableStateOf(prefs.getBoolean("distortionCorrection", profile.defBool("distortionCorrection", true)))
    var shadingCorrection by mutableStateOf(prefs.getBoolean("shadingCorrection", profile.defBool("shadingCorrection", true)))
    var ultraHdr by mutableStateOf(prefs.getBoolean("ultraHdr", profile.defBool("ultraHdr", true)))
    /** Motion Photo: ~1.5 s of video before/after the shot appended to the JPEG (Photo mode). */
    var motionPhoto by mutableStateOf(prefs.getBoolean("motionPhoto", false))
    /**
     * Legacy experiment (up to 1.11.1): below 1x, GL-crop the ultra-wide
     * instead of HAL zoom. Superseded by [experimentalAdaptiveMultiCamera];
     * there is no separate UI switch for it any more. The stored value is
     * kept readable for migration (below) and for rollback: [save] writes
     * this property back unchanged, so downgrading to 1.11.1 restores the
     * ultra-wide experiment exactly as the user had it. It is only ever
     * cleared here when the user turns the multi-camera switch off (see
     * [updateExperimentalAdaptiveMultiCamera]) or resets all settings; turning
     * the multi-camera switch on deliberately does NOT mirror true into
     * this key, so a rollback never enables an experiment the user had
     * not already opted into on the old version.
     */
    var experimentalUltraWideGlCrop by mutableStateOf(
        prefs.getBoolean("experimentalUltraWideGlCrop", false)
    )

    /**
     * Experimental multi-camera switch: tries to keep multiple lenses
     * active at the same time for faster switching between them. Whether
     * it works, and how much it helps, depends on the phone's hardware;
     * when it cannot be used the original switching method is the
     * fallback. Default off.
     *
     * Default off, explicit opt-in only. The legacy ultra-wide GL crop
     * experiment must never auto-enable this: field report on Edge
     * 60 Pro showed adaptive starting by itself after the 1.12.0
     * migration derived it from the legacy key. The V2 key therefore
     * starts absent (= off) for everyone, including users whose
     * migrated 1.12.0 value was persisted as true; only toggling the
     * switch in Settings writes it. The legacy ultra-wide experiment
     * keeps its own key and route while adaptive is off.
     */
    var experimentalAdaptiveMultiCamera by mutableStateOf(
        prefs.getBoolean("experimentalAdaptiveMultiCameraV2", false)
    )

    /**
     * Single entry point for toggling [experimentalAdaptiveMultiCamera]
     * (settings UI and config import), so the legacy key stays coherent:
     * turning the switch off also clears the legacy ultra-wide experiment
     * (otherwise a rollback to 1.11.1 would re-enable an experiment the
     * user just turned off), while turning it on leaves the legacy key
     * as it was (see [experimentalUltraWideGlCrop]).
     */
    /** Force adaptive for testing: no original fallback for lag/unsupported. */
    var forceAdaptiveMultiCamera by mutableStateOf(
        prefs.getBoolean("forceAdaptiveMultiCamera", false)
    )

    /**
     * Experimental 1920x1080 pair stream in Photo/Video. Visible only
     * while Multi-Camera Switch is on; default off. Failure falls back
     * to the stable 1280x720 pair stream, not the original method.
     */
    var highResolutionAdaptivePreview by mutableStateOf(
        prefs.getBoolean("highResolutionAdaptivePreview", false)
    )

    /**
     * Experimental crossfade on adaptive lens changes. Visible only
     * while Multi-Camera Switch is on; default off (clean cut, with
     * deferred pair change and colour gain still active). The duration
     * sub-option appears only while this is on and defaults to 120 ms.
     */
    var adaptiveLensCrossfade by mutableStateOf(
        prefs.getBoolean("adaptiveLensCrossfade", false)
    )
    var adaptiveLensCrossfadeMs by mutableIntStateOf(
        AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs(
            prefs.getInt(
                "adaptiveLensCrossfadeMs",
                AdaptiveSourceTransitionPolicy.DEFAULT_CROSSFADE_MS
            )
        )
    )

    fun updateExperimentalAdaptiveMultiCamera(enabled: Boolean) {
        experimentalAdaptiveMultiCamera = enabled
        if (!enabled) {
            forceAdaptiveMultiCamera = false
            adaptiveLensCrossfade = false
        }
        // Independent experiments: turning adaptive off must not clear
        // the legacy ultra-wide opt-in, and vice versa.
    }
    /** RAW + JPEG (DNG) in Photo and Pro, only where the camera exposes RAW. */
    var rawJpeg by mutableStateOf(prefs.getBoolean("rawJpeg", false))
    var highResolution by mutableStateOf(prefs.getBoolean("highResolution", profile.defBool("highResolution", false)))
    /** Photo self-timer (Off/3/5/10s, Photo and Portrait only); snapped to a selectable option. */
    var timerSeconds by mutableIntStateOf(PhotoTimer.normalize(prefs.getInt("timerSeconds", 0)))
    var portraitAperture by mutableFloatStateOf(prefs.getFloat("portraitAperture", profile.defFloat("portraitAperture", 2.0f)).coerceIn(1.4f, 16f))
    var portraitBlurStrength by mutableFloatStateOf(prefs.getFloat("portraitBlurStrength", profile.defFloat("portraitBlurStrength", 0.72f)).coerceIn(0f, 1f))
    var portraitLighting by mutableStateOf(enumPref("portraitLighting", PortraitLightingMode.NATURAL))
    var macroFocusPeaking by mutableStateOf(prefs.getBoolean("macroFocusPeaking", true))
    var macroPeakingColor by mutableStateOf(enumPref("macroPeakingColor", PeakingColor.RED))
    var macroDefaultZoom by mutableFloatStateOf(prefs.getFloat("macroDefaultZoom", profile.defFloat("macroDefaultZoom", 1.5f)).coerceIn(1.0f, 3.0f))
    var mirrorFrontPhoto by mutableStateOf(prefs.getBoolean("mirrorFrontPhoto", true))
    var photoEnhance by mutableStateOf(prefs.getBoolean("photoEnhance", profile.defBool("photoEnhance", false)))
    var photoEnhanceStrength by mutableStateOf(enumPref("photoEnhanceStrength", EnhanceStrength.MEDIUM))
    var smartDenoise by mutableStateOf(prefs.getBoolean("smartDenoise", profile.defBool("smartDenoise", true)))
    var neuralDenoise by mutableStateOf(prefs.getBoolean("neuralDenoise", false))

    // ---- VIDEO SECTION ----
    var videoCodec by mutableStateOf(enumPref("videoCodec", VideoCodecSetting.H264))
    var videoBitrateMode by mutableStateOf(enumPref("videoBitrateMode", VideoBitrateSetting.AUTO))
    var videoStabilization by mutableStateOf(enumPref("videoStabilization", StabilizationSetting.AUTO))
    var audioEnabled by mutableStateOf(prefs.getBoolean("audioEnabled", true))
    var audioSource by mutableStateOf(enumPref("audioSource", AudioSourceSetting.CAMCORDER))
    /**
     * Microphone device id chosen for the current recording only
     * (-1 = system default). Deliberately not persisted: the chooser asks
     * again on every recording while an external microphone is connected.
     */
    var micDeviceId by mutableIntStateOf(-1)
    var audioBitrate by mutableIntStateOf(prefs.getInt("audioBitrate", profile.defInt("audioBitrate", 192_000)))
    var audioSampleRate by mutableIntStateOf(prefs.getInt("audioSampleRate", profile.defInt("audioSampleRate", 48_000)))
    var lockAeDuringRec by mutableStateOf(prefs.getBoolean("lockAeDuringRec", false))
    /** Video colour profile: LOG 10-bit or Flat 8-bit, only where really supported. */
    var videoColorProfile by mutableStateOf(enumPref("videoColorProfile", VideoColorProfile.OFF))
    /** Show the paired Rec.709 LUT in the LOG preview; never applied to the file. */
    var logPreviewLut by mutableStateOf(prefs.getBoolean("logPreviewLut", true))
    /** Freeze exposure/ISO and white balance while LOG/Flat is recording. */
    var logLockExposureIsoWb by mutableStateOf(prefs.getBoolean("logLockExposureIsoWb", true))
    var videoDenoise by mutableStateOf(prefs.getBoolean("videoDenoise", profile.defBool("videoDenoise", false)))
    var videoDenoiseStrength by mutableStateOf(enumPref("videoDenoiseStrength", EnhanceStrength.MEDIUM))
    /**
     * Horizon Lock mode: maximum roll angle it will correct. V2 key so the
     * full-turn 360-degree default replaces the old 30-degree saturation
     * instead of silently keeping it from earlier versions.
     */
    var horizonMaxRoll by mutableStateOf(enumPref("horizonMaxRollV2", HorizonMaxRoll.FULL_360))
    /** Dual recording: PiP window corner and size, and which camera is fullscreen. */
    var dualPipCorner by mutableStateOf(enumPref("dualPipCorner", DualPipCorner.TOP_RIGHT))
    var dualPipSize by mutableStateOf(enumPref("dualPipSize", DualPipSize.MEDIUM))
    var dualMainFront by mutableStateOf(prefs.getBoolean("dualMainFront", false))
    var photosphereQuality by mutableStateOf(enumPref("photosphereQuality", PhotosphereQuality.HIGH))
    var photosphereCoverage by mutableStateOf(enumPref("photosphereCoverage", PhotosphereCoverageSetting.FULL))
    /** Timelapse: sampled-frame interval, optional real-time cap, codec and sunset exposure. */
    var timelapseInterval by mutableStateOf(enumPref("timelapseInterval", TimelapseInterval.ONE_SECOND))
    var timelapseMaxDuration by mutableStateOf(enumPref("timelapseMaxDuration", TimelapseMaxDuration.OFF))
    var timelapseCodec by mutableStateOf(enumPref("timelapseCodec", TimelapseCodec.H264))
    var timelapseAdaptiveExposure by mutableStateOf(prefs.getBoolean("timelapseAdaptiveExposure", false))
    var timelapseStyle by mutableStateOf(enumPref("timelapseStyle", TimelapseStyle.TIMELAPSE))
    var hyperlapseSpeed by mutableStateOf(enumPref("hyperlapseSpeed", HyperlapseSpeed.X2))
    /** Slow motion capture rate: 120 fps (4x) or 240 fps (8x), played at 30. */
    var slowMotionRate by mutableStateOf(enumPref("slowMotionRate", SlowMotionRate.FPS_120))
    /** Cinematic background-blur intensity 0..1 (legacy/render strength). */
    var cinematicBlurIntensity by mutableFloatStateOf(prefs.getFloat("cinematicBlurIntensity", 0.45f).coerceIn(0f, 1f))
    /** Simulated Cinematic aperture f/1.4..f/16; drives CoC radius. */
    var cinematicAperture by mutableFloatStateOf(
        prefs.getFloat(
            "cinematicAperture",
            CinematicRedesign.intensityToAperture(cinematicBlurIntensity)
        ).coerceIn(1.4f, 16f)
    )
    /**
     * Cinematic debug overlay + verbose logs (Settings toggle).
     * View: 0 off, 1 mask, 2 overlay, 3 depth, 4 CoC,
     * 5 chosen subject. Works in release builds so field reports
     * can show mask/depth/CoC/subject without a debug APK.
     */
    /**
     * "Preview effect" toggle: on, the preview blurs the current
     * frame with the latest fresh Selfie mask; off, the preview is
     * always sharp and the blur is applied only after recording.
     */
    var cinematicPreviewEffect by mutableStateOf(
        prefs.getBoolean("cinematicPreviewEffect", true)
    )
    var cinematicDebugEnabled by mutableStateOf(
        prefs.getBoolean("cinematicDebugEnabled", false)
    )
    var cinematicDebugView by mutableIntStateOf(
        prefs.getInt("cinematicDebugView", 0).coerceIn(0, 5)
    )

    // ---- PRO & COLOR SECTION ----
    var evCompensation by mutableFloatStateOf(prefs.getFloat("evCompensation", 0f).coerceIn(-3.0f, 3.0f))
    var awbMode by mutableStateOf(enumPref("awbMode", AwbPreset.AUTO))
    var colorProfile by mutableStateOf(enumPref("colorProfile", ColorProfileSetting.NATURAL))
    var showEvHud by mutableStateOf(prefs.getBoolean("showEvHud", true))
    var qrScan by mutableStateOf(prefs.getBoolean("qrScan", true))
    var colorBoost by mutableStateOf(enumPref("colorBoostV2", ColorBoost.OFF))
    var videoStylePreview by mutableStateOf(prefs.getBoolean("videoStylePreview", true))
    var multiFrameStills by mutableStateOf(prefs.getBoolean("multiFrameStillsV2", false))
    var burstLength by mutableStateOf(enumPref("burstLength", BurstLength.TEN))
    var longExposureStyle by mutableStateOf(enumPref("longExposureStyle", LongExposureStyle.SMOOTH))
    var longExposureLength by mutableStateOf(enumPref("longExposureLength", LongExposureLength.MEDIUM))
    /** Document mode: false = black & white scan (default), true = colour scan (keeps ink colours). */
    var documentColor by mutableStateOf(prefs.getBoolean("documentColor", false))
    var liquidGlass by mutableStateOf(prefs.getBoolean("liquidGlass", false))
    var liquidGlassMotion by mutableStateOf(prefs.getBoolean("liquidGlassMotion", true))

    // ---- OTHER SECTION ----
    var gridStyle by mutableStateOf(enumPref("gridStyle", GridStyle.NONE))
    var horizonLevelEnabled by mutableStateOf(prefs.getBoolean("horizonLevelEnabled", true))
    var zoomBadgeMode by mutableStateOf(enumPref("zoomBadgeMode", ZoomBadgeMode.ALWAYS))
    var maxScreenBrightness by mutableStateOf(prefs.getBoolean("maxScreenBrightness", false))
    var appDiagnosticsEnabled by mutableStateOf(prefs.getBoolean("appDiagnosticsEnabled", false))
    var hapticIntensity by mutableStateOf(enumPref("hapticIntensity", HapticIntensity.MEDIUM))
    var shutterSound by mutableStateOf(prefs.getBoolean("shutterSound", false))
    var volumeKeyAction by mutableStateOf(enumPref("volumeKeyAction", VolumeKeyAction.SHUTTER))
    var filePrefix by mutableStateOf(enumPref("filePrefix", FilePrefixSetting.CAMERA))
    /**
     * Explicit in-app interface increase (Settings > Advanced), 100-130%.
     * 100% is the standard size: Android font/display enlargement is ignored
     * by the root Compose density, so this is the only way to grow the UI.
     */
    var uiScale by mutableFloatStateOf(
        UiScalePolicy.normalize(prefs.getFloat("uiScale", UiScalePolicy.STANDARD))
    )

    /**
     * Resets to a valid value any saved choices that this phone does not expose
     * (e.g. color profile unavailable, HEVC codec missing, unsupported ISP modes).
     */
    fun sanitize(caps: DeviceCapabilities) {
        if (caps.edgeModes.isNotEmpty() && !caps.supportsEdge(edgeMode)) {
            edgeMode = EdgeEnhanceMode.entries.firstOrNull { caps.supportsEdge(it) } ?: edgeMode
        }
        if (caps.noiseModes.isNotEmpty() && !caps.supportsNoise(noiseReduction)) {
            noiseReduction = NoiseReductionSetting.entries.firstOrNull { caps.supportsNoise(it) } ?: noiseReduction
        }
        if (videoCodec == VideoCodecSetting.HEVC && !caps.hevcEncoder) videoCodec = VideoCodecSetting.H264
        if (timelapseCodec == TimelapseCodec.HEVC && !caps.hevcEncoder) timelapseCodec = TimelapseCodec.H264
        if (!caps.supportsAwb(awbMode)) awbMode = AwbPreset.AUTO
        if (!caps.supportsColorProfile(colorProfile)) colorProfile = ColorProfileSetting.NATURAL
        if (!caps.supportsStabilization(videoStabilization)) videoStabilization = StabilizationSetting.AUTO
        if (videoColorProfile !in caps.availableVideoColorProfiles()) {
            videoColorProfile = VideoColorProfile.OFF
        }
        if (audioSource == AudioSourceSetting.UNPROCESSED && !caps.unprocessedAudio) audioSource = AudioSourceSetting.CAMCORDER
        if (caps.evMax > caps.evMin) evCompensation = evCompensation.coerceIn(caps.evMin, caps.evMax)
        else evCompensation = 0f
        if (!caps.isModeAvailable(CaptureMode.MACRO, profile)) macroFocusPeaking = false
        timerSeconds = PhotoTimer.normalize(timerSeconds)
        if (lastVideoRes !in caps.supportedResolutions) {
            lastVideoRes = if (VideoRes.FHD_1080 in caps.supportedResolutions) {
                VideoRes.FHD_1080
            } else {
                caps.supportedResolutions.minByOrNull { it.ordinal } ?: VideoRes.HD_720
            }
        }
        if (lastFps == TargetFps.AUTO) lastFps = TargetFps.FPS_30
    }

    fun save() {
        prefs.edit()
            .putInt("photoAspectRatio", photoAspectRatio.ordinal)
            .putInt("videoAspectRatio", videoAspectRatio.ordinal)
            .putInt("lastVideoRes", lastVideoRes.ordinal)
            .putInt("lastFps", lastFps.ordinal)
            .putInt("jpegQuality", jpegQuality)
            .putInt("photoPriority", photoPriority.ordinal)
            .putInt("edgeModeV2", edgeMode.ordinal)
            .putInt("noiseReductionV2", noiseReduction.ordinal)
            .putBoolean("distortionCorrection", distortionCorrection)
            .putBoolean("shadingCorrection", shadingCorrection)
            .putBoolean("ultraHdr", ultraHdr)
            .putBoolean("motionPhoto", motionPhoto)
            // Legacy ultra-wide key written back unchanged (its own
            // experiment/rollback). Adaptive opt-in lives in the V2
            // key; the old key is mirrored only so a 1.12.0 rollback
            // sees the same explicit choice, never a migrated one.
            .putBoolean("experimentalUltraWideGlCrop", experimentalUltraWideGlCrop)
            .putBoolean("experimentalAdaptiveMultiCameraV2", experimentalAdaptiveMultiCamera)
            .putBoolean("experimentalAdaptiveMultiCamera", experimentalAdaptiveMultiCamera)
            .putBoolean("forceAdaptiveMultiCamera", forceAdaptiveMultiCamera)
            .putBoolean("highResolutionAdaptivePreview", highResolutionAdaptivePreview)
            .putBoolean("adaptiveLensCrossfade", adaptiveLensCrossfade)
            .putInt("adaptiveLensCrossfadeMs", AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs(adaptiveLensCrossfadeMs))
            .putBoolean("rawJpeg", rawJpeg)
            .putBoolean("highResolution", highResolution)
            .putInt("timerSeconds", timerSeconds)
            .putFloat("portraitAperture", portraitAperture)
            .putFloat("portraitBlurStrength", portraitBlurStrength)
            .putInt("portraitLighting", portraitLighting.ordinal)
            .putBoolean("macroFocusPeaking", macroFocusPeaking)
            .putInt("macroPeakingColor", macroPeakingColor.ordinal)
            .putFloat("macroDefaultZoom", macroDefaultZoom)
            .putBoolean("mirrorFrontPhoto", mirrorFrontPhoto)
            .putBoolean("photoEnhance", photoEnhance)
            .putInt("photoEnhanceStrength", photoEnhanceStrength.ordinal)
            .putBoolean("smartDenoise", smartDenoise)
            .putBoolean("neuralDenoise", neuralDenoise)
            .putBoolean("videoDenoise", videoDenoise)
            .putInt("videoDenoiseStrength", videoDenoiseStrength.ordinal)
            .putInt("videoCodec", videoCodec.ordinal)
            .putInt("videoBitrateMode", videoBitrateMode.ordinal)
            .putInt("videoStabilization", videoStabilization.ordinal)
            .putBoolean("audioEnabled", audioEnabled)
            .putInt("audioSource", audioSource.ordinal)
            .putInt("audioBitrate", audioBitrate)
            .putInt("audioSampleRate", audioSampleRate)
            .putBoolean("lockAeDuringRec", lockAeDuringRec)
            .putInt("videoColorProfile", videoColorProfile.ordinal)
            .putBoolean("logPreviewLut", logPreviewLut)
            .putBoolean("logLockExposureIsoWb", logLockExposureIsoWb)
            .putFloat("evCompensation", evCompensation)
            .putInt("awbMode", awbMode.ordinal)
            .putInt("colorProfile", colorProfile.ordinal)
            .putBoolean("showEvHud", showEvHud)
            .putBoolean("liquidGlass", liquidGlass)
            .putBoolean("qrScan", qrScan)
            .putInt("colorBoostV2", colorBoost.ordinal)
            .putBoolean("videoStylePreview", videoStylePreview)
            .putBoolean("multiFrameStillsV2", multiFrameStills)
            .putInt("burstLength", burstLength.ordinal)
            .putInt("longExposureStyle", longExposureStyle.ordinal)
            .putInt("longExposureLength", longExposureLength.ordinal)
            .putBoolean("documentColor", documentColor)
            .putBoolean("liquidGlassMotion", liquidGlassMotion)
            .putInt("gridStyle", gridStyle.ordinal)
            .putBoolean("horizonLevelEnabled", horizonLevelEnabled)
            .putInt("horizonMaxRollV2", horizonMaxRoll.ordinal)
            .putInt("dualPipCorner", dualPipCorner.ordinal)
            .putInt("dualPipSize", dualPipSize.ordinal)
            .putBoolean("dualMainFront", dualMainFront)
            .putInt("photosphereQuality", photosphereQuality.ordinal)
            .putInt("photosphereCoverage", photosphereCoverage.ordinal)
            .putInt("timelapseInterval", timelapseInterval.ordinal)
            .putInt("timelapseMaxDuration", timelapseMaxDuration.ordinal)
            .putInt("timelapseCodec", timelapseCodec.ordinal)
            .putBoolean("timelapseAdaptiveExposure", timelapseAdaptiveExposure)
            .putInt("timelapseStyle", timelapseStyle.ordinal)
            .putInt("slowMotionRate", slowMotionRate.ordinal)
            .putFloat("cinematicBlurIntensity", cinematicBlurIntensity)
            .putFloat("cinematicAperture", cinematicAperture)
            .putBoolean("cinematicPreviewEffect", cinematicPreviewEffect)
            .putBoolean("cinematicDebugEnabled", cinematicDebugEnabled)
            .putInt("cinematicDebugView", cinematicDebugView)
            .putInt("hyperlapseSpeed", hyperlapseSpeed.ordinal)
            .putInt("zoomBadgeMode", zoomBadgeMode.ordinal)
            .putBoolean("maxScreenBrightness", maxScreenBrightness)
            .putBoolean("appDiagnosticsEnabled", appDiagnosticsEnabled)
            .putInt("hapticIntensity", hapticIntensity.ordinal)
            .putBoolean("shutterSound", shutterSound)
            .putInt("volumeKeyAction", volumeKeyAction.ordinal)
            .putInt("filePrefix", filePrefix.ordinal)
            .putFloat("uiScale", UiScalePolicy.normalize(uiScale))
            .apply()
    }

    fun resetAll() {
        prefs.edit().clear().apply()
        photoAspectRatio = PhotoAspectRatio.entries[profile.defEnumOrdinal("photoAspectRatio", PhotoAspectRatio.entries, PhotoAspectRatio.RATIO_4_3)]
        videoAspectRatio = VideoAspectRatio.RATIO_16_9
        lastVideoRes = VideoRes.entries[profile.defEnumOrdinal("lastVideoRes", VideoRes.entries, VideoRes.FHD_1080)]
        lastFps = TargetFps.entries[profile.defEnumOrdinal("lastFps", TargetFps.entries, TargetFps.FPS_30)]
            .let { if (it == TargetFps.AUTO) TargetFps.FPS_30 else it }
        jpegQuality = profile.defInt("jpegQuality", 100).coerceIn(70, 100)
        photoPriority = PhotoCapturePriority.entries[profile.defEnumOrdinal("photoPriority", PhotoCapturePriority.entries, PhotoCapturePriority.MAX_QUALITY)]
        edgeMode = EdgeEnhanceMode.DEVICE_DEFAULT
        noiseReduction = NoiseReductionSetting.DEVICE_DEFAULT
        distortionCorrection = profile.defBool("distortionCorrection", true)
        shadingCorrection = profile.defBool("shadingCorrection", true)
        ultraHdr = profile.defBool("ultraHdr", true)
        motionPhoto = false
        experimentalUltraWideGlCrop = false
        experimentalAdaptiveMultiCamera = false
        forceAdaptiveMultiCamera = false
        highResolutionAdaptivePreview = false
        adaptiveLensCrossfade = false
        adaptiveLensCrossfadeMs =
            AdaptiveSourceTransitionPolicy.DEFAULT_CROSSFADE_MS
        rawJpeg = false
        highResolution = profile.defBool("highResolution", false)
        timerSeconds = 0
        portraitAperture = profile.defFloat("portraitAperture", 2.0f).coerceIn(1.4f, 16f)
        portraitBlurStrength = profile.defFloat("portraitBlurStrength", 0.72f).coerceIn(0f, 1f)
        portraitLighting = PortraitLightingMode.NATURAL
        macroFocusPeaking = true
        macroPeakingColor = PeakingColor.RED
        macroDefaultZoom = profile.defFloat("macroDefaultZoom", 1.5f).coerceIn(1.0f, 3.0f)
        mirrorFrontPhoto = true
        photoEnhance = profile.defBool("photoEnhance", false)
        photoEnhanceStrength = EnhanceStrength.MEDIUM
        smartDenoise = profile.defBool("smartDenoise", true)
        neuralDenoise = false
        videoDenoise = profile.defBool("videoDenoise", false)
        videoDenoiseStrength = EnhanceStrength.MEDIUM
        videoCodec = VideoCodecSetting.entries[profile.defEnumOrdinal("videoCodec", VideoCodecSetting.entries, VideoCodecSetting.H264)]
        videoBitrateMode = VideoBitrateSetting.entries[profile.defEnumOrdinal("videoBitrateMode", VideoBitrateSetting.entries, VideoBitrateSetting.AUTO)]
        videoStabilization = StabilizationSetting.entries[profile.defEnumOrdinal("videoStabilization", StabilizationSetting.entries, StabilizationSetting.AUTO)]
        audioEnabled = true
        audioSource = AudioSourceSetting.CAMCORDER
        audioBitrate = profile.defInt("audioBitrate", 192_000)
        audioSampleRate = profile.defInt("audioSampleRate", 48_000)
        lockAeDuringRec = false
        videoColorProfile = VideoColorProfile.OFF
        logPreviewLut = true
        logLockExposureIsoWb = true
        evCompensation = 0f
        awbMode = AwbPreset.AUTO
        colorProfile = ColorProfileSetting.NATURAL
        showEvHud = true
        liquidGlass = false
        qrScan = true
        colorBoost = ColorBoost.OFF
        videoStylePreview = true
        multiFrameStills = false
        burstLength = BurstLength.TEN
        longExposureStyle = LongExposureStyle.SMOOTH
        longExposureLength = LongExposureLength.MEDIUM
        documentColor = false
        liquidGlassMotion = true
        gridStyle = GridStyle.NONE
        horizonLevelEnabled = true
        horizonMaxRoll = HorizonMaxRoll.FULL_360
        dualPipCorner = DualPipCorner.TOP_RIGHT
        dualPipSize = DualPipSize.MEDIUM
        dualMainFront = false
        photosphereQuality = PhotosphereQuality.HIGH
        photosphereCoverage = PhotosphereCoverageSetting.FULL
        timelapseInterval = TimelapseInterval.ONE_SECOND
        timelapseMaxDuration = TimelapseMaxDuration.OFF
        timelapseCodec = TimelapseCodec.H264
        timelapseAdaptiveExposure = false
        timelapseStyle = TimelapseStyle.TIMELAPSE
        slowMotionRate = SlowMotionRate.FPS_120
        cinematicBlurIntensity = 0.45f
        cinematicAperture = CinematicRedesign.intensityToAperture(0.45f)
        cinematicPreviewEffect = true
        cinematicDebugEnabled = false
        cinematicDebugView = 0
        hyperlapseSpeed = HyperlapseSpeed.X2
        zoomBadgeMode = ZoomBadgeMode.ALWAYS
        maxScreenBrightness = false
        appDiagnosticsEnabled = false
        AppLog.setEnabled(false)
        hapticIntensity = HapticIntensity.MEDIUM
        shutterSound = false
        volumeKeyAction = VolumeKeyAction.SHUTTER
        filePrefix = FilePrefixSetting.CAMERA
        uiScale = UiScalePolicy.STANDARD
        TransitionTuning.reset(context)
        save()
    }
}

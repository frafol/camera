package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.media.MediaRecorder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class PhotoAspectRatio(val label: String, val ratioValue: Float) {
    RATIO_4_3("4:3", 4f / 3f),
    RATIO_16_9("16:9", 16f / 9f)
}

enum class PhotoCapturePriority(val label: String) {
    MAX_QUALITY("Qualita Max"),
    LOW_LATENCY("Scatto Rapido")
}

enum class EdgeEnhanceMode(val label: String, val camera2Mode: Int) {
    OFF("Off", CaptureRequest.EDGE_MODE_OFF),
    NATURAL("Naturale", CaptureRequest.EDGE_MODE_FAST),
    HIGH_QUALITY("Alta Qualita", CaptureRequest.EDGE_MODE_HIGH_QUALITY)
}

enum class NoiseReductionSetting(val label: String, val camera2Mode: Int) {
    OFF("Off", CaptureRequest.NOISE_REDUCTION_MODE_OFF),
    MINIMAL("Minima", CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL),
    FAST("Veloce", CaptureRequest.NOISE_REDUCTION_MODE_FAST),
    HIGH_QUALITY("Alta Qualita", CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
}

enum class PortraitLightingMode(val label: String) {
    NATURAL("Naturale"),
    STUDIO("Studio"),
    CONTOUR("Contorno")
}

enum class PeakingColor(val label: String, val argb: Long) {
    RED("Rosso", 0xFFFF3B30),
    GREEN("Verde", 0xFF34C759),
    YELLOW("Giallo", 0xFFFFD60A),
    CYAN("Ciano", 0xFF32ADE6)
}

enum class VideoCodecSetting(val label: String, val encoder: Int) {
    H264("H.264", MediaRecorder.VideoEncoder.H264),
    HEVC("H.265 HEVC", MediaRecorder.VideoEncoder.HEVC)
}

enum class VideoBitrateSetting(val label: String, val bps: Int) {
    AUTO("Auto", 0),
    STANDARD("20 Mbps", 20_000_000),
    HIGH("50 Mbps", 50_000_000),
    EXTREME("100 Mbps", 100_000_000)
}

enum class StabilizationSetting(val label: String) {
    AUTO("Auto (OIS/EIS)"),
    OPTICAL("Solo Ottica (OIS)"),
    ELECTRONIC("Elettronica (EIS)"),
    OFF("Disattivata")
}

enum class AudioSourceSetting(val label: String, val source: Int) {
    CAMCORDER("Camcorder", MediaRecorder.AudioSource.CAMCORDER),
    MIC("Microfono", MediaRecorder.AudioSource.MIC),
    VOICE("Voce", MediaRecorder.AudioSource.VOICE_RECOGNITION),
    UNPROCESSED("Raw", MediaRecorder.AudioSource.UNPROCESSED)
}

enum class AwbPreset(val label: String, val mode: Int) {
    AUTO("Auto", CaptureRequest.CONTROL_AWB_MODE_AUTO),
    DAYLIGHT("5500K Sole", CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("6500K Nuvoloso", CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
    TUNGSTEN("3200K Tungsteno", CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("4000K Fluoresc.", CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT),
    SHADE("7500K Ombra", CaptureRequest.CONTROL_AWB_MODE_SHADE)
}

/** Solo profili realmente applicabili via Camera2 (EFFECT_MODE). Nessun profilo "finto". */
enum class ColorProfileSetting(val label: String, val effectMode: Int) {
    NATURAL("Naturale", CaptureRequest.CONTROL_EFFECT_MODE_OFF),
    MONO("Bianco & Nero", CaptureRequest.CONTROL_EFFECT_MODE_MONO)
}

enum class GridStyle(val label: String) {
    NONE("Nessuna"),
    THIRDS("3x3"),
    FOUR_BY_FOUR("4x4"),
    GOLDEN("Sezione Aurea"),
    DIAGONALS("Diagonali")
}

enum class ZoomBadgeMode(val label: String) {
    ALWAYS("Sempre"),
    WHILE_ZOOMING("Solo in zoom"),
    HIDDEN("Nascosto")
}

enum class HapticIntensity(val label: String, val durationMs: Long) {
    OFF("Off", 0L),
    LIGHT("Leggera", 10L),
    MEDIUM("Media", 18L),
    STRONG("Forte", 32L)
}

enum class VolumeKeyAction(val label: String) {
    SHUTTER("Scatta / REC"),
    ZOOM("Zoom +/-"),
    DISABLED("Disattivato")
}

enum class FilePrefixSetting(val label: String, val photoPrefix: String, val videoPrefix: String) {
    FOTOCAMERA("FOTOCAMERA_", "FOTOCAMERA", "FOTOCAMERA"),
    STANDARD("IMG / VID", "IMG", "VID"),
    CAM("CAM_", "CAM", "CAM")
}

/**
 * Stato centralizzato e persistente di tutte le impostazioni dell'app.
 * I valori predefiniti (prima installazione e "Ripristina") arrivano dal profilo del telefono
 * (assets/device_profiles/NOME.json); i valori salvati dall'utente hanno sempre la precedenza.
 */
class CameraSettingsState(private val context: Context, private val profile: DeviceProfile) {
    private val prefs = context.getSharedPreferences("camera_settings_v1", Context.MODE_PRIVATE)

    private inline fun <reified E : Enum<E>> enumPref(key: String, fallback: E): E {
        val entries = enumValues<E>().toList()
        return entries.getOrElse(prefs.getInt(key, profile.defEnumOrdinal(key, entries, fallback))) { fallback }
    }

    // ---- SEZIONE FOTO ----
    var photoAspectRatio by mutableStateOf(enumPref("photoAspectRatio", PhotoAspectRatio.RATIO_4_3))
    var jpegQuality by mutableIntStateOf(prefs.getInt("jpegQuality", profile.defInt("jpegQuality", 100)).coerceIn(70, 100))
    var photoPriority by mutableStateOf(enumPref("photoPriority", PhotoCapturePriority.MAX_QUALITY))
    var edgeMode by mutableStateOf(enumPref("edgeMode", EdgeEnhanceMode.HIGH_QUALITY))
    var noiseReduction by mutableStateOf(enumPref("noiseReduction", NoiseReductionSetting.MINIMAL))
    var distortionCorrection by mutableStateOf(prefs.getBoolean("distortionCorrection", profile.defBool("distortionCorrection", true)))
    var shadingCorrection by mutableStateOf(prefs.getBoolean("shadingCorrection", profile.defBool("shadingCorrection", true)))
    var timerSeconds by mutableIntStateOf(prefs.getInt("timerSeconds", 0))
    var portraitAperture by mutableFloatStateOf(prefs.getFloat("portraitAperture", profile.defFloat("portraitAperture", 2.0f)).coerceIn(1.4f, 16f))
    var portraitBlurStrength by mutableFloatStateOf(prefs.getFloat("portraitBlurStrength", profile.defFloat("portraitBlurStrength", 0.72f)).coerceIn(0f, 1f))
    var portraitLighting by mutableStateOf(enumPref("portraitLighting", PortraitLightingMode.NATURAL))
    var macroFocusPeaking by mutableStateOf(prefs.getBoolean("macroFocusPeaking", true))
    var macroPeakingColor by mutableStateOf(enumPref("macroPeakingColor", PeakingColor.RED))
    var macroDefaultZoom by mutableFloatStateOf(prefs.getFloat("macroDefaultZoom", profile.defFloat("macroDefaultZoom", 1.5f)).coerceIn(1.0f, 3.0f))
    var mirrorFrontPhoto by mutableStateOf(prefs.getBoolean("mirrorFrontPhoto", true))

    // ---- SEZIONE VIDEO ----
    var videoCodec by mutableStateOf(enumPref("videoCodec", VideoCodecSetting.H264))
    var videoBitrateMode by mutableStateOf(enumPref("videoBitrateMode", VideoBitrateSetting.AUTO))
    var videoStabilization by mutableStateOf(enumPref("videoStabilization", StabilizationSetting.AUTO))
    var audioEnabled by mutableStateOf(prefs.getBoolean("audioEnabled", true))
    var audioSource by mutableStateOf(enumPref("audioSource", AudioSourceSetting.CAMCORDER))
    var audioBitrate by mutableIntStateOf(prefs.getInt("audioBitrate", profile.defInt("audioBitrate", 192_000)))
    var audioSampleRate by mutableIntStateOf(prefs.getInt("audioSampleRate", profile.defInt("audioSampleRate", 48_000)))
    var lockAeDuringRec by mutableStateOf(prefs.getBoolean("lockAeDuringRec", false))

    // ---- SEZIONE PRO & COLORE ----
    var evCompensation by mutableFloatStateOf(prefs.getFloat("evCompensation", 0f).coerceIn(-3.0f, 3.0f))
    var awbMode by mutableStateOf(enumPref("awbMode", AwbPreset.AUTO))
    var colorProfile by mutableStateOf(enumPref("colorProfile", ColorProfileSetting.NATURAL))
    var showEvHud by mutableStateOf(prefs.getBoolean("showEvHud", true))

    // ---- SEZIONE ALTRO ----
    var gridStyle by mutableStateOf(enumPref("gridStyle", GridStyle.NONE))
    var horizonLevelEnabled by mutableStateOf(prefs.getBoolean("horizonLevelEnabled", true))
    var zoomBadgeMode by mutableStateOf(enumPref("zoomBadgeMode", ZoomBadgeMode.ALWAYS))
    var maxScreenBrightness by mutableStateOf(prefs.getBoolean("maxScreenBrightness", false))
    var hapticIntensity by mutableStateOf(enumPref("hapticIntensity", HapticIntensity.MEDIUM))
    var shutterSound by mutableStateOf(prefs.getBoolean("shutterSound", false))
    var volumeKeyAction by mutableStateOf(enumPref("volumeKeyAction", VolumeKeyAction.SHUTTER))
    var filePrefix by mutableStateOf(enumPref("filePrefix", FilePrefixSetting.FOTOCAMERA))

    /**
     * Riporta a un valore valido le scelte salvate che questo telefono non espone
     * (es. profilo colore non disponibile, codec HEVC assente, modalita ISP non supportate).
     */
    fun sanitize(caps: DeviceCapabilities) {
        if (caps.edgeModes.isNotEmpty() && !caps.supportsEdge(edgeMode)) {
            edgeMode = EdgeEnhanceMode.entries.firstOrNull { caps.supportsEdge(it) } ?: edgeMode
        }
        if (caps.noiseModes.isNotEmpty() && !caps.supportsNoise(noiseReduction)) {
            noiseReduction = NoiseReductionSetting.entries.firstOrNull { caps.supportsNoise(it) } ?: noiseReduction
        }
        if (videoCodec == VideoCodecSetting.HEVC && !caps.hevcEncoder) videoCodec = VideoCodecSetting.H264
        if (!caps.supportsAwb(awbMode)) awbMode = AwbPreset.AUTO
        if (!caps.supportsColorProfile(colorProfile)) colorProfile = ColorProfileSetting.NATURAL
        if (!caps.supportsStabilization(videoStabilization)) videoStabilization = StabilizationSetting.AUTO
        if (audioSource == AudioSourceSetting.UNPROCESSED && !caps.unprocessedAudio) audioSource = AudioSourceSetting.CAMCORDER
        if (caps.evMax > caps.evMin) evCompensation = evCompensation.coerceIn(caps.evMin, caps.evMax)
        else evCompensation = 0f
        if (!caps.isModeAvailable(CaptureMode.MACRO, profile)) macroFocusPeaking = false
    }

    fun save() {
        prefs.edit()
            .putInt("photoAspectRatio", photoAspectRatio.ordinal)
            .putInt("jpegQuality", jpegQuality)
            .putInt("photoPriority", photoPriority.ordinal)
            .putInt("edgeMode", edgeMode.ordinal)
            .putInt("noiseReduction", noiseReduction.ordinal)
            .putBoolean("distortionCorrection", distortionCorrection)
            .putBoolean("shadingCorrection", shadingCorrection)
            .putInt("timerSeconds", timerSeconds)
            .putFloat("portraitAperture", portraitAperture)
            .putFloat("portraitBlurStrength", portraitBlurStrength)
            .putInt("portraitLighting", portraitLighting.ordinal)
            .putBoolean("macroFocusPeaking", macroFocusPeaking)
            .putInt("macroPeakingColor", macroPeakingColor.ordinal)
            .putFloat("macroDefaultZoom", macroDefaultZoom)
            .putBoolean("mirrorFrontPhoto", mirrorFrontPhoto)
            .putInt("videoCodec", videoCodec.ordinal)
            .putInt("videoBitrateMode", videoBitrateMode.ordinal)
            .putInt("videoStabilization", videoStabilization.ordinal)
            .putBoolean("audioEnabled", audioEnabled)
            .putInt("audioSource", audioSource.ordinal)
            .putInt("audioBitrate", audioBitrate)
            .putInt("audioSampleRate", audioSampleRate)
            .putBoolean("lockAeDuringRec", lockAeDuringRec)
            .putFloat("evCompensation", evCompensation)
            .putInt("awbMode", awbMode.ordinal)
            .putInt("colorProfile", colorProfile.ordinal)
            .putBoolean("showEvHud", showEvHud)
            .putInt("gridStyle", gridStyle.ordinal)
            .putBoolean("horizonLevelEnabled", horizonLevelEnabled)
            .putInt("zoomBadgeMode", zoomBadgeMode.ordinal)
            .putBoolean("maxScreenBrightness", maxScreenBrightness)
            .putInt("hapticIntensity", hapticIntensity.ordinal)
            .putBoolean("shutterSound", shutterSound)
            .putInt("volumeKeyAction", volumeKeyAction.ordinal)
            .putInt("filePrefix", filePrefix.ordinal)
            .apply()
    }

    fun resetAll() {
        prefs.edit().clear().apply()
        photoAspectRatio = PhotoAspectRatio.entries[profile.defEnumOrdinal("photoAspectRatio", PhotoAspectRatio.entries, PhotoAspectRatio.RATIO_4_3)]
        jpegQuality = profile.defInt("jpegQuality", 100).coerceIn(70, 100)
        photoPriority = PhotoCapturePriority.entries[profile.defEnumOrdinal("photoPriority", PhotoCapturePriority.entries, PhotoCapturePriority.MAX_QUALITY)]
        edgeMode = EdgeEnhanceMode.entries[profile.defEnumOrdinal("edgeMode", EdgeEnhanceMode.entries, EdgeEnhanceMode.HIGH_QUALITY)]
        noiseReduction = NoiseReductionSetting.entries[profile.defEnumOrdinal("noiseReduction", NoiseReductionSetting.entries, NoiseReductionSetting.MINIMAL)]
        distortionCorrection = profile.defBool("distortionCorrection", true)
        shadingCorrection = profile.defBool("shadingCorrection", true)
        timerSeconds = 0
        portraitAperture = profile.defFloat("portraitAperture", 2.0f).coerceIn(1.4f, 16f)
        portraitBlurStrength = profile.defFloat("portraitBlurStrength", 0.72f).coerceIn(0f, 1f)
        portraitLighting = PortraitLightingMode.NATURAL
        macroFocusPeaking = true
        macroPeakingColor = PeakingColor.RED
        macroDefaultZoom = profile.defFloat("macroDefaultZoom", 1.5f).coerceIn(1.0f, 3.0f)
        mirrorFrontPhoto = true
        videoCodec = VideoCodecSetting.entries[profile.defEnumOrdinal("videoCodec", VideoCodecSetting.entries, VideoCodecSetting.H264)]
        videoBitrateMode = VideoBitrateSetting.entries[profile.defEnumOrdinal("videoBitrateMode", VideoBitrateSetting.entries, VideoBitrateSetting.AUTO)]
        videoStabilization = StabilizationSetting.entries[profile.defEnumOrdinal("videoStabilization", StabilizationSetting.entries, StabilizationSetting.AUTO)]
        audioEnabled = true
        audioSource = AudioSourceSetting.CAMCORDER
        audioBitrate = profile.defInt("audioBitrate", 192_000)
        audioSampleRate = profile.defInt("audioSampleRate", 48_000)
        lockAeDuringRec = false
        evCompensation = 0f
        awbMode = AwbPreset.AUTO
        colorProfile = ColorProfileSetting.NATURAL
        showEvHud = true
        gridStyle = GridStyle.NONE
        horizonLevelEnabled = true
        zoomBadgeMode = ZoomBadgeMode.ALWAYS
        maxScreenBrightness = false
        hapticIntensity = HapticIntensity.MEDIUM
        shutterSound = false
        volumeKeyAction = VolumeKeyAction.SHUTTER
        filePrefix = FilePrefixSetting.FOTOCAMERA
        TransitionTuning.reset(context)
        save()
    }
}

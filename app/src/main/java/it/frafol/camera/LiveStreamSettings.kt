package it.frafol.camera

import android.content.Context

enum class LiveStreamResolution(val width: Int, val height: Int, val label: String) {
    HD_720(1280, 720, "720p"),
    FHD_1080(1920, 1080, "1080p"),
    UHD_4K(3840, 2160, "4K")
}

enum class LiveConnectionMode {
    WIFI,
    // Same persisted ordinal as the old USB tethering mode: saved settings migrate to the
    // ADB-reverse transport, which needs no tethering and leaves the computer's network alone.
    USB_ADB
}

/**
 * Whether a rotation/format change must restart the companion H.264
 * encoder. Both transports serve Camera Link from the same streamer
 * (USB/ADB on loopback, Wi-Fi on the pairing-code server), so the answer
 * depends only on the dimensions: skipping Wi-Fi here left the encoder at
 * portrait size and squeezed the landscape frame into 9:16 on the desktop.
 */
internal fun companionEncoderNeedsRestart(
    mode: LiveConnectionMode,
    currentWidth: Int,
    currentHeight: Int,
    newWidth: Int,
    newHeight: Int
): Boolean = when (mode) {
    LiveConnectionMode.WIFI, LiveConnectionMode.USB_ADB ->
        currentWidth != newWidth || currentHeight != newHeight
}

/**
 * Maps a persisted connection-mode ordinal to a current mode. Ordinal 2 was the
 * removed legacy USB mode; those saved settings migrate to USB (ADB), the only
 * USB transport left, instead of silently falling back to Wi-Fi.
 */
internal fun liveConnectionModeFromOrdinal(ordinal: Int): LiveConnectionMode = when (ordinal) {
    LiveConnectionMode.WIFI.ordinal -> LiveConnectionMode.WIFI
    // 1 = USB_ADB, 2 = legacy USB mode removed in 1.3.9.
    LiveConnectionMode.USB_ADB.ordinal, 2 -> LiveConnectionMode.USB_ADB
    else -> LiveConnectionMode.WIFI
}

data class LiveStreamSettings(
    val resolution: LiveStreamResolution = LiveStreamResolution.FHD_1080,
    val fps: Int = 30,
    val bitrateBps: Int = 10_000_000,
    val port: Int = 8765,
    val audioEnabled: Boolean = false,
    val lowLatency: Boolean = true,
    val connectionMode: LiveConnectionMode = LiveConnectionMode.WIFI
) {
    init {
        require(fps in 15..60)
        require(bitrateBps in 1_000_000..50_000_000)
        require(port in 1024..65535)
    }

    companion object {
        fun supported(
            settings: LiveStreamSettings,
            capabilities: DeviceCapabilities
        ): LiveStreamSettings {
            val resolutions = capabilities.supportedResolutions.map { it.toLiveStreamResolution() }.toSet()
            val fps60Resolutions = capabilities.video60Resolutions
                .map { it.toLiveStreamResolution() }.toSet()
            return supported(settings, resolutions, fps60Resolutions)
        }

        fun supported(
            settings: LiveStreamSettings,
            supportedResolutions: Set<LiveStreamResolution>,
            supports60fps: Boolean
        ): LiveStreamSettings = supported(
            settings,
            supportedResolutions,
            if (supports60fps) supportedResolutions else emptySet()
        )

        fun supported(
            settings: LiveStreamSettings,
            supportedResolutions: Set<LiveStreamResolution>,
            fps60Resolutions: Set<LiveStreamResolution>
        ): LiveStreamSettings {
            val resolution = if (settings.resolution in supportedResolutions) {
                settings.resolution
            } else {
                listOf(
                    LiveStreamResolution.FHD_1080,
                    LiveStreamResolution.HD_720,
                    LiveStreamResolution.UHD_4K
                ).firstOrNull { it in supportedResolutions } ?: LiveStreamResolution.HD_720
            }
            val fps = if (settings.fps >= 60 && resolution !in fps60Resolutions) 30 else settings.fps
            // A bitrate chosen for a smaller format starves bigger ones (4K at the old
            // 8 Mbps cap looked worse than 720p). Snap values that are not an option for
            // this resolution/FPS to the recommended bitrate for the format.
            val bitrate = if (settings.bitrateBps in bitrateOptionsBps(resolution, fps)) {
                settings.bitrateBps
            } else {
                recommendedBitrateBps(resolution, fps)
            }
            return settings.copy(resolution = resolution, fps = fps, bitrateBps = bitrate)
        }
    }
}

/**
 * Bitrate choices for a LIVE format. Quality needs roughly scale with pixel count and frame
 * rate, so a single fixed list (the old 4/8/12 Mbps) made 720p look rich while 1080p was
 * thin and 4K was starved. The middle option is the recommended default for the format.
 */
fun bitrateOptionsBps(resolution: LiveStreamResolution, fps: Int): List<Int> {
    val highFrameRate = fps >= 60
    return when (resolution) {
        LiveStreamResolution.HD_720 ->
            if (highFrameRate) listOf(6_000_000, 9_000_000, 13_000_000)
            else listOf(4_000_000, 6_000_000, 9_000_000)
        LiveStreamResolution.FHD_1080 ->
            if (highFrameRate) listOf(10_000_000, 16_000_000, 24_000_000)
            else listOf(6_000_000, 10_000_000, 16_000_000)
        LiveStreamResolution.UHD_4K ->
            if (highFrameRate) listOf(24_000_000, 36_000_000, 50_000_000)
            else listOf(14_000_000, 24_000_000, 36_000_000)
    }
}

fun recommendedBitrateBps(resolution: LiveStreamResolution, fps: Int): Int =
    bitrateOptionsBps(resolution, fps)[1]

fun LiveStreamResolution.toVideoRes(): VideoRes = when (this) {
    LiveStreamResolution.HD_720 -> VideoRes.HD_720
    LiveStreamResolution.FHD_1080 -> VideoRes.FHD_1080
    LiveStreamResolution.UHD_4K -> VideoRes.UHD_4K
}

private fun VideoRes.toLiveStreamResolution(): LiveStreamResolution = when (this) {
    VideoRes.HD_720 -> LiveStreamResolution.HD_720
    VideoRes.FHD_1080 -> LiveStreamResolution.FHD_1080
    VideoRes.UHD_4K -> LiveStreamResolution.UHD_4K
}

class LiveStreamSettingsStore(context: Context) {
    private val preferences = context.getSharedPreferences("live_stream_settings_v1", Context.MODE_PRIVATE)

    fun load(): LiveStreamSettings {
        val resolution = LiveStreamResolution.entries.getOrNull(
            preferences.getInt("resolution", LiveStreamResolution.FHD_1080.ordinal)
        ) ?: LiveStreamResolution.FHD_1080
        return LiveStreamSettings(
            resolution = resolution,
            fps = preferences.getInt("fps", 30).coerceIn(15, 60),
            bitrateBps = preferences.getInt("bitrateBps", 10_000_000).coerceIn(1_000_000, 50_000_000),
            port = preferences.getInt("port", 8765).coerceIn(1024, 65535),
            audioEnabled = preferences.getBoolean("audioEnabled", false),
            lowLatency = preferences.getBoolean("lowLatency", true),
            connectionMode = liveConnectionModeFromOrdinal(
                preferences.getInt("connectionMode", LiveConnectionMode.WIFI.ordinal)
            )
        )
    }

    fun save(settings: LiveStreamSettings) {
        preferences.edit()
            .putInt("resolution", settings.resolution.ordinal)
            .putInt("fps", settings.fps)
            .putInt("bitrateBps", settings.bitrateBps)
            .putInt("port", settings.port)
            .putBoolean("audioEnabled", settings.audioEnabled)
            .putBoolean("lowLatency", settings.lowLatency)
            .putInt("connectionMode", settings.connectionMode.ordinal)
            .apply()
    }
}

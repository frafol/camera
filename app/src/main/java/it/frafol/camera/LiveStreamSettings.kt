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

data class LiveStreamSettings(
    val resolution: LiveStreamResolution = LiveStreamResolution.FHD_1080,
    val fps: Int = 30,
    val bitrateBps: Int = 8_000_000,
    val port: Int = 8765,
    val audioEnabled: Boolean = false,
    val lowLatency: Boolean = true,
    val connectionMode: LiveConnectionMode = LiveConnectionMode.WIFI
) {
    init {
        require(fps in 15..60)
        require(bitrateBps in 1_000_000..30_000_000)
        require(port in 1024..65535)
    }

    companion object {
        fun supported(
            settings: LiveStreamSettings,
            capabilities: DeviceCapabilities
        ): LiveStreamSettings {
            val resolutions = capabilities.supportedResolutions.mapNotNull { it.toLiveStreamResolution() }.toSet()
            return supported(settings, resolutions, capabilities.supports60fps)
        }

        fun supported(
            settings: LiveStreamSettings,
            supportedResolutions: Set<LiveStreamResolution>,
            supports60fps: Boolean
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
            val fps = if (settings.fps >= 60 && !supports60fps) 30 else settings.fps
            return settings.copy(resolution = resolution, fps = fps)
        }
    }
}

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
            bitrateBps = preferences.getInt("bitrateBps", 8_000_000).coerceIn(1_000_000, 30_000_000),
            port = preferences.getInt("port", 8765).coerceIn(1024, 65535),
            audioEnabled = preferences.getBoolean("audioEnabled", false),
            lowLatency = preferences.getBoolean("lowLatency", true),
            connectionMode = LiveConnectionMode.entries.getOrNull(
                preferences.getInt("connectionMode", LiveConnectionMode.WIFI.ordinal)
            ) ?: LiveConnectionMode.WIFI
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

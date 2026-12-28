package it.frafol.camera

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** One selectable microphone input for a video recording. */
data class MicOption(
    val id: Int,
    val type: Int,
    /** Display name: the device product name when Android exposes one. */
    val name: String,
    val external: Boolean,
)

/**
 * Pure decision logic for the external-microphone chooser shown before a
 * recording starts. Kept Android-free so it is unit-testable.
 */
object MicChoicePolicy {
    /** Modes whose recordings carry an audio track. Timelapse and slow
     *  motion record no audio, so they never ask. */
    fun modeHasAudio(mode: CaptureMode): Boolean = when (mode) {
        CaptureMode.VIDEO, CaptureMode.HORIZON_LOCK,
        CaptureMode.DUAL_RECORDING, CaptureMode.CINEMATIC -> true
        else -> false
    }

    /**
     * Ask whenever audio will really be recorded and an external
     * microphone is connected. The choice is disposable: it applies to
     * this recording only and is asked again next time.
     */
    fun shouldAsk(
        modeHasAudio: Boolean,
        audioEnabled: Boolean,
        hasPermission: Boolean,
        options: List<MicOption>,
    ): Boolean =
        modeHasAudio && audioEnabled && hasPermission &&
            options.any { it.external }
}

object MicDevices {
    // Input types that are not a microphone the user can pick.
    private val excludedTypes = setOf(
        AudioDeviceInfo.TYPE_TELEPHONY,
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
        AudioDeviceInfo.TYPE_UNKNOWN,
    )

    /** Phone microphone first, then every connected external input. */
    fun options(context: Context): List<MicOption> {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.isSource && it.type !in excludedTypes }
        val builtin = inputs.filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val external = inputs.filter { it.type != AudioDeviceInfo.TYPE_BUILTIN_MIC }
        val result = ArrayList<MicOption>()
        // One entry for the phone microphone even if several built-ins exist.
        builtin.firstOrNull()?.let {
            result += MicOption(it.id, it.type, tr("Phone microphone"), external = false)
        }
        for (device in external) {
            val product = device.productName?.toString()?.trim().orEmpty()
            val name = if (product.isNotEmpty()) product else tr(typeLabelKey(device.type))
            result += MicOption(device.id, device.type, name, external = true)
        }
        return result
    }

    fun deviceFor(context: Context, id: Int): AudioDeviceInfo? {
        if (id < 0) return null
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        return manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.id == id && it.isSource }
    }

    private fun typeLabelKey(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset microphone"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB microphone"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 26 /* TYPE_BLE_HEADSET, API 31 */ ->
            "Bluetooth microphone"
        else -> "External microphone"
    }
}

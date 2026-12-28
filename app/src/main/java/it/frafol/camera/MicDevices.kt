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

/** Android-free snapshot of an audio input, used by the chooser policy. */
data class MicDeviceDescriptor(
    val id: Int,
    val type: Int,
    val productName: String,
    val address: String,
    val isSource: Boolean,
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

    /**
     * Only physical inputs a user can connect count as external.
     *
     * Android also exposes phone-internal sources whose product name is the
     * phone model (for example earpiece, bus, aux, telephony, FM/TV tuner,
     * IP and remote-submix routes). Treating "not TYPE_BUILTIN_MIC" as
     * external made those routes look like two connected microphones named
     * after the phone, so this is deliberately a whitelist.
     */
    val externalTypes: Set<Int> = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
        26, // TYPE_BLE_HEADSET, API 31
    )

    fun isExternalType(type: Int): Boolean = type in externalTypes

    fun isSelectableType(type: Int): Boolean =
        type == AudioDeviceInfo.TYPE_BUILTIN_MIC || isExternalType(type)

    /**
     * Phone microphone first, then deduplicated connected external inputs.
     * Duplicate Android entries for the same product, type and address are
     * one microphone in the chooser.
     */
    fun options(
        devices: List<MicDeviceDescriptor>,
        phoneLabel: String,
        externalLabel: (Int) -> String,
    ): List<MicOption> {
        val sources = devices.filter { it.isSource }
        val result = ArrayList<MicOption>()

        // One entry for the phone microphone even if several built-ins exist.
        sources.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.let {
            result += MicOption(it.id, it.type, phoneLabel, external = false)
        }

        val seen = HashSet<Triple<String, Int, String>>()
        for (device in sources) {
            if (!isExternalType(device.type)) continue
            val product = device.productName.trim()
            val key = Triple(
                product.lowercase(),
                device.type,
                device.address.trim().lowercase(),
            )
            if (!seen.add(key)) continue
            val name = product.ifEmpty { externalLabel(device.type) }
            result += MicOption(device.id, device.type, name, external = true)
        }
        return result
    }
}

object MicDevices {
    private const val TAG = "MicDevices"

    /** Phone microphone first, then every connected external input. */
    fun options(context: Context): List<MicOption> {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return emptyList()
        val devices = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val descriptors = devices.map { device ->
            MicDeviceDescriptor(
                id = device.id,
                type = device.type,
                productName = device.productName?.toString().orEmpty(),
                address = device.address.orEmpty(),
                isSource = device.isSource,
            )
        }
        // Log the complete input list so a false external detection can be
        // diagnosed from AppLog. The address itself (which can be a Bluetooth
        // MAC) is not logged, only a stable hash for duplicate comparison.
        for (device in descriptors) {
            val classification = when {
                !device.isSource -> "ignored-not-source"
                device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC -> "builtin"
                MicChoicePolicy.isExternalType(device.type) -> "external"
                else -> "ignored-internal"
            }
            AppLog.i(
                TAG,
                "input id=${device.id} type=${device.type} " +
                    "product='${device.productName}' source=${device.isSource} " +
                    "addressHash=${device.address.hashCode().toUInt().toString(16)} " +
                    "classification=$classification",
            )
        }
        return MicChoicePolicy.options(
            devices = descriptors,
            phoneLabel = tr("Phone microphone"),
            externalLabel = { type -> tr(typeLabelKey(type)) },
        )
    }

    fun deviceFor(context: Context, id: Int): AudioDeviceInfo? {
        if (id < 0) return null
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return null
        return manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull {
                it.id == id && it.isSource &&
                    MicChoicePolicy.isSelectableType(it.type)
            }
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

package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicChoicePolicyTest {
    private val phone = MicOption(1, 15, "Phone microphone", external = false)
    private val usb = MicOption(7, 22, "USB mic", external = true)
    private val bt = MicOption(9, 7, "BT mic", external = true)

    @Test
    fun audioModesAskSilentModesDoNot() {
        assertTrue(MicChoicePolicy.modeHasAudio(CaptureMode.VIDEO))
        assertTrue(MicChoicePolicy.modeHasAudio(CaptureMode.HORIZON_LOCK))
        assertTrue(MicChoicePolicy.modeHasAudio(CaptureMode.DUAL_RECORDING))
        assertTrue(MicChoicePolicy.modeHasAudio(CaptureMode.CINEMATIC))
        assertFalse(MicChoicePolicy.modeHasAudio(CaptureMode.TIMELAPSE))
        assertFalse(MicChoicePolicy.modeHasAudio(CaptureMode.SLOW_MOTION))
        assertFalse(MicChoicePolicy.modeHasAudio(CaptureMode.PHOTO))
    }

    @Test
    fun asksOnlyWithExternalAudioAndPermission() {
        val options = listOf(phone, usb)
        assertTrue(MicChoicePolicy.shouldAsk(true, true, true, options))
        assertFalse(MicChoicePolicy.shouldAsk(false, true, true, options))
        assertFalse(MicChoicePolicy.shouldAsk(true, false, true, options))
        assertFalse(MicChoicePolicy.shouldAsk(true, true, false, options))
        assertFalse(
            MicChoicePolicy.shouldAsk(true, true, true, listOf(phone))
        )
    }

    @Test
    fun asksEveryTimeExternalPresent() {
        // Disposable choice: same connected set asks again next recording.
        val options = listOf(phone, usb, bt)
        assertTrue(MicChoicePolicy.shouldAsk(true, true, true, options))
        assertTrue(MicChoicePolicy.shouldAsk(true, true, true, options))
    }

    private fun descriptor(
        id: Int,
        type: Int,
        product: String = "motorola edge 60 pro",
        address: String = "",
        source: Boolean = true,
    ) = MicDeviceDescriptor(id, type, product, address, source)

    private fun options(devices: List<MicDeviceDescriptor>) =
        MicChoicePolicy.options(devices, "Phone microphone") { "External microphone" }

    @Test
    fun phoneInternalRoutesAreNotExternalMicrophones() {
        // Regression: two phone-named internal routes plus the built-in mic
        // opened the chooser although no external microphone was connected.
        val internalTypes = listOf(
            0,  // UNKNOWN
            1,  // BUILTIN_EARPIECE
            2,  // BUILTIN_SPEAKER
            4,  // WIRED_HEADPHONES (no microphone)
            5,  // LINE_ANALOG
            6,  // LINE_DIGITAL
            8,  // BLUETOOTH_A2DP
            9,  // HDMI
            13, // DOCK
            14, // FM
            16, // FM_TUNER
            17, // TV_TUNER
            18, // TELEPHONY
            19, // AUX_LINE
            20, // IP
            21, // BUS
            24, // BUILTIN_SPEAKER_SAFE
            25, // REMOTE_SUBMIX
            27, // BLE_SPEAKER
        )
        val devices = listOf(descriptor(1, 15)) +
            internalTypes.mapIndexed { index, type -> descriptor(index + 2, type) }
        val result = options(devices)
        assertEquals(listOf(phone), result)
        assertFalse(MicChoicePolicy.shouldAsk(true, true, true, result))
    }

    @Test
    fun onlyConnectedPhysicalInputsAreExternal() {
        val externalTypes = listOf(
            3,  // WIRED_HEADSET
            7,  // BLUETOOTH_SCO
            11, // USB_DEVICE
            12, // USB_ACCESSORY
            22, // USB_HEADSET
            23, // HEARING_AID
            26, // BLE_HEADSET
        )
        val devices = listOf(descriptor(1, 15)) + externalTypes.mapIndexed { index, type ->
            descriptor(index + 2, type, product = "Mic $type", address = "addr-$type")
        }
        val result = options(devices)
        assertEquals(externalTypes, result.filter { it.external }.map { it.type })
        assertTrue(MicChoicePolicy.shouldAsk(true, true, true, result))
    }

    @Test
    fun duplicateExternalEntriesAreDeduplicated() {
        val result = options(
            listOf(
                descriptor(1, 15),
                descriptor(2, 11, product = "USB Mic", address = "usb:1"),
                descriptor(3, 11, product = " usb mic ", address = "USB:1"),
                descriptor(4, 11, product = "USB Mic", address = "usb:2"),
            )
        )
        assertEquals(listOf(1, 2, 4), result.map { it.id })
    }

    @Test
    fun nonSourceExternalDeviceIsIgnored() {
        val result = options(
            listOf(
                descriptor(1, 15),
                descriptor(2, 7, product = "Headset", source = false),
            )
        )
        assertEquals(listOf(phone), result)
    }
}

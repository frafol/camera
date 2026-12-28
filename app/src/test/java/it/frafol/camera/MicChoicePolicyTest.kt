package it.frafol.camera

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
}

package it.frafol.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveAudioPolicyTest {

    @Test
    fun desktopAloneCannotEnableMicrophone() {
        // Switch off in the app: desktop request is refused.
        assertFalse(
            LiveAudioPolicy.companionAudioAllowed(
                inAppSwitchOn = false, permissionGranted = true, desktopEnabled = true
            )
        )
        // No permission: refused even with switch and desktop on.
        assertFalse(
            LiveAudioPolicy.companionAudioAllowed(
                inAppSwitchOn = true, permissionGranted = false, desktopEnabled = true
            )
        )
        // Desktop off: silent.
        assertFalse(
            LiveAudioPolicy.companionAudioAllowed(
                inAppSwitchOn = true, permissionGranted = true, desktopEnabled = false
            )
        )
    }

    @Test
    fun allThreeOnAllowsCapture() {
        assertTrue(
            LiveAudioPolicy.companionAudioAllowed(
                inAppSwitchOn = true, permissionGranted = true, desktopEnabled = true
            )
        )
    }

    @Test
    fun webrtcMicFollowsSwitchAndMode() {
        assertTrue(
            LiveAudioPolicy.webrtcMicActive(
                true, wifi = true, switchOn = true, permissionGranted = true
            )
        )
        assertFalse(
            LiveAudioPolicy.webrtcMicActive(
                true, wifi = true, switchOn = false, permissionGranted = true
            )
        )
        assertFalse(
            LiveAudioPolicy.webrtcMicActive(
                true, wifi = false, switchOn = true, permissionGranted = true
            )
        )
        assertFalse(
            LiveAudioPolicy.webrtcMicActive(
                false, wifi = true, switchOn = true, permissionGranted = true
            )
        )
        // Late activation after starting without the mic still needs
        // the permission; the switch alone must not turn capture on.
        assertFalse(
            LiveAudioPolicy.webrtcMicActive(
                true, wifi = true, switchOn = true, permissionGranted = false
            )
        )
    }
}

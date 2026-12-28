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
}

package it.frafol.camera

import android.hardware.camera2.CaptureRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlashPolicyTest {

    @Test
    fun alwaysFlashUsedWhenAdvertised() {
        val (ae, flash) = FlashPolicy.stillRequestModes(
            flashWanted = true, flashAvailable = true,
            availableAeModes = setOf(
                CaptureRequest.CONTROL_AE_MODE_ON,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
            ),
            manualExposure = false
        )
        assertEquals(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH, ae)
        assertEquals(CaptureRequest.FLASH_MODE_OFF, flash)
    }

    @Test
    fun autoFlashOnlyPhoneStillFiresForcedFlash() {
        // ON_AUTO_FLASH may decide not to fire in bright light: forced single instead.
        val (ae, flash) = FlashPolicy.stillRequestModes(
            flashWanted = true, flashAvailable = true,
            availableAeModes = setOf(
                CaptureRequest.CONTROL_AE_MODE_ON,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            ),
            manualExposure = false
        )
        assertEquals(CaptureRequest.CONTROL_AE_MODE_ON, ae)
        assertEquals(CaptureRequest.FLASH_MODE_SINGLE, flash)
    }

    @Test
    fun manualExposureKeepsAeOffAndFiresSingle() {
        val (ae, flash) = FlashPolicy.stillRequestModes(
            flashWanted = true, flashAvailable = true,
            availableAeModes = setOf(CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH),
            manualExposure = true
        )
        assertEquals(CaptureRequest.CONTROL_AE_MODE_OFF, ae)
        assertEquals(CaptureRequest.FLASH_MODE_SINGLE, flash)
    }

    @Test
    fun noFlashUnitOrToggleOffNeverFires() {
        val noUnit = FlashPolicy.stillRequestModes(true, false, emptySet(), false)
        assertEquals(CaptureRequest.FLASH_MODE_OFF, noUnit.second)
        val off = FlashPolicy.stillRequestModes(false, true, emptySet(), false)
        assertEquals(CaptureRequest.CONTROL_AE_MODE_ON, off.first)
        assertEquals(CaptureRequest.FLASH_MODE_OFF, off.second)
        val offManual = FlashPolicy.stillRequestModes(false, true, emptySet(), true)
        assertEquals(CaptureRequest.CONTROL_AE_MODE_OFF, offManual.first)
    }

    @Test
    fun squareAndDocumentAreSingleFrameFlash() {
        assertTrue(FlashPolicy.singleFrameFlash(CaptureMode.SQUARE))
        assertTrue(FlashPolicy.singleFrameFlash(CaptureMode.DOCUMENT))
        assertTrue(FlashPolicy.singleFrameFlash(CaptureMode.PHOTO))
        assertFalse(FlashPolicy.singleFrameFlash(CaptureMode.NIGHT))
        assertFalse(FlashPolicy.singleFrameFlash(CaptureMode.VIDEO))
    }

    @Test
    fun burstModesUseTorchAssistNotPerFrameFlash() {
        assertTrue(FlashPolicy.torchAssist(CaptureMode.NIGHT))
        assertTrue(FlashPolicy.torchAssist(CaptureMode.HDR))
        assertTrue(FlashPolicy.torchAssist(CaptureMode.BURST))
        assertTrue(FlashPolicy.torchAssist(CaptureMode.LONG_EXPOSURE))
        assertFalse(FlashPolicy.torchAssist(CaptureMode.SQUARE))
    }

    @Test
    fun screenFlashCoversSingleFrameFrontModes() {
        assertTrue(FlashPolicy.screenFlash(CaptureMode.SQUARE))
        assertTrue(FlashPolicy.screenFlash(CaptureMode.DOCUMENT))
        assertFalse(FlashPolicy.screenFlash(CaptureMode.VIDEO))
        assertFalse(FlashPolicy.screenFlash(CaptureMode.NIGHT))
    }
}

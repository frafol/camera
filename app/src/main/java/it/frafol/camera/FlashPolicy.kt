package it.frafol.camera

import android.hardware.camera2.CaptureRequest

/**
 * Generic flash decisions, shared by the CameraX and direct Camera2 paths.
 *
 * The user toggle means "flash on", never "auto": a still capture must fire the
 * flash even in bright light, on every phone that has a flash unit. Phones
 * differ in which AE modes they advertise, so the still request is derived
 * from the advertised set instead of assuming ON_ALWAYS_FLASH exists:
 * - manual exposure (AE off): FLASH_MODE_SINGLE is the only way to fire;
 * - ON_ALWAYS_FLASH advertised: use it, HAL runs the pre-flash sequence;
 * - otherwise AE ON + FLASH_MODE_SINGLE (ON_AUTO_FLASH may decide not to
 *   fire, which is exactly the "flash does nothing" report).
 */
object FlashPolicy {

    /** AE mode + FLASH_MODE for a still capture. [flashWanted] already includes the toggle. */
    fun stillRequestModes(
        flashWanted: Boolean,
        flashAvailable: Boolean,
        availableAeModes: Set<Int>,
        manualExposure: Boolean
    ): Pair<Int, Int> {
        if (!flashWanted || !flashAvailable) {
            val ae = if (manualExposure) CaptureRequest.CONTROL_AE_MODE_OFF
            else CaptureRequest.CONTROL_AE_MODE_ON
            return ae to CaptureRequest.FLASH_MODE_OFF
        }
        if (manualExposure) {
            return CaptureRequest.CONTROL_AE_MODE_OFF to CaptureRequest.FLASH_MODE_SINGLE
        }
        if (CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH in availableAeModes) {
            return CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH to CaptureRequest.FLASH_MODE_OFF
        }
        return CaptureRequest.CONTROL_AE_MODE_ON to CaptureRequest.FLASH_MODE_SINGLE
    }

    /** Modes whose frames are captured one by one: the flash can fire per shot. */
    fun singleFrameFlash(mode: CaptureMode): Boolean = when (mode) {
        CaptureMode.PHOTO, CaptureMode.PORTRAIT, CaptureMode.PRO,
        CaptureMode.MACRO, CaptureMode.SQUARE, CaptureMode.DOCUMENT -> true
        else -> false
    }

    /** Multi-frame modes: a per-frame flash would ruin the stack, torch assist lights every frame. */
    fun torchAssist(mode: CaptureMode): Boolean = when (mode) {
        CaptureMode.NIGHT, CaptureMode.HDR, CaptureMode.BURST, CaptureMode.LONG_EXPOSURE -> true
        else -> false
    }

    /** Front camera has no LED on most phones: the screen is the flash for single-frame stills. */
    fun screenFlash(mode: CaptureMode): Boolean = when (mode) {
        CaptureMode.PHOTO, CaptureMode.PORTRAIT, CaptureMode.PRO,
        CaptureMode.SQUARE, CaptureMode.DOCUMENT -> true
        else -> false
    }
}

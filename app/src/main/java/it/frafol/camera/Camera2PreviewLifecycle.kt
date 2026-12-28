package it.frafol.camera

/**
 * Pure decisions for the Camera2 preview view lifecycle.
 *
 * The preview view must exist before a special-mode bind waits for its
 * SurfaceTexture/Surface. Gating composition on `camera2Active` made the
 * bind depend on a state toggle in the middle of `startCamera2`, while the
 * generation key could destroy the previous view before the GL pipeline had
 * detached from it. Special modes therefore compose their preview from the
 * mode itself, and a fresh generation is only created after teardown.
 */
internal object Camera2PreviewLifecycle {
    fun needsFreshPreview(mode: CaptureMode, videoColorProfile: VideoColorProfile): Boolean =
        mode == CaptureMode.TIMELAPSE ||
            mode == CaptureMode.SLOW_MOTION ||
            mode == CaptureMode.CINEMATIC ||
            mode == CaptureMode.HORIZON_LOCK ||
            mode == CaptureMode.DUAL_RECORDING ||
            (mode == CaptureMode.VIDEO && videoColorProfile != VideoColorProfile.OFF)

    fun previewExpected(
        mode: CaptureMode,
        videoColorProfile: VideoColorProfile,
        camera2Active: Boolean,
        dualActive: Boolean,
        starsMode: Boolean
    ): Boolean {
        if (starsMode || mode == CaptureMode.LIVE) return false
        return camera2Active || dualActive || needsFreshPreview(mode, videoColorProfile)
    }
}

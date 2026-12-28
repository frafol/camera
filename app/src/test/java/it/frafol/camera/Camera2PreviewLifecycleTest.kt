package it.frafol.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Camera2PreviewLifecycleTest {
    @Test fun specialModesComposePreviewBeforeCamera2BecomesActive() {
        for (mode in listOf(
            CaptureMode.TIMELAPSE,
            CaptureMode.SLOW_MOTION,
            CaptureMode.CINEMATIC,
            CaptureMode.HORIZON_LOCK,
            CaptureMode.DUAL_RECORDING
        )) {
            assertTrue(
                mode.name,
                Camera2PreviewLifecycle.previewExpected(
                    mode = mode,
                    videoColorProfile = VideoColorProfile.OFF,
                    camera2Active = false,
                    dualActive = false,
                    starsMode = false
                )
            )
            assertTrue(
                mode.name,
                Camera2PreviewLifecycle.needsFreshPreview(mode, VideoColorProfile.OFF)
            )
        }
    }

    @Test fun logAndFlatComposePreviewBeforeCamera2BecomesActive() {
        for (profile in listOf(VideoColorProfile.LOG10, VideoColorProfile.FLAT8)) {
            assertTrue(
                Camera2PreviewLifecycle.previewExpected(
                    mode = CaptureMode.VIDEO,
                    videoColorProfile = profile,
                    camera2Active = false,
                    dualActive = false,
                    starsMode = false
                )
            )
        }
    }

    @Test fun ordinaryAndLiveModesDoNotForceCamera2Preview() {
        assertFalse(
            Camera2PreviewLifecycle.previewExpected(
                mode = CaptureMode.VIDEO,
                videoColorProfile = VideoColorProfile.OFF,
                camera2Active = false,
                dualActive = false,
                starsMode = false
            )
        )
        assertFalse(
            Camera2PreviewLifecycle.previewExpected(
                mode = CaptureMode.LIVE,
                videoColorProfile = VideoColorProfile.OFF,
                camera2Active = true,
                dualActive = false,
                starsMode = false
            )
        )
        assertFalse(
            Camera2PreviewLifecycle.needsFreshPreview(
                CaptureMode.PHOTO,
                VideoColorProfile.OFF
            )
        )
    }
}

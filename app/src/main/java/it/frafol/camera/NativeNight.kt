package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.extensions.ExtensionMode

/** How the Night mode is produced on the current camera. */
enum class NightSource(val labelKey: String) {
    /** CameraX Extensions NIGHT: the manufacturer's own multi-frame night pipeline (preview AND photo). */
    EXTENSION("Phone night mode"),
    /** Camera2 CONTROL_SCENE_MODE_NIGHT advertised by the HAL; our multi-frame stacking is added on top. */
    SCENE_MODE("Night scene + multi-frame"),
    /** Nothing exposed by the phone: our own multi-frame stacking + night tone mapping ([NightProcessor]). */
    SOFTWARE("Multi-frame");

    val label: String get() = tr(labelKey)
}

/**
 * Uses the phone's OWN night pipeline when it exposes one to third-party apps, in this order:
 *  1. CameraX Extensions, ExtensionMode.NIGHT (manufacturer library, the same one the stock camera uses);
 *  2. Camera2 scene mode NIGHT (CONTROL_SCENE_MODE_NIGHT), if the camera HAL advertises it;
 *  3. otherwise the app's own algorithm ([NightProcessor]: burst alignment + stacking + tone mapping),
 *     the same idea as the neural fallback of the portrait mode.
 */
object NativeNight {

    /** True while the Camera2 scene-mode path is the one chosen for the current bind. */
    @Volatile var sceneModeActive = false

    /** Selector with the manufacturer NIGHT extension enabled, or null if [base] does not support it.
     *  Requires [NativePortrait.ensureInit] to have run (it owns the shared ExtensionsManager). */
    fun extensionSelector(base: CameraSelector): CameraSelector? =
        NativePortrait.extensionSelectorFor(base, ExtensionMode.NIGHT)

    /** Does this camera advertise the Camera2 NIGHT scene mode? */
    @OptIn(ExperimentalCamera2Interop::class)
    fun sceneModeSupported(context: Context, info: CameraInfo?): Boolean {
        if (info == null) return false
        return try {
            val id = Camera2CameraInfo.from(info).cameraId
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val modes = cm.getCameraCharacteristics(id).get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)
                ?: return false
            modes.contains(CameraMetadata.CONTROL_SCENE_MODE_NIGHT)
        } catch (_: Throwable) {
            false
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applySceneMode(builder: Preview.Builder) {
        val ext = Camera2Interop.Extender(builder)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_NIGHT)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applySceneMode(builder: ImageCapture.Builder) {
        val ext = Camera2Interop.Extender(builder)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_USE_SCENE_MODE)
        ext.setCaptureRequestOption(CaptureRequest.CONTROL_SCENE_MODE, CameraMetadata.CONTROL_SCENE_MODE_NIGHT)
    }
}

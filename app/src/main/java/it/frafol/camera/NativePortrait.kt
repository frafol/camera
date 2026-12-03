package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Uses the phone's OWN portrait/bokeh pipeline when it exposes one to third-party apps, in this order:
 *  1. CameraX Extensions, ExtensionMode.BOKEH (manufacturer library: live preview AND photo are blurred natively);
 *  2. Camera2 extended scene mode BOKEH_CONTINUOUS (API 30+, if the camera HAL advertises it);
 * If neither exists the app falls back to its own neural bokeh ([BokehModels] / [PortraitBokehProcessor]).
 */
object NativePortrait {

    @Volatile private var manager: ExtensionsManager? = null
    @Volatile private var initDone = false

    /** True while the Camera2 scene-mode path is the one chosen for the current bind. */
    @Volatile var sceneModeActive = false

    suspend fun ensureInit(context: Context, provider: ProcessCameraProvider) {
        if (initDone) return
        manager = try {
            suspendCancellableCoroutine<ExtensionsManager?> { cont ->
                val future = ExtensionsManager.getInstanceAsync(context.applicationContext, provider)
                future.addListener({
                    cont.resume(try { future.get() } catch (_: Throwable) { null })
                }, ContextCompat.getMainExecutor(context))
            }
        } catch (_: Throwable) {
            null
        }
        initDone = true
    }

    /** Selector with the manufacturer BOKEH extension enabled, or null if [base] does not support it. */
    fun extensionSelector(base: CameraSelector): CameraSelector? = extensionSelectorFor(base, ExtensionMode.BOKEH)

    /** Selector with any CameraX extension [mode] (e.g. [ExtensionMode.NIGHT]) enabled, or null if unsupported. */
    fun extensionSelectorFor(base: CameraSelector, mode: Int): CameraSelector? {
        val m = manager ?: return null
        return try {
            if (m.isExtensionAvailable(base, mode)) {
                m.getExtensionEnabledCameraSelector(base, mode)
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Does this camera advertise the Camera2 continuous bokeh scene mode? */
    @OptIn(ExperimentalCamera2Interop::class)
    fun sceneModeSupported(context: Context, info: CameraInfo?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || info == null) return false
        return try {
            val id = Camera2CameraInfo.from(info).cameraId
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val caps = cm.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_AVAILABLE_EXTENDED_SCENE_MODE_CAPABILITIES) ?: return false
            caps.any { it.mode == CameraMetadata.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS }
        } catch (_: Throwable) {
            false
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applySceneMode(builder: Preview.Builder) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        Camera2Interop.Extender(builder).setCaptureRequestOption(
            CaptureRequest.CONTROL_EXTENDED_SCENE_MODE,
            CameraMetadata.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun applySceneMode(builder: ImageCapture.Builder) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        Camera2Interop.Extender(builder).setCaptureRequestOption(
            CaptureRequest.CONTROL_EXTENDED_SCENE_MODE,
            CameraMetadata.CONTROL_EXTENDED_SCENE_MODE_BOKEH_CONTINUOUS
        )
    }
}

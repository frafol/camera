package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Video configuration negotiated for a sensor. */
data class VideoConfig(
    val res: VideoRes,
    val recordSize: Size,
    val previewSize: Size,
    val fpsRange: Range<Int>,
    val fallbackFpsRange: Range<Int>? = null,
    val bitrate: Int,
    val zoomMin: Float,
    val zoomMax: Float
)

/**
 * Camera2 + MediaRecorder pipeline for high-smoothness video (60 FPS).
 * Includes a lock-free coalescing zoom queue to avoid HAL saturation and micro-stutters.
 */
class Camera2VideoEngine(private val context: Context) {
    private val tag = "Camera2VideoEngine"
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("Camera2VideoEngine").apply { start() }
    private val handler = Handler(thread.looper)

    private val busy: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) { busy.remove(cameraId) }
        override fun onCameraUnavailable(cameraId: String) {
            val front = try {
                manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            } catch (_: Exception) { false }
            if (!front) busy.add(cameraId)
        }
    }
    init { try { manager.registerAvailabilityCallback(availability, handler) } catch (_: Exception) {} }

    private suspend fun awaitIdle(timeoutMs: Long = 1500L): Boolean {
        val ok = withTimeoutOrNull(timeoutMs) { while (busy.isNotEmpty()) kotlinx.coroutines.delay(5); true } ?: false
        if (!ok) Log.w(tag, "awaitIdle: still busy $busy")
        return ok
    }

    private val gl = GlVideoPipeline()
    private var camSurface: Surface? = null
    @Volatile private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var cameraId: String? = null
    private var config: VideoConfig? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    @Volatile private var zoomRatio = 1f
    private var torchOn = false

    // Coalescing zoom queue: avoids queuing 120 setRepeatingRequest/s on the HAL
    private val latestPendingZoom = AtomicReference(1f)
    private val zoomApplyScheduled = AtomicBoolean(false)
    private var lastZoomDispatchNs = 0L

    // Current Pro parameters
    @Volatile var evCompensation: Float = 0f
    @Volatile var awbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO
    @Volatile var colorEffectMode: Int = CaptureRequest.CONTROL_EFFECT_MODE_OFF
    @Volatile var stabilizationSetting: StabilizationSetting = StabilizationSetting.AUTO
    /** Record 4:3 (portrait 3:4) instead of 16:9; the GL pipeline crops the frame to the surface. */
    @Volatile var videoAspect43: Boolean = false
    @Volatile var lockAe: Boolean = false

    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    private var outputUri: Uri? = null
    private var outputPfd: ParcelFileDescriptor? = null

    @Volatile var recording: Boolean = false
        private set
    @Volatile var onFatalError: ((String) -> Unit)? = null

    val currentConfig: VideoConfig? get() = config
    val isOpen: Boolean get() = device != null && session != null
    val isTransitioning: Boolean get() = gl.isTransitioning
    val isHoldCovered: Boolean get() = gl.holdCovered
    fun setDisplayMag(m: Float) = gl.setDisplayMag(m)
    fun setCameraMag(m: Float) = gl.setCameraMag(m)

    /** Video noise reduction (GL: edge-aware spatial + motion-adaptive temporal filter). */
    fun setDenoise(enabled: Boolean, strength: Float) = gl.setDenoise(enabled, strength)

    private fun targetHeights(preferred: VideoRes): List<VideoRes> = when (preferred) {
        VideoRes.UHD_4K -> listOf(VideoRes.UHD_4K, VideoRes.FHD_1080, VideoRes.HD_720)
        VideoRes.FHD_1080 -> listOf(VideoRes.FHD_1080, VideoRes.HD_720)
        VideoRes.HD_720 -> listOf(VideoRes.HD_720)
    }

    private fun heightOf(res: VideoRes) = when (res) {
        VideoRes.UHD_4K -> 2160
        VideoRes.FHD_1080 -> 1080
        VideoRes.HD_720 -> 720
    }

    private fun bitrateFor(res: VideoRes, fps: Int) = when (res) {
        VideoRes.UHD_4K -> if (fps >= 60) 70_000_000 else 45_000_000
        VideoRes.FHD_1080 -> if (fps >= 60) 24_000_000 else 16_000_000
        VideoRes.HD_720 -> if (fps >= 60) 14_000_000 else 9_000_000
    }

    fun negotiateAny(id: String, preferred: VideoRes, targetFps: Int = 60, allowFpsFallback: Boolean = false): VideoConfig? {
        val primary = negotiate(id, preferred, targetFps, true)
            ?: negotiate(id, preferred, targetFps, false).also {
                if (it != null) Log.w(tag, "negotiate($id): using permissive mode ${it.res} @ ${targetFps}fps")
            }
        if (primary != null || !allowFpsFallback || targetFps <= 30) return primary
        return negotiate(id, preferred, 30, true)
            ?: negotiate(id, preferred, 30, false)
    }

    fun negotiate(id: String, preferred: VideoRes, targetFps: Int = 60, strict: Boolean = true): VideoConfig? {
        return try {
            val c = manager.getCameraCharacteristics(id)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
            val hsRanges = try { map.highSpeedVideoFpsRanges ?: emptyArray() } catch (_: Exception) { emptyArray() }
            val directFpsRange = ranges.filter { it.upper == targetFps }.let { list ->
                list.firstOrNull { it.lower == targetFps } ?: list.maxByOrNull { it.lower }
            }
            val hsFpsRange = if (directFpsRange == null && targetFps >= 60) {
                hsRanges.filter { it.upper >= targetFps }.let { list ->
                    list.firstOrNull { it.lower == targetFps } ?: list.maxByOrNull { it.lower }
                }
            } else null
            val bestStandardRange = ranges.filter { it.upper <= 30 }.maxByOrNull { it.upper * 100 + it.lower }
                ?: ranges.maxByOrNull { it.upper }

            val maxFrameDurationNs = (1_000_000_000L / targetFps) + 500_000L
            val recSizes = map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            val stSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)?.toList().orEmpty()
            val zr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null

            for (res in targetHeights(preferred)) {
                val h = heightOf(res)
                val size = (recSizes.firstOrNull { it.height == h && it.width * 9 == it.height * 16 }
                    ?: stSizes.firstOrNull { it.height == h && it.width * 9 == it.height * 16 }) ?: continue
                val minDurSt = try {
                    map.getOutputMinFrameDuration(android.graphics.SurfaceTexture::class.java, size)
                } catch (_: Exception) { 0L }
                val supports60ByDuration = targetFps >= 60 && minDurSt in 1L..maxFrameDurationNs
                val resolvedFpsRange = directFpsRange
                    ?: hsFpsRange
                    ?: if (supports60ByDuration) Range(targetFps, targetFps) else null
                    ?: continue

                if (strict) {
                    if (minDurSt > maxFrameDurationNs) continue
                    if (!stSizes.contains(size)) continue
                }
                val preview = stSizes
                    .filter { it.width * 9 == it.height * 16 && it.height <= 1080 }
                    .maxByOrNull { it.height } ?: size
                val fallbackRange = if (directFpsRange == null && bestStandardRange != null && bestStandardRange != resolvedFpsRange) {
                    bestStandardRange
                } else null
                return VideoConfig(
                    res = res, recordSize = size, previewSize = preview, fpsRange = resolvedFpsRange,
                    fallbackFpsRange = fallbackRange,
                    bitrate = bitrateFor(res, targetFps),
                    zoomMin = zr?.lower ?: 1f, zoomMax = zr?.upper ?: 1f
                )
            }
            null
        } catch (e: Exception) {
            Log.w(tag, "negotiate($id) failed", e)
            null
        }
    }

    private suspend fun openDevice(id: String): CameraDevice? =
        withTimeoutOrNull(4000L) { openDeviceRaw(id) }

    private suspend fun openDeviceRaw(id: String): CameraDevice? = suspendCancellableCoroutine { cont ->
        try {
            @Suppress("MissingPermission")
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resume(null) else if (device === camera) fatal(tr("Camera disconnected"))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resume(null) else if (device === camera) fatal("Camera error ($error)")
                }
                override fun onClosed(camera: CameraDevice) {
                    if (device === camera) device = null
                }
            }, handler)
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun createSession(dev: CameraDevice, surfaces: List<Surface>): CameraCaptureSession? =
        withTimeoutOrNull(4000L) { createSessionRaw(dev, surfaces) }

    @Suppress("DEPRECATION")
    private suspend fun createSessionRaw(dev: CameraDevice, surfaces: List<Surface>): CameraCaptureSession? =
        suspendCancellableCoroutine { cont ->
            try {
                dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { if (cont.isActive) cont.resume(s) else s.close() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { if (cont.isActive) cont.resume(null) }
                }, handler)
            } catch (e: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    private fun fatal(msg: String) {
        Log.e(tag, msg)
        onFatalError?.invoke(msg)
    }

    private fun applyProOptionsToBuilder(b: CaptureRequest.Builder) {
        val id = cameraId ?: return
        try {
            val c = manager.getCameraCharacteristics(id)
            // EV Compensation
            val aeRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
            if (aeRange != null && aeStep > 0f) {
                val idx = (evCompensation / aeStep).roundToInt().coerceIn(aeRange.lower, aeRange.upper)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx)
            }
            // AWB
            val awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            if (awbModes?.contains(awbMode) == true) {
                b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
            }
            // Color Effect
            val effects = c.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)
            if (effects?.contains(colorEffectMode) == true) {
                b.set(CaptureRequest.CONTROL_EFFECT_MODE, colorEffectMode)
            }
            // Stabilization (OIS / EIS)
            val oisModes = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            val eisModes = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            when (stabilizationSetting) {
                StabilizationSetting.OFF -> {
                    if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true) {
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                    }
                    if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                }
                StabilizationSetting.OPTICAL -> {
                    if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                    if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                }
                StabilizationSetting.ELECTRONIC -> {
                    if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    }
                }
                StabilizationSetting.AUTO -> {
                    if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                }
            }
            b.set(CaptureRequest.CONTROL_AE_LOCK, lockAe && recording)
        } catch (_: Exception) {}
    }

    private fun buildRequest(dev: CameraDevice, surfaces: List<Surface>): CaptureRequest.Builder {
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        surfaces.forEach { b.addTarget(it) }
        config?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it.fpsRange) }
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        }
        if (torchOn) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        applyProOptionsToBuilder(b)
        return b
    }

    private fun currentSurfaces(): List<Surface> = listOfNotNull(camSurface)

    private fun sensorOrientationOf(id: String?): Int = try {
        id?.let { manager.getCameraCharacteristics(it).get(CameraCharacteristics.SENSOR_ORIENTATION) } ?: 90
    } catch (_: Exception) { 90 }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(
            session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long
        ) {
            gl.markNewStream()
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { gl.setSensorIso(it) }
        }
    }

    private suspend fun configureSession(): Boolean {
        val dev = device ?: return false
        val surfaces = currentSurfaces()
        if (surfaces.isEmpty()) return false
        val s = createSession(dev, surfaces) ?: return false
        session = s
        return try {
            val b = buildRequest(dev, surfaces)
            requestBuilder = b
            s.setRepeatingRequest(b.build(), captureCallback, handler)
            true
        } catch (e: IllegalArgumentException) {
            val fb = config?.fallbackFpsRange
            if (fb != null) {
                try {
                    val b = buildRequest(dev, surfaces)
                    b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fb)
                    requestBuilder = b
                    s.setRepeatingRequest(b.build(), captureCallback, handler)
                    true
                } catch (e2: Exception) {
                    Log.w(tag, "setRepeatingRequest fallback failed", e2)
                    false
                }
            } else {
                Log.w(tag, "setRepeatingRequest failed", e)
                false
            }
        } catch (e: Exception) {
            Log.w(tag, "setRepeatingRequest failed", e)
            false
        }
    }

    private suspend fun closeCamera() {
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        requestBuilder = null
        val dev = device
        if (dev != null) {
            try { dev.close() } catch (_: Exception) {}
            withTimeoutOrNull(1500L) { while (device != null) kotlinx.coroutines.delay(5) }
            device = null
            kotlinx.coroutines.delay(30)
        }
    }

    suspend fun open(id: String, cfg: VideoConfig, preview: Surface, startZoom: Float, torch: Boolean): Boolean {
        closeCamera()
        cameraId = id
        config = cfg
        previewSurface = preview
        zoomRatio = startZoom.coerceIn(cfg.zoomMin, cfg.zoomMax)
        latestPendingZoom.set(zoomRatio)
        torchOn = torch
        if (!gl.ensureStarted()) return false
        if (!preview.isValid) return false
        gl.setPreview(preview)
        gl.setSensorOrientation(sensorOrientationOf(id))
        camSurface = gl.cameraSurface(cfg.recordSize.width, cfg.recordSize.height) ?: return false
        var dev: CameraDevice? = null
        for (attempt in 1..5) {
            awaitIdle()
            dev = openDevice(id)
            if (dev != null) break
            kotlinx.coroutines.delay(250)
        }
        if (dev == null) return false
        device = dev
        val ok = configureSession()
        return ok.also { if (!it) closeCamera() }
    }

    suspend fun switchCamera(id: String, cfg: VideoConfig, startZoom: Float, magOld: Float, magNew: Float): Boolean {
        previewSurface ?: return false
        gl.setCameraMag(magNew)
        gl.beginSwitch(magOld, magNew)
        closeCamera()
        cameraId = id
        config = cfg
        zoomRatio = startZoom.coerceIn(cfg.zoomMin, cfg.zoomMax)
        latestPendingZoom.set(zoomRatio)
        gl.setSensorOrientation(sensorOrientationOf(id))
        camSurface = gl.cameraSurface(cfg.recordSize.width, cfg.recordSize.height)
        var dev: CameraDevice? = null
        for (attempt in 1..4) {
            awaitIdle()
            dev = openDevice(id)
            if (dev != null) break
            kotlinx.coroutines.delay(200)
        }
        if (dev == null) {
            gl.abortSwitch()
            fatal("Opening sensor $id failed")
            return false
        }
        device = dev
        val ok = configureSession()
        if (!ok) {
            gl.abortSwitch()
            fatal("Sensor $id session could not be configured")
        }
        return ok
    }

    private val zoomApplyRunnable = object : Runnable {
        override fun run() {
            zoomApplyScheduled.set(false)
            val b = requestBuilder ?: return
            val s = session ?: return
            val target = latestPendingZoom.get()
            zoomRatio = target
            lastZoomDispatchNs = SystemClock.elapsedRealtimeNanos()
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    b.set(CaptureRequest.CONTROL_ZOOM_RATIO, target)
                }
                s.setRepeatingRequest(b.build(), captureCallback, handler)
            } catch (_: Exception) {}
        }
    }

    /** Sets the zoom, coalescing requests at 60 Hz to avoid micro-stutters in the HAL. */
    fun setZoom(ratio: Float) {
        val cfg = config ?: return
        val clamped = ratio.coerceIn(cfg.zoomMin, cfg.zoomMax)
        latestPendingZoom.set(clamped)
        if (zoomApplyScheduled.compareAndSet(false, true)) {
            val elapsedMs = (SystemClock.elapsedRealtimeNanos() - lastZoomDispatchNs) / 1_000_000L
            val delayMs = (16L - elapsedMs).coerceAtLeast(0L)
            if (delayMs == 0L) handler.post(zoomApplyRunnable)
            else handler.postDelayed(zoomApplyRunnable, delayMs)
        }
    }

    fun refreshProParameters() {
        val b = requestBuilder ?: return
        val s = session ?: return
        handler.post {
            try {
                applyProOptionsToBuilder(b)
                s.setRepeatingRequest(b.build(), captureCallback, handler)
            } catch (_: Exception) {}
        }
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        val b = requestBuilder ?: return
        val s = session ?: return
        handler.post {
            try {
                b.set(CaptureRequest.FLASH_MODE, if (on) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                s.setRepeatingRequest(b.build(), captureCallback, handler)
            } catch (_: Exception) {}
        }
    }

    fun focusAt(nx: Float, ny: Float): Boolean {
        val id = cameraId ?: return false
        val b = requestBuilder ?: return false
        val s = session ?: return false
        return try {
            val c = manager.getCameraCharacteristics(id)
            if ((c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) <= 0f) return false
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return false
            val orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val (sx, sy) = when (orientation) {
                90 -> ny to (1f - nx)
                270 -> (1f - ny) to nx
                180 -> (1f - nx) to (1f - ny)
                else -> nx to ny
            }
            val z = zoomRatio.coerceAtLeast(1f)
            val cx = active.width() * (0.5f + (sx - 0.5f) / z)
            val cy = active.height() * (0.5f + (sy - 0.5f) / z)
            val half = (active.width() * 0.06f / z).toInt().coerceAtLeast(16)
            val rect = MeteringRectangle(
                (active.left + cx - half).toInt().coerceIn(active.left, active.right - 2 * half),
                (active.top + cy - half).toInt().coerceIn(active.top, active.bottom - 2 * half),
                half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX - 1
            )
            handler.post {
                try {
                    b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    s.capture(b.build(), null, handler)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    s.setRepeatingRequest(b.build(), captureCallback, handler)
                } catch (_: Exception) {}
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun startRecording(
        audio: Boolean,
        settings: CameraSettingsState? = null
    ): Boolean {
        val cfg = config ?: return false
        if (recording || !isOpen) return false
        try {
            val prefix = settings?.filePrefix?.videoPrefix ?: "CAMERA"
            val name = "${prefix}_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val pfd = context.contentResolver.openFileDescriptor(uri, "w") ?: return false
            outputUri = uri
            outputPfd = pfd

            val effectiveBitrate = settings?.videoBitrateMode?.bps?.takeIf { it > 0 } ?: cfg.bitrate
            val videoEncoder = settings?.videoCodec?.encoder ?: MediaRecorder.VideoEncoder.H264
            val audioSrc = settings?.audioSource?.source ?: MediaRecorder.AudioSource.CAMCORDER
            val aBitrate = settings?.audioBitrate ?: 192_000
            val aSampleRate = settings?.audioSampleRate ?: 48_000

            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            if (audio) r.setAudioSource(audioSrc)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(pfd.fileDescriptor)
            r.setVideoEncodingBitRate(effectiveBitrate)
            r.setVideoFrameRate(cfg.fpsRange.upper)
            val recW = cfg.recordSize.height
            val recH = if (videoAspect43) (recW * 4 / 3) / 2 * 2 else cfg.recordSize.width
            r.setVideoSize(recW, recH)
            r.setVideoEncoder(videoEncoder)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(aBitrate)
                r.setAudioSamplingRate(aSampleRate)
            }
            r.setOrientationHint(0)
            r.prepare()
            recorder = r
            recorderSurface = r.surface

            r.start()
            gl.setRecorder(r.surface, 0)
            recording = true
            if (settings?.lockAeDuringRec == true) {
                lockAe = true
                refreshProParameters()
            }
            return true
        } catch (e: Exception) {
            Log.e(tag, "startRecording failed", e)
            gl.setRecorder(null, 0)
            abortRecording()
            return false
        }
    }

    private fun abortRecording() {
        recording = false
        try { recorder?.reset() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        recorderSurface = null
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        outputUri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
        outputUri = null
    }

    suspend fun stopRecording(): Uri? {
        if (!recording && recorder == null) return null
        val r = recorder
        val uri = outputUri
        var ok = true
        recording = false
        lockAe = false
        refreshProParameters()
        gl.setRecorder(null, 0)
        try { r?.stop() } catch (e: Exception) { Log.w(tag, "MediaRecorder.stop", e); ok = false }
        try { r?.reset() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
        recorder = null
        recorderSurface = null
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        outputUri = null
        if (uri != null) {
            try {
                if (ok) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                        context.contentResolver.update(uri, v, null, null)
                    }
                } else {
                    context.contentResolver.delete(uri, null, null)
                }
            } catch (_: Exception) {}
        }
        return if (ok) uri else null
    }

    suspend fun closeAll() {
        if (recording || recorder != null) stopRecording()
        closeCamera()
        gl.setPreview(null)
        previewSurface = null
        cameraId = null
    }

    fun destroy() {
        try { manager.unregisterAvailabilityCallback(availability) } catch (_: Exception) {}
        gl.release()
        thread.quitSafely()
    }
}

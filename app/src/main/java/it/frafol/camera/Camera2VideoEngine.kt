package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import it.frafol.camera.AppLog as Log
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/** Map key for the single logical JPEG reader of an adaptive group. */
private const val ADAPTIVE_LOGICAL_JPEG_KEY = "__logical_jpeg__"

/** Video configuration negotiated for a sensor. */
data class VideoConfig(
    val res: VideoRes,
    val recordSize: Size,
    val previewSize: Size,
    val fpsRange: Range<Int>,
    val bitrate: Int,
    val zoomMin: Float,
    val zoomMax: Float,
    val highSpeed: Boolean = false,
    /** Requested cadence, separate from an advertised AE range that may be broader. */
    val targetFps: Int = fpsRange.upper,
    /**
     * False when 60 FPS is proven by stream/profile evidence but the HAL
     * advertises no AE range reaching it. In that case the AE key is omitted
     * entirely: sending an unadvertised [60,60], or the advertised [30,30],
     * can cap the very stream the evidence says can run at 60.
     */
    val aeFpsRangeAdvertised: Boolean = true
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

    @Volatile private var switchStartedAtMs = 0L
    @Volatile private var switchTargetId: String? = null
    /** Logical device currently open, when its outputs force a physical sensor. */
    @Volatile var logicalParentId: String? = null
        private set
    /** Physical sensor forced via OutputConfiguration on [logicalParentId]. */
    @Volatile var forcedPhysicalCameraId: String? = null
        private set
    /** Last session/open failure, for the experimental UW settings reason. */
    @Volatile var lastSessionFailureReason: String? = null
        private set
    /** Active physical ID reported by the HAL in capture results. */
    @Volatile var activePhysicalId: String? = null
        private set
    /** Transparent threshold measurement sample on active-ID change. */
    var onActivePhysicalSample: ((LensThresholdPolicy.Sample) -> Unit)? = null
    /** Every fresh logical-route capture result, for calibration dwell. */
    var onCaptureObservation: ((LensThresholdPolicy.Observation) -> Unit)? = null
    /** Cadence measured from sensor timestamps, every ~2 s window. */
    var onMeasuredFps: ((Float) -> Unit)? = null
    @Volatile private var fpsWindowStartNs = 0L
    @Volatile private var fpsWindowFrames = 0
    /** Experimental UW GL crop: stills crop by the same ratio as preview/video. */
    @Volatile var stillCropRatio = 1f
    @Volatile private var lastCaptureZoomRatio = 0f
    private val negotiateCache = java.util.concurrent.ConcurrentHashMap<String, VideoConfig>()
    private val negotiateMisses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val busy: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Last StateCallback timestamps, for diagnostic close/open proof. */
    private val deviceOpenedAtMs =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val deviceClosedAtMs =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    @Volatile private var lastAdaptivePartnerDiagnosticSummary: String? = null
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

    /** Wait only for the device we are about to open, not every rear camera. */
    private suspend fun awaitIdleFor(id: String, timeoutMs: Long): Boolean {
        val ok = withTimeoutOrNull(timeoutMs) {
            while (id in busy) kotlinx.coroutines.delay(5)
            true
        } ?: false
        if (!ok) Log.w(tag, "awaitIdleFor($id): still busy $busy")
        return ok
    }

    private var gl = GlVideoPipeline()

    // User/session state set on the GL pipeline. prepareVideoColorProfile,
    // prepareLiveStream and resetLiveStream replace the pipeline object
    // (8-bit <-> 10-bit, shared WebRTC context); without retaining this
    // state here, Cinematic set on the old pipeline silently stayed off
    // after LOG -> Cinematic, and the same applied to every other setter.
    @Volatile private var glDisplayMag = 1f
    @Volatile private var glCameraMag = 1f
    @Volatile private var glNativeZoom = false
    @Volatile private var glSoftwareZoom = 1f
    @Volatile private var glDenoiseEnabled = false
    @Volatile private var glDenoiseStrength = 1f
    @Volatile private var glHorizonEnabled = false
    @Volatile private var glHorizonMaxRollDeg = HorizonMath.MAX_ROLL_DEG
    @Volatile private var glHorizonRollDeg = 0f
    @Volatile private var glCinematicEnabled = false
    @Volatile private var glCinematicIntensity = 0.45f
    @Volatile private var glCinematicPreviewEffect = true
    @Volatile private var glCinematicQuality = CinematicMath.Quality.FULL
    @Volatile private var glCinematicFrameSink: ((CinematicFrame) -> Boolean)? = null
    @Volatile private var glCinematicStatsSink: ((Long) -> Unit)? = null
    @Volatile private var glCinematicUploadSink: ((Float) -> Unit)? = null
    @Volatile private var glCinematicComposeSink: ((Float) -> Unit)? = null
    @Volatile private var glCinematicReadySink: (() -> Boolean)? = null
    @Volatile private var glCinematicDebugView = 0
    @Volatile private var glCinematicDebugEnabled = false
    @Volatile private var glStreamLookMatrix: FloatArray? = null
    @Volatile private var glStreamLookVignette = 0f
    @Volatile private var glStreamLookGrain = 0f
    @Volatile private var glHyperlapseStabilization = false

    /** Reapply every retained GL setter to a freshly created pipeline. */
    private fun applyRetainedGlState() {
        gl.setDisplayRotation(displayRotationDegrees)
        gl.setDisplayMag(glDisplayMag)
        gl.setCameraMag(glCameraMag)
        gl.nativeZoom = glNativeZoom
        gl.setSoftwareZoom(glSoftwareZoom)
        gl.setDenoise(glDenoiseEnabled, glDenoiseStrength)
        gl.setHorizonLock(glHorizonEnabled, glHorizonMaxRollDeg)
        gl.setHorizonRoll(glHorizonRollDeg)
        gl.setCinematic(
            glCinematicEnabled, glCinematicIntensity,
            glCinematicPreviewEffect
        )
        gl.setCinematicQuality(glCinematicQuality)
        gl.cinematicFrameSink = glCinematicFrameSink
        gl.cinematicStatsSink = glCinematicStatsSink
        gl.cinematicUploadSink = glCinematicUploadSink
        gl.cinematicComposeSink = glCinematicComposeSink
        gl.cinematicAnalysisReadySink = glCinematicReadySink
        gl.setCinematicDebugView(glCinematicDebugView)
        gl.setCinematicDebugEnabled(glCinematicDebugEnabled)
        gl.setStreamLook(glStreamLookMatrix, glStreamLookVignette, glStreamLookGrain)
        gl.setHyperlapseStabilization(glHyperlapseStabilization)
        gl.setVideoColorProfile(videoColorProfile, logPreviewLut)
    }
    private var camSurface: Surface? = null
    @Volatile private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var highSpeedSession: CameraConstrainedHighSpeedCaptureSession? = null
    private var previewSurface: Surface? = null
    private var cameraId: String? = null
    private var config: VideoConfig? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    // In Photo mode the same direct Camera2 session also owns a JPEG ImageReader.
    // This lets still capture use the exact sensor ID that the Video engine opens.
    @Volatile private var stillCaptureEnabled: Boolean = false
    private var stillReader: ImageReader? = null
    private var stillSize: Size? = null
    @Volatile private var latestAeState: Int? = null
    @Volatile private var aeResultSeq = 0L
    // Tap-to-focus restore: regions saved before the first tap, restored
    // (with AF cancel) 3 s after the last tap.
    private var focusRestoreRunnable: Runnable? = null
    private var savedAfRegions: Array<MeteringRectangle>? = null
    private var savedAeRegions: Array<MeteringRectangle>? = null
    private var stillAspectRatio: Float = 4f / 3f
    @Volatile private var displayRotationDegrees: Int = 0

    // Still-photo quality, set from the settings and the device profile (Camera2 stills only)
    @Volatile var stillNoiseMode: Int? = null
    @Volatile var stillEdgeMode: Int? = null
    @Volatile var stillShadingHq: Boolean = true
    /** Photo-mode viewfinder uses the video (RECORD) template: the phone applies its tuned video color/sharpness pipeline. */
    @Volatile var photoPreviewVideoStyle: Boolean = true
    @Volatile var stillDistortionHq: Boolean = true
    /** Per physical camera ID tuning from the device profile. */
    @Volatile var lensStill: Map<String, StillLensTuning> = emptyMap()
    val activeCameraId: String? get() = cameraId
    @Volatile private var zoomRatio = 1f
    private var torchOn = false
    @Volatile private var latestSensorIso = 100
    @Volatile private var latestSensorExposureNs = 33_333_333L
    val recentSensorIso: Int get() = latestSensorIso
    val recentExposureSeconds: Double get() = latestSensorExposureNs / 1_000_000_000.0

    fun setDisplayRotationDegrees(degrees: Int) {
        displayRotationDegrees = ((degrees % 360) + 360) % 360
        gl.setDisplayRotation(displayRotationDegrees)
    }

    // Coalescing zoom queue: avoids queuing 120 setRepeatingRequest/s on the HAL
    private val latestPendingZoom = AtomicReference(1f)
    private val zoomApplyScheduled = AtomicBoolean(false)
    private val destroyed = AtomicBoolean(false)
    private var lastZoomDispatchNs = 0L

    // Current Pro parameters
    @Volatile var evCompensation: Float = 0f
    @Volatile var awbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO
    @Volatile var colorEffectMode: Int = CaptureRequest.CONTROL_EFFECT_MODE_OFF
    @Volatile var stabilizationSetting: StabilizationSetting = StabilizationSetting.AUTO
    @Volatile var manualExposureEnabled: Boolean = false
    @Volatile var manualIso: Int = 200
    @Volatile var manualExposureTimeNs: Long = 10_000_000L
    @Volatile var manualFocusEnabled: Boolean = false
    @Volatile var manualFocusRatio: Float = 0.3f
    /** Record 4:3 (portrait 3:4) instead of 16:9; the GL pipeline crops the frame to the surface. */
    @Volatile var videoAspect43: Boolean = false
    /** Selected recording codec: 60 evidence must match this exact codec. */
    @Volatile var preferredVideoMime: String = "video/avc"
    @Volatile var lockAe: Boolean = false

    // Video colour profile (Settings > Video, normal Video mode only).
    @Volatile var videoColorProfile: VideoColorProfile = VideoColorProfile.OFF
        private set
    @Volatile var logPreviewLut: Boolean = true
        private set
    @Volatile var logLockExposureIsoWb: Boolean = true
    private var logRecorder: LogVideoRecorder? = null
    @Volatile private var frozenIso: Int? = null
    @Volatile private var frozenExposureNs: Long? = null
    val glTenBit: Boolean get() = gl.tenBit
    fun dataSpaceIsHlg(): Boolean = gl.dataSpaceIsHlg()
    val lastDataSpace: Int get() = gl.lastDataSpace

    // Timelapse stability: after AE/AWB/AF convergence, lock AE+AWB and fix
    // focus so a constant scene does not flicker between sampled frames.
    // Adaptive exposure keeps AE running (sunsets) but still locks AWB/focus.
    @Volatile private var timelapseActive = false
    @Volatile private var timelapseAdaptiveExposure = false
    // Hyperlapse: gyro shader stabilization when timestamps align, otherwise
    // the phone OIS/EIS only (honest fallback, declared in the UI).
    @Volatile private var hyperlapseActive = false
    @Volatile private var hyperlapseGyroStabilization = false
    @Volatile private var timelapseLocked = false
    @Volatile private var timelapseFocusDistance: Float? = null
    private var timelapseStableFrames = 0
    private var timelapseStartSensorNs = 0L
    @Volatile var onTimelapseLocked: (() -> Unit)? = null

    // Slow motion: native high-speed session feeding the encoder surface
    // directly (no GL), or interpolated fallback through the GL recorder.
    @Volatile private var slowMotionActive = false
    @Volatile private var slowMotionNative = false
    @Volatile private var slowMotionEncoderSurface: Surface? = null
    @Volatile private var slowMotionFps = 120
    // Config active before a native slow-motion session replaced it; restored
    // on stop and on any failed start, so configureSession never restarts
    // the normal pipeline at 120/240 fps.
    private var configBeforeSlowMotion: VideoConfig? = null
    val slowMotionTimestampsNs = java.util.Collections.synchronizedList(mutableListOf<Long>())
    @Volatile var onSlowMotionLowLight: (() -> Unit)? = null
    private var slowMotionLowLightWarned = false

    /**
     * Always-on Motion Photo encoder surface for Camera2 still sessions.
     * The GL pipeline renders every preview frame upright into it (the
     * same recorder output video recording uses, idle in Photo mode),
     * so no extra HAL stream is needed and the appended MP4 needs no
     * orientation hint. Pass null to detach. Video recording, timelapse
     * and slow motion reuse the same GL output and must only start
     * after this is detached (mode switch closes the photo session).
     */
    fun setMotionPhotoSurface(surface: Surface?) {
        gl.setRecorder(surface, 0)
    }

    fun setTimelapseEncoder(surface: Surface?, gate: ((Long) -> Long?)?) {
        gl.setTimelapseGate(gate)
        gl.setRecorder(surface, 0)
    }

    /**
     * Native slow-motion format for [id] at [rate]: only a fixed [fps, fps]
     * high-speed range on a CONSTRAINED_HIGH_SPEED_VIDEO camera, preview and
     * encoder at the same size. Null means interpolation fallback.
     */
    fun negotiateSlowMotion(id: String, rate: SlowMotionRate): VideoConfig? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
        return try {
            val c = manager.getCameraCharacteristics(id)
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: return null
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO !in caps) {
                return null
            }
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val sizes = (map.highSpeedVideoSizes ?: emptyArray())
                .filter { size ->
                    map.getHighSpeedVideoFpsRangesFor(size).any {
                        it.lower == rate.fps && it.upper == rate.fps
                    }
                }
                .sortedByDescending { it.width.toLong() * it.height }
            val size = sizes.firstOrNull { it.height <= 1080 } ?: sizes.firstOrNull() ?: return null
            val zr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            VideoConfig(
                res = VideoRes.FHD_1080,
                recordSize = size,
                previewSize = size,
                fpsRange = android.util.Range(rate.fps, rate.fps),
                bitrate = bitrateFor(VideoRes.FHD_1080, rate.fps),
                zoomMin = zr?.lower ?: 1f,
                zoomMax = zr?.upper
                    ?: (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
                        .coerceAtLeast(1f),
                highSpeed = true
            )
        } catch (e: Exception) {
            Log.w(tag, "negotiateSlowMotion($id) failed", e)
            null
        }
    }

    /**
     * Start native slow motion: constrained high-speed session whose only
     * target is the encoder surface (camera -> encoder, no GL, no frame
     * loss through a render pass). Preview holds its last frame meanwhile.
     */
    suspend fun startSlowMotionNative(surface: Surface, cfg: VideoConfig): Boolean {
        val dev = device ?: return false
        slowMotionEncoderSurface = surface
        slowMotionFps = cfg.fpsRange.upper
        slowMotionNative = true
        slowMotionActive = true
        slowMotionLowLightWarned = false
        slowMotionTimestampsNs.clear()
        val previousConfig = config
        configBeforeSlowMotion = previousConfig
        config = cfg
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        highSpeedSession = null
        val s = createSession(dev, listOf(surface), highSpeed = true)
        if (s == null) {
            config = previousConfig
            configBeforeSlowMotion = null
            slowMotionActive = false
            slowMotionNative = false
            slowMotionEncoderSurface = null
            configureSession()
            return false
        }
        session = s
        highSpeedSession = s as? CameraConstrainedHighSpeedCaptureSession
        return try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            b.addTarget(surface)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, cfg.fpsRange)
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            applyZoomToBuilder(b, zoomRatio.coerceIn(cfg.zoomMin, cfg.zoomMax))
            requestBuilder = b
            submitRepeatingRequest(b.build())
            true
        } catch (e: Exception) {
            // Session was created but the request failed: restore the
            // previous config and rebuild the normal session, exactly like
            // the session-creation failure above.
            Log.w(tag, "startSlowMotionNative failed", e)
            try { session?.stopRepeating() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            session = null
            highSpeedSession = null
            config = configBeforeSlowMotion
            configBeforeSlowMotion = null
            slowMotionActive = false
            slowMotionNative = false
            slowMotionEncoderSurface = null
            configureSession()
            false
        }
    }

    /** Interpolated fallback: GL recorder at 60/30 fps, original saved first. */
    fun startSlowMotionFallback(surface: Surface, captureFps: Int) {
        slowMotionFps = captureFps
        slowMotionNative = false
        slowMotionActive = true
        slowMotionLowLightWarned = false
        slowMotionTimestampsNs.clear()
        gl.setRecorder(surface, 0)
    }

    suspend fun stopSlowMotion() {
        val wasNative = slowMotionNative
        slowMotionActive = false
        slowMotionNative = false
        slowMotionEncoderSurface = null
        gl.setRecorder(null, 0)
        if (wasNative) {
            try { session?.stopRepeating() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            session = null
            highSpeedSession = null
            config = configBeforeSlowMotion
            configBeforeSlowMotion = null
            configureSession()
        }
    }

    /**
     * SENSOR_INFO_TIMESTAMP_SOURCE of the active camera, or null when no
     * camera is open. Hyperlapse gyro stabilization needs REALTIME so gyro
     * timestamps and SENSOR_TIMESTAMP share the elapsed-realtime base.
     */
    /**
     * Muxer orientation hint for sensor-oriented frames from the active
     * camera: sensor orientation relative to the current display rotation,
     * mirrored for the front camera (same formula as still capture).
     */
    fun orientationHintDegrees(front: Boolean): Int {
        val sensor = sensorOrientationOf(cameraId)
        val degrees = if (front) {
            (sensor + displayRotationDegrees) % 360
        } else {
            (sensor - displayRotationDegrees + 360) % 360
        }
        return degrees
    }

    fun sensorTimestampSource(): Int? {
        val id = cameraId ?: return null
        return try {
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        } catch (_: Exception) {
            null
        }
    }

    fun setHyperlapseCorrection(correction: HyperlapseCorrection) =
        gl.setHyperlapseCorrection(correction)

    fun beginTimelapse(
        adaptiveExposure: Boolean,
        hyperlapse: Boolean = false,
        gyroStabilization: Boolean = false
    ) {
        timelapseAdaptiveExposure = adaptiveExposure
        hyperlapseActive = hyperlapse
        hyperlapseGyroStabilization = hyperlapse && gyroStabilization
        glHyperlapseStabilization = hyperlapseGyroStabilization
        gl.setHyperlapseStabilization(hyperlapseGyroStabilization)
        timelapseLocked = false
        timelapseFocusDistance = null
        timelapseStableFrames = 0
        timelapseStartSensorNs = 0L
        timelapseActive = true
        refreshProParameters()
    }

    fun endTimelapse() {
        hyperlapseActive = false
        hyperlapseGyroStabilization = false
        glHyperlapseStabilization = false
        gl.setHyperlapseStabilization(false)
        timelapseActive = false
        timelapseLocked = false
        timelapseFocusDistance = null
        timelapseStableFrames = 0
        timelapseStartSensorNs = 0L
        // Recorder first: with the gate gone but the recorder still attached,
        // a frame would enter the encoder stamped with System.nanoTime().
        gl.setRecorder(null, 0)
        gl.setTimelapseGate(null)
        refreshProParameters()
    }

    private var recorder: MediaRecorder? = null
    private var recorderSurface: Surface? = null
    @Volatile private var outputUri: Uri? = null
    @Volatile private var outputPfd: ParcelFileDescriptor? = null

    @Volatile var recording: Boolean = false
        private set
    @Volatile var onFatalError: ((String) -> Unit)? = null
    /** Storage ran out or the recorder reported an error; UI must stop and warn. */
    @Volatile var onRecordingStoppedByLimit: ((String) -> Unit)? = null
    /** Non-fatal recording notice (segment switch, unfinalized file kept). */
    @Volatile var onRecordingWarning: ((String) -> Unit)? = null
    @Volatile private var recorderLimitReached: Boolean = false
    // Seamless segment fallback (setNextOutputFile, API 26+; minSdk 28)
    // for devices/filesystems that cap one file below the dynamic limit.
    // Serializes segment switches (recorder info listener thread)
    // against stopRecording()'s final segment capture, so a switch
    // landing during stop cannot orphan the new segment pending.
    private val segmentLock = Any()
    @Volatile private var nextOutputUri: Uri? = null
    @Volatile private var nextOutputPfd: ParcelFileDescriptor? = null
    @Volatile private var outputBaseName: String = "CAMERA"
    @Volatile private var segmentIndex: Int = 1
    // Limit handed to MediaRecorder before prepare(). It cannot be
    // changed while recording (setMaxFileSize is only supported before
    // prepare(); a late call has no reliable effect on the current
    // file), so later segments keep it and free space is rechecked
    // periodically instead; see storageCheckRunnable.
    @Volatile private var recorderMaxFileSizeBytes: Long = 0L
    @Volatile private var storageStopRequested: Boolean = false

    /**
     * Periodic free-space guard while recording. The recorder limit is
     * fixed at prepare() time, so a segment switch cannot re-aim it at
     * the space free then; without this check a later segment could
     * record through the safety margin and fill the disk. Stops through
     * the normal limit path, once, inside the margin.
     */
    private val storageCheckRunnable = object : Runnable {
        override fun run() {
            if (!recording) return
            if (!storageStopRequested &&
                VideoRecordingPolicy.shouldStopForStorage(RecordingStorage.freeBytes())
            ) {
                storageStopRequested = true
                recorderLimitReached = true
                onRecordingStoppedByLimit?.invoke("storage ran out")
                return
            }
            handler.postDelayed(this, 2_000L)
        }
    }

    private fun startStorageCheck() {
        storageStopRequested = false
        handler.removeCallbacks(storageCheckRunnable)
        handler.postDelayed(storageCheckRunnable, 2_000L)
    }

    private fun stopStorageCheck() {
        handler.removeCallbacks(storageCheckRunnable)
    }

    val currentConfig: VideoConfig? get() = config
    val isOpen: Boolean get() = device != null && session != null
    val isTransitioning: Boolean get() = gl.isTransitioning
    val isHoldCovered: Boolean get() = gl.holdCovered
    fun setDisplayMag(m: Float) { glDisplayMag = m; gl.setDisplayMag(m) }
    fun setCameraMag(m: Float) { glCameraMag = m; gl.setCameraMag(m) }
    fun setNativeZoom(native: Boolean) { glNativeZoom = native; gl.nativeZoom = native }

    /** Extra digital zoom (>= 1) for lenses whose hardware zoom cannot reach the next lens. */
    fun setSoftwareZoom(z: Float) { glSoftwareZoom = z; gl.setSoftwareZoom(z) }
    val softwareZoom: Float get() = gl.softwareZoom

    /** Video noise reduction (GL: edge-aware spatial + motion-adaptive temporal filter). */
    fun setDenoise(enabled: Boolean, strength: Float) {
        glDenoiseEnabled = enabled
        glDenoiseStrength = strength
        gl.setDenoise(enabled, strength)
    }

    /**
     * Select the Video colour profile before negotiate/open. LOG10 needs a
     * GLES3 RGB10_A2 pipeline, so switching into/out of it recreates the GL
     * pipeline while no camera is open; Flat/off stay on the 8-bit pipeline.
     */
    suspend fun prepareVideoColorProfile(
        profile: VideoColorProfile,
        previewLut: Boolean,
        lockExposureIsoWb: Boolean
    ) {
        val needsTenBit = profile == VideoColorProfile.LOG10
        if (gl.tenBit != needsTenBit) {
            closeCamera()
            gl.release()
            gl = GlVideoPipeline(tenBit = needsTenBit)
        }
        videoColorProfile = profile
        logPreviewLut = previewLut
        logLockExposureIsoWb = lockExposureIsoWb
        // Retained Cinematic/denoise state is reapplied, not erased: the
        // profile gate in the pipeline already suppresses both while
        // LOG/Flat is active, and leaving LOG must restore them.
        applyRetainedGlState()
    }

    /** Preview LUT toggle only: the recorded LOG file never changes. */
    fun setLogPreviewLut(enabled: Boolean) {
        logPreviewLut = enabled
        gl.setVideoColorProfile(videoColorProfile, enabled)
    }

    /** Horizon Lock mode: level the GL frame (preview and recording alike). */
    fun setHorizonLock(enabled: Boolean, maxRollDeg: Float) {
        glHorizonEnabled = enabled
        glHorizonMaxRollDeg = maxRollDeg
        gl.setHorizonLock(enabled, maxRollDeg)
    }

    fun setHorizonRoll(rollDeg: Float) {
        glHorizonRollDeg = rollDeg
        gl.setHorizonRoll(rollDeg)
    }
    /** Cinematic mode: async person mask + output-space GL blur. */
    fun setCinematic(
        enabled: Boolean,
        intensity: Float,
        previewEffectEnabled: Boolean = true
    ) {
        glCinematicEnabled = enabled
        glCinematicIntensity = intensity
        glCinematicPreviewEffect = previewEffectEnabled
        gl.setCinematic(enabled, intensity, previewEffectEnabled)
    }
    fun setCinematicQuality(quality: CinematicMath.Quality) {
        glCinematicQuality = quality
        gl.setCinematicQuality(quality)
    }
    fun uploadCinematicMask(update: CinematicMaskUpdate) =
        gl.uploadCinematicMask(update)
    fun setCinematicDebugView(view: Int) {
        glCinematicDebugView = view
        gl.setCinematicDebugView(view)
    }
    fun setCinematicDebugEnabled(enabled: Boolean) {
        glCinematicDebugEnabled = enabled
        gl.setCinematicDebugEnabled(enabled)
    }
    fun setCinematicSinks(
        frameSink: ((CinematicFrame) -> Boolean)?,
        statsSink: ((Long) -> Unit)?,
        uploadSink: ((Float) -> Unit)? = null,
        analysisReadySink: (() -> Boolean)? = null,
        composeSink: ((Float) -> Unit)? = null
    ) {
        glCinematicFrameSink = frameSink
        glCinematicStatsSink = statsSink
        glCinematicUploadSink = uploadSink
        glCinematicReadySink = analysisReadySink
        glCinematicComposeSink = composeSink
        gl.cinematicFrameSink = frameSink
        gl.cinematicStatsSink = statsSink
        gl.cinematicUploadSink = uploadSink
        gl.cinematicAnalysisReadySink = analysisReadySink
        gl.cinematicComposeSink = composeSink
    }
    fun setLiveLook(matrix: FloatArray?, vignette: Float, grain: Float) {
        glStreamLookMatrix = matrix?.copyOf()
        glStreamLookVignette = vignette
        glStreamLookGrain = grain
        gl.setStreamLook(matrix, vignette, grain)
    }

    suspend fun prepareLiveStream(
        sharedContext: org.webrtc.EglBase.Context,
        frameSink: ((org.webrtc.VideoFrame) -> Unit)?
    ) {
        closeCamera()
        gl.release()
        gl = GlVideoPipeline(sharedContext)
        applyRetainedGlState()
        gl.setStreamFrameSink(frameSink)
    }

    fun setLiveFrameSink(frameSink: ((org.webrtc.VideoFrame) -> Unit)?) {
        gl.setStreamFrameSink(frameSink)
    }

    /** Upright dimensions of the frame the LIVE pipeline currently produces. */
    fun liveOutputDimensions(): Pair<Int, Int> = gl.liveOutputDimensions()

    /** H.264 encoder surface for the USB (ADB) LIVE transport; null detaches it. */
    fun setLiveEncoderSurface(surface: Surface?) {
        gl.setLiveEncoderSurface(surface)
    }

    suspend fun resetLiveStream() {
        closeCamera()
        gl.release()
        gl = GlVideoPipeline()
        applyRetainedGlState()
    }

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

    private fun bitrateFor(res: VideoRes, fps: Int) =
        VideoTuning.defaultBitrateBps(heightOf(res), fps)

    fun negotiateAny(
        id: String,
        preferred: VideoRes,
        targetFps: Int = 60,
        allowFpsFallback: Boolean = false,
        preferFpsOverResolution: Boolean = false,
        logicalParentId: String? = null,
        exactResolution: Boolean = false
    ): VideoConfig? {
        val strict = negotiate(id, preferred, targetFps, true, logicalParentId)
        if (exactResolution && strict?.res != preferred) {
            // Exact format or nothing: a lower resolution sustaining the
            // rate is a different format than the user selected.
            if (!allowFpsFallback) return null
            return negotiate(id, preferred, 30, true, logicalParentId)
                ?.takeIf { it.res == preferred }
        }
        if (strict != null && (targetFps <= 30 || strict.res == preferred)) return strict
        if (targetFps > 30) {
            // Slow motion cares about frame rate more than resolution:
            // a working 60 fps session at a lower resolution beats
            // dropping to 30 fps at the preferred resolution (and beats
            // failing outright when fps fallback was not allowed).
            if (strict != null && preferFpsOverResolution) return strict
            if (!allowFpsFallback) return strict
            return negotiate(id, preferred, 30, true, logicalParentId)
                ?: negotiate(id, preferred, 30, false, logicalParentId).also {
                    if (it != null) Log.w(tag, "negotiate($id): falling back to ${it.res} @ 30fps")
                }
        }
        return negotiate(id, preferred, targetFps, false, logicalParentId).also {
            if (it != null) Log.w(tag, "negotiate($id): using permissive mode ${it.res} @ ${targetFps}fps")
        }
    }

    fun supportsFrameRate(
        id: String,
        preferred: VideoRes,
        targetFps: Int,
        logicalParentId: String? = null
    ): Boolean =
        negotiate(id, preferred, targetFps, strict = true, logicalParentId = logicalParentId)
            ?.res == preferred

    /**
     * Sizes exposed by BOTH the logical device and the forced physical
     * child. The logical stream map is a union across children: picking a
     * main-sensor size for a physical ultra-wide output is exactly how a
     * session passes isSessionConfigurationSupported on some HALs and then
     * deterministically fails onConfigureFailed.
     */
    private fun intersectSizes(
        logical: List<Size>?,
        physical: List<Size>?
    ): List<Size> {
        if (logical.isNullOrEmpty()) return emptyList()
        if (physical.isNullOrEmpty()) return logical
        val physicalSet = physical.map { it.width to it.height }.toSet()
        return logical.filter { (it.width to it.height) in physicalSet }
    }

    private fun <T> streamSizesByClass(
        id: String?,
        klass: Class<T>
    ): List<Size> {
        if (id == null) return emptyList()
        return try {
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(klass)?.toList().orEmpty()
        } catch (_: Exception) { emptyList() }
    }

    private fun streamSizesByFormat(
        id: String?,
        format: Int
    ): List<Size> {
        if (id == null) return emptyList()
        return try {
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(format)?.toList().orEmpty()
        } catch (_: Exception) { emptyList() }
    }

    /**
     * Negotiate only the streams needed by a still-photo session: a SurfaceTexture preview
     * plus a JPEG ImageReader. Do not require MediaRecorder output sizes or 60 FPS support;
     * auxiliary cameras commonly expose still JPEGs while advertising fewer video modes.
     */
    fun negotiateForPhoto(
        id: String,
        preferredAspectRatio: Float = 16f / 9f,
        performanceMode: Boolean = false,
        logicalParentId: String? = null
    ): VideoConfig? {
        return try {
            // Forced-physical-inside-logical: stream sizes come from the
            // logical device that owns the session, not the physical child.
            val characteristics = manager.getCameraCharacteristics(logicalParentId ?: id)
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val logicalPreview = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                ?.toList().orEmpty()
            val previewSizes = if (logicalParentId != null) {
                intersectSizes(
                    logicalPreview,
                    streamSizesByClass(id, android.graphics.SurfaceTexture::class.java)
                )
            } else logicalPreview
            val jpegSizes = if (logicalParentId != null) {
                intersectSizes(
                    map.getOutputSizes(ImageFormat.JPEG)?.toList(),
                    streamSizesByFormat(id, ImageFormat.JPEG)
                )
            } else map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            if (previewSizes.isEmpty() || jpegSizes.isEmpty()) {
                Log.w(
                    tag,
                    "negotiateForPhoto UW intersection empty logical=$logicalParentId " +
                        "physical=$id preview=${previewSizes.size} jpeg=${jpegSizes.size}"
                )
                return null
            }

            // Keep the live stream in the selected photo aspect. A 16:9 stream in a 4:3
            // viewfinder loses a large part of the sensor image and looks visibly softer.
            // Cap the preview to a stable 1080-class stream so it can share a session with JPEG.
            val wantedAspect = preferredAspectRatio.coerceIn(1f, 2.2f)
            val safeSizes = if (performanceMode) {
                previewSizes.filter { it.width <= 1280 && it.height <= 960 }
            } else {
                previewSizes.filter { it.width <= 1920 && it.height <= 1440 }
            }
            fun Size.matchesAspect(): Boolean =
                kotlin.math.abs(width.toFloat() / height.toFloat() - wantedAspect) <= 0.025f
            val matchingAspect = previewSizes.filter { it.matchesAspect() }
            val chosen = safeSizes.filter { it.matchesAspect() }
                .maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: matchingAspect.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: safeSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: previewSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: return null

            val fpsRanges = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList().orEmpty()
            // Prefer a fixed 30 FPS repeating preview. A broad [15, 30] range lets the HAL
            // slow the viewfinder down in low light even though the still JPEG is independent.
            val fpsRange = fpsRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: fpsRanges.filter { it.lower >= 30 && it.upper >= 30 }.minByOrNull { it.lower }
                ?: fpsRanges.filter { it.contains(30) }.maxByOrNull { it.lower }
                ?: return null
            val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            val maxZoom = if (zoom == null)
                characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            else zoom.upper
            VideoConfig(
                res = VideoRes.FHD_1080,
                recordSize = chosen,
                previewSize = chosen,
                fpsRange = fpsRange,
                bitrate = bitrateFor(VideoRes.FHD_1080, fpsRange.upper),
                zoomMin = zoom?.lower ?: 1f,
                zoomMax = maxZoom.coerceAtLeast(1f)
            )
        } catch (e: Exception) {
            Log.w(tag, "negotiateForPhoto($id) failed", e)
            null
        }
    }

    /**
     * Exact format negotiation for one lens on one path. [logicalParentId]
     * selects the forced-physical-inside-logical path: stream sizes and
     * durations then come from the logical device that owns the session,
     * while profile evidence stays per physical lens. Positive and
     * negative results are cached per exact path/lens/resolution/fps, so a
     * miss on one path never poisons another.
     */
    fun negotiate(
        id: String,
        preferred: VideoRes,
        targetFps: Int = 60,
        strict: Boolean = true,
        logicalParentId: String? = null
    ): VideoConfig? {
        val path = if (logicalParentId != null) "logical:$logicalParentId>physical:$id" else "direct:$id"
        val cacheKey = "$path|$preferred|$targetFps|$strict|$videoColorProfile|$videoAspect43|$preferredVideoMime"
        negotiateCache[cacheKey]?.let { return it }
        if (cacheKey in negotiateMisses) return null
        val result = try {
            val c = manager.getCameraCharacteristics(id)
            val sessionCharacteristics = logicalParentId?.let {
                try { manager.getCameraCharacteristics(it) } catch (_: Exception) { null }
            } ?: c
            val map = sessionCharacteristics
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: run { negotiateMisses += cacheKey; return null }
            val ranges = sessionCharacteristics
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList().orEmpty()
            // A range containing the target is enough: [30,60] and [60,120]
            // both prove 60. The old upper == target test rejected them, and
            // rejected every resolution on HALs that cap AE ranges at 30
            // while exposing 60 FPS recorder streams/profiles.
            val regularFpsRange = VideoTuning.chooseAeFpsRange(
                ranges.filter { it.lower <= targetFps && it.upper >= targetFps }
                    .map { it.lower..it.upper },
                targetFps
            )?.let { Range(it.first, it.last) }
            val aeMax = ranges.maxOfOrNull { it.upper } ?: 0
            val logicalRecSizes = if (videoColorProfile == VideoColorProfile.LOG10) {
                map.getOutputSizes(android.graphics.ImageFormat.PRIVATE)?.toList().orEmpty()
            } else {
                map.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            }
            val logicalPrivateSizes = map.getOutputSizes(android.graphics.ImageFormat.PRIVATE)
                ?.toList().orEmpty()
            val logicalPreviewSizes = map.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                ?.toList().orEmpty()
            // Forced physical output: only sizes the physical child itself
            // exposes can configure; the logical map alone is a union.
            val recSizes = if (logicalParentId != null) {
                intersectSizes(
                    logicalRecSizes,
                    if (videoColorProfile == VideoColorProfile.LOG10) {
                        streamSizesByFormat(id, android.graphics.ImageFormat.PRIVATE)
                    } else {
                        streamSizesByClass(id, MediaRecorder::class.java)
                    }
                )
            } else logicalRecSizes
            val privateSizes = if (logicalParentId != null) {
                intersectSizes(
                    logicalPrivateSizes,
                    streamSizesByFormat(id, android.graphics.ImageFormat.PRIVATE)
                )
            } else logicalPrivateSizes
            val previewSizes = if (logicalParentId != null) {
                intersectSizes(
                    logicalPreviewSizes,
                    streamSizesByClass(id, android.graphics.SurfaceTexture::class.java)
                )
            } else logicalPreviewSizes
            val zr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            for (res in targetHeights(preferred)) {
                val h = heightOf(res)
                val size = recSizes.firstOrNull { it.height == h && it.width * 9 == it.height * 16 }
                    ?: privateSizes.firstOrNull { it.height == h && it.width * 9 == it.height * 16 }
                    ?: continue
                val highSpeedRange = if (videoColorProfile == VideoColorProfile.OFF &&
                    targetFps > 30 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                    map.highSpeedVideoSizes?.contains(size) == true
                ) {
                    val hs = map.getHighSpeedVideoFpsRangesFor(size)
                        .filter { it.lower <= targetFps && it.upper >= targetFps }
                    VideoTuning.chooseAeFpsRange(hs.map { it.lower..it.upper }, targetFps)
                        ?.let { Range(it.first, it.last) }
                } else null
                val highSpeedMax = try {
                    if (map.highSpeedVideoSizes?.contains(size) == true) {
                        map.getHighSpeedVideoFpsRangesFor(size).maxOfOrNull { it.upper } ?: 0
                    } else 0
                } catch (_: Exception) { 0 }
                fun duration(klass: Class<*>, sz: Size?): Long? = sz?.let {
                    try {
                        map.getOutputMinFrameDuration(klass, it).takeIf { d -> d > 0L }
                    } catch (_: Exception) { null }
                }
                fun duration(format: Int, sz: Size?): Long? = sz?.let {
                    try {
                        map.getOutputMinFrameDuration(format, it).takeIf { d -> d > 0L }
                    } catch (_: Exception) { null }
                }
                val preview = previewSizes
                    .filter { it.width * 9 == it.height * 16 && it.height <= 1080 }
                    .maxByOrNull { it.height } ?: size
                val recorderDuration = duration(MediaRecorder::class.java, size)
                    ?: duration(android.graphics.ImageFormat.PRIVATE, size)
                // The real camera surface is one PRIVATE GL surface at record
                // size. Requiring a SurfaceTexture output at 3840x2160 (often
                // capped at 1080p by HALs) rejected 4K60 for a stream the
                // pipeline never creates; PRIVATE record-size duration, or
                // the actual <=1080p preview duration, is the relevant proof.
                val previewDuration = listOfNotNull(
                    duration(android.graphics.ImageFormat.PRIVATE, size),
                    duration(android.graphics.SurfaceTexture::class.java, preview)
                ).minOrNull()
                val profileMax = VideoCapabilityProbe.profileMaxFps(id, size)
                val evidence = CameraCapabilityPolicy.VideoEvidence(
                    aeMaxFps = aeMax,
                    highSpeedMaxFps = highSpeedMax,
                    camcorderProfileMaxFps = profileMax,
                    recorderMinFrameDurationNs = recorderDuration,
                    previewMinFrameDurationNs = previewDuration,
                    encoderSupportsFormat = VideoCapabilityProbe.encoderSupports(
                        // The recorder surface is portrait; 4:3 records
                        // height x height*4/3, a different encoder size
                        // than the 16:9 stream size.
                        if (videoAspect43) Size(size.height, size.height * 4 / 3) else size,
                        targetFps,
                        if (videoColorProfile == VideoColorProfile.LOG10) "video/hevc"
                        else preferredVideoMime
                    )
                )
                val proven = CameraCapabilityPolicy.supportsVideoFps(evidence, targetFps)
                Log.i(
                    tag,
                    "negotiate($path) $res@${targetFps} strict=$strict proven=$proven " +
                        "aeMax=$aeMax hsMax=$highSpeedMax profileMax=$profileMax " +
                        "recDur=$recorderDuration prevDur=$previewDuration " +
                        "encoder=${evidence.encoderSupportsFormat} mime=$preferredVideoMime " +
                        "aspect43=$videoAspect43 aeRange=$regularFpsRange"
                )
                if (strict && !proven) continue
                if (!strict && targetFps > 30 && !proven) continue
                if (videoColorProfile == VideoColorProfile.LOG10) {
                    val (encW, encH) = LogVideoSupport.encoderSizeFor(
                        size.width, size.height, videoAspect43
                    )
                    if (!LogVideoSupport.supportsHevcMain10(encW, encH, targetFps)) continue
                }
                val fpsRange = highSpeedRange ?: regularFpsRange ?: Range(targetFps, targetFps)
                val negotiated = VideoConfig(
                    res = res, recordSize = size, previewSize = preview, fpsRange = fpsRange,
                    bitrate = bitrateFor(res, targetFps),
                    zoomMin = zr?.lower ?: 1f,
                    zoomMax = zr?.upper
                        ?: (c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
                            .coerceAtLeast(1f),
                    highSpeed = highSpeedRange != null,
                    targetFps = targetFps,
                    aeFpsRangeAdvertised = highSpeedRange != null || regularFpsRange != null
                )
                negotiateCache[cacheKey] = negotiated
                return negotiated
            }
            null
        } catch (e: Exception) {
            Log.w(tag, "negotiate($id) failed", e)
            null
        }
        if (result != null) negotiateCache[cacheKey] = result else negotiateMisses += cacheKey
        return result
    }

    private suspend fun openDevice(
        id: String,
        timeoutMs: Long = 4000L
    ): CameraDevice? = withTimeoutOrNull(timeoutMs) { openDeviceRaw(id) }

    private suspend fun openDeviceRaw(id: String): CameraDevice? = suspendCancellableCoroutine { cont ->
        try {
            @Suppress("MissingPermission")
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    deviceOpenedAtMs[id] = SystemClock.elapsedRealtime()
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resume(null) else if (device === camera) fatal(tr("Camera disconnected"))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    Log.e(tag, "Camera $id failed to open with Camera2 error $error")
                    if (cont.isActive) cont.resume(null) else if (device === camera) fatal("Camera error ($error)")
                }
                override fun onClosed(camera: CameraDevice) {
                    deviceClosedAtMs[id] = SystemClock.elapsedRealtime()
                    if (device === camera) device = null
                }
            }, handler)
        } catch (e: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    private enum class SessionOutcome {
        CONFIGURED, CONFIGURE_FAILED, UNSUPPORTED, TIMEOUT, ERROR
    }

    private data class SessionAttempt(
        val session: CameraCaptureSession?,
        val outcome: SessionOutcome,
        val supported: Boolean?,
        val elapsedMs: Long
    )

    private fun rejectedSessionPrefs() =
        context.getSharedPreferences("uw_session_rejected", Context.MODE_PRIVATE)

    private fun rejectedSessionKeys(): Set<String> = try {
        rejectedSessionPrefs().getStringSet(Build.FINGERPRINT, emptySet())?.toSet()
            ?: emptySet()
    } catch (_: Exception) { emptySet() }

    private fun rememberRejectedSession(key: String) {
        try {
            val prefs = rejectedSessionPrefs()
            val updated = (prefs.getStringSet(Build.FINGERPRINT, emptySet())
                ?.toSet().orEmpty() + key).toList().takeLast(64).toSet()
            prefs.edit().putStringSet(Build.FINGERPRINT, updated).apply()
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private suspend fun createSession(
        dev: CameraDevice,
        surfaces: List<Surface>,
        highSpeed: Boolean
    ): CameraCaptureSession? {
        // Session parameters let the HAL pick the right stream combination
        // for the AE cadence up front. If a HAL rejects them, retry the
        // legacy creation instead of losing the camera (LOG10 keeps its
        // dynamic-range session, which has no legacy equivalent).
        val parameterized = createSessionAttempt(
            dev, surfaces, highSpeed,
            useSessionParameters = true, timeoutMs = 4_000L
        )
        if (parameterized.session != null) return parameterized.session
        // A forced-physical session must never fall back to a legacy
        // session without setPhysicalCameraId: that would silently
        // return to HAL zoom/warping instead of failing honestly. The
        // forced path tries its own candidate combinations instead.
        return if (!highSpeed && forcedPhysicalCameraId == null &&
            videoColorProfile != VideoColorProfile.LOG10) {
            Log.w(tag, "Session-parameter creation failed; retrying legacy session")
            createSessionAttempt(
                dev, surfaces, highSpeed,
                useSessionParameters = false, timeoutMs = 4_000L
            ).session
        } else null
    }

    @Suppress("DEPRECATION")
    private suspend fun createSessionAttempt(
        dev: CameraDevice,
        surfaces: List<Surface>,
        highSpeed: Boolean,
        useSessionParameters: Boolean,
        timeoutMs: Long
    ): SessionAttempt {
        val startedAt = SystemClock.elapsedRealtime()
        var supported: Boolean? = null
        var outcome = SessionOutcome.ERROR
        val created = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<CameraCaptureSession?> { cont ->
                try {
                    val callback = object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            outcome = SessionOutcome.CONFIGURED
                            if (cont.isActive) cont.resume(s) else s.close()
                        }
                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            outcome = SessionOutcome.CONFIGURE_FAILED
                            lastSessionFailureReason =
                                "session configure failed logical=$logicalParentId " +
                                    "physical=$forcedPhysicalCameraId"
                            try { s.close() } catch (_: Exception) {}
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                    if (!highSpeed && (useSessionParameters ||
                            forcedPhysicalCameraId != null ||
                            (videoColorProfile == VideoColorProfile.LOG10 &&
                                Build.VERSION.SDK_INT >= 33))
                    ) {
                        // Only the GL camera surface is HLG10; any still
                        // reader stays standard (LOG is a Video profile).
                        val outputs = surfaces.map { surface ->
                            OutputConfiguration(surface).apply {
                                if (forcedPhysicalCameraId != null &&
                                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                                ) {
                                    setPhysicalCameraId(forcedPhysicalCameraId)
                                }
                                if (videoColorProfile == VideoColorProfile.LOG10 &&
                                    Build.VERSION.SDK_INT >= 33 &&
                                    surface === camSurface
                                ) {
                                    setDynamicRangeProfile(
                                        DynamicRangeProfiles.HLG10
                                    )
                                }
                            }
                        }
                        val sessionConfig = SessionConfiguration(
                            SessionConfiguration.SESSION_REGULAR,
                            outputs,
                            { command -> handler.post(command) },
                            callback
                        )
                        if (useSessionParameters) {
                            config?.takeIf { it.aeFpsRangeAdvertised }?.let { cfg ->
                                try {
                                    val params = dev.createCaptureRequest(
                                        CameraDevice.TEMPLATE_RECORD
                                    )
                                    params.set(
                                        CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                                        cfg.fpsRange
                                    )
                                    sessionConfig.setSessionParameters(params.build())
                                } catch (e: Exception) {
                                    Log.w(tag, "Session parameters rejected", e)
                                }
                            }
                        }
                        if (forcedPhysicalCameraId != null &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ) {
                            supported = try {
                                dev.isSessionConfigurationSupported(sessionConfig)
                            } catch (e: Exception) {
                                Log.w(
                                    tag,
                                    "isSessionConfigurationSupported failed", e
                                )
                                false
                            }
                            if (supported != true) {
                                outcome = SessionOutcome.UNSUPPORTED
                                lastSessionFailureReason =
                                    "logical $logicalParentId session with physical " +
                                        "$forcedPhysicalCameraId is not supported"
                                Log.w(
                                    tag,
                                    "UW alternative unsupported: " +
                                        lastSessionFailureReason
                                )
                                if (cont.isActive) cont.resume(null)
                                return@suspendCancellableCoroutine
                            }
                        }
                        dev.createCaptureSession(sessionConfig)
                    } else if (highSpeed &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    ) {
                        dev.createConstrainedHighSpeedCaptureSession(
                            surfaces, callback, handler
                        )
                    } else {
                        dev.createCaptureSession(surfaces, callback, handler)
                    }
                } catch (e: Exception) {
                    outcome = SessionOutcome.ERROR
                    lastSessionFailureReason =
                        "session create error logical=$logicalParentId " +
                            "physical=$forcedPhysicalCameraId: ${e.message}"
                    Log.w(tag, "createCaptureSession failed", e)
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        if (created == null && outcome == SessionOutcome.ERROR &&
            elapsed >= timeoutMs - 20L
        ) {
            outcome = SessionOutcome.TIMEOUT
            lastSessionFailureReason =
                "session configure timed out logical=$logicalParentId " +
                    "physical=$forcedPhysicalCameraId after ${elapsed}ms"
        }
        return SessionAttempt(created, outcome, supported, elapsed)
    }

    private fun fatal(msg: String) {
        Log.e(tag, msg)
        onFatalError?.invoke(msg)
    }

    private fun applyProOptionsToBuilder(b: CaptureRequest.Builder) {
        val id = cameraId ?: return
        try {
            if (config?.highSpeed == true) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                return
            }
            val c = manager.getCameraCharacteristics(id)
            // EV Compensation
            val aeRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val aeStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
            val manualCapabilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val manualSensorAvailable = manualCapabilities?.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            ) == true
            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exposureRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val profileLockActive = videoColorProfile != VideoColorProfile.OFF &&
                recording && logLockExposureIsoWb && manualSensorAvailable &&
                isoRange != null && exposureRange != null &&
                frozenIso != null && frozenExposureNs != null
            val manualExposureActive = (manualExposureEnabled || profileLockActive) &&
                manualSensorAvailable && isoRange != null && exposureRange != null
            if (!manualExposureActive && aeRange != null && aeStep > 0f) {
                val idx = (evCompensation / aeStep).roundToInt().coerceIn(aeRange.lower, aeRange.upper)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx)
            }
            if (manualExposureActive) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                val iso = if (profileLockActive) frozenIso!! else manualIso
                val exposure = if (profileLockActive) frozenExposureNs!! else manualExposureTimeNs
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoRange!!.lower, isoRange.upper))
                b.set(
                    CaptureRequest.SENSOR_EXPOSURE_TIME,
                    exposure.coerceIn(exposureRange!!.lower, exposureRange.upper)
                )
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            val minimumFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (manualFocusEnabled && minimumFocusDistance > 0f) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(
                    CaptureRequest.LENS_FOCUS_DISTANCE,
                    manualFocusRatio.coerceIn(0f, 1f) * minimumFocusDistance
                )
            } else {
                b.set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (stillCaptureEnabled) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                )
            }
            // AWB
            val awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            if (awbModes?.contains(awbMode) == true) {
                b.set(CaptureRequest.CONTROL_AWB_MODE, awbMode)
            }
            // Color Effect: LOG/Flat are colour profiles themselves, so no
            // extra effect (mono etc.) may contaminate the recorded file.
            val effects = c.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)
            val effect = if (videoColorProfile != VideoColorProfile.OFF) {
                CaptureRequest.CONTROL_EFFECT_MODE_OFF
            } else colorEffectMode
            if (effects?.contains(effect) == true) {
                b.set(CaptureRequest.CONTROL_EFFECT_MODE, effect)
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
            if (videoColorProfile == VideoColorProfile.LOG10) {
                // EIS + HLG10 stream combinations are not guaranteed by the
                // HAL: LOG keeps OIS (unless the user disabled stabilization)
                // and disables EIS instead of risking a failed session.
                if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
                    b.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    )
                }
                if (stabilizationSetting != StabilizationSetting.OFF &&
                    oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                ) {
                    b.set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                }
            }
            if (videoColorProfile == VideoColorProfile.FLAT8) {
                val toneModes = c.get(
                    CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES
                )?.toSet().orEmpty()
                val maxCurvePoints = c.get(
                    CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS
                ) ?: 0
                if (LogVideoSupport.flatRule(
                        CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE in toneModes,
                        maxCurvePoints
                    )
                ) {
                    b.set(
                        CaptureRequest.TONEMAP_MODE,
                        CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
                    )
                    b.set(CaptureRequest.TONEMAP_CURVE, LogCurve.flatTonemapCurve(maxCurvePoints))
                }
            }
            if (hyperlapseActive) {
                if (hyperlapseGyroStabilization) {
                    // Shader stabilization owns the trajectory: EIS would
                    // fight it with its own crop, OIS stays as-is.
                    if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) == true) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                    if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                } else {
                    // Timestamps not alignable: phone OIS/EIS only.
                    if (oisModes?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true) {
                        b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                    if (eisModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
                        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    }
                }
            }
            if (timelapseActive) {
                val antibanding = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)
                if (antibanding?.contains(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO) == true) {
                    b.set(
                        CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                        CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
                    )
                }
                if (timelapseLocked) {
                    if (!timelapseAdaptiveExposure &&
                        c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true
                    ) {
                        b.set(CaptureRequest.CONTROL_AE_LOCK, true)
                    }
                    if (c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
                        b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    }
                    val focusDistance = timelapseFocusDistance
                    if (focusDistance != null && minimumFocusDistance > 0f) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDistance)
                    }
                }
            } else {
                if (c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) {
                    b.set(
                        CaptureRequest.CONTROL_AWB_LOCK,
                        videoColorProfile != VideoColorProfile.OFF && recording &&
                            logLockExposureIsoWb
                    )
                }
            }
            b.set(
                CaptureRequest.CONTROL_AE_LOCK,
                (lockAe && recording) ||
                    (videoColorProfile != VideoColorProfile.OFF && recording &&
                        logLockExposureIsoWb && !profileLockActive) ||
                    (timelapseActive && timelapseLocked && !timelapseAdaptiveExposure)
            )
        } catch (_: Exception) {}
    }

    /**
     * Image-quality processing for the still request. The direct Camera2 path used to leave all of this to
     * the HAL defaults, which is why photos from the auxiliary lenses looked softer and flatter.
     */
    private fun applyStillQualityOptions(b: CaptureRequest.Builder, c: CameraCharacteristics, id: String) {
        try {
            val t = lensStill[id]
            fun avail(key: CameraCharacteristics.Key<IntArray>): Set<Int> = c.get(key)?.toSet().orEmpty()

            val lowLight = latestSensorIso >= 800 || latestSensorExposureNs >= 125_000_000L
            val availableNr = avail(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            // Preserve detail in daylight, but do not carry the preview's coarse grain into a dark still.
            val nr = if (lowLight && CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in availableNr) {
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            } else t?.noiseReductionMode ?: stillNoiseMode
            if (nr != null && nr in availableNr) {
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)
            }
            val edge = t?.edgeMode ?: stillEdgeMode
            if (edge != null && edge in avail(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)) {
                b.set(CaptureRequest.EDGE_MODE, edge)
            }
        } catch (_: Exception) {}
    }


    /**
     * Applies [ratio] to a request builder on every API level: native
     * CONTROL_ZOOM_RATIO on API 30+, centered SCALER_CROP_REGION on
     * API 28/29 where the zoom-ratio key does not exist. Used by the
     * preview/record repeating request, still capture and native
     * slow motion so zoom behaves the same in all of them.
     */
    private fun applyZoomToBuilder(b: CaptureRequest.Builder, ratio: Float) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
            return
        }
        val id = cameraId ?: return
        try {
            val active = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val crop = ZoomCropMath.centeredCrop(active.width(), active.height(), ratio)
            b.set(
                CaptureRequest.SCALER_CROP_REGION,
                android.graphics.Rect(
                    active.left + crop.left,
                    active.top + crop.top,
                    active.left + crop.left + crop.width,
                    active.top + crop.top + crop.height
                )
            )
        } catch (_: Exception) {}
    }

    private fun buildRequest(dev: CameraDevice): CaptureRequest.Builder {
        val b = dev.createCaptureRequest(
            if (stillCaptureEnabled && !photoPreviewVideoStyle) CameraDevice.TEMPLATE_PREVIEW else CameraDevice.TEMPLATE_RECORD
        )
        // The JPEG reader is a session output, not a repeating target. Adding it here would
        // continuously fill ImageReader and stall the preview pipeline.
        camSurface?.let(b::addTarget) ?: throw IllegalStateException("Preview surface unavailable")
        config?.takeIf { it.aeFpsRangeAdvertised }?.let {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it.fpsRange)
        }
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (stillCaptureEnabled) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        )
        applyZoomToBuilder(b, zoomRatio)
        if (torchOn && config?.highSpeed != true) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        if (!stillCaptureEnabled) {
            // Real-time ISP noise reduction + mild edge: the HIGH_QUALITY still pipeline can
            // stall 4K recording, while leaving NR/edge to chance can amplify grain.
            try {
                val c = manager.getCameraCharacteristics(cameraId ?: "")
                fun avail(key: CameraCharacteristics.Key<IntArray>) = c.get(key)?.toSet().orEmpty()
                val nrModes = avail(
                    CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
                )
                val edgeModes = avail(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                if (videoColorProfile != VideoColorProfile.OFF) {
                    // Grading profiles: reduce ISP sharpening/NR as far as
                    // this HAL allows (OFF, else MINIMAL/FAST).
                    val nr = when {
                        CaptureRequest.NOISE_REDUCTION_MODE_OFF in nrModes ->
                            CaptureRequest.NOISE_REDUCTION_MODE_OFF
                        CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL in nrModes ->
                            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                        else -> null
                    }
                    if (nr != null) b.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)
                    val edge = when {
                        CaptureRequest.EDGE_MODE_OFF in edgeModes ->
                            CaptureRequest.EDGE_MODE_OFF
                        CaptureRequest.EDGE_MODE_FAST in edgeModes ->
                            CaptureRequest.EDGE_MODE_FAST
                        else -> null
                    }
                    if (edge != null) b.set(CaptureRequest.EDGE_MODE, edge)
                } else {
                    if (CaptureRequest.NOISE_REDUCTION_MODE_FAST in nrModes) {
                        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                    }
                    if (CaptureRequest.EDGE_MODE_FAST in edgeModes) {
                        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
                    }
                }
            } catch (_: Exception) {}
        }
        applyProOptionsToBuilder(b)
        return b
    }

    private fun currentSurfaces(): List<Surface> = listOfNotNull(camSurface, stillReader?.surface)

    private fun createStillReader(
        id: String,
        preferredAspect: Float = stillAspectRatio,
        capId: String = id
    ): ImageReader? {
        return try {
            val map = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
            val logicalSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
            // Forced physical still: JPEG size must exist on the physical
            // child too, not only in the logical union map.
            val sizes = if (capId != id) {
                intersectSizes(logicalSizes, streamSizesByFormat(capId, ImageFormat.JPEG))
            } else logicalSizes
            if (sizes.isEmpty()) return null
            // Match the selected Photo aspect when the sensor exposes it, while retaining the
            // highest-resolution JPEG stream available in that aspect ratio.
            val matching = sizes.filter { size ->
                val ratio = size.width.toFloat() / size.height.toFloat()
                kotlin.math.abs(ratio - preferredAspect) <= 0.025f
            }
            val pool = matching.ifEmpty { sizes }
            var size = pool.maxByOrNull { it.width.toLong() * it.height.toLong() } ?: return null
            // Device profile: some lenses look worse at their full-resolution (remosaic) stream than at the
            // binned one, so the JPEG size can be capped per lens.
            val capMp = lensStill[capId]?.maxMegapixels ?: 0f
            if (capMp > 0f) {
                val limit = (capMp * 1_000_000f * 1.04f).toLong()
                val capped = pool.filter { it.width.toLong() * it.height.toLong() <= limit }
                size = capped.maxByOrNull { it.width.toLong() * it.height.toLong() }
                    ?: pool.minByOrNull { it.width.toLong() * it.height.toLong() } ?: size
            }
            stillSize = size
            ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 2)
        } catch (e: Exception) {
            Log.w(tag, "JPEG reader unavailable for camera $id", e)
            null
        }
    }

    private fun sensorOrientationOf(id: String?): Int = try {
        id?.let { manager.getCameraCharacteristics(it).get(CameraCharacteristics.SENSOR_ORIENTATION) } ?: 90
    } catch (_: Exception) { 90 }

    @Volatile private var adaptiveFailureNotified = false
    private val adaptiveCaptureFailures =
        AdaptiveCaptureFailureAggregator()
    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: android.hardware.camera2.CaptureFailure
        ) {
            if (!adaptiveActive || adaptiveFailureNotified ||
                adaptiveReconfiguring
            ) return
            if (failure.reason ==
                android.hardware.camera2.CaptureFailure.REASON_FLUSHED
            ) return
            // A logical multi-camera reports a failure for an inactive
            // physical camera on every frame while the logical result
            // completes. Never log per frame and never synchronously
            // query GL status here: in 1.12.3 that flooded this handler
            // (1,726 lines/session) and delayed target changes behind
            // failure handling. Aggregate; the target watchdog decides
            // from delivered-frame proof whether the group is dead.
            val physicalId = if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.Q
            ) {
                try { failure.physicalCameraId } catch (_: Exception) { null }
            } else null
            val nowMs = SystemClock.elapsedRealtime()
            val summary = adaptiveCaptureFailures.record(
                nowMs = nowMs,
                reason = failure.reason,
                physicalId = physicalId,
                wasImageCaptured = failure.wasImageCaptured()
            )
            // Immediate recovery: repeated failures for a targeted
            // neighbour that is not delivering frames prove it died
            // (removed/re-added sensor on Edge). Do not wait for the
            // watchdog silence timeout. Failures while frames flow
            // are the known inactive-physical noise and are ignored.
            val failedLensId = physicalId?.takeIf {
                it in adaptiveTargetLensIds
            }
            if (failedLensId != null &&
                failedLensId !in adaptiveFailureRecoveryTriggered
            ) {
                val baseline = synchronized(adaptiveTargetLock) {
                    adaptiveTargetBaselineFrames[failedLensId]
                }
                val received = adaptiveLastGlStatus?.sources
                    ?.firstOrNull { it.id == failedLensId }
                    ?.receivedFrameCount
                val framesSince = if (baseline != null &&
                    received != null
                ) (received - baseline).coerceAtLeast(0L) else 0L
                val failureCount =
                    adaptiveCaptureFailures.countFor(failedLensId)
                val frameAgeMs = adaptiveLastGlStatus?.sources
                    ?.firstOrNull { it.id == failedLensId }
                    ?.frameAgeMs ?: Long.MAX_VALUE
                if (failureCount >= 8L && frameAgeMs > 500L) {
                    adaptiveFailureRecoveryTriggered += failedLensId
                    Log.w(
                        tag,
                        "Adaptive targeted sensor $failedLensId died: " +
                            "$failureCount capture failures, " +
                            "$framesSince frames since targeted; " +
                            "recovering immediately"
                    )
                    handler.post {
                        recoverAdaptiveSensor(
                            failedLensId,
                            "adaptive sensor $failedLensId died: " +
                                "$failureCount capture failures and " +
                                "$framesSince frames since targeted",
                            sensorDied = true
                        )
                    }
                }
            }
            if (summary == null) return
            Log.w(
                tag,
                "Adaptive capture failures total=${summary.total} " +
                    "sinceLastLog=${summary.sinceLastLog} " +
                    "byPhysical=${summary.byPhysicalId} " +
                    "reason=${summary.lastReason} " +
                    "physical=${summary.lastPhysicalId} " +
                    "imageCaptured=${summary.lastWasImageCaptured} " +
                    "targets=$adaptiveTargetLensIds " +
                    "visible=$adaptiveVisibleLensId " +
                    "requested=${adaptiveStatus.requestedLensId}"
            )
        }

        override fun onCaptureStarted(
            session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long
        ) {
            // Only captures of the CURRENT session count as "new stream". The old session's last in-flight
            // captures used to clear the wait too early, so the reveal started with the old sensor's frames.
            if (session === this@Camera2VideoEngine.session) {
                gl.markNewStream()
                val startedAt = switchStartedAtMs
                if (startedAt > 0L) {
                    switchStartedAtMs = 0L
                    Log.i(
                        tag,
                        "Lens switch first frame: id=$switchTargetId " +
                            "elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}"
                    )
                    switchTargetId = null
                }
            }
        }

        override fun onCaptureCompleted(
            session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.takeIf { it > 0 }?.let {
                latestSensorIso = it
                gl.setSensorIso(it)
            }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0L }?.let {
                latestSensorExposureNs = it
            }
            latestAeState = result.get(CaptureResult.CONTROL_AE_STATE)
            aeResultSeq++
            if (adaptiveActive) updateAdaptiveEffectiveFactors(result)
            // Threshold measurement needs CONTROL_ZOOM_RATIO (API 30+);
            // below that chips keep the optical estimate. In adaptive
            // mode the HAL zoom is pinned at 1 and several physical
            // streams are active, so active-ID samples would be bogus.
            if (!adaptiveActive &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val activePhysical = try {
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                } catch (_: Exception) { null }
                val zoomRatioResult = result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 0f
                onCaptureObservation?.invoke(
                    LensThresholdPolicy.Observation(
                        activeId = activePhysical,
                        zoomRatio = zoomRatioResult,
                        iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                        exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                        focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                    )
                )
                if (activePhysical != null && activePhysical != activePhysicalId) {
                    val previous = activePhysicalId
                    activePhysicalId = activePhysical
                    Log.i(
                        tag,
                        "Active physical ID: $previous -> $activePhysical " +
                            "logical=$logicalParentId zoomRequested=$zoomRatio " +
                            "zoomReturned=$zoomRatioResult " +
                            "crop=${result.get(CaptureResult.SCALER_CROP_REGION)} " +
                            "focusDiopters=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} " +
                            "iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)} " +
                            "exposureNs=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}"
                    )
                    if (previous != null) {
                        onActivePhysicalSample?.invoke(
                            LensThresholdPolicy.Sample(
                                fromId = previous,
                                toId = activePhysical,
                                previousZoomRatio = lastCaptureZoomRatio,
                                zoomRatio = zoomRatioResult,
                                iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                                exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                                focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                            )
                        )
                    }
                }
                if (zoomRatioResult > 0f) lastCaptureZoomRatio = zoomRatioResult
            }
            val sensorTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            if (sensorTimestamp > 0L) {
                gl.noteSensorTimestamp(sensorTimestamp)
                if (fpsWindowStartNs == 0L) {
                    fpsWindowStartNs = sensorTimestamp
                    fpsWindowFrames = 1
                } else {
                    fpsWindowFrames += 1
                    val windowNs = sensorTimestamp - fpsWindowStartNs
                    if (windowNs >= 2_000_000_000L) {
                        val measured = VideoTuning.actualFps(fpsWindowFrames, windowNs)
                        onMeasuredFps?.invoke(measured)
                        Log.i(
                            tag,
                            "measured session fps=$measured target=${config?.targetFps} " +
                                "res=${config?.res} aeRange=${config?.fpsRange} " +
                                "aeAdvertised=${config?.aeFpsRangeAdvertised} recording=$recording"
                        )
                        fpsWindowStartNs = sensorTimestamp
                        fpsWindowFrames = 1
                    }
                }
            }
            if (slowMotionActive && sensorTimestamp > 0L) {
                slowMotionTimestampsNs.add(sensorTimestamp)
                val exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                // Exposure cannot exceed 1/fps at high speed: warn in low light.
                if (!slowMotionLowLightWarned && exposureNs > 0L &&
                    exposureNs >= 1_000_000_000L / slowMotionFps
                ) {
                    slowMotionLowLightWarned = true
                    onSlowMotionLowLight?.invoke()
                }
            }
            if (timelapseActive && !timelapseLocked && sensorTimestamp > 0L) {
                if (timelapseStartSensorNs == 0L) timelapseStartSensorNs = sensorTimestamp
                result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { timelapseFocusDistance = it }
                val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                val awbState = result.get(CaptureResult.CONTROL_AWB_STATE)
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                val aeStable = aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    aeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                    aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED
                val awbStable = awbState == CaptureResult.CONTROL_AWB_STATE_CONVERGED ||
                    awbState == CaptureResult.CONTROL_AWB_STATE_LOCKED
                val afStable = afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                    afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_INACTIVE
                timelapseStableFrames = if (aeStable && awbStable && afStable) {
                    timelapseStableFrames + 1
                } else {
                    0
                }
                val waitedNs = sensorTimestamp - timelapseStartSensorNs
                if (timelapseStableFrames >= 10 || waitedNs >= 2_500_000_000L) {
                    timelapseLocked = true
                    Log.i(tag, "Timelapse AE/AWB/AF locked (adaptive=$timelapseAdaptiveExposure)")
                    refreshProParameters()
                    onTimelapseLocked?.invoke()
                }
            }
        }
    }

    private fun outputSpec(kind: String, size: Size, format: String) =
        UltraWideZoomPolicy.OutputSpec(kind, size.width, size.height, format)

    private fun forcedSessionCandidates(): List<UltraWideZoomPolicy.SessionCandidate> {
        val logicalId = logicalParentId ?: return emptyList()
        val physicalId = forcedPhysicalCameraId ?: return emptyList()
        val cfg = config ?: return emptyList()
        val previewKind = "PREVIEW_RECORD"
        val logicalPreview = streamSizesByClass(
            logicalId, android.graphics.SurfaceTexture::class.java
        ) + streamSizesByFormat(logicalId, android.graphics.ImageFormat.PRIVATE)
        val physicalPreview = streamSizesByClass(
            physicalId, android.graphics.SurfaceTexture::class.java
        ) + streamSizesByFormat(physicalId, android.graphics.ImageFormat.PRIVATE)
        val availablePreview = intersectSizes(logicalPreview, physicalPreview)
            .map { outputSpec(previewKind, it, "PRIVATE") }
        val preferredPreview = outputSpec(previewKind, cfg.recordSize, "PRIVATE")
        val availableStill = if (stillCaptureEnabled) {
            intersectSizes(
                streamSizesByFormat(logicalId, ImageFormat.JPEG),
                streamSizesByFormat(physicalId, ImageFormat.JPEG)
            ).filter { size ->
                val ratio = size.width.toFloat() / size.height.toFloat()
                kotlin.math.abs(ratio - stillAspectRatio) <= 0.03f
            }.map { outputSpec("STILL_JPEG", it, "JPEG") }
        } else emptyList()
        val preferredStill = if (stillCaptureEnabled) {
            stillSize?.let { outputSpec("STILL_JPEG", it, "JPEG") }
                ?: availableStill.maxByOrNull { it.area }
        } else null
        val candidates = UltraWideZoomPolicy.sessionCandidates(
            logicalId = logicalId,
            physicalId = physicalId,
            preferredPreview = preferredPreview,
            availablePreview = availablePreview,
            preferredStill = preferredStill,
            availableStill = availableStill,
            rejectedKeys = rejectedSessionKeys()
        )
        Log.i(
            tag,
            "UW session candidates logical=$logicalId physical=$physicalId " +
                "still=$stillCaptureEnabled previewIntersection=" +
                "${availablePreview.size} stillIntersection=${availableStill.size} " +
                "rejected=${rejectedSessionKeys().size} " +
                "candidates=${candidates.map { it.describe() }}"
        )
        return candidates
    }

    private fun applySessionCandidate(
        candidate: UltraWideZoomPolicy.SessionCandidate
    ): Boolean {
        val cfg = config ?: return false
        val preview = candidate.outputs.firstOrNull { it.kind == "PREVIEW_RECORD" }
            ?: return false
        val previewSize = Size(preview.width, preview.height)
        val res = when (preview.height) {
            2160 -> VideoRes.UHD_4K
            1080 -> VideoRes.FHD_1080
            720 -> VideoRes.HD_720
            else -> cfg.res
        }
        config = cfg.copy(
            res = res,
            recordSize = previewSize,
            previewSize = previewSize,
            bitrate = bitrateFor(res, cfg.targetFps)
        )
        camSurface = gl.cameraSurface(preview.width, preview.height) ?: return false
        val still = candidate.outputs.firstOrNull { it.kind == "STILL_JPEG" }
        if (stillCaptureEnabled) {
            if (still == null) return false
            if (stillSize?.width != still.width ||
                stillSize?.height != still.height || stillReader == null
            ) {
                try { stillReader?.setOnImageAvailableListener(null, null) }
                catch (_: Exception) {}
                try { stillReader?.close() } catch (_: Exception) {}
                stillSize = Size(still.width, still.height)
                stillReader = ImageReader.newInstance(
                    still.width, still.height, ImageFormat.JPEG, 2
                )
            }
        }
        return true
    }

    private suspend fun configureSession(): Boolean {
        val dev = device ?: return false
        if (currentSurfaces().isEmpty()) return false
        val useHighSpeed = config?.highSpeed == true &&
            !stillCaptureEnabled && previewSurface == null
        // Forced physical UW: exact combinations, preflighted and tried on
        // this already-open logical device. A deterministic rejection
        // moves to the next smaller combination immediately and is
        // remembered for this build, so it never lags twice. A timeout
        // aborts to the native fallback instead of stacking attempts on a
        // possibly wedged HAL.
        if (forcedPhysicalCameraId != null && !useHighSpeed) {
            val logicalId = logicalParentId ?: cameraId ?: "?"
            val physicalId = forcedPhysicalCameraId!!
            val candidates = forcedSessionCandidates()
            if (candidates.isEmpty()) {
                lastSessionFailureReason =
                    "no untried logical=$logicalId physical=$physicalId " +
                        "session combination (all rejected or unsupported)"
                Log.w(tag, "UW alternative: $lastSessionFailureReason")
                return false
            }
            val startedAt = SystemClock.elapsedRealtime()
            for ((index, candidate) in candidates.withIndex()) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                val timeoutMs = UltraWideZoomPolicy.attemptTimeoutMs(elapsed)
                if (timeoutMs <= 0L) {
                    lastSessionFailureReason =
                        "session candidate budget exhausted logical=$logicalId " +
                            "physical=$physicalId after ${elapsed}ms"
                    Log.w(tag, "UW alternative: $lastSessionFailureReason")
                    break
                }
                if (!applySessionCandidate(candidate)) continue
                val surfaces = currentSurfaces()
                if (surfaces.isEmpty()) continue
                val attempt = createSessionAttempt(
                    dev, surfaces, highSpeed = false,
                    useSessionParameters = candidate.sessionParameters,
                    timeoutMs = timeoutMs
                )
                Log.i(
                    tag,
                    "UW session attempt ${index + 1}/${candidates.size} " +
                        "logical=$logicalId physical=$physicalId " +
                        "outputs=${candidate.describe()} " +
                        "supported=${attempt.supported} " +
                        "outcome=${attempt.outcome} elapsedMs=${attempt.elapsedMs}"
                )
                if (attempt.session != null) {
                    session = attempt.session
                    highSpeedSession = null
                    return try {
                        val b = buildRequest(dev)
                        requestBuilder = b
                        submitRepeatingRequest(b.build())
                        Log.i(
                            tag,
                            "UW session configured logical=$logicalId " +
                                "physical=$physicalId outputs=" +
                                candidate.describe()
                        )
                        true
                    } catch (e: Exception) {
                        Log.w(tag, "UW setRepeatingRequest failed", e)
                        try { session?.close() } catch (_: Exception) {}
                        session = null
                        false
                    }
                }
                when (attempt.outcome) {
                    SessionOutcome.CONFIGURE_FAILED,
                    SessionOutcome.UNSUPPORTED -> {
                        // Deterministic for this exact combination on this
                        // build: never retry it, try the next one now.
                        rememberRejectedSession(
                            candidate.key(logicalId, physicalId)
                        )
                    }
                    SessionOutcome.TIMEOUT -> {
                        lastSessionFailureReason =
                            "session configure timed out logical=$logicalId " +
                                "physical=$physicalId outputs=" +
                                candidate.describe()
                        return false
                    }
                    else -> Unit
                }
            }
            if (lastSessionFailureReason == null) {
                lastSessionFailureReason =
                    "session configure failed logical=$logicalId " +
                        "physical=$physicalId (all combinations rejected)"
            }
            return false
        }
        val surfaces = currentSurfaces()
        val s = createSession(dev, surfaces, useHighSpeed) ?: return false
        session = s
        highSpeedSession = s as? CameraConstrainedHighSpeedCaptureSession
        return try {
            val b = buildRequest(dev)
            requestBuilder = b
            submitRepeatingRequest(b.build())
            true
        } catch (e: Exception) {
            Log.w(tag, "setRepeatingRequest failed", e)
            false
        }
    }

    /**
     * Teardown waits for a running partner swap (and any recovery
     * that may chain one) instead of closing devices underneath it.
     * Queued swap tickets are invalidated first, so an intermediate
     * destination waiting on the mutex can never execute afterwards
     * and republish adaptive state on closed devices. Mode/flip/bind
     * all reach teardown through here.
     */
    private suspend fun closeCamera(closeWaitMs: Long = 1500L) {
        adaptiveTeardownInFlight = true
        adaptiveSwapCoordinator.invalidate()
        while (adaptiveRecoveryInFlight) {
            kotlinx.coroutines.delay(10)
        }
        adaptiveSwapMutex.withLock {
            closeCameraLocked(closeWaitMs)
        }
    }

    private suspend fun closeCameraLocked(closeWaitMs: Long = 1500L) {
        if (!adaptiveReconfiguring && gl.isAdaptiveHoldActive) {
            // A total swap failure while recording keeps the hold
            // feeding the recorder until fallback finalizes the
            // file; teardown is where it finally ends. During a
            // recording reconfigure the hold must survive closeCamera.
            gl.endAdaptiveHold()
        }
        adaptiveAcceptanceGeneration++
        adaptiveAcceptanceJob?.cancel()
        adaptiveAcceptanceJob = null
        adaptiveSwapRetryJob?.cancel()
        adaptiveSwapRetryJob = null
        adaptiveAcceptancePending = false
        adaptiveSwapGeneration++
        adaptiveRecoveryDedupe.reset()
        adaptiveRecoveryInFlight = false
        adaptiveGroupRevealedAtMs = 0L
        adaptiveSwapInFlight = false
        adaptiveCurrentAttempt = null
        adaptiveCurrentVariant = null
        if (adaptiveDevices.isNotEmpty() || adaptiveSessions.isNotEmpty() ||
            adaptiveStillReaders.isNotEmpty() || adaptiveActive
        ) {
            val devices = adaptiveDevices
            val sessions = adaptiveSessions
            val readers = adaptiveStillReaders
            adaptiveDevices = emptyMap()
            adaptiveSessions = emptyMap()
            adaptiveBuilders = emptyMap()
            adaptiveLensDeviceIds = emptyMap()
            adaptiveLenses = emptyList()
            adaptiveStillReaders = emptyMap()
            adaptiveSurfaces = emptyMap()
            adaptiveTargetLensIds = emptySet()
            adaptiveVisibleLensId = null
            adaptivePrewarmLensId = null
            adaptiveOldTargetRemoval?.let {
                handler.removeCallbacks(it)
            }
            adaptiveOldTargetRemoval = null
            adaptiveTargetWatchdog?.let { handler.removeCallbacks(it) }
            adaptiveTargetWatchdog = null
            adaptiveTargetCoalescer.invalidate()
            adaptiveTargetReissues.clear()
            adaptiveCaptureFailures.reset()
            adaptiveSpentLensIds = emptySet()
            adaptiveTargetChurnGate.reset()
            adaptivePendingTargetChange?.let {
                handler.removeCallbacks(it)
            }
            adaptivePendingTargetChange = null
            adaptivePendingRestart?.let { handler.removeCallbacks(it) }
            adaptivePendingRestart = null
            adaptiveRestartPending = false
            adaptiveFailureRecoveryTriggered.clear()
            adaptiveLogicalZoomRatio = 1f
            adaptiveStreamSizes = emptyMap()
            adaptiveEffectiveFactors.clear()
            adaptiveTargetAddedAtMs.clear()
            adaptiveTargetBaselineFrames.clear()
            adaptiveInactiveChecks.clear()
            val previous = adaptiveStatus
            publishAdaptiveStatus(
                if (adaptiveReconfiguring) {
                    // Recording reconfigure: keep reporting the group
                    // being swapped out; the GL hold frame is feeding
                    // preview/recorder meanwhile.
                    previous.copy(
                        fallbackReason = "reconfiguring camera sessions " +
                            "while recording; holding last frame"
                    )
                } else {
                    AdaptiveEngineStatus(
                        fallbackReason = previous.fallbackReason,
                        attemptSummary = previous.attemptSummary,
                        modeName = previous.modeName
                    )
                }
            )
            closeAdaptiveAttempt(devices, sessions, readers)
            // closeAdaptiveAttempt cleared GL sources; fall through to the
            // normal single-device cleanup for primary fields below.
        } else if (gl.isAdaptiveConfigured) {
            try { gl.awaitClearAdaptiveSources() } catch (_: Exception) {}
        }
        try { session?.stopRepeating() } catch (_: Exception) {}
        try { session?.close() } catch (_: Exception) {}
        session = null
        highSpeedSession = null
        requestBuilder = null
        try { stillReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
        try { stillReader?.close() } catch (_: Exception) {}
        stillReader = null
        stillSize = null
        val dev = device
        if (dev != null) {
            try { dev.close() } catch (_: Exception) {}
            withTimeoutOrNull(closeWaitMs) { while (device != null) kotlinx.coroutines.delay(5) }
            device = null
            kotlinx.coroutines.delay(30)
        }
    }

    private fun submitRepeatingRequest(request: CaptureRequest) {
        val highSpeed = highSpeedSession
        if (highSpeed != null) {
            highSpeed.setRepeatingBurst(highSpeed.createHighSpeedRequestList(request), captureCallback, handler)
        } else {
            session?.setRepeatingRequest(request, captureCallback, handler)
        }
    }

    suspend fun open(
        id: String,
        cfg: VideoConfig,
        preview: Surface?,
        startZoom: Float,
        torch: Boolean,
        enableStillCapture: Boolean = false,
        stillAspectRatio: Float = 4f / 3f,
        forcedPhysicalCameraId: String? = null
    ): Boolean {
        if (destroyed.get()) return false
        if (forcedPhysicalCameraId != null && id !in manager.cameraIdList) {
            lastSessionFailureReason =
                "logical camera $id is not in cameraIdList and cannot be opened"
            Log.w(tag, "UW alternative unsupported: $lastSessionFailureReason")
            return false
        }
        closeCamera()
        this.forcedPhysicalCameraId = forcedPhysicalCameraId
        lastSessionFailureReason = null
        stillCaptureEnabled = enableStillCapture
        this.stillAspectRatio = stillAspectRatio.coerceIn(1f, 2.2f)
        if (stillCaptureEnabled) {
            stillReader = createStillReader(
                id, this.stillAspectRatio, forcedPhysicalCameraId ?: id
            ) ?: return false
        }
        cameraId = id
        logicalParentId = if (forcedPhysicalCameraId != null) id else try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    manager.getCameraCharacteristics(id).physicalCameraIds.isNotEmpty()
                ) id else null
        } catch (_: Exception) { null }
        if (forcedPhysicalCameraId != null) activePhysicalId = forcedPhysicalCameraId
        config = cfg
        previewSurface = preview
        zoomRatio = startZoom.coerceIn(cfg.zoomMin, cfg.zoomMax)
        latestPendingZoom.set(zoomRatio)
        torchOn = torch
        if (!gl.ensureStarted()) return false
        if (preview != null && !preview.isValid) return false
        gl.setPreview(preview)
        gl.setSensorOrientation(sensorOrientationOf(forcedPhysicalCameraId ?: id))
        camSurface = gl.cameraSurface(cfg.recordSize.width, cfg.recordSize.height) ?: return false
        var dev: CameraDevice? = null
        if (forcedPhysicalCameraId != null) {
            // Experimental path: one bounded attempt. Retrying a
            // deterministic HAL rejection five times is the lag the user
            // sees before the native fallback.
            awaitIdleFor(id, 600L)
            dev = openDevice(id, timeoutMs = 2_500L)
        } else {
            for (attempt in 1..5) {
                awaitIdle()
                dev = openDevice(id)
                if (dev != null) break
                kotlinx.coroutines.delay(250)
            }
        }
        if (dev == null) {
            if (forcedPhysicalCameraId != null &&
                lastSessionFailureReason == null
            ) {
                lastSessionFailureReason =
                    "logical camera $id did not open for physical " +
                        forcedPhysicalCameraId
            }
            return false
        }
        device = dev
        val ok = configureSession()
        return ok.also {
            if (!it) closeCamera(
                closeWaitMs = if (forcedPhysicalCameraId != null) 700L else 1500L
            )
        }
    }

    suspend fun switchCamera(
        id: String, cfg: VideoConfig, startZoom: Float, magOld: Float, magNew: Float,
        camMagHw: Float = magNew, forcedPhysicalCameraId: String? = null
    ): Boolean {
        if (forcedPhysicalCameraId != null && id !in manager.cameraIdList) {
            lastSessionFailureReason =
                "logical camera $id is not in cameraIdList and cannot be opened"
            Log.w(tag, "UW alternative unsupported: $lastSessionFailureReason")
            return false
        }
        val switchStartMs = android.os.SystemClock.elapsedRealtime()
        switchStartedAtMs = switchStartMs
        switchTargetId = id
        if (recording && videoColorProfile == VideoColorProfile.LOG10) {
            val current = config
            if (current == null || cfg.recordSize != current.recordSize ||
                cfg.targetFps != current.targetFps
            ) {
                // The Main10 encoder surface format is fixed for the file.
                return false
            }
        }
        val keepStillCapture = stillCaptureEnabled
        // beginSwitch first: it needs the OLD camera magnification to compute the preview residual
        gl.beginSwitch(magOld, magNew)
        gl.setCameraMag(camMagHw)
        closeCamera()
        this.forcedPhysicalCameraId = forcedPhysicalCameraId
        lastSessionFailureReason = null
        logicalParentId = if (forcedPhysicalCameraId != null) id else try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                manager.getCameraCharacteristics(id).physicalCameraIds.isNotEmpty()
            ) id else null
        } catch (_: Exception) { null }
        if (forcedPhysicalCameraId != null) activePhysicalId = forcedPhysicalCameraId
        Log.i(
            tag,
            "Lens switch phases: id=$id closeMs=" +
                (android.os.SystemClock.elapsedRealtime() - switchStartMs)
        )
        stillCaptureEnabled = keepStillCapture
        if (stillCaptureEnabled) {
            stillReader = createStillReader(id, stillAspectRatio, forcedPhysicalCameraId ?: id)
            if (stillReader == null) {
                gl.abortSwitch()
                return false
            }
        }
        cameraId = id
        config = cfg
        zoomRatio = startZoom.coerceIn(cfg.zoomMin, cfg.zoomMax)
        latestPendingZoom.set(zoomRatio)
        gl.setSensorOrientation(sensorOrientationOf(forcedPhysicalCameraId ?: id))
        camSurface = gl.cameraSurface(cfg.recordSize.width, cfg.recordSize.height)
        var dev: CameraDevice? = null
        if (forcedPhysicalCameraId != null) {
            awaitIdleFor(id, 600L)
            dev = openDevice(id, timeoutMs = 2_500L)
        } else {
            for (attempt in 1..4) {
                awaitIdle()
                dev = openDevice(id)
                if (dev != null) break
                kotlinx.coroutines.delay(200)
            }
        }
        if (dev == null) {
            gl.abortSwitch()
            if (forcedPhysicalCameraId != null) {
                // No fatal(): the caller rebinds native immediately, and
                // fatal would start a second competing restart bind.
                if (lastSessionFailureReason == null) {
                    lastSessionFailureReason =
                        "logical camera $id did not open for physical " +
                            forcedPhysicalCameraId
                }
                Log.w(tag, "UW alternative open failed: $lastSessionFailureReason")
            } else {
                fatal("Opening sensor $id failed")
            }
            return false
        }
        device = dev
        Log.i(
            tag,
            "Lens switch phases: id=$id openMs=" +
                (android.os.SystemClock.elapsedRealtime() - switchStartMs)
        )
        val ok = configureSession()
        Log.i(
            tag,
            "Lens switch phases: id=$id configured=$ok sessionMs=" +
                (android.os.SystemClock.elapsedRealtime() - switchStartMs)
        )
        if (!ok) {
            switchStartedAtMs = 0L
            switchTargetId = null
            gl.abortSwitch()
            if (forcedPhysicalCameraId != null) {
                Log.w(
                    tag,
                    "UW alternative configure failed: $lastSessionFailureReason; " +
                        "native fallback, no fatal restart"
                )
                closeCamera(closeWaitMs = 700L)
            } else {
                fatal("Sensor $id session could not be configured")
            }
        }
        return ok
    }

    /** True when [id] or any of its physical children exposes a flash unit. */
    fun hasFlashUnit(id: String?): Boolean {
        if (id == null) return false
        return try {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                c.physicalCameraIds.any { child ->
                    try {
                        manager.getCameraCharacteristics(child)
                            .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    } catch (_: Exception) { false }
                }
            } else false
        } catch (_: Exception) { false }
    }


    /**
     * AE precapture sequence for flash stills (non-manual only): trigger
     * precapture on the repeating request and wait for AE convergence
     * (CONVERGED / FLASH_REQUIRED / LOCKED) with a timeout, so the flash
     * exposure is metered instead of guessed. On timeout the capture
     * proceeds anyway; a slow HAL must not block the shutter.
     */
    private suspend fun runAePrecapture() {
        val b = requestBuilder ?: return
        val s = session ?: return
        if (highSpeedSession != null) return
        try {
            // Results already in flight from before the trigger must not
            // count as convergence: only AE states from results after
            // the trigger request was submitted are considered, and at
            // least two post-trigger results must arrive (the first can
            // still describe the pre-trigger exposure).
            val triggerSeq = java.util.concurrent.atomic.AtomicLong(-1L)
            handler.post {
                try {
                    b.set(
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START
                    )
                    submitRepeatingRequest(b.build())
                    triggerSeq.set(aeResultSeq)
                } catch (_: Exception) {
                    triggerSeq.set(aeResultSeq)
                }
            }
            val converged = withTimeoutOrNull(2_000L) {
                var sawPrecapture = false
                while (true) {
                    val base = triggerSeq.get()
                    if (base >= 0L && aeResultSeq > base) {
                        val state = latestAeState
                        if (state == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                            sawPrecapture = true
                        }
                        val settled = state == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                            state == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                            state == CaptureResult.CONTROL_AE_STATE_LOCKED
                        if (settled && (sawPrecapture || aeResultSeq >= base + 2)) break
                    }
                    kotlinx.coroutines.delay(20L)
                }
                true
            }
            if (converged == null) {
                Log.w(tag, "AE precapture did not converge in 2 s; capturing anyway")
            }
        } finally {
            handler.post {
                try {
                    b.set(
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                        CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE
                    )
                    submitRepeatingRequest(b.build())
                } catch (_: Exception) {}
            }
        }
    }

    /** Drops JPEGs left in the still reader by an earlier capture. */
    private fun drainStaleStillImages(reader: ImageReader) {
        try {
            while (true) {
                val stale = reader.acquireNextImage() ?: break
                try { stale.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /** Capture one full-resolution JPEG from the currently open physical sensor. */
    suspend fun capturePhoto(
        jpegQuality: Int,
        flash: Boolean,
        jpegOrientation: Int
    ): ByteArray? {
        if (!adaptiveActive) {
            return capturePhotoInternal(jpegQuality, flash, jpegOrientation)
        }
        // A shutter press during a pair change must not be lost.
        // Queue behind queued/running pair changes without holding
        // the still gate (the rebind needs it), then take the gate
        // and recheck: if another change started meanwhile, release
        // and queue again. Device/session/reader are read only in
        // capturePhotoInternal, after the change has settled, on
        // whichever sensor is then displayed.
        val waitStartedMs = SystemClock.elapsedRealtime()
        var queued = false
        while (true) {
            if (adaptivePairChangeCount.get() > 0 ||
                adaptiveSwapInFlight || adaptiveReconfiguring
            ) {
                queued = true
                // Bounded per change, not per press: every queued
                // change is itself bounded by the opening budget, so
                // waiting for the count to drain cannot hang forever
                // unless the engine is torn down, which also clears
                // the flags checked below.
                while (adaptivePairChangeCount.get() > 0 ||
                    adaptiveSwapInFlight || adaptiveReconfiguring
                ) {
                    if (destroyed.get() || adaptiveLifecyclePaused) {
                        Log.w(
                            tag,
                            "still capture queued behind adaptive pair " +
                                "change aborted waitedMs=" +
                                "${SystemClock.elapsedRealtime() - waitStartedMs} " +
                                "destroyed=${destroyed.get()} " +
                                "lifecyclePaused=$adaptiveLifecyclePaused"
                        )
                        return null
                    }
                    kotlinx.coroutines.delay(25L)
                }
            }
            adaptiveStillCaptureGate.lock()
            try {
                if (adaptivePairChangeCount.get() == 0 &&
                    !adaptiveSwapInFlight && !adaptiveReconfiguring
                ) {
                    if (queued) {
                        Log.i(
                            tag,
                            "still capture queued behind adaptive pair " +
                                "change waitedMs=" +
                                "${SystemClock.elapsedRealtime() - waitStartedMs} " +
                                "displayed=${adaptiveStatus.displayedLensId}"
                        )
                    }
                    return capturePhotoInternal(
                        jpegQuality, flash, jpegOrientation
                    )
                }
            } finally {
                adaptiveStillCaptureGate.unlock()
            }
            queued = true
        }
    }

    private suspend fun capturePhotoInternal(
        jpegQuality: Int,
        flash: Boolean,
        jpegOrientation: Int
    ): ByteArray? {
        val dev = device ?: return null
        val s = session ?: return null
        val reader = stillReader ?: return null
        if (!stillCaptureEnabled || !isOpen) return null
        if (adaptiveActive && !adaptiveStillReady) return null

        val captureStartedAtMs = SystemClock.elapsedRealtime()
        Log.i(tag, "still capture started camera=$cameraId jpegQuality=$jpegQuality flash=$flash")
        // Flash stills meter first (manual exposure keeps AE OFF, so no
        // precapture there), then drop any stale JPEG so this capture can
        // never deliver the previous shot.
        if (flash && !manualExposureEnabled && hasFlashUnit(cameraId)) {
            runAePrecapture()
        }
        drainStaleStillImages(reader)
        // Reject images timestamped before this capture was submitted: a
        // stale frame can still land after the drain. Sensor timestamps
        // are elapsed-realtime based when the HAL reports REALTIME,
        // monotonic otherwise.
        val timestampSource = try {
            cameraId?.let {
                manager.getCameraCharacteristics(it)
                    .get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            }
        } catch (_: Exception) { null }
        // UNKNOWN timestamp source: image timestamps live in an unknown
        // sensor clock domain, so comparing them to nanoTime() would
        // reject valid frames. There, stale rejection relies on the
        // drain above plus correlation with onCaptureStarted's sensor
        // timestamp (same domain) in the listener below.
        val minImageTimestampNs = if (
            timestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        ) SystemClock.elapsedRealtimeNanos() else 0L
        val captureStartedSensorTs = java.util.concurrent.atomic.AtomicLong(0L)
        val jpeg = withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine { continuation ->
                val delivered = AtomicBoolean(false)
                // JPEGs that land before onCaptureStarted cannot be told
                // apart from a stale frame of the previous shot (with an
                // UNKNOWN timestamp source there is no comparable clock
                // at all), so they are held here and only delivered once
                // the capture's sensor timestamp proves they belong to
                // this shot. Listener and capture callbacks share the
                // same handler thread, so this list needs no lock.
                val candidateGate = StillCandidateGate()

                fun deliver(bytes: ByteArray?) {
                    if (delivered.compareAndSet(false, true) && continuation.isActive) {
                        try { reader.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
                        continuation.resume(bytes)
                    }
                }

                fun onCaptureSensorTimestamp(timestamp: Long) {
                    if (timestamp <= 0L) return
                    captureStartedSensorTs.set(timestamp)
                    candidateGate.onCaptureSensorTimestamp(timestamp)
                        ?.let { deliver(it) }
                }

                reader.setOnImageAvailableListener({ source ->
                    // Drain everything queued: dropping a stale frame
                    // must not strand this shot's JPEG behind it if the
                    // listener does not fire again for the next image.
                    while (!delivered.get()) {
                        var image: android.media.Image? = null
                        try {
                            image = source.acquireNextImage() ?: break
                            val imageTs = image.timestamp
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            // Held until correlated when the capture
                            // sensor timestamp is not known yet; stale
                            // frames are dropped inside the gate.
                            candidateGate.offer(imageTs, bytes, minImageTimestampNs)
                                ?.let { deliver(it) }
                        } catch (e: Exception) {
                            Log.w(tag, "JPEG image read failed", e)
                            if (captureStartedSensorTs.get() > 0L) deliver(null)
                            break
                        } finally {
                            try { image?.close() } catch (_: Exception) {}
                        }
                    }
                }, handler)

                try {
                    val activeId = if (adaptiveActive) {
                        adaptiveStatus.displayedLensId ?: cameraId
                    } else cameraId
                    if (activeId == null) {
                        candidateGate.clear()
                        deliver(null)
                        return@suspendCancellableCoroutine
                    }
                    val characteristics = manager.getCameraCharacteristics(activeId)
                    // Camera2 publishes supported AF request modes through CONTROL_AF_AVAILABLE_MODES.
                    // Keep the set type explicit so Kotlin can infer the nullable IntArray conversion.
                    val availableAf: Set<Int> =
                        characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet()
                    val availableAe: Set<Int> =
                        characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toSet() ?: emptySet()
                    // Logical cameras may report no flash while a physical child has the LED
                    // (and the other way round): check both before giving up on the flash.
                    val flashAvailable = flash && hasFlashUnit(activeId)
                    val request = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        val afMode = when {
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE in availableAf -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in availableAf -> CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                            CaptureRequest.CONTROL_AF_MODE_AUTO in availableAf -> CaptureRequest.CONTROL_AF_MODE_AUTO
                            else -> CaptureRequest.CONTROL_AF_MODE_OFF
                        }
                        set(CaptureRequest.CONTROL_AF_MODE, afMode)
                        set(CaptureRequest.JPEG_QUALITY, jpegQuality.coerceIn(1, 100).toByte())
                        set(CaptureRequest.JPEG_ORIENTATION, ((jpegOrientation % 360) + 360) % 360)
                        applyZoomToBuilder(this, if (stillCropRatio > 1f) stillCropRatio else zoomRatio)
                        applyProOptionsToBuilder(this)
                        // Flash keys LAST: applyProOptionsToBuilder writes CONTROL_AE_MODE
                        // (ON, or OFF for manual exposure) and used to overwrite the
                        // ON_ALWAYS_FLASH set above it, so the flash never fired on the
                        // direct Camera2 path. Manual exposure keeps AE OFF + SINGLE.
                        val manualExposure = get(CaptureRequest.CONTROL_AE_MODE) ==
                            CaptureRequest.CONTROL_AE_MODE_OFF
                        val (aeMode, flashMode) = FlashPolicy.stillRequestModes(
                            flashWanted = flash,
                            flashAvailable = flashAvailable,
                            availableAeModes = availableAe,
                            manualExposure = manualExposure
                        )
                        set(CaptureRequest.CONTROL_AE_MODE, aeMode)
                        set(CaptureRequest.FLASH_MODE, flashMode)
                        applyStillQualityOptions(this, characteristics, activeId)
                        if (adaptiveActive) {
                            // Still goes on the visible sensor only:
                            // its JPEG output is physical. Physical
                            // streams are FOV-matched to the logical
                            // request, so the logical zoom ratio must
                            // be the display zoom itself: zoom 1 with
                            // a crop region cropped the UW JPEG to the
                            // main FOV, and under-cropped main/tele
                            // beyond their native factor. The physical
                            // target forces the visible sensor; the
                            // crop region stays full.
                            val logicalPhysical = adaptiveStatus
                                .strategy ==
                                AdaptiveStrategy.LOGICAL_PHYSICAL
                            if (Build.VERSION.SDK_INT >=
                                Build.VERSION_CODES.R
                            ) {
                                set(
                                    CaptureRequest.CONTROL_ZOOM_RATIO,
                                    if (logicalPhysical) {
                                        adaptiveLastZoom
                                            .coerceAtLeast(0.05f)
                                    } else {
                                        stillCropRatio.coerceAtLeast(1f)
                                    }
                                )
                            }
                            val activeArray = characteristics.get(
                                CameraCharacteristics
                                    .SENSOR_INFO_ACTIVE_ARRAY_SIZE
                            )
                            if (activeArray != null) {
                                if (logicalPhysical) {
                                    set(
                                        CaptureRequest.SCALER_CROP_REGION,
                                        android.graphics.Rect(
                                            activeArray.left,
                                            activeArray.top,
                                            activeArray.right,
                                            activeArray.bottom
                                        )
                                    )
                                } else {
                                    val crop =
                                        ZoomCropMath.centeredCrop(
                                            activeArray.width(),
                                            activeArray.height(),
                                            stillCropRatio
                                                .coerceAtLeast(1f)
                                        )
                                    set(
                                        CaptureRequest
                                            .SCALER_CROP_REGION,
                                        android.graphics.Rect(
                                            activeArray.left + crop.left,
                                            activeArray.top + crop.top,
                                            activeArray.left + crop.left +
                                                crop.width,
                                            activeArray.top + crop.top +
                                                crop.height
                                        )
                                    )
                                }
                            }
                            Log.i(
                                tag,
                                "Adaptive still visible lens=$activeId " +
                                    "displayZoom=$adaptiveLastZoom " +
                                    "crop=$stillCropRatio " +
                                    "logicalZoom=$adaptiveLogicalZoomRatio " +
                                    "targets=$adaptiveTargetLensIds"
                            )
                        }
                    }
                    s.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureStarted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            timestamp: Long,
                            frameNumber: Long
                        ) {
                            // Sensor-domain start time: correlates held
                            // JPEG candidates with this capture even when
                            // the timestamp source is UNKNOWN.
                            onCaptureSensorTimestamp(timestamp)
                        }

                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            result.get(CaptureResult.SENSOR_SENSITIVITY)?.takeIf { it > 0 }?.let {
                                latestSensorIso = it
                            }
                            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.takeIf { it > 0L }?.let {
                                latestSensorExposureNs = it
                            }
                            // Fallback correlation if onCaptureStarted
                            // never delivered a usable timestamp.
                            if (captureStartedSensorTs.get() == 0L) {
                                result.get(CaptureResult.SENSOR_TIMESTAMP)
                                    ?.let { onCaptureSensorTimestamp(it) }
                            }
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: android.hardware.camera2.CaptureFailure
                        ) {
                            candidateGate.clear()
                            deliver(null)
                        }

                        override fun onCaptureSequenceAborted(session: CameraCaptureSession, sequenceId: Int) {
                            candidateGate.clear()
                            deliver(null)
                        }
                    }, handler)
                } catch (e: Exception) {
                    Log.w(tag, "Still capture request failed", e)
                    candidateGate.clear()
                    deliver(null)
                }

                continuation.invokeOnCancellation {
                    candidateGate.clear()
                    try { reader.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
                }
            }
        }
        if (jpeg == null) {
            Log.w(tag, "still capture returned no JPEG after ${SystemClock.elapsedRealtime() - captureStartedAtMs} ms camera=$cameraId")
        } else {
            Log.i(tag, "still JPEG received bytes=${jpeg.size} elapsed=${SystemClock.elapsedRealtime() - captureStartedAtMs} ms iso=$latestSensorIso exposureMs=${recentExposureSeconds.times(1000.0).toInt()}")
        }
        return jpeg
    }

    fun jpegOrientation(displayRotation: Int): Int {
        val sensor = sensorOrientationOf(
            if (adaptiveActive) adaptiveStatus.displayedLensId ?: cameraId
            else cameraId
        )
        val deviceDegrees = when (displayRotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensor - deviceDegrees + 360) % 360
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
                applyZoomToBuilder(b, target)
                submitRepeatingRequest(b.build())
            } catch (_: Exception) {}
        }
    }

    /** Sets the zoom, coalescing requests at 60 Hz to avoid micro-stutters in the HAL. */
    fun setZoom(ratio: Float) {
        if (adaptiveActive) return // GL crop owns zoom in adaptive mode.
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
        if (adaptiveActive) {
            val builders = adaptiveBuilders
            val sessions = adaptiveSessions
            handler.post {
                for ((deviceId, b) in builders) {
                    try {
                        val previousCameraId = cameraId
                        cameraId = deviceId
                        try { applyProOptionsToBuilder(b) } finally {
                            cameraId = previousCameraId
                        }
                        // Update every builder, but only targeted
                        // sensors repeat: resubmitting an untargeted
                        // concurrent session would stream it again.
                        val targeted = adaptiveStatus.strategy ==
                            AdaptiveStrategy.LOGICAL_PHYSICAL ||
                            adaptiveTargetLensIds.any {
                                adaptiveLensDeviceIds[it] == deviceId
                            }
                        if (targeted) {
                            sessions[deviceId]?.setRepeatingRequest(
                                b.build(), captureCallback, handler
                            )
                        }
                    } catch (_: Exception) {}
                }
            }
            return
        }
        val b = requestBuilder ?: return
        val s = session ?: return
        handler.post {
            try {
                applyProOptionsToBuilder(b)
                submitRepeatingRequest(b.build())
            } catch (_: Exception) {}
        }
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        if (config?.highSpeed == true) return
        if (adaptiveActive) {
            val builders = adaptiveBuilders
            val sessions = adaptiveSessions
            handler.post {
                for ((deviceId, b) in builders) {
                    try {
                        b.set(
                            CaptureRequest.FLASH_MODE,
                            if (on) CaptureRequest.FLASH_MODE_TORCH
                            else CaptureRequest.FLASH_MODE_OFF
                        )
                        val targeted = adaptiveStatus.strategy ==
                            AdaptiveStrategy.LOGICAL_PHYSICAL ||
                            adaptiveTargetLensIds.any {
                                adaptiveLensDeviceIds[it] == deviceId
                            }
                        if (targeted) {
                            sessions[deviceId]?.setRepeatingRequest(
                                b.build(), captureCallback, handler
                            )
                        }
                    } catch (_: Exception) {}
                }
            }
            return
        }
        val b = requestBuilder ?: return
        val s = session ?: return
        handler.post {
            try {
                b.set(CaptureRequest.FLASH_MODE, if (on) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                submitRepeatingRequest(b.build())
            } catch (_: Exception) {}
        }
    }

    fun focusAt(nx: Float, ny: Float): Boolean {
        if (highSpeedSession != null) return false
        val id = if (adaptiveActive) {
            adaptiveStatus.displayedLensId ?: cameraId
        } else cameraId
        id ?: return false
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
            val z = if (adaptiveActive) {
                stillCropRatio.coerceAtLeast(1f)
            } else zoomRatio.coerceAtLeast(1f)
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
                    // A new tap cancels the pending restore and keeps the
                    // regions saved before the first tap.
                    focusRestoreRunnable?.let { handler.removeCallbacks(it) }
                    if (focusRestoreRunnable == null) {
                        savedAfRegions = b.get(CaptureRequest.CONTROL_AF_REGIONS)
                        savedAeRegions = b.get(CaptureRequest.CONTROL_AE_REGIONS)
                    }
                    b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    if (adaptiveActive &&
                        adaptiveStatus.strategy ==
                        AdaptiveStrategy.LOGICAL_PHYSICAL
                    ) {
                        // Per-physical metering when the HAL exposes the
                        // keys; otherwise the logical regions above apply.
                        try {
                            val physicalId = adaptiveStatus.displayedLensId
                            val keys = logicalParentId?.let {
                                manager.getCameraCharacteristics(it)
                                    .availablePhysicalCameraRequestKeys
                            }.orEmpty()
                            if (physicalId != null &&
                                CaptureRequest.CONTROL_AF_REGIONS in keys
                            ) {
                                b.setPhysicalCameraKey(
                                    CaptureRequest.CONTROL_AF_REGIONS,
                                    arrayOf(rect), physicalId
                                )
                            }
                            if (physicalId != null &&
                                CaptureRequest.CONTROL_AE_REGIONS in keys
                            ) {
                                b.setPhysicalCameraKey(
                                    CaptureRequest.CONTROL_AE_REGIONS,
                                    arrayOf(rect), physicalId
                                )
                            }
                        } catch (_: Exception) {}
                    }
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                    if (highSpeedSession == null) s.capture(b.build(), null, handler)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    submitRepeatingRequest(b.build())
                    val restore = Runnable {
                        focusRestoreRunnable = null
                        try {
                            // Cancel the tap AF lock and restore the
                            // metering regions from before the tap.
                            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                            if (highSpeedSession == null) s.capture(b.build(), null, handler)
                            b.set(CaptureRequest.CONTROL_AF_REGIONS, savedAfRegions)
                            b.set(CaptureRequest.CONTROL_AE_REGIONS, savedAeRegions)
                            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                            submitRepeatingRequest(b.build())
                        } catch (_: Exception) {}
                        savedAfRegions = null
                        savedAeRegions = null
                    }
                    focusRestoreRunnable = restore
                    handler.postDelayed(restore, 3_000L)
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
        if (videoColorProfile == VideoColorProfile.LOG10) {
            return startLogRecording(audio, settings, cfg)
        }
        try {
            val prefix = settings?.filePrefix?.videoPrefix ?: "CAMERA"
            val suffix = if (videoColorProfile == VideoColorProfile.FLAT8) "_FLAT" else ""
            val name = "${prefix}${suffix}_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            outputBaseName = "$name"
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            outputUri = uri
            val pfd = context.contentResolver.openFileDescriptor(uri, "w") ?: run {
                // Do not leave an empty pending entry in MediaStore.
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                outputUri = null
                return false
            }
            outputPfd = pfd

            val effectiveBitrate = settings?.videoBitrateMode?.bps?.takeIf { it > 0 } ?: cfg.bitrate
            val videoEncoder = settings?.videoCodec?.encoder ?: MediaRecorder.VideoEncoder.H264
            val audioSrc = settings?.audioSource?.source ?: MediaRecorder.AudioSource.CAMCORDER
            val aBitrate = settings?.audioBitrate ?: 192_000
            val aSampleRate = settings?.audioSampleRate ?: 48_000

            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            if (audio) {
                r.setAudioSource(audioSrc)
                // Route to the microphone chosen in the pre-recording chooser.
                MicDevices.deviceFor(context, settings?.micDeviceId ?: -1)
                    ?.let { r.setPreferredDevice(it) }
            }
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(pfd.fileDescriptor)
            r.setVideoEncodingBitRate(effectiveBitrate)
            r.setVideoFrameRate(cfg.targetFps)
            Log.i(
                tag,
                "MediaRecorder frameRate=${cfg.targetFps} aeRange=${cfg.fpsRange} " +
                    "aeAdvertised=${cfg.aeFpsRangeAdvertised} res=${cfg.res} " +
                    "codec=${settings?.videoCodec} mime=$preferredVideoMime"
            )
            // Cinematic composes in display-oriented output space, so a
            // landscape phone records 1920x1080 instead of a portrait
            // file containing a rotated scene. Other modes keep the
            // established portrait recorder geometry.
            val cinematicLandscape = glCinematicEnabled &&
                (displayRotationDegrees == 90 || displayRotationDegrees == 270)
            val recW = if (cinematicLandscape) cfg.recordSize.width else cfg.recordSize.height
            val recH = when {
                cinematicLandscape -> cfg.recordSize.height
                // Cinematic output is canonical 16:9; a stale 4:3 video
                // setting must not crop/stretch the composed frame.
                glCinematicEnabled -> cfg.recordSize.width
                videoAspect43 -> (recW * 4 / 3) / 2 * 2
                else -> cfg.recordSize.width
            }
            r.setVideoSize(recW, recH)
            r.setVideoEncoder(videoEncoder)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(aBitrate)
                r.setAudioSamplingRate(aSampleRate)
            }
            r.setOrientationHint(0)
            recorderLimitReached = false
            segmentIndex = 1
            // No fixed cap on API 30+: record into one file past 4 GB
            // until the space free at start minus the safety margin is
            // used. On API 28/29 the per-file limit stays below the
            // 32-bit MP4 ceiling and segments carry the recording on.
            recorderMaxFileSizeBytes = VideoRecordingPolicy.maxFileSizeBytes(
                RecordingStorage.freeBytes(), Build.VERSION.SDK_INT
            )
            r.setMaxFileSize(recorderMaxFileSizeBytes)
            r.setOnInfoListener { _, what, _ ->
                when (what) {
                    MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_APPROACHING ->
                        prepareNextSegment()
                    MediaRecorder.MEDIA_RECORDER_INFO_NEXT_OUTPUT_FILE_STARTED ->
                        onNextSegmentStarted()
                    MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED,
                    MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED -> {
                        recorderLimitReached = true
                        onRecordingStoppedByLimit?.invoke("storage ran out")
                    }
                }
            }
            r.setOnErrorListener { _, what, _ ->
                recorderLimitReached = true
                onRecordingStoppedByLimit?.invoke("recorder error")
                Log.e(tag, "MediaRecorder error $what")
            }
            r.prepare()
            recorder = r
            recorderSurface = r.surface

            r.start()
            gl.setRecorder(r.surface, 0)
            frozenIso = latestSensorIso
            frozenExposureNs = latestSensorExposureNs
            recording = true
            startStorageCheck()
            if (settings?.lockAeDuringRec == true) {
                lockAe = true
            }
            if (videoColorProfile != VideoColorProfile.OFF || lockAe) {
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

    private fun startLogRecording(
        audio: Boolean,
        settings: CameraSettingsState?,
        cfg: VideoConfig
    ): Boolean {
        if (!gl.dataSpaceIsHlg()) {
            Log.e(
                tag,
                "LOG10 refused: camera stream dataspace=${gl.lastDataSpace} is not BT.2020 HLG"
            )
            return false
        }
        val recW = cfg.recordSize.height
        val recH = if (videoAspect43) (recW * 4 / 3) / 2 * 2 else cfg.recordSize.width
        val fps = cfg.targetFps
        val defaultBitrate = when {
            cfg.recordSize.height >= 2160 && fps > 30 -> 90_000_000
            cfg.recordSize.height >= 2160 -> 60_000_000
            cfg.recordSize.height >= 1080 && fps > 30 -> 55_000_000
            cfg.recordSize.height >= 1080 -> 35_000_000
            else -> 20_000_000
        }
        val bitrate = settings?.videoBitrateMode?.bps?.takeIf { it > 0 }
            ?.coerceAtLeast(defaultBitrate) ?: defaultBitrate
        val recorder = LogVideoRecorder(context)
        recorder.onStopRequested = { reasonKey ->
            onRecordingStoppedByLimit?.invoke(reasonKey)
        }
        recorder.onUnplayableKept = {
            onRecordingWarning?.invoke(
                "Recording could not be finalized. The file was kept in Gallery for recovery"
            )
        }
        recorder.onDeferredSaved = {
            // Finalization outlived stop() (drain thread timeout): the
            // file is published now, so say so instead of staying silent.
            onRecordingWarning?.invoke("Video saved to Gallery")
        }
        val surface = recorder.start(recW, recH, fps, bitrate, audio, settings)
            ?: return false
        logRecorder = recorder
        recorderSurface = surface
        frozenIso = latestSensorIso
        frozenExposureNs = latestSensorExposureNs
        gl.setRecorder(surface, 0)
        recording = true
        if (settings?.lockAeDuringRec == true) lockAe = true
        refreshProParameters()
        return true
    }

    /**
     * Prepares the seamless next segment when the current file nears a
     * per-file cap (legacy 32-bit ceiling on API 28/29, or a filesystem
     * cap) while useful space remains beyond the safety margin after
     * this file reaches its limit. When the limit was derived from
     * free space itself, no segment is prepared: recording stops at
     * the limit and keeps the margin for finalizing.
     */
    private fun prepareNextSegment() = synchronized(segmentLock) {
        val r = recorder ?: return@synchronized
        if (nextOutputUri != null) return
        val written = try { outputPfd?.statSize ?: 0L } catch (_: Exception) { 0L }
        val remainingToLimit = (recorderMaxFileSizeBytes - written).coerceAtLeast(0L)
        if (!VideoRecordingPolicy.shouldPrepareNextSegment(
                RecordingStorage.freeBytes(), remainingToLimit
            )
        ) return
        val next = RecordingStorage.createPendingVideo(
            context, "${outputBaseName}_part${segmentIndex + 1}.mp4"
        ) ?: return
        try {
            r.setNextOutputFile(next.second.fileDescriptor)
            nextOutputUri = next.first
            nextOutputPfd = next.second
        } catch (e: Exception) {
            Log.w(tag, "setNextOutputFile failed; will stop at the limit", e)
            try { next.second.close() } catch (_: Exception) {}
            try { context.contentResolver.delete(next.first, null, null) } catch (_: Exception) {}
        }
    }

    /** Recorder switched files seamlessly: publish the finished segment. */
    private fun onNextSegmentStarted() = synchronized(segmentLock) {
        // No prepared segment: stopRecording() already finalized the
        // switch itself (callback delivered after stop), or this is a
        // duplicate. Nothing left to swap or publish.
        if (nextOutputUri == null) return@synchronized
        val previousUri = outputUri
        val previousPfd = outputPfd
        outputUri = nextOutputUri
        outputPfd = nextOutputPfd
        nextOutputUri = null
        nextOutputPfd = null
        segmentIndex++
        recorderLimitReached = false
        try { previousPfd?.close() } catch (_: Exception) {}
        if (previousUri != null) {
            try { RecordingStorage.publish(context, previousUri) } catch (_: Exception) {}
        }
        // The limit cannot be re-aimed here: setMaxFileSize is only
        // supported before prepare(), with no reliable effect while
        // recording. The new
        // segment keeps the initial per-file limit, and the periodic
        // storage check stops recording inside the safety margin.
        onRecordingWarning?.invoke("Recording continued in a new file")
    }

    private fun deleteNextSegment() {
        try { nextOutputPfd?.close() } catch (_: Exception) {}
        nextOutputPfd = null
        nextOutputUri?.let {
            try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {}
        }
        nextOutputUri = null
    }

    private fun abortRecording() {
        recording = false
        stopStorageCheck()
        try { recorder?.reset() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        recorderSurface = null
        deleteNextSegment()
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        outputUri?.let { try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {} }
        outputUri = null
    }

    suspend fun stopRecording(): Uri? {
        if (logRecorder != null) {
            val logRec = logRecorder
            logRecorder = null
            recording = false
            lockAe = false
            frozenIso = null
            frozenExposureNs = null
            refreshProParameters()
            gl.setRecorder(null, 0)
            recorderSurface = null
            return withContext(Dispatchers.IO) { logRec?.stop() }
        }
        if (!recording && recorder == null) return null
        val r = recorder
        var stopFailed = false
        recording = false
        stopStorageCheck()
        lockAe = false
        frozenIso = null
        frozenExposureNs = null
        refreshProParameters()
        gl.setRecorder(null, 0)
        try { r?.stop() } catch (e: Exception) {
            // At the storage limit the recorder may already have stopped
            // internally; stop() throwing does not prove the MP4 index
            // was written, so playability is verified below instead of
            // trusting a nonempty file.
            Log.w(tag, "MediaRecorder.stop", e)
            stopFailed = true
        }
        try { r?.reset() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
        recorder = null
        recorderSurface = null
        // Read the output URI only now, after the recorder has stopped:
        // a segment switch during stop() publishes the previous file in
        // onNextSegmentStarted and moves outputUri to the new segment,
        // so a URI captured before stop() would republish the old file
        // and leave the new segment pending. The lock keeps a switch
        // callback from interleaving with this capture; if the recorder
        // already switched but its callback has not run yet, the next
        // file holds data and is adopted as the final segment here.
        var uri: Uri? = null
        var size = 0L
        synchronized(segmentLock) {
            uri = outputUri
            var currentPfd = outputPfd
            val nextUri = nextOutputUri
            val nextSize = try { nextOutputPfd?.statSize ?: 0L } catch (_: Exception) { 0L }
            if (nextUri != null && nextSize > 0L) {
                try { currentPfd?.close() } catch (_: Exception) {}
                uri?.let { previous ->
                    try { RecordingStorage.publish(context, previous) } catch (_: Exception) {}
                }
                uri = nextUri
                currentPfd = nextOutputPfd
                nextOutputUri = null
                nextOutputPfd = null
                segmentIndex++
                recorderLimitReached = false
            }
            size = try { currentPfd?.statSize ?: 0L } catch (_: Exception) { 0L }
            deleteNextSegment()
            try { currentPfd?.close() } catch (_: Exception) {}
            outputPfd = null
            outputUri = null
        }
        val finalUri = uri ?: return null
        val ok = !stopFailed && !recorderLimitReached ||
            RecordingStorage.isPlayable(context, finalUri)
        return when {
            ok -> {
                try { RecordingStorage.publish(context, finalUri) } catch (_: Exception) {}
                finalUri
            }
            size > 0L -> {
                // Unfinalized but possibly a long recording: keep it for
                // recovery and say so; do not claim it was saved.
                RecordingStorage.quarantine(context, finalUri, outputBaseName)
                onRecordingWarning?.invoke(
                    "Recording could not be finalized. The file was kept in Gallery for recovery"
                )
                null
            }
            else -> {
                try { context.contentResolver.delete(finalUri, null, null) } catch (_: Exception) {}
                null
            }
        }
    }

    suspend fun closeAll() {
        focusRestoreRunnable?.let { handler.removeCallbacks(it) }
        focusRestoreRunnable = null
        savedAfRegions = null
        savedAeRegions = null
        hyperlapseActive = false
        hyperlapseGyroStabilization = false
        glHyperlapseStabilization = false
        gl.setHyperlapseStabilization(false)
        timelapseActive = false
        timelapseLocked = false
        // Same order as endTimelapse: detach the recorder before the gate,
        // or a frame slips in with a nanoTime PTS. Also drop any slow-motion
        // GL recorder surface.
        gl.setRecorder(null, 0)
        gl.setTimelapseGate(null)
        slowMotionActive = false
        slowMotionNative = false
        slowMotionEncoderSurface = null
        if (configBeforeSlowMotion != null) {
            config = configBeforeSlowMotion
            configBeforeSlowMotion = null
        }
        if (recording || recorder != null || logRecorder != null) stopRecording()
        closeCamera()
        stillCaptureEnabled = false
        gl.setPreview(null)
        previewSurface = null
        cameraId = null
        logicalParentId = null
        forcedPhysicalCameraId = null
        activePhysicalId = null
    }

    /**
     * Close everything and wait until the HAL reports [id] available
     * again. closeCamera() alone can time out waiting for onClosed and
     * force device=null while the HAL is still tearing the logical
     * device down; opening the native logical camera (or its main
     * physical child) in that window fails and restarts the camera.
     * Used when leaving the experimental UW session for native zoom.
     */
    suspend fun closeAllAndAwaitAvailable(
        id: String?,
        timeoutMs: Long = 2_500L
    ): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        closeAll()
        if (id == null) return true
        val available = awaitIdleFor(id, timeoutMs)
        Log.i(
            tag,
            "closeAllAndAwaitAvailable id=$id available=$available " +
                "elapsedMs=${SystemClock.elapsedRealtime() - startedAt} busy=$busy"
        )
        return available
    }

    // ---------------------------------------------------------------------
    // Adaptive Multi-Camera (experimental, default off in settings)
    //
    // This path is entered only from MainActivity when the user enabled the
    // experiment and the mode is Photo / normal Video / LIVE. It tries, in
    // order, concurrent independent cameras (largest group first:
    // three PRIVATE devices before pairs) and then logical-physical
    // streams. Every sensor in the group is targeted from the first
    // repeating request and targets never change during use. A group
    // is revealed after recent, correctly coloured frames from every
    // sensor; ~90% throughput acceptance is then measured for at
    // least 2 s in the background without blocking the preview, with
    // a second measurement for a borderline result. Pair changes keep
    // the anchor/main device, session and surface streaming and
    // replace only the other device. Lens changes inside a group are
    // GL source selections only, with no recorder restart.
    // ---------------------------------------------------------------------

    data class AdaptiveEngineStatus(
        val active: Boolean = false,
        val strategy: AdaptiveStrategy? = null,
        val activeLensIds: List<String> = emptyList(),
        val requestedLensId: String? = null,
        val displayedLensId: String? = null,
        val width: Int = 0,
        val height: Int = 0,
        /** Actual JPEG reader size for displayed lens; 0 outside Photo. */
        val savedStillWidth: Int = 0,
        val savedStillHeight: Int = 0,
        /** Actual Video file dimensions; 0 outside Video. */
        val savedVideoWidth: Int = 0,
        val savedVideoHeight: Int = 0,
        val fps: Int = 0,
        val outputType: AdaptiveOutputType? = null,
        val stillCaptureReady: Boolean = false,
        val fallbackReason: String? = null,
        val attemptSummary: List<String> = emptyList(),
        val sourceFps: Map<String, Float> = emptyMap(),
        val switchLatencyMs: Long = -1L,
        val modeName: String = "",
        val drawnFps: Float = 0f,
        val glFrameMs: Float = 0f,
        val drawMs: Float = 0f,
        val uploadMs: Float = 0f,
        val frameAgeMs: Long = -1L,
        val processCpuPercent: Float = -1f,
        val thermalStatus: String = "unknown",
        /** Lenses targeted by the repeating request (visible + prewarm). */
        val targetLensIds: List<String> = emptyList(),
        val prewarmLensId: String? = null,
        val prewarmFps: Float = 0f,
        val prewarmLatencyMs: Long = -1L,
        /** Persistent group failure: original route until Retry/update. */
        val unsupported: Boolean = false
    ) {
        fun describe(): String {
            val head = if (active) {
                val engine = when (strategy) {
                    AdaptiveStrategy.LOGICAL_PHYSICAL -> "logical multi-camera"
                    AdaptiveStrategy.CONCURRENT_INDEPENDENT ->
                        "concurrent independent cameras"
                    else -> "adaptive"
                }
                "$engine; group sensors ${activeLensIds.joinToString(", ")}; " +
                    "targeted ${targetLensIds.joinToString(", ")}; " +
                    "displayed ${displayedLensId ?: "?"}; " +
                    (prewarmLensId?.let {
                        "prewarm $it fps=${"%.1f".format(prewarmFps)} " +
                            "latencyMs=$prewarmLatencyMs; "
                    } ?: "") +
                    "pair stream ${width}x$height@$fps " +
                    "${outputType?.name ?: ""}" +
                    (if (savedStillWidth > 0 && savedStillHeight > 0) {
                        "; saved JPEG ${savedStillWidth}x$savedStillHeight"
                    } else "") +
                    (if (savedVideoWidth > 0 && savedVideoHeight > 0) {
                        "; saved video ${savedVideoWidth}x$savedVideoHeight" +
                            " (GL-scaled from pair stream)"
                    } else "") +
                    "; sourceFps=" + sourceFps.entries.joinToString(",") {
                        "${it.key}:${"%.1f".format(it.value)}"
                    } +
                    "; drawnFps=${"%.1f".format(drawnFps)}" +
                    "; glFrameMs=${"%.2f".format(glFrameMs)}" +
                    " uploadMs=${"%.2f".format(uploadMs)}" +
                    " drawMs=${"%.2f".format(drawMs)}" +
                    "; frameAgeMs=$frameAgeMs" +
                    "; cpu=" + (if (processCpuPercent >= 0f) {
                        "${"%.0f".format(processCpuPercent)}%"
                    } else "unknown") +
                    "; thermal=$thermalStatus" +
                    if (switchLatencyMs >= 0) "; last switch ${switchLatencyMs} ms" else ""
            } else if (unsupported) {
                "device not supported for Multi-Camera Switch; " +
                    "original method is used until Retry or an app update" +
                    (fallbackReason?.let { "; reason: $it" } ?: "")
            } else {
                "original method" +
                    (fallbackReason?.let { "; fallback: $it" } ?: "")
            }
            val pairs = if (attemptSummary.isEmpty()) "" else
                "\nAttempts: " + attemptSummary.joinToString("; ")
            return head + pairs
        }
    }

    enum class AdaptiveZoomResult { IN_GROUP, OUTSIDE_GROUP, INACTIVE }

    @Volatile var adaptiveStatus: AdaptiveEngineStatus = AdaptiveEngineStatus()
        private set
    @Volatile var onAdaptiveStatus: ((AdaptiveEngineStatus) -> Unit)? = null
    @Volatile var onAdaptiveFailure: ((String) -> Unit)? = null
    /** Testing force mode: never fall back for lag/unsupported; retry pair. */
    @Volatile var forceAdaptiveMode: Boolean = false
    /** Experimental 1920x1080 pair stream in Photo/Video; default off. */
    @Volatile var highResolutionAdaptivePreview: Boolean = false
    /**
     * Clean group restart with [desiredLensId] as the initial sensor.
     * Used when that sensor is spent in this session (removed earlier)
     * or died after being re-added; not a runtime failure and not an
     * unsupported verdict unless the restart itself fails or deaths
     * repeat. MainActivity rebinds (or reconfigures under the GL hold
     * while recording) at the current destination zoom.
     */
    @Volatile var onAdaptiveRestartNeeded:
        ((desiredLensId: String, reason: String) -> Unit)? = null
    val adaptiveActive: Boolean get() = adaptiveStatus.active
    val adaptiveLensIds: List<String>
        get() = adaptiveLenses.map { it.id }
            .ifEmpty { adaptiveStatus.activeLensIds }
    val adaptiveDisplayedLensId: String? get() = adaptiveStatus.displayedLensId
    val adaptiveStillReady: Boolean
        get() = adaptiveActive && adaptiveStatus.stillCaptureReady &&
            (adaptiveStillReaders.containsKey(adaptiveStatus.displayedLensId) ||
                adaptiveStillReaders.containsKey(ADAPTIVE_LOGICAL_JPEG_KEY))

    private var adaptiveDevices: Map<String, CameraDevice> = emptyMap()
    private var adaptiveSessions: Map<String, CameraCaptureSession> = emptyMap()
    private var adaptiveBuilders: Map<String, CaptureRequest.Builder> = emptyMap()
    private var adaptiveLensDeviceIds: Map<String, String> = emptyMap()
    @Volatile private var adaptiveLenses: List<CameraLens> = emptyList()
    private var adaptiveStillReaders: Map<String, ImageReader> = emptyMap()
    private var adaptiveSurfaces: Map<String, Surface> = emptyMap()
    @Volatile private var adaptiveTargetLensIds: Set<String> = emptySet()
    @Volatile private var adaptiveVisibleLensId: String? = null
    @Volatile private var adaptivePrewarmLensId: String? = null
    @Volatile private var adaptivePrewarmFps: Float = 0f
    @Volatile private var adaptivePrewarmLatencyMs: Long = -1L
    @Volatile private var adaptiveLastZoom: Float = 1f
    @Volatile private var adaptiveLastDestinationZoom: Float = 1f
    @Volatile private var adaptiveGroupRevealedAtMs: Long = 0L
    @Volatile private var adaptiveSwapGeneration: Long = 0L
    private val adaptiveSwapMutex = Mutex()
    private val adaptiveRebindMutex = Mutex()
    private val adaptiveSwapCoordinator = AdaptiveSwapCoordinator()
    private val adaptiveSwapRetryGate = AdaptiveSwapRetryGate()
    /** Automatic retry after a true swap failure's backoff expires. */
    @Volatile private var adaptiveSwapRetryJob: Job? = null
    private val adaptiveRecoveryDedupe = AdaptiveRecoveryDedupe()
    @Volatile private var adaptiveTeardownInFlight: Boolean = false
    @Volatile private var adaptiveRecoveryInFlight: Boolean = false
    /** Sensors removed from targets in this session: never re-added. */
    @Volatile private var adaptiveSpentLensIds: Set<String> = emptySet()
    private val adaptiveTargetChurnGate = AdaptiveTargetChurnGate(
        AdaptiveVisibleTargetPolicy.config
    )
    private var adaptivePendingTargetChange: Runnable? = null
    @Volatile private var adaptiveRestartPending = false
    private var adaptivePendingRestart: Runnable? = null
    private var adaptiveLastSensorDeathAtMs = 0L
    private var adaptiveCleanRestartCount = 0
    private var adaptiveSensorDeathCount = 0
    private val adaptiveFailureRecoveryTriggered = mutableSetOf<String>()
    /** Logical zoom ratio leaving every group lens at native FOV. */
    @Volatile private var adaptiveLogicalZoomRatio = 1f
    private var adaptiveStreamSizes: Map<String, Size> = emptyMap()
    private val adaptiveEffectiveFactors = mutableMapOf<String, Float>()
    private val adaptiveSensorFovCache =
        mutableMapOf<String, AdaptiveSensorFov?>()
    private var adaptiveDisplayedSwitchAtMs: Long = 0L
    private var adaptiveTargetAddedAtMs: MutableMap<String, Long> =
        mutableMapOf()
    private var adaptiveTargetBaselineFrames: MutableMap<String, Long> =
        mutableMapOf()
    private var adaptiveLastGlStatus: GlAdaptivePipelineStatus? = null
    private var adaptiveOldTargetRemoval: Runnable? = null
    private val adaptiveTargetCoalescer = AdaptiveTargetCoalescer()
    private val adaptiveTargetReissues = mutableMapOf<String, Int>()
    private var adaptiveTargetWatchdog: Runnable? = null
    private data class AdaptiveInactiveCheck(
        val removedAtMs: Long,
        var baselineFrames: Long = -1L,
        var reported: Boolean = false
    )
    private val adaptiveInactiveChecks =
        mutableMapOf<String, AdaptiveInactiveCheck>()
    private var adaptiveCurrentCacheKey: AdaptiveCacheKey? = null
    private var adaptiveCurrentUnsupportedKey: String? = null
    private var adaptivePrewarmLowSinceMs: Long = 0L
    @Volatile private var adaptiveSingleTargetSinceMs: Long = 0L
    private val adaptiveTargetLock = Any()
    private var adaptiveDiscovery: AdaptiveDiscovery? = null
    private var adaptivePlan: AdaptivePlan? = null
    private var adaptiveAttemptResults: List<String> = emptyList()
    private val adaptiveCache = AdaptiveAttemptCache()
    @Volatile private var adaptiveReconfiguring = false
    /** Pair changes queued/running, including waiting on the rebind mutex. */
    private val adaptivePairChangeCount = AtomicInteger(0)
    /**
     * Serializes an adaptive still capture against a non-recording
     * pair rebind: a shutter press during the change queues behind
     * it, and a capture already running finishes before sessions
     * close. Neither ordering can silently lose the shot.
     */
    private val adaptiveStillCaptureGate = Mutex()
    /** Last accepted/active status, retained across pause/close. */
    @Volatile private var lastActiveAdaptiveStatus: AdaptiveEngineStatus? = null
    @Volatile private var lastAdaptivePerformance: List<String> = emptyList()
    @Volatile private var adaptiveLifecyclePaused = false
    private var adaptiveAcceptedAtMs = 0L
    private var adaptiveLowPerformanceSinceMs = 0L
    private var adaptiveLastPerformanceLogMs = 0L
    private var adaptiveCpuTicks = -1L
    private var adaptiveCpuSampleMs = 0L
    private var adaptiveCpuPercent = -1f
    private data class AdaptiveBindContext(
        val preview: Surface?,
        val cfg: VideoConfig,
        val modeName: String,
        val effectiveLenses: List<CameraLens>,
        val originalCameraId: String?,
        val torch: Boolean,
        val enableStillCapture: Boolean,
        val stillAspect: Float,
        val highResolutionPreview: Boolean = false
    )
    private var adaptiveBindContext: AdaptiveBindContext? = null
    private var adaptiveCacheLoaded = false
    @Volatile private var adaptiveGeneration = 0L
    private val adaptiveScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var adaptiveAcceptanceJob: Job? = null
    @Volatile private var adaptiveAcceptanceGeneration = 0L
    @Volatile private var adaptiveAcceptancePending = false
    @Volatile private var adaptiveHighResolutionDowngradeInFlight = false
    @Volatile private var adaptiveSwapInFlight = false
    private var adaptiveCurrentAttempt: AdaptiveAttempt? = null
    private var adaptiveCurrentVariant: AdaptiveStreamVariant? = null
    private data class AdaptiveAcceptanceContext(
        val attempt: AdaptiveAttempt,
        val lenses: List<CameraLens>,
        val desired: CameraLens,
        val variant: AdaptiveStreamVariant,
        val cfg: VideoConfig,
        val modeName: String,
        val cacheKey: AdaptiveCacheKey,
        val unsupportedKey: String,
        val preserveRecording: Boolean,
        val previousPartnerLensId: String? = null
    )

    private fun adaptiveCachePrefs() =
        context.getSharedPreferences("adaptive_multi_camera_cache", Context.MODE_PRIVATE)

    private fun loadAdaptiveCache() {
        if (adaptiveCacheLoaded) return
        adaptiveCacheLoaded = true
        try {
            val encoded = adaptiveCachePrefs()
                .getStringSet("entries", emptySet())?.toSet().orEmpty()
            // Only v2 (visible-target) entries decode; v1 failures
            // from the all-sensors-streaming schema are dropped here
            // and overwritten on the next save.
            val imported = adaptiveCache.importPersistent(
                encoded, SystemClock.elapsedRealtime()
            )
            if (imported < encoded.size) saveAdaptiveCache()
        } catch (_: Exception) {}
    }

    private fun adaptiveUnsupportedKey(
        modeName: String,
        cfg: VideoConfig,
        enableStillCapture: Boolean
    ): String = AdaptiveUnsupportedPolicy.key(
        fingerprint = Build.FINGERPRINT ?: "",
        appVersion = BuildConfig.VERSION_NAME,
        modeName = modeName +
            "|highPreview=$highResolutionAdaptivePreview",
        // Resolution in the unsupported key is the first pair-stream
        // size actually attempted (1080p only with the experimental
        // option in Photo/Video, otherwise stable 720p/smaller), not
        // the encoder output size. Toggling the option therefore does
        // not replay an unsupported verdict recorded without it.
        resolution = AdaptivePerformancePolicy.previewVariantSizes(
            highResolutionPreview = highResolutionAdaptivePreview,
            modeName = modeName,
            enableStillCapture = enableStillCapture,
            exact = AdaptiveStreamSize(
                cfg.recordSize.width, cfg.recordSize.height
            ),
            commonSizes = listOf(
                AdaptiveStreamSize(1920, 1080),
                AdaptiveStreamSize(1280, 720),
                AdaptiveStreamSize(
                    cfg.recordSize.width, cfg.recordSize.height
                )
            )
        ).firstOrNull(),
        fps = cfg.targetFps,
        stillCapture = enableStillCapture
    )

    private fun markAdaptiveUnsupported(key: String, reason: String) {
        try {
            adaptiveCachePrefs().edit()
                .putString(key, reason)
                .putString(
                    "unsupported_latest",
                    "${Build.FINGERPRINT ?: ""}|${BuildConfig.VERSION_NAME}|$reason"
                )
                .apply()
        } catch (_: Exception) {}
        Log.w(tag, "Adaptive unsupported remembered key=$key reason=$reason")
    }

    private fun clearAdaptiveUnsupported(key: String?) {
        try {
            val edit = adaptiveCachePrefs().edit()
                .remove("unsupported_latest")
            if (key != null) edit.remove(key)
            edit.apply()
        } catch (_: Exception) {}
    }

    /**
     * Persistent unsupported reason for Settings, or null. Only a
     * marker recorded by this build fingerprint + app version counts;
     * an update retries the experiment automatically.
     */
    fun adaptiveUnsupportedReason(): String? {
        return try {
            val raw = adaptiveCachePrefs()
                .getString("unsupported_latest", null) ?: return null
            val parts = raw.split("|", limit = 3)
            if (parts.size < 3) return null
            if (parts[0] != (Build.FINGERPRINT ?: "") ||
                parts[1] != BuildConfig.VERSION_NAME
            ) {
                null
            } else {
                parts[2]
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveAdaptiveCache() {
        try {
            adaptiveCachePrefs().edit()
                .putStringSet(
                    "entries",
                    adaptiveCache.exportPersistent(SystemClock.elapsedRealtime()).toSet()
                )
                .apply()
        } catch (_: Exception) {}
    }

    /** Actual normal-Video file dimensions for [cfg] (portrait file). */
    private fun adaptiveSavedVideoSize(
        modeName: String,
        cfg: VideoConfig
    ): Size? {
        if (!modeName.equals("VIDEO", true)) return null
        val width = cfg.recordSize.height
        val height = if (videoAspect43) {
            (width * 4 / 3) / 2 * 2
        } else {
            cfg.recordSize.width
        }
        return Size(width, height)
    }

    private fun publishAdaptiveStatus(status: AdaptiveEngineStatus) {
        adaptiveStatus = status
        if (status.active) lastActiveAdaptiveStatus = status
        try { onAdaptiveStatus?.invoke(status) } catch (_: Exception) {}
    }

    /**
     * Lifecycle pause: invalidate any in-flight adaptive bind
     * immediately (generation bump), before the caller's bind mutex
     * queue reaches closeAll. Without this a bind that was opening a
     * group when ON_PAUSE arrived could finish afterwards and keep
     * the engine running in background with a stale displayed source.
     */
    fun noteAdaptiveLifecyclePaused() {
        adaptiveLifecyclePaused = true
        // A non-recording pair-change hold never survives pause.
        // While recording the hold keeps feeding the file until
        // teardown/finalization ends it.
        if (!recording) gl.endAdaptiveHold()
        val generation = ++adaptiveGeneration
        Log.i(
            tag,
            "Adaptive lifecycle paused generation=$generation " +
                "active=${adaptiveStatus.active} " +
                "displayed=${adaptiveStatus.displayedLensId} " +
                "sourceFps=${adaptiveStatus.sourceFps} " +
                "frameAgeMs=${adaptiveStatus.frameAgeMs}"
        )
    }

    fun noteAdaptiveLifecycleResumed() {
        adaptiveLifecyclePaused = false
        Log.i(
            tag,
            "Adaptive lifecycle resumed generation=$adaptiveGeneration " +
                "lastActive=${lastActiveAdaptiveStatus?.describe()}"
        )
    }

    /**
     * Explicit user retry: clear every cached adaptive outcome
     * (timeout/busy/configure/unsupported, including a remembered
     * 1920x1080 -> 1280x720 pair/mode downgrade) so the next bind
     * really re-attempts the groups instead of replaying failures.
     */
    fun clearAdaptiveCache() {
        loadAdaptiveCache()
        adaptiveCache.clear()
        saveAdaptiveCache()
        try {
            val prefs = adaptiveCachePrefs()
            val edit = prefs.edit()
            prefs.all.keys
                .filter { it.startsWith("unsupported") }
                .forEach { edit.remove(it) }
            edit.apply()
        } catch (_: Exception) {}
        adaptiveSwapRetryJob?.cancel()
        adaptiveSwapRetryJob = null
        adaptiveSwapRetryGate.recordSuccess()
        adaptiveLastSensorDeathAtMs = 0L
        adaptiveCleanRestartCount = 0
        adaptiveSensorDeathCount = 0
        adaptiveSpentLensIds = emptySet()
        Log.i(tag, "Adaptive cache cleared by explicit retry")
    }

    fun adaptiveDiagnosticsJson(): String {
        val discovery = adaptiveDiscovery ?: AdaptiveMultiCamera.discover(manager)
        val plan = adaptivePlan
        val notes = discovery.notes + plan?.notes.orEmpty() +
            listOf(
                "attemptResults=${adaptiveAttemptResults.joinToString("; ")}",
                "cacheEntries=${adaptiveCache.size()}",
                "targetLensIds=${adaptiveTargetLensIds.joinToString(",")}",
                "prewarmLensId=$adaptivePrewarmLensId " +
                    "prewarmFps=${"%.1f".format(adaptivePrewarmFps)} " +
                    "prewarmLatencyMs=$adaptivePrewarmLatencyMs",
                "unsupported=${adaptiveUnsupportedReason()}",
                "spentLensIds=${adaptiveSpentLensIds.joinToString(",")}",
                "cleanRestarts=$adaptiveCleanRestartCount " +
                    "sensorDeaths=$adaptiveSensorDeathCount " +
                    "restartPending=$adaptiveRestartPending",
                "stableGroupV3=PRIVATE SurfaceTexture/OES first, " +
                    "YUV_420_888 fallback; every group sensor targeted " +
                    "from the first frame, no target add/remove in use; " +
                    "colour and fps proof required for every sensor",
                "partnerDiagnostic=" +
                    (lastAdaptivePartnerDiagnosticSummary ?: "not run")
            )
        // engineStatus is the last *active* group even when the
        // camera is currently closed/paused; currentEngineStatus says
        // what is true right now. Exporting only the current status
        // used to report "original method" for an accepted group
        // whenever diagnostics were read after close.
        return discovery.copy(notes = notes).diagnostics(
            plan,
            engineStatus = lastActiveAdaptiveStatus?.describe()
                ?: adaptiveStatus.describe(),
            currentEngineStatus = adaptiveStatus.describe(),
            performance = lastAdaptivePerformance
        ).toJson()
    }

    // -----------------------------------------------------------------
    // Partner-swap diagnostic (Settings, multi-camera on only).
    //
    // This is deliberately not a bind path: it closes the app camera,
    // opens the real main/ultra-wide/tele IDs directly at PRIVATE
    // 1280x720, and measures four partner replacement sequences five
    // times in each direction. A keeps the main session streaming.
    // B closes only the main session (its device stays open) before
    // opening the new partner, then reconfigures both sessions.
    // D opens all three devices before configuring any session,
    // empties the old partner session and configures the already
    // open new partner. E closes the old partner, empties the main
    // session, opens the new partner and reconfigures both. D/E
    // restart from zero for every trial, including after errors.
    // The caller restores the normal camera afterwards in all paths.
    // -----------------------------------------------------------------

    private class PartnerDiagnosticException(
        val step: String,
        val errorCode: Int?,
        detail: String
    ) : Exception(detail)

    private class PartnerDiagnosticCallback(
        val id: String
    ) : CameraDevice.StateCallback() {
        @Volatile var openedDevice: CameraDevice? = null
        @Volatile var openedAtMs: Long = 0L
        @Volatile var closedAtMs: Long = 0L
        @Volatile var errorCode: Int? = null
        @Volatile var disconnected: Boolean = false

        override fun onOpened(camera: CameraDevice) {
            openedDevice = camera
            openedAtMs = SystemClock.elapsedRealtime()
        }

        override fun onDisconnected(camera: CameraDevice) {
            disconnected = true
            try { camera.close() } catch (_: Exception) {}
        }

        override fun onError(camera: CameraDevice, error: Int) {
            errorCode = error
            try { camera.close() } catch (_: Exception) {}
        }

        override fun onClosed(camera: CameraDevice) {
            closedAtMs = SystemClock.elapsedRealtime()
        }
    }

    private data class PartnerDiagnosticStream(
        val lens: CameraLens,
        val callback: PartnerDiagnosticCallback,
        var device: CameraDevice?,
        var session: CameraCaptureSession?,
        val surface: Surface
    )

    private data class PartnerDiagnosticState(
        val mainLens: CameraLens,
        var main: PartnerDiagnosticStream?,
        var partner: PartnerDiagnosticStream?,
        /** D only: third device open, deliberately unconfigured. */
        var standby: PartnerDiagnosticStream? = null,
        val setupStepsMs: Map<String, Long> = emptyMap()
    )

    private data class PartnerDiagnosticSwapResult(
        val plan: AdaptivePartnerDiagnosticSwap,
        val success: Boolean,
        val stepsMs: Map<String, Long>,
        val totalMs: Long,
        val mainMaxFrameGapMs: Long,
        val partnerColour: AdaptivePartnerDiagnosticColour,
        val mainColour: AdaptivePartnerDiagnosticColour,
        val partnerMeanRgb: List<Float>,
        val mainMeanRgb: List<Float>,
        val errorStep: String? = null,
        val errorCode: Int? = null,
        val errorDetail: String? = null
    )

    /** Null when the diagnostic can run; otherwise the exact reason. */
    fun adaptivePartnerDiagnosticUnavailableReason(
        lenses: List<CameraLens>
    ): String? {
        if (destroyed.get()) return "engine destroyed"
        if (recording || recorder != null || logRecorder != null) {
            return "recording active"
        }
        if (adaptiveLifecyclePaused) return "lifecycle paused"
        val openableIds = try {
            manager.cameraIdList.toSet()
        } catch (e: Exception) {
            return "cameraIdList failed: ${e.message}"
        }
        val selected = AdaptivePartnerDiagnosticPolicy.selectLenses(
            lenses, openableIds
        ) ?: return "directly openable main/ultra-wide/tele lenses " +
            "not found in effective lenses=" +
            lenses.map { "${it.id}:${it.type}:${it.opticalZoomFactor}" } +
            " openable=$openableIds"
        val wanted = Size(
            AdaptivePartnerDiagnosticPolicy.STREAM_WIDTH,
            AdaptivePartnerDiagnosticPolicy.STREAM_HEIGHT
        )
        for (lens in listOf(selected.first, selected.second, selected.third)) {
            val privateSizes = streamSizesByFormat(
                lens.id, ImageFormat.PRIVATE
            )
            if (wanted !in privateSizes) {
                return "lens ${lens.id} does not advertise PRIVATE " +
                    "${wanted.width}x${wanted.height}; sizes=" +
                    privateSizes.joinToString(",") {
                        "${it.width}x${it.height}"
                    }
            }
        }
        return null
    }

    suspend fun runAdaptivePartnerDiagnostic(
        lenses: List<CameraLens>,
        onProgress: (String) -> Unit = {}
    ): String = adaptiveRebindMutex.withLock {
        runAdaptivePartnerDiagnosticLocked(lenses, onProgress)
    }

    private suspend fun runAdaptivePartnerDiagnosticLocked(
        lenses: List<CameraLens>,
        onProgress: (String) -> Unit
    ): String {
        fun log(line: String, progress: Boolean = false) {
            Log.i(tag, "PartnerDiagnostic $line")
            if (progress) {
                try { onProgress(line) } catch (_: Exception) {}
            }
        }
        val unavailable = adaptivePartnerDiagnosticUnavailableReason(lenses)
        if (unavailable != null) {
            val summary = "Partner diagnostic unavailable: $unavailable"
            lastAdaptivePartnerDiagnosticSummary = summary
            log(summary, progress = true)
            return summary
        }
        val selected = AdaptivePartnerDiagnosticPolicy.selectLenses(
            lenses, manager.cameraIdList.toSet()
        )!!
        val mainLens = selected.first
        val ultraWideLens = selected.second
        val teleLens = selected.third
        val header = "PRIVATE " +
            "${AdaptivePartnerDiagnosticPolicy.STREAM_WIDTH}x" +
            "${AdaptivePartnerDiagnosticPolicy.STREAM_HEIGHT} " +
            "main=${mainLens.id}(${mainLens.opticalZoomFactor}x) " +
            "ultraWide=${ultraWideLens.id}" +
            "(${ultraWideLens.opticalZoomFactor}x) " +
            "tele=${teleLens.id}(${teleLens.opticalZoomFactor}x) " +
            "stepTimeoutMs=" +
            AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
        log("start $header", progress = true)

        val results = mutableListOf<PartnerDiagnosticSwapResult>()
        val notes = mutableListOf<String>()
        var currentState: PartnerDiagnosticState? = null
        var abortRemaining = false
        try {
            val appIds = (
                adaptiveDevices.keys +
                    listOfNotNull(device?.id, cameraId, logicalParentId)
                ).distinct()
            appIds.forEach { deviceClosedAtMs.remove(it) }
            val closeAppStartedAt = SystemClock.elapsedRealtime()
            closeAll()
            adaptiveTeardownInFlight = true
            val diagnosticIds = listOf(
                mainLens.id, ultraWideLens.id, teleLens.id
            )
            val closeAppDeadline = closeAppStartedAt +
                AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
            while (SystemClock.elapsedRealtime() < closeAppDeadline) {
                val appClosed = appIds.all {
                    deviceClosedAtMs.containsKey(it) || it !in busy
                }
                val diagnosticAvailable =
                    diagnosticIds.none { it in busy }
                if (appClosed && diagnosticAvailable) break
                kotlinx.coroutines.delay(10L)
            }
            val closeAppMs =
                SystemClock.elapsedRealtime() - closeAppStartedAt
            val appClosedIds = appIds.filter {
                deviceClosedAtMs.containsKey(it)
            }
            val stillBusy = diagnosticIds.filter { it in busy }
            log(
                "closeAppCamera success=${stillBusy.isEmpty()} " +
                    "elapsedMs=$closeAppMs appIds=$appIds " +
                    "onClosedIds=$appClosedIds stillBusy=$stillBusy"
            )
            if (stillBusy.isNotEmpty()) {
                notes += "closeAppCamera timeout stillBusy=$stillBusy"
                abortRemaining = true
            }
            if (!abortRemaining && !gl.ensureStarted()) {
                notes += "GL pipeline did not start"
                abortRemaining = true
            }
            if (!abortRemaining) {
                setNativeZoom(false)
                gl.setDisplayMag(1f)
                val plans = AdaptivePartnerDiagnosticPolicy.plans(
                    ultraWideLens.id, teleLens.id
                )
                for (method in AdaptivePartnerDiagnosticMethod.entries) {
                    if (abortRemaining) break
                    val methodPlans = plans.filter { it.method == method }
                    if (AdaptivePartnerDiagnosticPolicy
                            .restartsFromZero(method)
                    ) {
                        // D/E: every trial starts from zero and runs
                        // even when an earlier trial failed. Setup
                        // failure is a result for that trial, never
                        // a reason to skip the remaining directions.
                        for (plan in methodPlans) {
                            if (destroyed.get() ||
                                adaptiveLifecyclePaused
                            ) {
                                notes += "${method.name} aborted " +
                                    "destroyed=${destroyed.get()} " +
                                    "lifecyclePaused=" +
                                    "$adaptiveLifecyclePaused"
                                abortRemaining = true
                                break
                            }
                            val trialStartedAt =
                                SystemClock.elapsedRealtime()
                            val initialPartner =
                                if (plan.fromPartnerId == teleLens.id) {
                                    teleLens
                                } else {
                                    ultraWideLens
                                }
                            val targetPartner =
                                if (plan.toPartnerId == teleLens.id) {
                                    teleLens
                                } else {
                                    ultraWideLens
                                }
                            var state: PartnerDiagnosticState? = null
                            try {
                                state = setupPartnerDiagnostic(
                                    mainLens, initialPartner, method,
                                    ::log,
                                    standbyLens = if (method ==
                                        AdaptivePartnerDiagnosticMethod
                                            .D_ALL_DEVICES_OPEN_EMPTY_PARTNER_SESSION
                                    ) targetPartner else null
                                )
                                currentState = state
                                val result = swapPartnerDiagnostic(
                                    state, plan, ultraWideLens,
                                    teleLens, ::log
                                )
                                results += result
                                log(
                                    partnerDiagnosticSwapLine(result),
                                    progress = true
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: PartnerDiagnosticException) {
                                val result = PartnerDiagnosticSwapResult(
                                    plan = plan,
                                    success = false,
                                    stepsMs = state?.setupStepsMs
                                        .orEmpty(),
                                    totalMs = SystemClock
                                        .elapsedRealtime() - trialStartedAt,
                                    mainMaxFrameGapMs = 0L,
                                    partnerColour =
                                        AdaptivePartnerDiagnosticColour
                                            .UNKNOWN,
                                    mainColour =
                                        AdaptivePartnerDiagnosticColour
                                            .UNKNOWN,
                                    partnerMeanRgb = emptyList(),
                                    mainMeanRgb = emptyList(),
                                    errorStep = e.step,
                                    errorCode = e.errorCode,
                                    errorDetail = e.message
                                )
                                results += result
                                log(
                                    partnerDiagnosticSwapLine(result),
                                    progress = true
                                )
                            } catch (e: Exception) {
                                val result = PartnerDiagnosticSwapResult(
                                    plan = plan,
                                    success = false,
                                    stepsMs = state?.setupStepsMs
                                        .orEmpty(),
                                    totalMs = SystemClock
                                        .elapsedRealtime() - trialStartedAt,
                                    mainMaxFrameGapMs = 0L,
                                    partnerColour =
                                        AdaptivePartnerDiagnosticColour
                                            .UNKNOWN,
                                    mainColour =
                                        AdaptivePartnerDiagnosticColour
                                            .UNKNOWN,
                                    partnerMeanRgb = emptyList(),
                                    mainMeanRgb = emptyList(),
                                    errorStep = "exception",
                                    errorCode = null,
                                    errorDetail =
                                        "${e.javaClass.simpleName}:" +
                                            "${e.message}"
                                )
                                results += result
                                log(
                                    partnerDiagnosticSwapLine(result),
                                    progress = true
                                )
                            } finally {
                                state?.let { trialState ->
                                    val cleanup =
                                        cleanupPartnerDiagnostic(
                                            trialState, ::log
                                        )
                                    if (currentState === trialState) {
                                        currentState = null
                                    }
                                    if (!cleanup.first) {
                                        notes += "${method.name} " +
                                            "#${plan.iteration} " +
                                            "${plan.fromPartnerId}->" +
                                            "${plan.toPartnerId} cleanup " +
                                            "failed: ${cleanup.second}; " +
                                            "next trial restarts from zero"
                                        log(notes.last(), progress = true)
                                    }
                                }
                            }
                            kotlinx.coroutines.delay(250L)
                        }
                        continue
                    }
                    val state = try {
                        setupPartnerDiagnostic(
                            mainLens, ultraWideLens, method, ::log
                        )
                    } catch (e: PartnerDiagnosticException) {
                        notes += "${method.name} setup failed " +
                            "step=${e.step} errorCode=${e.errorCode} " +
                            "detail=${e.message}"
                        log(notes.last(), progress = true)
                        null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        notes += "${method.name} setup failed " +
                            "step=exception errorCode=null " +
                            "detail=${e.javaClass.simpleName}:${e.message}"
                        log(notes.last(), progress = true)
                        null
                    }
                    if (state == null) continue
                    currentState = state
                    try {
                        for (plan in methodPlans) {
                            val result = swapPartnerDiagnostic(
                                state, plan, ultraWideLens, teleLens, ::log
                            )
                            results += result
                            log(
                                partnerDiagnosticSwapLine(result),
                                progress = true
                            )
                            if (!result.success) break
                            kotlinx.coroutines.delay(250L)
                        }
                    } finally {
                        val cleanup = cleanupPartnerDiagnostic(state, ::log)
                        currentState = null
                        if (!cleanup.first) {
                            notes += "${method.name} cleanup failed: " +
                                cleanup.second
                            abortRemaining = true
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            notes += "cancelled"
            throw e
        } catch (e: Exception) {
            notes += "diagnostic exception " +
                "${e.javaClass.simpleName}:${e.message}"
            Log.w(tag, "PartnerDiagnostic failed", e)
        } finally {
            currentState?.let { state ->
                withContext(NonCancellable) {
                    cleanupPartnerDiagnostic(state, ::log)
                }
                currentState = null
            }
            try {
                withContext(NonCancellable) {
                    withTimeoutOrNull(
                        AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
                    ) {
                        gl.awaitClearAdaptiveSources()
                    }
                }
            } catch (_: Exception) {}
            gl.setAdaptiveProofSource(null)
        }
        val summary = partnerDiagnosticSummary(header, results, notes)
        lastAdaptivePartnerDiagnosticSummary = summary
        summary.lineSequence().forEach { log("summary $it") }
        try { onProgress(summary) } catch (_: Exception) {}
        return summary
    }

    private fun partnerDiagnosticConfig(lens: CameraLens) =
        GlAdaptiveSourceConfig(
            id = lens.id,
            lensFactor = lens.opticalZoomFactor,
            sensorOrientationDegrees = sensorOrientationOf(lens.id),
            width = AdaptivePartnerDiagnosticPolicy.STREAM_WIDTH,
            height = AdaptivePartnerDiagnosticPolicy.STREAM_HEIGHT,
            kind = GlAdaptiveSourceKind.OES
        )

    private suspend fun awaitPartnerDiagnosticCondition(
        step: String,
        errorCode: () -> Int? = { null },
        condition: () -> Boolean
    ): Long {
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt +
            AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
        while (true) {
            if (condition()) {
                return SystemClock.elapsedRealtime() - startedAt
            }
            if (destroyed.get() || adaptiveLifecyclePaused) {
                throw PartnerDiagnosticException(
                    step, errorCode(),
                    "aborted destroyed=${destroyed.get()} " +
                        "lifecyclePaused=$adaptiveLifecyclePaused"
                )
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw PartnerDiagnosticException(
                    step, errorCode(),
                    "timeout after " +
                        "${AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS}ms"
                )
            }
            kotlinx.coroutines.delay(5L)
        }
    }

    private suspend fun openPartnerDiagnosticDevice(
        lens: CameraLens,
        step: String
    ): Pair<PartnerDiagnosticCallback, CameraDevice> {
        val callback = PartnerDiagnosticCallback(lens.id)
        val startedAt = SystemClock.elapsedRealtime()
        try {
            @Suppress("MissingPermission")
            manager.openCamera(lens.id, callback, handler)
        } catch (e: Exception) {
            throw PartnerDiagnosticException(
                step, null,
                "openCamera ${lens.id} threw " +
                    "${e.javaClass.simpleName}:${e.message}"
            )
        }
        try {
            awaitPartnerDiagnosticCondition(
                step, { callback.errorCode }
            ) {
                callback.openedDevice != null ||
                    callback.errorCode != null ||
                    callback.disconnected ||
                    callback.closedAtMs > 0L
            }
        } catch (e: PartnerDiagnosticException) {
            // A timed-out open may still complete later; close it if it
            // does so it cannot leak into the restored app camera.
            if (callback.openedDevice == null &&
                callback.closedAtMs == 0L
            ) {
                handler.postDelayed({
                    try { callback.openedDevice?.close() }
                    catch (_: Exception) {}
                }, 0L)
            }
            throw e
        }
        val opened = callback.openedDevice
        if (opened == null || callback.errorCode != null ||
            callback.disconnected
        ) {
            // Wait for onClosed after an open error/disconnect so the
            // next sequence does not race HAL teardown.
            try {
                awaitPartnerDiagnosticCondition(
                    step + "OnClosed", { callback.errorCode }
                ) { callback.closedAtMs > 0L }
            } catch (_: PartnerDiagnosticException) {}
            throw PartnerDiagnosticException(
                step, callback.errorCode,
                "camera ${lens.id} did not open " +
                    "errorCode=${callback.errorCode} " +
                    "disconnected=${callback.disconnected} " +
                    "onClosedMs=" +
                    "${if (callback.closedAtMs > 0L) callback.closedAtMs - startedAt else -1L} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - startedAt}"
            )
        }
        deviceOpenedAtMs[lens.id] = callback.openedAtMs
        return callback to opened
    }

    private fun partnerDiagnosticOutput(surface: Surface, lensId: String) =
        OutputConfiguration(surface).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                adaptiveStreamUseCase(
                    lensId,
                    CameraMetadata
                        .SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW.toLong()
                )?.let { useCase ->
                    try { setStreamUseCase(useCase) }
                    catch (_: Exception) {}
                }
            }
        }

    private suspend fun configurePartnerDiagnosticSession(
        stream: PartnerDiagnosticStream,
        step: String
    ): Long {
        val dev = stream.device ?: throw PartnerDiagnosticException(
            step, null, "device ${stream.lens.id} is not open"
        )
        var configured: CameraCaptureSession? = null
        var configureFailed = false
        val startedAt = SystemClock.elapsedRealtime()
        try {
            dev.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(
                        partnerDiagnosticOutput(
                            stream.surface, stream.lens.id
                        )
                    ),
                    { command -> handler.post(command) },
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(
                            session: CameraCaptureSession
                        ) {
                            configured = session
                        }

                        override fun onConfigureFailed(
                            session: CameraCaptureSession
                        ) {
                            configureFailed = true
                            try { session.close() }
                            catch (_: Exception) {}
                        }
                    }
                )
            )
        } catch (e: Exception) {
            throw PartnerDiagnosticException(
                step, stream.callback.errorCode,
                "createCaptureSession ${stream.lens.id} threw " +
                    "${e.javaClass.simpleName}:${e.message}"
            )
        }
        awaitPartnerDiagnosticCondition(
            step, { stream.callback.errorCode }
        ) {
            configured != null || configureFailed ||
                stream.callback.errorCode != null ||
                stream.callback.disconnected ||
                stream.callback.closedAtMs > 0L
        }
        val session = configured
        if (session == null || configureFailed) {
            throw PartnerDiagnosticException(
                step, stream.callback.errorCode,
                "session configure failed id=${stream.lens.id} " +
                    "errorCode=${stream.callback.errorCode} " +
                    "disconnected=${stream.callback.disconnected}"
            )
        }
        stream.session = session
        return SystemClock.elapsedRealtime() - startedAt
    }

    /**
     * Empty-session step (D old partner / E main): configuring an
     * empty output list closes the current session and releases its
     * surfaces while the device stays open. Await the real
     * onConfigured/onConfigureFailed callback, bounded by the same
     * 3 s step timeout; the empty session becomes the stream's
     * session so cleanup/configure replace it coherently.
     */
    private suspend fun configureEmptyPartnerDiagnosticSession(
        stream: PartnerDiagnosticStream,
        step: String
    ): Long {
        val dev = stream.device ?: throw PartnerDiagnosticException(
            step, null, "device ${stream.lens.id} is not open"
        )
        var configured: CameraCaptureSession? = null
        var configureFailed = false
        val startedAt = SystemClock.elapsedRealtime()
        try {
            dev.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    emptyList(),
                    { command -> handler.post(command) },
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(
                            session: CameraCaptureSession
                        ) {
                            configured = session
                        }

                        override fun onConfigureFailed(
                            session: CameraCaptureSession
                        ) {
                            configureFailed = true
                            try { session.close() }
                            catch (_: Exception) {}
                        }
                    }
                )
            )
        } catch (e: Exception) {
            throw PartnerDiagnosticException(
                step, stream.callback.errorCode,
                "createCaptureSession(emptyList) ${stream.lens.id} " +
                    "threw ${e.javaClass.simpleName}:${e.message}"
            )
        }
        awaitPartnerDiagnosticCondition(
            step, { stream.callback.errorCode }
        ) {
            configured != null || configureFailed ||
                stream.callback.errorCode != null ||
                stream.callback.disconnected ||
                stream.callback.closedAtMs > 0L
        }
        val session = configured
        if (session == null || configureFailed) {
            throw PartnerDiagnosticException(
                step, stream.callback.errorCode,
                "empty session configure failed id=${stream.lens.id} " +
                    "errorCode=${stream.callback.errorCode} " +
                    "disconnected=${stream.callback.disconnected}"
            )
        }
        stream.session = session
        return SystemClock.elapsedRealtime() - startedAt
    }

    private fun stopPartnerDiagnosticRepeating(
        stream: PartnerDiagnosticStream,
        step: String
    ): Long {
        val session = stream.session ?: throw PartnerDiagnosticException(
            step, stream.callback.errorCode,
            "session ${stream.lens.id} is not configured"
        )
        val startedAt = SystemClock.elapsedRealtime()
        try {
            session.stopRepeating()
        } catch (e: Exception) {
            throw PartnerDiagnosticException(
                step, stream.callback.errorCode,
                "stopRepeating ${stream.lens.id} threw " +
                    "${e.javaClass.simpleName}:${e.message}"
            )
        }
        return SystemClock.elapsedRealtime() - startedAt
    }

    private fun startPartnerDiagnosticRepeating(
        stream: PartnerDiagnosticStream,
        step: String
    ): Long {
        val dev = stream.device ?: throw PartnerDiagnosticException(
            step, null, "device ${stream.lens.id} is not open"
        )
        val session = stream.session ?: throw PartnerDiagnosticException(
            step, null, "session ${stream.lens.id} is not configured"
        )
        val startedAt = SystemClock.elapsedRealtime()
        try {
            val builder = dev.createCaptureRequest(
                CameraDevice.TEMPLATE_PREVIEW
            )
            builder.addTarget(stream.surface)
            builder.set(
                CaptureRequest.CONTROL_MODE,
                CaptureRequest.CONTROL_MODE_AUTO
            )
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            val fpsRanges = try {
                manager.getCameraCharacteristics(stream.lens.id)
                    .get(
                        CameraCharacteristics
                            .CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                    )?.toList().orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
            val fpsRange = fpsRanges.firstOrNull {
                it.lower == 30 && it.upper == 30
            } ?: fpsRanges.firstOrNull {
                it.lower <= 30 && it.upper >= 30
            }
            if (fpsRange != null) {
                builder.set(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f)
            }
            session.setRepeatingRequest(
                builder.build(),
                object : CameraCaptureSession.CaptureCallback() {},
                handler
            )
        } catch (e: Exception) {
            throw PartnerDiagnosticException(
                step, stream.callback.errorCode,
                "setRepeatingRequest ${stream.lens.id} threw " +
                    "${e.javaClass.simpleName}:${e.message}"
            )
        }
        return SystemClock.elapsedRealtime() - startedAt
    }

    private suspend fun waitPartnerDiagnosticFirstFrame(
        lensId: String,
        baselineFrameCount: Long,
        step: String,
        errorCode: () -> Int? = { null }
    ): Long = awaitPartnerDiagnosticCondition(step, errorCode) {
        val source = gl.adaptiveStatus().sources
            .firstOrNull { it.id == lensId }
        source != null &&
            source.receivedFrameCount > baselineFrameCount &&
            source.uploadedFrameCount > 0L
    }

    private suspend fun classifyPartnerDiagnosticColour(
        lensId: String
    ): Pair<AdaptivePartnerDiagnosticColour, List<Float>> {
        var proof = gl.adaptiveColourProof()
        repeat(3) {
            kotlinx.coroutines.delay(90L)
            proof = gl.adaptiveColourProof()
        }
        val source = gl.adaptiveStatus().sources
            .firstOrNull { it.id == lensId }
        val meanRgb = source?.meanRgb.orEmpty()
        val colour = AdaptivePartnerDiagnosticPolicy.classifyColour(
            meanRgb,
            greenDetected = source?.greenDetected == true ||
                lensId in proof.greenSourceIds
        )
        return colour to meanRgb
    }

    private suspend fun closePartnerDiagnosticStream(
        stream: PartnerDiagnosticStream,
        step: String,
        closeDevice: Boolean = true
    ): Long {
        val startedAt = SystemClock.elapsedRealtime()
        try { stream.session?.stopRepeating() } catch (_: Exception) {}
        try { stream.session?.close() } catch (_: Exception) {}
        stream.session = null
        if (!closeDevice) {
            return SystemClock.elapsedRealtime() - startedAt
        }
        if (stream.callback.closedAtMs == 0L) {
            try { stream.device?.close() } catch (_: Exception) {}
            awaitPartnerDiagnosticCondition(
                step, { stream.callback.errorCode }
            ) { stream.callback.closedAtMs > 0L }
            deviceClosedAtMs[stream.lens.id] =
                stream.callback.closedAtMs
        }
        stream.device = null
        return SystemClock.elapsedRealtime() - startedAt
    }

    private suspend fun cleanupPartnerDiagnostic(
        state: PartnerDiagnosticState,
        log: (String, Boolean) -> Unit
    ): Pair<Boolean, String> {
        val errors = mutableListOf<String>()
        val partner = state.partner
        state.partner = null
        if (partner != null) {
            try {
                val ms = closePartnerDiagnosticStream(
                    partner, "cleanupPartnerOnClosed"
                )
                log(
                    "cleanup partner=${partner.lens.id} " +
                        "onClosedMs=$ms errorCode=" +
                        "${partner.callback.errorCode}",
                    false
                )
            } catch (e: Exception) {
                errors += "partner ${partner.lens.id}: ${e.message}"
            }
        }
        val standby = state.standby
        state.standby = null
        if (standby != null) {
            try {
                val ms = closePartnerDiagnosticStream(
                    standby, "cleanupStandbyOnClosed"
                )
                log(
                    "cleanup standby=${standby.lens.id} " +
                        "onClosedMs=$ms errorCode=" +
                        "${standby.callback.errorCode}",
                    false
                )
            } catch (e: Exception) {
                errors += "standby ${standby.lens.id}: ${e.message}"
            }
        }
        val main = state.main
        state.main = null
        if (main != null) {
            try {
                val ms = closePartnerDiagnosticStream(
                    main, "cleanupMainOnClosed"
                )
                log(
                    "cleanup main=${main.lens.id} onClosedMs=$ms " +
                        "errorCode=${main.callback.errorCode}",
                    false
                )
            } catch (e: Exception) {
                errors += "main ${main.lens.id}: ${e.message}"
            }
        }
        gl.setAdaptiveProofSource(null)
        val cleared = try {
            withTimeoutOrNull(
                AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
            ) {
                gl.awaitClearAdaptiveSources()
                true
            } ?: false
        } catch (e: Exception) {
            errors += "clear GL sources: ${e.message}"
            false
        }
        if (!cleared) errors += "clear GL sources timeout"
        return errors.isEmpty() to errors.joinToString("; ")
    }

    private suspend fun setupPartnerDiagnostic(
        mainLens: CameraLens,
        partnerLens: CameraLens,
        method: AdaptivePartnerDiagnosticMethod,
        log: (String, Boolean) -> Unit,
        standbyLens: CameraLens? = null
    ): PartnerDiagnosticState {
        val steps = LinkedHashMap<String, Long>()
        var state: PartnerDiagnosticState? = null
        try {
            val glStartedAt = SystemClock.elapsedRealtime()
            val surfaces = withTimeoutOrNull(
                AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
            ) {
                gl.awaitAdaptiveSources(
                    listOfNotNull(
                        partnerDiagnosticConfig(mainLens),
                        partnerDiagnosticConfig(partnerLens),
                        standbyLens?.let { partnerDiagnosticConfig(it) }
                    ),
                    mainLens.id
                )
            } ?: throw PartnerDiagnosticException(
                "setupGlSources", null, "timeout"
            )
            steps["setupGlSources"] =
                SystemClock.elapsedRealtime() - glStartedAt
            val expectedSurfaces = if (standbyLens == null) 2 else 3
            if (surfaces.size != expectedSurfaces) {
                throw PartnerDiagnosticException(
                    "setupGlSources", null,
                    "expected $expectedSurfaces surfaces, " +
                        "got ${surfaces.keys}"
                )
            }
            // Android concurrent sequence: open every device before
            // configuring any session. D opens main, initial partner
            // and standby partner first; only main + initial partner
            // are configured below, standby stays unconfigured.
            val mainOpenStartedAt = SystemClock.elapsedRealtime()
            val mainOpened = openPartnerDiagnosticDevice(
                mainLens, "setupOpenMain"
            )
            steps["setupOpenMain"] =
                SystemClock.elapsedRealtime() - mainOpenStartedAt
            val mainStream = PartnerDiagnosticStream(
                mainLens, mainOpened.first, mainOpened.second, null,
                surfaces.getValue(mainLens.id)
            )
            state = PartnerDiagnosticState(
                mainLens, mainStream, null, setupStepsMs = steps
            )
            val partnerOpenStartedAt = SystemClock.elapsedRealtime()
            val partnerOpened = openPartnerDiagnosticDevice(
                partnerLens, "setupOpenPartner"
            )
            steps["setupOpenPartner"] =
                SystemClock.elapsedRealtime() - partnerOpenStartedAt
            val partnerStream = PartnerDiagnosticStream(
                partnerLens, partnerOpened.first, partnerOpened.second,
                null, surfaces.getValue(partnerLens.id)
            )
            state.partner = partnerStream
            if (standbyLens != null) {
                val standbyOpenStartedAt =
                    SystemClock.elapsedRealtime()
                val standbyOpened = openPartnerDiagnosticDevice(
                    standbyLens, "setupOpenStandby"
                )
                steps["setupOpenStandby"] =
                    SystemClock.elapsedRealtime() - standbyOpenStartedAt
                state.standby = PartnerDiagnosticStream(
                    standbyLens, standbyOpened.first,
                    standbyOpened.second, null,
                    surfaces.getValue(standbyLens.id)
                )
                log(
                    "${method.name} setup standbyOpen=" +
                        "${standbyLens.id} configured=false " +
                        "openStandbyMs=${steps["setupOpenStandby"]}",
                    false
                )
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val supported = try {
                    val configs = listOf(mainStream, partnerStream)
                        .associate { stream ->
                            stream.lens.id to SessionConfiguration(
                                SessionConfiguration.SESSION_REGULAR,
                                listOf(
                                    partnerDiagnosticOutput(
                                        stream.surface, stream.lens.id
                                    )
                                ),
                                { command -> handler.post(command) },
                                object :
                                    CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(
                                        session: CameraCaptureSession
                                    ) {}
                                    override fun onConfigureFailed(
                                        session: CameraCaptureSession
                                    ) {}
                                }
                            )
                        }
                    manager.isConcurrentSessionConfigurationSupported(
                        configs
                    )
                } catch (e: Exception) {
                    log(
                        "${method.name} setup concurrentSupported=" +
                            "error:${e.javaClass.simpleName}:${e.message}",
                        false
                    )
                    null
                }
                if (supported != null) {
                    log(
                        "${method.name} setup concurrentSupported=" +
                            "$supported main=${mainLens.id} " +
                            "partner=${partnerLens.id}",
                        false
                    )
                }
            }
            steps["setupConfigureMain"] = configurePartnerDiagnosticSession(
                mainStream, "setupConfigureMain"
            )
            steps["setupConfigurePartner"] =
                configurePartnerDiagnosticSession(
                    partnerStream, "setupConfigurePartner"
                )
            steps["setupStartMain"] = startPartnerDiagnosticRepeating(
                mainStream, "setupStartMain"
            )
            steps["setupStartPartner"] = startPartnerDiagnosticRepeating(
                partnerStream, "setupStartPartner"
            )
            steps["setupFirstFrameMain"] = waitPartnerDiagnosticFirstFrame(
                mainLens.id, 0L, "setupFirstFrameMain"
            ) { mainStream.callback.errorCode }
            steps["setupFirstFramePartner"] =
                waitPartnerDiagnosticFirstFrame(
                    partnerLens.id, 0L, "setupFirstFramePartner"
                ) { partnerStream.callback.errorCode }
            val mainColour = classifyPartnerDiagnosticColour(mainLens.id)
            val partnerColour =
                classifyPartnerDiagnosticColour(partnerLens.id)
            gl.requestAdaptiveSource(mainLens.id)
            gl.endAdaptiveColourProofHold()
            val displayed = gl.awaitKeepAdaptiveDisplayed(mainLens.id)
            log(
                "${method.name} setup success=true main=${mainLens.id} " +
                    "partner=${partnerLens.id} " +
                    "standby=${standbyLens?.id} stepsMs=$steps " +
                    "mainColour=${mainColour.first} " +
                    "mainMeanRgb=${mainColour.second} " +
                    "partnerColour=${partnerColour.first} " +
                    "partnerMeanRgb=${partnerColour.second} " +
                    "mainDisplayed=$displayed",
                true
            )
            if (!displayed) {
                throw PartnerDiagnosticException(
                    "setupMainDisplayed", mainStream.callback.errorCode,
                    "main ${mainLens.id} could not become displayed"
                )
            }
            kotlinx.coroutines.delay(250L)
            return state
        } catch (e: Exception) {
            state?.let { cleanupPartnerDiagnostic(it, log) }
                ?: run {
                    try {
                        withTimeoutOrNull(
                            AdaptivePartnerDiagnosticPolicy.STEP_TIMEOUT_MS
                        ) { gl.awaitClearAdaptiveSources() }
                    } catch (_: Exception) {}
                }
            throw e
        }
    }

    private suspend fun <T> withPartnerDiagnosticMainGap(
        mainLensId: String,
        maxGapMs: AtomicLong,
        block: suspend () -> T
    ): T = coroutineScope {
        val initialArrivalNs = gl.adaptiveStatus().sources
            .firstOrNull { it.id == mainLensId }
            ?.lastFrameArrivalElapsedNs ?: 0L
        val monitor = async(Dispatchers.Default) {
            var lastArrivalNs = if (initialArrivalNs > 0L) {
                initialArrivalNs
            } else {
                SystemClock.elapsedRealtimeNanos()
            }
            while (isActive) {
                val arrivalNs = gl.adaptiveStatus().sources
                    .firstOrNull { it.id == mainLensId }
                    ?.lastFrameArrivalElapsedNs ?: 0L
                val nowNs = SystemClock.elapsedRealtimeNanos()
                if (arrivalNs > lastArrivalNs) {
                    val gapMs =
                        (arrivalNs - lastArrivalNs) / 1_000_000L
                    maxGapMs.updateAndGet { current ->
                        maxOf(current, gapMs)
                    }
                    lastArrivalNs = arrivalNs
                } else {
                    val gapMs =
                        (nowNs - lastArrivalNs) / 1_000_000L
                    maxGapMs.updateAndGet { current ->
                        maxOf(current, gapMs)
                    }
                }
                kotlinx.coroutines.delay(10L)
            }
        }
        try {
            block()
        } finally {
            val arrivalNs = gl.adaptiveStatus().sources
                .firstOrNull { it.id == mainLensId }
                ?.lastFrameArrivalElapsedNs ?: 0L
            if (arrivalNs > initialArrivalNs && initialArrivalNs > 0L) {
                // The monitor normally records this interval; this
                // final sample covers a frame arriving just as the
                // partner first-frame step completes.
                val lastGapMs = maxGapMs.get()
                if (lastGapMs == 0L) {
                    maxGapMs.set(
                        (arrivalNs - initialArrivalNs) / 1_000_000L
                    )
                }
            }
            monitor.cancel()
        }
    }

    private suspend fun swapPartnerDiagnostic(
        state: PartnerDiagnosticState,
        plan: AdaptivePartnerDiagnosticSwap,
        ultraWideLens: CameraLens,
        teleLens: CameraLens,
        log: (String, Boolean) -> Unit
    ): PartnerDiagnosticSwapResult {
        val steps = LinkedHashMap<String, Long>()
        if (AdaptivePartnerDiagnosticPolicy.restartsFromZero(plan.method)) {
            // D/E trial result carries its fresh setup steps too.
            steps.putAll(state.setupStepsMs)
        }
        val startedAt = SystemClock.elapsedRealtime()
        val maxGapMs = AtomicLong(0L)
        var partnerColour = AdaptivePartnerDiagnosticColour.UNKNOWN
        var mainColour = AdaptivePartnerDiagnosticColour.UNKNOWN
        var partnerMeanRgb: List<Float> = emptyList()
        var mainMeanRgb: List<Float> = emptyList()
        val toLens = if (plan.toPartnerId == teleLens.id) {
            teleLens
        } else {
            ultraWideLens
        }
        return try {
            val mainStream = state.main ?: throw PartnerDiagnosticException(
                "swapState", null, "main stream missing"
            )
            val oldPartner = state.partner
                ?: throw PartnerDiagnosticException(
                    "swapState", null, "partner stream missing"
                )
            if (oldPartner.lens.id != plan.fromPartnerId) {
                throw PartnerDiagnosticException(
                    "swapState", null,
                    "expected partner ${plan.fromPartnerId}, " +
                        "actual ${oldPartner.lens.id}"
                )
            }
            val mainBaselineFrameCount = gl.adaptiveStatus().sources
                .firstOrNull { it.id == state.mainLens.id }
                ?.receivedFrameCount ?: 0L
            withPartnerDiagnosticMainGap(
                state.mainLens.id, maxGapMs
            ) {
                when (plan.method) {
                    AdaptivePartnerDiagnosticMethod
                        .D_ALL_DEVICES_OPEN_EMPTY_PARTNER_SESSION -> {
                        // Main keeps streaming. Old partner: stop
                        // repeating, empty session (device stays
                        // open), then configure/start the standby
                        // partner that was opened in setup.
                        val standby = state.standby
                            ?: throw PartnerDiagnosticException(
                                "swapState", null,
                                "standby stream missing for D"
                            )
                        if (standby.lens.id != plan.toPartnerId) {
                            throw PartnerDiagnosticException(
                                "swapState", null,
                                "expected standby ${plan.toPartnerId}, " +
                                    "actual ${standby.lens.id}"
                            )
                        }
                        gl.setAdaptiveProofSource(plan.toPartnerId)
                        steps["stopPartnerRepeating"] =
                            stopPartnerDiagnosticRepeating(
                                oldPartner, "stopPartnerRepeating"
                            )
                        steps["emptyPartnerSession"] =
                            configureEmptyPartnerDiagnosticSession(
                                oldPartner, "emptyPartnerSession"
                            )
                        state.partner = standby
                        state.standby = oldPartner
                        steps["configurePartner"] =
                            configurePartnerDiagnosticSession(
                                standby, "configurePartner"
                            )
                        steps["startPartner"] =
                            startPartnerDiagnosticRepeating(
                                standby, "startPartner"
                            )
                        steps["firstFramePartner"] =
                            waitPartnerDiagnosticFirstFrame(
                                plan.toPartnerId, 0L,
                                "firstFramePartner"
                            ) { standby.callback.errorCode }
                        steps["firstFrameMain"] =
                            waitPartnerDiagnosticFirstFrame(
                                state.mainLens.id,
                                mainBaselineFrameCount,
                                "firstFrameMain"
                            ) { mainStream.callback.errorCode }
                    }
                    AdaptivePartnerDiagnosticMethod
                        .E_EMPTY_MAIN_SESSION_BEFORE_OPEN -> {
                        // Close old partner device and await
                        // onClosed, empty the main session (main
                        // device stays open), open new partner,
                        // then reconfigure main + new partner.
                        steps["closePartnerOnClosed"] =
                            closePartnerDiagnosticStream(
                                oldPartner, "closePartnerOnClosed"
                            )
                        state.partner = null
                        steps["emptyMainSession"] =
                            configureEmptyPartnerDiagnosticSession(
                                mainStream, "emptyMainSession"
                            )
                        val openStartedAt =
                            SystemClock.elapsedRealtime()
                        val opened = openPartnerDiagnosticDevice(
                            toLens, "openPartner"
                        )
                        steps["openPartner"] =
                            SystemClock.elapsedRealtime() - openStartedAt
                        val replaceStartedAt =
                            SystemClock.elapsedRealtime()
                        val surface = withTimeoutOrNull(
                            AdaptivePartnerDiagnosticPolicy
                                .STEP_TIMEOUT_MS
                        ) {
                            gl.awaitReplaceAdaptiveSource(
                                removeSourceId = plan.fromPartnerId,
                                config = partnerDiagnosticConfig(toLens),
                                keepDisplayedSourceId = state.mainLens.id
                            )
                        } ?: throw PartnerDiagnosticException(
                            "replaceGlSource", null,
                            "timeout replacing ${plan.fromPartnerId} " +
                                "with ${plan.toPartnerId}"
                        )
                        steps["replaceGlSource"] =
                            SystemClock.elapsedRealtime() -
                                replaceStartedAt
                        gl.setAdaptiveProofSource(plan.toPartnerId)
                        val newPartner = PartnerDiagnosticStream(
                            toLens, opened.first, opened.second,
                            null, surface
                        )
                        state.partner = newPartner
                        steps["configureMain"] =
                            configurePartnerDiagnosticSession(
                                mainStream, "configureMain"
                            )
                        steps["configurePartner"] =
                            configurePartnerDiagnosticSession(
                                newPartner, "configurePartner"
                            )
                        steps["startMain"] =
                            startPartnerDiagnosticRepeating(
                                mainStream, "startMain"
                            )
                        steps["startPartner"] =
                            startPartnerDiagnosticRepeating(
                                newPartner, "startPartner"
                            )
                        steps["firstFramePartner"] =
                            waitPartnerDiagnosticFirstFrame(
                                plan.toPartnerId, 0L,
                                "firstFramePartner"
                            ) { newPartner.callback.errorCode }
                        steps["firstFrameMain"] =
                            waitPartnerDiagnosticFirstFrame(
                                state.mainLens.id,
                                mainBaselineFrameCount,
                                "firstFrameMain"
                            ) { mainStream.callback.errorCode }
                    }
                    AdaptivePartnerDiagnosticMethod.A_MAIN_STREAMING,
                    AdaptivePartnerDiagnosticMethod
                        .B_MAIN_SESSION_CLOSED -> {
                        steps["closePartnerOnClosed"] =
                            closePartnerDiagnosticStream(
                                oldPartner, "closePartnerOnClosed"
                            )
                        state.partner = null
                        val replaceStartedAt =
                            SystemClock.elapsedRealtime()
                        val surface = withTimeoutOrNull(
                            AdaptivePartnerDiagnosticPolicy
                                .STEP_TIMEOUT_MS
                        ) {
                            gl.awaitReplaceAdaptiveSource(
                                removeSourceId = plan.fromPartnerId,
                                config = partnerDiagnosticConfig(toLens),
                                keepDisplayedSourceId = state.mainLens.id
                            )
                        } ?: throw PartnerDiagnosticException(
                            "replaceGlSource", null,
                            "timeout replacing ${plan.fromPartnerId} " +
                                "with ${plan.toPartnerId}"
                        )
                        steps["replaceGlSource"] =
                            SystemClock.elapsedRealtime() -
                                replaceStartedAt
                        gl.setAdaptiveProofSource(plan.toPartnerId)
                        if (plan.method ==
                            AdaptivePartnerDiagnosticMethod
                                .B_MAIN_SESSION_CLOSED
                        ) {
                            steps["closeMainSession"] =
                                closePartnerDiagnosticStream(
                                    mainStream, "closeMainSession",
                                    closeDevice = false
                                )
                        }
                        val openStartedAt =
                            SystemClock.elapsedRealtime()
                        val opened = openPartnerDiagnosticDevice(
                            toLens, "openPartner"
                        )
                        steps["openPartner"] =
                            SystemClock.elapsedRealtime() - openStartedAt
                        val newPartner = PartnerDiagnosticStream(
                            toLens, opened.first, opened.second,
                            null, surface
                        )
                        state.partner = newPartner
                        if (plan.method ==
                            AdaptivePartnerDiagnosticMethod
                                .B_MAIN_SESSION_CLOSED
                        ) {
                            steps["configureMain"] =
                                configurePartnerDiagnosticSession(
                                    mainStream, "configureMain"
                                )
                        }
                        steps["configurePartner"] =
                            configurePartnerDiagnosticSession(
                                newPartner, "configurePartner"
                            )
                        if (plan.method ==
                            AdaptivePartnerDiagnosticMethod
                                .B_MAIN_SESSION_CLOSED
                        ) {
                            steps["startMain"] =
                                startPartnerDiagnosticRepeating(
                                    mainStream, "startMain"
                                )
                        }
                        steps["startPartner"] =
                            startPartnerDiagnosticRepeating(
                                newPartner, "startPartner"
                            )
                        steps["firstFramePartner"] =
                            waitPartnerDiagnosticFirstFrame(
                                plan.toPartnerId, 0L,
                                "firstFramePartner"
                            ) { newPartner.callback.errorCode }
                        if (plan.method ==
                            AdaptivePartnerDiagnosticMethod
                                .B_MAIN_SESSION_CLOSED
                        ) {
                            steps["firstFrameMain"] =
                                waitPartnerDiagnosticFirstFrame(
                                    state.mainLens.id,
                                    mainBaselineFrameCount,
                                    "firstFrameMain"
                                ) { mainStream.callback.errorCode }
                        }
                    }
                }
            }
            val colourStartedAt = SystemClock.elapsedRealtime()
            val partnerClassified =
                classifyPartnerDiagnosticColour(plan.toPartnerId)
            partnerColour = partnerClassified.first
            partnerMeanRgb = partnerClassified.second
            val mainClassified =
                classifyPartnerDiagnosticColour(state.mainLens.id)
            mainColour = mainClassified.first
            mainMeanRgb = mainClassified.second
            steps["colourSample"] =
                SystemClock.elapsedRealtime() - colourStartedAt
            gl.requestAdaptiveSource(state.mainLens.id)
            gl.awaitKeepAdaptiveDisplayed(state.mainLens.id)
            gl.setAdaptiveProofSource(null)
            PartnerDiagnosticSwapResult(
                plan = plan,
                success = true,
                stepsMs = steps,
                totalMs = SystemClock.elapsedRealtime() - startedAt,
                mainMaxFrameGapMs = maxGapMs.get(),
                partnerColour = partnerColour,
                mainColour = mainColour,
                partnerMeanRgb = partnerMeanRgb,
                mainMeanRgb = mainMeanRgb
            )
        } catch (e: CancellationException) {
            gl.setAdaptiveProofSource(null)
            throw e
        } catch (e: PartnerDiagnosticException) {
            gl.setAdaptiveProofSource(null)
            PartnerDiagnosticSwapResult(
                plan = plan,
                success = false,
                stepsMs = steps,
                totalMs = SystemClock.elapsedRealtime() - startedAt,
                mainMaxFrameGapMs = maxGapMs.get(),
                partnerColour = partnerColour,
                mainColour = mainColour,
                partnerMeanRgb = partnerMeanRgb,
                mainMeanRgb = mainMeanRgb,
                errorStep = e.step,
                errorCode = e.errorCode,
                errorDetail = e.message
            )
        } catch (e: Exception) {
            gl.setAdaptiveProofSource(null)
            PartnerDiagnosticSwapResult(
                plan = plan,
                success = false,
                stepsMs = steps,
                totalMs = SystemClock.elapsedRealtime() - startedAt,
                mainMaxFrameGapMs = maxGapMs.get(),
                partnerColour = partnerColour,
                mainColour = mainColour,
                partnerMeanRgb = partnerMeanRgb,
                mainMeanRgb = mainMeanRgb,
                errorStep = "exception",
                errorCode = null,
                errorDetail = "${e.javaClass.simpleName}:${e.message}"
            )
        }
    }

    private fun partnerDiagnosticSwapLine(
        result: PartnerDiagnosticSwapResult
    ): String {
        val method = AdaptivePartnerDiagnosticPolicy
            .methodLabel(result.plan.method)
        val direction = when (result.plan.direction) {
            AdaptivePartnerDiagnosticDirection.ULTRA_WIDE_TO_TELE ->
                "ultraWide->tele"
            AdaptivePartnerDiagnosticDirection.TELE_TO_ULTRA_WIDE ->
                "tele->ultraWide"
        }
        return "$method $direction #${result.plan.iteration} " +
            "partner=${result.plan.fromPartnerId}->" +
            "${result.plan.toPartnerId} success=${result.success} " +
            "totalMs=${result.totalMs} stepsMs=${result.stepsMs} " +
            "mainMaxFrameGapMs=${result.mainMaxFrameGapMs} " +
            "partnerColour=${result.partnerColour} " +
            "partnerMeanRgb=${result.partnerMeanRgb} " +
            "mainColour=${result.mainColour} " +
            "mainMeanRgb=${result.mainMeanRgb} " +
            "errorStep=${result.errorStep} " +
            "errorCode=${result.errorCode} " +
            "errorDetail=${result.errorDetail}"
    }

    private fun partnerDiagnosticSummary(
        header: String,
        results: List<PartnerDiagnosticSwapResult>,
        notes: List<String>
    ): String {
        fun avgMax(values: List<Long>): String =
            if (values.isEmpty()) {
                "n/a"
            } else {
                "${values.average().roundToInt()}/${values.max()}"
            }
        val lines = mutableListOf(
            "Partner diagnostic $header"
        )
        for (method in AdaptivePartnerDiagnosticMethod.entries) {
            val methodLabel = AdaptivePartnerDiagnosticPolicy
                .methodLabel(method)
            for (direction in
                AdaptivePartnerDiagnosticDirection.entries) {
                val group = results.filter {
                    it.plan.method == method &&
                        it.plan.direction == direction
                }
                val directionLabel = when (direction) {
                    AdaptivePartnerDiagnosticDirection.ULTRA_WIDE_TO_TELE ->
                        "ultraWide->tele"
                    AdaptivePartnerDiagnosticDirection.TELE_TO_ULTRA_WIDE ->
                        "tele->ultraWide"
                }
                fun stepValues(name: String) =
                    group.mapNotNull { it.stepsMs[name] }
                val errors = group.filter { !it.success }.joinToString(
                    ";"
                ) {
                    "#${it.plan.iteration}:${it.errorStep}:" +
                        "code=${it.errorCode}:${it.errorDetail}"
                }
                lines += "$methodLabel $directionLabel " +
                    "success=${group.count { it.success }}/" +
                    "${AdaptivePartnerDiagnosticPolicy.REPEATS_PER_DIRECTION} " +
                    "attempted=${group.size} " +
                    "closePartnerOnClosedAvgMaxMs=" +
                    "${avgMax(stepValues("closePartnerOnClosed"))} " +
                    "openPartnerAvgMaxMs=" +
                    "${avgMax(stepValues("openPartner"))} " +
                    "configurePartnerAvgMaxMs=" +
                    "${avgMax(stepValues("configurePartner"))} " +
                    "firstFramePartnerAvgMaxMs=" +
                    "${avgMax(stepValues("firstFramePartner"))} " +
                    (if (method ==
                        AdaptivePartnerDiagnosticMethod
                            .D_ALL_DEVICES_OPEN_EMPTY_PARTNER_SESSION
                    ) {
                        "setupOpenStandbyAvgMaxMs=" +
                            "${avgMax(stepValues("setupOpenStandby"))} " +
                            "stopPartnerRepeatingAvgMaxMs=" +
                            "${avgMax(stepValues("stopPartnerRepeating"))} " +
                            "emptyPartnerSessionAvgMaxMs=" +
                            "${avgMax(stepValues("emptyPartnerSession"))} " +
                            "firstFrameMainAvgMaxMs=" +
                            "${avgMax(stepValues("firstFrameMain"))} "
                    } else if (method ==
                        AdaptivePartnerDiagnosticMethod
                            .E_EMPTY_MAIN_SESSION_BEFORE_OPEN
                    ) {
                        "emptyMainSessionAvgMaxMs=" +
                            "${avgMax(stepValues("emptyMainSession"))} " +
                            "configureMainAvgMaxMs=" +
                            "${avgMax(stepValues("configureMain"))} " +
                            "firstFrameMainAvgMaxMs=" +
                            "${avgMax(stepValues("firstFrameMain"))} "
                    } else {
                        ""
                    }) +
                    (if (method ==
                        AdaptivePartnerDiagnosticMethod
                            .B_MAIN_SESSION_CLOSED
                    ) {
                        "closeMainSessionAvgMaxMs=" +
                            "${avgMax(stepValues("closeMainSession"))} " +
                            "configureMainAvgMaxMs=" +
                            "${avgMax(stepValues("configureMain"))} " +
                            "firstFrameMainAvgMaxMs=" +
                            "${avgMax(stepValues("firstFrameMain"))} "
                    } else {
                        ""
                    }) +
                    "totalAvgMaxMs=" +
                    "${avgMax(group.map { it.totalMs })} " +
                    "mainMaxFrameGapMs=" +
                    "${group.maxOfOrNull { it.mainMaxFrameGapMs } ?: -1L} " +
                    "partnerGreen=" +
                    "${group.count {
                        it.partnerColour ==
                            AdaptivePartnerDiagnosticColour.GREEN
                    }} " +
                    "partnerBlack=" +
                    "${group.count {
                        it.partnerColour ==
                            AdaptivePartnerDiagnosticColour.BLACK
                    }} " +
                    "partnerUnknown=" +
                    "${group.count {
                        it.partnerColour ==
                            AdaptivePartnerDiagnosticColour.UNKNOWN
                    }} " +
                    "mainGreen=" +
                    "${group.count {
                        it.mainColour ==
                            AdaptivePartnerDiagnosticColour.GREEN
                    }} " +
                    "mainBlack=" +
                    "${group.count {
                        it.mainColour ==
                            AdaptivePartnerDiagnosticColour.BLACK
                    }} " +
                    "errors=[${errors}]"
            }
        }
        if (notes.isNotEmpty()) {
            lines += "notes=${notes.joinToString("; ")}"
        }
        return lines.joinToString("\n")
    }

    private enum class AdaptiveStillMode { NONE, LOGICAL_JPEG, PHYSICAL_JPEG }

    private data class AdaptiveStreamVariant(
        val outputType: AdaptiveOutputType,
        val sizes: Map<String, Size>,
        val stillMode: AdaptiveStillMode
    ) {
        val withStillReaders: Boolean get() = stillMode != AdaptiveStillMode.NONE
        val streamSize: AdaptiveStreamSize?
            get() = sizes.values.firstOrNull()?.let {
                AdaptiveStreamSize(it.width, it.height)
            }
        val isHighResolutionPreview: Boolean
            get() = AdaptivePerformancePolicy
                .isHighResolutionPreviewSize(streamSize)
        val identity: String
            get() = outputType.name + ":" +
                sizes.entries.sortedBy { it.key }
                    .joinToString(",") { "${it.key}=${it.value.width}x${it.value.height}" } +
                when (stillMode) {
                    AdaptiveStillMode.NONE -> ""
                    AdaptiveStillMode.LOGICAL_JPEG -> "+logicalJPEG"
                    AdaptiveStillMode.PHYSICAL_JPEG -> "+physicalJPEG"
                }

        /**
         * Evidence order across strategies for one group size:
         * logical YUV pair + one logical JPEG is the Android-guaranteed
         * combination (one logical YUV/JPEG pair with the YUV stream
         * replaced by two physical YUV streams); concurrent PRIVATE is
         * the zero-copy independent-camera path; physical JPEG readers
         * per lens are last because field logs show that combination
         * serialising the HAL to about half rate.
         */
        fun rank(strategy: AdaptiveStrategy): Int = when {
            // Concurrent PRIVATE first: it is the field-proven ~30 fps
            // path. Logical-physical YUV (cached chroma-zero green on
            // Edge) is only a later fallback, never retried first.
            strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT &&
                outputType == AdaptiveOutputType.PRIVATE -> 0
            strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT -> 1
            strategy == AdaptiveStrategy.LOGICAL_PHYSICAL &&
                stillMode != AdaptiveStillMode.PHYSICAL_JPEG -> 2
            else -> 3
        }
    }

    private data class AdaptiveCandidate(
        val attempt: AdaptiveAttempt,
        val lenses: List<CameraLens>,
        val variant: AdaptiveStreamVariant
    )

    private fun adaptiveStreamVariants(
        attempt: AdaptiveAttempt,
        lenses: List<CameraLens>,
        cfg: VideoConfig,
        enableStillCapture: Boolean,
        candidatesById: Map<String, AdaptiveLensCandidate>,
        modeName: String = adaptiveBindContext?.modeName ?: ""
    ): List<AdaptiveStreamVariant> {
        // Stable pair stream is 1280x720 in Photo, Video and Live.
        // Only with the experimental high-resolution preview option
        // does Photo/Video first try a common 1920x1080 pair stream,
        // followed by 1280x720 for the same pair/mode. Transport is
        // concurrent PRIVATE only (logical-physical is not planned);
        // every variant must pass hidden repeated colour proof (or a
        // cached success for this exact variant) and every-sensor fps
        // acceptance in the stable all-targeted configuration.
        val variants = mutableListOf<AdaptiveStreamVariant>()
        for (outputType in AdaptiveTransportPolicy.outputTypes(attempt.strategy)) {
            val common = lenses.map { lens ->
                candidatesById[lens.id]?.sizesFor(outputType)?.toSet()
                    .orEmpty()
            }.reduceOrNull { acc, set -> acc.intersect(set) }.orEmpty()
            val streamSizes = AdaptivePerformancePolicy.previewVariantSizes(
                highResolutionPreview = highResolutionAdaptivePreview,
                modeName = modeName,
                enableStillCapture = enableStillCapture,
                exact = AdaptiveStreamSize(
                    cfg.recordSize.width, cfg.recordSize.height
                ),
                commonSizes = common
            )
            for (size in streamSizes) {
                val sizes = lenses.associate {
                    it.id to Size(size.width, size.height)
                }
                if (!enableStillCapture) {
                    variants += AdaptiveStreamVariant(
                        outputType, sizes, AdaptiveStillMode.NONE
                    )
                } else if (attempt.strategy ==
                    AdaptiveStrategy.LOGICAL_PHYSICAL
                ) {
                    variants += AdaptiveStreamVariant(
                        outputType, sizes, AdaptiveStillMode.LOGICAL_JPEG
                    )
                    variants += AdaptiveStreamVariant(
                        outputType, sizes, AdaptiveStillMode.PHYSICAL_JPEG
                    )
                } else {
                    variants += AdaptiveStreamVariant(
                        outputType, sizes, AdaptiveStillMode.PHYSICAL_JPEG
                    )
                }
            }
        }
        return variants.sortedWith(
            compareBy<AdaptiveStreamVariant> { it.rank(attempt.strategy) }
                .thenByDescending { it.streamSize?.pixels ?: 0L }
        )
    }

    private fun adaptiveFpsEvidence(
        attempt: AdaptiveAttempt,
        lenses: List<CameraLens>,
        variant: AdaptiveStreamVariant,
        fps: Int,
        candidatesById: Map<String, AdaptiveLensCandidate>
    ): String? {
        if (fps <= 30) return null
        val maxDurationNs = 1_000_000_000L / fps + 500_000L
        for (lens in lenses) {
            val size = variant.sizes[lens.id] ?: return "missing size ${lens.id}"
            val idsToCheck = listOfNotNull(attempt.logicalParentId, lens.id).distinct()
            var durationOk = false
            var aeOk = false
            for (id in idsToCheck) {
                try {
                    val c = manager.getCameraCharacteristics(id)
                    val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val duration = map?.getOutputMinFrameDuration(
                        variant.outputType.formatCode, size
                    ) ?: 0L
                    if (duration in 1..maxDurationNs) durationOk = true
                    val ranges = c.get(
                        CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                    ).orEmpty()
                    if (ranges.any { it.upper >= fps }) aeOk = true
                } catch (_: Exception) {}
            }
            if (!durationOk) {
                return "lens ${lens.id} ${size.width}x${size.height} " +
                    "min frame duration does not prove $fps fps"
            }
            if (!aeOk) return "lens ${lens.id} has no AE range reaching $fps fps"
        }
        return null
    }

    private fun adaptiveMandatoryOk(
        attempt: AdaptiveAttempt,
        lenses: List<CameraLens>,
        variant: AdaptiveStreamVariant,
        candidatesById: Map<String, AdaptiveLensCandidate>
    ): Boolean {
        if (attempt.strategy != AdaptiveStrategy.CONCURRENT_INDEPENDENT) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        for (lens in lenses) {
            val candidate = candidatesById[lens.id] ?: return false
            val combos = candidate.mandatoryConcurrentCombinations
            if (combos.isEmpty()) continue
            val size = variant.sizes[lens.id] ?: return false
            val ok = combos.any { combo ->
                combo.streams.any { stream ->
                    !stream.isInput &&
                        stream.formatCode == variant.outputType.formatCode &&
                        stream.sizes.any {
                            it.width == size.width && it.height == size.height
                        }
                }
            }
            // Mandatory combinations are a guarantee floor, not a ceiling:
            // isConcurrentSessionConfigurationSupported below is the
            // authoritative check for combinations beyond them. Only log.
            if (!ok) {
                Log.i(
                    tag,
                    "Adaptive concurrent lens ${lens.id} size " +
                        "${size.width}x${size.height} ${variant.outputType} is " +
                        "outside mandatory combinations; relying on " +
                        "isConcurrentSessionConfigurationSupported"
                )
            }
        }
        return true
    }

    private fun createAdaptiveStillReader(
        attempt: AdaptiveAttempt,
        lens: CameraLens
    ): ImageReader? {
        return try {
            val logicalSizes = attempt.logicalParentId?.let {
                streamSizesByFormat(it, ImageFormat.JPEG)
            }
            val physicalSizes = streamSizesByFormat(lens.id, ImageFormat.JPEG)
            val sizes = if (logicalSizes != null) {
                intersectSizes(logicalSizes, physicalSizes)
            } else physicalSizes
            if (sizes.isEmpty()) return null
            val matching = sizes.filter {
                abs(it.width.toFloat() / it.height - stillAspectRatio) <= 0.03f
            }
            val pool = matching.ifEmpty { sizes }
            val capMp = lensStill[lens.id]?.maxMegapixels ?: 0f
            val capped = if (capMp > 0f) {
                pool.filter {
                    it.width.toLong() * it.height <= capMp * 1_000_000f * 1.04f
                }.ifEmpty { pool }
            } else pool
            val size = capped.maxByOrNull { it.width.toLong() * it.height }
                ?: return null
            // One buffer per lens: three full-resolution JPEG readers
            // are part of the session combination whose bandwidth the
            // performance acceptance measures; maxImages=2 only added
            // reserved buffers. Capture is one still at a time.
            Log.i(
                tag,
                "Adaptive JPEG reader lens=${lens.id} " +
                    "${size.width}x${size.height} maxImages=1"
            )
            ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
        } catch (e: Exception) {
            Log.w(tag, "Adaptive JPEG reader unavailable lens=${lens.id}", e)
            null
        }
    }

    /**
     * The single logical JPEG reader for a logical-physical group.
     * Two physical YUV streams plus this one logical JPEG stream is
     * exactly the combination Android guarantees (a logical YUV+JPEG
     * pair with the YUV stream replaced by two equal physical YUV
     * streams). The previous combination — a full-resolution physical
     * JPEG reader per lens on top of the physical previews — is
     * outside that guarantee and field logs show the HAL serialising
     * it to roughly half the requested rate, which is the preview
     * delay users felt. Still capture requests the display zoom on
     * this reader, so framing matches the preview; the HAL selects
     * the sensor for that zoom as on the original logical route.
     */
    private fun createAdaptiveLogicalStillReader(
        attempt: AdaptiveAttempt,
        lenses: List<CameraLens>
    ): ImageReader? {
        val parentId = attempt.logicalParentId ?: return null
        return try {
            val sizes = streamSizesByFormat(parentId, ImageFormat.JPEG)
            if (sizes.isEmpty()) return null
            val matching = sizes.filter {
                abs(it.width.toFloat() / it.height - stillAspectRatio) <= 0.03f
            }
            val pool = matching.ifEmpty { sizes }
            val capMp = lenses.mapNotNull {
                lensStill[it.id]?.maxMegapixels
            }.filter { it > 0f }.maxOrNull() ?: 0f
            val capped = if (capMp > 0f) {
                pool.filter {
                    it.width.toLong() * it.height <= capMp * 1_000_000f * 1.04f
                }.ifEmpty { pool }
            } else pool
            val size = capped.maxByOrNull { it.width.toLong() * it.height }
                ?: return null
            Log.i(
                tag,
                "Adaptive logical JPEG reader parent=$parentId " +
                    "${size.width}x${size.height} maxImages=1"
            )
            ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
        } catch (e: Exception) {
            Log.w(tag, "Adaptive logical JPEG reader unavailable", e)
            null
        }
    }

    private suspend fun openAdaptiveDevice(
        id: String,
        timeoutMs: Long = 2_500L
    ): CameraDevice? =
        withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
            suspendCancellableCoroutine { cont ->
                try {
                    @Suppress("MissingPermission")
                    manager.openCamera(id, object : CameraDevice.StateCallback() {
                        override fun onOpened(camera: CameraDevice) {
                            deviceOpenedAtMs[id] =
                                SystemClock.elapsedRealtime()
                            if (cont.isActive) cont.resume(camera) else camera.close()
                        }
                        override fun onDisconnected(camera: CameraDevice) {
                            camera.close()
                            if (cont.isActive) {
                                cont.resume(null)
                            } else if (adaptiveActive &&
                                adaptiveDevices.values.any { it === camera }
                            ) {
                                val reason = "adaptive camera $id disconnected"
                                Log.w(tag, reason)
                                onAdaptiveFailure?.invoke(reason)
                            }
                        }
                        override fun onError(camera: CameraDevice, error: Int) {
                            camera.close()
                            Log.e(tag, "Adaptive camera $id error $error")
                            if (cont.isActive) {
                                cont.resume(null)
                            } else if (adaptiveActive &&
                                adaptiveDevices.values.any { it === camera }
                            ) {
                                onAdaptiveFailure?.invoke(
                                    "adaptive camera $id error $error"
                                )
                            }
                        }
                        override fun onClosed(camera: CameraDevice) {
                            deviceClosedAtMs[id] =
                                SystemClock.elapsedRealtime()
                            if (device === camera) device = null
                        }
                    }, handler)
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    @Volatile private var lastAdaptiveConfigureTimedOut = false
    private suspend fun createAdaptiveSession(
        dev: CameraDevice,
        sessionConfig: SessionConfiguration,
        timeoutMs: Long
    ): CameraCaptureSession? {
        lastAdaptiveConfigureTimedOut = false
        var callbackSeen = false
        val session = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            try {
                dev.createCaptureSession(
                    SessionConfiguration(
                        sessionConfig.sessionType,
                        sessionConfig.outputConfigurations,
                        { command -> handler.post(command) },
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                callbackSeen = true
                                if (cont.isActive) cont.resume(s) else s.close()
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                callbackSeen = true
                                try { s.close() } catch (_: Exception) {}
                                if (cont.isActive) cont.resume(null)
                            }
                        }
                    ).apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            try {
                                sessionConfig.sessionParameters?.let {
                                    setSessionParameters(it)
                                }
                            } catch (_: Exception) {}
                        }
                    }
                )
            } catch (e: Exception) {
                callbackSeen = true
                Log.w(tag, "Adaptive createCaptureSession failed", e)
                if (cont.isActive) cont.resume(null)
            }
        }
        }
        if (session == null) {
            // Distinguish a configure callback failure (deterministic)
            // from no callback at all within the timeout (temporary):
            // the caller records them in different cache classes.
            // withTimeoutOrNull returning null with the coroutine still
            // incomplete is the timeout case; a resumed null is not.
            lastAdaptiveConfigureTimedOut = !callbackSeen
        }
        return session
    }


    private fun adaptiveLogicalZoomRatioFor(
        lenses: List<CameraLens>,
        logicalParentId: String?
    ): Float {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            logicalParentId == null
        ) {
            return 1f
        }
        val range = try {
            manager.getCameraCharacteristics(logicalParentId)
                .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } catch (_: Exception) {
            null
        }
        return AdaptiveFovPolicy.logicalZoomRatioForGroup(
            lensFactors = lenses.map { it.zoomFactor },
            logicalMinZoom = range?.lower ?: lenses.minOf { it.zoomFactor },
            logicalMaxZoom = range?.upper ?: 1f
        )
    }

    private fun adaptiveSensorFov(lensId: String): AdaptiveSensorFov? =
        adaptiveSensorFovCache.getOrPut(lensId) {
            try {
                val c = manager.getCameraCharacteristics(lensId)
                val focal = c.get(
                    CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
                )?.firstOrNull { it > 0f } ?: return@getOrPut null
                val size = c.get(
                    CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE
                ) ?: return@getOrPut null
                val active = c.get(
                    CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE
                ) ?: return@getOrPut null
                AdaptiveSensorFov(
                    lensId = lensId, focalMm = focal,
                    sensorWidthMm = size.width,
                    sensorHeightMm = size.height,
                    activeWidth = active.width(),
                    activeHeight = active.height()
                )
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Verify per-sensor stream FOV from physical capture-result
     * metadata and feed the real effective factor to GL crop. This
     * catches a HAL that crops a physical stream differently from
     * the optical factor, so framing does not jump at a switch.
     */
    private fun updateAdaptiveEffectiveFactors(result: TotalCaptureResult) {
        if (!adaptiveActive || adaptiveLenses.isEmpty() ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        ) return
        val physicalResults = try {
            result.physicalCameraResults
        } catch (_: Exception) {
            return
        }
        if (physicalResults.isEmpty()) return
        val referenceLens = adaptiveLenses.minByOrNull {
            kotlin.math.abs(it.zoomFactor - 1f)
        } ?: return
        val reference = adaptiveSensorFov(referenceLens.id) ?: return
        for (lens in adaptiveLenses) {
            val physical = physicalResults[lens.id] ?: continue
            val crop = physical.get(CaptureResult.SCALER_CROP_REGION)
                ?: continue
            val zoom = if (Build.VERSION.SDK_INT >=
                Build.VERSION_CODES.R
            ) {
                physical.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f
            } else {
                1f
            }
            val stream = adaptiveStreamSizes[lens.id] ?: continue
            val sensor = adaptiveSensorFov(lens.id) ?: continue
            val effective = AdaptiveFovPolicy.effectiveFactor(
                sensor = sensor, reference = reference,
                cropWidth = crop.width(), cropHeight = crop.height(),
                physicalZoomRatio = zoom,
                streamWidth = stream.width, streamHeight = stream.height
            ) ?: continue
            val previous = adaptiveEffectiveFactors[lens.id]
            if (previous == null ||
                kotlin.math.abs(effective - previous) >
                    previous * 0.02f
            ) {
                adaptiveEffectiveFactors[lens.id] = effective
                Log.i(
                    tag,
                    "Adaptive FOV lens=${lens.id} optical=" +
                        "${lens.zoomFactor} effective=$effective " +
                        "crop=${crop.width()}x${crop.height()}@" +
                        "${crop.left},${crop.top} physicalZoom=$zoom " +
                        "logicalZoom=$adaptiveLogicalZoomRatio " +
                        "stream=${stream.width}x${stream.height} " +
                        "active=${sensor.activeWidth}x" +
                        "${sensor.activeHeight} focal=${sensor.focalMm}"
                )
                gl.setAdaptiveSourceEffectiveFactor(lens.id, effective)
            }
        }
    }

    private fun adaptiveRequestBuilder(
        dev: CameraDevice,
        deviceId: String,
        surfaces: List<Surface>,
        cfg: VideoConfig,
        logicalZoomRatio: Float = 1f
    ): CaptureRequest.Builder {
        val b = dev.createCaptureRequest(
            if (stillCaptureEnabled && !photoPreviewVideoStyle) {
                CameraDevice.TEMPLATE_PREVIEW
            } else CameraDevice.TEMPLATE_RECORD
        )
        surfaces.forEach(b::addTarget)
        if (cfg.aeFpsRangeAdvertised) {
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, cfg.fpsRange)
        }
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (stillCaptureEnabled) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            } else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
        )
        // Physical streams are FOV-matched to the logical stream,
        // clamped to each sensor's native FOV. Zoom ratio 1 therefore
        // crops the ultra-wide physical stream to the main FOV (0.6x
        // looked like 1x, then main at 1x de-zoomed). Requesting the
        // widest lens factor leaves UW full-FOV and main/tele clamped
        // to native full FOV; GL crops by displayZoom / lensFactor.
        // Concurrent independent devices are native at zoom 1.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, logicalZoomRatio)
        }
        if (torchOn) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        val previousCameraId = cameraId
        cameraId = deviceId
        try {
            applyProOptionsToBuilder(b)
        } finally {
            cameraId = previousCameraId
        }
        // applyProOptions may set AF mode from manual focus; restore the
        // continuous mode unless manual focus is really enabled.
        if (!manualFocusEnabled) {
            b.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (stillCaptureEnabled) {
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                } else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            )
        }
        return b
    }

    private suspend fun closeAdaptiveAttempt(
        devices: Map<String, CameraDevice>,
        sessions: Map<String, CameraCaptureSession>,
        readers: Map<String, ImageReader>,
        releaseWaitMs: Long = 900L
    ) {
        sessions.values.forEach { s ->
            try { s.stopRepeating() } catch (_: Exception) {}
            try { s.close() } catch (_: Exception) {}
        }
        readers.values.forEach { r ->
            try { r.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
            try { r.close() } catch (_: Exception) {}
        }
        devices.values.forEach { d ->
            try { d.close() } catch (_: Exception) {}
        }
        if (devices.isNotEmpty()) {
            // Wait briefly for the HAL to release the devices before the
            // next attempt / original route opens a camera.
            val ids = devices.keys
            if (releaseWaitMs > 0L) {
                withTimeoutOrNull(releaseWaitMs) {
                    while (ids.any { it in busy }) {
                        kotlinx.coroutines.delay(10)
                    }
                }
                kotlinx.coroutines.delay(40)
            }
        }
        try {
            withTimeoutOrNull(maxOf(200L, releaseWaitMs)) {
                gl.awaitClearAdaptiveSources()
            }
        } catch (_: Exception) {}
    }

    private fun recoverAdaptiveSensor(
        lensId: String,
        reason: String,
        sensorDied: Boolean
    ) {
        if (!adaptiveActive || adaptiveFailureNotified ||
            adaptiveReconfiguring
        ) return
        if (sensorDied) {
            adaptiveSensorDeathCount++
            adaptiveLastSensorDeathAtMs =
                SystemClock.elapsedRealtime()
        }
        // Stable-group death is not repaired by target churn or a
        // clean restart loop: restore the original route at once
        // and remember this group as unsupported until Retry/update.
        fallbackAdaptiveUnsupported(
            "$reason; stable adaptive group sensor $lensId failed, " +
                "original method restored"
        )
    }

    private fun forceAdaptiveRetry(reason: String) {
        val destination = adaptiveDestinationLensId()
            ?: adaptiveStatus.requestedLensId
            ?: adaptiveStatus.displayedLensId
        Log.w(tag, "FORCE adaptive: no original fallback; " +
            "retrying destination pair destination=$destination reason=$reason")
        publishAdaptiveStatus(adaptiveStatus.copy(
            fallbackReason = "FORCE adaptive retrying destination " +
                "pair $destination: $reason",
            unsupported = false
        ))
        if (destination == null) return
        adaptiveSwapRetryJob?.cancel()
        adaptiveSwapRetryJob = adaptiveScope.launch {
            kotlinx.coroutines.delay(1_000L)
            if (!forceAdaptiveMode || adaptiveTeardownInFlight ||
                adaptiveLifecyclePaused) return@launch
            try {
                swapAdaptivePartner(destination, adaptiveLastDestinationZoom)
            } catch (e: Exception) {
                Log.w(tag, "FORCE adaptive retry failed", e)
                if (forceAdaptiveMode) forceAdaptiveRetry(reason)
            }
        }
    }

    private fun fallbackAdaptiveUnsupported(reason: String) {
        if (forceAdaptiveMode) {
            forceAdaptiveRetry(reason)
            return
        }
        if (adaptiveFailureNotified) return
        adaptiveFailureNotified = true
        adaptiveRestartPending = false
        Log.w(tag, reason)
        adaptiveCurrentUnsupportedKey?.let { key ->
            markAdaptiveUnsupported(key, reason)
        }
        publishAdaptiveStatus(
            adaptiveStatus.copy(
                active = false, fallbackReason = reason,
                unsupported = true
            )
        )
        try { onAdaptiveFailure?.invoke(reason) }
        catch (_: Exception) {}
    }

    /**
     * Temporary (borderline) failure: restore the original route for
     * now without a permanent unsupported verdict. The temporary
     * cache entry prevents an immediate retry of the same candidate.
     */
    private fun fallbackAdaptiveTemporary(reason: String) {
        if (forceAdaptiveMode) {
            forceAdaptiveRetry(reason)
            return
        }
        if (adaptiveFailureNotified) return
        adaptiveFailureNotified = true
        adaptiveRestartPending = false
        Log.w(tag, reason)
        publishAdaptiveStatus(
            adaptiveStatus.copy(
                active = false, fallbackReason = reason,
                unsupported = false
            )
        )
        try { onAdaptiveFailure?.invoke(reason) }
        catch (_: Exception) {}
    }

    /**
     * Try to open an adaptive group containing the lens wanted at
     * [displayZoom]. Returns true only after every lens in the accepted
     * group delivered a recent frame. On false, everything experimental is
     * closed and [adaptiveStatus.fallbackReason] explains why; the caller
     * must rebind the original route.
     */
    suspend fun openAdaptive(
        preview: Surface?,
        cfg: VideoConfig,
        displayZoom: Float,
        modeName: String,
        effectiveLenses: List<CameraLens>,
        originalCameraId: String?,
        torch: Boolean,
        enableStillCapture: Boolean,
        stillAspect: Float
    ): Boolean {
        if (!adaptiveActive || recording) {
            return adaptiveRebindMutex.withLock {
                openAdaptiveInternal(
                    preview, cfg, displayZoom, modeName,
                    effectiveLenses, originalCameraId, torch,
                    enableStillCapture, stillAspect,
                    desiredLensIdOverride = null,
                    preserveRecording = false, restoreLensId = null
                )
            }
        }
        // A pair is already showing: this is a normal pair change,
        // so hold the last frame (zoom continues over it), queue a
        // shutter press behind it, always end the hold, log duration.
        adaptivePairChangeCount.incrementAndGet()
        val startedAt = SystemClock.elapsedRealtime()
        var hold = false
        var reached = false
        try {
            return adaptiveRebindMutex.withLock {
                adaptiveStillCaptureGate.withLock {
                    hold = gl.beginAdaptiveHold(cfg.targetFps)
                    adaptiveReconfiguring = true
                    try {
                        reached = openAdaptiveInternal(
                            preview, cfg, displayZoom, modeName,
                            effectiveLenses, originalCameraId, torch,
                            enableStillCapture, stillAspect,
                            desiredLensIdOverride = null,
                            preserveRecording = false,
                            restoreLensId = null
                        )
                        reached
                    } finally {
                        adaptiveReconfiguring = false
                        if (hold) gl.endAdaptiveHold()
                    }
                }
            }
        } finally {
            adaptivePairChangeCount.decrementAndGet()
            Log.i(
                tag,
                "Adaptive open pair change reached=$reached hold=$hold " +
                    "recording=false durationMs=" +
                    "${SystemClock.elapsedRealtime() - startedAt} " +
                    "group=$adaptiveLensIds displayed=" +
                    "${adaptiveStatus.displayedLensId}"
            )
        }
    }

    /**
     * Recording switch to a lens outside the current partial group:
     * capture the GL hold frame, close only the camera sessions, open
     * a group containing [desiredLensId] and reveal on its first
     * frame. Encoder, muxer, audio and file are never touched, so
     * the tele is a real sensor, never a crop of the previous lens.
     * If the destination group fails, the previous group is restored
     * under the same hold; only if that also fails is the adaptive
     * failure callback raised (the caller then stops/finalizes).
     * Returns true only when the destination lens is displayed.
     */
    suspend fun reconfigureAdaptiveRecording(
        desiredLensId: String,
        displayZoom: Float,
        forceCleanRestart: Boolean = false
    ): Boolean {
        val context = adaptiveBindContext ?: return false
        if (!recording || !adaptiveActive) return false
        if (adaptiveContains(desiredLensId) && !forceCleanRestart) {
            return true
        }
        val previousLensId = adaptiveStatus.displayedLensId
            ?: adaptiveStatus.requestedLensId
        val recorderBefore = recorder
        val startedAt = SystemClock.elapsedRealtime()
        // Full destination-pair rebind under GL hold; recorder untouched.
        if (!gl.beginAdaptiveHold(context.cfg.targetFps)) {
            publishAdaptiveStatus(
                adaptiveStatus.copy(
                    fallbackReason = "no displayed frame to hold; " +
                        "keeping current group while recording"
                )
            )
            Log.w(tag, "Adaptive recording reconfigure: hold unavailable")
            return false
        }
        adaptiveReconfiguring = true
        try {
            val reached = openAdaptiveInternal(
                context.preview, context.cfg, displayZoom,
                context.modeName, context.effectiveLenses,
                context.originalCameraId, context.torch,
                context.enableStillCapture, context.stillAspect,
                desiredLensIdOverride = desiredLensId,
                preserveRecording = true,
                restoreLensId = previousLensId
            )
            Log.i(
                tag,
                "Adaptive recording reconfigure desired=$desiredLensId " +
                    "reached=$reached displayed=" +
                    "${adaptiveStatus.displayedLensId} " +
                    "holdMs=${SystemClock.elapsedRealtime() - startedAt} " +
                    "recorderUntouched=${recorder === recorderBefore} " +
                    "recording=$recording"
            )
            if (!reached && adaptiveDevices.isEmpty()) {
                // Includes early exits that left the old status
                // published while no session is actually open.
                publishAdaptiveStatus(
                    adaptiveStatus.copy(active = false)
                )
                // Destination and restore both failed: surface the
                // runtime failure so the file is finalized cleanly.
                adaptiveFailureNotified = true
                try {
                    onAdaptiveFailure?.invoke(
                        "recording reconfigure to lens $desiredLensId " +
                            "failed and previous group could not be " +
                            "restored"
                    )
                } catch (_: Exception) {}
            }
            return reached
        } finally {
            adaptiveReconfiguring = false
            gl.endAdaptiveHold()
        }
    }


    /**
     * Recording clean restart: same hold-frame session swap as an
     * outside-group switch, forced even though the desired lens is
     * in the group, because it is spent/dead in this session.
     * Encoder, muxer, audio and file are never touched.
     */
    suspend fun restartAdaptiveRecordingGroup(
        desiredLensId: String,
        displayZoom: Float
    ): Boolean {
        val reached = reconfigureAdaptiveRecording(
            desiredLensId, displayZoom, forceCleanRestart = true
        )
        adaptiveRestartPending = false
        if (!reached && adaptiveActive) {
            // Previous group restored under the hold; do not loop
            // restarting for the same spent sensor while recording.
            adaptiveSpentLensIds = adaptiveSpentLensIds + desiredLensId
            Log.w(
                tag,
                "Adaptive recording clean restart to $desiredLensId " +
                    "failed; previous group restored, file continued"
            )
        }
        return reached
    }

    private suspend fun openAdaptiveInternal(
        preview: Surface?,
        cfg: VideoConfig,
        displayZoom: Float,
        modeName: String,
        effectiveLenses: List<CameraLens>,
        originalCameraId: String?,
        torch: Boolean,
        enableStillCapture: Boolean,
        stillAspect: Float,
        desiredLensIdOverride: String?,
        preserveRecording: Boolean,
        restoreLensId: String?
    ): Boolean {
        if (destroyed.get()) return false
        if (adaptiveLifecyclePaused) {
            val reason = "adaptive bind skipped while lifecycle paused"
            adaptiveAttemptResults = listOf(reason)
            publishAdaptiveStatus(
                AdaptiveEngineStatus(
                    fallbackReason = reason,
                    attemptSummary = adaptiveAttemptResults,
                    modeName = modeName
                )
            )
            Log.i(tag, reason)
            return false
        }
        // Persistent unsupported marker: a group that already failed
        // on this build+app version goes straight to the original
        // route, with no discovery, camera close or attempts, until
        // explicit Retry or an update changes the key.
        loadAdaptiveCache()
        // Never reopen the pair/group that is already active and
        // healthy for a lens inside it (field log 17:41:05-17:41:11
        // rebuilt [2,0] three times at zoom 0.5). A same-mode,
        // same-configuration rebind only updates zoom/crop.
        val sameContext = adaptiveBindContext?.let { ctx ->
            ctx.cfg == cfg && ctx.modeName == modeName &&
                ctx.enableStillCapture == enableStillCapture &&
                ctx.stillAspect == stillAspect && ctx.torch == torch &&
                ctx.highResolutionPreview ==
                    highResolutionAdaptivePreview &&
                ctx.effectiveLenses.map { it.id } ==
                    effectiveLenses.map { it.id }
        } == true
        if (adaptiveActive && sameContext && !preserveRecording &&
            desiredLensIdOverride == null
        ) {
            val desiredHere = effectiveLenses
                .filter { it.zoomFactor <= displayZoom + 0.001f }
                .maxByOrNull { it.zoomFactor }
                ?: effectiveLenses.minByOrNull { it.zoomFactor }
            if (desiredHere != null &&
                AdaptiveSwapPolicy.isSameActiveGroup(
                    adaptiveLensIds, desiredHere.id
                )
            ) {
                if (preview != null && preview.isValid) {
                    gl.setPreview(preview)
                    previewSurface = preview
                }
                requestAdaptiveZoom(displayZoom, displayZoom)
                Log.i(
                    tag,
                    "Adaptive same active group ${adaptiveLensIds} " +
                        "desired=${desiredHere.id} zoom=$displayZoom: " +
                        "no reopen"
                )
                return true
            }
        }
        val unsupportedKey = adaptiveUnsupportedKey(
            modeName, cfg, enableStillCapture
        )
        adaptiveCurrentUnsupportedKey = unsupportedKey
        val rememberedFailure = try {
            adaptiveCachePrefs().getString(unsupportedKey, null)
        } catch (_: Exception) {
            null
        }
        if (rememberedFailure != null && !preserveRecording && !forceAdaptiveMode) {
            adaptiveAttemptResults = listOf(rememberedFailure)
            publishAdaptiveStatus(
                AdaptiveEngineStatus(
                    fallbackReason = rememberedFailure,
                    attemptSummary = adaptiveAttemptResults,
                    modeName = modeName,
                    unsupported = true
                )
            )
            Log.i(
                tag,
                "Adaptive unsupported remembered; original route " +
                    "without attempts: $rememberedFailure"
            )
            return false
        }
        // Perceived opening deadline: the experiment gets a short
        // total budget (open + configure + frame proof + acceptance).
        // If no valid group is found inside it, return immediately so
        // the caller shows the original route instead of exploring
        // every group/variant while the preview stays black.
        val openingStartedAt = SystemClock.elapsedRealtime()
        val openingDeadlineMs = openingStartedAt +
            AdaptiveOpeningPolicy.budgetMs(preserveRecording)
        adaptiveFailureNotified = false
        val generation = ++adaptiveGeneration
        closeCamera()
        adaptiveTeardownInFlight = false
        adaptiveRecoveryDedupe.reset()
        forcedPhysicalCameraId = null
        lastSessionFailureReason = null
        stillCaptureEnabled = enableStillCapture
        stillAspectRatio = stillAspect.coerceIn(1f, 2.2f)
        torchOn = torch
        config = cfg
        previewSurface = preview
        zoomRatio = 1f
        latestPendingZoom.set(1f)
        if (!gl.ensureStarted()) return false
        if (preview != null && !preview.isValid) return false
        gl.setPreview(preview)
        setNativeZoom(false)
        gl.setDisplayMag(displayZoom)

        val discovery = AdaptiveMultiCamera.discover(
            manager,
            supplementalIds = effectiveLenses.map { it.id }.toSet() +
                setOfNotNull(originalCameraId)
        )
        // Effective factors (measured thresholds / aligned ultra-wide) win
        // over discovery estimates so chips, slider and source selection
        // agree. This also gives API 28 physical children a factor without
        // querying physical-only characteristics there.
        val factorById = effectiveLenses.associate { it.id to it.zoomFactor }
        val candidates = discovery.candidates.map { candidate ->
            factorById[candidate.id]?.let { candidate.copy(factor = it) }
                ?: candidate
        }
        val adjustedDiscovery = discovery.copy(candidates = candidates)
        adaptiveDiscovery = adjustedDiscovery
        val plan = AdaptiveMultiCamera.plan(
            candidates = candidates,
            concurrentSets = discovery.concurrentSets,
            originalCameraId = originalCameraId,
            displayZoom = displayZoom,
            // Adaptive is opt-in experimental: when neither a logical
            // group nor a declared rear+rear set exists, an isolated
            // undeclared concurrent pair may be tried with real-frame
            // proof, bounded timeouts and original fallback.
            allowUndeclaredConcurrentExperiment = true
        )
        adaptivePlan = plan
        val candidatesById = candidates.associateBy { it.id }
        val effectiveById = effectiveLenses.associateBy { it.id }
        val desired = desiredLensIdOverride
            ?.let { effectiveById[it] }
            ?: AdaptiveMultiCamera.desiredLens(
                candidates, displayZoom
            )?.let { effectiveById[it.id] }
            ?: effectiveLenses.minByOrNull {
                abs(it.zoomFactor - displayZoom)
            }
        if (desired == null || effectiveLenses.size < 2) {
            val reason = "fewer than two rear lenses with known factors"
            adaptiveAttemptResults = listOf(reason)
            publishAdaptiveStatus(
                AdaptiveEngineStatus(
                    fallbackReason = reason,
                    attemptSummary = adaptiveAttemptResults,
                    modeName = modeName
                )
            )
            return false
        }
        // Partial groups are allowed for recording too: all-lenses
        // groups sort first, then the largest partial group containing
        // the desired lens. A later switch outside a partial group
        // reconfigures the sessions under a GL hold frame while the
        // encoder/muxer/audio/file keep running (see
        // reconfigureAdaptiveRecording), so no tele becomes a crop.
        val restoreLens = restoreLensId
            ?.takeIf { it != desired.id }?.let { effectiveById[it] }
        val attempts = plan.attempts
            .filter { it.strategy != AdaptiveStrategy.ORIGINAL_FALLBACK }
            .filter { attempt ->
                (desired.id in attempt.lensIds ||
                    (restoreLens != null &&
                        restoreLens.id in attempt.lensIds)) &&
                    attempt.lensIds.all { it in effectiveById }
            }
            .sortedWith(
                compareBy<AdaptiveAttempt> {
                    if (desired.id in it.lensIds) 0 else 1
                }.thenBy {
                    AdaptivePerformancePolicy.groupRank(
                        groupFactors = it.lensIds.mapNotNull { id ->
                            effectiveById[id]?.zoomFactor
                        }.sorted(),
                        desiredFactor = desired.zoomFactor,
                        displayZoom = displayZoom
                    )
                }.thenBy { it.strategy.ordinal }
            )
            .let { sorted ->
                if (preserveRecording) {
                    // Freeze gap must stay short: best two destination
                    // groups, then one restore group.
                    sorted.filter { desired.id in it.lensIds }.take(2) +
                        sorted.filter { desired.id !in it.lensIds }.take(1)
                } else sorted
            }
        Log.i(
            tag,
            "Adaptive plan mode=$modeName zoom=$displayZoom desired=${desired.id} " +
                "attempts=${attempts.map { it.identity }} notes=${plan.notes}"
        )
        if (attempts.isEmpty()) {
            val reason = plan.notes.lastOrNull()
                ?: "no logical-physical or declared concurrent rear group"
            adaptiveAttemptResults = listOf(reason)
            markAdaptiveUnsupported(unsupportedKey, reason)
            publishAdaptiveStatus(
                AdaptiveEngineStatus(
                    fallbackReason = reason,
                    attemptSummary = adaptiveAttemptResults,
                    modeName = modeName,
                    unsupported = true
                )
            )
            return false
        }

        val results = mutableListOf<String>()
        var openingDeadlineReached = false
        var sawTemporaryFailure = false
        // Flatten attempt+variant into one evidence-ordered candidate
        // list: concurrent PRIVATE first (largest group first, so a
        // three-device PRIVATE group is tried before pairs), then
        // concurrent YUV, then logical-physical variants. The
        // logical YUV group with cached chroma-zero green is skipped
        // by its cache entry and is never retried before concurrent.
        val adaptiveCandidates = attempts.flatMap { attempt ->
            val lenses = attempt.lensIds.mapNotNull { effectiveById[it] }
                .sortedBy { it.zoomFactor }
            if (lenses.size != attempt.lensIds.size) {
                emptyList()
            } else {
                val variants = adaptiveStreamVariants(
                    attempt, lenses, cfg, enableStillCapture,
                    candidatesById, modeName
                )
                if (variants.isEmpty()) {
                    results += "${attempt.identity}: no pair stream " +
                        "(requires a common 1280x720 PRIVATE size" +
                        (if (highResolutionAdaptivePreview) {
                            " or 1920x1080 with high-resolution preview"
                        } else "") +
                        ", or the smaller negotiated size)"
                }
                variants.map { AdaptiveCandidate(attempt, lenses, it) }
            }
        }.sortedWith(
            compareBy<AdaptiveCandidate> {
                if (desired.id in it.attempt.lensIds) 0 else 1
            }.thenBy { it.variant.rank(it.attempt.strategy) }
                .thenBy {
                    AdaptivePerformancePolicy.groupRank(
                        groupFactors = it.lenses.map { lens ->
                            lens.zoomFactor
                        }.sorted(),
                        desiredFactor = desired.zoomFactor,
                        displayZoom = displayZoom
                    )
                }
                .thenByDescending {
                    it.variant.streamSize?.pixels ?: 0L
                }
                .thenBy { it.attempt.strategy.ordinal }
        ).let { sorted ->
            if (preserveRecording) {
                sorted.filter { desired.id in it.attempt.lensIds }.take(3) +
                    sorted.filter { desired.id !in it.attempt.lensIds }.take(1)
            } else sorted
        }
        Log.i(
            tag,
            "Adaptive candidates=" + adaptiveCandidates.map {
                "${it.attempt.identity} ${it.variant.identity}"
            }
        )
        for (candidate in adaptiveCandidates) {
            val attempt = candidate.attempt
            val lenses = candidate.lenses
            val variant = candidate.variant
            if (generation != adaptiveGeneration) return false
            val variantRemainingMs = openingDeadlineMs -
                SystemClock.elapsedRealtime()
            if (!AdaptiveOpeningPolicy.canStartAttempt(
                    variantRemainingMs
                )
            ) {
                results += "adaptive opening deadline timeout after " +
                    "${SystemClock.elapsedRealtime() - openingStartedAt} ms; " +
                    "showing original route"
                openingDeadlineReached = true
                break
            }
            val cacheKey = AdaptiveCacheKey.create(
                fingerprint = Build.FINGERPRINT ?: "",
                appVersion = BuildConfig.VERSION_NAME,
                apiLevel = Build.VERSION.SDK_INT,
                cameraIds = attempt.openCameraIds + attempt.lensIds,
                mode = attempt.strategy.name + "|" + modeName,
                resolution = variant.sizes.values.firstOrNull()?.let {
                    AdaptiveStreamSize(it.width, it.height)
                },
                fps = cfg.targetFps,
                outputType = variant.outputType
            )
            // The variant identity is part of the deterministic key:
            // a rejected 4-lens JPEG combination must not block the
            // same group without still readers.
            // v8: Video/Live pair streams moved from the exact
            // negotiated size to the stable common 720p variant
            // Photo already proved, so failures recorded against
            // the exact-size Video configuration must not block
            // the new one.
            val variantKey = cacheKey.copy(
                mode = modeName + "|" +
                    if (attempt.strategy ==
                        AdaptiveStrategy.LOGICAL_PHYSICAL
                    ) "stable-v8" else "stable-v8" +
                    "|" + variant.identity
            )
            when (AdaptiveCachePolicy.effectiveDecision(
                adaptiveCache.decisionFor(
                    variantKey, SystemClock.elapsedRealtime()
                ),
                forceAdaptiveMode
            )) {
                AdaptiveCacheDecision.SKIP_DETERMINISTIC_FAILURE -> {
                    results += "${attempt.identity} ${variant.identity}: " +
                        "cached deterministic failure"
                    continue
                }
                AdaptiveCacheDecision.SKIP_TEMPORARY_FAILURE_UNTIL_EXPIRY -> {
                    sawTemporaryFailure = true
                    results += "${attempt.identity} ${variant.identity}: " +
                        "temporary failure cached briefly; will retry later"
                    continue
                }
                else -> Unit
            }
            val fpsProblem = adaptiveFpsEvidence(
                attempt, lenses, variant, cfg.targetFps, candidatesById
            )
            if (fpsProblem != null) {
                results += "${attempt.identity} ${variant.identity}: $fpsProblem"
                if (variant.isHighResolutionPreview) {
                    adaptiveCache.recordFailure(
                        variantKey,
                        AdaptiveFailureReason
                            .STREAM_CONFIGURATION_UNSUPPORTED,
                        SystemClock.elapsedRealtime()
                    )
                    saveAdaptiveCache()
                }
                continue
            }
            if (!adaptiveMandatoryOk(
                    attempt, lenses, variant, candidatesById
                )
            ) {
                results += "${attempt.identity} ${variant.identity}: " +
                    "mandatory concurrent combination mismatch"
                if (variant.isHighResolutionPreview) {
                    adaptiveCache.recordFailure(
                        variantKey,
                        AdaptiveFailureReason
                            .STREAM_CONFIGURATION_UNSUPPORTED,
                        SystemClock.elapsedRealtime()
                    )
                    saveAdaptiveCache()
                }
                continue
            }
            val attemptDesired = if (desired.id in attempt.lensIds) {
                desired
            } else {
                restoreLens ?: desired
            }
            val outcome = tryAdaptiveAttempt(
                attempt = attempt,
                lenses = lenses,
                desired = attemptDesired,
                variant = variant,
                cfg = cfg,
                displayZoom = displayZoom,
                modeName = modeName,
                candidatesById = candidatesById,
                generation = generation,
                openingDeadlineMs = openingDeadlineMs,
                cacheKey = variantKey,
                unsupportedKey = unsupportedKey,
                preserveRecording = preserveRecording
            )
            results += "${attempt.identity} ${variant.identity}: ${outcome.second}"
            if (outcome.first) {
                adaptiveCurrentCacheKey = variantKey
                if (!adaptiveAcceptancePending) {
                    adaptiveCache.recordSuccess(
                        variantKey, SystemClock.elapsedRealtime()
                    )
                    saveAdaptiveCache()
                    clearAdaptiveUnsupported(unsupportedKey)
                }
                adaptiveAttemptResults = results.toList()
                adaptiveBindContext = AdaptiveBindContext(
                    preview, cfg, modeName, effectiveLenses,
                    originalCameraId, torch, enableStillCapture,
                    stillAspect, highResolutionAdaptivePreview
                )
                val restoredPrevious = attemptDesired.id != desired.id
                publishAdaptiveStatus(
                    adaptiveStatus.copy(
                        attemptSummary = results.toList(),
                        fallbackReason = when {
                            restoredPrevious ->
                                "reconfigure to lens ${desired.id} " +
                                    "failed; restored previous group, " +
                                    "file continued"
                            adaptiveAcceptancePending ->
                                "performance acceptance measuring in " +
                                    "background"
                            else -> null
                        }
                    )
                )
                Log.i(
                    tag,
                    "Adaptive " +
                        if (adaptiveAcceptancePending) {
                            "revealed, acceptance measuring"
                        } else "accepted" +
                        " ${attempt.identity} ${variant.identity} " +
                        "results=$results"
                )
                return !restoredPrevious
            }
            val reason = AdaptiveMultiCamera.failureReasonForThrowable(
                IllegalStateException(outcome.second)
            )
            val failureReason = when {
                outcome.second.contains("performance below target", true) ->
                    AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET
                // Timeout is temporary and distinct from a configure
                // callback failure, which is deterministic/permanent
                // for this build+combination until explicit retry.
                outcome.second.contains("timeout", true) ->
                    AdaptiveFailureReason.TIMEOUT
                outcome.second.contains("configure failed", true) ->
                    AdaptiveFailureReason.SESSION_CONFIGURATION_FAILED
                outcome.second.contains("not supported", true) ||
                    outcome.second.contains("unsupported", true) ->
                    AdaptiveFailureReason.STREAM_CONFIGURATION_UNSUPPORTED
                outcome.second.contains("no frame", true) ->
                    AdaptiveFailureReason.NO_FRAME
                outcome.second.contains("busy", true) ||
                    outcome.second.contains("in use", true) ->
                    AdaptiveFailureReason.CAMERA_IN_USE
                outcome.second.contains("green frame", true) ||
                    outcome.second.contains("JPEG reader unavailable", true) ->
                    AdaptiveFailureReason.STREAM_CONFIGURATION_UNSUPPORTED
                else -> reason
            }
            if (failureReason.failureClass ==
                AdaptiveFailureClass.TEMPORARY ||
                outcome.second.contains("opening deadline timeout", true)
            ) {
                sawTemporaryFailure = true
            }
            // A deadline expiry may only mean earlier attempts
            // consumed the budget; do not cache this variant as a
            // failure for that.
            if (!outcome.second.contains(
                    "opening deadline timeout", true
                )
            ) {
                adaptiveCache.recordFailure(
                    variantKey, failureReason,
                    SystemClock.elapsedRealtime()
                )
                saveAdaptiveCache()
            }
        }
        adaptiveAttemptResults = results.toList()
        val reason = results.lastOrNull()
            ?: "no adaptive group could be opened"
        // Remember a deterministic group failure (configure, no
        // frame, fps, unsupported stream) for this build+app
        // version: next opening goes straight to the original route
        // until Retry/update. Busy/timeout/deadline failures are
        // temporary and never become an unsupported verdict.
        val unsupported = !sawTemporaryFailure && !preserveRecording && !forceAdaptiveMode
        if (unsupported) markAdaptiveUnsupported(unsupportedKey, reason)
        publishAdaptiveStatus(
            AdaptiveEngineStatus(
                fallbackReason = reason,
                attemptSummary = results.toList(),
                modeName = modeName,
                unsupported = unsupported
            )
        )
        Log.w(
            tag,
            (if (forceAdaptiveMode) "FORCE adaptive pair failed; will retry, no original fallback after "
            else "Adaptive fallback to original route after ") +
                "${SystemClock.elapsedRealtime() - openingStartedAt} ms: " +
                "$results"
        )
        return false
    }

    /**
     * Stream use case to declare for one adaptive output, or null to
     * declare none. Only values the device itself advertises in
     * SCALER_AVAILABLE_STREAM_USE_CASES are used: declaring
     * VIDEO_RECORD on a sensor/combination that does not list it
     * can fail session configuration, which is one way the Video
     * main+tele pair died while Photo (PREVIEW) opened. The GL
     * surface is a preview-style consumer, so PREVIEW is the honest
     * fallback when the preferred value is not advertised.
     */
    private fun adaptiveStreamUseCase(
        deviceId: String,
        preferred: Long
    ): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return null
        }
        val available = try {
            manager.getCameraCharacteristics(deviceId)
                .get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_USE_CASES)
                ?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val preview =
            CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW
                .toLong()
        return when {
            preferred in available -> preferred
            preview in available -> preview
            else -> null
        }
    }

    private suspend fun tryAdaptiveAttempt(
        attempt: AdaptiveAttempt,
        lenses: List<CameraLens>,
        desired: CameraLens,
        variant: AdaptiveStreamVariant,
        cfg: VideoConfig,
        displayZoom: Float,
        modeName: String,
        candidatesById: Map<String, AdaptiveLensCandidate>,
        generation: Long,
        openingDeadlineMs: Long,
        cacheKey: AdaptiveCacheKey,
        unsupportedKey: String,
        preserveRecording: Boolean
    ): Pair<Boolean, String> {
        fun remainingMs(): Long =
            openingDeadlineMs - SystemClock.elapsedRealtime()
        fun deadlineOutcome(): Pair<Boolean, String> =
            false to "adaptive opening deadline timeout; " +
                "showing original route"
        // Closing a failed attempt must not itself keep the user
        // waiting: bound the HAL-release wait, with a small grace
        // past the deadline so the original route can open cleanly.
        fun releaseWaitMs(): Long =
            (remainingMs() + 300L).coerceIn(150L, 600L)
        val glConfigs = lenses.map { lens ->
            val size = variant.sizes[lens.id] ?: return false to "missing size"
            GlAdaptiveSourceConfig(
                id = lens.id,
                lensFactor = lens.zoomFactor,
                sensorOrientationDegrees = candidatesById[lens.id]
                    ?.sensorOrientationDegrees
                    ?: sensorOrientationOf(lens.id),
                width = size.width,
                height = size.height,
                kind = if (variant.outputType ==
                    AdaptiveOutputType.YUV_420_888
                ) GlAdaptiveSourceKind.YUV_420_888
                else GlAdaptiveSourceKind.OES
            )
        }
        val glTimeoutMs = AdaptiveOpeningPolicy.stageTimeoutMs(
            remainingMs = remainingMs(),
            capMs = 800L,
            reserveMs = AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS +
                450L
        )
        if (glTimeoutMs <= 0L) return deadlineOutcome()
        val surfaces = try {
            withTimeoutOrNull(glTimeoutMs) {
                gl.awaitAdaptiveSources(glConfigs, desired.id)
            } ?: run {
                try {
                    withTimeoutOrNull(300L) {
                        gl.awaitClearAdaptiveSources()
                    }
                } catch (_: Exception) {}
                return deadlineOutcome()
            }
        } catch (e: Exception) {
            return false to "GL source creation failed: ${e.message}"
        }
        if (surfaces.size != lenses.size) {
            try { gl.awaitClearAdaptiveSources() } catch (_: Exception) {}
            return false to "GL source creation failed"
        }
        val readers: Map<String, ImageReader> = when (variant.stillMode) {
            AdaptiveStillMode.NONE -> emptyMap()
            AdaptiveStillMode.LOGICAL_JPEG -> {
                val reader = createAdaptiveLogicalStillReader(attempt, lenses)
                if (reader == null) {
                    try { gl.awaitClearAdaptiveSources() } catch (_: Exception) {}
                    return false to "JPEG reader unavailable for every lens"
                }
                mapOf(ADAPTIVE_LOGICAL_JPEG_KEY to reader)
            }
            AdaptiveStillMode.PHYSICAL_JPEG -> {
                val created = lenses.mapNotNull { lens ->
                    createAdaptiveStillReader(attempt, lens)?.let { lens.id to it }
                }.toMap()
                if (created.size != lenses.size) {
                    created.values.forEach {
                        try { it.close() } catch (_: Exception) {}
                    }
                    try { gl.awaitClearAdaptiveSources() } catch (_: Exception) {}
                    return false to "JPEG reader unavailable for every lens"
                }
                created
            }
        }

        // Concurrent independent sequence required by Android: close
        // configured cameras first (done by caller), open every device,
        // only then configure any session.
        val devices = LinkedHashMap<String, CameraDevice>()
        for (openId in attempt.openCameraIds) {
            // Reserve configure + a first frame + acceptance; a slow
            // open must not consume the whole perceived budget.
            awaitIdleFor(
                openId,
                AdaptiveOpeningPolicy.stageTimeoutMs(
                    remainingMs(), 700L,
                    AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS + 450L
                )
            )
            val openTimeoutMs = AdaptiveOpeningPolicy.stageTimeoutMs(
                remainingMs = remainingMs(),
                capMs = 2_500L,
                reserveMs = AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS +
                    450L
            )
            if (openTimeoutMs <= 0L) {
                closeAdaptiveAttempt(
                    devices, emptyMap(), readers, releaseWaitMs()
                )
                return deadlineOutcome()
            }
            val dev = openAdaptiveDevice(openId, openTimeoutMs)
            if (dev == null) {
                closeAdaptiveAttempt(devices, emptyMap(), readers, releaseWaitMs())
                return if (remainingMs() <=
                    AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS + 450L
                ) {
                    deadlineOutcome()
                } else {
                    false to "camera $openId did not open (busy or error)"
                }
            }
            devices[openId] = dev
        }

        val lensDeviceIds = lenses.associate { lens ->
            lens.id to (attempt.logicalParentId ?: lens.id)
        }
        val outputsByDevice = LinkedHashMap<String, MutableList<OutputConfiguration>>()
        val surfacesByDevice = LinkedHashMap<String, MutableList<Surface>>()
        for (lens in lenses) {
            val deviceId = lensDeviceIds[lens.id]!!
            val surface = surfaces[lens.id]!!
            outputsByDevice.getOrPut(deviceId) { mutableListOf() } +=
                OutputConfiguration(surface).apply {
                    if (attempt.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ) {
                        setPhysicalCameraId(lens.id)
                    }
                    if (Build.VERSION.SDK_INT >=
                        Build.VERSION_CODES.TIRAMISU
                    ) {
                        adaptiveStreamUseCase(
                            deviceId,
                            if (variant.withStillReaders) {
                                CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_PREVIEW.toLong()
                            } else {
                                CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_VIDEO_RECORD.toLong()
                            }
                        )?.let { useCase ->
                            try {
                                setStreamUseCase(useCase)
                            } catch (_: Exception) {}
                        }
                    }
                }
            surfacesByDevice.getOrPut(deviceId) { mutableListOf() } += surface
            if (variant.stillMode == AdaptiveStillMode.PHYSICAL_JPEG) {
                readers[lens.id]?.let { reader ->
                outputsByDevice.getOrPut(deviceId) { mutableListOf() } +=
                    OutputConfiguration(reader.surface).apply {
                        if (attempt.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL &&
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        ) {
                            setPhysicalCameraId(lens.id)
                        }
                        if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.TIRAMISU
                        ) {
                            adaptiveStreamUseCase(
                                deviceId,
                                CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE.toLong()
                            )?.let { useCase ->
                                try {
                                    setStreamUseCase(useCase)
                                } catch (_: Exception) {}
                            }
                        }
                    }
                }
            }
        }
        if (variant.stillMode == AdaptiveStillMode.LOGICAL_JPEG) {
            val parentId = attempt.logicalParentId
            val reader = readers[ADAPTIVE_LOGICAL_JPEG_KEY]
            if (parentId != null && reader != null) {
                // One logical JPEG output, no physical id: with the two
                // physical YUV previews this is the guaranteed logical
                // YUV+JPEG replacement combination.
                outputsByDevice.getOrPut(parentId) { mutableListOf() } +=
                    OutputConfiguration(reader.surface).apply {
                        if (Build.VERSION.SDK_INT >=
                            Build.VERSION_CODES.TIRAMISU
                        ) {
                            adaptiveStreamUseCase(
                                parentId,
                                CameraMetadata.SCALER_AVAILABLE_STREAM_USE_CASES_STILL_CAPTURE.toLong()
                            )?.let { useCase ->
                                try {
                                    setStreamUseCase(useCase)
                                } catch (_: Exception) {}
                            }
                        }
                    }
            }
        }
        val sessionConfigs = LinkedHashMap<String, SessionConfiguration>()
        for ((deviceId, outputs) in outputsByDevice) {
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                { command -> handler.post(command) },
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {}
                    override fun onConfigureFailed(s: CameraCaptureSession) {}
                }
            )
            if (cfg.aeFpsRangeAdvertised) {
                try {
                    val params = devices[deviceId]!!.createCaptureRequest(
                        CameraDevice.TEMPLATE_RECORD
                    )
                    params.set(
                        CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, cfg.fpsRange
                    )
                    sessionConfig.setSessionParameters(params.build())
                } catch (_: Exception) {}
            }
            sessionConfigs[deviceId] = sessionConfig
        }
        // Preflight: session-supported checks are fast and must not be
        // used to explore the whole combination space; candidates above
        // are already restricted to exact sizes and declared groups.
        val undeclaredExperiment = "undeclared" in attempt.notes ||
            "hidden" in attempt.notes
        if (attempt.strategy == AdaptiveStrategy.CONCURRENT_INDEPENDENT &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !undeclaredExperiment
        ) {
            val supported = try {
                manager.isConcurrentSessionConfigurationSupported(sessionConfigs)
            } catch (e: Exception) {
                Log.w(tag, "isConcurrentSessionConfigurationSupported failed", e)
                false
            }
            if (!supported) {
                closeAdaptiveAttempt(devices, emptyMap(), readers, releaseWaitMs())
                return false to "concurrent session configuration not supported"
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            !undeclaredExperiment
        ) {
            // Undeclared experiment skips preflight (it would always
            // answer false for an undeclared set): session configure
            // with timeout + real-frame proof decides, then fallback.
            for ((deviceId, sessionConfig) in sessionConfigs) {
                val supported = try {
                    devices[deviceId]!!.isSessionConfigurationSupported(sessionConfig)
                } catch (e: Exception) {
                    Log.w(tag, "Adaptive isSessionConfigurationSupported failed", e)
                    false
                }
                if (!supported) {
                    closeAdaptiveAttempt(devices, emptyMap(), readers, releaseWaitMs())
                    return false to "session configuration not supported on $deviceId"
                }
            }
        }

        val sessions = LinkedHashMap<String, CameraCaptureSession>()
        for ((deviceId, sessionConfig) in sessionConfigs) {
            val configureTimeoutMs = AdaptiveOpeningPolicy.stageTimeoutMs(
                remainingMs = remainingMs(),
                capMs = 1_200L,
                reserveMs = AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS +
                    250L
            )
            if (configureTimeoutMs <= 0L) {
                closeAdaptiveAttempt(
                    devices, sessions, readers, releaseWaitMs()
                )
                return deadlineOutcome()
            }
            val session = createAdaptiveSession(
                devices[deviceId]!!, sessionConfig,
                timeoutMs = configureTimeoutMs
            )
            if (session == null) {
                closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
                return if (lastAdaptiveConfigureTimedOut &&
                    remainingMs() <=
                    AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS + 250L
                ) {
                    deadlineOutcome()
                } else {
                    false to if (lastAdaptiveConfigureTimedOut) {
                        "session configure timeout on $deviceId"
                    } else {
                        "session configure failed on $deviceId"
                    }
                }
            }
            sessions[deviceId] = session
        }
        val logicalZoomRatio = if (attempt.strategy ==
            AdaptiveStrategy.LOGICAL_PHYSICAL
        ) {
            adaptiveLogicalZoomRatioFor(lenses, attempt.logicalParentId)
        } else {
            1f
        }
        Log.i(
            tag,
            "Adaptive logical zoom ratio=$logicalZoomRatio " +
                "group=${lenses.map { "${it.id}:${it.zoomFactor}" }} " +
                "strategy=${attempt.strategy}"
        )
        val builders = LinkedHashMap<String, CaptureRequest.Builder>()
        try {
            for ((deviceId, session) in sessions) {
                // Stable group: every preview surface is targeted
                // from the first repeating request and targets are
                // never added/removed during use. Switching inside
                // the group is a GL source selection on an already
                // streaming sensor, with no HAL request change.
                val targetSurfaces = surfacesByDevice[deviceId].orEmpty()
                val builder = adaptiveRequestBuilder(
                    devices[deviceId]!!,
                    deviceId,
                    targetSurfaces,
                    cfg,
                    logicalZoomRatio = logicalZoomRatio
                )
                builders[deviceId] = builder
                session.setRepeatingRequest(
                    builder.build(), captureCallback, handler
                )
                Log.i(
                    tag,
                    "Adaptive stable targets device=$deviceId " +
                        "visible=${desired.id} " +
                        "group=${lenses.map { it.id }} " +
                        "sensors=${targetSurfaces.size} " +
                        "output=${variant.outputType}"
                )
            }
        } catch (e: Exception) {
            closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
            return false to "repeating request failed: ${e.message}"
        }

        // Frame proof: configured is not enough. Every stable-group
        // sensor must deliver a recent frame while all stream.
        val frameDeadline = minOf(
            SystemClock.elapsedRealtime() + 1_400L,
            openingDeadlineMs -
                AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS - 450L
        )
        if (frameDeadline <= SystemClock.elapsedRealtime()) {
            closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
            return deadlineOutcome()
        }
        var glStatus = gl.adaptiveStatus()
        while (SystemClock.elapsedRealtime() < frameDeadline) {
            glStatus = gl.adaptiveStatus()
            val byId = glStatus.sources.associateBy { it.id }
            if (lenses.all { lens ->
                    val source = byId[lens.id]
                    source != null && source.frameCount > 0 &&
                        source.recent
                }
            ) break
            kotlinx.coroutines.delay(30)
        }
        val byId = glStatus.sources.associateBy { it.id }
        val missing = lenses.filter { lens ->
            val source = byId[lens.id]
            source == null || source.frameCount == 0L || !source.recent
        }.map { it.id }
        Log.i(
            tag,
            "Adaptive frame proof visible=${desired.id} " +
                "frames=${lenses.map { it.id to byId[it.id]?.frameCount }}"
        )
        if (missing.isNotEmpty()) {
            closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
            return if (remainingMs() <=
                AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS
            ) {
                deadlineOutcome()
            } else {
                false to "no frame from lens(es) ${missing.joinToString(",")}"
            }
        }
        // Repeated colour proof on every sensor while the group is
        // still hidden behind the GL proof hold: nothing has rendered
        // to preview/recorder/live yet. One early sample passed in
        // 1.12.6 and the picture turned green after AE/AWB settled,
        // so proof needs advancing recent frames over a settling
        // span on every sensor. Any chroma-zero green source rejects
        // this transport/group without ever being shown; the caller
        // then tries the next evidence-ordered candidate (YUV or
        // concurrent PRIVATE) or the original route.
        // A pair that already passed colour proof and fps acceptance on
        // this build + app version (cached SUCCESS) is revealed as soon
        // as every sensor has a recent frame. The in-use green detection
        // and the background acceptance still guard it.
        val knownGood = adaptiveCache.entryFor(
            cacheKey, SystemClock.elapsedRealtime()
        )?.outcome == AdaptiveCacheOutcome.SUCCESS
        val colourStartedAt = SystemClock.elapsedRealtime()
        val colourDeadline = minOf(
            SystemClock.elapsedRealtime() + 700L,
            openingDeadlineMs -
                AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS
        )
        var colourProof = gl.adaptiveColourProof()
        while (!knownGood && !colourProof.passed &&
            colourProof.greenSourceIds.isEmpty() &&
            SystemClock.elapsedRealtime() < colourDeadline
        ) {
            kotlinx.coroutines.delay(90)
            colourProof = gl.adaptiveColourProof()
        }
        Log.i(
            tag,
            "Adaptive colour proof attempt=${attempt.identity} " +
                "variant=${variant.identity} passed=${colourProof.passed} " +
                "green=${colourProof.greenSourceIds} " +
                "incomplete=${colourProof.incompleteSourceIds} " +
                colourProof.detail +
                " knownGood=$knownGood waitedMs=" +
                "${SystemClock.elapsedRealtime() - colourStartedAt}"
        )
        if (colourProof.greenSourceIds.isNotEmpty()) {
            closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
            return false to "green frame content on lens(es) " +
                "${colourProof.greenSourceIds.joinToString(",")} with " +
                "${variant.outputType}; format mismatch, group unsupported"
        }
        if (!knownGood && !colourProof.passed) {
            closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
            return if (remainingMs() <=
                AdaptiveOpeningPolicy.PERFORMANCE_ACCEPTANCE_MS
            ) {
                deadlineOutcome()
            } else {
                false to "colour proof incomplete on lens(es) " +
                    colourProof.incompleteSourceIds.joinToString(",") +
                    " with ${variant.outputType}; group unsupported"
            }
        }

        if (lenses.size > 2) {
            // A third concurrent sensor is never revealed on frame
            // proof alone. Field behaviour: pairs sustain ~30 fps,
            // invoking the third sensor blacks/stalls and forces the
            // original route. Measure every sensor while still
            // hidden; failure closes only this candidate, is cached
            // persistently for fingerprint+app version, and the
            // caller continues with the adjacent pair.
            val proofStartStatus = gl.adaptiveStatus()
            val proofStartMs = SystemClock.elapsedRealtime()
            val proofDeadline = minOf(
                proofStartMs + AdaptiveLargeGroupProofPolicy.PROOF_MS,
                openingDeadlineMs - 450L
            )
            if (proofDeadline - proofStartMs <
                AdaptiveLargeGroupProofPolicy.MIN_PROOF_MS
            ) {
                closeAdaptiveAttempt(
                    devices, sessions, readers, releaseWaitMs()
                )
                return deadlineOutcome()
            }
            while (SystemClock.elapsedRealtime() < proofDeadline) {
                kotlinx.coroutines.delay(50L)
            }
            val proofEndStatus = gl.adaptiveStatus()
            val proofWindowMs =
                SystemClock.elapsedRealtime() - proofStartMs
            val startById = proofStartStatus.sources.associateBy { it.id }
            val endById = proofEndStatus.sources.associateBy { it.id }
            val framesByLensId = lenses.associate { lens ->
                lens.id to (
                    (endById[lens.id]?.receivedFrameCount ?: 0L) -
                        (startById[lens.id]?.receivedFrameCount ?: 0L)
                    ).coerceAtLeast(0L)
            }
            val recentLensIds = lenses.filter { lens ->
                endById[lens.id]?.recent == true
            }.map { it.id }.toSet()
            val proofPassed = AdaptiveLargeGroupProofPolicy.evaluate(
                requestedFps = cfg.targetFps,
                windowMs = proofWindowMs,
                framesByLensId = framesByLensId,
                recentLensIds = recentLensIds
            )
            Log.i(
                tag,
                "Adaptive large-group sustained proof lenses=" +
                    "${lenses.map { it.id }} passed=$proofPassed " +
                    "windowMs=$proofWindowMs frames=$framesByLensId " +
                    "recent=$recentLensIds fps=" +
                    framesByLensId.mapValues {
                        "%.1f".format(it.value * 1_000f / proofWindowMs)
                    }
            )
            if (!proofPassed) {
                closeAdaptiveAttempt(
                    devices, sessions, readers, releaseWaitMs()
                )
                return false to "performance below target: large " +
                    "group ${lenses.map { it.id }} did not sustain " +
                    "every sensor; downgrading to adjacent pair"
            }
        }

        if (generation != adaptiveGeneration || adaptiveLifecyclePaused) {
            closeAdaptiveAttempt(devices, sessions, readers, releaseWaitMs())
            return false to "adaptive bind aborted by lifecycle pause"
        }
        // Colour proof passed on every sensor: reveal now and
        // measure performance acceptance in the background for at
        // least 2 s after warmup (see launchAdaptiveAcceptance).
        // The preview is never blocked by the measurement; a
        // borderline result gets a second measurement instead of an
        // immediate fallback, and only a clear failure downgrades
        // (triple -> pair keeping the anchor) or restores original.
        gl.requestAdaptiveSource(desired.id)
        gl.endAdaptiveColourProofHold()
        glStatus = gl.adaptiveStatus()
        val perfEndSource = glStatus.sources
            .firstOrNull { it.id == desired.id }
        val drawnFps = glStatus.drawnFps
        val cpuPercent = sampleProcessCpuPercent()
        val thermal = thermalStatusName()

        adaptiveDevices = devices
        adaptiveSessions = sessions
        adaptiveBuilders = builders
        adaptiveLensDeviceIds = lensDeviceIds
        adaptiveLenses = lenses.sortedBy { it.zoomFactor }
        adaptiveStillReaders = readers
        adaptiveSurfaces = surfaces
        adaptiveLogicalZoomRatio = logicalZoomRatio
        adaptiveStreamSizes = variant.sizes.mapValues {
            Size(it.value.width, it.value.height)
        }
        adaptiveEffectiveFactors.clear()
        adaptiveTargetLensIds = lenses.map { it.id }.toSet()
        adaptiveVisibleLensId = desired.id
        adaptivePrewarmLensId = null
        adaptivePrewarmFps = 0f
        adaptivePrewarmLatencyMs = -1L
        adaptiveLastZoom = displayZoom
        adaptiveLastDestinationZoom = displayZoom
        adaptiveGroupRevealedAtMs = SystemClock.elapsedRealtime()
        adaptiveDisplayedSwitchAtMs = 0L
        // Fresh session: no sensor is spent yet. Death history is
        // deliberately preserved across a clean restart so a second
        // death shortly after still becomes unsupported.
        adaptiveSpentLensIds = emptySet()
        adaptiveTargetChurnGate.reset(
            SystemClock.elapsedRealtime()
        )
        adaptivePendingTargetChange?.let {
            handler.removeCallbacks(it)
        }
        adaptivePendingTargetChange = null
        adaptivePendingRestart?.let { handler.removeCallbacks(it) }
        adaptivePendingRestart = null
        adaptiveRestartPending = false
        adaptiveFailureRecoveryTriggered.clear()
        adaptiveCaptureFailures.reset()
        adaptiveTargetAddedAtMs.clear()
        adaptiveTargetBaselineFrames.clear()
        for (source in glStatus.sources) {
            adaptiveTargetAddedAtMs[source.id] =
                SystemClock.elapsedRealtime()
            adaptiveTargetBaselineFrames[source.id] =
                source.receivedFrameCount
        }
        adaptiveInactiveChecks.clear()
        adaptiveSingleTargetSinceMs = SystemClock.elapsedRealtime()
        adaptiveLastGlStatus = glStatus
        logicalParentId = attempt.logicalParentId
        forcedPhysicalCameraId = null
        val primaryDeviceId = attempt.logicalParentId ?: desired.id
        device = devices[primaryDeviceId]
        session = sessions[primaryDeviceId]
        requestBuilder = builders[primaryDeviceId]
        cameraId = primaryDeviceId
        activePhysicalId = desired.id
        camSurface = surfaces[desired.id]
        stillReader = readers[desired.id]
            ?: readers[ADAPTIVE_LOGICAL_JPEG_KEY]
        stillSize = stillReader?.let { Size(it.width, it.height) }
        config = cfg.copy(zoomMin = 1f, zoomMax = 8f)
        stillCropRatio = (displayZoom / desired.zoomFactor).coerceAtLeast(1f)
        gl.setDisplayMag(displayZoom)
        gl.requestAdaptiveSource(desired.id)
        gl.adaptiveStatusSink = { status -> onGlAdaptiveStatus(status) }
        publishAdaptiveStatus(
            AdaptiveEngineStatus(
                active = true,
                strategy = attempt.strategy,
                activeLensIds = lenses.map { it.id },
                requestedLensId = desired.id,
                displayedLensId = glStatus.displayedSourceId ?: desired.id,
                width = variant.sizes[desired.id]?.width
                    ?: cfg.recordSize.width,
                height = variant.sizes[desired.id]?.height
                    ?: cfg.recordSize.height,
                savedStillWidth = stillSize?.width ?: 0,
                savedStillHeight = stillSize?.height ?: 0,
                savedVideoWidth = adaptiveSavedVideoSize(
                    modeName, cfg
                )?.width ?: 0,
                savedVideoHeight = adaptiveSavedVideoSize(
                    modeName, cfg
                )?.height ?: 0,
                fps = cfg.targetFps,
                outputType = variant.outputType,
                stillCaptureReady = readers.isNotEmpty(),
                sourceFps = glStatus.sources.associate { it.id to it.fps },
                switchLatencyMs = glStatus.lastSwitchLatencyMs,
                modeName = modeName,
                drawnFps = drawnFps,
                glFrameMs = glStatus.glFrameMsEma,
                drawMs = glStatus.drawMsEma,
                uploadMs = perfEndSource?.uploadMsEma ?: 0f,
                frameAgeMs = glStatus.displayedFrameAgeMs,
                processCpuPercent = cpuPercent,
                thermalStatus = thermal,
                targetLensIds = lenses.map { it.id },
                fallbackReason = "performance acceptance measuring " +
                    "in background"
            )
        )
        adaptiveCurrentAttempt = attempt
        adaptiveCurrentVariant = variant
        adaptiveAcceptedAtMs = 0L
        adaptiveLowPerformanceSinceMs = 0L
        Log.i(
            tag,
            "Adaptive active strategy=${attempt.strategy} lenses=" +
                "${lenses.map { it.id }} displayed=${desired.id} " +
                "pairStream=${variant.streamSize} " +
                "savedJpeg=${stillSize?.width}x${stillSize?.height} " +
                "savedVideo=${adaptiveSavedVideoSize(modeName, cfg)} " +
                "negotiated=${cfg.recordSize.width}x${cfg.recordSize.height} " +
                "fps=${cfg.targetFps} output=${variant.outputType} " +
                "still=${variant.stillMode} " +
                "targeted=${lenses.map { it.id }} " +
                "sensors=${lenses.size} stable=true " +
                "sourceFps=${glStatus.sources.map { it.id to it.fps }}"
        )
        launchAdaptiveAcceptance(
            AdaptiveAcceptanceContext(
                attempt = attempt,
                lenses = lenses.sortedBy { it.zoomFactor },
                desired = desired,
                variant = variant,
                cfg = cfg,
                modeName = modeName,
                cacheKey = cacheKey,
                unsupportedKey = unsupportedKey,
                preserveRecording = preserveRecording
            )
        )
        return true to "revealed after frame and colour proof; " +
            "performance acceptance measuring in background"
    }



    private fun adaptiveAttemptForGroup(
        lenses: List<CameraLens>,
        reason: String
    ): AdaptiveAttempt = AdaptiveAttempt(
        strategy = AdaptiveStrategy.CONCURRENT_INDEPENDENT,
        lensIds = lenses.map { it.id },
        openCameraIds = lenses.map { it.id },
        logicalParentId = null,
        reason = reason,
        notes = listOf("undeclared concurrent experiment: $reason")
    )

    private fun adaptiveVariantForGroup(
        attempt: AdaptiveAttempt,
        lenses: List<CameraLens>,
        base: AdaptiveStreamVariant,
        cfg: VideoConfig,
        enableStillCapture: Boolean
    ): AdaptiveStreamVariant {
        val candidatesById = adaptiveDiscovery?.candidates
            ?.associateBy { it.id }.orEmpty()
        val variants = adaptiveStreamVariants(
            attempt, lenses, cfg, enableStillCapture, candidatesById
        )
        return variants.firstOrNull {
            it.outputType == base.outputType &&
                it.stillMode == base.stillMode
        } ?: variants.firstOrNull() ?: base.copy(
            sizes = lenses.associate { lens ->
                lens.id to (base.sizes[lens.id]
                    ?: base.sizes.values.first())
            }
        )
    }

    private fun adaptiveCacheKeyFor(
        attempt: AdaptiveAttempt,
        variant: AdaptiveStreamVariant,
        modeName: String,
        cfg: VideoConfig
    ): AdaptiveCacheKey = AdaptiveCacheKey.create(
        fingerprint = Build.FINGERPRINT ?: "",
        appVersion = BuildConfig.VERSION_NAME,
        apiLevel = Build.VERSION.SDK_INT,
        cameraIds = attempt.openCameraIds + attempt.lensIds,
        mode = attempt.strategy.name + "|" + modeName,
        resolution = variant.sizes.values.firstOrNull()?.let {
            AdaptiveStreamSize(it.width, it.height)
        },
        fps = cfg.targetFps,
        outputType = variant.outputType
    ).copy(
        mode = modeName + "|" +
            if (attempt.strategy == AdaptiveStrategy.LOGICAL_PHYSICAL) {
                "stable-v8"
            } else "stable-v8" +
            "|" + variant.identity
    )

    /** Lens the user's final zoom destination selects, if known. */
    private fun adaptiveDestinationLensId(): String? {
        val effective = adaptiveBindContext?.effectiveLenses
            ?.sortedBy { it.zoomFactor } ?: return null
        if (effective.isEmpty()) return null
        val visibleId = adaptiveVisibleLensId
            ?: adaptiveStatus.displayedLensId
        val visibleIndex = effective.indexOfFirst { it.id == visibleId }
        val index = AdaptiveVisibleTargetPolicy.desiredIndex(
            effective.map { it.zoomFactor },
            adaptiveLastDestinationZoom,
            visibleIndex
        )
        return effective.getOrNull(index)?.id
    }

    private fun launchAcceptanceForCurrentGroup(
        desiredLensId: String?,
        previousPartnerLensId: String? = null
    ): Boolean {
        val bindCtx = adaptiveBindContext ?: return false
        val attempt = adaptiveCurrentAttempt ?: return false
        val variant = adaptiveCurrentVariant ?: return false
        val lenses = adaptiveLenses.sortedBy { it.zoomFactor }
        if (lenses.isEmpty()) return false
        val desired = lenses.firstOrNull { it.id == desiredLensId }
            ?: lenses.minByOrNull { abs(it.zoomFactor - 1f) }
            ?: return false
        launchAdaptiveAcceptance(
            AdaptiveAcceptanceContext(
                attempt = attempt,
                lenses = lenses,
                desired = desired,
                variant = variant,
                cfg = bindCtx.cfg,
                modeName = bindCtx.modeName,
                cacheKey = adaptiveCacheKeyFor(
                    attempt, variant, bindCtx.modeName, bindCtx.cfg
                ),
                unsupportedKey = adaptiveUnsupportedKey(
                    bindCtx.modeName, bindCtx.cfg,
                    bindCtx.enableStillCapture
                ),
                preserveRecording = recording,
                previousPartnerLensId = previousPartnerLensId
            )
        )
        return true
    }

    /**
     * Fast stale/green recovery, long before the 2 s acceptance
     * verdict. A dead third sensor downgrades to the adjacent pair
     * containing the user's destination (anchor kept streaming); a
     * dead/green partner is removed to anchor-only when it is not
     * the destination. Only when the destination/displayed sensor
     * itself is dead with no valid anchor does the original route
     * return, instead of seconds of black preview.
     */
    private fun scheduleAdaptiveStaleRecovery(
        glStatus: GlAdaptivePipelineStatus,
        reason: String
    ) {
        if (adaptiveRecoveryInFlight || adaptiveSwapInFlight ||
            adaptiveReconfiguring || !adaptiveActive ||
            adaptiveTeardownInFlight
        ) return
        val badIds = glStatus.greenSourceIds.toSet() +
            AdaptiveRecoveryPolicy.staleLensIds(
                glStatus.sources.associate { it.id to it.frameAgeMs },
                groupAgeMs = SystemClock.elapsedRealtime() -
                    adaptiveGroupRevealedAtMs
            )
        adaptiveRecoveryDedupe.clearIfHealthy(badIds)
        if (badIds.isEmpty()) return
        // GL status ticks about twice a second. Handle each bad
        // signature once; an identical signature after recovery
        // means the group did not change, so escalate to the
        // original route instead of looping (and rewriting the
        // failure cache) on every tick.
        val signature = "group=${adaptiveLensIds.sorted()} " +
            "bad=${badIds.sorted()} " +
            "destination=${adaptiveDestinationLensId()} " +
            "displayed=${glStatus.displayedSourceId}"
        when (adaptiveRecoveryDedupe.begin(signature)) {
            AdaptiveRecoveryDedupe.Decision.SUPPRESS -> return
            AdaptiveRecoveryDedupe.Decision.ESCALATE -> {
                try {
                    fallbackAdaptiveUnsupported(
                        "$reason; adaptive recovery made no progress " +
                            "($signature), original method restored"
                    )
                } finally {
                    adaptiveRecoveryDedupe.finish()
                }
                return
            }
            AdaptiveRecoveryDedupe.Decision.HANDLE -> Unit
        }
        adaptiveRecoveryInFlight = true
        adaptiveScope.launch {
            try {
                recoverAdaptiveStaleOrGreen(glStatus, reason)
            } catch (e: Exception) {
                Log.w(tag, "Adaptive stale recovery failed", e)
            } finally {
                adaptiveRecoveryInFlight = false
                adaptiveRecoveryDedupe.finish()
            }
        }
    }

    private suspend fun recoverAdaptiveStaleOrGreen(
        glStatus: GlAdaptivePipelineStatus,
        reason: String
    ) {
        if (!adaptiveActive || adaptiveSwapInFlight) return
        val bindCtx = adaptiveBindContext ?: return
        val effective = bindCtx.effectiveLenses.sortedBy { it.zoomFactor }
        val factorById = effective.associate { it.id to it.zoomFactor }
        val destinationId = adaptiveDestinationLensId()
        val displayedId = glStatus.displayedSourceId
            ?: adaptiveStatus.displayedLensId
        val badIds = glStatus.greenSourceIds.toSet() +
            AdaptiveRecoveryPolicy.staleLensIds(
                glStatus.sources.associate { it.id to it.frameAgeMs },
                groupAgeMs = SystemClock.elapsedRealtime() -
                    adaptiveGroupRevealedAtMs
            )
        if (badIds.isEmpty()) return
        Log.w(
            tag,
            "Adaptive fast recovery reason=$reason bad=$badIds " +
                "displayed=$displayedId destination=$destinationId " +
                "group=${adaptiveLensIds}"
        )
        // Stability first: any stale/green sensor in the pair that
        // is displayed or is the user's destination restores the
        // original route. No partner removal / anchor-only cleverness.
        if ((destinationId != null && destinationId in badIds) ||
            (displayedId != null && displayedId in badIds) ||
            adaptiveLenses.size != 2
        ) {
            fallbackAdaptiveUnsupported(
                "$reason; adaptive sensor(s) $badIds stale/green, " +
                    "original method restored"
            )
        }
    }

    /**
     * Background performance acceptance: warmup, then at least 2 s
     * of measurement while the preview (already revealed after
     * colour proof) keeps running. Borderline earns a second
     * measurement; it never becomes a permanent failure.
     */
    private fun launchAdaptiveAcceptance(ctx: AdaptiveAcceptanceContext) {
        val generation = ++adaptiveAcceptanceGeneration
        adaptiveAcceptanceJob?.cancel()
        adaptiveAcceptancePending = true
        adaptiveCurrentCacheKey = ctx.cacheKey
        adaptiveCurrentUnsupportedKey = ctx.unsupportedKey
        Log.i(
            tag,
            "Adaptive acceptance measuring attempt=${ctx.attempt.identity} " +
                "variant=${ctx.variant.identity} warmupMs=" +
                "${AdaptiveAcceptancePolicy.WARMUP_MS} measurementMs=" +
                "${AdaptiveAcceptancePolicy.MEASUREMENT_MS} " +
                "nonBlocking=true"
        )
        adaptiveAcceptanceJob = adaptiveScope.launch {
            try {
                var measurement = 1
                while (true) {
                    val verdict = measureAdaptiveAcceptance(
                        ctx, measurement, generation
                    ) ?: return@launch
                    if (generation != adaptiveAcceptanceGeneration) {
                        return@launch
                    }
                    when (AdaptiveAcceptancePolicy.decide(
                        verdict, measurement
                    )) {
                        AdaptiveAcceptancePolicy.Decision.ACCEPT -> {
                            adaptiveAcceptancePending = false
                            adaptiveAcceptedAtMs =
                                SystemClock.elapsedRealtime()
                            adaptiveLowPerformanceSinceMs = 0L
                            adaptiveCache.recordSuccess(
                                ctx.cacheKey,
                                SystemClock.elapsedRealtime()
                            )
                            saveAdaptiveCache()
                            clearAdaptiveUnsupported(ctx.unsupportedKey)
                            publishAdaptiveStatus(
                                adaptiveStatus.copy(fallbackReason = null)
                            )
                            Log.i(
                                tag,
                                "Adaptive acceptance accepted " +
                                    "attempt=${ctx.attempt.identity} " +
                                    "measurement=$measurement " +
                                    verdict.reason
                            )
                            return@launch
                        }
                        AdaptiveAcceptancePolicy.Decision.MEASURE_AGAIN -> {
                            Log.i(
                                tag,
                                "Adaptive acceptance borderline; " +
                                    "second measurement instead of " +
                                    "fallback, no permanent failure: " +
                                    verdict.reason
                            )
                            measurement++
                        }
                        AdaptiveAcceptancePolicy.Decision.REJECT -> {
                            handleAdaptiveAcceptanceReject(
                                ctx, verdict, generation
                            )
                            return@launch
                        }
                    }
                }
            } catch (e: Exception) {
                if (generation == adaptiveAcceptanceGeneration) {
                    adaptiveAcceptancePending = false
                    Log.w(tag, "Adaptive acceptance aborted", e)
                }
            }
        }
    }

    private suspend fun measureAdaptiveAcceptance(
        ctx: AdaptiveAcceptanceContext,
        measurement: Int,
        generation: Long
    ): AdaptivePerformanceVerdict? {
        if (measurement == 1) {
            kotlinx.coroutines.delay(AdaptiveAcceptancePolicy.WARMUP_MS)
        }
        if (generation != adaptiveAcceptanceGeneration ||
            !adaptiveActive ||
            adaptiveLensIds.toSet() != ctx.lenses.map { it.id }.toSet()
        ) return null
        val start = gl.adaptiveStatus()
        val startMs = SystemClock.elapsedRealtime()
        kotlinx.coroutines.delay(AdaptiveAcceptancePolicy.MEASUREMENT_MS)
        if (generation != adaptiveAcceptanceGeneration ||
            !adaptiveActive ||
            adaptiveLensIds.toSet() != ctx.lenses.map { it.id }.toSet()
        ) return null
        val colour = gl.adaptiveColourProof()
        val end = gl.adaptiveStatus()
        val windowMs =
            (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
        val displayedId = end.displayedSourceId ?: ctx.desired.id
        fun sourceFps(id: String): Float {
            val s = start.sources.firstOrNull { it.id == id }
            val e = end.sources.firstOrNull { it.id == id }
            return if (s != null && e != null) {
                (e.receivedFrameCount - s.receivedFrameCount)
                    .coerceAtLeast(0L) * 1_000f / windowMs
            } else 0f
        }
        val drawnFps = (end.drawnFrameCount - start.drawnFrameCount)
            .coerceAtLeast(0L) * 1_000f / windowMs
        val sample = AdaptivePerformanceSample(
            requestedFps = ctx.cfg.targetFps,
            displayedSourceFps = sourceFps(displayedId),
            drawnFps = drawnFps,
            frameAgeMs = end.displayedFrameAgeMs,
            frameAgeStartMs = start.displayedFrameAgeMs,
            windowMs = windowMs,
            uploadMs = end.sources.firstOrNull { it.id == displayedId }
                ?.uploadMsEma ?: 0f,
            drawMs = end.drawMsEma
        )
        val sourceFps = ctx.lenses.associate { it.id to sourceFps(it.id) }
        val verdict = if (colour.greenSourceIds.isNotEmpty()) {
            AdaptivePerformanceVerdict(
                accepted = false,
                reason = "green frame content on lens(es) " +
                    colour.greenSourceIds.joinToString(",") +
                    " during acceptance; group unsupported",
                requiredFps = ctx.cfg.targetFps *
                    AdaptivePerformancePolicy.REQUIRED_FRACTION
            )
        } else {
            AdaptivePerformancePolicy.evaluateStableGroup(
                sample, sourceFps
            )
        }
        val line = "attempt=${ctx.attempt.identity} " +
            "variant=${ctx.variant.identity} measurement=$measurement " +
            "windowMs=$windowMs " + sample.describe() +
            " sources=" + sourceFps.entries.joinToString(",") {
                "${it.key}:${"%.1f".format(it.value)}fps"
            } + " verdict=${verdict.reason} " +
            "borderline=${verdict.borderline}"
        lastAdaptivePerformance =
            (lastAdaptivePerformance + line).takeLast(12)
        Log.i(tag, "Adaptive acceptance $line")
        return verdict
    }


    /**
     * 1920x1080 pair stream did not sustain the requested rate:
     * remember that exact pair/mode/resolution/fps failure until
     * explicit Retry, then rebind the same destination pair at the
     * stable 1280x720 stream. This is not an original-method
     * fallback, including in Force mode. Recording is handled by
     * callers (file continues; remembered 720p applies next bind).
     */
    private suspend fun downgradeAdaptiveHighResolution(
        reason: String,
        cacheKey: AdaptiveCacheKey?,
        desiredLensId: String?
    ): Boolean {
        cacheKey?.let {
            adaptiveCache.recordFailure(
                it, AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET,
                SystemClock.elapsedRealtime()
            )
            saveAdaptiveCache()
        }
        return adaptiveRebindMutex.withLock {
            // L'utente può aver già cambiato coppia o chiuso la camera.
            if (!adaptiveActive || adaptiveCurrentCacheKey != cacheKey) true
            else downgradeAdaptiveHighResolutionLocked(
                reason, cacheKey, desiredLensId
            )
        }
    }

    private suspend fun downgradeAdaptiveHighResolutionLocked(
        reason: String,
        cacheKey: AdaptiveCacheKey?,
        desiredLensId: String?
    ): Boolean {
        synchronized(adaptiveTargetLock) {
            if (adaptiveHighResolutionDowngradeInFlight) return true
            adaptiveHighResolutionDowngradeInFlight = true
        }
        val bindCtx = adaptiveBindContext ?: run {
            adaptiveHighResolutionDowngradeInFlight = false
            return false
        }
        val desired = desiredLensId
            ?: adaptiveDestinationLensId()
            ?: adaptiveStatus.displayedLensId
            ?: adaptiveStatus.requestedLensId
            ?: run {
                adaptiveHighResolutionDowngradeInFlight = false
                return false
            }
        cacheKey?.let { key ->
            adaptiveCache.recordFailure(
                key,
                AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET,
                SystemClock.elapsedRealtime()
            )
            saveAdaptiveCache()
        }
        val previousLensId = adaptiveStatus.displayedLensId
            ?: adaptiveStatus.requestedLensId
        val zoom = adaptiveLastDestinationZoom
            .takeIf { it > 0f } ?: adaptiveLastZoom
        val startedAt = SystemClock.elapsedRealtime()
        // Same non-recording pair-change contract as a destination
        // rebind: hold last frame, zoom continues over it, shutter
        // queues, hold always ends. Recording path is untouched
        // (acceptance downgrade while recording never reaches here).
        adaptivePairChangeCount.incrementAndGet()
        var stillGateLocked = false
        var hold = false
        var reached = false
        try {
            if (!recording) {
                adaptiveStillCaptureGate.lock()
                stillGateLocked = true
            }
            hold = gl.beginAdaptiveHold(bindCtx.cfg.targetFps)
            adaptiveReconfiguring = true
            Log.w(
                tag,
                "Adaptive high-resolution preview 1920x1080 did not " +
                    "sustain fps; downgrading same pair/mode to " +
                    "1280x720 (remembered until Retry): $reason"
            )
            publishAdaptiveStatus(
                adaptiveStatus.copy(
                    fallbackReason = "1920x1080 pair stream did not " +
                        "sustain fps; using 1280x720 for this " +
                        "pair/mode until Retry: $reason",
                    unsupported = false
                )
            )
            reached = openAdaptiveInternal(
                bindCtx.preview, bindCtx.cfg, zoom,
                bindCtx.modeName, bindCtx.effectiveLenses,
                bindCtx.originalCameraId, bindCtx.torch,
                bindCtx.enableStillCapture, bindCtx.stillAspect,
                desiredLensIdOverride = desired,
                preserveRecording = false,
                restoreLensId = previousLensId
            )
            Log.i(
                tag,
                "Adaptive high-resolution downgrade reached=$reached " +
                    "desired=$desired group=$adaptiveLensIds " +
                    "pairStream=${adaptiveStatus.width}x" +
                    "${adaptiveStatus.height}"
            )
            if (!reached) {
                try {
                    onAdaptiveFailure?.invoke(
                        "1920x1080 pair stream failed and 1280x720 " +
                            "downgrade could not open: $reason"
                    )
                } catch (_: Exception) {}
            }
            return reached
        } finally {
            adaptiveReconfiguring = false
            adaptiveHighResolutionDowngradeInFlight = false
            if (hold) gl.endAdaptiveHold()
            if (stillGateLocked) adaptiveStillCaptureGate.unlock()
            adaptivePairChangeCount.decrementAndGet()
            Log.i(
                tag,
                "Adaptive high-resolution downgrade hold=$hold " +
                    "reached=$reached recording=$recording " +
                    "durationMs=" +
                    "${SystemClock.elapsedRealtime() - startedAt}"
            )
        }
    }

    private suspend fun handleAdaptiveAcceptanceReject(
        ctx: AdaptiveAcceptanceContext,
        verdict: AdaptivePerformanceVerdict,
        generation: Long
    ) {
        if (generation != adaptiveAcceptanceGeneration) return
        adaptiveAcceptancePending = false
        if (ctx.variant.isHighResolutionPreview) {
            if (recording || ctx.preserveRecording) {
                // Remember 1080p failure for this pair/mode and keep
                // the file untouched; next bind uses 720p. Status
                // still shows the actual 1920x1080 stream in use now.
                adaptiveCache.recordFailure(
                    ctx.cacheKey,
                    AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET,
                    SystemClock.elapsedRealtime()
                )
                saveAdaptiveCache()
                adaptiveAcceptedAtMs = SystemClock.elapsedRealtime()
                publishAdaptiveStatus(
                    adaptiveStatus.copy(
                        fallbackReason = "1920x1080 pair stream did " +
                            "not sustain fps while recording; file " +
                            "continued and 1280x720 will be used " +
                            "for this pair/mode until Retry: " +
                            verdict.reason,
                        unsupported = false
                    )
                )
                Log.w(
                    tag,
                    "Adaptive high-resolution acceptance failed " +
                        "while recording; remembered 720p downgrade " +
                        "for next bind, file untouched: " +
                        verdict.reason
                )
                return
            }
            val desired = adaptiveDestinationLensId()
                ?: adaptiveStatus.displayedLensId
                ?: ctx.desired.id
            adaptiveScope.launch {
                downgradeAdaptiveHighResolution(
                    verdict.reason, ctx.cacheKey, desired
                )
            }
            return
        }
        if (forceAdaptiveMode) {
            Log.w(tag, "FORCE adaptive acceptance rejected but " +
                "keeping pair (no original fallback): ${verdict.reason}")
            publishAdaptiveStatus(adaptiveStatus.copy(
                fallbackReason = "FORCE adaptive keeping laggy/unsupported " +
                    "pair: ${verdict.reason}", unsupported = false))
            return
        }
        val failureReason = when {
            verdict.borderline ->
                AdaptiveFailureReason.PERFORMANCE_BORDERLINE
            verdict.reason.contains("green frame", true) ->
                AdaptiveFailureReason.STREAM_CONFIGURATION_UNSUPPORTED
            else -> AdaptiveFailureReason.PERFORMANCE_BELOW_TARGET
        }
        adaptiveCache.recordFailure(
            ctx.cacheKey, failureReason, SystemClock.elapsedRealtime()
        )
        saveAdaptiveCache()
        Log.w(
            tag,
            "Adaptive acceptance rejected attempt=${ctx.attempt.identity} " +
                "borderline=${verdict.borderline} " +
                "permanent=${!verdict.borderline}: ${verdict.reason}"
        )
        if (recording || ctx.preserveRecording) {
            // Never interrupt the file for acceptance.
            adaptiveAcceptedAtMs = SystemClock.elapsedRealtime()
            if (!verdict.borderline) {
                markAdaptiveUnsupported(
                    ctx.unsupportedKey, verdict.reason
                )
            }
            publishAdaptiveStatus(
                adaptiveStatus.copy(
                    fallbackReason = "performance acceptance failed " +
                        "while recording; file continued: " +
                        verdict.reason,
                    unsupported = !verdict.borderline
                )
            )
            Log.w(
                tag,
                "Adaptive acceptance failed while recording; " +
                    "encoder/muxer/audio/file untouched"
            )
            return
        }
        if (verdict.borderline) {
            fallbackAdaptiveTemporary(
                verdict.reason +
                    "; temporary borderline failure, original route"
            )
        } else {
            fallbackAdaptiveUnsupported(verdict.reason)
        }
    }

    /**
     * Schedules the one automatic retry a true swap failure earns
     * when its backoff expires. Without this, a stationary zoom
     * stayed on the anchor crop forever: spring frames were
     * suppressed during backoff and nothing retried afterwards.
     * The retry rechecks that the destination is still wanted and
     * still outside the active group before opening anything.
     */
    private fun scheduleAdaptiveSwapRetry(
        desiredLensId: String,
        delayMs: Long
    ) {
        adaptiveSwapRetryJob?.cancel()
        Log.i(
            tag,
            "Adaptive pair swap retry to $desiredLensId scheduled " +
                "in ${delayMs}ms"
        )
        adaptiveSwapRetryJob = adaptiveScope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (adaptiveTeardownInFlight || adaptiveLifecyclePaused ||
                !adaptiveActive || desiredLensId in adaptiveLensIds ||
                adaptiveDestinationLensId() != desiredLensId
            ) {
                Log.i(
                    tag,
                    "Adaptive pair swap retry to $desiredLensId " +
                        "dropped: destination no longer wanted " +
                        "destination=${adaptiveDestinationLensId()} " +
                        "group=$adaptiveLensIds active=$adaptiveActive"
                )
                return@launch
            }
            val zoom = adaptiveLastDestinationZoom
                .takeIf { it > 0f } ?: adaptiveLastZoom
            Log.i(
                tag,
                "Adaptive pair swap automatic retry to " +
                    "$desiredLensId zoom=$zoom recording=$recording"
            )
            try {
                if (recording) {
                    reconfigureAdaptiveRecording(desiredLensId, zoom)
                } else {
                    swapAdaptivePartner(desiredLensId, zoom)
                }
            } catch (e: Exception) {
                Log.w(tag, "Adaptive pair swap retry failed", e)
            }
        }
    }

    /**
     * Stability-first destination change: full adjacent-pair rebind.
     * Partner-only sequencing repeatedly failed in the field
     * (ERROR_MAX_CAMERAS_IN_USE, black preview, sensor never entered),
     * while a fresh concurrent PRIVATE pair opened reliably at
     * ~30 fps. Close everything experimental, open the destination
     * pair from scratch under the GL hold/spring crop, reveal only
     * after frame + repeated colour proof. Slower is accepted.
     * Recording keeps encoder/muxer/audio/file untouched.
     */
    suspend fun swapAdaptivePartner(
        desiredLensId: String,
        displayZoom: Float,
        restore: Boolean = false
    ): Boolean {
        // Count from queueing, not from mutex acquisition, so a
        // shutter press queues behind this change instead of racing
        // the session close.
        adaptivePairChangeCount.incrementAndGet()
        try {
        val ticket = adaptiveSwapCoordinator.request(
            desiredLensId, displayZoom, adaptiveSwapInFlight
        )
        return adaptiveRebindMutex.withLock {
            if (adaptiveTeardownInFlight ||
                !adaptiveSwapCoordinator.isCurrent(ticket)
            ) return@withLock false
            if (!adaptiveSwapCoordinator.shouldExecute(ticket)) {
                return@withLock true
            }
            var current = ticket
            var result = false
            while (true) {
                result = rebindAdaptivePair(current.lensId, current.zoom)
                adaptiveSwapCoordinator.markHandled(current)
                val pending =
                    adaptiveSwapCoordinator.consumePendingAfter(current)
                        ?: break
                if (pending.lensId == current.lensId ||
                    pending.lensId in adaptiveLensIds
                ) {
                    adaptiveSwapCoordinator.markHandled(pending)
                    break
                }
                current = pending
            }
            result
        }
        } finally {
            adaptivePairChangeCount.decrementAndGet()
        }
    }

    private suspend fun rebindAdaptivePair(
        desiredLensId: String,
        displayZoom: Float
    ): Boolean {
        if (desiredLensId in adaptiveLensIds && !forceAdaptiveMode) {
            requestAdaptiveZoom(displayZoom, displayZoom)
            return true
        }
        val context = adaptiveBindContext ?: return false
        val previousLensId = adaptiveStatus.displayedLensId
            ?: adaptiveStatus.requestedLensId
        val startedAt = SystemClock.elapsedRealtime()
        if (recording) {
            val reached = reconfigureAdaptiveRecording(
                desiredLensId, displayZoom, forceCleanRestart = true
            )
            Log.i(tag, "Adaptive full pair rebind recording " +
                "desired=$desiredLensId reached=$reached " +
                "durationMs=${SystemClock.elapsedRealtime() - startedAt}")
            return reached
        }
        // Non-recording pair change: hold the last frame, keep the
        // spring zoom running over it (GL hold scale follows
        // trackMag), and always end the hold on success, error or
        // pause. The still gate makes a shutter press queue behind
        // the change, and a capture already running finish first.
        return adaptiveStillCaptureGate.withLock {
            val hold = gl.beginAdaptiveHold(context.cfg.targetFps)
            adaptiveReconfiguring = true
            var reached = false
            var failure: String? = null
            try {
                reached = openAdaptiveInternal(
                    context.preview, context.cfg, displayZoom,
                    context.modeName, context.effectiveLenses,
                    context.originalCameraId, context.torch,
                    context.enableStillCapture, context.stillAspect,
                    desiredLensIdOverride = desiredLensId,
                    preserveRecording = false,
                    restoreLensId = previousLensId
                )
                reached
            } catch (e: CancellationException) {
                failure = "cancelled"
                throw e
            } catch (e: Exception) {
                failure = "${e.javaClass.simpleName}:${e.message}"
                throw e
            } finally {
                adaptiveReconfiguring = false
                if (hold) gl.endAdaptiveHold()
                Log.i(
                    tag,
                    "Adaptive full pair rebind desired=$desiredLensId " +
                        "previous=$previousLensId reached=$reached " +
                        "hold=$hold recording=false " +
                        "durationMs=" +
                        "${SystemClock.elapsedRealtime() - startedAt} " +
                        "group=$adaptiveLensIds displayed=" +
                        "${adaptiveStatus.displayedLensId} " +
                        "failure=$failure"
                )
            }
        }
    }

    private fun sampleProcessCpuPercent(): Float {
        return try {
            val stat = java.io.File("/proc/self/stat").readText()
            val afterComm = stat.substringAfterLast(')').trim().split(' ')
            // Fields after comm: state is field 3 overall, so utime
            // (14) is index 11 here and stime (15) index 12.
            val ticks = afterComm[11].toLong() + afterComm[12].toLong()
            val nowMs = SystemClock.elapsedRealtime()
            val previousTicks = adaptiveCpuTicks
            val previousMs = adaptiveCpuSampleMs
            adaptiveCpuTicks = ticks
            adaptiveCpuSampleMs = nowMs
            if (previousTicks < 0L || nowMs <= previousMs) {
                adaptiveCpuPercent
            } else {
                val ticksPerSecond = try {
                    android.system.Os.sysconf(
                        android.system.OsConstants._SC_CLK_TCK
                    ).toFloat()
                } catch (_: Exception) {
                    100f
                }.coerceAtLeast(1f)
                val cpuSeconds = (ticks - previousTicks) / ticksPerSecond
                val wallSeconds = (nowMs - previousMs) / 1_000f
                adaptiveCpuPercent =
                    (cpuSeconds / wallSeconds * 100f).coerceAtLeast(0f)
                adaptiveCpuPercent
            }
        } catch (_: Exception) {
            -1f
        }
    }

    private fun thermalStatusName(): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return "unknown"
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE)
                as? PowerManager ?: return "unknown"
            when (power.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "none"
                PowerManager.THERMAL_STATUS_LIGHT -> "light"
                PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                PowerManager.THERMAL_STATUS_SEVERE -> "severe"
                PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                else -> "unknown"
            }
        } catch (_: Exception) {
            "unknown"
        }
    }

    private fun onGlAdaptiveStatus(glStatus: GlAdaptivePipelineStatus) {
        if (!adaptiveActive || adaptiveReconfiguring) return
        if (glStatus.greenSourceIds.isNotEmpty() &&
            !adaptiveFailureNotified
        ) {
            // One green sensor must not black/fallback the whole
            // group while the anchor is valid: GL already rescued
            // the displayed source if needed; recovery downgrades a
            // large group or removes the bad partner. Only a green
            // destination/displayed sensor with no valid anchor
            // restores the original route.
            val reason = "green frame content on lens(es) " +
                glStatus.greenSourceIds.joinToString(",") +
                " during use"
            // No failure-cache write here: a green hidden partner or
            // a bad anchor with a valid partner must not poison a
            // working pair, and this tick repeats about twice a
            // second. Recovery records only a large-group downgrade;
            // fallback records the unsupported verdict once.
            scheduleAdaptiveStaleRecovery(glStatus, reason)
            // Fall through so displayed/status stay reconciled with
            // the rescue anchor instead of stale green state.
        }
        val staleIds = AdaptiveRecoveryPolicy.staleLensIds(
            glStatus.sources.associate { it.id to it.frameAgeMs },
            groupAgeMs = SystemClock.elapsedRealtime() -
                adaptiveGroupRevealedAtMs
        )
        if (staleIds.isNotEmpty() && !adaptiveFailureNotified) {
            scheduleAdaptiveStaleRecovery(
                glStatus,
                "stale adaptive sensor(s) $staleIds"
            )
        }
        adaptiveLastGlStatus = glStatus
        val nowMs = SystemClock.elapsedRealtime()
        val displayed = glStatus.displayedSourceId
        adaptivePrewarmLensId = null
        adaptivePrewarmFps = 0f
        adaptivePrewarmLatencyMs = -1L
        if (displayed != null && displayed != adaptiveStatus.displayedLensId) {
            val previousVisible = adaptiveVisibleLensId
            adaptiveVisibleLensId = displayed
            adaptiveDisplayedSwitchAtMs = nowMs
            activePhysicalId = displayed
            // Still capture always targets the visible sensor, never
            // a prewarmed/pending one.
            stillReader = adaptiveStillReaders[displayed]
                ?: adaptiveStillReaders[ADAPTIVE_LOGICAL_JPEG_KEY]
            stillSize = stillReader?.let { Size(it.width, it.height) }
            val visibleLens = adaptiveLenses
                .firstOrNull { it.id == displayed }
            if (visibleLens != null) {
                stillCropRatio =
                    (adaptiveLastZoom / visibleLens.zoomFactor)
                        .coerceAtLeast(1f)
            }
            val deviceId = adaptiveLensDeviceIds[displayed]
            if (deviceId != null && adaptiveStatus.strategy ==
                AdaptiveStrategy.CONCURRENT_INDEPENDENT
            ) {
                device = adaptiveDevices[deviceId]
                session = adaptiveSessions[deviceId]
                requestBuilder = adaptiveBuilders[deviceId]
                cameraId = deviceId
            }
            Log.i(
                tag,
                "Adaptive displayed lens $previousVisible -> $displayed " +
                    "switchLatencyMs=${glStatus.lastSwitchLatencyMs} " +
                    "stableTargets=$adaptiveTargetLensIds " +
                    "targets=$adaptiveTargetLensIds " +
                    "sourceFps=${glStatus.sources.map { it.id to it.fps }} " +
                    "drawnFps=${"%.1f".format(glStatus.drawnFps)}"
            )
        }
        val cpuPercent = sampleProcessCpuPercent()
        val thermal = thermalStatusName()
        val displayedSource = glStatus.sources
            .firstOrNull { it.id == displayed }
        publishAdaptiveStatus(
            adaptiveStatus.copy(
                requestedLensId = glStatus.requestedSourceId
                    ?: adaptiveStatus.requestedLensId,
                displayedLensId = displayed ?: adaptiveStatus.displayedLensId,
                savedStillWidth = stillSize?.width
                    ?: adaptiveStatus.savedStillWidth,
                savedStillHeight = stillSize?.height
                    ?: adaptiveStatus.savedStillHeight,
                sourceFps = glStatus.sources.associate { it.id to it.fps },
                switchLatencyMs = glStatus.lastSwitchLatencyMs,
                drawnFps = glStatus.drawnFps,
                glFrameMs = glStatus.glFrameMsEma,
                drawMs = glStatus.drawMsEma,
                uploadMs = displayedSource?.uploadMsEma ?: 0f,
                frameAgeMs = glStatus.displayedFrameAgeMs,
                processCpuPercent = cpuPercent,
                thermalStatus = thermal,
                targetLensIds = adaptiveTargetLensIds.toList(),
                prewarmLensId = adaptivePrewarmLensId,
                prewarmFps = adaptivePrewarmFps,
                prewarmLatencyMs = adaptivePrewarmLatencyMs
            )
        )
        if (nowMs - adaptiveLastPerformanceLogMs >= 2_000L) {
            adaptiveLastPerformanceLogMs = nowMs
            val inactive = glStatus.sources
                .filter { it.id !in adaptiveTargetLensIds }
                .joinToString(",") {
                    "${it.id}:rx=${it.receivedFrameCount}" +
                        "/fps=${"%.1f".format(it.fps)}"
                }
            val line = "displayed=$displayed " +
                "targets=$adaptiveTargetLensIds sensors=" +
                "${adaptiveTargetLensIds.size} " +
                "prewarm=$adaptivePrewarmLensId " +
                "prewarmFps=${"%.1f".format(adaptivePrewarmFps)} " +
                "stableTargets=$adaptiveTargetLensIds " +
                "sourceFps=" + glStatus.sources.joinToString(",") {
                    "${it.id}:${"%.1f".format(it.fps)}" +
                        "(up=${it.uploadedFrameCount}" +
                        ",hiddenDropped=${it.hiddenDroppedFrameCount}" +
                        ",ageMs=${it.frameAgeMs}" +
                        ",sensorAgeMs=${it.sensorAgeMs}" +
                        ",meanRgb=" + it.meanRgb.joinToString(",") { v ->
                            "%.3f".format(v)
                        } +
                        ",dataSpace=${it.dataSpace}" +
                        ",sensorTs=${it.lastFrameTimestampNs}" +
                        ",uploadMs=${"%.2f".format(it.uploadMsEma)})"
                } +
                " inactive=[$inactive]" +
                " drawnFps=${"%.1f".format(glStatus.drawnFps)}" +
                " glFrameMs=${"%.2f".format(glStatus.glFrameMsEma)}" +
                " drawMs=${"%.2f".format(glStatus.drawMsEma)}" +
                " frameAgeMs=${glStatus.displayedFrameAgeMs}" +
                " switchLatencyMs=${glStatus.lastSwitchLatencyMs}" +
                " cpu=" + (if (cpuPercent >= 0f) {
                    "${"%.0f".format(cpuPercent)}%"
                } else "unknown") +
                " thermal=$thermal recording=$recording"
            lastAdaptivePerformance =
                (lastAdaptivePerformance + line).takeLast(12)
            Log.i(tag, "Adaptive performance $line")
        }
        // Continuous stable-group check: every streaming sensor and
        // the drawn output must stay near the requested rate. A
        // sustained dip/death downgrades to the original route and
        // is remembered for this build+app version. While recording
        // the file is never interrupted for this.
        val requestedFps = adaptiveStatus.fps
        if (requestedFps > 0 && adaptiveAcceptedAtMs > 0L &&
            nowMs - adaptiveAcceptedAtMs > 2_500L &&
            !adaptiveReconfiguring && !adaptiveAcceptancePending
        ) {
            val verdict = AdaptivePerformancePolicy.evaluateStableGroup(
                AdaptivePerformanceSample(
                    requestedFps = requestedFps,
                    displayedSourceFps = displayedSource?.fps ?: 0f,
                    drawnFps = glStatus.drawnFps,
                    frameAgeMs = glStatus.displayedFrameAgeMs,
                    uploadMs = displayedSource?.uploadMsEma ?: 0f,
                    drawMs = glStatus.drawMsEma
                ),
                glStatus.sources.associate { it.id to it.fps }
            )
            when {
                verdict.accepted -> {
                    adaptiveLowPerformanceSinceMs = 0L
                    adaptivePrewarmLowSinceMs = 0L
                }
                recording -> {
                    if (adaptiveLowPerformanceSinceMs == 0L) {
                        adaptiveLowPerformanceSinceMs = nowMs
                        Log.w(
                            tag,
                            "Adaptive stable-group performance below " +
                                "target while recording; keeping " +
                                "file/encoder/audio, will re-measure " +
                                "on next bind: " + verdict.reason
                        )
                        if (adaptiveCurrentVariant
                                ?.isHighResolutionPreview == true
                        ) {
                            adaptiveCurrentCacheKey?.let { key ->
                                adaptiveCache.recordFailure(
                                    key,
                                    AdaptiveFailureReason
                                        .PERFORMANCE_BELOW_TARGET,
                                    nowMs
                                )
                                saveAdaptiveCache()
                            }
                            publishAdaptiveStatus(
                                adaptiveStatus.copy(
                                    fallbackReason =
                                        "1920x1080 pair stream did " +
                                            "not sustain fps while " +
                                            "recording; file continued " +
                                            "and 1280x720 will be used " +
                                            "for this pair/mode until " +
                                            "Retry: " + verdict.reason,
                                    unsupported = false
                                )
                            )
                        }
                    }
                }
                else -> {
                    if (adaptiveLowPerformanceSinceMs == 0L) {
                        adaptiveLowPerformanceSinceMs = nowMs
                    } else if (
                        nowMs - adaptiveLowPerformanceSinceMs >= 1_500L &&
                        !adaptiveFailureNotified &&
                        !adaptiveHighResolutionDowngradeInFlight
                    ) {
                        adaptiveLowPerformanceSinceMs = 0L
                        if (adaptiveCurrentVariant
                                ?.isHighResolutionPreview == true
                        ) {
                            val cacheKey = adaptiveCurrentCacheKey
                            val desired = adaptiveDestinationLensId()
                                ?: displayed
                            adaptiveScope.launch {
                                downgradeAdaptiveHighResolution(
                                    "performance below target " +
                                        "during use: " +
                                        verdict.reason,
                                    cacheKey,
                                    desired
                                )
                            }
                        } else if (forceAdaptiveMode) {
                            Log.w(
                                tag,
                                "FORCE adaptive performance below " +
                                    "target; keeping pair: " +
                                    verdict.reason
                            )
                            // Re-arm the sustained window instead of
                            // logging/falling back every tick.
                            adaptiveLowPerformanceSinceMs = nowMs
                        } else {
                            adaptiveFailureNotified = true
                            Log.w(
                                tag,
                                "Adaptive stable-group performance " +
                                    "sustained below target; " +
                                    "downgrading and remembering " +
                                    "unsupported: " + verdict.reason
                            )
                            adaptiveCurrentCacheKey?.let { key ->
                                adaptiveCache.recordFailure(
                                    key,
                                    AdaptiveFailureReason
                                        .PERFORMANCE_BELOW_TARGET,
                                    nowMs
                                )
                                saveAdaptiveCache()
                            }
                            adaptiveCurrentUnsupportedKey?.let { key ->
                                markAdaptiveUnsupported(
                                    key,
                                    "performance below target " +
                                        "during use: " + verdict.reason
                                )
                            }
                            try {
                                onAdaptiveFailure?.invoke(
                                    "performance below target " +
                                        "during use: " + verdict.reason
                                )
                            } catch (_: Exception) {}
                        }
                    }
                }
            }
        }
    }

    /**
     * Routes a display zoom inside the stable group. Every group
     * sensor is already targeted and streaming; this only selects
     * the GL source at optical-factor thresholds (with hysteresis)
     * and sets GL crop. It never changes HAL targets, so there is
     * no prewarm, spent sensor, reissue or target churn. Outside
     * the group the caller binds the adjacent pair containing the
     * destination (reconfiguring under a hold frame while recording).
     */
    fun requestAdaptiveZoom(
        displayZoom: Float,
        destinationZoom: Float = displayZoom
    ): AdaptiveZoomResult {
        if (!adaptiveActive || adaptiveLenses.isEmpty()) {
            return AdaptiveZoomResult.INACTIVE
        }
        val lenses = adaptiveLenses.sortedBy { it.zoomFactor }
        val thresholds = lenses.map { lens ->
            AdaptiveVisibleTargetPolicy.config
                .thresholdFor(lens.id, lens.zoomFactor)
        }
        val visibleId = adaptiveVisibleLensId
            ?: adaptiveStatus.displayedLensId
            ?: adaptiveStatus.requestedLensId
        val visibleIndex = lenses.indexOfFirst { it.id == visibleId }
            .coerceAtLeast(0)
        val desiredIndex = AdaptiveVisibleTargetPolicy.desiredIndex(
            thresholds, displayZoom, visibleIndex
        )
        val destinationIndex = AdaptiveVisibleTargetPolicy.desiredIndex(
            thresholds, destinationZoom, visibleIndex
        )
        // Crop follows the current spring frame even when the
        // destination is outside this pair: the anchor keeps
        // streaming with GL crop toward the destination while the
        // partner swap runs, and the sensor switches at the
        // threshold during the animation.
        adaptiveLastZoom = displayZoom
        adaptiveLastDestinationZoom = destinationZoom
        val outsideBelow = destinationZoom < thresholds.first() * 0.97f &&
            visibleIndex != 0
        val outsideAbove = destinationZoom >= thresholds.last() &&
            destinationIndex == thresholds.lastIndex &&
            adaptiveDestinationLensId()?.let {
                it !in adaptiveLensIds
            } == true
        gl.setDisplayMag(displayZoom)
        val desiredId = lenses[desiredIndex].id
        if (adaptiveSwapInFlight) {
            // Spring frames during a partner swap: crop follows the
            // animation, but the source request must not be
            // overwritten with the anchor inside the old pair. That
            // turned a YUV partner hidden (no upload, colour proof
            // sampling nothing, deadline, restore, backoff) while
            // PRIVATE/OES was unaffected. The partner is marked as
            // GL proof source instead; the swap commits the source
            // selection when it settles.
            val visibleLens = lenses[visibleIndex]
            stillCropRatio =
                (displayZoom / visibleLens.zoomFactor)
                    .coerceAtLeast(1f)
            return if (outsideBelow || outsideAbove) {
                AdaptiveZoomResult.OUTSIDE_GROUP
            } else {
                AdaptiveZoomResult.IN_GROUP
            }
        }
        stillCropRatio =
            (displayZoom / lenses[desiredIndex].zoomFactor)
                .coerceAtLeast(1f)
        gl.requestAdaptiveSource(desiredId)
        if (desiredId != adaptiveStatus.requestedLensId) {
            publishAdaptiveStatus(
                adaptiveStatus.copy(
                    requestedLensId = desiredId,
                    targetLensIds = adaptiveTargetLensIds.toList(),
                    prewarmLensId = null
                )
            )
        }
        return if (outsideBelow || outsideAbove) {
            AdaptiveZoomResult.OUTSIDE_GROUP
        } else {
            AdaptiveZoomResult.IN_GROUP
        }
    }

    /** True when [lensId] is streaming in the active adaptive group. */
    fun adaptiveContains(lensId: String?): Boolean =
        adaptiveActive && lensId != null &&
            adaptiveLenses.any { it.id == lensId }


    suspend fun destroy() {
        if (!destroyed.compareAndSet(false, true)) return
        try {
            if (recording || recorder != null || logRecorder != null) {
                try {
                    stopRecording()
                } catch (e: Exception) {
                    Log.e(tag, "stopRecording during destroy failed", e)
                }
            }
            try {
                closeCamera()
            } catch (e: Exception) {
                Log.e(tag, "closeCamera during destroy failed", e)
            }
            stillCaptureEnabled = false
            gl.setPreview(null)
            previewSurface = null
            cameraId = null
        } finally {
            try {
                manager.unregisterAvailabilityCallback(availability)
            } catch (e: Exception) {
                Log.w(tag, "unregisterAvailabilityCallback failed", e)
            }
            try {
                gl.release()
            } finally {
                thread.quitSafely()
            }
        }
    }
}

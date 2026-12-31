package it.frafol.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.MeteringRectangle
import android.media.MediaRecorder
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import it.frafol.camera.AppLog as Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Concurrent-camera capability check for Dual recording.
 *
 * The authoritative source is [CameraManager.getConcurrentCameraIds]
 * (Android 11 / API 30+): the sets of camera IDs the HAL guarantees can stream at the
 * same time. LOGICAL_MULTI_CAMERA alone is *not* enough (it describes one
 * logical camera backed by several physical sensors, not front+rear
 * streaming), so a phone without a front+rear concurrent set gets no Dual
 * mode at all instead of a fake one that fails when opened.
 */
object DualCameraCapability {
    data class Probe(
        val supported: Boolean,
        val frontId: String?,
        /** Rear IDs that can stream together with [frontId] (physical lenses and/or the logical camera). */
        val rearIds: Set<String>,
        /** Translation key explaining why Dual is unavailable, when it is. */
        val reasonKey: String?
    )

    fun probe(context: Context): Probe {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return Probe(false, null, emptySet(),
                "Dual recording needs Android 11 or newer for concurrent cameras")
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return Probe(false, null, emptySet(), "Camera not available")
        return try {
            val facing = HashMap<String, Int?>()
            for (id in manager.cameraIdList) {
                facing[id] = try {
                    manager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.LENS_FACING)
                } catch (_: Exception) { null }
            }
            val frontIds = facing.filterValues {
                it == CameraCharacteristics.LENS_FACING_FRONT
            }.keys
            val backIds = facing.filterValues {
                it == CameraCharacteristics.LENS_FACING_BACK
            }.keys
            // Sets that contain at least one front and one rear camera.
            val usableSets = manager.concurrentCameraIds.filter { set ->
                set.any { it in frontIds } && set.any { it in backIds }
            }
            if (usableSets.isEmpty()) {
                return Probe(false, null, emptySet(),
                    "This phone does not support front and rear cameras at the same time")
            }
            val frontId = usableSets.firstNotNullOfOrNull { set ->
                set.firstOrNull { it in frontIds }
            }
            // Every rear ID the HAL guarantees concurrently, unfiltered:
            // physical lenses AND the logical camera. Filtering this set to
            // the known physical lenses dropped the logical camera whenever
            // one physical lens was also listed, which made the ultra-wide
            // unreachable in Dual (its only route was the logical zoom ratio
            // below 1). Lens routing (DualLensRouting) decides per zoom.
            val rearIds = usableSets.flatMap { set ->
                set.filter { it in backIds }
            }.toSet()
            Probe(frontId != null && rearIds.isNotEmpty(), frontId, rearIds,
                if (frontId == null) "This phone does not support front and rear cameras at the same time" else null)
        } catch (e: Exception) {
            Log.w("DualCamera", "concurrent camera probe failed", e)
            Probe(false, null, emptySet(),
                "This phone does not support front and rear cameras at the same time")
        }
    }

    /**
     * Advertised zoom-ratio range of a (logical) rear camera, for lens
     * routing. Null when the HAL reports none (pre-Android 11 style): the
     * caller then treats the camera as unable to switch lenses natively.
     */
    fun zoomRangeOf(context: Context, cameraId: String): Pair<Float, Float>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return null
        return try {
            val range = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: return null
            val min = range.lower
            val max = range.upper
            if (min.isFinite() && max.isFinite() && min > 0f && max >= min) min to max else null
        } catch (_: Exception) { null }
    }
}

/**
 * Dual recording engine: front + rear Camera2 sessions feeding two GL OES
 * textures, composited (fullscreen main + rounded-corner PiP with border)
 * into the preview surface and the MediaRecorder surface through the exact
 * same render pass, so the recorded file matches the preview, swap included.
 *
 * Streams are capped at 1080p30 per camera and the recording at 1080p30:
 * concurrent HAL guarantees and thermals make 4K/60 unrealistic here.
 * Dual opens only the main 1x rear camera: no ultra-wide/tele lens
 * switching in this mode. The rear device is never reopened in session;
 * reopening it while the front camera streams is what made HALs reject
 * front+rear concurrency. Start refusals caused by the previous mode not
 * having released its camera yet (CAMERA_IN_USE / disconnect) are retried
 * with backoff, after partial sessions are cleaned up and awaited closed.
 */
/** Shader sources for [DualCameraEngine]; see GlVideoShaders for why
 * they live outside the engine (real compile+link in GlShaderLinkTest). */
internal object DualShaders {
        // uCover zooms the sampling window so the upright camera frame
        // cover-fits the target rectangle (fullscreen or PiP) without
        // stretching; uMirror flips the front camera like a selfie preview
        // (and the recording matches the preview, mirror included).
        val vertex = """
            attribute vec4 aPos; attribute vec2 aTex;
            uniform mat4 uStm; uniform vec2 uCover; uniform float uMirror;
            varying vec2 vTex; varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vUv = aPos.xy * 0.5 + 0.5;
                vec2 t = (aTex - vec2(0.5)) * uCover + vec2(0.5);
                if (uMirror > 0.5) t.x = 1.0 - t.x;
                vTex = (uStm * vec4(t, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        // PiP pass (uPipMode=1): rounded corners via a signed-distance field
        // in aspect-corrected UV space, with a light border ring. Discarded
        // corner pixels let the main camera show through.
        val fragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform float uPipMode; uniform float uPipAspect;
            varying vec2 vTex; varying vec2 vUv;
            void main() {
                vec3 c = texture2D(uTex, vTex).rgb;
                if (uPipMode > 0.5) {
                    vec2 p = (vUv - vec2(0.5)) * vec2(uPipAspect, 1.0);
                    vec2 halfSize = vec2(uPipAspect, 1.0) * 0.5;
                    float radius = 0.09;
                    vec2 q = abs(p) - (halfSize - vec2(radius));
                    float dist = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
                    if (dist > 0.0) discard;
                    float border = smoothstep(-0.018, -0.006, dist);
                    c = mix(c, vec3(1.0), border * 0.85);
                }
                gl_FragColor = vec4(c, 1.0);
            }
        """.trimIndent()

        // Passthrough fallback: Dual stays usable (without the rounded
        // PiP mask/border) if the full program is rejected by a driver.
        val fallbackVertex = """
            attribute vec4 aPos; attribute vec2 aTex;
            uniform mat4 uStm; uniform vec2 uCover; uniform float uMirror;
            varying vec2 vTex; varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vUv = aPos.xy * 0.5 + 0.5;
                vec2 t = (aTex - vec2(0.5)) * uCover + vec2(0.5);
                if (uMirror > 0.5) t.x = 1.0 - t.x;
                vTex = (uStm * vec4(t, 0.0, 1.0)).xy;
            }
        """.trimIndent()
        val fallbackFragment = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            varying vec2 vTex; varying vec2 vUv;
            void main() {
                gl_FragColor = vec4(texture2D(uTex, vTex).rgb, 1.0);
            }
        """.trimIndent()
}

class DualCameraEngine(private val context: Context) {
    private val tag = "DualCameraEngine"
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("DualCameraEngine").apply { start() }
    private val handler = Handler(thread.looper)
    // Tap-to-focus restore (rear): regions saved before the first tap,
    // restored with AF cancel 3 s after the last tap.
    private var focusRestoreRunnable: Runnable? = null
    private var savedAfRegions: Array<MeteringRectangle>? = null
    private var savedAeRegions: Array<MeteringRectangle>? = null
    private var focusBuilder: CaptureRequest.Builder? = null
    private var focusSession: CameraCaptureSession? = null

    @Volatile var onError: ((String) -> Unit)? = null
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
    @Volatile var mainIsFront: Boolean = false
    @Volatile var pipCorner: DualPipCorner = DualPipCorner.TOP_RIGHT
    @Volatile var pipSize: DualPipSize = DualPipSize.MEDIUM
    @Volatile private var displayRotationDegrees: Int = 0

    @Volatile var recording: Boolean = false
        private set
    val isOpen: Boolean get() = rear.device != null && front.device != null
    val rearCameraId: String? get() = rear.id
    val frontCameraId: String? get() = front.id

    private inner class Slot(val isFront: Boolean) {
        var id: String? = null
        @Volatile var device: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var builder: CaptureRequest.Builder? = null
        var oesTex = 0
        var surfaceTexture: SurfaceTexture? = null
        var surface: Surface? = null
        var sensorOrientation = if (isFront) 270 else 90
        var camW = 1920
        var camH = 1080
        val stm = FloatArray(16)
        @Volatile var gotFrame = false
        var zoomRatio = 1f
        var torchOn = false
        @Volatile var closeLatch: CountDownLatch? = null
        @Volatile var lastFailure: DualTransitionLogic.OpenFailure? = null
    }

    private val rear = Slot(false)
    private val front = Slot(true)

    // EGL / GL state, only touched on [handler] thread.
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recorderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var progId = 0
    private var aPos = -1
    private var aTex = -1
    private var uStm = -1
    private var uTex = -1
    private var uCover = -1
    private var uMirror = -1
    private var uPipMode = -1
    private var uPipAspect = -1
    private var glReady = false
    private var lastRecorderPtsNs = 0L
    private var streamSize = Size(1920, 1080)

    private var recorder: MediaRecorder? = null
    @Volatile private var outputUri: Uri? = null
    @Volatile private var outputPfd: ParcelFileDescriptor? = null

    private val posBuf: FloatBuffer = floatBuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texBufs = arrayOf(
        floatBuf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)),
        floatBuf(floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f)),
        floatBuf(floatArrayOf(1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f)),
        floatBuf(floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f))
    )

    private fun floatBuf(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(a); position(0) }

    fun setDisplayRotationDegrees(degrees: Int) {
        displayRotationDegrees = ((degrees % 360) + 360) % 360
    }

    private fun <T> sync(block: () -> T): T? {
        if (android.os.Looper.myLooper() == thread.looper) {
            return try { block() } catch (e: Throwable) { Log.e(tag, "sync", e); null }
        }
        var result: T? = null
        val latch = CountDownLatch(1)
        handler.post {
            try { result = block() } catch (e: Throwable) { Log.e(tag, "sync", e) }
            finally { latch.countDown() }
        }
        latch.await(3, TimeUnit.SECONDS)
        return result
    }

    // ------------------------------------------------------------------ GL --

    private fun initGl() {
        if (glReady) return
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(display, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        eglConfig = configs[0] ?: throw IllegalStateException("No EGLConfig")
        eglContext = EGL14.eglCreateContext(
            display, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)

        val vs = DualShaders.vertex
        val fs = DualShaders.fragment
        progId = try {
            buildProgram(vs, fs)
        } catch (primary: Throwable) {
            Log.w(tag, "dual shader program failed; using passthrough fallback", primary)
            try {
                buildProgram(DualShaders.fallbackVertex, DualShaders.fallbackFragment)
            } catch (fallback: Throwable) {
                fallback.addSuppressed(primary)
                throw fallback
            }
        }
        aPos = GLES20.glGetAttribLocation(progId, "aPos")
        aTex = GLES20.glGetAttribLocation(progId, "aTex")
        uStm = GLES20.glGetUniformLocation(progId, "uStm")
        uTex = GLES20.glGetUniformLocation(progId, "uTex")
        uCover = GLES20.glGetUniformLocation(progId, "uCover")
        uMirror = GLES20.glGetUniformLocation(progId, "uMirror")
        uPipMode = GLES20.glGetUniformLocation(progId, "uPipMode")
        uPipAspect = GLES20.glGetUniformLocation(progId, "uPipAspect")

        for (slot in listOf(rear, front)) {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            slot.oesTex = t[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, slot.oesTex)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val st = SurfaceTexture(slot.oesTex)
            st.setDefaultBufferSize(streamSize.width, streamSize.height)
            st.setOnFrameAvailableListener({ onFrameAvailable(slot) }, handler)
            slot.surfaceTexture = st
            slot.surface = Surface(st)
            android.opengl.Matrix.setIdentityM(slot.stm, 0)
        }
        glReady = true
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type)
            if (sh == 0) throw IllegalStateException("Shader: glCreateShader returned 0")
            GLES20.glShaderSource(sh, src)
            GLES20.glCompileShader(sh)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(sh)
                GLES20.glDeleteShader(sh)
                throw IllegalStateException("Shader: $log")
            }
            return sh
        }
        val vertexShader = compile(GLES20.GL_VERTEX_SHADER, vs)
        val fragmentShader = try {
            compile(GLES20.GL_FRAGMENT_SHADER, fs)
        } catch (e: Throwable) {
            GLES20.glDeleteShader(vertexShader)
            throw e
        }
        val p = GLES20.glCreateProgram()
        if (p == 0) {
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw IllegalStateException("Link: glCreateProgram returned 0")
        }
        GLES20.glAttachShader(p, vertexShader)
        GLES20.glAttachShader(p, fragmentShader)
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw IllegalStateException("Link: $log")
        }
        return p
    }

    private fun createWindow(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)

    private fun destroyWindow(s: EGLSurface) {
        if (s == EGL14.EGL_NO_SURFACE || display == EGL14.EGL_NO_DISPLAY) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
        EGL14.eglDestroySurface(display, s)
    }

    private fun querySize(s: EGLSurface, what: Int): Int {
        val v = IntArray(1)
        EGL14.eglQuerySurface(display, s, what, v, 0)
        return v[0]
    }

    private fun stmIncludesRotation(slot: Slot): Boolean =
        (kotlin.math.abs(slot.stm[0]) + kotlin.math.abs(slot.stm[5])) <
            (kotlin.math.abs(slot.stm[1]) + kotlin.math.abs(slot.stm[4]))

    private fun rotationDegrees(slot: Slot): Int = cameraTextureRotationDegrees(
        slot.sensorOrientation, displayRotationDegrees, stmIncludesRotation(slot)
    )

    private fun onFrameAvailable(slot: Slot) {
        if (!glReady) return
        try {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
            slot.surfaceTexture?.updateTexImage()
            slot.surfaceTexture?.getTransformMatrix(slot.stm)
            slot.gotFrame = true
        } catch (e: Exception) {
            Log.w(tag, "updateTexImage front=${slot.isFront}", e)
            return
        }
        renderAll()
    }

    /** Same composite into preview and recorder: what you see is what is saved. */
    private fun renderAll() {
        if (!glReady || (!rear.gotFrame && !front.gotFrame)) return
        try {
            if (previewEgl != EGL14.EGL_NO_SURFACE) {
                renderTo(previewEgl, isRecorder = false)
            }
            if (recorderEgl != EGL14.EGL_NO_SURFACE) {
                renderTo(recorderEgl, isRecorder = true)
            }
        } catch (e: Exception) {
            Log.w(tag, "render", e)
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
    }

    private fun renderTo(egl: EGLSurface, isRecorder: Boolean) {
        val w = querySize(egl, EGL14.EGL_WIDTH)
        val h = querySize(egl, EGL14.EGL_HEIGHT)
        if (w <= 0 || h <= 0) return
        EGL14.eglMakeCurrent(display, egl, egl, eglContext)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val mainSlot = if (mainIsFront) front else rear
        val pipSlot = if (mainIsFront) rear else front
        drawSlot(mainSlot, w, h, pip = false)
        val rect = DualPipLayout.pipRect(w, h, pipCorner, pipSize)
        if (rect.width > 0 && rect.height > 0) {
            // DualPipLayout is top-origin; GL viewports are bottom-origin.
            GLES20.glViewport(rect.left, h - rect.top - rect.height, rect.width, rect.height)
            drawSlot(pipSlot, rect.width, rect.height, pip = true)
        }
        if (isRecorder) {
            var ptsNs = System.nanoTime()
            if (ptsNs <= lastRecorderPtsNs) ptsNs = lastRecorderPtsNs + 1_000_000L
            lastRecorderPtsNs = ptsNs
            EGLExt.eglPresentationTimeANDROID(display, egl, ptsNs)
        }
        EGL14.eglSwapBuffers(display, egl)
    }

    private fun drawSlot(slot: Slot, targetW: Int, targetH: Int, pip: Boolean) {
        if (!slot.gotFrame || slot.oesTex == 0) return
        // Upright frame aspect (portrait stream is stored landscape).
        val frameAspect = min(slot.camW, slot.camH).toFloat() /
            max(slot.camW, slot.camH).coerceAtLeast(1).toFloat()
        val targetAspect = targetW.toFloat() / targetH.coerceAtLeast(1).toFloat()
        // Cover-fit: shrink the sampled window on the axis that overflows.
        val coverX: Float
        val coverY: Float
        if (targetAspect > frameAspect) {
            coverX = 1f
            coverY = frameAspect / targetAspect
        } else {
            coverX = targetAspect / frameAspect
            coverY = 1f
        }
        GLES20.glUseProgram(progId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, slot.oesTex)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniformMatrix4fv(uStm, 1, false, slot.stm, 0)
        GLES20.glUniform2f(uCover, coverX, coverY)
        GLES20.glUniform1f(uMirror, if (slot.isFront) 1f else 0f)
        GLES20.glUniform1f(uPipMode, if (pip) 1f else 0f)
        GLES20.glUniform1f(uPipAspect, targetAspect)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, posBuf)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 8,
            texBufs[(rotationDegrees(slot) / 90) and 3])
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    // -------------------------------------------------------------- cameras --

    /** Largest 16:9 SurfaceTexture size up to 1080p this camera advertises. */
    private fun chooseStreamSize(id: String, maxW: Int, maxH: Int): Size {
        val sizes = try {
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        } catch (_: Exception) { emptyList() }
        val candidates = sizes.filter {
            it.width <= maxW && it.height <= maxH &&
                kotlin.math.abs(it.width.toFloat() / it.height - 16f / 9f) < 0.05f
        }
        return candidates.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(min(maxW, 1280), min(maxH, 720))
    }

    private suspend fun openDevice(slot: Slot, id: String): CameraDevice? =
        withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine { cont ->
                val latch = CountDownLatch(1)
                slot.closeLatch = latch
                slot.lastFailure = null
                try {
                    manager.openCamera(id, object : CameraDevice.StateCallback() {
                        override fun onOpened(device: CameraDevice) {
                            if (cont.isActive) cont.resume(device) else device.close()
                        }
                        override fun onDisconnected(device: CameraDevice) {
                            slot.lastFailure = DualTransitionLogic.OpenFailure.DISCONNECTED
                            device.close()
                            if (cont.isActive) cont.resume(null)
                            else if (slot.device === device) {
                                onError?.invoke(tr("Dual camera disconnected"))
                            }
                        }
                        override fun onError(device: CameraDevice, error: Int) {
                            slot.lastFailure = when (error) {
                                CameraDevice.StateCallback.ERROR_CAMERA_IN_USE,
                                CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE ->
                                    DualTransitionLogic.OpenFailure.IN_USE
                                // No ERROR_CAMERA_DISCONNECTED constant exists:
                                // disconnects arrive via onDisconnected above.
                                else -> DualTransitionLogic.OpenFailure.OTHER
                            }
                            device.close()
                            Log.w(tag, "openCamera $id error $error")
                            if (cont.isActive) cont.resume(null)
                            else if (slot.device === device) {
                                onError?.invoke(tr("Dual camera error"))
                            }
                        }
                        override fun onClosed(device: CameraDevice) {
                            if (slot.device === device) slot.device = null
                            latch.countDown()
                        }
                    }, handler)
                } catch (e: Exception) {
                    slot.lastFailure = DualTransitionLogic.OpenFailure.OTHER
                    Log.w(tag, "openCamera $id failed", e)
                    latch.countDown()
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    private suspend fun configureSlot(slot: Slot, size: Size): Boolean {
        val device = slot.device ?: return false
        val surface = slot.surface ?: return false
        slot.camW = size.width
        slot.camH = size.height
        sync { slot.surfaceTexture?.setDefaultBufferSize(size.width, size.height) }
        val session = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<CameraCaptureSession?> { cont ->
                try {
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(
                        listOf(surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (cont.isActive) cont.resume(session) else session.close()
                            }
                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                slot.lastFailure =
                                    DualTransitionLogic.OpenFailure.CONFIGURE_FAILED
                                if (cont.isActive) cont.resume(null)
                            }
                        }, handler
                    )
                } catch (e: Exception) {
                    Log.w(tag, "createCaptureSession front=${slot.isFront} failed", e)
                    if (cont.isActive) cont.resume(null)
                }
            }
        } ?: return false
        slot.session = session
        return try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(surface)
            applySlotOptions(slot, builder)
            slot.builder = builder
            session.setRepeatingRequest(builder.build(), null, handler)
            true
        } catch (e: Exception) {
            Log.w(tag, "repeating request front=${slot.isFront} failed", e)
            false
        }
    }

    private fun applySlotOptions(slot: Slot, builder: CaptureRequest.Builder) {
        val id = slot.id ?: return
        val chars = try { manager.getCameraCharacteristics(id) } catch (_: Exception) { null }
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        // 30 FPS cap: concurrent streams + composite + encoder.
        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val range30 = ranges?.filter { it.upper <= 30 }?.maxByOrNull { it.upper }
            ?: ranges?.minByOrNull { it.upper }
        if (range30 != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                Range(min(range30.lower, 30), min(range30.upper, 30)))
        }
        val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true) {
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        val stabModes = chars?.get(
            CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        if (stabModes?.contains(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true) {
            builder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
        }
        if (!slot.isFront) {
            builder.set(CaptureRequest.FLASH_MODE,
                if (slot.torchOn) CaptureRequest.FLASH_MODE_TORCH
                else CaptureRequest.FLASH_MODE_OFF)
            applyZoomToBuilder(slot, builder)
        }
    }

    private fun applyZoomToBuilder(slot: Slot, builder: CaptureRequest.Builder) {
        val id = slot.id ?: return
        val ratio = slot.zoomRatio.coerceAtLeast(0.1f)
        try {
            val chars = manager.getCameraCharacteristics(id)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                if (range != null) {
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO,
                        ratio.coerceIn(range.lower, range.upper))
                    return
                }
            }
            // Pre-Android 11 / no zoom-ratio key: centre crop region.
            val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return
            val f = (1f / ratio).coerceIn(0.1f, 1f)
            val w = ((active.width() * f).toInt() / 2) * 2
            val h = ((active.height() * f).toInt() / 2) * 2
            val left = active.left + (active.width() - w) / 2
            val top = active.top + (active.height() - h) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION,
                android.graphics.Rect(left, top, left + w, top + h))
        } catch (_: Exception) {}
    }

    private fun refreshSlot(slot: Slot) {
        val builder = slot.builder ?: return
        val session = slot.session ?: return
        handler.post {
            try {
                applySlotOptions(slot, builder)
                session.setRepeatingRequest(builder.build(), null, handler)
            } catch (_: Exception) {}
        }
    }

    /**
     * Opens front+rear (main 1x) concurrently and starts the composite
     * preview. Tries 1080p streams first, then 720p, in both open orders,
     * because some HALs only guarantee concurrent streaming at the lower
     * size or in one order. A CAMERA_IN_USE / disconnect refusal (the
     * previous mode's camera not yet released) is retried with backoff;
     * every failed attempt cleans up its partial sessions and awaits the
     * device close callbacks before the next try. Returns false when the
     * HAL still refuses; the caller shows the honest message.
     */
    suspend fun start(
        previewSurface: Surface,
        frontId: String,
        rearId: String
    ): Boolean {
        rear.zoomRatio = 1f
        stopCamerasAwait()
        val glOk = sync { initGl(); true } ?: false
        if (!glOk) return false
        sync {
            destroyWindow(previewEgl)
            previewEgl = if (previewSurface.isValid) createWindow(previewSurface)
                else EGL14.EGL_NO_SURFACE
            Unit
        }
        if (previewEgl == EGL14.EGL_NO_SURFACE) return false
        for (round in 0 until DualTransitionLogic.maxRounds) {
            val backoff = DualTransitionLogic.delayBeforeRound(round)
            if (backoff > 0L) kotlinx.coroutines.delay(backoff)
            var retryable = false
            for (attempt in DualTransitionLogic.attemptsPerRound) {
                if (startAttempt(
                        frontId, rearId, attempt.maxWidth, attempt.maxHeight,
                        attempt.frontFirst
                    )
                ) {
                    Log.i(tag, "dual started front=$frontId rear=$rearId stream=${streamSize.width}x${streamSize.height} round=$round")
                    return true
                }
                if (DualTransitionLogic.shouldRetry(rear.lastFailure) ||
                    DualTransitionLogic.shouldRetry(front.lastFailure)
                ) {
                    retryable = true
                }
                // Partial sessions are closed and awaited before any retry,
                // so a half-open concurrent pair cannot poison the next try.
                stopCamerasAwait()
            }
            if (!retryable) break
            Log.w(tag, "dual start refused (camera in use/disconnected), retry round ${round + 1}")
        }
        return false
    }

    private suspend fun startAttempt(
        frontId: String, rearId: String, maxW: Int, maxH: Int, frontFirst: Boolean = false
    ): Boolean {
        rear.id = rearId
        front.id = frontId
        rear.zoomRatio = 1f
        rear.sensorOrientation = sensorOrientationOf(rearId, 90)
        front.sensorOrientation = sensorOrientationOf(frontId, 270)
        rear.gotFrame = false
        front.gotFrame = false
        val rearSize = chooseStreamSize(rearId, maxW, maxH)
        val frontSize = chooseStreamSize(frontId, maxW, maxH)
        streamSize = rearSize
        if (frontFirst) {
            front.device = openDevice(front, frontId) ?: return false
            rear.device = openDevice(rear, rearId) ?: return false
            if (!configureSlot(front, frontSize)) return false
            if (!configureSlot(rear, rearSize)) return false
        } else {
            rear.device = openDevice(rear, rearId) ?: return false
            front.device = openDevice(front, frontId) ?: return false
            if (!configureSlot(rear, rearSize)) return false
            if (!configureSlot(front, frontSize)) return false
        }
        return true
    }

    private fun sensorOrientationOf(id: String, fallback: Int): Int = try {
        manager.getCameraCharacteristics(id)
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: fallback
    } catch (_: Exception) { fallback }

    fun setTorch(on: Boolean) {
        rear.torchOn = on
        refreshSlot(rear)
    }

    /** Restores pre-tap metering regions with AF cancel on the tapped slot. */
    private fun restoreFocusNow() {
        val builder = focusBuilder
        val session = focusSession
        focusRestoreRunnable = null
        focusBuilder = null
        focusSession = null
        if (builder != null && session != null) {
            try {
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
                session.capture(builder.build(), null, handler)
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, savedAfRegions)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, savedAeRegions)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                    CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                session.setRepeatingRequest(builder.build(), null, handler)
            } catch (_: Exception) {}
        }
        savedAfRegions = null
        savedAeRegions = null
    }

    /**
     * Tap-to-focus on the camera shown at that point: fullscreen camera
     * for main-area taps, PiP camera (coords remapped) for PiP taps,
     * following the main/PiP swap. Applied only where the tapped camera
     * supports AF/AE metering regions; fixed-focus front cameras return
     * false instead of pretending. Coordinates are normalized preview
     * coords. Regions restore with AF cancel 3 s after the last tap; a
     * new tap cancels the timer (restoring the other slot first if the
     * tap moved cameras).
     */
    fun focusAt(nx: Float, ny: Float): Boolean {
        val target = DualPipLayout.focusTarget(nx, ny, mainIsFront, pipCorner, pipSize)
        val slot = if (target.isFront) front else rear
        val id = slot.id ?: return false
        val builder = slot.builder ?: return false
        val session = slot.session ?: return false
        return try {
            val chars = manager.getCameraCharacteristics(id)
            if ((chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) <= 0f) {
                return false
            }
            val maxAf = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            val maxAe = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
            if (maxAf <= 0 && maxAe <= 0) return false
            val active = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return false
            val (sx, sy) = when (slot.sensorOrientation) {
                90 -> target.ny to (1f - target.nx)
                270 -> (1f - target.ny) to target.nx
                180 -> (1f - target.nx) to (1f - target.ny)
                else -> target.nx to target.ny
            }
            val half = (active.width() * 0.06f).toInt().coerceAtLeast(16)
            val rect = MeteringRectangle(
                (active.left + active.width() * sx - half).toInt()
                    .coerceIn(active.left, (active.right - 2 * half).coerceAtLeast(active.left)),
                (active.top + active.height() * sy - half).toInt()
                    .coerceIn(active.top, (active.bottom - 2 * half).coerceAtLeast(active.top)),
                half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX - 1
            )
            handler.post {
                try {
                    val pending = focusRestoreRunnable
                    if (pending != null) {
                        handler.removeCallbacks(pending)
                        if (focusBuilder !== builder) restoreFocusNow()
                    }
                    if (focusRestoreRunnable == null && focusBuilder == null) {
                        savedAfRegions = builder.get(CaptureRequest.CONTROL_AF_REGIONS)
                        savedAeRegions = builder.get(CaptureRequest.CONTROL_AE_REGIONS)
                        focusBuilder = builder
                        focusSession = session
                    }
                    if (maxAf > 0) {
                        builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
                    }
                    if (maxAe > 0) {
                        builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
                    }
                    if (maxAf > 0) {
                        builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                            CaptureRequest.CONTROL_AF_TRIGGER_START)
                    }
                    session.capture(builder.build(), null, handler)
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER,
                        CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                    session.setRepeatingRequest(builder.build(), null, handler)
                    val restore = Runnable { restoreFocusNow() }
                    focusRestoreRunnable = restore
                    handler.postDelayed(restore, 3_000L)
                } catch (_: Exception) {}
            }
            true
        } catch (_: Exception) { false }
    }

    // ------------------------------------------------------------- recording --

    /**
     * Starts recording the composite (capped at 1080p30) with the app's audio
     * settings. The recorder surface is fed by the same [renderTo] pass as
     * the preview, so swap/PiP layout in the file matches the screen.
     */
    fun startRecording(audio: Boolean, settings: CameraSettingsState?): Boolean {
        if (recording || !isOpen) return false
        val glOk = sync { initGl(); true } ?: false
        if (!glOk) return false
        return try {
            val prefix = settings?.filePrefix?.videoPrefix ?: "CAMERA"
            val name = "${prefix}_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(System.currentTimeMillis())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
            }
            outputBaseName = name
            val uri = context.contentResolver
                .insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val pfd = context.contentResolver.openFileDescriptor(uri, "w") ?: run {
                try { context.contentResolver.delete(uri, null, null) } catch (_: Exception) {}
                return false
            }
            outputUri = uri
            outputPfd = pfd
            val requestedHeight = when (settings?.lastVideoRes) {
                VideoRes.HD_720 -> 720
                else -> 1080
            }
            val (recW, recH) = DualPipLayout.cappedRecordSize(requestedHeight)
            val bitrate = settings?.videoBitrateMode?.bps?.takeIf { it > 0 }
                ?: VideoTuning.defaultBitrateBps(recH, 30)
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            if (audio) {
                r.setAudioSource(settings?.audioSource?.source
                    ?: MediaRecorder.AudioSource.CAMCORDER)
                MicDevices.deviceFor(context, settings?.micDeviceId ?: -1)
                    ?.let { r.setPreferredDevice(it) }
            }
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(pfd.fileDescriptor)
            r.setVideoEncodingBitRate(bitrate)
            r.setVideoFrameRate(30)
            r.setVideoSize(recW, recH)
            r.setVideoEncoder(settings?.videoCodec?.encoder
                ?: MediaRecorder.VideoEncoder.H264)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(settings?.audioBitrate ?: 192_000)
                r.setAudioSamplingRate(settings?.audioSampleRate ?: 48_000)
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
            r.start()
            sync {
                destroyWindow(recorderEgl)
                recorderEgl = createWindow(r.surface)
                lastRecorderPtsNs = 0L
                Unit
            }
            recording = true
            startStorageCheck()
            true
        } catch (e: Exception) {
            Log.e(tag, "startRecording failed", e)
            abortRecording()
            false
        }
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
        sync { destroyWindow(recorderEgl); recorderEgl = EGL14.EGL_NO_SURFACE; Unit }
        try { recorder?.reset() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        deleteNextSegment()
        try { outputPfd?.close() } catch (_: Exception) {}
        outputPfd = null
        outputUri?.let {
            try { context.contentResolver.delete(it, null, null) } catch (_: Exception) {}
        }
        outputUri = null
    }

    fun stopRecording(): Uri? {
        if (!recording && recorder == null) return null
        val r = recorder
        var stopFailed = false
        recording = false
        stopStorageCheck()
        sync { destroyWindow(recorderEgl); recorderEgl = EGL14.EGL_NO_SURFACE; Unit }
        try { r?.stop() } catch (e: Exception) {
            Log.w(tag, "MediaRecorder.stop", e)
            stopFailed = true
        }
        try { r?.reset() } catch (_: Exception) {}
        try { r?.release() } catch (_: Exception) {}
        recorder = null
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

    // -------------------------------------------------------------- teardown --

    private fun closeSlot(slot: Slot) {
        try { slot.session?.stopRepeating() } catch (_: Exception) {}
        try { slot.session?.close() } catch (_: Exception) {}
        slot.session = null
        try { slot.device?.close() } catch (_: Exception) {}
        slot.device = null
        slot.builder = null
    }

    /** Closes a slot and awaits its CameraDevice onClosed callback. */
    private suspend fun closeSlotAwait(slot: Slot) {
        val latch = slot.closeLatch
        val hadDevice = slot.device != null
        closeSlot(slot)
        if (hadDevice && latch != null) {
            withTimeoutOrNull(1_800L) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    latch.await(1_800L, TimeUnit.MILLISECONDS)
                }
            }
        }
        slot.closeLatch = null
    }

    private fun stopCameras() {
        if (recording || recorder != null) stopRecording()
        closeSlot(rear)
        closeSlot(front)
        rear.gotFrame = false
        front.gotFrame = false
    }

    /** Like [stopCameras], but both devices are awaited fully closed. */
    private suspend fun stopCamerasAwait() {
        if (recording || recorder != null) stopRecording()
        closeSlotAwait(rear)
        closeSlotAwait(front)
        rear.gotFrame = false
        front.gotFrame = false
    }

    /** Stops cameras and recording; the engine can be started again. */
    fun stop() {
        focusRestoreRunnable?.let { handler.removeCallbacks(it) }
        focusRestoreRunnable = null
        focusBuilder = null
        focusSession = null
        savedAfRegions = null
        savedAeRegions = null
        stopCameras()
        sync {
            destroyWindow(previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
            Unit
        }
    }

    /**
     * Stops and awaits both concurrent devices closed. Mode transitions
     * use this (serialized under the caller's bind mutex) so the next
     * engine never opens a sensor the HAL still considers in use.
     */
    suspend fun stopAndAwait() {
        stopCamerasAwait()
        sync {
            destroyWindow(previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
            Unit
        }
    }

    fun destroy() {
        stop()
        sync {
            for (slot in listOf(rear, front)) {
                try { slot.surfaceTexture?.release() } catch (_: Exception) {}
                try { slot.surface?.release() } catch (_: Exception) {}
                slot.surfaceTexture = null
                slot.surface = null
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            glReady = false
            Unit
        }
        thread.quitSafely()
    }
}

package it.frafol.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Pipeline OpenGL fra Camera2 e (anteprima + MediaRecorder).
 *
 * Novita v25:
 * - Interpolazione zoom sub-frame a 120 Hz (8 ms) in Mode.NORMAL: compensa la latenza
 *   di 1-2 frame dell'HAL Camera2 applicando lo scarto residuo direttamente nello shader GL.
 * - Nitidezza adattiva (unsharp mask) durante lo zoom digitale.
 * - Tracking continuo di matchScale() attraverso GAP e REVEAL per cambi lente senza scatti.
 */
class GlVideoPipeline {
    private enum class Mode { NORMAL, GAP, REVEAL }

    private class Prog(val id: Int) {
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val aTex = GLES20.glGetAttribLocation(id, "aTex")
        val uStm = GLES20.glGetUniformLocation(id, "uStm")
        val uScale = GLES20.glGetUniformLocation(id, "uScale")
        val uAlpha = GLES20.glGetUniformLocation(id, "uAlpha")
        val uTex = GLES20.glGetUniformLocation(id, "uTex")
        val uBlur = GLES20.glGetUniformLocation(id, "uBlur")
        val uGain = GLES20.glGetUniformLocation(id, "uGain")
        val uSharpen = GLES20.glGetUniformLocation(id, "uSharpen")
        val uTexelStep = GLES20.glGetUniformLocation(id, "uTexelStep")
    }

    private val tag = "GlVideoPipeline"
    private val thread = HandlerThread("GlVideoPipeline").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recorderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 0
    private var previewH = 0
    private var recorderW = 0
    private var recorderH = 0

    private var oesTex = 0
    private var st: SurfaceTexture? = null
    private var camSurface: Surface? = null
    private var camW = 1920
    private var camH = 1080
    private var oesProg: Prog? = null
    private var texProg: Prog? = null
    private var fbo = 0
    private var holdTex = 0
    private var holdW = 0
    private var holdH = 0
    private val stm = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private var sensorOrientation = 90
    private var holdOrientation = 90
    private var recorderHint = 90

    @Volatile private var mode = Mode.NORMAL
    private var ratioNew = 1f
    @Volatile private var trackMag = 1f
    @Volatile private var camMag = 1f
    @Volatile private var smoothRenderMag = 1f
    private var lastSubFrameTickNs = 0L
    @Volatile private var zoomSubFrameRunning = false

    private var holdMag = 1f
    private val gain = floatArrayOf(1f, 1f, 1f)
    private val ones = floatArrayOf(1f, 1f, 1f)
    private var gainOn = false
    private var statPass = false
    private var statTex = 0
    private var statFbo = 0
    private val statBuf: ByteBuffer = ByteBuffer.allocateDirect(STAT * STAT * 4).order(ByteOrder.nativeOrder())
    private var curBlur = 0f

    val isTransitioning: Boolean get() = mode != Mode.NORMAL
    val holdCovered: Boolean get() = mode == Mode.NORMAL || (mode == Mode.REVEAL && curAlpha >= 0.98f)

    private var gapStartNs = 0L
    private var revealStartNs = 0L
    private var holdEnd = 1f
    private var sNew0 = 1f
    private var newFrames = 0
    private var curHold = 1f
    private var curSNew = 1f
    @Volatile private var curAlpha = 1f
    private var gotFirstFrame = false
    private var lastPtsNs = 0L
    private var lastRecPtsNs = 0L
    @Volatile var awaitingStream = false
        private set
    @Volatile private var started = false

    private val posBuf: FloatBuffer = floatBuf(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val texBufs = arrayOf(
        floatBuf(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)),
        floatBuf(floatArrayOf(1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f)),
        floatBuf(floatArrayOf(1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f)),
        floatBuf(floatArrayOf(0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f))
    )

    private val ticker = object : Runnable {
        override fun run() {
            if (mode == Mode.NORMAL || !started) return
            renderFrameAll()
            handler.postDelayed(this, 8) // 120 Hz durante switch sensore
        }
    }

    /** Ticker ad alta frequenza (120 Hz) attivo solo durante zoom rapido in Mode.NORMAL. */
    private val zoomSubFrameTicker = object : Runnable {
        override fun run() {
            if (!started || mode != Mode.NORMAL || !TransitionTuning.subFrameZoomInterp) {
                zoomSubFrameRunning = false
                return
            }
            val diff = abs(trackMag - smoothRenderMag)
            val residualDiff = abs((smoothRenderMag / camMag.coerceAtLeast(0.05f)) - 1f)
            if (diff > 0.0012f || residualDiff > 0.0015f) {
                renderFrameAll(previewOnly = true)
                handler.postDelayed(this, 8)
            } else {
                smoothRenderMag = trackMag
                zoomSubFrameRunning = false
            }
        }
    }

    private fun <T> sync(block: () -> T): T? {
        if (Looper.myLooper() == thread.looper) return try { block() } catch (e: Throwable) { Log.e(tag, "sync", e); null }
        var result: T? = null
        val latch = CountDownLatch(1)
        handler.post {
            try { result = block() } catch (e: Throwable) { Log.e(tag, "sync", e) } finally { latch.countDown() }
        }
        latch.await(3, TimeUnit.SECONDS)
        return result
    }

    private fun floatBuf(a: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(a); position(0) }

    fun ensureStarted(): Boolean {
        if (started) return true
        return sync { initGl(); started = true; true } ?: false
    }

    fun cameraSurface(width: Int, height: Int): Surface? = sync {
        camW = width
        camH = height
        st?.setDefaultBufferSize(width, height)
        camSurface
    }

    fun setDisplayMag(m: Float) {
        val safe = m.coerceAtLeast(0.05f)
        trackMag = safe
        if (!TransitionTuning.subFrameZoomInterp) {
            smoothRenderMag = safe
            return
        }
        if (started && mode == Mode.NORMAL && !zoomSubFrameRunning && abs(safe - smoothRenderMag) > 0.002f) {
            zoomSubFrameRunning = true
            lastSubFrameTickNs = SystemClock.elapsedRealtimeNanos()
            handler.post(zoomSubFrameTicker)
        }
    }

    fun setCameraMag(m: Float) {
        camMag = m.coerceAtLeast(0.05f)
        if (!TransitionTuning.subFrameZoomInterp) {
            smoothRenderMag = camMag
        }
    }

    fun setSensorOrientation(degrees: Int) { sync { sensorOrientation = degrees; Unit } }

    fun setPreview(surface: Surface?) {
        sync {
            destroyWindow(previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
            if (surface != null && surface.isValid) {
                previewEgl = createWindow(surface)
                previewW = querySize(previewEgl, EGL14.EGL_WIDTH)
                previewH = querySize(previewEgl, EGL14.EGL_HEIGHT)
            }
            Unit
        }
    }

    fun setRecorder(surface: Surface?, orientationHint: Int) {
        sync {
            destroyWindow(recorderEgl)
            recorderEgl = EGL14.EGL_NO_SURFACE
            if (surface != null && surface.isValid) {
                recorderHint = orientationHint
                lastRecPtsNs = 0L
                recorderEgl = createWindow(surface)
                recorderW = querySize(recorderEgl, EGL14.EGL_WIDTH)
                recorderH = querySize(recorderEgl, EGL14.EGL_HEIGHT)
            }
            Unit
        }
    }

    fun beginSwitch(magOld: Float, magNew: Float) {
        sync {
            if (!started || st == null || !gotFirstFrame) return@sync Unit
            zoomSubFrameRunning = false
            handler.removeCallbacks(zoomSubFrameTicker)
            if (mode == Mode.NORMAL) captureHold()
            holdOrientation = if (mode == Mode.NORMAL) sensorOrientation else holdOrientation
            val old = magOld.coerceAtLeast(0.05f)
            val new = magNew.coerceAtLeast(0.05f)
            holdMag = old
            smoothRenderMag = new
            curAlpha = 0f
            ratioNew = (new / old).coerceIn(1f / MAX_TRANSITION_SCALE, MAX_TRANSITION_SCALE)
            holdEnd = ratioNew.coerceAtLeast(1f)
            sNew0 = (old / new).coerceIn(1f, MAX_TRANSITION_SCALE)
            mode = Mode.GAP
            gapStartNs = SystemClock.elapsedRealtimeNanos()
            newFrames = 0
            curHold = 1f
            curBlur = 0f
            awaitingStream = true
            handler.removeCallbacks(ticker)
            handler.post(ticker)
            Unit
        }
    }

    fun markNewStream() {
        if (!awaitingStream) return
        awaitingStream = false
    }

    fun abortSwitch() {
        handler.post { mode = Mode.NORMAL; awaitingStream = false }
    }

    fun release() {
        sync { teardown(); Unit }
        thread.quitSafely()
    }

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(display, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        config = configs[0] ?: throw IllegalStateException("Nessuna EGLConfig")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)

        val vs = """
            attribute vec4 aPos; attribute vec2 aTex; uniform mat4 uStm; uniform float uScale;
            varying vec2 vTex; varying vec2 vCenter;
            void main() {
                gl_Position = aPos;
                vec2 t = (aTex - vec2(0.5)) / uScale + vec2(0.5);
                vTex = (uStm * vec4(t, 0.0, 1.0)).xy;
                vCenter = (uStm * vec4(0.5, 0.5, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        // Shader con zoom blur radiale (durante switch) + nitidezza adattiva (durante zoom digitale)
        val blurBody = """
            void main() {
                if (uBlur >= 0.002) {
                    vec2 d = vTex - vCenter;
                    vec3 acc = vec3(0.0);
                    for (int i = 0; i < 8; i++) {
                        float k = 1.0 - uBlur * float(i) / 7.0;
                        acc += texture2D(uTex, vCenter + d * k).rgb;
                    }
                    gl_FragColor = vec4(acc / 8.0 * uGain, uAlpha);
                    return;
                }
                vec3 c = texture2D(uTex, vTex).rgb;
                if (uSharpen > 0.01) {
                    vec3 n = texture2D(uTex, vTex + vec2(0.0, uTexelStep.y)).rgb;
                    vec3 s = texture2D(uTex, vTex - vec2(0.0, uTexelStep.y)).rgb;
                    vec3 e = texture2D(uTex, vTex + vec2(uTexelStep.x, 0.0)).rgb;
                    vec3 w = texture2D(uTex, vTex - vec2(uTexelStep.x, 0.0)).rgb;
                    vec3 detail = c * 4.0 - (n + s + e + w);
                    c = clamp(c + detail * (uSharpen * 0.22), 0.0, 1.0);
                }
                gl_FragColor = vec4(c * uGain, uAlpha);
            }
        """.trimIndent()
        val fsOes = "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; uniform samplerExternalOES uTex; uniform float uAlpha; uniform float uBlur; uniform vec3 uGain; uniform float uSharpen; uniform vec2 uTexelStep; " +
            "varying vec2 vTex; varying vec2 vCenter;\n" + blurBody
        val fs2d = "precision mediump float; uniform sampler2D uTex; uniform float uAlpha; uniform float uBlur; uniform vec3 uGain; uniform float uSharpen; uniform vec2 uTexelStep; " +
            "varying vec2 vTex; varying vec2 vCenter;\n" + blurBody
        oesProg = Prog(buildProgram(vs, fsOes))
        texProg = Prog(buildProgram(vs, fs2d))

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val s = SurfaceTexture(oesTex)
        s.setDefaultBufferSize(camW, camH)
        s.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        st = s
        camSurface = Surface(s)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type)
            GLES20.glShaderSource(sh, src)
            GLES20.glCompileShader(sh)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw IllegalStateException("Shader: " + GLES20.glGetShaderInfoLog(sh))
            return sh
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw IllegalStateException("Link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun createWindow(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)

    private fun destroyWindow(s: EGLSurface) {
        if (s == EGL14.EGL_NO_SURFACE) return
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        EGL14.eglDestroySurface(display, s)
    }

    private fun querySize(s: EGLSurface, what: Int): Int {
        val v = IntArray(1)
        EGL14.eglQuerySurface(display, s, what, v, 0)
        return v[0]
    }

    private fun teardown() {
        started = false
        zoomSubFrameRunning = false
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(zoomSubFrameTicker)
        try { destroyWindow(previewEgl) } catch (_: Exception) {}
        try { destroyWindow(recorderEgl) } catch (_: Exception) {}
        previewEgl = EGL14.EGL_NO_SURFACE
        recorderEgl = EGL14.EGL_NO_SURFACE
        try { st?.release() } catch (_: Exception) {}
        try { camSurface?.release() } catch (_: Exception) {}
        st = null
        camSurface = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
    }

    private fun onFrameAvailable() {
        val s = st ?: return
        if (!started) return
        try {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            s.updateTexImage()
            s.getTransformMatrix(stm)
        } catch (e: Exception) {
            Log.w(tag, "updateTexImage", e)
            return
        }
        gotFirstFrame = true
        when (mode) {
            Mode.NORMAL -> renderFrameAll(previewOnly = false)
            Mode.GAP -> {
                val streamOk = !awaitingStream || (SystemClock.elapsedRealtimeNanos() - gapStartNs) > 700_000_000L
                if (streamOk) {
                    newFrames++
                    if (newFrames >= TransitionTuning.settleFrames) {
                        revealStartNs = SystemClock.elapsedRealtimeNanos()
                        computeGain(revealStartNs)
                        mode = Mode.REVEAL
                    }
                }
            }
            Mode.REVEAL -> Unit
        }
    }

    private fun stmIncludesRotation(): Boolean =
        (abs(stm[0]) + abs(stm[5])) < (abs(stm[1]) + abs(stm[4]))

    private fun liveRotation(): Int = if (stmIncludesRotation()) 0 else sensorOrientation

    private fun ease(p: Double): Float = (1.0 - (1.0 - p).pow(3.0)).toFloat()

    private fun smooth(x: Double): Float { val c = x.coerceIn(0.0, 1.0); return (c * c * (3.0 - 2.0 * c)).toFloat() }

    private fun holdScaleAt(nowNs: Long): Float {
        val tg = ((nowNs - gapStartNs) / 1e6 / TransitionTuning.gapZoomMs).coerceIn(0.0, 1.0)
        val floor = 1f + (holdEnd - 1f) * ease(tg)
        val track = (trackMag / holdMag.coerceAtLeast(0.05f)).coerceIn(1f, MAX_TRANSITION_SCALE)
        return max(floor, track)
    }

    private fun matchScale(): Float =
        ((holdMag * curHold) / camMag.coerceAtLeast(0.05f)).coerceIn(1f, MAX_TRANSITION_SCALE)

    private fun ensureStat() {
        if (statFbo != 0) return
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        statTex = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, statTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, STAT, STAT, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        statFbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, statFbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, statTex, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun meanOf(hold: Boolean, scale: Float, out: FloatArray): Boolean {
        ensureStat()
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, statFbo)
        GLES20.glViewport(0, 0, STAT, STAT)
        statPass = true
        if (hold) drawHold(0, scale, 1f) else drawOes(liveRotation(), scale, 1f)
        statPass = false
        statBuf.clear()
        GLES20.glReadPixels(0, 0, STAT, STAT, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, statBuf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        var r = 0L; var g = 0L; var b = 0L
        val n = STAT * STAT
        for (i in 0 until n) {
            r += statBuf.get(i * 4).toInt() and 0xFF
            g += statBuf.get(i * 4 + 1).toInt() and 0xFF
            b += statBuf.get(i * 4 + 2).toInt() and 0xFF
        }
        out[0] = r / (n * 255f); out[1] = g / (n * 255f); out[2] = b / (n * 255f)
        return true
    }

    private val mHold = FloatArray(3)
    private val mNew = FloatArray(3)
    private val gain0 = floatArrayOf(1f, 1f, 1f)

    private fun computeGain(nowNs: Long) {
        gain0[0] = 1f; gain0[1] = 1f; gain0[2] = 1f
        val strength = TransitionTuning.colorMatch
        if (strength <= 0.001f || holdTex == 0) return
        try {
            val hs = holdScaleAt(nowNs)
            curHold = hs
            val match = matchScale()
            if (!meanOf(true, hs, mHold) || !meanOf(false, match, mNew)) return
            for (c in 0..2) {
                if (mHold[c] < 0.03f || mNew[c] < 0.03f) continue
                val g = (mHold[c] / mNew[c]).coerceIn(0.6f, 1.6f)
                gain0[c] = 1f + (g - 1f) * strength
            }
        } catch (e: Throwable) {
            Log.w(tag, "computeGain", e)
        }
        for (c in 0..2) gain[c] = gain0[c]
    }

    private fun updateAnimation(nowNs: Long) {
        if (mode == Mode.NORMAL) {
            curBlur = 0f
            if (TransitionTuning.subFrameZoomInterp) {
                val dtSec = if (lastSubFrameTickNs == 0L) 0.008f
                else ((nowNs - lastSubFrameTickNs) / 1e9f).coerceIn(0.001f, 0.032f)
                // Costante di tempo 12ms: insegue il target a 120Hz eliminando i micro-scatti dell'HAL
                val alpha = 1f - exp(-dtSec / 0.012f)
                smoothRenderMag += (trackMag - smoothRenderMag) * alpha
            } else {
                smoothRenderMag = camMag
            }
            lastSubFrameTickNs = nowNs
            return
        }
        lastSubFrameTickNs = nowNs
        curHold = holdScaleAt(nowNs)
        when (mode) {
            Mode.GAP -> {
                curBlur = TransitionTuning.blurMax * smooth((nowNs - gapStartNs) / 1e6 / TransitionTuning.blurInMs.coerceAtLeast(1f))
            }
            Mode.REVEAL -> {
                val p = ((nowNs - revealStartNs) / 1e6 / TransitionTuning.revealMs).coerceIn(0.0, 1.0)
                val match = matchScale()
                curSNew = 1f + (match - 1f) * (1f - ease(p))
                val e = ease(p)
                for (c in 0..2) gain[c] = gain0[c] + (1f - gain0[c]) * e
                val a = (p / 0.45).coerceIn(0.0, 1.0)
                curAlpha = (a * a * (3.0 - 2.0 * a)).toFloat()
                curBlur = TransitionTuning.blurMax * (1f - smooth((p - 0.25) / 0.75))
                if (p >= 1.0) {
                    mode = Mode.NORMAL
                    curBlur = 0f
                    smoothRenderMag = trackMag
                }
            }
            Mode.NORMAL -> Unit
        }
    }

    private fun renderFrameAll(previewOnly: Boolean = false) {
        if (!started || !gotFirstFrame) return
        val now = SystemClock.elapsedRealtimeNanos()
        updateAnimation(now)
        val pts = if (now <= lastPtsNs) lastPtsNs + 1_000_000L else now
        lastPtsNs = pts
        try {
            if (previewEgl != EGL14.EGL_NO_SURFACE) renderTo(previewEgl, previewW, previewH, true, pts)
            if (!previewOnly && recorderEgl != EGL14.EGL_NO_SURFACE) {
                var recPts = System.nanoTime()
                if (recPts <= lastRecPtsNs) recPts = lastRecPtsNs + 1_000_000L
                lastRecPtsNs = recPts
                renderTo(recorderEgl, recorderW, recorderH, false, recPts)
            }
        } catch (e: Exception) {
            Log.w(tag, "render", e)
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
    }

    private fun renderTo(egl: EGLSurface, wHint: Int, hHint: Int, isPreview: Boolean, ptsNs: Long) {
        val w = querySize(egl, EGL14.EGL_WIDTH).takeIf { it > 0 } ?: wHint
        val h = querySize(egl, EGL14.EGL_HEIGHT).takeIf { it > 0 } ?: hHint
        if (w <= 0 || h <= 0) return
        EGL14.eglMakeCurrent(display, egl, egl, context)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val rot = liveRotation()
        when (mode) {
            Mode.NORMAL -> {
                val residualScale = if (TransitionTuning.subFrameZoomInterp && isPreview) {
                    (smoothRenderMag / camMag.coerceAtLeast(0.05f)).coerceIn(0.82f, 1.28f)
                } else 1f
                drawOes(rot, residualScale, 1f)
            }
            Mode.GAP -> drawHold(0, curHold, 1f)
            Mode.REVEAL -> {
                drawHold(0, curHold, 1f)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                gainOn = true
                drawOes(rot, curSNew, curAlpha)
                gainOn = false
                GLES20.glDisable(GLES20.GL_BLEND)
            }
        }
        if (!isPreview) EGLExt.eglPresentationTimeANDROID(display, egl, ptsNs)
        EGL14.eglSwapBuffers(display, egl)
    }

    private fun draw(p: Prog, target: Int, tex: Int, matrix: FloatArray, rotDeg: Int, scale: Float, alpha: Float) {
        val blur = if (mode == Mode.NORMAL || statPass) 0f else curBlur
        val g = if (gainOn && !statPass) gain else ones
        val effectiveZoom = max(scale, camMag)
        val sharpen = if (!statPass && blur < 0.002f && effectiveZoom > 1.04f) {
            TransitionTuning.glSharpen * ((effectiveZoom - 1.04f) / 1.5f).coerceIn(0f, 1f)
        } else 0f

        GLES20.glUseProgram(p.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(p.uTex, 0)
        GLES20.glUniformMatrix4fv(p.uStm, 1, false, matrix, 0)
        GLES20.glUniform1f(p.uScale, scale.coerceAtLeast(0.01f))
        GLES20.glUniform1f(p.uAlpha, alpha)
        GLES20.glUniform1f(p.uBlur, blur)
        GLES20.glUniform3f(p.uGain, g[0], g[1], g[2])
        if (p.uSharpen >= 0) GLES20.glUniform1f(p.uSharpen, sharpen)
        if (p.uTexelStep >= 0) GLES20.glUniform2f(p.uTexelStep, 1f / camW.coerceAtLeast(1), 1f / camH.coerceAtLeast(1))
        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 8, posBuf)
        GLES20.glEnableVertexAttribArray(p.aTex)
        GLES20.glVertexAttribPointer(p.aTex, 2, GLES20.GL_FLOAT, false, 8, texBufs[(rotDeg / 90) and 3])
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(p.aPos)
        GLES20.glDisableVertexAttribArray(p.aTex)
    }

    private fun drawOes(rot: Int, scale: Float, alpha: Float) {
        val p = oesProg ?: return
        draw(p, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, stm, rot, scale, alpha)
    }

    private fun drawHold(rot: Int, scale: Float, alpha: Float) {
        val p = texProg ?: return
        if (holdTex == 0) return
        draw(p, GLES20.GL_TEXTURE_2D, holdTex, identity, rot, scale, alpha)
    }

    private fun captureHold() {
        val w = min(camW, camH)
        val h = max(camW, camH)
        if (holdTex == 0 || holdW != w || holdH != h) {
            val t = IntArray(1)
            if (holdTex != 0) { t[0] = holdTex; GLES20.glDeleteTextures(1, t, 0) }
            GLES20.glGenTextures(1, t, 0)
            holdTex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, holdTex)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            holdW = w
            holdH = h
            if (fbo == 0) {
                val f = IntArray(1)
                GLES20.glGenFramebuffers(1, f, 0)
                fbo = f[0]
            }
        }
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, holdTex, 0)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        drawOes(liveRotation(), 1f, 1f)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    companion object {
        private const val MAX_TRANSITION_SCALE = 4f
        private const val STAT = 24
    }
}

package it.frafol.camera

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Compiles and links every GL program the app builds, in a real GLES
 * context on the device. A syntax-only check cannot see link errors:
 * the 8-bit GlVideoPipeline program once failed to link on strict
 * drivers because uUvRotCos/uUvRotSin were highp in the vertex shader
 * (default) and mediump in the fragment shader, and GLSL ES requires a
 * uniform shared between the two to have the same precision in both.
 * That broke Video/Flat/Cinematic/Horizon preview and recording while
 * the 10-bit (highp fragment) LOG pipeline linked fine.
 *
 * Run with: ./gradlew connectedDebugAndroidTest
 * (class filter: -Pandroid.testInstrumentationRunnerArguments.class=
 * it.frafol.camera.GlShaderLinkTest)
 */
class GlShaderLinkTest {

    private fun withEglContext(clientVersion: Int, block: () -> Unit) {
        val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue("no EGL display", display != EGL14.EGL_NO_DISPLAY)
        val version = IntArray(2)
        assertTrue("eglInitialize failed", EGL14.eglInitialize(display, version, 0, version, 1))
        var context: EGLContext = EGL14.EGL_NO_CONTEXT
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        try {
            val renderable = if (clientVersion >= 3) 0x40 /* EGL_OPENGL_ES3_BIT */
                else EGL14.EGL_OPENGL_ES2_BIT
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, renderable,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            assertTrue(
                "no EGL config for GLES$clientVersion",
                EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0
            )
            context = EGL14.eglCreateContext(
                display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, clientVersion, EGL14.EGL_NONE), 0
            )
            assertTrue("no EGL context", context != EGL14.EGL_NO_CONTEXT)
            surface = EGL14.eglCreatePbufferSurface(
                display, configs[0],
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            assertTrue("no pbuffer surface", surface != EGL14.EGL_NO_SURFACE)
            assertTrue(
                "eglMakeCurrent failed",
                EGL14.eglMakeCurrent(display, surface, surface, context)
            )
            block()
        } finally {
            EGL14.eglMakeCurrent(
                display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
            )
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
    }

    private fun compileAndLink(name: String, vertex: String, fragment: String) {
        fun compile(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            assertTrue("$name glCreateShader returned 0", shader != 0)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                fail("$name shader compile failed: $log")
            }
            return shader
        }
        val vertexShader = compile(GLES20.GL_VERTEX_SHADER, vertex)
        val fragmentShader = try {
            compile(GLES20.GL_FRAGMENT_SHADER, fragment)
        } catch (e: Throwable) {
            GLES20.glDeleteShader(vertexShader)
            throw e
        }
        val program = GLES20.glCreateProgram()
        assertTrue("$name glCreateProgram returned 0", program != 0)
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            fail("$name program link failed: $log")
        }
        GLES20.glDeleteProgram(program)
    }

    @Test
    fun eightBitProgramsLink() {
        withEglContext(2) {
            compileAndLink("gl-8bit-oes", GlVideoShaders.vertex, GlVideoShaders.fragmentOes(false))
            compileAndLink("gl-8bit-2d", GlVideoShaders.vertex, GlVideoShaders.fragment2d(false))
            compileAndLink(
                "gl-fallback-oes",
                GlVideoShaders.fallbackVertex,
                GlVideoShaders.fallbackFragmentOes
            )
            compileAndLink(
                "gl-fallback-2d",
                GlVideoShaders.fallbackVertex,
                GlVideoShaders.fallbackFragment2d
            )
            compileAndLink("gl-denoise", GlVideoShaders.denoiseVertex, GlVideoShaders.denoiseFragment)
            compileAndLink("dual", DualShaders.vertex, DualShaders.fragment)
            compileAndLink(
                "dual-fallback",
                DualShaders.fallbackVertex,
                DualShaders.fallbackFragment
            )
            compileAndLink(
                "cinematic-downsample",
                GlVideoShaders.cinematicVertex,
                GlVideoShaders.cinematicDownsampleFragment
            )
            compileAndLink(
                "cinematic-disk-bokeh",
                GlVideoShaders.cinematicVertex,
                GlVideoShaders.cinematicDiskBokehFragment
            )
            compileAndLink(
                "cinematic-compose",
                GlVideoShaders.cinematicVertex,
                GlVideoShaders.cinematicComposeFragment
            )
            compileAndLink(
                "cinematic-offline-oes",
                CinematicOfflineShaders.oesVertex,
                CinematicOfflineShaders.oesFragment
            )
            compileAndLink(
                "cinematic-offline-copy",
                GlVideoShaders.cinematicVertex,
                CinematicOfflineShaders.copyFragment
            )
        }
    }

    @Test
    fun tenBitProgramsLink() {
        // LOG10 pipeline runs on a GLES3 context with a highp fragment.
        withEglContext(3) {
            compileAndLink("gl-10bit-oes", GlVideoShaders.vertex, GlVideoShaders.fragmentOes(true))
            compileAndLink("gl-10bit-2d", GlVideoShaders.vertex, GlVideoShaders.fragment2d(true))
        }
    }
}

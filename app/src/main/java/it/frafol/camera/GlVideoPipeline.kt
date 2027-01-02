package it.frafol.camera

import android.graphics.Matrix as AndroidMatrix
import android.hardware.DataSpace
import android.opengl.GLES30
import android.os.Build
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.media.Image
import android.media.ImageReader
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
import it.frafol.camera.AppLog as Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.EglBase
import org.webrtc.EglBase14
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoFrame
import org.webrtc.YuvConverter

internal fun streamBufferDimensions(width: Int, height: Int, rotationDegrees: Int): Pair<Int, Int> {
    require(width > 0 && height > 0) { "Frame dimensions must be positive" }
    return if (((rotationDegrees % 360) + 360) % 180 == 90) height to width else width to height
}

internal fun cameraTextureRotationDegrees(
    sensorOrientationDegrees: Int,
    displayRotationDegrees: Int,
    surfaceTextureIncludesSensorRotation: Boolean
): Int {
    val displayRotation = ((displayRotationDegrees % 360) + 360) % 360
    return if (surfaceTextureIncludesSensorRotation) {
        (360 - displayRotation) % 360
    } else {
        ((sensorOrientationDegrees - displayRotation + 360) % 360)
    }
}

/**
 * Shader sources for [GlVideoPipeline], kept in one place so the
 * instrumented GlShaderLinkTest can compile and link every program in a
 * real GLES context. A syntax-only check cannot see link errors such as
 * precision mismatches on uniforms shared between vertex and fragment.
 */
internal object GlVideoShaders {
        // Horizon Lock rotates the sampling coordinates counter-clockwise by
        // the (clockwise) phone roll, in aspect-corrected space so the frame
        // is not sheared, after the zoom scale; uHorizonCrop is the extra
        // zoom-in that keeps the rotated frame covering the output. With
        // cos=1/sin=0/crop=1 this is exactly the old transform.
        val vertex = """
            attribute vec4 aPos; attribute vec2 aTex; uniform mat4 uStm; uniform float uScale;
            uniform float uHorizonCos; uniform float uHorizonSin;
            uniform float uHorizonAspect; uniform float uHorizonCrop;
            uniform vec2 uHyperShift; uniform float uHyperCos;
            uniform float uHyperSin; uniform float uHyperCrop;
            uniform float uHyperAspect;
            uniform mediump float uUvRotCos; uniform mediump float uUvRotSin;
            varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vec2 d = aTex - vec2(0.5);
                d.x *= uHorizonAspect;
                vec2 r = vec2(uHorizonCos * d.x - uHorizonSin * d.y,
                              uHorizonSin * d.x + uHorizonCos * d.y);
                r.x /= uHorizonAspect;
                // Hyperlapse roll in aspect-corrected (square) space, like
                // Horizon Lock: rotating raw UV shears the frame.
                vec2 hd = vec2(r.x * uHyperAspect, r.y);
                vec2 hr = vec2(uHyperCos * hd.x - uHyperSin * hd.y,
                               uHyperSin * hd.x + uHyperCos * hd.y);
                hr.x /= uHyperAspect;
                vec2 t = hr / (uScale * uHorizonCrop * uHyperCrop) + vec2(0.5) + uHyperShift;
                // aTex rotates with the quad, but mask/blur textures are
                // upright. Rotate t back into upright frame space; using t
                // directly misaligned both whenever rotDeg was not zero.
                vec2 td = t - vec2(0.5);
                vUv = vec2(uUvRotCos * td.x - uUvRotSin * td.y,
                           uUvRotSin * td.x + uUvRotCos * td.y) + vec2(0.5);
                vTex = (uStm * vec4(t, 0.0, 1.0)).xy;
                vCenter = (uStm * vec4(0.5, 0.5, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        // Shader with radial zoom blur, adaptive sharpening and optional stream-only grading.
        private val blurBody = """
            float hlgInverse(float ePrime) {
                float e = clamp(ePrime, 0.0, 1.0);
                if (e <= 0.5) return e * e / 3.0;
                return (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0;
            }
            float cameraLogEncode(float x) {
                return 0.08 + 0.84 * log(1.0 + 24.0 * max(x, 0.0)) / log(25.0);
            }
            // HLG diffuse white (signal 0.75) linearizes to about 0.265.
            // Normalize exposure on that reference, then roll highlights
            // off smoothly: diffuse white lands near 0.91 display, 18%
            // grey near 0.49, and peak HLG approaches 1.0 without clipping
            // at diffuse white. Mirrors LogCurve.normalizeForRec709.
            vec3 normalizeForRec709(vec3 linear) {
                vec3 scaled = linear / 0.26496256;
                float lum = dot(scaled, vec3(0.2627, 0.6780, 0.0593));
                float rolled = lum / pow(1.0 + pow(max(lum, 0.0), 3.1062837), 1.0 / 3.1062837);
                float scale = lum > 1e-6 ? rolled / lum : 1.0;
                return scaled * scale;
            }
            vec3 applyColorTransform(vec3 color) {
                if (uColorTransform < 0.5 || uColorTransform > 2.5) return color;
                vec3 linear = vec3(
                    hlgInverse(color.r), hlgInverse(color.g), hlgInverse(color.b)
                );
                if (uColorTransform < 1.5) {
                    return clamp(vec3(
                        cameraLogEncode(linear.r),
                        cameraLogEncode(linear.g),
                        cameraLogEncode(linear.b)
                    ), 0.0, 1.0);
                }
                vec3 normalized = normalizeForRec709(linear);
                vec3 rec709 = vec3(
                    dot(vec3(1.6604910, -0.5876411, -0.0728499), normalized),
                    dot(vec3(-0.1245505, 1.1328999, -0.0083494), normalized),
                    dot(vec3(-0.0181508, -0.1005789, 1.1187297), normalized)
                );
                return pow(clamp(rec709, 0.0, 1.0), vec3(1.0 / 2.4));
            }
            vec3 applyStreamLook(vec3 color) {
                if (uLookEnabled < 0.5) return color;
                vec4 source = vec4(color, 1.0);
                vec3 graded = vec3(
                    dot(uLookRow0, source),
                    dot(uLookRow1, source),
                    dot(uLookRow2, source)
                ) + uLookBias;
                float radius = length(vTex - vCenter);
                float vignette = smoothstep(0.25, 0.72, radius) * uVignette;
                graded *= 1.0 - vignette * 0.78;
                float noise = fract(sin(dot(gl_FragCoord.xy + vec2(uNoiseSeed), vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
                graded += noise * uGrain * 0.14;
                return clamp(graded, 0.0, 1.0);
            }
            void main() {
                if (uBlur >= 0.002) {
                    vec2 d = vTex - vCenter;
                    vec3 acc = vec3(0.0);
                    for (int i = 0; i < 8; i++) {
                        float k = 1.0 - uBlur * float(i) / 7.0;
                        acc += sampleCamera(vCenter + d * k);
                    }
                    gl_FragColor = vec4(applyColorTransform(applyStreamLook(acc / 8.0) * uGain), uAlpha);
                    return;
                }
                vec3 c = sampleCamera(vTex);
                if (uSharpen > 0.01) {
                    vec3 n = sampleCamera(vTex + vec2(0.0, uTexelStep.y));
                    vec3 s = sampleCamera(vTex - vec2(0.0, uTexelStep.y));
                    vec3 e = sampleCamera(vTex + vec2(uTexelStep.x, 0.0));
                    vec3 w = sampleCamera(vTex - vec2(uTexelStep.x, 0.0));
                    vec3 detail = c * 4.0 - (n + s + e + w);
                    c = clamp(c + detail * (uSharpen * 0.22), 0.0, 1.0);
                }
                gl_FragColor = vec4(applyColorTransform(applyStreamLook(c) * uGain), uAlpha);
            }
        """.trimIndent()
        private val lookUniforms = "uniform float uLookEnabled; uniform vec4 uLookRow0; uniform vec4 uLookRow1; uniform vec4 uLookRow2; uniform vec3 uLookBias; uniform float uVignette; uniform float uGrain; uniform float uNoiseSeed; "
        private val cineUniforms = "uniform float uCinematic; uniform mediump float uUvRotCos; uniform mediump float uUvRotSin; "
        // uUvRotCos/uUvRotSin are declared mediump in BOTH shaders above:
        // they are the only uniforms shared between vertex and fragment,
        // and GLSL ES requires a shared uniform to have the same precision
        // in both. The vertex default is highp while the 8-bit fragment
        // default is mediump, so unqualified declarations fail to link
        // (GL_INVALID_OPERATION/black preview on strict drivers) even
        // though the 10-bit highp fragment linked fine.
        fun fragmentOes(tenBit: Boolean): String {
            val precision = if (tenBit) "precision highp float; " else "precision mediump float; "
            val colorUniform = "uniform float uColorTransform; "
            return "#extension GL_OES_EGL_image_external : require\n" +
                precision + "uniform samplerExternalOES uTex; uniform float uAlpha; uniform float uBlur; uniform vec3 uGain; uniform float uSharpen; uniform vec2 uTexelStep; $lookUniforms$cineUniforms$colorUniform" +
                "varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;\n" +
                "vec3 sampleCamera(vec2 uv) { return texture2D(uTex, uv).rgb; }\n" + blurBody
        }

        fun fragment2d(tenBit: Boolean): String {
            val precision = if (tenBit) "precision highp float; " else "precision mediump float; "
            val colorUniform = "uniform float uColorTransform; "
            return precision + "uniform sampler2D uTex; uniform float uAlpha; uniform float uBlur; uniform vec3 uGain; uniform float uSharpen; uniform vec2 uTexelStep; $lookUniforms$cineUniforms$colorUniform" +
                "varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;\n" +
                "vec3 sampleCamera(vec2 uv) { return texture2D(uTex, uv).rgb; }\n" + blurBody
        }

        /**
         * Adaptive YUV_420_888 source: Y in a LUMINANCE texture, U/V
         * deinterleaved into a LUMINANCE_ALPHA texture (r=U, a=V), both
         * sampled with the same coordinates (chroma is half resolution,
         * LINEAR filtering upsamples it). Conversion is BT.601 limited
         * range, the Camera2 default for YUV_420_888 streams. Limitation:
         * the ImageReader path carries no DataSpace, so a stream the HAL
         * actually produced as BT.709/BT.2020/HLG would be converted with
         * the wrong matrix/range here; do not combine YUV adaptive
         * sources with the LOG10/HLG colour profile. Everything else
         * (zoom crop, sharpening, stream look, colour transform) is the
         * shared blurBody, so YUV framing/effects match OES exactly.
         */
        fun fragmentYuv(tenBit: Boolean): String {
            val precision = if (tenBit) "precision highp float; " else "precision mediump float; "
            val colorUniform = "uniform float uColorTransform; "
            return precision + "uniform sampler2D uTexY; uniform sampler2D uTexUv; uniform vec2 uYuvYTransform; uniform vec2 uYuvUvTransform; uniform float uAlpha; uniform float uBlur; uniform vec3 uGain; uniform float uSharpen; uniform vec2 uTexelStep; $lookUniforms$cineUniforms$colorUniform" +
                "varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;\n" +
                "vec3 sampleCamera(vec2 uv) {" +
                " float y = 1.16438356 * (texture2D(uTexY, vec2(uv.x * uYuvYTransform.x + uYuvYTransform.y, uv.y)).r - 0.0625);" +
                " vec2 chroma = texture2D(uTexUv, vec2(uv.x * uYuvUvTransform.x + uYuvUvTransform.y, uv.y)).ra - vec2(0.5);" +
                " return clamp(vec3(y + 1.59602679 * chroma.y," +
                " y - 0.39176229 * chroma.x - 0.81296765 * chroma.y," +
                " y + 2.01723214 * chroma.x), 0.0, 1.0); }\n" + blurBody
        }

        // Last-resort passthrough programs. If a future edit or a strict
        // driver rejects the full program, preview/recording must degrade
        // to an unprocessed picture instead of making every Camera2 mode
        // report "camera unavailable". The vertex shader keeps only the
        // transform/zoom contract; fragment effects are intentionally off.
        val fallbackVertex = """
            attribute vec4 aPos; attribute vec2 aTex;
            uniform mat4 uStm; uniform float uScale;
            varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;
            void main() {
                gl_Position = aPos;
                vec2 t = (aTex - vec2(0.5)) / max(uScale, 0.01) + vec2(0.5);
                vUv = t;
                vTex = (uStm * vec4(t, 0.0, 1.0)).xy;
                vCenter = (uStm * vec4(0.5, 0.5, 0.0, 1.0)).xy;
            }
        """.trimIndent()

        val fallbackFragmentOes = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform float uAlpha;
            uniform vec3 uGain;
            varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;
            void main() {
                vec3 c = texture2D(uTex, vTex).rgb;
                gl_FragColor = vec4(c * uGain, uAlpha);
            }
        """.trimIndent()

        val fallbackFragment2d = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform float uAlpha;
            uniform vec3 uGain;
            varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;
            void main() {
                vec3 c = texture2D(uTex, vTex).rgb;
                gl_FragColor = vec4(c * uGain, uAlpha);
            }
        """.trimIndent()

        // BT.601 limited-range passthrough; see fragmentYuv for the
        // colour-space limitation of the YUV adaptive path.
        val fallbackFragmentYuv = """
            precision mediump float;
            uniform sampler2D uTexY;
            uniform sampler2D uTexUv;
            uniform vec2 uYuvYTransform;
            uniform vec2 uYuvUvTransform;
            uniform float uAlpha;
            uniform vec3 uGain;
            varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;
            void main() {
                float y = 1.16438356 * (texture2D(uTexY, vec2(vTex.x * uYuvYTransform.x + uYuvYTransform.y, vTex.y)).r - 0.0625);
                vec2 chroma = texture2D(uTexUv, vec2(vTex.x * uYuvUvTransform.x + uYuvUvTransform.y, vTex.y)).ra - vec2(0.5);
                vec3 c = clamp(vec3(y + 1.59602679 * chroma.y,
                    y - 0.39176229 * chroma.x - 0.81296765 * chroma.y,
                    y + 2.01723214 * chroma.x), 0.0, 1.0);
                gl_FragColor = vec4(c * uGain, uAlpha);
            }
        """.trimIndent()

            val cinematicVertex = """
                attribute vec4 aPos; attribute vec2 aTex;
                varying vec2 vUv;
                void main() {
                    gl_Position = aPos;
                    vUv = aTex;
                }
            """.trimIndent()
            // Premultiplied background: rgb carries only background weight,
            // alpha carries the weight itself. Blurring this cannot drag
            // sharp subject colours into the background halo.
            val cinematicDownsampleFragment = """
                precision mediump float;
                uniform sampler2D uSceneTex;
                uniform sampler2D uMaskTex;
                uniform vec2 uSceneTexel;
                uniform vec2 uMaskTexel;
                uniform float uMaskDilate;
                uniform float uLayerMode;
                varying vec2 vUv;
                vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
                void main() {
                    // Box-average the scene texels this reduced-res
                    // pixel covers; point sampling aliased sharp
                    // background detail into the blur source.
                    vec3 scene = (
                        texture2D(uSceneTex, vUv + uSceneTexel * vec2(-1.0, -1.0)).rgb +
                        texture2D(uSceneTex, vUv + uSceneTexel * vec2(1.0, -1.0)).rgb +
                        texture2D(uSceneTex, vUv + uSceneTexel * vec2(-1.0, 1.0)).rgb +
                        texture2D(uSceneTex, vUv + uSceneTexel * vec2(1.0, 1.0)).rgb
                    ) * 0.25;
                    // Mask texture packs R=matte, G=CoC,
                    // B=foreground layer, A=relative disparity.
                    vec4 maskLayers = texture2D(uMaskTex, vUv);
                    float subject = maskLayers.r;
                    subject = max(subject, texture2D(uMaskTex, vUv + vec2(uMaskTexel.x * uMaskDilate, 0.0)).r);
                    subject = max(subject, texture2D(uMaskTex, vUv - vec2(uMaskTexel.x * uMaskDilate, 0.0)).r);
                    subject = max(subject, texture2D(uMaskTex, vUv + vec2(0.0, uMaskTexel.y * uMaskDilate)).r);
                    subject = max(subject, texture2D(uMaskTex, vUv - vec2(0.0, uMaskTexel.y * uMaskDilate)).r);
                    subject = max(subject, texture2D(uMaskTex, vUv + uMaskTexel * uMaskDilate).r);
                    subject = max(subject, texture2D(uMaskTex, vUv - uMaskTexel * uMaskDilate).r);
                    subject = max(subject, texture2D(uMaskTex, vUv + vec2(uMaskTexel.x * uMaskDilate, -uMaskTexel.y * uMaskDilate)).r);
                    subject = max(subject, texture2D(uMaskTex, vUv + vec2(-uMaskTexel.x * uMaskDilate, uMaskTexel.y * uMaskDilate)).r);
                    float foreground = maskLayers.b;
                    // Layer 0: background behind the subject, with
                    // subject and nearer foreground excluded so
                    // neither colour leaks into the halo.
                    // Layer 1: nearer-than-focus foreground only,
                    // composited back over the subject edge.
                    float weight = uLayerMode < 0.5
                        ? (1.0 - smoothstep(0.06, 0.42, subject)) *
                          (1.0 - smoothstep(0.25, 0.75, foreground))
                        : smoothstep(0.18, 0.72, foreground) *
                          (1.0 - smoothstep(0.35, 0.85, subject));
                    // Premultiplied linear light: disk gathering and
                    // highlight bokeh behave physically instead of
                    // averaging gamma values toward grey.
                    gl_FragColor = vec4(toLinear(scene) * weight, weight);
                }
            """.trimIndent()
            val cinematicDiskBokehFragment = """
                precision mediump float;
                uniform sampler2D uTex;
                uniform vec2 uOffset;
                varying vec2 vUv;
                void main() {
                    // Variable-radius disk gather (golden-angle taps),
                    // replacing the uniform Kawase kernel. Input is
                    // premultiplied linear colour + layer weight, so
                    // bright highlights form discs instead of being
                    // clipped or smeared as squares.
                    vec4 acc = texture2D(uTex, vUv) * 1.5;
                    float wsum = 1.5;
                    for (int i = 0; i < 24; i++) {
                        float fi = float(i);
                        float angle = fi * 2.39996323;
                        float radius = sqrt((fi + 0.5) / 24.0);
                        vec2 offset = vec2(cos(angle), sin(angle)) *
                            radius * uOffset;
                        float w = 1.0 - 0.18 * radius;
                        acc += texture2D(uTex, vUv + offset) * w;
                        wsum += w;
                    }
                    gl_FragColor = acc / wsum;
                }
            """.trimIndent()
            val cinematicComposeFragment = """
                precision mediump float;
                uniform sampler2D uSceneTex;
                uniform sampler2D uBlurTex;
                uniform sampler2D uBlurSmallTex;
                uniform sampler2D uForegroundTex;
                uniform sampler2D uBackgroundColourTex;
                uniform float uHasBackgroundColour;
                uniform sampler2D uMaskTex;
                uniform vec2 uSubjectCentroid;
                uniform vec2 uMaskTexel;
                uniform float uEffectAlpha;
                uniform float uGuidedTaps;
                uniform float uMaskDilate;
                uniform float uDebugView;
                uniform float uTime;
                varying vec2 vUv;
                float lum(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
                vec3 toLinear(vec3 c) { return pow(max(c, vec3(0.0)), vec3(2.2)); }
                vec3 toSrgb(vec3 c) {
                    // Soft highlight shoulder: recovered bokeh discs
                    // roll off instead of clipping to flat white.
                    vec3 rolled = c / (1.0 + 0.22 * max(c - vec3(0.72), vec3(0.0)));
                    return pow(clamp(rolled, 0.0, 1.0), vec3(1.0 / 2.2));
                }
                float hash(vec2 p) {
                    return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453);
                }
                void main() {
                    vec3 sharp = texture2D(uSceneTex, vUv).rgb;
                    float lc = lum(sharp);
                    vec3 centerColor = sharp;
                    float mAcc = 0.0;
                    float wAcc = 0.0;
                    for (int j = -2; j <= 2; j++) {
                        for (int i = -2; i <= 2; i++) {
                            bool cross = i == 0 || j == 0;
                            bool inner = i >= -1 && i <= 1 && j >= -1 && j <= 1;
                            bool useTap = uGuidedTaps > 20.5 ||
                                (uGuidedTaps > 8.5 && inner) ||
                                (uGuidedTaps > 4.5 && cross && inner) ||
                                (uGuidedTaps <= 4.5 && i == 0 && j == 0);
                            if (!useTap) continue;
                            vec2 maskOff = vec2(float(i), float(j)) * uMaskTexel * max(uMaskDilate * 0.65, 1.0);
                            float m = texture2D(uMaskTex, vUv + maskOff).r;
                            vec3 sc = texture2D(uSceneTex, vUv + maskOff).rgb;
                            vec3 dc = sc - centerColor;
                            float colorDist = dot(dc, dc);
                            float lumaDist = abs(lum(sc) - lc);
                            float w = exp(-colorDist * 10.0 - lumaDist * 2.0) /
                                (1.0 + 0.45 * float(i * i + j * j));
                            mAcc += m * w;
                            wAcc += w;
                        }
                    }
                    float subject = smoothstep(0.10, 0.66, mAcc / max(wAcc, 1e-5));
                    vec4 maskLayers = texture2D(uMaskTex, vUv);
                    float coc = clamp(maskLayers.g, 0.0, 1.0);
                    // Multi-radius bokeh pyramid: sharp background ->
                    // small disk -> large disk, selected per pixel by
                    // circle of confusion from depth + aperture.
                    vec4 premultSmall = texture2D(uBlurSmallTex, vUv);
                    vec4 premultLarge = texture2D(uBlurTex, vUv);
                    vec3 bgSmall = clamp(
                        premultSmall.rgb / max(premultSmall.a, 0.001), 0.0, 4.0);
                    vec3 bgLarge = clamp(
                        premultLarge.rgb / max(premultLarge.a, 0.001), 0.0, 4.0);
                    float bgCoverage = smoothstep(
                        0.004, 0.045, max(premultSmall.a, premultLarge.a));
                    vec3 sharpLinear = toLinear(sharp);
                    vec3 blurredLinear = mix(
                        sharpLinear, bgSmall, smoothstep(0.02, 0.42, coc));
                    blurredLinear = mix(
                        blurredLinear, bgLarge, smoothstep(0.38, 0.96, coc));
                    blurredLinear = mix(sharpLinear, blurredLinear, bgCoverage);
                    // Controlled highlight recovery in blurred areas.
                    float highlight = smoothstep(0.62, 1.0, lum(bgLarge));
                    blurredLinear *= 1.0 + highlight * coc * 0.38;
                    // Foreground decontamination as a low-frequency
                    // chromatic correction only: uBackgroundColourTex
                    // holds the local background estimate B at
                    // analysis resolution, and F is solved here from
                    // the full-resolution sharp pixel,
                    // observed = alpha*F + (1-alpha)*B, in linear
                    // light. The sharp pixel keeps all hair/finger
                    // detail (dF/dObserved = 1/alpha); no upscaled
                    // analysis-resolution foreground colour ever
                    // replaces it. Blended only in the uncertain
                    // alpha band; confident subject pixels and the
                    // no-estimate fallback stay exactly sharp.
                    vec3 backgroundLinear = toLinear(texture2D(
                        uBackgroundColourTex, vUv).rgb);
                    float alphaFloor = max(subject, 0.08);
                    vec3 fgDecontaminated = clamp(
                        (sharpLinear -
                            (1.0 - subject) * backgroundLinear) /
                            alphaFloor,
                        0.0, 1.0);
                    float uncertainBand = 4.0 * subject * (1.0 - subject);
                    vec3 subjectLinear = mix(
                        sharpLinear, fgDecontaminated,
                        clamp(uncertainBand, 0.0, 1.0) * 0.85 *
                            clamp(uHasBackgroundColour, 0.0, 1.0));
                    vec3 composedLinear = mix(
                        blurredLinear, subjectLinear, subject);
                    // Foreground layer (nearer than focus) blurs over
                    // the subject edge; without it near objects get a
                    // sharp cut-out rim against the subject.
                    vec4 fg = texture2D(uForegroundTex, vUv);
                    vec3 fgColour = clamp(fg.rgb / max(fg.a, 0.001), 0.0, 4.0);
                    float fgAlpha = smoothstep(0.03, 0.55, fg.a) *
                        clamp(maskLayers.b * 1.6, 0.0, 1.0) * coc;
                    composedLinear = mix(composedLinear, fgColour, fgAlpha * 0.92);
                    vec3 composed = toSrgb(composedLinear);
                    // Coherent grain in blurred zones, matched to the
                    // master instead of plastic-smooth bokeh.
                    float grain = (hash(vUv * vec2(1920.0, 1080.0) +
                        fract(uTime) * 17.0) - 0.5) * 0.018 * coc *
                        (1.0 - subject);
                    composed = clamp(composed + grain, 0.0, 1.0);
                    vec3 outColor = mix(sharp, composed, clamp(uEffectAlpha, 0.0, 1.0));
                    if (uDebugView > 0.5 && uDebugView < 1.5) {
                        outColor = vec3(subject);
                    } else if (uDebugView >= 1.5 && uDebugView < 2.5) {
                        vec3 tint = mix(vec3(0.0, 1.0, 0.0), vec3(1.0, 0.0, 0.0), subject);
                        outColor = mix(sharp, tint, 0.45);
                    } else if (uDebugView >= 2.5 && uDebugView < 3.5) {
                        outColor = vec3(maskLayers.a);
                    } else if (uDebugView >= 3.5 && uDebugView < 4.5) {
                        outColor = vec3(coc, maskLayers.b, subject);
                    } else if (uDebugView >= 4.5) {
                        // Chosen subject: green tint on the tracked
                        // matte, red elsewhere, crosshair centroid.
                        vec3 tint = mix(
                            vec3(1.0, 0.15, 0.15), vec3(0.1, 1.0, 0.25),
                            subject);
                        outColor = mix(sharp, tint, 0.45);
                        vec2 d = abs(vUv - uSubjectCentroid);
                        if ((d.x < 0.0016 && d.y < 0.045) ||
                            (d.y < 0.0016 && d.x < 0.045)) {
                            outColor = vec3(1.0, 0.85, 0.0);
                        }
                    }
                    gl_FragColor = vec4(outColor, 1.0);
                }
            """.trimIndent()
            val denoiseVertex = """
                attribute vec4 aPos; attribute vec2 aTex; uniform mat4 uStm;
                varying vec2 vTex; varying vec2 vUv;
                void main() {
                    gl_Position = aPos;
                    vUv = aPos.xy * 0.5 + 0.5;
                    vTex = (uStm * vec4(aTex, 0.0, 1.0)).xy;
                }
            """.trimIndent()
            val denoiseFragment = """
                #extension GL_OES_EGL_image_external : require
                #ifdef GL_FRAGMENT_PRECISION_HIGH
                precision highp float;
                #else
                precision mediump float;
                #endif
                uniform samplerExternalOES uTex;
                uniform sampler2D uPrev;
                uniform vec2 uStep;
                uniform float uSpatial;
                uniform float uTemporal;
                uniform float uSigma;
                uniform float uHavePrev;
                varying vec2 vTex; varying vec2 vUv;
                float lum(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
                void main() {
                    vec3 c = texture2D(uTex, vTex).rgb;
                    vec3 n = texture2D(uTex, vTex + vec2(0.0, uStep.y)).rgb;
                    vec3 s = texture2D(uTex, vTex - vec2(0.0, uStep.y)).rgb;
                    vec3 e = texture2D(uTex, vTex + vec2(uStep.x, 0.0)).rgb;
                    vec3 w = texture2D(uTex, vTex - vec2(uStep.x, 0.0)).rgb;
                    float lc = lum(c);
                    float inv = 1.0 / (uSigma * uSigma + 1e-6);
                    float dn = lum(n) - lc; float wn = 1.0 / (1.0 + dn * dn * inv);
                    float ds = lum(s) - lc; float ws = 1.0 / (1.0 + ds * ds * inv);
                    float de = lum(e) - lc; float we = 1.0 / (1.0 + de * de * inv);
                    float dw = lum(w) - lc; float ww = 1.0 / (1.0 + dw * dw * inv);
                    vec3 sp = (c + n * wn + s * ws + e * we + w * ww) / (1.0 + wn + ws + we + ww);
                    vec3 cur = mix(c, sp, uSpatial);
                    if (uHavePrev > 0.5) {
                        vec3 p = texture2D(uPrev, vUv).rgb;
                        vec3 dc = abs(sp - p);
                        float dm = max(abs(lum(sp) - lum(p)), max(dc.r, max(dc.g, dc.b)) * 0.6);
                        float motion = smoothstep(uSigma * 1.2, uSigma * 4.0, dm);
                        cur = mix(cur, p, uTemporal * (1.0 - motion));
                    }
                    gl_FragColor = vec4(cur, 1.0);
                }
            """.trimIndent()
}

/**
 * Transport of one adaptive source. [OES] is a SurfaceTexture
 * (PRIVATE/HAL buffers); [YUV_420_888] is an ImageReader surface whose
 * planes are uploaded to GL textures and converted in the shader.
 * YUV exists because the logical multi-camera guarantee is an
 * equal-size YUV_420_888 stream on every physical lens, while a
 * SurfaceTexture stream is PRIVATE and not part of that guarantee.
 * Sources of both kinds may be mixed in one configuration.
 */
enum class GlAdaptiveSourceKind { OES, YUV_420_888 }

/**
 * One physical-lens input of the adaptive multi-source mode.
 *
 * [lensFactor] is the source's native magnification relative to the 1x
 * reference (0.6 ultra-wide, 1.0 main, 3.0 tele, ...), with no extra
 * Camera2 zoom crop applied to the stream. While adaptive sources are
 * configured, [GlVideoPipeline.setDisplayMag] is the desired total
 * magnification for every output and the GL pass crops the displayed
 * source by `desiredMag / lensFactor` (clamped to at least 1, so a
 * source narrower than the desired framing is shown uncropped and the
 * effective magnification is its lens factor). [width]/[height] are the
 * stream size handed to Camera2 for this source;
 * [sensorOrientationDegrees] is that sensor's orientation.
 *
 * [kind] selects the transport (default [GlAdaptiveSourceKind.OES],
 * the pre-YUV behaviour). For [GlAdaptiveSourceKind.YUV_420_888] the
 * returned surface is an ImageReader surface of exactly
 * [width]x[height] YUV_420_888 and [yuvMaxImages] (2 or 3) is its
 * queue depth: 2 minimises preview latency/memory (the field delay
 * complaint); frames beyond the queue are dropped by the HAL, never
 * queued by us.
 * [yuvMaxImages] is ignored for OES sources. YUV conversion is BT.601
 * limited range in the GPU shader (see GlVideoShaders.fragmentYuv for
 * the colour-space limitation); there is no CPU RGB conversion.
 */
data class GlAdaptiveSourceConfig(
    val id: String,
    val lensFactor: Float,
    val sensorOrientationDegrees: Int,
    val width: Int,
    val height: Int,
    val kind: GlAdaptiveSourceKind = GlAdaptiveSourceKind.OES,
    val yuvMaxImages: Int = 2
)

/**
 * Per-source adaptive metrics. [frameCount] counts frames latched with
 * updateTexImage (a producer running ahead of the GL thread coalesces,
 * so this can be lower than the sensor frame count). [fps] is an EMA of
 * latched-frame arrival intervals, reported as 0 once the source has
 * been silent for over a second. [frameAgeMs] is -1 before the first
 * frame; [recent] means a frame arrived within the last 250 ms.
 * [lastFrameTimestampNs] is the sensor timestamp (SurfaceTexture
 * timestamp for OES, Image timestamp for YUV; same Camera2 clock),
 * [lastFrameArrivalElapsedNs] is elapsedRealtimeNanos at latch/upload
 * time. For YUV, [frameCount] counts frames actually uploaded (the
 * listener acquires only the latest image, so HAL-dropped frames are
 * not counted), exactly like OES latch coalescing.
 */
data class GlAdaptiveSourceStatus(
    val id: String,
    val lensFactor: Float,
    val sensorOrientationDegrees: Int,
    val width: Int,
    val height: Int,
    val frameCount: Long,
    val fps: Float,
    val lastFrameTimestampNs: Long,
    val lastFrameArrivalElapsedNs: Long,
    val frameAgeMs: Long,
    val recent: Boolean,
    val displayed: Boolean,
    val requested: Boolean,
    val kind: GlAdaptiveSourceKind,
    /** Frames acquired from the producer (hidden YUV included). */
    val receivedFrameCount: Long = frameCount,
    /** Frames actually uploaded/latched into a texture. */
    val uploadedFrameCount: Long = frameCount,
    /** Hidden frames superseded in the one-image retain slot. */
    val hiddenDroppedFrameCount: Long = 0L,
    val retainedFrameAgeMs: Long = -1L,
    val uploadMsEma: Float = 0f,
    val uploadMsMax: Float = 0f,
    val yuvUploadPath: String = "",
    /** Last mean RGB colour-proof sample, empty before the first. */
    val meanRgb: List<Float> = emptyList(),
    /** SurfaceTexture dataspace (API 33+ OES), 0 when unknown/YUV. */
    val dataSpace: Int = 0,
    /** Sensor-timestamp age when the HAL clock is realtime, else -1. */
    val sensorAgeMs: Long = -1L,
    val colourProofSamples: Int = 0,
    val greenDetected: Boolean = false
)

/**
 * Adaptive multi-source snapshot. [displayedSourceId] is the source
 * actually feeding preview/recorder/live; it only changes to a source
 * with a recent frame. [pendingSourceId] is a requested source still
 * waiting for its first recent frame while the previous valid source
 * keeps rendering. [displayedStale] means the displayed source has had
 * no frame for over 250 ms and no other recent source could take over
 * (the last frame stays on screen; nothing is fabricated).
 * [lastSwitchLatencyMs] is request-to-activation time of the last
 * requested switch, -1 if none completed yet.
 */
data class GlAdaptivePipelineStatus(
    val configured: Boolean,
    val requestedSourceId: String?,
    val displayedSourceId: String?,
    val pendingSourceId: String?,
    val displayedFrameAgeMs: Long,
    val displayedStale: Boolean,
    val desiredMag: Float,
    val displayedLensFactor: Float?,
    val cropScale: Float,
    val effectiveMag: Float?,
    val switchCount: Long,
    val lastSwitchLatencyMs: Long,
    val lastSwitchFromId: String?,
    val lastSwitchToId: String?,
    val pendingAgeMs: Long,
    val sources: List<GlAdaptiveSourceStatus>,
    val drawnFrameCount: Long = 0L,
    val drawnFps: Float = 0f,
    val glFrameMsEma: Float = 0f,
    val glFrameMsMax: Float = 0f,
    val drawMsEma: Float = 0f,
    val displayedSensorTimestampNs: Long = 0L,
    /** True while a new group is streaming hidden behind colour proof. */
    val colourProofHold: Boolean = false,
    /** Sources whose latest colour sample is chroma-zero green. */
    val greenSourceIds: List<String> = emptyList()
)

/** Result of one repeated colour-proof sampling round. */
data class GlAdaptiveColourProof(
    val passedSourceIds: List<String>,
    val greenSourceIds: List<String>,
    val incompleteSourceIds: List<String>,
    val detail: String
) {
    val passed: Boolean
        get() = greenSourceIds.isEmpty() && incompleteSourceIds.isEmpty() &&
            passedSourceIds.isNotEmpty()
}

/**
 * OpenGL pipeline between Camera2 and (preview + MediaRecorder).
 *
 * What's new in v25:
 * - Sub-frame zoom interpolation at 120 Hz (8 ms) in Mode.NORMAL: compensates the
 *   1-2 frame latency of the Camera2 HAL by applying the residual offset directly in the GL shader.
 * - Adaptive sharpening (unsharp mask) during digital zoom.
 * - Continuous tracking of matchScale() across GAP and REVEAL for stutter-free lens changes.
 */
class GlVideoPipeline(
    private val sharedEglContext: EglBase.Context? = null,
    /** LOG10 pipeline: GLES3 context on a recordable RGB10_A2 EGL config. */
    val tenBit: Boolean = false
) {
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
        val uLookEnabled = GLES20.glGetUniformLocation(id, "uLookEnabled")
        val uLookRow0 = GLES20.glGetUniformLocation(id, "uLookRow0")
        val uLookRow1 = GLES20.glGetUniformLocation(id, "uLookRow1")
        val uLookRow2 = GLES20.glGetUniformLocation(id, "uLookRow2")
        val uLookBias = GLES20.glGetUniformLocation(id, "uLookBias")
        val uVignette = GLES20.glGetUniformLocation(id, "uVignette")
        val uGrain = GLES20.glGetUniformLocation(id, "uGrain")
        val uNoiseSeed = GLES20.glGetUniformLocation(id, "uNoiseSeed")
        val uHorizonCos = GLES20.glGetUniformLocation(id, "uHorizonCos")
        val uHorizonSin = GLES20.glGetUniformLocation(id, "uHorizonSin")
        val uHorizonAspect = GLES20.glGetUniformLocation(id, "uHorizonAspect")
        val uHorizonCrop = GLES20.glGetUniformLocation(id, "uHorizonCrop")
        val uHyperShift = GLES20.glGetUniformLocation(id, "uHyperShift")
        val uHyperCos = GLES20.glGetUniformLocation(id, "uHyperCos")
        val uHyperSin = GLES20.glGetUniformLocation(id, "uHyperSin")
        val uHyperCrop = GLES20.glGetUniformLocation(id, "uHyperCrop")
        val uHyperAspect = GLES20.glGetUniformLocation(id, "uHyperAspect")
        val uCinematic = GLES20.glGetUniformLocation(id, "uCinematic")
        val uMaskTex = GLES20.glGetUniformLocation(id, "uMaskTex")
        val uBlurTex = GLES20.glGetUniformLocation(id, "uBlurTex")
        val uCineRadius = GLES20.glGetUniformLocation(id, "uCineRadius")
        val uUvRotCos = GLES20.glGetUniformLocation(id, "uUvRotCos")
        val uUvRotSin = GLES20.glGetUniformLocation(id, "uUvRotSin")
        val uColorTransform = GLES20.glGetUniformLocation(id, "uColorTransform")
        val uMaskTexel = GLES20.glGetUniformLocation(id, "uMaskTexel")
        // YUV adaptive program only; -1 on the OES/2D programs.
        val uTexY = GLES20.glGetUniformLocation(id, "uTexY")
        val uTexUv = GLES20.glGetUniformLocation(id, "uTexUv")
        val uYuvYTransform = GLES20.glGetUniformLocation(id, "uYuvYTransform")
        val uYuvUvTransform = GLES20.glGetUniformLocation(id, "uYuvUvTransform")
    }

    private data class StreamLook(val matrix: FloatArray, val vignette: Float, val grain: Float)

    private val tag = "GlVideoPipeline"
    private val thread = HandlerThread("GlVideoPipeline").apply { start() }
    private val handler = Handler(thread.looper)
    /**
     * Lightweight listener thread for adaptive frame-available
     * callbacks. Registering them directly on the GL handler queued
     * one runnable per produced frame behind renders; each then
     * acquired the latest image and the rest were no-ops, adding
     * preview delay. Here callbacks only coalesce: at most one
     * queued GL runnable per source, acquiring the latest frame.
     */
    private val adaptiveListenerThread =
        HandlerThread("AdaptiveFrameListener").apply { start() }
    private val adaptiveListenerHandler =
        Handler(adaptiveListenerThread.looper)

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

    // ---- Adaptive multi-source inputs (up to 4 physical lenses) ----
    // Empty unless configureAdaptiveSources() was called: every adaptive
    // branch below is gated on adaptiveConfigured, so the single-source
    // path above (oesTex/st/camSurface) is behaviorally unchanged.
    // All AdaptiveSource state is confined to the GL handler thread;
    // only the @Volatile snapshots are read from caller threads.
    private class AdaptiveSource(
        var config: GlAdaptiveSourceConfig,
        /** OES texture, or the Y-plane texture for YUV sources. */
        val texture: Int,
        /** UV-plane texture for YUV sources, 0 for OES. */
        val uvTexture: Int,
        val surfaceTexture: SurfaceTexture?,
        val imageReader: ImageReader?,
        val surface: Surface
    ) {
        val orientationDegrees: Int =
            ((config.sensorOrientationDegrees % 360) + 360) % 360
        val isYuv: Boolean get() =
            config.kind == GlAdaptiveSourceKind.YUV_420_888
        // OES: SurfaceTexture transform. YUV: crop-rect + vertical flip
        // mapping built per frame in uploadYuvImage (image rows are
        // top-first, GL v=0 is the first uploaded row).
        val matrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        var pendingFrame = false
        /** At most one queued frame callback per source on GL handler. */
        val frameCallbackQueued = AtomicBoolean(false)
        /** Received frames (producer proof), uploaded or retained. */
        var frameCount = 0L
        var uploadedFrameCount = 0L
        var hiddenDroppedFrameCount = 0L
        var lastFrameTimestampNs = 0L
        var lastFrameArrivalElapsedNs = 0L
        var lastUploadedTimestampNs = 0L
        var lastUploadedArrivalElapsedNs = 0L
        var fpsEma = 0f
        var uploadMsEma = 0f
        var uploadMsMax = 0f
        var yuvUploadPath = ""
        val colourSamples = mutableListOf<AdaptiveColourSample>()
        var lastColourSampleMs = 0L
        var lastColourProofFrameCount = -1L
        var meanRgb: List<Float> = emptyList()
        var dataSpace = 0
        var greenDetected = false
        var yuvYScaleX = 1f
        var yuvUvScaleX = 1f
        var yuvYOffsetX = 0f
        var yuvUvOffsetX = 0f
        /**
         * Latest hidden YUV image, retained un-uploaded so a switch can
         * show it immediately. Exactly one per hidden source; replaced
         * (and the old one closed) on every newer hidden frame. This is
         * the fix for the Edge 7-8 fps group: hidden sources used to be
         * repacked byte-by-byte and uploaded on the GL thread at full
         * rate even though nobody was looking at them.
         */
        var retainedImage: Image? = null
        var retainedArrivalElapsedNs = 0L
        // YUV upload scratch, reused across frames (GL thread only).
        // Texture storage is allocated once per size and updated with
        // glTexSubImage2D; the byte arrays are only for stride repacking.
        var yTexW = 0
        var yTexH = 0
        var uvTexW = 0
        var uvTexH = 0
        var yBytes = ByteArray(0)
        var uvBytes = ByteArray(0)
        var rowScratchA = ByteArray(0)
        var yUploadBuffer: ByteBuffer? = null
        var uvUploadBuffer: ByteBuffer? = null
        var lastRowScratchBuffer: ByteBuffer? = null
    }

    private val adaptiveSources = mutableListOf<AdaptiveSource>()
    @Volatile private var adaptiveConfigured = false
    @Volatile private var adaptiveSourceIds: Set<String> = emptySet()
    @Volatile private var adaptiveRequestedId: String? = null
    @Volatile private var adaptiveDisplayedId: String? = null
    @Volatile private var adaptiveDisplayedWidth = 0
    @Volatile private var adaptiveDisplayedHeight = 0
    @Volatile private var adaptiveDisplayedOrientation = 90
    @Volatile private var cachedAdaptiveStatus: GlAdaptivePipelineStatus? = null
    // Bumped on every configure/clear/teardown so a frame-available
    // callback queued by a released source can never latch (or be
    // mistaken for) a same-id source of the next configuration.
    private var adaptiveGeneration = 0
    private var adaptivePendingSinceNs = 0L
    private var adaptiveSwitchCount = 0L
    private var adaptiveLastSwitchLatencyMs = -1L
    private var adaptiveLastSwitchFromId: String? = null
    private var adaptiveLastSwitchToId: String? = null
    private var adaptiveStaleReported = false
    private var adaptiveLastStatusEmitNs = 0L
    private var adaptiveDrawnFrameCount = 0L
    private var adaptiveDrawnFpsEma = 0f
    private var adaptiveLastDrawnElapsedNs = 0L
    private var adaptiveGlFrameMsEma = 0f
    private var adaptiveGlFrameMsMax = 0f
    private var adaptiveDrawMsEma = 0f
    // Recording group reconfiguration hold: while cameras are closed
    // and a new partial group is configured, the last displayed frame
    // (captured into holdTex) is re-rendered to preview/recorder/live
    // at the recording frame rate. Encoder, muxer, audio and file are
    // untouched; only the camera sessions change underneath.
    @Volatile private var adaptiveHoldActive = false
    /**
     * Colour-proof hold: a newly configured group streams and is
     * sampled, but renders nothing to preview/recorder/live until the
     * engine releases it after repeated recent-frame colour proof on
     * every sensor. This is what stops a green PRIVATE/YUV mismatch
     * from ever reaching the screen during acceptance. The recording
     * hold frame is separate and keeps rendering while this is set.
     */
    @Volatile private var adaptiveColourProofHold = false
    val isAdaptiveColourProofHold: Boolean get() = adaptiveColourProofHold
    /**
     * Partner currently proving itself during a pair swap. This is
     * deliberately separate from requested/displayed: spring zoom
     * frames keep requesting the anchor inside the old pair, and
     * that must not turn a YUV partner hidden (no upload, so colour
     * proof samples nothing) or make it displayed before proof.
     */
    @Volatile private var adaptiveProofSourceId: String? = null
    /** Source whose frame was held when the swap/reconfigure began. */
    @Volatile private var adaptiveHoldKeepSourceId: String? = null
    private var adaptiveHoldLensFactor = 1f
    private var adaptiveHoldMagAtCapture = 1f
    private var adaptiveHoldScaleAtCapture = 1f
    private var adaptiveHoldIntervalMs = 33L
    val isAdaptiveHoldActive: Boolean get() = adaptiveHoldActive

    /**
     * Visible source-transition colour matching (1.13.0). Every
     * adaptive source change samples old/new mean RGB over the same
     * field of view and applies a clamped per-channel gain to the new
     * source, easing back to 1.0 in about 600 ms. The crossfade is a
     * separate experimental option, default off: off is a clean cut
     * with the gain still active. Both run in preview, recorder and
     * live encoder draws, never in still capture.
     */
    @Volatile var adaptiveCrossfadeEnabled: Boolean = false
    @Volatile var adaptiveCrossfadeMs: Int =
        AdaptiveSourceTransitionPolicy.DEFAULT_CROSSFADE_MS
    private val adaptiveTransitionGain0 = floatArrayOf(1f, 1f, 1f)
    private val adaptiveTransitionGainNow = floatArrayOf(1f, 1f, 1f)
    private var adaptiveTransitionStartNs = 0L
    private var adaptiveTransitionFromId: String? = null
    private var adaptiveTransitionFromHold = false
    private var adaptiveTransitionToId: String? = null
    private var adaptiveGainDraw = false

    fun setAdaptiveCrossfade(enabled: Boolean, durationMs: Int) {
        adaptiveCrossfadeEnabled = enabled
        adaptiveCrossfadeMs =
            AdaptiveSourceTransitionPolicy.normalizeCrossfadeMs(durationMs)
        if (!enabled) {
            handler.post {
                adaptiveTransitionFromId = null
                adaptiveTransitionFromHold = false
            }
        }
    }

    private fun clearAdaptiveSourceTransition() {
        adaptiveTransitionStartNs = 0L
        adaptiveTransitionFromId = null
        adaptiveTransitionFromHold = false
        adaptiveTransitionToId = null
        adaptiveGainDraw = false
        for (c in 0..2) {
            adaptiveTransitionGain0[c] = 1f
            adaptiveTransitionGainNow[c] = 1f
        }
    }

    private fun beginAdaptiveSourceTransition(
        oldMeanRgb: List<Float>,
        newMeanRgb: List<Float>,
        fromId: String?,
        fromHold: Boolean,
        toId: String,
        nowNs: Long
    ) {
        val gains = AdaptiveSourceTransitionPolicy.gains(
            oldMeanRgb, newMeanRgb
        )
        for (c in 0..2) {
            adaptiveTransitionGain0[c] = gains[c]
            adaptiveTransitionGainNow[c] = gains[c]
        }
        adaptiveTransitionStartNs = nowNs
        adaptiveTransitionToId = toId
        adaptiveTransitionFromId =
            if (adaptiveCrossfadeEnabled && !fromHold) fromId else null
        adaptiveTransitionFromHold =
            adaptiveCrossfadeEnabled && fromHold
        Log.i(
            tag,
            "adaptive source transition from=$fromId hold=$fromHold " +
                "to=$toId gains=" +
                gains.joinToString(",") { "%.3f".format(it) } +
                " oldMean=" +
                oldMeanRgb.joinToString(",") { "%.3f".format(it) } +
                " newMean=" +
                newMeanRgb.joinToString(",") { "%.3f".format(it) } +
                " crossfade=$adaptiveCrossfadeEnabled" +
                " crossfadeMs=$adaptiveCrossfadeMs"
        )
    }

    /** Current transition gain, or null once it has eased back to 1. */
    private fun currentAdaptiveTransitionGain(): FloatArray? {
        if (adaptiveTransitionStartNs <= 0L) return null
        val elapsedMs =
            (SystemClock.elapsedRealtimeNanos() -
                adaptiveTransitionStartNs) / 1_000_000L
        if (elapsedMs >= AdaptiveSourceTransitionPolicy.GAIN_FADE_MS) {
            return null
        }
        for (c in 0..2) {
            adaptiveTransitionGainNow[c] =
                AdaptiveSourceTransitionPolicy.gainAt(
                    adaptiveTransitionGain0[c], elapsedMs
                )
        }
        return adaptiveTransitionGainNow
    }

    private fun adaptiveCrossfadeAlphaNow(): Float {
        if (!adaptiveCrossfadeEnabled ||
            adaptiveTransitionStartNs <= 0L ||
            (adaptiveTransitionFromId == null &&
                !adaptiveTransitionFromHold)
        ) return 1f
        val elapsedMs =
            (SystemClock.elapsedRealtimeNanos() -
                adaptiveTransitionStartNs) / 1_000_000L
        return AdaptiveSourceTransitionPolicy.crossfadeAlpha(
            true, adaptiveCrossfadeMs, elapsedMs
        )
    }

    /**
     * Low-resolution mean of [source] cropped to the current display
     * zoom, so old/new means cover the same field of view. GL thread
     * only; presents nothing (statistics pass).
     */
    private fun sampleAdaptiveMeanAtDisplayZoom(
        source: AdaptiveSource,
        out: FloatArray
    ): Boolean {
        if (source.retainedImage != null &&
            !uploadRetainedAdaptiveSource(source)
        ) return false
        if (source.uploadedFrameCount == 0L) return false
        val previousDisplayed = adaptiveDisplayedId
        val previousWidth = adaptiveDisplayedWidth
        val previousHeight = adaptiveDisplayedHeight
        val previousOrientation = adaptiveDisplayedOrientation
        val cropScale = (trackMag /
            source.config.lensFactor.coerceAtLeast(0.05f))
            .coerceIn(1f, MAX_ADAPTIVE_CROP_SCALE)
        return try {
            adaptiveDisplayedId = source.config.id
            adaptiveDisplayedWidth = source.config.width
            adaptiveDisplayedHeight = source.config.height
            adaptiveDisplayedOrientation = source.orientationDegrees
            meanOf(false, cropScale, out)
        } catch (e: Exception) {
            Log.w(tag, "adaptive transition mean ${source.config.id}", e)
            false
        } finally {
            adaptiveDisplayedId = previousDisplayed
            adaptiveDisplayedWidth = previousWidth
            adaptiveDisplayedHeight = previousHeight
            adaptiveDisplayedOrientation = previousOrientation
        }
    }

    /**
     * Adaptive status callback, invoked on the GL thread on configure,
     * request, activation/fallback, stale/recovery, clear, and every
     * 500 ms while configured. Must be non-blocking and must not call
     * the blocking configure/clear/status APIs; post to another thread
     * for real work. [requestAdaptiveSource] is safe to call from it.
     */
    @Volatile var adaptiveStatusSink: ((GlAdaptivePipelineStatus) -> Unit)? = null

    val isAdaptiveConfigured: Boolean get() = adaptiveConfigured
    val adaptiveDisplayedSourceId: String? get() = adaptiveDisplayedId
    val adaptiveRequestedSourceId: String? get() = adaptiveRequestedId

    /**
     * Never-freeze watchdog: if the displayed source goes stale
     * (>250 ms without a frame) while another source is recent, that
     * source takes over and renders immediately; if nothing is recent
     * the stale state is reported once via [adaptiveStatusSink] and the
     * last frame stays up until any source delivers again.
     */
    private val adaptiveWatchdog = object : Runnable {
        override fun run() {
            if (!started || !adaptiveConfigured) return
            if (adaptiveHoldActive) {
                handler.postDelayed(this, ADAPTIVE_WATCHDOG_MS)
                return
            }
            if (adaptiveColourProofHold) {
                handler.postDelayed(this, ADAPTIVE_WATCHDOG_MS)
                return
            }
            // In-use colour recheck of the displayed source. A mismatch
            // can appear after acceptance as AE/AWB settle; sampling
            // the 32x32 mean once a second hides the group immediately
            // if it turns chroma-zero green and reports it so the
            // engine can discard this transport for YUV/original.
            displayedAdaptiveSource()?.let { displayedSource ->
                val nowMs = SystemClock.elapsedRealtime()
                if (displayedSource.uploadedFrameCount > 0L &&
                    isAdaptiveSourceRecent(
                        displayedSource,
                        SystemClock.elapsedRealtimeNanos()
                    ) &&
                    nowMs - displayedSource.lastColourSampleMs >=
                    AdaptiveColourProofPolicy.RECHECK_INTERVAL_MS
                ) {
                    sampleAdaptiveSourceColour(displayedSource, nowMs)
                    if (displayedSource.greenDetected) {
                        // Never black the preview for one bad sensor
                        // while another recent, colour-valid source
                        // (the anchor) can keep streaming. Only hold
                        // when nothing valid remains.
                        val rescue = adaptiveSources.firstOrNull {
                            it != displayedSource && !it.greenDetected &&
                                isAdaptiveSourceUploadedRecent(
                                    it,
                                    SystemClock.elapsedRealtimeNanos()
                                )
                        }
                        if (rescue != null) {
                            adaptiveRequestedId = rescue.config.id
                            activateAdaptiveSource(
                                rescue,
                                SystemClock.elapsedRealtimeNanos(),
                                requestedSwitch = false
                            )
                            renderCurrentAdaptiveFrame()
                            Log.w(
                                tag,
                                "adaptive displayed source " +
                                    "${displayedSource.config.id} turned " +
                                    "chroma-zero green in use; anchor " +
                                    "${rescue.config.id} keeps preview"
                            )
                        } else {
                            adaptiveColourProofHold = true
                            Log.w(
                                tag,
                                "adaptive displayed source " +
                                    "${displayedSource.config.id} turned " +
                                    "chroma-zero green in use; no valid " +
                                    "source, hiding group"
                            )
                        }
                        emitAdaptiveStatus()
                        handler.postDelayed(this, ADAPTIVE_WATCHDOG_MS)
                        return
                    }
                }
            }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val displayed = displayedAdaptiveSource()
            if (displayed != null &&
                adaptiveFrameAgeMs(displayed, nowNs) > ADAPTIVE_RECENT_FRAME_MS
            ) {
                val requested = adaptiveSources.firstOrNull {
                    it.config.id == adaptiveRequestedId
                }
                // Only the requested source may replace a stale
                // displayed one. Falling back to any recent sensor
                // caused visible flicker between lenses; holding
                // the last frame until the requested source (or
                // the engine's original-route fallback) is honest.
                val fallback = requested?.takeIf {
                    it != displayed && isAdaptiveSourceRecent(it, nowNs)
                }
                if (fallback != null) {
                    if (isAdaptiveSourceUploadedRecent(fallback, nowNs)) {
                        activateAdaptiveSource(
                            fallback, nowNs,
                            requestedSwitch =
                                fallback.config.id == adaptiveRequestedId
                        )
                        renderCurrentAdaptiveFrame()
                    } else if (!adaptiveStaleReported) {
                        adaptiveStaleReported = true
                        emitAdaptiveStatus(nowNs)
                    }
                } else if (!adaptiveStaleReported) {
                    adaptiveStaleReported = true
                    Log.w(
                        tag,
                        "adaptive displayed source ${displayed?.config?.id} stale " +
                            "ageMs=${adaptiveFrameAgeMs(displayed, nowNs)} " +
                            "requested=$adaptiveRequestedId"
                    )
                    emitAdaptiveStatus(nowNs)
                }
            } else if (displayed != null && adaptiveStaleReported) {
                adaptiveStaleReported = false
                emitAdaptiveStatus(nowNs)
            }
            if (adaptiveStatusSink != null &&
                nowNs - adaptiveLastStatusEmitNs >= ADAPTIVE_STATUS_PERIOD_MS * 1_000_000L
            ) {
                emitAdaptiveStatus(nowNs)
            }
            if (started && adaptiveConfigured) {
                handler.postDelayed(this, ADAPTIVE_WATCHDOG_MS)
            }
        }
    }
    /**
     * Pool of WebRTC frame targets. A single shared texture forced every frame to wait until the
     * encoder released the previous one, so an encode taking longer than one frame interval
     * silently halved a 60 FPS stream. Rotating a few targets lets the encoder hold several
     * frames in flight, like the MediaRecorder surface does in Video mode.
     */
    private class StreamTarget(val width: Int, val height: Int) {
        var texture = 0
        var fbo = 0
        val inFlight = AtomicBoolean(false)
    }

    private val streamTargets = mutableListOf<StreamTarget>()
    @Volatile private var streamLook: StreamLook? = null
    private var streamRenderPass = false
    private var yuvConverter: YuvConverter? = null
    @Volatile private var streamFrameSink: ((VideoFrame) -> Unit)? = null
    private var liveEncoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var liveEncoderW = 0
    private var liveEncoderH = 0
    private var lastLiveEncoderPtsNs = 0L
    private var oesProg: Prog? = null
    private var texProg: Prog? = null
    private var yuvProg: Prog? = null
    private var fbo = 0
    private var holdTex = 0
    private var holdW = 0
    private var holdH = 0
    private val stm = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private var sensorOrientation = 90
    private var displayRotationDegrees = 0
    private var holdOrientation = 90
    private var recorderHint = 90

    @Volatile private var mode = Mode.NORMAL
    private var ratioNew = 1f
    @Volatile private var trackMag = 1f
    @Volatile private var camMag = 1f
    /**
     * Digital zoom applied by the GL pass on top of the camera's own zoom, for lenses whose hardware zoom range
     * is too small to reach the next lens (e.g. an ultra-wide that reports 1.0x..1.0x). >= 1. Applies to the
     * preview and the recorded video alike.
     */
    @Volatile private var swZoom = 1f
    @Volatile private var smoothRenderMag = 1f
    private var lastSubFrameTickNs = 0L
    @Volatile private var zoomSubFrameRunning = false

    private var holdMag = 1f
    /**
     * Preview-only lead that the live frame had (smoothRenderMag / camMag) when the lens switch started.
     * The frozen frame is captured at scale 1, so without this the preview would jump back to a less
     * zoomed picture for the whole gap. It is applied to both hold and new sensor, then eases to 1.
     */
    private var holdResidual = 1f
    private var curResidual = 1f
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
    // Timelapse: when set, the recorder surface receives only frames the
    // selector approves, stamped with consecutive 30 fps PTS values. The
    // selector input is the frame sensor timestamp (SurfaceTexture timestamp,
    // cross-checked against CaptureResult.SENSOR_TIMESTAMP when available).
    @Volatile private var timelapseGate: ((Long) -> Long?)? = null
    // Hyperlapse gyro stabilization: per-selected-frame correction computed
    // from the gyro trajectory (see Hyperlapse.kt), applied in the vertex
    // shader inside a fixed crop. Preview shows the same correction.
    @Volatile private var hyperlapseEnabled = false
    @Volatile private var hyperShiftX = 0f
    @Volatile private var hyperShiftY = 0f
    @Volatile private var hyperRollDeg = 0f
    // Cinematic two-stage: the scene is rendered once at canonical
    // output dimensions. The recorder always draws that sharp scene
    // (the master). The preview draws the current scene frame every
    // camera frame, GPU-blurred with the latest Selfie mask while it
    // is at most 200 ms old, sharp otherwise. It never waits for
    // inference and there is no delayed frame queue any more.
    @Volatile private var cinematicEnabled = false
    @Volatile private var cinematicInternalPass = false
    @Volatile private var cinematicFinalPass = false
    @Volatile private var cinematicIntensity = 0.45f
    @Volatile private var cinematicQuality = CinematicMath.Quality.FULL
    @Volatile private var cinematicDebugView = 0
    private val cinematicGeneration = AtomicInteger(0)
    @Volatile var cinematicFrameSink: ((CinematicFrame) -> Boolean)? = null
    @Volatile var cinematicStatsSink: ((Long) -> Unit)? = null
    @Volatile var cinematicUploadSink: ((Float) -> Unit)? = null
    @Volatile var cinematicComposeSink: ((Float) -> Unit)? = null
    @Volatile private var cinematicPreviewEffectEnabled = true
    private var maskTex = 0
    @Volatile private var cinematicSubjectCentroidX = 0.5f
    @Volatile private var cinematicSubjectCentroidY = 0.5f
    @Volatile private var cinematicDebugEnabled = false
    private var maskW = 0
    private var maskH = 0
    @Volatile private var maskReady = false
    @Volatile private var maskFrameTimestampMs = 0L
    @Volatile private var maskSubjectPresent = false
    @Volatile private var maskEffectEnabled = false
    @Volatile private var maskPeriodMs = 0f
    @Volatile private var maskRate = 0f
    @Volatile private var maskEffectStrength = 0f
    @Volatile private var maskDilateTexels = 1.5f
    @Volatile private var maskArea = 0f
    @Volatile private var maskMean = 0f
    @Volatile private var maskDiscardedUploads = 0L
    @Volatile private var cinematicShaderError: String? = null
    private var cinematicComposeMsEma = 0f
    private var cinematicPreviewLogFrames = 0L
    private var cinematicPreviewLogStartMs = 0L
    @Volatile var cinematicAnalysisReadySink: (() -> Boolean)? = null
    private var sceneTex = 0
    private var sceneFbo = 0
    private var composedTex = 0
    private var composedFbo = 0
    private var composedW = 0
    private var composedH = 0
    @Volatile private var composedReady = false
    private val blurTex = IntArray(6)
    private val blurFbo = IntArray(6)
    private var blurW = 0
    private var blurH = 0
    private var cineFrameCount = 0L
    private var lastCineFrameNs = 0L
    private var analysisTex = 0
    private var analysisFbo = 0
    private val analysisReadBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(CinematicMath.MASK_SHORT_SIDE * CinematicMath.MASK_LONG_SIDE * 4)
            .order(ByteOrder.nativeOrder())
    private val analysisFlipBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(CinematicMath.MASK_SHORT_SIDE * CinematicMath.MASK_LONG_SIDE * 4)
            .order(ByteOrder.nativeOrder())
    private val analysisRow = ByteArray(CinematicMath.MASK_LONG_SIDE * 4)
    private var analysisW = 0
    private var analysisH = 0
    private val analysisBitmapPool = ArrayDeque<android.graphics.Bitmap>()
    private var maskUploadBytes = ByteArray(0)
    private var maskUploadBuffer: ByteBuffer? = null

    private class CineProg(val id: Int) {
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val aTex = GLES20.glGetAttribLocation(id, "aTex")
        fun uniform(name: String): Int = GLES20.glGetUniformLocation(id, name)
    }
    private var cineDownProg: CineProg? = null
    private var cineKawaseProg: CineProg? = null
    private var cineComposeProg: CineProg? = null
    private var cineProgramsFailed = false
    // Video colour profile: LOG10 transforms HLG in the shader (recorder
    // always log, preview optionally through the paired Rec.709 LUT);
    // FLAT8 is already tonemapped by the HAL and only disables the extra
    // GL grading/sharpening/denoise here.
    @Volatile private var videoColorProfile = VideoColorProfile.OFF
    @Volatile private var logPreviewLut = true
    @Volatile var lastDataSpace: Int = 0
        private set
    private var currentRenderPreview = true
    private var internalColorPass = false
    private val sensorTimestamps = java.util.concurrent.ConcurrentLinkedQueue<Long>()
    private var frameSensorTimestampNs = 0L
    @Volatile var awaitingStream = false
        private set
    @Volatile private var started = false

    // ---- Denoise (spatial + motion-adaptive temporal), runs once per camera frame ----
    private class DnProg(val id: Int) {
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val aTex = GLES20.glGetAttribLocation(id, "aTex")
        val uStm = GLES20.glGetUniformLocation(id, "uStm")
        val uTex = GLES20.glGetUniformLocation(id, "uTex")
        val uPrev = GLES20.glGetUniformLocation(id, "uPrev")
        val uStep = GLES20.glGetUniformLocation(id, "uStep")
        val uSpatial = GLES20.glGetUniformLocation(id, "uSpatial")
        val uTemporal = GLES20.glGetUniformLocation(id, "uTemporal")
        val uSigma = GLES20.glGetUniformLocation(id, "uSigma")
        val uHavePrev = GLES20.glGetUniformLocation(id, "uHavePrev")
    }
    private var dnProg: DnProg? = null
    private var dnBuildFailed = false
    private val dnTex = IntArray(2)
    private val dnFbo = IntArray(2)
    private var dnW = 0
    private var dnH = 0
    private var dnCur = 0
    private var dnHavePrev = false
    /** True when [dnTex] holds the denoised version of the frame currently in the OES texture. */
    @Volatile private var dnValid = false
    @Volatile private var dnEnabled = false
    @Volatile private var dnStrength = 1f
    @Volatile private var sensorIso = 100f
    private var dnWasEnabled = false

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
            if (adaptiveHoldActive) {
                renderCurrentFrame(0L)
            } else {
                renderFrameAll()
            }
            // 120 Hz during a normal sensor switch; at the recording
            // frame rate while holding the last frame for an adaptive
            // group reconfiguration, so the encoder sees a normal
            // cadence of repeated frames, not a 120 fps burst.
            handler.postDelayed(
                this, if (adaptiveHoldActive) adaptiveHoldIntervalMs else 8L
            )
        }
    }

    /** High-frequency ticker (120 Hz) active only during fast zoom in Mode.NORMAL. */
    private val zoomSubFrameTicker = object : Runnable {
        override fun run() {
            if (!started || mode != Mode.NORMAL || !TransitionTuning.zoomInterpolationEnabled) {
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
        // Adaptive mode owns the inputs; feeding the single-source
        // surface then would render nothing, so fail loudly with null.
        if (adaptiveConfigured) return@sync null
        camW = width
        camH = height
        st?.setDefaultBufferSize(width, height)
        camSurface
    }

    // -----------------------------------------------------------------
    // Adaptive multi-source API
    //
    // Contract while adaptive sources are configured:
    // - setDisplayMag(desired total magnification) drives the GL crop
    //   of the displayed source for preview, recorder and live alike;
    //   setCameraMag/setSoftwareZoom/beginSwitch are ignored (the
    //   pipeline owns camera magnification and switching is frame-gated,
    //   with no hold/REVEAL transition).
    // - Each OES source's SurfaceTexture is latched on the GL handler
    //   for every frame, displayed or not, so producer queues never
    //   stall; each YUV source's ImageReader listener (also on the GL
    //   handler) acquires the latest image, uploads its planes and
    //   closes it immediately, displayed or not, so a switch can
    //   activate on the already-uploaded frame exactly like OES. Only
    //   the displayed source (or a source being activated) renders to
    //   the outputs; other frames are discarded after latch/upload.
    //   Uploading every YUV source costs one plane upload per source
    //   per frame (plus a chroma deinterleave); that is the price of
    //   OES-identical switch gating, keep YUV sizes preview-sized.
    // - Cinematic scene, Horizon Lock, stream look and the live passes
    //   all consume the displayed source through the normal draw path,
    //   YUV included. Denoise is the one bypass: its shader samples
    //   samplerExternalOES, so a displayed YUV source renders without
    //   denoise (dnValid stays false) instead of breaking. A source
    //   switch invalidates the cinematic mask and the denoise temporal
    //   history.
    // - Surfaces are owned by the pipeline: never release them (the
    //   YUV surface belongs to its ImageReader). Stop the Camera2
    //   session using them before reconfiguring, clearing or releasing
    //   the pipeline; teardown then closes the ImageReaders and deletes
    //   their textures on the GL thread.
    // -----------------------------------------------------------------

    private fun validateAdaptiveConfigs(
        configs: List<GlAdaptiveSourceConfig>,
        initialSourceId: String?
    ) {
        require(configs.isNotEmpty()) { "At least one adaptive source is required" }
        require(configs.size <= MAX_ADAPTIVE_SOURCES) {
            "At most $MAX_ADAPTIVE_SOURCES adaptive sources are supported"
        }
        require(configs.map { it.id }.distinct().size == configs.size) {
            "Adaptive source ids must be distinct"
        }
        for (config in configs) {
            require(config.id.isNotBlank()) { "Adaptive source id must not be blank" }
            require(config.lensFactor.isFinite() &&
                config.lensFactor in 0.05f..100f
            ) { "Adaptive lens factor out of range: ${config.lensFactor}" }
            require(config.width > 0 && config.height > 0) {
                "Adaptive source size must be positive: ${config.width}x${config.height}"
            }
            require(config.kind != GlAdaptiveSourceKind.YUV_420_888 ||
                config.yuvMaxImages in 2..3
            ) {
                "Adaptive YUV maxImages must be 2 or 3: ${config.yuvMaxImages}"
            }
        }
        require(initialSourceId == null || configs.any { it.id == initialSourceId }) {
            "Initial adaptive source not in configs: $initialSourceId"
        }
    }

    /**
     * Creates one input per config on the GL thread (OES:
     * SurfaceTexture+Surface; YUV_420_888: ImageReader+its surface,
     * starting the pipeline first if needed) and returns them
     * by source id, in config order. Blocks the caller on a latch
     * until the GL thread has created them; do not call from a thread
     * the GL thread waits on. Replaces any previous adaptive
     * configuration (old surfaces are released). Returns an empty map
     * if the pipeline is released or EGL/source creation fails, in
     * which case no adaptive sources remain configured. The initial
     * source (default: first config) is requested immediately but only
     * displayed once a recent frame from it arrives; until then the
     * first source to deliver a frame is displayed as fallback.
     */
    fun configureAdaptiveSources(
        configs: List<GlAdaptiveSourceConfig>,
        initialSourceId: String? = null
    ): Map<String, Surface> {
        validateAdaptiveConfigs(configs, initialSourceId)
        if (!thread.isAlive) return emptyMap()
        if (!ensureStarted()) return emptyMap()
        return sync { configureAdaptiveSourcesOnGl(configs, initialSourceId) }
            ?: emptyMap()
    }

    /**
     * Non-blocking [configureAdaptiveSources]; [onReady] runs on the
     * GL thread (on the caller thread only if the pipeline was already
     * released), so hand the surfaces to the Camera2 thread from there.
     */
    fun configureAdaptiveSourcesAsync(
        configs: List<GlAdaptiveSourceConfig>,
        initialSourceId: String? = null,
        onReady: (Map<String, Surface>) -> Unit
    ) {
        validateAdaptiveConfigs(configs, initialSourceId)
        configureAdaptiveSourcesAsyncInternal(configs, initialSourceId, { true }, onReady)
    }

    /** Suspend variant of [configureAdaptiveSourcesAsync] for the Camera2 engine. */
    suspend fun awaitAdaptiveSources(
        configs: List<GlAdaptiveSourceConfig>,
        initialSourceId: String? = null
    ): Map<String, Surface> {
        validateAdaptiveConfigs(configs, initialSourceId)
        return suspendCancellableCoroutine { cont ->
            configureAdaptiveSourcesAsyncInternal(
                configs, initialSourceId, { cont.isActive }
            ) { surfaces ->
                if (cont.isActive) cont.resume(surfaces)
            }
        }
    }

    private fun configureAdaptiveSourcesAsyncInternal(
        configs: List<GlAdaptiveSourceConfig>,
        initialSourceId: String?,
        shouldProceed: () -> Boolean,
        onReady: (Map<String, Surface>) -> Unit
    ) {
        if (!thread.isAlive) {
            onReady(emptyMap())
            return
        }
        handler.post {
            val result = try {
                if (!shouldProceed()) {
                    emptyMap()
                } else {
                    if (!started) {
                        initGl()
                        started = true
                    }
                    configureAdaptiveSourcesOnGl(configs, initialSourceId)
                }
            } catch (e: Throwable) {
                Log.e(tag, "adaptive configure failed", e)
                emptyMap()
            }
            try {
                onReady(result)
            } catch (e: Throwable) {
                Log.e(tag, "adaptive configure callback failed", e)
            }
        }
    }


    /**
     * Replaces one adaptive source while every other source (in
     * particular the displayed main/anchor) keeps streaming and
     * rendering. Used for concurrent pair swapping: the anchor device,
     * session and SurfaceTexture are untouched, only the partner
     * source is recreated. The new source starts hidden behind its
     * own colour proof; it is never requested by this call.
     * Returns the new source surface, or null on failure (the old
     * source is then left in place).
     */
    suspend fun awaitReplaceAdaptiveSource(
        removeSourceId: String,
        config: GlAdaptiveSourceConfig,
        keepDisplayedSourceId: String
    ): Surface? {
        validateAdaptiveConfigs(listOf(config), config.id)
        if (!thread.isAlive || !adaptiveConfigured) return null
        return suspendCancellableCoroutine { cont ->
            handler.post {
                val result = try {
                    replaceAdaptiveSourceOnGl(
                        removeSourceId, config, keepDisplayedSourceId
                    )
                } catch (e: Throwable) {
                    Log.e(tag, "adaptive source replace failed", e)
                    null
                }
                if (cont.isActive) cont.resume(result)
            }
        }
    }

    /**
     * Adds one partner source beside a proven displayed anchor
     * (anchor-only recovery -> pair) without touching the anchor
     * device/session/surface or blacking the preview.
     */
    suspend fun awaitAddAdaptiveSource(
        config: GlAdaptiveSourceConfig,
        keepDisplayedSourceId: String
    ): Surface? {
        validateAdaptiveConfigs(listOf(config), config.id)
        if (!thread.isAlive || !adaptiveConfigured) return null
        return sync {
            if (adaptiveSources.any { it.config.id == config.id } ||
                !EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context) ||
                !keepAdaptiveDisplayedOnGl(keepDisplayedSourceId)
            ) {
                null
            } else {
                val created = createAdaptiveSourceOnGl(config)
                if (created == null) {
                    null
                } else {
                    adaptiveSources.add(created)
                    adaptiveSourceIds =
                        adaptiveSources.map { it.config.id }.toSet()
                    Log.i(
                        tag,
                        "adaptive source added ${config.id} " +
                            "keptDisplayed=$keepDisplayedSourceId " +
                            "sources=$adaptiveSourceIds"
                    )
                    emitAdaptiveStatus()
                    created.surface
                }
            }
        }
    }

    /**
     * Removes one adaptive source (triple -> pair downgrade) while the
     * kept source keeps streaming/displaying. No other source, texture
     * or drawn-frame state is reset.
     */
    suspend fun awaitRemoveAdaptiveSource(
        removeSourceId: String,
        keepDisplayedSourceId: String
    ): Boolean {
        if (!thread.isAlive || !adaptiveConfigured) return false
        return suspendCancellableCoroutine { cont ->
            handler.post {
                val result = try {
                    removeAdaptiveSourceOnGl(
                        removeSourceId, keepDisplayedSourceId
                    )
                } catch (e: Throwable) {
                    Log.e(tag, "adaptive source remove failed", e)
                    false
                }
                if (cont.isActive) cont.resume(result)
            }
        }
    }

    private fun createAdaptiveSourceOnGl(
        config: GlAdaptiveSourceConfig
    ): AdaptiveSource? {
        val generation = adaptiveGeneration
        var pendingTextures = mutableListOf<Int>()
        var pendingSurfaceTexture: SurfaceTexture? = null
        var pendingImageReader: ImageReader? = null
        var pendingSurface: Surface? = null
        return try {
            val source = if (config.kind == GlAdaptiveSourceKind.YUV_420_888) {
                val yTexture = createAdaptiveTexture(GLES20.GL_TEXTURE_2D)
                pendingTextures += yTexture
                val uvTexture = createAdaptiveTexture(GLES20.GL_TEXTURE_2D)
                pendingTextures += uvTexture
                val reader = ImageReader.newInstance(
                    config.width, config.height,
                    ImageFormat.YUV_420_888, config.yuvMaxImages
                )
                pendingImageReader = reader
                AdaptiveSource(
                    config, yTexture, uvTexture, null, reader, reader.surface
                ).also { created ->
                    reader.setOnImageAvailableListener(
                        {
                            if (created.frameCallbackQueued
                                    .compareAndSet(false, true)
                            ) {
                                handler.post {
                                    created.frameCallbackQueued.set(false)
                                    onAdaptiveYuvImageAvailable(
                                        generation, config.id
                                    )
                                }
                            }
                        },
                        adaptiveListenerHandler
                    )
                }
            } else {
                val texture =
                    createAdaptiveTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
                pendingTextures += texture
                val surfaceTexture = SurfaceTexture(texture)
                pendingSurfaceTexture = surfaceTexture
                surfaceTexture.setDefaultBufferSize(config.width, config.height)
                val surface = Surface(surfaceTexture)
                pendingSurface = surface
                AdaptiveSource(
                    config, texture, 0, surfaceTexture, null, surface
                ).also { created ->
                    surfaceTexture.setOnFrameAvailableListener(
                        {
                            if (created.frameCallbackQueued
                                    .compareAndSet(false, true)
                            ) {
                                handler.post {
                                    created.frameCallbackQueued.set(false)
                                    onAdaptiveFrameAvailable(
                                        generation, config.id
                                    )
                                }
                            }
                        },
                        adaptiveListenerHandler
                    )
                }
            }
            pendingTextures = mutableListOf()
            pendingSurfaceTexture = null
            pendingImageReader = null
            pendingSurface = null
            source
        } catch (e: Throwable) {
            Log.e(tag, "adaptive source creation failed ${config.id}", e)
            try { pendingSurface?.release() } catch (_: Exception) {}
            try { pendingSurfaceTexture?.release() } catch (_: Exception) {}
            try {
                pendingImageReader?.setOnImageAvailableListener(null, handler)
            } catch (_: Exception) {}
            try { pendingImageReader?.close() } catch (_: Exception) {}
            if (pendingTextures.isNotEmpty()) {
                GLES20.glDeleteTextures(
                    pendingTextures.size, pendingTextures.toIntArray(), 0
                )
            }
            null
        }
    }

    private fun releaseOneAdaptiveSourceOnGl(source: AdaptiveSource) {
        releaseAdaptiveSourceObjects(listOf(source))
        val textures = listOf(source.texture, source.uvTexture)
            .filter { it != 0 }
        if (textures.isNotEmpty()) {
            GLES20.glDeleteTextures(textures.size, textures.toIntArray(), 0)
        }
    }

    private fun keepAdaptiveDisplayedOnGl(keepSourceId: String): Boolean {
        val keep = adaptiveSources.firstOrNull { it.config.id == keepSourceId }
            ?: return false
        // Invariant: a partner may only be removed/replaced once the
        // anchor texture actually holds a recent frame. Returning
        // true for a stale/never-uploaded anchor while the displayed
        // partner is released leaves displayedId pointing at a dead
        // source and the preview black for seconds.
        // During a swap hold the held anchor frame is what renders;
        // the anchor texture itself goes stale while its session is
        // closed. Removing/replacing the partner then must still be
        // allowed, otherwise a failed swap leaves the destination
        // source registered forever and that lens can never reopen.
        val heldAnchor = adaptiveHoldActive &&
            adaptiveHoldKeepSourceId == keepSourceId &&
            keep.uploadedFrameCount > 0L
        if (keep.greenDetected ||
            (!heldAnchor && !isAdaptiveSourceUploadedRecent(
                keep, SystemClock.elapsedRealtimeNanos()
            ))
        ) {
            Log.w(
                tag,
                "adaptive keep-displayed refused anchor=$keepSourceId " +
                    "uploaded=${keep.uploadedFrameCount} " +
                    "ageMs=${adaptiveFrameAgeMs(keep, SystemClock.elapsedRealtimeNanos())} " +
                    "green=${keep.greenDetected} displayed=$adaptiveDisplayedId"
            )
            return false
        }
        adaptiveRequestedId = keepSourceId
        adaptivePendingSinceNs = 0L
        if (adaptiveDisplayedId != keepSourceId) {
            activateAdaptiveSource(
                keep, SystemClock.elapsedRealtimeNanos(),
                requestedSwitch = false
            )
        }
        renderCurrentAdaptiveFrame()
        return adaptiveDisplayedId == keepSourceId
    }

    /**
     * Synchronously makes [sourceId] the displayed anchor if it has a
     * recent uploaded frame. Partner swap calls this before closing
     * the old partner, so the anchor is proven on screen first.
     */
    suspend fun awaitKeepAdaptiveDisplayed(sourceId: String): Boolean {
        if (!thread.isAlive || !adaptiveConfigured) return false
        return sync { keepAdaptiveDisplayedOnGl(sourceId) } ?: false
    }

    private fun replaceAdaptiveSourceOnGl(
        removeSourceId: String,
        config: GlAdaptiveSourceConfig,
        keepDisplayedSourceId: String
    ): Surface? {
        if (!adaptiveConfigured || removeSourceId == keepDisplayedSourceId) {
            return null
        }
        val old = adaptiveSources.firstOrNull { it.config.id == removeSourceId }
            ?: return null
        if (adaptiveSources.any {
                it.config.id == config.id && it.config.id != removeSourceId
            }
        ) return null
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            return null
        }
        if (!keepAdaptiveDisplayedOnGl(keepDisplayedSourceId)) return null
        val created = createAdaptiveSourceOnGl(config) ?: return null
        if (adaptiveProofSourceId == removeSourceId) {
            adaptiveProofSourceId = null
        }
        adaptiveSources.remove(old)
        adaptiveSources.add(created)
        adaptiveSourceIds = adaptiveSources.map { it.config.id }.toSet()
        releaseOneAdaptiveSourceOnGl(old)
        Log.i(
            tag,
            "adaptive source replaced $removeSourceId -> ${config.id} " +
                "keptDisplayed=$keepDisplayedSourceId " +
                "displayed=$adaptiveDisplayedId sources=$adaptiveSourceIds"
        )
        emitAdaptiveStatus()
        return created.surface
    }

    private fun removeAdaptiveSourceOnGl(
        removeSourceId: String,
        keepDisplayedSourceId: String
    ): Boolean {
        if (!adaptiveConfigured || removeSourceId == keepDisplayedSourceId) {
            return false
        }
        val old = adaptiveSources.firstOrNull { it.config.id == removeSourceId }
            ?: return false
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            return false
        }
        if (!keepAdaptiveDisplayedOnGl(keepDisplayedSourceId)) return false
        if (adaptiveProofSourceId == removeSourceId) {
            adaptiveProofSourceId = null
        }
        adaptiveSources.remove(old)
        adaptiveSourceIds = adaptiveSources.map { it.config.id }.toSet()
        releaseOneAdaptiveSourceOnGl(old)
        Log.i(
            tag,
            "adaptive source removed $removeSourceId " +
                "keptDisplayed=$keepDisplayedSourceId " +
                "displayed=$adaptiveDisplayedId sources=$adaptiveSourceIds"
        )
        emitAdaptiveStatus()
        return true
    }

    /** Surface for one configured adaptive source, or null if unknown/cleared. */
    fun adaptiveSourceSurface(sourceId: String): Surface? {
        if (!thread.isAlive) return null
        return sync {
            adaptiveSources.firstOrNull { it.config.id == sourceId }?.surface
        }
    }

    /** Snapshot of all configured adaptive surfaces by source id. */
    fun adaptiveSourceSurfaces(): Map<String, Surface> {
        if (!thread.isAlive) return emptyMap()
        return sync {
            adaptiveSources.associate { it.config.id to it.surface }
        } ?: emptyMap()
    }

    /**
     * Requests [sourceId] as the displayed source. Non-blocking: the
     * request is processed on the GL thread and returns true if the id
     * is currently configured. Activation is frame-gated: if the
     * source delivered a frame within the last 250 ms it becomes
     * displayed immediately (and renders once); otherwise the previous
     * valid source keeps rendering until the requested source's next
     * frame arrives, however long that takes. Progress and switch
     * latency are reported via [adaptiveStatusSink]/[adaptiveStatus].
     */

    /**
     * Updates a source's effective FOV factor from capture-result
     * metadata (physical crop region / zoom ratio / focal / sensor /
     * active array). GL crop then maps the stream's real FOV, so a
     * HAL-cropped ultra-wide does not jump framing at a switch.
     */
    fun setAdaptiveSourceEffectiveFactor(sourceId: String, factor: Float) {
        if (!adaptiveConfigured || !factor.isFinite() ||
            factor !in 0.05f..100f || !thread.isAlive
        ) return
        handler.post {
            val source = adaptiveSources.firstOrNull {
                it.config.id == sourceId
            } ?: return@post
            if (kotlin.math.abs(source.config.lensFactor - factor) <=
                factor * 0.01f
            ) {
                return@post
            }
            Log.i(
                tag,
                "adaptive source $sourceId effective factor " +
                    "${source.config.lensFactor} -> $factor"
            )
            source.config = source.config.copy(lensFactor = factor)
            if (adaptiveDisplayedId == sourceId) {
                renderCurrentAdaptiveFrame()
            }
            emitAdaptiveStatus()
        }
    }

    fun requestAdaptiveSource(sourceId: String): Boolean {
        if (!adaptiveConfigured || sourceId !in adaptiveSourceIds ||
            !thread.isAlive
        ) {
            return false
        }
        handler.post { requestAdaptiveSourceOnGl(sourceId) }
        return true
    }

    /**
     * Marks [sourceId] as the partner proving itself during a swap
     * (null clears it). Synchronous so the mark is in force before
     * the partner session starts streaming: its YUV frames upload
     * for colour proof even while spring zoom keeps requesting the
     * anchor, and it cannot become displayed until repeated colour
     * proof passes. The hold frame remains what renders meanwhile.
     */
    fun setAdaptiveProofSource(sourceId: String?) {
        if (!thread.isAlive) {
            adaptiveProofSourceId = sourceId
            return
        }
        sync {
            adaptiveProofSourceId = sourceId?.takeIf {
                adaptiveSources.any { source -> source.config.id == it }
            }
            Log.i(tag, "adaptive proof source=$adaptiveProofSourceId")
            Unit
        }
    }

    /**
     * Starts holding the last displayed adaptive frame while the
     * engine reconfigures camera sessions for a lens outside the
     * current partial group during recording. The held frame is
     * re-rendered to preview, recorder and live outputs at
     * [targetFps]; encoder/muxer/audio/file are never touched.
     * Returns false when there is no displayed frame to hold.
     */
    fun beginAdaptiveHold(targetFps: Int): Boolean {
        if (!adaptiveConfigured || !thread.isAlive) return false
        return sync {
            val displayed = displayedAdaptiveSource()
            if (displayed == null || displayed.uploadedFrameCount == 0L) {
                false
            } else {
                adaptiveHoldLensFactor =
                    displayed.config.lensFactor.coerceAtLeast(0.05f)
                adaptiveHoldMagAtCapture = trackMag
                // Bake a crop with up to 2x headroom into the hold
                // texture and start at the matching draw scale, so
                // the spring zoom keeps moving over the hold in
                // both directions as far as the held source FOV
                // allows. Net magnification at capture is unchanged
                // (no jump wide heading for a long tele); zooming
                // out below the held lens factor cannot widen past
                // that source's full frame.
                val cropAtCapture =
                    (trackMag / adaptiveHoldLensFactor)
                        .coerceIn(1f, MAX_ADAPTIVE_CROP_SCALE)
                adaptiveHoldScaleAtCapture =
                    cropAtCapture.coerceIn(1f, 2f)
                captureHold(cropAtCapture / adaptiveHoldScaleAtCapture)
                if (holdTex == 0) {
                    false
                } else {
                    adaptiveHoldIntervalMs =
                        (1000L / targetFps.coerceIn(1, 120)).coerceAtLeast(8L)
                    // The hold texture now freezes whatever was
                    // visible (including a crossfade composite);
                    // the old transition must not draw over it.
                    clearAdaptiveSourceTransition()
                    adaptiveHoldActive = true
                    adaptiveHoldKeepSourceId = displayed.config.id
                    mode = Mode.GAP
                    gotFirstFrame = true
                    curHold = adaptiveHoldScale()
                    curResidual = 1f
                    curBlur = 0f
                    gapStartNs = SystemClock.elapsedRealtimeNanos()
                    handler.removeCallbacks(ticker)
                    handler.post(ticker)
                    Log.i(
                        tag,
                        "adaptive hold started lens=${displayed?.config?.id} " +
                            "factor=$adaptiveHoldLensFactor fps=$targetFps"
                    )
                    true
                }
            }
        } ?: false
    }

    /**
     * Ends the recording hold and renders the now-displayed source
     * (the desired lens, whose first frame the engine waited for).
     */
    fun endAdaptiveHold() {
        if (!thread.isAlive) {
            adaptiveHoldActive = false
            return
        }
        sync {
            if (!adaptiveHoldActive) return@sync Unit
            // Colour-match the reveal before the hold ends: sample
            // the held frame and the new source over the same field
            // of view (current display zoom) while both are known.
            val revealSource = displayedAdaptiveSource()
            val revealBad = revealSource != null &&
                (revealSource.greenDetected ||
                    (revealSource.config.id == adaptiveProofSourceId &&
                        AdaptiveColourProofPolicy.evaluate(
                            revealSource.colourSamples
                        ) != AdaptiveColourVerdict.PASS))
            if (revealSource != null && !revealBad &&
                revealSource.config.id != adaptiveHoldKeepSourceId &&
                holdTex != 0
            ) {
                val oldMean = FloatArray(3)
                val newMean = FloatArray(3)
                if (meanOf(true, adaptiveHoldScale(), oldMean) &&
                    sampleAdaptiveMeanAtDisplayZoom(
                        revealSource, newMean
                    )
                ) {
                    beginAdaptiveSourceTransition(
                        oldMean.toList(), newMean.toList(),
                        fromId = adaptiveHoldKeepSourceId,
                        fromHold = true,
                        toId = revealSource.config.id,
                        nowNs = SystemClock.elapsedRealtimeNanos()
                    )
                }
            }
            adaptiveHoldActive = false
            handler.removeCallbacks(ticker)
            mode = Mode.NORMAL
            curBlur = 0f
            // A partner that became displayed under the hold without
            // repeated colour proof (or turned green) must never
            // flash on screen when the hold ends: rescue the held
            // anchor, or render nothing until fallback/original.
            val displayed = displayedAdaptiveSource()
            val displayedBad = displayed != null &&
                (displayed.greenDetected ||
                    (displayed.config.id == adaptiveProofSourceId &&
                        AdaptiveColourProofPolicy.evaluate(
                            displayed.colourSamples
                        ) != AdaptiveColourVerdict.PASS))
            if (displayedBad) {
                clearAdaptiveSourceTransition()
                val keep = adaptiveSources.firstOrNull {
                    it.config.id == adaptiveHoldKeepSourceId &&
                        !it.greenDetected && it.uploadedFrameCount > 0L
                }
                Log.w(
                    tag,
                    "adaptive hold end: displayed ${displayed?.config?.id} " +
                        "green/unproven, rescue=${keep?.config?.id}"
                )
                if (keep != null) {
                    adaptiveRequestedId = keep.config.id
                    activateAdaptiveSource(
                        keep, SystemClock.elapsedRealtimeNanos(),
                        requestedSwitch = false
                    )
                    gotFirstFrame = true
                    renderCurrentAdaptiveFrame()
                } else {
                    adaptiveDisplayedId = null
                    adaptiveRequestedId = adaptiveHoldKeepSourceId
                    gotFirstFrame = false
                }
                emitAdaptiveStatus()
            } else if (displayed == null) {
                gotFirstFrame = false
            } else {
                gotFirstFrame = true
                renderCurrentAdaptiveFrame()
            }
            adaptiveHoldKeepSourceId = null
            Log.i(tag, "adaptive hold ended displayed=$adaptiveDisplayedId")
            Unit
        }
    }

    private fun adaptiveHoldScale(): Float =
        // Relative zoom since capture, offset by the headroom baked
        // into holdTex, so pinch/spring during the gap tracks in
        // both directions until the held frame's edge.
        (trackMag / adaptiveHoldMagAtCapture.coerceAtLeast(0.01f) *
            adaptiveHoldScaleAtCapture)
            .coerceIn(1f, MAX_ADAPTIVE_CROP_SCALE)

    /**
     * Releases all adaptive sources and returns to single-source mode
     * (YUV ImageReaders are closed and their textures deleted).
     * Blocks on the GL thread like [configureAdaptiveSources]. The
     * caller must have stopped the Camera2 session feeding the
     * adaptive surfaces first, and must re-obtain [cameraSurface] and
     * rebuild its session before single-source frames render again
     * (the previous single-source frame is not redisplayed).
     */
    fun clearAdaptiveSources() {
        if (!thread.isAlive) return
        sync { clearAdaptiveSourcesOnGl(); Unit }
    }

    /** Non-blocking [clearAdaptiveSources]; [onCleared] runs on the GL thread. */
    fun clearAdaptiveSourcesAsync(onCleared: () -> Unit = {}) {
        if (!thread.isAlive) {
            onCleared()
            return
        }
        handler.post {
            try {
                clearAdaptiveSourcesOnGl()
            } catch (e: Throwable) {
                Log.e(tag, "adaptive clear failed", e)
            }
            try {
                onCleared()
            } catch (e: Throwable) {
                Log.e(tag, "adaptive clear callback failed", e)
            }
        }
    }

    /** Suspend variant of [clearAdaptiveSourcesAsync]. */
    suspend fun awaitClearAdaptiveSources() {
        suspendCancellableCoroutine { cont ->
            clearAdaptiveSourcesAsync {
                if (cont.isActive) cont.resume(Unit)
            }
        }
    }

    /**
     * Fresh adaptive snapshot, computed on the GL thread (blocking
     * latch, like the other sync APIs). After release, or if the GL
     * thread stays busy past the sync timeout, returns the last
     * emitted snapshot instead of blocking forever.
     */
    fun adaptiveStatus(): GlAdaptivePipelineStatus {
        if (!thread.isAlive) return emptyAdaptiveStatus()
        return sync { adaptiveStatusSnapshot() }
            ?: cachedAdaptiveStatus
            ?: emptyAdaptiveStatus()
    }

    private fun emptyAdaptiveStatus(): GlAdaptivePipelineStatus =
        GlAdaptivePipelineStatus(
            configured = false,
            requestedSourceId = null,
            displayedSourceId = null,
            pendingSourceId = null,
            displayedFrameAgeMs = -1L,
            displayedStale = false,
            desiredMag = trackMag,
            displayedLensFactor = null,
            cropScale = 1f,
            effectiveMag = null,
            switchCount = 0L,
            lastSwitchLatencyMs = -1L,
            lastSwitchFromId = null,
            lastSwitchToId = null,
            pendingAgeMs = 0L,
            sources = emptyList()
        )

    /**
     * One colour-proof sampling round over every configured source.
     * Samples are accumulated per source; [GlAdaptiveColourProof.passed]
     * is true only when every sensor has the repeated, advancing,
     * recent-frame samples [AdaptiveColourProofPolicy] requires and
     * none is chroma-zero green. Hidden YUV sources upload every frame
     * while the proof hold is active, so their texture is current.
     * Nothing renders to any output while sampling: the proof hold
     * gates [renderCurrentFrame], and the temporary displayed-id swap
     * inside the sampler never presents a frame.
     */
    fun adaptiveColourProof(): GlAdaptiveColourProof {
        if (!adaptiveConfigured || !thread.isAlive) {
            return GlAdaptiveColourProof(
                emptyList(), emptyList(), emptyList(), "not configured"
            )
        }
        return sync {
            val nowMs = SystemClock.elapsedRealtime()
            val passed = mutableListOf<String>()
            val green = mutableListOf<String>()
            val incomplete = mutableListOf<String>()
            val detail = StringBuilder()
            for (source in adaptiveSources) {
                sampleAdaptiveSourceColour(source, nowMs)
                when (AdaptiveColourProofPolicy.evaluate(source.colourSamples)) {
                    AdaptiveColourVerdict.PASS -> passed += source.config.id
                    AdaptiveColourVerdict.GREEN -> green += source.config.id
                    AdaptiveColourVerdict.INCOMPLETE ->
                        incomplete += source.config.id
                }
                if (detail.isNotEmpty()) detail.append(' ')
                detail.append(source.config.id)
                    .append(":samples=").append(source.colourSamples.size)
                    .append(",mean=").append(
                        source.meanRgb.joinToString(",") {
                            "%.3f".format(it)
                        }
                    )
                    .append(",dataSpace=").append(source.dataSpace)
                    .append(",ageMs=").append(
                        adaptiveFrameAgeMs(
                            source, SystemClock.elapsedRealtimeNanos()
                        )
                    )
            }
            GlAdaptiveColourProof(passed, green, incomplete, detail.toString())
        } ?: GlAdaptiveColourProof(
            emptyList(), emptyList(),
            adaptiveSourceIds.toList(), "GL thread busy"
        )
    }

    /** Legacy single-round green ids, kept for callers that only reject. */
    fun adaptiveGreenSourceIds(): List<String> =
        adaptiveColourProof().greenSourceIds

    /** Hides the adaptive group behind colour proof again. */
    fun beginAdaptiveColourProofHold() {
        if (!thread.isAlive) {
            adaptiveColourProofHold = true
            return
        }
        sync {
            adaptiveColourProofHold = true
            emitAdaptiveStatus()
            Unit
        }
    }

    /**
     * Reveals the group after colour proof passed and renders the
     * displayed source's current frame at once.
     */
    fun endAdaptiveColourProofHold() {
        if (!thread.isAlive) {
            adaptiveColourProofHold = false
            return
        }
        sync {
            adaptiveColourProofHold = false
            Log.i(
                tag,
                "adaptive colour proof passed; revealing group " +
                    "displayed=$adaptiveDisplayedId"
            )
            emitAdaptiveStatus()
            renderCurrentAdaptiveFrame()
            Unit
        }
    }

    /**
     * Samples one source's mean colour into its proof history. GL
     * thread only. A sample is recorded only on an advancing uploaded
     * frame, so repeated calls on the same latched frame cannot fake
     * the settling span. OES dataspace and transform are logged with
     * the sample: they are the evidence that distinguishes a producer
     * format/dataspace mismatch from a shader/transform error.
     */
    private fun sampleAdaptiveSourceColour(
        source: AdaptiveSource,
        nowMs: Long
    ): Boolean {
        if (source.retainedImage != null &&
            !uploadRetainedAdaptiveSource(source)
        ) {
            return false
        }
        if (source.uploadedFrameCount == 0L) return false
        if (source.lastColourProofFrameCount == source.uploadedFrameCount &&
            source.colourSamples.isNotEmpty()
        ) {
            return true
        }
        val previousDisplayed = adaptiveDisplayedId
        val previousWidth = adaptiveDisplayedWidth
        val previousHeight = adaptiveDisplayedHeight
        val previousOrientation = adaptiveDisplayedOrientation
        val mean = FloatArray(3)
        val ok = try {
            adaptiveDisplayedId = source.config.id
            adaptiveDisplayedWidth = source.config.width
            adaptiveDisplayedHeight = source.config.height
            adaptiveDisplayedOrientation = source.orientationDegrees
            meanOf(false, 1f, mean)
        } catch (e: Exception) {
            Log.w(tag, "adaptive colour sample ${source.config.id}", e)
            false
        } finally {
            adaptiveDisplayedId = previousDisplayed
            adaptiveDisplayedWidth = previousWidth
            adaptiveDisplayedHeight = previousHeight
            adaptiveDisplayedOrientation = previousOrientation
        }
        if (!ok) return false
        source.meanRgb = listOf(mean[0], mean[1], mean[2])
        source.lastColourSampleMs = nowMs
        source.lastColourProofFrameCount = source.uploadedFrameCount
        source.dataSpace = if (!source.isYuv && Build.VERSION.SDK_INT >= 33) {
            try {
                source.surfaceTexture?.dataSpace ?: 0
            } catch (_: Exception) {
                0
            }
        } else {
            0
        }
        val ageMs = adaptiveFrameAgeMs(
            source, SystemClock.elapsedRealtimeNanos()
        )
        source.colourSamples += AdaptiveColourSample(
            atMs = nowMs,
            frameCount = source.uploadedFrameCount,
            frameAgeMs = ageMs,
            red = mean[0], green = mean[1], blue = mean[2]
        )
        while (source.colourSamples.size > 8) {
            source.colourSamples.removeAt(0)
        }
        source.greenDetected = AdaptiveColourProofPolicy.isChromaZeroGreen(
            mean[0], mean[1], mean[2]
        )
        Log.i(
            tag,
            "adaptive colour sample source=${source.config.id} " +
                "kind=${source.config.kind} meanRgb=" +
                "${"%.3f".format(mean[0])},${"%.3f".format(mean[1])}," +
                "${"%.3f".format(mean[2])} dataSpace=${source.dataSpace} " +
                "frame=${source.uploadedFrameCount} ageMs=$ageMs " +
                "green=${source.greenDetected}" +
                if (source.isYuv) {
                    " yuvPath=${source.yuvUploadPath}"
                } else {
                    " transform=" + source.matrix.joinToString(",") {
                        "%.3f".format(it)
                    }
                }
        )
        return true
    }

    /**
     * Switch-time colour gate: a hidden source is sampled on its
     * fresh uploaded frame before it may become displayed, whenever
     * its last proof is older than the recheck interval. The previous
     * source keeps rendering meanwhile; a green source is never
     * activated and is reported through the status sink.
     */
    private fun adaptiveSourceColourClearedForSwitch(
        source: AdaptiveSource,
        nowMs: Long
    ): Boolean {
        if (source.greenDetected) return false
        val proofFresh = source.lastColourSampleMs > 0L &&
            nowMs - source.lastColourSampleMs <
            AdaptiveColourProofPolicy.RECHECK_INTERVAL_MS &&
            source.colourSamples.isNotEmpty()
        if (proofFresh) return true
        if (!sampleAdaptiveSourceColour(source, nowMs)) return false
        if (source.greenDetected) {
            Log.w(
                tag,
                "adaptive switch to ${source.config.id} blocked: " +
                    "chroma-zero green on fresh frame"
            )
            emitAdaptiveStatus()
            return false
        }
        return true
    }

    private fun configureAdaptiveSourcesOnGl(
        configs: List<GlAdaptiveSourceConfig>,
        initialSourceId: String?
    ): Map<String, Surface> {
        if (display == EGL14.EGL_NO_DISPLAY ||
            context == EGL14.EGL_NO_CONTEXT ||
            pbuffer == EGL14.EGL_NO_SURFACE ||
            !EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        ) {
            Log.w(tag, "adaptive configure: no current EGL context")
            return emptyMap()
        }
        releaseAdaptiveSourcesOnGl()
        adaptiveConfigured = false
        // Every new group starts hidden behind colour proof. The
        // engine releases the hold only after repeated proof on every
        // sensor; a rejected group is closed without ever rendering.
        adaptiveColourProofHold = true
        adaptiveProofSourceId = null
        adaptiveSourceIds = emptySet()
        adaptiveRequestedId = null
        adaptiveDisplayedId = null
        adaptiveDisplayedWidth = 0
        adaptiveDisplayedHeight = 0
        adaptivePendingSinceNs = 0L
        adaptiveSwitchCount = 0L
        adaptiveLastSwitchLatencyMs = -1L
        adaptiveLastSwitchFromId = null
        adaptiveLastSwitchToId = null
        adaptiveStaleReported = false
        adaptiveDrawnFrameCount = 0L
        adaptiveDrawnFpsEma = 0f
        adaptiveLastDrawnElapsedNs = 0L
        adaptiveGlFrameMsEma = 0f
        adaptiveGlFrameMsMax = 0f
        adaptiveDrawMsEma = 0f
        if (!adaptiveHoldActive) {
            mode = Mode.NORMAL
            gotFirstFrame = false
        }
        awaitingStream = false
        dnValid = false
        dnHavePrev = false
        invalidateCinematicMask()
        // Adaptive mode owns magnification: crop comes from
        // trackMag/lensFactor, never from a leftover software zoom.
        swZoom = 1f
        camMag = trackMag

        val generation = adaptiveGeneration
        val created = mutableListOf<AdaptiveSource>()
        val pendingTextures = mutableListOf<Int>()
        var pendingSurfaceTexture: SurfaceTexture? = null
        var pendingImageReader: ImageReader? = null
        var pendingSurface: Surface? = null
        try {
            for (config in configs) {
                val sourceId = config.id
                if (config.kind == GlAdaptiveSourceKind.YUV_420_888) {
                    val yTexture = createAdaptiveTexture(GLES20.GL_TEXTURE_2D)
                    pendingTextures += yTexture
                    val uvTexture = createAdaptiveTexture(GLES20.GL_TEXTURE_2D)
                    pendingTextures += uvTexture
                    val reader = ImageReader.newInstance(
                        config.width, config.height,
                        ImageFormat.YUV_420_888, config.yuvMaxImages
                    )
                    pendingImageReader = reader
                    // Surface belongs to the reader: never release it
                    // separately, close() owns it.
                    val source = AdaptiveSource(
                        config, yTexture, uvTexture, null, reader,
                        reader.surface
                    )
                    reader.setOnImageAvailableListener(
                        {
                            if (source.frameCallbackQueued
                                    .compareAndSet(false, true)
                            ) {
                                handler.post {
                                    source.frameCallbackQueued.set(false)
                                    onAdaptiveYuvImageAvailable(
                                        generation, sourceId
                                    )
                                }
                            }
                        },
                        adaptiveListenerHandler
                    )
                    created += source
                } else {
                    val texture =
                        createAdaptiveTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
                    pendingTextures += texture
                    val surfaceTexture = SurfaceTexture(texture)
                    pendingSurfaceTexture = surfaceTexture
                    surfaceTexture.setDefaultBufferSize(
                        config.width, config.height
                    )
                    val surface = Surface(surfaceTexture)
                    pendingSurface = surface
                    val source = AdaptiveSource(
                        config, texture, 0, surfaceTexture, null, surface
                    )
                    surfaceTexture.setOnFrameAvailableListener(
                        {
                            if (source.frameCallbackQueued
                                    .compareAndSet(false, true)
                            ) {
                                handler.post {
                                    source.frameCallbackQueued.set(false)
                                    onAdaptiveFrameAvailable(
                                        generation, sourceId
                                    )
                                }
                            }
                        },
                        adaptiveListenerHandler
                    )
                    created += source
                }
                pendingTextures.clear()
                pendingSurfaceTexture = null
                pendingImageReader = null
                pendingSurface = null
            }
        } catch (e: Throwable) {
            Log.e(tag, "adaptive source creation failed; rolled back", e)
            try { pendingSurface?.release() } catch (_: Exception) {}
            try { pendingSurfaceTexture?.release() } catch (_: Exception) {}
            try {
                pendingImageReader?.setOnImageAvailableListener(null, handler)
            } catch (_: Exception) {}
            try { pendingImageReader?.close() } catch (_: Exception) {}
            val textures = created.flatMap {
                listOf(it.texture, it.uvTexture)
            }.filter { it != 0 } + pendingTextures
            releaseAdaptiveSourceObjects(created)
            if (textures.isNotEmpty()) {
                GLES20.glDeleteTextures(
                    textures.size, textures.toIntArray(), 0
                )
            }
            adaptiveGeneration++
            emitAdaptiveStatus()
            return emptyMap()
        }

        adaptiveSources.clear()
        adaptiveSources.addAll(created)
        adaptiveSourceIds = configs.map { it.id }.toSet()
        adaptiveRequestedId = initialSourceId ?: configs.first().id
        adaptivePendingSinceNs = SystemClock.elapsedRealtimeNanos()
        adaptiveConfigured = true
        handler.removeCallbacks(adaptiveWatchdog)
        handler.postDelayed(adaptiveWatchdog, ADAPTIVE_WATCHDOG_MS)
        Log.i(
            tag,
            "adaptive sources configured: " +
                configs.joinToString {
                    "${it.id}@${it.lensFactor}x ${it.width}x${it.height} ${it.kind}"
                } +
                " initial=$adaptiveRequestedId"
        )
        emitAdaptiveStatus()
        return created.associate { it.config.id to it.surface }
    }

    /** One LINEAR/CLAMP texture of [target]; GL thread, EGL current. */
    private fun createAdaptiveTexture(target: Int): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        check(t[0] != 0) { "glGenTextures returned 0" }
        GLES20.glBindTexture(target, t[0])
        GLES20.glTexParameteri(
            target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        return t[0]
    }

    private fun clearAdaptiveSourcesOnGl() {
        if (!adaptiveConfigured && adaptiveSources.isEmpty()) return
        releaseAdaptiveSourcesOnGl()
        adaptiveConfigured = false
        adaptiveColourProofHold = false
        adaptiveProofSourceId = null
        adaptiveSourceIds = emptySet()
        adaptiveRequestedId = null
        adaptiveDisplayedId = null
        adaptiveDisplayedWidth = 0
        adaptiveDisplayedHeight = 0
        adaptivePendingSinceNs = 0L
        adaptiveStaleReported = false
        if (!adaptiveHoldActive) {
            mode = Mode.NORMAL
            gotFirstFrame = false
        }
        awaitingStream = false
        dnValid = false
        dnHavePrev = false
        invalidateCinematicMask()
        emitAdaptiveStatus()
    }

    /**
     * Releases every adaptive source (SurfaceTexture/Surface or
     * ImageReader, plus textures). GL thread only; the caller must
     * have stopped the Camera2 session feeding the surfaces first.
     * Listeners are detached and the generation bumped before closing,
     * so a queued callback can never acquire from a closed reader.
     */
    private fun releaseAdaptiveSourcesOnGl() {
        clearAdaptiveSourceTransition()
        handler.removeCallbacks(adaptiveWatchdog)
        adaptiveGeneration++
        if (adaptiveSources.isEmpty()) return
        val sources = adaptiveSources.toList()
        adaptiveSources.clear()
        releaseAdaptiveSourceObjects(sources)
        if (display != EGL14.EGL_NO_DISPLAY &&
            context != EGL14.EGL_NO_CONTEXT &&
            pbuffer != EGL14.EGL_NO_SURFACE &&
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        ) {
            val textures = sources.flatMap {
                listOf(it.texture, it.uvTexture)
            }.filter { it != 0 }
            if (textures.isNotEmpty()) {
                GLES20.glDeleteTextures(textures.size, textures.toIntArray(), 0)
            }
        }
    }

    private fun releaseAdaptiveSourceObjects(sources: List<AdaptiveSource>) {
        for (source in sources) {
            closeRetainedAdaptiveImage(source)
            if (source.isYuv) {
                // Detach first, then close: queued images are discarded
                // by close(), the surface dies with the reader.
                try {
                    source.imageReader?.setOnImageAvailableListener(
                        null, handler
                    )
                } catch (_: Exception) {}
                try { source.imageReader?.close() } catch (_: Exception) {}
            } else {
                try {
                    source.surfaceTexture?.setOnFrameAvailableListener(
                        null, handler
                    )
                } catch (_: Exception) {}
                try { source.surfaceTexture?.release() } catch (_: Exception) {}
                try { source.surface.release() } catch (_: Exception) {}
            }
        }
    }


    private fun closeRetainedAdaptiveImage(source: AdaptiveSource) {
        try { source.retainedImage?.close() } catch (_: Exception) {}
        source.retainedImage = null
        source.retainedArrivalElapsedNs = 0L
    }

    /**
     * Uploads the retained latest hidden YUV frame (switch, watchdog
     * rescue, colour proof). GL thread; makes EGL current itself.
     * Returns false when there is nothing retained or upload failed;
     * the retained image is closed either way once attempted.
     */
    private fun uploadRetainedAdaptiveSource(source: AdaptiveSource): Boolean {
        val image = source.retainedImage ?: return false
        source.retainedImage = null
        source.retainedArrivalElapsedNs = 0L
        return try {
            if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
                Log.w(tag, "adaptive retained upload: eglMakeCurrent failed")
                false
            } else {
                uploadYuvImage(source, image)
            }
        } catch (e: Exception) {
            Log.w(tag, "adaptive retained upload ${source.config.id}", e)
            false
        } finally {
            try { image.close() } catch (_: Exception) {}
        }
    }

    /** True while [source] is the swap partner still proving colour. */
    private fun adaptiveProofPending(source: AdaptiveSource): Boolean =
        source.config.id == adaptiveProofSourceId &&
            AdaptiveColourProofPolicy.evaluate(source.colourSamples) !=
                AdaptiveColourVerdict.PASS

    private fun requestAdaptiveSourceOnGl(sourceId: String) {
        if (!adaptiveConfigured || !started) return
        val source = adaptiveSources.firstOrNull { it.config.id == sourceId }
            ?: return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        if (adaptiveDisplayedId == sourceId) {
            adaptiveRequestedId = sourceId
            adaptivePendingSinceNs = 0L
            emitAdaptiveStatus(nowNs)
            return
        }
        if (adaptiveRequestedId != sourceId) {
            adaptiveRequestedId = sourceId
            adaptivePendingSinceNs = nowNs
        }
        if (isAdaptiveSourceUploadedRecent(source, nowNs)) {
            if (source.uploadedFrameCount > 0L &&
                !adaptiveProofPending(source) &&
                adaptiveSourceColourClearedForSwitch(
                    source, SystemClock.elapsedRealtime()
                )
            ) {
                activateAdaptiveSource(source, nowNs, requestedSwitch = true)
                renderCurrentAdaptiveFrame()
            } else {
                emitAdaptiveStatus(nowNs)
            }
        } else {
            // Keep rendering the previous valid source; activation
            // happens on this source's next frame (see frame handler).
            emitAdaptiveStatus(nowNs)
        }
    }

    private fun displayedAdaptiveSource(): AdaptiveSource? =
        if (!adaptiveConfigured) null
        else adaptiveSources.firstOrNull { it.config.id == adaptiveDisplayedId }

    private fun adaptiveFrameAgeMs(source: AdaptiveSource, nowNs: Long): Long =
        if (source.lastFrameArrivalElapsedNs <= 0L) -1L
        else (nowNs - source.lastFrameArrivalElapsedNs) / 1_000_000L

    /**
     * Sensor-timestamp age, only when the timestamp is plausibly in
     * the elapsed-realtime domain (REALTIME HALs). Arrival age alone
     * can read 20 ms while the HAL queue holds a much older frame;
     * this is the glass-to-glass evidence. -1 when not comparable.
     */
    private fun adaptiveSensorAgeMs(
        source: AdaptiveSource,
        nowNs: Long
    ): Long {
        val ts = source.lastFrameTimestampNs
        if (ts <= 0L || ts > nowNs) return -1L
        val ageMs = (nowNs - ts) / 1_000_000L
        return if (ageMs in 0..5_000L) ageMs else -1L
    }

    private fun isAdaptiveSourceRecent(source: AdaptiveSource, nowNs: Long): Boolean {
        val ageMs = adaptiveFrameAgeMs(source, nowNs)
        return ageMs in 0..ADAPTIVE_RECENT_FRAME_MS
    }

    /** Texture actually holds a recent frame (not just a received one). */
    private fun isAdaptiveSourceUploadedRecent(
        source: AdaptiveSource,
        nowNs: Long
    ): Boolean {
        if (source.uploadedFrameCount == 0L ||
            source.lastUploadedArrivalElapsedNs <= 0L
        ) return false
        val ageMs =
            (nowNs - source.lastUploadedArrivalElapsedNs) / 1_000_000L
        return ageMs in 0..ADAPTIVE_RECENT_FRAME_MS
    }

    /**
     * Fallback choice among recent sources: the largest lens factor at
     * or below the desired magnification (least GL crop), otherwise
     * the smallest factor above it (shown uncropped).
     */
    private fun bestAdaptiveSource(
        candidates: List<AdaptiveSource>,
        nowNs: Long
    ): AdaptiveSource? {
        val recent = candidates.filter { isAdaptiveSourceRecent(it, nowNs) }
        if (recent.isEmpty()) return null
        return recent.filter { it.config.lensFactor <= trackMag }
            .maxByOrNull { it.config.lensFactor }
            ?: recent.minByOrNull { it.config.lensFactor }
    }

    private fun activateAdaptiveSource(
        source: AdaptiveSource,
        nowNs: Long,
        requestedSwitch: Boolean
    ): Boolean {
        if (adaptiveDisplayedId == source.config.id) return false
        val previousId = adaptiveDisplayedId
        val previousSource = displayedAdaptiveSource()
        // Visible in-pair source change: colour-match old/new over
        // the same field of view before the displayed id moves.
        // Hidden proof/hold activations are not visible changes;
        // the hold reveal samples hold/new in endAdaptiveHold.
        var transitionOldMean: List<Float>? = null
        var transitionNewMean: List<Float>? = null
        if (previousSource != null &&
            previousSource.config.id != source.config.id &&
            !adaptiveHoldActive && !adaptiveColourProofHold &&
            previousSource.uploadedFrameCount > 0L &&
            source.uploadedFrameCount > 0L &&
            !previousSource.greenDetected && !source.greenDetected
        ) {
            val oldMean = FloatArray(3)
            val newMean = FloatArray(3)
            if (sampleAdaptiveMeanAtDisplayZoom(previousSource, oldMean) &&
                sampleAdaptiveMeanAtDisplayZoom(source, newMean)
            ) {
                transitionOldMean = oldMean.toList()
                transitionNewMean = newMean.toList()
            }
        }
        adaptiveDisplayedId = source.config.id
        adaptiveDisplayedWidth = source.config.width
        adaptiveDisplayedHeight = source.config.height
        adaptiveDisplayedOrientation = source.orientationDegrees
        gotFirstFrame = source.uploadedFrameCount > 0L
        // Temporal denoise history and the cinematic mask belong to the
        // previous source's framing; never apply them to the new one.
        dnHavePrev = false
        dnValid = false
        invalidateCinematicMask()
        camMag = trackMag
        adaptiveSwitchCount++
        adaptiveLastSwitchFromId = previousId
        adaptiveLastSwitchToId = source.config.id
        if (requestedSwitch) {
            if (adaptivePendingSinceNs > 0L) {
                adaptiveLastSwitchLatencyMs =
                    (nowNs - adaptivePendingSinceNs) / 1_000_000L
            }
            adaptivePendingSinceNs = 0L
        }
        adaptiveStaleReported = false
        if (transitionOldMean != null && transitionNewMean != null) {
            beginAdaptiveSourceTransition(
                transitionOldMean, transitionNewMean,
                fromId = previousId, fromHold = false,
                toId = source.config.id, nowNs = nowNs
            )
        }
        Log.i(
            tag,
            "adaptive source displayed: $previousId -> ${source.config.id} " +
                "factor=${source.config.lensFactor} desiredMag=$trackMag " +
                "requested=$requestedSwitch " +
                "latencyMs=$adaptiveLastSwitchLatencyMs"
        )
        emitAdaptiveStatus(nowNs)
        return true
    }

    /** Renders the displayed source's latest latched frame to all outputs once. */
    private fun renderCurrentAdaptiveFrame() {
        val active = displayedAdaptiveSource() ?: return
        if (!gotFirstFrame || active.uploadedFrameCount == 0L) return
        frameSensorTimestampNs = active.lastFrameTimestampNs
        renderCurrentFrame(frameSensorTimestampNs)
    }

    private fun adaptiveStatusSnapshot(
        nowNs: Long = SystemClock.elapsedRealtimeNanos()
    ): GlAdaptivePipelineStatus {
        val displayed = displayedAdaptiveSource()
        val displayedAgeMs = displayed?.let { adaptiveFrameAgeMs(it, nowNs) } ?: -1L
        val cropScale = displayed?.let {
            (trackMag / it.config.lensFactor).coerceIn(1f, MAX_ADAPTIVE_CROP_SCALE)
        } ?: 1f
        val pendingId = adaptiveRequestedId?.takeIf { it != adaptiveDisplayedId }
        val status = GlAdaptivePipelineStatus(
            configured = adaptiveConfigured,
            requestedSourceId = adaptiveRequestedId,
            displayedSourceId = adaptiveDisplayedId,
            pendingSourceId = pendingId,
            displayedFrameAgeMs = displayedAgeMs,
            displayedStale = displayed != null &&
                displayedAgeMs > ADAPTIVE_RECENT_FRAME_MS,
            desiredMag = trackMag,
            displayedLensFactor = displayed?.config?.lensFactor,
            cropScale = cropScale,
            effectiveMag = displayed?.let { it.config.lensFactor * cropScale },
            switchCount = adaptiveSwitchCount,
            lastSwitchLatencyMs = adaptiveLastSwitchLatencyMs,
            lastSwitchFromId = adaptiveLastSwitchFromId,
            lastSwitchToId = adaptiveLastSwitchToId,
            pendingAgeMs = if (pendingId != null && adaptivePendingSinceNs > 0L) {
                (nowNs - adaptivePendingSinceNs) / 1_000_000L
            } else {
                0L
            },
            drawnFrameCount = adaptiveDrawnFrameCount,
            drawnFps = if (displayedAgeMs in 0..1_000L) {
                adaptiveDrawnFpsEma
            } else {
                0f
            },
            glFrameMsEma = adaptiveDrawMsEma +
                (displayed?.uploadMsEma ?: 0f),
            glFrameMsMax = adaptiveGlFrameMsMax,
            drawMsEma = adaptiveDrawMsEma,
            displayedSensorTimestampNs =
                displayed?.lastFrameTimestampNs ?: 0L,
            colourProofHold = adaptiveColourProofHold,
            greenSourceIds = adaptiveSources
                .filter { it.greenDetected }.map { it.config.id },
            sources = adaptiveSources.map { source ->
                val ageMs = adaptiveFrameAgeMs(source, nowNs)
                GlAdaptiveSourceStatus(
                    id = source.config.id,
                    lensFactor = source.config.lensFactor,
                    sensorOrientationDegrees = source.orientationDegrees,
                    width = source.config.width,
                    height = source.config.height,
                    frameCount = source.frameCount,
                    fps = if (ageMs in 0..1_000L) source.fpsEma else 0f,
                    lastFrameTimestampNs = source.lastFrameTimestampNs,
                    lastFrameArrivalElapsedNs = source.lastFrameArrivalElapsedNs,
                    frameAgeMs = ageMs,
                    recent = ageMs in 0..ADAPTIVE_RECENT_FRAME_MS,
                    displayed = source.config.id == adaptiveDisplayedId,
                    requested = source.config.id == adaptiveRequestedId,
                    kind = source.config.kind,
                    receivedFrameCount = source.frameCount,
                    uploadedFrameCount = source.uploadedFrameCount,
                    hiddenDroppedFrameCount = source.hiddenDroppedFrameCount,
                    retainedFrameAgeMs =
                        if (source.retainedImage != null &&
                            source.retainedArrivalElapsedNs > 0L
                        ) {
                            (nowNs - source.retainedArrivalElapsedNs) /
                                1_000_000L
                        } else {
                            -1L
                        },
                    uploadMsEma = source.uploadMsEma,
                    uploadMsMax = source.uploadMsMax,
                    yuvUploadPath = source.yuvUploadPath,
                    meanRgb = source.meanRgb,
                    dataSpace = source.dataSpace,
                    sensorAgeMs = adaptiveSensorAgeMs(source, nowNs),
                    colourProofSamples = source.colourSamples.size,
                    greenDetected = source.greenDetected
                )
            }
        )
        cachedAdaptiveStatus = status
        return status
    }

    private fun emitAdaptiveStatus(
        nowNs: Long = SystemClock.elapsedRealtimeNanos()
    ) {
        adaptiveLastStatusEmitNs = nowNs
        val status = adaptiveStatusSnapshot(nowNs)
        val sink = adaptiveStatusSink ?: return
        try {
            sink(status)
        } catch (e: Throwable) {
            Log.w(tag, "adaptive status sink failed", e)
        }
    }

    fun setStreamFrameSink(sink: ((VideoFrame) -> Unit)?) {
        streamFrameSink = sink
    }

    /** Upright dimensions of the frame the LIVE pipeline currently produces. */
    fun liveOutputDimensions(): Pair<Int, Int> =
        if (adaptiveConfigured && adaptiveDisplayedWidth > 0) {
            streamBufferDimensions(
                adaptiveDisplayedWidth, adaptiveDisplayedHeight,
                streamRotationDegrees()
            )
        } else {
            streamBufferDimensions(camW, camH, streamRotationDegrees())
        }

    /**
     * Surface of the H.264 encoder used by the USB (ADB) LIVE transport. Every camera frame is
     * rendered into it once, with the same stream look as the WebRTC path.
     */
    fun setLiveEncoderSurface(surface: Surface?) {
        sync {
            destroyWindow(liveEncoderEgl)
            liveEncoderEgl = EGL14.EGL_NO_SURFACE
            liveEncoderW = 0
            liveEncoderH = 0
            lastLiveEncoderPtsNs = 0L
            if (surface != null && surface.isValid) {
                liveEncoderEgl = createWindow(surface)
                liveEncoderW = querySize(liveEncoderEgl, EGL14.EGL_WIDTH)
                liveEncoderH = querySize(liveEncoderEgl, EGL14.EGL_HEIGHT)
            }
            Unit
        }
    }

    fun setDisplayMag(m: Float) {
        val safe = m.coerceAtLeast(0.05f)
        if (adaptiveConfigured) {
            // Desired total magnification; the displayed source is
            // cropped by safe/lensFactor in drawLive. Keep camMag in
            // sync so sharpening and the no-interpolation path (which
            // derives smoothRenderMag from camMag) see the same total.
            if (abs(safe - trackMag) > trackMag * 0.03f) {
                invalidateCinematicMask()
            }
            camMag = safe
            // No sub-frame zoom interpolation in adaptive mode: the
            // MainActivity spring already animates display zoom, and
            // the 120 Hz ticker re-rendered stale frames on the GL
            // handler ahead of new YUV frames, adding preview delay.
            smoothRenderMag = safe
            if (zoomSubFrameRunning) {
                zoomSubFrameRunning = false
                handler.removeCallbacks(zoomSubFrameTicker)
            }
        }
        trackMag = safe
        if (!TransitionTuning.zoomInterpolationEnabled) {
            smoothRenderMag = safe
            return
        }
        if (started && mode == Mode.NORMAL && !zoomSubFrameRunning && abs(safe - smoothRenderMag) > 0.002f) {
            zoomSubFrameRunning = true
            lastSubFrameTickNs = SystemClock.elapsedRealtimeNanos()
            handler.post(zoomSubFrameTicker)
        }
    }

    /** The camera zooms by itself (logical camera): no synthetic scaling on top, or the picture shakes. */
    @Volatile var nativeZoom = false

    // ---- Horizon Lock (separate video mode): counter-rotate the frame in the
    // vertex shader so the horizon stays level, pre-cropped by a FIXED scale
    // computed once for the maximum correction angle and the output aspect.
    // The crop must never follow the current roll: a per-frame crop made the
    // zoom pump in and out while rotating (1.8.0 field report). Only the
    // counter-rotation moves. Preview and recorder go through the same
    // renderTo() pass with the same frame aspect, so both match. The hold
    // texture is captured unrotated and rotated when drawn; the colour-match
    // statistics and the LIVE stream passes never apply it.
    @Volatile private var horizonEnabled = false
    @Volatile private var horizonMaxRollDeg = HorizonMath.MAX_ROLL_DEG
    @Volatile private var horizonTargetRollDeg = 0f
    private var horizonSmoothedRollDeg = 0f
    private var lastHorizonTickNs = 0L
    // Cached fixed crop and the (aspect, maxRoll) it was computed for; the GL
    // thread recomputes it only when one of those actually changes.
    private var horizonFixedCrop = 1f
    private var horizonFixedCropAspect = 0f
    private var horizonFixedCropMaxRollDeg = -1f

    fun setHorizonLock(enabled: Boolean, maxRollDeg: Float) {
        horizonMaxRollDeg = maxRollDeg.coerceIn(0f, HorizonMath.FULL_ROLL_DEG)
        horizonEnabled = enabled
        if (!enabled) {
            horizonTargetRollDeg = 0f
            horizonSmoothedRollDeg = 0f
            lastHorizonTickNs = 0L
        }
    }

    /** Locked pre-crop scale for this aspect/max-angle; constant across roll. */
    private fun horizonCropFor(aspect: Float): Float {
        if (!horizonEnabled) return 1f
        val maxRoll = horizonMaxRollDeg
        if (aspect != horizonFixedCropAspect || maxRoll != horizonFixedCropMaxRollDeg) {
            horizonFixedCropAspect = aspect
            horizonFixedCropMaxRollDeg = maxRoll
            horizonFixedCrop = HorizonMath.fixedCropScaleForAspect(aspect, maxRoll)
        }
        return horizonFixedCrop
    }

    /** Latest clockwise roll from the sensor tracker; smoothed on the GL thread. */
    fun setHorizonRoll(rollDeg: Float) {
        horizonTargetRollDeg = HorizonMath.clampRoll(rollDeg, horizonMaxRollDeg)
    }

    val horizonRollDeg: Float get() = horizonSmoothedRollDeg

    fun setSoftwareZoom(z: Float) {
        // Adaptive crop already reaches the desired magnification;
        // an extra software zoom would double-crop every output.
        if (adaptiveConfigured) return
        // Proportional crop beyond the most zoomed sensor can exceed
        // the old 4x cap (derived HAL ceiling / lens factor).
        val next = z.coerceIn(1f, 16f)
        if (kotlin.math.abs(next - swZoom) > swZoom * 0.03f) {
            invalidateCinematicMask()
        }
        swZoom = next
    }
    val softwareZoom: Float get() = swZoom

    fun setCameraMag(m: Float) {
        // In adaptive mode camMag mirrors the desired total
        // magnification (see setDisplayMag); per-source lens factors
        // come from GlAdaptiveSourceConfig, not from here.
        if (adaptiveConfigured) return
        val next = m.coerceAtLeast(0.05f)
        if (kotlin.math.abs(next - camMag) > camMag * 0.03f) {
            invalidateCinematicMask()
        }
        camMag = next
        if (!TransitionTuning.zoomInterpolationEnabled) {
            smoothRenderMag = camMag
        }
    }

    fun setSensorOrientation(degrees: Int) {
        // Adaptive sources carry their own sensor orientation in
        // GlAdaptiveSourceConfig; the global value is single-source only.
        if (adaptiveConfigured) return
        sync {
            if (sensorOrientation != degrees) invalidateCinematicMask()
            sensorOrientation = degrees
            dnHavePrev = false
            Unit
        }
    }
    fun setDisplayRotation(degrees: Int) {
        sync {
            val next = ((degrees % 360) + 360) % 360
            if (displayRotationDegrees != next) invalidateCinematicMask()
            displayRotationDegrees = next
            dnHavePrev = false
            Unit
        }
    }

    /**
     * Drops the current mask and rejects in-flight results from the old
     * scene. Called on lens/front/rotation/zoom changes so a cut-out from
     * the previous framing is never applied to the new one.
     */
    private fun invalidateCinematicMask() {
        cinematicGeneration.incrementAndGet()
        maskReady = false
        composedReady = false
        maskEffectStrength = 0f
        maskSubjectPresent = false
    }

    /** Turns the video denoise on/off (live). [strength] 1.0 = default (0.6 light .. 1.4 strong). */
    fun setDenoise(enabled: Boolean, strength: Float) {
        dnStrength = strength.coerceIn(0.3f, 2f)
        dnEnabled = enabled
        if (!enabled) dnValid = false
    }

    fun setVideoColorProfile(profile: VideoColorProfile, previewLut: Boolean) {
        videoColorProfile = profile
        logPreviewLut = previewLut
        if (profile != VideoColorProfile.OFF) dnValid = false
    }

    val activeVideoColorProfile: VideoColorProfile get() = videoColorProfile

    /** True only when the camera really delivered a BT.2020 HLG stream. */
    fun dataSpaceIsHlg(): Boolean {
        // DataSpace accessors require API 33; LOG10/HLG is API 33+ only.
        if (android.os.Build.VERSION.SDK_INT <
            android.os.Build.VERSION_CODES.TIRAMISU
        ) return false
        val ds = lastDataSpace
        return DataSpace.getStandard(ds) == DataSpace.STANDARD_BT2020 &&
            DataSpace.getTransfer(ds) == DataSpace.TRANSFER_HLG
    }

    /** Latest ISO reported by the camera: noise level (and so denoise strength) follows it. */
    fun setSensorIso(iso: Int) {
        if (iso > 0) sensorIso = iso.toFloat()
    }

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

    fun setTimelapseGate(gate: ((Long) -> Long?)?) {
        timelapseGate = gate
        if (gate == null) sensorTimestamps.clear()
    }

    fun setHyperlapseStabilization(enabled: Boolean) {
        hyperlapseEnabled = enabled
        if (!enabled) {
            hyperShiftX = 0f
            hyperShiftY = 0f
            hyperRollDeg = 0f
        }
    }

    /** Correction for the next selected frame; set from the gate callback. */
    fun setHyperlapseCorrection(correction: HyperlapseCorrection) {
        hyperShiftX = correction.shiftX
        hyperShiftY = correction.shiftY
        hyperRollDeg = correction.rollDeg
    }

    fun setCinematic(
        enabled: Boolean,
        intensity: Float,
        previewEffectEnabled: Boolean = true
    ) {
        cinematicEnabled = enabled
        cinematicIntensity = intensity.coerceIn(0f, 1f)
        cinematicPreviewEffectEnabled = previewEffectEnabled
        if (!previewEffectEnabled) composedReady = false
        if (!enabled) {
            maskReady = false
            composedReady = false
                maskEffectStrength = 0f
            if (started) handler.post { releaseCinematicResources() }
        }
    }

    fun setCinematicQuality(quality: CinematicMath.Quality) {
        cinematicQuality = quality
    }

    /**
     * Cinematic debug views (Settings toggle, works in release):
     * 0 off, 1 mask, 2 overlay, 3 depth, 4 CoC, 5 chosen subject.
     */
    fun setCinematicDebugView(view: Int) {
        cinematicDebugView = view.coerceIn(0, 5)
    }

    fun setCinematicDebugEnabled(enabled: Boolean) {
        cinematicDebugEnabled = enabled
    }

    /**
     * Uploads the newest Selfie mask on the GL thread. Composition
     * happens per camera frame in [runCinematicPasses] from the
     * current scene; this only refreshes the latest-mask texture.
     * Masks from an old generation (lens/rotation/zoom change) are
     * discarded and counted, never applied to the new framing.
     */
    fun uploadCinematicMask(update: CinematicMaskUpdate) {
        val width = update.width
        val height = update.height
        if (width <= 0 || height <= 0 || update.mask.size < width * height) {
            maskDiscardedUploads++
            Log.w(
                tag,
                "cinematic preview mask discarded: bad size ${width}x$height " +
                    "discarded=$maskDiscardedUploads composedReady=$composedReady"
            )
            return
        }
        handler.post {
            if (!started || !cinematicEnabled ||
                update.generation != cinematicGeneration.get()
            ) {
                maskDiscardedUploads++
                Log.w(
                    tag,
                    "cinematic preview mask discarded: stale generation " +
                        "update=${update.generation} current=" +
                        "${cinematicGeneration.get()} subject=" +
                        "${update.subjectPresent} area=${update.stats.subjectArea} " +
                        "discarded=$maskDiscardedUploads " +
                        "composedReady=$composedReady"
                )
                return@post
            }
            val uploadStart = SystemClock.elapsedRealtimeNanos()
            try {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                if (maskTex == 0) {
                    val t = IntArray(1)
                    GLES20.glGenTextures(1, t, 0)
                    maskTex = t[0]
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                }
                if (maskUploadBytes.size != width * height * 4) {
                    maskUploadBytes = ByteArray(width * height * 4)
                    maskUploadBuffer = ByteBuffer.allocateDirect(width * height * 4)
                        .order(ByteOrder.nativeOrder())
                }
                // Mask rows are top-first (bitmap order); GL v=0 is the
                // first uploaded row and output vUv.y=0 is frame bottom.
                // Preview packs matte only: CoC plane is full blur,
                // foreground/depth planes are zero (offline only).
                CinematicMath.packedMaskToGlBytes(
                    update.mask, null, null, null, width, height
                ).copyInto(maskUploadBytes)
                val buf = maskUploadBuffer ?: return@post
                buf.clear()
                buf.put(maskUploadBytes).position(0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
                if (maskW == width && maskH == height) {
                    GLES20.glTexSubImage2D(
                        GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
                    )
                } else {
                    // Internal format must match the RGBA upload in
                    // GLES2. GL_LUMINANCE here was GL_INVALID_OPERATION:
                    // the mask texture stayed incomplete/black, so the
                    // preview showed no effect at all (2026-12-30).
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf
                    )
                }
                val glError = GLES20.glGetError()
                if (glError != GLES20.GL_NO_ERROR) {
                    cinematicShaderError = "mask upload glError=0x" +
                        glError.toString(16)
                    maskReady = false
                    composedReady = false
                    Log.w(
                        tag,
                        "cinematic preview mask upload GL error " +
                            "0x${glError.toString(16)} subject=" +
                            "${update.subjectPresent} area=" +
                            "${update.stats.subjectArea} composedReady=false"
                    )
                    return@post
                }
                cinematicSubjectCentroidX = update.stats.subjectCentroidX
                // Stats centroid is top-down; GL vUv.y=0 is bottom.
                cinematicSubjectCentroidY = 1f - update.stats.subjectCentroidY
                maskW = width
                maskH = height
                maskFrameTimestampMs = update.frameTimestampMs
                maskSubjectPresent = update.subjectPresent
                maskEffectEnabled = update.effectEnabled
                maskPeriodMs = update.stats.maskPeriodMs
                maskRate = update.stats.maskUpdatesPerSec
                maskEffectStrength = update.effectStrength
                maskDilateTexels = update.dilateTexels
                maskArea = update.stats.subjectArea
                maskMean = update.stats.subjectMean
                maskReady = true
            } catch (e: Exception) {
                cinematicShaderError = e.message ?: e.javaClass.simpleName
                Log.w(tag, "cinematic mask upload failed", e)
            } finally {
                cinematicUploadSink?.invoke(
                    (SystemClock.elapsedRealtimeNanos() - uploadStart) / 1_000_000f
                )
            }
        }
    }

    /** Deletes every Cinematic GL resource; called on mode exit/teardown. */
    private fun releaseCinematicResources() {
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT) return
        try {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            fun deleteTex(tex: Int) {
                if (tex != 0) GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
            }
            fun deleteFbo(fbo: Int) {
                if (fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
            }
            deleteTex(maskTex); maskTex = 0; maskW = 0; maskH = 0
            deleteTex(sceneTex); sceneTex = 0
            deleteFbo(sceneFbo); sceneFbo = 0
            deleteTex(composedTex); composedTex = 0
            deleteFbo(composedFbo); composedFbo = 0
            for (i in blurTex.indices) {
                deleteTex(blurTex[i]); blurTex[i] = 0
                deleteFbo(blurFbo[i]); blurFbo[i] = 0
            }
            deleteTex(analysisTex); analysisTex = 0
            deleteFbo(analysisFbo); analysisFbo = 0
            listOf(cineDownProg, cineKawaseProg, cineComposeProg).forEach { prog ->
                if (prog != null) GLES20.glDeleteProgram(prog.id)
            }
            cineDownProg = null
            cineKawaseProg = null
            cineComposeProg = null
            cineProgramsFailed = false
            composedW = 0
            composedH = 0
            blurW = 0
            blurH = 0
            analysisW = 0
            analysisH = 0
            maskReady = false
            composedReady = false
                synchronized(analysisBitmapPool) {
                analysisBitmapPool.forEach { it.recycle() }
                analysisBitmapPool.clear()
            }
        } catch (e: Exception) {
            Log.w(tag, "cinematic cleanup failed", e)
        }
    }

    fun noteSensorTimestamp(sensorTimestampNs: Long) {
        if (timelapseGate == null || sensorTimestampNs <= 0L) return
        sensorTimestamps.add(sensorTimestampNs)
        while (sensorTimestamps.size > 90) sensorTimestamps.poll()
    }

    private fun sensorTimestampForFrame(surfaceTextureTimestampNs: Long): Long {
        // Prefer an exact CaptureResult match; otherwise the SurfaceTexture
        // timestamp is the same sensor-frame timestamp on Camera2 streams.
        var matched = 0L
        val iterator = sensorTimestamps.iterator()
        while (iterator.hasNext()) {
            val ts = iterator.next()
            if (ts <= surfaceTextureTimestampNs) {
                matched = ts
                iterator.remove()
            } else break
        }
        return if (matched > 0L) matched else surfaceTextureTimestampNs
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
        // Adaptive switching is frame-gated (requestAdaptiveSource);
        // the hold/GAP/REVEAL transition must not run on top of it.
        if (adaptiveConfigured) return
        sync {
            if (adaptiveConfigured) return@sync Unit
            if (!started || st == null || !gotFirstFrame) return@sync Unit
            zoomSubFrameRunning = false
            handler.removeCallbacks(zoomSubFrameTicker)
            dnHavePrev = false
            holdResidual = if (mode == Mode.NORMAL) {
                if (TransitionTuning.zoomInterpolationEnabled)
                    (smoothRenderMag / camMag.coerceAtLeast(0.05f)).coerceIn(0.82f, 1.28f)
                else 1f
            } else curResidual
            curResidual = holdResidual
            invalidateCinematicMask()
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
        adaptiveListenerThread.quitSafely()
        thread.quitSafely()
    }

    private fun initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(display, ver, 0, ver, 1)
        val attribs = if (tenBit) {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10,
                EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
                EGL14.EGL_NONE
            )
        } else {
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                0x3142 /* EGL_RECORDABLE_ANDROID */, 1,
                EGL14.EGL_NONE
            )
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0)
        config = configs[0] ?: throw IllegalStateException(tr("No EGLConfig"))
        context = EGL14.eglCreateContext(
            display,
            config,
            (sharedEglContext as? EglBase14.Context)?.rawContext ?: EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, if (tenBit) 3 else 2, EGL14.EGL_NONE),
            0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        if (sharedEglContext != null) yuvConverter = YuvConverter()

        val vs = GlVideoShaders.vertex
        val fsOes = GlVideoShaders.fragmentOes(tenBit)
        val fs2d = GlVideoShaders.fragment2d(tenBit)
        oesProg = Prog(
            buildProgramWithFallback(
                "oes", vs, fsOes,
                GlVideoShaders.fallbackVertex, GlVideoShaders.fallbackFragmentOes
            )
        )
        texProg = Prog(
            buildProgramWithFallback(
                "2d", vs, fs2d,
                GlVideoShaders.fallbackVertex, GlVideoShaders.fallbackFragment2d
            )
        )
        yuvProg = Prog(
            buildProgramWithFallback(
                "yuv", vs, GlVideoShaders.fragmentYuv(tenBit),
                GlVideoShaders.fallbackVertex, GlVideoShaders.fallbackFragmentYuv
            )
        )
        // Assign sampler units once, at program creation. Leaving mask/blur
        // on unit 0 while cinematic is off puts sampler2D and
        // samplerExternalOES on the same unit, which is GL_INVALID_OPERATION
        // at draw time even when the cinematic branch never executes.
        for (prog in listOf(oesProg, texProg)) {
            prog ?: continue
            GLES20.glUseProgram(prog.id)
            if (prog.uTex >= 0) GLES20.glUniform1i(prog.uTex, 0)
            if (prog.uMaskTex >= 0) GLES20.glUniform1i(prog.uMaskTex, 1)
            if (prog.uBlurTex >= 0) GLES20.glUniform1i(prog.uBlurTex, 2)
        }
        // Y on unit 0, UV on unit 1 (draw() rebinds both per draw).
        yuvProg?.let { prog ->
            GLES20.glUseProgram(prog.id)
            if (prog.uTexY >= 0) GLES20.glUniform1i(prog.uTexY, 0)
            if (prog.uTexUv >= 0) GLES20.glUniform1i(prog.uTexUv, 1)
        }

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

    private fun buildProgramWithFallback(
        name: String,
        vs: String,
        fs: String,
        fallbackVs: String,
        fallbackFs: String
    ): Int {
        return try {
            buildProgram(vs, fs)
        } catch (primary: Throwable) {
            Log.w(tag, "$name shader program failed; using passthrough fallback", primary)
            try {
                buildProgram(fallbackVs, fallbackFs)
            } catch (fallback: Throwable) {
                fallback.addSuppressed(primary)
                throw fallback
            }
        }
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
        // The program keeps the compiled code after a successful link;
        // deleting the shader objects here also prevents leaks on failure.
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
        try { destroyWindow(liveEncoderEgl) } catch (_: Exception) {}
        previewEgl = EGL14.EGL_NO_SURFACE
        recorderEgl = EGL14.EGL_NO_SURFACE
        liveEncoderEgl = EGL14.EGL_NO_SURFACE
        // Adaptive sources go before the EGL context is destroyed
        // below so their textures are deleted while it is still valid.
        try { releaseAdaptiveSourcesOnGl() } catch (_: Exception) {}
        adaptiveConfigured = false
        adaptiveProofSourceId = null
        adaptiveHoldKeepSourceId = null
        adaptiveSourceIds = emptySet()
        adaptiveRequestedId = null
        adaptiveDisplayedId = null
        adaptiveDisplayedWidth = 0
        adaptiveDisplayedHeight = 0
        adaptivePendingSinceNs = 0L
        adaptiveStaleReported = false
        adaptiveHoldActive = false
        gotFirstFrame = false
        try { st?.release() } catch (_: Exception) {}
        try { camSurface?.release() } catch (_: Exception) {}
        st = null
        camSurface = null
        if (display != EGL14.EGL_NO_DISPLAY) {
            try { yuvConverter?.release() } catch (_: Exception) {}
            yuvConverter = null
            streamTargets.forEach { target ->
                if (target.texture != 0) GLES20.glDeleteTextures(1, intArrayOf(target.texture), 0)
                if (target.fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
                target.texture = 0
                target.fbo = 0
                target.inFlight.set(false)
            }
            streamTargets.clear()
            releaseCinematicResources()
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        }
        streamFrameSink = null
        timelapseGate = null
        cinematicEnabled = false
        maskReady = false
        cinematicFrameSink = null
        cinematicStatsSink = null
        cinematicUploadSink = null
        cinematicComposeSink = null
        cinematicAnalysisReadySink = null
        adaptiveStatusSink = null
        cachedAdaptiveStatus = null
        composedReady = false
        sensorTimestamps.clear()
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
    }

    private fun onFrameAvailable() {
        val s = st ?: return
        if (!started) return
        if (adaptiveConfigured) {
            // Adaptive sources own the outputs. Still latch the
            // single-source texture so a producer mistakenly left
            // feeding it cannot stall its queue, but never render it.
            try {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
                s.updateTexImage()
            } catch (e: Exception) {
                Log.w(tag, "updateTexImage (adaptive, single-source drain)", e)
            }
            return
        }
        try {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            s.updateTexImage()
            if (Build.VERSION.SDK_INT >= 33) {
                try { lastDataSpace = s.dataSpace } catch (_: Exception) {}
            }
            s.getTransformMatrix(stm)
            frameSensorTimestampNs = sensorTimestampForFrame(s.timestamp)
        } catch (e: Exception) {
            Log.w(tag, "updateTexImage", e)
            return
        }
        gotFirstFrame = true
        renderCurrentFrame(frameSensorTimestampNs)
    }

    /**
     * Adaptive OES frame-available, on the GL handler. Every OES source
     * with a pending frame is latched (updateTexImage) so no producer
     * queue stalls; selection/rendering is shared with YUV in
     * [handleAdaptiveLatchedFrames].
     */
    private fun onAdaptiveFrameAvailable(generation: Int, sourceId: String) {
        if (generation != adaptiveGeneration || !adaptiveConfigured ||
            !started
        ) {
            return
        }
        val signalled = adaptiveSources.firstOrNull { it.config.id == sourceId }
            ?: return
        signalled.pendingFrame = true
        if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            Log.w(tag, "adaptive frame: eglMakeCurrent failed")
            return
        }
        val updated = mutableListOf<AdaptiveSource>()
        for (source in adaptiveSources) {
            if (source.isYuv || !source.pendingFrame) continue
            source.pendingFrame = false
            val surfaceTexture = source.surfaceTexture ?: continue
            try {
                surfaceTexture.updateTexImage()
                surfaceTexture.getTransformMatrix(source.matrix)
                if (noteAdaptiveFrame(
                        source, surfaceTexture.timestamp,
                        SystemClock.elapsedRealtimeNanos(),
                        uploaded = true
                    )
                ) {
                    updated += source
                }
            } catch (e: Exception) {
                Log.w(tag, "adaptive updateTexImage ${source.config.id}", e)
            }
        }
        handleAdaptiveLatchedFrames(updated)
    }

    /**
     * Adaptive YUV image-available, on the GL handler. Acquires only
     * the latest image (older queued frames are dropped by
     * acquireLatestImage, mirroring OES latch coalescing), uploads its
     * planes and closes it promptly in all paths; selection/rendering
     * is shared with OES in [handleAdaptiveLatchedFrames], so age/FPS/
     * status/switch gating are identical for both kinds.
     */
    private fun onAdaptiveYuvImageAvailable(generation: Int, sourceId: String) {
        if (generation != adaptiveGeneration || !adaptiveConfigured ||
            !started
        ) {
            return
        }
        val source = adaptiveSources.firstOrNull { it.config.id == sourceId }
            ?: return
        val reader = source.imageReader ?: return
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val timestampNs = image.timestamp
            if (timestampNs > 0L &&
                timestampNs == source.lastFrameTimestampNs &&
                source.frameCount > 0L
            ) {
                return // Duplicate sensor frame; finally closes it.
            }
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val displayed = displayedAdaptiveSource()
            val displayedStale = displayed != null &&
                adaptiveFrameAgeMs(displayed, nowNs) >
                    ADAPTIVE_RECENT_FRAME_MS
            // Only the shown/requested source (or a rescue source for a
            // stale displayed one, or the first source when nothing is
            // shown) pays upload cost. Hidden sources retain exactly
            // their latest image, un-uploaded, so a switch can show it
            // immediately; every older hidden frame is closed here.
            // Uploading/repacking every hidden 1920x1088 YUV stream on
            // the GL thread was the measured Edge collapse to 7-8 fps.
            val shouldUpload = adaptiveColourProofHold ||
                adaptiveProofSourceId == sourceId ||
                adaptiveDisplayedId == null ||
                adaptiveRequestedId == sourceId ||
                (!adaptiveHoldActive && adaptiveDisplayedId == sourceId) ||
                displayedStale
            if (!shouldUpload) {
                // Hidden/prewarm YUV: count it and close it at once.
                // Retaining the latest Image (1.12.2/1.12.3) held a
                // reader buffer indefinitely, could activate a stale
                // texture on switch, and coincided with the neighbour
                // stream dying after target removal/re-add on Edge.
                // The requested sensor uploads its next frame (one
                // frame interval) instead; prewarm proof is the
                // received-frame count, not a retained buffer.
                if (noteAdaptiveFrame(source, timestampNs, nowNs)) {
                    source.hiddenDroppedFrameCount++
                }
                return // finally closes the image.
            }
            if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
                Log.w(tag, "adaptive YUV frame: eglMakeCurrent failed")
                return
            }
            // A retained older frame is superseded by this shown one.
            closeRetainedAdaptiveImage(source)
            if (!uploadYuvImage(source, image)) return
            if (noteAdaptiveFrame(source, timestampNs, nowNs)) {
                handleAdaptiveLatchedFrames(listOf(source))
            }
        } catch (e: Exception) {
            // Includes acquireLatestImage on a reader closed by a racing
            // clear/reconfigure; the generation check above makes that
            // a no-op in practice, this is the belt to its braces.
            Log.w(tag, "adaptive YUV acquire/upload ${source.config.id}", e)
        } finally {
            try { image?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Counts one latched/uploaded frame: duplicate sensor timestamps
     * are rejected, FPS is the arrival-interval EMA. Returns true for
     * a genuinely new frame. GL thread only.
     */
    private fun noteAdaptiveFrame(
        source: AdaptiveSource,
        timestampNs: Long,
        nowNs: Long,
        uploaded: Boolean = false
    ): Boolean {
        if (timestampNs > 0L &&
            timestampNs == source.lastFrameTimestampNs &&
            source.frameCount > 0L
        ) {
            return false
        }
        val previousArrivalNs = source.lastFrameArrivalElapsedNs
        if (previousArrivalNs > 0L) {
            val intervalMs = (nowNs - previousArrivalNs) / 1_000_000f
            when {
                intervalMs in 1f..1_000f -> {
                    val instantFps = 1_000f / intervalMs
                    source.fpsEma = if (source.fpsEma <= 0f) {
                        instantFps
                    } else {
                        source.fpsEma * 0.8f + instantFps * 0.2f
                    }
                }
                intervalMs > 1_000f -> source.fpsEma = 0f
            }
        }
        source.frameCount++
        if (uploaded) {
            source.uploadedFrameCount++
            source.lastUploadedTimestampNs = timestampNs
            source.lastUploadedArrivalElapsedNs = nowNs
        }
        source.lastFrameTimestampNs = timestampNs
        source.lastFrameArrivalElapsedNs = nowNs
        return true
    }

    /**
     * Shared adaptive selection: only a frame that is displayed,
     * activates the requested source, or rescues a stale displayed
     * source renders to preview/recorder/live; other sources' frames
     * are discarded after latch/upload. The previous valid source
     * therefore keeps rendering at its own rate until the requested
     * source delivers. GL thread only.
     */
    private fun handleAdaptiveLatchedFrames(updated: List<AdaptiveSource>) {
        if (updated.isEmpty()) return
        if (adaptiveColourProofHold && !adaptiveHoldActive) {
            // Streaming hidden behind colour proof: track the
            // requested source as displayed internally so reveal is
            // instant, but render nothing to any output.
            val requested = adaptiveSources.firstOrNull {
                it.config.id == adaptiveRequestedId
            }
            val target = requested?.takeIf { it in updated }
                ?: displayedAdaptiveSource()
                ?: bestAdaptiveSource(
                    updated, SystemClock.elapsedRealtimeNanos()
                )
            if (target != null && adaptiveDisplayedId != target.config.id &&
                !target.greenDetected && !adaptiveProofPending(target)
            ) {
                activateAdaptiveSource(
                    target, SystemClock.elapsedRealtimeNanos(),
                    requestedSwitch = target == requested
                )
            }
            return
        }
        if (adaptiveHoldActive) {
            // Frames are latched/counted (frame proof for the new
            // group) and the requested source may become displayed,
            // but nothing renders over the held frame until the
            // engine ends the hold on the first desired-lens frame.
            val requested = adaptiveSources.firstOrNull {
                it.config.id == adaptiveRequestedId
            }
            if (requested != null && requested in updated &&
                adaptiveDisplayedId != requested.config.id &&
                !requested.greenDetected &&
                !adaptiveProofPending(requested)
            ) {
                activateAdaptiveSource(
                    requested, SystemClock.elapsedRealtimeNanos(),
                    requestedSwitch = true
                )
            }
            return
        }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val displayed = displayedAdaptiveSource()
        val requested = adaptiveSources.firstOrNull {
            it.config.id == adaptiveRequestedId
        }
        var shouldRender = false
        when {
            requested != null && adaptiveDisplayedId != requested.config.id &&
                requested in updated -> {
                if (!adaptiveProofPending(requested) &&
                    adaptiveSourceColourClearedForSwitch(
                        requested, SystemClock.elapsedRealtime()
                    )
                ) {
                    activateAdaptiveSource(
                        requested, nowNs, requestedSwitch = true
                    )
                    shouldRender = true
                }
                // Green requested source: previous source keeps
                // rendering; status already reported the green id.
            }
            displayed == null -> {
                // Nothing on screen yet: show the best source that has
                // actually delivered instead of waiting black for the
                // requested one. The pending request stays in force.
                val first = bestAdaptiveSource(
                    updated.filter { !it.greenDetected }, nowNs
                ) ?: updated.firstOrNull { !it.greenDetected }
                if (first != null) {
                    activateAdaptiveSource(
                        first, nowNs, requestedSwitch = false
                    )
                    shouldRender = true
                }
            }
            adaptiveFrameAgeMs(displayed, nowNs) > ADAPTIVE_RECENT_FRAME_MS &&
                requested != null && requested != displayed &&
                requested in updated -> {
                val fallback = requested
                if (fallback != null) {
                    activateAdaptiveSource(
                        fallback, nowNs, requestedSwitch = false
                    )
                    shouldRender = true
                }
            }
            displayed in updated -> {
                if (adaptiveStaleReported) {
                    adaptiveStaleReported = false
                    emitAdaptiveStatus(nowNs)
                }
                shouldRender = true
            }
            else -> Unit // Non-displayed frame: latched/uploaded, discarded.
        }
        if (!shouldRender) return
        val active = displayedAdaptiveSource() ?: return
        if (active in updated) {
            if (active.isYuv) {
                // ImageReader carries no DataSpace; never let a stale
                // OES HLG reading survive onto a YUV source.
                lastDataSpace = 0
            } else if (Build.VERSION.SDK_INT >= 33) {
                try {
                    active.surfaceTexture?.let { lastDataSpace = it.dataSpace }
                } catch (_: Exception) {}
            }
        }
        frameSensorTimestampNs =
            sensorTimestampForFrame(active.lastFrameTimestampNs)
        gotFirstFrame = true
        renderCurrentFrame(frameSensorTimestampNs)
    }

    /**
     * Uploads one YUV_420_888 image to the source's Y (LUMINANCE) and
     * UV (LUMINANCE_ALPHA, r=U a=V) textures. Full planes are uploaded
     * and the crop rect is applied once, in [AdaptiveSource.matrix],
     * so the displayMag/lensFactor crop in drawLive is the only other
     * crop (no double crop). Row/pixel strides are honoured: a tight
     * Y plane uploads straight from the plane buffer, anything else is
     * repacked row by row; chroma is always deinterleaved per plane
     * (U and V read through their own strides, so NV12/NV21/planar
     * layouts all land correctly) into a reused buffer. That is a
     * byte repack, never a CPU RGB conversion; YUV->RGB is the shader.
     * The caller closes the image. GL thread, EGL current.
     */
    private fun uploadYuvImage(source: AdaptiveSource, image: Image): Boolean {
        val startNs = SystemClock.elapsedRealtimeNanos()
        val ok = uploadYuvImageInternal(source, image)
        val uploadMs =
            (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000f
        source.uploadMsEma = if (source.uploadMsEma <= 0f) {
            uploadMs
        } else {
            source.uploadMsEma * 0.8f + uploadMs * 0.2f
        }
        if (uploadMs > source.uploadMsMax) source.uploadMsMax = uploadMs
        if (ok) {
            source.uploadedFrameCount++
            source.lastUploadedTimestampNs = image.timestamp
            source.lastUploadedArrivalElapsedNs =
                SystemClock.elapsedRealtimeNanos()
        }
        return ok
    }

    private fun uploadYuvImageInternal(source: AdaptiveSource, image: Image): Boolean {
        if (image.format != ImageFormat.YUV_420_888 ||
            image.width <= 0 || image.height <= 0
        ) {
            Log.w(
                tag,
                "adaptive YUV ${source.config.id}: bad image " +
                    "format=${image.format} ${image.width}x${image.height}"
            )
            return false
        }
        val planes = image.planes
        if (planes.size < 3) {
            Log.w(tag, "adaptive YUV ${source.config.id}: ${planes.size} planes")
            return false
        }
        if ((image.width != source.config.width ||
                image.height != source.config.height) &&
            source.frameCount == 0L
        ) {
            // Aspect/status keep using the configured size; the upload
            // and crop matrix use the real image size.
            Log.w(
                tag,
                "adaptive YUV ${source.config.id}: image " +
                    "${image.width}x${image.height} != config " +
                    "${source.config.width}x${source.config.height}"
            )
        }
        val width = image.width
        val height = image.height
        val chromaW = (width + 1) / 2
        val chromaH = (height + 1) / 2
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        if (!planeFits(yPlane, width, height) ||
            !planeFits(uPlane, chromaW, chromaH) ||
            !planeFits(vPlane, chromaW, chromaH)
        ) {
            Log.w(tag, "adaptive YUV ${source.config.id}: plane too small")
            return false
        }

        // Plane rows are tightly packed bytes; the default unpack
        // alignment of 4 would skew any width not divisible by 4.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)

        val layout = AdaptiveYuvLayoutPolicy.decide(
            width, height,
            yPlane.rowStride, yPlane.pixelStride,
            uPlane.rowStride, uPlane.pixelStride,
            vPlane.rowStride, vPlane.pixelStride
        )
        if (source.yuvUploadPath != layout.reason) {
            source.yuvUploadPath = layout.reason
            Log.i(
                tag,
                "adaptive YUV ${source.config.id} upload ${layout.reason} " +
                    "${width}x$height"
            )
        }
        source.yuvYScaleX = layout.yScaleX
        source.yuvUvScaleX = layout.uvScaleX
        source.yuvYOffsetX = layout.yOffsetX
        source.yuvUvOffsetX = layout.uvOffsetX

        if (layout.direct) {
            // No CPU repack at all: Y uploads straight from its plane
            // into a texture as wide as the row stride, and semi-planar
            // chroma uploads straight from the U plane (bytes U,V,U,V
            // are exactly LUMINANCE_ALPHA r=U,a=V) into a texture as
            // wide as rowStride/2. The shader x-transform maps image
            // coordinates onto the valid texels, ignoring padding.
            // This removes the per-pixel Kotlin deinterleave that ran
            // for every shown (and previously every hidden) frame.
            ensurePlaneTexture(
                source.texture, source.yTexW, source.yTexH,
                layout.yTextureWidth, height, GLES20.GL_LUMINANCE
            )
            source.yTexW = layout.yTextureWidth
            source.yTexH = height
            uploadDirectPlaneRows(
                source.texture, GLES20.GL_LUMINANCE,
                layout.yTextureWidth, height, width,
                yPlane.buffer, yPlane.rowStride, 1, source
            )
            ensurePlaneTexture(
                source.uvTexture, source.uvTexW, source.uvTexH,
                layout.uvTextureWidth, chromaH,
                GLES20.GL_LUMINANCE_ALPHA
            )
            source.uvTexW = layout.uvTextureWidth
            source.uvTexH = chromaH
            uploadDirectPlaneRows(
                source.uvTexture, GLES20.GL_LUMINANCE_ALPHA,
                layout.uvTextureWidth, chromaH, chromaW,
                uPlane.buffer, uPlane.rowStride, 2, source
            )
        } else {
            // Fallback for planar/odd layouts only: bounded repack of
            // the shown source. Hidden sources never reach here.
            ensurePlaneTexture(
                source.texture, source.yTexW, source.yTexH,
                width, height, GLES20.GL_LUMINANCE
            )
            source.yTexW = width
            source.yTexH = height
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, source.texture)
            if (yPlane.pixelStride == 1 && yPlane.rowStride == width) {
                val buffer = yPlane.buffer.duplicate()
                buffer.position(0)
                buffer.limit(width * height)
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, buffer
                )
            } else {
                if (source.yBytes.size != width * height) {
                    source.yBytes = ByteArray(width * height)
                }
                repackPlaneRows(
                    yPlane, width, height, source, source.yBytes, 1, 0
                )
                GLES20.glTexSubImage2D(
                    GLES20.GL_TEXTURE_2D, 0, 0, 0, width, height,
                    GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE,
                    directBuffer(source.yBytes, source.yUploadBuffer).also {
                        source.yUploadBuffer = it
                    }
                )
            }
            ensurePlaneTexture(
                source.uvTexture, source.uvTexW, source.uvTexH,
                chromaW, chromaH, GLES20.GL_LUMINANCE_ALPHA
            )
            source.uvTexW = chromaW
            source.uvTexH = chromaH
            if (source.uvBytes.size != chromaW * chromaH * 2) {
                source.uvBytes = ByteArray(chromaW * chromaH * 2)
            }
            repackPlaneRows(
                uPlane, chromaW, chromaH, source, source.uvBytes, 2, 0
            )
            repackPlaneRows(
                vPlane, chromaW, chromaH, source, source.uvBytes, 2, 1
            )
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, source.uvTexture)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0, chromaW, chromaH,
                GLES20.GL_LUMINANCE_ALPHA, GLES20.GL_UNSIGNED_BYTE,
                directBuffer(source.uvBytes, source.uvUploadBuffer).also {
                    source.uvUploadBuffer = it
                }
            )
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)

        val glError = GLES20.glGetError()
        if (glError != GLES20.GL_NO_ERROR) {
            Log.w(
                tag,
                "adaptive YUV ${source.config.id}: upload glError=0x" +
                    glError.toString(16)
            )
            return false
        }

        // Crop rect (clamped; empty means full frame; an odd crop
        // origin shifts chroma by under one sample, as with any
        // normalized-coordinate YUV sampling) + vertical flip:
        // t=(0,0) is the bottom-left of the upright frame and must
        // sample the crop's bottom row, t=(1,1) its top row, matching
        // the OES transform-matrix convention the draw path expects.
        val crop = image.cropRect
        val hasCrop = crop.width() > 0 && crop.height() > 0
        val cropLeft = if (hasCrop) crop.left.coerceIn(0, width - 1) else 0
        val cropTop = if (hasCrop) crop.top.coerceIn(0, height - 1) else 0
        val cropWidth = if (hasCrop) {
            (crop.right - crop.left).coerceIn(1, width - cropLeft)
        } else {
            width
        }
        val cropHeight = if (hasCrop) {
            (crop.bottom - crop.top).coerceIn(1, height - cropTop)
        } else {
            height
        }
        val matrix = source.matrix
        Matrix.setIdentityM(matrix, 0)
        matrix[0] = cropWidth.toFloat() / width
        matrix[5] = -cropHeight.toFloat() / height
        matrix[12] = cropLeft.toFloat() / width
        matrix[13] = (cropTop + cropHeight).toFloat() / height
        return true
    }


    /**
     * Uploads a strided plane directly: full padded rows for all but
     * the last row, then only the valid texels of the last row (whose
     * padding may not exist in the plane buffer). [textureWidth] *
     * [bytesPerTexel] must equal [rowStride]. GL thread, EGL current,
     * unpack alignment 1.
     *
     * Semi-planar chroma is the sharp edge: planeFits only guarantees
     * the first byte (U) of the last sample, so the U buffer is
     * commonly one byte short of validWidth * 2 on the last row.
     * Asking glTexSubImage2D for validWidth texels from that buffer
     * would read past its limit. Upload the complete texels directly,
     * then the final texel from a padded scratch buffer (missing
     * chroma byte = neutral 128, never an out-of-bounds read).
     */
    private fun uploadDirectPlaneRows(
        texture: Int,
        format: Int,
        textureWidth: Int,
        textureHeight: Int,
        validWidth: Int,
        planeBuffer: ByteBuffer,
        rowStride: Int,
        bytesPerTexel: Int,
        source: AdaptiveSource
    ) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        val buffer = planeBuffer.duplicate()
        if (textureHeight > 1) {
            buffer.position(0)
            buffer.limit(
                min(buffer.capacity(), rowStride * (textureHeight - 1))
            )
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0,
                textureWidth, textureHeight - 1,
                format, GLES20.GL_UNSIGNED_BYTE, buffer
            )
        }
        val lastRowStart = rowStride * (textureHeight - 1)
        val availableBytes =
            (buffer.capacity() - lastRowStart).coerceAtLeast(0)
        val wantedBytes = validWidth * bytesPerTexel
        if (availableBytes >= wantedBytes) {
            buffer.position(lastRowStart)
            buffer.limit(lastRowStart + wantedBytes)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, textureHeight - 1,
                validWidth, 1, format, GLES20.GL_UNSIGNED_BYTE, buffer
            )
            return
        }
        // Incomplete last row: complete texels straight from the
        // plane, remainder from padded scratch. Only this one row is
        // ever copied, so the direct-upload performance win stands.
        val completeTexels = availableBytes / bytesPerTexel
        if (completeTexels > 0) {
            buffer.position(lastRowStart)
            buffer.limit(lastRowStart + completeTexels * bytesPerTexel)
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, textureHeight - 1,
                completeTexels, 1, format, GLES20.GL_UNSIGNED_BYTE, buffer
            )
        }
        val remainingTexels = validWidth - completeTexels
        if (remainingTexels <= 0) return
        val scratchBytes = remainingTexels * bytesPerTexel
        val scratch = source.lastRowScratchBuffer
            ?.takeIf { it.capacity() >= scratchBytes }
            ?: ByteBuffer.allocateDirect(scratchBytes)
                .order(ByteOrder.nativeOrder())
                .also { source.lastRowScratchBuffer = it }
        scratch.clear()
        // Neutral padding first (128 = neutral chroma / mid luma),
        // then overwrite with whatever bytes the plane really has.
        for (i in 0 until scratchBytes) scratch.put(128.toByte())
        val partialBytes = availableBytes - completeTexels * bytesPerTexel
        if (partialBytes > 0) {
            buffer.position(lastRowStart + completeTexels * bytesPerTexel)
            buffer.limit(buffer.capacity())
            scratch.position(0)
            scratch.put(buffer)
        }
        scratch.position(0)
        scratch.limit(scratchBytes)
        GLES20.glTexSubImage2D(
            GLES20.GL_TEXTURE_2D, 0, completeTexels, textureHeight - 1,
            remainingTexels, 1, format, GLES20.GL_UNSIGNED_BYTE, scratch
        )
    }

    /** True when [plane] really holds [width]x[height] samples. */
    private fun planeFits(plane: Image.Plane, width: Int, height: Int): Boolean {
        if (plane.rowStride <= 0 || plane.pixelStride <= 0) return false
        if (plane.rowStride < (width - 1) * plane.pixelStride + 1) return false
        val needed = (height - 1).toLong() * plane.rowStride +
            (width - 1).toLong() * plane.pixelStride + 1L
        // Capacity, not remaining: plane buffers are slices whose
        // position is not ours to trust.
        return needed <= plane.buffer.capacity().toLong()
    }

    /** Allocates plane texture storage once per size (null upload). */
    private fun ensurePlaneTexture(
        texture: Int,
        currentW: Int,
        currentH: Int,
        width: Int,
        height: Int,
        format: Int
    ) {
        if (currentW == width && currentH == height) return
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, format, width, height, 0,
            format, GLES20.GL_UNSIGNED_BYTE, null
        )
    }

    /**
     * Copies [width]x[height] samples of [plane] into [out] at byte
     * [offset] of every [strideOut]-byte group, honouring the plane's
     * row/pixel strides. Bulk row reads; the inner loop only strides.
     */
    private fun repackPlaneRows(
        plane: Image.Plane,
        width: Int,
        height: Int,
        source: AdaptiveSource,
        out: ByteArray,
        strideOut: Int,
        offset: Int
    ) {
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (source.rowScratchA.size < rowStride) {
            source.rowScratchA = ByteArray(rowStride)
        }
        val scratch = source.rowScratchA
        val buffer = plane.buffer.duplicate()
        buffer.position(0)
        val rowBytes = min(rowStride, buffer.remaining())
        for (row in 0 until height) {
            buffer.position(row * rowStride)
            buffer.get(scratch, 0, min(rowBytes, buffer.remaining()))
            var outIndex = (row * width) * strideOut + offset
            if (pixelStride == 1 && strideOut == 1) {
                System.arraycopy(scratch, 0, out, outIndex, width)
            } else {
                var inIndex = 0
                for (x in 0 until width) {
                    out[outIndex] = scratch[inIndex]
                    inIndex += pixelStride
                    outIndex += strideOut
                }
            }
        }
    }

    /** Reused direct buffer holding [bytes], ready for glTexSubImage2D. */
    private fun directBuffer(bytes: ByteArray, existing: ByteBuffer?): ByteBuffer {
        val buffer = if (existing != null && existing.capacity() == bytes.size) {
            existing
        } else {
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        }
        buffer.clear()
        buffer.put(bytes)
        buffer.position(0)
        return buffer
    }

    /**
     * Shared per-frame tail for single-source and adaptive frames:
     * denoise/cinematic passes, live stream/encoder, preview/recorder.
     * In adaptive mode mode is always NORMAL and drawLive reads the
     * displayed source, so every output shows the selected lens.
     */
    private fun renderCurrentFrame(sensorTimestampNs: Long) {
        if (adaptiveConfigured && adaptiveColourProofHold &&
            !adaptiveHoldActive
        ) {
            // Hidden behind colour proof: no preview, recorder or
            // live output may show this group yet.
            return
        }
        if (!adaptiveConfigured || adaptiveHoldActive) {
            renderCurrentFrameInternal(sensorTimestampNs)
            return
        }
        val startNs = SystemClock.elapsedRealtimeNanos()
        renderCurrentFrameInternal(sensorTimestampNs)
        val drawMs =
            (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000f
        adaptiveDrawMsEma = if (adaptiveDrawMsEma <= 0f) {
            drawMs
        } else {
            adaptiveDrawMsEma * 0.8f + drawMs * 0.2f
        }
        val displayed = displayedAdaptiveSource()
        val glMs = drawMs + (displayed?.uploadMsEma ?: 0f)
        adaptiveGlFrameMsEma = if (adaptiveGlFrameMsEma <= 0f) {
            glMs
        } else {
            adaptiveGlFrameMsEma * 0.8f + glMs * 0.2f
        }
        if (glMs > adaptiveGlFrameMsMax) adaptiveGlFrameMsMax = glMs
        if (displayed != null) {
            if (adaptiveLastDrawnElapsedNs > 0L) {
                val intervalMs =
                    (startNs - adaptiveLastDrawnElapsedNs) / 1_000_000f
                if (intervalMs in 1f..1_000f) {
                    val instantFps = 1_000f / intervalMs
                    adaptiveDrawnFpsEma = if (adaptiveDrawnFpsEma <= 0f) {
                        instantFps
                    } else {
                        adaptiveDrawnFpsEma * 0.8f + instantFps * 0.2f
                    }
                }
            }
            adaptiveLastDrawnElapsedNs = startNs
            adaptiveDrawnFrameCount++
        }
    }

    private fun renderCurrentFrameInternal(sensorTimestampNs: Long) {
        if (adaptiveHoldActive) {
            // Hold frame only: no denoise/cinematic pass may draw the
            // stale single-source texture over it. Live outputs draw
            // the hold texture themselves.
            deliverStreamFrame()
            renderLiveEncoderFrame()
            renderFrameAll(
                previewOnly = false, sensorTimestampNs = sensorTimestampNs
            )
            return
        }
        if (videoColorProfile == VideoColorProfile.OFF) {
            runDenoisePass()
            runCinematicPasses()
        } else {
            // LOG/Flat keep the sensor image as clean as the HAL allows:
            // no GL denoise, no cinematic blur, no grading in the file.
            dnValid = false
        }
        deliverStreamFrame()
        renderLiveEncoderFrame()
        when (mode) {
            Mode.NORMAL -> renderFrameAll(previewOnly = false, sensorTimestampNs = sensorTimestampNs)
            Mode.GAP -> {
                if (adaptiveHoldActive) {
                    renderFrameAll(previewOnly = false, sensorTimestampNs = sensorTimestampNs)
                    return
                }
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

    private fun ensureCineTarget(tex: Int, fbo: Int, w: Int, h: Int): Pair<Int, Int> {
        var t = tex
        var f = fbo
        if (t == 0) {
            val arr = IntArray(1)
            GLES20.glGenTextures(1, arr, 0)
            t = arr[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        if (f == 0) {
            val arr = IntArray(1)
            GLES20.glGenFramebuffers(1, arr, 0)
            f = arr[0]
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, t, 0
        )
        val complete = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) ==
            GLES20.GL_FRAMEBUFFER_COMPLETE
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        check(complete) { "Cinematic framebuffer incomplete ${w}x$h" }
        return t to f
    }

    private fun ensureCinematicPrograms(): Boolean {
        if (cineDownProg != null && cineKawaseProg != null && cineComposeProg != null) {
            return true
        }
        if (cineProgramsFailed) return false
        return try {
            cineDownProg = CineProg(
                buildProgram(
                    GlVideoShaders.cinematicVertex,
                    GlVideoShaders.cinematicDownsampleFragment
                )
            )
            cineKawaseProg = CineProg(
                buildProgram(
                    GlVideoShaders.cinematicVertex,
                    GlVideoShaders.cinematicDiskBokehFragment
                )
            )
            cineComposeProg = CineProg(
                buildProgram(
                    GlVideoShaders.cinematicVertex,
                    GlVideoShaders.cinematicComposeFragment
                )
            )
            true
        } catch (e: Throwable) {
            cinematicShaderError = e.message ?: e.javaClass.simpleName
            Log.w(
                tag,
                "cinematic shader programs unavailable error=" +
                    "$cinematicShaderError composedReady=false",
                e
            )
            cineProgramsFailed = true
            false
        }
    }

    private fun drawCineQuad(prog: CineProg) {
        GLES20.glEnableVertexAttribArray(prog.aPos)
        GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 8, posBuf)
        GLES20.glEnableVertexAttribArray(prog.aTex)
        GLES20.glVertexAttribPointer(
            prog.aTex, 2, GLES20.GL_FLOAT, false, 8, texBufs[0]
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(prog.aPos)
        GLES20.glDisableVertexAttribArray(prog.aTex)
    }

    private fun bindCineTexture(unit: Int, tex: Int, prog: CineProg, uniform: String) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        val location = prog.uniform(uniform)
        if (location >= 0) GLES20.glUniform1i(location, unit)
    }


    /**
     * GPU-blurs the current scene frame with the latest Selfie mask
     * into [composedTex]. Preview only: one premultiplied background
     * layer and three disk-blur passes at quarter resolution. No
     * depth/CoC, foreground layer, background-colour estimate or
     * guided taps here; those stay in the offline render, whose
     * compose shader is shared but fed the full layer data there.
     * Called on the GL thread once per camera frame, never from mask
     * upload, so preview motion never waits for inference.
     */
    private fun composeCinematic(sceneTexture: Int, effectStrength: Float): Boolean {
        if (!ensureCinematicPrograms()) return false
        val outW = composedW
        val outH = composedH
        if (outW <= 0 || outH <= 0 || blurW <= 0 || blurH <= 0 ||
            maskTex == 0 || maskW <= 0 || maskH <= 0
        ) return false
        val down = cineDownProg!!
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo[0])
        GLES20.glViewport(0, 0, blurW, blurH)
        GLES20.glUseProgram(down.id)
        bindCineTexture(0, sceneTexture, down, "uSceneTex")
        bindCineTexture(1, maskTex, down, "uMaskTex")
        down.uniform("uMaskDilate").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, maskDilateTexels)
        }
        down.uniform("uLayerMode").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, 0f)
        }
        down.uniform("uSceneTexel").takeIf { it >= 0 }?.let {
            GLES20.glUniform2f(
                it, 1f / outW.coerceAtLeast(1), 1f / outH.coerceAtLeast(1)
            )
        }
        down.uniform("uMaskTexel").takeIf { it >= 0 }?.let {
            GLES20.glUniform2f(
                it, 1f / maskW.coerceAtLeast(1), 1f / maskH.coerceAtLeast(1)
            )
        }
        drawCineQuad(down)

        val disk = cineKawaseProg!!
        var readIndex = 0
        var writeIndex = 1
        val baseRadius = 0.55f + cinematicIntensity * 3.4f
        for (pass in 0 until PREVIEW_BLUR_PASSES) {
            val radius = baseRadius * (1f + pass * 0.55f)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo[writeIndex])
            GLES20.glViewport(0, 0, blurW, blurH)
            GLES20.glUseProgram(disk.id)
            bindCineTexture(0, blurTex[readIndex], disk, "uTex")
            disk.uniform("uOffset").takeIf { it >= 0 }?.let {
                GLES20.glUniform2f(
                    it,
                    radius / blurW.toFloat(), radius / blurH.toFloat()
                )
            }
            drawCineQuad(disk)
            val tmp = readIndex; readIndex = writeIndex; writeIndex = tmp
        }
        val bgIndex = readIndex

        val compose = cineComposeProg!!
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, composedFbo)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(compose.id)
        bindCineTexture(0, sceneTexture, compose, "uSceneTex")
        bindCineTexture(1, blurTex[bgIndex], compose, "uBlurTex")
        bindCineTexture(2, maskTex, compose, "uMaskTex")
        // Preview has one blur level and no foreground/background
        // estimate: bind the same blur and disable decontamination.
        // Packed mask CoC=1 selects the large blur; foreground=0
        // keeps the foreground mix at zero.
        bindCineTexture(3, blurTex[bgIndex], compose, "uBlurSmallTex")
        bindCineTexture(4, blurTex[bgIndex], compose, "uForegroundTex")
        bindCineTexture(5, maskTex, compose, "uBackgroundColourTex")
        compose.uniform("uHasBackgroundColour").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, 0f)
        }
        compose.uniform("uSubjectCentroid").takeIf { it >= 0 }?.let {
            GLES20.glUniform2f(
                it, cinematicSubjectCentroidX, cinematicSubjectCentroidY
            )
        }
        compose.uniform("uMaskTexel").takeIf { it >= 0 }?.let {
            GLES20.glUniform2f(
                it, 1f / maskW.coerceAtLeast(1), 1f / maskH.coerceAtLeast(1)
            )
        }
        compose.uniform("uMaskDilate").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, maskDilateTexels)
        }
        compose.uniform("uEffectAlpha").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, effectStrength.coerceIn(0f, 1f))
        }
        // Centre tap only: no guided filter in the preview.
        compose.uniform("uGuidedTaps").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(it, 1f)
        }
        compose.uniform("uTime").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(
                it, (SystemClock.elapsedRealtime() % 100_000L) / 1000f
            )
        }
        compose.uniform("uDebugView").takeIf { it >= 0 }?.let {
            GLES20.glUniform1f(
                it,
                if (BuildConfig.DEBUG || cinematicDebugEnabled) {
                    cinematicDebugView.toFloat()
                } else 0f
            )
        }
        drawCineQuad(compose)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val glError = GLES20.glGetError()
        if (glError != GLES20.GL_NO_ERROR) {
            cinematicShaderError = "compose glError=0x" + glError.toString(16)
            Log.w(
                tag,
                "cinematic preview compose GL error " +
                    "0x${glError.toString(16)} subject=$maskSubjectPresent " +
                    "area=$maskArea discarded=$maskDiscardedUploads " +
                    "composedReady=false"
            )
            return false
        }
        return true
    }

    /** Age of the latest uploaded mask, or -1 when none arrived yet. */
    private fun cinematicMaskAgeMs(nowMs: Long): Long =
        if (!maskReady) -1L else CinematicTwoStage.previewMaskAgeMs(
            nowMs, maskFrameTimestampMs
        )

    /** True when the latest mask may blur the current preview frame. */
    private fun cinematicPreviewUsable(nowMs: Long): Boolean =
        maskReady && CinematicTwoStage.previewMaskUsable(
            cinematicMaskAgeMs(nowMs),
            maskSubjectPresent,
            cinematicPreviewEffectEnabled
        )

    /**
     * Per-second device log for the preview: drawn FPS measured from
     * camera frames reaching this pass, GPU compose ms, latest-mask
     * age/subject/area, discarded uploads, shader error and
     * composedReady. This is the evidence for the 30 fps claim; it
     * is only meaningful from a device log, not from CI.
     */
    private fun logCinematicPreview(nowMs: Long) {
        if (cinematicPreviewLogStartMs == 0L) {
            cinematicPreviewLogStartMs = nowMs
            cinematicPreviewLogFrames = 0L
        }
        cinematicPreviewLogFrames++
        val elapsedMs = nowMs - cinematicPreviewLogStartMs
        val intervalMs = if (cinematicDebugEnabled) 1_000L else 5_000L
        if (elapsedMs < intervalMs) return
        val fps = cinematicPreviewLogFrames * 1000f /
            elapsedMs.coerceAtLeast(1L).toFloat()
        Log.i(
            tag,
            "cinematic preview fps=$fps composeMs=$cinematicComposeMsEma " +
                "maskAgeMs=${cinematicMaskAgeMs(nowMs)} " +
                "subject=$maskSubjectPresent area=$maskArea mean=$maskMean " +
                "maskRate=$maskRate discarded=$maskDiscardedUploads " +
                "composedReady=$composedReady " +
                "previewEffect=$cinematicPreviewEffectEnabled " +
                "shaderError=$cinematicShaderError"
        )
        cinematicPreviewLogStartMs = nowMs
        cinematicPreviewLogFrames = 0L
    }

    /**
     * Once per camera frame in Cinematic mode.
     *
     * 1. Render the scene once into the canonical output FBO
     *    (1080x1920 portrait, 1920x1080 landscape) with recording zoom
     *    and rotation. The recorder draws this sharp scene (master).
     * 2. Compose the preview from this same current scene frame with
     *    the latest Selfie mask, only while that mask is at most
     *    200 ms old and a subject was found; otherwise the preview
     *    draws the sharp scene. This runs every camera frame and
     *    never waits for inference.
     * 3. When the preview effect is on and inference can take a frame,
     *    read back a rectangular analysis frame for the Selfie
     *    segmenter. Readback buffers and bitmaps are pooled; the
     *    bounded readback is measured and reported in the log/stats.
     */
    private fun runCinematicPasses() {
        if (!cinematicEnabled || mode != Mode.NORMAL) return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        if (lastCineFrameNs > 0L) cinematicStatsSink?.invoke(nowNs - lastCineFrameNs)
        lastCineFrameNs = nowNs
        cineFrameCount++
        val frameTimestampMs = SystemClock.elapsedRealtime()
        try {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            val (outW, outH) = CinematicMath.outputDimensions(displayRotationDegrees)
            val quality = cinematicQuality
            val bw = (outW / quality.blurDivisor).coerceAtLeast(16)
            val bh = (outH / quality.blurDivisor).coerceAtLeast(16)
            if (sceneTex == 0 || composedW != outW || composedH != outH) {
                ensureCineTarget(sceneTex, sceneFbo, outW, outH).let {
                    sceneTex = it.first; sceneFbo = it.second
                }
                ensureCineTarget(composedTex, composedFbo, outW, outH).let {
                    composedTex = it.first; composedFbo = it.second
                }
                composedW = outW
                composedH = outH
                blurW = 0
                blurH = 0
            }
            if (blurTex[0] == 0 || blurW != bw || blurH != bh) {
                // Preview blur ping-pongs between two targets only.
                for (i in 0..1) {
                    ensureCineTarget(blurTex[i], blurFbo[i], bw, bh).let {
                        blurTex[i] = it.first; blurFbo[i] = it.second
                    }
                }
                blurW = bw
                blurH = bh
            }

            // Scene in output space.
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sceneFbo)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            val aspect = outW.toFloat() / outH.toFloat()
            cinematicInternalPass = true
            try {
                drawLive(
                    liveRotation(), swZoom, 1f,
                    horizonEnabled, aspect, horizonCropFor(aspect)
                )
            } finally {
                cinematicInternalPass = false
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

            // Compose the current frame now, with the latest mask if
            // it is still fresh. Debug views compose even a stale/
            // empty mask so Mask/Overlay/Subject stay diagnosable.
            val debugCompose = cinematicPreviewEffectEnabled && maskReady &&
                (BuildConfig.DEBUG || cinematicDebugEnabled) &&
                cinematicDebugView != 0
            if (cinematicPreviewUsable(frameTimestampMs) || debugCompose) {
                val composeStart = SystemClock.elapsedRealtimeNanos()
                composedReady = composeCinematic(
                    sceneTex,
                    if (maskSubjectPresent) 1f else 0f
                )
                val composeMs =
                    (SystemClock.elapsedRealtimeNanos() - composeStart) /
                        1_000_000f
                cinematicComposeMsEma = if (cinematicComposeMsEma == 0f) {
                    composeMs
                } else {
                    cinematicComposeMsEma * 0.7f + composeMs * 0.3f
                }
                cinematicComposeSink?.invoke(composeMs)
            } else {
                composedReady = false
            }
            logCinematicPreview(frameTimestampMs)

            // Analysis readback only feeds the preview effect; with
            // the toggle off the preview is sharp and no frame is
            // read back or inferred at all.
            if (!cinematicPreviewEffectEnabled) return
            val sink = cinematicFrameSink ?: return
            // Backpressure: only read back when inference will
            // process the frame next; the preview above already drew
            // the current frame either way.
            if (cinematicAnalysisReadySink?.invoke() == false) return
            // Rectangular analysis preserving output aspect. The
            // segmenter letterboxes into its square input; handing
            // it a square-squashed frame deformed the subject.
            val (sizeW, sizeH) = if (outW >= outH) 256 to 144 else 144 to 256
            if (analysisTex == 0 || analysisW != sizeW || analysisH != sizeH) {
                ensureCineTarget(analysisTex, analysisFbo, sizeW, sizeH).let {
                    analysisTex = it.first; analysisFbo = it.second
                }
                analysisW = sizeW; analysisH = sizeH
            }
            val bitmap = synchronized(analysisBitmapPool) {
                val pooled = analysisBitmapPool.firstOrNull {
                    it.width == sizeW && it.height == sizeH
                }
                if (pooled != null) analysisBitmapPool.remove(pooled)
                pooled
            } ?: android.graphics.Bitmap.createBitmap(
                sizeW, sizeH, android.graphics.Bitmap.Config.ARGB_8888
            )
            val readbackStart = SystemClock.elapsedRealtimeNanos()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, analysisFbo)
            GLES20.glViewport(0, 0, sizeW, sizeH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            cinematicInternalPass = true
            cinematicFinalPass = true
            try {
                val p = texProg
                if (p == null) {
                    synchronized(analysisBitmapPool) {
                        if (analysisBitmapPool.size < 3 && !bitmap.isRecycled) {
                            analysisBitmapPool.addLast(bitmap)
                        } else if (!bitmap.isRecycled) {
                            bitmap.recycle()
                        }
                    }
                    return
                }
                draw(p, GLES20.GL_TEXTURE_2D, sceneTex, identity, 0, 1f, 1f)
            } finally {
                cinematicFinalPass = false
                cinematicInternalPass = false
            }
            analysisReadBuffer.clear()
            GLES20.glReadPixels(
                0, 0, sizeW, sizeH,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, analysisReadBuffer
            )
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            // Only sizeW*4 bytes per row: copying the whole long-side
            // scratch row underflowed in portrait and no mask was
            // ever produced there.
            CinematicMath.flipRgbaRows(
                analysisReadBuffer, analysisFlipBuffer, analysisRow,
                sizeW, sizeH
            )
            bitmap.copyPixelsFromBuffer(analysisFlipBuffer)
            val readbackMs =
                (SystemClock.elapsedRealtimeNanos() - readbackStart) / 1_000_000f
            // Offer the analysis frame; a refused frame is counted
            // as a discarded mask by the engine. Nothing is queued:
            // the preview already drew the current scene above.
            sink(
                CinematicFrame(
                    bitmap = bitmap,
                    timestampMs = frameTimestampMs,
                    readbackMs = readbackMs,
                    generation = cinematicGeneration.get(),
                    release = {
                        synchronized(analysisBitmapPool) {
                            if (analysisBitmapPool.size < 3 && !bitmap.isRecycled) {
                                analysisBitmapPool.addLast(bitmap)
                            } else if (!bitmap.isRecycled) {
                                bitmap.recycle()
                            }
                        }
                    }
                )
            )
        } catch (e: Exception) {
            Log.w(tag, "cinematic pass failed", e)
        }
    }

    private fun deliverStreamFrame() {
        val sink = streamFrameSink ?: return
        val converter = yuvConverter ?: return
        try {
            val outputRotation = streamRotationDegrees()
            val textureRotation = liveRotation()
            val (outWidth, outHeight) = if (
                adaptiveHoldActive && holdW > 0 && holdH > 0
            ) {
                streamBufferDimensions(holdW, holdH, outputRotation)
            } else {
                streamBufferDimensions(
                    activeFrameWidth(), activeFrameHeight(), outputRotation
                )
            }
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            val target = acquireStreamTarget(outWidth, outHeight) ?: return
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.fbo)
                GLES20.glViewport(0, 0, target.width, target.height)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                streamRenderPass = true
                try {
                    if (adaptiveHoldActive) {
                        drawHold(0, adaptiveHoldScale(), 1f)
                    } else {
                        drawLive(textureRotation, swZoom, 1f)
                    }
                } finally {
                    streamRenderPass = false
                }
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                val buffer = TextureBufferImpl(
                    target.width,
                    target.height,
                    VideoFrame.TextureBuffer.Type.RGB,
                    target.texture,
                    AndroidMatrix(),
                    handler,
                    converter
                ) { target.inFlight.set(false) }
                val frame = VideoFrame(buffer, 0, System.nanoTime())
                try {
                    sink(frame)
                } finally {
                    frame.release()
                }
            } catch (error: Exception) {
                target.inFlight.set(false)
                throw error
            }
        } catch (error: Exception) {
            Log.w(tag, "WebRTC frame handoff failed", error)
        }
    }

    /**
     * Returns a free pooled target of the requested size, creating one while the pool is below
     * [MAX_STREAM_TARGETS]. Returns null only when every target is still held by the encoder,
     * which is genuine backpressure rather than an artificial one-frame limit. Stale-sized
     * targets are recycled once they are no longer in flight.
     */
    private fun acquireStreamTarget(width: Int, height: Int): StreamTarget? {
        if (width <= 0 || height <= 0) return null
        val iterator = streamTargets.iterator()
        while (iterator.hasNext()) {
            val target = iterator.next()
            if ((target.width != width || target.height != height) &&
                target.inFlight.compareAndSet(false, true)
            ) {
                if (target.texture != 0) GLES20.glDeleteTextures(1, intArrayOf(target.texture), 0)
                if (target.fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
                iterator.remove()
            }
        }
        streamTargets.firstOrNull {
            it.width == width && it.height == height && it.inFlight.compareAndSet(false, true)
        }?.let { return it }
        if (streamTargets.size >= MAX_STREAM_TARGETS) return null
        val target = StreamTarget(width, height)
        target.inFlight.set(true)
        try {
            val texture = IntArray(1)
            GLES20.glGenTextures(1, texture, 0)
            target.texture = texture[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target.texture)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            val framebuffer = IntArray(1)
            GLES20.glGenFramebuffers(1, framebuffer, 0)
            target.fbo = framebuffer[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.fbo)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, target.texture, 0
            )
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "WebRTC frame buffer is incomplete" }
        } catch (error: Exception) {
            if (target.texture != 0) GLES20.glDeleteTextures(1, intArrayOf(target.texture), 0)
            if (target.fbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(target.fbo), 0)
            target.inFlight.set(false)
            throw error
        }
        streamTargets += target
        return target
    }

    /**
     * Renders the current camera frame into the USB encoder surface, once per camera frame.
     * This mirrors the WebRTC target rendering (full viewport, rotation baked in, stream look
     * applied) instead of the preview/recorder cover-fit. The encoder size is fixed when the
     * transmission starts, so the phone should already be in the desired orientation.
     */
    private fun renderLiveEncoderFrame() {
        if (liveEncoderEgl == EGL14.EGL_NO_SURFACE || liveEncoderW <= 0 || liveEncoderH <= 0) return
        try {
            var ptsNs = System.nanoTime()
            if (ptsNs <= lastLiveEncoderPtsNs) ptsNs = lastLiveEncoderPtsNs + 1_000_000L
            lastLiveEncoderPtsNs = ptsNs
            EGL14.eglMakeCurrent(display, liveEncoderEgl, liveEncoderEgl, context)
            GLES20.glViewport(0, 0, liveEncoderW, liveEncoderH)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            streamRenderPass = true
            try {
                if (adaptiveHoldActive) {
                    drawHold(0, adaptiveHoldScale(), 1f)
                } else {
                    drawLive(liveRotation(), swZoom, 1f)
                }
            } finally {
                streamRenderPass = false
            }
            EGLExt.eglPresentationTimeANDROID(display, liveEncoderEgl, ptsNs)
            EGL14.eglSwapBuffers(display, liveEncoderEgl)
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
        } catch (error: Exception) {
            Log.w(tag, "USB encoder frame render failed", error)
        }
    }

    private fun stmIncludesRotation(matrix: FloatArray): Boolean =
        (abs(matrix[0]) + abs(matrix[5])) < (abs(matrix[1]) + abs(matrix[4]))

    // Active input accessors: the displayed adaptive source when
    // configured, otherwise the single-source texture/matrix/size.
    // GL thread only (liveOutputDimensions uses the volatile snapshot).
    private fun activeOesTexture(): Int =
        displayedAdaptiveSource()?.texture ?: oesTex

    private fun activeStm(): FloatArray =
        displayedAdaptiveSource()?.matrix ?: stm

    private fun activeFrameWidth(): Int =
        displayedAdaptiveSource()?.config?.width ?: camW

    private fun activeFrameHeight(): Int =
        displayedAdaptiveSource()?.config?.height ?: camH

    private fun activeSensorOrientation(): Int =
        if (adaptiveConfigured && adaptiveDisplayedWidth > 0) {
            adaptiveDisplayedOrientation
        } else {
            sensorOrientation
        }

    private fun streamRotationDegrees(): Int =
        (activeSensorOrientation() - displayRotationDegrees + 360) % 360

    private fun liveRotation(): Int {
        val source = displayedAdaptiveSource()
        return if (source != null) {
            cameraTextureRotationDegrees(
                source.orientationDegrees,
                displayRotationDegrees,
                // YUV matrix is crop+flip only, never a baked rotation.
                !source.isYuv && stmIncludesRotation(source.matrix)
            )
        } else {
            cameraTextureRotationDegrees(
                sensorOrientation,
                displayRotationDegrees,
                stmIncludesRotation(stm)
            )
        }
    }

    fun setStreamLook(matrix: FloatArray?, vignette: Float, grain: Float) {
        require(matrix == null || matrix.size == 20) { "Color matrix must contain 20 values" }
        val active = matrix != null || vignette > 0.001f || grain > 0.001f
        streamLook = if (!active) null else StreamLook(
            matrix = matrix?.copyOf() ?: floatArrayOf(
                1f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, 1f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            ),
            vignette = vignette.coerceIn(0f, 1f),
            grain = grain.coerceIn(0f, 1f)
        )
    }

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
        if (hold) drawHold(0, scale, 1f) else drawLive(liveRotation(), scale, 1f)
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
        if (horizonEnabled) {
            val dtSec = if (lastHorizonTickNs == 0L) 0.016f
            else ((nowNs - lastHorizonTickNs) / 1e9f).coerceIn(0.001f, 0.05f)
            // 35 ms time constant on top of the sensor smoothing: steady
            // horizon without a rubber-band feel while walking.
            val alpha = 1f - exp(-dtSec / 0.035f)
            horizonSmoothedRollDeg = HorizonMath.smoothRollUnwrapped(
                horizonSmoothedRollDeg,
                HorizonMath.clampRoll(horizonTargetRollDeg, horizonMaxRollDeg),
                alpha
            )
        }
        lastHorizonTickNs = nowNs
        if (mode == Mode.NORMAL) {
            curBlur = 0f
            curResidual = 1f
            if (TransitionTuning.zoomInterpolationEnabled) {
                val dtSec = if (lastSubFrameTickNs == 0L) 0.008f
                else ((nowNs - lastSubFrameTickNs) / 1e9f).coerceIn(0.001f, 0.032f)
                // 12 ms time constant: tracks the target at 120Hz, eliminating HAL micro-stutters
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
                if (adaptiveHoldActive) {
                    // Held frame follows the requested magnification
                    // as a crop of the previous lens until the new
                    // lens delivers; no transition blur in the file.
                    curHold = adaptiveHoldScale()
                    curResidual = 1f
                    curBlur = 0f
                } else {
                    curResidual = holdResidual
                    curBlur = TransitionTuning.blurMax * smooth((nowNs - gapStartNs) / 1e6 / TransitionTuning.blurInMs.coerceAtLeast(1f))
                }
            }
            Mode.REVEAL -> {
                val p = ((nowNs - revealStartNs) / 1e6 / TransitionTuning.revealMs).coerceIn(0.0, 1.0)
                val match = matchScale()
                curSNew = 1f + (match - 1f) * (1f - ease(p))
                val e = ease(p)
                curResidual = 1f + (holdResidual - 1f) * (1f - e)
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

    private fun renderFrameAll(previewOnly: Boolean = false, sensorTimestampNs: Long = 0L) {
        if (!started || !gotFirstFrame) return
        val now = SystemClock.elapsedRealtimeNanos()
        updateAnimation(now)
        val pts = if (now <= lastPtsNs) lastPtsNs + 1_000_000L else now
        lastPtsNs = pts
        try {
            if (previewEgl != EGL14.EGL_NO_SURFACE) renderTo(previewEgl, previewW, previewH, true, pts)
            if (!previewOnly && recorderEgl != EGL14.EGL_NO_SURFACE) {
                val gate = timelapseGate
                if (gate != null) {
                    // Only selected frames reach the encoder, with the
                    // selector's consecutive PTS. Preview above is unaffected.
                    val timelapsePts = if (sensorTimestampNs > 0L) gate(sensorTimestampNs) else null
                    if (timelapsePts != null) {
                        renderTo(recorderEgl, recorderW, recorderH, false, timelapsePts)
                    }
                } else {
                    var recPts = System.nanoTime()
                    if (recPts <= lastRecPtsNs) recPts = lastRecPtsNs + 1_000_000L
                    lastRecPtsNs = recPts
                    renderTo(recorderEgl, recorderW, recorderH, false, recPts)
                }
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
        currentRenderPreview = isPreview
        // Cover-fit the upright camera frame into the surface: a 4:3 recorder/preview surface crops the
        // 9:16 frame at top/bottom instead of squeezing it.
        val cinematicFinal = cinematicEnabled && mode == Mode.NORMAL &&
            sceneTex != 0 && composedW > 0 && composedH > 0 &&
            videoColorProfile == VideoColorProfile.OFF
        val frameAspect = if (adaptiveHoldActive && holdW > 0 && holdH > 0) {
            holdW.toFloat() / holdH.toFloat()
        } else if (cinematicFinal) {
            composedW.toFloat() / composedH.toFloat()
        } else {
            (min(activeFrameWidth(), activeFrameHeight()).toFloat() /
                max(activeFrameWidth(), activeFrameHeight()).coerceAtLeast(1).toFloat())
                .coerceAtLeast(0.1f)
        }
        val surfAspect = w.toFloat() / h.toFloat()
        val vpW: Int
        val vpH: Int
        if (surfAspect > frameAspect) { vpW = w; vpH = (w / frameAspect).toInt() } else { vpH = h; vpW = (h * frameAspect).toInt() }
        GLES20.glViewport((w - vpW) / 2, (h - vpH) / 2, vpW, vpH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val rot = liveRotation()
        // Horizon Lock applies to the live frame and to the (unrotated) hold
        // frame alike, so a lens switch does not un-level the picture. The
        // crop is the locked pre-crop for the maximum angle at the cover-fit
        // viewport aspect (the frame aspect, identical for preview and
        // recorder): constant while rotating, only counter-rotation moves.
        val horizonAspect = vpW.toFloat() / vpH.coerceAtLeast(1).toFloat()
        val horizonCrop = horizonCropFor(horizonAspect)
        when (mode) {
            Mode.NORMAL -> {
                if (cinematicFinal) {
                    // Two-stage split: recorder always receives the
                    // sharp scene (master); preview receives the
                    // current frame composed with the latest fresh
                    // mask, or the sharp current scene when the mask
                    // is stale/absent or the preview effect is off.
                    val debugCompose = cinematicPreviewEffectEnabled &&
                        maskReady &&
                        (BuildConfig.DEBUG || cinematicDebugEnabled) &&
                        cinematicDebugView != 0
                    val finalTex = if (isPreview && composedReady &&
                        (cinematicPreviewUsable(
                            SystemClock.elapsedRealtime()
                        ) || debugCompose)
                    ) {
                        composedTex
                    } else {
                        sceneTex
                    }
                    cinematicFinalPass = true
                    try {
                        val prog = texProg
                        if (prog != null) {
                            draw(
                                prog, GLES20.GL_TEXTURE_2D, finalTex,
                                identity, 0, 1f, 1f
                            )
                        }
                    } finally {
                        cinematicFinalPass = false
                    }
                } else {
                val sw = swZoom
                val residualScale = if (TransitionTuning.zoomInterpolationEnabled && isPreview && !nativeZoom) {
                    (smoothRenderMag / (camMag.coerceAtLeast(0.05f) * sw)).coerceIn(0.82f, 1.28f)
                } else 1f
                drawLive(rot, residualScale * sw, 1f, horizonEnabled, horizonAspect, horizonCrop)
                }
            }
            Mode.GAP -> drawHold(
                0, curHold * (if (isPreview) curResidual else 1f), 1f,
                horizonEnabled, horizonAspect, horizonCrop
            )
            Mode.REVEAL -> {
                val pr = if (isPreview) curResidual else 1f
                drawHold(0, curHold * pr, 1f, horizonEnabled, horizonAspect, horizonCrop)
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                gainOn = true
                drawLive(rot, curSNew * pr * swZoom, curAlpha, horizonEnabled, horizonAspect, horizonCrop)
                gainOn = false
                GLES20.glDisable(GLES20.GL_BLEND)
            }
        }
        if (!isPreview) EGLExt.eglPresentationTimeANDROID(display, egl, ptsNs)
        EGL14.eglSwapBuffers(display, egl)
    }

    private fun draw(
        p: Prog, target: Int, tex: Int, matrix: FloatArray, rotDeg: Int, scale: Float, alpha: Float,
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f,
        uvTex: Int = 0, yuvYScaleX: Float = 1f, yuvUvScaleX: Float = 1f,
        yuvYOffsetX: Float = 0f, yuvUvOffsetX: Float = 0f
    ) {
        val blur = if (mode == Mode.NORMAL || statPass || cinematicFinalPass) 0f else curBlur
        val profileActive = videoColorProfile != VideoColorProfile.OFF &&
            !statPass && !streamRenderPass && !cinematicFinalPass
        val adaptiveGain = if (adaptiveGainDraw && !statPass &&
            !profileActive
        ) {
            currentAdaptiveTransitionGain()
        } else null
        val g = adaptiveGain
            ?: if (gainOn && !statPass && !profileActive) gain else ones
        val effectiveZoom = max(scale, camMag)
        val sharpen = if (!profileActive && !statPass && !cinematicFinalPass && blur < 0.002f && effectiveZoom > 1.04f) {
            TransitionTuning.effectiveGlSharpen * ((effectiveZoom - 1.04f) / 1.5f).coerceIn(0f, 1f)
        } else 0f

        GLES20.glUseProgram(p.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(p.uTex, 0)
        if (uvTex != 0) {
            // Adaptive YUV: Y on unit 0 (uTexY), UV on unit 1 (uTexUv).
            // The YUV fragment declares no uMaskTex, so unit 1 is free.
            if (p.uTexY >= 0) GLES20.glUniform1i(p.uTexY, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, uvTex)
            if (p.uTexUv >= 0) GLES20.glUniform1i(p.uTexUv, 1)
            if (p.uYuvYTransform >= 0) {
                GLES20.glUniform2f(p.uYuvYTransform, yuvYScaleX, yuvYOffsetX)
            }
            if (p.uYuvUvTransform >= 0) {
                GLES20.glUniform2f(
                    p.uYuvUvTransform, yuvUvScaleX, yuvUvOffsetX
                )
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
        GLES20.glUniformMatrix4fv(p.uStm, 1, false, matrix, 0)
        GLES20.glUniform1f(p.uScale, scale.coerceAtLeast(0.01f))
        // Horizon Lock is preview+recorder only: never the statistics pass
        // (meanOf) and never the LIVE stream/encoder passes.
        val horizonActive = applyHorizon && horizonEnabled && !statPass && !streamRenderPass && !cinematicFinalPass && !cinematicInternalPass
        if (p.uHorizonCos >= 0) {
            val rad = if (horizonActive) {
                HorizonMath.clampRoll(horizonSmoothedRollDeg, horizonMaxRollDeg).toDouble() *
                    Math.PI / 180.0
            } else 0.0
            GLES20.glUniform1f(p.uHorizonCos, kotlin.math.cos(rad).toFloat())
            GLES20.glUniform1f(p.uHorizonSin, kotlin.math.sin(rad).toFloat())
            // aTex axes swap at 90/270 quad rotation: invert the aspect or
            // the correction is compressed to a few degrees in portrait.
            GLES20.glUniform1f(
                p.uHorizonAspect,
                if (horizonActive) HorizonMath.shaderAspectForRotation(horizonAspect, rotDeg) else 1f
            )
            GLES20.glUniform1f(p.uHorizonCrop, if (horizonActive) horizonCrop.coerceAtLeast(1f) else 1f)
        }
        // Hyperlapse correction is preview+recorder only, like Horizon Lock.
        val hyperActive = hyperlapseEnabled && !statPass && !streamRenderPass && !cinematicFinalPass && !cinematicInternalPass
        if (p.uHyperCrop >= 0) {
            if (hyperActive) {
                // aTex axes rotate with the quad: rotate the shift into
                // texture space so it always moves the upright image.
                val (sx, sy) = when (((rotDeg % 360) + 360) % 360) {
                    90 -> hyperShiftY to -hyperShiftX
                    180 -> -hyperShiftX to -hyperShiftY
                    270 -> -hyperShiftY to hyperShiftX
                    else -> hyperShiftX to hyperShiftY
                }
                GLES20.glUniform2f(p.uHyperShift, sx, sy)
                val rad = hyperRollDeg.toDouble() * Math.PI / 180.0
                GLES20.glUniform1f(p.uHyperCos, kotlin.math.cos(rad).toFloat())
                GLES20.glUniform1f(p.uHyperSin, kotlin.math.sin(rad).toFloat())
                GLES20.glUniform1f(p.uHyperCrop, HyperlapseMath.CROP_SCALE)
                if (p.uHyperAspect >= 0) {
                    GLES20.glUniform1f(
                        p.uHyperAspect,
                        HorizonMath.shaderAspectForRotation(horizonAspect, rotDeg)
                    )
                }
            } else {
                GLES20.glUniform2f(p.uHyperShift, 0f, 0f)
                GLES20.glUniform1f(p.uHyperCos, 1f)
                GLES20.glUniform1f(p.uHyperSin, 0f)
                GLES20.glUniform1f(p.uHyperCrop, 1f)
                if (p.uHyperAspect >= 0) GLES20.glUniform1f(p.uHyperAspect, 1f)
            }
        }
        GLES20.glUniform1f(p.uAlpha, alpha)
        GLES20.glUniform1f(p.uBlur, blur)
        GLES20.glUniform3f(p.uGain, g[0], g[1], g[2])
        if (p.uSharpen >= 0) GLES20.glUniform1f(p.uSharpen, sharpen)
        if (p.uTexelStep >= 0) GLES20.glUniform2f(p.uTexelStep, 1f / activeFrameWidth().coerceAtLeast(1), 1f / activeFrameHeight().coerceAtLeast(1))
        val look = if (streamRenderPass && !profileActive) streamLook else null
        if (p.uLookEnabled >= 0) GLES20.glUniform1f(p.uLookEnabled, if (look == null) 0f else 1f)
        if (look != null) {
            val m = look.matrix
            GLES20.glUniform4f(p.uLookRow0, m[0], m[1], m[2], m[3])
            GLES20.glUniform4f(p.uLookRow1, m[5], m[6], m[7], m[8])
            GLES20.glUniform4f(p.uLookRow2, m[10], m[11], m[12], m[13])
            GLES20.glUniform3f(p.uLookBias, m[4] / 255f, m[9] / 255f, m[14] / 255f)
            GLES20.glUniform1f(p.uVignette, look.vignette)
            GLES20.glUniform1f(p.uGrain, look.grain)
            GLES20.glUniform1f(p.uNoiseSeed, (SystemClock.elapsedRealtime() % 1000L) / 1000f)
        }
        if (p.uCinematic >= 0) GLES20.glUniform1f(p.uCinematic, 0f)
        if (p.uMaskTex >= 0) GLES20.glUniform1i(p.uMaskTex, 1)
        if (p.uBlurTex >= 0) GLES20.glUniform1i(p.uBlurTex, 2)
        val (uvRotCos, uvRotSin) = when (((rotDeg % 360) + 360) % 360) {
            90 -> 0f to -1f
            180 -> -1f to 0f
            270 -> 0f to 1f
            else -> 1f to 0f
        }
        if (p.uUvRotCos >= 0) GLES20.glUniform1f(p.uUvRotCos, uvRotCos)
        if (p.uUvRotSin >= 0) GLES20.glUniform1f(p.uUvRotSin, uvRotSin)
        if (p.uColorTransform >= 0) {
            val transform = when {
                !profileActive || internalColorPass -> 0f
                videoColorProfile == VideoColorProfile.LOG10 ->
                    if (currentRenderPreview && logPreviewLut) 2f else 1f
                else -> 3f // Flat: HAL tonemap already applied, bypass here.
            }
            GLES20.glUniform1f(p.uColorTransform, transform)
        }
        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 8, posBuf)
        GLES20.glEnableVertexAttribArray(p.aTex)
        GLES20.glVertexAttribPointer(p.aTex, 2, GLES20.GL_FLOAT, false, 8, texBufs[(rotDeg / 90) and 3])
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(p.aPos)
        GLES20.glDisableVertexAttribArray(p.aTex)
    }

    private fun drawOes(
        rot: Int, scale: Float, alpha: Float,
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f,
        texture: Int = activeOesTexture(),
        matrix: FloatArray = activeStm()
    ) {
        val p = oesProg ?: return
        draw(p, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture, matrix,
            rot, scale, alpha, applyHorizon, horizonAspect, horizonCrop)
    }

    /** One adaptive source at the current display-zoom crop. */
    private fun drawAdaptiveSource(
        source: AdaptiveSource,
        rot: Int,
        alpha: Float,
        applyHorizon: Boolean = false,
        horizonAspect: Float = 1f,
        horizonCrop: Float = 1f,
        scaleFactor: Float = 1f
    ) {
        val cropScale = ((trackMag /
            source.config.lensFactor.coerceAtLeast(0.05f)) * scaleFactor)
            .coerceIn(0.01f, MAX_ADAPTIVE_CROP_SCALE)
        if (source.isYuv) {
            drawYuv(source, rot, cropScale, alpha,
                applyHorizon, horizonAspect, horizonCrop)
        } else {
            drawOes(rot, cropScale, alpha,
                applyHorizon, horizonAspect, horizonCrop,
                texture = source.texture, matrix = source.matrix)
        }
    }

    /**
     * Adaptive crop for a live draw: desired total magnification over
     * the displayed source's lens factor, so switching lenses keeps
     * the same framing and only the digital crop changes. Preview
     * follows the interpolated magnification (smooth zoom), recorder,
     * cinematic scene and live use the settled target. Statistics and
     * hold-capture passes keep their caller-provided scale.
     */
    private fun adaptiveCropScale(baseScale: Float): Float {
        if (!adaptiveConfigured || statPass || internalColorPass) {
            return baseScale
        }
        val source = displayedAdaptiveSource() ?: return baseScale
        val desiredMag =
            if (currentRenderPreview && !streamRenderPass && !cinematicInternalPass) {
                smoothRenderMag
            } else {
                trackMag
            }
        return (desiredMag / source.config.lensFactor)
            .coerceIn(1f, MAX_ADAPTIVE_CROP_SCALE)
    }

    /**
     * Displayed adaptive YUV source through the YUV->RGB program.
     * Same vertex transform (rotation quad, cover aspect from the
     * caller, horizon/hyperlapse), same adaptive crop scale and same
     * fragment effects as OES; only sampling/conversion differs.
     */
    private fun drawYuv(
        source: AdaptiveSource,
        rot: Int, scale: Float, alpha: Float,
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f
    ) {
        val p = yuvProg ?: return
        if (source.uploadedFrameCount == 0L || source.uvTexture == 0) return
        draw(p, GLES20.GL_TEXTURE_2D, source.texture, source.matrix,
            rot, scale, alpha, applyHorizon, horizonAspect, horizonCrop,
            uvTex = source.uvTexture,
            yuvYScaleX = source.yuvYScaleX,
            yuvUvScaleX = source.yuvUvScaleX,
            yuvYOffsetX = source.yuvYOffsetX,
            yuvUvOffsetX = source.yuvUvOffsetX)
    }

    /** Live camera frame: the denoised copy when available, otherwise the raw OES texture. */
    private fun drawLive(
        rot: Int, scale: Float, alpha: Float,
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f
    ) {
        val effectiveScale = adaptiveCropScale(scale)
        val adaptive = displayedAdaptiveSource()
        if (adaptive != null && adaptiveConfigured && !statPass) {
            // Colour gain on the new source always; optional
            // crossfade draws the old source (or pair-change hold
            // frame) underneath at the same display-zoom crop.
            // This single drawLive path feeds preview, recorder,
            // live encoder and stream, so all of them match.
            val crossAlpha = adaptiveCrossfadeAlphaNow()
            val fromSource = adaptiveTransitionFromId?.let { id ->
                adaptiveSources.firstOrNull { it.config.id == id }
            }
            // Hold capture (internalColorPass) bakes a headroom
            // crop: scale every layer by the same factor, never
            // draw the hold texture into itself, and do not bake
            // the transition gain into the frozen frame.
            val displayedCrop = (trackMag /
                adaptive.config.lensFactor.coerceAtLeast(0.05f))
                .coerceIn(1f, MAX_ADAPTIVE_CROP_SCALE)
            val scaleFactor = if (internalColorPass) {
                effectiveScale / displayedCrop
            } else 1f
            val fading = crossAlpha < 1f &&
                adaptiveTransitionToId == adaptive.config.id &&
                (adaptiveTransitionFromHold || fromSource != null) &&
                !(internalColorPass && adaptiveTransitionFromHold)
            if (fading) {
                if (adaptiveTransitionFromHold && holdTex != 0) {
                    drawHold(
                        0, adaptiveHoldScale() * scaleFactor, alpha,
                        applyHorizon, horizonAspect, horizonCrop
                    )
                } else if (fromSource != null) {
                    drawAdaptiveSource(
                        fromSource, rot, alpha,
                        applyHorizon, horizonAspect, horizonCrop,
                        scaleFactor = scaleFactor
                    )
                }
                GLES20.glEnable(GLES20.GL_BLEND)
                GLES20.glBlendFunc(
                    GLES20.GL_SRC_ALPHA,
                    GLES20.GL_ONE_MINUS_SRC_ALPHA
                )
                try {
                    adaptiveGainDraw = !internalColorPass
                    drawAdaptiveSource(
                        adaptive, rot, alpha * crossAlpha,
                        applyHorizon, horizonAspect, horizonCrop,
                        scaleFactor = scaleFactor
                    )
                } finally {
                    adaptiveGainDraw = false
                    GLES20.glDisable(GLES20.GL_BLEND)
                }
            } else {
                try {
                    adaptiveGainDraw = !internalColorPass
                    drawAdaptiveSource(
                        adaptive, rot, alpha,
                        applyHorizon, horizonAspect, horizonCrop,
                        scaleFactor = scaleFactor
                    )
                } finally {
                    adaptiveGainDraw = false
                }
            }
        } else if (adaptive != null && adaptive.isYuv) {
            // Denoise bypassed for YUV (OES-only shader, see
            // runDenoisePass); everything downstream of drawLive
            // (preview/recorder/live/cinematic scene/hold) is shared.
            drawYuv(adaptive, rot, effectiveScale, alpha,
                applyHorizon, horizonAspect, horizonCrop)
        } else if (!adaptiveConfigured && dnEnabled && dnValid &&
            dnTex[dnCur] != 0
        ) {
            // Denoise history/texture belong to the single-source
            // pipeline; adaptive sources draw directly so a stale
            // denoise texture can never tint/replace a lens frame.
            val p = texProg ?: return
            // dnTex is already upright (rotation baked in by the denoise pass), like holdTex.
            draw(p, GLES20.GL_TEXTURE_2D, dnTex[dnCur], identity, 0, effectiveScale, alpha,
                applyHorizon, horizonAspect, horizonCrop)
        } else {
            drawOes(rot, effectiveScale, alpha, applyHorizon, horizonAspect, horizonCrop)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Denoise pass
    // ---------------------------------------------------------------------------------------------

    private fun buildDenoiseProgram(): DnProg? {
        if (dnProg != null) return dnProg
        if (dnBuildFailed) return null
        return try {
            val vs = GlVideoShaders.denoiseVertex
            val fs = GlVideoShaders.denoiseFragment
            DnProg(buildProgram(vs, fs)).also { dnProg = it }
        } catch (e: Throwable) {
            Log.w(tag, "denoise shader unavailable", e)
            dnBuildFailed = true
            dnEnabled = false
            null
        }
    }

    private fun ensureDenoiseTargets(w: Int, h: Int) {
        if (dnTex[0] != 0 && dnW == w && dnH == h) return
        for (i in 0..1) {
            if (dnTex[i] != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(dnTex[i]), 0)
                GLES20.glDeleteFramebuffers(1, intArrayOf(dnFbo[i]), 0)
            }
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            dnTex[i] = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dnTex[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val f = IntArray(1)
            GLES20.glGenFramebuffers(1, f, 0)
            dnFbo[i] = f[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dnFbo[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, dnTex[i], 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        dnW = w
        dnH = h
        dnHavePrev = false
        dnCur = 0
    }

    /**
     * Once per new camera frame: renders the OES frame (rotation baked in, like the hold texture) through the
     * denoise shader into a ping-pong texture. Preview, recorder and the 120 Hz ticks all read that result.
     */
    private fun runDenoisePass() {
        if (!dnEnabled) { dnValid = false; dnWasEnabled = false; return }
        if (adaptiveConfigured) {
            // Adaptive sources bypass temporal denoise: the YUV shader
            // cannot feed the OES denoise program, and for OES the
            // temporal blend (alpha up to 0.86) is perceived delay and
            // ghosting on lens switches. Latency wins in this mode;
            // drawLive draws the displayed source directly.
            dnValid = false
            dnHavePrev = false
            return
        }
        if (!dnWasEnabled) { dnHavePrev = false; dnWasEnabled = true }
        val prog = buildDenoiseProgram() ?: run { dnValid = false; return }
        try {
            // Displayed adaptive source size when configured (targets
            // reallocates on a size-changing switch; temporal history
            // was already invalidated by the activation).
            val w = min(activeFrameWidth(), activeFrameHeight())
            val h = max(activeFrameWidth(), activeFrameHeight())
            ensureDenoiseTargets(w, h)
            val target = 1 - dnCur
            val st = dnStrength
            val isoT = (ln(sensorIso.coerceAtLeast(50f) / 100f) / ln(2f) / 5f).coerceIn(0f, 1f)
            val sigma = (0.008f * sqrt(sensorIso.coerceAtLeast(50f) / 100f) * st).coerceIn(0.006f, 0.09f)
            val spatial = ((0.30f + 0.45f * isoT) * st).coerceIn(0f, 0.85f)
            val temporal = ((0.45f + 0.30f * isoT) * st).coerceIn(0f, 0.86f)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dnFbo[target])
            GLES20.glViewport(0, 0, w, h)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glUseProgram(prog.id)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, activeOesTexture())
            GLES20.glUniform1i(prog.uTex, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dnTex[dnCur])
            GLES20.glUniform1i(prog.uPrev, 1)
            GLES20.glUniformMatrix4fv(prog.uStm, 1, false, activeStm(), 0)
            GLES20.glUniform2f(prog.uStep, 1f / activeFrameWidth().coerceAtLeast(1), 1f / activeFrameHeight().coerceAtLeast(1))
            GLES20.glUniform1f(prog.uSpatial, spatial)
            GLES20.glUniform1f(prog.uTemporal, temporal)
            GLES20.glUniform1f(prog.uSigma, sigma)
            GLES20.glUniform1f(prog.uHavePrev, if (dnHavePrev) 1f else 0f)
            GLES20.glEnableVertexAttribArray(prog.aPos)
            GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 8, posBuf)
            GLES20.glEnableVertexAttribArray(prog.aTex)
            GLES20.glVertexAttribPointer(prog.aTex, 2, GLES20.GL_FLOAT, false, 8, texBufs[(liveRotation() / 90) and 3])
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(prog.aPos)
            GLES20.glDisableVertexAttribArray(prog.aTex)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

            dnCur = target
            dnHavePrev = true
            dnValid = true
        } catch (e: Throwable) {
            Log.w(tag, "denoise pass failed", e)
            dnValid = false
            dnEnabled = false
        }
    }

    private fun drawHold(
        rot: Int, scale: Float, alpha: Float,
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f
    ) {
        val p = texProg ?: return
        if (holdTex == 0) return
        // holdTex is captured unrotated (captureHold never applies Horizon
        // Lock); rotating it here keeps GAP/REVEAL level like the live frame.
        draw(p, GLES20.GL_TEXTURE_2D, holdTex, identity, rot, scale, alpha,
            applyHorizon, horizonAspect, horizonCrop)
    }

    private fun captureHold(bakedCropScale: Float = 1f) {
        val w = min(activeFrameWidth(), activeFrameHeight())
        val h = max(activeFrameWidth(), activeFrameHeight())
        if (holdTex == 0 || holdW != w || holdH != h) {
            val t = IntArray(1)
            if (holdTex != 0) { t[0] = holdTex; GLES20.glDeleteTextures(1, t, 0) }
            GLES20.glGenTextures(1, t, 0)
            holdTex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, holdTex)
            if (tenBit) {
                GLES20.glTexImage2D(
                    GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGB10_A2, w, h, 0,
                    GLES20.GL_RGBA, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, null
                )
            } else {
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            }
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
        // Store the raw camera values; the LOG transform runs once when the
        // hold frame is drawn to preview/recorder, never twice.
        internalColorPass = true
        cinematicInternalPass = true
        try {
            drawLive(liveRotation(), bakedCropScale, 1f)
        } finally {
            cinematicInternalPass = false
            internalColorPass = false
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    companion object {
        private const val MAX_TRANSITION_SCALE = 4f
        private const val STAT = 24
        private const val MAX_STREAM_TARGETS = 4
        private const val PREVIEW_BLUR_PASSES = 3
        private const val MAX_ADAPTIVE_SOURCES = 4
        private const val ADAPTIVE_RECENT_FRAME_MS = 250L
        private const val ADAPTIVE_WATCHDOG_MS = 50L
        private const val ADAPTIVE_STATUS_PERIOD_MS = 500L
        private const val MAX_ADAPTIVE_CROP_SCALE = 64f
    }
}

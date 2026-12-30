package it.frafol.camera

import android.graphics.Matrix as AndroidMatrix
import android.hardware.DataSpace
import android.opengl.GLES30
import android.os.Build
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
                        acc += texture2D(uTex, vCenter + d * k).rgb;
                    }
                    gl_FragColor = vec4(applyColorTransform(applyStreamLook(acc / 8.0) * uGain), uAlpha);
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
                "varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;\n" + blurBody
        }

        fun fragment2d(tenBit: Boolean): String {
            val precision = if (tenBit) "precision highp float; " else "precision mediump float; "
            val colorUniform = "uniform float uColorTransform; "
            return precision + "uniform sampler2D uTex; uniform float uAlpha; uniform float uBlur; uniform vec3 uGain; uniform float uSharpen; uniform vec2 uTexelStep; $lookUniforms$cineUniforms$colorUniform" +
                "varying vec2 vTex; varying vec2 vCenter; varying vec2 vUv;\n" + blurBody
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
    }

    private data class StreamLook(val matrix: FloatArray, val vignette: Float, val grain: Float)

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
            renderFrameAll()
            handler.postDelayed(this, 8) // 120 Hz during sensor switch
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
        camW = width
        camH = height
        st?.setDefaultBufferSize(width, height)
        camSurface
    }

    fun setStreamFrameSink(sink: ((VideoFrame) -> Unit)?) {
        streamFrameSink = sink
    }

    /** Upright dimensions of the frame the LIVE pipeline currently produces. */
    fun liveOutputDimensions(): Pair<Int, Int> =
        streamBufferDimensions(camW, camH, streamRotationDegrees())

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
        val next = z.coerceIn(1f, 4f)
        if (kotlin.math.abs(next - swZoom) > swZoom * 0.03f) {
            invalidateCinematicMask()
        }
        swZoom = next
    }
    val softwareZoom: Float get() = swZoom

    fun setCameraMag(m: Float) {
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
        sync {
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
        composedReady = false
        sensorTimestamps.clear()
        display = EGL14.EGL_NO_DISPLAY
        context = EGL14.EGL_NO_CONTEXT
    }

    private fun onFrameAvailable() {
        val s = st ?: return
        if (!started) return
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
            Mode.NORMAL -> renderFrameAll(previewOnly = false, sensorTimestampNs = frameSensorTimestampNs)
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
            val (outWidth, outHeight) = streamBufferDimensions(camW, camH, outputRotation)
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            val target = acquireStreamTarget(outWidth, outHeight) ?: return
            try {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.fbo)
                GLES20.glViewport(0, 0, target.width, target.height)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                streamRenderPass = true
                try {
                    drawLive(textureRotation, swZoom, 1f)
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
                drawLive(liveRotation(), swZoom, 1f)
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

    private fun stmIncludesRotation(): Boolean =
        (abs(stm[0]) + abs(stm[5])) < (abs(stm[1]) + abs(stm[4]))

    private fun streamRotationDegrees(): Int =
        (sensorOrientation - displayRotationDegrees + 360) % 360

    private fun liveRotation(): Int = cameraTextureRotationDegrees(
        sensorOrientation,
        displayRotationDegrees,
        stmIncludesRotation()
    )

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
                curResidual = holdResidual
                curBlur = TransitionTuning.blurMax * smooth((nowNs - gapStartNs) / 1e6 / TransitionTuning.blurInMs.coerceAtLeast(1f))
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
        val frameAspect = if (cinematicFinal) {
            composedW.toFloat() / composedH.toFloat()
        } else {
            (min(camW, camH).toFloat() / max(camW, camH).coerceAtLeast(1).toFloat())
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
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f
    ) {
        val blur = if (mode == Mode.NORMAL || statPass || cinematicFinalPass) 0f else curBlur
        val profileActive = videoColorProfile != VideoColorProfile.OFF &&
            !statPass && !streamRenderPass && !cinematicFinalPass
        val g = if (gainOn && !statPass && !profileActive) gain else ones
        val effectiveZoom = max(scale, camMag)
        val sharpen = if (!profileActive && !statPass && !cinematicFinalPass && blur < 0.002f && effectiveZoom > 1.04f) {
            TransitionTuning.effectiveGlSharpen * ((effectiveZoom - 1.04f) / 1.5f).coerceIn(0f, 1f)
        } else 0f

        GLES20.glUseProgram(p.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(p.uTex, 0)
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
        if (p.uTexelStep >= 0) GLES20.glUniform2f(p.uTexelStep, 1f / camW.coerceAtLeast(1), 1f / camH.coerceAtLeast(1))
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
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f
    ) {
        val p = oesProg ?: return
        draw(p, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, stm, rot, scale, alpha,
            applyHorizon, horizonAspect, horizonCrop)
    }

    /** Live camera frame: the denoised copy when available, otherwise the raw OES texture. */
    private fun drawLive(
        rot: Int, scale: Float, alpha: Float,
        applyHorizon: Boolean = false, horizonAspect: Float = 1f, horizonCrop: Float = 1f
    ) {
        if (dnEnabled && dnValid && dnTex[dnCur] != 0) {
            val p = texProg ?: return
            // dnTex is already upright (rotation baked in by the denoise pass), like holdTex.
            draw(p, GLES20.GL_TEXTURE_2D, dnTex[dnCur], identity, 0, scale, alpha,
                applyHorizon, horizonAspect, horizonCrop)
        } else {
            drawOes(rot, scale, alpha, applyHorizon, horizonAspect, horizonCrop)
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
        if (!dnWasEnabled) { dnHavePrev = false; dnWasEnabled = true }
        val prog = buildDenoiseProgram() ?: run { dnValid = false; return }
        try {
            val w = min(camW, camH)
            val h = max(camW, camH)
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
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES20.glUniform1i(prog.uTex, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, dnTex[dnCur])
            GLES20.glUniform1i(prog.uPrev, 1)
            GLES20.glUniformMatrix4fv(prog.uStm, 1, false, stm, 0)
            GLES20.glUniform2f(prog.uStep, 1f / camW.coerceAtLeast(1), 1f / camH.coerceAtLeast(1))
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

    private fun captureHold() {
        val w = min(camW, camH)
        val h = max(camW, camH)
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
            drawLive(liveRotation(), 1f, 1f)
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
    }
}

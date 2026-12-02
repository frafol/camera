package it.frafol.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.os.SystemClock
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * REAL live portrait preview.
 *
 * Every ~70-150 ms the current preview frame is segmented by a small neural network (u2netp) and, every few
 * frames, by a depth network (MiDaS). The same [BokehRenderer] used for the final photo then produces the blurred
 * background, which is drawn over the live preview with the subject cut out (transparent), so the subject stays
 * perfectly sharp and live while the background is genuinely blurred.
 *
 * [origin] is the top-left corner of the preview box inside the parent (px).
 */
@Composable
fun PortraitLiveBokeh(
    previewView: PreviewView,
    origin: Offset,
    subjectNorm: PointF,
    aperture: Float,
    blurStrength: Float,
    lifecycleOwner: LifecycleOwner
) {
    val context = LocalContext.current.applicationContext
    val density = LocalDensity.current
    val subjectState = rememberUpdatedState(subjectNorm)
    val apertureState = rememberUpdatedState(aperture)
    val strengthState = rememberUpdatedState(blurStrength)
    var overlay by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(previewView) {
        BokehModels.startDownloadIfNeeded(context)
        withContext(Dispatchers.Default) {
            runLiveBokeh(
                context = context,
                previewView = previewView,
                lifecycleOwner = lifecycleOwner,
                subject = { subjectState.value },
                aperture = { apertureState.value },
                strength = { strengthState.value },
                publish = { bmp -> overlay = bmp?.asImageBitmap() }
            )
        }
    }
    DisposableEffect(Unit) { onDispose { overlay = null } }

    val ov = overlay
    val pw = previewView.width
    val ph = previewView.height
    if (ov != null && pw > 0 && ph > 0) {
        Image(
            bitmap = ov,
            contentDescription = null,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier
                .offset { IntOffset(origin.x.roundToInt(), origin.y.roundToInt()) }
                .requiredSize(with(density) { pw.toDp() }, with(density) { ph.toDp() })
        )
    }

    val progress = BokehModels.downloadProgress
    if (progress >= 0) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Surface(
                modifier = Modifier.padding(top = 96.dp),
                color = Color(0xB51B1B22),
                shape = RoundedCornerShape(50)
            ) {
                Text(
                    text = if (progress > 100) tr("Portrait AI download failed, will retry")
                    else tr("Downloading portrait AI models") + " " + progress + "%",
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                    color = Color.White,
                    fontSize = 11.sp
                )
            }
        }
    }
}

private suspend fun runLiveBokeh(
    context: Context,
    previewView: PreviewView,
    lifecycleOwner: LifecycleOwner,
    subject: () -> PointF,
    aperture: () -> Float,
    strength: () -> Float,
    publish: (Bitmap?) -> Unit
) {
    var tick = 0
    var prevMask: FloatArray? = null
    var depthCache: FloatArray? = null
    var cacheW = 0
    var cacheH = 0

    while (currentCoroutineContext().isActive) {
        val t0 = SystemClock.uptimeMillis()
        if (!lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            delay(300)
            continue
        }
        val frame: Bitmap? = withContext(Dispatchers.Main) {
            try { previewView.bitmap } catch (_: Throwable) { null }
        }
        if (frame == null || frame.width < 8 || frame.height < 8) {
            delay(150)
            continue
        }

        try {
            val apFactor = (1.4f / aperture().coerceIn(1.4f, 16f)).toDouble().pow(0.75).toFloat()
            val liveLong = 384f
            val sc = min(1f, liveLong / max(frame.width, frame.height))
            val lw = max(32, (frame.width * sc).roundToInt())
            val lh = max(32, (frame.height * sc).roundToInt())
            val maxRadius = max(lw, lh) * 0.04f * apFactor * strength().coerceIn(0f, 1f)

            val small = Bitmap.createScaledBitmap(frame, lw, lh, true)
            if (small !== frame) frame.recycle()

            if (maxRadius < 1.0f) {
                small.recycle()
                publish(null)
                delay(250)
                continue
            }

            val px = IntArray(lw * lh)
            small.getPixels(px, 0, lw, 0, 0, lw, lh)

            var mask = BokehModels.segment(context, small, lw, lh, subject(), highQuality = false)
            if (cacheW != lw || cacheH != lh) { depthCache = null; prevMask = null; cacheW = lw; cacheH = lh }
            if (depthCache == null || tick % 4 == 0) {
                BokehModels.depth(context, small, lw, lh)?.let { depthCache = it }
            }
            small.recycle()

            if (mask == null) mask = BokehModels.fallbackMask(lw, lh, subject())
            val pm = prevMask
            if (pm != null && pm.size == mask.size) {
                // light temporal smoothing against flicker
                for (i in mask.indices) mask[i] = 0.62f * mask[i] + 0.38f * pm[i]
            }
            prevMask = mask.copyOf()

            val res = BokehRenderer.render(
                rgb = px, w = lw, h = lh, maskRaw = mask, depth = depthCache,
                maxRadius = maxRadius, quality = 0.45f, refineRadius = 2, threads = 4
            )

            val n = lw * lh
            val out = IntArray(n)
            for (i in 0 until n) {
                val a = ((1f - res.alpha[i]) * 255f + 0.5f).toInt().coerceIn(0, 255)
                out[i] = (a shl 24) or (res.blurred[i] and 0x00FFFFFF)
            }
            publish(Bitmap.createBitmap(out, lw, lh, Bitmap.Config.ARGB_8888))
            tick++
        } catch (_: OutOfMemoryError) {
            delay(500)
        } catch (_: Throwable) {
            delay(300)
        }

        val spent = SystemClock.uptimeMillis() - t0
        delay(max(16L, 70L - spent))
    }
}

package it.frafol.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlin.math.abs
import kotlin.math.tan

/** Capture-session state for one Photosphere. Survives recomposition. */
class PhotosphereSession {
    var coverage by mutableStateOf(PhotosphereMath.Coverage.FULL)
    var targets by mutableStateOf<List<PhotosphereMath.Target>>(emptyList())
    var capturedIndices by mutableStateOf<Set<Int>>(emptySet())
    val frames = ArrayList<PhotosphereStitcher.FrameInput>()
    var currentBasis by mutableStateOf<PhotosphereMath.CameraBasis?>(null)
    var capturing by mutableStateOf(false)
    var stitching by mutableStateOf(false)
    var stitchProgress by mutableFloatStateOf(0f)
    var stitchCancelled = false
    var resultUri by mutableStateOf<Uri?>(null)
    var resultCoverage by mutableFloatStateOf(0f)
    var startedAtMs: Long = 0L
    var startYawDeg: Double = 0.0

    val capturedCount: Int get() = capturedIndices.size
    val totalCount: Int get() = targets.size
    val isComplete: Boolean get() = targets.isNotEmpty() && capturedIndices.size >= targets.size

    fun reset(coverage: PhotosphereMath.Coverage, startYawDeg: Double) {
        this.coverage = coverage
        this.startYawDeg = startYawDeg
        targets = PhotosphereMath.targets(coverage, startYawDeg)
        capturedIndices = emptySet()
        frames.forEach { runCatching { it.file.delete() } }
        frames.clear()
        capturing = false
        stitching = false
        stitchProgress = 0f
        stitchCancelled = false
        resultUri = null
        resultCoverage = 0f
        startedAtMs = System.currentTimeMillis()
    }

    fun nearestRemaining(): Pair<Int, Double>? {
        val basis = currentBasis ?: return null
        var best: Pair<Int, Double>? = null
        for ((index, target) in targets.withIndex()) {
            if (index in capturedIndices) continue
            val angle = PhotosphereMath.angleBetweenDeg(basis.axis, target.dir)
            if (best == null || angle < best.second) best = index to angle
        }
        return best
    }

    fun addFrame(index: Int, frame: PhotosphereStitcher.FrameInput) {
        frames += frame
        capturedIndices = capturedIndices + index
    }

    fun undoLast() {
        if (frames.isEmpty()) return
        val last = frames.removeAt(frames.lastIndex)
        runCatching { last.file.delete() }
        // Recompute captured set from remaining frames by target match.
        capturedIndices = targets.indices.filter { index ->
            frames.any {
                abs(it.targetYawDeg - targets[index].yawDeg) < 0.01 &&
                    abs(it.targetPitchDeg - targets[index].pitchDeg) < 0.01
            }
        }.toSet()
    }
}

/**
 * Guided capture overlay: target dots projected onto the preview, auto
 * capture when the phone is aligned and still, progress, undo/finish/cancel.
 * [onCapture] is invoked with the target index to shoot (auto or manual).
 */
@Composable
fun PhotosphereOverlay(
    session: PhotosphereSession,
    onCapture: (Int) -> Unit,
    onFinish: () -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    var stableSinceMs by remember { mutableStateOf(0L) }
    var lastBasis by remember { mutableStateOf<PhotosphereMath.CameraBasis?>(null) }
    var lastMoveMs by remember { mutableStateOf(0L) }

    DisposableEffect(Unit) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val magneticSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        // Magnetometer-free tracking aligned once to magnetic heading, as in
        // Stars: the magnetic heading is undefined at zenith/nadir and steps
        // by tens of degrees indoors, which spun every guide dot when the
        // phone pointed up or down. The game vector is a continuous
        // quaternion through both poles and cannot step; targets are
        // projected in camera space from that basis, never via yaw/pitch.
        val gameSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val alignment = StarsAstro.GameAlignment()
        val filter = StarsAstro.OrientationFilter()
        var lastMagneticQ: FloatArray? = null
        var lastGameMs = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val q = FloatArray(4)
                SensorManager.getQuaternionFromVector(q, event.values)
                val nowMs = event.timestamp / 1_000_000L
                val aligned: FloatArray? = when (event.sensor.type) {
                    Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                        val dt = if (lastGameMs == 0L) 16.0 else (nowMs - lastGameMs).toDouble()
                        lastGameMs = nowMs
                        alignment.update(q, lastMagneticQ, dt)
                    }
                    else -> {
                        lastMagneticQ = q
                        if (gameSensor == null) q else null
                    }
                }
                if (aligned == null) return
                val smoothed = filter.update(aligned, nowMs)
                val basis = PhotosphereMath.CameraBasis.fromRotationMatrix(
                    StarsAstro.quaternionToMatrix(smoothed)
                )
                val previous = lastBasis
                if (previous != null &&
                    PhotosphereMath.angleBetweenDeg(previous.axis, basis.axis) > 0.35
                ) {
                    lastMoveMs = System.currentTimeMillis()
                }
                lastBasis = basis
                session.currentBasis = basis
                // Anchor the target grid only once the heading reference is
                // locked (or immediately without a game vector), so the grid
                // never inherits a pre-lock magnetic step.
                if (session.targets.isEmpty() && (gameSensor == null || alignment.isLocked)) {
                    val (yaw, _) = basis.yawPitch()
                    session.reset(session.coverage, yaw)
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        magneticSensor?.let {
            sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        gameSensor?.let {
            sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        onDispose { sensorManager.unregisterListener(listener) }
    }

    val nearest = session.nearestRemaining()
    // Auto capture: aligned within 2.5 degrees and still for 350 ms.
    LaunchedEffect(nearest?.first, nearest?.second, session.capturing, session.stitching) {
        if (nearest != null && !session.capturing && !session.stitching &&
            nearest.second < 2.5 && System.currentTimeMillis() - lastMoveMs > 350
        ) {
            if (stableSinceMs == 0L) stableSinceMs = System.currentTimeMillis()
            kotlinx.coroutines.delay(360)
            val again = session.nearestRemaining()
            if (again != null && again.first == nearest.first && again.second < 3.0 &&
                !session.capturing && !session.stitching &&
                System.currentTimeMillis() - lastMoveMs > 350
            ) {
                onCapture(nearest.first)
            }
            stableSinceMs = 0L
        }
    }

    Box(Modifier.fillMaxSize()) {
        // Target dots + center reticle.
        Canvas(Modifier.fillMaxSize()) {
            val basis = session.currentBasis ?: return@Canvas
            val tanX = tan(Math.toRadians(55.0 / 2))
            val tanY = tan(Math.toRadians(75.0 / 2))
            for ((index, target) in session.targets.withIndex()) {
                if (index in session.capturedIndices) continue
                val uv = PhotosphereMath.projectToFrame(target.dir, basis, tanX, tanY, margin = 0.25)
                    ?: continue
                val center = Offset((uv.first * size.width).toFloat(), (uv.second * size.height).toFloat())
                val isNearest = nearest?.first == index
                val aligned = isNearest && (nearest.second < 2.5)
                drawCircle(
                    color = when {
                        aligned -> Color(0xFF34C759)
                        isNearest -> Color(0xFFFFD60A)
                        else -> Color.White.copy(alpha = 0.75f)
                    },
                    radius = if (isNearest) 26f else 15f,
                    center = center,
                    style = Stroke(width = if (isNearest) 5f else 3f)
                )
                drawCircle(Color.White.copy(alpha = 0.9f), radius = 4f, center = center)
            }
            // Center reticle: align it with the yellow dot.
            val c = Offset(size.width / 2, size.height / 2)
            drawCircle(Color.White, radius = 30f, center = c, style = Stroke(width = 3f))
            drawCircle(Color.White, radius = 4f, center = c)
        }

        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = 84.dp, start = 20.dp, end = 20.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                tr("Photosphere 360"),
                color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold
            )
            Text(
                when {
                    session.stitching -> tr("Stitching the sphere, keep the app open")
                    session.isComplete -> tr("All points captured. Tap Finish to stitch.")
                    session.capturedCount == 0 ->
                        tr("Hold the phone close to your body and turn around it, keeping the lens in one place. Align the center circle with a dot.")
                    else -> tr("Turn slowly to the next dot. Photos are taken automatically.")
                },
                color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp
            )
            Text(
                "${session.capturedCount} / ${session.totalCount}",
                color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold
            )
            if (session.stitching) {
                LinearProgressIndicator(
                    progress = { session.stitchProgress },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            } else if (session.totalCount > 0) {
                LinearProgressIndicator(
                    progress = { session.capturedCount.toFloat() / session.totalCount },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
        }

        // Capture controls sit in their own pill above the zoom slider and
        // mode bar (bottom = 150.dp landed on top of both), with equal
        // weights and single-line labels so long translations cannot
        // overlap or squeeze a neighbour. One Cancel only; undoing a shot
        // is labelled as such (it read as a second Cancel in Italian).
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .padding(bottom = 196.dp, start = 16.dp, end = 16.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(28.dp))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(
                onClick = onCancel,
                enabled = !session.stitching,
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Text(
                    tr("Cancel"), color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            TextButton(
                onClick = { session.undoLast() },
                enabled = session.capturedCount > 0 && !session.capturing && !session.stitching,
                modifier = Modifier.weight(1.25f).height(48.dp)
            ) {
                Text(
                    tr("Undo shot"), color = Color.White,
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
            Button(
                onClick = onFinish,
                enabled = session.capturedCount >= 8 && !session.capturing && !session.stitching,
                modifier = Modifier.weight(1.25f).height(48.dp)
            ) {
                Text(
                    if (session.isComplete) tr("Finish") else tr("Finish early"),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Draggable equirectangular preview of the finished sphere. */
@Composable
fun PhotosphereViewer(uri: Uri, coverage: Float, onClose: () -> Unit) {
    val context = LocalContext.current
    var bitmap by remember(uri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(uri) {
        bitmap = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    val bytes = input.readBytes()
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 2048) sample *= 2
                    android.graphics.BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size,
                        android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    )
                }
            }.getOrNull()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val bmp = bitmap
        if (bmp != null) {
            Canvas(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        offsetX -= drag.x
                        offsetY = (offsetY - drag.y).coerceIn(-size.height / 2f, size.height / 2f)
                    }
                }
            ) {
                val scale = size.height / bmp.height
                val drawWidth = bmp.width * scale
                var x = -((offsetX % drawWidth) + drawWidth) % drawWidth
                val y = (size.height - bmp.height * scale) / 2 + offsetY
                while (x < size.width) {
                    drawImage(
                        image = bmp.asImageBitmapCompat(),
                        dstOffset = androidx.compose.ui.unit.IntOffset(x.toInt(), y.toInt()),
                        dstSize = androidx.compose.ui.unit.IntSize(drawWidth.toInt(), (bmp.height * scale).toInt())
                    )
                    x += drawWidth
                }
            }
        }
        Column(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(top = 64.dp, start = 20.dp, end = 20.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(18.dp)).padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(tr("Photosphere saved to Gallery"), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Text(
                tr("Drag to look around. Coverage {0}%", (coverage * 100).toInt()),
                color = Color.White.copy(alpha = 0.9f), fontSize = 13.sp
            )
            TextButton(onClick = onClose) { Text(tr("Close"), color = Color.White) }
        }
    }
}

private fun android.graphics.Bitmap.asImageBitmapCompat() = this.asImageBitmap()

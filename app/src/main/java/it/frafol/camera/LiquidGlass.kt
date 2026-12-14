package it.frafol.camera

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.runtime.remember
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.clip
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** True when the optional "Liquid Glass" look is enabled (Settings > Other). Off by default. */
val LocalLiquidGlass = compositionLocalOf { false }

/** True when the glass also animates continuously (drifting highlight, rotating rim, tilt reaction). */
val LocalGlassMotion = compositionLocalOf { false }

/** Looping 0..1 phase shared by every glass surface. Read ONLY inside draw lambdas: no recomposition. */
val LocalGlassPhase = compositionLocalOf<() -> Float> { { 0f } }

/** Device roll in degrees (from the gravity sensor). Read ONLY inside draw lambdas. */
val LocalGlassTilt = compositionLocalOf<() -> Float> { { 0f } }

/**
 * Frosted, translucent "liquid glass" surface: a milky fill that is brighter at the top, a soft specular
 * spot that slowly drifts (and follows the phone's tilt), and a rim whose bright side keeps rotating.
 * It does not blur what is behind it (the live preview is a platform view), it only lets it show through.
 * All animated values are read in the draw phase, so the continuous motion never triggers recomposition.
 */
@Composable
fun Modifier.liquidGlass(shape: Shape, strength: Float = 1f): Modifier {
    val motion = LocalGlassMotion.current
    val phase = LocalGlassPhase.current
    val tilt = LocalGlassTilt.current
    return this
        // Own render layer: the continuous phase redraw re-records only this small surface,
        // never its parent (which would re-record the whole camera UI every frame).
        .graphicsLayer { this.shape = shape; clip = true }
        .background(
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.26f * strength),
                    Color.White.copy(alpha = 0.10f * strength),
                    Color.White.copy(alpha = 0.16f * strength)
                )
            )
        )
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val strokeWidth = 2.4.dp.toPx()
            val twoPi = (2.0 * PI).toFloat()
            val spotRadius = max(size.width, size.height) * 0.75f
            // Brushes are built once per size and only transformed per frame (no shader allocation while animating)
            val spotBrush = Brush.radialGradient(
                colors = listOf(Color.White.copy(alpha = 0.30f * strength), Color.Transparent),
                center = Offset.Zero,
                radius = spotRadius
            )
            val c = Offset(size.width / 2f, size.height / 2f)
            // Sweep (conic) gradient centred on the shape: its bright side sits at angle 0 and fades around.
            // Only the SHADER is rotated per frame, the outline stays where it is, so the bright side
            // travels along the rounded border instead of the whole rectangle being rotated (that drew
            // straight diagonal lines across the control).
            val sweep = android.graphics.SweepGradient(
                c.x, c.y,
                intArrayOf(
                    Color.White.copy(alpha = 0.85f).toArgb(),
                    Color.White.copy(alpha = 0.10f).toArgb(),
                    Color.White.copy(alpha = 0.10f).toArgb(),
                    Color.White.copy(alpha = 0.50f).toArgb(),
                    Color.White.copy(alpha = 0.85f).toArgb()
                ),
                floatArrayOf(0f, 0.28f, 0.62f, 0.82f, 1f)
            )
            val rimMatrix = android.graphics.Matrix()
            val rimBrush = object : ShaderBrush() {
                override fun createShader(size: androidx.compose.ui.geometry.Size): androidx.compose.ui.graphics.Shader = sweep
            }
            onDrawWithContent {
                val p = if (motion) phase() else 0f
                val roll = if (motion) (tilt() / 45f).coerceIn(-1f, 1f) else 0f

                // Drifting specular spot, pushed sideways by the phone's tilt
                val cx = size.width * (0.5f + 0.34f * cos(twoPi * p) - 0.30f * roll)
                val cy = size.height * (0.28f + 0.10f * sin(twoPi * p * 2f))
                translate(cx, cy) {
                    drawCircle(brush = spotBrush, radius = spotRadius, center = Offset.Zero)
                }

                drawContent()

                // Rim with a bright side that travels around the edge (only the gradient rotates)
                val angleDeg = (twoPi * p + 0.785f + roll * 0.6f) * (180f / PI.toFloat())
                rimMatrix.setRotate(angleDeg, c.x, c.y)
                sweep.setLocalMatrix(rimMatrix)
                drawOutline(outline = outline, brush = rimBrush, style = Stroke(strokeWidth))
            }
        }
}

/** Glass when the mode is on, otherwise the usual flat [fallback] fill (and optional [fallbackBorder]). */
@Composable
fun Modifier.glassOr(
    shape: Shape,
    fallback: Color,
    fallbackBorder: Color? = null,
    strength: Float = 1f
): Modifier =
    if (LocalLiquidGlass.current) this.liquidGlass(shape, strength)
    else {
        var m = this.clip(shape).background(fallback)
        if (fallbackBorder != null) m = m.border(1.dp, fallbackBorder, shape)
        m
    }

/**
 * Apple-style "jelly" press: while pressed the control swells and squashes slightly; on release it
 * springs back with a visible overshoot and a couple of wobbles. No-op when glass is off.
 */
@Composable
fun Modifier.glassJelly(pressed: Boolean): Modifier {
    if (!LocalLiquidGlass.current) return this
    val sx = animateFloatAsState(
        targetValue = if (pressed) 1.14f else 1f,
        animationSpec = spring(dampingRatio = 0.30f, stiffness = 380f),
        label = "jellyX"
    )
    val sy = animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = 0.30f, stiffness = 380f),
        label = "jellyY"
    )
    // Values are read inside the graphicsLayer block (draw phase): no recomposition per animation frame
    return this.graphicsLayer { scaleX = sx.value; scaleY = sy.value }
}


/**
 * Keeps a glass "lens" glued to the selected option of a segmented bar.
 *
 * The options report their REAL, live bounds every layout pass (plain arrays, no state, no recomposition) and a
 * per-frame spring chases the selected option's current bounds. Because the target is read live, the lens follows
 * labels that are still expanding/collapsing and never restarts or overshoots to a stale position, which is what
 * made the old, independently animated indicator look jerky and "wrong". It runs on the frame clock, so it is as
 * smooth as the display (120 Hz included), and it only writes state while it is actually moving.
 */
@Stable
class GlassPillTracker {
    internal val bounds = HashMap<String, FloatArray>()
    internal val x = mutableFloatStateOf(0f)
    internal val w = mutableFloatStateOf(0f)
    internal var ready by mutableStateOf(false)

    fun Modifier.trackPill(key: String): Modifier = this.onGloballyPositioned { c ->
        val px = c.positionInParent().x
        val pw = c.size.width.toFloat()
        val b = bounds[key]
        if (b == null) bounds[key] = floatArrayOf(px, pw) else { b[0] = px; b[1] = pw }
    }
}

@Composable
fun rememberGlassPillTracker(selectedKey: String, enabled: Boolean): GlassPillTracker {
    val tracker = remember { GlassPillTracker() }
    val key by rememberUpdatedState(selectedKey)
    LaunchedEffect(enabled) {
        if (!enabled) return@LaunchedEffect
        var vx = 0f
        var vw = 0f
        var last = 0L
        while (true) {
            withFrameNanos { ns ->
                val dt = if (last == 0L) 1f / 120f else ((ns - last) / 1e9f).coerceIn(0.002f, 0.034f)
                last = ns
                val b = tracker.bounds[key] ?: return@withFrameNanos
                if (!tracker.ready) {
                    tracker.x.floatValue = b[0]; tracker.w.floatValue = b[1]
                    vx = 0f; vw = 0f
                    tracker.ready = true
                    return@withFrameNanos
                }
                val k = 520f
                val c = 2f * 0.80f * sqrt(k)          // slightly under-damped: a little liquid give, no wobble
                var px = tracker.x.floatValue
                var pw = tracker.w.floatValue
                val steps = 3
                val h = dt / steps
                repeat(steps) {
                    vx += (-k * (px - b[0]) - c * vx) * h; px += vx * h
                    vw += (-k * (pw - b[1]) - c * vw) * h; pw += vw * h
                }
                val settled = abs(px - b[0]) < 0.05f && abs(pw - b[1]) < 0.05f && abs(vx) < 1f && abs(vw) < 1f
                if (settled) { px = b[0]; pw = b[1]; vx = 0f; vw = 0f }
                if (px != tracker.x.floatValue) tracker.x.floatValue = px
                if (pw != tracker.w.floatValue) tracker.w.floatValue = pw
            }
        }
    }
    return tracker
}

/** The sliding glass lens itself. Position and width are read in layout/draw only: zero recompositions. */
@Composable
fun GlassPillIndicator(tracker: GlassPillTracker, height: Dp, tint: Color, strength: Float = 2.2f) {
    if (!tracker.ready) return
    Box(
        modifier = Modifier
            .layout { m, _ ->
                val wPx = tracker.w.floatValue.roundToInt().coerceAtLeast(0)
                val hPx = height.roundToPx()
                val p = m.measure(Constraints.fixed(wPx, hPx))
                layout(wPx, hPx) { p.placeWithLayer(0, 0) { translationX = tracker.x.floatValue } }
            }
            .liquidGlass(RoundedCornerShape(50), strength)
            .background(tint)
    )
}

/**
 * Chip used for focal length / aperture selectors. Glass on: translucent glass (brighter, tinted when selected);
 * glass off: the usual flat chip.
 */
@Composable
fun Modifier.glassChip(shape: Shape, selected: Boolean, selectedColor: Color, idleColor: Color): Modifier =
    if (LocalLiquidGlass.current) {
        this.liquidGlass(shape, if (selected) 2.0f else 0.7f)
            .background(if (selected) selectedColor.copy(alpha = 0.50f) else Color.Transparent)
    } else {
        this.clip(shape).background(if (selected) selectedColor else idleColor)
    }

package it.frafol.camera

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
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
        .clip(shape)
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
            onDrawWithContent {
                val p = if (motion) phase() else 0f
                val roll = if (motion) (tilt() / 45f).coerceIn(-1f, 1f) else 0f
                val twoPi = (2.0 * PI).toFloat()

                // Drifting specular spot, pushed sideways by the phone's tilt
                val cx = size.width * (0.5f + 0.34f * cos(twoPi * p) - 0.30f * roll)
                val cy = size.height * (0.28f + 0.10f * sin(twoPi * p * 2f))
                val spotRadius = max(size.width, size.height) * 0.75f
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(Color.White.copy(alpha = 0.30f * strength), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = spotRadius
                    )
                )

                drawContent()

                // Rim with a bright side that travels around the edge
                val angle = twoPi * p + 0.785f + roll * 0.6f
                val half = (size.width + size.height) / 2f
                val c = Offset(size.width / 2f, size.height / 2f)
                val dx = cos(angle) * half
                val dy = sin(angle) * half
                drawOutline(
                    outline = outline,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.80f),
                            Color.White.copy(alpha = 0.08f),
                            Color.White.copy(alpha = 0.45f)
                        ),
                        start = Offset(c.x - dx, c.y - dy),
                        end = Offset(c.x + dx, c.y + dy)
                    ),
                    style = Stroke(strokeWidth)
                )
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
    val sx by animateFloatAsState(
        targetValue = if (pressed) 1.14f else 1f,
        animationSpec = spring(dampingRatio = 0.30f, stiffness = 380f),
        label = "jellyX"
    )
    val sy by animateFloatAsState(
        targetValue = if (pressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = 0.30f, stiffness = 380f),
        label = "jellyY"
    )
    return this.graphicsLayer { scaleX = sx; scaleY = sy }
}

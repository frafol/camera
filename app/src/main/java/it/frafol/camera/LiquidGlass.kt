package it.frafol.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/** True when the optional "Liquid Glass" look is enabled (Settings > Other). Off by default. */
val LocalLiquidGlass = compositionLocalOf { false }

/**
 * Frosted, translucent "liquid glass" surface: a light milky fill that is brighter at the top, a soft
 * specular highlight and a rim that catches the light on the top-left and bottom-right edges.
 * It does not blur what is behind it (the live preview is a platform view), it only lets it show through.
 */
fun Modifier.liquidGlass(shape: Shape, strength: Float = 1f): Modifier = this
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
    .border(
        1.2.dp,
        Brush.linearGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.75f),
                Color.White.copy(alpha = 0.10f),
                Color.White.copy(alpha = 0.40f)
            ),
            start = Offset(0f, 0f),
            end = Offset(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
        ),
        shape
    )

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

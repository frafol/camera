package it.frafol.camera

import android.os.Build
import android.util.DisplayMetrics
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Used when the phone has no Material You (dynamic color) support, i.e. Android 11 and older. */
private val FallbackDark = darkColorScheme(
    primary = Color(0xFFD0BCFF), onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B), onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC), onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458), onSecondaryContainer = Color(0xFFE8DEF8),
    background = Color(0xFF111318), onBackground = Color(0xFFE4E1E9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE4E1E9),
    surfaceVariant = Color(0xFF44464F), onSurfaceVariant = Color(0xFFC5C6D0),
    surfaceContainerLowest = Color(0xFF0C0E13), surfaceContainerLow = Color(0xFF191B20),
    surfaceContainer = Color(0xFF1D2024), surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),
    outline = Color(0xFF8E909A), outlineVariant = Color(0xFF44464F)
)

private val FallbackLight = lightColorScheme(
    primary = Color(0xFF6750A4), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEADDFF), onPrimaryContainer = Color(0xFF21005D),
    secondary = Color(0xFF625B71), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8DEF8), onSecondaryContainer = Color(0xFF1D192B),
    background = Color(0xFFFEF7FF), onBackground = Color(0xFF1D1B20),
    surface = Color(0xFFFEF7FF), onSurface = Color(0xFF1D1B20),
    surfaceVariant = Color(0xFFE7E0EC), onSurfaceVariant = Color(0xFF49454F),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFF7F2FA),
    surfaceContainer = Color(0xFFF3EDF7), surfaceContainerHigh = Color(0xFFECE6F0),
    surfaceContainerHighest = Color(0xFFE6E0E9),
    outline = Color(0xFF79747E), outlineVariant = Color(0xFFCAC4D0)
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

private val AppTypography = Typography(
    headlineMedium = TextStyle(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.15.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, letterSpacing = 0.5.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.25.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.4.sp),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp)
)

/** The color scheme that follows the phone (wallpaper colors + light/dark). Used for Setup and Settings. */
val LocalSystemColorScheme = compositionLocalOf<ColorScheme> { FallbackDark }

/** Always-dark scheme (still tinted with the wallpaper colors) used on top of the live viewfinder. */
val LocalCameraOverlayColorScheme = compositionLocalOf<ColorScheme> { FallbackDark }

/**
 * Material 3 theme. On Android 12+ it uses the phone's dynamic colors (Material You); on older versions it
 * falls back to a static palette. The camera overlay is always dark so controls stay readable over the preview.
 */
@Composable
fun CameraTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val dynamic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val system = when {
        dynamic && dark -> dynamicDarkColorScheme(context)
        dynamic -> dynamicLightColorScheme(context)
        dark -> FallbackDark
        else -> FallbackLight
    }
    val overlay = if (dynamic) dynamicDarkColorScheme(context) else FallbackDark
    // Fixed interface size: the phone's stable nominal density ignores the
    // Android display-size setting, and fontScale is pinned so the Android
    // font-size setting cannot grow text/icons either. Every Compose screen
    // is under this root (HUD, Settings, Config, Live, Stars, dialogs and
    // menus inherit the density), so layout stays where it was designed.
    // The only increase is the explicit Advanced uiScale (100-130%).
    val appScale = UiScaleState.scale
    val platformDensity = LocalDensity.current
    val fixedDensity = remember(appScale, platformDensity) {
        UiScalePolicy.density(DisplayMetrics.DENSITY_DEVICE_STABLE, appScale)
            ?.let { Density(density = it, fontScale = 1f) }
            ?: Density(density = platformDensity.density * appScale, fontScale = 1f)
    }
    CompositionLocalProvider(
        LocalDensity provides fixedDensity,
        LocalSystemColorScheme provides system,
        LocalCameraOverlayColorScheme provides overlay
    ) {
        MaterialTheme(colorScheme = system, typography = AppTypography, shapes = AppShapes, content = content)
    }
}

/** Dark scheme for everything drawn over the camera preview. */
@Composable
fun CameraOverlayTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LocalCameraOverlayColorScheme.current,
        typography = AppTypography,
        shapes = AppShapes,
        content = content
    )
}

/** Light/dark scheme that follows the phone, for full-screen pages shown above the camera (Settings). */
@Composable
fun SystemTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = LocalSystemColorScheme.current,
        typography = AppTypography,
        shapes = AppShapes,
        content = content
    )
}

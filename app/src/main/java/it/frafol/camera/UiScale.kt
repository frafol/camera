package it.frafol.camera

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt

/**
 * Fixed in-app interface scale.
 *
 * Android's font-size setting changes Compose `fontScale`, and its
 * display-size setting changes the density used for every dp. Either one
 * can make the camera HUD grow until controls no longer fit where they were
 * designed to sit. The app therefore renders Compose at the phone's stable
 * nominal density (see Theme.kt) with fontScale pinned to 1, and exposes
 * only this explicit in-app increase in Settings > Advanced.
 *
 * This is an accessibility trade-off, not an oversight: enlarging text or
 * display size in Android Settings no longer enlarges this app. Users who
 * need a larger interface can choose up to 130% in Advanced; system
 * surfaces outside Compose (toasts, notifications and system dialogs) keep
 * following Android.
 */
object UiScalePolicy {
    const val STANDARD = 1.0f
    const val MAX = 1.3f
    val OPTIONS = listOf(1.0f, 1.1f, 1.2f, 1.3f)

    /** Clamp and snap to a selectable option; invalid values become standard. */
    fun normalize(value: Float): Float {
        if (!value.isFinite()) return STANDARD
        return OPTIONS.minByOrNull { kotlin.math.abs(it - value.coerceIn(STANDARD, MAX)) }
            ?: STANDARD
    }

    /**
     * Compose density for [stableDensityDpi] (the device's nominal density,
     * unaffected by the user's display-size setting) at [appScale].
     * Returns null for an unusable stable density so the caller can keep the
     * platform density rather than rendering at a guessed size.
     */
    fun density(stableDensityDpi: Int, appScale: Float): Float? {
        if (stableDensityDpi <= 0) return null
        return stableDensityDpi / 160f * normalize(appScale)
    }

    /**
     * Convert a width reported in system-density dp (Configuration) into
     * fixed-density dp, preserving the same physical pixel width.
     */
    fun widthDp(systemWidthDp: Int, systemDensity: Float, fixedDensity: Float): Float {
        if (systemWidthDp <= 0 || !systemDensity.isFinite() || systemDensity <= 0f ||
            !fixedDensity.isFinite() || fixedDensity <= 0f
        ) {
            return systemWidthDp.coerceAtLeast(0).toFloat()
        }
        return systemWidthDp * systemDensity / fixedDensity
    }

    fun percent(value: Float): Int = (normalize(value) * 100f).roundToInt()
}

/**
 * Process-wide observable scale read by the root theme before
 * CameraSettingsState exists (Setup and the update dialog are above it).
 * CameraSettingsState remains the persisted owner; MainActivity mirrors its
 * value here so Settings, config import/undo and reset all apply live.
 */
object UiScaleState {
    var scale by mutableFloatStateOf(UiScalePolicy.STANDARD)
        private set

    private var loaded = false

    fun ensureLoaded(context: Context) {
        if (loaded) return
        val prefs = context.getSharedPreferences("camera_settings_v1", Context.MODE_PRIVATE)
        scale = UiScalePolicy.normalize(prefs.getFloat("uiScale", UiScalePolicy.STANDARD))
        loaded = true
    }

    fun set(value: Float) {
        scale = UiScalePolicy.normalize(value)
        loaded = true
    }
}

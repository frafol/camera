package it.frafol.camera

import android.content.Context

/**
 * Parameters of the transition between sensors (60 FPS video, Camera2 + GL) and of the 120Hz zoom engine.
 * Read by the pipeline every frame: changes take effect immediately.
 * Editable from Settings -> Advanced and saved in SharedPreferences.
 */
object TransitionTuning {
    @Volatile var DEF_BLUR_MAX = 0f
    @Volatile var DEF_BLUR_IN_MS = 140f
    @Volatile var DEF_SETTLE_FRAMES = 4
    @Volatile var DEF_GAP_ZOOM_MS = 450f
    @Volatile var DEF_REVEAL_MS = 380f
    @Volatile var DEF_COLOR_MATCH = 1f
    @Volatile var DEF_LOOK_AHEAD = true
    @Volatile var DEF_ZOOM_CALIBRATION = true
    @Volatile var DEF_ULTRA_FACTOR = 0.5f
    @Volatile var DEF_TELE_FACTOR = 3.0f

    // New v25 parameters: smooth 120Hz zoom without micro-stutters
    @Volatile var DEF_ZOOM_STIFFNESS = 195f
    @Volatile var DEF_ZOOM_DAMPING = 1.0f
    @Volatile var DEF_SUBFRAME_ZOOM_INTERP = true
    @Volatile var DEF_PINCH_SENSITIVITY = 1.0f
    @Volatile var DEF_GL_SHARPEN = 0.35f
    @Volatile var DEF_PERFORMANCE_MODE = false

    /** Maximum intensity of the radial blur (0 = disabled). */
    @Volatile var blurMax = DEF_BLUR_MAX
    /** Blur ramp-up time at the start of the switch. */
    @Volatile var blurInMs = DEF_BLUR_IN_MS
    /** New sensor frames discarded before the crossfade (AE/AWB settling). */
    @Volatile var settleFrames = DEF_SETTLE_FRAMES
    /** Duration of the digital zoom on the freeze-frame while waiting for the new sensor. */
    @Volatile var gapZoomMs = DEF_GAP_ZOOM_MS
    /** Duration of the crossfade freeze-frame -> new sensor. */
    @Volatile var revealMs = DEF_REVEAL_MS
    /** How much the new sensor's brightness/color is matched to the old one's (0 = off, 1 = full). */
    @Volatile var colorMatch = DEF_COLOR_MATCH
    /** On zoom-out with sensor change: switch sensor BEFORE starting the animation (single smooth curve). */
    @Volatile var lookAhead = DEF_LOOK_AHEAD
    /** 30 FPS photo/video (logical camera): converts the sensors' real zoom to the HAL's nominal scale. */
    @Volatile var zoomCalibration = DEF_ZOOM_CALIBRATION
    @Volatile var ultraFactor = DEF_ULTRA_FACTOR
    @Volatile var teleFactor = DEF_TELE_FACTOR

    /** Stiffness of the zoom physics spring (80..320). */
    @Volatile var zoomStiffness = DEF_ZOOM_STIFFNESS
    /** Zoom spring damping ratio (1.0 = critical damping, no bounce). */
    @Volatile var zoomDamping = DEF_ZOOM_DAMPING
    /** Sub-frame interpolation at 120Hz between sensor frames to eliminate micro-stutters. */
    @Volatile var subFrameZoomInterp = DEF_SUBFRAME_ZOOM_INTERP
    /** Pinch-to-zoom gesture sensitivity multiplier (0.5..2.0). */
    @Volatile var pinchSensitivity = DEF_PINCH_SENSITIVITY
    /** OpenGL adaptive sharpening during digital zoom (0..1). */
    @Volatile var glSharpen = DEF_GL_SHARPEN
    /** Reduces preview and animation rendering cost on lower-powered devices. */
    @Volatile var performanceMode = DEF_PERFORMANCE_MODE
    val zoomInterpolationEnabled: Boolean get() = subFrameZoomInterp && !performanceMode
    val effectiveGlSharpen: Float get() = if (performanceMode) 0f else glSharpen

    private const val PREFS = "transition_tuning"

    /**
     * Sets the default values taken from the phone's profile (assets/device_profiles/NAME.json).
     * Must be called BEFORE load(): values saved by the user still take precedence.
     */
    fun applyProfile(profile: DeviceProfile) {
        DEF_ZOOM_CALIBRATION = profile.zoomCalibration
        DEF_ULTRA_FACTOR = profile.ultraWideFactor
        DEF_TELE_FACTOR = profile.telephotoFactor
        DEF_BLUR_MAX = profile.tuneFloat("blurMax", DEF_BLUR_MAX)
        DEF_BLUR_IN_MS = profile.tuneFloat("blurInMs", DEF_BLUR_IN_MS)
        DEF_SETTLE_FRAMES = profile.tuneInt("settleFrames", DEF_SETTLE_FRAMES)
        DEF_GAP_ZOOM_MS = profile.tuneFloat("gapZoomMs", DEF_GAP_ZOOM_MS)
        DEF_REVEAL_MS = profile.tuneFloat("revealMs", DEF_REVEAL_MS)
        DEF_COLOR_MATCH = profile.tuneFloat("colorMatch", DEF_COLOR_MATCH)
        DEF_LOOK_AHEAD = profile.tuneBool("lookAhead", DEF_LOOK_AHEAD)
        DEF_ZOOM_STIFFNESS = profile.tuneFloat("zoomStiffness", DEF_ZOOM_STIFFNESS)
        DEF_ZOOM_DAMPING = profile.tuneFloat("zoomDamping", DEF_ZOOM_DAMPING)
        DEF_SUBFRAME_ZOOM_INTERP = profile.tuneBool("subFrameZoomInterp", DEF_SUBFRAME_ZOOM_INTERP)
        DEF_PINCH_SENSITIVITY = profile.tuneFloat("pinchSensitivity", DEF_PINCH_SENSITIVITY)
        DEF_GL_SHARPEN = profile.tuneFloat("glSharpen", DEF_GL_SHARPEN)
    }

    fun load(context: Context) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        blurMax = p.getFloat("blurMax", DEF_BLUR_MAX).coerceIn(0f, 0.25f)
        blurInMs = p.getFloat("blurInMs", DEF_BLUR_IN_MS).coerceIn(0f, 400f)
        settleFrames = p.getInt("settleFrames", DEF_SETTLE_FRAMES).coerceIn(1, 15)
        gapZoomMs = p.getFloat("gapZoomMs", DEF_GAP_ZOOM_MS).coerceIn(100f, 1000f)
        revealMs = p.getFloat("revealMs", DEF_REVEAL_MS).coerceIn(100f, 900f)
        colorMatch = p.getFloat("colorMatch", DEF_COLOR_MATCH).coerceIn(0f, 1f)
        lookAhead = p.getBoolean("lookAhead", DEF_LOOK_AHEAD)
        zoomCalibration = p.getBoolean("zoomCalibration", DEF_ZOOM_CALIBRATION)
        ultraFactor = p.getFloat("ultraFactor", DEF_ULTRA_FACTOR).let { if (it <= 0f) 0f else it.coerceIn(0.3f, 1.0f) }
        teleFactor = p.getFloat("teleFactor", DEF_TELE_FACTOR).let { if (it <= 0f) 0f else it.coerceIn(2.0f, 5.0f) }
        zoomStiffness = p.getFloat("zoomStiffness", DEF_ZOOM_STIFFNESS).coerceIn(80f, 320f)
        zoomDamping = p.getFloat("zoomDamping", DEF_ZOOM_DAMPING).coerceIn(0.75f, 1.15f)
        subFrameZoomInterp = p.getBoolean("subFrameZoomInterp", DEF_SUBFRAME_ZOOM_INTERP)
        pinchSensitivity = p.getFloat("pinchSensitivity", DEF_PINCH_SENSITIVITY).coerceIn(0.5f, 2.0f)
        glSharpen = p.getFloat("glSharpen", DEF_GL_SHARPEN).coerceIn(0f, 1f)
        performanceMode = p.getBoolean("performanceMode", DEF_PERFORMANCE_MODE)
    }

    fun save(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("blurMax", blurMax)
            .putFloat("blurInMs", blurInMs)
            .putInt("settleFrames", settleFrames)
            .putFloat("gapZoomMs", gapZoomMs)
            .putFloat("revealMs", revealMs)
            .putFloat("colorMatch", colorMatch)
            .putBoolean("lookAhead", lookAhead)
            .putBoolean("zoomCalibration", zoomCalibration)
            .putFloat("ultraFactor", ultraFactor)
            .putFloat("teleFactor", teleFactor)
            .putFloat("zoomStiffness", zoomStiffness)
            .putFloat("zoomDamping", zoomDamping)
            .putBoolean("subFrameZoomInterp", subFrameZoomInterp)
            .putFloat("pinchSensitivity", pinchSensitivity)
            .putFloat("glSharpen", glSharpen)
            .putBoolean("performanceMode", performanceMode)
            .apply()
    }

    fun reset(context: Context) {
        blurMax = DEF_BLUR_MAX
        blurInMs = DEF_BLUR_IN_MS
        settleFrames = DEF_SETTLE_FRAMES
        gapZoomMs = DEF_GAP_ZOOM_MS
        revealMs = DEF_REVEAL_MS
        colorMatch = DEF_COLOR_MATCH
        lookAhead = DEF_LOOK_AHEAD
        zoomCalibration = DEF_ZOOM_CALIBRATION
        ultraFactor = DEF_ULTRA_FACTOR
        teleFactor = DEF_TELE_FACTOR
        zoomStiffness = DEF_ZOOM_STIFFNESS
        zoomDamping = DEF_ZOOM_DAMPING
        subFrameZoomInterp = DEF_SUBFRAME_ZOOM_INTERP
        pinchSensitivity = DEF_PINCH_SENSITIVITY
        glSharpen = DEF_GL_SHARPEN
        performanceMode = DEF_PERFORMANCE_MODE
        save(context)
    }
}

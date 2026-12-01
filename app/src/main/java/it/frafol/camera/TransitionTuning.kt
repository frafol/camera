package it.frafol.camera

import android.content.Context

/**
 * Parametri della transizione fra sensori (video 60 FPS, Camera2 + GL) e del motore zoom 120Hz.
 * Letti dalla pipeline a ogni frame: le modifiche hanno effetto immediato.
 * Modificabili da Impostazioni -> Avanzate e salvati in SharedPreferences.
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

    // Nuovi parametri v25: fluidita zoom 120Hz senza microscatti
    @Volatile var DEF_ZOOM_STIFFNESS = 195f
    @Volatile var DEF_ZOOM_DAMPING = 1.0f
    @Volatile var DEF_SUBFRAME_ZOOM_INTERP = true
    @Volatile var DEF_PINCH_SENSITIVITY = 1.0f
    @Volatile var DEF_GL_SHARPEN = 0.35f

    /** Intensita massima della sfocatura radiale (0 = disattivata). */
    @Volatile var blurMax = DEF_BLUR_MAX
    /** Tempo di salita della sfocatura all'inizio dello switch. */
    @Volatile var blurInMs = DEF_BLUR_IN_MS
    /** Frame del nuovo sensore scartati prima della dissolvenza (assestamento AE/AWB). */
    @Volatile var settleFrames = DEF_SETTLE_FRAMES
    /** Durata dello zoom digitale sul fermo-immagine durante l'attesa del nuovo sensore. */
    @Volatile var gapZoomMs = DEF_GAP_ZOOM_MS
    /** Durata della dissolvenza fermo-immagine -> nuovo sensore. */
    @Volatile var revealMs = DEF_REVEAL_MS
    /** Quanto la luminosita/colore del nuovo sensore viene portata su quelli del vecchio (0 = off, 1 = pieno). */
    @Volatile var colorMatch = DEF_COLOR_MATCH
    /** Nel dezoom con cambio sensore: cambia sensore PRIMA di far partire l'animazione (unica curva fluida). */
    @Volatile var lookAhead = DEF_LOOK_AHEAD
    /** Foto/video a 30 FPS (camera logica): converte lo zoom reale dei sensori nella scala nominale dell'HAL. */
    @Volatile var zoomCalibration = DEF_ZOOM_CALIBRATION
    @Volatile var ultraFactor = DEF_ULTRA_FACTOR
    @Volatile var teleFactor = DEF_TELE_FACTOR

    /** Rigidita molla fisica dello zoom (80..320). */
    @Volatile var zoomStiffness = DEF_ZOOM_STIFFNESS
    /** Rapporto smorzamento molla zoom (1.0 = smorzamento critico senza rimbalzo). */
    @Volatile var zoomDamping = DEF_ZOOM_DAMPING
    /** Interpolazione sub-frame a 120Hz tra frame sensore per eliminare microscatti. */
    @Volatile var subFrameZoomInterp = DEF_SUBFRAME_ZOOM_INTERP
    /** Moltiplicatore sensibilita gesto pinch-to-zoom (0.5..2.0). */
    @Volatile var pinchSensitivity = DEF_PINCH_SENSITIVITY
    /** Nitidezza adattiva OpenGL durante lo zoom digitale (0..1). */
    @Volatile var glSharpen = DEF_GL_SHARPEN

    private const val PREFS = "transition_tuning"

    /**
     * Imposta i valori predefiniti presi dal profilo del telefono (assets/device_profiles/NOME.json).
     * Va chiamato PRIMA di load(): i valori salvati dall'utente hanno comunque la precedenza.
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
        save(context)
    }
}

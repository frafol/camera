package it.frafol.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import it.frafol.camera.AppLog as Log
import kotlin.math.abs
import kotlin.math.exp

/**
 * Roll tracker for Horizon Lock.
 *
 * Uses TYPE_GAME_ROTATION_VECTOR (gyro + accelerometer, no magnetometer, so
 * no magnetic heading steps indoors) with TYPE_ROTATION_VECTOR as fallback,
 * smoothed through the same [StarsAstro.OrientationFilter] quaternion filter
 * Stars mode uses. The roll is extracted from the world-up vector in device
 * coordinates (see [HorizonMath.rollFromUpVector]) against the portrait
 * orientation locked for the whole Horizon Lock mode, and held (not snapped
 * to zero) near the zenith/nadir where roll is undefined. Successive samples
 * are unwrapped, so a complete turn accumulates continuously through
 * landscape (90), upside down (180) and back to portrait (360) with no seam
 * snap. It is deliberately NOT made relative to the nearest 90-degree
 * bucket: crossing into landscape flipped the correction and rotated the
 * whole camera view (1.8.0 field report). An extra exponential smoothing
 * stage with zenith damping keeps the correction steady without visible lag.
 */
class HorizonRollTracker(context: Context) {
    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gameSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val rotationSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val sensor = gameSensor ?: rotationSensor

    /** True when this phone can feed Horizon Lock at all. */
    val available: Boolean get() = sensor != null

    private val filter = StarsAstro.OrientationFilter()
    private var listener: SensorEventListener? = null
    private var smoothedRollDeg = 0f
    private var haveRoll = false
    private var lastEventMs = 0L

    /**
     * Starts delivering unwrapped clockwise roll in degrees against the
     * locked portrait orientation (a full turn reaches +/-360; the GL
     * pipeline applies the maximum-angle setting) on the sensor thread.
     * Call [stop] to unregister.
     */
    fun start(onRoll: (Float) -> Unit) {
        stop()
        val sm = sensorManager ?: return
        val activeSensor = sensor ?: return
        haveRoll = false
        lastEventMs = 0L
        val newListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val q = FloatArray(4)
                SensorManager.getQuaternionFromVector(q, event.values)
                val nowMs = event.timestamp / 1_000_000L
                val smoothedQ = filter.update(q, nowMs)
                // Near the zenith/nadir roll is undefined: hold the last value
                // instead of letting atan2 spin on vanishing components.
                val rawRoll = HorizonMath.rollFromQuaternion(smoothedQ) ?: return
                val normalized = HorizonMath.rollForLockedOrientation(rawRoll)
                val target = if (haveRoll) {
                    HorizonMath.unwrapRoll(smoothedRollDeg, normalized)
                } else normalized
                if (!haveRoll) {
                    smoothedRollDeg = target
                    haveRoll = true
                    lastEventMs = nowMs
                    onRoll(smoothedRollDeg)
                    return
                }
                val dtMs = (nowMs - lastEventMs).coerceIn(1L, 250L).toDouble()
                lastEventMs = nowMs
                // ~45 ms time constant, damped further near the zenith where
                // the game vector gets noisy around the vertical axis.
                var alpha = (1.0 - exp(-dtMs / 45.0)).toFloat().coerceIn(0.02f, 0.7f)
                alpha = (alpha * StarsAstro.zenithDampingFactor(
                    StarsAstro.cameraAltitudeDeg(smoothedQ)
                )).toFloat().coerceAtLeast(0.005f)
                // A sudden large step is a re-acquisition (filter outlier gate
                // released), not hand motion: follow it faster so the horizon
                // does not stay visibly tilted for a second.
                if (abs(HorizonMath.normalizeDeg(target - smoothedRollDeg)) > 25f) {
                    alpha = maxOf(alpha, 0.5f)
                }
                smoothedRollDeg = HorizonMath.smoothRollUnwrapped(smoothedRollDeg, target, alpha)
                onRoll(smoothedRollDeg)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        listener = newListener
        val ok = sm.registerListener(newListener, activeSensor, SensorManager.SENSOR_DELAY_GAME)
        Log.i("HorizonLock", "roll sensor ${activeSensor.name} registered=$ok")
    }

    fun stop() {
        listener?.let { sensorManager?.unregisterListener(it) }
        listener = null
    }

    companion object {
        /** Capability probe used by [DeviceCapabilities]: no listener is registered. */
        fun isAvailable(context: Context): Boolean {
            val sm = context.applicationContext
                .getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
            return sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null ||
                sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
        }
    }
}

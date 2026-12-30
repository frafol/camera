package it.frafol.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/** Timelapse sub-style: static sampled timelapse, or moving hyperlapse. */
enum class TimelapseStyle(private val labelKey: String) {
    TIMELAPSE("Timelapse"),
    HYPERLAPSE("Hyperlapse");

    val label: String get() = tr(labelKey)
}

/**
 * Hyperlapse speed. The output is always 30 fps; the camera frame is sampled
 * at an effective 15 fps (2x) or 10 fps (3x) of real time, inside the
 * 10-15 fps capture band where gyro stabilization stays effective.
 */
enum class HyperlapseSpeed(val speed: Int, val captureFps: Int) {
    X2(2, 15),
    X3(3, 10);

    val label: String get() = "${speed}x"
    val intervalNs: Long get() = 1_000_000_000L / captureFps
}

object HyperlapseMath {
    /** Fixed stabilization crop: 12% zoom-in, inside the 10-15% band. */
    const val CROP_SCALE: Float = 1.12f

    /** Largest texture shift the crop margin can absorb, in UV units. */
    val maxShiftUv: Float get() = (CROP_SCALE - 1f) / (2f * CROP_SCALE)

    /** Largest roll correction whose corners stay inside the crop. */
    const val MAX_ROLL_DEG: Float = 3.0f

    /** Trajectory smoothing time constant: shakes are faster, pans slower. */
    const val SMOOTHING_TAU_SECONDS: Double = 0.6

    /**
     * Gyro samples carry elapsed-realtime (CLOCK_BOOTTIME) timestamps.
     * Camera sensor timestamps share that base only when the HAL reports
     * SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME; with UNKNOWN they use a
     * different monotonic base and cannot be aligned sample-accurately.
     */
    fun timestampsAlignable(timestampSource: Int?): Boolean =
        timestampSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
}

/** Small quaternion helpers (w, x, y, z), device frame. */
internal data class Quat(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun times(o: Quat): Quat = Quat(
        w * o.w - x * o.x - y * o.y - z * o.z,
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w
    )

    fun conjugate(): Quat = Quat(w, -x, -y, -z)

    fun normalized(): Quat {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return if (n < 1e-12) IDENTITY else Quat(w / n, x / n, y / n, z / n)
    }

    fun dot(o: Quat): Double = w * o.w + x * o.x + y * o.y + z * o.z

    companion object {
        val IDENTITY = Quat(1.0, 0.0, 0.0, 0.0)
    }
}

internal fun slerp(a: Quat, b: Quat, t: Double): Quat {
    var bb = b
    var dot = a.dot(b)
    if (dot < 0.0) {
        bb = Quat(-b.w, -b.x, -b.y, -b.z)
        dot = -dot
    }
    if (dot > 0.9995) {
        return Quat(
            a.w + t * (bb.w - a.w),
            a.x + t * (bb.x - a.x),
            a.y + t * (bb.y - a.y),
            a.z + t * (bb.z - a.z)
        ).normalized()
    }
    val theta = acos(dot.coerceIn(-1.0, 1.0))
    val sinTheta = sin(theta)
    val wa = sin((1.0 - t) * theta) / sinTheta
    val wb = sin(t * theta) / sinTheta
    return Quat(
        wa * a.w + wb * bb.w,
        wa * a.x + wb * bb.x,
        wa * a.y + wb * bb.y,
        wa * a.z + wb * bb.z
    ).normalized()
}

/** Shader correction for one frame: UV shift plus roll, crop applied in GL. */
data class HyperlapseCorrection(
    val shiftX: Float = 0f,
    val shiftY: Float = 0f,
    val rollDeg: Float = 0f
)

/**
 * Gyro trajectory stabilizer.
 *
 * Gyroscope samples (rad/s, device frame, elapsed-realtime timestamps) are
 * integrated into an orientation trajectory. A causal low-pass (slerp toward
 * the current orientation with a 0.6 s time constant) gives the smoothed
 * trajectory the viewer should see; each selected camera frame is rotated in
 * the GL shader by the difference between its real orientation and the
 * smoothed one, inside a fixed 12% crop. Intentional pans pass through the
 * low-pass, hand shake does not.
 *
 * History is kept for the last seconds so a frame can be corrected with the
 * orientation at its own SENSOR_TIMESTAMP, not with "now".
 */
class GyroTrajectoryStabilizer(
    private val tauSeconds: Double = HyperlapseMath.SMOOTHING_TAU_SECONDS
) {
    private data class Sample(val timestampNs: Long, val orientation: Quat, val smoothed: Quat)

    private val history = ArrayDeque<Sample>()
    private var orientation = Quat.IDENTITY
    private var smoothed = Quat.IDENTITY
    private var lastTimestampNs: Long = 0L

    var sampleCount: Long = 0L
        private set

    @Synchronized
    fun reset() {
        history.clear()
        orientation = Quat.IDENTITY
        smoothed = Quat.IDENTITY
        lastTimestampNs = 0L
        sampleCount = 0L
    }

    /** Feeds one gyroscope sample: angular velocity rad/s around device x/y/z. */
    @Synchronized
    fun onGyro(timestampNs: Long, wx: Float, wy: Float, wz: Float) {
        if (timestampNs <= 0L) return
        if (lastTimestampNs == 0L) {
            lastTimestampNs = timestampNs
            history.addLast(Sample(timestampNs, orientation, smoothed))
            sampleCount++
            return
        }
        val dt = (timestampNs - lastTimestampNs) / 1e9
        if (dt <= 0.0 || dt > 0.5) {
            // Gap or clock step: re-anchor instead of integrating a jump.
            lastTimestampNs = timestampNs
            smoothed = orientation
            history.addLast(Sample(timestampNs, orientation, smoothed))
            trim(timestampNs)
            sampleCount++
            return
        }
        lastTimestampNs = timestampNs
        val angle = sqrt((wx * wx + wy * wy + wz * wz).toDouble()) * dt
        if (angle > 1e-9) {
            val half = angle / 2.0
            // delta = (cos(angle/2), axis * sin(angle/2)); axis = w / |w|.
            val rate = angle / dt
            val k = sin(half) / rate
            val delta = Quat(kotlin.math.cos(half), wx * k, wy * k, wz * k)
            orientation = (orientation * delta).normalized()
        }
        val alpha = 1.0 - exp(-dt / tauSeconds)
        smoothed = slerp(smoothed, orientation, alpha)
        history.addLast(Sample(timestampNs, orientation, smoothed))
        trim(timestampNs)
        sampleCount++
    }

    private fun trim(nowNs: Long) {
        while (history.size > 2 && nowNs - history.first().timestampNs > HISTORY_NS) {
            history.removeFirst()
        }
        while (history.size > MAX_SAMPLES) history.removeFirst()
    }

    /**
     * Correction that rotates the frame captured at [sensorTimestampNs]
     * toward the smoothed trajectory. Returns identity when no gyro sample
     * covers that time (start of recording, sensor gap).
     */
    @Synchronized
    fun correctionAt(
        sensorTimestampNs: Long,
        frontCamera: Boolean = false
    ): HyperlapseCorrection {
        if (history.isEmpty() || sensorTimestampNs <= 0L) return HyperlapseCorrection()
        var chosen: Sample? = null
        for (sample in history) {
            if (sample.timestampNs <= sensorTimestampNs) chosen = sample else break
        }
        val sample = chosen ?: return HyperlapseCorrection()
        if (sensorTimestampNs - sample.timestampNs > MAX_SAMPLE_AGE_NS) {
            return HyperlapseCorrection()
        }
        // Delta rotation in the device/camera frame: real -> smoothed.
        val delta = (sample.orientation.conjugate() * sample.smoothed).normalized()
        val sign = if (delta.w < 0.0) -1.0 else 1.0
        val angle = 2.0 * acos(abs(delta.w).coerceIn(0.0, 1.0))
        if (angle < 1e-9) return HyperlapseCorrection()
        val s = sin(angle / 2.0)
        if (s < 1e-9) return HyperlapseCorrection()
        val ax = sign * delta.x / s
        val ay = sign * delta.y / s
        val az = sign * delta.z / s
        // Rotation vector components (radians) around device axes.
        val rx = ax * angle
        val ry = ay * angle
        val rz = az * angle
        // Yaw (y) shifts the image horizontally, pitch (x) vertically.
        // 0.9 UV per radian matches a ~55-60 degree horizontal field of view
        // closely enough inside the small crop margin; both clamp to it.
        val maxShift = HyperlapseMath.maxShiftUv
        // The front camera looks along +Z and its preview is mirrored, so
        // the horizontal (yaw) correction flips sign against the rear one.
        val yawSign = if (frontCamera) -1.0 else 1.0
        val shiftX = (yawSign * ry * UV_PER_RADIAN).toFloat().coerceIn(-maxShift, maxShift)
        val shiftY = (-rx * UV_PER_RADIAN).toFloat().coerceIn(-maxShift, maxShift)
        val rollDeg = Math.toDegrees(rz).toFloat()
            .coerceIn(-HyperlapseMath.MAX_ROLL_DEG, HyperlapseMath.MAX_ROLL_DEG)
        return HyperlapseCorrection(shiftX, shiftY, rollDeg)
    }

    companion object {
        private const val UV_PER_RADIAN = 0.9
        private const val HISTORY_NS = 10_000_000_000L
        private const val MAX_SAMPLE_AGE_NS = 250_000_000L
        private const val MAX_SAMPLES = 4_000
    }
}

/** Records gyroscope samples into a [GyroTrajectoryStabilizer]. */
class HyperlapseGyroRecorder(context: Context) {
    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroscope = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val stabilizer = GyroTrajectoryStabilizer()

    val hasGyroscope: Boolean get() = gyroscope != null

    // Angular-speed statistics since start(), for exposure planning:
    // Night caps per-frame exposure from how still the phone actually is.
    @Volatile private var rateSamples = 0L
    @Volatile private var rateSquareSum = 0.0
    @Volatile private var rateMax = 0f
    private val rateHistogram = IntArray(64) // 0..0.64 rad/s in 0.01 bins

    val gyroSampleCount: Long get() = rateSamples

    /** RMS angular speed (rad/s), or NaN before any sample. */
    fun gyroRateRms(): Float {
        val count = rateSamples
        if (count <= 0L) return Float.NaN
        return sqrt(rateSquareSum / count).toFloat()
    }

    /** 95th-percentile angular speed (rad/s), or NaN before any sample. */
    fun gyroRateP95(): Float {
        val count = rateSamples
        if (count <= 0L) return Float.NaN
        val target = (count * 0.95).toLong().coerceAtLeast(1L)
        var acc = 0L
        synchronized(rateHistogram) {
            for (i in rateHistogram.indices) {
                acc += rateHistogram[i]
                if (acc >= target) return (i + 1) * 0.01f
            }
        }
        return rateMax
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val wx = event.values[0]
            val wy = event.values[1]
            val wz = event.values[2]
            val rate = sqrt((wx * wx + wy * wy + wz * wz).toDouble()).toFloat()
            rateSamples++
            rateSquareSum += rate.toDouble() * rate
            if (rate > rateMax) rateMax = rate
            synchronized(rateHistogram) {
                val bin = (rate / 0.01f).toInt().coerceIn(0, rateHistogram.lastIndex)
                rateHistogram[bin]++
            }
            stabilizer.onGyro(event.timestamp, wx, wy, wz)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun start(): Boolean {
        val sm = sensorManager ?: return false
        val gyro = gyroscope ?: return false
        stabilizer.reset()
        rateSamples = 0L
        rateSquareSum = 0.0
        rateMax = 0f
        synchronized(rateHistogram) { rateHistogram.fill(0) }
        // ~200 Hz: fine enough to integrate hand shake without aliasing.
        return sm.registerListener(listener, gyro, 5_000)
    }

    fun stop() {
        sensorManager?.unregisterListener(listener)
    }
}

package it.frafol.camera

import android.hardware.camera2.CameraCharacteristics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class HyperlapseTest {

    @Test
    fun speedsCaptureInThe10To15FpsBand() {
        assertEquals(listOf(15, 10), HyperlapseSpeed.entries.map { it.captureFps })
        assertEquals(66_666_666L, HyperlapseSpeed.X2.intervalNs)
        assertEquals(100_000_000L, HyperlapseSpeed.X3.intervalNs)
        // Output stays 30 fps: capture fps * speed = output fps.
        for (speed in HyperlapseSpeed.entries) {
            assertEquals(TimelapseMath.OUTPUT_FPS, speed.captureFps * speed.speed)
        }
    }

    @Test
    fun cropIsInsideThe10To15PercentBandAndBoundsTheShift() {
        assertTrue(HyperlapseMath.CROP_SCALE in 1.10f..1.15f)
        // A violent shake clamps to the crop margin, never beyond it.
        val stabilizer = GyroTrajectoryStabilizer()
        var ts = 1_000_000_000L
        stabilizer.onGyro(ts, 0f, 0f, 0f)
        repeat(20) {
            ts += 5_000_000L
            stabilizer.onGyro(ts, 3f, -3f, 2f)
        }
        val correction = stabilizer.correctionAt(ts)
        assertTrue(abs(correction.shiftX) <= HyperlapseMath.maxShiftUv + 1e-6f)
        assertTrue(abs(correction.shiftY) <= HyperlapseMath.maxShiftUv + 1e-6f)
        assertTrue(abs(correction.rollDeg) <= HyperlapseMath.MAX_ROLL_DEG + 1e-6f)
    }

    @Test
    fun onlyRealtimeTimestampsAlignWithTheGyroClock() {
        assertTrue(
            HyperlapseMath.timestampsAlignable(
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            )
        )
        assertFalse(
            HyperlapseMath.timestampsAlignable(
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN
            )
        )
        assertFalse(HyperlapseMath.timestampsAlignable(null))
    }

    @Test
    fun smoothedTrajectoryRejectsShakeButFollowsPan() {
        // Fast yaw shake (5 Hz, +/-0.5 rad/s) for 2 s: the correction must
        // counter it, i.e. be non-trivial while shaking.
        val shaking = GyroTrajectoryStabilizer()
        var ts = 1_000_000_000L
        shaking.onGyro(ts, 0f, 0f, 0f)
        var maxShift = 0f
        for (i in 1..400) {
            ts += 5_000_000L
            val wy = (0.5 * sin(2.0 * Math.PI * 5.0 * i * 0.005)).toFloat()
            shaking.onGyro(ts, 0f, wy, 0f)
            maxShift = maxOf(maxShift, abs(shaking.correctionAt(ts).shiftX))
        }
        assertTrue("maxShift=$maxShift", maxShift > 0.002f)

        // A slow constant pan for 4 s is intentional motion: after the
        // smoothing time constant the correction settles to a small lag,
        // far below the shake correction for the same peak rate.
        val panning = GyroTrajectoryStabilizer()
        ts = 1_000_000_000L
        panning.onGyro(ts, 0f, 0f, 0f)
        repeat(800) {
            ts += 5_000_000L
            panning.onGyro(ts, 0f, 0.1f, 0f)
        }
        val panCorrection = panning.correctionAt(ts)
        // Steady-state lag = rate * tau = 0.06 rad, inside the crop.
        assertTrue(abs(panCorrection.shiftX) in 0.02f..HyperlapseMath.maxShiftUv)
    }

    @Test
    fun frontCameraFlipsHorizontalCorrection() {
        val stabilizer = GyroTrajectoryStabilizer()
        var ts = 1_000_000_000L
        stabilizer.onGyro(ts, 0f, 0f, 0f)
        repeat(20) {
            ts += 5_000_000L
            stabilizer.onGyro(ts, 0f, 1f, 0f)
        }
        val rear = stabilizer.correctionAt(ts, frontCamera = false)
        val front = stabilizer.correctionAt(ts, frontCamera = true)
        assertTrue(abs(rear.shiftX) > 0.001f)
        assertEquals(-rear.shiftX, front.shiftX, 1e-6f)
        assertEquals(rear.shiftY, front.shiftY, 1e-6f)
    }

    @Test
    fun correctionUsesTheFrameTimestampNotNow() {
        val stabilizer = GyroTrajectoryStabilizer()
        var ts = 1_000_000_000L
        stabilizer.onGyro(ts, 0f, 0f, 0f)
        val stillTs = ts
        repeat(100) {
            ts += 5_000_000L
            stabilizer.onGyro(ts, 0f, 1f, 0f)
        }
        // The frame captured while still needs (almost) no correction even
        // though the phone has since rotated.
        val early = stabilizer.correctionAt(stillTs)
        assertEquals(0f, early.shiftX, 0.001f)
        // No gyro coverage at all: identity, never a guessed correction.
        assertEquals(
            HyperlapseCorrection(),
            GyroTrajectoryStabilizer().correctionAt(ts)
        )
    }
}

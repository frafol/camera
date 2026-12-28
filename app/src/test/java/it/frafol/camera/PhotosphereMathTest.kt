package it.frafol.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.tan

class PhotosphereMathTest {

    private val tanX = tan(Math.toRadians(55.0 / 2))
    private val tanY = tan(Math.toRadians(75.0 / 2))

    @Test
    fun directionYawPitchRoundTrip() {
        for ((yaw, pitch) in listOf(0.0 to 0.0, 90.0 to 0.0, 180.0 to 30.0, 270.0 to -45.0, 359.0 to 80.0)) {
            val (y, p) = PhotosphereMath.yawPitchOf(PhotosphereMath.direction(yaw, pitch))
            assertEquals(yaw, y, 1e-6)
            assertEquals(pitch, p, 1e-6)
        }
    }

    @Test
    fun lookingAtNorthRightIsEast() {
        val basis = PhotosphereMath.CameraBasis.lookingAt(0.0, 0.0)
        assertEquals(1.0, basis.right.x, 1e-9)
        assertEquals(1.0, basis.up.z, 1e-9)
        assertEquals(1.0, basis.forward.y, 1e-9)
        // A point to the east projects to the right half of the frame.
        val east = PhotosphereMath.projectToFrame(PhotosphereMath.direction(20.0, 0.0), basis, tanX, tanY)
        assertNotNull(east)
        assertTrue(east!!.first > 0.5)
        val up = PhotosphereMath.projectToFrame(PhotosphereMath.direction(0.0, 20.0), basis, tanX, tanY)
        assertTrue(up!!.second < 0.5)
        // Behind the camera does not project.
        assertNull(PhotosphereMath.projectToFrame(PhotosphereMath.direction(180.0, 0.0), basis, tanX, tanY))
    }

    @Test
    fun fullGridCoversSphere() {
        val targets = PhotosphereMath.targets(PhotosphereMath.Coverage.FULL)
        assertEquals(44, targets.size)
        val coverage = PhotosphereMath.coverageFraction(targets, tanX, tanY)
        assertTrue("coverage=$coverage", coverage > 0.995)
    }

    @Test
    fun quickGridCoversMostOfSphere() {
        val targets = PhotosphereMath.targets(PhotosphereMath.Coverage.QUICK)
        assertEquals(26, targets.size)
        val coverage = PhotosphereMath.coverageFraction(targets, tanX, tanY)
        assertTrue("coverage=$coverage", coverage > 0.93)
    }

    @Test
    fun equirectCenterIsNorthHorizon() {
        val dir = PhotosphereMath.equirectDirection(2047, 1023, 4096, 2048)
        val (yaw, pitch) = PhotosphereMath.yawPitchOf(dir)
        assertTrue(yaw < 1.0 || yaw > 359.0)
        assertEquals(0.0, pitch, 0.2)
    }

    @Test
    fun gpanoXmpAndJpegInsertion() {
        val xmp = PhotosphereMath.gpanoXmp(6144, 3072, 350.0, 40)
        assertTrue(xmp.contains("GPano:ProjectionType=\"equirectangular\""))
        assertTrue(xmp.contains("GPano:FullPanoWidthPixels=\"6144\""))
        assertTrue(xmp.contains("GPano:PoseHeadingDegrees=\"350.00\""))
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val out = PhotosphereMath.insertXmpIntoJpeg(jpeg, xmp)
        assertEquals(0xFF.toByte(), out[2])
        assertEquals(0xE1.toByte(), out[3])
        val length = ((out[4].toInt() and 0xFF) shl 8) or (out[5].toInt() and 0xFF)
        assertEquals(out.size, jpeg.size + 2 + length)
        assertTrue(String(out, Charsets.UTF_8).contains("http://ns.adobe.com/xap/1.0/"))
        // Non-JPEG input is returned unchanged.
        assertTrue(PhotosphereMath.insertXmpIntoJpeg(byteArrayOf(1, 2, 3), xmp).contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun blendWeightFeathersToZero() {
        assertTrue(PhotosphereMath.blendWeight(0.5, 0.5) > 0.9)
        assertEquals(0.0, PhotosphereMath.blendWeight(0.0, 0.5), 1e-9)
        assertEquals(0.0, PhotosphereMath.blendWeight(0.5, 1.0), 1e-9)
        assertTrue(PhotosphereMath.blendWeight(0.8, 0.5) in 0.0..0.6)
    }

    @Test
    fun correctedBasisMovesAxis() {
        val basis = PhotosphereMath.CameraBasis.lookingAt(10.0, 0.0)
        val moved = basis.corrected(yawDeg = 5.0, pitchDeg = 3.0)
        val (yaw, pitch) = moved.yawPitch()
        assertEquals(15.0, yaw, 0.6)
        assertEquals(3.0, pitch, 0.6)
    }

    @Test
    fun basisAndPoleProjectionAreContinuousThroughZenithAndNadir() {
        // Sweep the camera axis through both poles by rotating the basis
        // about its own right axis, as the continuous game-vector quaternion
        // does on device. No yaw/pitch is involved, so nothing may flip:
        // consecutive bases and the projected pole dot move by ~the step.
        for (pole in listOf(90.0, -90.0)) {
            var basis = PhotosphereMath.CameraBasis.lookingAt(0.0, 0.0)
            var previousUv: Pair<Double, Double>? = null
            var angle = 0.0
            while (angle < 110.0) { // 55 steps of 2 deg = exactly 110 deg, past the pole
                val stepped = basis.rotateAbout(basis.right, if (pole > 0) 2.0 else -2.0)
                assertTrue(
                    "basis step at $angle deg toward $pole",
                    PhotosphereMath.angleBetweenDeg(basis.axis, stepped.axis) < 2.1
                )
                basis = stepped
                angle += 2.0
                if (angle >= 70.0) {
                    val uv = PhotosphereMath.projectToFrame(
                        PhotosphereMath.direction(0.0, pole), basis, tanX, tanY, margin = 0.25
                    )
                    assertNotNull("pole dot lost at $angle deg toward $pole", uv)
                    previousUv?.let { prev ->
                        assertTrue(
                            "pole dot jumped at $angle deg toward $pole: $prev -> $uv",
                            abs(uv!!.first - prev.first) < 0.08 &&
                                abs(uv.second - prev.second) < 0.08
                        )
                    }
                    previousUv = uv
                }
            }
            // Axis ends past the pole, still continuous, dot still framed.
            assertTrue(abs(basis.axis.z) > 0.93)
        }
    }
}

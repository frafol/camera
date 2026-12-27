package it.frafol.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure geometry for the Photosphere mode. No Android types, so the whole
 * projection/coverage model is unit-testable on the JVM.
 *
 * World frame: ENU (x = east, y = north, z = up), matching the rotation
 * vector sensor. A direction is yaw (azimuth, degrees clockwise from north)
 * and pitch (degrees above the horizon). Equirectangular output maps
 * u = (yaw + 180) / 360 * width, v = (90 - pitch) / 180 * height.
 */
object PhotosphereMath {

    data class Vec3(val x: Double, val y: Double, val z: Double) {
        operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
        operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
        fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
        fun length() = sqrt(dot(this))
        fun normalized(): Vec3 {
            val l = length()
            return if (l < 1e-12) Vec3(0.0, 1.0, 0.0) else Vec3(x / l, y / l, z / l)
        }
        fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    }

    /** Unit direction for [yawDeg] clockwise from north and [pitchDeg] above horizon. */
    fun direction(yawDeg: Double, pitchDeg: Double): Vec3 {
        val yaw = Math.toRadians(yawDeg)
        val pitch = Math.toRadians(pitchDeg)
        return Vec3(sin(yaw) * cos(pitch), cos(yaw) * cos(pitch), sin(pitch))
    }

    fun yawPitchOf(dir: Vec3): Pair<Double, Double> {
        val d = dir.normalized()
        val pitch = Math.toDegrees(kotlin.math.asin(d.z.coerceIn(-1.0, 1.0)))
        var yaw = Math.toDegrees(atan2(d.x, d.y))
        if (yaw < 0) yaw += 360.0
        return yaw to pitch
    }

    /** Smallest absolute angular distance between two directions, in degrees. */
    fun angleBetweenDeg(a: Vec3, b: Vec3): Double =
        Math.toDegrees(acos(a.normalized().dot(b.normalized()).coerceIn(-1.0, 1.0)))

    /**
     * Camera basis in world coordinates from a device->world rotation matrix
     * (row-major 3x3, as SensorManager.getRotationMatrixFromVector produces).
     * Rear camera: right = device +X, up = device +Y, forward = device -Z.
     */
    class CameraBasis(val right: Vec3, val up: Vec3, val forward: Vec3) {
        /** World direction of the optical axis. */
        val axis: Vec3 get() = forward

        fun yawPitch(): Pair<Double, Double> = yawPitchOf(forward)

        /** Rotate the whole basis by small yaw/pitch corrections (alignment refinement). */
        fun corrected(yawDeg: Double, pitchDeg: Double): CameraBasis {
            // Yaw about world up, then pitch about the (new) camera right axis.
            val yawed = rotateAbout(Vec3(0.0, 0.0, 1.0), -yawDeg)
            val pitched = yawed.rotateAbout(yawed.right, pitchDeg)
            return pitched
        }

        fun rotateAbout(axis: Vec3, angleDeg: Double): CameraBasis {
            fun rot(v: Vec3): Vec3 {
                val a = axis.normalized()
                val t = Math.toRadians(angleDeg)
                return (v * cos(t) + a.cross(v) * sin(t) + a * (a.dot(v) * (1 - cos(t)))).normalized()
            }
            return CameraBasis(rot(right), rot(up), rot(forward))
        }

        companion object {
            fun fromRotationMatrix(m: FloatArray): CameraBasis {
                // Columns are the device axes expressed in world coordinates.
                val right = Vec3(m[0].toDouble(), m[3].toDouble(), m[6].toDouble()).normalized()
                val up = Vec3(m[1].toDouble(), m[4].toDouble(), m[7].toDouble()).normalized()
                val back = Vec3(m[2].toDouble(), m[5].toDouble(), m[8].toDouble()).normalized()
                return CameraBasis(right, up, back * -1.0)
            }

            /** Basis for a level camera looking at [yawDeg]/[pitchDeg] (tests, target preview). */
            fun lookingAt(yawDeg: Double, pitchDeg: Double): CameraBasis {
                val forward = direction(yawDeg, pitchDeg)
                val worldUp = Vec3(0.0, 0.0, 1.0)
                val right = if (abs(forward.z) > 0.999) {
                    // At the poles "right" is defined by yaw alone.
                    direction(yawDeg + 90.0, 0.0)
                } else {
                    forward.cross(worldUp).normalized()
                }
                val up = right.cross(forward).normalized()
                return CameraBasis(right, up, forward)
            }
        }
    }

    /**
     * Project a world direction into a frame. Returns normalized image
     * coordinates (0..1) or null when behind the camera / outside [margin].
     * [tanHalfFovX]/[tanHalfFovY] are tan(horizontal/vertical FOV / 2).
     */
    fun projectToFrame(
        dir: Vec3,
        basis: CameraBasis,
        tanHalfFovX: Double,
        tanHalfFovY: Double,
        margin: Double = 0.0
    ): Pair<Double, Double>? {
        val z = dir.dot(basis.forward)
        if (z <= 1e-6) return null
        val x = dir.dot(basis.right) / z
        val y = dir.dot(basis.up) / z
        val u = 0.5 + 0.5 * x / tanHalfFovX
        val v = 0.5 - 0.5 * y / tanHalfFovY
        if (u < -margin || u > 1.0 + margin || v < -margin || v > 1.0 + margin) return null
        return u to v
    }

    /** Equirectangular pixel (center) -> world direction. */
    fun equirectDirection(px: Int, py: Int, width: Int, height: Int): Vec3 {
        val yaw = (px + 0.5) / width * 360.0 - 180.0
        val pitch = 90.0 - (py + 0.5) / height * 180.0
        return direction(yaw, pitch)
    }

    /** One guided capture target. */
    data class Target(val yawDeg: Double, val pitchDeg: Double) {
        val dir: Vec3 get() = direction(yawDeg, pitchDeg)
    }

    enum class Coverage { FULL, QUICK }

    /**
     * Target grid. Portrait main camera FOV is roughly 55 x 75 degrees, so a
     * 36-degree yaw step at the equator keeps >35% horizontal overlap and a
     * 27-degree pitch step keeps >60% vertical overlap: the overlap the
     * alignment refinement and feather blending need to hide seams.
     * Rows shrink toward the poles (directions converge) and both poles are
     * explicit targets, so the sphere has no zenith/nadir holes.
     */
    fun targets(coverage: Coverage, startYawDeg: Double = 0.0): List<Target> {
        val rows: List<Pair<Double, Int>> = when (coverage) {
            Coverage.FULL -> listOf(
                0.0 to 10, 27.0 to 10, -27.0 to 10, 54.0 to 6, -54.0 to 6
            )
            Coverage.QUICK -> listOf(
                0.0 to 10, 38.0 to 8, -38.0 to 8
            )
        }
        val out = ArrayList<Target>()
        // Equator first (best reference ring), then alternate up/down rows.
        val ordered = rows.sortedBy { abs(it.first) }
        for ((pitch, count) in ordered) {
            for (i in 0 until count) {
                val yaw = startYawDeg + i * 360.0 / count + if (pitch == 0.0) 0.0 else 180.0 / count
                out += Target(((yaw % 360.0) + 360.0) % 360.0, pitch)
            }
        }
        if (coverage == Coverage.FULL) {
            out += Target(startYawDeg, 90.0)
            out += Target(startYawDeg, -90.0)
        }
        return out
    }

    /** Fraction of the sphere covered by frames at [targets] with the given FOV (sampled). */
    fun coverageFraction(
        targets: List<Target>,
        tanHalfFovX: Double,
        tanHalfFovY: Double,
        samplesYaw: Int = 180,
        samplesPitch: Int = 90
    ): Double {
        val bases = targets.map { CameraBasis.lookingAt(it.yawDeg, it.pitchDeg) }
        var coveredW = 0.0
        var totalW = 0.0
        for (py in 0 until samplesPitch) {
            val pitch = 90.0 - (py + 0.5) / samplesPitch * 180.0
            val w = cos(Math.toRadians(pitch))
            for (px in 0 until samplesYaw) {
                val yaw = (px + 0.5) / samplesYaw * 360.0 - 180.0
                val dir = direction(yaw, pitch)
                totalW += w
                if (bases.any { projectToFrame(dir, it, tanHalfFovX, tanHalfFovY) != null }) coveredW += w
            }
        }
        return if (totalW == 0.0) 0.0 else coveredW / totalW
    }

    /** GPano XMP packet for an equirectangular JPEG. */
    fun gpanoXmp(
        width: Int,
        height: Int,
        headingDeg: Double,
        sourcePhotos: Int,
        captureSoftware: String = "Camera",
        stitchingSoftware: String = "Camera Photosphere"
    ): String {
        val heading = ((headingDeg % 360.0) + 360.0) % 360.0
        return """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description rdf:about="" xmlns:GPano="http://ns.google.com/photos/1.0/panorama/" GPano:UsePanoramaViewer="True" GPano:CaptureSoftware="$captureSoftware" GPano:StitchingSoftware="$stitchingSoftware" GPano:ProjectionType="equirectangular" GPano:PoseHeadingDegrees="${"%.2f".format(java.util.Locale.US, heading)}" GPano:PosePitchDegrees="0.00" GPano:PoseRollDegrees="0.00" GPano:InitialViewHeadingDegrees="${"%.2f".format(java.util.Locale.US, heading)}" GPano:InitialViewPitchDegrees="0" GPano:InitialViewRollDegrees="0" GPano:CroppedAreaImageWidthPixels="$width" GPano:CroppedAreaImageHeightPixels="$height" GPano:FullPanoWidthPixels="$width" GPano:FullPanoHeightPixels="$height" GPano:CroppedAreaLeftPixels="0" GPano:CroppedAreaTopPixels="0" GPano:SourcePhotosCount="$sourcePhotos" GPano:ExposureLockUsed="True"/></rdf:RDF></x:xmpmeta>"""
    }

    /**
     * Insert an XMP APP1 segment right after the JPEG SOI marker.
     * Returns the original bytes unchanged when the input is not a JPEG.
     */
    fun insertXmpIntoJpeg(jpeg: ByteArray, xmp: String): ByteArray {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return jpeg
        val header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.UTF_8)
        val payload = header + xmp.toByteArray(Charsets.UTF_8)
        val segmentLength = payload.size + 2
        if (segmentLength > 0xFFFF) return jpeg
        val out = ByteArray(jpeg.size + 2 + segmentLength)
        out[0] = jpeg[0]; out[1] = jpeg[1]
        out[2] = 0xFF.toByte(); out[3] = 0xE1.toByte()
        out[4] = (segmentLength shr 8).toByte(); out[5] = segmentLength.toByte()
        payload.copyInto(out, 6)
        jpeg.copyInto(out, 6 + payload.size, 2)
        return out
    }

    /** Blend weight: strongest at frame center, feathered to zero at the edges. */
    fun blendWeight(u: Double, v: Double): Double {
        val dx = abs(u - 0.5) * 2.0
        val dy = abs(v - 0.5) * 2.0
        val d = maxOf(dx, dy)
        if (d >= 1.0) return 0.0
        // Cosine feather over the outer 45% plus a center preference so the
        // sharpest, least-distorted part of each frame wins the seam.
        val feather = if (d < 0.35) 1.0 else 0.5 * (1.0 + cos(PI * (d - 0.35) / 0.65))
        val center = 1.0 - 0.55 * (dx * dx + dy * dy) / 2.0
        val w = feather * center
        return w * w
    }
}

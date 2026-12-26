package it.frafol.camera

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure astronomy math for Stars mode: no Android types, unit-testable.
 *
 * Frames: equatorial J2000 (RA hours, Dec degrees) -> horizontal (azimuth from true
 * north, eastward; altitude) -> world ENU vector (east, north, up) -> device vector
 * via the inverse rotation matrix -> pinhole screen projection.
 */
object StarsAstro {
    const val DEG = PI / 180.0

    data class Vec3(val x: Double, val y: Double, val z: Double) {
        operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
        operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
        operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
        fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
        fun length() = sqrt(dot(this))
        fun normalized(): Vec3 { val l = length(); return if (l == 0.0) this else this * (1.0 / l) }
    }

    data class AltAz(val altitudeDeg: Double, val azimuthDeg: Double)

    /** Julian date from Unix epoch milliseconds. */
    fun julianDate(epochMillis: Long): Double = epochMillis / 86_400_000.0 + 2440587.5

    /** Greenwich mean sidereal time, degrees in [0,360). Meeus low-precision formula. */
    fun gmstDeg(epochMillis: Long): Double {
        val jd = julianDate(epochMillis)
        val t = (jd - 2451545.0) / 36525.0
        var gmst = 280.46061837 + 360.98564736629 * (jd - 2451545.0) +
            0.000387933 * t * t - t * t * t / 38710000.0
        gmst %= 360.0
        if (gmst < 0) gmst += 360.0
        return gmst
    }

    /** Local sidereal time, degrees in [0,360). Longitude east-positive. */
    fun lstDeg(epochMillis: Long, longitudeDeg: Double): Double {
        var lst = (gmstDeg(epochMillis) + longitudeDeg) % 360.0
        if (lst < 0) lst += 360.0
        return lst
    }

    /** Equatorial (RA hours, Dec deg) to horizontal for an observer. */
    fun equatorialToAltAz(raHours: Double, decDeg: Double, latDeg: Double, lstDegrees: Double): AltAz {
        val ha = (lstDegrees - raHours * 15.0) * DEG
        val dec = decDeg * DEG
        val lat = latDeg * DEG
        val sinAlt = sin(dec) * sin(lat) + cos(dec) * cos(lat) * cos(ha)
        val alt = asin(sinAlt.coerceIn(-1.0, 1.0))
        val az = atan2(
            -cos(dec) * sin(ha),
            sin(dec) * cos(lat) - cos(dec) * sin(lat) * cos(ha)
        )
        var azDeg = az / DEG
        if (azDeg < 0) azDeg += 360.0
        return AltAz(alt / DEG, azDeg)
    }

    /** Horizontal to world ENU unit vector (x=east, y=north, z=up), true north. */
    fun altAzToEnu(altAz: AltAz): Vec3 {
        val alt = altAz.altitudeDeg * DEG
        val az = altAz.azimuthDeg * DEG
        return Vec3(sin(az) * cos(alt), cos(az) * cos(alt), sin(alt))
    }

    fun equatorialToEnu(raHours: Double, decDeg: Double, latDeg: Double, lstDegrees: Double): Vec3 =
        altAzToEnu(equatorialToAltAz(raHours, decDeg, latDeg, lstDegrees))

    /**
     * Rotate a true-north ENU vector into the magnetic frame used by Android's
     * rotation vector. Declination is east-positive (GeomagneticField.getDeclination).
     */
    fun trueToMagneticEnu(v: Vec3, declinationDeg: Double): Vec3 {
        val d = declinationDeg * DEG
        return Vec3(cos(d) * v.x - sin(d) * v.y, sin(d) * v.x + cos(d) * v.y, v.z)
    }

    /**
     * World ENU (magnetic) to device coordinates. [r] is the row-major 3x3 rotation
     * matrix from SensorManager.getRotationMatrixFromVector (device -> world).
     * Device axes: x right, y up the screen, z out of the screen.
     */
    fun worldToDevice(v: Vec3, r: FloatArray): Vec3 = Vec3(
        r[0] * v.x + r[3] * v.y + r[6] * v.z,
        r[1] * v.x + r[4] * v.y + r[7] * v.z,
        r[2] * v.x + r[5] * v.y + r[8] * v.z
    )

    // ---- Orientation quaternions (w, x, y, z), zenith-stable ----

    /** Row-major device->world rotation matrix from a unit quaternion (w,x,y,z). */
    fun quaternionToMatrix(q: FloatArray): FloatArray {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        return floatArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)
        )
    }

    /** Quaternion conjugate (inverse for unit quaternions), (w,x,y,z). */
    fun conjugateQuaternion(q: FloatArray): FloatArray =
        floatArrayOf(q[0], -q[1], -q[2], -q[3])

    /**
     * Hamilton product a*b: applies b first, then a (matrix Ra * Rb), matching
     * [quaternionToMatrix] composition.
     */
    fun multiplyQuaternions(a: FloatArray, b: FloatArray): FloatArray {
        val aw = a[0]; val ax = a[1]; val ay = a[2]; val az = a[3]
        val bw = b[0]; val bx = b[1]; val by = b[2]; val bz = b[3]
        return floatArrayOf(
            aw * bw - ax * bx - ay * by - az * bz,
            aw * bx + ax * bw + ay * bz - az * by,
            aw * by - ax * bz + ay * bw + az * bx,
            aw * bz + ax * by - ay * bx + az * bw
        )
    }

    /** Angle in degrees between two orientations, sign-insensitive. */
    fun quaternionAngleDeg(a: FloatArray, b: FloatArray): Double {
        val dot = abs(
            a[0].toDouble() * b[0] + a[1].toDouble() * b[1] +
                a[2].toDouble() * b[2] + a[3].toDouble() * b[3]
        ).coerceIn(0.0, 1.0)
        return 2.0 * kotlin.math.acos(dot) / DEG
    }

    /**
     * Aligns the magnetometer-free game rotation vector to true heading.
     * Indoors (steel, wiring, speakers) the magnetic heading inside
     * TYPE_ROTATION_VECTOR can step by tens of degrees in one sample, worst
     * pointing up where heading is around the near-vertical camera axis: the
     * map flips to constellations on the other side of the sky (field video:
     * ACQUARIO -> CENTAURO -> Markab within seconds). The game vector is
     * gyro/accelerometer only and cannot step like that; it only drifts
     * slowly. So: capture the world correction once from the magnetic
     * vector, then track with the game vector, re-aligning very slowly
     * (capped, only below 60 degrees camera altitude) to cancel drift.
     */
    class GameAlignment {
        private var correction: FloatArray? = null
        private var alignSum: FloatArray? = null
        private var alignSamples = 0
        private var alignMs = 0.0

        /** True once the initial reference heading has been locked. */
        var isLocked = false
            private set

        /** Feed paired samples; returns aligned orientation or null pre-align. */
        fun update(
            gameQ: FloatArray?, magneticQ: FloatArray?, dtMs: Double
        ): FloatArray? {
            if (gameQ == null) return magneticQ
            val corr = correction
            if (corr == null || !isLocked) {
                if (magneticQ == null) return corr?.let {
                    multiplyQuaternions(it, gameQ)
                }
                // Initial reference lock (like Stellarium asking to point the
                // phone up first): average the world correction over the
                // first samples while the user holds still, instead of
                // trusting one magnetic sample that may already be disturbed.
                // Provisional correction is used meanwhile; lock after ~25
                // samples or 3 s, whichever comes first.
                val sample = multiplyQuaternions(
                    magneticQ, conjugateQuaternion(gameQ)
                )
                val sum = alignSum
                // Disturbance rejection while locking: a correction sample
                // far from the running average is a magnetic step, not the
                // reference heading; ignore it (timeout still locks).
                if (sum != null && alignSamples >= 1 &&
                    quaternionAngleDeg(correction ?: sample, sample) > 20.0
                ) {
                    alignMs += dtMs
                    if (alignMs >= 3_000.0) isLocked = true
                    return multiplyQuaternions(correction!!, gameQ)
                }
                if (sum == null) {
                    alignSum = sample.copyOf()
                } else {
                    val dot = sum[0] * sample[0] + sum[1] * sample[1] +
                        sum[2] * sample[2] + sum[3] * sample[3]
                    val sign = if (dot < 0) -1f else 1f
                    for (i in 0..3) sum[i] += sign * sample[i]
                }
                alignSamples++
                alignMs += dtMs
                val acc = alignSum!!
                val len = kotlin.math.sqrt(
                    (acc[0] * acc[0] + acc[1] * acc[1] +
                        acc[2] * acc[2] + acc[3] * acc[3]).toDouble()
                ).toFloat().coerceAtLeast(1e-6f)
                correction = FloatArray(4) { acc[it] / len }
                if (alignSamples >= 25 || alignMs >= 3_000.0) isLocked = true
                return multiplyQuaternions(correction!!, gameQ)
            }
            var aligned = multiplyQuaternions(corr, gameQ)
            // Slow drift re-alignment toward the magnetic heading: at most
            // ~0.5 deg/s, and never near the zenith where magnetic heading
            // is the noisy part. A magnetic step therefore cannot flip the
            // map; it can only nudge it over many seconds.
            if (magneticQ != null && abs(cameraAltitudeDeg(aligned)) < 60.0) {
                val angle = quaternionAngleDeg(aligned, magneticQ)
                if (angle > 0.01) {
                    val maxStep = 0.5 * (dtMs / 1000.0)
                    val alpha = (maxStep / angle).coerceIn(0.0, 0.02).toFloat()
                    if (alpha > 0f) {
                        aligned = blendQuaternions(aligned, magneticQ, alpha)
                        correction = multiplyQuaternions(
                            aligned, conjugateQuaternion(gameQ)
                        )
                    }
                }
            }
            return aligned
        }
    }

    /**
     * Smoothing + outlier gate for orientation samples. A single sample that
     * steps implausibly far from the smoothed orientation (magnetic flip,
     * sensor glitch) is held back; only a run of consistent samples near the
     * new orientation re-acquires, so one bad sample never streaks the map.
     */
    class OrientationFilter {
        private var smoothed: FloatArray? = null
        private var outlier: FloatArray? = null
        private var outlierCount = 0
        private var lastMs = 0L

        fun update(q: FloatArray, nowMs: Long): FloatArray {
            val prev = smoothed
            if (prev == null) {
                smoothed = q; lastMs = nowMs; return q
            }
            val dtMs = (nowMs - lastMs).coerceIn(1L, 250L).toDouble()
            val stepDeg = quaternionAngleDeg(prev, q)
            // Hand rotation tops out far below this per-sample rate at game
            // delay; a bigger instantaneous step is a sensor/magnetic jump.
            val maxStepDeg = 30.0 + 360.0 * (dtMs / 1000.0)
            if (stepDeg > maxStepDeg) {
                val held = outlier
                outlierCount = if (held != null &&
                    quaternionAngleDeg(held, q) < 15.0
                ) outlierCount + 1 else 1
                outlier = q
                if (outlierCount < 8) return prev
                // Sustained, consistent new orientation: re-acquire.
                smoothed = q; outlier = null; outlierCount = 0; lastMs = nowMs
                return q
            }
            outlier = null; outlierCount = 0
            var alpha = (1.0 - kotlin.math.exp(-dtMs / 60.0)).toFloat()
                .coerceIn(0.05f, 0.6f)
            alpha = (alpha * zenithDampingFactor(cameraAltitudeDeg(prev)))
                .toFloat().coerceAtLeast(0.01f)
            val out = blendQuaternions(prev, q, alpha)
            smoothed = out; lastMs = nowMs
            return out
        }
    }

    /**
     * Altitude the rear camera points at, degrees. Camera forward is device -z;
     * its world up component is -r[8]. Near +90 the phone points at the zenith,
     * where any azimuth/roll decomposition flips: callers must stay in
     * quaternion/matrix space there instead of extracting heading angles.
     */
    fun cameraAltitudeDeg(q: FloatArray): Double {
        val up = -(1.0 - 2.0 * (q[1].toDouble() * q[1] + q[2].toDouble() * q[2]))
        return asin(up.coerceIn(-1.0, 1.0)) / DEG
    }

    /**
     * Smoothing multiplier near the zenith. Pointing almost straight up, the
     * magnetometer heading around the (near-vertical) camera axis gets noisy and
     * tiny tilts swing the map; damping the blend from 70 to 85 degrees of camera
     * altitude keeps azimuth/roll continuous instead of glitching, at the cost of
     * a little extra lag only while aimed at the zenith.
     */
    fun zenithDampingFactor(cameraAltitudeDeg: Double): Double {
        val t = ((abs(cameraAltitudeDeg) - 70.0) / 15.0).coerceIn(0.0, 1.0)
        val smooth = t * t * (3.0 - 2.0 * t)
        return 1.0 - 0.78 * smooth
    }

    /**
     * Slerp between unit quaternions with sign continuity: q and -q are the same
     * rotation, so flip [next] into [prev]'s hemisphere first or the blend spins
     * the long way around (a visible map flip, worst near the zenith).
     */
    fun blendQuaternions(prev: FloatArray, next: FloatArray, alpha: Float): FloatArray {
        val a = alpha.coerceIn(0f, 1f)
        var dot = prev[0] * next[0] + prev[1] * next[1] + prev[2] * next[2] + prev[3] * next[3]
        val sign = if (dot < 0) -1f else 1f
        dot = abs(dot).coerceIn(0f, 1f)
        val theta = kotlin.math.acos(dot)
        val sinTheta = sin(theta)
        val out = FloatArray(4)
        if (sinTheta < 1e-4f) {
            for (i in 0..3) out[i] = prev[i] + a * (sign * next[i] - prev[i])
        } else {
            val wa = sin((1 - a) * theta) / sinTheta
            val wb = sin(a * theta) / sinTheta
            for (i in 0..3) out[i] = wa * prev[i] + wb * sign * next[i]
        }
        val norm = sqrt(out.sumOf { (it * it).toDouble() }).toFloat()
        if (norm > 0f) for (i in 0..3) out[i] /= norm
        return out
    }

    data class ScreenPoint(val x: Float, val y: Float, val inFront: Boolean)

    /**
     * Pinhole projection of a device-frame direction. Rear camera looks along -z,
     * screen right is +x, screen up is +y. [fxPx]/[fyPx] are focal lengths in pixels
     * for the displayed (cropped) preview.
     *
     * Directions within ~2 degrees of the camera plane are reported not-in-front:
     * dividing by a near-zero forward component explodes coordinates to huge
     * values, and line segments to those points streak across the map (the
     * zenith glitch when the horizon/figures cross the camera plane). The real
     * preview field of view is far narrower, so nothing visible is lost.
     */
    fun project(device: Vec3, widthPx: Float, heightPx: Float, fxPx: Float, fyPx: Float): ScreenPoint {
        val forward = -device.z
        if (forward <= 0.035) return ScreenPoint(0f, 0f, false)
        val x = widthPx / 2f + (device.x / forward).toFloat() * fxPx
        val y = heightPx / 2f - (device.y / forward).toFloat() * fyPx
        return ScreenPoint(x, y, true)
    }

    /**
     * Focal length in pixels for a preview that fills the screen (FILL_CENTER).
     * The sensor is landscape (physical width > height); the portrait preview stream
     * crops it to [streamAspect] (width/height, e.g. 0.75 for 4:3), then the stream
     * is scaled to fill [screenW]x[screenH], cropping the overflow.
     */
    /**
     * Whether a projected line segment is safe to draw. Segments longer than the
     * screen diagonal are chords across the camera plane (one endpoint wrapped
     * around behind the phone), not real figure/horizon edges: skip them instead
     * of streaking a line across the whole map.
     */
    fun shouldDrawSegment(
        ax: Float, ay: Float, bx: Float, by: Float, widthPx: Float, heightPx: Float
    ): Boolean {
        if (!ax.isFinite() || !ay.isFinite() || !bx.isFinite() || !by.isFinite()) return false
        return hypot((bx - ax).toDouble(), (by - ay).toDouble()) <= hypot(widthPx.toDouble(), heightPx.toDouble())
    }

    data class ClippedSegment(val ax: Float, val ay: Float, val bx: Float, val by: Float)

    /**
     * Liang-Barsky clip of a segment to the viewport rectangle. Constellation
     * edges whose endpoints project far off screen (figure partly behind the
     * camera near the zenith) must be cut at the screen edge, never drawn as
     * long chords streaking across the map. Null when fully outside.
     */
    fun clipSegmentToRect(
        ax: Float, ay: Float, bx: Float, by: Float, widthPx: Float, heightPx: Float
    ): ClippedSegment? {
        if (!ax.isFinite() || !ay.isFinite() || !bx.isFinite() || !by.isFinite()) return null
        val dx = bx - ax
        val dy = by - ay
        var t0 = 0f
        var t1 = 1f
        // p[i] * t <= q[i] for left, right, top, bottom.
        val p = floatArrayOf(-dx, dx, -dy, dy)
        val q = floatArrayOf(ax, widthPx - ax, ay, heightPx - ay)
        for (i in 0..3) {
            if (p[i] == 0f) {
                if (q[i] < 0f) return null
            } else {
                val r = q[i] / p[i]
                if (p[i] < 0f) {
                    if (r > t1) return null
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return null
                    if (r < t1) t1 = r
                }
            }
        }
        return ClippedSegment(ax + t0 * dx, ay + t0 * dy, ax + t1 * dx, ay + t1 * dy)
    }

    /**
     * Sutherland-Hodgman clip of a polygon (artwork silhouette hull) to the
     * viewport. A hull built from a partly off-screen figure otherwise fills a
     * huge polygon across the whole preview.
     */
    fun clipPolygonToRect(
        points: List<Pair<Float, Float>>, widthPx: Float, heightPx: Float
    ): List<Pair<Float, Float>> {
        var poly = points.filter { it.first.isFinite() && it.second.isFinite() }
        // Clip against x >= 0, x <= width, y >= 0, y <= height in turn.
        val edges: List<(Pair<Float, Float>) -> Boolean> = listOf(
            { it.first >= 0f }, { it.first <= widthPx },
            { it.second >= 0f }, { it.second <= heightPx }
        )
        val intersect: List<(Pair<Float, Float>, Pair<Float, Float>) -> Pair<Float, Float>> = listOf(
            { a, b -> val t = a.first / (a.first - b.first); 0f to a.second + t * (b.second - a.second) },
            { a, b -> val t = (widthPx - a.first) / (b.first - a.first); widthPx to a.second + t * (b.second - a.second) },
            { a, b -> val t = a.second / (a.second - b.second); a.first + t * (b.first - a.first) to 0f },
            { a, b -> val t = (heightPx - a.second) / (b.second - a.second); a.first + t * (b.first - a.first) to heightPx }
        )
        for (e in edges.indices) {
            if (poly.isEmpty()) break
            val inside = edges[e]
            val out = mutableListOf<Pair<Float, Float>>()
            var prev = poly.last()
            var prevIn = inside(prev)
            for (cur in poly) {
                val curIn = inside(cur)
                if (curIn) {
                    if (!prevIn) out += intersect[e](prev, cur)
                    out += cur
                } else if (prevIn) {
                    out += intersect[e](prev, cur)
                }
                prev = cur; prevIn = curIn
            }
            poly = out
        }
        return poly
    }

    fun focalPixels(
        focalMm: Float, sensorWidthMm: Float, sensorHeightMm: Float,
        streamAspect: Float, screenW: Float, screenH: Float
    ): Float {
        if (focalMm <= 0f || sensorWidthMm <= 0f || sensorHeightMm <= 0f) {
            // Fallback: typical main camera, ~66 deg diagonal in portrait.
            return screenW * 1.15f
        }
        // Portrait sensor dimensions.
        var cropW = sensorHeightMm
        var cropH = sensorWidthMm
        val sensorAspect = cropW / cropH
        if (sensorAspect > streamAspect) cropW = cropH * streamAspect else cropH = cropW / streamAspect
        // Displayed stream size when filling the screen.
        val dispW = maxOf(screenW, screenH * streamAspect)
        return focalMm / cropW * dispW
    }

    // ---- Sun, Moon, planets: low-precision Keplerian elements (JPL approximate
    // positions, public data). Accuracy ~arcminutes, ample for an AR overlay. ----

    data class RaDec(val raHours: Double, val decDeg: Double)

    private data class Elements(
        val a: Double, val e: Double, val iDeg: Double,
        val lDeg: Double, val longPeriDeg: Double, val longNodeDeg: Double,
        val aRate: Double, val eRate: Double, val iRate: Double,
        val lRate: Double, val longPeriRate: Double, val longNodeRate: Double
    )

    private val PLANETS = linkedMapOf(
        "Mercury" to Elements(0.38709927, 0.20563593, 7.00497902, 252.25032350, 77.45779628, 48.33076593,
            0.00000037, 0.00001906, -0.00594749, 149472.67411175, 0.16047689, -0.12534081),
        "Venus" to Elements(0.72333566, 0.00677672, 3.39467605, 181.97909950, 131.60246718, 76.67984255,
            0.00000390, -0.00004107, -0.00078890, 58517.81538729, 0.00268329, -0.27769418),
        "Earth" to Elements(1.00000261, 0.01671123, -0.00001531, 100.46457166, 102.93768193, 0.0,
            0.00000562, -0.00004392, -0.01294668, 35999.37244981, 0.32327364, 0.0),
        "Mars" to Elements(1.52371034, 0.09339410, 1.84969142, -4.55343205, -23.94362959, 49.55953891,
            0.00001847, 0.00007882, -0.00813131, 19140.30268499, 0.44441088, -0.29257343),
        "Jupiter" to Elements(5.20288700, 0.04838624, 1.30439695, 34.39644051, 14.72847983, 100.47390909,
            -0.00011607, -0.00013253, -0.00183714, 3034.74612775, 0.21252668, 0.20469106),
        "Saturn" to Elements(9.53667594, 0.05386179, 2.48599187, 49.95424423, 92.59887831, 113.66242448,
            -0.00125060, -0.00050991, 0.00193609, 1222.49362201, -0.41897216, -0.28867794),
        "Uranus" to Elements(19.18916464, 0.04725744, 0.77263783, 313.23810451, 170.95427630, 74.01692503,
            -0.00196176, -0.00004397, -0.00242939, 428.48202785, 0.40805281, 0.04240589),
        "Neptune" to Elements(30.06992276, 0.00859048, 1.77004347, -55.12002969, 44.96476227, 131.78422574,
            0.00026291, 0.00005105, 0.00035372, 218.45945325, -0.32241464, -0.00508664)
    )

    val planetNames: List<String> get() = PLANETS.keys.filter { it != "Earth" }

    private fun heliocentric(el: Elements, tCenturies: Double): Vec3 {
        val a = el.a + el.aRate * tCenturies
        val e = el.e + el.eRate * tCenturies
        val inc = (el.iDeg + el.iRate * tCenturies) * DEG
        val l = (el.lDeg + el.lRate * tCenturies) * DEG
        val longPeri = (el.longPeriDeg + el.longPeriRate * tCenturies) * DEG
        val node = (el.longNodeDeg + el.longNodeRate * tCenturies) * DEG
        val argPeri = longPeri - node
        var meanAnom = l - longPeri
        meanAnom = (meanAnom + PI) % (2 * PI) - PI
        var eccAnom = meanAnom + e * sin(meanAnom)
        repeat(8) {
            eccAnom -= (eccAnom - e * sin(eccAnom) - meanAnom) / (1 - e * cos(eccAnom))
        }
        val xp = a * (cos(eccAnom) - e)
        val yp = a * sqrt(1 - e * e) * sin(eccAnom)
        val cw = cos(argPeri); val sw = sin(argPeri)
        val co = cos(node); val so = sin(node)
        val ci = cos(inc); val si = sin(inc)
        return Vec3(
            (cw * co - sw * so * ci) * xp + (-sw * co - cw * so * ci) * yp,
            (cw * so + sw * co * ci) * xp + (-sw * so + cw * co * ci) * yp,
            (sw * si) * xp + (cw * si) * yp
        )
    }

    private fun eclipticToRaDec(v: Vec3): RaDec {
        val eps = 23.43928 * DEG
        val x = v.x
        val y = cos(eps) * v.y - sin(eps) * v.z
        val z = sin(eps) * v.y + cos(eps) * v.z
        var ra = atan2(y, x) / DEG / 15.0
        if (ra < 0) ra += 24.0
        val dec = atan2(z, hypot(x, y)) / DEG
        return RaDec(ra, dec)
    }

    private fun centuries(epochMillis: Long) = (julianDate(epochMillis) - 2451545.0) / 36525.0

    fun planetRaDec(name: String, epochMillis: Long): RaDec? {
        val el = PLANETS[name] ?: return null
        val t = centuries(epochMillis)
        val geo = heliocentric(el, t) - heliocentric(PLANETS.getValue("Earth"), t)
        return eclipticToRaDec(geo)
    }

    fun sunRaDec(epochMillis: Long): RaDec {
        val t = centuries(epochMillis)
        val earth = heliocentric(PLANETS.getValue("Earth"), t)
        return eclipticToRaDec(earth * -1.0)
    }

    /** Low-precision Moon position (Meeus truncated series), ~0.3 deg accuracy. */
    fun moonRaDec(epochMillis: Long): RaDec {
        val d = julianDate(epochMillis) - 2451545.0
        val l = (218.316 + 13.176396 * d) % 360.0
        val m = (134.963 + 13.064993 * d) * DEG
        val f = (93.272 + 13.229350 * d) * DEG
        val lon = l + 6.289 * sin(m)
        val lat = 5.128 * sin(f)
        val lonR = lon * DEG; val latR = lat * DEG
        return eclipticToRaDec(Vec3(cos(latR) * cos(lonR), cos(latR) * sin(lonR), sin(latR)))
    }

    /** Approximate visual magnitude, only used for marker size. */
    fun planetMagnitude(name: String): Double = when (name) {
        "Venus" -> -4.0; "Jupiter" -> -2.2; "Mars" -> 0.5; "Mercury" -> 0.5
        "Saturn" -> 0.7; "Uranus" -> 5.7; "Neptune" -> 7.9; else -> 2.0
    }

    // ---- Center-object selection with hysteresis ----

    data class CenterCandidate(val id: String, val distancePx: Float)

    /**
     * Pick the object to name: closest to center within [radiusPx]. Keep the current
     * one unless it left [radiusPx]*1.6 or a rival is much closer (< 55% of its
     * distance), so labels do not flicker between neighbours.
     */
    fun selectCenter(
        candidates: List<CenterCandidate>, currentId: String?, radiusPx: Float
    ): String? {
        val sorted = candidates.filter { it.distancePx <= radiusPx * 1.6f }
            .sortedBy { it.distancePx }
        val best = sorted.firstOrNull { it.distancePx <= radiusPx }
        val current = sorted.firstOrNull { it.id == currentId }
        if (current != null) {
            if (best == null || best.id == current.id) return current.id
            if (best.distancePx < current.distancePx * 0.55f) return best.id
            return current.id
        }
        return best?.id
    }

    /**
     * Effective center-selection radius: near the zenith the projected map
     * swings fast and many constellation centers sweep through the middle in
     * seconds (field video: ACQUARIO -> Markab -> CRATERE -> CORONA AUSTRALE),
     * so shrink the entry radius as camera altitude rises past 60 degrees.
     */
    fun centerRadiusScale(cameraAltitudeDeg: Double): Float {
        val t = ((abs(cameraAltitudeDeg) - 60.0) / 25.0).coerceIn(0.0, 1.0)
        val smooth = t * t * (3.0 - 2.0 * t)
        return (1.0 - 0.20 * smooth).toFloat()
    }

    /**
     * Stateful center-label selector with dwell time. A new name must stay the
     * hysteresis winner continuously for [entryDwellMs] before it replaces the
     * shown one, and a shown name is kept at least [minShowMs] unless it leaves
     * the keep radius entirely. This stops the label (and with it the
     * highlighted constellation artwork) jumping between neighbours while the
     * phone points up and the map sweeps.
     */
    class CenterLabelSelector(
        private val entryDwellMs: Long = 250L,
        private val minShowMs: Long = 900L
    ) {
        var shownId: String? = null
            private set
        private companion object { const val CLEARING = "\u0000clearing" }
        private var shownSinceMs = 0L
        private var pendingId: String? = null
        private var pendingSinceMs = 0L

        fun update(
            candidates: List<CenterCandidate>, radiusPx: Float, nowMs: Long
        ): String? {
            val winner = selectCenter(candidates, shownId, radiusPx)
            val shown = shownId
            if (winner == shown) {
                pendingId = null
                return shown
            }
            // Shown object gone from the keep radius: clear after a short grace
            // so a one-frame projection dropout does not blank the label.
            if (winner == null) {
                if (pendingId != CLEARING) {
                    pendingId = CLEARING; pendingSinceMs = nowMs
                }
                if (nowMs - pendingSinceMs >= 400L) {
                    shownId = null; shownSinceMs = nowMs; pendingId = null
                }
                return shownId
            }
            if (shown != null && nowMs - shownSinceMs < minShowMs) {
                pendingId = null
                return shown
            }
            if (pendingId != winner) {
                pendingId = winner; pendingSinceMs = nowMs
                return shown
            }
            if (nowMs - pendingSinceMs >= entryDwellMs) {
                shownId = winner; shownSinceMs = nowMs; pendingId = null
            }
            return shownId
        }
    }

    /** Distance from a point to a segment, all in pixels. */
    fun distancePointToSegmentPx(
        px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float
    ): Float {
        val dx = bx - ax; val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0f) 0f else
            (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
        val cx = ax + t * dx; val cy = ay + t * dy
        return kotlin.math.hypot(px - cx, py - cy)
    }

    /**
     * Nearest distance from ([px],[py]) to a figure made of polylines: a
     * constellation covering the screen center counts even when its geometric
     * center is far away or off-screen.
     */
    fun nearestFigureDistancePx(
        px: Float, py: Float, polylines: List<List<Pair<Float, Float>?>>
    ): Float {
        var best = Float.MAX_VALUE
        for (poly in polylines) {
            for (i in poly.indices) {
                val a = poly[i] ?: continue
                best = minOf(best, kotlin.math.hypot(px - a.first, py - a.second))
                val b = poly.getOrNull(i + 1) ?: continue
                best = minOf(best, distancePointToSegmentPx(
                    px, py, a.first, a.second, b.first, b.second))
            }
        }
        return best
    }

    /** Index of the candidate nearest a tap within [maxDistancePx], or null. */
    fun nearestTapIndex(
        distancesPx: List<Float>, maxDistancePx: Float
    ): Int? {
        val i = distancesPx.indices.minByOrNull { distancesPx[it] } ?: return null
        return if (distancesPx[i] <= maxDistancePx) i else null
    }

    private val bayerGreek = mapOf(
        "Alp" to "\u03b1", "Bet" to "\u03b2", "Gam" to "\u03b3", "Del" to "\u03b4",
        "Eps" to "\u03b5", "Zet" to "\u03b6", "Eta" to "\u03b7", "The" to "\u03b8",
        "Iot" to "\u03b9", "Kap" to "\u03ba", "Lam" to "\u03bb", "Mu" to "\u03bc",
        "Nu" to "\u03bd", "Xi" to "\u03be", "Omi" to "\u03bf", "Pi" to "\u03c0",
        "Rho" to "\u03c1", "Sig" to "\u03c3", "Tau" to "\u03c4", "Ups" to "\u03c5",
        "Phi" to "\u03c6", "Chi" to "\u03c7", "Psi" to "\u03c8", "Ome" to "\u03c9"
    )

    /**
     * Honest display designation for a catalog star: proper name if it has one,
     * else Bayer (Greek letter + constellation code, e.g. "\u03b1 Lyr"), else
     * Flamsteed number ("58 Ori"), else empty (unnamed: caller shows magnitude).
     * Never invents a name the catalog does not carry.
     */
    fun starDesignation(
        properName: String, bayer: String, flamsteed: String, constellationCode: String
    ): String {
        if (properName.isNotBlank()) return properName.trim()
        if (bayer.isNotBlank()) {
            val parts = bayer.trim().split('-')
            val letter = bayerGreek[parts[0]] ?: parts[0]
            val suffix = parts.getOrNull(1)?.map { c ->
                when (c) {
                    '1' -> '\u00b9'; '2' -> '\u00b2'; '3' -> '\u00b3'
                    else -> c
                }
            }?.joinToString("").orEmpty()
            return "$letter$suffix $constellationCode".trim()
        }
        if (flamsteed.isNotBlank()) return "${flamsteed.trim()} $constellationCode".trim()
        return ""
    }

    // ---- Tap hit testing: precise star first, constellation figure second ----

    enum class TapKind { STAR, BODY, CONSTELLATION }

    data class TapCandidate(val id: String, val kind: TapKind, val distancePx: Float)

    enum class TapActionType { SELECT, OPEN_SEARCH, CLEAR }

    data class TapAction(val type: TapActionType, val id: String? = null)

    /**
     * Resolve a tap. A precise tap on a star/body (within [preciseRadiusPx])
     * wins over any constellation figure under the finger: first tap selects
     * it (name label), tapping the same star again opens its search. A tap
     * elsewhere on a constellation figure (within [figureRadiusPx] of its
     * lines) opens the constellation search. A tap on empty sky clears the
     * selection. Constellation center names are unaffected.
     */
    fun resolveTap(
        candidates: List<TapCandidate>,
        preciseRadiusPx: Float,
        figureRadiusPx: Float,
        selectedId: String?
    ): TapAction {
        val precise = candidates
            .filter { it.kind != TapKind.CONSTELLATION && it.distancePx <= preciseRadiusPx }
            .minByOrNull { it.distancePx }
        if (precise != null) {
            return if (precise.id == selectedId) TapAction(TapActionType.OPEN_SEARCH, precise.id)
            else TapAction(TapActionType.SELECT, precise.id)
        }
        val figure = candidates
            .filter { it.kind == TapKind.CONSTELLATION && it.distancePx <= figureRadiusPx }
            .minByOrNull { it.distancePx }
        if (figure != null) return TapAction(TapActionType.OPEN_SEARCH, figure.id)
        return TapAction(TapActionType.CLEAR)
    }

    /** Star radius in px from magnitude: brighter = larger, clamped. */
    fun starRadiusPx(magnitude: Double, densityScale: Float = 1f): Float {
        val r = (3.4 - 0.55 * magnitude).coerceIn(0.7, 4.2)
        return (r * densityScale).toFloat()
    }

    /** ARGB color from B-V color index (blue -> white -> orange/red). */
    fun starColorArgb(colorIndex: Double): Int {
        val t = ((colorIndex + 0.3) / 2.0).coerceIn(0.0, 1.0) // 0 blue, 1 red
        val r = (170 + 85 * t).toInt().coerceIn(0, 255)
        val g = (200 - 40 * abs(t - 0.35) * 2).toInt().coerceIn(0, 255)
        val b = (255 - 150 * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

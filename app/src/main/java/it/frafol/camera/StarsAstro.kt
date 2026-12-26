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
     * one unless it left [radiusPx]*1.25 or a rival is clearly closer (< 70% of its
     * distance), so labels do not flicker between neighbours.
     */
    fun selectCenter(
        candidates: List<CenterCandidate>, currentId: String?, radiusPx: Float
    ): String? {
        val sorted = candidates.filter { it.distancePx <= radiusPx * 1.25f }
            .sortedBy { it.distancePx }
        val best = sorted.firstOrNull { it.distancePx <= radiusPx }
        val current = sorted.firstOrNull { it.id == currentId }
        if (current != null) {
            if (best == null || best.id == current.id) return current.id
            if (best.distancePx < current.distancePx * 0.7f) return best.id
            return current.id
        }
        return best?.id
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

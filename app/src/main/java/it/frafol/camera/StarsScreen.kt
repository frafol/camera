package it.frafol.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.hypot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** True when the device can run Stars mode: rotation-vector sensor present. */
fun starsSensorsAvailable(context: Context): Boolean {
    val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
    return sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null
}

private data class SkyObject(
    val id: String,
    val displayName: String,
    val searchQuery: String,
    val raHours: Double,
    val decDeg: Double,
    val kind: Kind,
    val magnitude: Double = 2.0,
    val constellationCode: String? = null
) { enum class Kind { CONSTELLATION, PLANET, MOON, SUN, STAR } }

private data class Projected(
    val obj: SkyObject, val point: Offset, val altitudeDeg: Double,
    // Distance used for center selection: for constellations the nearest
    // figure point, not the geometric center. Null = distance of [point].
    val centerDistancePx: Float? = null,
    // Figure polylines for tap distance; empty for point objects.
    val figureLines: List<List<Offset?>> = emptyList()
)

/** Latest projected candidates, read by the tap handler outside composition. */
private class TapCandidates { var list: List<Projected> = emptyList() }

/** Star/body selected by a precise tap; label follows it every frame. */
private class TapSelection { var id: String? = null }

/**
 * Stars overlay: drawn OVER the live camera preview only. No sky background, no
 * horizon fill: stars, cyan constellation lines, a translucent original figure
 * silhouette, white planet/star labels, red cardinal markers and a light horizon
 * line. All camera overlays are suspended by the caller while this mode is active.
 */
@Composable
fun StarsOverlay(
    focalMm: Float,
    sensorWidthMm: Float,
    sensorHeightMm: Float,
    streamAspect: Float,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    // No screen rotation in Stars: pointing the phone up makes the physical
    // orientation ambiguous and any rotation flip remaps the whole sky. Lock
    // portrait for the mode and restore the previous setting on leaving.
    DisposableEffect(Unit) {
        var ctx: Context? = context
        while (ctx is ContextWrapper && ctx !is Activity) ctx = ctx.baseContext
        val activity = ctx as? Activity
        val previous = activity?.requestedOrientation
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose {
            if (activity != null && previous != null) activity.requestedOrientation = previous
        }
    }
    var catalog by remember { mutableStateOf<StarsCatalog.Catalog?>(null) }
    LaunchedEffect(Unit) {
        catalog = withContext(Dispatchers.IO) { StarsCatalog.load(context) }
    }

    // --- Location: coarse permission requested only on entering this mode. ---
    var latitude by remember { mutableStateOf<Double?>(null) }
    var longitude by remember { mutableStateOf<Double?>(null) }
    var showManualLocation by remember { mutableStateOf(false) }
    var locationDenied by remember { mutableStateOf(false) }

    fun applyLocation(loc: Location) {
        latitude = loc.latitude
        longitude = loc.longitude
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            readCoarseLocation(context)?.let(::applyLocation)
                ?: run { showManualLocation = true }
        } else {
            locationDenied = true
            showManualLocation = true
        }
    }
    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            readCoarseLocation(context)?.let(::applyLocation)
                ?: run { showManualLocation = true }
        } else {
            permissionLauncher.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
    }
    // One coarse update while in the mode, then stop.
    DisposableEffect(latitude == null) {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        var listener: LocationListener? = null
        if (lm != null && granted && latitude == null) {
            listener = LocationListener { loc -> applyLocation(loc) }
            try {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30_000L, 500f, listener)
            } catch (_: Exception) { /* provider unavailable: manual entry stays */ }
        }
        onDispose { listener?.let { try { lm?.removeUpdates(it) } catch (_: Exception) {} } }
    }

    // --- Orientation: rotation vector, quaternion low-pass (anti-jitter, low lag). ---
    val rotationMatrix = remember { FloatArray(9) { if (it % 4 == 0) 1f else 0f } }
    var frameTick by remember { mutableLongStateOf(0L) }
    var compassAccuracy by remember { mutableStateOf(SensorManager.SENSOR_STATUS_ACCURACY_HIGH) }
    var calibrationHintUntil by remember { mutableLongStateOf(0L) }
    var aligningReference by remember { mutableStateOf(true) }
    DisposableEffect(Unit) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val magneticSensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        // Magnetometer-free tracking, aligned once to magnetic heading: indoors
        // the magnetic heading steps by tens of degrees (worst pointing up) and
        // flipped the map to far-apart constellations. Game vector cannot step.
        val gameSensor = sm?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        val alignment = StarsAstro.GameAlignment()
        val filter = StarsAstro.OrientationFilter()
        var lastMagneticQ: FloatArray? = null
        var lastGameMs = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val q = FloatArray(4)
                SensorManager.getQuaternionFromVector(q, event.values)
                val nowMs = event.timestamp / 1_000_000L
                val aligned: FloatArray? = when (event.sensor.type) {
                    Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                        val dt = if (lastGameMs == 0L) 16.0
                            else (nowMs - lastGameMs).toDouble()
                        lastGameMs = nowMs
                        alignment.update(q, lastMagneticQ, dt)
                    }
                    else -> {
                        lastMagneticQ = q
                        // Without a game vector, magnetic is all we have; the
                        // outlier gate in the filter still rejects steps.
                        if (gameSensor == null) q else null
                    }
                }
                if (aligned != null) {
                    if (alignment.isLocked && aligningReference) {
                        aligningReference = false
                    }
                    val s = filter.update(aligned, nowMs)
                    StarsAstro.quaternionToMatrix(s).copyInto(rotationMatrix)
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                compassAccuracy = accuracy
                if (accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW) {
                    calibrationHintUntil = System.currentTimeMillis() + 8_000L
                }
            }
        }
        if (sm != null) {
            magneticSensor?.let {
                sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
            gameSensor?.let {
                sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
        onDispose { sm?.unregisterListener(listener) }
    }
    // Redraw at display rate only while this overlay is composed.
    LaunchedEffect(Unit) {
        while (isActive) withFrameMillis { frameTick = it }
    }

    val lat = latitude
    val lon = longitude
    var selectedId by remember { mutableStateOf<String?>(null) }
    val labelSelector = remember { StarsAstro.CenterLabelSelector() }
    var selectedProjected by remember { mutableStateOf<Projected?>(null) }
    val tapCandidates = remember { TapCandidates() }
    val tapSelection = remember { TapSelection() }
    val labelAlpha by animateFloatAsState(
        targetValue = if (selectedProjected != null) 1f else 0f, label = "starsLabelAlpha"
    )

    Box(modifier.fillMaxSize()) {
        val cat = catalog
        if (cat != null && lat != null && lon != null) {
            Canvas(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    detectTapGestures { tap ->
                        // Precise tap on a star selects it and shows its name;
                        // tapping it again opens its search. A tap elsewhere on
                        // a constellation figure opens the constellation. Empty
                        // sky clears the selection. Center names auto-appear
                        // regardless, as before.
                        val list = tapCandidates.list
                        val candidates = list.map { cand ->
                            val distance = if (cand.figureLines.isEmpty()) {
                                hypot(tap.x - cand.point.x, tap.y - cand.point.y)
                            } else {
                                StarsAstro.nearestFigureDistancePx(
                                    tap.x, tap.y,
                                    cand.figureLines.map { poly ->
                                        poly.map { pt -> pt?.let { it.x to it.y } }
                                    }
                                )
                            }
                            StarsAstro.TapCandidate(
                                cand.obj.id,
                                when (cand.obj.kind) {
                                    SkyObject.Kind.CONSTELLATION ->
                                        StarsAstro.TapKind.CONSTELLATION
                                    SkyObject.Kind.STAR -> StarsAstro.TapKind.STAR
                                    else -> StarsAstro.TapKind.BODY
                                },
                                distance
                            )
                        }
                        val action = StarsAstro.resolveTap(
                            candidates, 28.dp.toPx(), 64.dp.toPx(), tapSelection.id
                        )
                        when (action.type) {
                            StarsAstro.TapActionType.SELECT -> tapSelection.id = action.id
                            StarsAstro.TapActionType.CLEAR -> tapSelection.id = null
                            StarsAstro.TapActionType.OPEN_SEARCH -> {
                                val target = list.firstOrNull { it.obj.id == action.id }
                                if (target != null) {
                                    if (target.obj.kind == SkyObject.Kind.CONSTELLATION) {
                                        tapSelection.id = null
                                    }
                                    openSkySearch(context, target.obj.searchQuery)
                                }
                            }
                        }
                    }
                }
            ) {
                @Suppress("UNUSED_EXPRESSION") frameTick // redraw each frame
                val now = System.currentTimeMillis()
                val lst = StarsAstro.lstDeg(now, lon)
                val declination = GeomagneticField(
                    lat.toFloat(), lon.toFloat(), 0f, now
                ).declination.toDouble()
                val fx = StarsAstro.focalPixels(
                    focalMm, sensorWidthMm, sensorHeightMm, streamAspect, size.width, size.height
                )
                fun projectRaDec(ra: Double, dec: Double): Pair<Offset, Double>? {
                    val altAz = StarsAstro.equatorialToAltAz(ra, dec, lat, lst)
                    val enu = StarsAstro.trueToMagneticEnu(StarsAstro.altAzToEnu(altAz), declination)
                    val dev = StarsAstro.worldToDevice(enu, rotationMatrix)
                    val p = StarsAstro.project(dev, size.width, size.height, fx, fx)
                    return if (p.inFront) Offset(p.x, p.y) to altAz.altitudeDeg else null
                }
                fun onScreen(o: Offset, margin: Float = 80f) =
                    o.x in -margin..size.width + margin && o.y in -margin..size.height + margin

                // Horizon line + cardinal points (light overlay only, no fill).
                val horizonPoints = (0..72).map { i ->
                    val az = i * 5.0
                    val enu = StarsAstro.trueToMagneticEnu(
                        StarsAstro.altAzToEnu(StarsAstro.AltAz(0.0, az)), declination
                    )
                    val dev = StarsAstro.worldToDevice(enu, rotationMatrix)
                    val p = StarsAstro.project(dev, size.width, size.height, fx, fx)
                    if (p.inFront) Offset(p.x, p.y) else null
                }
                for (i in 0 until horizonPoints.size - 1) {
                    // Keep breaks where the horizon passes behind the camera:
                    // joining across them streaks a chord over the map.
                    val a = horizonPoints[i] ?: continue
                    val b = horizonPoints[i + 1] ?: continue
                    if (StarsAstro.shouldDrawSegment(a.x, a.y, b.x, b.y, size.width, size.height)) {
                        StarsAstro.clipSegmentToRect(
                            a.x, a.y, b.x, b.y, size.width, size.height
                        )?.let { seg ->
                            drawLine(
                                Color.White.copy(alpha = 0.35f),
                                Offset(seg.ax, seg.ay), Offset(seg.bx, seg.by),
                                strokeWidth = 1.5f
                            )
                        }
                    }
                }
                val cardinals = listOf(
                    "N" to 0.0, "NE" to 45.0, "E" to 90.0, "SE" to 135.0,
                    "S" to 180.0, "SW" to 225.0, "W" to 270.0, "NW" to 315.0
                )
                for ((label, az) in cardinals) {
                    val enu = StarsAstro.trueToMagneticEnu(
                        StarsAstro.altAzToEnu(StarsAstro.AltAz(0.0, az)), declination
                    )
                    val dev = StarsAstro.worldToDevice(enu, rotationMatrix)
                    val p = StarsAstro.project(dev, size.width, size.height, fx, fx)
                    if (p.inFront && onScreen(Offset(p.x, p.y), 0f)) {
                        drawCircle(Color(0xFFE57373), radius = 4f, center = Offset(p.x, p.y - 34f))
                        drawContext.canvas.nativeCanvas.drawText(
                            tr(label), p.x, p.y,
                            android.graphics.Paint().apply {
                                color = android.graphics.Color.rgb(229, 115, 115)
                                textSize = 44f; textAlign = android.graphics.Paint.Align.CENTER
                                isFakeBoldText = true; setShadowLayer(6f, 0f, 0f, android.graphics.Color.BLACK)
                            }
                        )
                    }
                }

                // Constellation artwork (original translucent silhouette from the
                // figure outline) + cyan lines; highlighted at center.
                val center = Offset(size.width / 2f, size.height / 2f)
                val candidates = mutableListOf<Projected>()
                val tapList = mutableListOf<Projected>()
                for (con in cat.constellations) {
                    val projectedLines = con.lines.map { poly ->
                        poly.map { (ra, dec) -> projectRaDec(ra, dec)?.first }
                    }
                    val vertices = projectedLines.flatten().filterNotNull()
                        .filter { onScreen(it, 200f) }
                    if (vertices.isEmpty()) continue
                    val isSelected = selectedId == "con:${con.code}"
                    if (vertices.size >= 3) {
                        // Clip the silhouette to the viewport: a hull from a
                        // partly off-screen figure must not fill the preview.
                        val hull = StarsAstro.clipPolygonToRect(
                            convexHull(vertices).map { it.x to it.y }, size.width, size.height
                        ).map { Offset(it.first, it.second) }
                        if (hull.size >= 3) {
                            val path = Path().apply {
                                moveTo(hull[0].x, hull[0].y)
                                hull.drop(1).forEach { lineTo(it.x, it.y) }
                                close()
                            }
                            drawPath(
                                path,
                                Color(0xFFB0BEC5).copy(alpha = if (isSelected) 0.20f else 0.07f)
                            )
                        }
                    }
                    for (poly in projectedLines) {
                        for (i in 0 until poly.size - 1) {
                            val a = poly[i] ?: continue
                            val b = poly[i + 1] ?: continue
                            if (!StarsAstro.shouldDrawSegment(
                                    a.x, a.y, b.x, b.y, size.width, size.height
                                )
                            ) continue
                            val seg = StarsAstro.clipSegmentToRect(
                                a.x, a.y, b.x, b.y, size.width, size.height
                            ) ?: continue
                            drawLine(
                                Color(0xFF80DEEA).copy(alpha = if (isSelected) 0.95f else 0.45f),
                                Offset(seg.ax, seg.ay), Offset(seg.bx, seg.by),
                                strokeWidth = if (isSelected) 2.6f else 1.6f
                            )
                        }
                    }
                    projectRaDec(con.centerRaHours, con.centerDecDeg)?.let { (pt, alt) ->
                        if (alt > -2.0) {
                            // Figure may cover the center while its geometric
                            // center is off-screen: select by nearest figure
                            // point and label there if needed.
                            val figDist = StarsAstro.nearestFigureDistancePx(
                                center.x, center.y,
                                projectedLines.map { poly ->
                                    poly.map { v -> v?.let { it.x to it.y } }
                                }
                            )
                            val labelPoint = if (onScreen(pt, 0f)) pt else
                                vertices.minByOrNull {
                                    hypot(it.x - center.x, it.y - center.y)
                                } ?: pt
                            val conProjected = Projected(
                                SkyObject(
                                    id = "con:${con.code}",
                                    displayName = tr(con.name),
                                    searchQuery = tr("{0} constellation", tr(con.name)),
                                    raHours = con.centerRaHours, decDeg = con.centerDecDeg,
                                    kind = SkyObject.Kind.CONSTELLATION,
                                    constellationCode = con.code
                                ), labelPoint, alt,
                                centerDistancePx = figDist,
                                figureLines = projectedLines
                            )
                            candidates += conProjected
                            tapList += conProjected
                        }
                    }
                }

                // Stars.
                for (star in cat.stars) {
                    val (pt, alt) = projectRaDec(star.raHours, star.decDeg) ?: continue
                    if (!onScreen(pt, 20f)) continue
                    val dim = if (alt < 0) 0.25f else 1f
                    val color = Color(StarsAstro.starColorArgb(star.colorIndex))
                    val radius = StarsAstro.starRadiusPx(star.magnitude, density.density)
                    if (star.magnitude < 2.0) {
                        drawCircle(color.copy(alpha = 0.18f * dim), radius * 2.6f, pt)
                    }
                    drawCircle(color.copy(alpha = dim), radius, pt)
                    if (alt > -2.0 && onScreen(pt, 0f)) {
                        // Every on-screen star is precisely tappable, named or
                        // not; only bright named ones join center auto-labels.
                        val starProjected = Projected(
                            SkyObject(
                                id = "star:${star.raHours},${star.decDeg}",
                                displayName = star.designation.ifEmpty { tr("Unnamed star") },
                                searchQuery = if (star.designation.isNotEmpty()) {
                                    tr("{0} star", star.designation)
                                } else {
                                    "star RA ${star.raHours}h Dec ${star.decDeg}"
                                },
                                raHours = star.raHours, decDeg = star.decDeg,
                                kind = SkyObject.Kind.STAR, magnitude = star.magnitude,
                                constellationCode = star.constellation
                            ), pt, alt
                        )
                        tapList += starProjected
                        if (star.name.isNotEmpty() && star.magnitude <= 2.5) {
                            candidates += starProjected
                        }
                    }
                }

                // Sun, Moon, planets.
                val bodies = mutableListOf<SkyObject>()
                StarsAstro.sunRaDec(now).let {
                    bodies += SkyObject("sun", tr("Sun"), tr("{0} star", tr("Sun")),
                        it.raHours, it.decDeg, SkyObject.Kind.SUN, -26.0)
                }
                StarsAstro.moonRaDec(now).let {
                    bodies += SkyObject("moon", tr("Moon"), tr("Moon"),
                        it.raHours, it.decDeg, SkyObject.Kind.MOON, -12.0)
                }
                for (name in StarsAstro.planetNames) {
                    val rd = StarsAstro.planetRaDec(name, now) ?: continue
                    bodies += SkyObject(
                        "planet:$name", tr(name), tr("{0} planet", tr(name)),
                        rd.raHours, rd.decDeg, SkyObject.Kind.PLANET,
                        StarsAstro.planetMagnitude(name)
                    )
                }
                for (body in bodies) {
                    val (pt, alt) = projectRaDec(body.raHours, body.decDeg) ?: continue
                    if (!onScreen(pt, 40f)) continue
                    val dim = if (alt < 0) 0.3f else 1f
                    when (body.kind) {
                        SkyObject.Kind.SUN -> {
                            drawCircle(Color(0xFFFFF59D).copy(alpha = 0.35f * dim), 34f, pt)
                            drawCircle(Color(0xFFFFEE58).copy(alpha = dim), 16f, pt)
                        }
                        SkyObject.Kind.MOON -> {
                            drawCircle(Color(0xFFECEFF1).copy(alpha = 0.30f * dim), 26f, pt)
                            drawCircle(Color(0xFFFAFAFA).copy(alpha = dim), 13f, pt)
                        }
                        else -> {
                            drawCircle(Color.White.copy(alpha = 0.20f * dim), 14f, pt)
                            drawCircle(Color.White.copy(alpha = dim), 5.5f, pt)
                        }
                    }
                    if (onScreen(pt, 0f) && alt > -2.0) {
                        val bodyProjected = Projected(body, pt, alt)
                        candidates += bodyProjected
                        tapList += bodyProjected
                    }
                }

                // Center selection with hysteresis + short dwell; one name at
                // a time. Generous radius (25% of width, mildly shrunk near
                // the zenith) so names actually appear while moving.
                val cameraAltDeg = Math.toDegrees(
                    kotlin.math.asin((-rotationMatrix[8]).toDouble().coerceIn(-1.0, 1.0))
                )
                val radius = size.width * 0.25f *
                    StarsAstro.centerRadiusScale(cameraAltDeg)
                val chosenId = labelSelector.update(
                    candidates.map {
                        StarsAstro.CenterCandidate(
                            it.obj.id, it.centerDistancePx
                                ?: hypot(it.point.x - center.x, it.point.y - center.y)
                        )
                    }, radius, now
                )
                if (chosenId != selectedId) {
                    selectedId = chosenId
                }
                selectedProjected = candidates.firstOrNull { it.obj.id == chosenId }
                tapCandidates.list = tapList

                // Name label: constellation = letterspaced cyan uppercase centered on
                // the figure; planet/star/Moon/Sun = white above the object.
                selectedProjected?.let { sel ->
                    if (labelAlpha > 0.01f && sel.obj.id != tapSelection.id) {
                        val isCon = sel.obj.kind == SkyObject.Kind.CONSTELLATION
                        val text = if (isCon) sel.obj.displayName.uppercase(Locale.ROOT)
                            .toCharArray().joinToString(" ") else sel.obj.displayName
                        val paint = android.graphics.Paint().apply {
                            color = if (isCon) android.graphics.Color.rgb(128, 222, 234)
                                else android.graphics.Color.WHITE
                            textSize = if (isCon) 46f else 44f
                            textAlign = android.graphics.Paint.Align.CENTER
                            isFakeBoldText = !isCon
                            alpha = (labelAlpha * 255).toInt()
                            setShadowLayer(8f, 0f, 0f, android.graphics.Color.BLACK)
                        }
                        val y = if (isCon) sel.point.y else sel.point.y - 36f
                        drawContext.canvas.nativeCanvas.drawText(text, sel.point.x, y, paint)
                    }
                }

                // Precisely tapped star/body: ring + name follows it; a second
                // precise tap on it opens the browser search.
                tapList.firstOrNull { it.obj.id == tapSelection.id }?.let { sel ->
                    drawCircle(
                        Color(0xFF80DEEA), radius = 30f, center = sel.point,
                        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 3f)
                    )
                    val magText = if (sel.obj.kind == SkyObject.Kind.STAR) {
                        " \u00b7 mag " + String.format(Locale.US, "%.1f", sel.obj.magnitude)
                    } else ""
                    val paint = android.graphics.Paint().apply {
                        color = android.graphics.Color.WHITE
                        textSize = 46f
                        textAlign = android.graphics.Paint.Align.CENTER
                        isFakeBoldText = true
                        setShadowLayer(8f, 0f, 0f, android.graphics.Color.BLACK)
                    }
                    drawContext.canvas.nativeCanvas.drawText(
                        sel.obj.displayName + magText, sel.point.x, sel.point.y - 48f, paint
                    )
                    paint.apply { textSize = 34f; isFakeBoldText = false; alpha = 200 }
                    drawContext.canvas.nativeCanvas.drawText(
                        tr("Tap again to search"), sel.point.x, sel.point.y + 72f, paint
                    )
                }
            }
        }

        if (aligningReference) {
            Text(
                tr("Point the phone up and hold still to lock the compass"),
                color = Color.White, fontSize = 14.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp, start = 24.dp, end = 24.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            )
        } else if (System.currentTimeMillis() < calibrationHintUntil) {
            Text(
                tr("Compass accuracy is low: move the phone in a figure-8 to calibrate"),
                color = Color.White, fontSize = 14.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 48.dp, start = 24.dp, end = 24.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            )
        }
        if (lat == null && !showManualLocation) {
            Text(
                tr("Waiting for location..."),
                color = Color.White, fontSize = 15.sp,
                modifier = Modifier.align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )
        }
    }

    if (showManualLocation) {
        ManualLocationDialog(
            denied = locationDenied,
            onDismiss = { showManualLocation = false },
            onConfirm = { la, lo ->
                latitude = la; longitude = lo; showManualLocation = false
            }
        )
    }
}

@Composable
private fun ManualLocationDialog(
    denied: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Double, Double) -> Unit
) {
    val context = LocalContext.current
    var city by remember { mutableStateOf("") }
    var latText by remember { mutableStateOf("") }
    var lonText by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Location for Stars mode")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (denied) tr("Location permission was denied. Enter a city or coordinates to align the sky.")
                    else tr("Enter a city or coordinates to align the sky.")
                )
                OutlinedTextField(city, { city = it }, label = { Text(tr("City")) }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(latText, { latText = it }, label = { Text(tr("Latitude")) },
                        singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(lonText, { lonText = it }, label = { Text(tr("Longitude")) },
                        singleLine = true, modifier = Modifier.weight(1f))
                }
                error?.let { Text(it, color = Color(0xFFE57373)) }
                Text(
                    tr("Star data: HYG Database (CC BY-SA 4.0). Constellation lines: d3-celestial (BSD)."),
                    fontSize = 12.sp
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                val la = latText.replace(',', '.').toDoubleOrNull()
                val lo = lonText.replace(',', '.').toDoubleOrNull()
                when {
                    la != null && lo != null && la in -90.0..90.0 && lo in -180.0..180.0 ->
                        onConfirm(la, lo)
                    city.isNotBlank() -> {
                        val found = try {
                            @Suppress("DEPRECATION")
                            Geocoder(context, Locale.getDefault())
                                .getFromLocationName(city, 1)?.firstOrNull()
                        } catch (_: Exception) { null }
                        if (found != null) onConfirm(found.latitude, found.longitude)
                        else error = tr("City not found. Enter coordinates instead.")
                    }
                    else -> error = tr("Enter a city or valid coordinates.")
                }
            }) { Text(tr("Use this location")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Cancel")) } }
    )
}

private fun readCoarseLocation(context: Context): Location? {
    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
    if (ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) != PackageManager.PERMISSION_GRANTED
    ) return null
    return try {
        listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider ->
                try { lm.getLastKnownLocation(provider) } catch (_: Exception) { null }
            }
            .maxByOrNull { it.time }
    } catch (_: Exception) { null }
}

private fun openSkySearch(context: Context, query: String) {
    val encoded = URLEncoder.encode(query, "UTF-8")
    val lang = I18n.current.substringBefore('-')
    val url = "https://www.google.com/search?q=$encoded&hl=$lang"
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: Exception) { /* no browser: nothing to do */ }
}

/** Andrew monotone chain convex hull, for the original figure silhouette. */
private fun convexHull(points: List<Offset>): List<Offset> {
    val pts = points.distinct().sortedWith(compareBy({ it.x }, { it.y }))
    if (pts.size < 3) return pts
    fun cross(o: Offset, a: Offset, b: Offset) =
        (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
    val lower = mutableListOf<Offset>()
    for (p in pts) {
        while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0) {
            lower.removeAt(lower.size - 1)
        }
        lower.add(p)
    }
    val upper = mutableListOf<Offset>()
    for (p in pts.asReversed()) {
        while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0) {
            upper.removeAt(upper.size - 1)
        }
        upper.add(p)
    }
    return lower.dropLast(1) + upper.dropLast(1)
}

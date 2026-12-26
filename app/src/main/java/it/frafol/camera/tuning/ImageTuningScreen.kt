package it.frafol.camera.tuning

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import it.frafol.camera.DeviceCapabilities
import it.frafol.camera.EdgeEnhanceMode
import it.frafol.camera.NoiseReductionSetting
import it.frafol.camera.tr
import kotlin.math.roundToInt

@Composable
private fun TuningSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>,
                         neutral: Float, format: (Float) -> String = { "%+.2f".format(it) },
                         onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(tr(label), fontSize = 13.sp)
                Text(format(value), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
            }
            Slider(value = value, onValueChange = onChange, valueRange = range)
        }
        TextButton(onClick = { onChange(neutral) }) { Text(tr("Reset"), fontSize = 11.sp) }
    }
}

@Composable
private fun ChipRow(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i, label ->
            Surface(
                modifier = Modifier.clip(RoundedCornerShape(50)).clickable { onSelect(i) },
                color = if (i == selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                shape = RoundedCornerShape(50)
            ) { Text(label, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), fontSize = 13.sp) }
        }
    }
}

@Composable
private fun SectionTitle(text: String, onReset: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(tr(text), fontWeight = FontWeight.Bold, fontSize = 15.sp)
        TextButton(onClick = onReset) { Text(tr("Reset section"), fontSize = 11.sp) }
    }
}

/** Synthetic live preview: gradient + colour patches through the same math as the photo baker. */
@Composable
private fun TuningPreview(v: TuningValues) {
    val bmp = remember(v) {
        val w = 160; val h = 90; val px = IntArray(w * h); val lut = TuningMath.toneLut(v)
        val patches = intArrayOf(0xC0392B, 0xE67E22, 0xF1C40F, 0x27AE60, 0x2980B9, 0x8E44AD, 0xECF0F1, 0x7F8C8D)
        for (y in 0 until h) for (x in 0 until w) {
            val base = if (y < h * 2 / 3) {
                val g = (x * 255 / w); (g shl 16) or (g shl 8) or g
            } else patches[(x * patches.size / w).coerceAtMost(patches.size - 1)]
            val c = TuningMath.applyColor(v, (base shr 16) and 0xFF, (base shr 8) and 0xFF, base and 0xFF)
            px[y * w + x] = (0xFF shl 24) or (lut[c[0]] shl 16) or (lut[c[1]] shl 8) or lut[c[2]]
        }
        Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
    Image(bmp.asImageBitmap(), contentDescription = tr("Image tuning preview"),
        modifier = Modifier.fillMaxWidth().height(110.dp).clip(RoundedCornerShape(14.dp)),
        contentScale = ContentScale.FillBounds)
}

@Composable
private fun CurveEditor(v: TuningValues, onChange: (TuningValues) -> Unit) {
    Text(tr("Tone curve"), fontSize = 13.sp)
    Canvas(Modifier.fillMaxWidth().height(150.dp).background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(14.dp))
        .pointerInput(v) {
            detectDragGestures { change, _ ->
                val fx = (change.position.x / size.width).coerceIn(0f, 1f)
                val fy = (1f - change.position.y / size.height).coerceIn(0f, 1f)
                onChange(when {
                    fx < 0.375f -> v.copy(curveShadow = fy)
                    fx < 0.625f -> v.copy(curveMid = fy)
                    else -> v.copy(curveHighlight = fy)
                })
            }
        }) {
        val lut = TuningMath.toneLut(v)
        var prev = Offset(0f, size.height)
        for (i in 0..64) {
            val x = i / 64f; val y = lut[(x * 255).toInt()] / 255f
            val p = Offset(x * size.width, (1f - y) * size.height)
            drawLine(Color(0xFF7FD4FF), prev, p, strokeWidth = 3f); prev = p
        }
        listOf(0.25f to v.curveShadow, 0.5f to v.curveMid, 0.75f to v.curveHighlight).forEach { (x, y) ->
            drawCircle(Color.White, 10f, Offset(x * size.width, (1f - y) * size.height))
        }
    }
    Text(tr("Drag the shadow, midtone and highlight points."), fontSize = 11.sp,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
}

@Composable
fun ImageTuningContent(store: ImageTuningStore, caps: DeviceCapabilities) {
    var lens by remember { mutableStateOf(TuningLens.MAIN) }
    var mode by remember { mutableStateOf(TuningMode.PHOTO) }
    val version = store.version
    val v = remember(lens, mode, version) { store.get(lens, mode) }
    fun update(nv: TuningValues) = store.set(lens, mode, nv)
    val lenses = TuningLens.entries.filter {
        when (it) {
            TuningLens.ULTRAWIDE -> caps.hasUltraWide
            TuningLens.TELE -> caps.hasTelephoto
            TuningLens.FRONT -> caps.hasFrontCamera
            TuningLens.MAIN -> true
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(tr("Values are separate per lens and per mode. Neutral values change nothing and cost nothing."),
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
        ChipRow(lenses.map { it.label }, lenses.indexOf(lens).coerceAtLeast(0)) { lens = lenses[it] }
        ChipRow(TuningMode.entries.map { it.label }, mode.ordinal) { mode = TuningMode.entries[it] }
        TuningPreview(v)
        if (mode == TuningMode.VIDEO) Text(
            tr("In Video, ISP and white-balance controls apply to the recording; colour and effects are preview-only."),
            fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        // Two equal-width buttons plus a full-width one below: three intrinsic-width
        // buttons in one row squeeze the last label (long in several languages) into
        // a narrow column that wraps character by character into a huge empty pill.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { store.copyToAll(lens, mode) },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
            ) {
                Text(tr("Copy to all"), fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
            OutlinedButton(
                onClick = { store.resetSlot(lens, mode) },
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)
            ) {
                Text(tr("Reset this slot"), fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
        }
        OutlinedButton(onClick = { store.resetAll() }, modifier = Modifier.fillMaxWidth()) {
            Text(tr("Reset all tuning"), fontSize = 12.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
        // Named looks
        var lookName by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(lookName, { lookName = it }, label = { Text(tr("Look name")) }, modifier = Modifier.weight(1f), singleLine = true)
            Spacer(Modifier.width(8.dp))
            Button(onClick = { if (lookName.isNotBlank()) { store.saveLook(lookName.trim(), v); lookName = "" } }) {
                Text(tr("Save look"), fontSize = 12.sp)
            }
        }
        store.lookNames().forEach { name ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(name, fontSize = 13.sp)
                Row {
                    TextButton(onClick = { update(store.look(name)) }) { Text(tr("Apply"), fontSize = 12.sp) }
                    TextButton(onClick = { store.deleteLook(name) }) { Text(tr("Delete"), fontSize = 12.sp) }
                }
            }
        }

        SectionTitle("Color and tone") { update(v.copy(saturation = 0f, vibrance = 0f, contrast = 0f, brightness = 0f, gamma = 0f, highlights = 0f, shadows = 0f, blackPoint = 0f, whitePoint = 0f, curveShadow = 0.25f, curveMid = 0.5f, curveHighlight = 0.75f, warmth = 0f, tint = 0f, wbKelvin = 0, wbR = 1f, wbG = 1f, wbB = 1f)) }
        TuningSlider("Saturation", v.saturation, -1f..1f, 0f) { update(v.copy(saturation = it)) }
        TuningSlider("Vibrance", v.vibrance, -1f..1f, 0f) { update(v.copy(vibrance = it)) }
        TuningSlider("Contrast", v.contrast, -1f..1f, 0f) { update(v.copy(contrast = it)) }
        TuningSlider("Brightness", v.brightness, -1f..1f, 0f) { update(v.copy(brightness = it)) }
        TuningSlider("Gamma", v.gamma, -1f..1f, 0f) { update(v.copy(gamma = it)) }
        TuningSlider("Highlights", v.highlights, -1f..1f, 0f) { update(v.copy(highlights = it)) }
        TuningSlider("Shadows", v.shadows, -1f..1f, 0f) { update(v.copy(shadows = it)) }
        TuningSlider("Black point", v.blackPoint, 0f..0.5f, 0f) { update(v.copy(blackPoint = it)) }
        TuningSlider("White point", v.whitePoint, 0f..0.5f, 0f) { update(v.copy(whitePoint = it)) }
        CurveEditor(v) { update(it) }
        TuningSlider("Warmth", v.warmth, -1f..1f, 0f) { update(v.copy(warmth = it)) }
        TuningSlider("Tint", v.tint, -1f..1f, 0f) { update(v.copy(tint = it)) }
        TuningSlider("White balance (Kelvin, 0 = auto)", v.wbKelvin.toFloat(), 0f..10000f, 0f,
            format = { if (it < 2000f) tr("Auto") else "${it.roundToInt()}K" }) {
            update(v.copy(wbKelvin = if (it < 2000f) 0 else it.roundToInt()))
        }
        TuningSlider("Red gain", v.wbR, 0.5f..2f, 1f) { update(v.copy(wbR = it)) }
        TuningSlider("Green gain", v.wbG, 0.5f..2f, 1f) { update(v.copy(wbG = it)) }
        TuningSlider("Blue gain", v.wbB, 0.5f..2f, 1f) { update(v.copy(wbB = it)) }

        SectionTitle("Detail") { update(v.copy(sharpness = 0f, sharpRadius = 1f, lumaNr = 0f, chromaNr = 0f, ispEdge = EdgeEnhanceMode.DEVICE_DEFAULT, ispNoise = NoiseReductionSetting.DEVICE_DEFAULT)) }
        TuningSlider("Sharpness", v.sharpness, -1f..2f, 0f) { update(v.copy(sharpness = it)) }
        TuningSlider("Sharpness radius", v.sharpRadius, 0.5f..3f, 1f) { update(v.copy(sharpRadius = it)) }
        TuningSlider("Luma noise reduction", v.lumaNr, 0f..1f, 0f) { update(v.copy(lumaNr = it)) }
        TuningSlider("Chroma noise reduction", v.chromaNr, 0f..1f, 0f) { update(v.copy(chromaNr = it)) }
        val edgeOptions = EdgeEnhanceMode.entries.filter { caps.supportsEdge(it) }
        if (edgeOptions.size > 1) {
            Text(tr("ISP edge mode"), fontSize = 13.sp)
            ChipRow(edgeOptions.map { it.label }, edgeOptions.indexOf(v.ispEdge).coerceAtLeast(0)) { update(v.copy(ispEdge = edgeOptions[it])) }
        }
        val noiseOptions = NoiseReductionSetting.entries.filter { caps.supportsNoise(it) }
        if (noiseOptions.size > 1) {
            Text(tr("ISP noise mode"), fontSize = 13.sp)
            ChipRow(noiseOptions.map { it.label }, noiseOptions.indexOf(v.ispNoise).coerceAtLeast(0)) { update(v.copy(ispNoise = noiseOptions[it])) }
        }

        SectionTitle("Effects") { update(v.copy(vignette = 0f, grain = 0f, fade = 0f)) }
        TuningSlider("Vignette", v.vignette, 0f..1f, 0f) { update(v.copy(vignette = it)) }
        TuningSlider("Grain", v.grain, 0f..1f, 0f) { update(v.copy(grain = it)) }
        TuningSlider("Fade", v.fade, 0f..1f, 0f) { update(v.copy(fade = it)) }

        SectionTitle("Capture") { update(v.copy(mergedFrames = 1, hdrStrength = 1f, nightExposureEv = 0f, nightFrames = 0, antiBanding = AntiBanding.AUTO, hotPixel = true, aeMetering = MeteringMode.MATRIX, afMetering = MeteringMode.MATRIX)) }
        if (mode == TuningMode.PHOTO || mode == TuningMode.NIGHT) {
            TuningSlider("Merged frames", v.mergedFrames.toFloat(), 1f..15f, 1f,
                format = { it.roundToInt().toString() }) { update(v.copy(mergedFrames = it.roundToInt())) }
            TuningSlider("HDR strength", v.hdrStrength, 0f..2f, 1f) { update(v.copy(hdrStrength = it)) }
        }
        if (mode == TuningMode.NIGHT) {
            TuningSlider("Night exposure (EV)", v.nightExposureEv, -2f..2f, 0f) { update(v.copy(nightExposureEv = it)) }
            TuningSlider("Night frames (0 = auto)", v.nightFrames.toFloat(), 0f..30f, 0f,
                format = { it.roundToInt().toString() }) { update(v.copy(nightFrames = it.roundToInt())) }
        }
        Text(tr("Anti-banding"), fontSize = 13.sp)
        ChipRow(AntiBanding.entries.map { it.label }, v.antiBanding.ordinal) { update(v.copy(antiBanding = AntiBanding.entries[it])) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Hot pixel correction"), fontSize = 13.sp)
            Switch(v.hotPixel, { update(v.copy(hotPixel = it)) })
        }
        Text(tr("AE metering"), fontSize = 13.sp)
        ChipRow(MeteringMode.entries.map { it.label }, v.aeMetering.ordinal) { update(v.copy(aeMetering = MeteringMode.entries[it])) }
        Text(tr("AF metering"), fontSize = 13.sp)
        ChipRow(MeteringMode.entries.map { it.label }, v.afMetering.ordinal) { update(v.copy(afMetering = MeteringMode.entries[it])) }
    }
}

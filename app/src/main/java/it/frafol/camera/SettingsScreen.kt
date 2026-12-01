package it.frafol.camera

import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Exposure
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import java.util.Locale

private enum class SettingsTab(val title: String, val icon: ImageVector) {
    PHOTO("Foto", Icons.Rounded.PhotoCamera),
    VIDEO("Video", Icons.Rounded.Videocam),
    PRO("Pro & Colore", Icons.Rounded.Exposure),
    ADVANCED("Avanzate", Icons.Rounded.Memory),
    OTHER("Altro", Icons.Rounded.Tune)
}

@Composable
fun FullProSettingsScreen(
    settings: CameraSettingsState,
    profile: DeviceProfile,
    caps: DeviceCapabilities,
    selectedRes: VideoRes,
    activeVideoRes: VideoRes,
    selectedFps: TargetFps,
    supportedFpsRanges: Set<Range<Int>>,
    recordingActive: Boolean,
    captureMode: CaptureMode,
    cameraPlan: BackCameraPlan,
    activeCameraId: String?,
    activeSessionFpsRange: Range<Int>?,
    camera2Active: Boolean,
    logicalMode: Boolean,
    usesPhysical60: Boolean,
    selectedLens: LensType,
    onSelectResolution: (VideoRes) -> Unit,
    onSelectFps: (TargetFps) -> Unit,
    onSupportsFps: (Int) -> Boolean,
    onProParametersChanged: () -> Unit,
    onCalibrationChanged: () -> Unit,
    onResetCalibratedFactors: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var activeTab by remember { mutableStateOf(SettingsTab.PHOTO) }
    var confirmResetAll by remember { mutableStateOf(false) }

    // Stati locali reattivi per TransitionTuning
    var tuneStiffness by remember { mutableFloatStateOf(TransitionTuning.zoomStiffness) }
    var tuneDamping by remember { mutableFloatStateOf(TransitionTuning.zoomDamping) }
    var tuneSubFrame by remember { mutableStateOf(TransitionTuning.subFrameZoomInterp) }
    var tunePinchSens by remember { mutableFloatStateOf(TransitionTuning.pinchSensitivity) }
    var tuneSharpen by remember { mutableFloatStateOf(TransitionTuning.glSharpen) }

    var tuneZoomCal by remember { mutableStateOf(TransitionTuning.zoomCalibration) }
    var tuneUltra by remember {
        mutableFloatStateOf(TransitionTuning.ultraFactor.takeIf { it > 0f } ?: LensType.ULTRAWIDE.zoomFactor)
    }
    var tuneTele by remember {
        mutableFloatStateOf(TransitionTuning.teleFactor.takeIf { it > 0f } ?: LensType.TELEPHOTO.zoomFactor)
    }
    var tuneLookAhead by remember { mutableStateOf(TransitionTuning.lookAhead) }
    var tuneColor by remember { mutableFloatStateOf(TransitionTuning.colorMatch) }
    var tuneBlurMax by remember { mutableFloatStateOf(TransitionTuning.blurMax) }
    var tuneBlurIn by remember { mutableFloatStateOf(TransitionTuning.blurInMs) }
    var tuneSettle by remember { mutableIntStateOf(TransitionTuning.settleFrames) }
    var tuneGapZoom by remember { mutableFloatStateOf(TransitionTuning.gapZoomMs) }
    var tuneReveal by remember { mutableFloatStateOf(TransitionTuning.revealMs) }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF111318)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // Header Pro
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(8.dp).size(20.dp)
                        )
                    }
                    Column {
                        Text(
                            "Impostazioni Fotocamera",
                            color = Color.White,
                            fontSize = 19.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "${profile.name} • Sensore ID ${activeCameraId ?: "auto"} • ${activeVideoRes.label} • ${if (camera2Active) "Pipeline 60Hz GL" else "CameraX"}",
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 11.sp
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF23252E))
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = "Chiudi", tint = Color.White)
                }
            }

            // Barra Tab Orizzontale
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SettingsTab.entries.forEach { tab ->
                    val selected = activeTab == tab
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { activeTab = tab },
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color(0xFF1D1F27),
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(
                            1.dp,
                            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                            else Color.White.copy(alpha = 0.10f)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                tab.icon,
                                contentDescription = null,
                                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White.copy(alpha = 0.72f),
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                tab.title,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White.copy(alpha = 0.85f),
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            // Contenuto scorrevole della tab selezionata
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                when (activeTab) {
                    SettingsTab.PHOTO -> {
                        SettingsGroupCard("SCATTO & QUALITA IMMAGINE") {
                            SettingsGroupLabel("Proporzioni Fotogramma")
                            SegmentedOptionsRow(
                                options = PhotoAspectRatio.entries.map { it.label },
                                selectedIndex = settings.photoAspectRatio.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.photoAspectRatio = PhotoAspectRatio.entries[it]
                                    settings.save()
                                    onProParametersChanged()
                                }
                            )

                            ProSliderRow(
                                title = "Qualita compressione JPEG",
                                subtitle = "100% conserva il massimo dettaglio senza artefatti di compressione.",
                                value = settings.jpegQuality.toFloat(),
                                range = 75f..100f,
                                steps = 24,
                                display = "${settings.jpegQuality}%",
                                onChange = { settings.jpegQuality = it.toInt() },
                                onFinished = { settings.save(); onProParametersChanged() }
                            )

                            SettingsGroupLabel("Priorita Elaborazione Scatto")
                            SegmentedOptionsRow(
                                options = PhotoCapturePriority.entries.map { it.label },
                                selectedIndex = settings.photoPriority.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.photoPriority = PhotoCapturePriority.entries[it]
                                    settings.save()
                                    onProParametersChanged()
                                }
                            )

                            SettingsGroupLabel("Autoscatto (Timer)")
                            val timers = listOf(0, 3, 5, 10)
                            SegmentedOptionsRow(
                                options = timers.map { if (it == 0) "Off" else "${it}s" },
                                selectedIndex = timers.indexOf(settings.timerSeconds).coerceAtLeast(0),
                                enabled = true,
                                onSelect = {
                                    settings.timerSeconds = timers[it]
                                    settings.save()
                                }
                            )

                            ProSwitchRow(
                                title = "Specchia selfie fotocamera frontale",
                                subtitle = "Salva gli autoscatti esattamente come appaiono nell'anteprima.",
                                checked = settings.mirrorFrontPhoto,
                                onCheckedChange = { settings.mirrorFrontPhoto = it; settings.save() }
                            )
                        }

                        SettingsGroupCard("OTTIMIZZAZIONE ISP & OTTICA (CAMERA2)") {
                            val edgeOptions = EdgeEnhanceMode.entries.filter { caps.supportsEdge(it) }
                            val noiseOptions = NoiseReductionSetting.entries.filter { caps.supportsNoise(it) }
                            val hasDistortion = CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY in caps.distortionModes
                            val hasShading = CaptureRequest.SHADING_MODE_HIGH_QUALITY in caps.shadingModes

                            if (edgeOptions.size > 1) {
                                SettingsGroupLabel("Nitidezza Bordi (Edge Enhancement) - foto")
                                SegmentedOptionsRow(
                                    options = edgeOptions.map { it.label },
                                    selectedIndex = edgeOptions.indexOf(settings.edgeMode).coerceAtLeast(0),
                                    enabled = !recordingActive,
                                    onSelect = {
                                        settings.edgeMode = edgeOptions[it]
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            if (noiseOptions.size > 1) {
                                SettingsGroupLabel("Riduzione Rumore (Denoise) - foto")
                                SegmentedOptionsRow(
                                    options = noiseOptions.map { it.label },
                                    selectedIndex = noiseOptions.indexOf(settings.noiseReduction).coerceAtLeast(0),
                                    enabled = !recordingActive,
                                    onSelect = {
                                        settings.noiseReduction = noiseOptions[it]
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            if (hasDistortion) {
                                ProSwitchRow(
                                    title = "Correzione distorsione grandangolo",
                                    subtitle = "Raddrizza le linee curve ai bordi (foto).",
                                    checked = settings.distortionCorrection,
                                    onCheckedChange = {
                                        settings.distortionCorrection = it
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            if (hasShading) {
                                ProSwitchRow(
                                    title = "Correzione vignettatura ottica (Shading)",
                                    subtitle = "Uniforma la luminosita tra il centro e gli angoli del sensore (foto).",
                                    checked = settings.shadingCorrection,
                                    onCheckedChange = {
                                        settings.shadingCorrection = it
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            if (edgeOptions.size <= 1 && noiseOptions.size <= 1 && !hasDistortion && !hasShading) {
                                Text(
                                    "Questo telefono non espone regolazioni ISP aggiuntive per le foto.",
                                    color = Color.White.copy(alpha = 0.60f),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        if (caps.isModeAvailable(CaptureMode.PORTRAIT, profile)) SettingsGroupCard("MODALITA RITRATTO (BOKEH)") {
                            val apertures = listOf(1.4f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f)
                            SettingsGroupLabel("Apertura Diaframma Predefinita")
                            SegmentedOptionsRow(
                                options = apertures.map { String.format(Locale.US, "f/%.1f", it) },
                                selectedIndex = apertures.indexOfFirst { kotlin.math.abs(it - settings.portraitAperture) < 0.15f }.coerceAtLeast(1),
                                enabled = true,
                                onSelect = {
                                    settings.portraitAperture = apertures[it]
                                    settings.save()
                                }
                            )

                            ProSliderRow(
                                title = "Intensita sfocatura sfondo (Bokeh)",
                                subtitle = "Regola la cremosita della sfocatura ottica dietro il soggetto.",
                                value = settings.portraitBlurStrength,
                                range = 0f..1f,
                                steps = 19,
                                display = "${(settings.portraitBlurStrength * 100).toInt()}%",
                                onChange = { settings.portraitBlurStrength = it },
                                onFinished = { settings.save() }
                            )

                            SettingsGroupLabel("Illuminazione Ritratto")
                            SegmentedOptionsRow(
                                options = PortraitLightingMode.entries.map { it.label },
                                selectedIndex = settings.portraitLighting.ordinal,
                                enabled = true,
                                onSelect = {
                                    settings.portraitLighting = PortraitLightingMode.entries[it]
                                    settings.save()
                                }
                            )

                        }

                        if (caps.isModeAvailable(CaptureMode.MACRO, profile)) SettingsGroupCard("MODALITA MACRO (RAVVICINATO)") {
                            val macroZooms = listOf(1.0f, 1.5f, 2.0f)
                            SettingsGroupLabel("Ingrandimento Macro Predefinito")
                            SegmentedOptionsRow(
                                options = macroZooms.map { String.format(Locale.US, "%.1fx", it) },
                                selectedIndex = macroZooms.indexOfFirst { kotlin.math.abs(it - settings.macroDefaultZoom) < 0.1f }.coerceAtLeast(1),
                                enabled = true,
                                onSelect = {
                                    settings.macroDefaultZoom = macroZooms[it]
                                    settings.save()
                                }
                            )

                            ProSwitchRow(
                                title = "Focus Peaking in Macro",
                                subtitle = "Evidenzia in tempo reale i bordi esattamente a fuoco.",
                                checked = settings.macroFocusPeaking,
                                onCheckedChange = { settings.macroFocusPeaking = it; settings.save() }
                            )

                            SettingsGroupLabel("Colore Focus Peaking")
                            SegmentedOptionsRow(
                                options = PeakingColor.entries.map { it.label },
                                selectedIndex = settings.macroPeakingColor.ordinal,
                                enabled = settings.macroFocusPeaking,
                                onSelect = {
                                    settings.macroPeakingColor = PeakingColor.entries[it]
                                    settings.save()
                                }
                            )
                        }
                    }

                    SettingsTab.VIDEO -> {
                        SettingsGroupCard("RISOLUZIONE & FRAME RATE") {
                            SettingsGroupLabel("Risoluzione Video")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                VideoRes.entries.filter { it in caps.supportedResolutions }.forEach { res ->
                                    ProChoiceChip(
                                        label = when (res) {
                                            VideoRes.UHD_4K -> "4K UHD"
                                            VideoRes.FHD_1080 -> "1080p FHD"
                                            VideoRes.HD_720 -> "720p HD"
                                        },
                                        selected = selectedRes == res,
                                        enabled = !recordingActive,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onSelectResolution(res) }
                                    )
                                }
                            }

                            SettingsGroupLabel("Frequenza Fotogrammi (FPS)")
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                listOf(TargetFps.FPS_30, TargetFps.FPS_60, TargetFps.AUTO).filter {
                                    (it != TargetFps.FPS_60 || caps.supports60fps) && (it != TargetFps.FPS_30 || caps.supports30fps)
                                }.forEach { fps ->
                                    val enabled = !recordingActive && (
                                        captureMode != CaptureMode.VIDEO || fps == TargetFps.FPS_60 ||
                                            fps.value == null || onSupportsFps(fps.value)
                                        )
                                    ProChoiceChip(
                                        label = fps.label,
                                        selected = selectedFps == fps,
                                        enabled = enabled,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onSelectFps(fps) }
                                    )
                                }
                            }

                            Text(
                                text = "Attiva: ${activeVideoRes.label}. Intervalli sensore: ${supportedFpsRanges.sortedBy { it.lower }.joinToString { "${it.lower}-${it.upper}" }.ifBlank { "auto" }}. ${if (profile.camera2PhysicalEngine60) "A 60 FPS e attiva la pipeline dedicata Camera2 + OpenGL con cambio lente continuo su file unico." else "A 60 FPS viene usato il motore CameraX standard."}",
                                color = Color.White.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }

                        SettingsGroupCard("CODIFICA, BITRATE & STABILIZZAZIONE") {
                            val codecOptions = VideoCodecSetting.entries.filter { it != VideoCodecSetting.HEVC || caps.hevcEncoder }
                            if (profile.camera2PhysicalEngine60 && codecOptions.size > 1) {
                                SettingsGroupLabel("Codec Video (si applica ai video a 60 FPS)")
                                SegmentedOptionsRow(
                                    options = codecOptions.map { it.label },
                                    selectedIndex = codecOptions.indexOf(settings.videoCodec).coerceAtLeast(0),
                                    enabled = !recordingActive,
                                    onSelect = {
                                        settings.videoCodec = codecOptions[it]
                                        settings.save()
                                    }
                                )
                            }

                            SettingsGroupLabel("Bitrate Video (Flusso Dati)")
                            SegmentedOptionsRow(
                                options = VideoBitrateSetting.entries.map { it.label },
                                selectedIndex = settings.videoBitrateMode.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.videoBitrateMode = VideoBitrateSetting.entries[it]
                                    settings.save()
                                }
                            )

                            val stabOptions = StabilizationSetting.entries.filter { caps.supportsStabilization(it) }
                            if (stabOptions.size > 1) {
                                SettingsGroupLabel("Stabilizzazione Immagine (OIS / EIS)")
                                SegmentedOptionsRow(
                                    options = stabOptions.map { it.label },
                                    selectedIndex = stabOptions.indexOf(settings.videoStabilization).coerceAtLeast(0),
                                    enabled = !recordingActive,
                                    onSelect = {
                                        settings.videoStabilization = stabOptions[it]
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            if (caps.aeLockAvailable) {
                                ProSwitchRow(
                                    title = "Blocca esposizione (AE Lock) durante REC",
                                    subtitle = "Evita sbalzi di luminosita durante le riprese.",
                                    checked = settings.lockAeDuringRec,
                                    onCheckedChange = {
                                        settings.lockAeDuringRec = it
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }
                        }

                        SettingsGroupCard("REGISTRAZIONE AUDIO") {
                            ProSwitchRow(
                                title = "Registra audio nei video",
                                subtitle = "Acquisisce la traccia stereo/AAC insieme al video.",
                                checked = settings.audioEnabled,
                                onCheckedChange = { settings.audioEnabled = it; settings.save() }
                            )

                            if (profile.camera2PhysicalEngine60) {
                                val audioSources = AudioSourceSetting.entries.filter {
                                    it != AudioSourceSetting.UNPROCESSED || caps.unprocessedAudio
                                }
                                SettingsGroupLabel("Sorgente Microfono (video a 60 FPS)")
                                SegmentedOptionsRow(
                                    options = audioSources.map { it.label },
                                    selectedIndex = audioSources.indexOf(settings.audioSource).coerceAtLeast(0),
                                    enabled = settings.audioEnabled && !recordingActive,
                                    onSelect = {
                                        settings.audioSource = audioSources[it]
                                        settings.save()
                                    }
                                )

                                val bitrates = listOf(128_000, 192_000, 256_000, 320_000)
                                SettingsGroupLabel("Bitrate Audio AAC (video a 60 FPS)")
                                SegmentedOptionsRow(
                                    options = bitrates.map { "${it / 1000} kbps" },
                                    selectedIndex = bitrates.indexOf(settings.audioBitrate).coerceAtLeast(1),
                                    enabled = settings.audioEnabled && !recordingActive,
                                    onSelect = {
                                        settings.audioBitrate = bitrates[it]
                                        settings.save()
                                    }
                                )

                                val rates = listOf(44_100, 48_000)
                                SettingsGroupLabel("Campionamento Audio (video a 60 FPS)")
                                SegmentedOptionsRow(
                                    options = listOf("44.1 kHz", "48 kHz (Studio)"),
                                    selectedIndex = rates.indexOf(settings.audioSampleRate).coerceAtLeast(1),
                                    enabled = settings.audioEnabled && !recordingActive,
                                    onSelect = {
                                        settings.audioSampleRate = rates[it]
                                        settings.save()
                                    }
                                )
                            }
                        }
                    }

                    SettingsTab.PRO -> {
                        SettingsGroupCard("ESPOSIZIONE & BILANCIAMENTO BIANCO") {
                            if (caps.evMax > caps.evMin) {
                                ProSliderRow(
                                    title = "Compensazione Esposizione (EV)",
                                    subtitle = "Schiarisce o scurisce in tempo reale foto e video. Dal mirino: tocca per mettere a fuoco, poi trascina su/giu.",
                                    value = settings.evCompensation.coerceIn(caps.evMin, caps.evMax),
                                    range = caps.evMin..caps.evMax,
                                    steps = (((caps.evMax - caps.evMin) / 0.1f).roundToInt() - 1).coerceAtLeast(0),
                                    display = String.format(Locale.US, "%+.1f EV", settings.evCompensation),
                                    onChange = {
                                        settings.evCompensation = it
                                        onProParametersChanged()
                                    },
                                    onFinished = { settings.save(); onProParametersChanged() }
                                )

                                ProSwitchRow(
                                    title = "Barra rapida EV sul mirino",
                                    subtitle = "Mostra i tasti rapidi di esposizione sul lato dell'anteprima.",
                                    checked = settings.showEvHud,
                                    onCheckedChange = { settings.showEvHud = it; settings.save() }
                                )
                            } else {
                                Text(
                                    "Questo telefono non espone la compensazione dell'esposizione.",
                                    color = Color.White.copy(alpha = 0.60f),
                                    fontSize = 11.sp
                                )
                            }

                            SettingsGroupLabel("Bilanciamento del Bianco (AWB)")
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                AwbPreset.entries.filter { caps.supportsAwb(it) }.chunked(3).forEach { rowItems ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        rowItems.forEach { preset ->
                                            ProChoiceChip(
                                                label = preset.label,
                                                selected = settings.awbMode == preset,
                                                enabled = true,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    settings.awbMode = preset
                                                    settings.save()
                                                    onProParametersChanged()
                                                }
                                            )
                                        }
                                    }
                                }
                            }

                            val colorProfiles = ColorProfileSetting.entries.filter { caps.supportsColorProfile(it) }
                            if (colorProfiles.size > 1) {
                                SettingsGroupLabel("Profilo Colore")
                                SegmentedOptionsRow(
                                    options = colorProfiles.map { it.label },
                                    selectedIndex = colorProfiles.indexOf(settings.colorProfile).coerceAtLeast(0),
                                    enabled = true,
                                    onSelect = {
                                        settings.colorProfile = colorProfiles[it]
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            ProChoiceChip(
                                label = "Azzera EV e Bilanciamento Bianco",
                                selected = false,
                                enabled = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    settings.evCompensation = 0f
                                    settings.awbMode = AwbPreset.AUTO
                                    settings.colorProfile = ColorProfileSetting.NATURAL
                                    settings.save()
                                    onProParametersChanged()
                                }
                            )
                        }
                    }

                    SettingsTab.ADVANCED -> {
                        SettingsGroupCard("MOTORE ZOOM ULTRA-FLUIDO (120 HZ)") {
                            ProSwitchRow(
                                title = "Interpolazione sub-frame 120 Hz",
                                subtitle = "Compensa la latenza HAL tra un frame e l'altro del sensore eliminando ogni micro-scatto.",
                                checked = tuneSubFrame,
                                onCheckedChange = {
                                    tuneSubFrame = it
                                    TransitionTuning.subFrameZoomInterp = it
                                    TransitionTuning.save(context)
                                }
                            )

                            ProSliderRow(
                                title = "Reattivita animazione zoom (Stiffness)",
                                subtitle = "Valori alti = zoom piu rapido e scattante; valori bassi = movimento cinematografico.",
                                value = tuneStiffness,
                                range = 80f..320f,
                                steps = 23,
                                display = "${tuneStiffness.toInt()}",
                                onChange = { tuneStiffness = it; TransitionTuning.zoomStiffness = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Smorzamento molla zoom (Damping)",
                                subtitle = "1.00 = arresto critico perfetto senza rimbalzo.",
                                value = tuneDamping,
                                range = 0.75f..1.15f,
                                steps = 15,
                                display = String.format(Locale.US, "%.2f", tuneDamping),
                                onChange = { tuneDamping = it; TransitionTuning.zoomDamping = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Sensibilita gesto Pinch-to-Zoom",
                                subtitle = "Regola la velocita dello zoom con due dita.",
                                value = tunePinchSens,
                                range = 0.5f..2.0f,
                                steps = 14,
                                display = String.format(Locale.US, "%.1fx", tunePinchSens),
                                onChange = { tunePinchSens = it; TransitionTuning.pinchSensitivity = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            if (profile.camera2PhysicalEngine60) ProSliderRow(
                                title = "Nitidezza adattiva OpenGL (GL Sharpen)",
                                subtitle = "Recupera micro-dettagli durante lo zoom digitale.",
                                value = tuneSharpen,
                                range = 0f..1f,
                                steps = 19,
                                display = "${(tuneSharpen * 100).toInt()}%",
                                onChange = { tuneSharpen = it; TransitionTuning.glSharpen = it },
                                onFinished = { TransitionTuning.save(context) }
                            )
                        }

                        SettingsGroupCard("CALIBRAZIONE OTTICHE & SENSORI") {
                            ProSwitchRow(
                                title = "Calibrazione zoom 30 FPS",
                                subtitle = "Allinea i tasti 0.5x/1x/3x ai fattori ottici reali dei sensori.",
                                checked = tuneZoomCal,
                                onCheckedChange = {
                                    tuneZoomCal = it
                                    TransitionTuning.zoomCalibration = it
                                    TransitionTuning.save(context)
                                    onCalibrationChanged()
                                }
                            )

                            ProSliderRow(
                                title = "Fattore ottico Ultra-Wide",
                                subtitle = "Valore del tasto grandangolo (predefinito 0.50x).",
                                value = tuneUltra,
                                range = 0.4f..1.0f,
                                steps = 11,
                                display = String.format(Locale.ITALIAN, "%.2fx", tuneUltra),
                                onChange = { tuneUltra = it; TransitionTuning.ultraFactor = it },
                                onFinished = { TransitionTuning.save(context); onCalibrationChanged() }
                            )

                            ProSliderRow(
                                title = "Fattore ottico Telephoto",
                                subtitle = "Valore del tasto teleobiettivo (predefinito 3.00x).",
                                value = tuneTele,
                                range = 2.0f..4.0f,
                                steps = 19,
                                display = String.format(Locale.ITALIAN, "%.2fx", tuneTele),
                                onChange = { tuneTele = it; TransitionTuning.teleFactor = it },
                                onFinished = { TransitionTuning.save(context); onCalibrationChanged() }
                            )

                            ProChoiceChip(
                                label = "Usa fattori rilevati dal sensore",
                                selected = false,
                                enabled = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    onResetCalibratedFactors()
                                    tuneUltra = TransitionTuning.ultraFactor.takeIf { it > 0f }
                                        ?: (cameraPlan.lensZoomFactors[LensType.ULTRAWIDE] ?: 0.5f)
                                    tuneTele = TransitionTuning.teleFactor.takeIf { it > 0f }
                                        ?: (cameraPlan.lensZoomFactors[LensType.TELEPHOTO] ?: 3.0f)
                                }
                            )
                        }

                        if (profile.camera2PhysicalEngine60) SettingsGroupCard("TRANSIZIONE SENSORI 60 FPS (OPENGL)") {
                            ProSwitchRow(
                                title = "Anticipa cambio nel dezoom (Look-Ahead)",
                                subtitle = "Cambia lente prima di avviare la curva di dezoom per un movimento unico.",
                                checked = tuneLookAhead,
                                onCheckedChange = {
                                    tuneLookAhead = it
                                    TransitionTuning.lookAhead = it
                                    TransitionTuning.save(context)
                                }
                            )

                            ProSliderRow(
                                title = "Pareggio luminosita/colore (Color Match)",
                                subtitle = "Uniforma esposizione e bilanciamento del nuovo sensore al precedente.",
                                value = tuneColor,
                                range = 0f..1f,
                                steps = 9,
                                display = String.format(Locale.ITALIAN, "%.1f", tuneColor),
                                onChange = { tuneColor = it; TransitionTuning.colorMatch = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Sfocatura radiale transizione",
                                subtitle = "Zoom blur durante lo switch ottico (0 = disattivata).",
                                value = tuneBlurMax,
                                range = 0f..0.25f,
                                steps = 24,
                                display = String.format(Locale.ITALIAN, "%.2f", tuneBlurMax),
                                onChange = { tuneBlurMax = it; TransitionTuning.blurMax = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Salita sfocatura (ms)",
                                subtitle = "Velocita di attivazione del blur radiale.",
                                value = tuneBlurIn,
                                range = 0f..400f,
                                steps = 39,
                                display = "${tuneBlurIn.toInt()} ms",
                                onChange = { tuneBlurIn = it; TransitionTuning.blurInMs = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Frame assestamento AE/AWB",
                                subtitle = "Numero di frame iniziali scartati al cambio sensore.",
                                value = tuneSettle.toFloat(),
                                range = 1f..15f,
                                steps = 13,
                                display = "$tuneSettle frame",
                                onChange = { tuneSettle = it.toInt(); TransitionTuning.settleFrames = it.toInt() },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Durata zoom fermo-immagine (GAP)",
                                subtitle = "Durata massima dell'interpolazione sintetica in attesa del sensore.",
                                value = tuneGapZoom,
                                range = 100f..1000f,
                                steps = 17,
                                display = "${tuneGapZoom.toInt()} ms",
                                onChange = { tuneGapZoom = it; TransitionTuning.gapZoomMs = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = "Durata dissolvenza (REVEAL)",
                                subtitle = "Durata della fusione progressiva sul nuovo sensore.",
                                value = tuneReveal,
                                range = 100f..900f,
                                steps = 15,
                                display = "${tuneReveal.toInt()} ms",
                                onChange = { tuneReveal = it; TransitionTuning.revealMs = it },
                                onFinished = { TransitionTuning.save(context) }
                            )
                        }

                        SettingsGroupCard("DIAGNOSTICA HARDWARE SENSORI") {
                            Text(
                                text = "Dispositivo: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n" +
                                    "Profilo attivo: ${profile.name} [${profile.id}]${if (profile.isFallback) " - universale" else ""}\n\n" +
                                    cameraPlan.report + "\n\n" +
                                    "ID attivo: ${activeCameraId ?: "n/d"} | Logico: ${cameraPlan.logicalId ?: "nessuno"}\n" +
                                    "Motore: ${when {
                                        camera2Active -> "Camera2 + OpenGL 120Hz (ID ${activeCameraId ?: "?"})"
                                        logicalMode -> "CameraX Logica Multi-Sensore"
                                        usesPhysical60 -> "CameraX Sensore Fisico ${cameraPlan.lensIds[selectedLens] ?: "?"}"
                                        else -> "CameraX Autonoma"
                                    }}\n" +
                                    "FPS sessione: ${activeSessionFpsRange?.let { "${it.lower}-${it.upper}" } ?: "Auto"}",
                                color = Color.White.copy(alpha = 0.68f),
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }

                    SettingsTab.OTHER -> {
                        SettingsGroupCard("MIRINO & STRUMENTI COMPOSIZIONE") {
                            SettingsGroupLabel("Griglia di Composizione")
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                GridStyle.entries.chunked(3).forEach { rowItems ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        rowItems.forEach { style ->
                                            ProChoiceChip(
                                                label = style.label,
                                                selected = settings.gridStyle == style,
                                                enabled = true,
                                                modifier = Modifier.weight(1f),
                                                onClick = { settings.gridStyle = style; settings.save() }
                                            )
                                        }
                                    }
                                }
                            }

                            ProSwitchRow(
                                title = "Livella orizzonte (Giroscopio)",
                                subtitle = "Mostra l'inclinazione in tempo reale al centro del mirino.",
                                checked = settings.horizonLevelEnabled,
                                onCheckedChange = { settings.horizonLevelEnabled = it; settings.save() }
                            )

                            SettingsGroupLabel("Indicatore Zoom Centrale")
                            SegmentedOptionsRow(
                                options = ZoomBadgeMode.entries.map { it.label },
                                selectedIndex = settings.zoomBadgeMode.ordinal,
                                enabled = true,
                                onSelect = { settings.zoomBadgeMode = ZoomBadgeMode.entries[it]; settings.save() }
                            )

                            ProSwitchRow(
                                title = "Luminosita massima schermo",
                                subtitle = "Porta la retroilluminazione al 100% mentre usi la fotocamera.",
                                checked = settings.maxScreenBrightness,
                                onCheckedChange = { settings.maxScreenBrightness = it; settings.save() }
                            )
                        }

                        SettingsGroupCard("COMANDI FISICI, FEEDBACK & FILE") {
                            SettingsGroupLabel("Azione Tasti Volume")
                            SegmentedOptionsRow(
                                options = VolumeKeyAction.entries.map { it.label },
                                selectedIndex = settings.volumeKeyAction.ordinal,
                                enabled = true,
                                onSelect = { settings.volumeKeyAction = VolumeKeyAction.entries[it]; settings.save() }
                            )

                            SettingsGroupLabel("Intensita Feedback Aptico")
                            SegmentedOptionsRow(
                                options = HapticIntensity.entries.map { it.label },
                                selectedIndex = settings.hapticIntensity.ordinal,
                                enabled = true,
                                onSelect = { settings.hapticIntensity = HapticIntensity.entries[it]; settings.save() }
                            )

                            ProSwitchRow(
                                title = "Suono otturatore",
                                subtitle = "Riproduce un clic acustico allo scatto.",
                                checked = settings.shutterSound,
                                onCheckedChange = { settings.shutterSound = it; settings.save() }
                            )

                            SettingsGroupLabel("Prefisso Nomi File")
                            SegmentedOptionsRow(
                                options = FilePrefixSetting.entries.map { it.label },
                                selectedIndex = settings.filePrefix.ordinal,
                                enabled = true,
                                onSelect = { settings.filePrefix = FilePrefixSetting.entries[it]; settings.save() }
                            )
                        }

                        SettingsGroupCard("MANUTENZIONE") {
                            if (!confirmResetAll) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { confirmResetAll = true },
                                    color = Color(0xFF3A1E24),
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, Color(0xFFFF6B6B).copy(alpha = 0.4f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(Icons.Rounded.RestartAlt, null, tint = Color(0xFFFF8A80))
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            "Ripristina tutte le impostazioni predefinite",
                                            color = Color(0xFFFF8A80),
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                    }
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        "Confermi il ripristino di tutti i parametri Foto, Video, Pro e Avanzate?",
                                        color = Color.White,
                                        fontSize = 12.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ProChoiceChip(
                                            label = "Annulla",
                                            selected = false,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = { confirmResetAll = false }
                                        )
                                        ProChoiceChip(
                                            label = "Conferma Reset",
                                            selected = true,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                settings.resetAll()
                                                tuneStiffness = TransitionTuning.zoomStiffness
                                                tuneDamping = TransitionTuning.zoomDamping
                                                tuneSubFrame = TransitionTuning.subFrameZoomInterp
                                                tunePinchSens = TransitionTuning.pinchSensitivity
                                                tuneSharpen = TransitionTuning.glSharpen
                                                tuneZoomCal = TransitionTuning.zoomCalibration
                                                tuneUltra = TransitionTuning.ultraFactor.takeIf { it > 0f } ?: LensType.ULTRAWIDE.zoomFactor
                                                tuneTele = TransitionTuning.teleFactor.takeIf { it > 0f } ?: LensType.TELEPHOTO.zoomFactor
                                                tuneLookAhead = TransitionTuning.lookAhead
                                                tuneColor = TransitionTuning.colorMatch
                                                tuneBlurMax = TransitionTuning.blurMax
                                                tuneBlurIn = TransitionTuning.blurInMs
                                                tuneSettle = TransitionTuning.settleFrames
                                                tuneGapZoom = TransitionTuning.gapZoomMs
                                                tuneReveal = TransitionTuning.revealMs
                                                confirmResetAll = false
                                                onProParametersChanged()
                                                onCalibrationChanged()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun SettingsGroupCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFF1A1C23),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                title,
                color = MaterialTheme.colorScheme.primary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp
            )
            content()
        }
    }
}

@Composable
private fun SettingsGroupLabel(text: String) {
    Text(
        text = text,
        color = Color.White.copy(alpha = 0.86f),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium
    )
}

@Composable
private fun SegmentedOptionsRow(
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        options.forEachIndexed { idx, label ->
            ProChoiceChip(
                label = label,
                selected = idx == selectedIndex,
                enabled = enabled,
                modifier = Modifier.weight(1f),
                onClick = { onSelect(idx) }
            )
        }
    }
}

@Composable
private fun ProChoiceChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled, onClick = onClick),
        color = when {
            !enabled -> Color(0xFF23252E)
            selected -> MaterialTheme.colorScheme.primaryContainer
            else -> Color(0xFF282B36)
        },
        shape = RoundedCornerShape(12.dp),
        border = if (selected) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)) else null
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                color = when {
                    !enabled -> Color.White.copy(alpha = 0.30f)
                    selected -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> Color.White.copy(alpha = 0.88f)
                },
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun ProSliderRow(
    title: String,
    subtitle: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    display: String,
    onChange: (Float) -> Unit,
    onFinished: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(display, color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange,
            onValueChangeFinished = onFinished,
            valueRange = range,
            steps = steps,
            modifier = Modifier.fillMaxWidth().height(30.dp),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = Color.White.copy(alpha = 0.25f)
            )
        )
        Text(subtitle, color = Color.White.copy(alpha = 0.54f), fontSize = 10.sp, lineHeight = 14.sp)
    }
}

@Composable
private fun ProSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(title, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Color.White.copy(alpha = 0.54f), fontSize = 10.sp, lineHeight = 14.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

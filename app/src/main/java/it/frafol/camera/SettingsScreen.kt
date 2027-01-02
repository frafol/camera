package it.frafol.camera

import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Exposure
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Settings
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import java.util.Locale

private enum class SettingsTab(private val titleKey: String, val icon: ImageVector) {
    PHOTO("Photo", Icons.Rounded.PhotoCamera),
    VIDEO("Video", Icons.Rounded.Videocam),
    PRO("Pro & Color", Icons.Rounded.Exposure),
    ADVANCED("Advanced", Icons.Rounded.Memory),
    TUNING("Image tuning", Icons.Rounded.Tune),
    OTHER("Other", Icons.Rounded.Settings);
    val title: String get() = tr(titleKey)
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
    measuredSessionFps: Float = 0f,
    camera2Active: Boolean,
    logicalMode: Boolean,
    usesPhysical60: Boolean,
    selectedLens: LensType,
    onSelectResolution: (VideoRes) -> Unit,
    onSelectFps: (TargetFps) -> Unit,
    onSupportsFps: (Int) -> Boolean,
    ultraWideFailureReason: String? = null,
    onUltraWideRetry: () -> Unit = {},
    // Experimental multi-camera switch: already-localized/plain status
    // text (engine, active sensors/pairs, resolution/FPS, fallback
    // reason) supplied by the caller; null hides the status section.
    // The callbacks are optional: null hides the matching button.
    adaptiveStatus: String? = null,
    adaptiveUnsupportedReason: String? = null,
    onAdaptiveRetry: (() -> Unit)? = null,
    onExportAdaptiveDiagnostics: (() -> String)? = null,
    adaptivePartnerDiagnostic: String? = null,
    adaptivePartnerDiagnosticRunning: Boolean = false,
    onRunAdaptivePartnerDiagnostic: (() -> Unit)? = null,
    onProParametersChanged: () -> Unit,
    onCalibrationChanged: () -> Unit,
    onPerformanceModeChanged: () -> Unit,
    onResetCalibratedFactors: () -> Unit,
    onOpenConfigs: () -> Unit = {},
    onVideoColorProfileChanged: () -> Unit = {},
    tuningStore: it.frafol.camera.tuning.ImageTuningStore? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val exportDiagnosticsLog = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val saved = AppLog.exportTo(context, uri)
            Toast.makeText(
                context,
                tr(if (saved) "Diagnostic log saved." else "Could not save diagnostic log."),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    val exportAdaptiveDiagnostics = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            val saved = try {
                val json = onExportAdaptiveDiagnostics?.invoke()
                json != null &&
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } != null
            } catch (_: Exception) { false }
            Toast.makeText(
                context,
                tr(if (saved) "Diagnostic log saved." else "Could not save diagnostic log."),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    val exportLogLut = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            val saved = try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(LogCurve.cubeText().toByteArray(Charsets.UTF_8))
                } != null
            } catch (_: Exception) { false }
            Toast.makeText(
                context,
                tr(if (saved) "LOG LUT saved." else "Could not save LOG LUT."),
                Toast.LENGTH_SHORT
            ).show()
        }
    }
    LaunchedEffect(settings.neuralDenoise) {
        if (settings.neuralDenoise) NeuralPhotoDenoiser.startDownloadIfNeeded(context)
    }
    val darkTheme = androidx.compose.foundation.isSystemInDarkTheme()
    val hostView = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.DisposableEffect(darkTheme) {
        val window = (context as? android.app.Activity)?.window
        val controller = window?.let { androidx.core.view.WindowInsetsControllerCompat(it, hostView) }
        controller?.isAppearanceLightStatusBars = !darkTheme
        onDispose { controller?.isAppearanceLightStatusBars = false }
    }
    var activeTab by remember { mutableStateOf(if (captureMode.isVideoLike) SettingsTab.VIDEO else SettingsTab.PHOTO) }
    var confirmResetAll by remember { mutableStateOf(false) }
    var trustedCameraLinkCount by remember {
        mutableIntStateOf(PrefsTrustedDeviceStore.trustedDevices(context).size)
    }
    var confirmRevokeCameraLink by remember { mutableStateOf(false) }

    // Reactive local states for TransitionTuning
    var tuneStiffness by remember { mutableFloatStateOf(TransitionTuning.zoomStiffness) }
    var tuneDamping by remember { mutableFloatStateOf(TransitionTuning.zoomDamping) }
    var tuneSubFrame by remember { mutableStateOf(TransitionTuning.subFrameZoomInterp) }
    var tunePinchSens by remember { mutableFloatStateOf(TransitionTuning.pinchSensitivity) }
    var tuneSharpen by remember { mutableFloatStateOf(TransitionTuning.glSharpen) }
    var tunePerformance by remember { mutableStateOf(TransitionTuning.performanceMode) }

    var tuneZoomCal by remember { mutableStateOf(TransitionTuning.zoomCalibration) }
    var tuneUltra by remember {
        mutableFloatStateOf(TransitionTuning.ultraFactor.takeIf { it > 0f } ?: cameraPlan.lensZoomFactors[LensType.ULTRAWIDE] ?: 0.5f)
    }
    var tuneTele by remember {
        mutableFloatStateOf(TransitionTuning.teleFactor.takeIf { it > 0f } ?: cameraPlan.lensZoomFactors[LensType.TELEPHOTO] ?: 3.0f)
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
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "${profile.name} • ${tr("Sensor ID")} ${activeCameraId ?: "auto"} • ${activeVideoRes.label}",
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    maxLines = 1
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = tr("Close"), tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp))
                }
            }

            // Horizontal tab bar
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
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(
                            1.dp,
                            if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f)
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
                                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                tab.title,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            // Scrollable content of the selected tab
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                AnimatedContent(
                    targetState = activeTab,
                    transitionSpec = {
                        val dir = if (targetState.ordinal >= initialState.ordinal) 1 else -1
                        (slideInHorizontally(tween(320, easing = FastOutSlowInEasing)) { dir * it / 5 } + fadeIn(tween(260))) togetherWith
                            (slideOutHorizontally(tween(240)) { -dir * it / 5 } + fadeOut(tween(160)))
                    },
                    label = "settingsTab"
                ) { tabState ->
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (tabState) {
                    SettingsTab.PHOTO -> {
                        SettingsGroupCard(tr("CAPTURE & IMAGE QUALITY")) {
                            SettingsGroupLabel(tr("Frame Aspect Ratio"))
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
                                title = tr("JPEG Compression Quality"),
                                subtitle = tr("100% keeps maximum detail with no compression artifacts."),
                                value = settings.jpegQuality.toFloat(),
                                range = 75f..100f,
                                steps = 24,
                                display = "${settings.jpegQuality}%",
                                onChange = { settings.jpegQuality = it.toInt() },
                                onFinished = { settings.save(); onProParametersChanged() }
                            )

                            ProSwitchRow(
                                title = tr("Ultra HDR photos"),
                                subtitle = tr("Saves HDR JPEGs with a gain map: more vivid colors and highlight detail in Gallery. Needs Android 14+ and a camera that supports it; ignored in high resolution mode."),
                                checked = settings.ultraHdr,
                                onCheckedChange = { settings.ultraHdr = it; settings.save(); onProParametersChanged() }
                            )
                            // Experimental multi-camera switch. This single
                            // switch replaces the old ultra-wide GL crop
                            // experiment (migrated in CameraSettingsState);
                            // it is not gated on a detected ultra-wide lens
                            // because the engine itself decides per phone
                            // whether multiple lenses can stay active and
                            // falls back to the original switching method
                            // when they cannot, reporting why in the status
                            // text below.
                            ProSwitchRow(
                                title = tr("Multi-Camera Switch (experimental)"),
                                subtitle = tr("Keeps an adjacent pair of lenses streaming together for faster switching, only if both sustain the requested frame rate with correct colours. Whether it works depends on the phone's hardware; when it cannot be used, the original switching method is used instead.") +
                                    if (ultraWideFailureReason != null) {
                                        "\n" + tr(
                                            "Ultra-wide alternative failed this session ({0}); native zoom is used. Your setting is kept: turn it off and on to retry.",
                                            ultraWideFailureReason
                                        )
                                    } else {
                                        ""
                                    },
                                checked = settings.experimentalAdaptiveMultiCamera,
                                onCheckedChange = {
                                    settings.updateExperimentalAdaptiveMultiCamera(it)
                                    settings.save()
                                    if (it) {
                                        onAdaptiveRetry?.invoke()
                                        onUltraWideRetry()
                                    }
                                    onProParametersChanged()
                                }
                            )
                            if (settings.experimentalAdaptiveMultiCamera) {
                                ProSwitchRow(
                                    title = tr("High-resolution preview (multi-camera)"),
                                    subtitle = tr("Experimental: tries a 1920x1080 lens-pair stream in Photo and Video with the same frame-rate check. If it cannot sustain it, this pair and mode automatically use 1280x720 instead of the original method; the status below shows the stream actually in use. Retry clears that remembered result."),
                                    checked = settings.highResolutionAdaptivePreview,
                                    onCheckedChange = {
                                        settings.highResolutionAdaptivePreview = it
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                                ProSwitchRow(
                                    title = tr("Force Multi-Camera Switch"),
                                    subtitle = tr("For testing: never fall back to the original method for lag, low frame rate or unsupported hardware. Keeps retrying the destination lens pair; preview may stay frozen or laggy until it works."),
                                    checked = settings.forceAdaptiveMultiCamera,
                                    onCheckedChange = {
                                        settings.forceAdaptiveMultiCamera = it
                                        settings.save()
                                        if (it) onAdaptiveRetry?.invoke()
                                        onProParametersChanged()
                                    }
                                )
                            }
                            if (settings.experimentalAdaptiveMultiCamera &&
                                (adaptiveStatus != null ||
                                    adaptiveUnsupportedReason != null ||
                                    onAdaptiveRetry != null ||
                                    onExportAdaptiveDiagnostics != null ||
                                    onRunAdaptivePartnerDiagnostic != null)
                            ) {
                                SettingsGroupLabel(tr("Multi-Camera Switch status"))
                                if (adaptiveUnsupportedReason != null) {
                                    Text(
                                        if (settings.forceAdaptiveMultiCamera) tr("Force Multi-Camera Switch is on: retrying the destination lens pair instead of using the original method.") else tr("This device is not supported for Multi-Camera Switch. The original switching method is used; tap Retry to try again.") +
                                            "\n" + adaptiveUnsupportedReason,
                                        color = MaterialTheme.colorScheme.error,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp
                                    )
                                }
                                if (adaptiveStatus != null) {
                                    Text(
                                        adaptiveStatus,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp
                                    )
                                }
                                if (onAdaptiveRetry != null ||
                                    onExportAdaptiveDiagnostics != null ||
                                    onRunAdaptivePartnerDiagnostic != null
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (onAdaptiveRetry != null) {
                                            TextButton(onClick = onAdaptiveRetry) {
                                                Text(tr("Retry"))
                                            }
                                        }
                                        if (onExportAdaptiveDiagnostics != null) {
                                            TextButton(onClick = {
                                                exportAdaptiveDiagnostics.launch(
                                                    "adaptive-multi-camera-diagnostics.json"
                                                )
                                            }) {
                                                Text(tr("Export diagnostics"))
                                            }
                                        }
                                    }
                                    if (onRunAdaptivePartnerDiagnostic != null) {
                                        Text(
                                            tr("Diagnostic only: closes the camera, tests ultra-wide/telephoto partner changes five times in each direction with methods A and B, then restores the camera. Results are shown here and written to the diagnostic log."),
                                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                            fontSize = 11.sp,
                                            lineHeight = 15.sp
                                        )
                                        TextButton(
                                            onClick = onRunAdaptivePartnerDiagnostic,
                                            enabled = !adaptivePartnerDiagnosticRunning &&
                                                !recordingActive
                                        ) {
                                            Text(
                                                tr(
                                                    if (adaptivePartnerDiagnosticRunning) {
                                                        "Running partner switch test…"
                                                    } else {
                                                        "Partner switch test"
                                                    }
                                                )
                                            )
                                        }
                                        if (adaptivePartnerDiagnostic != null) {
                                            Text(
                                                adaptivePartnerDiagnostic,
                                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                                                fontSize = 11.sp,
                                                lineHeight = 15.sp
                                            )
                                        }
                                    }
                                }
                            }
                            if (caps.motionPhotoSupported) {
                                ProSwitchRow(
                                    title = tr("Motion Photo"),
                                    subtitle = tr("Saves about 1.5 seconds of video before and after the shot inside the photo. Google Photos plays the movement; the photo stays a normal JPEG everywhere else.") + " " + tr("While on, photo enhancement, noise reduction and multi-frame stacking are paused for these shots."),
                                    checked = settings.motionPhoto,
                                    onCheckedChange = { settings.motionPhoto = it; settings.save(); onProParametersChanged() }
                                )
                            }
                            if (caps.rawJpegSupported) {
                                ProSwitchRow(
                                    title = tr("RAW + JPEG"),
                                    subtitle = tr("In Photo and Pro, also saves a DNG RAW file next to the JPEG, for Lightroom or darktable. Larger files; not used in multi-frame modes.") + " " + tr("While on, photo enhancement, noise reduction and multi-frame stacking are paused for these shots."),
                                    checked = settings.rawJpeg,
                                    onCheckedChange = { settings.rawJpeg = it; settings.save(); onProParametersChanged() }
                                )
                            }
                            ProSwitchRow(
                                title = tr("Photo enhancement"),
                                subtitle = tr("Automatic post-processing after each shot: balanced exposure, recovered shadows and highlights, more local contrast and livelier colors. Replaces Ultra HDR while on; saving takes a little longer."),
                                checked = settings.photoEnhance,
                                onCheckedChange = { settings.photoEnhance = it; settings.save(); onProParametersChanged() }
                            )
                            ProSwitchRow(
                                title = tr("Smart noise reduction"),
                                subtitle = tr("Uses ISO-aware, edge-preserving denoise for noisy photos. On-device AI protects the main subject's texture when available; the standard filter takes over if AI is unavailable. Clean low-ISO photos are left untouched."),
                                checked = settings.smartDenoise,
                                onCheckedChange = { settings.smartDenoise = it; settings.save(); onProParametersChanged() }
                            )
                            ProSwitchRow(
                                title = tr("Neural noise reduction"),
                                subtitle = tr("Optional NAFNet AI denoiser for noisy photos. Downloads its 54 MB model only when enabled and processes on-device; it can take longer. High-resolution shots, or unavailable AI, use the standard edge-preserving filter."),
                                checked = settings.neuralDenoise,
                                onCheckedChange = {
                                    settings.neuralDenoise = it
                                    settings.save()
                                    if (it) NeuralPhotoDenoiser.startDownloadIfNeeded(context)
                                }
                            )
                            if (settings.neuralDenoise) {
                                val progress = NeuralPhotoDenoiser.downloadProgress
                                val status = when {
                                    NeuralPhotoDenoiser.isReady(context) -> tr("Neural denoiser ready on this device.")
                                    progress in 0..99 -> tr("Downloading AI model: {0}%", progress)
                                    progress == 101 -> tr("AI model download failed. Smart noise reduction is still available.")
                                    else -> tr("AI model will download once (about 54 MB). Processing may take longer.")
                                }
                                Text(
                                    status,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 12.sp,
                                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp)
                                )
                                if (progress == 101) {
                                    TextButton(onClick = { NeuralPhotoDenoiser.startDownloadIfNeeded(context) }) {
                                        Text(tr("Retry AI model download"))
                                    }
                                }
                            }
                            if (settings.photoEnhance || settings.smartDenoise || settings.neuralDenoise) {
                                SettingsGroupLabel(tr("Enhancement strength"))
                                SegmentedOptionsRow(
                                    options = EnhanceStrength.entries.map { it.label },
                                    selectedIndex = settings.photoEnhanceStrength.ordinal,
                                    enabled = true,
                                    onSelect = {
                                        settings.photoEnhanceStrength = EnhanceStrength.entries[it]
                                        settings.save()
                                    }
                                )
                            }
                            ProSwitchRow(
                                title = tr("High resolution (full sensor)"),
                                subtitle = tr("Uses the sensor's maximum resolution when the phone allows it. Photos are larger and capture is slower."),
                                checked = settings.highResolution,
                                onCheckedChange = { settings.highResolution = it; settings.save(); onProParametersChanged() }
                            )

                            SettingsGroupLabel(tr("Capture Processing Priority"))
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

                            ProSwitchRow(
                                title = tr("QR code detection"),
                                subtitle = tr("In Photo mode, shows a button when a QR code is in view, with options to open, copy or share it."),
                                checked = settings.qrScan,
                                onCheckedChange = { settings.qrScan = it; settings.save() }
                            )

                            ProSwitchRow(
                                title = tr("Video-style preview"),
                                subtitle = tr("Uses the same camera pipeline as video for the viewfinder in photo modes: richer colors and a sharper image, closer to the stock app."),
                                checked = settings.videoStylePreview,
                                onCheckedChange = { settings.videoStylePreview = it; settings.save(); onProParametersChanged() }
                            )

                            SettingsGroupLabel(tr("Available modes"))
                            val shownModes = CaptureMode.entries.filter { caps.isModeAvailable(it, profile) }
                            val hiddenModes = CaptureMode.entries.filter { !caps.isModeAvailable(it, profile) }
                            Text(
                                text = shownModes.joinToString(" · ") { it.label } +
                                    if (hiddenModes.isEmpty()) "" else "\n" + tr("Hidden") + ": " + hiddenModes.joinToString(", ") {
                                        it.label + " (" + when {
                                            !profile.isModeEnabled(it) -> tr("disabled for this phone")
                                            it == CaptureMode.MACRO -> tr("no macro lens detected")
                                            it == CaptureMode.HDR -> tr("exposure range too small")
                                            it == CaptureMode.HORIZON_LOCK -> tr("no rotation sensor detected")
                                            it == CaptureMode.DUAL_RECORDING -> tr(
                                                caps.dualUnavailableReasonKey
                                                    ?: "This phone does not support front and rear cameras at the same time"
                                            )
                                            else -> tr("not supported")
                                        } + ")"
                                    },
                                color = Color.White.copy(alpha = 0.65f),
                                fontSize = 12.sp
                            )

                            SettingsGroupLabel(tr("Color boost (turns off Ultra HDR)"))
                            SegmentedOptionsRow(
                                options = ColorBoost.entries.map { it.label },
                                selectedIndex = settings.colorBoost.ordinal,
                                enabled = !recordingActive,
                                onSelect = { settings.colorBoost = ColorBoost.entries[it]; settings.save() }
                            )
                            if (profile.lensTuning.values.any { it.multiFrame > 1 }) {
                                ProSwitchRow(
                                    title = tr("Multi-frame detail"),
                                    subtitle = tr("Merges several shots on lenses that come out soft (the ultra-wide on this phone): sharper, but saving takes a little longer."),
                                    checked = settings.multiFrameStills,
                                    onCheckedChange = { settings.multiFrameStills = it; settings.save() }
                                )
                            }

                            SettingsGroupLabel(tr("Burst length"))
                            SegmentedOptionsRow(
                                options = BurstLength.entries.map { it.label },
                                selectedIndex = settings.burstLength.ordinal,
                                enabled = !recordingActive,
                                onSelect = { settings.burstLength = BurstLength.entries[it]; settings.save() }
                            )

                            SettingsGroupLabel(tr("Long exposure style"))
                            SegmentedOptionsRow(
                                options = LongExposureStyle.entries.map { it.label },
                                selectedIndex = settings.longExposureStyle.ordinal,
                                enabled = !recordingActive,
                                onSelect = { settings.longExposureStyle = LongExposureStyle.entries[it]; settings.save() }
                            )

                            SettingsGroupLabel(tr("Long exposure length"))
                            SegmentedOptionsRow(
                                options = LongExposureLength.entries.map { it.label },
                                selectedIndex = settings.longExposureLength.ordinal,
                                enabled = !recordingActive,
                                onSelect = { settings.longExposureLength = LongExposureLength.entries[it]; settings.save() }
                            )

                            ProSwitchRow(
                                title = tr("Color document mode"),
                                subtitle = tr("Document mode keeps the colors of pen ink, stamps and highlights (paper still turns white and shadows are removed). Off: black & white scan."),
                                checked = settings.documentColor,
                                onCheckedChange = { settings.documentColor = it; settings.save() }
                            )

                            SettingsGroupLabel(tr("Self-Timer"))
                            SegmentedOptionsRow(
                                options = PhotoTimer.OPTIONS.map {
                                    if (it == 0) tr("Off") else "${it}s"
                                },
                                selectedIndex = PhotoTimer.OPTIONS
                                    .indexOf(PhotoTimer.normalize(settings.timerSeconds))
                                    .coerceAtLeast(0),
                                enabled = true,
                                onSelect = {
                                    settings.timerSeconds = PhotoTimer.OPTIONS[it]
                                    settings.save()
                                }
                            )
                            Text(
                                text = tr("Applies to Photo and Portrait. Tap the countdown or press the shutter again to cancel."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )

                            ProSwitchRow(
                                title = tr("Mirror front camera selfies"),
                                subtitle = tr("Saves selfies exactly as they appear in the preview."),
                                checked = settings.mirrorFrontPhoto,
                                onCheckedChange = { settings.mirrorFrontPhoto = it; settings.save() }
                            )
                        }

                        SettingsGroupCard(tr("ISP & OPTICS TUNING (CAMERA2)")) {
                            val edgeOptions = EdgeEnhanceMode.entries.filter { caps.supportsEdge(it) }
                            val noiseOptions = NoiseReductionSetting.entries.filter { caps.supportsNoise(it) }
                            val hasDistortion = CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY in caps.distortionModes
                            val hasShading = CaptureRequest.SHADING_MODE_HIGH_QUALITY in caps.shadingModes

                            if (edgeOptions.size > 1) {
                                SettingsGroupLabel(tr("Edge Enhancement - photos"))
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
                                SettingsGroupLabel(tr("Noise Reduction (Denoise) - photos"))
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
                                    title = tr("Wide-angle distortion correction"),
                                    subtitle = tr("Straightens curved lines at the edges (photos)."),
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
                                    title = tr("Lens shading (vignetting) correction"),
                                    subtitle = tr("Evens out brightness between the center and corners of the sensor (photos)."),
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
                                    tr("This phone does not expose additional ISP adjustments for photos."),
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                    fontSize = 11.sp
                                )
                            }
                        }

                        if (caps.isModeAvailable(CaptureMode.PORTRAIT, profile)) SettingsGroupCard(tr("PORTRAIT MODE (BOKEH)")) {
                            val apertures = listOf(1.4f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f)
                            SettingsGroupLabel(tr("Default Aperture"))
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
                                title = tr("Background Blur Strength (Bokeh)"),
                                subtitle = tr("Adjusts the creaminess of the optical blur behind the subject."),
                                value = settings.portraitBlurStrength,
                                range = 0f..1f,
                                steps = 19,
                                display = "${(settings.portraitBlurStrength * 100).toInt()}%",
                                onChange = { settings.portraitBlurStrength = it },
                                onFinished = { settings.save() }
                            )

                            SettingsGroupLabel(tr("Portrait Lighting"))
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

                        if (caps.isModeAvailable(CaptureMode.MACRO, profile)) SettingsGroupCard(tr("MACRO MODE (CLOSE-UP)")) {
                            val macroZooms = listOf(1.0f, 1.5f, 2.0f)
                            SettingsGroupLabel(tr("Default Macro Magnification"))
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
                                subtitle = tr("Highlights in-focus edges in real time."),
                                checked = settings.macroFocusPeaking,
                                onCheckedChange = { settings.macroFocusPeaking = it; settings.save() }
                            )

                            SettingsGroupLabel(tr("Focus Peaking Color"))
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
                        SettingsGroupCard(tr("RESOLUTION & FRAME RATE")) {
                            SettingsGroupLabel(tr("Video Frame Aspect Ratio"))
                            SegmentedOptionsRow(
                                options = VideoAspectRatio.entries.map { it.label },
                                selectedIndex = settings.videoAspectRatio.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.videoAspectRatio = VideoAspectRatio.entries[it]
                                    settings.save()
                                    onProParametersChanged()
                                }
                            )

                            SettingsGroupLabel(tr("Video Resolution"))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                VideoRes.entries.filter { it in caps.supportedResolutions }.forEach { res ->
                                    val logResOk = settings.videoColorProfile != VideoColorProfile.LOG10 ||
                                        LogVideoSupport.encoderSizeForResolution(res, settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3).let { (encW, encH) -> LogVideoSupport.supportsHevcMain10(encW, encH, if (selectedFps == TargetFps.FPS_60) 60 else 30) }
                                    ProChoiceChip(
                                        label = when (res) {
                                            VideoRes.UHD_4K -> "4K UHD"
                                            VideoRes.FHD_1080 -> "1080p FHD"
                                            VideoRes.HD_720 -> "720p HD"
                                        },
                                        selected = selectedRes == res,
                                        enabled = !recordingActive && logResOk,
                                        modifier = Modifier.weight(1f),
                                        onClick = { onSelectResolution(res) }
                                    )
                                }
                            }

                            SettingsGroupLabel(tr("Frame Rate (FPS)"))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                // Always show both rates. 60 FPS is a
                                // resolution-specific capability: enabled
                                // exactly where the capability matrix (or
                                // the live engine) proves it, disabled
                                // with the chip visible elsewhere instead
                                // of vanishing at every resolution.
                                listOf(TargetFps.FPS_30, TargetFps.FPS_60).forEach { fps ->
                                    // 30 and 60 are always selectable: the supported ranges shown are those of the CURRENT session
                                    // (at 60 FPS they only contain 60), so checking them here used to lock the 30 FPS chip.
                                    val logFpsOk = fps != TargetFps.FPS_60 ||
                                        settings.videoColorProfile != VideoColorProfile.LOG10 ||
                                        LogVideoSupport.encoderSizeForResolution(selectedRes, settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3).let { (encW, encH) -> LogVideoSupport.supportsHevcMain10(encW, encH, 60) }
                                    val fpsOk = fps != TargetFps.FPS_60 ||
                                        onSupportsFps(60)
                                    val enabled = !recordingActive && logFpsOk && fpsOk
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
                                text = tr("Active: {0}. Sensor ranges: {1}. {2}", activeVideoRes.label, supportedFpsRanges.sortedBy { it.lower }.joinToString { "${it.lower}-${it.upper}" }.ifBlank { "auto" }, if (profile.useCamera2Engine60(cameraPlan)) tr("At 60 FPS the dedicated Camera2 + OpenGL pipeline is used, with continuous lens switching in a single file.") else tr("At 60 FPS the standard CameraX engine is used.")),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }

                        SettingsGroupCard(tr("ENCODING, BITRATE & STABILIZATION")) {
                            val codecOptions = VideoCodecSetting.entries.filter { it != VideoCodecSetting.HEVC || caps.hevcEncoder }
                            if ((profile.useCamera2Engine60(cameraPlan) ||
                                    settings.videoColorProfile == VideoColorProfile.FLAT8) &&
                                codecOptions.size > 1
                            ) {
                                SettingsGroupLabel(tr("Video Codec (applies to 60 FPS video)"))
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

                            SettingsGroupLabel(tr("Video Bitrate (Data Rate)"))
                            SegmentedOptionsRow(
                                options = VideoBitrateSetting.entries.map { it.label },
                                selectedIndex = settings.videoBitrateMode.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.videoBitrateMode = VideoBitrateSetting.entries[it]
                                    settings.save()
                                }
                            )

                            val stabOptions = StabilizationSetting.entries.filter {
                                caps.supportsStabilization(it) &&
                                    (settings.videoColorProfile != VideoColorProfile.LOG10 ||
                                        it != StabilizationSetting.ELECTRONIC)
                            }
                            if (stabOptions.size > 1) {
                                SettingsGroupLabel(tr("Image Stabilization (OIS / EIS)"))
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

                            ProSwitchRow(
                                title = tr("Video noise reduction"),
                                subtitle = tr("Cleans up grain, especially in low light. On the 60 FPS multi-sensor engine it uses an edge-aware spatial and temporal filter that adapts to ISO and motion; otherwise it asks the camera for its best hardware noise reduction."),
                                checked = settings.videoDenoise,
                                onCheckedChange = {
                                    settings.videoDenoise = it
                                    settings.save()
                                    onProParametersChanged()
                                }
                            )
                            if (settings.videoDenoise) {
                                SettingsGroupLabel(tr("Noise reduction strength"))
                                SegmentedOptionsRow(
                                    options = EnhanceStrength.entries.map { it.label },
                                    selectedIndex = settings.videoDenoiseStrength.ordinal,
                                    enabled = true,
                                    onSelect = {
                                        settings.videoDenoiseStrength = EnhanceStrength.entries[it]
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }

                            if (caps.aeLockAvailable) {
                                ProSwitchRow(
                                    title = tr("Lock exposure (AE Lock) while recording"),
                                    subtitle = tr("Avoids brightness jumps while filming."),
                                    checked = settings.lockAeDuringRec,
                                    onCheckedChange = {
                                        settings.lockAeDuringRec = it
                                        settings.save()
                                        onProParametersChanged()
                                    }
                                )
                            }
                        }

                        val colorProfiles = caps.availableVideoColorProfiles()
                        if (colorProfiles.size > 1) {
                            SettingsGroupCard(tr("COLOR PROFILE")) {
                                SettingsGroupLabel(tr("Video color profile"))
                                SegmentedOptionsRow(
                                    options = colorProfiles.map { it.label },
                                    selectedIndex = colorProfiles.indexOf(settings.videoColorProfile)
                                        .coerceAtLeast(0),
                                    enabled = !recordingActive,
                                    onSelect = {
                                        settings.videoColorProfile = colorProfiles[it]
                                        settings.save()
                                        onVideoColorProfileChanged()
                                    }
                                )
                                Text(
                                    text = tr(
                                        when (settings.videoColorProfile) {
                                            VideoColorProfile.LOG10 ->
                                                "10-bit LOG from the camera HLG10 stream, recorded as HEVC Main10 for grading. Use the paired LUT in your editor; the file is not HLG."
                                            VideoColorProfile.FLAT8 ->
                                                "Flat 8-bit profile with lifted shadows and compressed highlights for grading. This is not LOG."
                                            VideoColorProfile.OFF ->
                                                "Standard video colour. LOG 10-bit and Flat appear only when this phone really supports them."
                                        }
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                                if (settings.videoColorProfile == VideoColorProfile.LOG10) {
                                    ProSwitchRow(
                                        title = tr("Preview LUT"),
                                        subtitle = tr("Shows the Rec.709 LUT in the preview only. The recorded LOG file never has the LUT applied."),
                                        checked = settings.logPreviewLut,
                                        onCheckedChange = {
                                            settings.logPreviewLut = it
                                            settings.save()
                                            onProParametersChanged()
                                        }
                                    )
                                    Text(
                                        text = tr("Electronic stabilization is disabled with LOG 10-bit; optical stabilization remains available."),
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp
                                    )
                                }
                                if (settings.videoColorProfile != VideoColorProfile.OFF) {
                                    ProSwitchRow(
                                        title = tr("Lock exposure, ISO and white balance"),
                                        subtitle = tr("Freezes exposure, ISO and white balance while recording so the grade does not shift mid-shot."),
                                        checked = settings.logLockExposureIsoWb,
                                        onCheckedChange = {
                                            settings.logLockExposureIsoWb = it
                                            settings.save()
                                            onProParametersChanged()
                                        }
                                    )
                                }
                                if (VideoColorProfile.LOG10 in colorProfiles) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        ProChoiceChip(
                                            label = tr("Export LOG LUT (.cube)"),
                                            selected = false,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = { exportLogLut.launch(LogCurve.LUT_FILE_NAME) }
                                        )
                                        ProChoiceChip(
                                            label = tr("Share LOG LUT"),
                                            selected = false,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                try {
                                                    val dir = File(context.cacheDir, "lut").apply { mkdirs() }
                                                    val file = File(dir, LogCurve.LUT_FILE_NAME)
                                                    file.writeText(LogCurve.cubeText(), Charsets.UTF_8)
                                                    val uri = FileProvider.getUriForFile(
                                                        context,
                                                        "${context.packageName}.fileprovider",
                                                        file
                                                    )
                                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                                        type = "text/plain"
                                                        putExtra(Intent.EXTRA_STREAM, uri)
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    context.startActivity(
                                                        Intent.createChooser(intent, tr("Share LOG LUT"))
                                                    )
                                                } catch (_: Exception) {
                                                    Toast.makeText(
                                                        context,
                                                        tr("Could not save LOG LUT."),
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        SettingsGroupCard(tr("PHOTOSPHERE 360")) {
                            SettingsGroupLabel(tr("Photosphere quality"))
                            SegmentedOptionsRow(
                                options = PhotosphereQuality.entries.map { it.label },
                                selectedIndex = settings.photosphereQuality.ordinal,
                                enabled = true,
                                onSelect = {
                                    settings.photosphereQuality = PhotosphereQuality.entries[it]
                                    settings.save()
                                }
                            )
                            SettingsGroupLabel(tr("Photosphere coverage"))
                            SegmentedOptionsRow(
                                options = PhotosphereCoverageSetting.entries.map { it.label },
                                selectedIndex = settings.photosphereCoverage.ordinal,
                                enabled = true,
                                onSelect = {
                                    settings.photosphereCoverage = PhotosphereCoverageSetting.entries[it]
                                    settings.save()
                                }
                            )
                            Text(
                                text = tr("Guided multi-shot 360 photo: turn around the lens following the dots, exposure and white balance lock after the first frame, then the sphere is stitched on the phone and saved as an equirectangular photo for Google Photos. Full sphere takes more shots and covers the top and bottom; Quick is faster with smaller coverage at the poles."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }

                        SettingsGroupCard(tr("SLOW MOTION")) {
                            SettingsGroupLabel(tr("Slow motion rate"))
                            SegmentedOptionsRow(
                                options = SlowMotionRate.entries.map { it.label },
                                selectedIndex = settings.slowMotionRate.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.slowMotionRate = SlowMotionRate.entries[it]
                                    settings.save()
                                }
                            )
                            Text(
                                text = tr(
                                    if (caps.nativeSlowMotion(settings.slowMotionRate)) {
                                        "Native {0} fps on this phone, played back at 30 fps without audio. Clips are limited to 10 seconds."
                                    } else {
                                        "Interpolated {0} fps on this phone: the original is saved first, then frames are interpolated in the background. Played back at 30 fps without audio, clips limited to 10 seconds."
                                    },
                                    settings.slowMotionRate.fps
                                ),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }

                        SettingsGroupCard(tr("CINEMATIC")) {
                            SettingsGroupLabel(tr("Default Aperture"))
                            Slider(
                                value = settings.cinematicBlurIntensity,
                                onValueChange = {
                                    settings.cinematicBlurIntensity = it
                                    settings.cinematicAperture =
                                        CinematicRedesign.intensityToAperture(it)
                                },
                                onValueChangeFinished = { settings.save() },
                                valueRange = 0f..1f,
                                modifier = Modifier.fillMaxWidth().height(30.dp),
                                colors = SliderDefaults.colors(
                                    thumbColor = MaterialTheme.colorScheme.primary,
                                    activeTrackColor = MaterialTheme.colorScheme.primary,
                                    inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
                                )
                            )
                            Text(
                                text = tr("Tap a subject to keep it sharp. Blur renders after recording; the sharp original is always saved.") +
                                    String.format(java.util.Locale.US, " f/%.1f", settings.cinematicAperture),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                            ProSwitchRow(
                                title = tr("Preview effect"),
                                subtitle = tr("Blur the preview with the latest subject mask. Off: preview stays sharp and the effect is applied after recording."),
                                checked = settings.cinematicPreviewEffect,
                                onCheckedChange = {
                                    settings.cinematicPreviewEffect = it
                                    settings.save()
                                }
                            )
                            ProSwitchRow(
                                title = tr("Cinematic debug overlay"),
                                subtitle = tr("Shows the mask and chosen subject in the preview and writes detailed Cinematic logs. Depth and CoC are computed only in the render after recording. For diagnosing blur problems."),
                                checked = settings.cinematicDebugEnabled,
                                onCheckedChange = {
                                    settings.cinematicDebugEnabled = it
                                    if (!it) settings.cinematicDebugView = 0
                                    settings.save()
                                }
                            )
                            if (settings.cinematicDebugEnabled) {
                                SettingsGroupLabel(tr("Cinematic debug view"))
                                SegmentedOptionsRow(
                                    options = listOf(
                                        "Off", "Mask", "Overlay",
                                        "Depth", "CoC", "Subject"
                                    ),
                                    selectedIndex = settings.cinematicDebugView,
                                    enabled = true,
                                    columns = 3,
                                    onSelect = {
                                        settings.cinematicDebugView = it
                                        settings.save()
                                    }
                                )
                                Text(
                                    text = tr(
                                        "Off: normal preview. Mask: subject white, background black. Overlay: green subject and red background over the image. Depth and CoC are render-only and stay empty in the preview. Subject: chosen subject green, everything else red, yellow crosshair at its centre."
                                    ),
                                    color = MaterialTheme.colorScheme
                                        .onSurface.copy(alpha = 0.60f),
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                            }
                        }

                        SettingsGroupCard(tr("TIMELAPSE")) {
                            SettingsGroupLabel(tr("Timelapse style"))
                            SegmentedOptionsRow(
                                options = TimelapseStyle.entries.map { it.label },
                                selectedIndex = settings.timelapseStyle.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.timelapseStyle = TimelapseStyle.entries[it]
                                    settings.save()
                                }
                            )
                            SettingsGroupLabel(tr("Hyperlapse speed"))
                            SegmentedOptionsRow(
                                options = HyperlapseSpeed.entries.map { it.label },
                                selectedIndex = settings.hyperlapseSpeed.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.hyperlapseSpeed = HyperlapseSpeed.entries[it]
                                    settings.save()
                                }
                            )
                            Text(
                                text = tr("Hyperlapse samples 15 fps at 2x or 10 fps at 3x and stabilizes the moving shot from the gyroscope inside a 12% crop. If the phone timestamps cannot be aligned, only the phone OIS/EIS stabilization is used and the app says so."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                            SettingsGroupLabel(tr("Timelapse interval"))
                            SegmentedOptionsRow(
                                options = TimelapseInterval.entries.map { it.label },
                                selectedIndex = settings.timelapseInterval.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.timelapseInterval = TimelapseInterval.entries[it]
                                    settings.save()
                                }
                            )
                            SettingsGroupLabel(tr("Timelapse maximum duration"))
                            SegmentedOptionsRow(
                                options = TimelapseMaxDuration.entries.map { it.label },
                                selectedIndex = settings.timelapseMaxDuration.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.timelapseMaxDuration = TimelapseMaxDuration.entries[it]
                                    settings.save()
                                }
                            )
                            SettingsGroupLabel(tr("Timelapse codec"))
                            SegmentedOptionsRow(
                                options = TimelapseCodec.entries.map { it.label },
                                selectedIndex = settings.timelapseCodec.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.timelapseCodec = TimelapseCodec.entries[it]
                                    settings.save()
                                }
                            )
                            ProSwitchRow(
                                title = tr("Timelapse adaptive exposure"),
                                subtitle = tr("For sunsets: exposure keeps adapting gradually instead of locking, while white balance and focus stay fixed."),
                                checked = settings.timelapseAdaptiveExposure,
                                onCheckedChange = {
                                    settings.timelapseAdaptiveExposure = it
                                    settings.save()
                                }
                            )
                            Text(
                                text = tr("Timelapse records a 30 fps MP4 without audio, sampling one frame at the chosen interval. Exposure, white balance and focus lock after convergence to avoid flicker. A foreground service keeps long sessions running with the screen dimmed."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }

                        SettingsGroupCard(tr("HORIZON LOCK")) {
                            SettingsGroupLabel(tr("Horizon Lock maximum angle"))
                            SegmentedOptionsRow(
                                options = HorizonMaxRoll.entries.map { it.label },
                                selectedIndex = settings.horizonMaxRoll.ordinal,
                                enabled = !recordingActive,
                                onSelect = {
                                    settings.horizonMaxRoll = HorizonMaxRoll.entries[it]
                                    settings.save()
                                }
                            )
                            Text(
                                text = tr("Horizon Lock keeps the horizon level through a full 360° turn by counter-rotating the frame inside a fixed inscribed crop (about 2.0x in 9:16), so field of view and effective resolution are lower; smaller angles crop less but stop correcting beyond them. Rear camera only."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )

                        }

                        SettingsGroupCard(tr("DUAL RECORDING")) {
                            SettingsGroupLabel(tr("Dual recording PiP corner"))
                            SegmentedOptionsRow(
                                options = DualPipCorner.entries.map { it.label },
                                columns = 2,
                                selectedIndex = settings.dualPipCorner.ordinal,
                                enabled = true,
                                onSelect = {
                                    settings.dualPipCorner = DualPipCorner.entries[it]
                                    settings.save()
                                }
                            )
                            SettingsGroupLabel(tr("Dual recording PiP size"))
                            SegmentedOptionsRow(
                                options = DualPipSize.entries.map { it.label },
                                selectedIndex = settings.dualPipSize.ordinal,
                                enabled = true,
                                onSelect = {
                                    settings.dualPipSize = DualPipSize.entries[it]
                                    settings.save()
                                }
                            )
                            ProSwitchRow(
                                title = tr("Dual recording front camera fullscreen"),
                                subtitle = tr("Front camera fullscreen with the rear camera in the small window. The swap button in Dual mode flips them, also while recording. Dual recording is limited to 1080p30."),
                                checked = settings.dualMainFront,
                                onCheckedChange = {
                                    settings.dualMainFront = it
                                    settings.save()
                                }
                            )
                            if (!caps.dualRecordingSupported) {
                                Text(
                                    text = tr(
                                        caps.dualUnavailableReasonKey
                                            ?: "This phone does not support front and rear cameras at the same time"
                                    ),
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp
                                )
                            }
                        }

                        SettingsGroupCard(tr("AUDIO RECORDING")) {
                            ProSwitchRow(
                                title = tr("Record audio in videos"),
                                subtitle = tr("Captures the stereo/AAC track along with the video."),
                                checked = settings.audioEnabled,
                                onCheckedChange = { settings.audioEnabled = it; settings.save() }
                            )

                            if (profile.useCamera2Engine60(cameraPlan)) {
                                val audioSources = AudioSourceSetting.entries.filter {
                                    it != AudioSourceSetting.UNPROCESSED || caps.unprocessedAudio
                                }
                                SettingsGroupLabel(tr("Microphone Source (60 FPS video)"))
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
                                SettingsGroupLabel(tr("AAC Audio Bitrate (60 FPS video)"))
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
                                SettingsGroupLabel(tr("Audio Sample Rate (60 FPS video)"))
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
                        SettingsGroupCard(tr("EXPOSURE & WHITE BALANCE")) {
                            if (caps.evMax > caps.evMin) {
                                ProSliderRow(
                                    title = tr("Exposure Compensation (EV)"),
                                    subtitle = tr("Brightens or darkens photos and video in real time. In the viewfinder: tap to focus, then drag up/down."),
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
                                    title = tr("Quick EV bar on the viewfinder"),
                                    subtitle = tr("Shows exposure shortcut buttons on the side of the preview."),
                                    checked = settings.showEvHud,
                                    onCheckedChange = { settings.showEvHud = it; settings.save() }
                                )
                            } else {
                                Text(
                                    tr("This phone does not expose exposure compensation."),
                                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.60f),
                                    fontSize = 11.sp
                                )
                            }

                            SettingsGroupLabel(tr("White Balance (AWB)"))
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
                                SettingsGroupLabel(tr("Color Profile"))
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
                                label = tr("Reset EV and White Balance"),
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
                        SettingsGroupCard(tr("INTERFACE SIZE")) {
                            SettingsGroupLabel(tr("App interface size"))
                            SegmentedOptionsRow(
                                options = UiScalePolicy.OPTIONS.map { "${UiScalePolicy.percent(it)}%" },
                                selectedIndex = UiScalePolicy.OPTIONS.indexOf(
                                    UiScalePolicy.normalize(settings.uiScale)
                                ).coerceAtLeast(0),
                                enabled = true,
                                onSelect = {
                                    settings.uiScale = UiScalePolicy.OPTIONS[it]
                                    UiScaleState.set(settings.uiScale)
                                    settings.save()
                                }
                            )
                            Text(
                                tr("100% is the standard size and ignores the phone's font and display size. Increase it here if needed."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.54f),
                                fontSize = 10.sp,
                                lineHeight = 14.sp
                            )
                        }

                        SettingsGroupCard(tr("ZOOM AND PREVIEW PERFORMANCE")) {
                            ProSwitchRow(
                                title = tr("Performance mode"),
                                subtitle = tr("Reduces preview rendering and zoom animation work on slower devices."),
                                checked = tunePerformance,
                                onCheckedChange = {
                                    tunePerformance = it
                                    TransitionTuning.performanceMode = it
                                    TransitionTuning.save(context)
                                    onPerformanceModeChanged()
                                }
                            )

                            ProSwitchRow(
                                title = tr("Sub-frame zoom interpolation"),
                                subtitle = tr("Smooths zoom between camera frames when performance mode is off."),
                                checked = tuneSubFrame,
                                onCheckedChange = {
                                    tuneSubFrame = it
                                    TransitionTuning.subFrameZoomInterp = it
                                    TransitionTuning.save(context)
                                }
                            )

                            ProSliderRow(
                                title = tr("Zoom animation responsiveness (Stiffness)"),
                                subtitle = tr("High values = faster, snappier zoom; low values = cinematic movement."),
                                value = tuneStiffness,
                                range = 80f..320f,
                                steps = 23,
                                display = "${tuneStiffness.toInt()}",
                                onChange = { tuneStiffness = it; TransitionTuning.zoomStiffness = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("Zoom spring damping (Damping)"),
                                subtitle = tr("1.00 = perfect critical damping with no bounce."),
                                value = tuneDamping,
                                range = 0.75f..1.15f,
                                steps = 15,
                                display = String.format(Locale.US, "%.2f", tuneDamping),
                                onChange = { tuneDamping = it; TransitionTuning.zoomDamping = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("Pinch-to-Zoom gesture sensitivity"),
                                subtitle = tr("Adjusts the zoom speed with two fingers."),
                                value = tunePinchSens,
                                range = 0.5f..2.0f,
                                steps = 14,
                                display = String.format(Locale.US, "%.1fx", tunePinchSens),
                                onChange = { tunePinchSens = it; TransitionTuning.pinchSensitivity = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            if (profile.useCamera2Engine60(cameraPlan)) ProSliderRow(
                                title = tr("Adaptive OpenGL sharpening (GL Sharpen)"),
                                subtitle = tr("Recovers micro-details during digital zoom."),
                                value = tuneSharpen,
                                range = 0f..1f,
                                steps = 19,
                                display = "${(tuneSharpen * 100).toInt()}%",
                                onChange = { tuneSharpen = it; TransitionTuning.glSharpen = it },
                                onFinished = { TransitionTuning.save(context) }
                            )
                        }

                        SettingsGroupCard(tr("LENS & SENSOR CALIBRATION")) {
                            ProSwitchRow(
                                title = tr("Sensor transition calibration"),
                                subtitle = tr("Aligns the zoom scale with detected optical factors."),
                                checked = tuneZoomCal,
                                onCheckedChange = {
                                    tuneZoomCal = it
                                    TransitionTuning.zoomCalibration = it
                                    TransitionTuning.save(context)
                                    onCalibrationChanged()
                                }
                            )

                            if (cameraPlan.lenses.any { it.type == LensType.ULTRAWIDE }) ProSliderRow(
                                title = tr("Wide-angle lens factor"),
                                subtitle = tr("Manual zoom factor for the detected wide-angle sensor."),
                                value = tuneUltra,
                                range = 0.4f..1.0f,
                                steps = 11,
                                display = String.format(Locale.US, "%.2fx", tuneUltra),
                                onChange = { tuneUltra = it; TransitionTuning.ultraFactor = it },
                                onFinished = { TransitionTuning.save(context); onCalibrationChanged() }
                            )

                            if (cameraPlan.lenses.count { it.type == LensType.TELEPHOTO } == 1) ProSliderRow(
                                title = tr("Telephoto lens factor"),
                                subtitle = tr("Manual zoom factor for the detected telephoto sensor."),
                                value = tuneTele,
                                range = 1.4f..8.0f,
                                steps = 32,
                                display = String.format(Locale.US, "%.2fx", tuneTele),
                                onChange = { tuneTele = it; TransitionTuning.teleFactor = it },
                                onFinished = { TransitionTuning.save(context); onCalibrationChanged() }
                            )

                            ProChoiceChip(
                                label = tr("Use factors detected from the sensor"),
                                selected = false,
                                enabled = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    onResetCalibratedFactors()
                                    tuneUltra = TransitionTuning.ultraFactor.takeIf { it > 0f }
                                        ?: (cameraPlan.lensZoomFactors[LensType.ULTRAWIDE] ?: tuneUltra)
                                    tuneTele = TransitionTuning.teleFactor.takeIf { it > 0f }
                                        ?: (cameraPlan.lensZoomFactors[LensType.TELEPHOTO] ?: tuneTele)
                                }
                            )
                        }

                        if (profile.useCamera2Engine60(cameraPlan)) SettingsGroupCard(tr("60 FPS SENSOR TRANSITION (OPENGL)")) {
                            ProSwitchRow(
                                title = tr("Switch early when zooming out (Look-Ahead)"),
                                subtitle = tr("Switches lens before starting the zoom-out curve for a single smooth motion."),
                                checked = tuneLookAhead,
                                onCheckedChange = {
                                    tuneLookAhead = it
                                    TransitionTuning.lookAhead = it
                                    TransitionTuning.save(context)
                                }
                            )

                            ProSliderRow(
                                title = tr("Brightness/color matching (Color Match)"),
                                subtitle = tr("Matches exposure and white balance of the new sensor to the previous one."),
                                value = tuneColor,
                                range = 0f..1f,
                                steps = 9,
                                display = String.format(Locale.US, "%.1f", tuneColor),
                                onChange = { tuneColor = it; TransitionTuning.colorMatch = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("Transition radial blur"),
                                subtitle = tr("Zoom blur during the optical switch (0 = off)."),
                                value = tuneBlurMax,
                                range = 0f..0.25f,
                                steps = 24,
                                display = String.format(Locale.US, "%.2f", tuneBlurMax),
                                onChange = { tuneBlurMax = it; TransitionTuning.blurMax = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("Blur ramp-up (ms)"),
                                subtitle = tr("Speed at which the radial blur kicks in."),
                                value = tuneBlurIn,
                                range = 0f..400f,
                                steps = 39,
                                display = "${tuneBlurIn.toInt()} ms",
                                onChange = { tuneBlurIn = it; TransitionTuning.blurInMs = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("AE/AWB settling frames"),
                                subtitle = tr("Number of initial frames discarded when switching sensor."),
                                value = tuneSettle.toFloat(),
                                range = 1f..15f,
                                steps = 13,
                                display = "$tuneSettle frame",
                                onChange = { tuneSettle = it.toInt(); TransitionTuning.settleFrames = it.toInt() },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("Still-frame zoom duration (GAP)"),
                                subtitle = tr("Maximum duration of the synthetic interpolation while waiting for the sensor."),
                                value = tuneGapZoom,
                                range = 100f..1000f,
                                steps = 17,
                                display = "${tuneGapZoom.toInt()} ms",
                                onChange = { tuneGapZoom = it; TransitionTuning.gapZoomMs = it },
                                onFinished = { TransitionTuning.save(context) }
                            )

                            ProSliderRow(
                                title = tr("Cross-fade duration (REVEAL)"),
                                subtitle = tr("Duration of the gradual blend onto the new sensor."),
                                value = tuneReveal,
                                range = 100f..900f,
                                steps = 15,
                                display = "${tuneReveal.toInt()} ms",
                                onChange = { tuneReveal = it; TransitionTuning.revealMs = it },
                                onFinished = { TransitionTuning.save(context) }
                            )
                        }

                        SettingsGroupCard(tr("SENSOR HARDWARE DIAGNOSTICS")) {
                            Text(
                                text = "Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})\n" +
                                    "Active profile: ${profile.name} [${profile.id}]${if (profile.isFallback) " - generic" else ""}\n\n" +
                                    cameraPlan.report + "\n\n" +
                                    "Active ID: ${activeCameraId ?: "n/a"} | Logical: ${cameraPlan.logicalId ?: "none"}\n" +
                                    "Engine: ${when {
                                        camera2Active -> "Camera2 + OpenGL 120Hz (ID ${activeCameraId ?: "?"})"
                                        logicalMode -> tr("CameraX Multi-Sensor Logical")
                                        usesPhysical60 -> "CameraX Physical Sensor ${cameraPlan.lensIds[selectedLens] ?: "?"}"
                                        else -> tr("CameraX Standalone")
                                    }}\n" +
                                    "Session FPS: ${activeSessionFpsRange?.let { "${it.lower}-${it.upper}" } ?: "Auto"}" +
                                    " | Measured FPS: ${if (measuredSessionFps > 0f) String.format(java.util.Locale.US, "%.1f", measuredSessionFps) else "n/a"}",
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.68f),
                                fontSize = 11.sp,
                                lineHeight = 16.sp
                            )
                        }

                        SettingsGroupCard(tr("APP SESSION LOG")) {
                            ProSwitchRow(
                                title = tr("Record app diagnostics"),
                                subtitle = tr("Records app events and errors for this session. The previous log is cleared when the app is opened. Photo contents are not logged."),
                                checked = settings.appDiagnosticsEnabled,
                                onCheckedChange = {
                                    settings.appDiagnosticsEnabled = it
                                    settings.save()
                                    AppLog.setEnabled(it)
                                }
                            )
                            TextButton(
                                onClick = { exportDiagnosticsLog.launch("camera-session-log.txt") },
                                enabled = AppLog.hasSessionLog(context)
                            ) {
                                Text(tr("Save latest session log"))
                            }
                        }
                    }

                    SettingsTab.TUNING -> {
                        if (tuningStore != null) {
                            SettingsGroupCard(tr("Image tuning")) {
                                it.frafol.camera.tuning.ImageTuningContent(tuningStore, caps)
                            }
                        }
                    }
                    SettingsTab.OTHER -> {
                        SettingsGroupCard(tr("VIEWFINDER & COMPOSITION TOOLS")) {
                            SettingsGroupLabel(tr("Composition Grid"))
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
                                title = tr("Horizon level (Gyroscope)"),
                                subtitle = tr("Shows the tilt in real time at the center of the viewfinder."),
                                checked = settings.horizonLevelEnabled,
                                onCheckedChange = { settings.horizonLevelEnabled = it; settings.save() }
                            )

                            ProSwitchRow(
                                title = tr("Liquid Glass"),
                                subtitle = tr("Translucent glass-style controls with soft highlights. Off by default."),
                                checked = settings.liquidGlass,
                                onCheckedChange = { settings.liquidGlass = it; settings.save() }
                            )
                            if (settings.liquidGlass) {
                                ProSwitchRow(
                                    title = tr("Liquid motion"),
                                    subtitle = tr("Bouncy presses, drifting highlights and a sliding mode indicator. Turn off to save battery."),
                                    checked = settings.liquidGlassMotion,
                                    onCheckedChange = { settings.liquidGlassMotion = it; settings.save() }
                                )
                            }

                            SettingsGroupLabel(tr("Center Zoom Indicator"))
                            SegmentedOptionsRow(
                                options = ZoomBadgeMode.entries.map { it.label },
                                selectedIndex = settings.zoomBadgeMode.ordinal,
                                enabled = true,
                                onSelect = { settings.zoomBadgeMode = ZoomBadgeMode.entries[it]; settings.save() }
                            )

                            ProSwitchRow(
                                title = tr("Maximum screen brightness"),
                                subtitle = tr("Sets the backlight to 100% while you use the camera."),
                                checked = settings.maxScreenBrightness,
                                onCheckedChange = { settings.maxScreenBrightness = it; settings.save() }
                            )
                        }

                        SettingsGroupCard(tr("PHYSICAL CONTROLS, FEEDBACK & FILES")) {
                            SettingsGroupLabel(tr("Volume Button Action"))
                            SegmentedOptionsRow(
                                options = VolumeKeyAction.entries.map { it.label },
                                selectedIndex = settings.volumeKeyAction.ordinal,
                                enabled = true,
                                onSelect = { settings.volumeKeyAction = VolumeKeyAction.entries[it]; settings.save() }
                            )

                            SettingsGroupLabel(tr("Haptic Feedback Intensity"))
                            SegmentedOptionsRow(
                                options = HapticIntensity.entries.map { it.label },
                                selectedIndex = settings.hapticIntensity.ordinal,
                                enabled = true,
                                onSelect = { settings.hapticIntensity = HapticIntensity.entries[it]; settings.save() }
                            )

                            ProSwitchRow(
                                title = tr("Shutter sound"),
                                subtitle = tr("Plays an audible click when taking a photo."),
                                checked = settings.shutterSound,
                                onCheckedChange = { settings.shutterSound = it; settings.save() }
                            )

                            SettingsGroupLabel(tr("File Name Prefix"))
                            SegmentedOptionsRow(
                                options = FilePrefixSetting.entries.map { it.label },
                                selectedIndex = settings.filePrefix.ordinal,
                                enabled = true,
                                onSelect = { settings.filePrefix = FilePrefixSetting.entries[it]; settings.save() }
                            )
                        }

                        SettingsGroupCard(tr("Configs")) {
                            Text(
                                tr("Named presets, selective export/import and GCam config import."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                fontSize = 12.sp
                            )
                            Surface(
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                    .clickable { onOpenConfigs() },
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(14.dp)
                            ) {
                                Text(
                                    tr("Open Configs"),
                                    modifier = Modifier.padding(14.dp),
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontWeight = FontWeight.SemiBold, fontSize = 13.sp
                                )
                            }
                        }
                        SettingsGroupCard(tr("GCam Import")) {
                            val gcamPrefs = remember {
                                it.frafol.camera.config.GCamImportPreferences(context)
                            }
                            var preselectApproximate by remember {
                                mutableStateOf(gcamPrefs.preselectApproximateMappings)
                            }
                            var preselectDeviceSpecific by remember {
                                mutableStateOf(gcamPrefs.preselectDeviceSpecificWhenSourceUnknown)
                            }
                            Text(
                                tr("These preferences only change which GCam import items start selected. Nothing is applied without confirmation."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                fontSize = 12.sp
                            )
                            ProSwitchRow(
                                title = tr("Preselect approximate mappings"),
                                subtitle = tr("Approximate GCam conversions start selected in the import checklist."),
                                checked = preselectApproximate,
                                onCheckedChange = {
                                    preselectApproximate = it
                                    gcamPrefs.preselectApproximateMappings = it
                                }
                            )
                            ProSwitchRow(
                                title = tr("Preselect device-specific mappings when source is unknown"),
                                subtitle = tr("Device-specific values start selected even when the GCam file does not identify its source phone. Hardware-incompatible values stay disabled."),
                                checked = preselectDeviceSpecific,
                                onCheckedChange = {
                                    preselectDeviceSpecific = it
                                    gcamPrefs.preselectDeviceSpecificWhenSourceUnknown = it
                                }
                            )
                        }
                        UpdateCheckerCard()
                        LanguageCard()
                        DeviceCheckCard(remember { DeviceChecker.run(context) })

                        SettingsGroupCard(tr("CAMERA LINK PAIRING")) {
                            Text(
                                tr("Trusted Camera Link computers: {0}", trustedCameraLinkCount),
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                tr("A computer paired with the 6-digit Live code (USB or Wi-Fi) is trusted for later connections. Revoking forgets every trusted computer; each one must enter the session code again. The phone stores only a hash of each trust token, never the token itself."),
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                fontSize = 12.sp
                            )
                            if (!confirmRevokeCameraLink) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable(enabled = trustedCameraLinkCount > 0) {
                                            confirmRevokeCameraLink = true
                                        },
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                                ) {
                                    Text(
                                        tr("Revoke trusted Camera Link computers"),
                                        modifier = Modifier.padding(14.dp),
                                        color = MaterialTheme.colorScheme.error.copy(
                                            alpha = if (trustedCameraLinkCount > 0) 1f else 0.45f
                                        ),
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 13.sp
                                    )
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        tr("Revoke every trusted Camera Link computer? They will need the session pairing code again."),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontSize = 12.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ProChoiceChip(
                                            label = tr("Cancel"),
                                            selected = false,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = { confirmRevokeCameraLink = false }
                                        )
                                        ProChoiceChip(
                                            label = tr("Revoke all"),
                                            selected = true,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                PrefsTrustedDeviceStore.revokeAll(context)
                                                trustedCameraLinkCount = 0
                                                confirmRevokeCameraLink = false
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        SettingsGroupCard(tr("MAINTENANCE")) {
                            if (!confirmResetAll) {
                                Surface(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { confirmResetAll = true },
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f))
                                ) {
                                    Row(
                                        modifier = Modifier.padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.Center
                                    ) {
                                        Icon(Icons.Rounded.RestartAlt, null, tint = MaterialTheme.colorScheme.error)
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            tr("Restore all default settings"),
                                            color = MaterialTheme.colorScheme.error,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                    }
                                }
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        tr("Do you confirm restoring all Photo, Video, Pro and Advanced parameters?"),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontSize = 12.sp
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        ProChoiceChip(
                                            label = tr("Cancel"),
                                            selected = false,
                                            enabled = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = { confirmResetAll = false }
                                        )
                                        ProChoiceChip(
                                            label = tr("Confirm Reset"),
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
                                                tuneUltra = TransitionTuning.ultraFactor.takeIf { it > 0f }
                                                    ?: cameraPlan.lensZoomFactors[LensType.ULTRAWIDE] ?: tuneUltra
                                                tuneTele = TransitionTuning.teleFactor.takeIf { it > 0f }
                                                    ?: cameraPlan.lensZoomFactors[LensType.TELEPHOTO] ?: tuneTele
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
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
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
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.86f),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium
    )
}

@Composable
private fun SegmentedOptionsRow(
    options: List<String>,
    selectedIndex: Int,
    enabled: Boolean,
    columns: Int = options.size.coerceAtLeast(1),
    onSelect: (Int) -> Unit
) {
    val safeColumns = columns.coerceAtLeast(1)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        options.chunked(safeColumns).forEachIndexed { rowIndex, rowOptions ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                rowOptions.forEachIndexed { columnIndex, label ->
                    val idx = rowIndex * safeColumns + columnIndex
                    ProChoiceChip(
                        label = label,
                        selected = idx == selectedIndex,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelect(idx) }
                    )
                }
                repeat(safeColumns - rowOptions.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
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
            !enabled -> MaterialTheme.colorScheme.surfaceContainerHigh
            selected -> MaterialTheme.colorScheme.primaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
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
                    !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.30f)
                    selected -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f)
                },
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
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
            Text(title, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.Medium)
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
                inactiveTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
            )
        )
        Text(subtitle, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.54f), fontSize = 10.sp, lineHeight = 14.sp)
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
            Text(title, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.54f), fontSize = 10.sp, lineHeight = 14.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}


@Composable
private fun UpdateCheckerCard() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(UpdateChecker.isEnabled(context)) }
    SettingsGroupCard(tr("APP UPDATES")) {
        ProSwitchRow(
            title = tr("Automatic updates"),
            subtitle = tr("Check for stable updates at startup and once a day in the background. A notification appears when an update is available. Nothing is installed without your confirmation."),
            checked = enabled,
            onCheckedChange = {
                enabled = it
                UpdateChecker.setEnabled(context, it)
            }
        )
        // Manual check: works even with automatic updates off, and always tells the person the outcome
        val scope = rememberCoroutineScope()
        ProChoiceChip(
            label = if (UpdateUi.checking) tr("Checking…") else tr("Check for updates") + " (v${BuildConfig.VERSION_NAME})",
            selected = false,
            enabled = !UpdateUi.checking && UpdateUi.phase == UpdateUi.Phase.IDLE,
            modifier = Modifier.fillMaxWidth(),
            onClick = { UpdateUi.check(context, scope, manual = true) }
        )
        ProChoiceChip(
            label = tr("Browse and download versions"),
            selected = false,
            enabled = !UpdateUi.loadingReleases && UpdateUi.phase == UpdateUi.Phase.IDLE,
            modifier = Modifier.fillMaxWidth(),
            onClick = { UpdateUi.openReleasePicker(context, scope) }
        )
    }
}

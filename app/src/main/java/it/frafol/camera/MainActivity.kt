package it.frafol.camera

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.PointF
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.media.MediaActionSound
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Range
import android.view.KeyEvent
import android.view.Surface
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.UseCase
import androidx.camera.core.featuregroup.GroupableFeature
import androidx.camera.core.featuregroup.GroupableFeature.Companion.FPS_60
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.GroupableFeatures
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Exposure
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.MacroOff
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Portrait
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberMultiplePermissionsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class VideoRes(val label: String, val quality: Quality) {
    UHD_4K("4K UHD", Quality.UHD),
    FHD_1080("1080p FHD", Quality.FHD),
    HD_720("720p HD", Quality.HD)
}

enum class TargetFps(val label: String, val value: Int?) {
    FPS_30("30 FPS", 30),
    FPS_60("60 FPS", 60),
    AUTO("Auto", null)
}

enum class CaptureMode(val label: String) {
    PHOTO("Foto"),
    PORTRAIT("Ritratto"),
    MACRO("Macro"),
    VIDEO("Video")
}

private fun effectiveLensFactor(plan: BackCameraPlan, lens: LensType): Float {
    val override = when (lens) {
        LensType.ULTRAWIDE -> TransitionTuning.ultraFactor
        LensType.TELEPHOTO -> TransitionTuning.teleFactor
        LensType.WIDE -> 0f
    }
    if (override > 0f) return override
    return plan.lensZoomFactors[lens]?.takeIf { it.isFinite() && it > 0f } ?: lens.zoomFactor
}

private fun runOnMain(block: () -> Unit) {
    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
    else android.os.Handler(android.os.Looper.getMainLooper()).post(block)
}

private suspend fun awaitCameraClosed(camera: Camera?, timeoutMs: Long = 1800L): Boolean {
    if (camera == null) return true
    val cameraState = camera.cameraInfo.cameraState
    if (cameraState.value?.type == CameraState.Type.CLOSED) return true

    return withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<Boolean> { continuation ->
            val observer = object : Observer<CameraState> {
                override fun onChanged(state: CameraState) {
                    if (state.type == CameraState.Type.CLOSED) {
                        cameraState.removeObserver(this)
                        if (continuation.isActive) continuation.resume(true)
                    }
                }
            }
            cameraState.observeForever(observer)
            cameraState.value?.let(observer::onChanged)
            continuation.invokeOnCancellation { runOnMain { cameraState.removeObserver(observer) } }
        }
    } ?: (cameraState.value?.type == CameraState.Type.CLOSED)
}

private suspend fun awaitCameraOpened(camera: Camera, timeoutMs: Long = 2200L): Boolean {
    val cameraState = camera.cameraInfo.cameraState
    if (cameraState.value?.type == CameraState.Type.OPEN) return true
    return withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<Boolean> { continuation ->
            var hasOpened = false
            val observer = object : Observer<CameraState> {
                override fun onChanged(state: CameraState) {
                    if (state.type == CameraState.Type.OPEN) {
                        hasOpened = true
                        cameraState.removeObserver(this)
                        if (continuation.isActive) continuation.resume(true)
                    } else if (hasOpened && state.type == CameraState.Type.CLOSED) {
                        cameraState.removeObserver(this)
                        if (continuation.isActive) continuation.resume(false)
                    }
                }
            }
            cameraState.observeForever(observer)
            cameraState.value?.let(observer::onChanged)
            continuation.invokeOnCancellation { runOnMain { cameraState.removeObserver(observer) } }
        }
    } ?: false
}

private suspend fun awaitPreviewState(
    previewView: PreviewView,
    expected: PreviewView.StreamState,
    timeoutMs: Long
): Boolean {
    if (previewView.previewStreamState.value == expected) return true
    return withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<Boolean> { continuation ->
            val observer = object : Observer<PreviewView.StreamState> {
                override fun onChanged(state: PreviewView.StreamState) {
                    if (state == expected) {
                        previewView.previewStreamState.removeObserver(this)
                        if (continuation.isActive) continuation.resume(true)
                    }
                }
            }
            previewView.previewStreamState.observeForever(observer)
            previewView.previewStreamState.value?.let(observer::onChanged)
            continuation.invokeOnCancellation { runOnMain { previewView.previewStreamState.removeObserver(observer) } }
        }
    } ?: false
}

private val CameraColors = darkColorScheme(
    primary = Color(0xFFD0BCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    background = Color(0xFF111318),
    onBackground = Color(0xFFE4E1E9),
    surface = Color(0xFF1B1B22),
    onSurface = Color(0xFFE4E1E9),
    surfaceVariant = Color(0xFF34343D),
    onSurfaceVariant = Color(0xFFCAC4D0),
    outline = Color(0xFF938F99)
)

class MainActivity : ComponentActivity() {
    var onVolumeKeyAction: ((Boolean) -> Boolean)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.BLACK
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        setContent {
            MaterialTheme(colorScheme = CameraColors) {
                CameraScreen(registerVolumeHandler = { handler -> onVolumeKeyAction = handler })
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val handled = onVolumeKeyAction?.invoke(keyCode == KeyEvent.KEYCODE_VOLUME_UP) ?: false
            if (handled) return true
        }
        return super.onKeyDown(keyCode, event)
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun CameraScreen(registerVolumeHandler: (((Boolean) -> Boolean)?) -> Unit = {}) {
    val requestedPermissions = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }
    }
    val permissionsState = rememberMultiplePermissionsState(requestedPermissions)

    LaunchedEffect(Unit) {
        permissionsState.launchMultiplePermissionRequest()
    }

    val cameraPermissionGranted = permissionsState.permissions
        .firstOrNull { it.permission == Manifest.permission.CAMERA }
        ?.status?.isGranted == true

    if (cameraPermissionGranted) {
        CameraInterface(registerVolumeHandler = registerVolumeHandler)
    } else {
        Box(
            modifier = Modifier.fillMaxSize().background(Color(0xFF111318)),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.padding(28.dp)
            ) {
                Icon(Icons.Rounded.CameraAlt, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(54.dp))
                Text("Fotocamera Pro", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "Per usare l'app consenti l'accesso alla fotocamera. Il microfono serve solo per registrare video con audio.",
                    color = Color.White.copy(alpha = 0.72f), textAlign = TextAlign.Center, fontSize = 14.sp
                )
                TextButton(onClick = { permissionsState.launchMultiplePermissionRequest() }) {
                    Text("Concedi i permessi")
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun CameraInterface(registerVolumeHandler: (((Boolean) -> Boolean)?) -> Unit = {}) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    // Profilo del telefono (assets/device_profiles/NOME.json) + impostazioni con default per quel telefono
    val profile = remember { DeviceProfiles.resolve(context) }
    val settings = remember { CameraSettingsState(context, profile) }
    remember {
        TransitionTuning.applyProfile(profile)
        TransitionTuning.load(context)
    }
    val shutterSoundPlayer = remember { MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) } }
    DisposableEffect(Unit) { onDispose { shutterSoundPlayer.release() } }

    // Luminosita schermo massima opzionale
    LaunchedEffect(settings.maxScreenBrightness) {
        val window = (context as? Activity)?.window ?: return@LaunchedEffect
        val lp = window.attributes
        lp.screenBrightness = if (settings.maxScreenBrightness) 1.0f else -1.0f
        window.attributes = lp
    }

    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var currentCamera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var videoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    var activeRecording by remember { mutableStateOf<Recording?>(null) }
    var isRecording by remember { mutableStateOf(false) }
    var isProcessingPortrait by remember { mutableStateOf(false) }
    var recordingStartTime by remember { mutableLongStateOf(0L) }
    var countdownRemaining by remember { mutableIntStateOf(0) }

    var selectedRes by remember { mutableStateOf(VideoRes.FHD_1080) }
    var activeVideoRes by remember { mutableStateOf(VideoRes.FHD_1080) }
    var negotiatedVideoRes by remember { mutableStateOf<VideoRes?>(null) }
    var selectedFps by remember { mutableStateOf(TargetFps.AUTO) }
    var captureMode by remember { mutableStateOf(CaptureMode.PHOTO) }

    // Stati dedicati Ritratto & Macro
    var activePortraitAperture by remember { mutableFloatStateOf(settings.portraitAperture) }
    var portraitSubjectNorm by remember { mutableStateOf(PointF(0.5f, 0.40f)) }
    var macroManualFocusEnabled by remember { mutableStateOf(false) }
    var macroManualFocusRatio by remember { mutableFloatStateOf(0.85f) } // 0 = infinito, 1 = macro ravvicinato
    var peakingPoints by remember { mutableStateOf<List<Offset>>(emptyList()) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { analysisExecutor.shutdown() } }

    // Giroscopio / Livella orizzonte
    var rollDegrees by remember { mutableFloatStateOf(0f) }
    DisposableEffect(settings.horizonLevelEnabled) {
        if (!settings.horizonLevelEnabled) return@DisposableEffect onDispose {}
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val gx = event.values[0]
                val gy = event.values[1]
                val deg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
                rollDegrees += (deg - rollDegrees) * 0.22f
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (sensor != null) sm?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm?.unregisterListener(listener) }
    }

    var cameraPlan by remember { mutableStateOf(MultiCameraHelper.analyze(context, profile = profile)) }
    val hasUltraWide = cameraPlan.lensIds.containsKey(LensType.ULTRAWIDE)
    val hasTelephoto = cameraPlan.lensIds.containsKey(LensType.TELEPHOTO)
    // Cio che l'hardware espone davvero: l'interfaccia mostra solo i controlli supportati
    val caps = remember(cameraPlan) {
        DeviceCapabilities.probe(context, cameraPlan, profile).also { settings.sanitize(it) }
    }
    val availableModes = remember(caps) { CaptureMode.entries.filter { caps.isModeAvailable(it, profile) } }
    LaunchedEffect(caps) {
        if (selectedRes !in caps.supportedResolutions) {
            val pick = if (VideoRes.FHD_1080 in caps.supportedResolutions) VideoRes.FHD_1080
            else caps.supportedResolutions.minByOrNull { it.ordinal } ?: VideoRes.HD_720
            selectedRes = pick
            activeVideoRes = pick
        }
    }
    fun macroLensNow(): LensType =
        profile.macroLens?.takeIf { cameraPlan.lensIds.containsKey(it) } ?: cameraPlan.macroLens

    var selectedLens by remember { mutableStateOf(LensType.WIDE) }
    var isFrontCamera by remember { mutableStateOf(false) }

    fun usesPhysicalSensors60(): Boolean =
        profile.camera2PhysicalEngine60 &&
            !isFrontCamera && captureMode == CaptureMode.VIDEO && selectedFps == TargetFps.FPS_60 &&
            cameraPlan.logicalId != null && cameraPlan.physicalParentId != null &&
            cameraPlan.lensIds.isNotEmpty()
    fun isLogicalCameraMode(): Boolean =
        isFrontCamera || (cameraPlan.logicalId != null && !usesPhysicalSensors60())
    fun initialLensFor(zoom: Float): LensType = when {
        isFrontCamera || cameraPlan.logicalId == null -> selectedLens
        captureMode == CaptureMode.MACRO -> macroLensNow()
        !usesPhysicalSensors60() -> LensType.WIDE
        cameraPlan.lensIds.containsKey(LensType.TELEPHOTO) &&
            zoom >= effectiveLensFactor(cameraPlan, LensType.TELEPHOTO) * 0.953f -> LensType.TELEPHOTO
        cameraPlan.lensIds.containsKey(LensType.ULTRAWIDE) &&
            zoom <= effectiveLensFactor(cameraPlan, LensType.WIDE) * 0.95f -> LensType.ULTRAWIDE
        else -> LensType.WIDE
    }
    val logicalMode = isLogicalCameraMode()
    var isFlashOn by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var isSwitchingLens by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var supportedFpsRanges by remember { mutableStateOf<Set<Range<Int>>>(emptySet()) }
    var activeFpsLabel by remember { mutableStateOf("Automatico") }
    var activeCameraId by remember { mutableStateOf<String?>(null) }
    var activeSessionFpsRange by remember { mutableStateOf<Range<Int>?>(null) }
    var fps60SelectionResolved by remember { mutableStateOf(false) }
    var fps60FeatureActive by remember { mutableStateOf(false) }
    var cameraBindGeneration by remember { mutableLongStateOf(0L) }

    // Camera2 + OpenGL 120Hz Engine
    val camera2Engine = remember { Camera2VideoEngine(context) }
    var camera2Active by remember { mutableStateOf(false) }
    var camera2Recording by remember { mutableStateOf(false) }
    var camera2Texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    var camera2Surface by remember { mutableStateOf<Surface?>(null) }
    var camera2StartJob by remember { mutableStateOf<Job?>(null) }
    fun recordingActive(): Boolean = activeRecording != null || camera2Recording

    var minZoomRatio by remember { mutableFloatStateOf(1f) }
    var maxZoomRatio by remember { mutableFloatStateOf(1f) }

    // ---- MOTORE FISICO ZOOM 120 HZ (ZERO RICOMPOSIZIONI RADICE, ZERO MICROSCATTI) ----
    // zoomDisplayState viene letto SOLO nei piccoli componenti foglia (badge, pulsanti, slider).
    val zoomDisplayState = remember { mutableFloatStateOf(1f) }
    // Ponte visivo 120Hz per CameraX PreviewView (colma i 1-2 frame di latenza HAL)
    val visualBridgeScaleState = remember { mutableFloatStateOf(1f) }
    var isActivelyZooming by remember { mutableStateOf(false) }

    val zoomTargetRef = remember { floatArrayOf(1f) }
    val appliedZoomRef = remember { floatArrayOf(1f) }
    val pendingZoomRef = remember { floatArrayOf(0f) }
    val lockLensRef = remember { arrayOfNulls<LensType>(1) }

    // Variabili fisiche della molla criticamente smorzata in scala logaritmica
    val springCurrentLog = remember { floatArrayOf(0f) }
    val springTargetLog = remember { floatArrayOf(0f) }
    val springVelLog = remember { floatArrayOf(0f) }
    var springLoopActive by remember { mutableStateOf(false) }

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val bindMutex = remember { Mutex() }
    var focusPosition by remember { mutableStateOf<Offset?>(null) }
    var focusMarkerVisible by remember { mutableStateOf(false) }
    var focusMarkerSuccess by remember { mutableStateOf(true) }
    var focusMarkerKey by remember { mutableLongStateOf(0L) }

    var observedZoom by remember { mutableStateOf<LiveData<androidx.camera.core.ZoomState>?>(null) }
    var reapplyZoomOnNextZoomState by remember { mutableStateOf(false) }

    fun lensLabel(lens: LensType): String {
        val f = effectiveLensFactor(cameraPlan, lens)
        val r = Math.round(f * 10f) / 10f
        return if (r == r.toInt().toFloat()) "${r.toInt()}x" else "${r}x"
    }
    fun sensorZoomFactor(lens: LensType): Float = effectiveLensFactor(cameraPlan, lens)

    fun logicalCalibrationActive(): Boolean =
        TransitionTuning.zoomCalibration && !isFrontCamera && isLogicalCameraMode()
    fun logicalAnchors(): List<Pair<Float, Float>> {
        val a = ArrayList<Pair<Float, Float>>(3)
        if (hasUltraWide || minZoomRatio < 0.9f) {
            val nominal = if (minZoomRatio < 0.9f) minZoomRatio else LensType.ULTRAWIDE.zoomFactor
            a += nominal to sensorZoomFactor(LensType.ULTRAWIDE)
        }
        a += LensType.WIDE.zoomFactor to sensorZoomFactor(LensType.WIDE)
        if (hasTelephoto || maxZoomRatio >= 2.4f) a += LensType.TELEPHOTO.zoomFactor to sensorZoomFactor(LensType.TELEPHOTO)
        return a
    }
    fun halToDisplay(r: Float): Float {
        if (!logicalCalibrationActive()) return r
        val a = logicalAnchors()
        val seg = a.lastOrNull { r >= it.first * 0.999f } ?: a.first()
        return seg.second * r / seg.first
    }
    fun displayToHal(d: Float): Float {
        if (!logicalCalibrationActive()) return d
        val a = logicalAnchors()
        val seg = a.lastOrNull { d >= it.second * 0.999f } ?: a.first()
        return seg.first * d / seg.second
    }

    val zoomObserver = remember {
        Observer<androidx.camera.core.ZoomState> { state ->
            minZoomRatio = state.minZoomRatio
            maxZoomRatio = state.maxZoomRatio
            if (reapplyZoomOnNextZoomState) {
                reapplyZoomOnNextZoomState = false
                val logical = isFrontCamera || isLogicalCameraMode()
                val factor = if (logical) 1f else sensorZoomFactor(selectedLens)
                val ratio = (if (logical) displayToHal(zoomTargetRef[0]) else zoomTargetRef[0] / factor)
                    .coerceIn(state.minZoomRatio, state.maxZoomRatio)
                currentCamera?.cameraControl?.setZoomRatio(ratio)
                val shown = if (logical) halToDisplay(ratio) else ratio * factor
                zoomTargetRef[0] = shown
                springCurrentLog[0] = ln(shown.coerceAtLeast(0.05f))
                springTargetLog[0] = springCurrentLog[0]
                zoomDisplayState.floatValue = shown
            }
        }
    }

    fun vibrate(customMs: Long? = null) {
        val dur = customMs ?: settings.hapticIntensity.durationMs
        if (dur <= 0L) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                    ?.defaultVibrator
                    ?.vibrate(VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                (context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)?.vibrate(dur)
            }
        } catch (_: Exception) {}
    }

    fun lensFactor(): Float = if (isFrontCamera || isLogicalCameraMode()) 1f else sensorZoomFactor(selectedLens)

    fun zoomBounds(): Pair<Float, Float> {
        if (isFrontCamera) return minZoomRatio to maxZoomRatio
        if (isLogicalCameraMode()) return halToDisplay(minZoomRatio) to halToDisplay(maxZoomRatio)
        val factor = lensFactor()
        val low = if (hasUltraWide) sensorZoomFactor(LensType.ULTRAWIDE) else sensorZoomFactor(LensType.WIDE)
        val high = if (hasTelephoto) sensorZoomFactor(LensType.TELEPHOTO) * maxZoomRatio else maxZoomRatio * factor
        return low.coerceAtLeast(0.1f) to high.coerceAtLeast(low.coerceAtLeast(0.1f))
    }

    fun applyDisplayZoom(displayZoom: Float, publishToUi: Boolean = true) {
        val factor = lensFactor()
        val logical = isFrontCamera || isLogicalCameraMode()
        val ratio = (if (logical) displayToHal(displayZoom) else displayZoom / factor).coerceIn(minZoomRatio, maxZoomRatio)
        val shown = if (logical) halToDisplay(ratio) else ratio * factor
        zoomTargetRef[0] = shown
        appliedZoomRef[0] = shown
        if (publishToUi) zoomDisplayState.floatValue = shown
        try {
            if (camera2Active) {
                camera2Engine.setCameraMag(ratio * factor)
                camera2Engine.setZoom(ratio)
            } else {
                currentCamera?.cameraControl?.setZoomRatio(ratio)
                // Ponte visivo 120Hz su CameraX: compensa il micro-ritardo dell'HAL durante zoom rapido
                if (TransitionTuning.subFrameZoomInterp && springLoopActive) {
                    val targetMag = exp(springTargetLog[0])
                    val bridge = (targetMag / shown.coerceAtLeast(0.05f)).coerceIn(0.92f, 1.10f)
                    visualBridgeScaleState.floatValue = 1f + (bridge - 1f) * 0.45f
                } else {
                    visualBridgeScaleState.floatValue = 1f
                }
            }
        } catch (_: Exception) {}
    }

    fun desiredLens(displayZoom: Float): LensType = when (selectedLens) {
        LensType.ULTRAWIDE -> if (displayZoom >= sensorZoomFactor(LensType.WIDE)) LensType.WIDE else LensType.ULTRAWIDE
        LensType.WIDE -> when {
            displayZoom <= sensorZoomFactor(LensType.WIDE) * 0.95f && hasUltraWide -> LensType.ULTRAWIDE
            displayZoom >= sensorZoomFactor(LensType.TELEPHOTO) * 0.953f && hasTelephoto -> LensType.TELEPHOTO
            else -> LensType.WIDE
        }
        LensType.TELEPHOTO -> if (displayZoom < sensorZoomFactor(LensType.TELEPHOTO) * 0.913f) LensType.WIDE else LensType.TELEPHOTO
    }

    fun switchLens(targetLens: LensType, startDisplayZoom: Float = targetLens.zoomFactor) {
        if (isSwitchingLens) return
        if (camera2Active) {
            val id = cameraPlan.lensIds[targetLens] ?: return
            val current = camera2Engine.currentConfig
            val cfg = camera2Engine.negotiateAny(id, current?.res ?: selectedRes)
            if (cfg == null) {
                Toast.makeText(context, "Il sensore ${targetLens.label} non dichiara 60 FPS", Toast.LENGTH_SHORT).show()
                return
            }
            val factor = sensorZoomFactor(targetLens)
            val ratio = (startDisplayZoom / factor).coerceIn(cfg.zoomMin, cfg.zoomMax)
            val magOld = appliedZoomRef[0].takeIf { it > 0f } ?: zoomTargetRef[0]
            val magNew = factor * ratio
            zoomTargetRef[0] = startDisplayZoom
            zoomDisplayState.floatValue = startDisplayZoom
            isSwitchingLens = true
            pendingZoomRef[0] = 0f
            scope.launch {
                var switched = false
                try {
                    if (camera2Engine.switchCamera(id, cfg, ratio, magOld, magNew)) {
                        switched = true
                        selectedLens = targetLens
                        minZoomRatio = cfg.zoomMin
                        maxZoomRatio = cfg.zoomMax
                        activeCameraId = id
                        activeVideoRes = cfg.res
                        zoomTargetRef[0] = magNew
                        appliedZoomRef[0] = magNew
                        zoomDisplayState.floatValue = magNew
                    }
                } finally {
                    isSwitchingLens = false
                }
                val pend = pendingZoomRef[0]
                pendingZoomRef[0] = 0f
                if (switched && pend > 0f) applyDisplayZoom(pend, true)
            }
            return
        }
        if (activeRecording != null) return
        zoomTargetRef[0] = startDisplayZoom
        zoomDisplayState.floatValue = startDisplayZoom
        // Dichiarazione forward tramite launch dopo la definizione di bindCameraForLens
    }

    // Riferimento mutabile a bindCameraForLens per evitare ricorsioni sintattiche
    val bindRef = remember { arrayOfNulls<suspend (LensType, Boolean, Float) -> Unit>(1) }

    fun pushZoom(requested: Float, publishToUi: Boolean = true) {
        val (low, high) = zoomBounds()
        val displayZoom = requested.coerceIn(low, high)
        if (camera2Active) camera2Engine.setDisplayMag(displayZoom)
        if (isSwitchingLens) {
            zoomTargetRef[0] = displayZoom
            pendingZoomRef[0] = displayZoom
            if (publishToUi) zoomDisplayState.floatValue = displayZoom
            return
        }
        if (!isFrontCamera && !isLogicalCameraMode() && (camera2Active || activeRecording == null)) {
            var desired = desiredLens(displayZoom)
            val lock = lockLensRef[0]
            if (lock != null) {
                desired = when {
                    selectedLens == lock -> lock
                    lock == LensType.TELEPHOTO &&
                        displayZoom >= sensorZoomFactor(LensType.TELEPHOTO) * 0.953f -> LensType.TELEPHOTO
                    lock == LensType.ULTRAWIDE &&
                        displayZoom <= sensorZoomFactor(LensType.WIDE) * 0.95f -> LensType.ULTRAWIDE
                    else -> selectedLens
                }
            }
            if (desired != selectedLens) {
                zoomTargetRef[0] = displayZoom
                if (publishToUi) zoomDisplayState.floatValue = displayZoom
                if (camera2Active) {
                    switchLens(desired, displayZoom)
                } else if (activeRecording == null) {
                    scope.launch { bindRef[0]?.invoke(desired, isFrontCamera, displayZoom) }
                }
                return
            }
        }
        applyDisplayZoom(displayZoom, publishToUi)
    }

    /** Controllo immediato da gesto utente (pinch / slider): aggiorna stato fisico senza scatti. */
    fun userZoom(value: Float) {
        val (low, high) = zoomBounds()
        val clamped = value.coerceIn(low, high)
        val logVal = ln(clamped.coerceAtLeast(0.05f))
        springLoopActive = false
        isActivelyZooming = true
        springCurrentLog[0] = logVal
        springTargetLog[0] = logVal
        springVelLog[0] = 0f
        visualBridgeScaleState.floatValue = 1f
        pushZoom(clamped, true)
    }

    fun lensForTarget(target: Float): LensType = when {
        hasUltraWide && target <= sensorZoomFactor(LensType.WIDE) * 0.95f -> LensType.ULTRAWIDE
        hasTelephoto && target >= sensorZoomFactor(LensType.TELEPHOTO) * 0.953f -> LensType.TELEPHOTO
        else -> LensType.WIDE
    }

    /** Animazione fisica continua a 120 Hz con conservazione della velocita. */
    fun animateZoomTo(value: Float) {
        val (low, high) = zoomBounds()
        val targetValue = value.coerceIn(low, high)
        val startValue = zoomTargetRef[0].coerceAtLeast(0.05f)
        if (!springLoopActive) {
            springCurrentLog[0] = ln(startValue)
            springVelLog[0] = 0f
        }
        springTargetLog[0] = ln(targetValue.coerceAtLeast(0.05f))

        // Look-ahead nel dezoom a 60 FPS: apre prima il sensore largo
        if (TransitionTuning.lookAhead && camera2Active && !isFrontCamera && !isLogicalCameraMode() && !isSwitchingLens) {
            val dest = lensForTarget(targetValue)
            if (dest != selectedLens && targetValue < startValue && startValue >= sensorZoomFactor(dest)) {
                switchLens(dest, startValue)
            }
        }

        // Salto del sensore intermedio in animazioni ultra-wide <-> tele
        if (camera2Active && !isFrontCamera && !isLogicalCameraMode()) {
            fun lensIdx(l: LensType) = when (l) { LensType.ULTRAWIDE -> 0; LensType.WIDE -> 1; LensType.TELEPHOTO -> 2 }
            val dest = lensForTarget(targetValue)
            if (abs(lensIdx(dest) - lensIdx(selectedLens)) == 2 && (targetValue > startValue || selectedLens == dest)) {
                lockLensRef[0] = dest
            }
        }

        isActivelyZooming = true
        springLoopActive = true
    }

    // Loop VSYNC nativo a 120 Hz: integra la molla criticamente smorzata senza mai riavviare da zero
    LaunchedEffect(springLoopActive) {
        if (!springLoopActive) {
            visualBridgeScaleState.floatValue = 1f
            lockLensRef[0] = null
            delay(220)
            isActivelyZooming = false
            return@LaunchedEffect
        }
        var lastFrameNs = 0L
        while (springLoopActive) {
            withFrameNanos { frameNs ->
                val dt = if (lastFrameNs == 0L) 0.008f else ((frameNs - lastFrameNs) / 1e9f).coerceIn(0.001f, 0.025f)
                lastFrameNs = frameNs

                val k = TransitionTuning.zoomStiffness.coerceIn(60f, 360f)
                val omega = sqrt(k)
                val zeta = TransitionTuning.zoomDamping.coerceIn(0.75f, 1.2f)
                val target = springTargetLog[0]
                var x = springCurrentLog[0]
                var v = springVelLog[0]

                // 2 sub-step semi-implicit Euler per stabilita numerica assoluta a 120/144Hz
                val halfDt = dt * 0.5f
                repeat(2) {
                    val disp = x - target
                    val acc = -k * disp - 2f * zeta * omega * v
                    v += acc * halfDt
                    x += v * halfDt
                }

                springCurrentLog[0] = x
                springVelLog[0] = v

                val done = abs(x - target) < 0.0004f && abs(v) < 0.003f
                val frameZoom = if (done) exp(target) else exp(x)
                pushZoom(frameZoom, true)

                if (done) {
                    springCurrentLog[0] = target
                    springVelLog[0] = 0f
                    visualBridgeScaleState.floatValue = 1f
                    springLoopActive = false
                }
            }
        }
    }

    // ---- APPLICAZIONE PARAMETRI PRO & MACRO (EV, AWB, COLORE, FUOCO MANUALE) ----
    @OptIn(ExperimentalCamera2Interop::class)
    fun applyProParametersToActiveCamera() {
        // 1. Camera2 60 FPS engine
        camera2Engine.evCompensation = settings.evCompensation
        camera2Engine.awbMode = settings.awbMode.mode
        camera2Engine.colorEffectMode = settings.colorProfile.effectMode
        camera2Engine.stabilizationSetting = settings.videoStabilization
        camera2Engine.refreshProParameters()

        // 2. CameraX engine
        val cam = currentCamera ?: return
        try {
            val expState = cam.cameraInfo.exposureState
            val range = expState.exposureCompensationRange
            val step = expState.exposureCompensationStep.toFloat()
            if (step > 0f && range.upper > range.lower) {
                val idx = (settings.evCompensation / step).roundToInt().coerceIn(range.lower, range.upper)
                cam.cameraControl.setExposureCompensationIndex(idx)
            }
        } catch (_: Exception) {}

        try {
            val c2Ctrl = Camera2CameraControl.from(cam.cameraControl)
            val opts = CaptureRequestOptions.Builder()
            if (caps.supportsAwb(settings.awbMode)) {
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode.mode)
            }
            if (caps.supportsColorProfile(settings.colorProfile)) {
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_EFFECT_MODE, settings.colorProfile.effectMode)
            }
            if (captureMode == CaptureMode.VIDEO) {
                // Stabilizzazione e blocco AE: valgono anche per il video CameraX (30 FPS / Auto)
                when (settings.videoStabilization) {
                    StabilizationSetting.AUTO -> Unit
                    StabilizationSetting.OFF -> {
                        if (caps.opticalStabilization) opts.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                        if (caps.electronicStabilization) opts.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                    StabilizationSetting.OPTICAL -> {
                        if (caps.opticalStabilization) opts.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                        if (caps.electronicStabilization) opts.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
                    }
                    StabilizationSetting.ELECTRONIC -> {
                        if (caps.opticalStabilization) opts.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                        if (caps.electronicStabilization) opts.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON)
                    }
                }
                if (caps.aeLockAvailable) {
                    opts.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, settings.lockAeDuringRec && isRecording)
                }
            }
            if (captureMode == CaptureMode.MACRO && macroManualFocusEnabled) {
                val maxDiopters = cameraPlan.macroMinFocusDiopters.coerceAtLeast(10f)
                val targetDiopters = (macroManualFocusRatio.coerceIn(0f, 1f) * maxDiopters)
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                opts.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, targetDiopters)
            } else if (captureMode == CaptureMode.MACRO) {
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO)
            }
            c2Ctrl.setCaptureRequestOptions(opts.build())
        } catch (_: Exception) {}
    }

    // ---- ESPOSIZIONE COL DITO (trascina su/giu dopo aver messo a fuoco) ----
    val evAppliedRef = remember { floatArrayOf(Float.NaN) }
    var evActivityKey by remember { mutableLongStateOf(0L) }

    fun evBounds(): Pair<Float, Float> =
        if (caps.evMax > caps.evMin) caps.evMin to caps.evMax else 0f to 0f

    /** Applica solo l'EV (leggero: usato a ogni movimento del dito). */
    @OptIn(ExperimentalCamera2Interop::class)
    fun applyEvOnly() {
        camera2Engine.evCompensation = settings.evCompensation
        camera2Engine.refreshProParameters()
        val cam = currentCamera ?: return
        try {
            val expState = cam.cameraInfo.exposureState
            val range = expState.exposureCompensationRange
            val step = expState.exposureCompensationStep.toFloat()
            if (step > 0f && range.upper > range.lower) {
                val idx = (settings.evCompensation / step).roundToInt().coerceIn(range.lower, range.upper)
                cam.cameraControl.setExposureCompensationIndex(idx)
            }
        } catch (_: Exception) {}
    }

    fun nudgeExposure(deltaEv: Float) {
        val (lo, hi) = evBounds()
        if (hi <= lo) return
        val next = (settings.evCompensation + deltaEv).coerceIn(lo, hi)
        if (abs(next - settings.evCompensation) < 0.0005f) return
        settings.evCompensation = next
        if (evAppliedRef[0].isNaN() || abs(next - evAppliedRef[0]) >= 0.05f || next == lo || next == hi) {
            evAppliedRef[0] = next
            applyEvOnly()
        }
        evActivityKey++
    }

    fun chooseFpsRange(ranges: Set<Range<Int>>, target: Int): Range<Int>? =
        ranges.firstOrNull { it.lower == target && it.upper == target }

    @OptIn(ExperimentalCamera2Interop::class)
    fun configurePhotoAndProOptions(builder: ImageCapture.Builder, cameraInfo: CameraInfo?) {
        if (cameraInfo == null) return
        try {
            val camera2Info = Camera2CameraInfo.from(cameraInfo)
            val extender = Camera2Interop.Extender(builder)

            val edgeModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            if (edgeModes?.contains(settings.edgeMode.camera2Mode) == true) {
                extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, settings.edgeMode.camera2Mode)
            }

            val noiseModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (noiseModes?.contains(settings.noiseReduction.camera2Mode) == true) {
                extender.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, settings.noiseReduction.camera2Mode)
            }

            val shadingModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.SHADING_AVAILABLE_MODES)
            val targetShading = if (settings.shadingCorrection) CaptureRequest.SHADING_MODE_HIGH_QUALITY else CaptureRequest.SHADING_MODE_OFF
            if (shadingModes?.contains(targetShading) == true) {
                extender.setCaptureRequestOption(CaptureRequest.SHADING_MODE, targetShading)
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val distortionModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
                val targetDist = if (settings.distortionCorrection) CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                else CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
                if (distortionModes?.contains(targetDist) == true) {
                    extender.setCaptureRequestOption(CaptureRequest.DISTORTION_CORRECTION_MODE, targetDist)
                }
            }

            if (captureMode == CaptureMode.MACRO) {
                val afModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (afModes?.contains(CaptureRequest.CONTROL_AF_MODE_MACRO) == true) {
                    extender.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO)
                }
            }
        } catch (_: Exception) {}
    }

    fun supportsFps(target: Int): Boolean = chooseFpsRange(supportedFpsRanges, target) != null

    fun recordingQualityFeature(resolution: VideoRes): GroupableFeature = when (resolution) {
        VideoRes.UHD_4K -> GroupableFeatures.UHD_RECORDING
        VideoRes.FHD_1080 -> GroupableFeatures.FHD_RECORDING
        VideoRes.HD_720 -> GroupableFeatures.HD_RECORDING
    }

    fun recordingQualitiesFor60(preferred: VideoRes): List<VideoRes> = when (preferred) {
        VideoRes.UHD_4K -> listOf(VideoRes.UHD_4K, VideoRes.FHD_1080, VideoRes.HD_720)
        VideoRes.FHD_1080 -> listOf(VideoRes.FHD_1080, VideoRes.HD_720)
        VideoRes.HD_720 -> listOf(VideoRes.HD_720)
    }

    fun makeUseCases(
        cameraInfo: CameraInfo? = null,
        useFeatureGroupVideoQuality: Boolean = false
    ): List<UseCase> {
        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val useCases = mutableListOf<UseCase>(preview)

        imageCapture = null
        videoCapture = null
        peakingPoints = emptyList()

        if (captureMode == CaptureMode.VIDEO) {
            val recorderBuilder = Recorder.Builder()
            if (!useFeatureGroupVideoQuality) {
                recorderBuilder.setQualitySelector(
                    QualitySelector.from(
                        selectedRes.quality,
                        FallbackStrategy.higherQualityOrLowerThan(Quality.SD)
                    )
                )
            }
            // Bitrate scelto dall'utente: applicato anche al video CameraX (0 = automatico)
            settings.videoBitrateMode.bps.takeIf { it > 0 }?.let { recorderBuilder.setTargetVideoEncodingBitRate(it) }
            val recorder = recorderBuilder.build()
            val newVideoCapture = VideoCapture.Builder(recorder).build()
            videoCapture = newVideoCapture
            useCases += newVideoCapture
        } else {
            val priorityMode = when {
                captureMode == CaptureMode.PORTRAIT -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                settings.photoPriority == PhotoCapturePriority.MAX_QUALITY -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                else -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            }
            val aspect = when (settings.photoAspectRatio) {
                PhotoAspectRatio.RATIO_16_9 -> AspectRatio.RATIO_16_9
                else -> AspectRatio.RATIO_4_3
            }
            val imageBuilder = ImageCapture.Builder()
                .setCaptureMode(priorityMode)
                .setTargetAspectRatio(aspect)
                .setJpegQuality(settings.jpegQuality)
                .setFlashMode(if (isFlashOn && !isFrontCamera) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
            configurePhotoAndProOptions(imageBuilder, cameraInfo)
            val newImageCapture = imageBuilder.build()
            imageCapture = newImageCapture
            useCases += newImageCapture

            // Focus Peaking in tempo reale per la modalita Macro
            if (captureMode == CaptureMode.MACRO && settings.macroFocusPeaking) {
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy ->
                    computeFocusPeaking(proxy) { pts -> peakingPoints = pts }
                }
                useCases += analysis
            }
        }
        return useCases
    }

    fun makeSessionConfig(
        useCases: List<UseCase>,
        fpsRange: Range<Int>? = null,
        preferFps60: Boolean = false,
        recordingQualityFeature: GroupableFeature? = null,
        generation: Long = cameraBindGeneration
    ): SessionConfig {
        val builder = SessionConfig.Builder(useCases)
        if (preferFps60) {
            if (recordingQualityFeature != null) {
                builder.setPreferredFeatureGroup(FPS_60, recordingQualityFeature)
            } else {
                builder.setPreferredFeatureGroup(FPS_60)
            }
        } else {
            fpsRange?.let { builder.setFrameRateRange(it) }
        }
        val session = builder.build()
        if (preferFps60) {
            session.setFeatureSelectionListener(ContextCompat.getMainExecutor(context)) { features ->
                if (generation == cameraBindGeneration) {
                    fps60SelectionResolved = true
                    fps60FeatureActive = features.contains(FPS_60)
                    val negotiatedQuality = when {
                        features.contains(GroupableFeatures.UHD_RECORDING) -> VideoRes.UHD_4K
                        features.contains(GroupableFeatures.FHD_RECORDING) -> VideoRes.FHD_1080
                        features.contains(GroupableFeatures.HD_RECORDING) -> VideoRes.HD_720
                        else -> null
                    }
                    negotiatedVideoRes = negotiatedQuality
                    activeVideoRes = negotiatedQuality ?: selectedRes
                    activeSessionFpsRange = if (fps60FeatureActive) Range(60, 60) else null
                    activeFpsLabel = when {
                        fps60FeatureActive && negotiatedQuality != null -> "60 FPS"
                        fps60FeatureActive -> "60 FPS"
                        else -> "Auto"
                    }
                }
            }
        }
        return session
    }

    fun makeCameraSelector(lens: LensType, front: Boolean): CameraSelector = when {
        front -> CameraSelector.DEFAULT_FRONT_CAMERA
        usesPhysicalSensors60() -> MultiCameraHelper.buildSelectorForLens(
            cameraPlan.lensIds[lens] ?: cameraPlan.lensIds[LensType.WIDE]
        )
        cameraPlan.logicalId != null -> MultiCameraHelper.buildSelectorForLens(cameraPlan.logicalId)
        else -> MultiCameraHelper.buildSelectorForLens(cameraPlan.lensIds[lens])
    }

    fun updateFpsLabel(range: Range<Int>?) {
        if (captureMode != CaptureMode.VIDEO) {
            activeSessionFpsRange = null
            activeFpsLabel = captureMode.label
            return
        }
        if (selectedFps == TargetFps.FPS_60) {
            activeSessionFpsRange = if (fps60FeatureActive) Range(60, 60) else null
            activeFpsLabel = when {
                fps60FeatureActive -> "60 FPS"
                fps60SelectionResolved -> "Auto"
                else -> "60 FPS…"
            }
            return
        }
        activeSessionFpsRange = range
        activeFpsLabel = when {
            selectedFps == TargetFps.AUTO -> "Automatico"
            range == null -> "Auto"
            range.lower == range.upper -> "${range.upper} FPS"
            else -> "${range.lower}-${range.upper} FPS"
        }
    }

    fun onCameraBound(camera: Camera, startZoom: Float, fpsRange: Range<Int>?) {
        currentCamera = camera
        observedZoom?.removeObserver(zoomObserver)
        val zoomLiveData = camera.cameraInfo.zoomState
        val initialZoomState = zoomLiveData.value
        reapplyZoomOnNextZoomState = initialZoomState == null
        zoomLiveData.observe(lifecycleOwner, zoomObserver)
        observedZoom = zoomLiveData
        if (initialZoomState != null) {
            minZoomRatio = initialZoomState.minZoomRatio
            maxZoomRatio = initialZoomState.maxZoomRatio
        } else {
            zoomTargetRef[0] = startZoom
            zoomDisplayState.floatValue = startZoom
        }
        updateFpsLabel(fpsRange)
        try {
            val torchShouldBeOn = isFlashOn && !isFrontCamera &&
                (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.MACRO)
            camera.cameraControl.enableTorch(torchShouldBeOn)
        } catch (_: Exception) {}
        imageCapture?.flashMode = if (isFlashOn && !isFrontCamera) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        activeCameraId = try { Camera2CameraInfo.from(camera.cameraInfo).cameraId } catch (_: Exception) { null }
        applyProParametersToActiveCamera()
        applyDisplayZoom(startZoom)
        cameraError = null
    }

    suspend fun startCamera2(lens: LensType, startZoom: Float): Boolean {
        val id = cameraPlan.lensIds[lens] ?: return false
        val cfg = camera2Engine.negotiateAny(id, selectedRes) ?: return false
        if (!camera2Active) {
            camera2Texture = null
            camera2Surface = null
        }
        camera2Active = true
        val tex = withTimeoutOrNull(2500L) {
            while (camera2Texture == null) delay(20)
            camera2Texture
        }
        if (tex == null) {
            camera2Active = false
            return false
        }
        tex.setDefaultBufferSize(1080, 1920)
        val surface = camera2Surface?.takeIf { it.isValid } ?: Surface(tex).also { camera2Surface = it }
        val factor = sensorZoomFactor(lens)
        val ratio = (startZoom / factor).coerceIn(cfg.zoomMin, cfg.zoomMax)
        camera2Engine.evCompensation = settings.evCompensation
        camera2Engine.awbMode = settings.awbMode.mode
        camera2Engine.colorEffectMode = settings.colorProfile.effectMode
        camera2Engine.stabilizationSetting = settings.videoStabilization
        val ok = camera2Engine.open(id, cfg, surface, ratio, isFlashOn && captureMode == CaptureMode.VIDEO)
        if (!ok) {
            camera2Engine.closeAll()
            camera2Active = false
            return false
        }
        minZoomRatio = cfg.zoomMin
        maxZoomRatio = cfg.zoomMax
        zoomTargetRef[0] = ratio * factor
        zoomDisplayState.floatValue = zoomTargetRef[0]
        springCurrentLog[0] = ln(zoomTargetRef[0].coerceAtLeast(0.05f))
        springTargetLog[0] = springCurrentLog[0]
        activeCameraId = id
        activeVideoRes = cfg.res
        negotiatedVideoRes = cfg.res
        fps60SelectionResolved = true
        fps60FeatureActive = true
        activeSessionFpsRange = Range(60, 60)
        activeFpsLabel = "60 FPS"
        cameraError = null
        return true
    }

    suspend fun bindCameraForLens(
        lens: LensType,
        front: Boolean = isFrontCamera,
        startZoom: Float = zoomTargetRef[0]
    ) {
        val provider = cameraProvider ?: return
        bindMutex.withLock {
            cameraBindGeneration += 1L
            val thisBindGeneration = cameraBindGeneration
            fps60SelectionResolved = false
            fps60FeatureActive = false
            negotiatedVideoRes = null
            val currentLogicalMode = isLogicalCameraMode()
            isSwitchingLens = true
            try {
                cameraError = null
                zoomTargetRef[0] = startZoom
                zoomDisplayState.floatValue = startZoom

                val previousCamera = currentCamera
                currentCamera = null
                observedZoom?.removeObserver(zoomObserver)
                observedZoom = null

				suspend fun releasePreviousSession(camera: Camera?) {
                    provider.unbindAll()
                    if (!awaitCameraClosed(camera, 1800L)) {
                        delay(140)
                        provider.unbindAll()
                        if (!awaitCameraClosed(camera, 1400L)) {
                            throw IllegalStateException("Il sensore precedente non ha rilasciato la sessione CameraX")
                        }
                    }
                    delay(120)
                }

                releasePreviousSession(previousCamera)
                delay(80)

                if (!front && usesPhysicalSensors60()) {
                    val c2Lens = if (cameraPlan.lensIds.containsKey(lens)) lens else LensType.WIDE
                    if (startCamera2(c2Lens, startZoom)) {
                        selectedLens = c2Lens
                        return@withLock
                    }
                }
                camera2Engine.closeAll()
                camera2Active = false
                camera2Recording = false

                val effectiveLens = if (!front && !currentLogicalMode && !cameraPlan.lensIds.containsKey(lens)) {
                    LensType.WIDE
                } else lens
                val selector = makeCameraSelector(effectiveLens, front)
                val selectedInfo = try {
                    provider.getCameraInfo(selector)
                } catch (_: Exception) {
                    try { selector.filter(provider.availableCameraInfos).firstOrNull() }
                    catch (_: Exception) { null }
                }

                var useCases = makeUseCases(selectedInfo)
                var baseSession = makeSessionConfig(useCases)
                val compatibleRanges = try {
                    selectedInfo?.getSupportedFrameRateRanges(baseSession) ?: emptySet()
                } catch (_: Exception) { emptySet() }
                supportedFpsRanges = if (captureMode == CaptureMode.VIDEO) compatibleRanges else emptySet()

                val requestedFps = if (captureMode == CaptureMode.VIDEO) selectedFps else TargetFps.AUTO
                var selectedRange: Range<Int>? = null
                var sessionToBind = baseSession
                var requestFps60Feature = false
                var fps60RequestedQuality: VideoRes? = null

                when (requestedFps) {
                    TargetFps.FPS_60 -> {
                        val groupedUseCases = makeUseCases(selectedInfo, useFeatureGroupVideoQuality = true)
                        for (candidateQuality in recordingQualitiesFor60(selectedRes)) {
                            val qualityFeature = recordingQualityFeature(candidateQuality)
                            val candidate = try {
                                makeSessionConfig(
                                    groupedUseCases,
                                    preferFps60 = true,
                                    recordingQualityFeature = qualityFeature,
                                    generation = thisBindGeneration
                                )
                            } catch (_: Exception) { null }
                            val supported = try {
                                candidate != null && selectedInfo?.isSessionConfigSupported(candidate) == true
                            } catch (_: Exception) { false }
                            if (supported && candidate != null) {
                                useCases = groupedUseCases
                                sessionToBind = candidate
                                requestFps60Feature = true
                                fps60RequestedQuality = candidateQuality
                                break
                            }
                        }
                        if (!requestFps60Feature) {
                            fps60SelectionResolved = true
                            fps60FeatureActive = false
                        }
                    }
                    TargetFps.FPS_30 -> {
                        selectedRange = chooseFpsRange(compatibleRanges, 30)
                        if (selectedRange != null) {
                            val candidate = makeSessionConfig(useCases, selectedRange)
                            val explicitlySupported = try {
                                selectedInfo?.isSessionConfigSupported(candidate) == true
                            } catch (_: Exception) { false }
                            if (explicitlySupported) sessionToBind = candidate else selectedRange = null
                        }
                    }
                    TargetFps.AUTO -> Unit
                }

                var boundCamera: Camera? = null
                var lastAttemptCamera: Camera? = null
                var boundFpsRange: Range<Int>? = selectedRange
                var usedFallbackLens = false

                fun bindSessionOrUseCases(
                    targetSelector: CameraSelector,
                    targetInfo: CameraInfo?,
                    targetSession: SessionConfig,
                    targetUseCases: List<UseCase>,
                    preserveSessionConfig: Boolean = false
                ): Camera {
                    val supported = try {
                        targetInfo?.isSessionConfigSupported(targetSession) == true
                    } catch (_: Exception) { false }
                    return if (supported || preserveSessionConfig) {
                        provider.bindToLifecycle(lifecycleOwner, targetSelector, targetSession)
                    } else {
                        provider.bindToLifecycle(lifecycleOwner, targetSelector, *targetUseCases.toTypedArray())
                    }
                }

                suspend fun bindAndVerifyPreview(
                    targetSelector: CameraSelector,
                    targetInfo: CameraInfo?,
                    targetSession: SessionConfig,
                    targetUseCases: List<UseCase>,
                    preserveSessionConfig: Boolean = false
                ): Camera {
                    val camera = bindSessionOrUseCases(
                        targetSelector, targetInfo, targetSession, targetUseCases, preserveSessionConfig
                    )
                    lastAttemptCamera = camera
                    val cameraOpened = awaitCameraOpened(camera, 2200L)
                    if (!cameraOpened) {
                        throw IllegalStateException("CameraDevice non aperto sul sensore ${lens.label}")
                    }
                    val previewStarted = awaitPreviewState(previewView, PreviewView.StreamState.STREAMING, 1800L)
                    if (!previewStarted) {
                        throw IllegalStateException("Preview non avviata sul sensore ${lens.label}")
                    }
                    return camera
                }

                try {
                    boundCamera = bindAndVerifyPreview(
                        selector,
                        selectedInfo,
                        sessionToBind,
                        useCases,
                        preserveSessionConfig = requestFps60Feature || selectedRange != null
                    )
                } catch (firstError: Exception) {
                    firstError.printStackTrace()
                    if (requestFps60Feature) {
                        fps60RequestedQuality = null
                        cameraBindGeneration += 1L
                        fps60SelectionResolved = true
                        fps60FeatureActive = false
                    }
                    releasePreviousSession(boundCamera ?: lastAttemptCamera)
                    lastAttemptCamera = null
                    delay(100)
                    val autoUseCases = makeUseCases(selectedInfo)
                    val autoSession = makeSessionConfig(autoUseCases)
                    try {
                        boundCamera = bindAndVerifyPreview(selector, selectedInfo, autoSession, autoUseCases)
                        boundFpsRange = null
                        if (selectedFps == TargetFps.FPS_60) {
                            fps60SelectionResolved = true
                            fps60FeatureActive = false
                        }
                        updateFpsLabel(null)
                    } catch (_: Exception) {
                        boundCamera = null
                    }

                    if (boundCamera == null) {
                        releasePreviousSession(lastAttemptCamera)
                        lastAttemptCamera = null
                        delay(100)
                        try {
                            val fallbackSelector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                            val fallbackInfo = try { provider.getCameraInfo(fallbackSelector) } catch (_: Exception) { null }
                            val fallbackUseCases = makeUseCases(fallbackInfo)
                            val fallbackSession = makeSessionConfig(fallbackUseCases)
                            boundCamera = bindAndVerifyPreview(fallbackSelector, fallbackInfo, fallbackSession, fallbackUseCases)
                            boundFpsRange = null
                            if (!front && currentLogicalMode) {
                                cameraPlan = cameraPlan.copy(logicalId = null, physicalParentId = null)
                            }
                            usedFallbackLens = !front
                        } catch (fallbackError: Exception) {
                            try { provider.unbindAll() } catch (_: Exception) {}
                            cameraError = fallbackError.localizedMessage ?: "Impossibile avviare la fotocamera"
                        }
                    }
                }

                val camera = boundCamera
                if (camera != null) {
                    if (captureMode == CaptureMode.VIDEO) {
                        activeVideoRes = when {
                            requestedFps == TargetFps.FPS_60 && fps60FeatureActive ->
                                negotiatedVideoRes ?: fps60RequestedQuality ?: selectedRes
                            else -> selectedRes
                        }
                    }
                    selectedLens = when {
                        front -> selectedLens
                        currentLogicalMode || usedFallbackLens -> LensType.WIDE
                        else -> effectiveLens
                    }
                    onCameraBound(camera, zoomTargetRef[0], boundFpsRange)
                } else if (cameraError == null) {
                    cameraError = "La fotocamera selezionata non e disponibile"
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                error.printStackTrace()
                cameraError = error.localizedMessage ?: "Errore nella riconfigurazione della fotocamera"
                try { cameraProvider?.unbindAll() } catch (_: Exception) {}
            } finally {
                isSwitchingLens = false
            }
        }
    }

    bindRef[0] = { l, f, z -> bindCameraForLens(l, f, z) }

    LaunchedEffect(Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
            } catch (error: Exception) {
                cameraError = error.localizedMessage ?: "Errore durante l'avvio della fotocamera"
            }
        }, ContextCompat.getMainExecutor(context))
    }

    LaunchedEffect(camera2Engine) {
        camera2Engine.onFatalError = { msg ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                scope.launch {
                    try { camera2Engine.closeAll() } catch (_: Exception) {}
                    camera2Recording = false
                    isRecording = false
                    Toast.makeText(context, "Camera2: $msg. Riavvio la fotocamera.", Toast.LENGTH_LONG).show()
                    bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0])
                }
            }
        }
    }

    LaunchedEffect(cameraProvider, previewView) {
        val provider = cameraProvider ?: return@LaunchedEffect
        cameraPlan = MultiCameraHelper.analyze(context, provider.availableCameraInfos, profile)
        bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0])
    }

    fun startRecording() {
        if (camera2Active) {
            if (camera2Recording) return
            val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (settings.audioEnabled && !mic) {
                Toast.makeText(context, "Microfono non autorizzato: video senza audio", Toast.LENGTH_LONG).show()
            }
            camera2Recording = true
            recordingStartTime = System.currentTimeMillis()
            vibrate(30)
            camera2StartJob = scope.launch {
                val ok = camera2Engine.startRecording(settings.audioEnabled && mic, settings)
                if (ok) {
                    isRecording = true
                } else {
                    camera2Recording = false
                    isRecording = false
                    Toast.makeText(context, "Impossibile avviare il video a 60 FPS", Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val capture = videoCapture ?: return
        if (activeRecording != null) return

        val hasMicrophone = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val fileName = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ITALIAN).format(System.currentTimeMillis())
        val prefix = settings.filePrefix.videoPrefix
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_$fileName.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Fotocamera")
            }
        }
        val output = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        try {
            vibrate(30)
            recordingStartTime = System.currentTimeMillis()
            var pending = capture.output.prepareRecording(context, output)
            if (settings.audioEnabled && hasMicrophone) pending = pending.withAudioEnabled()
            activeRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
                when (event) {
                    is VideoRecordEvent.Start -> {
                        isRecording = true
                        applyProParametersToActiveCamera()
                    }
                    is VideoRecordEvent.Finalize -> {
                        isRecording = false
                        activeRecording = null
                        applyProParametersToActiveCamera()
                        if (!event.hasError()) {
                            Toast.makeText(context, "Video salvato in Galleria", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "Registrazione non completata (${event.error})", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        } catch (error: Exception) {
            isRecording = false
            activeRecording = null
            Toast.makeText(context, "Impossibile avviare il video", Toast.LENGTH_LONG).show()
        }
    }

    fun executePhotoOrPortraitShutter() {
        val capture = imageCapture ?: return
        if (settings.shutterSound) {
            try { shutterSoundPlayer.play(MediaActionSound.SHUTTER_CLICK) } catch (_: Exception) {}
        }
        vibrate(30)
        capture.flashMode = if (isFlashOn && !isFrontCamera) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF

        if (captureMode == CaptureMode.PORTRAIT) {
            if (isProcessingPortrait) return
            isProcessingPortrait = true
            capture.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        scope.launch {
                            val savedUri = withContext(Dispatchers.Default) {
                                PortraitBokehProcessor.processAndSave(
                                    context = context,
                                    imageProxy = image,
                                    subjectNorm = portraitSubjectNorm,
                                    aperture = activePortraitAperture,
                                    blurStrength = settings.portraitBlurStrength,
                                    lightingMode = settings.portraitLighting,
                                    jpegQuality = settings.jpegQuality,
                                    mirrorHorizontal = isFrontCamera && settings.mirrorFrontPhoto,
                                    filePrefix = settings.filePrefix.photoPrefix
                                )
                            }
                            isProcessingPortrait = false
                            Toast.makeText(
                                context,
                                if (savedUri != null) "Ritratto bokeh salvato in Galleria" else "Errore elaborazione ritratto",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        isProcessingPortrait = false
                        Toast.makeText(context, "Errore scatto ritratto", Toast.LENGTH_SHORT).show()
                    }
                }
            )
            return
        }

        val prefix = if (captureMode == CaptureMode.MACRO) "${settings.filePrefix.photoPrefix}_MACRO" else settings.filePrefix.photoPrefix
        val fileName = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ITALIAN).format(System.currentTimeMillis())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_$fileName.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Fotocamera")
            }
        }
        val photoMetadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = isFrontCamera && settings.mirrorFrontPhoto
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ).setMetadata(photoMetadata).build()

        capture.takePicture(
            output,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    val label = if (captureMode == CaptureMode.MACRO) "Foto Macro salvata in Galleria" else "Foto salvata in Galleria"
                    Toast.makeText(context, label, Toast.LENGTH_SHORT).show()
                }

                override fun onError(exception: ImageCaptureException) {
                    Toast.makeText(context, "Errore foto: ${exception.localizedMessage ?: "riprovare"}", Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    fun triggerShutterWithOptionalTimer() {
        if (countdownRemaining > 0) {
            countdownRemaining = 0
            return
        }
        val timer = settings.timerSeconds
        if (timer > 0) {
            scope.launch {
                for (sec in timer downTo 1) {
                    countdownRemaining = sec
                    vibrate(14)
                    delay(1000L)
                    if (countdownRemaining == 0) return@launch
                }
                countdownRemaining = 0
                executePhotoOrPortraitShutter()
            }
        } else {
            executePhotoOrPortraitShutter()
        }
    }

    fun stopRecording() {
        scope.launch {
            if (camera2Active || camera2Recording) {
                camera2StartJob?.join()
                if (camera2Engine.recording) {
                    val el = System.currentTimeMillis() - recordingStartTime
                    if (el < 800) delay(800 - el)
                    val uri = camera2Engine.stopRecording()
                    vibrate(25)
                    Toast.makeText(
                        context,
                        if (uri != null) "Video salvato in Galleria" else "Registrazione non completata",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                camera2Recording = false
                isRecording = false
                return@launch
            }
            val elapsed = System.currentTimeMillis() - recordingStartTime
            if (elapsed < 800) delay(800 - elapsed)
            try {
                activeRecording?.stop()
                vibrate(25)
            } catch (_: Exception) {}
        }
    }

    fun toggleRecording() {
        if (recordingActive()) stopRecording() else startRecording()
    }

    // Registra azione tasti fisici Volume
    DisposableEffect(captureMode, settings.volumeKeyAction) {
        registerVolumeHandler { isVolumeUp ->
            when (settings.volumeKeyAction) {
                VolumeKeyAction.DISABLED -> false
                VolumeKeyAction.SHUTTER -> {
                    if (captureMode == CaptureMode.VIDEO) toggleRecording()
                    else triggerShutterWithOptionalTimer()
                    true
                }
                VolumeKeyAction.ZOOM -> {
                    val factor = if (isVolumeUp) 1.25f else 0.80f
                    animateZoomTo(zoomTargetRef[0] * factor)
                    true
                }
            }
        }
        onDispose { registerVolumeHandler(null) }
    }

    fun changeCaptureMode(newMode: CaptureMode) {
        if (captureMode == newMode || recordingActive()) return
        captureMode = newMode
        isFlashOn = false
        macroManualFocusEnabled = false
        try { currentCamera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}

        val targetLens: LensType
        val targetZoom: Float
        when (newMode) {
            CaptureMode.MACRO -> {
                isFrontCamera = false
                targetLens = macroLensNow()
                // In Macro usa la lente ultra-wide (0.5x reale) con ingrandimento ravvicinato
                targetZoom = (sensorZoomFactor(targetLens) * settings.macroDefaultZoom).coerceAtLeast(0.5f)
            }
            CaptureMode.PORTRAIT -> {
                targetLens = LensType.WIDE
                targetZoom = if (isFrontCamera) 1f else 1.0f
                activePortraitAperture = settings.portraitAperture
            }
            CaptureMode.PHOTO -> {
                targetLens = if (isFrontCamera) LensType.WIDE else initialLensFor(zoomTargetRef[0])
                targetZoom = if (isFrontCamera) 1f else zoomTargetRef[0]
            }
            CaptureMode.VIDEO -> {
                targetLens = if (isFrontCamera) LensType.WIDE else initialLensFor(zoomTargetRef[0])
                targetZoom = if (isFrontCamera) 1f else zoomTargetRef[0]
            }
        }
        selectedLens = targetLens
        zoomTargetRef[0] = targetZoom
        zoomDisplayState.floatValue = targetZoom
        springCurrentLog[0] = ln(targetZoom.coerceAtLeast(0.05f))
        springTargetLog[0] = springCurrentLog[0]
        scope.launch { bindCameraForLens(targetLens, isFrontCamera, targetZoom) }
    }

    fun selectFps(fps: TargetFps) {
        if (recordingActive()) return
        selectedFps = fps
        vibrate(14)
        if (captureMode != CaptureMode.VIDEO) return
        val targetLens = if (isFrontCamera) LensType.WIDE else initialLensFor(zoomTargetRef[0])
        selectedLens = targetLens
        scope.launch { bindCameraForLens(targetLens, isFrontCamera, zoomTargetRef[0]) }
    }

    fun selectResolution(resolution: VideoRes) {
        if (recordingActive() || selectedRes == resolution) return
        selectedRes = resolution
        vibrate(14)
        if (captureMode == CaptureMode.VIDEO) scope.launch { bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0]) }
    }

    fun focusAt(position: Offset) {
        val w = previewView.width.toFloat().coerceAtLeast(1f)
        val h = previewView.height.toFloat().coerceAtLeast(1f)
        if (captureMode == CaptureMode.PORTRAIT) {
            portraitSubjectNorm = PointF((position.x / w).coerceIn(0.18f, 0.82f), (position.y / h).coerceIn(0.18f, 0.78f))
        }
        if (captureMode == CaptureMode.MACRO && macroManualFocusEnabled) {
            macroManualFocusEnabled = false
            applyProParametersToActiveCamera()
        }

        if (camera2Active) {
            val (cw, ch) = if (w / h > 9f / 16f) w to (w * 16f / 9f) else (h * 9f / 16f) to h
            val nx = ((position.x - (w - cw) / 2f) / cw).coerceIn(0f, 1f)
            val ny = ((position.y - (h - ch) / 2f) / ch).coerceIn(0f, 1f)
            val ok = camera2Engine.focusAt(nx, ny)
            focusPosition = position
            focusMarkerVisible = true
            focusMarkerSuccess = ok
            focusMarkerKey++
            return
        }
        val camera = currentCamera ?: return
        val safeX = position.x.coerceIn(0f, w)
        val safeY = position.y.coerceIn(0f, h)
        val point = try { previewView.meteringPointFactory.createPoint(safeX, safeY, 0.10f) }
        catch (_: Exception) { return }

        val afOnly = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        val autoFocusAvailable = camera.cameraInfo.isFocusMeteringSupported(afOnly)

        focusPosition = Offset(safeX, safeY)
        focusMarkerVisible = true
        focusMarkerSuccess = autoFocusAvailable
        focusMarkerKey++
        if (!autoFocusAvailable) return

        val afAndAe = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        val action = if (camera.cameraInfo.isFocusMeteringSupported(afAndAe)) afAndAe else afOnly

        try {
            val future = camera.cameraControl.startFocusAndMetering(action)
            future.addListener({
                try { focusMarkerSuccess = future.get().isFocusSuccessful }
                catch (_: Exception) { focusMarkerSuccess = false }
            }, ContextCompat.getMainExecutor(context))
        } catch (_: Exception) {
            focusMarkerSuccess = false
        }
    }

    // Il mirino di fuoco resta visibile ~3 s (si rinnova a ogni regolazione EV col dito)
    LaunchedEffect(focusMarkerKey, evActivityKey) {
        if (focusMarkerKey > 0L) {
            focusMarkerVisible = true
            delay(3_000)
            focusMarkerVisible = false
        }
    }

    var needsCameraRefreshOnResume by remember { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner, cameraProvider) {
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    needsCameraRefreshOnResume = true
                    scope.launch {
                        bindMutex.withLock {
                            camera2StartJob?.join()
                            camera2Engine.closeAll()
                            camera2Recording = false
                            isRecording = false
                            camera2Active = false
                        }
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (needsCameraRefreshOnResume && cameraProvider != null) {
                        needsCameraRefreshOnResume = false
                        scope.launch {
                            delay(160)
                            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !recordingActive()) {
                                bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0])
                            }
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)
        onDispose { lifecycleOwner.lifecycle.removeObserver(lifecycleObserver) }
    }

    DisposableEffect(previewView, lifecycleOwner) {
        val streamObserver = Observer<PreviewView.StreamState> { streamState ->
            if (streamState == PreviewView.StreamState.STREAMING) {
                val camera = currentCamera
                val zoomState = camera?.cameraInfo?.zoomState?.value
                if (camera != null && zoomState != null) {
                    minZoomRatio = zoomState.minZoomRatio
                    maxZoomRatio = zoomState.maxZoomRatio
                    val logical = isFrontCamera || isLogicalCameraMode()
                    val factor = if (logical) 1f else sensorZoomFactor(selectedLens)
                    val ratio = (if (logical) displayToHal(zoomTargetRef[0]) else zoomTargetRef[0] / factor)
                        .coerceIn(zoomState.minZoomRatio, zoomState.maxZoomRatio)
                    camera.cameraControl.setZoomRatio(ratio)
                    val shown = if (logical) halToDisplay(ratio) else ratio * factor
                    zoomTargetRef[0] = shown
                    zoomDisplayState.floatValue = shown
                }
            }
        }
        previewView.previewStreamState.observe(lifecycleOwner, streamObserver)
        onDispose { previewView.previewStreamState.removeObserver(streamObserver) }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // PreviewView con ponte visivo 120Hz (zero microscatti durante zoom/dezoom rapido)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .graphicsLayer {
                    val s = visualBridgeScaleState.floatValue
                    scaleX = s
                    scaleY = s
                }
        ) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        }

        // Anteprima Camera2 OpenGL 120Hz (60 FPS video)
        if (camera2Active) {
            BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
                val w = maxWidth
                val h = maxHeight
                val cw = if (w / h > 9f / 16f) w else h * (9f / 16f)
                val ch = if (w / h > 9f / 16f) w * (16f / 9f) else h
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    camera2Texture = st
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    if (camera2Texture === st) {
                                        try { camera2Surface?.release() } catch (_: Exception) {}
                                        camera2Texture = null
                                        camera2Surface = null
                                    }
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier.requiredSize(cw, ch)
                )
            }
        }

        // Focus Peaking Overlay in tempo reale (Modalita Macro)
        if (captureMode == CaptureMode.MACRO && settings.macroFocusPeaking && peakingPoints.isNotEmpty()) {
            val peakCol = Color(settings.macroPeakingColor.argb).copy(alpha = 0.78f)
            Canvas(Modifier.fillMaxSize()) {
                val r = 2.dp.toPx()
                for (pt in peakingPoints) {
                    drawCircle(
                        color = peakCol,
                        radius = r,
                        center = Offset(pt.x * size.width, pt.y * size.height)
                    )
                }
            }
        }

        // Anteprima visiva Ritratto (Cornice soggetto Bokeh + profondita di campo)
        if (captureMode == CaptureMode.PORTRAIT) {
            PortraitLiveOverlay(
                subjectNorm = portraitSubjectNorm,
                aperture = activePortraitAperture,
                blurStrength = settings.portraitBlurStrength
            )
        }

        // Griglia di composizione selezionata nelle impostazioni
        CompositionGridOverlay(gridStyle = settings.gridStyle)

        // Livella Orizzonte Giroscopio
        if (settings.horizonLevelEnabled) {
            HorizonLevelOverlay(rollDegrees = rollDegrees)
        }

        // Gradiente superiore/inferiore per leggibilita controlli
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.50f),
                    0.20f to Color.Transparent,
                    0.66f to Color.Transparent,
                    1f to Color.Black.copy(alpha = 0.82f)
                )
            )
        )

        // Gesti touch: tap-to-focus, pinch-to-zoom e, dopo la messa a fuoco, trascinamento verticale = esposizione
        Box(
            modifier = Modifier.fillMaxSize().pointerInput(previewView, currentCamera) {
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var isTap = true
                    var multiTouch = false
                    var evDragging = false
                    var lastY = down.position.y
                    val yDown = down.position.y
                    val inArea = yDown > 116.dp.toPx() && yDown < size.height - 260.dp.toPx()
                    // L'esposizione col dito e attiva solo mentre il mirino di fuoco e visibile
                    val evGestureAllowed = focusMarkerVisible && focusPosition != null && inArea
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount >= 2) {
                            multiTouch = true
                            isTap = false
                            evDragging = false
                            val rawFactor = event.calculateZoom()
                            if (rawFactor != 1f) {
                                val sens = TransitionTuning.pinchSensitivity.coerceIn(0.5f, 2.0f)
                                val scaledFactor = exp(ln(rawFactor.coerceAtLeast(0.1f)) * sens)
                                userZoom(zoomTargetRef[0] * scaledFactor)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        } else if (!multiTouch) {
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change != null) {
                                val dx = change.position.x - down.position.x
                                val dy = change.position.y - down.position.y
                                if (isTap && (change.position - down.position).getDistance() > touchSlop) {
                                    isTap = false
                                    if (evGestureAllowed && abs(dy) > abs(dx) * 1.2f) {
                                        evDragging = true
                                        lastY = change.position.y
                                    }
                                }
                                if (evDragging) {
                                    val (lo, hi) = evBounds()
                                    if (hi > lo) {
                                        // Metà altezza schermo = tutta la corsa EV: movimento morbido e preciso
                                        val evPerPixel = (hi - lo) / (size.height * 0.5f)
                                        nudgeExposure((lastY - change.position.y) * evPerPixel)
                                    }
                                    lastY = change.position.y
                                    change.consume()
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    if (evDragging) settings.save()
                    val y = down.position.y
                    val inPreviewArea = y > 116.dp.toPx() && y < size.height - 260.dp.toPx()
                    if (isTap && !multiTouch && inPreviewArea) focusAt(down.position)
                }
            }
        )

        // Cursore rapido EV lateralmente (se attivo in Pro & Colore)
        if (settings.showEvHud && caps.evMax > caps.evMin) {
            QuickEvSideHud(
                evValue = settings.evCompensation,
                onEvChange = { newEv ->
                    val (evLo, evHi) = evBounds()
                    settings.evCompensation = newEv.coerceIn(evLo, evHi)
                    applyProParametersToActiveCamera()
                },
                onEvFinished = { settings.save() },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp)
            )
        }

        // Anello autofocus al tocco
        if (focusMarkerVisible && focusPosition != null) {
            val markerScale by animateFloatAsState(
                targetValue = if (focusMarkerVisible) 1f else 0.82f,
                animationSpec = spring(dampingRatio = 0.58f, stiffness = 420f),
                label = "focusMarkerScale"
            )
            val evTextPaint = remember {
                android.graphics.Paint().apply {
                    color = android.graphics.Color.WHITE
                    isAntiAlias = true
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                }
            }
            Canvas(Modifier.fillMaxSize()) {
                val center = focusPosition ?: return@Canvas
                val radius = 31.dp.toPx() * markerScale
                drawCircle(
                    color = if (focusMarkerSuccess) Color(0xFFFFD54F) else Color(0xFFFF6B6B),
                    radius = radius, center = center, style = Stroke(width = 2.dp.toPx())
                )
                drawCircle(color = Color.White.copy(alpha = 0.9f), radius = 2.5.dp.toPx(), center = center)

                // Indicatore esposizione accanto al mirino: trascina su/giu per schiarire/scurire
                val (evLo, evHi) = evBounds()
                if (evHi > evLo) {
                    val sun = Color(0xFFFFD54F)
                    val onRight = center.x < size.width - 100.dp.toPx()
                    val trackX = if (onRight) center.x + radius + 28.dp.toPx() else center.x - radius - 28.dp.toPx()
                    val half = 58.dp.toPx()
                    drawLine(sun.copy(alpha = 0.55f), Offset(trackX, center.y - half), Offset(trackX, center.y + half), strokeWidth = 1.5.dp.toPx())
                    val frac = ((settings.evCompensation - evLo) / (evHi - evLo)).coerceIn(0f, 1f)
                    val knobY = center.y + half - frac * 2f * half
                    val knob = Offset(trackX, knobY)
                    drawCircle(sun, radius = 5.dp.toPx(), center = knob)
                    for (i in 0 until 8) {
                        val a = (i * Math.PI / 4.0).toFloat()
                        val dx = kotlin.math.cos(a)
                        val dy = kotlin.math.sin(a)
                        drawLine(
                            sun,
                            Offset(knob.x + dx * 8.dp.toPx(), knob.y + dy * 8.dp.toPx()),
                            Offset(knob.x + dx * 11.dp.toPx(), knob.y + dy * 11.dp.toPx()),
                            strokeWidth = 1.5.dp.toPx()
                        )
                    }
                    evTextPaint.textSize = 12.dp.toPx()
                    val label = String.format(Locale.US, "%+.1f", settings.evCompensation)
                    val textX = if (onRight) trackX + 16.dp.toPx() else trackX - 16.dp.toPx() - evTextPaint.measureText(label)
                    drawContext.canvas.nativeCanvas.drawText(label, textX, knobY + 4.dp.toPx(), evTextPaint)
                }
            }
        }

        // Barra superiore Material
        Row(
            modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Fotocamera", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
                    if (settings.timerSeconds > 0 && captureMode != CaptureMode.VIDEO) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(Icons.Rounded.Timer, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(11.dp))
                                Text("${settings.timerSeconds}s", color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                Text(
                    text = when (captureMode) {
                        CaptureMode.VIDEO -> "VIDEO • ${activeVideoRes.label} • $activeFpsLabel • ${settings.videoCodec.label}"
                        CaptureMode.PORTRAIT -> String.format(Locale.US, "RITRATTO • f/%.1f • %s", activePortraitAperture, settings.portraitLighting.label)
                        CaptureMode.MACRO -> "MACRO • ${if (macroManualFocusEnabled) "Fuoco Manuale" else "AF Ravvicinato"}"
                        CaptureMode.PHOTO -> "FOTO • ${settings.photoAspectRatio.label} • JPEG ${settings.jpegQuality}%"
                    },
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (caps.hasFlash) RoundIconButton(
                    icon = if (isFlashOn) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                    description = if (isFlashOn) "Disattiva flash" else "Attiva flash",
                    selected = isFlashOn,
                    onClick = {
                        if (isFrontCamera) {
                            Toast.makeText(context, "Flash non disponibile sulla frontale", Toast.LENGTH_SHORT).show()
                        } else {
                            isFlashOn = !isFlashOn
                            if (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.MACRO) {
                                if (camera2Active) camera2Engine.setTorch(isFlashOn)
                                else try { currentCamera?.cameraControl?.enableTorch(isFlashOn) } catch (_: Exception) {}
                            } else {
                                imageCapture?.flashMode = if (isFlashOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
                            }
                            vibrate(14)
                        }
                    }
                )
                if (caps.hasFrontCamera) RoundIconButton(
                    icon = Icons.Rounded.FlipCameraAndroid,
                    description = "Cambia fotocamera",
                    onClick = {
                        if (recordingActive()) {
                            Toast.makeText(context, "Ferma il video prima di cambiare fotocamera", Toast.LENGTH_SHORT).show()
                        } else {
                            isFrontCamera = !isFrontCamera
                            isFlashOn = false
                            val returnZoom = if (isFrontCamera) 1f else sensorZoomFactor(selectedLens)
                            zoomTargetRef[0] = returnZoom
                            zoomDisplayState.floatValue = returnZoom
                            springCurrentLog[0] = ln(returnZoom.coerceAtLeast(0.05f))
                            springTargetLog[0] = springCurrentLog[0]
                            scope.launch { bindCameraForLens(selectedLens, isFrontCamera, returnZoom) }
                            vibrate(18)
                        }
                    }
                )
                RoundIconButton(
                    icon = Icons.Rounded.Settings,
                    description = "Impostazioni",
                    onClick = { showSettings = true; vibrate(12) }
                )
            }
        }

        // Badge REC lampeggiante
        AnimatedVisibility(
            visible = isRecording,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 64.dp)
        ) {
            val pulse = rememberInfiniteTransition(label = "recordingPulse")
            val pulseAlpha by pulse.animateFloat(
                initialValue = 0.55f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(650, easing = LinearEasing), RepeatMode.Reverse),
                label = "recordingPulseAlpha"
            )
            Surface(color = Color(0xFFD32F2F).copy(alpha = 0.92f), shape = RoundedCornerShape(50)) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.size(8.dp).scale(pulseAlpha).clip(CircleShape).background(Color.White))
                    Text("REC • ${activeVideoRes.label} • $activeFpsLabel", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Countdown timer centrale
        if (countdownRemaining > 0) {
            Surface(
                modifier = Modifier.align(Alignment.Center),
                color = Color(0xCC111318),
                shape = CircleShape,
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            ) {
                Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "$countdownRemaining",
                        color = Color.White,
                        fontSize = 42.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        } else {
            // Badge zoom centrale isolato (non causa ricomposizioni della radice)
            val showBadge = when (settings.zoomBadgeMode) {
                ZoomBadgeMode.ALWAYS -> true
                ZoomBadgeMode.WHILE_ZOOMING -> isActivelyZooming
                ZoomBadgeMode.HIDDEN -> false
            }
            if (showBadge) {
                ZoomIndicatorBadge(
                    zoomState = zoomDisplayState,
                    modifier = Modifier.align(Alignment.Center).padding(top = 68.dp)
                )
            }
        }

        // Pannello inferiore: controlli specifici modalita (Ritratto/Macro), sensori, slider zoom, selettore 4 modalita, otturatore
        Column(
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .navigationBarsPadding()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xF5111318), Color(0xFF111318))))
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Controlli dedicati Modalita RITRATTO (Apertura f/1.4 - f/8.0 + Focali 1x/2x/3x)
            if (captureMode == CaptureMode.PORTRAIT) {
                PortraitHudControls(
                    aperture = activePortraitAperture,
                    hasTelephoto = hasTelephoto && !isFrontCamera,
                    isFront = isFrontCamera,
                    zoomState = zoomDisplayState,
                    onSelectAperture = {
                        activePortraitAperture = it
                        settings.portraitAperture = it
                        settings.save()
                        vibrate(12)
                    },
                    onSelectFocalZoom = { z ->
                        vibrate(16)
                        animateZoomTo(z)
                    }
                )
            }

            // Controlli dedicati Modalita MACRO (Ingrandimenti 1x/1.5x/2x/3x + Fuoco Manuale diottrie + Luce Macro)
            if (captureMode == CaptureMode.MACRO) {
                MacroHudControls(
                    baseFactor = sensorZoomFactor(macroLensNow()),
                    zoomState = zoomDisplayState,
                    manualFocusEnabled = macroManualFocusEnabled,
                    manualFocusRatio = macroManualFocusRatio,
                    torchOn = isFlashOn,
                    onSelectMacroZoom = { mult ->
                        vibrate(14)
                        animateZoomTo(sensorZoomFactor(macroLensNow()) * mult)
                    },
                    onToggleManualFocus = {
                        macroManualFocusEnabled = !macroManualFocusEnabled
                        applyProParametersToActiveCamera()
                        vibrate(14)
                    },
                    onManualFocusChange = { ratio ->
                        macroManualFocusRatio = ratio
                        if (!macroManualFocusEnabled) macroManualFocusEnabled = true
                        applyProParametersToActiveCamera()
                    },
                    onToggleTorch = {
                        isFlashOn = !isFlashOn
                        try { currentCamera?.cameraControl?.enableTorch(isFlashOn) } catch (_: Exception) {}
                        vibrate(14)
                    }
                )
            }

            // Selettore lenti 0.5x / 1x / 3x (in Foto e Video posteriore)
            if (!isFrontCamera && (captureMode == CaptureMode.PHOTO || captureMode == CaptureMode.VIDEO)) {
                LensButtonsRow(
                    zoomState = zoomDisplayState,
                    hasUltraWide = hasUltraWide || (logicalMode && minZoomRatio < 0.9f),
                    hasTelephoto = hasTelephoto || (logicalMode && maxZoomRatio >= 2.4f),
                    fUw = sensorZoomFactor(LensType.ULTRAWIDE),
                    fW = sensorZoomFactor(LensType.WIDE),
                    fT = sensorZoomFactor(LensType.TELEPHOTO),
                    uwLabel = lensLabel(LensType.ULTRAWIDE),
                    wLabel = lensLabel(LensType.WIDE),
                    tLabel = lensLabel(LensType.TELEPHOTO),
                    onLensClick = { lens ->
                        vibrate(18)
                        animateZoomTo(sensorZoomFactor(lens))
                    }
                )
            }

            // Barra slider zoom logaritmico isolata
            val (zMin, zMax) = zoomBounds()
            ZoomSliderBar(
                zoomState = zoomDisplayState,
                zoomMin = zMin,
                zoomMax = zMax,
                onUserZoom = { userZoom(it) }
            )

            // Selettore 4 Modalita: Foto | Ritratto | Macro | Video
            ModeSelector(
                modes = availableModes,
                selectedMode = captureMode,
                onModeSelected = { changeCaptureMode(it) }
            )

            // Pulsante Otturatore / REC
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier.size(76.dp).clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .border(3.dp, if (captureMode == CaptureMode.PORTRAIT) Color(0xFFFFD54F) else Color.White, CircleShape)
                        .pointerInput(captureMode) {
                            val holdMs = 380L
                            val touchSlop = viewConfiguration.touchSlop
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                var released = false
                                try {
                                    withTimeout(holdMs) {
                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull { it.id == down.id }
                                            if (change == null || !change.pressed) {
                                                released = true
                                                break
                                            }
                                            if ((change.position - down.position).getDistance() > touchSlop) break
                                        }
                                    }
                                } catch (_: PointerEventTimeoutCancellationException) {}

                                if (released) {
                                    if (captureMode == CaptureMode.VIDEO) toggleRecording()
                                    else triggerShutterWithOptionalTimer()
                                    return@awaitEachGesture
                                }

                                if (captureMode == CaptureMode.VIDEO) {
                                    val startedHere = !recordingActive()
                                    if (startedHere) startRecording()
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        val dy = change.positionChange().y
                                        if (dy != 0f) {
                                            userZoom(zoomTargetRef[0] * exp(-dy * 0.0035f))
                                            change.consume()
                                        }
                                    }
                                    if (startedHere) stopRecording()
                                } else {
                                    triggerShutterWithOptionalTimer()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val innerColor = when {
                        isRecording -> Color(0xFFE53935)
                        isProcessingPortrait -> Color(0xFFFFD54F)
                        captureMode == CaptureMode.PORTRAIT -> Color(0xFFFFECB3)
                        captureMode == CaptureMode.MACRO -> Color(0xFFB9F6CA)
                        else -> Color.White
                    }
                    Box(
                        modifier = Modifier.size(if (isRecording) 30.dp else 60.dp)
                            .clip(if (isRecording) RoundedCornerShape(9.dp) else CircleShape)
                            .background(innerColor)
                    )
                }
            }
        }

        if (cameraError != null) {
            Surface(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                color = Color(0xE51B1B22), shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.CameraAlt, null, tint = MaterialTheme.colorScheme.primary)
                    Text("Fotocamera non disponibile", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(cameraError ?: "", color = Color.White.copy(alpha = 0.70f), fontSize = 12.sp, textAlign = TextAlign.Center)
                }
            }
        }

        // Schermata Impostazioni Pro Enorme a 5 Sezioni
        if (showSettings) {
            FullProSettingsScreen(
                settings = settings,
                profile = profile,
                caps = caps,
                selectedRes = selectedRes,
                activeVideoRes = activeVideoRes,
                selectedFps = selectedFps,
                supportedFpsRanges = supportedFpsRanges,
                recordingActive = recordingActive(),
                captureMode = captureMode,
                cameraPlan = cameraPlan,
                activeCameraId = activeCameraId,
                activeSessionFpsRange = activeSessionFpsRange,
                camera2Active = camera2Active,
                logicalMode = logicalMode,
                usesPhysical60 = usesPhysicalSensors60(),
                selectedLens = selectedLens,
                onSelectResolution = { selectResolution(it) },
                onSelectFps = { selectFps(it) },
                onSupportsFps = { supportsFps(it) },
                onProParametersChanged = { applyProParametersToActiveCamera() },
                onCalibrationChanged = { applyDisplayZoom(1f, true) },
                onResetCalibratedFactors = {
                    // torna ai valori del profilo del telefono (0 = rilevamento automatico dall'hardware)
                    TransitionTuning.ultraFactor = TransitionTuning.DEF_ULTRA_FACTOR
                    TransitionTuning.teleFactor = TransitionTuning.DEF_TELE_FACTOR
                    TransitionTuning.save(context)
                    applyDisplayZoom(1f, true)
                },
                onDismiss = {
                    showSettings = false
                    // Se siamo in foto/macro/ritratto e sono cambiate impostazioni ISP/aspect ratio, riallinea
                    if (!recordingActive() && captureMode != CaptureMode.VIDEO) {
                        scope.launch { bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0]) }
                    }
                }
            )
        }
    }
}

// ---- COMPONENTI FOGLIA ISOLATI PER ZERO RICOMPOSIZIONI DURANTE ZOOM 120HZ ----

@Composable
private fun ZoomIndicatorBadge(zoomState: MutableFloatState, modifier: Modifier = Modifier) {
    val z = zoomState.floatValue
    Surface(
        modifier = modifier,
        color = Color(0xB51B1B22),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
    ) {
        Text(
            String.format(Locale.ITALIAN, "%.1fx", z),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun LensButtonsRow(
    zoomState: MutableFloatState,
    hasUltraWide: Boolean,
    hasTelephoto: Boolean,
    fUw: Float,
    fW: Float,
    fT: Float,
    uwLabel: String,
    wLabel: String,
    tLabel: String,
    onLensClick: (LensType) -> Unit
) {
    val z = zoomState.floatValue
    val activeLens = when {
        hasUltraWide && z < sqrt(fUw * fW) -> LensType.ULTRAWIDE
        hasTelephoto && z >= sqrt(fW * fT) -> LensType.TELEPHOTO
        else -> LensType.WIDE
    }
    val visibleLenses = buildList {
        if (hasUltraWide) add(LensType.ULTRAWIDE to uwLabel)
        add(LensType.WIDE to wLabel)
        if (hasTelephoto) add(LensType.TELEPHOTO to tLabel)
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xA51B1B22))
            .border(1.dp, Color.White.copy(alpha = 0.13f), RoundedCornerShape(50))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        visibleLenses.forEach { (lens, label) ->
            val selected = activeLens == lens
            val scale by animateFloatAsState(
                targetValue = if (selected) 1.05f else 1f,
                animationSpec = spring(dampingRatio = 0.80f, stiffness = 400f),
                label = "lensScale"
            )
            Surface(
                modifier = Modifier
                    .size(width = 56.dp, height = 36.dp)
                    .scale(scale)
                    .clip(RoundedCornerShape(50))
                    .clickable { onLensClick(lens) },
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                shape = RoundedCornerShape(50)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        label,
                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
private fun ZoomSliderBar(
    zoomState: MutableFloatState,
    zoomMin: Float,
    zoomMax: Float,
    onUserZoom: (Float) -> Unit
) {
    val z = zoomState.floatValue
    val logarithmicRange = if (zoomMax > zoomMin) ln(zoomMax / zoomMin) else 0f
    val zoomProgress = if (logarithmicRange > 0f) {
        (ln((z / zoomMin).coerceAtLeast(1f)) / logarithmicRange).coerceIn(0f, 1f)
    } else 0f

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text("ZOOM", color = Color.White.copy(alpha = 0.65f), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.width(10.dp))
        Slider(
            value = zoomProgress,
            onValueChange = { progress ->
                if (zoomMax > zoomMin) {
                    onUserZoom(zoomMin * exp(logarithmicRange * progress))
                }
            },
            valueRange = 0f..1f,
            modifier = Modifier.weight(1f).height(30.dp),
            colors = SliderDefaults.colors(
                thumbColor = MaterialTheme.colorScheme.primary,
                activeTrackColor = MaterialTheme.colorScheme.primary,
                inactiveTrackColor = Color.White.copy(alpha = 0.30f)
            )
        )
        Spacer(Modifier.width(8.dp))
        Text(
            String.format(Locale.ITALIAN, "%.1fx", z),
            color = MaterialTheme.colorScheme.primary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

// ---- HUD DEDICATI RITRATTO & MACRO ----

@Composable
private fun PortraitHudControls(
    aperture: Float,
    hasTelephoto: Boolean,
    isFront: Boolean,
    zoomState: MutableFloatState,
    onSelectAperture: (Float) -> Unit,
    onSelectFocalZoom: (Float) -> Unit
) {
    val apertures = listOf(1.4f, 2.0f, 2.8f, 4.0f, 5.6f, 8.0f)
    val currentZoom = zoomState.floatValue
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xB51B1B22))
            .border(1.dp, Color(0xFFFFD54F).copy(alpha = 0.28f), RoundedCornerShape(16.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (!isFront) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
            ) {
                val focals = buildList {
                    add(1.0f to "1x (24mm)")
                    add(2.0f to "2x (50mm)")
                    if (hasTelephoto) add(3.0f to "3x (75mm)")
                }
                focals.forEach { (zVal, title) ->
                    val sel = abs(currentZoom - zVal) < 0.35f
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { onSelectFocalZoom(zVal) },
                        color = if (sel) Color(0xFFFFD54F) else Color(0xFF2B2B35),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            title,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            color = if (sel) Color.Black else Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("BOKEH", color = Color(0xFFFFD54F), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                apertures.forEach { fVal ->
                    val sel = abs(aperture - fVal) < 0.15f
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSelectAperture(fVal) },
                        color = if (sel) Color(0xFFFFD54F) else Color(0xFF2B2B35),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(
                            String.format(Locale.US, "f/%.1f", fVal),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            color = if (sel) Color.Black else Color.White.copy(alpha = 0.85f),
                            fontSize = 10.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MacroHudControls(
    baseFactor: Float,
    zoomState: MutableFloatState,
    manualFocusEnabled: Boolean,
    manualFocusRatio: Float,
    torchOn: Boolean,
    onSelectMacroZoom: (Float) -> Unit,
    onToggleManualFocus: () -> Unit,
    onManualFocusChange: (Float) -> Unit,
    onToggleTorch: () -> Unit
) {
    val curMult = (zoomState.floatValue / baseFactor.coerceAtLeast(0.1f))
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xB51B1B22))
            .border(1.dp, Color(0xFF69F0AE).copy(alpha = 0.30f), RoundedCornerShape(16.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                listOf(1.0f, 1.5f, 2.0f, 3.0f).forEach { mult ->
                    val sel = abs(curMult - mult) < 0.22f
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable { onSelectMacroZoom(mult) },
                        color = if (sel) Color(0xFF69F0AE) else Color(0xFF2B2B35),
                        shape = RoundedCornerShape(50)
                    ) {
                        Text(
                            String.format(Locale.US, "%.1fx", mult),
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            color = if (sel) Color.Black else Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable { onToggleManualFocus() },
                    color = if (manualFocusEnabled) Color(0xFF69F0AE) else Color(0xFF2B2B35),
                    shape = RoundedCornerShape(50)
                ) {
                    Text(
                        if (manualFocusEnabled) "MF" else "AF Macro",
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        color = if (manualFocusEnabled) Color.Black else Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Surface(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onToggleTorch() },
                    color = if (torchOn) Color(0xFFFFD54F) else Color(0xFF2B2B35),
                    shape = CircleShape
                ) {
                    Icon(
                        Icons.Rounded.FlashlightOn,
                        contentDescription = "Luce Macro",
                        tint = if (torchOn) Color.Black else Color.White,
                        modifier = Modifier.padding(5.dp).size(15.dp)
                    )
                }
            }
        }
        if (manualFocusEnabled) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Infinito", color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
                Slider(
                    value = manualFocusRatio,
                    onValueChange = onManualFocusChange,
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f).height(26.dp).padding(horizontal = 6.dp),
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFF69F0AE),
                        activeTrackColor = Color(0xFF69F0AE)
                    )
                )
                Text("2.5 cm", color = Color(0xFF69F0AE), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun PortraitLiveOverlay(
    subjectNorm: PointF,
    aperture: Float,
    blurStrength: Float
) {
    val apertureNorm = ((16f - aperture.coerceIn(1.4f, 16f)) / (16f - 1.4f)).coerceIn(0f, 1f)
    val vignetteAlpha = (0.12f + apertureNorm * blurStrength * 0.34f).coerceIn(0.08f, 0.48f)

    Canvas(Modifier.fillMaxSize()) {
        val cx = subjectNorm.x * size.width
        val cy = subjectNorm.y * size.height
        val radius = maxOf(size.width, size.height) * 0.78f

        // Sfocatura/vignettatura ottica progressiva intorno al soggetto
        drawCircle(
            brush = Brush.radialGradient(
                0.0f to Color.Transparent,
                0.34f to Color.Transparent,
                0.75f to Color(0xFF0A0A10).copy(alpha = vignetteAlpha * 0.55f),
                1.0f to Color(0xFF0A0A10).copy(alpha = vignetteAlpha),
                center = Offset(cx, cy),
                radius = radius
            ),
            radius = radius,
            center = Offset(cx, cy)
        )

        // Mirino soggetto ritratto
        val boxW = 148.dp.toPx()
        val boxH = 182.dp.toPx()
        drawRoundRect(
            color = Color(0xFFFFD54F).copy(alpha = 0.65f),
            topLeft = Offset(cx - boxW / 2f, cy - boxH / 2f),
            size = Size(boxW, boxH),
            cornerRadius = CornerRadius(24.dp.toPx(), 24.dp.toPx()),
            style = Stroke(width = 1.5.dp.toPx())
        )
    }
}

@Composable
private fun CompositionGridOverlay(gridStyle: GridStyle) {
    if (gridStyle == GridStyle.NONE) return
    Canvas(Modifier.fillMaxSize()) {
        val line = Color.White.copy(alpha = 0.34f)
        val stroke = 1.dp.toPx()
        when (gridStyle) {
            GridStyle.THIRDS -> {
                drawLine(line, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), stroke)
                drawLine(line, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), stroke)
                drawLine(line, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), stroke)
                drawLine(line, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), stroke)
            }
            GridStyle.FOUR_BY_FOUR -> {
                for (i in 1..3) {
                    val x = size.width * i / 4f
                    val y = size.height * i / 4f
                    drawLine(line, Offset(x, 0f), Offset(x, size.height), stroke)
                    drawLine(line, Offset(0f, y), Offset(size.width, y), stroke)
                }
            }
            GridStyle.GOLDEN -> {
                val phi1 = 0.382f
                val phi2 = 0.618f
                drawLine(line, Offset(size.width * phi1, 0f), Offset(size.width * phi1, size.height), stroke)
                drawLine(line, Offset(size.width * phi2, 0f), Offset(size.width * phi2, size.height), stroke)
                drawLine(line, Offset(0f, size.height * phi1), Offset(size.width, size.height * phi1), stroke)
                drawLine(line, Offset(0f, size.height * phi2), Offset(size.width, size.height * phi2), stroke)
            }
            GridStyle.DIAGONALS -> {
                drawLine(line, Offset(0f, 0f), Offset(size.width, size.height), stroke)
                drawLine(line, Offset(size.width, 0f), Offset(0f, size.height), stroke)
            }
            GridStyle.NONE -> Unit
        }
    }
}

@Composable
private fun HorizonLevelOverlay(rollDegrees: Float) {
    val isLevel = abs(rollDegrees) < 1.3f
    val color = if (isLevel) Color(0xFF69F0AE) else Color.White.copy(alpha = 0.55f)
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier.rotate(-rollDegrees.coerceIn(-45f, 45f)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(26.dp)
        ) {
            Box(Modifier.width(34.dp).height(1.5.dp).background(color))
            Box(Modifier.size(6.dp).clip(CircleShape).background(color))
            Box(Modifier.width(34.dp).height(1.5.dp).background(color))
        }
    }
}

@Composable
private fun QuickEvSideHud(
    evValue: Float,
    onEvChange: (Float) -> Unit,
    onEvFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        color = Color(0x991B1B22),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(Icons.Rounded.Exposure, null, tint = Color(0xFFFFD54F), modifier = Modifier.size(16.dp))
            Text(
                String.format(Locale.US, "%+.1f", evValue),
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(1.5f, 0.7f, 0.0f, -0.7f, -1.5f).forEach { preset ->
                    val active = abs(evValue - preset) < 0.35f
                    Box(
                        modifier = Modifier
                            .size(width = 28.dp, height = 18.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (active) Color(0xFFFFD54F) else Color.White.copy(alpha = 0.12f))
                            .clickable {
                                onEvChange(preset)
                                onEvFinished()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            if (preset == 0f) "0" else String.format(Locale.US, "%+.0f", preset),
                            color = if (active) Color.Black else Color.White,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

/** Rilevazione veloce dei bordi a fuoco (Sobel su piano Y) per Focus Peaking Macro. */
private fun computeFocusPeaking(image: ImageProxy, onResult: (List<Offset>) -> Unit) {
    try {
        val plane = image.planes[0]
        val buf = plane.buffer
        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        val step = (maxOf(w, h) / 72).coerceAtLeast(4)
        val points = ArrayList<Offset>(180)
        val rot = image.imageInfo.rotationDegrees

        for (y in step until h - step step step) {
            val rowAbove = (y - 1) * rowStride
            val rowCurr = y * rowStride
            val rowBelow = (y + 1) * rowStride
            for (x in step until w - step step step) {
                if (rowBelow + x + 1 >= buf.limit()) break
                val l = buf.get(rowCurr + x - 1).toInt() and 0xFF
                val r = buf.get(rowCurr + x + 1).toInt() and 0xFF
                val u = buf.get(rowAbove + x).toInt() and 0xFF
                val d = buf.get(rowBelow + x).toInt() and 0xFF
                val grad = abs(r - l) + abs(d - u)
                if (grad > 95) {
                    val nx = x.toFloat() / w
                    val ny = y.toFloat() / h
                    val mapped = when (rot) {
                        90 -> Offset(1f - ny, nx)
                        270 -> Offset(ny, 1f - nx)
                        180 -> Offset(1f - nx, 1f - ny)
                        else -> Offset(nx, ny)
                    }
                    points.add(mapped)
                    if (points.size >= 220) break
                }
            }
            if (points.size >= 220) break
        }
        runOnMain { onResult(points) }
    } catch (_: Exception) {
    } finally {
        image.close()
    }
}

@Composable
private fun RoundIconButton(
    icon: ImageVector,
    description: String,
    selected: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color(0xA51B1B22),
        shape = CircleShape,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(40.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
                modifier = Modifier.size(19.dp)
            )
        }
    }
}

@Composable
private fun ModeSelector(modes: List<CaptureMode>, selectedMode: CaptureMode, onModeSelected: (CaptureMode) -> Unit) {
    Surface(
        color = Color(0xC81B1B22),
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
    ) {
        Row(modifier = Modifier.padding(4.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            modes.forEach { mode ->
                val icon = when (mode) {
                    CaptureMode.PHOTO -> Icons.Rounded.PhotoCamera
                    CaptureMode.PORTRAIT -> Icons.Rounded.Portrait
                    CaptureMode.MACRO -> Icons.Rounded.CenterFocusStrong
                    CaptureMode.VIDEO -> Icons.Rounded.Videocam
                }
                ModeOption(
                    label = mode.label,
                    icon = icon,
                    selected = selectedMode == mode,
                    onClick = { onModeSelected(mode) }
                )
            }
        }
    }
}

@Composable
private fun ModeOption(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier.clip(RoundedCornerShape(50)).clickable(onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
        shape = RoundedCornerShape(50)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                icon,
                null,
                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White.copy(alpha = 0.72f),
                modifier = Modifier.size(14.dp)
            )
            Text(
                label,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White.copy(alpha = 0.84f),
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
            )
        }
    }
}

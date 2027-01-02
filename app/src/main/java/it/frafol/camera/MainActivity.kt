package it.frafol.camera

import it.frafol.camera.tuning.TuningMath
import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.ContentUris
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.graphics.Bitmap
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.TotalCaptureResult
import android.media.MediaActionSound
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.util.Range
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.lifecycleScope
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
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.Spring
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
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.unit.Dp
import androidx.compose.runtime.State
import androidx.compose.runtime.NonSkippableComposable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.MutableIntState
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Exposure
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.NightsStay
import androidx.compose.material.icons.rounded.PanoramaPhotosphere
import androidx.compose.material.icons.rounded.Portrait
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.Landscape
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.Button
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.collectAsState
import kotlinx.coroutines.isActive
import androidx.compose.material.icons.rounded.BurstMode
import androidx.compose.material.icons.rounded.CropSquare
import androidx.compose.material.icons.rounded.DocumentScanner
import androidx.compose.material.icons.rounded.HdrOn
import androidx.compose.material.icons.rounded.Timelapse
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.SlowMotionVideo
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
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
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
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
import androidx.compose.ui.text.style.TextOverflow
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.supervisorScope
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class VideoRes(private val labelKey: String) {
    UHD_4K("4K UHD"),
    FHD_1080("1080p FHD"),
    HD_720("720p HD");

    // Computed, not stored in the enum constructor: CameraX Quality's static
    // initializer builds android.util.Size values, so holding Quality here
    // made merely loading VideoRes (config registry, live settings, LOG size
    // math) fail in JVM unit tests against the Android stub jar. The mapping
    // is resolved only when a recording actually asks for it, on device.
    val quality: Quality
        get() = when (this) {
            UHD_4K -> Quality.UHD
            FHD_1080 -> Quality.FHD
            HD_720 -> Quality.HD
        }
    val label: String get() = tr(labelKey)
}

enum class TargetFps(private val labelKey: String, val value: Int?) {
    FPS_30("30 FPS", 30),
    FPS_60("60 FPS", 60),
    AUTO("Auto", null);
    val label: String get() = tr(labelKey)
}

/**
 * [priority] decides which modes stay in the mode bar when there are more than [MAX_INLINE_MODES]:
 * the lowest values stay, the others go into the "More" menu. The enum order is the display order.
 */
enum class CaptureMode(private val labelKey: String, val priority: Int) {
    PHOTO("Photo", 0),
    PORTRAIT("Portrait", 1),
    PRO("Pro", 11),
    NIGHT("Night", 4),
    MACRO("Macro", 5),
    VIDEO("Video", 2),
    // Horizon Lock lives in the "More" (overflow) menu like Dual: it must
    // not take an inline slot from the everyday modes (Night) in the bar.
    HORIZON_LOCK("Horizon Lock", 15),
    DUAL_RECORDING("Dual", 14),
    LIVE("Live", 12),
    SQUARE("Square", 6),
    HDR("HDR", 7),
    BURST("Burst", 8),
    LONG_EXPOSURE("Long exposure", 9),
    DOCUMENT("Document", 10),
    STARS("Stars", 13),
    // Photosphere lives in the overflow menu, appears in the bar only when selected.
    PHOTOSPHERE("Photosphere", 16),
    // Timelapse lives in the overflow menu, appears in the bar only when selected.
    TIMELAPSE("Timelapse", 17),
    // Slow motion lives in the overflow menu, appears in the bar only when selected.
    SLOW_MOTION("Slow motion", 18),
    // Cinematic lives in the overflow menu, appears in the bar only when selected.
    CINEMATIC("Cinematic", 19);
    val label: String get() = tr(labelKey)

    /** Modes that take several frames (flash and full-resolution capture are not used for them). */
    val usesFrameBurst: Boolean get() = this == NIGHT || this == BURST || this == HDR || this == LONG_EXPOSURE

    /** Modes handled by [ExtraModes] instead of the standard photo pipeline. */
    val isExtraMode: Boolean get() = this == SQUARE || this == HDR || this == BURST || this == LONG_EXPOSURE || this == DOCUMENT

    /** Video recording modes: Video, Horizon Lock and Dual share the REC shutter, audio and video settings. */
    val isVideoLike: Boolean get() = this == VIDEO || this == HORIZON_LOCK ||
        this == DUAL_RECORDING || this == TIMELAPSE || this == SLOW_MOTION || this == CINEMATIC
}

/** Max number of modes shown directly in the mode bar; with more modes the rest goes under "More". */
private const val MAX_INLINE_MODES = 4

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

class MainActivity : ComponentActivity() {
    var onVolumeKeyAction: ((Boolean) -> Boolean)? = null

    override fun onResume() {
        super.onResume()
        requestHighRefreshRate()
        UpdateChecker.installPendingIfAllowed(this)
        handleUpdateNotificationIntent(intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureConfigIntent(intent)
        handleUpdateNotificationIntent(intent)
    }

    private fun captureConfigIntent(intent: android.content.Intent?) {
        if (intent?.action == android.content.Intent.ACTION_VIEW && intent.data != null) {
            it.frafol.camera.config.ConfigIntents.pendingUri = intent.data
        }
    }

    private fun handleUpdateNotificationIntent(intent: android.content.Intent?) {
        if (intent?.action != UpdateCheckWorker.ACTION_OPEN_UPDATES) return
        intent.action = null
        UpdateUi.check(this, lifecycleScope, manual = true)
    }

    /**
     * Asks the system for the panel's highest refresh rate at the current resolution (e.g. 120 Hz). Without a
     * request Android may drop to 60 Hz (or lower) whenever the content looks "low rate", which is what happened
     * in Settings with a 30/60 fps camera preview running underneath.
     */
    private fun requestHighRefreshRate() {
        try {
            @Suppress("DEPRECATION")
            val d = if (Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay
            if (d != null) {
                val cur = d.mode
                val best = d.supportedModes
                    .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
                    .maxByOrNull { it.refreshRate }
                if (best != null) {
                    val lp = window.attributes
                    lp.preferredDisplayModeId = best.modeId
                    lp.preferredRefreshRate = best.refreshRate
                    window.attributes = lp
                }
            }
            if (Build.VERSION.SDK_INT >= 35) {
                window.decorView.requestedFrameRate = android.view.View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
        } catch (_: Throwable) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.BLACK
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        // Wide color gamut window (Display P3) so vivid colors are not clipped to sRGB on capable screens
        if (resources.configuration.isScreenWideColorGamut) {
            window.colorMode = android.content.pm.ActivityInfo.COLOR_MODE_WIDE_COLOR_GAMUT
        }

        I18n.init(this)
        UiScaleState.ensureLoaded(this)
        captureConfigIntent(intent)
        requestHighRefreshRate()

        setContent {
            CameraTheme {
                AppRoot(registerVolumeHandler = { handler -> onVolumeKeyAction = handler })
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

/** Shows the first-run Setup once, then the camera. */
@Composable
fun AppRoot(registerVolumeHandler: (((Boolean) -> Boolean)?) -> Unit = {}) {
    val context = LocalContext.current
    var setupDone by remember { mutableStateOf(I18n.isSetupDone(context)) }
    val darkTheme = isSystemInDarkTheme()
    val view = LocalView.current
    // Update check at startup: it only shows the "update available" screen, it never installs by itself
    val updateScope = rememberCoroutineScope()
    LaunchedEffect(setupDone) { if (setupDone) UpdateUi.autoCheck(context, updateScope) }
    SideEffect {
        val window = (context as? android.app.Activity)?.window ?: return@SideEffect
        // Setup follows the phone's light/dark theme, so status bar icons must follow it too.
        WindowInsetsControllerCompat(window, view).isAppearanceLightStatusBars = !setupDone && !darkTheme
    }
    AnimatedContent(
        targetState = setupDone,
        transitionSpec = {
            (fadeIn(tween(450)) + scaleIn(initialScale = 0.96f, animationSpec = tween(450))) togetherWith
                (fadeOut(tween(250)) + scaleOut(targetScale = 1.04f, animationSpec = tween(250)))
        },
        label = "appRoot"
    ) { done ->
        if (!done) {
            SetupScreen(onFinished = { I18n.setSetupDone(context, true); setupDone = true })
        } else {
            CameraOverlayTheme {
                CameraScreen(registerVolumeHandler = registerVolumeHandler)
                UpdateDialogHost()
            }
        }
    }
}

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun CameraScreen(registerVolumeHandler: (((Boolean) -> Boolean)?) -> Unit = {}) {
    val requestedPermissions = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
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
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.padding(28.dp)
            ) {
                Icon(Icons.Rounded.CameraAlt, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(54.dp))
                Text(tr("Camera"), color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.headlineMedium)
                Text(
                    tr("Allow camera and microphone access. Notifications show when photo processing continues in the background."),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium
                )
                Button(onClick = { permissionsState.launchMultiplePermissionRequest() }) {
                    Text(tr("Grant permissions"))
                }
            }
        }
    }
}

private data class LatestMediaCandidate(
    val media: CapturedMedia,
    val policy: LatestMediaPolicy.Candidate
)

/**
 * Latest published item this app saved in one MediaStore collection.
 * Pending rows (still recording/rendering/composing), trashed rows, empty
 * files and sidecars (DNG) are excluded in SQL and again by policy.
 */
private fun queryLatestCameraMedia(
    context: Context,
    collection: android.net.Uri,
    isVideo: Boolean,
    relativePath: String,
    mimeType: String,
    fallbackLabel: String
): LatestMediaCandidate? {
    val projection = mutableListOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.MediaColumns.DATE_MODIFIED,
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.MIME_TYPE
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        projection += MediaStore.MediaColumns.IS_PENDING
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        projection += MediaStore.MediaColumns.IS_TRASHED
    }
    val selectionParts = mutableListOf<String>()
    val args = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        selectionParts += "(${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR " +
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?)"
        args += "$relativePath/"
        args += "$relativePath/%"
        selectionParts += "${MediaStore.MediaColumns.IS_PENDING} = 0"
    } else {
        selectionParts += "${MediaStore.MediaColumns.DATA} LIKE ?"
        args += "%/$relativePath/%"
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        selectionParts += "${MediaStore.MediaColumns.IS_TRASHED} = 0"
    }
    selectionParts += "${MediaStore.MediaColumns.MIME_TYPE} = ?"
    args += mimeType
    selectionParts += "${MediaStore.MediaColumns.SIZE} > 0"
    return try {
        context.contentResolver.query(
            collection,
            projection.toTypedArray(),
            selectionParts.joinToString(" AND "),
            args.toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC, " +
                "${MediaStore.MediaColumns.DATE_MODIFIED} DESC, " +
                "${MediaStore.MediaColumns._ID} DESC"
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            fun longColumn(name: String): Long {
                val index = cursor.getColumnIndex(name)
                return if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else 0L
            }
            fun intColumn(name: String): Int {
                val index = cursor.getColumnIndex(name)
                return if (index >= 0 && !cursor.isNull(index)) cursor.getInt(index) else 0
            }
            fun stringColumn(name: String): String? {
                val index = cursor.getColumnIndex(name)
                return if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
            }
            val id = longColumn(MediaStore.MediaColumns._ID)
            val policy = LatestMediaPolicy.Candidate(
                isVideo = isVideo,
                dateAddedSeconds = longColumn(MediaStore.MediaColumns.DATE_ADDED),
                dateModifiedSeconds = longColumn(MediaStore.MediaColumns.DATE_MODIFIED),
                id = id,
                sizeBytes = longColumn(MediaStore.MediaColumns.SIZE),
                mimeType = stringColumn(MediaStore.MediaColumns.MIME_TYPE),
                pending = intColumn(MediaStore.MediaColumns.IS_PENDING) != 0,
                trashed = intColumn(MediaStore.MediaColumns.IS_TRASHED) != 0
            )
            if (!LatestMediaPolicy.eligible(policy)) return@use null
            val name = stringColumn(MediaStore.MediaColumns.DISPLAY_NAME).orEmpty()
            LatestMediaCandidate(
                media = CapturedMedia(
                    uri = ContentUris.withAppendedId(collection, id),
                    isVideo = isVideo,
                    label = name.ifBlank { tr(fallbackLabel) },
                    savedAtMs = policy.savedAtMs
                ),
                policy = policy
            )
        }
    } catch (_: Exception) {
        null
    }
}

/** Startup dock item: newest published app photo or video, whichever is later. */
private fun findLatestCameraMedia(context: Context): CapturedMedia? {
    val photo = queryLatestCameraMedia(
        context,
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        isVideo = false,
        relativePath = "Pictures/Camera",
        mimeType = "image/jpeg",
        fallbackLabel = "Photo saved to Gallery"
    )
    val video = queryLatestCameraMedia(
        context,
        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        isVideo = true,
        relativePath = "Movies/Camera",
        mimeType = "video/mp4",
        fallbackLabel = "Video saved to Gallery"
    )
    return when {
        photo == null -> video?.media
        video == null -> photo.media
        LatestMediaPolicy.isNewer(video.policy, photo.policy) -> video.media
        else -> photo.media
    }
}

/**
 * A just-saved item may enter the dock only once it is published and is the
 * real photo/video (not the DNG half of RAW+JPEG, not a pending render).
 */
private fun isPublishedDockMedia(context: Context, media: CapturedMedia): Boolean {
    val uri = media.uri ?: return false
    if (uri == android.net.Uri.EMPTY) return false
    val projection = mutableListOf(
        MediaStore.MediaColumns.SIZE,
        MediaStore.MediaColumns.MIME_TYPE
    )
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        projection += MediaStore.MediaColumns.IS_PENDING
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        projection += MediaStore.MediaColumns.IS_TRASHED
    }
    return try {
        context.contentResolver.query(uri, projection.toTypedArray(), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                fun longColumn(name: String): Long {
                    val index = cursor.getColumnIndex(name)
                    return if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else 0L
                }
                fun stringColumn(name: String): String? {
                    val index = cursor.getColumnIndex(name)
                    return if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
                }
                LatestMediaPolicy.eligible(
                    LatestMediaPolicy.Candidate(
                        isVideo = media.isVideo,
                        dateAddedSeconds = 0L,
                        dateModifiedSeconds = 0L,
                        id = 0L,
                        sizeBytes = longColumn(MediaStore.MediaColumns.SIZE),
                        mimeType = stringColumn(MediaStore.MediaColumns.MIME_TYPE)
                            ?: context.contentResolver.getType(uri),
                        pending = longColumn(MediaStore.MediaColumns.IS_PENDING) != 0L,
                        trashed = longColumn(MediaStore.MediaColumns.IS_TRASHED) != 0L
                    )
                )
            } ?: false
    } catch (_: Exception) {
        false
    }
}

private fun mapQrHitToPreview(
    hit: QrScanner.Hit,
    frameWidth: Int,
    frameHeight: Int,
    rotationDegrees: Int,
    previewAspect: Float,
    mirrorHorizontally: Boolean
): QrScanner.Hit {
    val rotatedWidth = if (rotationDegrees == 90 || rotationDegrees == 270) frameHeight else frameWidth
    val rotatedHeight = if (rotationDegrees == 90 || rotationDegrees == 270) frameWidth else frameHeight
    if (rotatedWidth <= 0 || rotatedHeight <= 0 || previewAspect <= 0f) return hit
    var cx = hit.cx
    var cy = hit.cy
    val frameAspect = rotatedWidth.toFloat() / rotatedHeight
    if (frameAspect > previewAspect) {
        val visibleWidth = (previewAspect / frameAspect).coerceIn(0f, 1f)
        cx = (cx - (1f - visibleWidth) / 2f) / visibleWidth.coerceAtLeast(0.001f)
    } else {
        val visibleHeight = (frameAspect / previewAspect).coerceIn(0f, 1f)
        cy = (cy - (1f - visibleHeight) / 2f) / visibleHeight.coerceAtLeast(0.001f)
    }
    if (mirrorHorizontally) cx = 1f - cx
    return hit.copy(cx = cx.coerceIn(0.05f, 0.95f), cy = cy.coerceIn(0.05f, 0.95f))
}

private fun stableOrientationBucket(orientation: Int): Int? {
    val angle = ((orientation % 360) + 360) % 360
    val bucket = when (angle) {
        in 45..134 -> Surface.ROTATION_270
        in 135..224 -> Surface.ROTATION_180
        in 225..314 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }
    val safelyInsideBucket = when (bucket) {
        Surface.ROTATION_0 -> angle <= 33 || angle >= 327
        Surface.ROTATION_270 -> angle in 57..123
        Surface.ROTATION_180 -> angle in 147..213
        Surface.ROTATION_90 -> angle in 237..303
        else -> false
    }
    return bucket.takeIf { safelyInsideBucket }
}

private fun orientationReferenceDegrees(rotation: Int): Float = when (rotation) {
    Surface.ROTATION_90 -> 270f
    Surface.ROTATION_180 -> 180f
    Surface.ROTATION_270 -> 90f
    else -> 0f
}

private fun normalizeAngleDegrees(angle: Float): Float = ((angle + 540f) % 360f) - 180f


/**
 * State and actions shared by the split [CameraInterface] UI sections.
 * Snapshot-state fields point at the exact states owned by CameraInterface;
 * plain fields and action references are refreshed before the UI is composed.
 * Passing this one holder keeps every section lambda capture list small
 * instead of recreating the 181-capture lambda that failed dex verification.
 */
private class CameraInterfaceUiState {
    lateinit var levelReferenceDegreesState: MutableFloatState
    lateinit var currentCameraState: MutableState<Camera?>
    lateinit var imageCaptureState: MutableState<ImageCapture?>
    lateinit var isRecordingState: MutableState<Boolean>
    lateinit var isProcessingPortraitState: MutableState<Boolean>
    lateinit var portraitNativeState: MutableState<Boolean?>
    lateinit var nightSourceState: MutableState<NightSource?>
    lateinit var isProcessingNightState: MutableState<Boolean>
    lateinit var nightProcessingState: MutableState<Boolean>
    lateinit var nightShotState: MutableIntState
    lateinit var nightTotalState: MutableIntState
    lateinit var showPhotoProcessingDetailsState: MutableState<Boolean>
    lateinit var shutterTickState: MutableIntState
    lateinit var rippleTickState: MutableIntState
    lateinit var shutterPressedState: MutableState<Boolean>
    lateinit var flipTurnsState: MutableIntState
    lateinit var capturedMediaState: MutableState<CapturedMedia?>
    lateinit var lastMediaState: MutableState<CapturedMedia?>
    lateinit var qrHitState: MutableState<QrScanner.Hit?>
    lateinit var qrShownState: MutableState<QrScanner.Hit?>
    lateinit var qrDialogTextState: MutableState<String?>
    lateinit var countdownRemainingState: MutableIntState
    lateinit var selectedResState: MutableState<VideoRes>
    lateinit var activeVideoResState: MutableState<VideoRes>
    lateinit var selectedFpsState: MutableState<TargetFps>
    lateinit var captureModeState: MutableState<CaptureMode>
    lateinit var frontFlashActiveState: MutableState<Boolean>
    lateinit var activePortraitApertureState: MutableFloatState
    lateinit var portraitSubjectNormState: MutableState<PointF>
    lateinit var macroManualFocusEnabledState: MutableState<Boolean>
    lateinit var macroManualFocusRatioState: MutableFloatState
    lateinit var peakingPointsState: MutableState<List<Offset>>
    lateinit var cameraPlanState: MutableState<BackCameraPlan>
    lateinit var selectedLensState: MutableState<LensType>
    lateinit var selectedLensIdState: MutableState<String?>
    lateinit var isFrontCameraState: MutableState<Boolean>
    lateinit var liveSettingsState: MutableState<LiveStreamSettings>
    lateinit var isFlashOnState: MutableState<Boolean>
    lateinit var activeHasFlashState: MutableState<Boolean?>
    lateinit var showSettingsState: MutableState<Boolean>
    lateinit var showConfigsState: MutableState<Boolean>
    lateinit var pendingConfigTextState: MutableState<String?>
    lateinit var showModesPageState: MutableState<Boolean>
    lateinit var proRangesState: MutableState<ProRanges>
    lateinit var isSwitchingLensState: MutableState<Boolean>
    lateinit var cameraErrorState: MutableState<String?>
    lateinit var supportedFpsRangesState: MutableState<Set<Range<Int>>>
    lateinit var activeFpsLabelState: MutableState<String>
    lateinit var activeCameraIdState: MutableState<String?>
    lateinit var activeSessionFpsRangeState: MutableState<Range<Int>?>
    lateinit var rejectedLive60ConfigurationsState: MutableState<Set<String>>
    lateinit var rejectedVideo60ConfigurationsState: MutableState<Set<String>>
    lateinit var measuredSessionFpsState: MutableState<Float>
    lateinit var showLiveConnectionPickerState: MutableState<Boolean>
    lateinit var micChooserOptionsState: MutableState<List<MicOption>?>
    lateinit var micChooserSelectedIdState: MutableIntState
    lateinit var micChoiceBypassState: MutableState<Boolean>
    lateinit var showUsbTutorialState: MutableState<Boolean>
    lateinit var usbTutorialStepState: MutableIntState
    lateinit var camera2ActiveState: MutableState<Boolean>
    lateinit var camera2TextureState: MutableState<SurfaceTexture?>
    lateinit var camera2SurfaceState: MutableState<Surface?>
    lateinit var camera2LogSurfaceState: MutableState<Surface?>
    lateinit var camera2PreviewGenerationState: MutableIntState
    lateinit var recordingStartTimeState: MutableLongState
    lateinit var dualActiveState: MutableState<Boolean>
    lateinit var timelapseRecordingState: MutableState<Boolean>
    lateinit var timelapseFramesState: MutableLongState
    lateinit var timelapseElapsedSecondsState: MutableLongState
    lateinit var timelapseDimmedState: MutableState<Boolean>
    lateinit var slowMotionRecordingState: MutableState<Boolean>
    lateinit var slowNativeForActiveLensState: MutableState<Boolean>
    lateinit var cinematicStatsState: MutableState<CinematicStats>
    lateinit var cinematicDebugViewState: MutableIntState
    lateinit var cinematicEngine: CinematicMaskEngine
    lateinit var dualMainIsFrontState: MutableState<Boolean>
    lateinit var isActivelyZoomingState: MutableState<Boolean>
    lateinit var previewOriginState: MutableState<Offset>
    lateinit var focusPositionState: MutableState<Offset?>
    lateinit var focusMarkerVisibleState: MutableState<Boolean>
    lateinit var focusMarkerSuccessState: MutableState<Boolean>
    lateinit var rollDegrees: MutableFloatState
    lateinit var photoProcessingState: State<PhotoProcessingSnapshot>
    lateinit var liveStatusState: State<LiveStreamStatus>
    lateinit var horizonRollState: MutableFloatState
    lateinit var zoomDisplayState: MutableFloatState
    lateinit var context: Context
    var compactUiWidth: Dp = 0.dp
    var uiSideInset: Dp = 0.dp
    var uiRotationDegrees: Float = 0f
    lateinit var lifecycleOwner: androidx.lifecycle.LifecycleOwner
    lateinit var scope: CoroutineScope
    lateinit var profile: DeviceProfile
    lateinit var settings: CameraSettingsState
    lateinit var camera2ViewHolder: Array<TextureView?>
    lateinit var photosphereSession: PhotosphereSession
    lateinit var caps: DeviceCapabilities
    lateinit var availableModes: List<CaptureMode>
    lateinit var liveController: LiveStreamController
    var logicalMode: Boolean = false
    lateinit var pro: ProControls
    lateinit var tuningStore: it.frafol.camera.tuning.ImageTuningStore
    lateinit var camera2Engine: Camera2VideoEngine
    lateinit var dualEngine: DualCameraEngine
    lateinit var zoomTargetRef: FloatArray
    lateinit var springCurrentLog: FloatArray
    lateinit var springTargetLog: FloatArray
    lateinit var previewView: PreviewView
    var starsMode: Boolean = false
    var previewAspect: Float = 1f
    lateinit var evAppliedRef: FloatArray
    lateinit var macroLensNow: () -> LensType
    lateinit var usesPhysicalSensorsVideo: (Int?) -> Boolean
    lateinit var facingSupportsVideoColorProfile: (Boolean) -> Boolean
    lateinit var recordingActive: () -> Boolean
    lateinit var realignVideoStateFromSettings: () -> Unit
    lateinit var sensorZoomFactor: (LensType) -> Float
    lateinit var activePhysicalFactor: () -> Float
    lateinit var vibrate: (Long?) -> Unit
    lateinit var zoomBounds: () -> Pair<Float, Float>
    lateinit var applyDisplayZoom: (Float, Boolean) -> Unit
    lateinit var switchLens: (LensType, Float, String?) -> Unit
    lateinit var effectiveLenses: () -> List<CameraLens>
    lateinit var pushZoom: (Float, Boolean) -> Unit
    lateinit var userZoom: (Float) -> Unit
    lateinit var onZoomGestureFinished: () -> Unit
    lateinit var animateZoomTo: (Float) -> Unit
    lateinit var onLensChipClick: (CameraLens) -> Unit
    lateinit var cancelPendingLensSwitch: () -> Unit
    lateinit var uwAlternativeFailedState: MutableState<Boolean>
    lateinit var uwAlternativeFailureReasonState: MutableState<String?>
    lateinit var adaptiveActiveState: MutableState<Boolean>
    lateinit var adaptiveStatusState: MutableState<String?>
    lateinit var adaptiveFallbackStatusForMode: () -> String?
    lateinit var adaptiveRuntimeRetryGate: AdaptiveRuntimeRetryGate
    lateinit var adaptiveSessionDisabledRef: BooleanArray
    lateinit var applyProParametersToActiveCamera: () -> Unit
    lateinit var evBounds: () -> Pair<Float, Float>
    lateinit var applyEvOnly: () -> Unit
    lateinit var setExposure: (Float) -> Unit
    lateinit var nudgeExposure: (Float) -> Unit
    lateinit var supportsFps: (Int) -> Boolean
    lateinit var bindCameraForLens: suspend (LensType, Boolean, Float, String?, Boolean) -> Unit
    lateinit var rebindIfNotRecording: () -> Unit
    lateinit var startRecording: () -> Unit
    lateinit var cancelCountdown: () -> Unit
    lateinit var finishPhotosphere: () -> Unit
    lateinit var capturePhotosphereFrame: (Int) -> Unit
    lateinit var triggerShutterWithOptionalTimer: () -> Unit
    lateinit var stopRecording: () -> Job
    lateinit var toggleRecording: () -> Unit
    lateinit var changeCaptureMode: (CaptureMode) -> Unit
    lateinit var requestCaptureMode: (CaptureMode) -> Unit
    lateinit var selectLiveConnectionMode: (LiveConnectionMode) -> Unit
    lateinit var selectFps: (TargetFps) -> Unit
    lateinit var cancelPhotosphere: () -> Unit
    lateinit var selectResolution: (VideoRes) -> Unit
    lateinit var focusAt: (Offset) -> Unit
}

@SuppressLint("MissingPermission")
@Composable
fun CameraInterface(registerVolumeHandler: (((Boolean) -> Boolean)?) -> Unit = {}) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    @Suppress("DEPRECATION")
    val displayRotation = (context as? Activity)?.windowManager?.defaultDisplay?.rotation ?: Surface.ROTATION_0
    var deviceRotation by remember { mutableIntStateOf(Surface.ROTATION_0) }
    // Stars and Horizon Lock lock rotation entirely (see the captureMode
    // effect below): in Stars pointing the phone up makes the physical
    // orientation ambiguous and a bucket flip would remap the sky; in Horizon
    // Lock a bucket flip rotated the whole camera view into landscape instead
    // of letting the counter-rotation handle the roll (1.8.0 field report).
    val modeRotationLock = remember { mutableStateOf(false) }
    val rollDegrees = remember { mutableFloatStateOf(0f) }
    val levelReferenceDegreesState = remember { mutableFloatStateOf(0f) }
    var levelReferenceDegrees by levelReferenceDegreesState
    DisposableEffect(context) {
        var pendingRotation: Int? = null
        var pendingSinceMs = 0L
        val orientationListener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (modeRotationLock.value) {
                    rollDegrees.floatValue = 0f
                    pendingRotation = null
                    return
                }
                if (orientation == ORIENTATION_UNKNOWN) {
                    // A phone lying face-up has no meaningful in-plane gravity; keep the level
                    // centered instead of leaving the last tilt frozen on screen.
                    rollDegrees.floatValue = 0f
                    pendingRotation = null
                    return
                }
                val angle = ((orientation % 360) + 360) % 360
                val nextRotation = stableOrientationBucket(orientation)
                // Rebase the level as soon as the physical pose is safely inside a new
                // orientation bucket. Icon rotation keeps its separate debounce below.
                if (nextRotation != null) {
                    levelReferenceDegrees = orientationReferenceDegrees(nextRotation)
                }
                val targetRoll = normalizeAngleDegrees(angle - levelReferenceDegrees)
                val delta = normalizeAngleDegrees(targetRoll - rollDegrees.floatValue)
                rollDegrees.floatValue += delta * 0.22f

                if (nextRotation == null || nextRotation == deviceRotation) {
                    pendingRotation = null
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (pendingRotation != nextRotation) {
                    pendingRotation = nextRotation
                    pendingSinceMs = now
                } else if (now - pendingSinceMs >= 180L) {
                    deviceRotation = nextRotation
                    AppLog.i("Horizon", "orientation=$angle°, baseline=${levelReferenceDegrees.toInt()}°")
                    pendingRotation = null
                }
            }
        }
        // Keep the sensor on only while the activity is in the foreground.
        val owner = context as? androidx.lifecycle.LifecycleOwner
        val sensorObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) orientationListener.enable()
            else if (event == Lifecycle.Event.ON_PAUSE) orientationListener.disable()
        }
        if (owner != null) owner.lifecycle.addObserver(sensorObserver) else orientationListener.enable()
        onDispose {
            owner?.lifecycle?.removeObserver(sensorObserver)
            orientationListener.disable()
        }
    }
    // The activity stays portrait. Only small icon artwork follows the physical handset orientation.
    // Configuration reports width in system-density dp. Convert through
    // physical pixels into the fixed root density, otherwise enlarged
    // Android display size would shrink/widen every widthIn(max=...) panel
    // even though the controls themselves now keep the standard size.
    val compactUiWidth = UiScalePolicy.widthDp(
        systemWidthDp = configuration.screenWidthDp,
        systemDensity = context.resources.displayMetrics.density,
        fixedDensity = LocalDensity.current.density
    ).dp
    val uiSideInset = 0.dp
    val uiRotationDegrees = when (deviceRotation) {
        Surface.ROTATION_90 -> 90f
        Surface.ROTATION_180 -> 180f
        Surface.ROTATION_270 -> 270f
        else -> 0f
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    // Phone profile (assets/device_profiles/NAME.json) + settings with defaults for that phone
    val profile = remember { DeviceProfiles.resolve(context) }
    val settings = remember { CameraSettingsState(context, profile) }
    // Mirror the persisted owner into the root-theme state. This covers the
    // Advanced selector, config import/undo and reset-all alike.
    LaunchedEffect(settings.uiScale) { UiScaleState.set(settings.uiScale) }
    remember {
        TransitionTuning.applyProfile(profile)
        TransitionTuning.load(context)
    }
    val motionRecorderRef = remember { arrayOfNulls<MotionPhotoRecorder>(1) }
    val camera2EngineRef = remember { arrayOfNulls<Camera2VideoEngine>(1) }
    val shutterSoundPlayer = remember { MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) } }
    DisposableEffect(Unit) { onDispose { shutterSoundPlayer.release() } }
    // Motion Photo buffer/encoder never survives backgrounding.
    DisposableEffect(context) {
        val owner = context as? androidx.lifecycle.LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                // Detach the GL recorder output before releasing the
                // encoder surface: renderFrameAll may still be swapping
                // buffers into it on the GL thread.
                try { camera2EngineRef[0]?.setMotionPhotoSurface(null) } catch (_: Throwable) {}
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    // Optional maximum screen brightness
    LaunchedEffect(settings.maxScreenBrightness) {
        val window = (context as? Activity)?.window ?: return@LaunchedEffect
        val lp = window.attributes
        lp.screenBrightness = if (settings.maxScreenBrightness) 1.0f else -1.0f
        window.attributes = lp
    }

    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    val currentCameraState = remember { mutableStateOf<Camera?>(null) }
    var currentCamera by currentCameraState
    val imageCaptureState = remember { mutableStateOf<ImageCapture?>(null) }
    var imageCapture by imageCaptureState
    var lastBindUsedUltraHdr by remember { mutableStateOf(false) }
    var ultraHdrBroken by remember { mutableStateOf(false) }
    // Motion Photo / RAW: set when binding that combination fails on this
    // phone, so the retry (and later binds) skip it and the toggle hides.
    var motionPhotoBroken by remember { mutableStateOf(false) }
    var rawJpegBroken by remember { mutableStateOf(false) }
    var lastBindUsedMotionPhoto by remember { mutableStateOf(false) }
    // Camera2 still route (independent sensor IDs) has its own Motion
    // Photo recorder fed by the GL pipeline; it never went through the
    // CameraX bind that creates the second preview stream, so Camera2
    // shots used to save as plain JPEGs with no recorder/composition.
    var camera2MotionActive by remember { mutableStateOf(false) }
    var camera2MotionBroken by remember { mutableStateOf(false) }
    var lastBindUsedRawJpeg by remember { mutableStateOf(false) }
    var videoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    LaunchedEffect(deviceRotation, imageCapture, videoCapture) {
        imageCapture?.targetRotation = deviceRotation
        videoCapture?.targetRotation = deviceRotation
    }
    var activeRecording by remember { mutableStateOf<Recording?>(null) }
    val isRecordingState = remember { mutableStateOf(false) }
    var isRecording by isRecordingState
    val isProcessingPortraitState = remember { mutableStateOf(false) }
    var isProcessingPortrait by isProcessingPortraitState
    // null = not decided yet, true = the phone's own portrait pipeline is used, false = our neural fallback
    val portraitNativeState = remember { mutableStateOf<Boolean?>(null) }
    var portraitNative by portraitNativeState
    // Night: how the night photo is produced on this camera (null = not decided yet / not in Night mode)
    val nightSourceState = remember { mutableStateOf<NightSource?>(null) }
    var nightSource by nightSourceState
    val isProcessingNightState = remember { mutableStateOf(false) }
    var isProcessingNight by isProcessingNightState
    // Overlapping multi-frame jobs reference-count the flag above, so a
    // second shot cannot leave it stuck on (see NightProcessingGate).
    val nightGate = remember { NightProcessingGate() }
    val nightProcessingState = remember { mutableStateOf(false) }
    var nightProcessing by nightProcessingState
    val nightShotState = remember { mutableIntStateOf(0) }
    var nightShot by nightShotState
    val nightTotalState = remember { mutableIntStateOf(0) }
    var nightTotal by nightTotalState
    // Active only while a software/scene Night burst is being captured:
    // manual long exposure (software) or EV boost (scene), from AE probe
    // light + gyroscope stillness. Cleared/restored in the shutter finally.
    var nightExposurePlan by remember { mutableStateOf<NightMath.ExposurePlan?>(null) }
    var isProcessingCamera2Photo by remember { mutableStateOf(false) }
    // Registry of still operations actually in flight (grabbing,
    // background stacking, portrait/motion processing, Photosphere),
    // including overlapping ones finishing out of order. Rebinds defer
    // until it empties; the count drives recomposition/effects.
    var captureOperationCount by remember { mutableIntStateOf(0) }
    val captureOperations = remember {
        CaptureOperationRegistry().also { registry ->
            registry.onCountChanged = { count -> captureOperationCount = count }
        }
    }
    val photoProcessingState = PhotoProcessingMonitor.snapshot.collectAsState()
    val photoProcessing by photoProcessingState
    val showPhotoProcessingDetailsState = remember { mutableStateOf(false) }
    var showPhotoProcessingDetails by showPhotoProcessingDetailsState
    LaunchedEffect(
        photoProcessing.pendingPhotos, photoProcessing.slowMotionJobs,
        photoProcessing.cinematicJobs
    ) {
        if (photoProcessing.pendingPhotos == 0 &&
            photoProcessing.slowMotionJobs == 0 &&
            photoProcessing.cinematicJobs == 0
        ) {
            showPhotoProcessingDetails = false
        }
    }
    var camera2CaptureGeneration by remember { mutableIntStateOf(0) }
    val shutterTickState = remember { mutableIntStateOf(0) }
    var shutterTick by shutterTickState
    val rippleTickState = remember { mutableIntStateOf(0) }
    var rippleTick by rippleTickState
    val shutterPressedState = remember { mutableStateOf(false) }
    var shutterPressed by shutterPressedState
    val flipTurnsState = remember { mutableIntStateOf(0) }
    var flipTurns by flipTurnsState
    val capturedMediaState = remember { mutableStateOf<CapturedMedia?>(null) }
    var capturedMedia by capturedMediaState
    val lastMediaState = remember { mutableStateOf<CapturedMedia?>(null) }
    var lastMedia by lastMediaState
    val camera2ViewHolder = remember { arrayOfNulls<TextureView>(1) }
    val qrHitState = remember { mutableStateOf<QrScanner.Hit?>(null) }
    var qrHit by qrHitState
    val qrShownState = remember { mutableStateOf<QrScanner.Hit?>(null) }
    var qrShown by qrShownState
    val qrDialogTextState = remember { mutableStateOf<String?>(null) }
    var qrDialogText by qrDialogTextState
    val lastQrScanAt = remember { AtomicLong(0L) }
    val lastQrFoundAt = remember { AtomicLong(0L) }
    suspend fun refreshLatestMedia() {
        val latest = withContext(Dispatchers.IO) { findLatestCameraMedia(context) }
        val current = lastMedia
        val currentEligible = current?.let {
            withContext(Dispatchers.IO) { isPublishedDockMedia(context, it) }
        } ?: false
        when {
            latest != null && (current == null || !currentEligible ||
                latest.savedAtMs > current.savedAtMs + 1_000L) -> lastMedia = latest
            latest == null && current != null && !currentEligible -> lastMedia = null
        }
    }
    LaunchedEffect(Unit) {
        PhotoProcessingQueue.resumePending(context)
        SlowMotionInterpolationService.resumePending(context)
        CinematicRenderService.resumePending(context)
        refreshLatestMedia()
        launch {
            PhotoProcessingQueue.completed.collect { result ->
                capturedMedia = CapturedMedia(result.uri, false, tr(result.label))
            }
        }
        launch {
            // Background-processed videos (Cinematic render, slow-motion
            // interpolation) replace their original/master in the dock only
            // after the finished file has been published.
            LatestMediaBus.completed.collect { media ->
                capturedMedia = media
            }
        }
        launch {
            PhotoProcessingQueue.failed.collect { message ->
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }
        }
    }
    LaunchedEffect(capturedMedia) {
        val media = capturedMedia ?: return@LaunchedEffect
        if (media.uri == null || media.uri == android.net.Uri.EMPTY) return@LaunchedEffect
        // Every save path funnels through capturedMedia; the dock accepts
        // only the published photo/video, never pending/processing rows or
        // the DNG sidecar of a RAW+JPEG pair.
        val eligible = withContext(Dispatchers.IO) { isPublishedDockMedia(context, media) }
        if (eligible) lastMedia = media
    }
    val recordingStartTimeState = remember { mutableLongStateOf(0L) }
    var recordingStartTime by recordingStartTimeState
    val countdownRemainingState = remember { mutableIntStateOf(0) }
    var countdownRemaining by countdownRemainingState
    var countdownJob by remember { mutableStateOf<Job?>(null) }

    val selectedResState = remember { mutableStateOf(settings.lastVideoRes) }
    var selectedRes by selectedResState
    val activeVideoResState = remember { mutableStateOf(VideoRes.FHD_1080) }
    var activeVideoRes by activeVideoResState
    var negotiatedVideoRes by remember { mutableStateOf<VideoRes?>(null) }
    val selectedFpsState = remember { mutableStateOf(settings.lastFps) }
    var selectedFps by selectedFpsState
    val captureModeState = remember { mutableStateOf(CaptureMode.PHOTO) }
    var captureMode by captureModeState
    val photosphereSession = remember { PhotosphereSession() }
    val frontFlashActiveState = remember { mutableStateOf(false) }
    var frontFlashActive by frontFlashActiveState

    // Dedicated Portrait & Macro states
    val activePortraitApertureState = remember { mutableFloatStateOf(settings.portraitAperture) }
    var activePortraitAperture by activePortraitApertureState
    val portraitSubjectNormState = remember { mutableStateOf(PointF(0.5f, 0.40f)) }
    var portraitSubjectNorm by portraitSubjectNormState
    val macroManualFocusEnabledState = remember { mutableStateOf(false) }
    var macroManualFocusEnabled by macroManualFocusEnabledState
    val macroManualFocusRatioState = remember { mutableFloatStateOf(0.85f) } // 0 = infinity, 1 = close-up macro
    var macroManualFocusRatio by macroManualFocusRatioState
    val peakingPointsState = remember { mutableStateOf<List<Offset>>(emptyList()) }
    var peakingPoints by peakingPointsState
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) { onDispose { analysisExecutor.shutdown() } }

    var failedLogicalIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    val cameraPlanState = remember { mutableStateOf(MultiCameraHelper.analyze(context, profile = profile)) }
    var cameraPlan by cameraPlanState
    val hasUltraWide = cameraPlan.lensIds.containsKey(LensType.ULTRAWIDE)
    val hasTelephoto = cameraPlan.lensIds.containsKey(LensType.TELEPHOTO)
    // What the hardware actually exposes: the UI shows only supported controls
    val caps = remember(cameraPlan) {
        DeviceCapabilities.probe(context, cameraPlan, profile).also { settings.sanitize(it) }
    }
    val starsAvailable = remember(cameraPlan) {
        starsSensorsAvailable(context) &&
            (cameraPlan.lensIds.containsKey(LensType.WIDE) || cameraPlan.logicalId != null)
    }
    val availableModes = remember(caps, starsAvailable) {
        CaptureMode.entries.filter {
            caps.isModeAvailable(it, profile) && (it != CaptureMode.STARS || starsAvailable)
        }
    }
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

    val selectedLensState = remember { mutableStateOf(LensType.WIDE) }
    var selectedLens by selectedLensState
    val selectedLensIdState = remember { mutableStateOf<String?>(null) }
    var selectedLensId by selectedLensIdState
    val isFrontCameraState = remember { mutableStateOf(false) }
    var isFrontCamera by isFrontCameraState
    // Lens/front/zoom snapshot taken when entering Stars, restored on leaving it.
    var preStarsState by remember { mutableStateOf<Triple<Boolean, LensType, Float>?>(null) }

    // Set when Camera2 could not drive the selected physical sensor; CameraX handles lens switching after that.
    var physicalEngineFailed by remember { mutableStateOf(false) }
    val uwAlternativeFailedState = remember { mutableStateOf(false) }
    var uwAlternativeFailed by uwAlternativeFailedState
    val uwAlternativeFailureReasonState = remember { mutableStateOf<String?>(null) }
    var uwAlternativeFailureReason by uwAlternativeFailureReasonState
    var uwAlternativeActive by remember { mutableStateOf(false) }
    // Adaptive Multi-Camera (experimental): true only while the engine
    // has a verified simultaneous group streaming. Status text is shown
    // in Settings; fallback keeps the saved preference untouched.
    val adaptiveActiveState = remember { mutableStateOf(false) }
    var adaptiveActive by adaptiveActiveState
    val adaptiveStatusState = remember { mutableStateOf<String?>(null) }
    var adaptiveStatusText by adaptiveStatusState
    val adaptiveStatusUiRef = remember {
        arrayOf<Any?>(null, 0L, null)
    }
    val adaptiveSettingSeenRef = remember {
        booleanArrayOf(
            settings.experimentalAdaptiveMultiCamera,
            settings.highResolutionAdaptivePreview
        )
    }
    // Runtime adaptive failure: suspend the session and retry adaptive
    // once; a second failure disables adaptive for this app session
    // (preference kept) and the original route takes over. A successful
    // bind does not clear the count (that looped forever): only the
    // explicit Retry or a long stable run does.
    val adaptiveRuntimeRetryGate = remember { AdaptiveRuntimeRetryGate() }
    val adaptiveSessionDisabledRef = remember { booleanArrayOf(false) }
    // True while an alternative<->native crossing rebind is in flight:
    // spring/gesture frames must not launch a second competing bind.
    var uwTransitionInFlight by remember { mutableStateOf(false) }
    val uwZoomRef = remember { floatArrayOf(1f) }

    // Declared before the camera-route helpers: in LIVE they must know the selected frame
    // rate, because the 60 FPS route (physical sensors) differs from the 30 FPS route.
    val liveController = remember { LiveStreamController(context) }
    val liveSettingsState = remember { mutableStateOf(liveController.loadSettings()) }
    var liveSettings by liveSettingsState

    // A logical camera is only a usable native lens switch when its advertised zoom range reaches
    // every detected auxiliary lens. Some HALs expose multiple physical sensors but report 1.0x
    // as their minimum, so CameraX silently clamps an ultrawide request back to the main sensor.
    // Unlisted logical camera (native switching), driven by Camera2. Set to true when it fails to work.
    var hiddenLogicalFailed by remember { mutableStateOf(false) }

    fun usesHiddenLogical(liveTargetFps: Int? = null): Boolean {
        if (cameraPlan.hiddenLogicalId == null || hiddenLogicalFailed || isFrontCamera) return false
        val highFrameRate = when (captureMode) {
            CaptureMode.PHOTO -> false
            CaptureMode.VIDEO, CaptureMode.HORIZON_LOCK -> selectedFps == TargetFps.FPS_60
            CaptureMode.LIVE -> (liveTargetFps ?: liveSettings.fps) >= 60
            else -> return false
        }
        // At 60 FPS keep the physical sensors if the profile asks for them or the hardware lacks the range
        return !highFrameRate ||
            (cameraPlan.hiddenLogicalSupports60 && profile.camera2PhysicalEngine60 != true)
    }

    fun supportsNativeLensSwitching(): Boolean {
        if (usesHiddenLogical()) return true
        // CameraX cannot reach hidden lenses: use Camera2 in the modes that support it
        if (cameraPlan.hiddenIds.isNotEmpty() && (captureMode == CaptureMode.PHOTO ||
                captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.HORIZON_LOCK ||
                captureMode == CaptureMode.LIVE)) return false
        if (cameraPlan.logicalId == null || cameraPlan.lensIds.size < 2) return false
        val min = cameraPlan.logicalMinZoom
        val max = cameraPlan.logicalMaxZoom
        if (!min.isFinite() || !max.isFinite() || min <= 0f || max < min) return false

        val ultraFactor = effectiveLensFactor(cameraPlan, LensType.ULTRAWIDE)
        val teleFactor = effectiveLensFactor(cameraPlan, LensType.TELEPHOTO)
        val hasUltra = cameraPlan.lensIds.containsKey(LensType.ULTRAWIDE)
        val hasTele = cameraPlan.lensIds.containsKey(LensType.TELEPHOTO)
        val reachesUltra = !hasUltra || min <= ultraFactor * 1.10f
        val reachesTele = !hasTele || max >= teleFactor * 0.90f
        return (hasUltra || hasTele) && reachesUltra && reachesTele
    }

    // CameraX cannot rebind a physical sensor while VideoCapture is recording. LIVE uses the same
    // Camera2/GL physical-sensor path unless the logical camera can natively reach every lens.
    // At 60 FPS LIVE must take exactly the route Video mode takes: on phones where the logical
    // camera cannot really sustain 60 FPS, Video already falls back to the physical sensors
    // (profile/auto-detected), while LIVE used to stay on the logical camera and never reach 60.
    // [liveTargetFps] is the LIVE frame rate being configured (30 when not in LIVE).
    fun experimentalUltraWideSupported(): Boolean =
        // Adaptive active replaces the UW experiment, but an adaptive
        // fallback to the original route preserves the UW alternative
        // the user had enabled (legacy setting migrated into adaptive).
        !adaptiveActive &&
            settings.experimentalUltraWideGlCrop && !uwAlternativeFailed &&
            cameraPlan.ultraWideAlternativeReady

    /**
     * Modes the adaptive engine can honestly drive today. Everything else
     * (LOG/Flat, Timelapse, Slow Motion, Cinematic, Horizon, Dual, Night,
     * Portrait, Pro, Macro, Stars, Photosphere, RAW+JPEG stills) keeps the
     * original route and reports that in the Settings status instead of
     * silently losing the feature.
     */
    fun adaptiveEligible(): Boolean =
        settings.experimentalAdaptiveMultiCamera &&
            !adaptiveSessionDisabledRef[0] && !isFrontCamera &&
            captureMode != CaptureMode.STARS &&
            cameraPlan.lenses.size >= 2 &&
            when (captureMode) {
                CaptureMode.PHOTO -> !settings.rawJpeg
                CaptureMode.VIDEO ->
                    settings.videoColorProfile == VideoColorProfile.OFF
                CaptureMode.LIVE -> true
                else -> false
            }

    fun adaptiveFallbackStatusForMode(): String? =
        if (!settings.experimentalAdaptiveMultiCamera || isFrontCamera) null
        else if (adaptiveEligible()) adaptiveStatusText
        else "original method; adaptive switch is not used in " +
            "$captureMode mode" +
            if (captureMode == CaptureMode.PHOTO && settings.rawJpeg) {
                " with RAW+JPEG"
            } else if (captureMode == CaptureMode.VIDEO &&
                settings.videoColorProfile != VideoColorProfile.OFF
            ) {
                " with ${settings.videoColorProfile}"
            } else ""

    fun ultraWideRoute(displayZoom: Float = uwZoomRef[0]): UltraWideZoomPolicy.Route =
        UltraWideZoomPolicy.route(
            experimentalEnabled = settings.experimentalUltraWideGlCrop && !uwAlternativeFailed,
            supported = cameraPlan.ultraWideAlternativeReady,
            nativeSwitching = supportsNativeLensSwitching(),
            displayZoom = displayZoom,
            currentlyAlternative = uwAlternativeActive
        )

    fun usesPhysicalSensorsVideo(liveTargetFps: Int? = null): Boolean {
        val targetFps = liveTargetFps
            ?: if (captureMode == CaptureMode.LIVE) liveSettings.fps else 30
        val highFrameRate = (captureMode == CaptureMode.VIDEO && selectedFps == TargetFps.FPS_60) ||
            (captureMode == CaptureMode.LIVE && targetFps >= 60)
        if (experimentalUltraWideSupported() && supportsNativeLensSwitching()) {
            // Alternative only below 1x; at/above 1x native logical HAL
            // owns zoom and tele switching (no physical tele path).
            return !isFrontCamera && !usesHiddenLogical(targetFps) &&
                (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.LIVE) &&
                ultraWideRoute() == UltraWideZoomPolicy.Route.ULTRA_WIDE_ALTERNATIVE
        }
        return !isFrontCamera && !physicalEngineFailed && !usesHiddenLogical(targetFps) &&
            (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.LIVE) &&
            cameraPlan.lenses.size >= 2 && (
            !supportsNativeLensSwitching() ||
                (highFrameRate && profile.useCamera2Engine60(cameraPlan) &&
                    cameraPlan.logicalId != null && cameraPlan.physicalParentId != null)
            )
    }

    // In Photo mode, direct Camera2 access only requires independently openable lens IDs and JPEG output.
    // Do not tie still capture to the 60 FPS capability flag: many phones expose 30 FPS-only auxiliary lenses.
    fun usesPhysicalSensorsPhoto(): Boolean {
        if (experimentalUltraWideSupported() && supportsNativeLensSwitching()) {
            return !isFrontCamera && captureMode == CaptureMode.PHOTO &&
                !usesHiddenLogical() &&
                ultraWideRoute() == UltraWideZoomPolicy.Route.ULTRA_WIDE_ALTERNATIVE
        }
        return !isFrontCamera && !physicalEngineFailed && captureMode == CaptureMode.PHOTO &&
            !usesHiddenLogical() && cameraPlan.photoEngineReady && cameraPlan.lenses.size >= 2 &&
            !supportsNativeLensSwitching()
    }

    /** LOG/Flat apply to normal Video only, never to other modes. */
    fun videoColorProfileNow(): VideoColorProfile =
        if (captureMode == CaptureMode.VIDEO) settings.videoColorProfile
        else VideoColorProfile.OFF

    fun facingSupportsVideoColorProfile(front: Boolean): Boolean {
        val profile = videoColorProfileNow()
        if (profile == VideoColorProfile.OFF) return true
        if (!front) {
            return (cameraPlan.lensIds.values + listOfNotNull(
                cameraPlan.logicalId, cameraPlan.hiddenLogicalId
            )).any { caps.supportsVideoColorProfile(profile, it) }
        }
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return manager.cameraIdList.any { id ->
            try {
                manager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT &&
                    caps.supportsVideoColorProfile(profile, id)
            } catch (_: Exception) { false }
        }
    }

    fun isLogicalCameraMode(liveTargetFps: Int? = null): Boolean =
        !adaptiveActive && (isFrontCamera || (supportsNativeLensSwitching() &&
            captureMode != CaptureMode.TIMELAPSE &&
            captureMode != CaptureMode.SLOW_MOTION &&
            captureMode != CaptureMode.CINEMATIC &&
            !usesPhysicalSensorsVideo(liveTargetFps) && !usesPhysicalSensorsPhoto()))
    fun initialLensFor(zoom: Float): LensType = when {
        isFrontCamera || cameraPlan.logicalId == null -> selectedLens
        captureMode == CaptureMode.MACRO -> macroLensNow()
        !usesPhysicalSensorsVideo() && !usesPhysicalSensorsPhoto() -> LensType.WIDE
        cameraPlan.lensIds.containsKey(LensType.TELEPHOTO) &&
            zoom >= effectiveLensFactor(cameraPlan, LensType.TELEPHOTO) * 0.953f -> LensType.TELEPHOTO
        cameraPlan.lensIds.containsKey(LensType.ULTRAWIDE) &&
            zoom <= effectiveLensFactor(cameraPlan, LensType.WIDE) * 0.95f -> LensType.ULTRAWIDE
        else -> LensType.WIDE
    }
    val logicalMode = isLogicalCameraMode()
    val isFlashOnState = remember { mutableStateOf(false) }
    var isFlashOn by isFlashOnState
    // Flash unit on the currently bound lens (per-lens: ultra-wide/tele often have none)
    val activeHasFlashState = remember { mutableStateOf<Boolean?>(null) }
    var activeHasFlash by activeHasFlashState
    val showSettingsState = remember { mutableStateOf(false) }
    var showSettings by showSettingsState
    val showConfigsState = remember { mutableStateOf(false) }
    var showConfigs by showConfigsState
    val pendingConfigTextState = remember { mutableStateOf<String?>(null) }
    var pendingConfigText by pendingConfigTextState
    val showModesPageState = remember { mutableStateOf(false) }
    var showModesPage by showModesPageState
    val pro = remember { ProControls(context) }
    val tuningStore = remember { it.frafol.camera.tuning.ImageTuningStore(context).also { it.migrateProLook(pro) } }
    fun tuningNow() = tuningStore.get(
        it.frafol.camera.tuning.ImageTuningStore.lensOf(isFrontCamera, selectedLens),
        it.frafol.camera.tuning.ImageTuningStore.modeOf(captureMode)
    )
    LaunchedEffect(it.frafol.camera.config.ConfigIntents.pendingUri) {
        val uri = it.frafol.camera.config.ConfigIntents.pendingUri ?: return@LaunchedEffect
        it.frafol.camera.config.ConfigIntents.pendingUri = null
        pendingConfigText = runCatching {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                it.frafol.camera.config.ConfigStore(context).readUri(uri)
            }
        }.getOrNull()
        if (pendingConfigText != null) {
            showSettings = false; showConfigs = true
        } else {
            // Read failed (permission revoked, file gone, too large):
            // say so instead of silently doing nothing.
            android.widget.Toast.makeText(
                context, tr("Could not open file"), android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }
    val proRangesState = remember { mutableStateOf(ProRanges.DEFAULT) }
    var proRanges by proRangesState
    val isSwitchingLensState = remember { mutableStateOf(false) }
    var isSwitchingLens by isSwitchingLensState
    val cameraErrorState = remember { mutableStateOf<String?>(null) }
    var cameraError by cameraErrorState
    val supportedFpsRangesState = remember { mutableStateOf<Set<Range<Int>>>(emptySet()) }
    var supportedFpsRanges by supportedFpsRangesState
    val activeFpsLabelState = remember { mutableStateOf(tr("Automatic")) }
    var activeFpsLabel by activeFpsLabelState
    val activeCameraIdState = remember { mutableStateOf<String?>(null) }
    var activeCameraId by activeCameraIdState
    val activeSessionFpsRangeState = remember { mutableStateOf<Range<Int>?>(null) }
    var activeSessionFpsRange by activeSessionFpsRangeState
    var fps60SelectionResolved by remember { mutableStateOf(false) }
    var fps60FeatureActive by remember { mutableStateOf(false) }
    var cameraBindGeneration by remember { mutableLongStateOf(0L) }

    // Camera2 + OpenGL 120Hz Engine
    val camera2Engine = remember { Camera2VideoEngine(context) }
    camera2EngineRef[0] = camera2Engine
    // Dual recording (front+rear concurrent cameras, GL PiP composite)
    val dualEngine = remember { DualCameraEngine(context) }
    val horizonRollTracker = remember { HorizonRollTracker(context) }
    val liveStatusState = liveController.status.collectAsState()
    val liveStatus by liveStatusState
    val rejectedLive60ConfigurationsState = remember { mutableStateOf<Set<String>>(emptySet()) }
    var rejectedLive60Configurations by rejectedLive60ConfigurationsState
    // Exact camera+resolution combinations whose 60 FPS negotiation
    // deterministically failed this session (required feature group and
    // explicit range unsupported, Camera2 exact session unsupported).
    // The 60 chip disables for that exact combination instead of staying
    // selectable while the session reports Auto and records 30.
    val rejectedVideo60ConfigurationsState = remember { mutableStateOf<Set<String>>(emptySet()) }
    var rejectedVideo60Configurations by rejectedVideo60ConfigurationsState
    // Cadence measured from capture-result sensor timestamps, not the
    // requested label: what the session is actually running at.
    val measuredSessionFpsState = remember { mutableStateOf(0f) }
    var measuredSessionFps by measuredSessionFpsState
    val showLiveConnectionPickerState = remember { mutableStateOf(false) }
    var showLiveConnectionPicker by showLiveConnectionPickerState
    // External-microphone chooser shown before a recording starts.
    val micChooserOptionsState = remember { mutableStateOf<List<MicOption>?>(null) }
    var micChooserOptions by micChooserOptionsState
    val micChooserSelectedIdState = remember { mutableIntStateOf(-1) }
    var micChooserSelectedId by micChooserSelectedIdState
    val micChoiceBypassState = remember { mutableStateOf(false) }
    var micChoiceBypass by micChoiceBypassState
    val showUsbTutorialState = remember { mutableStateOf(false) }
    var showUsbTutorial by showUsbTutorialState
    val usbTutorialStepState = remember { mutableIntStateOf(0) }
    var usbTutorialStep by usbTutorialStepState
    LaunchedEffect(liveStatus.isRunning, liveStatus.isStarting, liveStatus.address, liveStatus.connectedViewers) {
        if (liveStatus.isRunning) LiveStreamService.updateNotification(context, liveStatus)
        else if (!liveStatus.isStarting) LiveStreamService.stop(context)
    }
    var liveCapturePrepared by remember { mutableStateOf(false) }
    LaunchedEffect(camera2Engine, displayRotation, deviceRotation, captureMode) {
        // Horizon Lock is portrait-locked: its GL frame never follows a
        // landscape bucket, the counter-rotation alone handles roll.
        val rotation = when (captureMode) {
            CaptureMode.LIVE -> deviceRotation
            CaptureMode.HORIZON_LOCK -> Surface.ROTATION_0
            else -> displayRotation
        }
        camera2Engine.setDisplayRotationDegrees(rotation * 90)
        dualEngine.setDisplayRotationDegrees(displayRotation * 90)
    }
    // Rotating the phone during a LIVE stream changes the output aspect.
    // The companion H.264 encoder serves both transports (USB/ADB and the
    // Wi-Fi pairing-code server), so restart it at the new dimensions in
    // either mode: desktop/OBS get a fresh Config + keyframe with correct
    // proportions instead of a landscape frame squeezed into 9:16.
    LaunchedEffect(deviceRotation, liveStatus.isRunning) {
        if (!liveStatus.isRunning) return@LaunchedEffect
        kotlinx.coroutines.delay(350)
        val (outputWidth, outputHeight) = camera2Engine.liveOutputDimensions()
        liveController.onOutputDimensionsChanged(outputWidth, outputHeight)
    }
    val camera2ActiveState = remember { mutableStateOf(false) }
    var camera2Active by camera2ActiveState
    var camera2Recording by remember { mutableStateOf(false) }
    val camera2TextureState = remember { mutableStateOf<SurfaceTexture?>(null) }
    var camera2Texture by camera2TextureState
    val camera2SurfaceState = remember { mutableStateOf<Surface?>(null) }
    var camera2Surface by camera2SurfaceState
    val camera2LogSurfaceState = remember { mutableStateOf<Surface?>(null) }
    var camera2LogSurface by camera2LogSurfaceState
    val camera2PreviewGenerationState = remember { mutableIntStateOf(0) }
    var camera2PreviewGeneration by camera2PreviewGenerationState
    var camera2StartJob by remember { mutableStateOf<Job?>(null) }
    var camera2StopJob by remember { mutableStateOf<Job?>(null) }
    val dualActiveState = remember { mutableStateOf(false) }
    var dualActive by dualActiveState
    var dualRecording by remember { mutableStateOf(false) }
    var recordingKeptWarning by remember { mutableStateOf(false) }
    // Timelapse (phase 1): MediaCodec/Muxer engine fed by the GL gate.
    val timelapseEngine = remember { TimelapseEngine(context) }
    val timelapseRecordingState = remember { mutableStateOf(false) }
    var timelapseRecording by timelapseRecordingState
    val timelapseFramesState = remember { mutableLongStateOf(0L) }
    var timelapseFrames by timelapseFramesState
    val timelapseElapsedSecondsState = remember { mutableLongStateOf(0L) }
    var timelapseElapsedSeconds by timelapseElapsedSecondsState
    var timelapseStartElapsedMs by remember { mutableLongStateOf(0L) }
    val timelapseDimmedState = remember { mutableStateOf(false) }
    var timelapseDimmed by timelapseDimmedState
    var timelapseStopRequested by remember { mutableStateOf(false) }
    // Hyperlapse (Timelapse style): gyro trajectory stabilization when the
    // camera timestamps align with the gyro clock, OIS/EIS only otherwise.
    val hyperlapseGyro = remember { HyperlapseGyroRecorder(context) }
    var hyperlapseGyroActive by remember { mutableStateOf(false) }
    // Slow motion: native high speed when the HAL exposes it, interpolated
    // fallback otherwise; the label is always honest in UI and file name.
    val slowMotionEngine = remember { SlowMotionEngine(context) }
    val slowMotionRecordingState = remember { mutableStateOf(false) }
    var slowMotionRecording by slowMotionRecordingState
    var slowMotionNative by remember { mutableStateOf(false) }
    var slowMotionCaptureFps by remember { mutableIntStateOf(60) }
    var slowMotionFactor by remember { mutableIntStateOf(2) }
    // Native slow-motion availability is per sensor, not per phone:
    // the label must follow the lens actually bound.
    val slowNativeForActiveLensState = remember { mutableStateOf(false) }
    var slowNativeForActiveLens by slowNativeForActiveLensState
    var slowMotionAutoStopJob by remember { mutableStateOf<Job?>(null) }
    val timelapseRecordingUpdatedState = rememberUpdatedState(timelapseRecording)
    val slowMotionRecordingUpdatedState = rememberUpdatedState(slowMotionRecording)
    val slowMotionNativeState = rememberUpdatedState(slowMotionNative)
    val slowMotionCaptureFpsState = rememberUpdatedState(slowMotionCaptureFps)
    val slowMotionFactorState = rememberUpdatedState(slowMotionFactor)
    // Cinematic: async person mask + output-space GL blur at 1080p30.
    val cinematicEngine = remember { CinematicMaskEngine(context) }
    val cinematicStatsState = remember { mutableStateOf(CinematicStats()) }
    var cinematicStats by cinematicStatsState
    var cinematicThermalWarned by remember { mutableStateOf(false) }
    val cinematicDebugViewState = remember {
        mutableIntStateOf(settings.cinematicDebugView)
    }
    // Tap-to-keep-sharp subject seed, output-normalized. Null = every
    // person stays sharp. Snapshotted into the render job at stop.
    var cinematicTapX by remember { mutableStateOf<Float?>(null) }
    var cinematicTapY by remember { mutableStateOf<Float?>(null) }
    val dualMainIsFrontState = remember { mutableStateOf(settings.dualMainFront) }
    var dualMainIsFront by dualMainIsFrontState
    val horizonRollState = remember { mutableFloatStateOf(0f) }
    fun recordingActive(): Boolean = activeRecording != null || camera2Recording ||
        dualRecording || timelapseRecording || slowMotionRecording

    /**
     * A still acquisition is in flight (HDR/Burst/Long Exposure/Night
     * multi-frame stacking, Camera2 still, portrait processing or a
     * Photosphere capture/stitch). Rebinding the camera now would tear
     * the session out from under it, so rebinds are deferred until the
     * last acquisition finishes (see bindCameraForLens).
     */
    fun captureAcquisitionActive(): Boolean = captureOperations.isActive ||
        captureOperationCount > 0 || isProcessingNight ||
        isProcessingCamera2Photo || isProcessingPortrait ||
        photosphereSession.capturing || photosphereSession.stitching

    var pendingRebindAfterAcquisition by remember { mutableStateOf(false) }

    /**
     * Realigns UI res/fps state from settings after reset/import/undo/
     * device-defaults changed them behind the remembered state, sanitizing
     * against this phone's capabilities (LOG/Flat profile included)
     * before any rebind reads them.
     */
    fun realignVideoStateFromSettings() {
        settings.sanitize(caps)
        selectedRes = settings.lastVideoRes
        selectedFps = settings.lastFps
    }


    // stopRecording is a local function declared far below; error callbacks
    // registered earlier reach it (and await its Job) through this ref.
    val stopRecordingRef = remember { arrayOfNulls<() -> Job>(1) }

    // Horizon Lock: feed the GL pipeline with the tracked roll only while the
    // mode is selected; leaving the mode un-levels the frame immediately.
    DisposableEffect(captureMode, settings.horizonMaxRoll) {
        if (captureMode == CaptureMode.HORIZON_LOCK) {
            camera2Engine.setHorizonLock(true, settings.horizonMaxRoll.degrees)
            horizonRollTracker.start { roll ->
                camera2Engine.setHorizonRoll(roll)
                // Show the correction actually applied: unwrapped through a
                // full turn at the 360-degree setting, clamped below it.
                val shown = HorizonMath.clampRoll(roll, settings.horizonMaxRoll.degrees)
                if (kotlin.math.abs(shown - horizonRollState.floatValue) > 0.5f) {
                    runOnMain { horizonRollState.floatValue = shown }
                }
            }
        } else {
            horizonRollTracker.stop()
            camera2Engine.setHorizonLock(false, settings.horizonMaxRoll.degrees)
            horizonRollState.floatValue = 0f
        }
        onDispose { horizonRollTracker.stop() }
    }
    // Cinematic: mask inference runs only while the mode is selected; the
    // renderer composites with the latest mask and never waits for it.
    // Intensity is deliberately not a key: keying on it restarted the
    // mask engine on every slider movement. It is applied separately
    // below and from the HUD slider.
    DisposableEffect(captureMode) {
        if (captureMode == CaptureMode.CINEMATIC) {
            cinematicThermalWarned = false
            cinematicEngine.onMask = { update ->
                camera2Engine.uploadCinematicMask(update)
                camera2Engine.setCinematicQuality(update.stats.quality)
                val stats = update.stats
                runOnMain {
                    cinematicStats = stats
                    if (stats.thermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE &&
                        !cinematicThermalWarned
                    ) {
                        cinematicThermalWarned = true
                        Toast.makeText(
                            context,
                            tr("Phone is hot: Cinematic preview may slow down, recording stays sharp"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
            cinematicEngine.onStats = { stats ->
                runOnMain { cinematicStats = stats }
            }
            camera2Engine.setCinematicSinks(
                frameSink = { frame -> cinematicEngine.offer(frame) },
                statsSink = { intervalNs -> cinematicEngine.noteRenderedFrame(intervalNs) },
                uploadSink = { ms -> cinematicEngine.noteUploadMs(ms) },
                analysisReadySink = { cinematicEngine.canAcceptFrame() },
                composeSink = { ms -> cinematicEngine.noteComposeMs(ms) }
            )
            cinematicEngine.previewEffectEnabled =
                settings.cinematicPreviewEffect
            camera2Engine.setCinematic(
                true, settings.cinematicBlurIntensity,
                settings.cinematicPreviewEffect
            )
            cinematicEngine.debugEnabled = settings.cinematicDebugEnabled
            camera2Engine.setCinematicDebugEnabled(
                settings.cinematicDebugEnabled
            )
            camera2Engine.setCinematicDebugView(
                if (settings.cinematicDebugEnabled) {
                    settings.cinematicDebugView
                } else 0
            )
            cinematicEngine.start()
        } else {
            cinematicEngine.stop()
            cinematicEngine.onStats = null
            camera2Engine.setCinematic(false, settings.cinematicBlurIntensity)
            camera2Engine.setCinematicSinks(null, null, null)
        }
        onDispose {
            cinematicEngine.stop()
            cinematicEngine.onStats = null
            camera2Engine.setCinematic(false, settings.cinematicBlurIntensity)
            camera2Engine.setCinematicSinks(null, null, null)
        }
    }
    LaunchedEffect(
        captureMode, settings.cinematicBlurIntensity,
        settings.cinematicAperture, settings.cinematicPreviewEffect,
        settings.cinematicDebugEnabled, settings.cinematicDebugView
    ) {
        cinematicEngine.previewEffectEnabled =
            settings.cinematicPreviewEffect
        cinematicEngine.debugEnabled = settings.cinematicDebugEnabled
        camera2Engine.setCinematicDebugEnabled(
            settings.cinematicDebugEnabled
        )
        camera2Engine.setCinematicDebugView(
            if (settings.cinematicDebugEnabled) {
                settings.cinematicDebugView
            } else 0
        )
        if (captureMode == CaptureMode.CINEMATIC) {
            camera2Engine.setCinematic(
                true, settings.cinematicBlurIntensity,
                settings.cinematicPreviewEffect
            )
        }
    }
    // Dual PiP layout settings apply live, preview and recording alike.
    LaunchedEffect(settings.dualPipCorner, settings.dualPipSize, settings.dualMainFront, dualMainIsFront) {
        dualEngine.pipCorner = settings.dualPipCorner
        dualEngine.pipSize = settings.dualPipSize
        if (settings.dualMainFront != dualMainIsFront) {
            dualMainIsFront = settings.dualMainFront
        }
        dualEngine.mainIsFront = dualMainIsFront
    }

    var minZoomRatio by remember { mutableFloatStateOf(1f) }
    var maxZoomRatio by remember { mutableFloatStateOf(1f) }

    // Logical cameras whose HAL does not crop the ultra-wide between its minimum zoom and 1.0x (the viewfinder
    // freezes, then jumps to the main lens at 1.0x). Learned from the viewfinder; see SubOneZoomGuard.
    val subOneGuard = remember(cameraPlan.logicalId) {
        SubOneZoomGuard(
            context.getSharedPreferences("sub_one_zoom", Context.MODE_PRIVATE),
            "${Build.MANUFACTURER}_${Build.MODEL}_${cameraPlan.logicalId}"
        )
    }
    val subOneWantedRef = remember { floatArrayOf(0f) }
    val subOneCropFrac = remember { floatArrayOf(1f) }
    val subOneCropRect = remember { arrayOfNulls<android.graphics.Rect>(1) }

    // ---- 120 HZ PHYSICS ZOOM ENGINE (ZERO ROOT RECOMPOSITIONS, ZERO MICRO-STUTTER) ----
    val zoomDisplayState = remember { mutableFloatStateOf(1f) }
    val visualBridgeScaleState = remember { mutableFloatStateOf(1f) }
    val isActivelyZoomingState = remember { mutableStateOf(false) }
    var isActivelyZooming by isActivelyZoomingState

    // Forward reference to bindCameraForLens (declared later): local
    // functions cannot be called before their declaration point.
    val bindRef = remember {
        arrayOfNulls<suspend (LensType, Boolean, Float, String?) -> Unit>(1)
    }
    val zoomTargetRef = remember { floatArrayOf(1f) }
    val appliedZoomRef = remember { floatArrayOf(1f) }
    val pendingZoomRef = remember { floatArrayOf(0f) }
    // Rapid multi-sensor gestures: only the latest target is ever opened.
    val pendingSwitchTargetRef = remember { arrayOfNulls<Triple<LensType, Float, String>>(1) }
    val switchCoalesceJobRef = remember { arrayOfNulls<Job>(1) }
    // True only while the debounce window is waiting (no sensor opening
    // yet); distinguishes it from an executing switch in isSwitchingLens.
    val switchCoalescingRef = remember { booleanArrayOf(false) }
    val chipCalibrationJobRef = remember { arrayOfNulls<Job>(1) }
    val chipCalibrationGenerationRef = remember { longArrayOf(0L) }
    val switchRequestedIdsRef = remember { mutableListOf<String>() }
    val switchRequestStartedAtRef = remember { longArrayOf(0L) }
    val switchGenerationRef = remember { longArrayOf(0L) }
    // Adaptive bind already running for a lens: long-animation spring
    // frames for that same lens must not schedule a second bind.
    val adaptiveSwitchBindGate = remember { AdaptiveSwitchBindGate() }
    // Deferred pair change (1.13.0): latest outside-pair destination
    // waiting for animation end / gesture release / still-below-1x.
    // Pair logic and in-pair thresholds are unchanged.
    val deferredAdaptiveTargetRef =
        remember { arrayOfNulls<Triple<LensType, Float, String>>(1) }
    val deferredAdaptiveInputRef = remember {
        arrayOf(AdaptiveZoomInput.ANIMATION)
    }
    val deferredAdaptiveStillSinceRef = remember { longArrayOf(0L) }
    val deferredAdaptiveStillZoomRef = remember { floatArrayOf(0f) }
    val deferredAdaptiveJobRef = remember { arrayOfNulls<Job>(1) }
    val executingDeferredAdaptiveIdRef =
        remember { arrayOfNulls<String>(1) }
    val queuedAdaptiveShutterRef = remember { booleanArrayOf(false) }
    var activePhysicalId by remember { mutableStateOf<String?>(null) }
    // Latest fresh capture result on the logical route (CameraX session
    // callback and Camera2 engine both feed it). Chip calibration waits on
    // this sequence instead of fixed sleeps, so a HAL whose active-ID /
    // returned-zoom results lag the request cannot be stepped past.
    val captureObservationRef = remember {
        java.util.concurrent.atomic.AtomicReference<LensThresholdPolicy.Observation?>(null)
    }
    val captureObservationSeqRef = remember {
        java.util.concurrent.atomic.AtomicLong(0L)
    }
    val lastThresholdDiscardRef = remember {
        java.util.concurrent.atomic.AtomicReference<Pair<String, LensThresholdPolicy.Discard>?>(null)
    }
    val lensThresholdStore = remember { LensThresholdStore(context) }
    var measuredThresholds by remember(cameraPlan.logicalId) {
        mutableStateOf(
            lensThresholdStore.load(
                cameraPlan.logicalId, cameraPlan.lenses.map { it.id }
            )
        )
    }
    var bindRequestGeneration by remember { mutableLongStateOf(0L) }

    val springCurrentLog = remember { floatArrayOf(0f) }
    val springTargetLog = remember { floatArrayOf(0f) }
    val springVelLog = remember { floatArrayOf(0f) }
    var springLoopActive by remember { mutableStateOf(false) }

    val previewView = remember {
        PreviewView(context).apply {
            // COMPATIBLE (TextureView): a SurfaceView lags behind Compose's graphicsLayer scale/clip and
            // leaves black bands around the preview while zooming.
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    // Portrait width/height of what will be saved. The preview box is sized from this (not from the camera
    // stream), so its black bars never change size when the lens switches while zooming.
    // Read from state every time it is called: the camera bind runs in a coroutine started right after a mode
    // change, from a closure of the PREVIOUS composition, so a plain val here was stale (video 16:9 ->
    // photo 4:3 gave a 9:16 buffer inside a 3:4 box = stretched preview).
    fun livePreviewAspect(): Float {
        val portraitAspect = when {
        captureMode.isVideoLike -> settings.videoAspectRatio.portraitRatio
        captureMode == CaptureMode.STARS -> {
            val dm = context.resources.displayMetrics
            dm.widthPixels.toFloat() / dm.heightPixels.toFloat()
        }
        captureMode == CaptureMode.SQUARE -> 1f
        settings.photoAspectRatio == PhotoAspectRatio.RATIO_16_9 -> 9f / 16f
        else -> 3f / 4f
        }
        return portraitAspect
    }
    val starsMode = captureMode == CaptureMode.STARS
    LaunchedEffect(captureMode) {
        // Portrait lock for Stars and Horizon Lock: device rotation (icons,
        // target rotation, GL display rotation) stays at ROTATION_0 for the
        // whole mode and is re-detected from the sensor after leaving it.
        // Horizon roll is handled only by the GL counter-rotation.
        val lockRotation = captureMode == CaptureMode.STARS ||
            captureMode == CaptureMode.HORIZON_LOCK ||
            captureMode == CaptureMode.PHOTOSPHERE
        modeRotationLock.value = lockRotation
        if (lockRotation) deviceRotation = Surface.ROTATION_0
    }
    // Same lock at the activity level, like StarsScreen: request portrait on
    // entering Horizon Lock and restore the previous setting on leaving, so
    // the screen itself can never rotate into landscape mid-recording.
    DisposableEffect(captureMode) {
        if (captureMode != CaptureMode.HORIZON_LOCK) {
            onDispose { }
        } else {
            val activity = context as? Activity
            val previous = activity?.requestedOrientation
            activity?.requestedOrientation =
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            // GL display rotation must agree with the locked portrait frame.
            camera2Engine.setDisplayRotationDegrees(0)
            onDispose {
                if (activity != null && previous != null) {
                    activity.requestedOrientation = previous
                }
            }
        }
    }
    val previewAspect = livePreviewAspect()
    val previewOriginState = remember { mutableStateOf(Offset.Zero) }
    var previewOrigin by previewOriginState
    var boundVideoAspect by remember { mutableStateOf(settings.videoAspectRatio) }
    val bindMutex = remember { Mutex() }
    DisposableEffect(camera2Engine, liveController, dualEngine) {
        onDispose {
            val pendingStart = camera2StartJob
            val pendingStop = camera2StopJob
            horizonRollTracker.stop()
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    pendingStart?.join()
                    pendingStop?.join()
                    // Activity destroyed mid-recording: finalize files and
                    // release service/wake lock/gyro instead of leaking them.
                    if (timelapseRecordingUpdatedState.value) {
                        camera2Engine.endTimelapse()
                        hyperlapseGyro.stop()
                        timelapseEngine.stop()
                        TimelapseService.stop(context)
                    }
                    if (slowMotionRecordingUpdatedState.value) {
                        slowMotionAutoStopJob?.cancel()
                        val wasNative = slowMotionNativeState.value
                        val captureFps = slowMotionCaptureFpsState.value
                        val factor = slowMotionFactorState.value
                        camera2Engine.stopSlowMotion()
                        val uri = slowMotionEngine.stop()
                        // Activity destruction must not discard an
                        // interpolated clip: hand it to the foreground
                        // service with the application context.
                        if (uri != null && !wasNative) {
                            SlowMotionInterpolationService.start(
                                context.applicationContext, uri, captureFps, factor
                            )
                        }
                    }
                    bindMutex.withLock {
                        dualEngine.destroy()
                        camera2Engine.destroy()
                    }
                    LiveStreamService.stop(context)
                    liveController.destroy()
                } catch (error: Exception) {
                    AppLog.e("CameraLifecycle", "Camera2 engine shutdown failed", error)
                }
            }
        }
    }
    val focusPositionState = remember { mutableStateOf<Offset?>(null) }
    var focusPosition by focusPositionState
    val focusMarkerVisibleState = remember { mutableStateOf(false) }
    var focusMarkerVisible by focusMarkerVisibleState
    val focusMarkerSuccessState = remember { mutableStateOf(true) }
    var focusMarkerSuccess by focusMarkerSuccessState
    var focusMarkerKey by remember { mutableLongStateOf(0L) }

    var observedZoom by remember { mutableStateOf<LiveData<androidx.camera.core.ZoomState>?>(null) }
    var reapplyZoomOnNextZoomState by remember { mutableStateOf(false) }

    fun sensorZoomFactor(lens: LensType): Float = effectiveLensFactor(cameraPlan, lens)

    fun activePhysicalLens(): CameraLens? =
        cameraPlan.lenses.firstOrNull { it.id == selectedLensId }
            ?: cameraPlan.lenses.firstOrNull { it.type == selectedLens }

    fun activePhysicalFactor(): Float =
        activePhysicalLens()?.let { measuredThresholds[it.id] ?: it.zoomFactor }
            ?: sensorZoomFactor(selectedLens)

    /**
     * Chips/slider/labels use the measured HAL threshold once known; the
     * optical factor is only the initial estimate. No zoom mapping: the
     * requested ratio is the ratio the HAL was observed to switch at.
     * The physical-sensor path uses the same factor, so both routes agree.
     */
    fun logicalCalibrationActive(): Boolean =
        // Only an explicit device-profile calibration may remap HAL zoom.
        // Nominal thresholds (3x/10x) are never inferred from detected
        // optical factors (2.8x/9.7x): the active physical ID reported by
        // the HAL is the evidence for where it actually switches.
        TransitionTuning.zoomCalibration && !isFrontCamera && isLogicalCameraMode() &&
            cameraPlan.lenses.size >= 2

    fun effectiveLenses(): List<CameraLens> = cameraPlan.lenses.map { lens ->
        val measured = measuredThresholds[lens.id]
        when {
            measured != null && lens.type != LensType.WIDE -> lens.copy(
                zoomFactor = measured,
                label = MultiCameraHelper.formatZoomLabel(measured)
            )
            lens.type == LensType.ULTRAWIDE -> {
                // Chip, click target and slider minimum are one number:
                // the HAL minimum zoom the slider actually stops at
                // (0.6x), not the optical estimate (0.7x) the slider
                // could zoom past. Live CameraX minimum and the plan's
                // logical range are the same HAL evidence; take the
                // smaller plausible one so a crop-extended minimum also
                // aligns. Explicit calibration keeps optical display.
                val halMin = listOf(
                    cameraPlan.logicalMinZoom,
                    if (isLogicalCameraMode()) minZoomRatio else 1f
                ).filter { it in 0.3f..0.95f }.minOrNull() ?: lens.zoomFactor
                val aligned = CameraCapabilityPolicy.alignedUltraWideFactor(
                    opticalFactor = lens.zoomFactor,
                    halMinZoom = halMin,
                    calibrationActive = logicalCalibrationActive()
                )
                if (aligned == lens.zoomFactor) lens else lens.copy(
                    zoomFactor = aligned,
                    label = MultiCameraHelper.formatZoomLabel(aligned)
                )
            }
            else -> lens
        }
    }.sortedBy { it.zoomFactor }

    fun recordCaptureObservation(observation: LensThresholdPolicy.Observation) {
        val previous = captureObservationRef.get()
        // A result with no active ID (some HALs omit it intermittently)
        // neither resets the stable run nor refreshes it: the last
        // reported ID is carried with a stale count, and confirmation
        // requires a fresh non-null result. The recent-ID window lets
        // activation confirm through fusion flapping at the switch.
        val activeId = observation.activeId ?: previous?.activeId
        val stale = if (observation.activeId == null) {
            (previous?.activeIdStaleResults ?: 0) + 1
        } else 0
        val consecutive = when {
            observation.activeId == null ->
                previous?.consecutiveActiveResults ?: 0
            observation.activeId == previous?.activeId ->
                (previous?.consecutiveActiveResults ?: 0) + 1
            else -> 1
        }
        val recent = if (observation.activeId == null) {
            previous?.recentActiveIds.orEmpty()
        } else {
            (previous?.recentActiveIds.orEmpty() + observation.activeId)
                .takeLast(7)
        }
        captureObservationRef.set(
            observation.copy(
                activeId = activeId,
                sequence = captureObservationSeqRef.incrementAndGet(),
                consecutiveActiveResults = consecutive,
                activeIdStaleResults = stale,
                recentActiveIds = recent
            )
        )
        if (observation.activeId != null) activePhysicalId = observation.activeId
    }

    fun recordThresholdSample(sample: LensThresholdPolicy.Sample) {
        activePhysicalId = sample.toId
        if (!LensThresholdPolicy.isUpward(sample.previousZoomRatio, sample.zoomRatio)) {
            android.util.Log.i(
                "LensSwitch",
                "threshold sample downward ${sample.fromId}->${sample.toId} " +
                    "zoom=${sample.zoomRatio} (chip factor unchanged)"
            )
            return
        }
        val optical = cameraPlan.lenses.firstOrNull { it.id == sample.toId }?.zoomFactor
            ?: return
        val (threshold, discard) = LensThresholdPolicy.evaluate(sample, optical)
        if (threshold == null) {
            lastThresholdDiscardRef.set(sample.toId to discard)
            android.util.Log.i(
                "LensSwitch",
                "threshold sample discarded=$discard ${sample.fromId}->${sample.toId} " +
                    "prevZoom=${sample.previousZoomRatio} zoom=${sample.zoomRatio} " +
                    "iso=${sample.iso} exposureNs=${sample.exposureNs} " +
                    "focusDiopters=${sample.focusDiopters} optical=$optical"
            )
            return
        }
        lastThresholdDiscardRef.set(null)
        val previous = measuredThresholds[sample.toId]
        measuredThresholds = measuredThresholds + (sample.toId to threshold)
        lensThresholdStore.save(cameraPlan.logicalId, sample.toId, threshold)
        android.util.Log.i(
            "LensSwitch",
            "measured threshold lens=${sample.toId} optical=$optical " +
                "previousMeasured=$previous threshold=$threshold " +
                "chip=${MultiCameraHelper.formatZoomLabel(threshold)} " +
                "device=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL}/" +
                "${android.os.Build.DEVICE} build=${android.os.Build.VERSION.INCREMENTAL} " +
                "logical=${cameraPlan.logicalId}"
        )
    }
    camera2Engine.onActivePhysicalSample = { sample -> recordThresholdSample(sample) }
    camera2Engine.onCaptureObservation = { observation -> recordCaptureObservation(observation) }
    camera2Engine.onMeasuredFps = { measured -> measuredSessionFps = measured }
    camera2Engine.onAdaptiveStatus = { status ->
        runOnMain {
            adaptiveActive = status.active
            // Status emits carry FPS/metrics and arrive every 500 ms;
            // rewriting the text recomposed the whole camera UI and
            // added preview delay. Refresh text on active/displayed
            // change, otherwise at most every 2 s.
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val uiKey = status.active to status.displayedLensId
            if (uiKey != adaptiveStatusUiRef[0] ||
                nowMs - (adaptiveStatusUiRef[1] as Long) >= 2_000L
            ) {
                adaptiveStatusUiRef[0] = uiKey
                adaptiveStatusUiRef[1] = nowMs
                adaptiveStatusText = status.describe()
            }
            if (status.active) {
                adaptiveRuntimeRetryGate.onStableTick(
                    android.os.SystemClock.elapsedRealtime()
                )
            }
            if (status.active) {
                status.displayedLensId?.let { displayedId ->
                    effectiveLenses().firstOrNull { it.id == displayedId }
                        ?.let { lens ->
                            selectedLens = lens.type
                            selectedLensId = lens.id
                            activePhysicalId = lens.id
                        }
                }
            }
        }
    }
    camera2Engine.onAdaptiveFailure = { reason ->
        runOnMain {
            if (settings.experimentalAdaptiveMultiCamera &&
                settings.forceAdaptiveMultiCamera) {
                adaptiveStatusText =
                    "FORCE adaptive retrying destination pair: $reason"
                AppLog.w("AdaptiveMultiCamera",
                    "FORCE adaptive failure, no original fallback: $reason")
                scope.launch {
                    delay(1_000L)
                    if (settings.forceAdaptiveMultiCamera) {
                        bindRef[0]?.invoke(selectedLens, isFrontCamera,
                            zoomTargetRef[0], selectedLensId)
                    }
                }
                return@runOnMain
            }
            adaptiveActive = false
            val retry = adaptiveRuntimeRetryGate.onRuntimeFailure(
                android.os.SystemClock.elapsedRealtime(),
                recordingActive()
            ) == AdaptiveRuntimeRetryGate.Decision.RETRY_ONCE
            if (retry) {
                adaptiveStatusText =
                    "adaptive session suspended; retrying once: $reason"
            } else {
                adaptiveSessionDisabledRef[0] = true
                adaptiveStatusText =
                    "original method; adaptive suspended for this " +
                        "session after runtime failure: $reason"
            }
            AppLog.w(
                "AdaptiveMultiCamera",
                "runtime failure retry=$retry reason=$reason"
            )
            scope.launch {
                if (recordingActive()) {
                    try { stopRecordingRef[0]?.invoke()?.join() } catch (_: Exception) {}
                }
                try { camera2Engine.closeAll() } catch (_: Exception) {}
                camera2Active = false
                camera2Recording = false
                if (retry) delay(500L)
                bindRef[0]?.invoke(
                    selectedLens, isFrontCamera, zoomTargetRef[0],
                    selectedLensId
                )
            }
        }
    }

    fun logicalAnchors(): List<Pair<Float, Float>> {
        val dynamic = cameraPlan.lenses
        if (dynamic.size >= 2) {
            return dynamic.map { lens ->
                val nominal = when {
                    lens.type == LensType.ULTRAWIDE && minZoomRatio < 0.9f -> minZoomRatio
                    else -> lens.zoomFactor
                }
                nominal to lens.zoomFactor
            }.sortedBy { it.first }
        }
        return emptyList()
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
            // CameraX equivalent of the active physical ID: the intrinsic
            // ratio of the lens the HAL is actually using. Logged on change
            // so switch thresholds are measured, never inferred.
            val intrinsic = try { state.activeIntrinsicZoomRatio } catch (_: Exception) { 0f }
            if (intrinsic > 0f) {
                val nearest = cameraPlan.lenses.minByOrNull {
                    kotlin.math.abs(it.zoomFactor - intrinsic)
                }
                if (nearest != null && nearest.id != activePhysicalId &&
                    kotlin.math.abs(nearest.zoomFactor - intrinsic) / intrinsic < 0.15f
                ) {
                    android.util.Log.i(
                        "LensSwitch",
                        "CameraX active intrinsic=$intrinsic nearestLens=${nearest.id} " +
                            "factor=${nearest.zoomFactor} zoomRatio=${state.zoomRatio}"
                    )
                    activePhysicalId = nearest.id
                }
            }
            minZoomRatio = state.minZoomRatio
            maxZoomRatio = state.maxZoomRatio
            if (reapplyZoomOnNextZoomState) {
                reapplyZoomOnNextZoomState = false
                val logical = isFrontCamera || isLogicalCameraMode()
                val factor = if (logical) 1f else activePhysicalFactor()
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

    fun lensFactor(): Float = if (isFrontCamera || isLogicalCameraMode()) 1f else activePhysicalFactor()

    /**
     * Proportional ceiling beyond the most zoomed sensor, derived from
     * HAL capability. Used only where the actual session range would
     * collapse the ceiling to the telephoto factor (physical tele ID
     * with a 1x..1x range) or in adaptive mode; everywhere else the
     * default ceiling is the actual logical/active-sensor session max,
     * identical to the original behaviour. Nothing is invented from
     * another sensor's range on the default logical route.
     */
    fun derivedDisplayMaxZoom(): Float {
        val lenses = effectiveLenses()
        return ZoomRangePolicy.displayMaxZoom(
            lenses = lenses.map {
                Triple(
                    it.zoomFactor, it.halMaxZoomRatio,
                    it.id == cameraPlan.logicalId ||
                        it.id == cameraPlan.hiddenLogicalId
                )
            },
            logicalMaxZoom = cameraPlan.logicalMaxZoom,
            liveMaxZoom = if (isLogicalCameraMode()) {
                halToDisplay(maxZoomRatio)
            } else 0f
        )
    }

    /** True when the most zoomed physical sensor reports no digital range. */
    fun mostZoomedRangeIsOne(): Boolean {
        val top = effectiveLenses().maxByOrNull { it.zoomFactor }
            ?: return false
        return top.zoomFactor > 1.05f && top.halMaxZoomRatio <= 1.01f
    }

    fun zoomBounds(): Pair<Float, Float> {
        if (captureMode == CaptureMode.DUAL_RECORDING) {
            // Dual is main 1x only: no ultra-wide/tele lens switching, so
            // pinch, slider and chips can never move it off 1x.
            return 1f to 1f
        }
        if (isFrontCamera) return minZoomRatio to maxZoomRatio
        if (isLogicalCameraMode() && !adaptiveActive) {
            // Default logical route: actual CameraX/Camera2 session max,
            // exactly as before. No invented proportional ceiling.
            return halToDisplay(minZoomRatio) to halToDisplay(maxZoomRatio)
        }
        val allLenses = effectiveLenses()
        val low = when {
            allLenses.isNotEmpty() -> allLenses.minOf { it.zoomFactor }
            hasUltraWide -> sensorZoomFactor(LensType.ULTRAWIDE)
            else -> sensorZoomFactor(LensType.WIDE)
        }.coerceAtLeast(0.1f)
        val high = when {
            adaptiveActive -> derivedDisplayMaxZoom()
            allLenses.isNotEmpty() && mostZoomedRangeIsOne() ->
                derivedDisplayMaxZoom()
            allLenses.isNotEmpty() ->
                allLenses.maxOf { it.zoomFactor } *
                    maxZoomRatio.coerceAtLeast(1f)
            hasTelephoto ->
                sensorZoomFactor(LensType.TELEPHOTO) * maxZoomRatio
            else -> maxZoomRatio * lensFactor()
        }.coerceAtLeast(low)
        return low to high
    }

    /**
     * Digital zoom (>= 1) to add on top of the camera's own zoom: a lens whose hardware zoom range stops short
     * (the Poco X7 Pro ultra-wide reports 1.0x..1.0x) would otherwise sit frozen until the next lens takes over.
     * It is applied only up to the zoom where the next lens takes over, never beyond.
     */
    fun softwareZoomFor(factor: Float, wantedRatio: Float, hwRatio: Float): Float {
        if (hwRatio <= 0f || wantedRatio <= hwRatio * 1.001f) return 1f
        val next = effectiveLenses().firstOrNull { it.zoomFactor > factor + 0.01f }
        // Intermediate lens: crop only until the next sensor takes over.
        // Most zoomed lens: original behaviour (no crop beyond its HAL
        // range), except a physical tele ID reporting 1x..1x, where the
        // proportional derived ceiling applies instead of collapsing
        // max zoom to the telephoto factor.
        val cap = when {
            next != null -> next.zoomFactor / factor
            adaptiveActive || mostZoomedRangeIsOne() ->
                (derivedDisplayMaxZoom() / factor).coerceAtLeast(1f)
            else -> return 1f
        }
        return ZoomRangePolicy.softwareCropBeyondHal(
            wantedRatio.coerceAtMost(cap), hwRatio, cap
        )
    }

    /**
     * Centre crop (fraction of the active array, 1 = no crop) sent as SCALER_CROP_REGION. Used only when the HAL
     * was found to ignore the zoom ratio below 1.0x: the ratio is then pinned to the minimum and this crop makes
     * the ultra-wide zoom for real (preview, video and photos alike).
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun applySubOneCrop(frac: Float) {
        val cam = currentCamera ?: return
        if (abs(frac - subOneCropFrac[0]) < 0.003f) return
        try {
            val active = Camera2CameraInfo.from(cam.cameraInfo)
                .getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val f = frac.coerceIn(0.3f, 1f)
            val w = ((active.width() * f).toInt() / 2) * 2
            val h = ((active.height() * f).toInt() / 2) * 2
            val left = active.left + (active.width() - w) / 2
            val top = active.top + (active.height() - h) / 2
            val rect = android.graphics.Rect(left, top, left + w, top + h)
            val opts = CaptureRequestOptions.Builder()
            opts.setCaptureRequestOption(CaptureRequest.SCALER_CROP_REGION, rect)
            Camera2CameraControl.from(cam.cameraControl).addCaptureRequestOptions(opts.build())
            subOneCropFrac[0] = f
            subOneCropRect[0] = if (f >= 0.999f) null else rect
        } catch (_: Exception) {}
    }

    fun applyDisplayZoom(
        displayZoom: Float,
        publishToUi: Boolean = true,
        destinationZoom: Float = displayZoom
    ) {
        if (adaptiveActive && camera2Active && !isFrontCamera) {
            // GL source selection + crop; no HAL zoom, no session
            // change. Target decisions use the final destination,
            // not spring-animation intermediate values.
            camera2Engine.requestAdaptiveZoom(displayZoom, destinationZoom)
            zoomTargetRef[0] = destinationZoom
            appliedZoomRef[0] = displayZoom
            if (publishToUi) zoomDisplayState.floatValue = displayZoom
            camera2Engine.setDisplayMag(displayZoom)
            return
        }
        val factor = lensFactor()
        val logical = isFrontCamera || isLogicalCameraMode()
        val wantedRatio = if (logical) displayToHal(displayZoom) else displayZoom / factor
        if (logical && !isFrontCamera) subOneWantedRef[0] = wantedRatio
        var ratio = wantedRatio.coerceIn(minZoomRatio, maxZoomRatio)
        var swZoom = if (camera2Active && !isFrontCamera && !logical) {
            softwareZoomFor(factor, wantedRatio, ratio)
        } else 1f
        if (experimentalUltraWideSupported() && !isFrontCamera && displayZoom < 1f &&
            activePhysicalLens()?.type == LensType.ULTRAWIDE
        ) {
            // Below 1x: keep the HAL at the ultra-wide's full field of view
            // (no HAL crop, hence no warping/blocking) and crop in GL.
            // Same crop ratio is applied to stills, so photo/video FOV match.
            ratio = 1f
            swZoom = (displayZoom / factor).coerceAtLeast(1f)
            camera2Engine.stillCropRatio = swZoom
            android.util.Log.i(
                "LensSwitch",
                "UW GL crop requested=$displayZoom uwFactor=$factor glCrop=$swZoom " +
                    "halRatio=$ratio range=$minZoomRatio-$maxZoomRatio active=$activePhysicalId"
            )
        } else {
            camera2Engine.stillCropRatio = 1f
        }
        val shown = if (logical) halToDisplay(ratio)
            else ratio * swZoom * factor
        zoomTargetRef[0] = shown
        appliedZoomRef[0] = shown
        if (publishToUi) zoomDisplayState.floatValue = shown
        try {
            if (camera2Active) {
                camera2Engine.setCameraMag(ratio * factor)
                camera2Engine.setZoom(ratio)
                camera2Engine.setSoftwareZoom(swZoom)
            } else {
                val lo = minZoomRatio
                if (logical && !isFrontCamera && subOneGuard.compensating && lo < 0.9f && wantedRatio < 0.999f) {
                    // HAL ignores the zoom ratio below 1.0x: keep the full ultra-wide frame and crop it ourselves
                    val w = wantedRatio.coerceAtLeast(lo)
                    currentCamera?.cameraControl?.setZoomRatio(lo)
                    applySubOneCrop(lo / w)
                } else {
                    currentCamera?.cameraControl?.setZoomRatio(ratio)
                    if (subOneCropFrac[0] < 0.999f) applySubOneCrop(1f)
                }
                if (TransitionTuning.zoomInterpolationEnabled && springLoopActive) {
                    val targetMag = exp(springTargetLog[0])
                    val bridge = (targetMag / shown.coerceAtLeast(0.05f)).coerceIn(1f, 1.10f)
                    visualBridgeScaleState.floatValue = 1f + (bridge - 1f) * 0.45f
                } else {
                    visualBridgeScaleState.floatValue = 1f
                }
            }
        } catch (_: Exception) {}
    }

    // Clean adaptive group restart: the desired sensor is spent in
    // the current session (removed earlier) or died after re-add.
    // This is not a runtime failure: rebind a fresh group with that
    // sensor initial at the destination zoom, without counting it
    // toward the runtime retry gate and without an unsupported
    // verdict unless the restart itself fails / deaths repeat.
    camera2Engine.onAdaptiveRestartNeeded = { desiredId, reason ->
        runOnMain {
            val destinationZoom = zoomTargetRef[0].takeIf { it > 0f }
                ?: appliedZoomRef[0]
            val desiredLens = effectiveLenses()
                .firstOrNull { it.id == desiredId }
            AppLog.w(
                "AdaptiveMultiCamera",
                "clean group restart desired=$desiredId " +
                    "zoom=$destinationZoom recording=" +
                    "${recordingActive()} reason=$reason"
            )
            adaptiveStatusText =
                "restarting adaptive group with sensor $desiredId: $reason"
            scope.launch {
                if (recordingActive()) {
                    // Hold-frame session swap; file/encoder/audio
                    // continue. Failure restores the previous group
                    // or raises the normal adaptive failure path.
                    val reached = try {
                        camera2Engine.restartAdaptiveRecordingGroup(
                            desiredId, destinationZoom
                        )
                    } catch (_: Exception) { false }
                    adaptiveStatusText =
                        camera2Engine.adaptiveStatus.describe()
                    if (reached && desiredLens != null) {
                        selectedLens = desiredLens.type
                        selectedLensId = desiredId
                        activePhysicalId = desiredId
                    }
                    applyDisplayZoom(
                        destinationZoom, true, destinationZoom
                    )
                } else {
                    try { camera2Engine.closeAll() } catch (_: Exception) {}
                    camera2Active = false
                    camera2Recording = false
                    if (desiredLens != null) {
                        selectedLens = desiredLens.type
                        selectedLensId = desiredId
                    }
                    bindRef[0]?.invoke(
                        desiredLens?.type ?: selectedLens,
                        isFrontCamera, destinationZoom, desiredId
                    )
                }
            }
        }
    }

    fun desiredCameraLens(displayZoom: Float): CameraLens? {
        val list = effectiveLenses()
        if (list.isEmpty()) return null
        // Switch at the physical sensor's 1x boundary, not 95% of it.
        // A dedicated tele sensor cannot produce display zoom below its optical
        // factor; compare against that detected factor so zoom-out remains reachable.
        // The requested value is
        // evaluated before applyDisplayZoom clamps it to the active sensor.
        val activeId = activePhysicalId ?: selectedLensId ?: cameraPlan.lensIds[selectedLens]
        val activeIndex = list.indexOfFirst { it.id == activeId }
        val index = LensSwitchCoalescer.desiredLensIndex(
            list.map { it.zoomFactor }, displayZoom, activeIndex
        )
        return list.getOrNull(index) ?: list.first()
    }

    fun fallBackToCameraX(targetLens: LensType, targetId: String?, startDisplayZoom: Float) {
        // Horizon Lock and Dual exist only on the Camera2/GL pipelines: never
        // silently fall back to CameraX, which cannot level or composite.
        if (captureMode == CaptureMode.HORIZON_LOCK || captureMode == CaptureMode.DUAL_RECORDING ||
            captureMode == CaptureMode.TIMELAPSE || captureMode == CaptureMode.SLOW_MOTION ||
            captureMode == CaptureMode.CINEMATIC ||
            videoColorProfileNow() != VideoColorProfile.OFF) {
            Toast.makeText(
                context,
                tr("This lens is not available in this mode on this phone"),
                Toast.LENGTH_LONG
            ).show()
            // Stay on the current sensor and restore the zoom it is showing.
            val applied = appliedZoomRef[0].takeIf { it > 0f } ?: zoomTargetRef[0]
            zoomTargetRef[0] = applied
            zoomDisplayState.floatValue = applied
            return
        }
        if (captureMode == CaptureMode.VIDEO) physicalEngineFailed = true
        selectedLens = targetLens
        selectedLensId = targetId ?: cameraPlan.lensIds[targetLens]
        scope.launch { bindRef[0]?.invoke(targetLens, isFrontCamera, startDisplayZoom, targetId) }
    }

    fun executeSwitchLens(targetLens: LensType, startDisplayZoom: Float = targetLens.zoomFactor, targetId: String? = null) {
        if (isSwitchingLens || captureAcquisitionActive()) return
        if (camera2Active) {
            val id = targetId ?: cameraPlan.lensIds[targetLens] ?: return
            val profile = videoColorProfileNow()
            if (profile != VideoColorProfile.OFF &&
                !caps.supportsVideoColorProfile(profile, id)
            ) {
                Toast.makeText(
                    context,
                    tr("This lens does not support the selected video color profile"),
                    Toast.LENGTH_LONG
                ).show()
                val applied = appliedZoomRef[0].takeIf { it > 0f } ?: zoomTargetRef[0]
                zoomTargetRef[0] = applied
                zoomDisplayState.floatValue = applied
                return
            }
            // Experimental UW: open the logical camera and force the UW
            // physical sensor via OutputConfiguration; never openCamera()
            // an unlisted physical child directly.
            val uwAlternative = experimentalUltraWideSupported() &&
                supportsNativeLensSwitching() && targetLens == LensType.ULTRAWIDE &&
                startDisplayZoom < 1f && cameraPlan.logicalId != null
            val logicalParentId = if (uwAlternative) cameraPlan.logicalId else null
            val deviceId = logicalParentId ?: id
            val current = camera2Engine.currentConfig
			val photoSession = captureMode == CaptureMode.PHOTO
			val reqFps = when (captureMode) {
                CaptureMode.LIVE -> liveSettings.fps
                // Retry 60 on the new lens even if the previous lens
                // fell back to 30: availability is per-sensor.
                CaptureMode.SLOW_MOTION -> 60
                CaptureMode.TIMELAPSE, CaptureMode.CINEMATIC -> 30
                else -> camera2Engine.currentConfig?.targetFps ?: (selectedFps.value ?: 30)
            }
			val cfg = if (photoSession) {
				camera2Engine.negotiateForPhoto(id, settings.photoAspectRatio.ratioValue, TransitionTuning.performanceMode, logicalParentId = logicalParentId)
			} else {
				camera2Engine.negotiateAny(
					id = id,
					logicalParentId = logicalParentId,
					preferred = if (captureMode == CaptureMode.SLOW_MOTION) {
                        VideoRes.FHD_1080
                    } else {
                        current?.res ?: selectedRes
                    },
					targetFps = reqFps,
					allowFpsFallback = videoColorProfileNow() == VideoColorProfile.OFF &&
                        (captureMode == CaptureMode.LIVE ||
                            captureMode == CaptureMode.SLOW_MOTION ||
                            !supportsNativeLensSwitching()),
                    preferFpsOverResolution = captureMode == CaptureMode.SLOW_MOTION
				)
			}
			if (cfg == null) {
                if (uwAlternative) {
                    uwAlternativeFailed = true
                    uwAlternativeFailureReason =
                        "no supported logical session for physical $id"
                    uwAlternativeActive = false
                    android.util.Log.w(
                        "CameraRoute",
                        "UW alternative negotiation failed: $uwAlternativeFailureReason; " +
                            "native route, saved setting kept"
                    )
                    scope.launch {
                        bindRef[0]?.invoke(targetLens, isFrontCamera, startDisplayZoom, null)
                    }
                    return
                }
                if (videoColorProfileNow() != VideoColorProfile.OFF) {
                    Toast.makeText(
                        context,
                        tr("This lens does not support the selected video color profile"),
                        Toast.LENGTH_LONG
                    ).show()
                    val applied = appliedZoomRef[0].takeIf { it > 0f } ?: zoomTargetRef[0]
                    zoomTargetRef[0] = applied
                    zoomDisplayState.floatValue = applied
                    return
                }
                if (captureMode == CaptureMode.LIVE) {
			        scope.launch { bindRef[0]?.invoke(targetLens, isFrontCamera, startDisplayZoom, id) }
                    return
                }
                android.util.Log.w("CameraRoute", "Camera2 cannot switch to ${targetLens.label}; retrying with CameraX")
                fallBackToCameraX(targetLens, id, startDisplayZoom)
                return
            }
            if (camera2Recording && videoColorProfileNow() == VideoColorProfile.LOG10 &&
                (cfg.recordSize != current?.recordSize || cfg.targetFps != current.targetFps)
            ) {
                Toast.makeText(
                    context,
                    tr("This lens does not support the selected video color profile"),
                    Toast.LENGTH_LONG
                ).show()
                val applied = appliedZoomRef[0].takeIf { it > 0f } ?: zoomTargetRef[0]
                zoomTargetRef[0] = applied
                zoomDisplayState.floatValue = applied
                return
            }
            val factor = if (id == cameraPlan.logicalId) 1f
                else effectiveLenses().firstOrNull { it.id == id }?.zoomFactor
                    ?: sensorZoomFactor(targetLens)
            val wantedRatio = startDisplayZoom / factor
            val ratio = wantedRatio.coerceIn(cfg.zoomMin, cfg.zoomMax)
            val swNew = softwareZoomFor(factor, wantedRatio, ratio)
            val magOld = appliedZoomRef[0].takeIf { it > 0f } ?: zoomTargetRef[0]
            val magHw = factor * ratio
            val magNew = magHw * swNew
            camera2Engine.setSoftwareZoom(swNew)
            zoomTargetRef[0] = startDisplayZoom
            zoomDisplayState.floatValue = startDisplayZoom
            isSwitchingLens = true
            pendingZoomRef[0] = 0f
            scope.launch {
                var switched = false
                var switchFailed = false
                try {
                    if (camera2Engine.switchCamera(
                            deviceId, cfg, ratio, magOld, magNew, magHw,
                            forcedPhysicalCameraId = if (uwAlternative) id else null
                        )) {
                        switched = true
                        selectedLens = targetLens
                        selectedLensId = id
                        minZoomRatio = cfg.zoomMin
                        maxZoomRatio = cfg.zoomMax
                        activeCameraId = deviceId
                        uwAlternativeActive = uwAlternative
                        // UW candidate fallback may have configured a
                        // smaller exact combination: show what is real.
                        val actualCfg = camera2Engine.currentConfig ?: cfg
                        activeVideoRes = actualCfg.res
                        activeFpsLabel = "${actualCfg.targetFps} FPS"
                        if (captureMode == CaptureMode.SLOW_MOTION) {
                            slowNativeForActiveLens =
                                camera2Engine.negotiateSlowMotion(id, settings.slowMotionRate) != null
                        }
                        if (captureMode == CaptureMode.LIVE) {
                            liveController.setCameraFormat(cfg.res, cfg.targetFps)
                        } else if (captureMode != CaptureMode.SLOW_MOTION &&
                            reqFps >= 60 && cfg.targetFps < reqFps) {
                            selectedFps = TargetFps.FPS_30
                            settings.lastFps = TargetFps.FPS_30
                            settings.save()
                        }
                        zoomTargetRef[0] = magNew
                        appliedZoomRef[0] = magNew
                        zoomDisplayState.floatValue = magNew
                    } else switchFailed = true
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    switchFailed = true
                    android.util.Log.w("CameraRoute", "Camera2 lens switch failed for ${targetLens.label}", error)
                } finally {
                    isSwitchingLens = false
                }
                if (!switched && switchFailed) {
                    if (uwAlternative) {
                        // Session-only failure: keep the saved setting,
                        // do not poison the physical engine, rebind native.
                        uwAlternativeFailed = true
                        uwAlternativeFailureReason =
                            camera2Engine.lastSessionFailureReason
                                ?: "logical session with physical $id failed"
                        uwAlternativeActive = false
                        android.util.Log.w(
                            "CameraRoute",
                            "UW alternative failed: $uwAlternativeFailureReason; " +
                                "native route, saved setting kept"
                        )
                        bindRef[0]?.invoke(targetLens, isFrontCamera, startDisplayZoom, null)
                        return@launch
                    }
                    if (captureMode == CaptureMode.LIVE) {
                        bindRef[0]?.invoke(targetLens, isFrontCamera, startDisplayZoom, id)
                        return@launch
                    }
                    android.util.Log.w("CameraRoute", "Camera2 failed to switch to ${targetLens.label}; retrying with CameraX")
                    fallBackToCameraX(targetLens, id, startDisplayZoom)
                    return@launch
                }
                val pend = pendingZoomRef[0]
                pendingZoomRef[0] = 0f
                val pendingTarget = pendingSwitchTargetRef[0]
                pendingSwitchTargetRef[0] = null
                if (switched) {
                    val startedAt = switchRequestStartedAtRef[0]
                    if (startedAt > 0L) {
                        android.util.Log.i(
                            "LensSwitch",
                            "opened $id in " +
                                (android.os.SystemClock.elapsedRealtime() - startedAt) +
                                "ms requested=${switchRequestedIdsRef} " +
                                "skippedIntermediates=" +
                                LensSwitchCoalescer.skippedIntermediates(
                                    switchRequestedIdsRef, id
                                )
                        )
                        switchRequestStartedAtRef[0] = 0L
                    }
                }
                if (switched && (pend > 0f || pendingTarget != null)) {
                    // Only the LATEST target recorded while this switch was
                    // in flight is chained, immediately: intermediate lenses
                    // crossed during the reopen are never opened.
                    val latestZoom = pendingTarget?.second ?: pend
                    val nextObj = pendingTarget?.let { target ->
                        cameraPlan.lenses.firstOrNull { it.id == target.third }
                    } ?: desiredCameraLens(latestZoom)
                    val activeId = selectedLensId ?: cameraPlan.lensIds[selectedLens]
                    if (nextObj != null && nextObj.id != activeId) {
                        executeSwitchLens(nextObj.type, latestZoom, nextObj.id)
                    } else if (latestZoom > 0f) {
                        applyDisplayZoom(latestZoom, true)
                    }
                }
            }
            return
        }
        if (activeRecording != null) return
        zoomTargetRef[0] = startDisplayZoom
        zoomDisplayState.floatValue = startDisplayZoom
    }

    /** Cancel any pending coalesced switch and reset its flags. */
    fun cancelPendingLensSwitch() {
        // A deferred pair change that has not started is cancelled
        // by any rebind/mode/front change. An executing one is not:
        // its guard stays until the destination pair is active.
        deferredAdaptiveTargetRef[0] = null
        deferredAdaptiveStillSinceRef[0] = 0L
        deferredAdaptiveJobRef[0]?.cancel()
        deferredAdaptiveJobRef[0] = null
        val wasCoalescing = switchCoalescingRef[0]
        switchGenerationRef[0] += 1L
        val gateId = adaptiveSwitchBindGate.bindingLensId
        val cancelledScheduled =
            adaptiveSwitchBindGate.cancelScheduled(gateId)
        // Never coroutine-cancel a running partner swap halfway
        // through closing/opening devices: that left partial state
        // and black preview. Only a scheduled coalesce job cancels;
        // a running swap finishes and chains the latest destination.
        if (cancelledScheduled || gateId == null) {
            switchCoalesceJobRef[0]?.cancel()
            switchCoalesceJobRef[0] = null
        }
        pendingSwitchTargetRef[0] = null
        pendingZoomRef[0] = 0f
        switchCoalescingRef[0] = false
        adaptiveSwitchBindGate.cancelPending()
        if (wasCoalescing) isSwitchingLens = false
        switchRequestedIdsRef.clear()
        chipCalibrationGenerationRef[0] += 1L
        chipCalibrationJobRef[0]?.cancel()
    }

    DisposableEffect(Unit) {
        onDispose { cancelPendingLensSwitch() }
    }

    /**
     * Serialized, coalescing lens-switch entry point. A gesture crossing
     * several sensors (0.7 -> 1 -> 2.8 -> 9.7) opens only the final sensor:
     * requests during the coalesce window or while a switch is in flight
     * replace the pending target instead of queueing intermediate reopens.
     * The active sensor keeps streaming during the window (preview
     * continuity via display magnification + the GL hold bridge).
     * [immediate] is for known destinations (lens chip / animated zoom to a
     * chosen factor), where waiting would only add lag.
     */
    fun switchLens(
        targetLens: LensType,
        startDisplayZoom: Float = targetLens.zoomFactor,
        targetId: String? = null,
        immediate: Boolean = false
    ) {
        if (captureAcquisitionActive()) return
        // Crop follows the current spring frame, never jumps to the
        // destination while a pair swap/bind is running.
        val currentZoom = if (springLoopActive) {
            exp(springCurrentLog[0])
        } else startDisplayZoom
        val id = targetId ?: cameraPlan.lensIds[targetLens]
        if (id != null && adaptiveSwitchBindGate.bindingLensId != null) {
            // A bind/reconfigure is already running (adaptive status
            // may briefly read inactive while sessions swap). Same
            // lens: zoom only, never a second bind. Different lens:
            // latest pending, chained once when the bind finishes.
            when (adaptiveSwitchBindGate.request(id)) {
                AdaptiveSwitchBindGate.RequestDecision
                    .IGNORE_ALREADY_BINDING -> {
                    pendingZoomRef[0] = startDisplayZoom
                    zoomTargetRef[0] = startDisplayZoom
                    applyDisplayZoom(currentZoom, true, startDisplayZoom)
                }
                AdaptiveSwitchBindGate.RequestDecision.PENDING_LATEST -> {
                    pendingSwitchTargetRef[0] =
                        Triple(targetLens, startDisplayZoom, id)
                    pendingZoomRef[0] = startDisplayZoom
                    zoomTargetRef[0] = startDisplayZoom
                    applyDisplayZoom(currentZoom, true, startDisplayZoom)
                }
                AdaptiveSwitchBindGate.RequestDecision.SCHEDULE -> Unit
            }
            return
        }
        if (adaptiveActive && camera2Active && id != null) {
            if (camera2Engine.adaptiveContains(id)) {
                if (adaptiveSwitchBindGate.bindingLensId != null &&
                    adaptiveSwitchBindGate.bindingLensId != id
                ) {
                    // A bind/reconfigure to an outside lens is already
                    // running and cannot be cancelled safely; returning
                    // inside the group becomes the latest pending
                    // destination, chained once when that bind finishes.
                    adaptiveSwitchBindGate.request(id)
                    pendingSwitchTargetRef[0] =
                        Triple(targetLens, startDisplayZoom, id)
                    pendingZoomRef[0] = startDisplayZoom
                    applyDisplayZoom(currentZoom, true, startDisplayZoom)
                    return
                }
                cancelPendingLensSwitch()
                adaptiveSwitchBindGate.cancelPending()
                isSwitchingLens = false
                // Selected/active follow the displayed sensor from
                // adaptive status, not the requested destination:
                // optimistic selection showed 0.5x selected while
                // the ultra-wide had not actually entered.
                applyDisplayZoom(currentZoom, true, startDisplayZoom)
            } else {
                // Outside the simultaneous group, including while
                // recording: coalesce to the final destination, then
                // bind a group containing it. During recording the
                // engine reconfigures only the camera sessions under
                // a GL hold frame; encoder/muxer/audio/file continue
                // and the tele is never left as a crop of the old lens.
                when (adaptiveSwitchBindGate.request(id)) {
                    AdaptiveSwitchBindGate.RequestDecision
                        .IGNORE_ALREADY_BINDING -> {
                        // Long animation: spring frames for the lens
                        // already being bound update zoom only.
                        pendingZoomRef[0] = startDisplayZoom
                        zoomTargetRef[0] = startDisplayZoom
                        applyDisplayZoom(currentZoom, true, startDisplayZoom)
                        return
                    }
                    AdaptiveSwitchBindGate.RequestDecision.PENDING_LATEST -> {
                        pendingSwitchTargetRef[0] =
                            Triple(targetLens, startDisplayZoom, id)
                        pendingZoomRef[0] = startDisplayZoom
                        zoomTargetRef[0] = startDisplayZoom
                        applyDisplayZoom(currentZoom, true, startDisplayZoom)
                        return
                    }
                    AdaptiveSwitchBindGate.RequestDecision.SCHEDULE -> Unit
                }
                val pendingId = pendingSwitchTargetRef[0]?.third
                switchGenerationRef[0] =
                    AdaptiveMultiCamera.nextSwitchGeneration(
                        switchGenerationRef[0], pendingId, id
                    )
                val generation = switchGenerationRef[0]
                if (pendingId == id && switchCoalesceJobRef[0] != null &&
                    !immediate
                ) {
                    pendingSwitchTargetRef[0] =
                        Triple(targetLens, startDisplayZoom, id)
                    pendingZoomRef[0] = startDisplayZoom
                    return
                }
                val request = AdaptiveDestination(
                    lensId = id,
                    displayZoom = startDisplayZoom,
                    generation = generation
                )
                val decision = AdaptiveMultiCamera.coalesceDecision(
                    activeLensId = activePhysicalId,
                    request = request,
                    latestGeneration = switchGenerationRef[0],
                    switchInFlight = switchCoalesceJobRef[0] != null,
                    immediate = immediate
                )
                if (decision == AdaptiveCoalesceDecision.OBSOLETE) return
                val restart = AdaptiveMultiCamera.shouldRestartCoalesceWindow(
                    pendingSwitchTargetRef[0] != null,
                    pendingSwitchTargetRef[0]?.third,
                    id
                )
                pendingSwitchTargetRef[0] = Triple(targetLens, startDisplayZoom, id)
                pendingZoomRef[0] = startDisplayZoom
                if (immediate || restart || switchCoalesceJobRef[0] == null) {
                    switchCoalesceJobRef[0]?.cancel()
                    switchCoalesceJobRef[0] = scope.launch {
                        if (!immediate) delay(180L)
                        val latest = AdaptiveMultiCamera.destinationAfterWindow(
                            activePhysicalId,
                            AdaptiveMultiCamera.latestDestination(
                                listOf(request)
                            )
                        )
                        if (latest == null ||
                            AdaptiveMultiCamera.isObsolete(
                                generation, switchGenerationRef[0]
                            )
                        ) {
                            switchCoalesceJobRef[0] = null
                            adaptiveSwitchBindGate.finishBind(request.lensId)
                            return@launch
                        }
                        val pending = pendingSwitchTargetRef[0]
                            ?: run {
                                switchCoalesceJobRef[0] = null
                                adaptiveSwitchBindGate.finishBind(
                                    request.lensId
                                )
                                return@launch
                            }
                        pendingSwitchTargetRef[0] = null
                        switchCoalesceJobRef[0] = null
                        if (!adaptiveSwitchBindGate.beginBind(pending.third)) {
                            adaptiveSwitchBindGate.finishBind(request.lensId)
                            return@launch
                        }
                        try {
                            if (recordingActive()) {
                                val reached = camera2Engine
                                    .reconfigureAdaptiveRecording(
                                        pending.third, pending.second
                                    )
                                adaptiveStatusText =
                                    camera2Engine.adaptiveStatus.describe()
                                if (reached) {
                                    val displayedId = camera2Engine
                                        .adaptiveStatus.displayedLensId
                                    effectiveLenses().firstOrNull {
                                        it.id == displayedId
                                    }?.let { lens ->
                                        selectedLens = lens.type
                                        selectedLensId = lens.id
                                        activePhysicalId = lens.id
                                    }
                                }
                                val latestZoom = pendingZoomRef[0]
                                    .takeIf { it > 0f } ?: pending.second
                                pendingZoomRef[0] = 0f
                                applyDisplayZoom(latestZoom, true)
                            } else {
                                // Stability first: crossing to a
                                // third sensor is a full adjacent-pair
                                // rebind under the existing bind/hold
                                // path. Partner-only sequencing was
                                // faster in theory but repeatedly left
                                // sensors unswitched/black in the field.
                                bindRef[0]?.invoke(
                                    pending.first, isFrontCamera,
                                    pending.second, pending.third
                                )
                                val latestZoom = pendingZoomRef[0]
                                pendingZoomRef[0] = 0f
                                val shownZoom = if (springLoopActive) {
                                    exp(springCurrentLog[0])
                                } else if (latestZoom > 0f) {
                                    latestZoom
                                } else pending.second
                                applyDisplayZoom(
                                    shownZoom, true, pending.second
                                )
                            }
                        } finally {
                            val nextId = adaptiveSwitchBindGate
                                .finishBind(pending.third)
                            val next = pendingSwitchTargetRef[0]
                            if (nextId != null && next != null &&
                                next.third == nextId
                            ) {
                                pendingSwitchTargetRef[0] = null
                                switchLens(
                                    next.first, next.second, next.third,
                                    immediate = true
                                )
                            }
                        }
                    }
                }
            }
            return
        }
        if (!camera2Active || id == null) {
            executeSwitchLens(targetLens, startDisplayZoom, targetId)
            return
        }
        val activeId = selectedLensId ?: cameraPlan.lensIds[selectedLens]
        val decision = LensSwitchCoalescer.decide(
            activeCameraId = activeId,
            target = LensSwitchCoalescer.Target(id, startDisplayZoom),
            // While coalescing, a new desired lens restarts the debounce
            // instead of merely replacing the pending target.
            switchInFlight = isSwitchingLens && !switchCoalescingRef[0],
            immediate = immediate
        )
        when (decision) {
            LensSwitchCoalescer.Decision.ALREADY_ACTIVE -> {
                // Gesture returned to the active sensor during the
                // debounce window: cancel the pending job/target so the
                // intermediate lens is never opened, then apply zoom.
                if (switchCoalescingRef[0] || pendingSwitchTargetRef[0] != null) {
                    android.util.Log.i(
                        "LensSwitch",
                        "debounce returned to active sensor $id; pending switch cancelled"
                    )
                }
                cancelPendingLensSwitch()
                isSwitchingLens = false
                zoomTargetRef[0] = startDisplayZoom
                applyDisplayZoom(currentZoom, true, startDisplayZoom)
            }
            LensSwitchCoalescer.Decision.EXECUTE -> {
                // A known destination supersedes any pending coalesce job.
                switchGenerationRef[0] += 1L
                switchCoalescingRef[0] = false
                switchCoalesceJobRef[0]?.cancel()
                pendingSwitchTargetRef[0] = null
                switchRequestedIdsRef.clear()
                switchRequestedIdsRef += id
                switchRequestStartedAtRef[0] = android.os.SystemClock.elapsedRealtime()
                executeSwitchLens(targetLens, startDisplayZoom, id)
            }
            LensSwitchCoalescer.Decision.PENDING_LATEST -> {
                // Latest target replaces pending; generation is NOT bumped,
                // the in-flight/coalesce job must still execute this target.
                pendingSwitchTargetRef[0] = Triple(targetLens, startDisplayZoom, id)
                pendingZoomRef[0] = startDisplayZoom
                if (id !in switchRequestedIdsRef) switchRequestedIdsRef += id
            }
            LensSwitchCoalescer.Decision.COALESCE -> {
                switchGenerationRef[0] += 1L
                val generation = switchGenerationRef[0]
                pendingSwitchTargetRef[0] = Triple(targetLens, startDisplayZoom, id)
                pendingZoomRef[0] = startDisplayZoom
                switchRequestedIdsRef.clear()
                switchRequestedIdsRef += id
                switchRequestStartedAtRef[0] = android.os.SystemClock.elapsedRealtime()
                // Serialize from now on; the old sensor keeps streaming
                // during the window, so the preview never freezes while
                // intermediate targets are being skipped.
                isSwitchingLens = true
                switchCoalescingRef[0] = true
                switchCoalesceJobRef[0]?.cancel()
                switchCoalesceJobRef[0] = scope.launch {
                    delay(LensSwitchCoalescer.COALESCE_WINDOW_MS)
                    if (!LensSwitchCoalescer.isCurrentGeneration(
                            generation, switchGenerationRef[0]
                        )
                    ) {
                        android.util.Log.i(
                            "LensSwitch",
                            "skipped stale coalesce generation $generation " +
                                "(latest ${switchGenerationRef[0]})"
                        )
                        return@launch
                    }
                    val latest = pendingSwitchTargetRef[0]
                    pendingSwitchTargetRef[0] = null
                    val activeNow = selectedLensId ?: cameraPlan.lensIds[selectedLens]
                    val toOpen = LensSwitchCoalescer.targetAfterWindow(
                        activeNow,
                        latest?.let { LensSwitchCoalescer.Target(it.third, it.second) }
                    )
                    switchCoalescingRef[0] = false
                    isSwitchingLens = false
                    if (toOpen == null || latest == null) {
                        val pend = pendingZoomRef[0]
                        pendingZoomRef[0] = 0f
                        if (pend > 0f) applyDisplayZoom(pend, true)
                        android.util.Log.i(
                            "LensSwitch",
                            "coalesced gesture returned to active sensor $activeNow; no reopen"
                        )
                    } else {
                        val skipped = LensSwitchCoalescer.skippedIntermediates(
                            switchRequestedIdsRef, toOpen.cameraId
                        )
                        android.util.Log.i(
                            "LensSwitch",
                            "coalesced ${switchRequestedIdsRef} -> ${toOpen.cameraId} " +
                                "skippedIntermediates=$skipped windowMs=" +
                                LensSwitchCoalescer.COALESCE_WINDOW_MS
                        )
                        executeSwitchLens(latest.first, latest.second, latest.third)
                    }
                }
            }
        }
    }

    /**
     * Logical rear cameras Dual can route lenses through, hidden logical
     * first like Photo/Video, with their real zoom-ratio ranges. A logical
     * camera whose range reaches below 1 reaches the ultra-wide natively.
     */
    fun dualLogicalOptions(): List<DualLensRouting.LogicalOption> =
        listOfNotNull(cameraPlan.hiddenLogicalId, cameraPlan.logicalId)
            .distinct()
            .map { id ->
                val range = DualCameraCapability.zoomRangeOf(context, id)
                    ?: if (id == cameraPlan.logicalId) {
                        cameraPlan.logicalMinZoom to cameraPlan.logicalMaxZoom
                    } else {
                        1f to 1f
                    }
                DualLensRouting.LogicalOption(
                    id = id,
                    minZoom = range.first,
                    maxZoom = range.second,
                    concurrent = id in caps.dualRearCameraIds
                )
            }

    // ---- Deferred adaptive pair change (1.13.0) ----
    // Only the *timing* of an outside-pair destination changes:
    // up completes the live main-crop animation/gesture first, down
    // animates live to 1x on the main (pinch/slider: release, or
    // 200 ms still below 1x). Latest destination wins; returning
    // inside the pair before it starts cancels it.

    fun cancelDeferredAdaptivePairChange(reason: String) {
        val pending = deferredAdaptiveTargetRef[0] ?: return
        deferredAdaptiveTargetRef[0] = null
        deferredAdaptiveStillSinceRef[0] = 0L
        deferredAdaptiveJobRef[0]?.cancel()
        deferredAdaptiveJobRef[0] = null
        android.util.Log.i(
            "LensSwitch",
            "deferred adaptive pair change cancelled " +
                "dest=${pending.third} zoom=${pending.second} " +
                "reason=$reason"
        )
    }

    fun executeDeferredAdaptivePairChange(reason: String): Boolean {
        val pending = deferredAdaptiveTargetRef[0] ?: return false
        deferredAdaptiveTargetRef[0] = null
        deferredAdaptiveStillSinceRef[0] = 0L
        deferredAdaptiveJobRef[0]?.cancel()
        deferredAdaptiveJobRef[0] = null
        if (!adaptiveActive || !camera2Active || isFrontCamera ||
            camera2Engine.adaptiveContains(pending.third)
        ) {
            android.util.Log.i(
                "LensSwitch",
                "deferred adaptive pair change dropped " +
                    "dest=${pending.third} reason=$reason " +
                    "active=$adaptiveActive camera2=$camera2Active " +
                    "front=$isFrontCamera"
            )
            return false
        }
        // Latest zoom wins over the zoom at defer time.
        val latestZoom = zoomTargetRef[0].takeIf { it > 0f }
            ?: pending.second
        executingDeferredAdaptiveIdRef[0] = pending.third
        android.util.Log.i(
            "LensSwitch",
            "deferred adaptive pair change executing " +
                "dest=${pending.third} zoom=$latestZoom reason=$reason"
        )
        switchLens(pending.first, latestZoom, pending.third, immediate = true)
        return true
    }

    fun scheduleDeferredAdaptiveStillCheck() {
        deferredAdaptiveJobRef[0]?.cancel()
        deferredAdaptiveJobRef[0] = scope.launch {
            delay(AdaptiveDeferredPairChangePolicy.STILL_BELOW_ONE_MS)
            val pending = deferredAdaptiveTargetRef[0] ?: return@launch
            val stillSince = deferredAdaptiveStillSinceRef[0]
            val currentZoom = zoomTargetRef[0]
            if (deferredAdaptiveInputRef[0] ==
                AdaptiveZoomInput.GESTURE &&
                currentZoom < AdaptiveDeferredPairChangePolicy.MAIN_ZOOM &&
                stillSince > 0L &&
                SystemClock.elapsedRealtime() - stillSince >=
                AdaptiveDeferredPairChangePolicy.STILL_BELOW_ONE_MS &&
                desiredCameraLens(currentZoom)?.id == pending.third
            ) {
                executeDeferredAdaptivePairChange("still-below-1x")
            }
        }
    }

    /**
     * Records an adaptive destination. Returns true when the caller
     * must not start a switch now (deferred, cancelled, or the same
     * destination is already executing); false when it may execute
     * through the normal immediate path.
     */
    fun noteAdaptiveDestination(
        dest: CameraLens,
        currentZoom: Float,
        destinationZoom: Float,
        input: AdaptiveZoomInput,
        animationFinished: Boolean = false,
        gestureReleased: Boolean = false
    ): Boolean {
        if (camera2Engine.adaptiveContains(dest.id)) {
            if (executingDeferredAdaptiveIdRef[0] == dest.id) {
                executingDeferredAdaptiveIdRef[0] = null
            }
            cancelDeferredAdaptivePairChange("destination-in-pair")
            return true
        }
        if (adaptiveSwitchBindGate.bindingLensId != null) {
            // Change already started: latest destination is handled
            // by the existing bind gate / pending chain.
            return true
        }
        if (executingDeferredAdaptiveIdRef[0] == dest.id) {
            // Gate is free and the destination is still outside the
            // pair: the earlier change failed or fell back, so this
            // destination must be allowed to retry, not stuck.
            executingDeferredAdaptiveIdRef[0] = null
        }
        executingDeferredAdaptiveIdRef[0] = null
        val nowMs = SystemClock.elapsedRealtime()
        val stillBelowOneMs = if (
            input == AdaptiveZoomInput.GESTURE &&
            currentZoom < AdaptiveDeferredPairChangePolicy.MAIN_ZOOM
        ) {
            val lastZoom = deferredAdaptiveStillZoomRef[0]
            if (deferredAdaptiveStillSinceRef[0] == 0L ||
                lastZoom <= 0f ||
                abs(ln(currentZoom / lastZoom)) > 0.001f
            ) {
                deferredAdaptiveStillSinceRef[0] = nowMs
                deferredAdaptiveStillZoomRef[0] = currentZoom
                scheduleDeferredAdaptiveStillCheck()
            }
            nowMs - deferredAdaptiveStillSinceRef[0]
        } else {
            deferredAdaptiveStillSinceRef[0] = 0L
            0L
        }
        val decision = AdaptiveDeferredPairChangePolicy.decide(
            activePairFactors = camera2Engine.adaptivePairFactors,
            destinationFactor = dest.zoomFactor,
            input = input,
            currentZoom = currentZoom,
            animationFinished = animationFinished,
            gestureReleased = gestureReleased,
            stillBelowOneMs = stillBelowOneMs,
            hadDeferred = deferredAdaptiveTargetRef[0] != null
        )
        return when (decision) {
            AdaptiveDeferredDecision.EXECUTE -> {
                deferredAdaptiveTargetRef[0] =
                    Triple(dest.type, destinationZoom, dest.id)
                deferredAdaptiveInputRef[0] = input
                executeDeferredAdaptivePairChange(
                    when {
                        gestureReleased -> "gesture-release"
                        animationFinished -> "animation-finished"
                        else -> "reached-1x"
                    }
                )
                true
            }
            AdaptiveDeferredDecision.DEFER -> {
                val previous = deferredAdaptiveTargetRef[0]
                deferredAdaptiveTargetRef[0] =
                    Triple(dest.type, destinationZoom, dest.id)
                deferredAdaptiveInputRef[0] = input
                if (previous?.third != dest.id) {
                    android.util.Log.i(
                        "LensSwitch",
                        "deferred adaptive pair change dest=${dest.id} " +
                            "zoom=$destinationZoom current=$currentZoom " +
                            "input=$input pair=" +
                            "${camera2Engine.adaptivePairFactors}"
                    )
                }
                true
            }
            AdaptiveDeferredDecision.CANCEL -> {
                cancelDeferredAdaptivePairChange("destination-in-pair")
                true
            }
            AdaptiveDeferredDecision.IN_PAIR -> true
        }
    }

    /** Pinch/slider release: a deferred pair change starts now. */
    fun onZoomGestureFinished() {
        if (!adaptiveActive || !camera2Active || isFrontCamera) return
        val pending = deferredAdaptiveTargetRef[0] ?: return
        val latest = desiredCameraLens(zoomTargetRef[0])
        if (latest == null || latest.id != pending.third) {
            if (latest != null &&
                camera2Engine.adaptiveContains(latest.id)
            ) {
                cancelDeferredAdaptivePairChange("release-in-pair")
            }
            return
        }
        executeDeferredAdaptivePairChange("gesture-release")
    }

    fun pushZoom(
        requested: Float,
        publishToUi: Boolean = true,
        fromSpringAnimation: Boolean = false
    ) {
        if (timelapseRecording || slowMotionRecording) {
            // No lens/zoom change while a timelapse/slow motion is recording.
            if (publishToUi) zoomDisplayState.floatValue = zoomTargetRef[0]
            return
        }
        val (low, high) = zoomBounds()
        val displayZoom = requested.coerceIn(low, high)
        if (displayZoom != requested) {
            android.util.Log.i(
                "LensSwitch",
                "zoom UI clamp requested=$requested clamped=$displayZoom bounds=$low-$high " +
                    "active=$activePhysicalId range=$minZoomRatio-$maxZoomRatio"
            )
        }
        if (captureMode == CaptureMode.DUAL_RECORDING) {
            // Main 1x only in Dual, whatever gesture asked for zoom.
            zoomTargetRef[0] = 1f
            appliedZoomRef[0] = 1f
            if (publishToUi) zoomDisplayState.floatValue = 1f
            return
        }
        uwZoomRef[0] = displayZoom
        if (camera2Active) camera2Engine.setDisplayMag(displayZoom)
        if (adaptiveActive && camera2Active && !isFrontCamera) {
            val decisionZoom = if (fromSpringAnimation) {
                exp(springTargetLog[0])
            } else displayZoom
            val dest = desiredCameraLens(decisionZoom)
            zoomTargetRef[0] = decisionZoom
            if (publishToUi) zoomDisplayState.floatValue = displayZoom
            if (dest != null &&
                adaptiveSwitchBindGate.bindingLensId != null &&
                !camera2Engine.adaptiveContains(dest.id)
            ) {
                // A pair change already started: latest destination
                // wins through the existing bind gate, recording
                // included. Crop follows this frame on the anchor.
                switchLens(dest.type, decisionZoom, dest.id)
                applyDisplayZoom(displayZoom, publishToUi, decisionZoom)
                return
            }
            if (dest != null) {
                // Deferred pair change: outside-pair destinations
                // wait for animation end / gesture release /
                // still-below-1x; in-pair destinations cancel a
                // deferred change. Crop follows this frame live on
                // the current pair either way.
                val animationFinished = fromSpringAnimation &&
                    abs(ln(displayZoom / decisionZoom)) < 0.001f
                noteAdaptiveDestination(
                    dest = dest,
                    currentZoom = displayZoom,
                    destinationZoom = decisionZoom,
                    input = if (fromSpringAnimation) {
                        AdaptiveZoomInput.ANIMATION
                    } else {
                        AdaptiveZoomInput.GESTURE
                    },
                    animationFinished = animationFinished
                )
                if (camera2Engine.adaptiveContains(dest.id) &&
                    pendingSwitchTargetRef[0] != null
                ) {
                    cancelPendingLensSwitch()
                }
                // Destination is in zoomTargetRef; selected/active
                // are reconciled from displayed adaptive status.
            }
            applyDisplayZoom(displayZoom, publishToUi, decisionZoom)
            return
        }
        if (!isFrontCamera && experimentalUltraWideSupported() &&
            supportsNativeLensSwitching() && !isSwitchingLens &&
            !uwTransitionInFlight
        ) {
            // Only the 1x crossing transitions between alternative and
            // native. Direct 0.6 -> 3/10 goes to native logical zoom; the
            // HAL then owns tele switching, no physical tele path.
            val route = ultraWideRoute(displayZoom)
            if (route == UltraWideZoomPolicy.Route.ULTRA_WIDE_ALTERNATIVE &&
                !uwAlternativeActive
            ) {
                val uw = effectiveLenses().firstOrNull { it.type == LensType.ULTRAWIDE }
                if (uw != null) {
                    zoomTargetRef[0] = displayZoom
                    if (publishToUi) zoomDisplayState.floatValue = displayZoom
                    uwAlternativeActive = true
                    uwTransitionInFlight = true
                    if (camera2Active) {
                        switchLens(uw.type, displayZoom, uw.id)
                        uwTransitionInFlight = false
                    } else scope.launch {
                        try {
                            bindRef[0]?.invoke(uw.type, isFrontCamera, displayZoom, uw.id)
                        } finally { uwTransitionInFlight = false }
                    }
                    return
                }
            }
            if (route == UltraWideZoomPolicy.Route.NATIVE && uwAlternativeActive) {
                val dest = desiredCameraLens(displayZoom)
                val logicalId = cameraPlan.logicalId
                if (dest != null && logicalId != null) {
                    zoomTargetRef[0] = displayZoom
                    if (publishToUi) zoomDisplayState.floatValue = displayZoom
                    uwAlternativeActive = false
                    uwTransitionInFlight = true
                    // Rebind the original native route (CameraX where it
                    // was CameraX); never open the logical camera inside
                    // Camera2 just because the UW alternative used it.
                    scope.launch {
                        try {
                            bindRef[0]?.invoke(dest.type, isFrontCamera, displayZoom, null)
                        } finally { uwTransitionInFlight = false }
                    }
                    return
                }
            }
        }
        if (isSwitchingLens) {
            // Spring frames never decide the lens: the animation
            // destination (springTargetLog) is the pending target, so
            // intermediate values cannot overwrite it with lenses the
            // spring merely crosses.
            val decisionZoom = if (fromSpringAnimation) {
                exp(springTargetLog[0])
            } else displayZoom
            zoomTargetRef[0] = decisionZoom
            pendingZoomRef[0] = decisionZoom
            if (!isFrontCamera && camera2Active) {
                val latest = desiredCameraLens(decisionZoom)
                if (latest != null &&
                    LensSwitchCoalescer.shouldRestartDebounce(
                        switchCoalescingRef[0],
                        pendingSwitchTargetRef[0]?.third,
                        latest.id
                    )
                ) {
                    // Desired lens changed during pinch/slider: restart
                    // the debounce window from now.
                    switchLens(latest.type, decisionZoom, latest.id)
                } else if (latest != null) {
                    pendingSwitchTargetRef[0] = Triple(latest.type, decisionZoom, latest.id)
                    if (latest.id !in switchRequestedIdsRef) {
                        switchRequestedIdsRef += latest.id
                    }
                }
                // Preview continuity: the active sensor keeps streaming and
                // follows the gesture (digital/software bridge) while the
                // final sensor is being coalesced/opened.
                applyDisplayZoom(displayZoom, publishToUi)
            } else if (publishToUi) {
                zoomDisplayState.floatValue = displayZoom
            }
            return
        }
        if (!isFrontCamera && !isLogicalCameraMode() && (camera2Active || activeRecording == null)) {
            // Same rule when no switch is in flight: a spring frame that
            // crosses an intermediate lens after the destination sensor
            // already opened must not switch back to that intermediate.
            val decisionZoom = if (fromSpringAnimation) {
                exp(springTargetLog[0])
            } else displayZoom
            val targetObj = desiredCameraLens(decisionZoom)
            val currentId = selectedLensId ?: cameraPlan.lensIds[selectedLens]
            if (targetObj != null && targetObj.id != currentId) {
                // Keep selectedLensId tied to the sensor that is actually active.
                // switchLens updates it only after the new Camera2 session succeeds.
                zoomTargetRef[0] = decisionZoom
                if (publishToUi) zoomDisplayState.floatValue = displayZoom
                if (camera2Active) {
                    switchLens(targetObj.type, decisionZoom, targetObj.id)
                } else if (activeRecording == null) {
                    scope.launch { bindRef[0]?.invoke(targetObj.type, isFrontCamera, decisionZoom, targetObj.id) }
                }
                return
            }
        }
        applyDisplayZoom(displayZoom, publishToUi)
    }

    /** Immediate control from user gesture (pinch / slider): updates physics state without stutter. */
    fun userZoom(value: Float) {
        chipCalibrationGenerationRef[0] += 1L
        chipCalibrationJobRef[0]?.cancel()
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

    /** Continuous 120 Hz physics animation with velocity preservation. */
    fun animateZoomTo(value: Float) {
        chipCalibrationGenerationRef[0] += 1L
        chipCalibrationJobRef[0]?.cancel()
        val (low, high) = zoomBounds()
        val targetValue = value.coerceIn(low, high)
        val startValue = zoomTargetRef[0].coerceAtLeast(0.05f)
        if (!springLoopActive) {
            springCurrentLog[0] = ln(startValue)
            springVelLog[0] = 0f
        }
        springTargetLog[0] = ln(targetValue.coerceAtLeast(0.05f))

        uwZoomRef[0] = targetValue
        if (adaptiveActive && camera2Active && !isFrontCamera) {
            // Same spring as normal mode, but an outside-pair
            // destination is deferred: up completes the animation
            // on the live main crop, down animates live to 1x on
            // the main and only then changes pair, continuing the
            // same spring on the ultra-wide. Spring frames in
            // pushZoom execute it at the right moment.
            val destObj = desiredCameraLens(targetValue)
            if (destObj != null) {
                if (adaptiveSwitchBindGate.bindingLensId != null &&
                    !camera2Engine.adaptiveContains(destObj.id)
                ) {
                    switchLens(
                        destObj.type, targetValue, destObj.id,
                        immediate = true
                    )
                } else {
                    noteAdaptiveDestination(
                        dest = destObj,
                        currentZoom = exp(springCurrentLog[0]),
                        destinationZoom = targetValue,
                        input = AdaptiveZoomInput.ANIMATION,
                        animationFinished =
                            abs(ln(targetValue / startValue)) < 0.001f
                    )
                }
            }
        } else if (camera2Active && !isFrontCamera && experimentalUltraWideSupported() &&
            supportsNativeLensSwitching() && !uwTransitionInFlight
        ) {
            val destObj = desiredCameraLens(targetValue)
            if (targetValue >= UltraWideZoomPolicy.EXIT_ABOVE && uwAlternativeActive &&
                destObj != null && cameraPlan.logicalId != null
            ) {
                uwAlternativeActive = false
                uwTransitionInFlight = true
                // Original native route rebind, not logical-in-Camera2.
                scope.launch {
                    try {
                        bindRef[0]?.invoke(destObj.type, isFrontCamera, targetValue, null)
                    } finally { uwTransitionInFlight = false }
                }
            } else if (targetValue < UltraWideZoomPolicy.ENTER_BELOW &&
                !uwAlternativeActive && destObj?.type == LensType.ULTRAWIDE
            ) {
                uwAlternativeActive = true
                uwTransitionInFlight = true
                switchLens(destObj.type, targetValue, destObj.id, immediate = true)
                uwTransitionInFlight = false
            }
        } else if (camera2Active && !isFrontCamera && !isLogicalCameraMode()) {
            // Known destination: open the final sensor directly instead of
            // letting the spring cross (and reopen) every intermediate lens.
            // The spring keeps publishing display zoom while the switch is
            // in flight, and only the latest pending target is chained.
            val destObj = desiredCameraLens(targetValue)
            val activeId = selectedLensId ?: cameraPlan.lensIds[selectedLens]
            if (destObj != null && destObj.id != activeId) {
                switchLens(destObj.type, targetValue, destObj.id, immediate = true)
            }
        }

        isActivelyZooming = true
        springLoopActive = true
    }

    /**
     * Lens chip tap. On the native logical route an unmeasured tele chip
     * only knows its optical estimate (e.g. 2.8x) while the HAL may switch
     * at ~3.0x, so asking for exactly the estimate never activates the
     * sensor and the threshold is never measured.
     *
     * Calibration is evidence-driven, not clock-driven:
     * 1. Coarse steps (+2.5%, max +15%) bracket the activation. Each step
     *    dwells until fresh capture results show the returned zoom has
     *    caught up with the request (bounded), because stepping on a fixed
     *    timer while results lag stacks requests and the transition sample
     *    then has a wide bracket that the filters discard.
     * 2. Activation must be confirmed by a stable run of results for the
     *    expected physical ID, not one flapping result.
     * 3. A coarse activation overshoots the switch by up to one coarse
     *    step, so the zoom drops below the bracket (clearing downward
     *    hysteresis, verified from fresh results) and re-crosses in 0.5%
     *    fine steps. The saved threshold is the first-active ratio of that
     *    tight crossing.
     * 4. A proven inactive->active bracket latches even when the passive
     *    transition sample is filtered out (transient low light / close
     *    focus / missing metadata): those filters reject unattributed
     *    switches, not a controlled measurement. If deactivation or the
     *    fine re-cross fails, the coarse bracket upper bound latches
     *    instead of returning to the estimate. Only a sensor that never
     *    activates returns to the requested estimate with nothing saved.
     *
     * Works on both logical routes: CameraX session capture callback and
     * Camera2 engine feed the same observation/sample path.
     */
    fun onLensChipClick(lens: CameraLens) {
        val requested = lens.zoomFactor
        animateZoomTo(requested)
        // CONTROL_ZOOM_RATIO threshold measurement needs API 30+; below
        // that the chip keeps its optical estimate (no calibration).
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
            isFrontCamera || !isLogicalCameraMode() || lens.zoomFactor <= 1.05f ||
            measuredThresholds[lens.id] != null || activePhysicalId == lens.id ||
            recordingActive()
        ) return
        val generation = chipCalibrationGenerationRef[0]
        val modeAtTap = captureMode
        val previousLensFactor = effectiveLenses()
            .filter { it.zoomFactor < requested - 0.01f }
            .maxOfOrNull { it.zoomFactor } ?: 1f
        fun stillValid(): Boolean =
            chipCalibrationGenerationRef[0] == generation &&
                !isFrontCamera && captureMode == modeAtTap && isLogicalCameraMode() &&
                !recordingActive()
        fun applyCalibrationZoom(zoom: Float) {
            springLoopActive = false
            springCurrentLog[0] = ln(zoom.coerceAtLeast(0.05f))
            springTargetLog[0] = springCurrentLog[0]
            springVelLog[0] = 0f
            zoomTargetRef[0] = zoom
            zoomDisplayState.floatValue = zoom
            applyDisplayZoom(zoom)
        }
        fun returnToRequested(reason: String) {
            android.util.Log.i(
                "LensSwitch",
                "chip calibration lens=${lens.id} requested=$requested $reason; " +
                    "returning to requested zoom, nothing saved"
            )
            applyCalibrationZoom(requested)
        }
        fun finishMeasured(measured: Float, how: String) {
            android.util.Log.i(
                "LensSwitch",
                "chip calibration lens=${lens.id} measured=$measured via=$how " +
                    "chip=${MultiCameraHelper.formatZoomLabel(measured)}"
            )
            // Latch UI to the sensor that is actually active, then land
            // exactly on the measured threshold so chip, label and zoom
            // agree and the sensor stays active.
            selectedLens = lens.type
            selectedLensId = lens.id
            activePhysicalId = lens.id
            applyCalibrationZoom(measured)
        }
        chipCalibrationJobRef[0] = scope.launch {
            // Wait for fresh capture results at [zoom]: minimum dwell plus
            // returned-zoom catch-up, bounded so a silent/quantizing HAL
            // cannot stall calibration. Returns the latest observation.
            suspend fun dwellAt(
                zoom: Float,
                minMs: Long = 350L,
                maxMs: Long = 1_000L,
                returnOnActivation: Boolean = true
            ): LensThresholdPolicy.Observation? {
                val startSeq = captureObservationSeqRef.get()
                val startedAt = android.os.SystemClock.elapsedRealtime()
                while (stillValid()) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
                    val observation = captureObservationRef.get()
                    if (returnOnActivation &&
                        LensThresholdPolicy.activationConfirmed(observation, lens.id) &&
                        observation != null && observation.sequence > startSeq &&
                        elapsed >= 180L
                    ) {
                        return observation
                    }
                    if (LensThresholdPolicy.dwellSatisfied(
                            startSeq, observation, elapsed, zoom, minMs, maxMs
                        )
                    ) {
                        return observation
                    }
                    delay(25L)
                }
                return captureObservationRef.get()
            }
            suspend fun waitMeasured(maxMs: Long = 600L): Float? {
                var waitedMs = 0L
                while (waitedMs < maxMs && stillValid()) {
                    measuredThresholds[lens.id]?.let { return it }
                    delay(25L); waitedMs += 25L
                }
                return measuredThresholds[lens.id]
            }
            fun discardReason(): String {
                val discard = lastThresholdDiscardRef.get()
                return if (discard?.first == lens.id) "discard=${discard.second}" else "discard=none"
            }
            fun observationLog(
                observation: LensThresholdPolicy.Observation?
            ): String =
                "active=${observation?.activeId} run=" +
                    "${observation?.consecutiveActiveResults} stale=" +
                    "${observation?.activeIdStaleResults} recent=" +
                    "${observation?.recentActiveIds} returnedZoom=" +
                    "${observation?.zoomRatio} iso=${observation?.iso} " +
                    "exposureNs=${observation?.exposureNs} focusDiopters=" +
                    "${observation?.focusDiopters} seq=${observation?.sequence}"
            // Latch a proven controlled bracket even when the passive
            // transition sample was filtered (low light, close focus,
            // missing metadata): inactive-then-active under our own
            // stepped requests is the measurement. Without this the
            // sensor visibly switched at ~10x, calibration walked back
            // to the 9.7x estimate, and the chip never latched.
            fun latchControlled(
                previousInactiveZoom: Float,
                activationZoom: Float,
                inactiveProven: Boolean,
                activationObservation: LensThresholdPolicy.Observation?,
                how: String,
                activationProofOverride: Boolean = false
            ): Boolean {
                val threshold = LensThresholdPolicy.controlledThreshold(
                    requestedZoom = requested,
                    opticalFactor = lens.zoomFactor,
                    previousInactiveZoom = previousInactiveZoom,
                    activationZoom = activationZoom,
                    inactiveConfirmed = inactiveProven,
                    activationConfirmed = activationProofOverride ||
                        LensThresholdPolicy.activationConfirmed(
                            activationObservation, lens.id
                        )
                ) ?: return false
                measuredThresholds = measuredThresholds + (lens.id to threshold)
                // Poor passive sample (low light / close focus / missing
                // metadata / wide bracket): the controlled bracket still
                // latches the chip for this session, but the threshold
                // is not persisted — conditions may have moved the real
                // switch, so the next session re-measures in better
                // conditions instead of inheriting a poor-sample value.
                val discard = lastThresholdDiscardRef.get()
                    ?.takeIf { it.first == lens.id }?.second
                val poorSample = discard != null &&
                    discard != LensThresholdPolicy.Discard.NONE
                if (!poorSample) {
                    lensThresholdStore.save(
                        cameraPlan.logicalId, lens.id, threshold
                    )
                }
                lastThresholdDiscardRef.set(null)
                android.util.Log.i(
                    "LensSwitch",
                    "chip calibration lens=${lens.id} latched=$threshold " +
                        "via=$how bracket=$previousInactiveZoom-$activationZoom " +
                        "inactiveProven=$inactiveProven " +
                        "sessionOnly=$poorSample discard=$discard " +
                        observationLog(activationObservation)
                )
                finishMeasured(threshold, how)
                return true
            }

            // Let the spring land on the estimate first.
            var waitedMs = 0L
            while (springLoopActive && waitedMs < 1800L) {
                delay(50L); waitedMs += 50L
                if (!stillValid()) return@launch
            }
            if (!stillValid()) return@launch
            springLoopActive = false
            // Fresh results at the estimate: the sensor may already be
            // active (stale UI state) or activate late after the spring.
            val atEstimate = dwellAt(requested, minMs = 300L, maxMs = 900L)
            if (!stillValid()) return@launch
            var previousInactive = requested
            var previousInactiveProven =
                LensThresholdPolicy.inactiveConfirmed(atEstimate, lens.id)
            var activationZoom: Float? = null
            var activationObservation: LensThresholdPolicy.Observation? = null
            var activationProofOverride = false
            val coarseSightings = mutableListOf<Float>()
            if (atEstimate?.activeId == lens.id &&
                atEstimate.activeIdStaleResults == 0
            ) coarseSightings += requested
            android.util.Log.i(
                "LensSwitch",
                "chip calibration lens=${lens.id} atEstimate=$requested " +
                    observationLog(atEstimate)
            )
            if (LensThresholdPolicy.activationConfirmed(atEstimate, lens.id)) {
                activationZoom = requested
                activationObservation = atEstimate
                previousInactive = requested / 1.025f
                previousInactiveProven = false
                waitMeasured()?.let { finishMeasured(it, "estimate"); return@launch }
                if (latchControlled(
                        previousInactive, requested, false, atEstimate,
                        "estimate-controlled"
                    )
                ) return@launch
            }

            // Coarse bracket, with one longer-dwell retry only when the
            // first pass could not trust its observations (stale results,
            // returned zoom never caught up, or an unconfirmed sighting).
            var coarsePass = 0
            while (activationZoom == null && coarsePass < 2) {
                coarsePass += 1
                var sawUnconfirmed = false
                var observationsTrustworthy = true
                for (step in LensThresholdPolicy.calibrationSteps(requested)) {
                    if (!stillValid()) return@launch
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} requested=$requested " +
                            "coarsePass=$coarsePass step=$step active=$activePhysicalId " +
                            "camera2=$camera2Active"
                    )
                    applyCalibrationZoom(step)
                    val observation = dwellAt(
                        step,
                        minMs = if (coarsePass == 1) 350L else 600L,
                        maxMs = if (coarsePass == 1) 1_000L else 1_400L
                    )
                    if (!stillValid()) return@launch
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} coarsePass=$coarsePass " +
                            "step=$step bracketLower=$previousInactive " +
                            observationLog(observation)
                    )
                    if (LensThresholdPolicy.activationConfirmed(observation, lens.id)) {
                        activationZoom = step
                        activationObservation = observation
                        break
                    }
                    if (observation?.activeId == lens.id) {
                        // Seen but not stable: hold this step longer
                        // instead of stepping past the switch.
                        sawUnconfirmed = true
                        val held = dwellAt(step, minMs = 500L, maxMs = 900L)
                        if (LensThresholdPolicy.activationConfirmed(held, lens.id)) {
                            activationZoom = step
                            activationObservation = held
                            break
                        }
                        // Fresh sighting at this step but no stable run
                        // (intermittent/flapping active ID). A sighting
                        // at a second distinct step is repeated proof;
                        // stop stepping up instead of walking to +10%.
                        val sighting = held?.takeIf {
                            it.activeId == lens.id &&
                                it.activeIdStaleResults == 0
                        } ?: observation.takeIf {
                            it.activeIdStaleResults == 0
                        }
                        if (sighting != null) {
                            coarseSightings += step
                            android.util.Log.i(
                                "LensSwitch",
                                "chip calibration lens=${lens.id} " +
                                    "unconfirmedSighting step=$step " +
                                    "sightings=$coarseSightings " +
                                    observationLog(sighting)
                            )
                            if (LensThresholdPolicy.repeatedActivationProof(
                                    coarseSightings, requested
                                )
                            ) {
                                activationZoom = step
                                activationObservation = sighting
                                activationProofOverride = true
                                break
                            }
                        }
                    }
                    val returnedCaughtUp = observation != null &&
                        observation.zoomRatio > 0f &&
                        kotlin.math.abs(observation.zoomRatio - step) / step <= 0.02f
                    if (returnedCaughtUp && observation?.activeId != lens.id) {
                        previousInactive = step
                        previousInactiveProven = LensThresholdPolicy
                            .inactiveConfirmed(observation, lens.id)
                    } else {
                        observationsTrustworthy = false
                    }
                }
                if (activationZoom == null && coarsePass == 1 &&
                    (sawUnconfirmed || !observationsTrustworthy)
                ) {
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} coarse pass inconclusive " +
                            "sawUnconfirmed=$sawUnconfirmed " +
                            "observationsTrustworthy=$observationsTrustworthy; " +
                            "retrying with longer dwell"
                    )
                    applyCalibrationZoom(requested)
                    val atRequested = dwellAt(
                        requested, minMs = 450L, maxMs = 1_200L
                    )
                    previousInactive = requested
                    previousInactiveProven = LensThresholdPolicy
                        .inactiveConfirmed(atRequested, lens.id)
                } else {
                    break
                }
            }
            val coarseActivation = activationZoom
            if (coarseActivation == null) {
                if (stillValid()) {
                    returnToRequested(
                        "never became active within +15% ${discardReason()}"
                    )
                }
                return@launch
            }
            // A valid coarse sample may already be tight enough.
            val coarseMeasured = waitMeasured()
            if (coarseMeasured != null &&
                !LensThresholdPolicy.needsFineConfirmation(previousInactive, coarseMeasured)
            ) {
                finishMeasured(coarseMeasured, "coarse")
                return@launch
            }
            if (coarseMeasured == null &&
                !LensThresholdPolicy.needsFineConfirmation(
                    previousInactive, coarseActivation
                ) && latchControlled(
                    previousInactive, coarseActivation,
                    previousInactiveProven, activationObservation,
                    "coarse-controlled", activationProofOverride
                )
            ) return@launch

            // Fine confirmation: drop below the bracket, prove from fresh
            // results that the target left, then re-cross in 0.5% steps to
            // narrow the latched upper bound. If deactivation or the
            // re-cross fails, the proven coarse bracket latches instead of
            // returning to the estimate. Two passes at most; the second
            // only when neither passive nor controlled evidence latched.
            var finePass = 0
            var bracketUpper: Float = coarseActivation
            while (finePass < 2) {
                finePass += 1
                var reset = LensThresholdPolicy.calibrationResetZoom(
                    requested, previousInactive, bracketUpper, previousLensFactor
                )
                var inactiveConfirmed = false
                var resetObservation: LensThresholdPolicy.Observation? = null
                for (dropAttempt in 0..5) {
                    if (!stillValid()) return@launch
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} finePass=$finePass " +
                            "reset=$reset bracket=$previousInactive-$bracketUpper " +
                            "dropAttempt=$dropAttempt ${discardReason()}"
                    )
                    applyCalibrationZoom(reset)
                    val observation = dwellAt(
                        reset, minMs = 450L, maxMs = 1_400L,
                        returnOnActivation = false
                    )
                    if (!stillValid()) return@launch
                    resetObservation = observation
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} finePass=$finePass " +
                            "resetResult=$reset dropAttempt=$dropAttempt " +
                            observationLog(observation)
                    )
                    if (LensThresholdPolicy.inactiveConfirmed(observation, lens.id)) {
                        inactiveConfirmed = true
                        break
                    }
                    // Downward hysteresis wider than expected: drop
                    // decisively below it, bounded by the previous lens,
                    // instead of giving up after shallow drops.
                    reset = LensThresholdPolicy.nextCalibrationResetZoom(
                        reset, requested, previousLensFactor, dropAttempt
                    ) ?: break
                }
                if (!inactiveConfirmed) {
                    // Cannot re-cross, so no tighter bound exists. Latch
                    // the proven coarse bracket: returning to the estimate
                    // would unswitch a sensor already seen active.
                    val measured = measuredThresholds[lens.id]
                    if (measured != null) {
                        finishMeasured(measured, "coarse-no-recross")
                    } else if (latchControlled(
                            previousInactive, bracketUpper,
                            previousInactiveProven, activationObservation,
                            "coarse-no-recross-controlled",
                            activationProofOverride
                        )
                    ) {
                        // Latched above.
                    } else if (stillValid()) {
                        returnToRequested(
                            "active but could not re-cross for confirmation " +
                                discardReason() + " " +
                                observationLog(resetObservation)
                        )
                    }
                    return@launch
                }
                var fineActivation: Float? = null
                var fineActivationObservation:
                    LensThresholdPolicy.Observation? = null
                var fineProofOverride = false
                val fineSightings = mutableListOf<Float>()
                var finePreviousInactive = reset
                var fineInactiveProven = true
                var fineStart = reset
                // A deep reset cleared hysteresis; jump back to the known
                // inactive bracket lower bound instead of fine-stepping
                // the whole excursion. Reactivation there is itself a
                // tighter proven bound and latches.
                if (reset < previousInactive * 0.99f) {
                    applyCalibrationZoom(previousInactive)
                    val atLower = dwellAt(
                        previousInactive, minMs = 400L, maxMs = 1_100L
                    )
                    if (!stillValid()) return@launch
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} finePass=$finePass " +
                            "recrossLower=$previousInactive reset=$reset " +
                            observationLog(atLower)
                    )
                    if (LensThresholdPolicy.activationConfirmed(atLower, lens.id)) {
                        if (latchControlled(
                                reset, previousInactive, true, atLower,
                                "recross-lower-bound-controlled"
                            )
                        ) return@launch
                        fineActivation = previousInactive
                        fineActivationObservation = atLower
                    } else {
                        fineStart = previousInactive
                        finePreviousInactive = previousInactive
                        fineInactiveProven = LensThresholdPolicy
                            .inactiveConfirmed(atLower, lens.id)
                    }
                }
                val fineUpper = minOf(bracketUpper * 1.005f, requested * 1.15f)
                for (step in if (fineActivation == null) {
                    LensThresholdPolicy.fineCalibrationSteps(fineStart, fineUpper)
                } else emptyList()) {
                    if (!stillValid()) return@launch
                    applyCalibrationZoom(step)
                    val observation = dwellAt(step, minMs = 300L, maxMs = 900L)
                    if (!stillValid()) return@launch
                    android.util.Log.i(
                        "LensSwitch",
                        "chip calibration lens=${lens.id} finePass=$finePass " +
                            "step=$step bracketLower=$finePreviousInactive " +
                            observationLog(observation)
                    )
                    if (LensThresholdPolicy.activationConfirmed(observation, lens.id)) {
                        fineActivation = step
                        fineActivationObservation = observation
                        break
                    }
                    if (observation?.activeId == lens.id) {
                        val held = dwellAt(step, minMs = 500L, maxMs = 900L)
                        if (LensThresholdPolicy.activationConfirmed(held, lens.id)) {
                            fineActivation = step
                            fineActivationObservation = held
                            break
                        }
                        val sighting = held?.takeIf {
                            it.activeId == lens.id &&
                                it.activeIdStaleResults == 0
                        } ?: observation.takeIf {
                            it.activeIdStaleResults == 0
                        }
                        if (sighting != null) {
                            fineSightings += step
                            android.util.Log.i(
                                "LensSwitch",
                                "chip calibration lens=${lens.id} " +
                                    "finePass=$finePass unconfirmedSighting " +
                                    "step=$step sightings=$fineSightings " +
                                    observationLog(sighting)
                            )
                            if (LensThresholdPolicy.repeatedActivationProof(
                                    fineSightings, requested
                                )
                            ) {
                                fineActivation = step
                                fineActivationObservation = sighting
                                fineProofOverride = true
                                break
                            }
                        }
                    }
                    if (observation != null && observation.activeId != lens.id &&
                        observation.zoomRatio > 0f &&
                        kotlin.math.abs(observation.zoomRatio - step) / step <= 0.02f
                    ) {
                        finePreviousInactive = step
                        fineInactiveProven = LensThresholdPolicy
                            .inactiveConfirmed(observation, lens.id)
                    }
                }
                if (fineActivation == null) {
                    // Light/focus may have moved the switch up since the
                    // coarse pass; probe a little above the bracket, still
                    // inside the +15% cap.
                    for (probe in listOf(bracketUpper * 1.01f, bracketUpper * 1.02f)) {
                        if (probe > requested * 1.15f || !stillValid()) break
                        applyCalibrationZoom(probe)
                        val observation = dwellAt(probe, minMs = 500L, maxMs = 1_200L)
                        android.util.Log.i(
                            "LensSwitch",
                            "chip calibration lens=${lens.id} finePass=$finePass " +
                                "probe=$probe " + observationLog(observation)
                        )
                        if (LensThresholdPolicy.activationConfirmed(observation, lens.id)) {
                            fineActivation = probe
                            fineActivationObservation = observation
                            break
                        }
                    }
                }
                if (fineActivation == null) {
                    // Re-cross missed (conditions moved the switch), but
                    // the coarse bracket was already proven: latch it
                    // rather than walking back to the estimate.
                    val measured = measuredThresholds[lens.id]
                    if (measured != null) {
                        finishMeasured(measured, "coarse-fine-missed")
                    } else if (latchControlled(
                            previousInactive, bracketUpper,
                            previousInactiveProven, activationObservation,
                            "coarse-fine-missed-controlled",
                            activationProofOverride
                        )
                    ) {
                        // Latched above.
                    } else if (stillValid()) {
                        returnToRequested(
                            "fine confirmation never re-activated ${discardReason()}"
                        )
                    }
                    return@launch
                }
                val fineMeasured = waitMeasured()
                if (fineMeasured != null &&
                    fineMeasured <= fineActivation * 1.0075f
                ) {
                    finishMeasured(fineMeasured, "fine-pass-$finePass")
                    return@launch
                }
                val discard = lastThresholdDiscardRef.get()
                    ?.takeIf { it.first == lens.id }?.second
                android.util.Log.i(
                    "LensSwitch",
                    "chip calibration lens=${lens.id} finePass=$finePass " +
                        "activatedAt=$fineActivation previousInactive=$finePreviousInactive " +
                        "inactiveProven=$fineInactiveProven " +
                        "measured=$fineMeasured discard=$discard " +
                        observationLog(fineActivationObservation)
                )
                // Controlled fine bracket latches even if the passive
                // sample was filtered; no second back-and-forth pass.
                if (latchControlled(
                        finePreviousInactive, fineActivation,
                        fineInactiveProven, fineActivationObservation,
                        "fine-controlled-$finePass", fineProofOverride
                    )
                ) return@launch
                if (finePass < 2 &&
                    LensThresholdPolicy.shouldRetryAfterDiscard(discard)
                ) {
                    // Only reached when controlled evidence could not
                    // latch (e.g. inactive side never proven). Let AE/AF
                    // settle before one retry re-cross.
                    dwellAt(fineActivation, minMs = 700L, maxMs = 1_200L)
                    previousInactive = finePreviousInactive
                    previousInactiveProven = fineInactiveProven
                    bracketUpper = fineActivation
                    activationObservation = fineActivationObservation
                    activationProofOverride = fineProofOverride
                    continue
                }
                val measured = measuredThresholds[lens.id]
                if (measured != null) {
                    finishMeasured(measured, "coarse-after-fine")
                } else if (latchControlled(
                        previousInactive, bracketUpper,
                        previousInactiveProven, activationObservation,
                        "coarse-after-fine-controlled",
                        activationProofOverride
                    )
                ) {
                    // Latched above.
                } else if (stillValid()) {
                    returnToRequested(
                        "active but sample filtered out after confirmation " +
                            discardReason()
                    )
                }
                return@launch
            }
        }
    }

    // Native 120 Hz VSYNC loop: integrates the critically damped spring without ever restarting from zero
    LaunchedEffect(springLoopActive) {
        if (!springLoopActive) {
            visualBridgeScaleState.floatValue = 1f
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
                pushZoom(frameZoom, true, fromSpringAnimation = true)

                if (done) {
                    springCurrentLog[0] = target
                    springVelLog[0] = 0f
                    visualBridgeScaleState.floatValue = 1f
                    springLoopActive = false
                }
            }
        }
    }

    // ---- APPLYING PRO & MACRO PARAMETERS (EV, AWB, COLOR, MANUAL FOCUS) ----
    @OptIn(ExperimentalCamera2Interop::class)
    fun applyProParametersToActiveCamera() {
        camera2Engine.forceAdaptiveMode =
            settings.experimentalAdaptiveMultiCamera &&
                settings.forceAdaptiveMultiCamera
        camera2Engine.highResolutionAdaptivePreview =
            settings.experimentalAdaptiveMultiCamera &&
                settings.highResolutionAdaptivePreview
        camera2Engine.adaptiveLensCrossfadeMs =
            settings.adaptiveLensCrossfadeMs
        camera2Engine.adaptiveLensCrossfade =
            settings.experimentalAdaptiveMultiCamera &&
                settings.adaptiveLensCrossfade
        if (adaptiveSettingSeenRef[0] !=
            settings.experimentalAdaptiveMultiCamera ||
            adaptiveSettingSeenRef[1] !=
                settings.highResolutionAdaptivePreview
        ) {
            adaptiveSettingSeenRef[0] =
                settings.experimentalAdaptiveMultiCamera
            adaptiveSettingSeenRef[1] =
                settings.highResolutionAdaptivePreview
            // Toggling the experiment rebinds through the new route (or
            // back to the exact original route when turned off), with
            // the same deferral as rebindIfNotRecording (declared later,
            // so inlined through bindRef).
            if (!recordingActive() && !liveStatus.isRunning &&
                !liveStatus.isStarting
            ) {
                if (captureAcquisitionActive()) {
                    pendingRebindAfterAcquisition = true
                } else {
                    scope.launch {
                        bindRef[0]?.invoke(
                            selectedLens, isFrontCamera,
                            zoomTargetRef[0], selectedLensId
                        )
                    }
                }
            }
        }
        camera2Engine.evCompensation = settings.evCompensation + if (captureMode == CaptureMode.NIGHT) tuningNow().nightExposureEv + (nightExposurePlan?.evBoost ?: 0f) else 0f
        camera2Engine.awbMode = settings.awbMode.mode
        camera2Engine.colorEffectMode = settings.colorProfile.effectMode
        camera2Engine.stabilizationSetting = settings.videoStabilization
        camera2Engine.preferredVideoMime = settings.videoCodec.mime
        camera2Engine.videoAspect43 = captureMode != CaptureMode.LIVE && !starsMode &&
            settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3
        val manualControlsAvailable = captureMode == CaptureMode.PRO || captureMode == CaptureMode.LIVE
        camera2Engine.manualExposureEnabled = manualControlsAvailable && pro.manualExposure
        camera2Engine.manualIso = pro.iso
        camera2Engine.manualExposureTimeNs = pro.exposureNs
        camera2Engine.manualFocusEnabled = manualControlsAvailable && pro.manualFocus
        camera2Engine.manualFocusRatio = pro.focusRatio
        camera2Engine.logLockExposureIsoWb = settings.logLockExposureIsoWb
        camera2Engine.setLogPreviewLut(settings.logPreviewLut)
        camera2Engine.setDenoise(
            settings.videoDenoise && videoColorProfileNow() == VideoColorProfile.OFF,
            settings.videoDenoiseStrength.factor
        )
        camera2Engine.refreshProParameters()

        val cam = currentCamera ?: return
        try {
            val expState = cam.cameraInfo.exposureState
            val range = expState.exposureCompensationRange
            val step = expState.exposureCompensationStep.toFloat()
            if (step > 0f && range.upper > range.lower) {
                val idx = ((settings.evCompensation + if (captureMode == CaptureMode.NIGHT) tuningNow().nightExposureEv + (nightExposurePlan?.evBoost ?: 0f) else 0f) / step).roundToInt().coerceIn(range.lower, range.upper)
                cam.cameraControl.setExposureCompensationIndex(idx)
            }
        } catch (_: Exception) {}

        try {
            val c2Ctrl = Camera2CameraControl.from(cam.cameraControl)
            val opts = CaptureRequestOptions.Builder()
            if (settings.awbMode != AwbPreset.AUTO && caps.supportsAwb(settings.awbMode)) {
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, settings.awbMode.mode)
            }
            if (settings.colorProfile != ColorProfileSetting.NATURAL && caps.supportsColorProfile(settings.colorProfile)) {
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_EFFECT_MODE, settings.colorProfile.effectMode)
            }
            if (captureMode == CaptureMode.VIDEO) {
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
                // setCaptureRequestOptions replaces every option, so re-apply the tight AE FPS
                // pin here or any settings change silently restores the broad [15,30] range and
                // 4K recording lags again when the light changes.
                try {
                    val ranges = Camera2CameraInfo.from(cam.cameraInfo).getCameraCharacteristic(
                        CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
                    )?.toList().orEmpty()
                    val target = if (selectedFps == TargetFps.FPS_60) 60 else 30
                    // Never pin an AE range capped below the target: omit
                    // the key so the session range/feature group owns 60.
                    val range = VideoTuning.aeRangeForTarget(ranges.map { it.lower..it.upper }, target)
                    range?.let {
                        opts.setCaptureRequestOption(
                            CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.last)
                        )
                    }
                } catch (_: Exception) {}
            }
            if (captureMode == CaptureMode.PHOTOSPHERE && photosphereSession.capturedCount > 0) {
                // Lock exposure and white balance after the first frame so
                // every tile of the sphere matches; gain compensation in the
                // stitcher only has to absorb the residual difference.
                if (caps.aeLockAvailable) {
                    opts.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
                }
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            if (captureMode == CaptureMode.MACRO && macroManualFocusEnabled) {
                val maxDiopters = cameraPlan.macroMinFocusDiopters.coerceAtLeast(10f)
                val targetDiopters = (macroManualFocusRatio.coerceIn(0f, 1f) * maxDiopters)
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                opts.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, targetDiopters)
            } else if (captureMode == CaptureMode.MACRO) {
                opts.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO)
            }
            if (captureMode == CaptureMode.NIGHT && NativeNight.sceneModeActive) {
                // setCaptureRequestOptions replaces dynamic options: keep the
                // HAL night scene alive while EV compensation lengthens it.
                opts.setCaptureRequestOption(
                    CaptureRequest.CONTROL_MODE,
                    android.hardware.camera2.CameraMetadata.CONTROL_MODE_USE_SCENE_MODE
                )
                opts.setCaptureRequestOption(
                    CaptureRequest.CONTROL_SCENE_MODE,
                    android.hardware.camera2.CameraMetadata.CONTROL_SCENE_MODE_NIGHT
                )
            }
            val nightPlan = nightExposurePlan
            if (captureMode == CaptureMode.NIGHT && nightPlan?.manual == true &&
                proRanges.manualSensor
            ) {
                opts.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_OFF
                )
                opts.setCaptureRequestOption(
                    CaptureRequest.SENSOR_SENSITIVITY,
                    nightPlan.iso.coerceIn(proRanges.isoMin, proRanges.isoMax)
                )
                opts.setCaptureRequestOption(
                    CaptureRequest.SENSOR_EXPOSURE_TIME,
                    nightPlan.exposureNs.coerceIn(
                        proRanges.exposureMinNs, proRanges.exposureMaxNs
                    )
                )
            }
            if (captureMode == CaptureMode.PRO || captureMode == CaptureMode.LIVE) {
                if (pro.manualExposure && proRanges.manualSensor) {
                    opts.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    opts.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, pro.iso.coerceIn(proRanges.isoMin, proRanges.isoMax))
                    opts.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, pro.exposureNs.coerceIn(proRanges.exposureMinNs, proRanges.exposureMaxNs))
                }
                if (pro.manualFocus && proRanges.minFocusDiopters > 0f) {
                    opts.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    opts.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, pro.focusRatio.coerceIn(0f, 1f) * proRanges.minFocusDiopters)
                }
            }
            // Image tuning Camera2 keys for the active lens/mode slot (neutral = untouched).
            run {
                val tv = tuningNow()
                if (!tv.isNeutral) {
                    if (tv.ispEdge.camera2Mode >= 0 && caps.supportsEdge(tv.ispEdge))
                        opts.setCaptureRequestOption(CaptureRequest.EDGE_MODE, tv.ispEdge.camera2Mode)
                    if (tv.ispNoise.camera2Mode >= 0 && caps.supportsNoise(tv.ispNoise))
                        opts.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, tv.ispNoise.camera2Mode)
                    opts.setCaptureRequestOption(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, tv.antiBanding.camera2Mode)
                    opts.setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE,
                        if (tv.hotPixel) CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY else CaptureRequest.HOT_PIXEL_MODE_OFF)
                    if (tv.toneActive) {
                        val lut = TuningMath.toneLut(tv)
                        val curve = FloatArray(33 * 2)
                        for (i in 0..32) { curve[i * 2] = i / 32f; curve[i * 2 + 1] = lut[i * 255 / 32] / 255f }
                        opts.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                        opts.setCaptureRequestOption(CaptureRequest.TONEMAP_CURVE, android.hardware.camera2.params.TonemapCurve(curve, curve, curve))
                    }
                    if (tv.wbKelvin > 0 || tv.wbR != 1f || tv.wbG != 1f || tv.wbB != 1f) {
                        val kg = TuningMath.kelvinGains(tv.wbKelvin)
                        opts.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
                        opts.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                        opts.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS,
                            android.hardware.camera2.params.RggbChannelVector(kg[0] * tv.wbR, kg[1] * tv.wbG, kg[1] * tv.wbG, kg[2] * tv.wbB))
                    }
                    try {
                        val chars = Camera2CameraInfo.from(cam.cameraInfo)
                        val active = chars.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                        fun region(mode: it.frafol.camera.tuning.MeteringMode): Array<android.hardware.camera2.params.MeteringRectangle>? {
                            if (active == null || mode == it.frafol.camera.tuning.MeteringMode.MATRIX) return null
                            val frac = if (mode == it.frafol.camera.tuning.MeteringMode.SPOT) 0.12f else 0.4f
                            val w = (active.width() * frac).toInt(); val h = (active.height() * frac).toInt()
                            return arrayOf(android.hardware.camera2.params.MeteringRectangle(
                                active.left + (active.width() - w) / 2, active.top + (active.height() - h) / 2, w, h, 1000))
                        }
                        val maxAe = chars.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                        val maxAf = chars.getCameraCharacteristic(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                        if (maxAe > 0) region(tv.aeMetering)?.let { opts.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, it) }
                        if (maxAf > 0) region(tv.afMetering)?.let { opts.setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, it) }
                    } catch (_: Exception) {}
                }
            }
            // setCaptureRequestOptions replaces every option: keep the sub-1.0x crop if it is active
            subOneCropRect[0]?.let { opts.setCaptureRequestOption(CaptureRequest.SCALER_CROP_REGION, it) }
            c2Ctrl.setCaptureRequestOptions(opts.build())
        } catch (_: Exception) {}
    }

    // Learns (once per phone) whether the HAL really zooms the ultra-wide below 1.0x; see SubOneZoomGuard.
    LaunchedEffect(logicalMode, cameraBindGeneration, subOneGuard) {
        if (!logicalMode || isFrontCamera || subOneGuard.finished) return@LaunchedEffect
        var lastR = -1f
        var stableMs = 0L
        var sampled = false
        while (isActive && !subOneGuard.finished) {
            delay(120)
            val r = subOneWantedRef[0]
            val lo = minZoomRatio
            if (isSwitchingLens || currentCamera == null || lo >= 0.9f || r < lo * 0.999f || r >= 0.97f) {
                lastR = -1f; stableMs = 0L; sampled = false
                continue
            }
            if (abs(r - lastR) < 0.004f) stableMs += 120L else { lastR = r; stableMs = 0L; sampled = false }
            if (sampled || stableMs < 420L) continue
            sampled = true
            try {
                val full = previewView.bitmap ?: continue
                val w = 48
                val h = (w * full.height / full.width.toFloat()).roundToInt().coerceIn(48, 96)
                val small = Bitmap.createScaledBitmap(full, w, h, true)
                if (small !== full) full.recycle()
                val px = IntArray(w * h)
                small.getPixels(px, 0, w, 0, 0, w, h)
                small.recycle()
                val luma = IntArray(w * h) {
                    val c = px[it]
                    (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                }
                subOneGuard.addSample(r, w, h, luma)
            } catch (_: Throwable) {}
        }
    }

    // ---- EXPOSURE BY FINGER (drag up/down after focusing) ----
    val evAppliedRef = remember { floatArrayOf(Float.NaN) }
    var evActivityKey by remember { mutableLongStateOf(0L) }

    fun evBounds(): Pair<Float, Float> =
        if (caps.evMax > caps.evMin) caps.evMin to caps.evMax else 0f to 0f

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

    /** Stores the new EV and forwards it to the camera only when it moved enough to matter. */
    fun setExposure(next: Float) {
        val (lo, hi) = evBounds()
        settings.evCompensation = next
        val applied = evAppliedRef[0]
        if (applied.isNaN() || abs(next - applied) >= 0.05f || ((next == lo || next == hi) && next != applied)) {
            evAppliedRef[0] = next
            applyEvOnly()
        }
    }

    fun nudgeExposure(deltaEv: Float) {
        val (lo, hi) = evBounds()
        if (hi <= lo) return
        val next = (settings.evCompensation + deltaEv).coerceIn(lo, hi)
        if (abs(next - settings.evCompensation) < 0.0005f) return
        setExposure(next)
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
            if (settings.edgeMode.camera2Mode >= 0 && edgeModes?.contains(settings.edgeMode.camera2Mode) == true) {
                extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, settings.edgeMode.camera2Mode)
            }

            val noiseModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            if (settings.noiseReduction.camera2Mode >= 0 && noiseModes?.contains(settings.noiseReduction.camera2Mode) == true) {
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

    /** Better tone mapping / fringe correction in the live preview too (cheap, only if advertised). */
    @OptIn(ExperimentalCamera2Interop::class)
    fun configurePreviewQuality(builder: Preview.Builder, cameraInfo: CameraInfo?) {
        if (cameraInfo == null) return
        try {
            val camera2Info = Camera2CameraInfo.from(cameraInfo)
            val extender = Camera2Interop.Extender(builder)
            // Transparent threshold measurement on the logical HAL: first
            // capture result with a new active physical ID, with the zoom
            // ratio/crop/focus/ISO/exposure that produced it. Also the UW
            // diagnostics source (requested vs returned zoom, crop, range).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                extender.setSessionCaptureCallback(
                    object : CameraCaptureSession.CaptureCallback() {
                        private var lastActive: String? = null
                        private var lastZoom = 0f
                        private var fpsWindowStartNs = 0L
                        private var fpsWindowFrames = 0
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val active = try {
                                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
                            } catch (_: Exception) { null }
                            val zoom = result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 0f
                            // A recreated session callback starts with no
                            // local history; the shared observation keeps
                            // the previous active ID/zoom so a transition
                            // right after a rebind is not silently lost.
                            val sharedPrevious = captureObservationRef.get()
                            if (lastActive == null) {
                                lastActive = sharedPrevious?.activeId
                                if (lastZoom <= 0f) lastZoom = sharedPrevious?.zoomRatio ?: 0f
                            }
                            recordCaptureObservation(
                                LensThresholdPolicy.Observation(
                                    activeId = active,
                                    zoomRatio = zoom,
                                    iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                                    exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                                    focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                                )
                            )
                            if (active != null && lastActive != null && active != lastActive) {
                                android.util.Log.i(
                                    "LensSwitch",
                                    "CameraX active physical $lastActive -> $active " +
                                        "zoomRequested=${zoomTargetRef[0]} zoomReturned=$zoom " +
                                        "range=$minZoomRatio-$maxZoomRatio " +
                                        "crop=${result.get(CaptureResult.SCALER_CROP_REGION)} " +
                                        "focusDiopters=${result.get(CaptureResult.LENS_FOCUS_DISTANCE)} " +
                                        "iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)} " +
                                        "exposureNs=${result.get(CaptureResult.SENSOR_EXPOSURE_TIME)}"
                                )
                                recordThresholdSample(
                                    LensThresholdPolicy.Sample(
                                        fromId = lastActive!!,
                                        toId = active,
                                        previousZoomRatio = lastZoom,
                                        zoomRatio = zoom,
                                        iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                                        exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                                        focusDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                                    )
                                )
                            }
                            if (active != null) lastActive = active
                            if (zoom > 0f) lastZoom = zoom
                            val sensorTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                            if (sensorTs > 0L) {
                                if (fpsWindowStartNs == 0L) {
                                    fpsWindowStartNs = sensorTs
                                    fpsWindowFrames = 1
                                } else {
                                    fpsWindowFrames += 1
                                    val windowNs = sensorTs - fpsWindowStartNs
                                    if (windowNs >= 2_000_000_000L) {
                                        val measured = VideoTuning.actualFps(fpsWindowFrames, windowNs)
                                        measuredSessionFps = measured
                                        AppLog.i(
                                            "CameraFps",
                                            "measured session fps=$measured selected=$selectedFps " +
                                                "res=$activeVideoRes range=$activeSessionFpsRange " +
                                                "feature60=$fps60FeatureActive active=$active"
                                        )
                                        fpsWindowStartNs = sensorTs
                                        fpsWindowFrames = 1
                                    }
                                }
                            }
                        }
                    }
                )
            }
            // Same intent as video: the phone then applies its tuned video color/sharpness pipeline to the
            // viewfinder. Nothing else is forced here (forcing tone map / fringe modes replaced that tuning).
            if (settings.videoStylePreview && captureMode != CaptureMode.VIDEO) {
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
                )
            }
            // Same distortion-correction mode as the still capture: it changes the field of view
            // (on ultra-wide lenses especially), so preview and photo must agree.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && captureMode != CaptureMode.VIDEO) {
                val distortionModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)
                val targetDist = if (settings.distortionCorrection) CaptureRequest.DISTORTION_CORRECTION_MODE_HIGH_QUALITY
                else CaptureRequest.DISTORTION_CORRECTION_MODE_OFF
                if (distortionModes?.contains(targetDist) == true) {
                    extender.setCaptureRequestOption(CaptureRequest.DISTORTION_CORRECTION_MODE, targetDist)
                }
            }
        } catch (_: Exception) {}
    }

    /** Keep the repeating viewfinder cadence stable in low light. Still captures use their own AE request. */
    @OptIn(ExperimentalCamera2Interop::class)
    fun configurePreviewFrameRate(builder: Preview.Builder, cameraInfo: CameraInfo?) {
        if (cameraInfo == null) return
        try {
            val camera2Info = Camera2CameraInfo.from(cameraInfo)
            val ranges = camera2Info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList().orEmpty()

            val requested = if (captureMode == CaptureMode.VIDEO && selectedFps == TargetFps.FPS_60) 60 else 30
            // No 30 FPS fallback pin at target 60: an AE range capped at
            // 30 would strangle a session negotiated for 60.
            val range = VideoTuning.aeRangeForTarget(ranges.map { it.lower..it.upper }, requested)
                ?.let { Range(it.first, it.last) }
            val extender = Camera2Interop.Extender(builder)
            range?.let { extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }

            // Leave noise reduction and sharpening at the camera HAL defaults for the repeating
            // preview. Some devices switch to a slower ISP path when these are explicitly set.
        } catch (_: Exception) {}
    }

    /** True when this camera can save Ultra HDR JPEGs (Android 14+). */
    fun supportsUltraHdr(cameraInfo: CameraInfo?): Boolean {
        if (cameraInfo == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return try {
            ImageCapture.getImageCaptureCapabilities(cameraInfo)
                .supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
        } catch (_: Exception) { false }
    }

    /** CameraX RAW+JPEG (1.5+): DNG pairing/writing is done by CameraX itself. */
    fun supportsRawJpeg(cameraInfo: CameraInfo?): Boolean {
        if (cameraInfo == null || !caps.rawJpegSupported || rawJpegBroken) return false
        return try {
            ImageCapture.getImageCaptureCapabilities(cameraInfo)
                .supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
        } catch (_: Exception) { false }
    }

    fun rawJpegActive(cameraInfo: CameraInfo? = null): Boolean =
        settings.rawJpeg && (captureMode == CaptureMode.PHOTO || captureMode == CaptureMode.PRO) &&
            !captureMode.usesFrameBurst && supportsRawJpeg(cameraInfo)

    fun motionPhotoActive(): Boolean =
        settings.motionPhoto && captureMode == CaptureMode.PHOTO &&
            caps.motionPhotoSupported && !motionPhotoBroken

    fun video60Key(cameraId: String?, resolution: VideoRes): String =
        "${cameraId ?: "unknown"}:${resolution.name}"

    /**
     * 60 FPS was requested but exact negotiation proved this
     * camera+resolution cannot run it: say so, drop the selection to
     * 30 FPS and disable the 60 chip for this exact combination for the
     * session. Never leave 60 selected over an Auto/30 session.
     */
    fun applyFps60Downgrade(reason: String, cameraId: String?) {
        if (selectedFps != TargetFps.FPS_60) return
        rejectedVideo60Configurations = rejectedVideo60Configurations +
            video60Key(cameraId ?: activePhysicalId ?: activeCameraId, selectedRes)
        selectedFps = TargetFps.FPS_30
        settings.lastFps = TargetFps.FPS_30
        settings.save()
        fps60SelectionResolved = true
        fps60FeatureActive = false
        activeSessionFpsRange = null
        activeFpsLabel = "Auto"
        AppLog.w(
            "CameraFps",
            "60 FPS downgrade res=$selectedRes camera=${cameraId ?: activeCameraId} " +
                "activePhysical=$activePhysicalId reason=$reason; selection=30 FPS"
        )
        Toast.makeText(
            context,
            tr("60 FPS is not stable on this camera; using 30 FPS"),
            Toast.LENGTH_LONG
        ).show()
    }

    /** Log a finished file's real cadence (frame count / duration). */
    fun logRecordedFileFps(uri: Uri, requestedFps: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        scope.launch(Dispatchers.IO) {
            try {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    val frames = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT
                    )?.toLongOrNull() ?: 0L
                    val durationMs = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_DURATION
                    )?.toLongOrNull() ?: 0L
                    val fps = VideoTuning.fileFps(frames, durationMs)
                    AppLog.i(
                        "CameraFps",
                        "recorded file requested=${requestedFps}fps actualFps=$fps " +
                            "frames=$frames durationMs=$durationMs " +
                            "sustained60=${VideoTuning.isSustained60(fps)}"
                    )
                } finally {
                    retriever.release()
                }
            } catch (e: Exception) {
                AppLog.w("CameraFps", "recorded file fps check failed", e)
            }
        }
    }

    fun supportsFps(target: Int): Boolean {
        if (captureMode == CaptureMode.DUAL_RECORDING) return target <= 30
        val resolution = if (captureMode == CaptureMode.LIVE) {
            liveSettings.resolution.toVideoRes()
        } else selectedRes
        if (target <= 30) return true
        // Exact active lens/path only: another lens sustaining 60 (or an
        // any-camera capability entry) must not enable 60 on this lens at
        // this resolution. Switching lenses re-evaluates for that lens.
        val logicalId = cameraPlan.logicalId
        val (lensId: String?, parentId: String?) = when {
            isFrontCamera -> activeCameraId to null
            uwAlternativeActive -> cameraPlan.lensIds[LensType.ULTRAWIDE] to logicalId
            camera2Active && camera2Engine.forcedPhysicalCameraId != null ->
                camera2Engine.forcedPhysicalCameraId to camera2Engine.logicalParentId
            camera2Active && activeCameraId != null &&
                (activeCameraId == logicalId || activeCameraId == cameraPlan.hiddenLogicalId) ->
                (activePhysicalId ?: activeCameraId) to activeCameraId
            camera2Active -> (activeCameraId ?: selectedLensId ?:
                cameraPlan.lensIds[selectedLens]) to null
            isLogicalCameraMode() ->
                (activePhysicalId ?: logicalId) to logicalId
            else -> (selectedLensId ?: cameraPlan.lensIds[selectedLens]) to null
        }
        if (lensId != null) {
            if (video60Key(lensId, resolution) in rejectedVideo60Configurations ||
                (parentId != null &&
                    video60Key(parentId, resolution) in rejectedVideo60Configurations)
            ) return false
            // Logical-parent 60 evidence must not enable 60 on a physical
            // lens that cannot sustain it: exact lens only here; the
            // parent is only the session path for supportsFrameRate.
            if (caps.supports60(resolution, lensId)) return true
            if (camera2Engine.supportsFrameRate(
                    lensId, resolution, target, logicalParentId = parentId
                )
            ) return true
            return false
        }
        return supportedFpsRanges.any { it.lower <= target && it.upper >= target }
    }

    fun recordingQualityFeature(resolution: VideoRes): GroupableFeature = when (resolution) {
        VideoRes.UHD_4K -> GroupableFeatures.UHD_RECORDING
        VideoRes.FHD_1080 -> GroupableFeatures.FHD_RECORDING
        VideoRes.HD_720 -> GroupableFeatures.HD_RECORDING
    }

    /**
     * CameraX video path (30 fps / logical camera / front). Pin the same tight AE FPS range as the
     * preview on the recording use case too: otherwise a light change lets AE lengthen the exposure
     * and the 4K cadence collapses. Noise reduction uses the FAST (real-time) ISP path; the
     * HIGH_QUALITY path is a still-photo pipeline and can itself stall 4K recording. Edge FAST
     * avoids extra sharpening amplifying grain.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun configureVideoDenoise(builder: VideoCapture.Builder<Recorder>, cameraInfo: CameraInfo?) {
        if (cameraInfo == null) return
        try {
            val camera2Info = Camera2CameraInfo.from(cameraInfo)
            val extender = Camera2Interop.Extender(builder)
            val ranges = camera2Info.getCameraCharacteristic(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
            )?.toList().orEmpty()
            val target = if (selectedFps == TargetFps.FPS_60) 60 else 30
            val range = VideoTuning.aeRangeForTarget(ranges.map { it.lower..it.upper }, target)
            range?.let {
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(it.first, it.last)
                )
            }
            if (settings.videoDenoise) {
                val modes = camera2Info.getCameraCharacteristic(
                    CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
                )
                val nr = when {
                    modes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_FAST) == true ->
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    modes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true ->
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    else -> null
                }
                nr?.let { extender.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, it) }
            }
            val edgeModes = camera2Info.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            if (edgeModes?.contains(CaptureRequest.EDGE_MODE_FAST) == true) {
                extender.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
            }
        } catch (_: Exception) {}
    }

    fun makeUseCases(
        cameraInfo: CameraInfo? = null,
        useFeatureGroupVideoQuality: Boolean = false
    ): List<UseCase> {
        // The preview sits in a box with the saved aspect ratio (see previewAspect), so FILL_CENTER crops nothing.
        previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
        val previewBuilder = Preview.Builder()
        // Video is always recorded 16:9 (9:16 in portrait): the preview stream must have the same aspect,
        // otherwise a 4:3 preview stream is shown "zoomed" compared with the recorded file.
        val previewIs169 = captureMode.isVideoLike || settings.photoAspectRatio == PhotoAspectRatio.RATIO_16_9
        val preferPhotoPreviewDetail = captureMode == CaptureMode.PHOTO &&
            settings.photoPriority == PhotoCapturePriority.MAX_QUALITY && !TransitionTuning.performanceMode
        previewBuilder.setResolutionSelector(
            ResolutionSelector.Builder()
                .setAspectRatioStrategy(
                    if (previewIs169) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                    else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                )
                .apply {
                    if (preferPhotoPreviewDetail) {
                        // Ask CameraX for the higher-resolution output sizes that normal preview
                        // selection omits. A resolution fallback keeps this usable on limited HALs.
                        setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                        setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(if (previewIs169) 2560 else 1920, 1440),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                    } else if (TransitionTuning.performanceMode) {
                        setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(1280, if (previewIs169) 720 else 960),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                            )
                        )
                    }
                }
                .build()
        )
        configurePreviewQuality(previewBuilder, cameraInfo)
        configurePreviewFrameRate(previewBuilder, cameraInfo)
        if (captureMode == CaptureMode.PORTRAIT && NativePortrait.sceneModeActive) NativePortrait.applySceneMode(previewBuilder)
        if (captureMode == CaptureMode.NIGHT && NativeNight.sceneModeActive) NativeNight.applySceneMode(previewBuilder)
        val preview = previewBuilder.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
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
            // "Auto" used to leave the bitrate to the recorder default, which can starve 4K and
            // look like grain. Always set an explicit, resolution-scaled target.
            val targetBitrate = settings.videoBitrateMode.bps.takeIf { it > 0 }
                ?: VideoTuning.defaultBitrateBps(
                    when (selectedRes) {
                        VideoRes.UHD_4K -> 2160
                        VideoRes.FHD_1080 -> 1080
                        VideoRes.HD_720 -> 720
                    },
                    if (selectedFps == TargetFps.FPS_60) 60 else 30
                )
            recorderBuilder.setTargetVideoEncodingBitRate(targetBitrate)
            val recorder = recorderBuilder.build()
            val videoCaptureBuilder = VideoCapture.Builder(recorder)
            configureVideoDenoise(videoCaptureBuilder, cameraInfo)
            val newVideoCapture = videoCaptureBuilder.build()
            videoCapture = newVideoCapture
            useCases += newVideoCapture
        } else {
            val priorityMode = when {
                captureMode == CaptureMode.PORTRAIT -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                // our own burst wants fast frames; the manufacturer's night pipeline wants quality
                captureMode == CaptureMode.NIGHT ->
                    if (nightSource == NightSource.EXTENSION) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                    else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                captureMode == CaptureMode.DOCUMENT -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                captureMode == CaptureMode.BURST || captureMode == CaptureMode.HDR || captureMode == CaptureMode.LONG_EXPOSURE ->
                    ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                settings.photoPriority == PhotoCapturePriority.MAX_QUALITY -> ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                else -> ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            }
            val aspect = when (settings.photoAspectRatio) {
                PhotoAspectRatio.RATIO_16_9 -> AspectRatio.RATIO_16_9
                else -> AspectRatio.RATIO_4_3
            }
            val imageBuilder = ImageCapture.Builder()
                .setCaptureMode(priorityMode)
                .setTargetRotation(deviceRotation)
                .setJpegQuality(settings.jpegQuality)
                .setFlashMode(if (isFlashOn && !isFrontCamera && FlashPolicy.singleFrameFlash(captureMode)) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
            if (settings.highResolution && !captureMode.usesFrameBurst) {
                // Allow the sensor's full-resolution modes (e.g. 50 MP) instead of the default binned output
                imageBuilder.setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(
                            if (aspect == AspectRatio.RATIO_16_9) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                            else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                        )
                        .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                        .build()
                )
            } else {
                imageBuilder.setTargetAspectRatio(aspect)
            }
            // Ultra HDR only for plain photos saved straight to file (not portrait processing / high resolution)
            lastBindUsedRawJpeg = rawJpegActive(cameraInfo)
            lastBindUsedUltraHdr = !lastBindUsedRawJpeg && settings.ultraHdr && settings.colorBoost == ColorBoost.OFF && !settings.photoEnhance && !settings.highResolution && !ultraHdrBroken &&
                captureMode == CaptureMode.PHOTO && supportsUltraHdr(cameraInfo)
            if (lastBindUsedRawJpeg) {
                imageBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW_JPEG)
            } else if (lastBindUsedUltraHdr) {
                imageBuilder.setOutputFormat(ImageCapture.OUTPUT_FORMAT_JPEG_ULTRA_HDR)
            }
            configurePhotoAndProOptions(imageBuilder, cameraInfo)
            if (captureMode == CaptureMode.PORTRAIT && NativePortrait.sceneModeActive) NativePortrait.applySceneMode(imageBuilder)
            if (captureMode == CaptureMode.NIGHT && NativeNight.sceneModeActive) NativeNight.applySceneMode(imageBuilder)
            val newImageCapture = imageBuilder.build()
            imageCapture = newImageCapture
            useCases += newImageCapture

            // Motion Photo: a second preview stream feeds the always-on
            // encoder. If preview+still+encoder cannot bind together, the
            // bind fallback marks it broken and the toggle hides.
            lastBindUsedMotionPhoto = motionPhotoActive()
            camera2MotionActive = false
            if (lastBindUsedMotionPhoto) {
                val motionPreview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    android.util.Size(1920, 1080),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                                )
                            )
                            .build()
                    )
                    .build()
                motionPreview.setSurfaceProvider { request ->
                    val size = request.resolution
                    motionRecorderRef[0]?.stop()
                    val recorder = MotionPhotoRecorder(size.width, size.height)
                    try {
                        recorder.start()
                        motionRecorderRef[0] = recorder
                        request.provideSurface(recorder.surface, { it.run() }) { }
                    } catch (_: Exception) {
                        motionPhotoBroken = true
                        request.willNotProvideSurface()
                    }
                }
                useCases += motionPreview
            } else {
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
            }

            if (captureMode == CaptureMode.PHOTO && settings.qrScan) {
                val analysisIs169 = settings.photoAspectRatio == PhotoAspectRatio.RATIO_16_9
                val analysis = ImageAnalysis.Builder()
                    .setTargetRotation(displayRotation)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(
                                if (analysisIs169) AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                                else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                            )
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    // Keep QR analysis lightweight so it does not compete with the
                                    // explicitly high-resolution photo preview stream.
                                    android.util.Size(640, if (analysisIs169) 360 else 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                                )
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy ->
                    val now = SystemClock.elapsedRealtime()
                    val shouldDecode = now - lastQrScanAt.get() >= 700L && lastQrScanAt.compareAndSet(lastQrScanAt.get(), now)
                    try {
                        if (shouldDecode && settings.qrScan && captureMode == CaptureMode.PHOTO && !showSettings && qrDialogText == null) {
                            val found = QrScanner.decode(proxy)
                            val frameWidth = proxy.width
                            val frameHeight = proxy.height
                            val frameRotation = proxy.imageInfo.rotationDegrees
                            val analysisPreviewAspect = if (settings.photoAspectRatio == PhotoAspectRatio.RATIO_16_9) 9f / 16f else 3f / 4f
                            runOnMain {
                                if (settings.qrScan && captureMode == CaptureMode.PHOTO && !showSettings && qrDialogText == null) {
                                    val seenAt = SystemClock.elapsedRealtime()
                                    if (found != null) {
                                        if (qrHit?.text != found.text) vibrate(10)
                                        qrHit = mapQrHitToPreview(
                                            found,
                                            frameWidth,
                                            frameHeight,
                                            frameRotation,
                                            analysisPreviewAspect,
                                            isFrontCamera
                                        )
                                        qrShown = qrHit
                                        lastQrFoundAt.set(seenAt)
                                    } else if (qrHit != null && seenAt - lastQrFoundAt.get() > 1_500L) {
                                        qrHit = null
                                    }
                                }
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        proxy.close()
                    }
                }
                useCases += analysis
            } else if (captureMode == CaptureMode.MACRO && settings.macroFocusPeaking) {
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
        requireFps60: Boolean = false,
        recordingQualityFeature: GroupableFeature? = null,
        generation: Long = cameraBindGeneration
    ): SessionConfig {
        val builder = SessionConfig.Builder(useCases)
        boundVideoAspect = settings.videoAspectRatio
        if (captureMode == CaptureMode.VIDEO && settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3) {
            // Crop preview + recording to 3:4 together (the stream itself stays 16:9)
            try {
                builder.setViewPort(
                    androidx.camera.core.ViewPort.Builder(
                        android.util.Rational(3, 4),
                        previewView.display?.rotation ?: Surface.ROTATION_0
                    ).setScaleType(androidx.camera.core.ViewPort.FILL_CENTER).build()
                )
            } catch (_: Exception) {}
        }
        if (requireFps60) {
            // Required, not preferred: a preferred group is best-effort and
            // silently drops FPS_60, leaving 60 selected over an Auto
            // session recording 30. Required makes
            // isSessionConfigSupported answer for the exact combination
            // and binding fail honestly instead of downgrading in secret.
            if (recordingQualityFeature != null) {
                builder.setRequiredFeatureGroup(FPS_60, recordingQualityFeature)
            } else {
                builder.setRequiredFeatureGroup(FPS_60)
            }
        } else {
            fpsRange?.let { builder.setFrameRateRange(it) }
        }
        val session = builder.build()
        if (requireFps60) {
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
                    AppLog.i(
                        "CameraFps",
                        "feature group resolved features=$features " +
                            "fps60=$fps60FeatureActive quality=$negotiatedQuality " +
                            "selectedRes=$selectedRes measuredFps=$measuredSessionFps"
                    )
                    if (!fps60FeatureActive) {
                        applyFps60Downgrade(
                            "required feature group resolved without FPS_60",
                            activePhysicalId ?: activeCameraId
                        )
                    }
                }
            }
        }
        return session
    }

    fun makeCameraSelector(lens: LensType, front: Boolean, cameraIdOverride: String? = null): CameraSelector {
        // A hidden ID would match no CameraX camera: fall back to the main one
        fun bindable(id: String?): String? = if (id != null && id in cameraPlan.hiddenIds) {
            cameraPlan.logicalId ?: cameraPlan.lensIds[LensType.WIDE]?.takeIf { it !in cameraPlan.hiddenIds }
        } else id
        return when {
        front -> CameraSelector.DEFAULT_FRONT_CAMERA
        usesPhysicalSensorsVideo() -> MultiCameraHelper.buildSelectorForLens(
            bindable(cameraIdOverride ?: cameraPlan.lensIds[lens] ?: selectedLensId ?: cameraPlan.lensIds[LensType.WIDE])
        )
        isLogicalCameraMode() -> MultiCameraHelper.buildSelectorForLens(cameraPlan.logicalId)
        cameraPlan.logicalId != null -> {
            val sensorId = bindable(cameraIdOverride ?: cameraPlan.lensIds[lens] ?: selectedLensId ?: cameraPlan.lensIds[LensType.WIDE])
            val physicalParent = cameraPlan.physicalParentId?.takeIf {
                sensorId != null && sensorId in cameraPlan.logicalPhysicalIds
            }
            if (physicalParent != null && sensorId != null) {
                MultiCameraHelper.buildSelectorForLens(physicalParent, sensorId)
            } else {
                MultiCameraHelper.buildSelectorForLens(sensorId)
            }
        }
        else -> MultiCameraHelper.buildSelectorForLens(bindable(cameraIdOverride ?: cameraPlan.lensIds[lens] ?: selectedLensId))
        }
    }

    fun updateFpsLabel(range: Range<Int>?) {
        if (captureMode != CaptureMode.VIDEO) {
            activeSessionFpsRange = null
            activeFpsLabel = captureMode.label
            return
        }
        if (selectedFps == TargetFps.FPS_60) {
            val fixed60 = range?.takeIf { it.lower == 60 && it.upper == 60 }
            activeSessionFpsRange = if (fps60FeatureActive) Range(60, 60) else fixed60
            activeFpsLabel = when {
                fps60FeatureActive || fixed60 != null -> "60 FPS"
                fps60SelectionResolved -> "Auto"
                else -> "60 FPS…"
            }
            return
        }
        activeSessionFpsRange = range
        activeFpsLabel = when {
            selectedFps == TargetFps.AUTO -> tr("Automatic")
            range == null -> "Auto"
            range.lower == range.upper -> "${range.upper} FPS"
            else -> "${range.lower}-${range.upper} FPS"
        }
    }

    fun onCameraBound(camera: Camera, startZoom: Float, fpsRange: Range<Int>?) {
        currentCamera = camera
        // A new camera session starts without our crop override
        subOneCropFrac[0] = 1f
        subOneCropRect[0] = null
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
        imageCapture?.flashMode = if (isFlashOn && !isFrontCamera && FlashPolicy.singleFrameFlash(captureMode)) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        activeCameraId = try { Camera2CameraInfo.from(camera.cameraInfo).cameraId } catch (_: Exception) { null }
        activeHasFlash = try { camera.cameraInfo.hasFlashUnit() } catch (_: Exception) { null }
            ?: caps.hasFlashFor(activeCameraId)
        applyProParametersToActiveCamera()
        applyDisplayZoom(startZoom)
        cameraError = null
    }

	suspend fun startCamera2(lens: LensType, startZoom: Float, cameraIdOverride: String? = null): Boolean {
        // The requested lens wins over the previous active ID. This is especially important
        // when entering Photo mode from a different camera mode.
	    val id = cameraIdOverride ?: cameraPlan.lensIds[lens] ?: selectedLensId ?: return false
        // Experimental UW below 1x: logical device + forced physical UW
        // output. Off (or >=1x, or no native switching) this is exactly
        // the previous direct/native route.
        val uwAlternative = experimentalUltraWideSupported() &&
            supportsNativeLensSwitching() && lens == LensType.ULTRAWIDE &&
            startZoom < 1f && cameraPlan.logicalId != null &&
            id == cameraPlan.lensIds[LensType.ULTRAWIDE]
        val logicalParentId: String? = if (uwAlternative) cameraPlan.logicalId else null
        val deviceId = logicalParentId ?: id
        val profile = videoColorProfileNow()
        // LOG10 recreates the GL pipeline as GLES3/RGB10_A2; leaving Video
        // (profile OFF) recreates the normal 8-bit pipeline.
        camera2Engine.prepareVideoColorProfile(
            profile, settings.logPreviewLut, settings.logLockExposureIsoWb
        )
        val photoSession = captureMode == CaptureMode.PHOTO
        if (photoSession) {
            // CameraX ImageCapture cannot reliably select independently exposed camera IDs on all HALs.
            // The Camera2 session below includes an ImageReader and captures JPEG from the same sensor as preview.
            imageCapture = null
            videoCapture = null
        }
        val requestedFps = when (captureMode) {
            CaptureMode.LIVE -> liveSettings.fps
            CaptureMode.TIMELAPSE -> 30
            CaptureMode.SLOW_MOTION -> 60
            CaptureMode.CINEMATIC -> 30
            else -> selectedFps.value ?: 30
        }
        val requestedResolution = when (captureMode) {
            CaptureMode.LIVE -> liveSettings.resolution.toVideoRes()
            // Cinematic is defined at 1080p30: mask + blur cost scales with pixels.
            CaptureMode.CINEMATIC -> VideoRes.FHD_1080
            // Slow motion captures at most 1080p (native formats and the
            // interpolation pipeline are 1080-class); asking the HAL for
            // the selected 4K at 60 fps made the main sensor fail with
            // ERROR_CAMERA_DEVICE while the UI still showed 30 FPS.
            CaptureMode.SLOW_MOTION -> VideoRes.FHD_1080
            else -> selectedRes
        }
        camera2Engine.preferredVideoMime = settings.videoCodec.mime
        val supportsRequestedFps = photoSession || requestedFps < 60 ||
            camera2Engine.supportsFrameRate(id, requestedResolution, targetFps = 60, logicalParentId = logicalParentId)
        val reqFps = if (!photoSession && requestedFps >= 60 && !supportsRequestedFps) 30 else requestedFps
        if (captureMode == CaptureMode.LIVE && requestedFps >= 60 && reqFps < 60 &&
            lens == LensType.WIDE
        ) {
            liveSettings = liveSettings.copy(fps = 30)
            liveController.updateSettings(liveSettings)
        } else if ((captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.HORIZON_LOCK) && requestedFps >= 60 && reqFps < 60) {
            applyFps60Downgrade(
                "Camera2 exact negotiation unsupported camera=$id res=$requestedResolution",
                id
            )
        }
        val primaryCfg = if (photoSession) {
            // Match the live stream to the selected still aspect while staying in a safe preview size range.
            camera2Engine.negotiateForPhoto(id, settings.photoAspectRatio.ratioValue, TransitionTuning.performanceMode, logicalParentId = logicalParentId)
        } else {
            camera2Engine.negotiateAny(
                id = id,
                logicalParentId = logicalParentId,
                preferred = requestedResolution,
                targetFps = reqFps,
                allowFpsFallback = profile == VideoColorProfile.OFF &&
                    captureMode != CaptureMode.LIVE && !starsMode &&
                    (captureMode == CaptureMode.SLOW_MOTION || !supportsNativeLensSwitching()),
                preferFpsOverResolution = captureMode == CaptureMode.SLOW_MOTION,
                // 60 FPS means the selected resolution at 60: no silent
                // drop to a lower resolution that happens to sustain it.
                exactResolution = reqFps >= 60 &&
                    (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.LIVE ||
                        captureMode == CaptureMode.HORIZON_LOCK)
            )
        }
        // The 720p retry below only ran after a session-open failure. A
        // sensor that cannot even negotiate 1080p30 (or whose advertised
        // format is rejected during negotiation) must get the same real
        // fallback instead of making Timelapse/Cinematic unavailable.
        val fallbackCfg = if (primaryCfg == null &&
            (captureMode == CaptureMode.CINEMATIC || captureMode == CaptureMode.TIMELAPSE ||
                captureMode == CaptureMode.HORIZON_LOCK)
        ) {
            AppLog.w(
                "CameraRoute",
                "$captureMode negotiation failed on camera $id at " +
                    "$requestedResolution/${reqFps}fps; retrying 720p30"
            )
            camera2Engine.negotiateAny(
                id = id,
                logicalParentId = logicalParentId,
                preferred = VideoRes.HD_720,
                targetFps = 30,
                allowFpsFallback = true
            )
        } else {
            null
        }
        var cfg = primaryCfg ?: fallbackCfg ?: run {
            // Negotiation failed: never leave the previous session running
            // behind a failed bind (LOG/Flat included).
            AppLog.w(
                "CameraRoute",
                "$captureMode negotiation failed on camera $id at " +
                    "$requestedResolution/${reqFps}fps"
            )
            camera2Engine.closeAll()
            camera2Active = false
            return false
        }
        if (photoSession) {
            AppLog.i("CameraPreview", "Camera2 photo $id stream: ${cfg.previewSize.width}x${cfg.previewSize.height}")
        }
        if (!photoSession && requestedFps >= 60 &&
            (captureMode == CaptureMode.VIDEO || captureMode == CaptureMode.HORIZON_LOCK) &&
            (cfg.targetFps < 60 || cfg.res != requestedResolution)
        ) {
            // Negotiated session is not the exact 60 format selected:
            // the selection must not keep claiming 60 over it.
            applyFps60Downgrade(
                "Camera2 negotiated ${cfg.res}@${cfg.targetFps} instead of ${requestedResolution}@60 camera=$id",
                id
            )
        }
        // Do not clear the preview texture/surface here. Special modes now
        // compose their preview before the bind, so the available callback
        // may already have fired; clearing the reference would wait forever
        // for a callback Android will not repeat. Fresh generations clear
        // these references in prepareFreshCamera2Preview(), after teardown
        // and before the old view is destroyed.
        camera2Active = true
        val surface = if (captureMode == CaptureMode.LIVE) {
            null
        } else if (profile == VideoColorProfile.LOG10) {
            // 10-bit preview needs a SurfaceView with an RGBA1010102 buffer;
            // the normal TextureView preview is 8-bit.
            val logSurface = withTimeoutOrNull(2500L) {
                while (camera2LogSurface?.isValid != true) delay(20)
                camera2LogSurface
            }
            if (logSurface == null) {
                AppLog.w(
                    "CameraRoute",
                    "$captureMode LOG preview surface timed out camera=$id " +
                        "generation=$camera2PreviewGeneration"
                )
                camera2Engine.closeAll()
                camera2Active = false
                return false
            }
            logSurface
        } else {
            val tex = withTimeoutOrNull(2500L) {
                while (camera2Texture == null) delay(20)
                camera2Texture
            }
            if (tex == null) {
                AppLog.w(
                    "CameraRoute",
                    "$captureMode preview texture timed out camera=$id " +
                        "generation=$camera2PreviewGeneration"
                )
                camera2Engine.closeAll()
                camera2Active = false
                return false
            }
            tex.setDefaultBufferSize(1080, ((1080f / livePreviewAspect()).toInt() / 2) * 2)
            camera2Surface?.takeIf { it.isValid } ?: Surface(tex).also { camera2Surface = it }
        }
        val factor = if (id == cameraPlan.hiddenLogicalId || id == cameraPlan.logicalId ||
                (captureMode == CaptureMode.LIVE && isLogicalCameraMode(liveSettings.fps))) 1f
            else cameraPlan.lenses.firstOrNull { it.id == id }?.zoomFactor ?: sensorZoomFactor(lens)
        // The logical camera takes HAL zoom values, which differ from the displayed ones when calibrated
        val onHiddenLogical = id == cameraPlan.hiddenLogicalId
        val ratio = (if (onHiddenLogical) displayToHal(startZoom) else startZoom / factor)
            .coerceIn(cfg.zoomMin, cfg.zoomMax)
        camera2Engine.setNativeZoom(!uwAlternative && (onHiddenLogical || id == cameraPlan.logicalId))
        camera2Engine.evCompensation = settings.evCompensation
        camera2Engine.awbMode = settings.awbMode.mode
        camera2Engine.colorEffectMode = if (profile != VideoColorProfile.OFF) {
            CaptureRequest.CONTROL_EFFECT_MODE_OFF
        } else settings.colorProfile.effectMode
        val manualControlsAvailable = captureMode == CaptureMode.PRO || captureMode == CaptureMode.LIVE
        camera2Engine.manualExposureEnabled = manualControlsAvailable && pro.manualExposure
        camera2Engine.manualIso = pro.iso
        camera2Engine.manualExposureTimeNs = pro.exposureNs
        camera2Engine.manualFocusEnabled = manualControlsAvailable && pro.manualFocus
        camera2Engine.manualFocusRatio = pro.focusRatio
        camera2Engine.videoAspect43 = if (captureMode == CaptureMode.LIVE) {
            false
        } else if (photoSession) {
            settings.photoAspectRatio != PhotoAspectRatio.RATIO_16_9
        } else settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3
        camera2Engine.stabilizationSetting = settings.videoStabilization
        camera2Engine.preferredVideoMime = settings.videoCodec.mime
        camera2Engine.setDenoise(
            settings.videoDenoise && profile == VideoColorProfile.OFF,
            settings.videoDenoiseStrength.factor
        )
        val torchForSession = isFlashOn && (captureMode.isVideoLike || captureMode == CaptureMode.LIVE)
        val stillAspect = if (settings.photoAspectRatio == PhotoAspectRatio.RATIO_16_9) 16f / 9f else 4f / 3f
        var ok: Boolean
        if (captureMode == CaptureMode.LIVE && reqFps >= 60 && cfg.highSpeed) {
            val standardCfg = cfg.copy(highSpeed = false)
            ok = camera2Engine.open(deviceId, standardCfg, surface, ratio, torchForSession)
            if (ok) {
                cfg = standardCfg
            } else {
                AppLog.w("CameraRoute", "Standard 60 FPS session failed on camera $id; trying constrained high-speed")
                ok = camera2Engine.open(deviceId, cfg, surface, ratio, torchForSession, forcedPhysicalCameraId = if (uwAlternative) id else null)
            }
        } else {
            ok = camera2Engine.open(
                deviceId, cfg, surface, ratio,
                torch = torchForSession,
                enableStillCapture = photoSession,
                stillAspectRatio = stillAspect,
                forcedPhysicalCameraId = if (uwAlternative) id else null
            )
        }
        if (!ok && captureMode == CaptureMode.LIVE && reqFps >= 60) {
            AppLog.w("CameraRoute", "60 FPS Camera2 session failed on camera $id; retrying at 30 FPS")
            rejectedLive60Configurations = rejectedLive60Configurations +
                "$id:${liveSettings.resolution.name}"
            val fallback = camera2Engine.negotiateAny(
                id = id,
                logicalParentId = logicalParentId,
                preferred = requestedResolution,
                targetFps = 30,
                allowFpsFallback = true
            )
            if (fallback != null) {
                cfg = fallback
                if (lens == LensType.WIDE) {
                    liveSettings = liveSettings.copy(fps = 30)
                    liveController.updateSettings(liveSettings)
                }
                ok = camera2Engine.open(
                    deviceId, fallback, surface, ratio, torch = isFlashOn,
                    enableStillCapture = false,
                    forcedPhysicalCameraId = if (uwAlternative) id else null
                )
                if (ok) {
                    Toast.makeText(context, tr("60 FPS is not stable on this camera; using 30 FPS"), Toast.LENGTH_LONG).show()
                }
            }
        }
        if (!ok && captureMode == CaptureMode.SLOW_MOTION) {
            // The HAL can advertise a 60 fps format and still refuse the
            // session (ERROR_CAMERA_DEVICE on the main sensor). Retry
            // once at 30 fps / 720p: interpolated slow motion from a
            // real 30 fps capture beats "unavailable" on that lens.
            AppLog.w(
                "CameraRoute",
                "Slow motion session failed on camera $id at ${cfg.res}/${cfg.fpsRange.upper}fps; retrying 720p30"
            )
            val fallback = camera2Engine.negotiateAny(
                id = id,
                logicalParentId = logicalParentId,
                preferred = VideoRes.HD_720,
                targetFps = 30,
                allowFpsFallback = true
            )
            if (fallback != null) {
                ok = camera2Engine.open(
                    deviceId, fallback, surface, ratio, torch = torchForSession,
                    enableStillCapture = false,
                    forcedPhysicalCameraId = if (uwAlternative) id else null
                )
                if (ok) cfg = fallback
            }
        }
        if (!ok && (captureMode == CaptureMode.CINEMATIC ||
                captureMode == CaptureMode.TIMELAPSE ||
                captureMode == CaptureMode.HORIZON_LOCK)
        ) {
            // A physical sensor can advertise 1080p30 and still refuse
            // the session (the Edge ultra-wide did exactly that entering
            // Cinematic, leaving the previous mode frozen on screen).
            // A real 720p30 session beats "camera unavailable"; the
            // composed Cinematic output stays 1080-class.
            AppLog.w(
                "CameraRoute",
                "$captureMode session failed on camera $id at " +
                    "${cfg.res}/${cfg.fpsRange.upper}fps; retrying 720p30"
            )
            val fallback = camera2Engine.negotiateAny(
                id = id,
                logicalParentId = logicalParentId,
                preferred = VideoRes.HD_720,
                targetFps = 30,
                allowFpsFallback = true
            )
            if (fallback != null) {
                ok = camera2Engine.open(
                    deviceId, fallback, surface, ratio, torch = torchForSession,
                    enableStillCapture = false,
                    forcedPhysicalCameraId = if (uwAlternative) id else null
                )
                if (ok) cfg = fallback
            }
        }
        if (!ok) {
            camera2Engine.closeAll()
            camera2Active = false
            camera2MotionActive = false
            return false
        }
        if (captureMode == CaptureMode.SLOW_MOTION) {
            slowNativeForActiveLens =
                camera2Engine.negotiateSlowMotion(id, settings.slowMotionRate) != null
            AppLog.i(
                "CameraRoute",
                "Slow motion bound camera=$id res=${cfg.res} fps=${cfg.fpsRange.upper} " +
                    "nativeForLens=$slowNativeForActiveLens"
            )
        }
        // Motion Photo on the Camera2 still route: the GL pipeline
        // renders every preview frame upright into the always-on
        // encoder (its recorder output is idle in Photo mode), so no
        // extra HAL stream is needed. Detach/stop in every other
        // Camera2 mode, where that GL output belongs to recording.
        if (photoSession && motionPhotoActive() && !camera2MotionBroken) {
            try {
                camera2Engine.setMotionPhotoSurface(null)
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
                val recorder = MotionPhotoRecorder(1080, 1920)
                recorder.start()
                motionRecorderRef[0] = recorder
                camera2Engine.setMotionPhotoSurface(recorder.surface)
                camera2MotionActive = true
                AppLog.i(
                    "MotionPhoto",
                    "Camera2 recorder started camera=$id size=1080x1920 " +
                        "stream=${cfg.previewSize.width}x${cfg.previewSize.height}"
                )
            } catch (error: Throwable) {
                AppLog.w("MotionPhoto", "Camera2 recorder failed to start camera=$id", error)
                camera2Engine.setMotionPhotoSurface(null)
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
                camera2MotionActive = false
                camera2MotionBroken = true
            }
        } else {
            if (camera2MotionActive) {
                camera2Engine.setMotionPhotoSurface(null)
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
                AppLog.i("MotionPhoto", "Camera2 recorder stopped (mode=$captureMode)")
            }
            camera2MotionActive = false
        }
        minZoomRatio = cfg.zoomMin
        maxZoomRatio = cfg.zoomMax
        zoomTargetRef[0] = if (onHiddenLogical) halToDisplay(ratio) else ratio * factor
        zoomDisplayState.floatValue = zoomTargetRef[0]
        springCurrentLog[0] = ln(zoomTargetRef[0].coerceAtLeast(0.05f))
        springTargetLog[0] = springCurrentLog[0]
        activeCameraId = id
        activeHasFlash = camera2Engine.hasFlashUnit(id) || caps.hasFlashFor(id)
        if (photoSession) selectedLensId = id
        // UW candidate fallback may have configured a smaller exact
        // combination than negotiated: labels follow the real session.
        cfg = camera2Engine.currentConfig ?: cfg
        if (!photoSession) {
            activeVideoRes = cfg.res
            negotiatedVideoRes = cfg.res
            val actualFps = cfg.fpsRange.upper
            val is60 = actualFps >= 60
            fps60SelectionResolved = is60
            fps60FeatureActive = is60
            activeSessionFpsRange = cfg.fpsRange
            activeFpsLabel = "$actualFps FPS"
            if (captureMode == CaptureMode.LIVE) liveController.setCameraFormat(cfg.res, actualFps)
        } else {
            activeSessionFpsRange = null
            activeFpsLabel = captureMode.label
        }
        cameraError = null
        return true
    }


    /**
     * Tears the old Camera2/Dual session down before a fresh preview
     * generation destroys its TextureView/SurfaceView.
     *
     * PR #79 incremented the generation first. The old GL pipeline could
     * therefore keep rendering/swapping into a destroyed preview surface
     * while the next bind negotiated and waited for the new texture; on the
     * Edge that wedged Timelapse, Slow Motion and Cinematic behind the same
     * "Camera2 pipeline unavailable" error. The order is the fix: stop the
     * engines and detach GL first, only then replace the view.
     */
    suspend fun prepareFreshCamera2Preview() {
        if (dualActive) {
            dualEngine.stopAndAwait()
            dualActive = false
            dualRecording = false
        }
        if (camera2MotionActive) {
            camera2Engine.setMotionPhotoSurface(null)
            motionRecorderRef[0]?.stop()
            motionRecorderRef[0] = null
            camera2MotionActive = false
        }
        camera2Engine.closeAll()
        camera2Active = false
        camera2Recording = false
        try { camera2Surface?.release() } catch (_: Exception) {}
        camera2Texture = null
        camera2Surface = null
        camera2LogSurface = null
        camera2PreviewGeneration += 1
        AppLog.i(
            "CameraRoute",
            "Prepared fresh Camera2 preview mode=$captureMode " +
                "generation=$camera2PreviewGeneration"
        )
    }

    /**
     * Adaptive Multi-Camera bind (experimental, default off). Returns true
     * only when a simultaneous group was verified with real frames from
     * every lens. On false the caller continues with the exact original
     * native/software route; the saved preference is never cleared.
     */
    suspend fun bindAdaptive(
        lens: LensType,
        startZoom: Float,
        cameraIdOverride: String?
    ): Boolean {
        if (!adaptiveEligible()) return false
        camera2Engine.forceAdaptiveMode =
            settings.forceAdaptiveMultiCamera
        camera2Engine.highResolutionAdaptivePreview =
            settings.highResolutionAdaptivePreview
        camera2Engine.adaptiveLensCrossfadeMs =
            settings.adaptiveLensCrossfadeMs
        camera2Engine.adaptiveLensCrossfade =
            settings.adaptiveLensCrossfade
        val lenses = effectiveLenses()
        val desired = desiredCameraLens(startZoom)
            ?: lenses.firstOrNull { it.id == cameraIdOverride }
            ?: lenses.firstOrNull { it.type == lens }
            ?: return false
        // LOG/Flat and other special modes never reach here (eligibility),
        // so the GL pipeline is the normal 8-bit one.
        camera2Engine.prepareVideoColorProfile(
            VideoColorProfile.OFF, settings.logPreviewLut,
            settings.logLockExposureIsoWb
        )
        if (captureMode == CaptureMode.LIVE && !liveCapturePrepared) {
            val eglContext = withContext(Dispatchers.IO) {
                liveController.prepareCapture()
            }
            camera2Engine.prepareLiveStream(eglContext, null)
            liveCapturePrepared = true
        }
        val photoSession = captureMode == CaptureMode.PHOTO
        val requestedFps = when (captureMode) {
            CaptureMode.LIVE -> liveSettings.fps
            else -> selectedFps.value ?: 30
        }
        val requestedResolution = when (captureMode) {
            CaptureMode.LIVE -> liveSettings.resolution.toVideoRes()
            else -> selectedRes
        }
        camera2Engine.preferredVideoMime = settings.videoCodec.mime
        var cfg = if (photoSession) {
            camera2Engine.negotiateForPhoto(
                desired.id, settings.photoAspectRatio.ratioValue,
                TransitionTuning.performanceMode
            )
        } else {
            camera2Engine.negotiateAny(
                id = desired.id,
                preferred = requestedResolution,
                targetFps = requestedFps,
                allowFpsFallback = false,
                exactResolution = requestedFps >= 60
            )
        } ?: run {
            adaptiveStatusText =
                "original method; fallback: no exact " +
                    "$requestedResolution@$requestedFps format on lens ${desired.id}"
            return false
        }
        if (!photoSession && (cfg.res != requestedResolution ||
                cfg.targetFps != requestedFps)
        ) {
            // Stability first in Video: if the destination lens cannot
            // negotiate the exact selected format, the pair still has
            // to reach that lens. Returning here left the previous
            // ultra-wide+main pair open (its negotiation had succeeded)
            // and zooming to tele stayed a main-sensor crop forever,
            // with force mode retrying the same impossible format.
            // Fall back to the stable 720p30 format instead and say
            // so in the status; the active labels below follow cfg.
            // Live keeps the exact-format contract: its stream format
            // is negotiated with the viewer.
            val stableFps = minOf(requestedFps, 30)
            val stableCfg = if (captureMode == CaptureMode.VIDEO) {
                camera2Engine.negotiateAny(
                    id = desired.id,
                    preferred = VideoRes.HD_720,
                    targetFps = stableFps,
                    allowFpsFallback = false,
                    exactResolution = true
                )
            } else {
                null
            }
            if (stableCfg == null || stableCfg.res != VideoRes.HD_720 ||
                stableCfg.targetFps != stableFps
            ) {
                adaptiveStatusText =
                    "original method; fallback: adaptive group would need " +
                        "${cfg.res}@${cfg.targetFps} instead of " +
                        "$requestedResolution@$requestedFps"
                return false
            }
            AppLog.w(
                "AdaptiveMultiCamera",
                "stable format fallback lens=${desired.id} " +
                    "$requestedResolution@$requestedFps -> " +
                    "${stableCfg.res}@${stableCfg.targetFps}"
            )
            adaptiveStatusText =
                "adaptive stable format ${stableCfg.res}@" +
                    "${stableCfg.targetFps} (selected " +
                    "$requestedResolution@$requestedFps unavailable " +
                    "on lens ${desired.id})"
            cfg = stableCfg
        }
        camera2Active = true
        val surface = if (captureMode == CaptureMode.LIVE) {
            null
        } else {
            val tex = withTimeoutOrNull(2500L) {
                while (camera2Texture == null) delay(20)
                camera2Texture
            }
            if (tex == null) {
                camera2Active = false
                adaptiveStatusText =
                    "original method; fallback: preview texture timed out"
                return false
            }
            tex.setDefaultBufferSize(
                1080, ((1080f / livePreviewAspect()).toInt() / 2) * 2
            )
            camera2Surface?.takeIf { it.isValid }
                ?: Surface(tex).also { camera2Surface = it }
        }
        camera2Engine.evCompensation = settings.evCompensation
        camera2Engine.awbMode = settings.awbMode.mode
        camera2Engine.colorEffectMode = settings.colorProfile.effectMode
        val manualControlsAvailable = captureMode == CaptureMode.LIVE
        camera2Engine.manualExposureEnabled =
            manualControlsAvailable && pro.manualExposure
        camera2Engine.manualIso = pro.iso
        camera2Engine.manualExposureTimeNs = pro.exposureNs
        camera2Engine.manualFocusEnabled =
            manualControlsAvailable && pro.manualFocus
        camera2Engine.manualFocusRatio = pro.focusRatio
        camera2Engine.videoAspect43 = when {
            captureMode == CaptureMode.LIVE -> false
            photoSession ->
                settings.photoAspectRatio != PhotoAspectRatio.RATIO_16_9
            else -> settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3
        }
        camera2Engine.stabilizationSetting = settings.videoStabilization
        camera2Engine.setDenoise(
            settings.videoDenoise, settings.videoDenoiseStrength.factor
        )
        camera2Engine.setHorizonLock(false, settings.horizonMaxRoll.degrees)
        val stillAspect = if (
            settings.photoAspectRatio == PhotoAspectRatio.RATIO_16_9
        ) 16f / 9f else 4f / 3f
        // GL crop denominators are optical factors, not measured HAL
        // switch thresholds (9.7x sensor vs 10x threshold): passing the
        // threshold would jump framing at the switch. The ultra-wide
        // keeps its effective HAL-minimum factor (0.6x), which is the
        // field of view the slider/chip already promise.
        val opticalLenses = lenses.map { lens ->
            if (lens.type == LensType.ULTRAWIDE) lens
            else lens.copy(zoomFactor = lens.opticalZoomFactor)
        }
        val ok = camera2Engine.openAdaptive(
            preview = surface,
            cfg = cfg,
            displayZoom = startZoom,
            modeName = captureMode.name,
            effectiveLenses = opticalLenses,
            originalCameraId = cameraPlan.logicalId
                ?: cameraPlan.lensIds[LensType.WIDE],
            torch = isFlashOn &&
                (captureMode.isVideoLike || captureMode == CaptureMode.LIVE),
            enableStillCapture = photoSession,
            stillAspect = stillAspect
        )
        if (!ok) {
            camera2Active = false
            adaptiveActive = false
            adaptiveStatusText = camera2Engine.adaptiveStatus.describe()
            AppLog.w(
                "AdaptiveMultiCamera",
                "fallback to original route mode=$captureMode " +
                    "zoom=$startZoom status=$adaptiveStatusText"
            )
            return false
        }
        adaptiveActive = true
        // Successful bind starts the stable clock; it must not clear
        // the runtime-failure count or a recurring error retries
        // forever. Only explicit Retry / long stability clears it.
        adaptiveRuntimeRetryGate.onBindSuccess(
            android.os.SystemClock.elapsedRealtime()
        )
        uwAlternativeActive = false
        selectedLens = desired.type
        selectedLensId = desired.id
        activeCameraId = camera2Engine.activeCameraId
        activePhysicalId = desired.id
        activeHasFlash = camera2Engine.hasFlashUnit(desired.id) ||
            caps.hasFlashFor(desired.id)
        minZoomRatio = 1f
        val maxFactor = lenses.maxOf { it.zoomFactor }
        // Proportional allowance beyond the most zoomed sensor, derived
        // from HAL capability; GL crop reaches it in adaptive mode.
        maxZoomRatio = (derivedDisplayMaxZoom() / maxFactor)
            .coerceAtLeast(1f)
        AppLog.i(
            "LensSwitch",
            "adaptive zoom ceiling displayMax=${derivedDisplayMaxZoom()} " +
                "mostFactor=$maxFactor logicalMax=${cameraPlan.logicalMaxZoom} " +
                "lenses=${lenses.map { "${it.id}:${it.zoomFactor}x/hal${it.halMaxZoomRatio}" }}"
        )
        zoomTargetRef[0] = startZoom
        if (!springLoopActive) {
            appliedZoomRef[0] = startZoom
            zoomDisplayState.floatValue = startZoom
            springCurrentLog[0] = ln(startZoom.coerceAtLeast(0.05f))
            springTargetLog[0] = springCurrentLog[0]
        }
        if (photoSession) {
            activeSessionFpsRange = null
            activeFpsLabel = captureMode.label
        } else {
            activeVideoRes = cfg.res
            negotiatedVideoRes = cfg.res
            fps60SelectionResolved = cfg.targetFps >= 60
            fps60FeatureActive = cfg.targetFps >= 60
            activeSessionFpsRange = cfg.fpsRange
            activeFpsLabel = "${cfg.targetFps} FPS"
            if (captureMode == CaptureMode.LIVE) {
                liveController.setCameraFormat(cfg.res, cfg.targetFps)
            }
        }
        // Motion Photo uses the same GL recorder output as the direct
        // Camera2 photo route; the displayed adaptive source feeds it.
        if (photoSession && motionPhotoActive() && !camera2MotionBroken &&
            camera2Engine.adaptiveStillReady
        ) {
            try {
                camera2Engine.setMotionPhotoSurface(null)
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
                val recorder = MotionPhotoRecorder(1080, 1920)
                recorder.start()
                motionRecorderRef[0] = recorder
                camera2Engine.setMotionPhotoSurface(recorder.surface)
                camera2MotionActive = true
            } catch (error: Throwable) {
                AppLog.w("MotionPhoto", "Adaptive recorder failed", error)
                camera2Engine.setMotionPhotoSurface(null)
                motionRecorderRef[0]?.stop()
                motionRecorderRef[0] = null
                camera2MotionActive = false
                camera2MotionBroken = true
            }
        } else if (camera2MotionActive) {
            camera2Engine.setMotionPhotoSurface(null)
            motionRecorderRef[0]?.stop()
            motionRecorderRef[0] = null
            camera2MotionActive = false
        }
        cameraError = null
        AppLog.i(
            "AdaptiveMultiCamera",
            "active mode=$captureMode zoom=$startZoom " +
                "status=${camera2Engine.adaptiveStatus.describe()}"
        )
        return true
    }

    /**
     * Special-mode binds (LOG/Flat, Timelapse/Slow/Cinematic, Horizon,
     * Dual, Live) extracted from bindCameraForLens: the combined method
     * exceeded the JVM 64 KB method limit. Returns true when the mode
     * was handled here (success or reported error), false to fall
     * through to the generic CameraX/Camera2 bind.
     */
    suspend fun bindSpecialMode(
        lens: LensType,
        front: Boolean,
        startZoom: Float,
        cameraIdOverride: String?
    ): Boolean {
                // Only modes handled here get a fresh preview view. Doing
                // this for every bind also destroyed the working Photo /
                // physical-Video TextureView before the generic route ran.
                // Live keeps its existing pipeline and has no local
                // Camera2 preview surface to replace.
                if (Camera2PreviewLifecycle.needsFreshPreview(
                        captureMode,
                        settings.videoColorProfile
                    )
                ) {
                    prepareFreshCamera2Preview()
                }
                if (captureMode == CaptureMode.VIDEO &&
                    settings.videoColorProfile != VideoColorProfile.OFF
                ) {
                    // LOG/Flat exist only on the Camera2/GL pipeline: CameraX
                    // cannot request HLG10 or the flat tonemap curve, so there
                    // is no silent fallback to a normal SDR recording.
                    // Close the previous session and drop stale CameraX use
                    // cases first: if no lens supports the profile, or the
                    // Camera2 start fails, nothing may keep running behind
                    // the error and the record button must not reach an
                    // unbound videoCapture.
                    camera2Engine.closeAll()
                    camera2Active = false
                    camera2Recording = false
                    videoCapture = null
                    imageCapture = null
                    val profile = settings.videoColorProfile
                    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val frontId = manager.cameraIdList.firstOrNull { id ->
                        try {
                            manager.getCameraCharacteristics(id)
                                .get(CameraCharacteristics.LENS_FACING) ==
                                CameraCharacteristics.LENS_FACING_FRONT
                        } catch (_: Exception) { false }
                    }
                    val candidates = if (front) {
                        listOfNotNull(frontId)
                    } else {
                        listOfNotNull(
                            cameraIdOverride,
                            cameraPlan.lensIds[lens],
                            if (supportsNativeLensSwitching() || lens == LensType.WIDE) {
                                cameraPlan.logicalId
                            } else null,
                            if (supportsNativeLensSwitching() || lens == LensType.WIDE) {
                                cameraPlan.hiddenLogicalId
                            } else null,
                            cameraPlan.lensIds[LensType.WIDE],
                            cameraPlan.lensIds[LensType.WIDE]
                        ).distinct()
                    }
                    val profileCandidates = candidates.filter {
                        caps.supportsVideoColorProfile(profile, it)
                    }
                    if (profileCandidates.isEmpty()) {
                        camera2Active = false
                        cameraError = tr(
                            if (profile == VideoColorProfile.LOG10) {
                                "LOG 10-bit is not available on this lens"
                            } else {
                                "Flat is not available on this lens"
                            }
                        )
                        return true
                    }
                    var startedProfileId: String? = null
                    for (profileId in profileCandidates) {
                        selectedLensId = profileId
                        if (startCamera2(lens, startZoom, profileId)) {
                            startedProfileId = profileId
                            break
                        }
                        AppLog.w(
                            "CameraRoute",
                            "$profile bind failed on camera $profileId; " +
                                "trying next candidate"
                        )
                        prepareFreshCamera2Preview()
                    }
                    if (startedProfileId != null) {
                        selectedLens = lens
                        selectedLensId = startedProfileId
                    } else {
                        camera2Active = false
                        cameraError = tr(
                            if (profile == VideoColorProfile.LOG10) {
                                "LOG 10-bit could not start on this phone"
                            } else {
                                "Flat could not start on this phone"
                            }
                        )
                    }
                    return true
                }

                if (captureMode == CaptureMode.TIMELAPSE ||
                    captureMode == CaptureMode.SLOW_MOTION ||
                    captureMode == CaptureMode.CINEMATIC
                ) {
                    // Timelapse/slow motion exist only on the Camera2/GL pipeline: the GL
                    // gate draws selector-approved frames into MediaCodec.
                    // Lens/front/zoom are chosen before recording and frozen
                    // while it runs; there is no CameraX fallback.
                    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val timelapseId = if (front) {
                        manager.cameraIdList.firstOrNull { id ->
                            try {
                                manager.getCameraCharacteristics(id)
                                    .get(CameraCharacteristics.LENS_FACING) ==
                                    CameraCharacteristics.LENS_FACING_FRONT
                            } catch (_: Exception) { false }
                        }
                    } else {
                        // Physical sensor first: these modes switch lenses
                        // by reopening the sensor (zoom before recording),
                        // and per-lens fps/native availability differs.
                        // The logical camera hid that: zooming toward the
                        // ultra-wide never switched sensor and the main
                        // sensor's 60 fps session failed behind a logical
                        // zoom range that promised it.
                        cameraIdOverride ?: cameraPlan.lensIds[lens]
                            ?: cameraPlan.logicalId ?: cameraPlan.hiddenLogicalId
                    }
                    if (timelapseId == null) {
                        cameraError = tr(
                            when (captureMode) {
                                CaptureMode.CINEMATIC -> "Cinematic is not available on this phone"
                                CaptureMode.SLOW_MOTION -> "Slow motion is not available on this phone"
                                else -> "Timelapse is not available on this phone"
                            }
                        )
                        return true
                    }
                    // Physical sensor first, then logical/hidden-logical,
                    // then the main sensor: one refused auxiliary sensor
                    // must not make the whole mode unavailable.
                    val candidates = if (front) {
                        listOf(timelapseId)
                    } else {
                        listOfNotNull(
                            timelapseId,
                            cameraPlan.logicalId,
                            cameraPlan.hiddenLogicalId,
                            cameraPlan.lensIds[LensType.WIDE]
                        ).distinct()
                    }
                    var startedId: String? = null
                    for (candidate in candidates) {
                        selectedLensId = candidate
                        if (startCamera2(lens, startZoom, candidate)) {
                            startedId = candidate
                            break
                        }
                        AppLog.w(
                            "CameraRoute",
                            "$captureMode bind failed on camera $candidate; " +
                                "trying next candidate"
                        )
                        prepareFreshCamera2Preview()
                    }
                    if (startedId != null) {
                        selectedLens = if (!front &&
                            startedId == cameraPlan.lensIds[LensType.WIDE] &&
                            startedId != timelapseId
                        ) {
                            LensType.WIDE
                        } else {
                            lens
                        }
                        selectedLensId = startedId
                    } else {
                        camera2Active = false
                        cameraError = tr(
                            when (captureMode) {
                                CaptureMode.CINEMATIC ->
                                    "Cinematic could not start the Camera2 pipeline on this phone"
                                CaptureMode.SLOW_MOTION ->
                                    "Slow motion could not start the Camera2 pipeline on this phone"
                                else ->
                                    "Timelapse could not start the Camera2 pipeline on this phone"
                            }
                        )
                    }
                    return true
                }

                if (captureMode == CaptureMode.HORIZON_LOCK) {
                    // Rear camera only, always on the Camera2 + GL pipeline:
                    // CameraX cannot counter-rotate the frame, so there is no
                    // silent fallback when Camera2 refuses the sensor.
                    camera2Engine.setHorizonLock(true, settings.horizonMaxRoll.degrees)
                    val horizonId = when {
                        usesHiddenLogical() -> cameraPlan.hiddenLogicalId
                        supportsNativeLensSwitching() ->
                            cameraPlan.logicalId ?: cameraPlan.lensIds[lens]
                        else -> cameraIdOverride ?: cameraPlan.lensIds[lens]
                            ?: cameraPlan.logicalId ?: cameraPlan.hiddenLogicalId
                    }
                    if (horizonId == null) {
                        cameraError = tr("Horizon Lock is not available on this phone")
                        return true
                    }
                    val horizonCandidates = listOfNotNull(
                        horizonId,
                        cameraPlan.logicalId,
                        cameraPlan.hiddenLogicalId,
                        cameraPlan.lensIds[lens],
                        cameraPlan.lensIds[LensType.WIDE]
                    ).distinct()
                    var startedHorizonId: String? = null
                    for (candidate in horizonCandidates) {
                        selectedLensId = candidate
                        if (startCamera2(lens, startZoom, candidate)) {
                            startedHorizonId = candidate
                            break
                        }
                        AppLog.w(
                            "CameraRoute",
                            "Horizon Lock bind failed on camera $candidate; " +
                                "trying next candidate"
                        )
                        prepareFreshCamera2Preview()
                    }
                    if (startedHorizonId != null) {
                        selectedLens = if (
                            startedHorizonId == cameraPlan.lensIds[LensType.WIDE] &&
                            startedHorizonId != horizonId
                        ) {
                            LensType.WIDE
                        } else {
                            lens
                        }
                        selectedLensId = startedHorizonId
                    } else {
                        camera2Active = false
                        cameraError = tr(
                            "Horizon Lock could not start the Camera2 pipeline on this phone"
                        )
                    }
                    return true
                }

                if (captureMode == CaptureMode.DUAL_RECORDING) {
                    if (android.os.Build.VERSION.SDK_INT <
                        android.os.Build.VERSION_CODES.R
                    ) {
                        cameraError = tr(
                            "Dual recording needs Android 11 or newer for concurrent cameras"
                        )
                        return true
                    }
                    // Front+rear concurrent Camera2 sessions composited in GL.
                    // Availability was gated by the HAL concurrent-camera sets
                    // (DeviceCapabilities); a start failure is reported, never
                    // faked with a single camera.
                    camera2Engine.closeAll()
                    camera2Active = false
                    camera2Recording = false
                    val frontId = caps.dualFrontCameraId
                    // Main 1x rear only in Dual: concurrent physical main
                    // sensor, or a concurrent logical camera pinned at
                    // ratio 1.0. No ultra-wide/tele switching in this mode.
                    val startCandidates = DualTransitionLogic.mainRearCandidates(
                        lenses = effectiveLenses(),
                        concurrentRearIds = caps.dualRearCameraIds,
                        logicalOptions = dualLogicalOptions()
                    )
                    if (frontId == null || startCandidates.isEmpty()) {
                        cameraError = tr(
                            caps.dualUnavailableReasonKey
                                ?: "This phone does not support front and rear cameras at the same time"
                        )
                        return true
                    }
                    // Show the GL preview overlay so its TextureView appears.
                    dualActive = true
                    val tex = withTimeoutOrNull(2500L) {
                        while (camera2Texture == null) delay(20)
                        camera2Texture
                    }
                    if (tex == null) {
                        dualActive = false
                        cameraError = tr("Unable to start the camera")
                        return true
                    }
                    tex.setDefaultBufferSize(
                        1080, ((1080f / livePreviewAspect()).toInt() / 2) * 2
                    )
                    val surface = camera2Surface?.takeIf { it.isValid }
                        ?: Surface(tex).also { camera2Surface = it }
                    dualEngine.mainIsFront = dualMainIsFront
                    dualEngine.pipCorner = settings.dualPipCorner
                    dualEngine.pipSize = settings.dualPipSize
                    dualEngine.setTorch(isFlashOn)
                    dualEngine.onError = { message ->
                        runOnMain {
                            cameraError = message
                            // Finalize the file instead of leaving the
                            // recorder running against a dead camera.
                            if (dualRecording) stopRecordingRef[0]?.invoke()
                        }
                    }
                    var startedRoute: DualLensRouting.Route? = null
                    for (candidate in startCandidates) {
                        // start() itself retries CAMERA_IN_USE/disconnect
                        // with backoff after awaited cleanup of partial
                        // sessions (previous mode still releasing).
                        if (dualEngine.start(surface, frontId, candidate.cameraId)) {
                            startedRoute = candidate
                            break
                        }
                    }
                    val dualStarted = startedRoute != null
                    val startedRearId = startedRoute?.cameraId
                    if (dualStarted) {
                        zoomTargetRef[0] = 1f
                        appliedZoomRef[0] = 1f
                        zoomDisplayState.floatValue = 1f
                        selectedLens = LensType.WIDE
                        selectedLensId = startedRearId
                        activeCameraId = startedRearId
                        activeHasFlash = caps.hasFlashFor(startedRearId)
                        // Dual is capped at 1080p30 (concurrent-stream limits).
                        activeVideoRes = if (selectedRes == VideoRes.HD_720) {
                            VideoRes.HD_720
                        } else {
                            VideoRes.FHD_1080
                        }
                        negotiatedVideoRes = activeVideoRes
                        activeFpsLabel = "30 FPS"
                        activeSessionFpsRange = Range(30, 30)
                        fps60SelectionResolved = false
                        fps60FeatureActive = false
                        cameraError = null
                    } else {
                        dualActive = false
                        cameraError = tr(
                            "Dual recording could not start: this phone refused concurrent front and rear cameras"
                        )
                    }
                    return true
                }

                if (captureMode == CaptureMode.LIVE) {
                    if (!liveCapturePrepared) {
                        val eglContext = withContext(Dispatchers.IO) { liveController.prepareCapture() }
                        camera2Engine.prepareLiveStream(eglContext, null)
                        liveCapturePrepared = true
                    }
                    val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val usePhysicalLens = !front && usesPhysicalSensorsVideo(liveSettings.fps)
                    val useHiddenLogical = !front && usesHiddenLogical(liveSettings.fps)
                    val requestedId = if (useHiddenLogical) {
                        cameraPlan.hiddenLogicalId
                    } else if (front) {
                        manager.cameraIdList.firstOrNull { id ->
                            try {
                                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                                    CameraCharacteristics.LENS_FACING_FRONT
                            } catch (_: Exception) { false }
                        }
                    } else {
                        val preferredBackCamera = if (usePhysicalLens) {
                            cameraPlan.lensIds[lens] ?: cameraIdOverride?.takeIf { id ->
                                id in cameraPlan.lensIds.values
                            } ?: cameraPlan.lensIds[LensType.WIDE] ?: cameraPlan.logicalId
                        } else {
                            cameraPlan.logicalId ?: cameraPlan.lensIds[LensType.WIDE] ?: cameraIdOverride
                        }
                        preferredBackCamera ?: manager.cameraIdList.firstOrNull { id ->
                            try {
                                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                                    CameraCharacteristics.LENS_FACING_BACK
                            } catch (_: Exception) { false }
                        }
                    }
                    if (requestedId == null) {
                        liveController.reportCameraError("No compatible camera is available for LIVE")
                        cameraError = tr("Camera not available")
                        return true
                    }
                    val liveCandidates = if (front) {
                        listOf(requestedId)
                    } else {
                        listOfNotNull(
                            requestedId,
                            cameraPlan.logicalId,
                            cameraPlan.lensIds[LensType.WIDE],
                            cameraPlan.lensIds[lens],
                            cameraPlan.hiddenLogicalId.takeUnless { hiddenLogicalFailed }
                        ).distinct()
                    }
                    for (candidate in liveCandidates) {
                        selectedLensId = candidate
                        camera2Active = false
                        camera2Recording = false
                        if (startCamera2(lens, startZoom, candidate)) {
                            selectedLens = if (
                                candidate == cameraPlan.lensIds[LensType.WIDE] &&
                                candidate != requestedId
                            ) {
                                LensType.WIDE
                            } else {
                                lens
                            }
                            selectedLensId = candidate
                            return true
                        }
                        camera2Active = false
                        if (candidate == cameraPlan.hiddenLogicalId) {
                            hiddenLogicalFailed = true
                            AppLog.w(
                                "CameraRoute",
                                "Hidden logical camera $candidate failed; using single sensors"
                            )
                        } else {
                            AppLog.w(
                                "CameraRoute",
                                "Live bind failed on camera $candidate; trying next candidate"
                            )
                        }
                    }
                    cameraError = tr("Unable to start the camera")
                    liveController.reportCameraError("Unable to start the camera")
                    return true
                }

        return false
    }

    /**
     * Close the experimental UW logical device and wait for the HAL to
     * report it available before CameraX opens the native logical camera.
     * Extracted from bindCameraForLens, which exceeded the JVM 64 KB
     * method limit with the UW crossing code inline.
     */
    suspend fun closeLeavingUwAlternative(leavingLogicalId: String?) {
        val available = camera2Engine.closeAllAndAwaitAvailable(
            leavingLogicalId, timeoutMs = 2_500L
        )
        camera2Active = false
        camera2Recording = false
        uwAlternativeActive = false
        // Stale UW selection must not steer the native bind or
        // its fallback to a physical child id.
        selectedLens = LensType.WIDE
        selectedLensId = cameraPlan.lensIds[LensType.WIDE]
        android.util.Log.i(
            "CameraRoute",
            "UW crossing native bind: logical=$leavingLogicalId " +
                "available=$available selector=logical"
        )
        delay(120)
    }

    /**
     * Native bind after leaving UW failed: re-enter the UW alternative
     * just below 1x to preserve a live preview instead of a dead camera
     * that keeps restarting. The user can cross again; no loop is started.
     * Returns true when the UW preview was restored.
     */
    suspend fun restoreUwPreviewAfterNativeFailure(
        leavingLogicalId: String?,
        failureMessage: String?
    ): Boolean {
        if (!experimentalUltraWideSupported()) return false
        val uwId = cameraPlan.lensIds[LensType.ULTRAWIDE]
        android.util.Log.w(
            "CameraRoute",
            "UW crossing native bind failed ($failureMessage); " +
                "restoring UW preview uw=$uwId"
        )
        camera2Engine.closeAllAndAwaitAvailable(
            leavingLogicalId, timeoutMs = 2_500L
        )
        if (uwId != null && startCamera2(LensType.ULTRAWIDE, 0.99f, uwId)) {
            uwAlternativeActive = true
            selectedLens = LensType.ULTRAWIDE
            selectedLensId = uwId
            cameraError = null
            return true
        }
        return false
    }

    /**
     * Hidden-logical and direct physical-sensor routes, extracted from
     * bindCameraForLens (JVM 64 KB method limit). Returns handled=true
     * when the bind is complete here, plus the logical-mode flag the
     * generic CameraX route must continue with otherwise.
     */
    suspend fun bindHiddenOrPhysicalRoute(
        lens: LensType,
        front: Boolean,
        startZoom: Float,
        cameraIdOverride: String?,
        initialLogicalMode: Boolean
    ): Pair<Boolean, Boolean> {
        var currentLogicalMode = initialLogicalMode
        if (!front && usesHiddenLogical()) {
            val hiddenId = cameraPlan.hiddenLogicalId
            if (startCamera2(LensType.WIDE, startZoom, hiddenId)) {
                selectedLens = LensType.WIDE
                selectedLensId = hiddenId
                return true to currentLogicalMode
            }
            AppLog.w("CameraRoute", "Hidden logical camera $hiddenId failed; using single sensors")
            hiddenLogicalFailed = true
            camera2Engine.closeAll()
            camera2Active = false
            selectedLensId = null
            scope.launch { bindRef[0]?.invoke(lens, front, startZoom, null) }
            return true to currentLogicalMode
        }

        if (!front && (usesPhysicalSensorsVideo() || usesPhysicalSensorsPhoto())) {
            val directPhotoRoute = usesPhysicalSensorsPhoto()
            val c2Lens = if (cameraPlan.lensIds.containsKey(lens)) lens else LensType.WIDE
            if (startCamera2(c2Lens, startZoom, cameraIdOverride)) {
                selectedLens = c2Lens
                uwAlternativeActive = experimentalUltraWideSupported() &&
                    supportsNativeLensSwitching() && startZoom < 1f &&
                    c2Lens == LensType.ULTRAWIDE
                if (directPhotoRoute) selectedLensId = cameraIdOverride ?: cameraPlan.lensIds[c2Lens]
                return true to currentLogicalMode
            }
            if (experimentalUltraWideSupported() && supportsNativeLensSwitching() &&
                startZoom < 1f
            ) {
                // Alternative failed: back to native, disable the
                // experiment, and do NOT poison the physical engine.
                android.util.Log.w(
                    "CameraRoute",
                    "Ultra-wide alternative failed; disabling experiment, native zoom"
                )
                // Session-only: saved setting is preserved.
                uwAlternativeFailed = true
                uwAlternativeFailureReason =
                    camera2Engine.lastSessionFailureReason
                        ?: "logical session with physical ultra-wide failed"
                uwAlternativeActive = false
                currentLogicalMode = true
            } else if (captureMode == CaptureMode.VIDEO) {
                physicalEngineFailed = true
            }
            if (directPhotoRoute) {
                android.util.Log.w("CameraRoute", "Direct Camera2 photo open failed; retrying with CameraX lens selection")
            }
            // Camera2 could not open this sensor. Let the CameraX route below retry the
            // requested physical lens, or the native logical camera if it truly supports it.
            if (!uwAlternativeFailed) currentLogicalMode = isLogicalCameraMode()
        }
        return false to currentLogicalMode
    }

    /**
     * Portrait/Night manufacturer pipeline selection, extracted from
     * bindCameraForLens (JVM 64 KB method limit). Returns the selector
     * to bind; sets portraitNative/nightSource as a side effect.
     */
    suspend fun portraitNightSelector(
        provider: ProcessCameraProvider,
        baseSelector: CameraSelector,
        selectedInfo: CameraInfo?
    ): CameraSelector {
        var selector = baseSelector
        // Portrait: prefer the phone's own pipeline (CameraX BOKEH extension, then Camera2 scene mode)
        NativePortrait.sceneModeActive = false
        if (captureMode == CaptureMode.PORTRAIT) {
            NativePortrait.ensureInit(context, provider)
            val extSelector = NativePortrait.extensionSelector(baseSelector)
            if (extSelector != null) {
                selector = extSelector
                portraitNative = true
            } else if (NativePortrait.sceneModeSupported(context, selectedInfo)) {
                NativePortrait.sceneModeActive = true
                portraitNative = true
            } else {
                portraitNative = false
            }
        } else {
            portraitNative = null
        }

        // Night: manufacturer NIGHT extension, then Camera2 night scene mode, then our own multi-frame algorithm
        NativeNight.sceneModeActive = false
        if (captureMode == CaptureMode.NIGHT) {
            NativePortrait.ensureInit(context, provider)
            val nightSelector = NativeNight.extensionSelector(baseSelector)
            if (nightSelector != null) {
                selector = nightSelector
                nightSource = NightSource.EXTENSION
            } else if (NativeNight.sceneModeSupported(context, selectedInfo)) {
                NativeNight.sceneModeActive = true
                nightSource = NightSource.SCENE_MODE
            } else {
                nightSource = NightSource.SOFTWARE
            }
        } else {
            nightSource = null
        }
        return selector
    }

    /**
     * Early bind routes extracted from bindCameraForLens (JVM method-size
     * limit): adaptive experiment first when eligible, then special
     * modes, then hidden/physical route. Returns (bound, logicalMode).
     * A false bound result continues with the exact original route.
     */
    suspend fun tryEarlyBindRoutes(
        lens: LensType,
        front: Boolean,
        startZoom: Float,
        cameraIdOverride: String?,
        currentLogicalMode: Boolean
    ): Pair<Boolean, Boolean> {
        if (!front && adaptiveEligible()) {
            var attempt = 0
            var retryLens = lens
            var retryZoom = startZoom
            var retryCameraId = cameraIdOverride
            while (true) {
                attempt++
                if (bindAdaptive(retryLens, retryZoom, retryCameraId)) {
                    return true to currentLogicalMode
                }
                if (!settings.forceAdaptiveMultiCamera ||
                    !settings.experimentalAdaptiveMultiCamera) break
                // Latest destination wins: if the user already zoomed
                // back inside the pair that is still open, stop
                // retrying the stale destination and keep that pair
                // instead of holding bindMutex against every later
                // switch. A different outside destination retargets
                // the retry instead of being lost behind this loop.
                val latestZoom = zoomTargetRef[0]
                val latestDesired = desiredCameraLens(latestZoom)
                if (latestDesired != null &&
                    camera2Engine.adaptiveContains(latestDesired.id)
                ) {
                    AppLog.i("AdaptiveMultiCamera",
                        "FORCE adaptive retry stopped: latest zoom " +
                            "$latestZoom is inside the open pair")
                    camera2Active = true
                    adaptiveActive = true
                    adaptiveStatusText =
                        camera2Engine.adaptiveStatus.describe()
                    return true to currentLogicalMode
                }
                if (latestDesired != null &&
                    latestDesired.id != retryCameraId &&
                    kotlin.math.abs(latestZoom - retryZoom) > 0.001f
                ) {
                    retryLens = latestDesired.type
                    retryZoom = latestZoom
                    retryCameraId = latestDesired.id
                }
                adaptiveStatusText =
                    "FORCE adaptive retrying destination pair " +
                        "(attempt $attempt); no original fallback"
                AppLog.w("AdaptiveMultiCamera",
                    "FORCE adaptive bind failed attempt=$attempt " +
                        "zoom=$retryZoom; retrying destination pair")
                delay(1_000L)
            }
        }
        if (bindSpecialMode(lens, front, startZoom, cameraIdOverride)) {
            return true to currentLogicalMode
        }
        val routeResult = bindHiddenOrPhysicalRoute(
            lens, front, startZoom, cameraIdOverride, currentLogicalMode
        )
        return routeResult.first to routeResult.second
    }

    suspend fun bindCameraForLens(
        lens: LensType,
        front: Boolean = isFrontCamera,
        startZoom: Float = zoomTargetRef[0],
        cameraIdOverride: String? = null,
        force: Boolean = false
    ) {
        // Never tear the session down under an active still acquisition
        // (HDR/Burst/Long Exposure/Night/Camera2 still/portrait/
        // Photosphere): defer and rebind the then-current state when
        // the last acquisition finishes. Fatal-error restart forces it.
        if (!force && captureAcquisitionActive()) {
            pendingRebindAfterAcquisition = true
            return
        }
        cancelPendingLensSwitch()
        val provider = cameraProvider ?: return
        // Latest bind wins: rapid lens/mode requests queueing on bindMutex
        // must not each tear down and reopen an intermediate sensor.
        bindRequestGeneration += 1L
        val thisBindRequest = bindRequestGeneration
        bindMutex.withLock {
            if (thisBindRequest != bindRequestGeneration) {
                android.util.Log.i(
                    "LensSwitch",
                    "skipped superseded bind request $thisBindRequest " +
                        "(latest $bindRequestGeneration)"
                )
                return@withLock
            }
            cameraBindGeneration += 1L
            val thisBindGeneration = cameraBindGeneration
            uwZoomRef[0] = startZoom
            fps60SelectionResolved = false
            fps60FeatureActive = false
            negotiatedVideoRes = null
            // Leaving the experimental UW session: the Camera2 engine
            // holds the logical device with a forced physical output.
            // Native rebind must close that device and wait for the HAL
            // to report it available before CameraX opens the logical
            // camera; opening the main physical child in that window is
            // the S22 "opening sensor 5 / camera restarts" failure.
            val leavingUwAlternative = !front && camera2Active &&
                camera2Engine.forcedPhysicalCameraId != null
            val leavingLogicalId = if (leavingUwAlternative) {
                camera2Engine.logicalParentId ?: cameraPlan.logicalId
            } else null
            if (leavingUwAlternative) {
                android.util.Log.i(
                    "CameraRoute",
                    "UW crossing to native: logical=$leavingLogicalId " +
                        "physical=${camera2Engine.forcedPhysicalCameraId} " +
                        "destLens=$lens startZoom=$startZoom " +
                        "selectedLensId=$selectedLensId"
                )
            }
            var currentLogicalMode = isLogicalCameraMode() || leavingUwAlternative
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
                            throw IllegalStateException("The previous sensor did not release the CameraX session")
                        }
                    }
                    delay(120)
                }

                releasePreviousSession(previousCamera)
                delay(80)

                // Leaving Dual recording: release both concurrent cameras
                // before any other engine opens a sensor.
                if (captureMode != CaptureMode.DUAL_RECORDING && dualActive) {
                    // Await both concurrent devices closed before the next
                    // engine opens a sensor (serialized by bindMutex).
                    dualEngine.stopAndAwait()
                    dualActive = false
                    dualRecording = false
                }

                val earlyRoute = tryEarlyBindRoutes(
                    lens, front, startZoom, cameraIdOverride,
                    currentLogicalMode
                )
                currentLogicalMode = earlyRoute.second
                if (earlyRoute.first) {
                    return@withLock
                }
                if (leavingUwAlternative) {
                    closeLeavingUwAlternative(leavingLogicalId)
                    currentLogicalMode = true
                } else {
                    camera2Engine.closeAll()
                    camera2Active = false
                    camera2Recording = false
                }

                val effectiveLens = if (!front && !currentLogicalMode && !cameraPlan.lensIds.containsKey(lens)) {
                    LensType.WIDE
                } else lens
                val baseSelector = if (leavingUwAlternative &&
                    cameraPlan.logicalId != null
                ) {
                    MultiCameraHelper.buildSelectorForLens(cameraPlan.logicalId)
                } else {
                    makeCameraSelector(effectiveLens, front, cameraIdOverride)
                }
                var selector = baseSelector
                val selectedInfo = try {
                    provider.getCameraInfo(selector)
                } catch (_: Exception) {
                    try { selector.filter(provider.availableCameraInfos).firstOrNull() }
                    catch (_: Exception) { null }
                }

                selector = portraitNightSelector(provider, baseSelector, selectedInfo)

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
                        // Exact negotiation only: the selected resolution
                        // at 60 FPS, never a silently lower resolution and
                        // never a preferred group that drops FPS_60.
                        val groupedUseCases = makeUseCases(selectedInfo, useFeatureGroupVideoQuality = true)
                        val candidate = try {
                            makeSessionConfig(
                                groupedUseCases,
                                requireFps60 = true,
                                recordingQualityFeature = recordingQualityFeature(selectedRes),
                                generation = thisBindGeneration
                            )
                        } catch (_: Exception) { null }
                        val requiredSupported = try {
                            candidate != null && selectedInfo?.isSessionConfigSupported(candidate) == true
                        } catch (_: Exception) { false }
                        AppLog.i(
                            "CameraFps",
                            "exact 60 negotiation res=$selectedRes camera=" +
                                "${try { selectedInfo?.let { Camera2CameraInfo.from(it).cameraId } } catch (_: Exception) { null }} " +
                                "requiredFeatureGroupSupported=$requiredSupported " +
                                "compatibleRanges=$compatibleRanges"
                        )
                        if (requiredSupported && candidate != null) {
                            useCases = groupedUseCases
                            sessionToBind = candidate
                            requestFps60Feature = true
                            fps60RequestedQuality = selectedRes
                        }
                        if (!requestFps60Feature) {
                            // Some providers expose fixed 60 FPS only
                            // through the session frame-rate range.
                            val fixed60 = chooseFpsRange(compatibleRanges, 60)
                            if (fixed60 != null) {
                                val rangeCandidate = try { makeSessionConfig(useCases, fixed60) } catch (_: Exception) { null }
                                val supported = try {
                                    rangeCandidate != null && selectedInfo?.isSessionConfigSupported(rangeCandidate) == true
                                } catch (_: Exception) { false }
                                if (supported && rangeCandidate != null) {
                                    sessionToBind = rangeCandidate
                                    selectedRange = fixed60
                                    AppLog.i("CameraFps", "Using explicit CameraX range $fixed60 for 60 FPS recording")
                                }
                            }
                            fps60SelectionResolved = true
                            fps60FeatureActive = selectedRange?.let { it.lower == 60 && it.upper == 60 } == true
                        }
                        if (!requestFps60Feature && selectedRange == null) {
                            // CameraX cannot do exact 60 here. Before
                            // giving up, try the exact Camera2 session on
                            // the logical camera (native HAL lens
                            // switching, AE range/session parameters and
                            // MediaRecorder frame rate all set for 60).
                            val logicalId = cameraPlan.logicalId
                            camera2Engine.preferredVideoMime = settings.videoCodec.mime
                            val camera2Exact60 = !front && logicalId != null &&
                                videoColorProfileNow() == VideoColorProfile.OFF &&
                                camera2Engine.supportsFrameRate(logicalId, selectedRes, targetFps = 60)
                            AppLog.i(
                                "CameraFps",
                                "CameraX exact 60 unsupported res=$selectedRes; " +
                                    "Camera2 logical exact60=$camera2Exact60 logical=$logicalId"
                            )
                            if (camera2Exact60 && logicalId != null &&
                                startCamera2(LensType.WIDE, startZoom, logicalId)
                            ) {
                                if (activeVideoRes == selectedRes && fps60FeatureActive) {
                                    selectedLens = LensType.WIDE
                                    uwAlternativeActive = false
                                    AppLog.i(
                                        "CameraFps",
                                        "Camera2 logical session bound exact ${selectedRes}@60 " +
                                            "range=$activeSessionFpsRange measuredFps=$measuredSessionFps"
                                    )
                                    return@withLock
                                }
                                AppLog.w(
                                    "CameraFps",
                                    "Camera2 logical session not exact60: res=$activeVideoRes " +
                                        "label=$activeFpsLabel range=$activeSessionFpsRange"
                                )
                                camera2Engine.closeAll()
                                camera2Active = false
                                camera2Recording = false
                            }
                            // No exact 60 route on this camera+resolution:
                            // downgrade the selection honestly and rebuild
                            // the use cases at 30 so no 60 AE pin/bitrate
                            // leaks into the Auto session.
                            applyFps60Downgrade(
                                "required feature group, explicit range and Camera2 exact session unsupported",
                                activePhysicalId ?: try {
                                    selectedInfo?.let { Camera2CameraInfo.from(it).cameraId }
                                } catch (_: Exception) { null }
                            )
                            useCases = makeUseCases(selectedInfo)
                            baseSession = makeSessionConfig(useCases)
                            sessionToBind = baseSession
                            val ranges30 = try {
                                selectedInfo?.getSupportedFrameRateRanges(baseSession) ?: emptySet()
                            } catch (_: Exception) { emptySet() }
                            supportedFpsRanges = ranges30
                            selectedRange = chooseFpsRange(ranges30, 30)
                            if (selectedRange != null) {
                                val candidate30 = makeSessionConfig(useCases, selectedRange)
                                val supported30 = try {
                                    selectedInfo?.isSessionConfigSupported(candidate30) == true
                                } catch (_: Exception) { false }
                                if (supported30) sessionToBind = candidate30 else selectedRange = null
                            }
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
                    val crop43Video = captureMode == CaptureMode.VIDEO &&
                        settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3 && selectedFps != TargetFps.FPS_60
                    return if (crop43Video) {
                        // Classic shared ViewPort: crops preview and recording to 3:4 together
                        val group = androidx.camera.core.UseCaseGroup.Builder()
                            .setViewPort(
                                androidx.camera.core.ViewPort.Builder(
                                    android.util.Rational(3, 4),
                                    previewView.display?.rotation ?: Surface.ROTATION_0
                                ).setScaleType(androidx.camera.core.ViewPort.FILL_CENTER).build()
                            )
                            .apply { targetUseCases.forEach { addUseCase(it) } }
                            .build()
                        provider.bindToLifecycle(lifecycleOwner, targetSelector, group)
                    } else if (supported || preserveSessionConfig) {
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
                        throw IllegalStateException("CameraDevice not opened on sensor ${lens.label}")
                    }
                    val previewStarted = awaitPreviewState(previewView, PreviewView.StreamState.STREAMING, 1800L)
                    if (!previewStarted) {
                        throw IllegalStateException("Preview not started on sensor ${lens.label}")
                    }
                    val previewSize = targetUseCases.filterIsInstance<Preview>().firstOrNull()
                        ?.resolutionInfo?.resolution
                    if (previewSize != null) {
                        AppLog.i("CameraPreview", "${lens.label} preview: ${previewSize.width}x${previewSize.height}")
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
                    // The phone's native portrait could not be bound: use our own neural portrait instead
                    if (portraitNative == true) {
                        portraitNative = false
                        NativePortrait.sceneModeActive = false
                        selector = baseSelector
                    }
                    // The phone's night pipeline could not be bound: use our own multi-frame night mode instead
                    if (nightSource == NightSource.EXTENSION || nightSource == NightSource.SCENE_MODE) {
                        nightSource = NightSource.SOFTWARE
                        NativeNight.sceneModeActive = false
                        selector = baseSelector
                    }
                    // Disable one suspect at a time (most invasive first):
                    // marking all three hid working features when only one
                    // combination actually failed. The retry loop below
                    // keeps disabling the next suspect after each failure
                    // until nothing is left to disable, so Motion Photo +
                    // RAW with RAW as the real culprit still starts.
                    fun disableNextBindFeature(): Boolean = when {
                        lastBindUsedMotionPhoto && !motionPhotoBroken -> {
                            motionPhotoBroken = true; true
                        }
                        lastBindUsedRawJpeg && !rawJpegBroken -> {
                            rawJpegBroken = true; true
                        }
                        lastBindUsedUltraHdr && !ultraHdrBroken -> {
                            ultraHdrBroken = true; true
                        }
                        else -> false
                    }
                    disableNextBindFeature()
                    if (requestFps60Feature) {
                        fps60RequestedQuality = null
                        cameraBindGeneration += 1L
                    }
                    if (selectedFps == TargetFps.FPS_60) {
                        fps60SelectionResolved = true
                        fps60FeatureActive = false
                    }
                    // Cycle: each failed retry disables the next suspect
                    // feature and rebinds, until the camera starts or no
                    // suspect remains. One retry was not enough when two
                    // features were active and the second was the culprit.
                    while (boundCamera == null) {
                        releasePreviousSession(boundCamera ?: lastAttemptCamera)
                        lastAttemptCamera = null
                        delay(100)
                        val autoUseCases = makeUseCases(selectedInfo)
                        // If the grouped CameraX 60 FPS session could not bind, retry with a plain
                        // session and a fixed 60 FPS range before settling for automatic frame rate.
                        val retry60Range = if (requestFps60Feature && selectedFps == TargetFps.FPS_60)
                            chooseFpsRange(compatibleRanges, 60) else null
                        val retry60Session = retry60Range?.let { makeSessionConfig(autoUseCases, it) }
                        val retry60Supported = try {
                            retry60Session != null && selectedInfo?.isSessionConfigSupported(retry60Session) == true
                        } catch (_: Exception) { false }
                        val effectiveRetryRange = retry60Range.takeIf { retry60Supported }
                        val retrySession = if (effectiveRetryRange != null) retry60Session!! else makeSessionConfig(autoUseCases)
                        try {
                            boundCamera = bindAndVerifyPreview(
                                selector, selectedInfo, retrySession, autoUseCases,
                                preserveSessionConfig = effectiveRetryRange != null
                            )
                            boundFpsRange = effectiveRetryRange
                            if (selectedFps == TargetFps.FPS_60) {
                                fps60SelectionResolved = true
                                fps60FeatureActive = effectiveRetryRange != null
                            }
                            updateFpsLabel(effectiveRetryRange)
                        } catch (_: Exception) {
                            boundCamera = null
                            if (!disableNextBindFeature()) break
                        }
                    }

                    if (boundCamera == null) {
                        releasePreviousSession(lastAttemptCamera)
                        lastAttemptCamera = null
                        // Unblocks the BufferQueueProducer if the failed logical camera left the SurfaceView connected
                        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        delay(120)
                        try {
                            val failedLogical = cameraPlan.logicalId
                            if (!front && currentLogicalMode && failedLogical != null) {
                                failedLogicalIds = failedLogicalIds + failedLogical
                                cameraPlan = MultiCameraHelper.analyze(
                                    context,
                                    provider.availableCameraInfos,
                                    profile,
                                    excludedIds = failedLogicalIds
                                )
                            }
                            val fallbackSelector = if (front) {
                                CameraSelector.DEFAULT_FRONT_CAMERA
                            } else if ((leavingUwAlternative || currentLogicalMode) &&
                                cameraPlan.logicalId != null
                            ) {
                                // Native logical camera, never its main
                                // physical child: opening that child while
                                // the logical device is still releasing is
                                // what restarted the camera on S22.
                                if (leavingUwAlternative) {
                                    camera2Engine.closeAllAndAwaitAvailable(
                                        leavingLogicalId, timeoutMs = 2_500L
                                    )
                                    delay(120)
                                }
                                MultiCameraHelper.buildSelectorForLens(
                                    cameraPlan.logicalId
                                )
                            } else {
                                val targetId = selectedLensId ?: cameraPlan.lensIds[effectiveLens] ?: cameraPlan.lensIds[LensType.WIDE]
                                MultiCameraHelper.buildSelectorForLens(targetId)
                            }
                            val fallbackInfo = try { provider.getCameraInfo(fallbackSelector) } catch (_: Exception) { null }
                            val fallbackUseCases = makeUseCases(fallbackInfo)
                            val fallbackSession = makeSessionConfig(fallbackUseCases)
                            boundCamera = bindAndVerifyPreview(fallbackSelector, fallbackInfo, fallbackSession, fallbackUseCases)
                            boundFpsRange = null
                            usedFallbackLens = !front && currentLogicalMode &&
                                !leavingUwAlternative
                        } catch (fallbackError: Exception) {
                            try { provider.unbindAll() } catch (_: Exception) {}
                            if (leavingUwAlternative &&
                                restoreUwPreviewAfterNativeFailure(
                                    leavingLogicalId, fallbackError.message
                                )
                            ) {
                                return@withLock
                            }
                            cameraError = fallbackError.localizedMessage ?: tr("Unable to start the camera")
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
                    if (usedFallbackLens) {
                        selectedLensId = cameraPlan.lensIds[LensType.WIDE]
                    } else if (!front && !currentLogicalMode) {
                        selectedLensId = cameraIdOverride ?: cameraPlan.lensIds[effectiveLens]
                    }
                    onCameraBound(camera, zoomTargetRef[0], boundFpsRange)
                    if (requestedFps == TargetFps.FPS_60 && fps60SelectionResolved &&
                        !fps60FeatureActive && boundFpsRange?.upper != 60
                    ) {
                        applyFps60Downgrade(
                            "bound session resolved without 60 FPS range/feature",
                            activePhysicalId ?: activeCameraId
                        )
                    }
                } else if (cameraError == null) {
                    cameraError = tr("The selected camera is not available")
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                error.printStackTrace()
                cameraError = error.localizedMessage ?: tr("Error while reconfiguring the camera")
                try { cameraProvider?.unbindAll() } catch (_: Exception) {}
            } finally {
                isSwitchingLens = false
                val pendingZoom = pendingZoomRef[0]
                pendingZoomRef[0] = 0f
                if (pendingZoom > 0f && usesPhysicalSensorsPhoto() && camera2Active) {
                    // In Photo mode, a zoom animation may finish while Camera2 is opening the requested sensor.
                    // Re-submit its final value only after this bind has released the switch lock.
                    scope.launch {
                        delay(24)
                        pushZoom(pendingZoom, true)
                    }
                }
            }
        }
    }

    bindRef[0] = { l, f, z, id -> bindCameraForLens(l, f, z, id) }

    /**
     * Rebinds the current mode (any engine) unless a recording or a Live
     * transmission (Wi-Fi or USB) is running/starting: rebinding would
     * tear down the live session and its companion connection.
     */
    fun rebindIfNotRecording() {
        if (recordingActive()) return
        if (liveStatus.isRunning || liveStatus.isStarting) return
        if (captureAcquisitionActive()) {
            pendingRebindAfterAcquisition = true
            return
        }
        scope.launch {
            bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0], selectedLensId)
        }
    }

    // Deferred rebind: run it once the last still acquisition finishes,
    // unless a recording or Live session has taken over meanwhile.
    LaunchedEffect(
        pendingRebindAfterAcquisition,
        captureOperationCount,
        isProcessingNight,
        isProcessingCamera2Photo,
        isProcessingPortrait,
        photosphereSession.capturing,
        photosphereSession.stitching
    ) {
        if (!pendingRebindAfterAcquisition || captureAcquisitionActive()) {
            return@LaunchedEffect
        }
        pendingRebindAfterAcquisition = false
        if (recordingActive() || liveStatus.isRunning || liveStatus.isStarting) {
            return@LaunchedEffect
        }
        bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0], selectedLensId)
    }

    LaunchedEffect(Unit) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cameraProvider = future.get()
            } catch (error: Exception) {
                cameraError = error.localizedMessage ?: tr("Error while starting the camera")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    LaunchedEffect(camera2Engine, captureMode, liveSettings.fps) {
        camera2Engine.onFatalError = { msg ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                scope.launch {
                    val fallbackFrom60Fps = captureMode == CaptureMode.LIVE && liveSettings.fps >= 60
                    if (fallbackFrom60Fps) {
                        liveSettings = liveSettings.copy(fps = 30)
                        liveController.updateSettings(liveSettings)
                    }
                    // Finalize any active recording (timelapse/slow motion
                    // encoders, service and wake lock included) before the
                    // camera is closed and restarted.
                    if (recordingActive()) {
                        try { stopRecordingRef[0]?.invoke()?.join() } catch (_: Exception) {}
                    }
                    try { camera2Engine.closeAll() } catch (_: Exception) {}
                    if (usesHiddenLogical()) {
                        hiddenLogicalFailed = true
                        selectedLensId = null
                    }
                    camera2Recording = false
                    isRecording = false
                    Toast.makeText(context, tr("Camera2: {0}. Restarting the camera.", msg), Toast.LENGTH_LONG).show()
                    bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0], force = true)
                }
            }
        }
    }

    // MediaRecorder file-size limit / recorder error: stop through the
    // normal path so the file is finalized and published, and tell the user
    // why, instead of leaving the UI in REC over a silently stopped file.
    // Only the stop reason is announced here: whether the video was
    // actually saved is reported by stopRecording() after the file is
    // finalized and verified, never before.
    LaunchedEffect(Unit) {
        val onLimit: (String) -> Unit = { reasonKey ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                if (recordingActive()) {
                    Toast.makeText(
                        context,
                        tr("Recording stopped: {0}", tr(reasonKey)),
                        Toast.LENGTH_LONG
                    ).show()
                    stopRecordingRef[0]?.invoke()
                }
            }
        }
        camera2Engine.onRecordingStoppedByLimit = onLimit
        dualEngine.onRecordingStoppedByLimit = onLimit
        val onWarning: (String) -> Unit = { messageKey ->
            if (messageKey.startsWith("Recording could not be finalized")) {
                recordingKeptWarning = true
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(context, tr(messageKey), Toast.LENGTH_LONG).show()
            }
        }
        camera2Engine.onRecordingWarning = onWarning
        dualEngine.onRecordingWarning = onWarning
    }

    LaunchedEffect(cameraProvider, previewView) {
        val provider = cameraProvider ?: return@LaunchedEffect
        cameraPlan = MultiCameraHelper.analyze(context, provider.availableCameraInfos, profile)
        selectedLensId = cameraPlan.lensIds[selectedLens]
        bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0])
    }

    fun startRecording() {
        if (!captureMode.isVideoLike) return
        // External microphone connected: let the user pick the input before
        // anything starts, in every mode that records audio (Video incl.
        // LOG/Flat and Cinematic, Horizon Lock, Dual). Cancelling the
        // chooser cancels the recording. Timelapse/slow motion have no
        // audio track and never ask.
        if (micChoiceBypass) {
            micChoiceBypass = false
        } else {
            val micOptions = MicDevices.options(context)
            val micPermission = ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (MicChoicePolicy.shouldAsk(
                    modeHasAudio = MicChoicePolicy.modeHasAudio(captureMode),
                    audioEnabled = settings.audioEnabled,
                    hasPermission = micPermission,
                    options = micOptions
                )
            ) {
                micChooserOptions = micOptions
                micChooserSelectedId =
                    micOptions.firstOrNull { it.external }?.id ?: micOptions.first().id
                return
            }
            // No external microphone (or no audio): no prompt, and any
            // choice from a previous recording is discarded so the system
            // default microphone is used.
            settings.micDeviceId = -1
        }
        rippleTick++
        if (captureMode == CaptureMode.VIDEO &&
            videoColorProfileNow() != VideoColorProfile.OFF && !camera2Active
        ) {
            // LOG/Flat bind failed: no CameraX fallback, and videoCapture
            // from a previous bind would be stale/unbound.
            Toast.makeText(
                context,
                tr(
                    if (videoColorProfileNow() == VideoColorProfile.LOG10) {
                        "LOG 10-bit could not start on this phone"
                    } else {
                        "Flat could not start on this phone"
                    }
                ),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (captureMode == CaptureMode.TIMELAPSE) {
            if (timelapseRecording) return
            if (!camera2Active) {
                Toast.makeText(
                    context,
                    tr("Timelapse could not start the Camera2 pipeline on this phone"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val resources = timelapseEngine.checkResources()
            if (resources.lowStorage) {
                Toast.makeText(context, tr("Not enough free storage for timelapse"), Toast.LENGTH_LONG).show()
                return
            }
            if (resources.lowBattery) {
                Toast.makeText(
                    context,
                    tr("Battery too low for timelapse ({0}%). Charge the phone or plug it in.", resources.batteryPercent ?: 0),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val cfg = camera2Engine.currentConfig
            if (cfg == null) {
                Toast.makeText(context, tr("Unable to start timelapse"), Toast.LENGTH_LONG).show()
                return
            }
            val outWidth = cfg.recordSize.height
            val outHeight = if (settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3) {
                (outWidth * 4 / 3) / 2 * 2
            } else {
                cfg.recordSize.width
            }
            val surface = timelapseEngine.start(
                width = outWidth,
                height = outHeight,
                codecSetting = settings.timelapseCodec,
                filePrefix = settings.filePrefix.videoPrefix,
                // Engine re-checks free space on its drain thread and asks
                // for a graceful stop before the disk fills; the HUD effect
                // below performs the same stop as a backstop.
                onSegmentNotice = { messageKey ->
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        Toast.makeText(context, tr(messageKey), Toast.LENGTH_LONG).show()
                    }
                },
                onLowStorage = {
                    timelapseStopRequested = true
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        Toast.makeText(
                            context,
                            tr("Not enough free storage for timelapse"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            )
            if (surface == null) {
                Toast.makeText(
                    context,
                    tr("Unable to start timelapse: {0}", timelapseEngine.error ?: ""),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val hyperlapse = settings.timelapseStyle == TimelapseStyle.HYPERLAPSE
            val gyroAlignable = hyperlapse && hyperlapseGyro.hasGyroscope &&
                HyperlapseMath.timestampsAlignable(camera2Engine.sensorTimestampSource())
            val selector = TimelapseFrameSelector(
                intervalNs = if (hyperlapse) settings.hyperlapseSpeed.intervalNs
                    else settings.timelapseInterval.intervalNs,
                maxDurationNs = settings.timelapseMaxDuration.seconds?.times(1_000_000_000L)
            )
            timelapseFrames = 0L
            timelapseElapsedSeconds = 0L
            timelapseStopRequested = false
            timelapseStartElapsedMs = android.os.SystemClock.elapsedRealtime()
            recordingStartTime = System.currentTimeMillis()
            timelapseRecording = true
            isRecording = true
            vibrate(30)
            try {
                TimelapseService.start(context)
            } catch (error: Exception) {
                AppLog.w("Timelapse", "Foreground service start failed", error)
            }
            hyperlapseGyroActive = gyroAlignable && hyperlapseGyro.start()
            if (hyperlapse && !hyperlapseGyroActive) {
                Toast.makeText(
                    context,
                    tr("Gyro stabilization unavailable: using phone OIS/EIS only"),
                    Toast.LENGTH_LONG
                ).show()
            }
            camera2Engine.beginTimelapse(
                adaptiveExposure = settings.timelapseAdaptiveExposure,
                hyperlapse = hyperlapse,
                gyroStabilization = hyperlapseGyroActive
            )
            camera2Engine.setTimelapseEncoder(surface) { sensorTimestampNs ->
                val pts = selector.offer(sensorTimestampNs)
                if (pts != null && hyperlapseGyroActive) {
                    camera2Engine.setHyperlapseCorrection(
                        hyperlapseGyro.stabilizer.correctionAt(sensorTimestampNs, frontCamera = isFrontCamera)
                    )
                }
                if (selector.frameCount != timelapseFrames) {
                    timelapseFrames = selector.frameCount
                }
                if (selector.reachedMaxDuration) timelapseStopRequested = true
                pts
            }
            return
        }
        if (captureMode == CaptureMode.SLOW_MOTION) {
            if (slowMotionRecording) return
            if (!camera2Active) {
                Toast.makeText(
                    context,
                    tr("Slow motion could not start the Camera2 pipeline on this phone"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val rate = settings.slowMotionRate
            val cameraId = selectedLensId
            val nativeCfg = cameraId?.let { camera2Engine.negotiateSlowMotion(it, rate) }
            camera2Engine.onSlowMotionLowLight = {
                scope.launch {
                    Toast.makeText(
                        context,
                        tr("Low light: exposure cannot exceed 1/{0} s at this rate", rate.fps),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            if (nativeCfg != null) {
                // Native: camera feeds the encoder surface directly, no GL.
                val surface = slowMotionEngine.start(
                    width = nativeCfg.recordSize.width,
                    height = nativeCfg.recordSize.height,
                    captureFps = rate.fps,
                    retimeTo30 = true,
                    nativeLabel = true,
                    orientationHintDegrees = camera2Engine.orientationHintDegrees(isFrontCamera)
                )
                if (surface == null) {
                    Toast.makeText(context, tr("Unable to start slow motion"), Toast.LENGTH_LONG).show()
                    return
                }
                slowMotionNative = true
                slowMotionCaptureFps = rate.fps
                slowMotionFactor = 1
                slowMotionRecording = true
                isRecording = true
                recordingStartTime = System.currentTimeMillis()
                vibrate(30)
                scope.launch {
                    if (!camera2Engine.startSlowMotionNative(surface, nativeCfg)) {
                        withContext(Dispatchers.IO) { slowMotionEngine.stop() }
                        slowMotionRecording = false
                        isRecording = false
                        Toast.makeText(
                            context, tr("Unable to start slow motion"), Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } else {
                // Interpolated fallback: capture 60/30, original saved first,
                // interpolation runs afterwards in a foreground service.
                val cfg = camera2Engine.currentConfig
                if (cfg == null) {
                    Toast.makeText(context, tr("Unable to start slow motion"), Toast.LENGTH_LONG).show()
                    return
                }
                // Plan from the fps the session actually negotiated, not the
                // requested ones: a 60 fps request can land on a 30 fps
                // session, and the factor must match the real capture.
                val actualFps = cfg.fpsRange.upper
                val plan = SlowMotionMath.planForActualFps(rate.fps, actualFps)
                if (plan == null) {
                    Toast.makeText(
                        context,
                        tr("Slow motion is not available on this phone"),
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }
                val surface = slowMotionEngine.start(
                    width = cfg.recordSize.height,
                    height = cfg.recordSize.width,
                    captureFps = plan.first,
                    retimeTo30 = false,
                    nativeLabel = false
                )
                if (surface == null) {
                    Toast.makeText(context, tr("Unable to start slow motion"), Toast.LENGTH_LONG).show()
                    return
                }
                slowMotionNative = false
                slowMotionCaptureFps = plan.first
                slowMotionFactor = plan.second
                slowMotionRecording = true
                isRecording = true
                recordingStartTime = System.currentTimeMillis()
                vibrate(30)
                camera2Engine.startSlowMotionFallback(surface, plan.first)
                Toast.makeText(
                    context,
                    tr("Interpolated slow motion: original saved first, processing after stop"),
                    Toast.LENGTH_LONG
                ).show()
            }
            // Clip limit: 10 s captured, then auto-stop. The job is kept
            // and cancelled on manual stop so it cannot truncate the next
            // recording.
            slowMotionAutoStopJob?.cancel()
            slowMotionAutoStopJob = scope.launch {
                delay(SlowMotionMath.MAX_CLIP_SECONDS * 1000L)
                if (slowMotionRecording) stopRecordingRef[0]?.invoke()
            }
            return
        }
        if (captureMode == CaptureMode.DUAL_RECORDING) {
            if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
                Toast.makeText(
                    context,
                    tr("Dual recording needs Android 11 or newer for concurrent cameras"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            if (dualRecording) return
            if (!dualActive) {
                Toast.makeText(
                    context,
                    tr("Dual recording could not start: this phone refused concurrent front and rear cameras"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (settings.audioEnabled && !mic) {
                Toast.makeText(context, tr("Microphone not authorized: video without audio"), Toast.LENGTH_LONG).show()
            }
            dualRecording = true
            recordingStartTime = System.currentTimeMillis()
            vibrate(30)
            camera2StartJob = scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    dualEngine.startRecording(settings.audioEnabled && mic, settings)
                }
                if (ok) {
                    isRecording = true
                } else {
                    dualRecording = false
                    isRecording = false
                    Toast.makeText(context, tr("Unable to start the video"), Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        if (!camera2Active && captureMode in setOf(
                CaptureMode.HORIZON_LOCK, CaptureMode.TIMELAPSE,
                CaptureMode.SLOW_MOTION, CaptureMode.CINEMATIC
            )
        ) {
            // No CameraX fallback: these modes only exist on Camera2/GL.
            // Recording through a stale CameraX capture would silently
            // produce a normal video without the selected mode.
            Toast.makeText(
                context,
                tr(
                    when (captureMode) {
                        CaptureMode.TIMELAPSE ->
                            "Timelapse could not start the Camera2 pipeline on this phone"
                        CaptureMode.SLOW_MOTION ->
                            "Slow motion could not start the Camera2 pipeline on this phone"
                        CaptureMode.CINEMATIC ->
                            "Cinematic could not start the Camera2 pipeline on this phone"
                        else ->
                            "Horizon Lock could not start the Camera2 pipeline on this phone"
                    }
                ),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (camera2Active) {
            if (camera2Recording) return
            val mic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (settings.audioEnabled && !mic) {
                Toast.makeText(context, tr("Microphone not authorized: video without audio"), Toast.LENGTH_LONG).show()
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
                    Toast.makeText(
                        context,
                        tr(
                            when (videoColorProfileNow()) {
                                VideoColorProfile.LOG10 -> "LOG 10-bit could not start on this phone"
                                VideoColorProfile.FLAT8 -> "Flat could not start on this phone"
                                VideoColorProfile.OFF ->
                                    if (selectedFps == TargetFps.FPS_60) "Unable to start 60 FPS video"
                                    else "Unable to start the video"
                            }
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            return
        }
        val capture = videoCapture ?: return
        if (activeRecording != null) return

        val hasMicrophone = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val fileName = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())
        val prefix = settings.filePrefix.videoPrefix
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_$fileName.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Camera")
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
                        val uri = event.outputResults.outputUri
                        if (uri != Uri.EMPTY) {
                            logRecordedFileFps(
                                uri,
                                if (selectedFps == TargetFps.FPS_60) 60 else 30
                            )
                        }
                        if (!event.hasError()) {
                            capturedMedia = CapturedMedia(uri, true, tr("Video saved to Gallery"))
                        } else {
                            // Some errors stop the recording early but leave
                            // a valid file (storage full, size limit, source
                            // inactive): show it in the gallery and say why
                            // it stopped instead of claiming it failed.
                            val size = try {
                                context.contentResolver.openFileDescriptor(uri, "r")
                                    ?.use { it.statSize } ?: 0L
                            } catch (_: Exception) { 0L }
                            if (VideoRecordingPolicy.isSavedDespiteError(
                                    event.error, uri != Uri.EMPTY, size
                                )
                            ) {
                                capturedMedia = CapturedMedia(uri, true, tr("Video saved to Gallery"))
                                Toast.makeText(
                                    context,
                                    tr(
                                        "Recording stopped: {0}. Video saved to Gallery",
                                        tr(VideoRecordingPolicy.stopReasonKey(event.error))
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                Toast.makeText(context, tr("Recording not completed ({0})", event.error), Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }
            }
        } catch (error: Exception) {
            isRecording = false
            activeRecording = null
            Toast.makeText(context, tr("Unable to start the video"), Toast.LENGTH_LONG).show()
        }
    }

    /** Lens that is actually taking the photo: physical ID on the Camera2 path, zoom position on the logical-camera path. */
    fun stillLensNow(): LensType {
        if (isFrontCamera) return LensType.WIDE
        if (camera2Active) {
            val id = camera2Engine.activeCameraId
            return cameraPlan.lensIds.entries.firstOrNull { it.value == id }?.key ?: selectedLens
        }
        val z = zoomDisplayState.floatValue
        val teleAt = effectiveLensFactor(cameraPlan, LensType.TELEPHOTO)
        return when {
            cameraPlan.lensIds.containsKey(LensType.ULTRAWIDE) && z < 0.95f -> LensType.ULTRAWIDE
            cameraPlan.lensIds.containsKey(LensType.TELEPHOTO) && teleAt > 1f && z >= teleAt * 0.97f -> LensType.TELEPHOTO
            else -> LensType.WIDE
        }
    }

    // Still-photo quality for the direct Camera2 path: settings + per-lens device profile tuning
    SideEffect {
        PhotoDenoise.level = if (settings.smartDenoise || settings.neuralDenoise) settings.photoEnhanceStrength.factor else 0f
        camera2Engine.stillNoiseMode = settings.noiseReduction.camera2Mode.takeIf { it >= 0 }
        camera2Engine.stillEdgeMode = settings.edgeMode.camera2Mode.takeIf { it >= 0 }
        camera2Engine.photoPreviewVideoStyle = settings.videoStylePreview
        camera2Engine.stillShadingHq = settings.shadingCorrection
        camera2Engine.stillDistortionHq = settings.distortionCorrection
        camera2Engine.lensStill = profile.lensTuning
            .flatMap { (lensType, tuning) -> cameraPlan.lenses.filter { it.type == lensType }.map { it.id to tuning } }
            .toMap()
    }

    /** Torch on/off on whichever engine is active; used as flash assist for multi-frame modes. */
    fun setFlashTorch(on: Boolean) {
        try {
            if (camera2Active) camera2Engine.setTorch(on)
            else currentCamera?.cameraControl?.enableTorch(on)
        } catch (_: Exception) {}
    }

    fun runExtraModeShutter(mode: CaptureMode, capture: ImageCapture) {
        if (isProcessingNight) return
        val mirror = isFrontCamera && settings.mirrorFrontPhoto
        val quality = settings.jpegQuality
        val prefix = settings.filePrefix.photoPrefix
        val enhance = if (settings.photoEnhance) settings.photoEnhanceStrength.factor else 0f
        val camera = currentCamera
        val trails = settings.longExposureStyle == LongExposureStyle.TRAILS
        val evRange = (minOf(2f, minOf(caps.evMax, -caps.evMin)) * tuningNow().hdrStrength).coerceAtLeast(0f)
        isProcessingNight = nightGate.begin()
        val operation = captureOperations.begin(CaptureOperationRegistry.Kind.EXTRA_MODE)
        nightProcessing = false
        nightShot = 0
        nightTotal = when (mode) {
            CaptureMode.BURST -> settings.burstLength.count
            CaptureMode.HDR -> 3
            CaptureMode.LONG_EXPOSURE -> settings.longExposureLength.frames
            else -> 1
        }
        scope.launch {
            var evBackup: Int? = null
            // Multi-frame modes cannot fire a per-frame flash without ruining the stack:
            // light the whole burst with the torch instead of silently ignoring the toggle.
            val torchAssist = isFlashOn && !isFrontCamera && FlashPolicy.torchAssist(mode) &&
                activeHasFlash != false
            if (torchAssist) { setFlashTorch(true); delay(300L) }
            try {
                var savedUri: Uri? = null
                var savedLabel = ""
                when (mode) {
                    CaptureMode.SQUARE, CaptureMode.DOCUMENT -> {
                        val frame = NightProcessor.grabFrame(context, capture)
                        if (frame != null) {
                            nightShot = 1
                            nightProcessing = true
                            savedUri = withContext(Dispatchers.Default) {
                                if (mode == CaptureMode.SQUARE) ExtraModes.squareAndSave(context, frame, mirror, quality, prefix, enhance)
                                else ExtraModes.documentAndSave(context, frame, mirror, quality, prefix, settings.documentColor)
                            }
                            savedLabel = if (mode == CaptureMode.SQUARE) tr("Square photo saved to Gallery") else tr("Document saved to Gallery")
                        }
                    }
                    CaptureMode.BURST -> {
                        val base = ExtraModes.newStamp()
                        val saves = ArrayList<Deferred<Uri?>>()
                        var taken = 0
                        while (taken < nightTotal) {
                            val frame = NightProcessor.grabFrame(context, capture) ?: break
                            taken++
                            nightShot = taken
                            val index = taken
                            vibrate(8)
                            saves.add(async(Dispatchers.IO) {
                                ExtraModes.saveBurstFrame(context, frame, "${prefix}_BURST_${base}_${String.format(Locale.US, "%02d", index)}.jpg", mirror)
                            })
                        }
                        nightProcessing = true
                        val uris = saves.awaitAll().filterNotNull()
                        savedUri = uris.lastOrNull()
                        savedLabel = tr("Burst saved: {0} photos", uris.size)
                    }
                    CaptureMode.HDR -> {
                        evBackup = ExtraModes.currentEvIndex(camera)
                        val frames = ArrayList<NightProcessor.Frame>()
                        for (stops in listOf(-evRange, 0f, evRange)) {
                            if (ExtraModes.setEvStops(context, camera, stops)) delay(480L)
                            val frame = NightProcessor.grabFrame(context, capture) ?: continue
                            frames.add(frame)
                            nightShot = frames.size
                        }
                        ExtraModes.restoreEvIndex(context, camera, evBackup)
                        evBackup = null
                        if (frames.isNotEmpty()) {
                            nightProcessing = true
                            savedUri = withContext(Dispatchers.Default) {
                                ExtraModes.hdrAndSave(context, frames, mirror, quality, prefix, enhance)
                            }
                            savedLabel = tr("HDR photo saved to Gallery")
                        }
                    }
                    CaptureMode.LONG_EXPOSURE -> supervisorScope {
                        // Supervisor + catch inside each add: an OOM in
                        // acc.add must surface as "Capture error" from the
                        // outer catch, not cancel the whole shutter scope
                        // or leave a half-accumulated stack to finish.
                        val acc = ExtraModes.LongExposure(trails)
                        val addFailed = java.util.concurrent.atomic.AtomicBoolean(false)
                        var pending: Deferred<Boolean>? = null
                        var grabbed = 0
                        var attempts = 0
                        while (grabbed < nightTotal && attempts < nightTotal + 3 && !addFailed.get()) {
                            attempts++
                            val frame = NightProcessor.grabFrame(context, capture) ?: continue
                            grabbed++
                            nightShot = grabbed
                            val previous = pending
                            pending = async(Dispatchers.Default) {
                                try {
                                    previous?.await()
                                    if (addFailed.get()) false else acc.add(frame)
                                } catch (t: Throwable) {
                                    if (t is kotlinx.coroutines.CancellationException) throw t
                                    AppLog.e("LongExposure", "Frame accumulation failed", t)
                                    addFailed.set(true)
                                    false
                                }
                            }
                        }
                        pending?.await()
                        if (addFailed.get()) {
                            throw IllegalStateException("Long exposure accumulation failed")
                        }
                        if (acc.count > 0) {
                            nightProcessing = true
                            savedUri = withContext(Dispatchers.Default) {
                                acc.finish(context, mirror, quality, prefix, enhance)
                            }
                            savedLabel = tr("Long exposure saved to Gallery")
                        }
                    }
                    else -> {}
                }
                if (savedUri != null) {
                    capturedMedia = CapturedMedia(savedUri, false, savedLabel)
                } else {
                    Toast.makeText(context, tr("Capture error"), Toast.LENGTH_SHORT).show()
                }
            } catch (t: Throwable) {
                Toast.makeText(context, tr("Capture error"), Toast.LENGTH_SHORT).show()
            } finally {
                if (torchAssist) setFlashTorch(false)
                if (evBackup != null) {
                    try { ExtraModes.restoreEvIndex(context, camera, evBackup) } catch (_: Throwable) {}
                }
                isProcessingNight = nightGate.end()
                if (!isProcessingNight) {
                    nightProcessing = false
                    nightShot = 0
                }
                operation.close()
            }
        }
    }


    /**
     * Direct Camera2 still capture, extracted from
     * executePhotoOrPortraitShutterNow to keep both methods well under
     * the JVM 64 KB method limit. Returns true when handled here.
     */
    fun executeCamera2PhotoShutter(): Boolean {
        // Independent camera IDs are opened directly through Camera2 in Photo mode.
        // The JPEG must come from that same CameraDevice; asking CameraX ImageCapture here
        // would either fail to select the auxiliary ID or silently capture from the wide camera.
        if (captureMode == CaptureMode.PHOTO && camera2Active) {
            if (isProcessingCamera2Photo) return true
            camera2CaptureGeneration += 1
            val captureGeneration = camera2CaptureGeneration
            shutterTick++
            rippleTick++
            if (settings.shutterSound) {
                try { shutterSoundPlayer.play(MediaActionSound.SHUTTER_CLICK) } catch (_: Exception) {}
            }
            vibrate(30)
            isProcessingCamera2Photo = true
            val prefix = settings.filePrefix.photoPrefix
            val fileName = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())
            val quality = settings.jpegQuality
            val enhance = settings.photoEnhance
            val strength = settings.photoEnhanceStrength.factor
            val boostBase = if (enhance) 0f else settings.colorBoost.amount
            val activeId = camera2Engine.activeCameraId
            val lensNow = if (adaptiveActive) {
                effectiveLenses().firstOrNull {
                    it.id == camera2Engine.adaptiveDisplayedLensId
                }?.type ?: selectedLens
            } else if (activeId != null && activeId == cameraPlan.hiddenLogicalId) {
                desiredCameraLens(zoomTargetRef[0])?.type ?: selectedLens
            } else cameraPlan.lensIds.entries.firstOrNull { it.value == activeId }?.key ?: selectedLens
            val lensTuning = profile.lensTuning[lensNow]
            val lensExtra = (if (lensNow != LensType.WIDE) 0.30f else 0f) + (lensTuning?.colorBoostExtra ?: 0f)
            val multi = maxOf(if (lensTuning != null && lensTuning.multiFrame > 1 && settings.multiFrameStills && !isFlashOn) lensTuning.multiFrame else 1, if (!isFlashOn) tuningNow().mergedFrames else 1)
            val sharpenAmount = lensTuning?.sharpen ?: 0f
            val shotOrientation = camera2Engine.jpegOrientation(deviceRotation)
            val motionRecorder = if (camera2MotionActive) motionRecorderRef[0] else null
            val motionShutterElapsedUs = SystemClock.elapsedRealtimeNanos() / 1_000L
            AppLog.i(
                "MotionPhoto",
                "Camera2 shutter motionRequested=${settings.motionPhoto} " +
                    "motionActive=$camera2MotionActive recorder=${motionRecorder != null} " +
                    "bufferSamples=${motionRecorder?.buffer?.size()}"
            )
            val operation = captureOperations.begin(CaptureOperationRegistry.Kind.CAMERA2_STILL)
            if (multi > 1) {
                isProcessingNight = nightGate.begin()
                nightProcessing = false
                nightShot = 0
                nightTotal = multi
            }
            scope.launch {
                try {
                    val swCrop = if (adaptiveActive) {
                        val factor = effectiveLenses().firstOrNull {
                            it.id == camera2Engine.adaptiveDisplayedLensId
                        }?.zoomFactor ?: 1f
                        (zoomTargetRef[0] / factor).coerceAtLeast(1f)
                    } else camera2Engine.softwareZoom
                    val frames = ArrayList<NightProcessor.Frame>()
                    var capturedSensorIso = camera2Engine.recentSensorIso
                    var capturedExposureSeconds = camera2Engine.recentExposureSeconds
                    repeat(multi) {
                        val shot = camera2Engine.capturePhoto(
                            jpegQuality = quality,
                            flash = isFlashOn,
                            jpegOrientation = shotOrientation
                        )
                        if (shot != null) {
                            capturedSensorIso = camera2Engine.recentSensorIso
                            capturedExposureSeconds = camera2Engine.recentExposureSeconds
                            frames.add(NightProcessor.Frame(shot, 0))
                            if (multi > 1) nightShot = frames.size
                        }
                    }
                    // The camera is free as soon as the JPEG(s) are in memory. Post-processing
                    // continues on the background dispatcher and must not block another exposure.
                    if (camera2CaptureGeneration == captureGeneration) isProcessingCamera2Photo = false
                    // Motion Photo tail (+1.5 s), then extract the MP4.
                    // The clip travels with the photo through stacking,
                    // the processing queue and the enhancer, and is
                    // composed last: any re-encode before composition
                    // would strip the XMP container and orphan the video.
                    var motionMp4Bytes: ByteArray? = null
                    var motionPresentationUs = -1L
                    if (motionRecorder != null && frames.isNotEmpty()) {
                        val waitMs = (motionShutterElapsedUs + 1_500_000L -
                            SystemClock.elapsedRealtimeNanos() / 1_000L) / 1_000L
                        if (waitMs > 0) delay(waitMs)
                        val extracted = withContext(Dispatchers.IO) {
                            val mp4File = java.io.File(
                                context.cacheDir, "motion_camera2_$fileName.mp4"
                            )
                            try {
                                // GL already rendered the clip upright.
                                val presentationUs = motionRecorder.writeMp4(
                                    mp4File, motionShutterElapsedUs, 0
                                )
                                if (presentationUs != null && mp4File.length() > 0) {
                                    presentationUs to mp4File.readBytes()
                                } else {
                                    null
                                }
                            } catch (error: Exception) {
                                AppLog.w("MotionPhoto", "Camera2 MP4 extraction failed", error)
                                null
                            } finally {
                                try { mp4File.delete() } catch (_: Exception) {}
                            }
                        }
                        if (extracted != null) {
                            motionPresentationUs = extracted.first
                            motionMp4Bytes = extracted.second
                        }
                        AppLog.i(
                            "MotionPhoto",
                            "Camera2 extraction mp4Bytes=${motionMp4Bytes?.size} " +
                                "presentationUs=$motionPresentationUs"
                        )
                    }
                    val jpeg: ByteArray? = frames.firstOrNull()?.jpeg
                    var stackedUri: Uri? = null
                    if (frames.size >= 2) {
                        nightProcessing = true
                        stackedUri = withContext(Dispatchers.Default) {
                            NightProcessor.stackDetailAndSave(
                                context, frames, quality, "${prefix}_$fileName", sharpenAmount, boostBase, lensExtra
                            )
                        }
                    }
                    var queuedForBackground = false
                    val needsPostProcessing = enhance || boostBase > 0f || swCrop > 1.01f || PhotoDenoise.level > 0f
                    val savedUri = if (stackedUri != null) stackedUri else if (jpeg == null) null else if (needsPostProcessing) {
                        val request = PhotoProcessingRequest(
                            jpegBytes = jpeg,
                            fallbackRotationDeg = 0,
                            mirrorHorizontal = false,
                            strength = if (enhance) strength else 0f,
                            jpegQuality = quality,
                            displayNamePrefix = "${prefix}_$fileName",
                            colorBoost = if (enhance) 0f else boostBase,
                            colorBoostExtra = lensExtra,
                            neuralDenoise = settings.neuralDenoise,
                            fallbackSensorIso = capturedSensorIso,
                            fallbackExposureSeconds = capturedExposureSeconds,
                            cropZoom = swCrop,
                            resultLabel = tr("Photo saved to Gallery"),
                            motionMp4Bytes = motionMp4Bytes,
                            motionPresentationUs = motionPresentationUs
                        )
                        queuedForBackground = PhotoProcessingQueue.enqueue(context, request) != null
                        if (queuedForBackground) null else withContext(Dispatchers.Default) {
                            PhotoEnhancer.processAndSave(
                                context = context,
                                jpegBytes = jpeg,
                                fallbackRotationDeg = 0,
                                mirrorHorizontal = false,
                                strength = request.strength,
                                jpegQuality = quality,
                                displayNamePrefix = "${prefix}_$fileName",
                                colorBoost = request.colorBoost,
                                colorBoostExtra = lensExtra,
                                neuralDenoise = settings.neuralDenoise,
                                fallbackSensorIso = capturedSensorIso,
                                fallbackExposureSeconds = capturedExposureSeconds,
                                cropZoom = swCrop
                            )
                        }
                    } else {
                        withContext(Dispatchers.IO) {
                            val values = ContentValues().apply {
                                put(MediaStore.MediaColumns.DISPLAY_NAME, "${prefix}_$fileName.jpg")
                                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                                    put(MediaStore.Images.Media.IS_PENDING, 1)
                                }
                            }
                            val resolver = context.contentResolver
                            val uri = try { resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) } catch (_: Exception) { null }
                            if (uri == null) null else try {
                                val wrote = resolver.openOutputStream(uri)?.use { out -> out.write(jpeg); true } ?: false
                                if (!wrote) throw IllegalStateException("Photo output stream unavailable")
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    val published = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                                    resolver.update(uri, published, null, null)
                                }
                                uri
                            } catch (_: Exception) {
                                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                                null
                            }
                        }
                    }
                    if (queuedForBackground) {
                        AppLog.i(
                            "MotionPhoto",
                            "Camera2 photo queued for processing motionMp4Bytes=${motionMp4Bytes?.size}"
                        )
                        return@launch
                    }
                    val finalUri = if (savedUri != null && motionMp4Bytes != null &&
                        motionPresentationUs >= 0L
                    ) {
                        withContext(Dispatchers.IO) {
                            MotionPhotoComposer.composeSavedPhoto(
                                context, savedUri, "${prefix}_$fileName",
                                motionMp4Bytes, motionPresentationUs
                            )
                        } ?: savedUri
                    } else {
                        savedUri
                    }
                    if (finalUri != null) {
                        capturedMedia = CapturedMedia(finalUri, false, tr("Photo saved to Gallery"))
                    } else {
                        Toast.makeText(context, tr("Photo error: {0}", tr("try again")), Toast.LENGTH_LONG).show()
                    }
                } catch (error: Exception) {
                    Toast.makeText(context, tr("Photo error: {0}", error.localizedMessage ?: tr("try again")), Toast.LENGTH_LONG).show()
                } finally {
                    if (camera2CaptureGeneration == captureGeneration) {
                        isProcessingCamera2Photo = false
                    }
                    if (multi > 1) { // release this shot's gate reference even if superseded
                        isProcessingNight = nightGate.end()
                        if (!isProcessingNight) {
                            nightProcessing = false
                            nightShot = 0
                        }
                    }
                    operation.close()
                }
            }
            return true
        }
        return false
    }

    fun executePhotoOrPortraitShutterNow() {
        if (executeCamera2PhotoShutter()) return

        val capture = imageCapture ?: return
        if (captureMode == CaptureMode.NIGHT && nightSource != NightSource.EXTENSION && isProcessingNight) return
        if (captureMode.isExtraMode && isProcessingNight) return
        if (captureMode == CaptureMode.PORTRAIT && portraitNative == false && !BokehModels.hasHighQualityModels(context)) {
            Toast.makeText(context, tr("Portrait AI models are still downloading"), Toast.LENGTH_SHORT).show()
            return
        }
        shutterTick++
        rippleTick++
        if (settings.shutterSound) {
            try { shutterSoundPlayer.play(MediaActionSound.SHUTTER_CLICK) } catch (_: Exception) {}
        }
        vibrate(30)
        capture.flashMode = if (isFlashOn && !isFrontCamera && FlashPolicy.singleFrameFlash(captureMode)) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF

        if (captureMode.isExtraMode) {
            // Square/Document are single-frame: keep the flash. Burst/HDR/long exposure
            // get torch assist inside runExtraModeShutter instead of a per-frame flash.
            if (FlashPolicy.torchAssist(captureMode)) capture.flashMode = ImageCapture.FLASH_MODE_OFF
            runExtraModeShutter(captureMode, capture)
            return
        }

        if (captureMode == CaptureMode.NIGHT && nightSource != NightSource.EXTENSION) {
            // Software/scene Night: AE probe + gyroscope stillness decide a
            // longer per-frame exposure (manual sensor on software Night,
            // EV compensation on scene Night), then the burst is aligned,
            // tile-merged and stacked by NightProcessor.
            isProcessingNight = nightGate.begin()
            val operation = captureOperations.begin(CaptureOperationRegistry.Kind.NIGHT)
            nightProcessing = false
            nightShot = 0
            val tuningFrames = tuningNow().nightFrames
            val requestedFrames = tuningFrames.takeIf { it > 0 }
                ?: NightProcessor.framesFor(nightSource == NightSource.SCENE_MODE)
            nightTotal = requestedFrames
            val sceneMode = nightSource == NightSource.SCENE_MODE
            val mirror = isFrontCamera && settings.mirrorFrontPhoto
            val quality = settings.jpegQuality
            val namePrefix = settings.filePrefix.photoPrefix
            val enhance = if (settings.photoEnhance) settings.photoEnhanceStrength.factor else 0f
            scope.launch {
                val torchAssist = isFlashOn && !isFrontCamera && activeHasFlash != false
                var plan: NightMath.ExposurePlan? = null
                try {
                    if (torchAssist) { setFlashTorch(true); delay(300L) }
                    val gyroStarted = hyperlapseGyro.start()
                    if (gyroStarted) delay(250L)
                    val probe = NightProcessor.grabFrame(context, capture)
                    val gyroRate = if (gyroStarted) {
                        val rms = hyperlapseGyro.gyroRateRms()
                        val p95 = hyperlapseGyro.gyroRateP95()
                        listOf(rms, p95 * 0.75f)
                            .filter { it.isFinite() && it > 0f }
                            .maxOrNull() ?: 0.025f
                    } else {
                        0.025f
                    }
                    if (gyroStarted) hyperlapseGyro.stop()
                    val frames = ArrayList<NightProcessor.Frame>()
                    if (probe != null) {
                        val probeExposure = NightProcessor.exposureOf(probe)
                        val medianLuma = withContext(Dispatchers.Default) {
                            NightProcessor.medianLumaOf(probe)
                        }
                        val currentPlan = NightMath.exposurePlan(
                            sceneMode = sceneMode,
                            manualSupported = proRanges.manualSensor,
                            aeExposureNs = probeExposure.exposureNs,
                            aeIso = probeExposure.iso,
                            medianLuma = medianLuma,
                            gyroRateRadPerSec = gyroRate,
                            requestedFrames = requestedFrames,
                            explicitFrames = tuningFrames > 0,
                            isoMin = proRanges.isoMin,
                            isoMax = proRanges.isoMax,
                            exposureMinNs = proRanges.exposureMinNs,
                            exposureMaxNs = proRanges.exposureMaxNs,
                            evMax = caps.evMax
                        )
                        nightTotal = currentPlan.frames
                        AppLog.i(
                            "Night",
                            "plan=${currentPlan.reason} scene=$sceneMode manual=${currentPlan.manual} " +
                                "aeNs=${probeExposure.exposureNs} aeIso=${probeExposure.iso} " +
                                "median=$medianLuma gyro=$gyroRate " +
                                "exposureNs=${currentPlan.exposureNs} iso=${currentPlan.iso} " +
                                "evBoost=${currentPlan.evBoost} frames=${currentPlan.frames}"
                        )
                        plan = currentPlan
                        if (currentPlan.changesCapture) {
                            nightExposurePlan = currentPlan
                            applyProParametersToActiveCamera()
                            // Let the repeating request pick up AE-off/EV
                            // before the first long frame.
                            delay(350L)
                        } else {
                            frames.add(probe)
                            nightShot = frames.size
                        }
                    }
                    while (frames.size < nightTotal) {
                        val frame = NightProcessor.grabFrame(context, capture) ?: break
                        frames.add(frame)
                        nightShot = frames.size
                    }
                    if (frames.isEmpty() && plan?.changesCapture == true) {
                        // HAL refused the manual/EV capture: fall back to the
                        // plain AE burst instead of losing the shot.
                        AppLog.w("Night", "planned capture produced no frames; AE fallback")
                        nightExposurePlan = null
                        applyProParametersToActiveCamera()
                        delay(250L)
                        nightTotal = requestedFrames
                        while (frames.size < nightTotal) {
                            val frame = NightProcessor.grabFrame(context, capture) ?: break
                            frames.add(frame)
                            nightShot = frames.size
                        }
                        plan = null
                    }
                    // Restore AE/scene preview before the (long) stack.
                    if (nightExposurePlan != null) {
                        nightExposurePlan = null
                        applyProParametersToActiveCamera()
                    }
                    if (frames.isEmpty()) {
                        Toast.makeText(context, tr("Night capture error"), Toast.LENGTH_SHORT).show()
                    } else {
                        nightProcessing = true
                        val savedUri = withContext(Dispatchers.Default) {
                            NightProcessor.stackAndSave(
                                context, frames, mirror, quality, namePrefix, enhance,
                                capturePlan = plan
                            )
                        }
                        if (savedUri != null) {
                            capturedMedia = CapturedMedia(savedUri, false, tr("Night photo saved to Gallery"))
                        } else {
                            Toast.makeText(context, tr("Night processing error"), Toast.LENGTH_SHORT).show()
                        }
                    }
                } finally {
                    hyperlapseGyro.stop()
                    if (nightExposurePlan != null) {
                        nightExposurePlan = null
                        applyProParametersToActiveCamera()
                    }
                    if (torchAssist) setFlashTorch(false)
                    isProcessingNight = nightGate.end()
                    if (!isProcessingNight) {
                        nightProcessing = false
                        nightShot = 0
                    }
                    operation.close()
                }
            }
            return
        }

        if (captureMode == CaptureMode.PORTRAIT && portraitNative != true) {
            if (isProcessingPortrait) return
            isProcessingPortrait = true
            val operation = captureOperations.begin(CaptureOperationRegistry.Kind.PORTRAIT)
            capture.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        scope.launch {
                            try {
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
                                    filePrefix = settings.filePrefix.photoPrefix,
                                    enhanceStrength = if (settings.photoEnhance) settings.photoEnhanceStrength.factor else 0f
                                )
                            }
                            if (savedUri != null) {
                                capturedMedia = CapturedMedia(savedUri, false, tr("Bokeh portrait saved to Gallery"))
                            } else {
                                Toast.makeText(context, tr("Portrait processing error"), Toast.LENGTH_SHORT).show()
                            }
                            } finally {
                                isProcessingPortrait = false
                                operation.close()
                            }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        isProcessingPortrait = false
                        operation.close()
                        Toast.makeText(context, tr("Portrait capture error"), Toast.LENGTH_SHORT).show()
                    }
                }
            )
            return
        }

        val prefix = when (captureMode) {
            CaptureMode.MACRO -> "${settings.filePrefix.photoPrefix}_MACRO"
            CaptureMode.NIGHT -> "${settings.filePrefix.photoPrefix}_NIGHT"
            else -> settings.filePrefix.photoPrefix
        }
        val fileName = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())

        // Multi-frame detail for lenses flagged in the device profile (logical-camera / CameraX path)
        val cxLens = stillLensNow()
        val cxTuning = profile.lensTuning[cxLens]
        if (captureMode == CaptureMode.PHOTO && !camera2Active && !isFrontCamera && cxTuning != null &&
            cxTuning.multiFrame > 1 && settings.multiFrameStills && !isFlashOn && !isProcessingNight &&
            !lastBindUsedMotionPhoto && !lastBindUsedRawJpeg
        ) {
            val wanted = cxTuning.multiFrame
            val quality = settings.jpegQuality
            val boost = if (settings.photoEnhance) 0f else settings.colorBoost.amount
            val extra = 0.30f + cxTuning.colorBoostExtra
            val sharpenAmount = cxTuning.sharpen
            val name = "${prefix}_$fileName"
            isProcessingNight = nightGate.begin()
            val operation = captureOperations.begin(CaptureOperationRegistry.Kind.CAMERAX_MULTI)
            nightProcessing = false
            nightShot = 0
            nightTotal = wanted
            scope.launch {
                try {
                    val shots = ArrayList<NightProcessor.Frame>()
                    var attempts = 0
                    while (shots.size < wanted && attempts < wanted + 2) {
                        attempts++
                        val f = NightProcessor.grabFrame(context, capture) ?: continue
                        shots.add(f)
                        nightShot = shots.size
                    }
                    var uri: Uri? = null
                    if (shots.size >= 2) {
                        nightProcessing = true
                        uri = withContext(Dispatchers.Default) {
                            NightProcessor.stackDetailAndSave(context, shots, quality, name, sharpenAmount, boost, extra)
                        }
                    }
                    if (uri == null && shots.isNotEmpty()) {
                        uri = withContext(Dispatchers.IO) { PhotoEnhancer.saveRaw(context, shots[0].jpeg, "$name.jpg") }
                    }
                    if (uri != null) {
                        capturedMedia = CapturedMedia(uri, false, tr("Photo saved to Gallery"))
                    } else {
                        Toast.makeText(context, tr("Capture error"), Toast.LENGTH_SHORT).show()
                    }
                } catch (t: Throwable) {
                    Toast.makeText(context, tr("Capture error"), Toast.LENGTH_SHORT).show()
                } finally {
                    isProcessingNight = nightGate.end()
                    if (!isProcessingNight) {
                        nightProcessing = false
                        nightShot = 0
                    }
                    operation.close()
                }
            }
            return
        }

        // Color boost needs the JPEG in memory. Ultra HDR files carry a gain map that re-encoding would break,
        // so Ultra HDR is not used while the color boost is on.
        val boostOn = settings.colorBoost != ColorBoost.OFF && !settings.photoEnhance && !lastBindUsedUltraHdr &&
            (captureMode == CaptureMode.PHOTO || captureMode == CaptureMode.MACRO)
        val denoiseOn = PhotoDenoise.level > 0f &&
            (captureMode == CaptureMode.PHOTO || captureMode == CaptureMode.MACRO)
        if ((settings.photoEnhance || boostOn || denoiseOn) && !lastBindUsedMotionPhoto && !lastBindUsedRawJpeg) {
            // Post-processing path: take the JPEG in memory, release the camera buffer immediately,
            // enhance on a background thread and save. Several quick shots queue up safely.
            val mirror = isFrontCamera && settings.mirrorFrontPhoto
            val strength = if (settings.photoEnhance) settings.photoEnhanceStrength.factor else 0f
            val boostAmount = if (boostOn) settings.colorBoost.amount else 0f
            val boostLensExtra = (if (cxLens != LensType.WIDE) 0.30f else 0f) + (cxTuning?.colorBoostExtra ?: 0f)
            val quality = settings.jpegQuality
            val savedLabel = when (captureMode) {
                CaptureMode.MACRO -> tr("Macro photo saved to Gallery")
                CaptureMode.NIGHT -> tr("Night photo saved to Gallery")
                else -> tr("Photo saved to Gallery")
            }
            val operation = captureOperations.begin(CaptureOperationRegistry.Kind.CAMERAX_STILL)
            capture.takePicture(
                ContextCompat.getMainExecutor(context),
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val bytes: ByteArray
                        val rotation: Int
                        try {
                            val buffer = image.planes[0].buffer
                            bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            rotation = image.imageInfo.rotationDegrees
                        } finally {
                            image.close()
                        }
                        scope.launch {
                          try {
                            val request = PhotoProcessingRequest(
                                jpegBytes = bytes,
                                fallbackRotationDeg = rotation,
                                mirrorHorizontal = mirror,
                                strength = strength,
                                jpegQuality = quality,
                                displayNamePrefix = "${prefix}_$fileName",
                                colorBoost = boostAmount,
                                colorBoostExtra = boostLensExtra,
                                neuralDenoise = settings.neuralDenoise,
                                resultLabel = savedLabel
                            )
                            val queued = PhotoProcessingQueue.enqueue(context, request) != null
                            val savedUri = if (queued) null else withContext(Dispatchers.Default) {
                                PhotoEnhancer.processAndSave(
                                    context = context,
                                    jpegBytes = bytes,
                                    fallbackRotationDeg = rotation,
                                    mirrorHorizontal = mirror,
                                    strength = strength,
                                    jpegQuality = quality,
                                    displayNamePrefix = "${prefix}_$fileName",
                                    colorBoost = boostAmount,
                                    colorBoostExtra = boostLensExtra,
                                    neuralDenoise = settings.neuralDenoise
                                )
                            }
                            if (queued) return@launch
                            if (savedUri != null) {
                                capturedMedia = CapturedMedia(savedUri, false, savedLabel)
                            } else {
                                Toast.makeText(context, tr("Photo error: {0}", tr("try again")), Toast.LENGTH_LONG).show()
                            }
                          } finally {
                            operation.close()
                          }
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        operation.close()
                        Toast.makeText(context, tr("Photo error: {0}", exception.localizedMessage ?: tr("try again")), Toast.LENGTH_LONG).show()
                    }
                }
            )
            return
        }

        // Motion Photo: remember the shutter instant in elapsed realtime;
        // the recorder aligns it onto the encoder PTS base (which may be
        // monotonic, excluding deep sleep) via its last sample.
        // Composition happens after +1.5 s, off the shutter path.
        val shutterPtsUs = SystemClock.elapsedRealtimeNanos() / 1_000L
        val motionRecorder = if (lastBindUsedMotionPhoto) motionRecorderRef[0] else null
        val baseName = "${prefix}_$fileName"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$baseName.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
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

        // Orientation hint for the appended Motion Photo video: the second
        // preview stream is sensor-oriented, so the MP4 needs the same
        // rotation the still gets (mirrored formula for the front camera).
        val motionOrientationHint = run {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = if (isFrontCamera) {
                manager.cameraIdList.firstOrNull { cid ->
                    try {
                        manager.getCameraCharacteristics(cid)
                            .get(CameraCharacteristics.LENS_FACING) ==
                            CameraCharacteristics.LENS_FACING_FRONT
                    } catch (_: Exception) { false }
                }
            } else {
                selectedLensId ?: cameraPlan.lensIds[selectedLens]
            }
            val sensor = try {
                id?.let {
                    manager.getCameraCharacteristics(it)
                        .get(CameraCharacteristics.SENSOR_ORIENTATION)
                } ?: 90
            } catch (_: Exception) { 90 }
            val deviceDegrees = deviceRotation * 90
            if (isFrontCamera) {
                (sensor + deviceDegrees) % 360
            } else {
                (sensor - deviceDegrees + 360) % 360
            }
        }
        val operation = captureOperations.begin(CaptureOperationRegistry.Kind.CAMERAX_STILL)
        val savedCallbacksLeft = java.util.concurrent.atomic.AtomicInteger(
            if (lastBindUsedRawJpeg) 2 else 1
        )
        val savedCallback = object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                val label = when (captureMode) {
                    CaptureMode.MACRO -> tr("Macro photo saved to Gallery")
                    CaptureMode.NIGHT -> tr("Night photo saved to Gallery")
                    else -> tr("Photo saved to Gallery")
                }
                capturedMedia = CapturedMedia(outputFileResults.savedUri, false, label)
                val savedUri = outputFileResults.savedUri
                // RAW+JPEG fires onImageSaved twice (DNG and JPEG): compose
                // the Motion Photo only on the JPEG result, or two coroutines
                // race on the same temp file and one overwrites the DNG.
                val savedMime = savedUri?.let {
                    try { context.contentResolver.getType(it) } catch (_: Exception) { null }
                }
                val isJpegResult = !lastBindUsedRawJpeg || savedMime == "image/jpeg"
                if (savedCallbacksLeft.decrementAndGet() <= 0) operation.close()
                if (motionRecorder != null && savedUri != null && isJpegResult) {
                    val composeOperation =
                        captureOperations.begin(CaptureOperationRegistry.Kind.MOTION_COMPOSE)
                    scope.launch {
                      try {
                        // Wait for the +1.5 s tail, then append the MP4 and
                        // rename to MP.jpg. XMP is written here, after EXIF.
                        val waitMs = (shutterPtsUs + 1_500_000L -
                            SystemClock.elapsedRealtimeNanos() / 1_000L) / 1_000L
                        if (waitMs > 0) delay(waitMs)
                        withContext(Dispatchers.IO) {
                            var composedUri: android.net.Uri? = null
                            val mp4File = java.io.File(context.cacheDir, "motion_$fileName.mp4")
                            try {
                                val presentationUs = motionRecorder.writeMp4(
                                    mp4File, shutterPtsUs, motionOrientationHint
                                )
                                if (presentationUs != null && mp4File.length() > 0) {
                                    val jpeg = context.contentResolver.openInputStream(savedUri)
                                        ?.use { it.readBytes() }
                                    if (jpeg != null) {
                                        val composed = MotionPhotoContainer.compose(
                                            jpeg, mp4File.readBytes(), presentationUs
                                        )
                                        // Atomic: write the composed file as a
                                        // new pending entry and delete the
                                        // original only after it succeeds. A
                                        // "wt" rewrite interrupted halfway
                                        // would lose the photo entirely.
                                        val composedValues = ContentValues().apply {
                                            put(
                                                MediaStore.MediaColumns.DISPLAY_NAME,
                                                "${baseName}MP.jpg"
                                            )
                                            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                                put(
                                                    MediaStore.Images.Media.RELATIVE_PATH,
                                                    "Pictures/Camera"
                                                )
                                                put(MediaStore.Images.Media.IS_PENDING, 1)
                                            }
                                        }
                                        composedUri = context.contentResolver.insert(
                                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                            composedValues
                                        )
                                        val target = composedUri
                                        if (target != null) {
                                            context.contentResolver.openOutputStream(target, "w")
                                                ?.use { it.write(composed) }
                                                ?: throw IllegalStateException("composed open failed")
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                                val publish = ContentValues().apply {
                                                    put(MediaStore.Images.Media.IS_PENDING, 0)
                                                }
                                                context.contentResolver.update(
                                                    target, publish, null, null
                                                )
                                            }
                                            context.contentResolver.delete(savedUri, null, null)
                                            withContext(Dispatchers.Main) {
                                                capturedMedia = CapturedMedia(target, false, label)
                                            }
                                        }
                                    }
                                }
                            } catch (_: OutOfMemoryError) {
                                // Composition allocates the JPEG + MP4 +
                                // composed copy at once: on OOM drop the
                                // pending entry and temp MP4, keep the
                                // plain JPEG exactly as saved.
                                composedUri?.let {
                                    try {
                                        context.contentResolver.delete(it, null, null)
                                    } catch (_: Exception) {}
                                }
                            } catch (_: Exception) {
                                // The plain JPEG is already saved; motion is
                                // best-effort and the original stays untouched.
                                composedUri?.let {
                                    try {
                                        context.contentResolver.delete(it, null, null)
                                    } catch (_: Exception) {}
                                }
                            } finally {
                                try { mp4File.delete() } catch (_: Exception) {}
                            }
                        }
                      } finally {
                        composeOperation.close()
                      }
                    }
                }
            }

            override fun onError(exception: ImageCaptureException) {
                operation.close()
                Toast.makeText(context, tr("Photo error: {0}", exception.localizedMessage ?: tr("try again")), Toast.LENGTH_LONG).show()
            }
        }
        if (lastBindUsedRawJpeg) {
            // CameraX RAW+JPEG: first options = DNG (same basename), second = JPEG.
            val rawValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$baseName.dng")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Camera")
                }
            }
            val rawOutput = ImageCapture.OutputFileOptions.Builder(
                context.contentResolver,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                rawValues
            ).setMetadata(photoMetadata).build()
            capture.takePicture(rawOutput, output, ContextCompat.getMainExecutor(context), savedCallback)
        } else {
            capture.takePicture(output, ContextCompat.getMainExecutor(context), savedCallback)
        }
    }

    // Front camera "screen flash": the whole screen turns bright white (and at max brightness) around the shot
    fun executePhotoOrPortraitShutter() {
        // Shutter during a deferred pair change: start the change
        // now and shoot after it, on the correct sensor. A change
        // already rebinding queues inside capturePhoto itself.
        if (adaptiveActive && camera2Active && !isFrontCamera &&
            deferredAdaptiveTargetRef[0] != null &&
            !queuedAdaptiveShutterRef[0]
        ) {
            queuedAdaptiveShutterRef[0] = true
            val destinationId = deferredAdaptiveTargetRef[0]?.third
            executeDeferredAdaptivePairChange("shutter")
            scope.launch {
                try {
                    val deadline = SystemClock.elapsedRealtime() + 6_000L
                    while (SystemClock.elapsedRealtime() < deadline &&
                        adaptiveActive && camera2Active &&
                        destinationId != null &&
                        !camera2Engine.adaptiveContains(destinationId)
                    ) {
                        delay(25L)
                    }
                    android.util.Log.i(
                        "LensSwitch",
                        "queued shutter after deferred pair change " +
                            "dest=$destinationId reached=" +
                            "${destinationId?.let { camera2Engine.adaptiveContains(it) }}"
                    )
                } finally {
                    queuedAdaptiveShutterRef[0] = false
                }
                executePhotoOrPortraitShutter()
            }
            return
        }
        val screenFlash = isFrontCamera && isFlashOn && !frontFlashActive &&
            FlashPolicy.screenFlash(captureMode)
        // Pro manual exposure sets AE OFF through Camera2 interop, which suppresses the
        // CameraX flash sequence on many HALs: light the shot with the torch instead.
        val proTorchFlash = !isFrontCamera && isFlashOn && captureMode == CaptureMode.PRO &&
            pro.manualExposure && activeHasFlash != false && !camera2Active
        if (proTorchFlash) {
            scope.launch {
                setFlashTorch(true)
                try {
                    delay(300L)
                    executePhotoOrPortraitShutterNow()
                    delay(700L)
                } finally {
                    setFlashTorch(false)
                }
            }
            return
        }
        if (!screenFlash) {
            executePhotoOrPortraitShutterNow()
            return
        }
        scope.launch {
            val window = (context as? Activity)?.window
            frontFlashActive = true
            try {
                window?.let { w -> val lp = w.attributes; lp.screenBrightness = 1.0f; w.attributes = lp }
                delay(320L) // let the sensor's auto exposure adapt to the lit face
                executePhotoOrPortraitShutterNow()
                delay(650L) // keep the light on until the frame has really been taken
            } finally {
                frontFlashActive = false
                window?.let { w ->
                    val lp = w.attributes
                    lp.screenBrightness = if (settings.maxScreenBrightness) 1.0f else -1.0f
                    w.attributes = lp
                }
            }
        }
    }

    /** Cancels a running self-timer countdown, if any. */
    fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        countdownRemaining = 0
    }


    fun finishPhotosphere() {
        if (photosphereSession.stitching || photosphereSession.frames.size < 8) return
        photosphereSession.stitching = true
        photosphereSession.stitchCancelled = false
        photosphereSession.stitchProgress = 0f
        val frames = ArrayList(photosphereSession.frames)
        val operation = captureOperations.begin(CaptureOperationRegistry.Kind.PHOTOSPHERE_STITCH)
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    PhotosphereStitcher.stitchAndSave(
                        context = context,
                        frames = frames,
                        outputWidth = settings.photosphereQuality.outputWidth,
                        jpegQuality = maxOf(settings.jpegQuality, 92),
                        filePrefix = settings.filePrefix.photoPrefix,
                        headingDeg = photosphereSession.startYawDeg,
                        isCancelled = { photosphereSession.stitchCancelled },
                        onProgress = { photosphereSession.stitchProgress = it }
                    )
                }
                if (result.uri != null) {
                    photosphereSession.resultUri = result.uri
                    photosphereSession.resultCoverage = result.coverage.toFloat()
                    capturedMedia = CapturedMedia(result.uri, false, tr("Photosphere saved to Gallery"))
                    vibrate(30)
                } else if (!photosphereSession.stitchCancelled) {
                    // Frames are preserved (session and files untouched), so
                    // Finish can simply be tapped again.
                    Toast.makeText(context, tr("Photosphere stitching error"), Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                AppLog.e("Photosphere", "Photosphere stitching failed", error)
                if (!photosphereSession.stitchCancelled) {
                    Toast.makeText(context, tr("Photosphere stitching error"), Toast.LENGTH_LONG).show()
                }
            } finally {
                // Reset even when stitching throws, or the session would be
                // stuck showing the stitching state with controls disabled.
                photosphereSession.stitching = false
                operation.close()
            }
        }
    }

    fun capturePhotosphereFrame(targetIndex: Int) {
        val capture = imageCapture ?: return
        val basis = photosphereSession.currentBasis ?: return
        val target = photosphereSession.targets.getOrNull(targetIndex) ?: return
        if (photosphereSession.capturing || photosphereSession.stitching) return
        photosphereSession.capturing = true
        vibrate(18)
        val operation = captureOperations.begin(CaptureOperationRegistry.Kind.PHOTOSPHERE_CAPTURE)
        scope.launch {
            var file: java.io.File? = null
            try {
                val frame = NightProcessor.grabFrame(context, capture)
                if (frame == null) {
                    Toast.makeText(context, tr("Photosphere capture error"), Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val writtenFile = withContext(Dispatchers.IO) {
                    val dir = java.io.File(context.cacheDir, "photosphere").apply { mkdirs() }
                    java.io.File(dir, "frame_${System.currentTimeMillis()}_$targetIndex.jpg").also { target ->
                        try {
                            target.writeBytes(frame.jpeg)
                        } catch (error: Exception) {
                            // A full disk must not crash the app or leave a
                            // partial frame behind; the target stays
                            // repeatable because addFrame never ran.
                            target.delete()
                            throw error
                        }
                    }
                }
                file = writtenFile
                photosphereSession.addFrame(
                    targetIndex,
                    PhotosphereStitcher.FrameInput(
                        file = writtenFile,
                        rotationDeg = frame.rotationDeg,
                        basis = basis,
                        targetYawDeg = target.yawDeg,
                        targetPitchDeg = target.pitchDeg
                    )
                )
                // Apply AE/AWB lock from the next frame on.
                applyProParametersToActiveCamera()
                if (photosphereSession.isComplete) finishPhotosphere()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                AppLog.e("Photosphere", "Photosphere frame capture failed", error)
                file?.delete()
                Toast.makeText(context, tr("Photosphere capture error"), Toast.LENGTH_LONG).show()
            } finally {
                photosphereSession.capturing = false
                operation.close()
            }
        }
    }

    fun triggerShutterWithOptionalTimer() {
        if (captureMode == CaptureMode.LIVE || captureMode.isVideoLike) return
        if (captureMode == CaptureMode.PHOTOSPHERE) {
            // Manual shutter captures the nearest remaining target now.
            photosphereSession.nearestRemaining()?.let { capturePhotosphereFrame(it.first) }
            return
        }
        if (countdownRemaining > 0) {
            // Pressing the shutter again cancels the countdown.
            cancelCountdown()
            vibrate(14)
            return
        }
        // Self-timer (Off/3/5/10s) applies to Photo and Portrait only;
        // every other mode shoots immediately.
        val timer = PhotoTimer.effectiveSeconds(captureMode, settings.timerSeconds)
        if (timer > 0) {
            countdownJob = scope.launch {
                try {
                    for (sec in PhotoTimer.countdownSequence(timer)) {
                        countdownRemaining = sec
                        vibrate(14)
                        delay(1000L)
                    }
                    countdownRemaining = 0
                    countdownJob = null
                    executePhotoOrPortraitShutter()
                } catch (_: kotlinx.coroutines.CancellationException) {
                    countdownRemaining = 0
                }
            }
        } else {
            executePhotoOrPortraitShutter()
        }
    }

    fun stopRecording(): Job {
        rippleTick++
        recordingKeptWarning = false
        val previousStop = camera2StopJob
        val job = scope.launch {
            previousStop?.join()
            if (timelapseRecording) {
                timelapseStopRequested = false
                // Detach the GL gate first so no frame races the EOS signal.
                camera2Engine.endTimelapse()
                hyperlapseGyro.stop()
                hyperlapseGyroActive = false
                val uri = withContext(Dispatchers.IO) { timelapseEngine.stop() }
                TimelapseService.stop(context)
                vibrate(25)
                if (uri != null) {
                    capturedMedia = CapturedMedia(
                        uri, true,
                        tr(
                            if (settings.timelapseStyle == TimelapseStyle.HYPERLAPSE) {
                                "Hyperlapse saved to Gallery"
                            } else {
                                "Timelapse saved to Gallery"
                            }
                        )
                    )
                } else {
                    Toast.makeText(context, tr("Timelapse not completed"), Toast.LENGTH_SHORT).show()
                }
                timelapseRecording = false
                timelapseDimmed = false
                isRecording = false
                return@launch
            }
            if (slowMotionRecording) {
                slowMotionAutoStopJob?.cancel()
                slowMotionAutoStopJob = null
                val el = System.currentTimeMillis() - recordingStartTime
                if (el < 800) delay(800 - el)
                camera2Engine.stopSlowMotion()
                val uri = withContext(Dispatchers.IO) { slowMotionEngine.stop() }
                val dropped = SlowMotionMath.droppedPercent(
                    camera2Engine.slowMotionTimestampsNs.toList(),
                    if (slowMotionNative) settings.slowMotionRate.fps else slowMotionCaptureFps
                )
                vibrate(25)
                if (uri != null) {
                    capturedMedia = CapturedMedia(
                        uri, true,
                        tr(
                            if (slowMotionNative) "Slow motion saved to Gallery (Native)"
                            else "Slow motion original saved; interpolating in background"
                        )
                    )
                    if (!slowMotionNative) {
                        SlowMotionInterpolationService.start(
                            context, uri, slowMotionCaptureFps, slowMotionFactor
                        )
                    }
                    if (dropped >= 1.0) {
                        Toast.makeText(
                            context,
                            tr("Dropped frames: {0}%", String.format(Locale.US, "%.1f", dropped)),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                } else {
                    Toast.makeText(context, tr("Slow motion not completed"), Toast.LENGTH_SHORT).show()
                }
                slowMotionRecording = false
                isRecording = false
                return@launch
            }
            if (dualRecording) {
                camera2StartJob?.join()
                val el = System.currentTimeMillis() - recordingStartTime
                if (el < 800) delay(800 - el)
                val uri = withContext(Dispatchers.IO) { dualEngine.stopRecording() }
                vibrate(25)
                if (uri != null) {
                    capturedMedia = CapturedMedia(uri, true, tr("Video saved to Gallery"))
                } else {
                    if (!recordingKeptWarning) {
                        Toast.makeText(context, tr("Recording not completed"), Toast.LENGTH_SHORT).show()
                    }
                }
                dualRecording = false
                isRecording = false
                return@launch
            }
            if (camera2Active || camera2Recording) {
                camera2StartJob?.join()
                if (camera2Engine.recording) {
                    val el = System.currentTimeMillis() - recordingStartTime
                    if (el < 800) delay(800 - el)
                    val uri = camera2Engine.stopRecording()
                    vibrate(25)
                    if (uri != null) {
                        logRecordedFileFps(
                            uri,
                            if (selectedFps == TargetFps.FPS_60) 60 else 30
                        )
                        if (captureMode == CaptureMode.CINEMATIC) {
                            // Sharp master + audio are already saved;
                            // blur renders offline from it, every frame.
                            capturedMedia = CapturedMedia(
                                uri, true,
                                tr("Sharp original saved; rendering Cinematic blur")
                            )
                            CinematicRenderService.start(
                                context, uri,
                                settings.cinematicBlurIntensity,
                                cinematicTapX, cinematicTapY
                            )
                        } else {
                            capturedMedia = CapturedMedia(
                                uri, true, tr("Video saved to Gallery")
                            )
                        }
                    } else {
                        if (!recordingKeptWarning) {
                        Toast.makeText(context, tr("Recording not completed"), Toast.LENGTH_SHORT).show()
                    }
                    }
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
        camera2StopJob = job
        return job
    }

    stopRecordingRef[0] = { stopRecording() }

    fun toggleRecording() {
        if (recordingActive()) stopRecording() else startRecording()
    }

    // Registers the action for the physical Volume keys
    DisposableEffect(captureMode, settings.volumeKeyAction) {
        registerVolumeHandler { isVolumeUp ->
            // Stars mode: volume keys must not take pictures or zoom (overlay-only suspension).
            if (captureMode == CaptureMode.STARS) return@registerVolumeHandler true
            when (settings.volumeKeyAction) {
                VolumeKeyAction.DISABLED -> false
                VolumeKeyAction.SHUTTER -> {
                    if (captureMode.isVideoLike) toggleRecording()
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
        if (captureMode == newMode || recordingActive() || captureAcquisitionActive()) return
        cancelPendingLensSwitch()
        cancelCountdown()
        val leavingLive = captureMode == CaptureMode.LIVE && newMode != CaptureMode.LIVE
        if (newMode == CaptureMode.STARS && captureMode != CaptureMode.STARS) {
            preStarsState = Triple(isFrontCamera, selectedLens, zoomTargetRef[0])
        }
        val leavingStars = captureMode == CaptureMode.STARS && newMode != CaptureMode.STARS
        captureMode = newMode
        if (leavingLive) {
            liveController.stop()
            LiveStreamService.stop(context)
            camera2Engine.setLiveFrameSink(null)
            liveCapturePrepared = false
            camera2Active = false
        }

        isFlashOn = false
        if (newMode == CaptureMode.HDR || newMode == CaptureMode.LONG_EXPOSURE) {
            Toast.makeText(context, tr("Hold the phone steady or use a tripod"), Toast.LENGTH_SHORT).show()
        }
        macroManualFocusEnabled = false
        try { currentCamera?.cameraControl?.enableTorch(false) } catch (_: Exception) {}

        val targetLens: LensType
        val targetZoom: Float
        when (newMode) {
            CaptureMode.MACRO -> {
                isFrontCamera = false
                targetLens = macroLensNow()
                selectedLensId = cameraPlan.lensIds[targetLens]
                targetZoom = (sensorZoomFactor(targetLens) * settings.macroDefaultZoom).coerceAtLeast(0.5f)
            }
            CaptureMode.PORTRAIT -> {
                targetLens = LensType.WIDE
                selectedLensId = if (isFrontCamera) null else cameraPlan.lensIds[LensType.WIDE]
                targetZoom = 1.0f
                activePortraitAperture = settings.portraitAperture
            }
            CaptureMode.STARS -> {
                // Main 1x rear camera only: no lens switching, flip or zoom in Stars.
                isFrontCamera = false
                targetLens = LensType.WIDE
                selectedLensId = cameraPlan.lensIds[LensType.WIDE]
                targetZoom = 1.0f
            }
            CaptureMode.HORIZON_LOCK -> {
                // Horizon Lock is rear-only; keep the current rear lens/zoom
                // when coming from another rear mode.
                val wasFront = isFrontCamera
                isFrontCamera = false
                if (wasFront) {
                    targetLens = LensType.WIDE
                    selectedLensId = cameraPlan.lensIds[LensType.WIDE]
                    targetZoom = 1.0f
                } else {
                    val desiredObj = desiredCameraLens(zoomTargetRef[0])
                    targetLens = desiredObj?.type ?: initialLensFor(zoomTargetRef[0])
                    selectedLensId = desiredObj?.id ?: cameraPlan.lensIds[targetLens]
                    targetZoom = zoomTargetRef[0]
                }
            }
            CaptureMode.PHOTOSPHERE -> {
                // Main 1x rear only, portrait, fixed FOV for the whole sphere.
                isFrontCamera = false
                targetLens = LensType.WIDE
                selectedLensId = cameraPlan.lensIds[LensType.WIDE]
                targetZoom = 1.0f
                photosphereSession.coverage = settings.photosphereCoverage.coverage
                photosphereSession.targets = emptyList()
                photosphereSession.capturedIndices = emptySet()
                photosphereSession.resultUri = null
            }
            CaptureMode.DUAL_RECORDING -> {
                // Dual always runs front + main 1x rear: no other sensors,
                // no lens switching in this mode.
                isFrontCamera = false
                targetLens = LensType.WIDE
                selectedLensId = cameraPlan.lensIds[LensType.WIDE]
                targetZoom = 1.0f
            }
            CaptureMode.TIMELAPSE, CaptureMode.SLOW_MOTION, CaptureMode.CINEMATIC -> {
                // Keep the current lens/front/zoom; they freeze once recording starts.
                targetLens = if (isFrontCamera) LensType.WIDE else selectedLens
                selectedLensId = if (isFrontCamera) null else cameraPlan.lensIds[targetLens]
                targetZoom = zoomTargetRef[0]
            }
            CaptureMode.PHOTO, CaptureMode.NIGHT, CaptureMode.VIDEO, CaptureMode.LIVE, CaptureMode.PRO,
            CaptureMode.SQUARE, CaptureMode.HDR, CaptureMode.BURST, CaptureMode.LONG_EXPOSURE, CaptureMode.DOCUMENT -> {
                val restore = if (leavingStars) preStarsState else null
                if (restore != null) {
                    isFrontCamera = restore.first
                    targetLens = if (restore.first) LensType.WIDE else restore.second
                    selectedLensId = if (restore.first) null else cameraPlan.lensIds[restore.second]
                    targetZoom = restore.third
                    preStarsState = null
                } else if (isFrontCamera) {
                    targetLens = LensType.WIDE
                    selectedLensId = null
                    targetZoom = 1f
                } else {
                    val desiredObj = desiredCameraLens(zoomTargetRef[0])
                    targetLens = desiredObj?.type ?: initialLensFor(zoomTargetRef[0])
                    selectedLensId = desiredObj?.id ?: cameraPlan.lensIds[targetLens]
                    targetZoom = zoomTargetRef[0]
                }
            }
        }
        selectedLens = targetLens
        zoomTargetRef[0] = targetZoom
        zoomDisplayState.floatValue = targetZoom
        springCurrentLog[0] = ln(targetZoom.coerceAtLeast(0.05f))
        springTargetLog[0] = springCurrentLog[0]
        if (leavingLive) {
            scope.launch {
                camera2Engine.resetLiveStream()
                liveController.releaseCapture()
                bindCameraForLens(targetLens, isFrontCamera, targetZoom, selectedLensId)
            }
        } else {
            scope.launch { bindCameraForLens(targetLens, isFrontCamera, targetZoom, selectedLensId) }
        }
    }

    fun requestCaptureMode(newMode: CaptureMode) {
        if (newMode == captureMode || recordingActive() || captureAcquisitionActive()) return
        if (newMode == CaptureMode.LIVE) {
            showLiveConnectionPicker = true
        } else {
            changeCaptureMode(newMode)
        }
    }

    fun selectLiveConnectionMode(mode: LiveConnectionMode) {
        liveSettings = liveSettings.copy(connectionMode = mode)
        liveController.saveSettings(liveSettings)
        showLiveConnectionPicker = false
        showModesPage = false
        if (mode == LiveConnectionMode.USB_ADB) {
            // USB (ADB) deserves a 20-second walkthrough the first time.
            usbTutorialStep = 0
            showUsbTutorial = true
        } else {
            changeCaptureMode(CaptureMode.LIVE)
        }
    }

    fun selectFps(fps: TargetFps) {
        if (recordingActive()) return
        if (fps == TargetFps.FPS_60 &&
            videoColorProfileNow() == VideoColorProfile.LOG10
        ) {
            val (w, h) = LogVideoSupport.encoderSizeForResolution(
                selectedRes, settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3
            )
            val id = activeCameraId ?: selectedLensId
            val cameraOk = id == null ||
                camera2Engine.supportsFrameRate(id, selectedRes, targetFps = 60)
            if (!cameraOk || !LogVideoSupport.supportsHevcMain10(w, h, 60)) {
                Toast.makeText(
                    context,
                    tr("60 FPS is not available with LOG 10-bit at this resolution"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        selectedFps = fps
        settings.lastFps = fps
        settings.save()
        vibrate(14)
        if (captureMode == CaptureMode.DUAL_RECORDING) {
            // Dual is capped at 30 FPS by concurrent-stream limits.
            if (fps == TargetFps.FPS_60) {
                selectedFps = TargetFps.FPS_30
                settings.lastFps = TargetFps.FPS_30
                settings.save()
                Toast.makeText(
                    context,
                    tr("Dual recording is limited to 1080p30 on this phone"),
                    Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        if (captureMode != CaptureMode.VIDEO && captureMode != CaptureMode.HORIZON_LOCK) return
        // Timelapse always samples from a 30 fps stream; output is 30 fps.
        val desiredObj = if (isFrontCamera) null else desiredCameraLens(zoomTargetRef[0])
        val targetLens = desiredObj?.type ?: if (isFrontCamera) LensType.WIDE else initialLensFor(zoomTargetRef[0])
        selectedLens = targetLens
        selectedLensId = desiredObj?.id ?: cameraPlan.lensIds[targetLens]
        scope.launch { bindCameraForLens(targetLens, isFrontCamera, zoomTargetRef[0], selectedLensId) }
    }

    fun cancelPhotosphere() {
        photosphereSession.stitchCancelled = true
        photosphereSession.frames.forEach { runCatching { it.file.delete() } }
        photosphereSession.frames.clear()
        photosphereSession.capturedIndices = emptySet()
        photosphereSession.targets = emptyList()
        photosphereSession.resultUri = null
        changeCaptureMode(CaptureMode.PHOTO)
    }


    // Timelapse HUD clock and maximum-duration stop. Frame selection itself
    // is sensor-timestamp driven in the GL gate; this only displays elapsed
    // real time and performs the stop the selector requested.
    LaunchedEffect(timelapseRecording, timelapseStopRequested) {
        if (timelapseStopRequested && timelapseRecording) {
            stopRecording()
            return@LaunchedEffect
        }
        var resourceCheckCounter = 0
        while (timelapseRecording) {
            timelapseElapsedSeconds =
                ((android.os.SystemClock.elapsedRealtime() - timelapseStartElapsedMs) / 1_000L)
                    .coerceAtLeast(0L)
            // Storage/battery are re-checked during the session, not only
            // at start: a long timelapse can fill the phone or drain it.
            // Storage uses the stop reserve, not the higher start
            // threshold, so a session may use most of the space that was
            // free when it began and still finalize before the disk is full.
            if (++resourceCheckCounter >= 40) {
                resourceCheckCounter = 0
                val resources = timelapseEngine.checkResources()
                if (resources.shouldStopForStorage || resources.lowBattery) {
                    Toast.makeText(
                        context,
                        if (resources.shouldStopForStorage) {
                            tr("Not enough free storage for timelapse")
                        } else {
                            tr(
                                "Battery too low for timelapse ({0}%). Charge the phone or plug it in.",
                                resources.batteryPercent ?: 0
                            )
                        },
                        Toast.LENGTH_LONG
                    ).show()
                    stopRecording()
                    break
                }
            }
            delay(250L)
        }
    }
    LaunchedEffect(timelapseDimmed) {
        val window = (context as? Activity)?.window ?: return@LaunchedEffect
        val lp = window.attributes
        lp.screenBrightness = when {
            timelapseDimmed -> 0.01f
            settings.maxScreenBrightness -> 1.0f
            else -> -1.0f
        }
        window.attributes = lp
    }

    fun selectResolution(resolution: VideoRes) {
        if (recordingActive() || selectedRes == resolution) return
        if (videoColorProfileNow() == VideoColorProfile.LOG10) {
            val (w, h) = LogVideoSupport.encoderSizeForResolution(
                resolution, settings.videoAspectRatio == VideoAspectRatio.RATIO_4_3
            )
            val fps = if (selectedFps == TargetFps.FPS_60) 60 else 30
            if (!LogVideoSupport.supportsHevcMain10(w, h, fps)) {
                Toast.makeText(
                    context,
                    tr("This resolution is not available with LOG 10-bit"),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }
        selectedRes = resolution
        settings.lastVideoRes = resolution
        if (selectedFps == TargetFps.FPS_60 && !supportsFps(60)) {
            // Explicit downgrade: 60 FPS may exist at 1080p but not 4K
            // (or vice versa); never keep a silent 60 selection that the
            // recorder then drops to 30 without telling the user.
            selectedFps = TargetFps.FPS_30
            settings.lastFps = TargetFps.FPS_30
            Toast.makeText(
                context,
                tr("60 FPS is not available at this resolution"),
                Toast.LENGTH_SHORT
            ).show()
        }
        settings.save()
        vibrate(14)
        if (captureMode.isVideoLike) scope.launch { bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0], selectedLensId) }
    }

    fun focusAt(screenPosition: Offset) {
        val w = previewView.width.toFloat().coerceAtLeast(1f)
        val h = previewView.height.toFloat().coerceAtLeast(1f)
        // gestures arrive in screen coordinates; the preview box is centered with bars around it
        val position = Offset(
            (screenPosition.x - previewOrigin.x).coerceIn(0f, w),
            (screenPosition.y - previewOrigin.y).coerceIn(0f, h)
        )
        if (captureMode == CaptureMode.PORTRAIT) {
            portraitSubjectNorm = PointF((position.x / w).coerceIn(0.18f, 0.82f), (position.y / h).coerceIn(0.18f, 0.78f))
        }
        if (captureMode == CaptureMode.MACRO && macroManualFocusEnabled) {
            macroManualFocusEnabled = false
            applyProParametersToActiveCamera()
        }

        if (captureMode == CaptureMode.DUAL_RECORDING && dualActive) {
            val ok = dualEngine.focusAt(
                (position.x / w).coerceIn(0f, 1f),
                (position.y / h).coerceIn(0f, 1f)
            )
            focusPosition = screenPosition
            focusMarkerVisible = true
            focusMarkerSuccess = ok
            focusMarkerKey++
            return
        }
        if (captureMode == CaptureMode.CINEMATIC) {
            // Tap selects the subject to keep sharp (preview + render),
            // in output-normalized coordinates for the current framing.
            val outAspect = if (previewAspect > 1f) 16f / 9f else 9f / 16f
            val visibleW = if (previewAspect < outAspect) {
                previewAspect / outAspect
            } else 1f
            val visibleH = if (previewAspect > outAspect) {
                outAspect / previewAspect
            } else 1f
            cinematicTapX = (0.5f + ((position.x / w) - 0.5f) * visibleW)
                .coerceIn(0f, 1f)
            cinematicTapY = (0.5f + ((position.y / h) - 0.5f) * visibleH)
                .coerceIn(0f, 1f)
            cinematicEngine.subjectSeedX = cinematicTapX
            cinematicEngine.subjectSeedY = cinematicTapY
        }
        if (camera2Active) {
            // the GL frame is 9:16 and is cropped (cover) into the preview box
            val frameAspect = 9f / 16f
            val visibleH = if (previewAspect > frameAspect) frameAspect / previewAspect else 1f
            val nx = (position.x / w).coerceIn(0f, 1f)
            val ny = (0.5f + ((position.y / h) - 0.5f) * visibleH).coerceIn(0f, 1f)
            val ok = camera2Engine.focusAt(nx, ny)
            focusPosition = screenPosition
            focusMarkerVisible = true
            focusMarkerSuccess = ok
            focusMarkerKey++
            return
        }
        val camera = currentCamera ?: return
        val safeX = position.x
        val safeY = position.y
        val point = try { previewView.meteringPointFactory.createPoint(safeX, safeY, 0.10f) }
        catch (_: Exception) { return }

        val afOnly = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        val autoFocusAvailable = camera.cameraInfo.isFocusMeteringSupported(afOnly)

        focusPosition = screenPosition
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

    LaunchedEffect(focusMarkerKey, evActivityKey) {
        if (focusMarkerKey > 0L) {
            focusMarkerVisible = true
            delay(3_000)
            focusMarkerVisible = false
        }
    }

    // ---- QR code detection (Photo mode): CameraX analysis or a small Camera2 fallback ----
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val qrActive = settings.qrScan && captureMode == CaptureMode.PHOTO && !showSettings && !isRecording &&
        !isProcessingNight && !isProcessingCamera2Photo && qrDialogText == null &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(qrActive, camera2Active) {
        if (!qrActive || !camera2Active) {
            if (!qrActive) qrHit = null
            return@LaunchedEffect
        }
        while (isActive) {
            // Camera2 physical-lens preview does not have a CameraX analysis stream.
            // Keep its fallback small and infrequent to avoid readback-induced jank.
            delay(1_500)
            val frame: Bitmap? = try {
                val tv = camera2ViewHolder[0]
                if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                    tv.getBitmap(480, (480f * tv.height / tv.width).toInt().coerceAtLeast(1))
                } else null
            } catch (_: Throwable) { null }
            val found = if (frame != null) {
                try { withContext(Dispatchers.Default) { QrScanner.decode(frame) } } catch (_: Throwable) { null }
            } else null
            frame?.recycle()
            val now = SystemClock.elapsedRealtime()
            if (found != null) {
                if (qrHit?.text != found.text) vibrate(10)
                qrHit = found
                qrShown = found
                lastQrScanAt.set(now)
            } else if (qrHit != null && now - lastQrFoundAt.get() > 1_500L) {
                qrHit = null
            }
        }
    }

    var needsCameraRefreshOnResume by remember { mutableStateOf(false) }
    DisposableEffect(context, camera2Engine, liveController) {
        val stopReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: android.content.Intent) {
                when (intent.action) {
                    LiveStreamService.ACTION_STOP_STREAM -> {
                        liveController.stop()
                        camera2Engine.setLiveFrameSink(null)
                        liveCapturePrepared = false
                        needsCameraRefreshOnResume = true
                        scope.launch {
                            bindMutex.withLock {
                                camera2Engine.closeAll()
                                camera2Active = false
                            }
                        }
                    }
                    TimelapseService.ACTION_STOP_TIMELAPSE -> {
                        // Notification Stop: finalize the MP4 exactly like
                        // the in-app shutter stop.
                        if (timelapseRecording) stopRecording()
                    }
                    TimelapseService.ACTION_START_FAILED -> {
                        Toast.makeText(
                            context,
                            tr("Timelapse foreground service could not start"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    LiveStreamService.ACTION_START_FAILED -> {
                        val error = intent.getStringExtra(LiveStreamService.EXTRA_ERROR)
                            ?: tr("Could not start the live service")
                        liveController.stop()
                        camera2Engine.setLiveFrameSink(null)
                        liveController.reportCameraError(error)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(LiveStreamService.ACTION_STOP_STREAM)
            addAction(LiveStreamService.ACTION_START_FAILED)
            addAction(TimelapseService.ACTION_STOP_TIMELAPSE)
            addAction(TimelapseService.ACTION_START_FAILED)
        }
        ContextCompat.registerReceiver(context, stopReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(stopReceiver) }
    }
    DisposableEffect(lifecycleOwner, cameraProvider) {
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    // A self-timer countdown must not fire while the app
                    // is in the background.
                    cancelCountdown()
                    settings.save()
                    val keepLiveStream = captureMode == CaptureMode.LIVE &&
                        (liveStatus.isRunning || liveStatus.isStarting)
                    // A recording timelapse keeps its camera session under
                    // the camera foreground service while the app is away.
                    val keepTimelapse = timelapseRecording
                    needsCameraRefreshOnResume = !keepLiveStream && !keepTimelapse
                    if (!keepLiveStream && !keepTimelapse) {
                        // Invalidate an in-flight adaptive bind right
                        // now, not when the bind-mutex queue below
                        // reaches closeAll: a group finishing its open
                        // after ON_PAUSE must not keep streaming in
                        // background with a stale displayed source.
                        camera2Engine.noteAdaptiveLifecyclePaused()
                        if (captureMode == CaptureMode.LIVE) {
                            liveController.stop()
                            camera2Engine.setLiveFrameSink(null)
                            liveCapturePrepared = false
                            LiveStreamService.stop(context)
                        }
                        scope.launch {
                            bindMutex.withLock {
                                camera2StartJob?.join()
                                camera2StopJob?.join()
                                if (slowMotionRecording) {
                                    // Finalize the clip and reset the REC UI;
                                    // closeAll alone left the encoder running.
                                    // An interpolated clip must still enter
                                    // the interpolation service, exactly as
                                    // an in-app stop does.
                                    slowMotionAutoStopJob?.cancel()
                                    slowMotionAutoStopJob = null
                                    val wasNative = slowMotionNative
                                    val captureFps = slowMotionCaptureFps
                                    val factor = slowMotionFactor
                                    camera2Engine.stopSlowMotion()
                                    val uri = withContext(Dispatchers.IO) { slowMotionEngine.stop() }
                                    if (uri != null && !wasNative) {
                                        SlowMotionInterpolationService.start(
                                            context, uri, captureFps, factor
                                        )
                                    }
                                    slowMotionRecording = false
                                }
                                if (captureMode == CaptureMode.CINEMATIC &&
                                    camera2Engine.recording
                                ) {
                                    // Finalize the sharp master and queue
                                    // the offline render instead of
                                    // discarding the URI in closeAll.
                                    val uri = camera2Engine.stopRecording()
                                    if (uri != null) {
                                        CinematicRenderService.start(
                                            context, uri,
                                            settings.cinematicBlurIntensity,
                                            cinematicTapX, cinematicTapY
                                        )
                                    }
                                }
                                dualEngine.stopAndAwait()
                                dualActive = false
                                dualRecording = false
                                if (adaptiveActive) {
                                    adaptiveActive = false
                                    adaptiveStatusText =
                                        "original method; adaptive session " +
                                            "paused, will re-attempt on resume"
                                    AppLog.i(
                                        "AdaptiveMultiCamera",
                                        "session paused; status notified, " +
                                            "original route on resume"
                                    )
                                }
                                camera2Engine.closeAll()
                                camera2Recording = false
                                isRecording = false
                                camera2Active = false
                            }
                        }
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    camera2Engine.noteAdaptiveLifecycleResumed()
                    // Returning from background with the Activity still
                    // alive never re-runs LaunchedEffect(Unit).
                    SlowMotionInterpolationService.resumePending(context)
                    CinematicRenderService.resumePending(context)
                    scope.launch { refreshLatestMedia() }
                    if (needsCameraRefreshOnResume && cameraProvider != null) {
                        scope.launch {
                            delay(160)
                            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                                !recordingActive() && !captureAcquisitionActive()
                            ) {
                                needsCameraRefreshOnResume = false
                                bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0], selectedLensId)
                            } else if (captureAcquisitionActive()) {
                                // Deferred: rebind when the acquisition ends.
                                pendingRebindAfterAcquisition = true
                                needsCameraRefreshOnResume = false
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
                    val factor = if (logical) 1f else activePhysicalFactor()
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

    val glassMotion = settings.liquidGlass && settings.liquidGlassMotion && !TransitionTuning.performanceMode
    // Looping glass phase on the frame clock. It pauses while the full-screen Settings are open: nothing
    // behind them is visible, and redrawing every glass surface each frame there was stealing frames from scrolling.
    val glassPhaseState = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(glassMotion, showSettings) {
        if (!glassMotion || showSettings) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameNanos { ns ->
                if (last != 0L) {
                    val dt = ((ns - last) / 1e9f).coerceIn(0f, 0.05f)
                    glassPhaseState.floatValue = (glassPhaseState.floatValue + dt / 11f) % 1f
                }
                last = ns
            }
        }
    }
    val glassPhaseFn: () -> Float = remember { { glassPhaseState.floatValue } }

    // ---- PRO MODE: hardware limits, live look on the preview, manual controls, look baked into saved photos ----
    LaunchedEffect(currentCamera, captureMode, camera2Active, activeCameraId) {
        proRanges = when (captureMode) {
            CaptureMode.PRO, CaptureMode.NIGHT -> ProRanges.from(currentCamera)
            CaptureMode.LIVE -> ProRanges.fromCamera2(context, if (camera2Active) activeCameraId else null)
            else -> ProRanges.DEFAULT
        }
    }
    LaunchedEffect(captureMode, cameraBindGeneration, proRanges) {
        if (captureMode == CaptureMode.PRO || captureMode == CaptureMode.LIVE) {
            delay(350)
            applyProParametersToActiveCamera()
        }
    }
    LaunchedEffect(captureMode, liveCapturePrepared, tuningStore.version, isFrontCamera, selectedLens) {
        val tuning = tuningNow()
        snapshotFlow { pro.lookKey() }.collect {
            val live = captureMode == CaptureMode.LIVE
            val proActive = (captureMode == CaptureMode.PRO || live) && pro.lookActive
            val matrix = when {
                tuning.bakeActive && proActive -> {
                    val a = android.graphics.ColorMatrix(TuningMath.previewMatrix(tuning))
                    a.postConcat(pro.colorMatrix()); a
                }
                tuning.bakeActive -> android.graphics.ColorMatrix(TuningMath.previewMatrix(tuning))
                proActive && !live -> pro.colorMatrix()
                else -> null
            }
            val paint = matrix?.let { android.graphics.Paint().apply { colorFilter = android.graphics.ColorMatrixColorFilter(it) } }
            for (view in listOf(previewView, camera2ViewHolder[0])) {
                if (view == null) continue
                if (paint != null && !live) view.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, paint)
                else if (view.layerType != android.view.View.LAYER_TYPE_NONE) view.setLayerType(android.view.View.LAYER_TYPE_NONE, null)
            }
            camera2Engine.setLiveLook(
                if (live && liveCapturePrepared && (proActive || tuning.bakeActive))
                    (matrix?.array ?: pro.colorMatrixValues()) else null,
                if (live && liveCapturePrepared) maxOf(pro.vignette, tuning.vignette) else 0f,
                if (live && liveCapturePrepared) maxOf(pro.grain, tuning.grain) else 0f
            )
        }
    }
    LaunchedEffect(capturedMedia) {
        val media = capturedMedia ?: return@LaunchedEffect
        val uri = media.uri
        if (!media.isVideo && uri != null) {
            val tuning = tuningNow()
            if (tuning.bakeActive) {
                withContext(Dispatchers.IO) {
                    it.frafol.camera.tuning.TuningBaker.bake(context, uri, tuning, settings.jpegQuality)
                }
            }
            if (captureMode == CaptureMode.PRO && pro.bakeLook && pro.lookActive) {
                withContext(Dispatchers.IO) { ProLookBaker.bake(context, uri, pro, settings.jpegQuality) }
            }
        }
    }
    DisposableEffect(isRecording, liveStatus.isStarting, liveStatus.isRunning) {
        val window = (context as? Activity)?.window
        if (isRecording || liveStatus.isStarting || liveStatus.isRunning) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        else window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val glassTiltFn: () -> Float = remember { { rollDegrees.floatValue } }
    // Refresh the single UI state holder before composing the split sections.
    val ui = remember { CameraInterfaceUiState() }
    ui.levelReferenceDegreesState = levelReferenceDegreesState
    ui.currentCameraState = currentCameraState
    ui.imageCaptureState = imageCaptureState
    ui.isRecordingState = isRecordingState
    ui.isProcessingPortraitState = isProcessingPortraitState
    ui.portraitNativeState = portraitNativeState
    ui.nightSourceState = nightSourceState
    ui.isProcessingNightState = isProcessingNightState
    ui.nightProcessingState = nightProcessingState
    ui.nightShotState = nightShotState
    ui.nightTotalState = nightTotalState
    ui.showPhotoProcessingDetailsState = showPhotoProcessingDetailsState
    ui.shutterTickState = shutterTickState
    ui.rippleTickState = rippleTickState
    ui.shutterPressedState = shutterPressedState
    ui.flipTurnsState = flipTurnsState
    ui.capturedMediaState = capturedMediaState
    ui.lastMediaState = lastMediaState
    ui.qrHitState = qrHitState
    ui.qrShownState = qrShownState
    ui.qrDialogTextState = qrDialogTextState
    ui.countdownRemainingState = countdownRemainingState
    ui.selectedResState = selectedResState
    ui.activeVideoResState = activeVideoResState
    ui.selectedFpsState = selectedFpsState
    ui.captureModeState = captureModeState
    ui.frontFlashActiveState = frontFlashActiveState
    ui.activePortraitApertureState = activePortraitApertureState
    ui.portraitSubjectNormState = portraitSubjectNormState
    ui.macroManualFocusEnabledState = macroManualFocusEnabledState
    ui.macroManualFocusRatioState = macroManualFocusRatioState
    ui.peakingPointsState = peakingPointsState
    ui.cameraPlanState = cameraPlanState
    ui.selectedLensState = selectedLensState
    ui.selectedLensIdState = selectedLensIdState
    ui.isFrontCameraState = isFrontCameraState
    ui.liveSettingsState = liveSettingsState
    ui.isFlashOnState = isFlashOnState
    ui.activeHasFlashState = activeHasFlashState
    ui.showSettingsState = showSettingsState
    ui.showConfigsState = showConfigsState
    ui.pendingConfigTextState = pendingConfigTextState
    ui.showModesPageState = showModesPageState
    ui.proRangesState = proRangesState
    ui.isSwitchingLensState = isSwitchingLensState
    ui.cameraErrorState = cameraErrorState
    ui.supportedFpsRangesState = supportedFpsRangesState
    ui.activeFpsLabelState = activeFpsLabelState
    ui.activeCameraIdState = activeCameraIdState
    ui.activeSessionFpsRangeState = activeSessionFpsRangeState
    ui.rejectedLive60ConfigurationsState = rejectedLive60ConfigurationsState
    ui.rejectedVideo60ConfigurationsState = rejectedVideo60ConfigurationsState
    ui.measuredSessionFpsState = measuredSessionFpsState
    ui.showLiveConnectionPickerState = showLiveConnectionPickerState
    ui.micChooserOptionsState = micChooserOptionsState
    ui.micChooserSelectedIdState = micChooserSelectedIdState
    ui.micChoiceBypassState = micChoiceBypassState
    ui.showUsbTutorialState = showUsbTutorialState
    ui.usbTutorialStepState = usbTutorialStepState
    ui.camera2ActiveState = camera2ActiveState
    ui.camera2TextureState = camera2TextureState
    ui.camera2SurfaceState = camera2SurfaceState
    ui.camera2LogSurfaceState = camera2LogSurfaceState
    ui.camera2PreviewGenerationState = camera2PreviewGenerationState
    ui.recordingStartTimeState = recordingStartTimeState
    ui.dualActiveState = dualActiveState
    ui.timelapseRecordingState = timelapseRecordingState
    ui.timelapseFramesState = timelapseFramesState
    ui.timelapseElapsedSecondsState = timelapseElapsedSecondsState
    ui.timelapseDimmedState = timelapseDimmedState
    ui.slowMotionRecordingState = slowMotionRecordingState
    ui.slowNativeForActiveLensState = slowNativeForActiveLensState
    ui.cinematicStatsState = cinematicStatsState
    ui.cinematicEngine = cinematicEngine
    ui.cinematicDebugViewState = cinematicDebugViewState
    ui.dualMainIsFrontState = dualMainIsFrontState
    ui.isActivelyZoomingState = isActivelyZoomingState
    ui.previewOriginState = previewOriginState
    ui.focusPositionState = focusPositionState
    ui.focusMarkerVisibleState = focusMarkerVisibleState
    ui.focusMarkerSuccessState = focusMarkerSuccessState
    ui.rollDegrees = rollDegrees
    ui.photoProcessingState = photoProcessingState
    ui.liveStatusState = liveStatusState
    ui.horizonRollState = horizonRollState
    ui.zoomDisplayState = zoomDisplayState
    ui.context = context
    ui.compactUiWidth = compactUiWidth
    ui.uiSideInset = uiSideInset
    ui.uiRotationDegrees = uiRotationDegrees
    ui.lifecycleOwner = lifecycleOwner
    ui.scope = scope
    ui.profile = profile
    ui.settings = settings
    ui.camera2ViewHolder = camera2ViewHolder
    ui.photosphereSession = photosphereSession
    ui.caps = caps
    ui.availableModes = availableModes
    ui.liveController = liveController
    ui.logicalMode = logicalMode
    ui.pro = pro
    ui.tuningStore = tuningStore
    ui.camera2Engine = camera2Engine
    ui.dualEngine = dualEngine
    ui.zoomTargetRef = zoomTargetRef
    ui.springCurrentLog = springCurrentLog
    ui.springTargetLog = springTargetLog
    ui.previewView = previewView
    ui.starsMode = starsMode
    ui.previewAspect = previewAspect
    ui.evAppliedRef = evAppliedRef
    ui.macroLensNow = ::macroLensNow
    ui.usesPhysicalSensorsVideo = ::usesPhysicalSensorsVideo
    ui.facingSupportsVideoColorProfile = ::facingSupportsVideoColorProfile
    ui.recordingActive = ::recordingActive
    ui.realignVideoStateFromSettings = ::realignVideoStateFromSettings
    ui.sensorZoomFactor = ::sensorZoomFactor
    ui.activePhysicalFactor = ::activePhysicalFactor
    ui.vibrate = ::vibrate
    ui.zoomBounds = ::zoomBounds
    ui.applyDisplayZoom = ::applyDisplayZoom
    ui.switchLens = ::switchLens
    ui.effectiveLenses = ::effectiveLenses
    ui.pushZoom = ::pushZoom
    ui.userZoom = ::userZoom
    ui.onZoomGestureFinished = ::onZoomGestureFinished
    ui.animateZoomTo = ::animateZoomTo
    ui.onLensChipClick = ::onLensChipClick
    ui.cancelPendingLensSwitch = ::cancelPendingLensSwitch
    ui.uwAlternativeFailedState = uwAlternativeFailedState
    ui.uwAlternativeFailureReasonState = uwAlternativeFailureReasonState
    ui.adaptiveActiveState = adaptiveActiveState
    ui.adaptiveStatusState = adaptiveStatusState
    ui.adaptiveFallbackStatusForMode = ::adaptiveFallbackStatusForMode
    ui.adaptiveRuntimeRetryGate = adaptiveRuntimeRetryGate
    ui.adaptiveSessionDisabledRef = adaptiveSessionDisabledRef
    ui.applyProParametersToActiveCamera = ::applyProParametersToActiveCamera
    ui.evBounds = ::evBounds
    ui.applyEvOnly = ::applyEvOnly
    ui.setExposure = ::setExposure
    ui.nudgeExposure = ::nudgeExposure
    ui.supportsFps = ::supportsFps
    ui.bindCameraForLens = ::bindCameraForLens
    ui.rebindIfNotRecording = ::rebindIfNotRecording
    ui.startRecording = ::startRecording
    ui.cancelCountdown = ::cancelCountdown
    ui.finishPhotosphere = ::finishPhotosphere
    ui.capturePhotosphereFrame = ::capturePhotosphereFrame
    ui.triggerShutterWithOptionalTimer = ::triggerShutterWithOptionalTimer
    ui.stopRecording = ::stopRecording
    ui.toggleRecording = ::toggleRecording
    ui.changeCaptureMode = ::changeCaptureMode
    ui.requestCaptureMode = ::requestCaptureMode
    ui.selectLiveConnectionMode = ::selectLiveConnectionMode
    ui.selectFps = ::selectFps
    ui.cancelPhotosphere = ::cancelPhotosphere
    ui.selectResolution = ::selectResolution
    ui.focusAt = ::focusAt
    CompositionLocalProvider(
        LocalLiquidGlass provides settings.liquidGlass,
        LocalGlassMotion provides glassMotion,
        LocalGlassPhase provides glassPhaseFn,
        LocalGlassTilt provides glassTiltFn
    ) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        CameraLiveAndPreviewLayer(ui)
        CameraPreviewOverlays(ui)
        CameraTopAndStatusLayer(ui)
        if (!ui.starsMode) Column(
            modifier = Modifier.align(Alignment.BottomCenter).widthIn(max = ui.compactUiWidth).fillMaxWidth()
                .navigationBarsPadding()
                .background(
                    if (ui.settings.liquidGlass) Brush.verticalGradient(listOf(Color.Transparent, Color(0x66000000), Color(0x99000000)))
                    else Brush.verticalGradient(listOf(Color.Transparent, Color(0xF5111318), Color(0xFF111318)))
                )
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            CameraModeControls(ui)
            CameraDockControls(ui)
        }
        CameraDialogsAndSettings(ui)
    }
    }
}


/**
 * Split out of [CameraInterface] so no single Compose lambda captures
 * the whole camera state. The former CompositionLocalProvider content
 * lambda took 181 captured values (368 registers) and Android's dex
 * verifier rejected it at startup with a register type mismatch.
 * Sections receive one state holder and are non-skippable: the holder
 * fields are refreshed by CameraInterface on every recomposition, and
 * delegated properties below read/write the original snapshot states.
 */
@NonSkippableComposable
@Composable
private fun BoxScope.CameraLiveAndPreviewLayer(ui: CameraInterfaceUiState) {
    var captureMode by ui.captureModeState
    var cameraPlan by ui.cameraPlanState
    var selectedLens by ui.selectedLensState
    var selectedLensId by ui.selectedLensIdState
    var isFrontCamera by ui.isFrontCameraState
    var liveSettings by ui.liveSettingsState
    var proRanges by ui.proRangesState
    var activeCameraId by ui.activeCameraIdState
    var rejectedLive60Configurations by ui.rejectedLive60ConfigurationsState
    var previewOrigin by ui.previewOriginState
    val liveStatus by ui.liveStatusState
    val context = ui.context
    val scope = ui.scope
    val settings = ui.settings
    val caps = ui.caps
    val liveController = ui.liveController
    val pro = ui.pro
    val camera2Engine = ui.camera2Engine
    val zoomTargetRef = ui.zoomTargetRef
    val previewView = ui.previewView
    val previewAspect = ui.previewAspect
    fun usesPhysicalSensorsVideo(liveTargetFps: Int? = null): Boolean = ui.usesPhysicalSensorsVideo(liveTargetFps)
    fun vibrate(customMs: Long? = null) = ui.vibrate(customMs)
    val applyProParametersToActiveCamera = ui.applyProParametersToActiveCamera
    suspend fun bindCameraForLens(lens: LensType, front: Boolean = isFrontCamera, startZoom: Float = zoomTargetRef[0], cameraIdOverride: String? = null) = ui.bindCameraForLens(lens, front, startZoom, cameraIdOverride, false)
        if (captureMode == CaptureMode.LIVE) {
            val liveResolutions = LiveStreamResolution.entries.filter { it.toVideoRes() in caps.supportedResolutions }
            val supportedLiveResolutions = liveResolutions.ifEmpty { listOf(LiveStreamResolution.HD_720) }
            // 60 FPS support must be probed on the sensor the 60 FPS route will actually open
            // (the physical lens, like Video mode), not on the logical camera active at 30 FPS.
            val live60RouteId = if (!isFrontCamera && usesPhysicalSensorsVideo(60)) {
                cameraPlan.lensIds[LensType.WIDE] ?: cameraPlan.lensIds[selectedLens]
            } else {
                null
            }
            val liveFpsCameraId = live60RouteId ?: activeCameraId ?: selectedLensId
                ?: cameraPlan.lensIds[selectedLens]
            val live60ConfigurationKey = "$liveFpsCameraId:${liveSettings.resolution.name}"
            val liveSupports60Fps = remember(
                liveFpsCameraId, liveSettings.resolution, camera2Engine, rejectedLive60Configurations
            ) {
                liveFpsCameraId?.let {
                    camera2Engine.supportsFrameRate(it, liveSettings.resolution.toVideoRes(), targetFps = 60)
                } == true && live60ConfigurationKey !in rejectedLive60Configurations
            }
            LaunchedEffect(liveFpsCameraId, liveSettings.resolution, liveSettings.fps, liveSupports60Fps) {
                if (liveSettings.fps >= 60 && !liveSupports60Fps) {
                    liveSettings = liveSettings.copy(fps = 30)
                    liveController.updateSettings(liveSettings)
                }
            }
            LiveStreamScreen(
                status = liveStatus,
                settings = liveSettings,
                supportedResolutions = supportedLiveResolutions,
                supportedFps = if (liveSupports60Fps) listOf(30, 60) else listOf(30),
                onSettingsChanged = { requested ->
                    val supportsRequested60 = requested.fps < 60 || (
                        liveFpsCameraId?.let {
                        camera2Engine.supportsFrameRate(it, requested.resolution.toVideoRes(), targetFps = 60)
                        } == true &&
                            "$liveFpsCameraId:${requested.resolution.name}" !in rejectedLive60Configurations
                        )
                    val normalized = LiveStreamSettings.supported(
                        requested,
                        supportedLiveResolutions.toSet(),
                        supportsRequested60
                    )
                    val needsCameraRebind = normalized.resolution != liveSettings.resolution || normalized.fps != liveSettings.fps
                    liveSettings = normalized
                    liveController.saveSettings(normalized)
                    if (liveStatus.isRunning) liveController.updateSettings(normalized)
                    if (needsCameraRebind && captureMode == CaptureMode.LIVE) {
                        scope.launch { bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0], selectedLensId) }
                    }
                },
                cameraControls = {
                    ProHudControls(
                        pro = pro,
                        ranges = proRanges,
                        settings = settings,
                        onManualChanged = { applyProParametersToActiveCamera() },
                        onFormatChanged = { scope.launch { bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0]) } },
                        onHaptic = { vibrate(10) },
                        liveMode = true
                    )
                },
                highSpeedCameraSession = camera2Engine.currentConfig?.highSpeed == true,
                onStart = { audioPermissionGranted ->
                    val audioEnabled = liveSettings.audioEnabled &&
                        liveSettings.connectionMode == LiveConnectionMode.WIFI
                    if (audioEnabled && !audioPermissionGranted) {
                        liveController.start(liveSettings, audioPermissionGranted)
                    } else {
                        try {
                            // USB microphone capture can be switched on later by
                            // Camera Link, so the foreground service needs the
                            // microphone type whenever permission is granted.
                            LiveStreamService.start(
                                context,
                                audioEnabled || audioPermissionGranted
                            )
                            liveController.onUsbEncoderSurfaceChanged = { surface ->
                                camera2Engine.setLiveEncoderSurface(surface)
                            }
                            val (outputWidth, outputHeight) = camera2Engine.liveOutputDimensions()
                            if (liveController.start(
                                    liveSettings, audioPermissionGranted, outputWidth, outputHeight
                                )
                            ) {
                                if (liveSettings.connectionMode == LiveConnectionMode.WIFI) {
                                    camera2Engine.setLiveFrameSink(liveController::onCameraFrame)
                                }
                            } else {
                                LiveStreamService.stop(context)
                            }
                        } catch (error: Exception) {
                            LiveStreamService.stop(context)
                            liveController.reportCameraError(error.localizedMessage ?: tr("Could not start the live service"))
                        }
                    }
                },
                onStop = {
                    NfcLiveShare.disarm()
                    camera2Engine.setLiveFrameSink(null)
                    liveController.stop()
                    LiveStreamService.stop(context)
                },
                onCreateShareLink = { liveController.createShareLink() },
                modifier = Modifier.align(Alignment.Center).fillMaxSize().padding(top = 72.dp, bottom = 280.dp)
            )
        } else {
            // PreviewView with 120Hz visual bridge, in a fixed box with the saved aspect ratio
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val bw = maxWidth
                val bh = maxHeight
                val boxW = if (bw / bh > previewAspect) bh * previewAspect else bw
                val boxH = if (bw / bh > previewAspect) bh else bw / previewAspect
                Box(
                    modifier = Modifier
                        .requiredSize(boxW, boxH)
                        .onGloballyPositioned { previewOrigin = it.positionInParent() }
                        .clipToBounds()
                ) {
                    AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                }
            }
        }
}

/**
 * Split out of [CameraInterface] so no single Compose lambda captures
 * the whole camera state. The former CompositionLocalProvider content
 * lambda took 181 captured values (368 registers) and Android's dex
 * verifier rejected it at startup with a register type mismatch.
 * Sections receive one state holder and are non-skippable: the holder
 * fields are refreshed by CameraInterface on every recomposition, and
 * delegated properties below read/write the original snapshot states.
 */
@NonSkippableComposable
@Composable
private fun BoxScope.CameraPreviewOverlays(ui: CameraInterfaceUiState) {
    var levelReferenceDegrees by ui.levelReferenceDegreesState
    var currentCamera by ui.currentCameraState
    var portraitNative by ui.portraitNativeState
    var isProcessingNight by ui.isProcessingNightState
    var nightProcessing by ui.nightProcessingState
    var nightShot by ui.nightShotState
    var nightTotal by ui.nightTotalState
    var qrHit by ui.qrHitState
    var qrShown by ui.qrShownState
    var qrDialogText by ui.qrDialogTextState
    var captureMode by ui.captureModeState
    var activePortraitAperture by ui.activePortraitApertureState
    var portraitSubjectNorm by ui.portraitSubjectNormState
    var peakingPoints by ui.peakingPointsState
    var camera2Active by ui.camera2ActiveState
    var camera2Texture by ui.camera2TextureState
    var camera2Surface by ui.camera2SurfaceState
    var camera2LogSurface by ui.camera2LogSurfaceState
    var camera2PreviewGeneration by ui.camera2PreviewGenerationState
    var cameraError by ui.cameraErrorState
    var isSwitchingLens by ui.isSwitchingLensState
    var dualActive by ui.dualActiveState
    var previewOrigin by ui.previewOriginState
    var focusPosition by ui.focusPositionState
    var focusMarkerVisible by ui.focusMarkerVisibleState
    var focusMarkerSuccess by ui.focusMarkerSuccessState
    val rollDegrees = ui.rollDegrees
    val compactUiWidth = ui.compactUiWidth
    val uiRotationDegrees = ui.uiRotationDegrees
    val lifecycleOwner = ui.lifecycleOwner
    val settings = ui.settings
    val camera2ViewHolder = ui.camera2ViewHolder
    val caps = ui.caps
    val pro = ui.pro
    val zoomTargetRef = ui.zoomTargetRef
    val previewView = ui.previewView
    val starsMode = ui.starsMode
    val previewAspect = ui.previewAspect
    val evAppliedRef = ui.evAppliedRef
    val userZoom = ui.userZoom
    val onZoomGestureFinished = ui.onZoomGestureFinished
    val evBounds = ui.evBounds
    val applyEvOnly = ui.applyEvOnly
    val setExposure = ui.setExposure
    val nudgeExposure = ui.nudgeExposure
    val focusAt = ui.focusAt
        // While a special Camera2 mode binds, cover the stale CameraX
        // preview underneath, but keep the new Camera2 preview itself on
        // top: covering it too made a successful bind look black until the
        // whole bind returned. The error cover below stays on top so a
        // failed session never presents its last frame as live.
        if (captureMode != CaptureMode.LIVE && !starsMode && isSwitchingLens &&
            Camera2PreviewLifecycle.needsFreshPreview(captureMode, settings.videoColorProfile)
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        }

        // Direct Camera2/OpenGL preview for independently exposed physical
        // sensors (Photo and Video). Special modes compose it from the mode
        // itself, before camera2Active flips in startCamera2, so the
        // SurfaceTexture/Surface callback can fire before the bind waits
        // for it instead of depending on that mid-bind state toggle.
        if (Camera2PreviewLifecycle.previewExpected(
                mode = captureMode,
                videoColorProfile = settings.videoColorProfile,
                camera2Active = camera2Active,
                dualActive = dualActive,
                starsMode = starsMode
            )
        ) {
            BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
                val w = maxWidth
                val h = maxHeight
                val cw = if (w / h > previewAspect) h * previewAspect else w
                val ch = if (w / h > previewAspect) h else w / previewAspect
                val previewGeneration = camera2PreviewGeneration
                if (captureMode == CaptureMode.VIDEO &&
                    settings.videoColorProfile == VideoColorProfile.LOG10 && !dualActive
                ) {
                    key(previewGeneration) {
                    AndroidView(
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                setZOrderMediaOverlay(true)
                                holder.setFormat(PixelFormat.RGBA_1010102)
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) {
                                        if (ui.camera2PreviewGenerationState.intValue == previewGeneration) {
                                            ui.camera2LogSurfaceState.value = holder.surface
                                        }
                                    }
                                    override fun surfaceChanged(
                                        holder: SurfaceHolder, format: Int, width: Int, height: Int
                                    ) {
                                        if (ui.camera2PreviewGenerationState.intValue == previewGeneration) {
                                            ui.camera2LogSurfaceState.value = holder.surface
                                        }
                                    }
                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        if (ui.camera2LogSurfaceState.value === holder.surface) {
                                            ui.camera2LogSurfaceState.value = null
                                        }
                                    }
                                })
                            }
                        },
                        modifier = Modifier.requiredSize(cw, ch),
                        onRelease = { view ->
                            if (ui.camera2LogSurfaceState.value === view.holder.surface) {
                                ui.camera2LogSurfaceState.value = null
                            }
                        }
                    )
                    }
                } else key(previewGeneration) { AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            camera2ViewHolder[0] = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    if (ui.camera2PreviewGenerationState.intValue != previewGeneration) return
                                    if (ui.camera2TextureState.value !== st) {
                                        // A Surface wrapper belongs to exactly
                                        // one SurfaceTexture; never reuse the
                                        // previous generation's wrapper.
                                        try { ui.camera2SurfaceState.value?.release() } catch (_: Exception) {}
                                        ui.camera2SurfaceState.value = null
                                    }
                                    ui.camera2TextureState.value = st
                                }
                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                    // Keep the buffer aspect equal to the view aspect, whatever order things happen in
                                    if (width > 0 && height > 0) {
                                        try { st.setDefaultBufferSize(1080, ((1080f * height / width).toInt() / 2) * 2) } catch (_: Exception) {}
                                    }
                                }
                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    if (ui.camera2TextureState.value === st) {
                                        try { ui.camera2SurfaceState.value?.release() } catch (_: Exception) {}
                                        ui.camera2TextureState.value = null
                                        ui.camera2SurfaceState.value = null
                                    }
                                    return true
                                }
                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier.requiredSize(cw, ch),
                    onRelease = { view ->
                        if (camera2ViewHolder[0] === view) camera2ViewHolder[0] = null
                    }
                ) }
            }
        }

        // After a failed bind, never present the last frame as live.
        if (captureMode != CaptureMode.LIVE && !starsMode && cameraError != null) {
            Box(Modifier.fillMaxSize().background(Color.Black))
        }

        qrDialogText?.let { text ->
            QrActionsDialog(text = text, onDismiss = { qrDialogText = null; qrHit = null })
        }

        // PRO mode: histogram / zebra / focus peaking and a live vignette preview
        if (captureMode == CaptureMode.PRO) {
            ProAnalysisOverlay(
                previewView = previewView,
                camera2View = { camera2ViewHolder[0] },
                origin = previewOrigin,
                pro = pro
            )
            if (pro.vignette > 0.001f) {
                Canvas(Modifier.fillMaxSize()) {
                    val r = sqrt(size.width * size.width + size.height * size.height) / 2f
                    drawRect(
                        Brush.radialGradient(
                            0f to Color.Transparent,
                            0.45f to Color.Transparent,
                            1f to Color.Black.copy(alpha = (pro.vignette * 0.85f).coerceIn(0f, 1f)),
                            center = Offset(size.width / 2f, size.height / 2f),
                            radius = r
                        )
                    )
                }
            }
        }

        // Real-time Focus Peaking overlay (Macro mode)
        // The points change with every analysed frame: read them only in the draw phase.
        if (captureMode == CaptureMode.MACRO && settings.macroFocusPeaking) {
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

        // Portrait visual preview
        if (captureMode == CaptureMode.PORTRAIT) {
            PortraitLiveBokeh(
                previewView = previewView,
                origin = previewOrigin,
                subjectNorm = portraitSubjectNorm,
                aperture = activePortraitAperture,
                blurStrength = settings.portraitBlurStrength,
                lifecycleOwner = lifecycleOwner,
                nativePortrait = portraitNative
            )
        }

        // Night mode: burst / processing progress
        if (isProcessingNight) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Surface(
                    color = Color(0xD91B1B22),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            if (nightProcessing) (if (captureMode == CaptureMode.NIGHT) tr("Processing night shot…") else tr("Processing…"))
                            else tr("Hold still… {0}/{1}", nightShot, nightTotal),
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (nightProcessing) {
                            LinearProgressIndicator(modifier = Modifier.width(150.dp))
                        } else {
                            LinearProgressIndicator(
                                progress = nightShot / nightTotal.coerceAtLeast(1).toFloat(),
                                modifier = Modifier.width(150.dp)
                            )
                        }
                    }
                }
            }
        }

        // Composition grid
        if (captureMode != CaptureMode.LIVE && !starsMode) {
            CompositionGridOverlay(gridStyle = settings.gridStyle, previewAspect = previewAspect)
        }

        // Gyroscope horizon level
        if (settings.horizonLevelEnabled && captureMode != CaptureMode.LIVE && !starsMode) {
            HorizonLevelOverlay(
                rollDegrees = rollDegrees,
                orientationDegrees = levelReferenceDegrees
            )
        }

        // Top/bottom gradient
        if (captureMode != CaptureMode.LIVE && !starsMode) {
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
        }

        // Touch gestures: tap-to-focus, pinch-to-zoom and exposure
        if (captureMode != CaptureMode.LIVE && !starsMode) {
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
                                            val evPerPixel = (hi - lo) / (size.height * 0.5f)
                                            nudgeExposure((lastY - change.position.y) * evPerPixel)
                                        }
                                        lastY = change.position.y
                                        change.consume()
                                    }
                                }
                            }
                        } while (event.changes.any { it.pressed })

                        if (multiTouch) onZoomGestureFinished()
                        if (evDragging) settings.save()
                        val y = down.position.y
                        val inPreviewArea = y > 116.dp.toPx() && y < size.height - 260.dp.toPx()
                        if (isTap && !multiTouch && inPreviewArea) focusAt(down.position)
                    }
                }
            )
        }

        // QR code button. It must sit ABOVE the touch-gesture layer: that layer covers the whole screen and
        // would otherwise take every tap (tap-to-focus) before the button could see it.
        if (settings.qrScan && captureMode == CaptureMode.PHOTO) {
            QrDetectionLayer(
                hit = qrShown,
                visible = qrHit != null && qrDialogText == null,
                previewAspect = previewAspect,
                onClick = { qrShown?.let { qrDialogText = it.text } }
            )
        }

        // Quick EV slider on the side
        if (captureMode != CaptureMode.LIVE && !starsMode && settings.showEvHud && caps.evMax > caps.evMin) {
            val (evLo, evHi) = evBounds()
            QuickEvSideHud(
                evValue = settings.evCompensation,
                minEv = evLo,
                maxEv = evHi,
                rotationDeg = uiRotationDegrees,
                onEvChange = { newEv ->
                    setExposure(newEv.coerceIn(evLo, evHi))
                },
                onEvFinished = {
                    // Always send the final value, even if it was below the update threshold.
                    evAppliedRef[0] = settings.evCompensation
                    applyEvOnly()
                    settings.save()
                },
                modifier = Modifier
                    .align(Alignment.Center)
                    .offset(x = compactUiWidth / 2f - 40.dp)
            )
        }

        // Autofocus ring on touch
        if (captureMode != CaptureMode.LIVE && !starsMode && focusMarkerVisible && focusPosition != null) {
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
}

/**
 * Split out of [CameraInterface] so no single Compose lambda captures
 * the whole camera state. The former CompositionLocalProvider content
 * lambda took 181 captured values (368 registers) and Android's dex
 * verifier rejected it at startup with a register type mismatch.
 * Sections receive one state holder and are non-skippable: the holder
 * fields are refreshed by CameraInterface on every recomposition, and
 * delegated properties below read/write the original snapshot states.
 */
@NonSkippableComposable
@Composable
private fun BoxScope.CameraTopAndStatusLayer(ui: CameraInterfaceUiState) {
    var currentCamera by ui.currentCameraState
    var imageCapture by ui.imageCaptureState
    var isRecording by ui.isRecordingState
    var recordingStartTime by ui.recordingStartTimeState
    var nightSource by ui.nightSourceState
    var showPhotoProcessingDetails by ui.showPhotoProcessingDetailsState
    var shutterTick by ui.shutterTickState
    var countdownRemaining by ui.countdownRemainingState
    var activeVideoRes by ui.activeVideoResState
    var captureMode by ui.captureModeState
    var activePortraitAperture by ui.activePortraitApertureState
    var macroManualFocusEnabled by ui.macroManualFocusEnabledState
    var cameraPlan by ui.cameraPlanState
    var isFrontCamera by ui.isFrontCameraState
    var isFlashOn by ui.isFlashOnState
    var activeHasFlash by ui.activeHasFlashState
    var showSettings by ui.showSettingsState
    var showModesPage by ui.showModesPageState
    var isSwitchingLens by ui.isSwitchingLensState
    var activeFpsLabel by ui.activeFpsLabelState
    var camera2Active by ui.camera2ActiveState
    var dualActive by ui.dualActiveState
    var timelapseFrames by ui.timelapseFramesState
    var timelapseElapsedSeconds by ui.timelapseElapsedSecondsState
    var slowNativeForActiveLens by ui.slowNativeForActiveLensState
    var isActivelyZooming by ui.isActivelyZoomingState
    val photoProcessing by ui.photoProcessingState
    val zoomDisplayState = ui.zoomDisplayState
    val context = ui.context
    val compactUiWidth = ui.compactUiWidth
    val uiRotationDegrees = ui.uiRotationDegrees
    val settings = ui.settings
    val photosphereSession = ui.photosphereSession
    val caps = ui.caps
    val availableModes = ui.availableModes
    val pro = ui.pro
    val camera2Engine = ui.camera2Engine
    val dualEngine = ui.dualEngine
    val starsMode = ui.starsMode
    fun vibrate(customMs: Long? = null) = ui.vibrate(customMs)
    val cancelCountdown = ui.cancelCountdown
    val finishPhotosphere = ui.finishPhotosphere
    val capturePhotosphereFrame = ui.capturePhotosphereFrame
    val requestCaptureMode = ui.requestCaptureMode
    val cancelPhotosphere = ui.cancelPhotosphere
        // Capture feedback: shutter blink + lens-switch veil
        ShutterBlink(tick = shutterTick)
        AnimatedVisibility(
            // Adaptive pair change: no veil/dimming/loading over
            // preview or controls; hold frame + gain/crossfade only.
            visible = isSwitchingLens && !ui.adaptiveActiveState.value,
            enter = fadeIn(tween(140)),
            exit = fadeOut(tween(320))
        ) { Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.30f))) }

        // Material top bar (suspended in Stars mode)
        if (!starsMode) Row(
            // Buttons sit in the black band above the preview; the mode info replaces the old "Camera" title
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = compactUiWidth).fillMaxWidth()
                .statusBarsPadding().padding(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 0.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AnimatedContent(
                    targetState = when (captureMode) {
                            CaptureMode.VIDEO -> "${tr("VIDEO")} • ${settings.videoAspectRatio.label} • ${activeVideoRes.label} • $activeFpsLabel • ${settings.videoCodec.label}"
                            CaptureMode.HORIZON_LOCK -> "${tr("HORIZON LOCK")} • ${activeVideoRes.label} • $activeFpsLabel"
                            CaptureMode.DUAL_RECORDING -> "${tr("DUAL")} • ${activeVideoRes.label} • $activeFpsLabel"
                            CaptureMode.LIVE -> tr("LIVE")
                            CaptureMode.PORTRAIT -> String.format(Locale.US, "%s • f/%.1f • %s", tr("PORTRAIT"), activePortraitAperture, settings.portraitLighting.label)
                            CaptureMode.MACRO -> "${tr("MACRO")} • ${if (macroManualFocusEnabled) tr("Manual Focus") else tr("Close-up AF")}"
                            CaptureMode.NIGHT -> "${tr("NIGHT")} • ${nightSource?.label ?: tr("Auto")}"
                            CaptureMode.PRO -> "${tr("PRO")} • ${if (pro.manualExposure) "ISO ${pro.iso}" else tr("Auto")} • ${settings.photoAspectRatio.label}"
                            CaptureMode.PHOTO -> "${tr("PHOTO")} • ${settings.photoAspectRatio.label} • JPEG ${settings.jpegQuality}%"
                            CaptureMode.SQUARE -> "${tr("SQUARE")} • 1:1 • JPEG ${settings.jpegQuality}%"
                            CaptureMode.HDR -> "${tr("HDR")} • 3 ${tr("exposures")}"
                            CaptureMode.BURST -> "${tr("BURST")} • ${settings.burstLength.count} ${tr("photos")}"
                            CaptureMode.LONG_EXPOSURE -> "${tr("LONG EXPOSURE")} • ${settings.longExposureStyle.label} • ${settings.longExposureLength.frames} ${tr("frames")}"
                            CaptureMode.DOCUMENT -> "${tr("DOCUMENT")} • ${if (settings.documentColor) tr("Color scan") else tr("Black & white scan")}"
                            CaptureMode.STARS -> tr("STARS")
                            CaptureMode.PHOTOSPHERE -> tr("PHOTOSPHERE 360")
                            CaptureMode.SLOW_MOTION -> "${tr("SLOW MOTION")} • ${settings.slowMotionRate.label} • $activeFpsLabel • ${if (slowNativeForActiveLens) tr("Native") else tr("Interpolated")}"
                            CaptureMode.CINEMATIC -> "${tr("CINEMATIC")} • ${activeVideoRes.label} • $activeFpsLabel"
                            CaptureMode.TIMELAPSE -> if (settings.timelapseStyle == TimelapseStyle.HYPERLAPSE) {
                                "${tr("HYPERLAPSE")} • ${settings.hyperlapseSpeed.label} • ${activeVideoRes.label} • 30 FPS"
                            } else {
                                "${tr("TIMELAPSE")} • ${settings.timelapseInterval.label} • ${activeVideoRes.label} • 30 FPS"
                            }
                        },
                    transitionSpec = {
                        (slideInVertically(tween(260, easing = FastOutSlowInEasing)) { it } + fadeIn(tween(260))) togetherWith
                            (slideOutVertically(tween(200)) { -it } + fadeOut(tween(160)))
                    },
                    label = "modeSubtitle"
                ) { subtitle ->
                    Text(
                        text = subtitle,
                        color = Color.White.copy(alpha = 0.92f),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2
                    )
                }
                if (PhotoTimer.effectiveSeconds(captureMode, settings.timerSeconds) > 0 && !starsMode) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(Icons.Rounded.Timer, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(11.dp).rotate(uiRotationDegrees))
                            Text("${PhotoTimer.normalize(settings.timerSeconds)}s", color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (caps.hasFlash || isFrontCamera) RoundIconButton(
                    icon = if (isFlashOn) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                    description = if (isFlashOn) tr("Turn flash off") else tr("Turn flash on"),
                    selected = isFlashOn,
                    rotationDeg = uiRotationDegrees,
                    onClick = {
                        if (isFrontCamera) {
                            // Front camera: artificial flash made by the screen, photos only
                            if (!FlashPolicy.screenFlash(captureMode)) {
                                Toast.makeText(context, tr("Flash not available on the front camera"), Toast.LENGTH_SHORT).show()
                            } else {
                                isFlashOn = !isFlashOn
                                vibrate(14)
                            }
                        } else if (activeHasFlash == false && !isFlashOn) {
                            // This lens has no LED (common for ultra-wide/tele): say so
                            // instead of toggling a flash that can never fire.
                            Toast.makeText(context, tr("Flash not available on this lens"), Toast.LENGTH_SHORT).show()
                        } else {
                            isFlashOn = !isFlashOn
                            if (captureMode.isVideoLike || captureMode == CaptureMode.LIVE || captureMode == CaptureMode.MACRO) {
                                if (captureMode == CaptureMode.DUAL_RECORDING && dualActive) dualEngine.setTorch(isFlashOn)
                                else if (camera2Active) camera2Engine.setTorch(isFlashOn)
                                else try { currentCamera?.cameraControl?.enableTorch(isFlashOn) } catch (_: Exception) {}
                            } else {
                                imageCapture?.flashMode = if (isFlashOn && FlashPolicy.singleFrameFlash(captureMode)) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
                            }
                            vibrate(14)
                        }
                    }
                )
                RoundIconButton(
                    icon = Icons.Rounded.Settings,
                    description = tr("Settings"),
                    rotationDeg = uiRotationDegrees,
                    onClick = { showSettings = true; vibrate(12) }
                )
            }
        }

        if ((photoProcessing.pendingPhotos > 0 ||
                photoProcessing.slowMotionJobs > 0 ||
                photoProcessing.cinematicJobs > 0 ||
                photoProcessing.cinematicError != null) && !showSettings) {
            Surface(
                modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 54.dp)
                    .clickable { showPhotoProcessingDetails = true },
                color = Color(0xD91B1B22),
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val progress = photoProcessing.progress
                        ?: if (photoProcessing.cinematicJobs > 0) {
                            photoProcessing.cinematicPercent / 100f
                        } else if (photoProcessing.slowMotionJobs > 0) {
                            photoProcessing.slowMotionPercent / 100f
                        } else {
                            null
                        }
                    if (photoProcessing.cinematicError != null &&
                        photoProcessing.cinematicJobs == 0 &&
                        photoProcessing.pendingPhotos == 0 &&
                        photoProcessing.slowMotionJobs == 0
                    ) {
                        // Failed render stays visible until retried:
                        // it used to vanish at 0% with only a
                        // low-importance notification.
                        Text(
                            text = "!",
                            color = Color(0xFFFFB4AB),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    } else if (progress != null) {
                        CircularProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    }
                    Text(
                        text = when {
                            photoProcessing.pendingPhotos > 0 ->
                                tr(if (photoProcessing.active) "Photo processing" else "Photo queued") +
                                    if (photoProcessing.pendingPhotos > 1) {
                                        " · ${photoProcessing.pendingPhotos}"
                                    } else {
                                        ""
                                    }
                            photoProcessing.cinematicJobs > 0 ->
                                tr("Rendering Cinematic video") +
                                    " · ${photoProcessing.cinematicPercent}%"
                            photoProcessing.cinematicError != null ->
                                tr("Cinematic render failed. Tap to retry")
                            else -> tr("Interpolating slow motion") +
                                " · ${photoProcessing.slowMotionPercent}%"
                        },
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (showPhotoProcessingDetails) {
            AlertDialog(
                onDismissRequest = { showPhotoProcessingDetails = false },
                title = { Text(tr("Photo processing")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(tr(photoProcessing.stage.ifBlank { "Preparing photo" }))
                        val progress = photoProcessing.progress
                        if (progress != null) {
                            Text(tr("Tile {0}/{1}", photoProcessing.completedUnits, photoProcessing.totalUnits))
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        val waiting = (photoProcessing.pendingPhotos - if (photoProcessing.active) 1 else 0).coerceAtLeast(0)
                        if (waiting > 0) Text(tr("Photos waiting: {0}", waiting))
                        if (photoProcessing.slowMotionJobs > 0) {
                            Text(
                                tr("Interpolating slow motion") +
                                    " · ${photoProcessing.slowMotionPercent}%"
                            )
                            LinearProgressIndicator(
                                progress = { photoProcessing.slowMotionPercent / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (photoProcessing.cinematicJobs > 0) {
                            Text(
                                tr("Rendering Cinematic video") +
                                    " · ${photoProcessing.cinematicPercent}%"
                            )
                            LinearProgressIndicator(
                                progress = { photoProcessing.cinematicPercent / 100f },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (photoProcessing.cinematicError != null) {
                            Text(
                                tr("Cinematic render failed") + ": " +
                                    photoProcessing.cinematicError
                            )
                            Text(tr("The sharp original is saved in Gallery"))
                            TextButton(
                                onClick = {
                                    showPhotoProcessingDetails = false
                                    CinematicRenderService.retryLast(
                                        context, settings.cinematicBlurIntensity
                                    )
                                }
                            ) {
                                Text(tr("Retry Cinematic render"))
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showPhotoProcessingDetails = false }) { Text(tr("Close")) }
                }
            )
        }

        // Recording elapsed time, ticking in every video mode. It was
        // lost when the UI split into sections: recordingStartTime was
        // never passed through the state holder to this layer.
        var recordingElapsedSeconds by remember { mutableLongStateOf(0L) }
        LaunchedEffect(isRecording, recordingStartTime) {
            if (!isRecording || recordingStartTime <= 0L) {
                recordingElapsedSeconds = 0L
                return@LaunchedEffect
            }
            while (true) {
                recordingElapsedSeconds =
                    ((System.currentTimeMillis() - recordingStartTime) / 1000L)
                        .coerceAtLeast(0L)
                delay(200L)
            }
        }

        // Blinking REC badge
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
                    Text(
                        if (captureMode == CaptureMode.TIMELAPSE) {
                            "${tr("TIMELAPSE")} • ${TimelapseMath.formatDuration(timelapseElapsedSeconds)} • " +
                                tr("{0} frames", timelapseFrames) + " • " +
                                TimelapseMath.formatDuration(
                                    TimelapseMath.outputDurationSeconds(timelapseFrames).toLong()
                                )
                        } else {
                            "${tr("REC")} • " +
                                TimelapseMath.formatDuration(recordingElapsedSeconds) +
                                " • ${activeVideoRes.label} • $activeFpsLabel"
                        },
                        color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // Central countdown timer (self-timer): tap it, or press the shutter
        // again, to cancel.
        if (countdownRemaining > 0) {
            Column(
                modifier = Modifier.align(Alignment.Center),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
            Surface(
                modifier = Modifier.clickable {
                    cancelCountdown()
                    vibrate(14)
                },
                color = Color(0xCC111318),
                shape = CircleShape,
                border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
            ) {
                Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
                    AnimatedContent(
                        targetState = countdownRemaining,
                        transitionSpec = {
                            (scaleIn(initialScale = 1.7f, animationSpec = tween(260)) + fadeIn(tween(200))) togetherWith
                                (scaleOut(targetScale = 0.5f, animationSpec = tween(220)) + fadeOut(tween(180)))
                        },
                        label = "countdown"
                    ) { n ->
                        Text(
                            text = "$n",
                            color = Color.White,
                            fontSize = 42.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
            Surface(
                modifier = Modifier.clickable {
                    cancelCountdown()
                    vibrate(14)
                },
                color = Color(0xCC111318),
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f))
            ) {
                Text(
                    text = tr("Tap to cancel"),
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
            }
        } else {
            val showBadge = when (settings.zoomBadgeMode) {
                ZoomBadgeMode.ALWAYS -> true
                ZoomBadgeMode.WHILE_ZOOMING -> isActivelyZooming
                ZoomBadgeMode.HIDDEN -> false
            }
            if (showBadge && captureMode != CaptureMode.LIVE && !starsMode) {
                ZoomIndicatorBadge(
                    zoomState = zoomDisplayState,
                    modifier = Modifier.align(Alignment.Center).padding(top = 68.dp)
                )
            }
        }

        // Stars overlay over the live preview (no sky background).
        if (starsMode) {
            val mainLens = cameraPlan.lenses.firstOrNull { it.type == LensType.WIDE }
            val sensorSize = remember(cameraPlan) {
                try {
                    val cm = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                    val id = cameraPlan.lensIds[LensType.WIDE] ?: cameraPlan.logicalId
                    id?.let {
                        cm.getCameraCharacteristics(it)
                            .get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                    }
                } catch (_: Exception) { null }
            }
            StarsOverlay(
                focalMm = mainLens?.focalLength ?: 0f,
                sensorWidthMm = sensorSize?.width ?: 0f,
                sensorHeightMm = sensorSize?.height ?: 0f,
                streamAspect = 0.75f
            )
            // Immersive system bars only while in Stars; restored on leaving.
            DisposableEffect(Unit) {
                val window = (context as? android.app.Activity)?.window
                val controller = window?.let {
                    androidx.core.view.WindowCompat.getInsetsController(it, it.decorView)
                }
                controller?.systemBarsBehavior =
                    androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
                onDispose { controller?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars()) }
            }
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .navigationBarsPadding().padding(bottom = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                ModeSelector(
                    modes = availableModes,
                    selectedMode = captureMode,
                    rotationDeg = uiRotationDegrees,
                    onModeSelected = { requestCaptureMode(it) },
                    onOpenModes = { showModesPage = true }
                )
            }
        }

        if (captureMode == CaptureMode.PHOTOSPHERE) {
            PhotosphereOverlay(
                session = photosphereSession,
                onCapture = { capturePhotosphereFrame(it) },
                onFinish = { finishPhotosphere() },
                onCancel = { cancelPhotosphere() }
            )
        }
        photosphereSession.resultUri?.let { uri ->
            PhotosphereViewer(
                uri = uri,
                coverage = photosphereSession.resultCoverage,
                onClose = { photosphereSession.resultUri = null }
            )
        }
}

/**
 * Split out of [CameraInterface] so no single Compose lambda captures
 * the whole camera state. The former CompositionLocalProvider content
 * lambda took 181 captured values (368 registers) and Android's dex
 * verifier rejected it at startup with a register type mismatch.
 * Sections receive one state holder and are non-skippable: the holder
 * fields are refreshed by CameraInterface on every recomposition, and
 * delegated properties below read/write the original snapshot states.
 */
@NonSkippableComposable
@Composable
private fun ColumnScope.CameraModeControls(ui: CameraInterfaceUiState) {
    var currentCamera by ui.currentCameraState
    var captureMode by ui.captureModeState
    var activePortraitAperture by ui.activePortraitApertureState
    var macroManualFocusEnabled by ui.macroManualFocusEnabledState
    var macroManualFocusRatio by ui.macroManualFocusRatioState
    var cameraPlan by ui.cameraPlanState
    var selectedLens by ui.selectedLensState
    var isFrontCamera by ui.isFrontCameraState
    var isFlashOn by ui.isFlashOnState
    var proRanges by ui.proRangesState
    var timelapseRecording by ui.timelapseRecordingState
    var timelapseFrames by ui.timelapseFramesState
    var timelapseElapsedSeconds by ui.timelapseElapsedSecondsState
    var timelapseDimmed by ui.timelapseDimmedState
    var slowMotionRecording by ui.slowMotionRecordingState
    var cinematicStats by ui.cinematicStatsState
    val cinematicEngine = ui.cinematicEngine
    var cinematicDebugView by ui.cinematicDebugViewState
    var dualMainIsFront by ui.dualMainIsFrontState
    val horizonRollState = ui.horizonRollState
    val zoomDisplayState = ui.zoomDisplayState
    val scope = ui.scope
    val settings = ui.settings
    val caps = ui.caps
    val pro = ui.pro
    val context = ui.context
    val camera2Engine = ui.camera2Engine
    val dualEngine = ui.dualEngine
    val zoomTargetRef = ui.zoomTargetRef
    val macroLensNow = ui.macroLensNow
    val sensorZoomFactor = ui.sensorZoomFactor
    fun vibrate(customMs: Long? = null) = ui.vibrate(customMs)
    val animateZoomTo = ui.animateZoomTo
    val applyProParametersToActiveCamera = ui.applyProParametersToActiveCamera
    suspend fun bindCameraForLens(lens: LensType, front: Boolean = isFrontCamera, startZoom: Float = zoomTargetRef[0], cameraIdOverride: String? = null) = ui.bindCameraForLens(lens, front, startZoom, cameraIdOverride, false)
            // Dedicated PORTRAIT mode controls
AnimatedVisibility(
                visible = captureMode == CaptureMode.PORTRAIT,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                PortraitHudControls(
                    aperture = activePortraitAperture,
                    lenses = ui.effectiveLenses(),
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

            // Dedicated PRO mode controls
            AnimatedVisibility(
                visible = captureMode == CaptureMode.PRO,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                ProHudControls(
                    pro = pro,
                    ranges = proRanges,
                    settings = settings,
                    onManualChanged = { applyProParametersToActiveCamera() },
                    onFormatChanged = { scope.launch { bindCameraForLens(selectedLens, isFrontCamera, zoomTargetRef[0]) } },
                    onHaptic = { vibrate(10) }
                )
            }

            // Dedicated MACRO mode controls
AnimatedVisibility(
                visible = captureMode == CaptureMode.MACRO,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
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

            // Horizon Lock status / Dual swap controls
            AnimatedVisibility(
                visible = captureMode == CaptureMode.HORIZON_LOCK ||
                    captureMode == CaptureMode.DUAL_RECORDING,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (captureMode == CaptureMode.HORIZON_LOCK) {
                        Surface(
                            color = Color(0xC81B1B22),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.Landscape, null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = tr("Horizon Lock") + " • " +
                                        String.format(Locale.US, "%+.0f°", horizonRollState.floatValue),
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    if (captureMode == CaptureMode.DUAL_RECORDING) {
                        Surface(
                            modifier = Modifier.clickable {
                                // Swap fullscreen/PiP; works while recording and
                                // the recorded composite follows the preview.
                                dualMainIsFront = DualPipLayout.mainIsFrontAfterSwap(dualMainIsFront)
                                settings.dualMainFront = dualMainIsFront
                                settings.save()
                                dualEngine.mainIsFront = dualMainIsFront
                                vibrate(16)
                            },
                            color = Color(0xC81B1B22),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Rounded.SwapHoriz, null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                // Title and subtitle on two designed lines in
                                // every language, never an awkward wrap of
                                // one long sentence inside the pill.
                                Column {
                                    Text(
                                        text = tr("Swap cameras"),
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (dualMainIsFront) tr("Front fullscreen")
                                            else tr("Rear fullscreen"),
                                        color = Color.White.copy(alpha = 0.72f),
                                        fontSize = 11.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Timelapse controls: interval before recording, live counters
            // (real elapsed, frames saved, resulting video duration) and a
            // dim-screen button for long sessions.
            AnimatedVisibility(
                visible = captureMode == CaptureMode.TIMELAPSE,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TimelapseStyle.entries.forEach { style ->
                            val selected = settings.timelapseStyle == style
                            Surface(
                                modifier = Modifier.clickable(enabled = !timelapseRecording) {
                                    settings.timelapseStyle = style
                                    settings.save()
                                    vibrate(12)
                                },
                                color = if (selected) MaterialTheme.colorScheme.primary
                                    else Color(0xC81B1B22),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                            ) {
                                Text(
                                    text = style.label,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (settings.timelapseStyle == TimelapseStyle.HYPERLAPSE) {
                            HyperlapseSpeed.entries.forEach { speed ->
                                val selected = settings.hyperlapseSpeed == speed
                                Surface(
                                    modifier = Modifier.clickable(enabled = !timelapseRecording) {
                                        settings.hyperlapseSpeed = speed
                                        settings.save()
                                        vibrate(12)
                                    },
                                    color = if (selected) MaterialTheme.colorScheme.primary
                                        else Color(0xC81B1B22),
                                    shape = RoundedCornerShape(50),
                                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                                ) {
                                    Text(
                                        text = speed.label,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                    )
                                }
                            }
                        } else TimelapseInterval.entries.forEach { interval ->
                            val selected = settings.timelapseInterval == interval
                            Surface(
                                modifier = Modifier.clickable(enabled = !timelapseRecording) {
                                    settings.timelapseInterval = interval
                                    settings.save()
                                    vibrate(12)
                                },
                                color = if (selected) MaterialTheme.colorScheme.primary
                                    else Color(0xC81B1B22),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                            ) {
                                Text(
                                    text = interval.label,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (timelapseRecording) {
                                tr("Elapsed {0}", TimelapseMath.formatDuration(timelapseElapsedSeconds)) +
                                    " • " + tr("{0} frames", timelapseFrames) +
                                    " • " + tr(
                                        "Video {0}",
                                        TimelapseMath.formatDuration(
                                            TimelapseMath.outputDurationSeconds(timelapseFrames).toLong()
                                        )
                                    )
                            } else if (settings.timelapseStyle == TimelapseStyle.HYPERLAPSE) {
                                tr("30 fps MP4, no audio") + " • " +
                                    tr("Gyro stabilization, 12% crop")
                            } else {
                                tr("30 fps MP4, no audio") + " • " +
                                    settings.timelapseCodec.label + " • " +
                                    settings.timelapseMaxDuration.label
                            },
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (timelapseRecording) {
                            Surface(
                                modifier = Modifier.clickable { timelapseDimmed = true },
                                color = Color(0xC81B1B22),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                            ) {
                                Text(
                                    text = tr("Dim screen"),
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Slow motion controls: rate chips and the honest Native /
            // Interpolated label for the selected rate on this phone.
            AnimatedVisibility(
                visible = captureMode == CaptureMode.SLOW_MOTION,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SlowMotionRate.entries.forEach { rate ->
                            val selected = settings.slowMotionRate == rate
                            Surface(
                                modifier = Modifier.clickable(enabled = !slowMotionRecording) {
                                    settings.slowMotionRate = rate
                                    settings.save()
                                    vibrate(12)
                                },
                                color = if (selected) MaterialTheme.colorScheme.primary
                                    else Color(0xC81B1B22),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
                            ) {
                                Text(
                                    text = rate.label + " • " + rate.slowFactor + "x",
                                    color = if (selected) MaterialTheme.colorScheme.onPrimary else Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = tr(
                            if (caps.nativeSlowMotion(settings.slowMotionRate)) {
                                "Native {0} fps, played at 30 fps, no audio"
                            } else {
                                "Interpolated {0} fps, played at 30 fps, no audio"
                            },
                            settings.slowMotionRate.fps
                        ),
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Cinematic controls. Release HUD shows only subject/effect
            // state; timing metrics and mask views are debug-build only.
            AnimatedVisibility(
                visible = captureMode == CaptureMode.CINEMATIC,
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                // Compact designed panel: bounded width so it never
                // covers the EV rail or zoom controls, one short row
                // per control, labels ellipsize instead of pushing
                // the slider off-screen in long languages.
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(0.dp),
                    modifier = Modifier
                        .widthIn(max = 330.dp)
                        .fillMaxWidth()
                        .background(Color(0xCC1B1B22), RoundedCornerShape(18.dp))
                        .border(
                            BorderStroke(
                                1.dp, Color.White.copy(alpha = 0.14f)
                            ),
                            RoundedCornerShape(18.dp)
                        )
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().height(38.dp)
                    ) {
                        Text(
                            text = tr("Default Aperture"),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Slider(
                            value = settings.cinematicBlurIntensity,
                            onValueChange = {
                                settings.cinematicBlurIntensity = it
                                settings.cinematicAperture =
                                    CinematicRedesign.intensityToAperture(it)
                                camera2Engine.setCinematic(
                                    true, it, settings.cinematicPreviewEffect
                                )
                            },
                            onValueChangeFinished = { settings.save() },
                            valueRange = 0f..1f,
                            modifier = Modifier.width(128.dp).height(30.dp)
                        )
                        Text(
                            text = String.format(Locale.US, "f/%.1f", settings.cinematicAperture),
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().height(40.dp)
                    ) {
                        Text(
                            text = tr("Preview effect"),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = settings.cinematicPreviewEffect,
                            onCheckedChange = {
                                settings.cinematicPreviewEffect = it
                                settings.save()
                                cinematicEngine.previewEffectEnabled = it
                                camera2Engine.setCinematic(
                                    true, settings.cinematicBlurIntensity, it
                                )
                            }
                        )
                    }
                    val cinematicStatus = when {
                        cinematicStats.modelState ==
                            PersonSegmenter.State.DOWNLOADING ->
                            tr("Downloading preview model...") +
                                if (cinematicStats.modelDownloadPercent in 0..100) {
                                    " ${cinematicStats.modelDownloadPercent}%"
                                } else {
                                    ""
                                }
                        cinematicStats.renderModelState ==
                            PersonSegmenter.State.DOWNLOADING ->
                            tr("Downloading Cinematic model…") +
                                if (cinematicStats.renderModelDownloadPercent in 0..100) {
                                    " ${cinematicStats.renderModelDownloadPercent}%"
                                } else {
                                    ""
                                }
                        cinematicStats.depthState ==
                            CinematicDepth.State.DOWNLOADING ->
                            tr("Downloading Cinematic model…") +
                                if (cinematicStats.depthDownloadPercent in 0..100) {
                                    " ${cinematicStats.depthDownloadPercent}%"
                                } else {
                                    ""
                                }
                        cinematicStats.modelState ==
                            PersonSegmenter.State.FAILED ||
                            cinematicStats.renderModelState ==
                            PersonSegmenter.State.FAILED ->
                            tr("Cinematic model could not be downloaded")
                        !settings.cinematicPreviewEffect ->
                            tr("Effect applied after recording")
                        cinematicStats.maskUpdatesPerSec <= 0f ->
                            tr("Finding the subject...")
                        !cinematicStats.subjectPresent ->
                            tr("No subject")
                        cinematicStats.maskStale ->
                            tr("Effect applied after recording")
                        else -> null
                    }
                    if (cinematicStatus != null) {
                        Text(
                            text = cinematicStatus,
                            color = Color.White.copy(alpha = 0.85f),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                                .padding(bottom = 4.dp)
                        )
                    }
                    if (cinematicStats.modelState ==
                        PersonSegmenter.State.FAILED ||
                        cinematicStats.renderModelState ==
                        PersonSegmenter.State.FAILED ||
                        cinematicStats.depthState ==
                        CinematicDepth.State.FAILED
                    ) {
                        TextButton(
                            onClick = { cinematicEngine.retryModelDownloads() }
                        ) {
                            Text(
                                text = tr("Retry model download"),
                                color = Color(0xFF8AB4F8),
                                fontSize = 11.sp
                            )
                        }
                    }
                    if (BuildConfig.DEBUG ||
                        settings.cinematicDebugEnabled
                    ) {
                        Text(
                            text = String.format(
                                Locale.US,
                                "preview %.1f fps frame %.1fms compose %.1fms " +
                                    "mask %.0f/s age %d ms read %.1f pre %.1f " +
                                    "infer %.1f upload %.1f %s discarded %d " +
                                    "subject %s area %.3f",
                                cinematicStats.previewFps,
                                cinematicStats.previewFrameMs,
                                cinematicStats.composeMs,
                                cinematicStats.maskUpdatesPerSec,
                                cinematicStats.maskAgeMs,
                                cinematicStats.readbackMs,
                                cinematicStats.preprocessMs,
                                cinematicStats.inferenceMs,
                                cinematicStats.uploadMs,
                                cinematicStats.delegate,
                                cinematicStats.maskDiscarded,
                                if (cinematicStats.subjectPresent) {
                                    "found"
                                } else "none",
                                cinematicStats.subjectArea
                            ),
                            color = Color.White.copy(alpha = 0.75f),
                            fontSize = 10.sp,
                            maxLines = 2
                        )
                        // Equal-weight 3x2 grid: a single intrinsic-width
                        // row squeezed the last label ("Subject") into a
                        // vertical letter column on narrow previews.
                        listOf(
                            "Off", "Mask", "Overlay", "Depth", "CoC",
                            "Subject"
                        ).chunked(3).forEachIndexed { rowIndex, labels ->
                            Row(
                                horizontalArrangement =
                                    Arrangement.spacedBy(4.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                labels.forEachIndexed { columnIndex, label ->
                                    val index = rowIndex * 3 + columnIndex
                                    TextButton(
                                        onClick = {
                                            cinematicDebugView = index
                                            settings.cinematicDebugView =
                                                index
                                            settings.cinematicDebugEnabled =
                                                true
                                            settings.save()
                                            camera2Engine
                                                .setCinematicDebugEnabled(
                                                    true
                                                )
                                            camera2Engine
                                                .setCinematicDebugView(index)
                                        },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (
                                                cinematicDebugView == index
                                            ) {
                                                Color(0xFF8AB4F8)
                                            } else {
                                                Color.White
                                            },
                                            fontSize = 11.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
}

/**
 * Split out of [CameraInterface] so no single Compose lambda captures
 * the whole camera state. The former CompositionLocalProvider content
 * lambda took 181 captured values (368 registers) and Android's dex
 * verifier rejected it at startup with a register type mismatch.
 * Sections receive one state holder and are non-skippable: the holder
 * fields are refreshed by CameraInterface on every recomposition, and
 * delegated properties below read/write the original snapshot states.
 */
@NonSkippableComposable
@Composable
private fun ColumnScope.CameraDockControls(ui: CameraInterfaceUiState) {
    var isRecording by ui.isRecordingState
    var isProcessingPortrait by ui.isProcessingPortraitState
    var isProcessingNight by ui.isProcessingNightState
    var rippleTick by ui.rippleTickState
    var shutterPressed by ui.shutterPressedState
    var flipTurns by ui.flipTurnsState
    var lastMedia by ui.lastMediaState
    var captureMode by ui.captureModeState
    var cameraPlan by ui.cameraPlanState
    var selectedLens by ui.selectedLensState
    var selectedLensId by ui.selectedLensIdState
    var isFrontCamera by ui.isFrontCameraState
    var isFlashOn by ui.isFlashOnState
    var showModesPage by ui.showModesPageState
    var dualMainIsFront by ui.dualMainIsFrontState
    val liveStatus by ui.liveStatusState
    val zoomDisplayState = ui.zoomDisplayState
    val context = ui.context
    val uiRotationDegrees = ui.uiRotationDegrees
    val scope = ui.scope
    val profile = ui.profile
    val settings = ui.settings
    val caps = ui.caps
    val availableModes = ui.availableModes
    val dualEngine = ui.dualEngine
    val zoomTargetRef = ui.zoomTargetRef
    val springCurrentLog = ui.springCurrentLog
    val springTargetLog = ui.springTargetLog
    val starsMode = ui.starsMode
    val facingSupportsVideoColorProfile = ui.facingSupportsVideoColorProfile
    val recordingActive = ui.recordingActive
    val activePhysicalFactor = ui.activePhysicalFactor
    fun vibrate(customMs: Long? = null) = ui.vibrate(customMs)
    val zoomBounds = ui.zoomBounds
    fun switchLens(targetLens: LensType, startDisplayZoom: Float = targetLens.zoomFactor, targetId: String? = null) = ui.switchLens(targetLens, startDisplayZoom, targetId)
    fun pushZoom(requested: Float, publishToUi: Boolean = true) = ui.pushZoom(requested, publishToUi)
    val userZoom = ui.userZoom
    val onZoomGestureFinished = ui.onZoomGestureFinished
    val animateZoomTo = ui.animateZoomTo
    val onLensChipClick = ui.onLensChipClick
    suspend fun bindCameraForLens(lens: LensType, front: Boolean = isFrontCamera, startZoom: Float = zoomTargetRef[0], cameraIdOverride: String? = null) = ui.bindCameraForLens(lens, front, startZoom, cameraIdOverride, false)
    val startRecording = ui.startRecording
    val triggerShutterWithOptionalTimer = ui.triggerShutterWithOptionalTimer
    val stopRecording = ui.stopRecording
    val toggleRecording = ui.toggleRecording
    val requestCaptureMode = ui.requestCaptureMode
            // Dynamic lens selector: shows as many lenses as the device actually exposes
AnimatedVisibility(
                visible = !isFrontCamera && captureMode != CaptureMode.DUAL_RECORDING &&
                    (captureMode == CaptureMode.PHOTO || captureMode.isVideoLike || captureMode == CaptureMode.LIVE),
                enter = fadeIn(tween(220)) + expandVertically(tween(280, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(160)) + shrinkVertically(tween(220))
            ) {
                val dynamicLenses = ui.effectiveLenses().ifEmpty {
                    listOf(CameraLens("0", 1.0f, tr("Main"), LensType.WIDE, 4.0f, 0f))
                }
                LensButtonsRow(
                    zoomState = zoomDisplayState,
                    lenses = dynamicLenses,
                    onLensClick = { lens ->
                        vibrate(18)
                        // Do not mark the destination as active before the camera session
                        // has actually switched. pushZoom/switchLens compare against the
                        // currently active sensor ID to decide whether a physical switch is needed.
                        onLensChipClick(lens)
                    }
                )
            }

            // Isolated logarithmic zoom slider bar (hidden in Dual: main
            // 1x only, there is no zoom to slide).
            if (captureMode != CaptureMode.DUAL_RECORDING) {
                val (zMin, zMax) = zoomBounds()
                ZoomSliderBar(
                    zoomState = zoomDisplayState,
                    zoomMin = zMin,
                    zoomMax = zMax,
                    onUserZoom = { userZoom(it) },
                    onUserZoomFinished = { onZoomGestureFinished() }
                )
            }

            // Mode selector: Photo | Portrait | Night | Video | More (Macro, ...)
            ModeSelector(
                modes = availableModes,
                selectedMode = captureMode,
                rotationDeg = uiRotationDegrees,
                onModeSelected = { requestCaptureMode(it) },
                onOpenModes = { showModesPage = true }
            )

            // Dock: gallery (left) | shutter / REC button (center) | front-rear switch (right)
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
                    .glassOr(RoundedCornerShape(50), Color(0xFF1E2025), Color.White.copy(alpha = 0.08f))
                    .padding(horizontal = 18.dp, vertical = 10.dp),
                horizontalArrangement = if (captureMode == CaptureMode.LIVE) {
                    Arrangement.spacedBy(12.dp)
                } else {
                    Arrangement.SpaceBetween
                },
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (captureMode == CaptureMode.LIVE) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(0.dp)
                    ) {
                        Text(
                            if (liveStatus.isRunning) tr("TRANSMISSION ACTIVE") else tr("TRANSMISSION STOPPED"),
                            color = if (liveStatus.isRunning) Color(0xFF76E39A) else Color.White.copy(alpha = 0.72f),
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            liveStatus.address ?: tr("No local network address"),
                            color = Color.White.copy(alpha = 0.68f),
                            fontSize = 10.sp,
                            lineHeight = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            tr("Connected viewers: {0}", liveStatus.connectedViewers),
                            color = Color.White.copy(alpha = 0.58f),
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    DockIconButton(
                        icon = Icons.Rounded.ContentCopy,
                        description = tr("Copy URL"),
                        onClick = {
                            val url = liveStatus.url
                            if (url != null) {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                clipboard?.setPrimaryClip(ClipData.newPlainText("Live stream URL", url))
                                Toast.makeText(context, tr("Copied"), Toast.LENGTH_SHORT).show()
                            } else {
                                Toast.makeText(context, tr("TRANSMISSION STOPPED"), Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                } else {
                    // Equal-weight side slots keep the shutter exactly centered even
                    // though the gallery slot (78dp with share) is wider than flip (56dp).
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    LatestMediaDockButton(
                        media = lastMedia,
                        description = tr("Gallery"),
                        rotationDeg = uiRotationDegrees,
                        onOpen = {
                            if (recordingActive()) {
                                Toast.makeText(context, tr("Stop the video before opening the gallery"), Toast.LENGTH_SHORT).show()
                            } else {
                                vibrate(12)
                                openGallery(context, lastMedia)
                            }
                        },
                        onShare = {
                            if (recordingActive()) {
                                Toast.makeText(context, tr("Stop the video before sharing"), Toast.LENGTH_SHORT).show()
                            } else {
                                shareMedia(context, lastMedia)
                            }
                        }
                    )
                    }
                }
                if (captureMode != CaptureMode.LIVE && !starsMode) {
                LaunchedEffect(shutterPressed, isRecording) {
                    if (shutterPressed && !isRecording) { delay(1500); shutterPressed = false }
                }
                val outerScale by animateFloatAsState(
                    targetValue = if (shutterPressed) 0.92f else 1f,
                    animationSpec = spring(dampingRatio = 0.6f, stiffness = 600f),
                    label = "shutterOuterScale"
                )
                val ringColor by animateColorAsState(
                    when (captureMode) {
                        CaptureMode.PORTRAIT -> Color(0xFFFFD54F)
                        CaptureMode.NIGHT -> Color(0xFF9FB8FF)
                        else -> Color.White
                    },
                    tween(260), label = "shutterRing"
                )
                Box(contentAlignment = Alignment.Center) {
                ShutterRipple(tick = rippleTick, color = ringColor, modifier = Modifier.size(76.dp))
                Box(
                    modifier = Modifier.size(76.dp)
                        .graphicsLayer { scaleX = outerScale; scaleY = outerScale }
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.10f))
                        .border(3.dp, ringColor, CircleShape)
                        .pointerInput(captureMode) {
                            val holdMs = 380L
                            val touchSlop = viewConfiguration.touchSlop
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                shutterPressed = true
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
                                    shutterPressed = false
                                    if (captureMode.isVideoLike) toggleRecording()
                                    else triggerShutterWithOptionalTimer()
                                    return@awaitEachGesture
                                }

                                if (captureMode.isVideoLike && captureMode != CaptureMode.TIMELAPSE) {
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
                                    onZoomGestureFinished()
                                    if (startedHere) stopRecording()
                                    shutterPressed = false
                                } else {
                                    shutterPressed = false
                                    triggerShutterWithOptionalTimer()
                                }
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    val innerColor = when {
                        isRecording -> Color(0xFFE53935)
                        isProcessingPortrait -> Color(0xFFFFD54F)
                        isProcessingNight -> Color(0xFF9FB8FF)
                        captureMode == CaptureMode.PORTRAIT -> Color(0xFFFFECB3)
                        captureMode == CaptureMode.NIGHT -> Color(0xFFDCE6FF)
                        captureMode == CaptureMode.MACRO -> Color(0xFFB9F6CA)
                        else -> Color.White
                    }
                    val innerSize by animateDpAsState(
                        targetValue = when {
                            isRecording -> 30.dp
                            shutterPressed -> 50.dp
                            else -> 60.dp
                        },
                        animationSpec = spring(dampingRatio = 0.55f, stiffness = 500f),
                        label = "shutterInner"
                    )
                    val innerCorner by animateDpAsState(if (isRecording) 9.dp else 30.dp, tween(260), label = "shutterCorner")
                    val innerAnimated by animateColorAsState(innerColor, tween(220), label = "shutterInnerColor")
                    Box(
                        modifier = Modifier.size(innerSize)
                            .clip(RoundedCornerShape(innerCorner))
                            .background(innerAnimated)
                    )
                }
                }
                }
                Box(
                    if (captureMode == CaptureMode.LIVE) Modifier else Modifier.weight(1f),
                    contentAlignment = Alignment.CenterEnd
                ) {
                if (caps.hasFrontCamera) DockIconButton(
                    icon = if (captureMode == CaptureMode.DUAL_RECORDING) {
                        Icons.Rounded.SwapHoriz
                    } else {
                        Icons.Rounded.Cameraswitch
                    },
                    description = if (captureMode == CaptureMode.DUAL_RECORDING) {
                        tr("Swap cameras")
                    } else {
                        tr("Switch camera")
                    },
                    rotationDeg = (flipTurns * 180f + uiRotationDegrees) % 360f,
                    onClick = {
                        if (captureMode == CaptureMode.DUAL_RECORDING) {
                            // In Dual the flip button swaps fullscreen and PiP,
                            // including while recording.
                            flipTurns++
                            dualMainIsFront = DualPipLayout.mainIsFrontAfterSwap(dualMainIsFront)
                            settings.dualMainFront = dualMainIsFront
                            settings.save()
                            dualEngine.mainIsFront = dualMainIsFront
                            vibrate(18)
                        } else if (captureMode == CaptureMode.HORIZON_LOCK) {
                            Toast.makeText(
                                context,
                                tr("Horizon Lock uses the rear camera"),
                                Toast.LENGTH_SHORT
                            ).show()
                        } else if (recordingActive()) {
                            Toast.makeText(context, tr("Stop the video before switching camera"), Toast.LENGTH_SHORT).show()
                        } else if (!facingSupportsVideoColorProfile(!isFrontCamera)) {
                            Toast.makeText(
                                context,
                                tr("This lens does not support the selected video color profile"),
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            ui.cancelPendingLensSwitch()
                            flipTurns++
                            isFrontCamera = !isFrontCamera
                            isFlashOn = false
                            selectedLensId = if (isFrontCamera) null else cameraPlan.lensIds[selectedLens]
                            val returnZoom = if (isFrontCamera) 1f else activePhysicalFactor()
                            zoomTargetRef[0] = returnZoom
                            zoomDisplayState.floatValue = returnZoom
                            springCurrentLog[0] = ln(returnZoom.coerceAtLeast(0.05f))
                            springTargetLog[0] = springCurrentLog[0]
                            scope.launch { bindCameraForLens(selectedLens, isFrontCamera, returnZoom) }
                            vibrate(18)
                        }
                    }
                )
                else Spacer(Modifier.size(DockButtonSize))
                }
            }
}

/**
 * Split out of [CameraInterface] so no single Compose lambda captures
 * the whole camera state. The former CompositionLocalProvider content
 * lambda took 181 captured values (368 registers) and Android's dex
 * verifier rejected it at startup with a register type mismatch.
 * Sections receive one state holder and are non-skippable: the holder
 * fields are refreshed by CameraInterface on every recomposition, and
 * delegated properties below read/write the original snapshot states.
 */
@NonSkippableComposable
@Composable
private fun BoxScope.CameraDialogsAndSettings(ui: CameraInterfaceUiState) {
    var capturedMedia by ui.capturedMediaState
    var selectedRes by ui.selectedResState
    var activeVideoRes by ui.activeVideoResState
    var selectedFps by ui.selectedFpsState
    var captureMode by ui.captureModeState
    var frontFlashActive by ui.frontFlashActiveState
    var cameraPlan by ui.cameraPlanState
    var selectedLens by ui.selectedLensState
    var liveSettings by ui.liveSettingsState
    var showSettings by ui.showSettingsState
    var showConfigs by ui.showConfigsState
    var pendingConfigText by ui.pendingConfigTextState
    var showModesPage by ui.showModesPageState
    var cameraError by ui.cameraErrorState
    var supportedFpsRanges by ui.supportedFpsRangesState
    var activeCameraId by ui.activeCameraIdState
    var activeSessionFpsRange by ui.activeSessionFpsRangeState
    var measuredSessionFps by ui.measuredSessionFpsState
    var showLiveConnectionPicker by ui.showLiveConnectionPickerState
    var micChooserOptions by ui.micChooserOptionsState
    var micChooserSelectedId by ui.micChooserSelectedIdState
    var micChoiceBypass by ui.micChoiceBypassState
    var showUsbTutorial by ui.showUsbTutorialState
    var usbTutorialStep by ui.usbTutorialStepState
    var camera2Active by ui.camera2ActiveState
    var timelapseRecording by ui.timelapseRecordingState
    var timelapseElapsedSeconds by ui.timelapseElapsedSecondsState
    var timelapseDimmed by ui.timelapseDimmedState
    val context = ui.context
    val compactUiWidth = ui.compactUiWidth
    val uiSideInset = ui.uiSideInset
    val profile = ui.profile
    val settings = ui.settings
    val caps = ui.caps
    val availableModes = ui.availableModes
    val liveController = ui.liveController
    val logicalMode = ui.logicalMode
    val pro = ui.pro
    val tuningStore = ui.tuningStore
    val starsMode = ui.starsMode
    val camera2Engine = ui.camera2Engine
    val adaptiveFallbackStatusForMode = ui.adaptiveFallbackStatusForMode
    fun usesPhysicalSensorsVideo(liveTargetFps: Int? = null): Boolean = ui.usesPhysicalSensorsVideo(liveTargetFps)
    val recordingActive = ui.recordingActive
    val realignVideoStateFromSettings = ui.realignVideoStateFromSettings
    fun applyDisplayZoom(displayZoom: Float, publishToUi: Boolean = true) = ui.applyDisplayZoom(displayZoom, publishToUi)
    val applyProParametersToActiveCamera = ui.applyProParametersToActiveCamera
    val supportsFps = ui.supportsFps
    val rebindIfNotRecording = ui.rebindIfNotRecording
    val startRecording = ui.startRecording
    val changeCaptureMode = ui.changeCaptureMode
    val requestCaptureMode = ui.requestCaptureMode
    val selectLiveConnectionMode = ui.selectLiveConnectionMode
    val selectFps = ui.selectFps
    val selectResolution = ui.selectResolution
        if (timelapseDimmed && timelapseRecording) {
            Box(
                Modifier.fillMaxSize().background(Color.Black)
                    .clickable { timelapseDimmed = false },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = tr("Timelapse recording") + " • " +
                        TimelapseMath.formatDuration(timelapseElapsedSeconds) + "\n" +
                        tr("Tap to wake the screen"),
                    color = Color.White.copy(alpha = 0.35f),
                    fontSize = 13.sp
                )
            }
        }

        if (captureMode != CaptureMode.LIVE && !starsMode) {
            CapturedMediaCard(
                media = capturedMedia,
                onExpired = { id -> if (capturedMedia?.id == id) capturedMedia = null },
                modifier = Modifier.align(Alignment.TopStart).statusBarsPadding()
                    .padding(start = uiSideInset + 18.dp, top = 76.dp)
            )
        }

        if (showLiveConnectionPicker) {
            AlertDialog(
                onDismissRequest = { showLiveConnectionPicker = false },
                title = { Text(tr("Choose LIVE connection")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("Choose Wi-Fi for a local wireless stream, or USB for a wired stream through the cable."))
                        Text(
                            tr("USB (ADB) needs USB debugging and works with the Camera Link desktop app: no tethering, so the computer keeps its own internet connection. Neither option can provide physically zero latency."),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 12.sp
                        )
                        TextButton(
                            onClick = { selectLiveConnectionMode(LiveConnectionMode.WIFI) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("Wi-Fi (WebRTC)"), modifier = Modifier.fillMaxWidth())
                        }
                        TextButton(
                            onClick = { selectLiveConnectionMode(LiveConnectionMode.USB_ADB) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("USB (ADB, Camera Link)"), modifier = Modifier.fillMaxWidth())
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showLiveConnectionPicker = false }) { Text(tr("Cancel")) }
                }
            )
        }

micChooserOptions?.let { options ->
            AlertDialog(
                onDismissRequest = { micChooserOptions = null },
                title = { Text(tr("External microphone detected")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("Choose the microphone for this recording"))
                        options.forEach { option ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                                    .clickable { micChooserSelectedId = option.id }
                            ) {
                                RadioButton(
                                    selected = micChooserSelectedId == option.id,
                                    onClick = { micChooserSelectedId = option.id }
                                )
                                Text(option.name)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        // Disposable choice: this recording only, never saved.
                        settings.micDeviceId = micChooserSelectedId
                        micChooserOptions = null
                        micChoiceBypass = true
                        startRecording()
                    }) { Text(tr("Start recording")) }
                },
                dismissButton = {
                    TextButton(onClick = { micChooserOptions = null }) {
                        Text(tr("Cancel"))
                    }
                }
            )
        }

        if (showUsbTutorial) {
            val tutorialSteps = listOf(
                tr("Turn on USB debugging") to
                    tr("On the phone, enable USB debugging in Developer options, then authorize this computer when Android asks."),
                tr("Connect the USB cable") to
                    tr("Plug the phone into the computer with a data cable. No tethering is used, so the computer keeps its own internet connection."),
                tr("Start Live in USB (ADB) mode") to
                    tr("In Camera, select LIVE, choose USB (ADB), then press Start transmission."),
                tr("Press Connect in Camera Link") to
                    tr("Open Camera Link on the computer and press Connect. Enter the 6-digit pairing code shown on the phone the first time; later connections from the same computer are trusted automatically. Watch the preview there or add the Camera Link source in OBS; microphone audio is switched on from Camera Link.")
            )
            val step = usbTutorialStep.coerceIn(0, tutorialSteps.lastIndex)
            val progress by animateFloatAsState(
                targetValue = (step + 1).toFloat() / tutorialSteps.size,
                label = "usbTutorialProgress"
            )
            AlertDialog(
                onDismissRequest = { showUsbTutorial = false },
                title = { Text(tr("USB with Camera Link")) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth()
                        )
                        AnimatedContent(targetState = step, label = "usbTutorialStep") { current ->
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    tr("Step {0} of {1}", current + 1, tutorialSteps.size),
                                    color = MaterialTheme.colorScheme.primary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    tutorialSteps[current].first,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 17.sp
                                )
                                Text(
                                    tutorialSteps[current].second,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        ) {
                            tutorialSteps.indices.forEach { index ->
                                val dotSize by animateFloatAsState(
                                    targetValue = if (index == step) 10f else 6f,
                                    label = "usbTutorialDot"
                                )
                                Box(
                                    modifier = Modifier
                                        .size(dotSize.dp)
                                        .background(
                                            if (index == step) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant
                                            },
                                            CircleShape
                                        )
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            if (step < tutorialSteps.lastIndex) {
                                usbTutorialStep = step + 1
                            } else {
                                showUsbTutorial = false
                                changeCaptureMode(CaptureMode.LIVE)
                            }
                        }
                    ) {
                        Text(tr(if (step < tutorialSteps.lastIndex) "Next" else "Start"))
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = {
                            if (step > 0) {
                                usbTutorialStep = step - 1
                            } else {
                                showUsbTutorial = false
                            }
                        }
                    ) {
                        Text(tr(if (step > 0) "Back" else "Cancel"))
                    }
                }
            )
        }

        if (cameraError != null && captureMode != CaptureMode.LIVE && !starsMode) {
            Surface(
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
                color = Color(0xE51B1B22), shape = RoundedCornerShape(18.dp)
            ) {
                Column(
                    modifier = Modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.CameraAlt, null, tint = MaterialTheme.colorScheme.primary)
                    Text(tr("Camera not available"), color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(cameraError ?: "", color = Color.White.copy(alpha = 0.70f), fontSize = 12.sp, textAlign = TextAlign.Center)
                }
            }
        }

        // Modes page (all capture modes as scrollable cards)
        androidx.activity.compose.BackHandler(enabled = showModesPage) { showModesPage = false }
        AnimatedVisibility(
            visible = showModesPage,
            modifier = Modifier.align(Alignment.Center).widthIn(max = compactUiWidth).fillMaxHeight(),
            enter = fadeIn(tween(200)) + slideInVertically(tween(320, easing = FastOutSlowInEasing)) { it / 6 },
            exit = fadeOut(tween(160)) + slideOutVertically(tween(220)) { it / 6 }
        ) {
            ModesPage(
                modes = availableModes,
                selected = captureMode,
                modifier = Modifier.fillMaxSize(),
                onSelect = { showModesPage = false; requestCaptureMode(it) },
                onDismiss = { showModesPage = false }
            )
        }

        // Front camera screen flash: full-screen warm white light, above every control
        if (frontFlashActive) {
            Box(Modifier.fillMaxSize().background(Color(0xFFFFF8EE)))
        }

        // Pro Settings screen
        AnimatedVisibility(
            visible = showSettings,
            modifier = Modifier.align(Alignment.Center).widthIn(max = compactUiWidth).fillMaxHeight(),
            enter = fadeIn(tween(220)) + slideInVertically(tween(360, easing = FastOutSlowInEasing)) { it / 8 },
            exit = fadeOut(tween(180)) + slideOutVertically(tween(260)) { it / 8 }
        ) {
            SystemTheme {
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
                measuredSessionFps = measuredSessionFps,
                camera2Active = camera2Active,
                logicalMode = logicalMode,
                usesPhysical60 = usesPhysicalSensorsVideo(),
                selectedLens = selectedLens,
                onSelectResolution = { selectResolution(it) },
                onSelectFps = { selectFps(it) },
                onSupportsFps = { supportsFps(it) },
                ultraWideFailureReason = ui.uwAlternativeFailureReasonState.value,
                onUltraWideRetry = {
                    ui.uwAlternativeFailedState.value = false
                    ui.uwAlternativeFailureReasonState.value = null
                },
                adaptiveStatus = adaptiveFallbackStatusForMode(),
                adaptiveUnsupportedReason =
                    if (settings.experimentalAdaptiveMultiCamera) {
                        camera2Engine.adaptiveUnsupportedReason()
                    } else {
                        null
                    },
                onAdaptiveRetry = {
                    ui.uwAlternativeFailedState.value = false
                    ui.uwAlternativeFailureReasonState.value = null
                    // Explicit retry clears cached timeout/busy/configure
                    // failures so it actually re-attempts the groups.
                    camera2Engine.clearAdaptiveCache()
                    ui.adaptiveSessionDisabledRef[0] = false
                    ui.adaptiveRuntimeRetryGate.resetExplicit()
                    rebindIfNotRecording()
                },
                onExportAdaptiveDiagnostics = {
                    camera2Engine.adaptiveDiagnosticsJson()
                },
                onProParametersChanged = { applyProParametersToActiveCamera() },
                onCalibrationChanged = { applyDisplayZoom(1f, true) },
                onPerformanceModeChanged = { rebindIfNotRecording() },
                onResetCalibratedFactors = {
                    TransitionTuning.ultraFactor = TransitionTuning.DEF_ULTRA_FACTOR
                    TransitionTuning.teleFactor = TransitionTuning.DEF_TELE_FACTOR
                    TransitionTuning.save(context)
                    applyDisplayZoom(1f, true)
                },
                onOpenConfigs = { showSettings = false; showConfigs = true },
                onVideoColorProfileChanged = { rebindIfNotRecording() },
                tuningStore = tuningStore,
                onDismiss = {
                    showSettings = false
                    // Reset inside Settings changes res/fps/profile too:
                    // realign + sanitize, then rebind any mode that is
                    // not recording so engines pick the new values up.
                    realignVideoStateFromSettings()
                    rebindIfNotRecording()
                }
            )
            }
        }
        if (showConfigs) {
            SystemTheme {
                it.frafol.camera.config.ConfigScreen(
                    targets = it.frafol.camera.config.ConfigTargets(
                        context = context, settings = settings, pro = pro, caps = caps, profile = profile,
                        live = { liveSettings },
                        setLive = { liveSettings = it; liveController.updateSettings(it) },
                        tuning = tuningStore
                    ),
                    initialImportText = pendingConfigText,
                    onConsumeInitialImport = { pendingConfigText = null },
                    onApplied = {
                        // Reset/import/undo/device-defaults may have changed
                        // res/fps/LOG profile in settings: realign UI state
                        // and sanitize capabilities before rebinding, in
                        // every mode, unless a recording is running.
                        realignVideoStateFromSettings()
                        applyProParametersToActiveCamera()
                        rebindIfNotRecording()
                    },
                    onDismiss = { showConfigs = false }
                )
            }
        }
}


// ---- ISOLATED LEAF COMPONENTS FOR ZERO RECOMPOSITIONS DURING 120HZ ZOOM ----

@Composable
private fun ZoomIndicatorBadge(zoomState: MutableFloatState, modifier: Modifier = Modifier) {
    val z = zoomState.floatValue
    val glass = LocalLiquidGlass.current
    Surface(
        modifier = if (glass) modifier.liquidGlass(RoundedCornerShape(18.dp)) else modifier,
        color = if (glass) Color.Transparent else Color(0xB51B1B22),
        shape = RoundedCornerShape(18.dp),
        border = if (glass) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))
    ) {
        Text(
            String.format(Locale.US, "%.1fx", z),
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
    lenses: List<CameraLens>,
    onLensClick: (CameraLens) -> Unit
) {
    val z = zoomState.floatValue.coerceAtLeast(0.1f)
    val activeLens = lenses.minByOrNull { abs(ln(z) - ln(it.zoomFactor.coerceAtLeast(0.1f))) }

    val glass = LocalLiquidGlass.current
    val slideEnabled = glass && LocalGlassMotion.current
    val tracker = rememberGlassPillTracker(activeLens?.id?.toString() ?: "", slideEnabled)

    Box(
        modifier = Modifier
            .glassOr(RoundedCornerShape(50), Color(0xA51B1B22), Color.White.copy(alpha = 0.13f))
            .padding(4.dp)
    ) {
        if (slideEnabled) {
            GlassPillIndicator(tracker, 36.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.38f))
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            lenses.forEach { lens ->
                val selected = activeLens?.id == lens.id
                val scale = animateFloatAsState(
                    targetValue = if (selected) 1.05f else 1f,
                    animationSpec = spring(dampingRatio = 0.80f, stiffness = 400f),
                    label = "lensScale"
                )
                val lensFg by animateColorAsState(
                    if (selected) (if (glass) Color.White else MaterialTheme.colorScheme.onPrimaryContainer) else Color.White,
                    tween(240), label = "lensFg"
                )
                val lensInteraction = remember { MutableInteractionSource() }
                val lensPressed by lensInteraction.collectIsPressedAsState()
                val shape = RoundedCornerShape(50)
                Box(
                    modifier = with(tracker) { Modifier.trackPill(lens.id.toString()) }
                        .size(width = 54.dp, height = 36.dp)
                        .graphicsLayer { scaleX = scale.value; scaleY = scale.value }
                        .glassJelly(lensPressed)
                        .then(
                            when {
                                !glass -> Modifier.clip(shape).background(
                                    if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                                )
                                slideEnabled -> Modifier.liquidGlass(shape, 0.55f)   // each button is glass; the lens slides on top
                                else -> Modifier.glassChip(shape, selected, MaterialTheme.colorScheme.primary, Color.Transparent)
                            }
                        )
                        .clip(shape)
                        .clickable(interactionSource = lensInteraction, indication = LocalIndication.current) { onLensClick(lens) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        lens.label,
                        color = lensFg,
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
    onUserZoom: (Float) -> Unit,
    onUserZoomFinished: () -> Unit = {}
) {
    val z = zoomState.floatValue
    val logarithmicRange = if (zoomMax > zoomMin) ln(zoomMax / zoomMin) else 0f
    val zoomProgress = if (logarithmicRange > 0f) {
        (ln((z / zoomMin).coerceAtLeast(1f)) / logarithmicRange).coerceIn(0f, 1f)
    } else 0f

    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(tr("ZOOM"), color = Color.White.copy(alpha = 0.65f), fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
        Spacer(Modifier.width(10.dp))
        Slider(
            value = zoomProgress,
            onValueChange = { progress ->
                if (zoomMax > zoomMin) {
                    onUserZoom(zoomMin * exp(logarithmicRange * progress))
                }
            },
            onValueChangeFinished = onUserZoomFinished,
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
            String.format(Locale.US, "%.1fx", z),
            color = MaterialTheme.colorScheme.primary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

// ---- DEDICATED PORTRAIT & MACRO HUDS ----

@Composable
private fun PortraitHudControls(
    aperture: Float,
    lenses: List<CameraLens>,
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
                lenses.forEach { lens ->
                    val sel = abs(currentZoom - lens.zoomFactor) < maxOf(0.08f, lens.zoomFactor * 0.025f)
                    val chipGlass = LocalLiquidGlass.current
                    Box(
                        modifier = Modifier
                            .glassChip(RoundedCornerShape(50), sel, Color(0xFFFFD54F), Color(0xFF2B2B35))
                            .clip(RoundedCornerShape(50))
                            .clickable { onSelectFocalZoom(lens.zoomFactor) }
                    ) {
                        Text(
                            lens.label,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            color = if (sel && !chipGlass) Color.Black else Color.White,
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
            Text(tr("BOKEH"), color = Color(0xFFFFD54F), fontSize = 10.sp, fontWeight = FontWeight.Bold)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                apertures.forEach { fVal ->
                    val sel = abs(aperture - fVal) < 0.15f
                    val chipGlass = LocalLiquidGlass.current
                    Box(
                        modifier = Modifier
                            .glassChip(RoundedCornerShape(8.dp), sel, Color(0xFFFFD54F), Color(0xFF2B2B35))
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onSelectAperture(fVal) }
                    ) {
                        Text(
                            String.format(Locale.US, "f/%.1f", fVal),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            color = if (sel && !chipGlass) Color.Black else Color.White.copy(alpha = 0.85f),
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
                        if (manualFocusEnabled) "MF" else tr("AF Macro"),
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
                        contentDescription = tr("Macro Light"),
                        tint = if (torchOn) Color.Black else Color.White,
                        modifier = Modifier.padding(5.dp).size(15.dp)
                    )
                }
            }
        }
        if (manualFocusEnabled) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("Infinity"), color = Color.White.copy(alpha = 0.7f), fontSize = 10.sp)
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
private fun CompositionGridOverlay(gridStyle: GridStyle, previewAspect: Float) {
    if (gridStyle == GridStyle.NONE) return
    Canvas(Modifier.fillMaxSize()) {
        // The grid lives ONLY inside the preview box (same letterboxing as the preview), not on the whole screen
        val boxW = if (size.width / size.height > previewAspect) size.height * previewAspect else size.width
        val boxH = if (size.width / size.height > previewAspect) size.height else size.width / previewAspect
        val ox = (size.width - boxW) / 2f
        val oy = (size.height - boxH) / 2f
        val line = Color.White.copy(alpha = 0.34f)
        val stroke = 1.dp.toPx()
        fun vLine(f: Float) = drawLine(line, Offset(ox + boxW * f, oy), Offset(ox + boxW * f, oy + boxH), stroke)
        fun hLine(f: Float) = drawLine(line, Offset(ox, oy + boxH * f), Offset(ox + boxW, oy + boxH * f), stroke)
        when (gridStyle) {
            GridStyle.THIRDS -> {
                vLine(1f / 3f); vLine(2f / 3f); hLine(1f / 3f); hLine(2f / 3f)
            }
            GridStyle.FOUR_BY_FOUR -> {
                for (i in 1..3) { vLine(i / 4f); hLine(i / 4f) }
            }
            GridStyle.GOLDEN -> {
                vLine(0.382f); vLine(0.618f); hLine(0.382f); hLine(0.618f)
            }
            GridStyle.DIAGONALS -> {
                drawLine(line, Offset(ox, oy), Offset(ox + boxW, oy + boxH), stroke)
                drawLine(line, Offset(ox + boxW, oy), Offset(ox, oy + boxH), stroke)
            }
            GridStyle.NONE -> Unit
        }
    }
}

@Composable
private fun HorizonLevelOverlay(
    rollDegrees: MutableFloatState,
    orientationDegrees: Float = 0f
) {
    val roll = rollDegrees.floatValue
    val isLevel = abs(roll) < 1.3f
    val color = if (isLevel) Color(0xFF69F0AE) else Color.White.copy(alpha = 0.55f)
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Row(
            // The UI stays portrait, but the camera image turns with the physical handset.
            // Rotate the guide to that image axis, then apply the measured tilt around it.
            modifier = Modifier.rotate(orientationDegrees - roll.coerceIn(-45f, 45f)),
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
    minEv: Float,
    maxEv: Float,
    onEvChange: (Float) -> Unit,
    onEvFinished: () -> Unit,
    rotationDeg: Float = 0f,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlass.current
    val density = LocalDensity.current
    var sliderMode by remember { mutableStateOf(false) }
    // pointerInput outlives recompositions: read the latest value and callbacks, not the first ones.
    val currentEv by rememberUpdatedState(evValue)
    val currentOnEvChange by rememberUpdatedState(onEvChange)
    val currentOnEvFinished by rememberUpdatedState(onEvFinished)
    val presets = listOf(1.5f, 0.7f, 0.0f, -0.7f, -1.5f).map { it.coerceIn(minEv, maxEv) }.distinct()
    // Same height as the preset column, so the panel does not resize while dragging.
    val contentHeight = (presets.size * 20 + (presets.size - 1) * 4).dp
    val sliderHeightPx = with(density) { 132.dp.toPx() }
    Surface(
        modifier = if (glass) modifier.liquidGlass(RoundedCornerShape(16.dp)) else modifier,
        color = if (glass) Color.Transparent else Color(0x991B1B22),
        shape = RoundedCornerShape(16.dp),
        border = if (glass) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
    ) {
        Column(
            modifier = Modifier
                .padding(horizontal = 8.dp, vertical = 10.dp)
                .pointerInput(minEv, maxEv) {
                    var startEv = 0f
                    var dragPixels = 0f
                    detectDragGesturesAfterLongPress(
                        onDragStart = {
                            startEv = currentEv.coerceIn(minEv, maxEv)
                            dragPixels = 0f
                            sliderMode = true
                        },
                        onDrag = { change, amount ->
                            dragPixels -= amount.y
                            val next = (startEv + dragPixels / sliderHeightPx * (maxEv - minEv))
                                .coerceIn(minEv, maxEv)
                            currentOnEvChange(next)
                            change.consume()
                        },
                        onDragEnd = {
                            sliderMode = false
                            currentOnEvFinished()
                        },
                        onDragCancel = {
                            sliderMode = false
                            currentOnEvFinished()
                        }
                    )
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(Icons.Rounded.Exposure, null, tint = Color(0xFFFFD54F), modifier = Modifier.size(16.dp).rotate(rotationDeg))
            Text(
                String.format(Locale.US, "%+.1f", evValue),
                color = Color.White,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
            if (sliderMode && maxEv > minEv) {
                // Display only: the long-press gesture above does the dragging.
                Canvas(Modifier.size(width = 38.dp, height = contentHeight)) {
                    val inset = 10.dp.toPx()
                    val travel = (size.height - 2 * inset).coerceAtLeast(0f)
                    val x = size.width / 2f
                    fun yOf(ev: Float) = size.height - inset - (ev.coerceIn(minEv, maxEv) - minEv) / (maxEv - minEv) * travel
                    val width = 4.dp.toPx()
                    val accent = Color(0xFFFFD54F)
                    drawLine(Color.White.copy(alpha = 0.35f), Offset(x, inset), Offset(x, size.height - inset), width, StrokeCap.Round)
                    // Fill from 0 EV, so the direction of the correction is visible at a glance.
                    drawLine(accent, Offset(x, yOf(0f)), Offset(x, yOf(evValue)), width, StrokeCap.Round)
                    drawLine(Color.White, Offset(x - 7.dp.toPx(), yOf(0f)), Offset(x + 7.dp.toPx(), yOf(0f)), 1.5.dp.toPx())
                    drawCircle(accent, 7.dp.toPx(), Offset(x, yOf(evValue)))
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    presets.forEach { actualPreset ->
                        val active = abs(evValue - actualPreset) < 0.35f
                        Box(
                            modifier = Modifier
                                .size(width = 38.dp, height = 20.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) Color(0xFFFFD54F) else Color.White.copy(alpha = 0.12f))
                                .clickable {
                                    onEvChange(actualPreset)
                                    onEvFinished()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                if (actualPreset == 0f) "0" else String.format(Locale.US, "%+.1f", actualPreset),
                                color = if (active) Color.Black else Color.White,
                                fontSize = 9.sp,
                                lineHeight = 9.sp,
                                fontWeight = FontWeight.Bold,
                                style = androidx.compose.ui.text.TextStyle(
                                    platformStyle = androidx.compose.ui.text.PlatformTextStyle(includeFontPadding = false),
                                    lineHeightStyle = androidx.compose.ui.text.style.LineHeightStyle(
                                        alignment = androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
                                        trim = androidx.compose.ui.text.style.LineHeightStyle.Trim.Both
                                    )
                                )
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Fast in-focus edge detection (Sobel on Y plane) for Macro Focus Peaking. */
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

private val DockButtonSize = 56.dp

/** Round slate button used on the sides of the shutter dock. */
@Composable
private fun DockIconButton(
    icon: ImageVector,
    description: String,
    rotationDeg: Float = 0f,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.88f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 700f),
        label = "dockPress"
    )
    val rotation by animateFloatAsState(
        targetValue = rotationDeg,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 220f),
        label = "dockRotation"
    )
    val glass = LocalLiquidGlass.current
    Box(
        modifier = Modifier.size(DockButtonSize)
            .scale(if (glass) 1f else pressScale)
            .glassJelly(pressed)
            .glassOr(CircleShape, Color(0xFF3A4A5E), strength = 1.3f),
        contentAlignment = Alignment.Center
    ) {
        IconButton(onClick = onClick, interactionSource = interaction, modifier = Modifier.fillMaxSize()) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint = Color(0xFFDCE6F5),
                modifier = Modifier.size(26.dp).rotate(rotation)
            )
        }
    }
}

@Composable
private fun RoundIconButton(
    icon: ImageVector,
    description: String,
    selected: Boolean = false,
    rotationDeg: Float = 0f,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.86f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 700f),
        label = "iconPress"
    )
    val rotation by animateFloatAsState(
        targetValue = rotationDeg,
        animationSpec = spring(dampingRatio = 0.7f, stiffness = 220f),
        label = "iconRotation"
    )
    val container by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.primaryContainer else Color(0xA51B1B22),
        tween(220), label = "iconContainer"
    )
    val tint by animateColorAsState(
        if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
        tween(220), label = "iconTint"
    )
    val glass = LocalLiquidGlass.current
    Surface(
        modifier = Modifier.scale(if (glass) 1f else pressScale).glassJelly(pressed).then(if (glass) Modifier.liquidGlass(CircleShape, if (selected) 1.8f else 1f) else Modifier),
        color = if (glass) Color.Transparent else container,
        shape = CircleShape,
        border = if (glass) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.14f))
    ) {
        IconButton(onClick = onClick, interactionSource = interaction, modifier = Modifier.size(40.dp)) {
            Crossfade(targetState = icon, animationSpec = tween(200), label = "iconSwap") { current ->
                Icon(
                    imageVector = current,
                    contentDescription = description,
                    tint = tint,
                    modifier = Modifier.size(19.dp).rotate(rotation)
                )
            }
        }
    }
}

internal fun CaptureMode.icon(): ImageVector = when (this) {
    CaptureMode.PHOTO -> Icons.Rounded.PhotoCamera
    CaptureMode.PORTRAIT -> Icons.Rounded.Portrait
    CaptureMode.NIGHT -> Icons.Rounded.NightsStay
    CaptureMode.MACRO -> Icons.Rounded.CenterFocusStrong
    CaptureMode.VIDEO -> Icons.Rounded.Videocam
    CaptureMode.HORIZON_LOCK -> Icons.Rounded.Landscape
    CaptureMode.DUAL_RECORDING -> Icons.Rounded.PictureInPictureAlt
    CaptureMode.LIVE -> Icons.Rounded.Cast
    CaptureMode.SQUARE -> Icons.Rounded.CropSquare
    CaptureMode.HDR -> Icons.Rounded.HdrOn
    CaptureMode.BURST -> Icons.Rounded.BurstMode
    CaptureMode.LONG_EXPOSURE -> Icons.Rounded.Timelapse
    CaptureMode.DOCUMENT -> Icons.Rounded.DocumentScanner
    CaptureMode.PRO -> Icons.Rounded.Tune
    CaptureMode.STARS -> Icons.Rounded.AutoAwesome
    CaptureMode.PHOTOSPHERE -> Icons.Rounded.PanoramaPhotosphere
    CaptureMode.TIMELAPSE -> Icons.Rounded.Timer
    CaptureMode.SLOW_MOTION -> Icons.Rounded.SlowMotionVideo
    CaptureMode.CINEMATIC -> Icons.Rounded.Movie
}

/**
 * Up to [MAX_INLINE_MODES] modes are shown directly. When there are more, the lowest-priority ones
 * (see [CaptureMode.priority]) move into a "More" button at the end of the bar, which opens a menu.
 * If the active mode lives in that menu, the button shows its icon and name, highlighted.
 */
@Composable
private fun ModeSelector(
    modes: List<CaptureMode>,
    selectedMode: CaptureMode,
    rotationDeg: Float = 0f,
    onModeSelected: (CaptureMode) -> Unit,
    onOpenModes: () -> Unit
) {
    val inlineModes = modes.filter { it != CaptureMode.LIVE }
    val inlineSet = if (inlineModes.size > MAX_INLINE_MODES) {
        inlineModes.sortedBy { it.priority }.take(MAX_INLINE_MODES).toSet()
    } else {
        inlineModes.toSet()
    }
    val inline = modes.filter { it in inlineSet }
    val overflow = modes.filter { it !in inlineSet }
    var menuOpen by remember { mutableStateOf(false) }

    val glass = LocalLiquidGlass.current
    // Sliding glass "lens" behind the selected mode (only with Liquid Glass + motion)
    val slideEnabled = glass && LocalGlassMotion.current
    val selectedKey = if (selectedMode in inlineSet) selectedMode.name else "more"
    val tracker = rememberGlassPillTracker(selectedKey, slideEnabled)

    Surface(
        modifier = if (glass) Modifier.liquidGlass(RoundedCornerShape(50)) else Modifier,
        color = if (glass) Color.Transparent else Color(0xC81B1B22),
        shape = RoundedCornerShape(50),
        border = if (glass) null else BorderStroke(1.dp, Color.White.copy(alpha = 0.13f))
    ) {
        Box(modifier = Modifier.padding(4.dp)) {
            if (slideEnabled) {
                GlassPillIndicator(tracker, 40.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.38f))
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                inline.forEach { mode ->
                    ModeOption(
                        label = mode.label,
                        icon = mode.icon(),
                        selected = selectedMode == mode,
                        onClick = { onModeSelected(mode) },
                        rotationDeg = rotationDeg,
                        modifier = with(tracker) { Modifier.trackPill(mode.name) }
                    )
                }
                if (overflow.isNotEmpty()) {
                    val overflowSelected = selectedMode in overflow
                    Box(modifier = with(tracker) { Modifier.trackPill("more") }) {
                        ModeOption(
                            label = if (overflowSelected) selectedMode.label else tr("More"),
                            icon = if (overflowSelected) selectedMode.icon() else Icons.Rounded.MoreHoriz,
                            selected = overflowSelected,
                            rotationDeg = rotationDeg,
                            onClick = onOpenModes
                        )
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            modifier = Modifier.background(Color(0xFF1B1B22))
                        ) {
                            overflow.forEach { mode ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            mode.label,
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = if (mode == selectedMode) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            mode.icon(),
                                            contentDescription = null,
                                            tint = if (mode == selectedMode) MaterialTheme.colorScheme.primary else Color.White,
                                            modifier = Modifier.rotate(rotationDeg)
                                        )
                                    },
                                    onClick = {
                                        menuOpen = false
                                        onModeSelected(mode)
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

@Composable
private fun ModeOption(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    rotationDeg: Float = 0f,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlass.current
    val container by animateColorAsState(
        when {
            !selected -> Color.Transparent
            !glass -> MaterialTheme.colorScheme.primaryContainer
            !LocalGlassMotion.current -> MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)
            else -> Color.Transparent
        },
        tween(260), label = "modeContainer"
    )
    val content by animateColorAsState(
        if (selected) (if (glass) Color.White else MaterialTheme.colorScheme.onPrimaryContainer) else Color.White.copy(alpha = 0.78f),
        tween(260), label = "modeContent"
    )
    val optInteraction = remember { MutableInteractionSource() }
    val optPressed by optInteraction.collectIsPressedAsState()
    Surface(
        modifier = modifier.glassJelly(optPressed).clip(RoundedCornerShape(50))
            .clickable(interactionSource = optInteraction, indication = LocalIndication.current, onClick = onClick),
        color = container,
        shape = RoundedCornerShape(50)
    ) {
        Row(
            modifier = Modifier
                .height(40.dp)
                .defaultMinSize(minWidth = 40.dp)
                .padding(horizontal = 11.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, tint = content, modifier = Modifier.size(18.dp).rotate(rotationDeg))
            AnimatedVisibility(
                visible = selected,
                // Same duration/easing on enter and exit: the old label collapses exactly as the new one opens,
                // so the bar keeps a steady width and the lens glides without jumps
                enter = fadeIn(tween(240, delayMillis = 40)) + expandHorizontally(tween(300, easing = FastOutSlowInEasing)),
                exit = fadeOut(tween(140)) + shrinkHorizontally(tween(300, easing = FastOutSlowInEasing))
            ) {
                Text(
                    label,
                    color = content,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 6.dp)
                )
            }
        }
    }
}

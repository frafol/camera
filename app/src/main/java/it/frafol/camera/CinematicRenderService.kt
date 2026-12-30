package it.frafol.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import androidx.core.app.NotificationCompat
import it.frafol.camera.AppLog as Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stage 2 of Cinematic: offline render of the sharp master.
 *
 * The master (sharp video + original audio) is already saved in the
 * Gallery before this service starts and is never modified. Every
 * decoded frame gets its own MODNet mask, filtered bidirectionally
 * with neighbouring masks, guided-upsampled in the compose shader and
 * re-encoded at the master's PTS. Audio is copied sample-for-sample
 * from the master in a remux pass, never re-encoded. Failure or
 * cancellation deletes only the render output; the master stays.
 */
/** Offline-only shader sources, exposed for compile/link tests. */
internal object CinematicOfflineShaders {
    val oesVertex = """
        attribute vec4 aPos; attribute vec2 aTex;
        uniform mat4 uStm; uniform float uRotCos; uniform float uRotSin;
        varying vec2 vTex;
        void main() {
            gl_Position = aPos;
            vec2 d = aTex - vec2(0.5);
            vec2 r = vec2(uRotCos * d.x - uRotSin * d.y,
                          uRotSin * d.x + uRotCos * d.y) + vec2(0.5);
            vTex = (uStm * vec4(r, 0.0, 1.0)).xy;
        }
    """.trimIndent()
    val oesFragment = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        uniform samplerExternalOES uTex;
        varying vec2 vTex;
        void main() { gl_FragColor = texture2D(uTex, vTex); }
    """.trimIndent()
    val copyFragment = """
        precision mediump float;
        uniform sampler2D uTex;
        varying vec2 vUv;
        void main() { gl_FragColor = texture2D(uTex, vUv); }
    """.trimIndent()
}

class CinematicRenderService : Service() {
    private data class Job(
        val source: Uri,
        val intensity: Float,
        val tapX: Float?,
        val tapY: Float?
    )

    private val queue = ArrayDeque<Job>()
    @Volatile private var worker: Thread? = null
    @Volatile private var cancelled = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastProgressAtMs = 0L
    private var lastPercent = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancelled = true
            return START_STICKY
        }
        if (intent?.action == ACTION_RETRY) {
            // Notification / pill retry: forget attempts and requeue
            // the last master at its saved tap.
            val last = CinematicRenderJobs.lastMaster(this)
            if (last != null) {
                start(
                    this, last.source,
                    intent.getFloatExtra(EXTRA_INTENSITY, last.intensity),
                    last.tapX, last.tapY, manualRetry = true
                )
            }
            return START_STICKY
        }
        val source = intent?.getStringExtra(EXTRA_SOURCE)?.let { Uri.parse(it) }
        if (source == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val job = Job(
            source,
            intent.getFloatExtra(EXTRA_INTENSITY, 0.45f).coerceIn(0f, 1f),
            if (intent.hasExtra(EXTRA_TAP_X)) intent.getFloatExtra(EXTRA_TAP_X, 0.5f) else null,
            if (intent.hasExtra(EXTRA_TAP_Y)) intent.getFloatExtra(EXTRA_TAP_Y, 0.5f) else null
        )
        synchronized(queue) {
            if (queue.none { it.source == job.source && it.intensity == job.intensity }) {
                queue.addLast(job)
                PhotoProcessingMonitor.cinematicStarted()
            }
        }
        CinematicRenderJobs.saveLastMaster(this, job.source, job.tapX, job.tapY)
        acquireWakeLock()
        updateProgress(0, tr("Preparing Cinematic render…"), indeterminate = true)
        Log.i(
            TAG,
            "cinematic render queued source=$source intensity=${job.intensity} " +
                "queue=${synchronized(queue) { queue.size }}"
        )
        synchronized(queue) {
            if (worker == null) {
                cancelled = false
                worker = Thread({ runQueue() }, "CinematicRender").apply {
                    isDaemon = true
                    start()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelled = true
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK, "Camera:CinematicRender"
        ).apply {
            setReferenceCounted(false)
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun runQueue() {
        try {
            while (true) {
                val job = synchronized(queue) {
                    if (queue.isEmpty()) null else queue.removeFirst()
                } ?: break
                cancelled = false
                lastPercent = -1
                var result: Uri? = null
                var failure: String? = null
                try {
                    result = CinematicOfflineRenderer(
                        this, job.source, job.intensity, job.tapX, job.tapY,
                        cancelled = { cancelled },
                        onProgress = { percent, text ->
                            PhotoProcessingMonitor.cinematicProgress(percent)
                            updateProgress(percent, text)
                        }
                    ).render()
                } catch (e: Throwable) {
                    if (!cancelled) {
                        Log.e(TAG, "cinematic render failed", e)
                        failure = e.message
                    }
                }
                PhotoProcessingMonitor.cinematicFinished()
                when {
                    cancelled -> {
                        CinematicRenderJobs.clearPending(this, job.source)
                        notifyTerminal(
                            tr("Cinematic render cancelled"),
                            tr("The sharp original is saved in Gallery"), null
                        )
                    }
                    result != null -> {
                        CinematicRenderJobs.clearPending(this, job.source)
                        // Published render replaces the sharp master in the
                        // gallery dock; the pending render never appeared there.
                        LatestMediaBus.publish(
                            CapturedMedia(result, true, tr("Cinematic video ready"))
                        )
                        notifyTerminal(
                            tr("Cinematic video ready"),
                            tr("Background blur rendered from the sharp original"), result
                        )
                    }
                    else -> {
                        // Never swallow the failure: keep the job
                        // persisted with attempt/backoff, surface the
                        // error in the in-app pill and in a default-
                        // importance notification with a Retry action.
                        // The sharp master stays in Gallery either way.
                        val attempts = CinematicRenderJobs.recordFailure(
                            this, job.source, job.intensity, job.tapX, job.tapY
                        )
                        Log.e(
                            TAG,
                            "cinematic render failed attempt=$attempts " +
                                "source=${job.source} error=$failure"
                        )
                        PhotoProcessingMonitor.cinematicFailed(failure)
                        notifyTerminal(
                            tr("Cinematic render failed"),
                            failure ?: tr("The sharp original is saved in Gallery"),
                            job.source, retryIntensity = job.intensity
                        )
                    }
                }
            }
        } finally {
            // A job queued while this worker was finishing must not be
            // killed by stopSelf: hand over to a fresh worker instead.
            val restart = synchronized(queue) {
                worker = null
                if (queue.isNotEmpty()) {
                    cancelled = false
                    worker = Thread({ runQueue() }, "CinematicRender").apply {
                        isDaemon = true
                        start()
                    }
                    true
                } else {
                    false
                }
            }
            if (!restart) {
                try { wakeLock?.release() } catch (_: Exception) {}
                wakeLock = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun updateProgress(
        percent: Int,
        text: String,
        indeterminate: Boolean = false
    ) {
        val now = SystemClock.elapsedRealtime()
        if (!indeterminate && percent == lastPercent &&
            now - lastProgressAtMs < 500L
        ) return
        lastPercent = percent
        lastProgressAtMs = now
        try {
            val notification = buildProgressNotification(percent, text, indeterminate)
            if (Build.VERSION.SDK_INT >= 35) {
                try {
                    startForeground(
                        NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                    )
                    return
                } catch (_: Exception) {
                    // Vendor refused mediaProcessing: fall through.
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "cinematic progress notification failed", e)
        }
    }

    private fun buildProgressNotification(
        percent: Int,
        text: String,
        indeterminate: Boolean
    ): Notification {
        ensureChannel()
        val cancelIntent = PendingIntent.getService(
            this, 41,
            Intent(this, CinematicRenderService::class.java)
                .setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = PendingIntent.getActivity(
            this, 42,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(tr("Rendering Cinematic video"))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                tr("Cancel"), cancelIntent
            )
        if (indeterminate) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, percent.coerceIn(0, 100), false)
        }
        try {
            builder.setRequestPromotedOngoing(true)
            builder.setShortCriticalText("$percent%")
            builder.setStyle(
                NotificationCompat.ProgressStyle()
                    .setProgress(percent.coerceIn(0, 100))
            )
        } catch (_: Exception) {
            // Promoted live update is best-effort.
        }
        return builder.build()
    }

    private fun notifyTerminal(
        title: String,
        text: String,
        uri: Uri?,
        retryIntensity: Float? = null
    ) {
        try {
            ensureChannel()
            val builder = NotificationCompat.Builder(this, TERMINAL_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
            if (uri != null) {
                val view = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                }
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        this, uri.hashCode(), view,
                        PendingIntent.FLAG_UPDATE_CURRENT or
                            PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            if (retryIntensity != null) {
                val retryIntent = PendingIntent.getService(
                    this, 43,
                    Intent(this, CinematicRenderService::class.java)
                        .setAction(ACTION_RETRY)
                        .putExtra(EXTRA_INTENSITY, retryIntensity),
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(
                    android.R.drawable.ic_menu_rotate,
                    tr("Retry Cinematic render"), retryIntent
                )
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID + 1, builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "cinematic terminal notification failed", e)
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, tr("Cinematic rendering"),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
        // Terminal success/failure on its own default-importance
        // channel: a failed render on the low progress channel was
        // effectively invisible (field: render "skipped" at 0%).
        if (manager.getNotificationChannel(TERMINAL_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    TERMINAL_CHANNEL_ID, tr("Cinematic rendering"),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
    }

    companion object {
        private const val TAG = "CinematicRender"
        private const val CHANNEL_ID = "cinematic_render"
        private const val TERMINAL_CHANNEL_ID = "cinematic_render_result"
        private const val NOTIFICATION_ID = 7311
        private const val ACTION_CANCEL = "it.frafol.camera.CINEMATIC_CANCEL"
        private const val ACTION_RETRY = "it.frafol.camera.CINEMATIC_RETRY"
        private const val EXTRA_SOURCE = "source"
        private const val EXTRA_INTENSITY = "intensity"
        private const val EXTRA_TAP_X = "tapX"
        private const val EXTRA_TAP_Y = "tapY"

        fun start(
            context: Context,
            source: Uri,
            intensity: Float,
            tapX: Float?,
            tapY: Float?,
            manualRetry: Boolean = false
        ) {
            // Persist BEFORE starting and clear only on success/cancel:
            // clearing on startForegroundService success meant a render
            // that failed seconds later left no job to retry and no
            // trace except a low-importance notification.
            CinematicRenderJobs.persistPending(
                context, source, intensity, tapX, tapY,
                resetAttempts = manualRetry
            )
            PhotoProcessingMonitor.cinematicErrorCleared()
            val intent = Intent(context, CinematicRenderService::class.java).apply {
                putExtra(EXTRA_SOURCE, source.toString())
                putExtra(EXTRA_INTENSITY, intensity)
                if (tapX != null && tapY != null) {
                    putExtra(EXTRA_TAP_X, tapX)
                    putExtra(EXTRA_TAP_Y, tapY)
                }
            }
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                // Background start refused: job stays persisted and
                // resumePending retries it when the app returns.
                Log.w(TAG, "cinematic render start refused, persisted", e)
                PhotoProcessingMonitor.cinematicFailed(
                    e.message ?: "render start refused"
                )
            }
        }

        fun resumePending(context: Context) {
            val now = System.currentTimeMillis()
            CinematicRenderJobs.pending(context)
                .filter { it.attempts < CinematicRenderJobs.MAX_ATTEMPTS &&
                    it.nextRetryAtMs <= now }
                .forEach { pending ->
                    start(
                        context, pending.source, pending.intensity,
                        pending.tapX, pending.tapY
                    )
                }
        }

        /** Manual retry from pill/HUD: reset attempts, render last master. */
        fun retryLast(context: Context, intensity: Float) {
            val last = CinematicRenderJobs.lastMaster(context) ?: return
            start(
                context, last.source, intensity, last.tapX, last.tapY,
                manualRetry = true
            )
        }
    }
}

/** Pending-job persistence and last-master memory for re-rendering. */
object CinematicRenderJobs {
    data class Pending(
        val source: Uri,
        val intensity: Float,
        val tapX: Float?,
        val tapY: Float?,
        val attempts: Int = 0,
        val nextRetryAtMs: Long = 0L
    )

    const val MAX_ATTEMPTS = 3

    private const val PREFS = "cinematic_render"
    private const val KEY_PENDING = "pending"
    private const val KEY_LAST_MASTER = "lastMaster"
    private const val KEY_LAST_TAP_X = "lastTapX"
    private const val KEY_LAST_TAP_Y = "lastTapY"

    @Synchronized
    fun persistPending(
        context: Context,
        source: Uri,
        intensity: Float,
        tapX: Float?,
        tapY: Float?,
        resetAttempts: Boolean = false
    ) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val array = try {
            JSONArray(prefs.getString(KEY_PENDING, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val kept = JSONArray()
        var attempts = 0
        var nextRetryAtMs = 0L
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("source") != source.toString()) {
                kept.put(item)
            } else if (!resetAttempts) {
                attempts = item.optInt("attempts", 0)
                nextRetryAtMs = item.optLong("nextRetryAtMs", 0L)
            }
        }
        kept.put(JSONObject().apply {
            put("source", source.toString())
            put("intensity", intensity.toDouble())
            put("attempts", attempts)
            put("nextRetryAtMs", nextRetryAtMs)
            if (tapX != null && tapY != null) {
                put("tapX", tapX.toDouble())
                put("tapY", tapY.toDouble())
            }
        })
        prefs.edit().putString(KEY_PENDING, kept.toString()).apply()
    }

    /**
     * Records a failed render attempt with exponential backoff and
     * returns the attempt count. The job stays persisted (never
     * silently dropped) until success, cancel or manual retry.
     */
    @Synchronized
    fun recordFailure(
        context: Context,
        source: Uri,
        intensity: Float,
        tapX: Float?,
        tapY: Float?
    ): Int {
        val existing = pending(context)
            .firstOrNull { it.source == source }
        val attempts = (existing?.attempts ?: 0) + 1
        val backoffMs = when (attempts) {
            1 -> 60_000L
            2 -> 5 * 60_000L
            else -> 15 * 60_000L
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val array = try {
            JSONArray(prefs.getString(KEY_PENDING, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val kept = JSONArray()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("source") != source.toString()) kept.put(item)
        }
        kept.put(JSONObject().apply {
            put("source", source.toString())
            put("intensity", intensity.toDouble())
            put("attempts", attempts)
            put(
                "nextRetryAtMs",
                System.currentTimeMillis() + backoffMs
            )
            if (tapX != null && tapY != null) {
                put("tapX", tapX.toDouble())
                put("tapY", tapY.toDouble())
            }
        })
        prefs.edit().putString(KEY_PENDING, kept.toString()).apply()
        return attempts
    }

    @Synchronized
    fun clearPending(context: Context, source: Uri) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val array = try {
            JSONArray(prefs.getString(KEY_PENDING, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        val kept = JSONArray()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("source") != source.toString()) kept.put(item)
        }
        prefs.edit().putString(KEY_PENDING, kept.toString()).apply()
    }

    fun pending(context: Context): List<Pending> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val array = try {
            JSONArray(prefs.getString(KEY_PENDING, "[]"))
        } catch (_: Exception) {
            JSONArray()
        }
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val source = item.optString("source").takeIf { it.isNotEmpty() }
                    ?: continue
                add(
                    Pending(
                        Uri.parse(source),
                        item.optDouble("intensity", 0.45).toFloat(),
                        if (item.has("tapX")) item.optDouble("tapX").toFloat() else null,
                        if (item.has("tapY")) item.optDouble("tapY").toFloat() else null,
                        item.optInt("attempts", 0),
                        item.optLong("nextRetryAtMs", 0L)
                    )
                )
            }
        }
    }

    fun saveLastMaster(context: Context, source: Uri, tapX: Float?, tapY: Float?) {
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_MASTER, source.toString())
        if (tapX != null && tapY != null) {
            editor.putFloat(KEY_LAST_TAP_X, tapX).putFloat(KEY_LAST_TAP_Y, tapY)
        } else {
            editor.remove(KEY_LAST_TAP_X).remove(KEY_LAST_TAP_Y)
        }
        editor.apply()
    }

    fun lastMaster(context: Context): Pending? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val source = prefs.getString(KEY_LAST_MASTER, null) ?: return null
        val hasTap = prefs.contains(KEY_LAST_TAP_X) && prefs.contains(KEY_LAST_TAP_Y)
        return Pending(
            Uri.parse(source), 0.45f,
            if (hasTap) prefs.getFloat(KEY_LAST_TAP_X, 0.5f) else null,
            if (hasTap) prefs.getFloat(KEY_LAST_TAP_Y, 0.5f) else null
        )
    }
}

/**
 * MediaCodec decode -> MODNet mask per frame -> bidirectional temporal
 * filter -> guided compose -> MediaCodec encode -> remux with the
 * master's audio copied unchanged.
 */
internal class CinematicOfflineRenderer(
    private val context: Context,
    private val master: Uri,
    private val intensity: Float,
    private val tapX: Float?,
    private val tapY: Float?,
    private val cancelled: () -> Boolean,
    private val onProgress: (Int, String) -> Unit
) {
    fun render(): Uri {
        val startedAt = SystemClock.elapsedRealtime()
        val segmenter = PersonSegmenter(
            context, PersonSegmenter.Preference.POST_MODNET
        )
        // Union-fusion partner: bench on the user's legs clips showed
        // max(MODNet, Selfie) cuts empty masks 4.1% -> 1.0% and fixes
        // the bright feet close-up collapse. Same model the preview
        // already downloaded; if unavailable, MODNet alone renders.
        val fusionSegmenter = PersonSegmenter(
            context, PersonSegmenter.Preference.PREVIEW_SELFIE
        )
        val depthEstimator = CinematicDepth(context)
        var tempVideo: File? = null
        var outputUri: Uri? = null
        try {
            onProgress(0, tr("Preparing Cinematic render…"))
            Log.i(
                TAG,
                "cinematic render start source=$master intensity=$intensity " +
                    "modnetState=${segmenter.state} " +
                    "downloadPercent=${segmenter.downloadPercent}"
            )
            check(
                segmenter.ensureReadyBlocking(
                    cancelled = cancelled,
                    onProgress = { state, percent ->
                        onProgress(
                            0,
                            tr("Downloading Cinematic model…") +
                                if (percent in 0..100) " $percent%" else ""
                        )
                        Log.i(
                            TAG,
                            "cinematic render waiting model state=$state " +
                                "downloadPercent=$percent"
                        )
                    }
                )
            ) {
                tr("Cinematic model could not be downloaded") +
                    (segmenter.lastError?.let { ": $it" } ?: "")
            }
            Log.i(
                TAG,
                "cinematic render model ready model=${segmenter.modelName} " +
                    "provider=${segmenter.delegateName}"
            )

            val info = probeMaster()
            Log.i(
                TAG,
                "cinematic render master ${info.width}x${info.height} " +
                    "rotation=${info.rotation} out=${info.outWidth}x${info.outHeight} " +
                    "durationUs=${info.durationUs} fps=${info.fps} audio=${info.hasAudio}"
            )
            tempVideo = File(
                context.cacheDir,
                "cinematic-render-${System.currentTimeMillis()}.mp4"
            )
            val fusionReady = fusionSegmenter.ensureReadyBlocking(
                timeoutMs = 30_000L, cancelled = cancelled
            )
            Log.i(TAG, "cinematic render fusion selfie ready=$fusionReady")
            // Depth is quality-critical but not master-critical: if
            // the pinned model cannot be fetched, rendering proceeds
            // with the labelled synthetic fallback instead of losing
            // the render. The master is never at risk either way.
            val depthReady = depthEstimator.ensureReadyBlocking(
                timeoutMs = 120_000L, cancelled = cancelled,
                onProgress = { state, percent ->
                    onProgress(
                        0,
                        tr("Downloading Cinematic model…") +
                            if (percent in 0..100) " $percent%" else ""
                    )
                    Log.i(
                        TAG,
                        "cinematic render waiting depth state=$state " +
                            "downloadPercent=$percent"
                    )
                }
            )
            Log.i(
                TAG,
                "cinematic render depth ready=$depthReady " +
                    "provider=${depthEstimator.providerName} " +
                    "error=${depthEstimator.lastError}"
            )
            val stats = renderVideoOnly(
                segmenter, if (fusionReady) fusionSegmenter else null,
                if (depthReady) depthEstimator else null,
                info, tempVideo
            )
            check(!cancelled()) { "cancelled" }

            val name = "CINEMATIC_" + SimpleDateFormat(
                "yyyyMMdd_HHmmss", Locale.US
            ).format(Date()) + ".mp4"
            val (uri, pfd) = RecordingStorage.createPendingVideo(context, name)
                ?: error(tr("Could not create the Cinematic video"))
            outputUri = uri
            val copied = try {
                remuxWithMasterAudio(tempVideo, pfd.fileDescriptor)
            } finally {
                try { pfd.close() } catch (_: Exception) {}
            }
            check(copied.videoSamples == stats.renderedFrames) {
                "render frame count mismatch ${copied.videoSamples} != ${stats.renderedFrames}"
            }
            check(RecordingStorage.isPlayable(context, uri)) {
                "rendered video is not playable"
            }
            RecordingStorage.publish(context, uri)
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            val secondsPer10s = if (info.durationUs > 0) {
                elapsedMs / 1000f * 10_000_000f / info.durationUs
            } else 0f
            Log.i(
                TAG,
                "cinematic render done frames=${stats.renderedFrames} " +
                    "decoded=${stats.decodedFrames} audioSamples=${copied.audioSamples} " +
                    "model=${segmenter.modelName} provider=${segmenter.delegateName} " +
                    "maskAvgMs=${stats.maskAvgMs} elapsedMs=$elapsedMs " +
                    "secondsPer10sVideo=$secondsPer10s intensity=$intensity"
            )
            onProgress(100, tr("Cinematic video ready"))
            return uri
        } catch (e: Throwable) {
            outputUri?.let { uri ->
                try { context.contentResolver.delete(uri, null, null) }
                catch (_: Exception) {}
            }
            throw e
        } finally {
            tempVideo?.delete()
            segmenter.close()
            fusionSegmenter.close()
            depthEstimator.close()
        }
    }

    private data class MasterInfo(
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationUs: Long,
        val fps: Float,
        val hasAudio: Boolean
    ) {
        val outWidth: Int get() = if (rotation % 180 == 90) height else width
        val outHeight: Int get() = if (rotation % 180 == 90) width else height
    }

    private fun probeMaster(): MasterInfo {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, master)
            val width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L
            check(width > 0 && height > 0) { "master has no video track" }
            val extractor = MediaExtractor()
            var fps = 30f
            var hasAudio = false
            try {
                extractor.setDataSource(context, master, null)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") &&
                        format.containsKey(MediaFormat.KEY_FRAME_RATE)
                    ) {
                        fps = format.getInteger(MediaFormat.KEY_FRAME_RATE)
                            .toFloat().coerceIn(1f, 120f)
                    }
                    if (mime.startsWith("audio/")) hasAudio = true
                }
            } finally {
                extractor.release()
            }
            return MasterInfo(
                width, height, rotation, durationMs * 1000L, fps, hasAudio
            )
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private data class RenderStats(
        val decodedFrames: Long,
        val renderedFrames: Long,
        val maskAvgMs: Float
    )

    private fun renderVideoOnly(
        segmenter: PersonSegmenter,
        fusionSegmenter: PersonSegmenter?,
        depthEstimator: CinematicDepth?,
        info: MasterInfo,
        tempVideo: File
    ): RenderStats {
        var gl: OfflineGl? = null
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var decoderSurface: Surface? = null
        var encoderSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var frameHandlerThread: HandlerThread? = null
        var muxerStarted = false
        var muxerTrack = -1
        var decoded = 0L
        var rendered = 0L
        var maskMsTotal = 0f
        var maskCount = 0L
        // Last filtered matte geometry, logged with progress so a
        // flipped/shrunk silhouette is visible in AppLog numbers
        // (centroidY near 0 = matte at frame top) without a video.
        var lastMaskArea = 0f
        var lastMaskCentroidY = 0f
        val totalFrames = CinematicTwoStage.estimatedFrames(
            info.durationUs, info.fps
        )
        try {
            // Encoder first: OfflineGl probes EGL configs against this
            // exact window surface (recordable/native-visual matching
            // is a config property, see OfflineGl).
            val bitrate = (info.outWidth.toLong() * info.outHeight *
                info.fps * 0.32f).toInt().coerceIn(8_000_000, 60_000_000)
            val encodeFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, info.outWidth, info.outHeight
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(
                    MediaFormat.KEY_FRAME_RATE,
                    info.fps.toInt().coerceIn(1, 120)
                )
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    setInteger(
                        MediaFormat.KEY_COLOR_STANDARD,
                        MediaFormat.COLOR_STANDARD_BT709
                    )
                    setInteger(
                        MediaFormat.KEY_COLOR_RANGE,
                        MediaFormat.COLOR_RANGE_LIMITED
                    )
                    setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER,
                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    )
                }
            }
            encoder = MediaCodec.createEncoderByType(
                MediaFormat.MIMETYPE_VIDEO_AVC
            ).apply {
                configure(encodeFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoderSurface = createInputSurface()
                start()
            }
            val glRef = OfflineGl(
                info.outWidth, info.outHeight, encoderSurface
            )
            gl = glRef
            glRef.makeCurrent()
            glRef.createPrograms()
            val slots = ArrayDeque<CinematicOfflineRendererSlot>()
            val slotPool = ArrayDeque<CinematicOfflineRendererSlot>()
            // Full bidirectional window plus one spare for the
            // decoded frame in flight (see POST_SLOT_POOL_SIZE).
            repeat(CinematicTwoStage.POST_SLOT_POOL_SIZE) {
                slotPool.addLast(glRef.createSlot(info.outWidth, info.outHeight))
            }
            val blurDivisor = 3
            val blurW = (info.outWidth / blurDivisor).coerceAtLeast(2)
            val blurH = (info.outHeight / blurDivisor).coerceAtLeast(2)
            // Background ping-pong + small level, foreground
            // ping-pong + spare. Half-float where the driver proves
            // the FBO complete, RGBA8 otherwise (logged).
            val blurSlots = List(6) {
                glRef.createSlot(blurW, blurH, preferHalfFloat = true)
            }
            val composed = glRef.createSlot(info.outWidth, info.outHeight)
            val maskTexture = glRef.createMaskTexture()
            val backgroundColourTexture = glRef.createMaskTexture()

            extractor = MediaExtractor().apply {
                setDataSource(context, master, null)
            }
            var videoTrack = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    videoFormat = format
                    break
                }
            }
            check(videoTrack >= 0 && videoFormat != null) { "no video track" }
            extractor.selectTrack(videoTrack)
            val mime = videoFormat.getString(MediaFormat.KEY_MIME)
                ?: MediaFormat.MIMETYPE_VIDEO_AVC

            val oesTexture = glRef.createOesTexture()
            val frameLatch = java.util.concurrent.Semaphore(0)
            // Dedicated callback thread, like every other GL engine
            // in the app: the render worker itself has no Looper, and
            // frame-available must never queue behind inference.
            frameHandlerThread = HandlerThread("CinematicFrameAvailable")
                .apply { start() }
            val frameHandler = Handler(frameHandlerThread!!.looper)
            surfaceTexture = SurfaceTexture(oesTexture).apply {
                setDefaultBufferSize(info.width, info.height)
                setOnFrameAvailableListener(
                    { frameLatch.release() }, frameHandler
                )
            }
            Log.i(
                TAG,
                "cinematic render codecs ready decoder=$mime " +
                    "encoder=${MediaFormat.MIMETYPE_VIDEO_AVC} " +
                    "${info.outWidth}x${info.outHeight} fps=${info.fps}"
            )
            decoderSurface = Surface(surfaceTexture)
            decoder = MediaCodec.createDecoderByType(mime).apply {
                configure(videoFormat, decoderSurface, null, 0)
                start()
            }

            muxer = MediaMuxer(
                tempVideo.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )

            // Portrait means height >= width. The old expression
            // passed landscape-ness as portrait-ness, so portrait
            // masters were analysed as 512x288 landscape bitmaps.
            val analysis = CinematicMath.analysisDimensions(
                info.outHeight >= info.outWidth
            )
            val analysisBitmap = Bitmap.createBitmap(
                analysis.first, analysis.second, Bitmap.Config.ARGB_8888
            )
            var seedX = tapX
            var seedY = tapY
            val tracker = CinematicRedesign.SubjectTracker()
            val rackFocus = CinematicRedesign.RackFocus()
            var previousDepth: FloatArray? = null
            var depthMsTotal = 0f
            var depthCount = 0L
            var cropRefinements = 0L
            val aperture = CinematicRedesign.intensityToAperture(intensity)
            var lastLogAt = SystemClock.elapsedRealtime()
            val renderStartedAt = SystemClock.elapsedRealtime()

            fun drainEncoder(endOfStream: Boolean) {
                val codec = encoder ?: return
                val mux = muxer ?: return
                val bufferInfo = MediaCodec.BufferInfo()
                // EOS drain must wait for the encoder: returning on the
                // first TRY_AGAIN left the muxer with no samples and
                // the whole render failed after the last frame.
                val deadline = SystemClock.elapsedRealtime() + 15_000L
                while (true) {
                    val index = codec.dequeueOutputBuffer(
                        bufferInfo, if (endOfStream) 10_000L else 0L
                    )
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            check(!muxerStarted) { "encoder format changed twice" }
                            muxerTrack = mux.addTrack(codec.outputFormat)
                            mux.start()
                            muxerStarted = true
                        }
                        index >= 0 -> {
                            val buffer = codec.getOutputBuffer(index)
                            if (buffer != null && bufferInfo.size > 0 &&
                                muxerStarted &&
                                bufferInfo.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                buffer.position(bufferInfo.offset)
                                buffer.limit(bufferInfo.offset + bufferInfo.size)
                                mux.writeSampleData(muxerTrack, buffer, bufferInfo)
                            }
                            val eos = bufferInfo.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(index, false)
                            if (eos) return
                        }
                        else -> {
                            if (!endOfStream) return
                            check(SystemClock.elapsedRealtime() < deadline) {
                                "encoder EOS drain timed out " +
                                    "muxerStarted=$muxerStarted rendered=$rendered"
                            }
                            check(!cancelled()) { "cancelled" }
                        }
                    }
                }
            }

            fun renderSlot(center: CinematicOfflineRendererSlot, window: List<CinematicOfflineRendererSlot>) {
                val centerIndex = window.indexOf(center)
                val temporalFrames = window.map { slot ->
                    CinematicRedesign.TemporalFrame(
                        slot.mask ?: FloatArray(slot.maskWidth * slot.maskHeight),
                        slot.luma ?: FloatArray(slot.maskWidth * slot.maskHeight),
                        slot.maskWidth, slot.maskHeight, slot.ptsUs
                    )
                }
                val temporalStart = SystemClock.elapsedRealtimeNanos()
                val filtered = CinematicRedesign.flowAlignedBidirectionalMask(
                    temporalFrames, centerIndex
                )
                val temporalMs =
                    (SystemClock.elapsedRealtimeNanos() - temporalStart) / 1_000_000f
                if (rendered % 30L == 0L) {
                    Log.i(
                        TAG,
                        "cinematic render temporal flowAlignedMs=$temporalMs " +
                            "flowBackend=" +
                            (if (CinematicNativeFlow.available) {
                                "native-pyramidal"
                            } else "kotlin-pyramidal") + " " +
                            "focus=${center.focusDisparity} aperture=$aperture"
                    )
                }
                if (center.maskWidth > 0 && center.maskHeight > 0) {
                    var areaCount = 0
                    var sumY = 0.0
                    for (y in 0 until center.maskHeight) {
                        val row = y * center.maskWidth
                        for (x in 0 until center.maskWidth) {
                            if (filtered[row + x] >= 0.5f) {
                                areaCount++
                                sumY += y
                            }
                        }
                    }
                    lastMaskArea = areaCount.toFloat() /
                        (center.maskWidth * center.maskHeight)
                    lastMaskCentroidY = if (areaCount > 0) {
                        (sumY / areaCount / center.maskHeight).toFloat()
                    } else 0f
                }
                val centerDepth = center.depth ?: CinematicRedesign
                    .fallbackDepthFromMask(
                        filtered, center.maskWidth, center.maskHeight
                    )
                val centerCoc = CinematicRedesign.circleOfConfusion(
                    centerDepth, filtered, center.focusDisparity, aperture
                )
                val centerForeground = CinematicRedesign.foregroundLayer(
                    centerDepth, filtered, center.focusDisparity
                )
                glRef.uploadPackedMask(
                    maskTexture, filtered, centerCoc, centerForeground,
                    centerDepth, center.maskWidth, center.maskHeight
                )
                if (center.backgroundColourGlBytes != null) {
                    glRef.uploadBackgroundColour(
                        backgroundColourTexture,
                        center.backgroundColourGlBytes!!,
                        center.maskWidth, center.maskHeight
                    )
                }
                glRef.compose(
                    center.texture, maskTexture, blurSlots, composed,
                    info.outWidth, info.outHeight, blurW, blurH,
                    intensity, center.maskWidth, center.maskHeight,
                    center.ptsUs / 1_000_000f,
                    // No B estimate for this frame: pass 0 so the
                    // compose keeps the subject exactly sharp
                    // instead of reusing a stale estimate.
                    backgroundColourTexture =
                        if (center.backgroundColourGlBytes != null) {
                            backgroundColourTexture
                        } else 0
                )
                // Encoder backpressure: free finished output buffers
                // before queueing another input frame. swapBuffers
                // can block when the encoder input queue is full;
                // draining first (and again after the swap) keeps
                // the single render thread from stalling against a
                // full encoder while holding unrendered slots.
                drainEncoder(false)
                val surface = encoderSurface ?: error("encoder surface missing")
                glRef.makeCurrent(surface)
                glRef.drawTextureToViewport(
                    composed.texture, info.outWidth, info.outHeight
                )
                EGLExt.eglPresentationTimeANDROID(
                    glRef.display, glRef.currentSurface(), center.ptsUs * 1000L
                )
                glRef.swapBuffers(surface)
                glRef.makeCurrent()
                center.rendered = true
                rendered++
                drainEncoder(false)
                val percent = CinematicTwoStage.renderPercent(
                    rendered, maxOf(totalFrames, rendered)
                )
                val elapsed = SystemClock.elapsedRealtime() - renderStartedAt
                val etaSec = if (rendered > 0 && totalFrames > rendered) {
                    elapsed / 1000f * (totalFrames - rendered) / rendered
                } else 0f
                onProgress(
                    percent,
                    tr(
                        "Rendering frame {0} of {1} · about {2}s left",
                        rendered, maxOf(totalFrames, rendered),
                        etaSec.toInt().coerceAtLeast(0)
                    )
                )
            }

            fun flushReady(force: Boolean) {
                // Oldest-first with full future context, planned by
                // the pure functions in CinematicTwoStage (unit
                // tested by simulation). The previous version
                // rendered slots.elementAt(lookahead) - the newest
                // frame - so the first lookahead frames never
                // rendered, never recycled, and the pool exhausted
                // a few frames into every render.
                while (true) {
                    val flags = slots.map { it.rendered }
                    val centerIndex = CinematicTwoStage
                        .nextOfflineRenderIndex(flags, force)
                    if (centerIndex != null) {
                        renderSlot(slots.elementAt(centerIndex), slots.toList())
                        continue
                    }
                    val recycle = CinematicTwoStage
                        .offlineRecycleCount(flags, force)
                    repeat(recycle) {
                        slotPool.addLast(slots.removeFirst())
                    }
                    break
                }
            }

            var inputDone = false
            var outputDone = false
            var lastDecodeProgressAt = SystemClock.elapsedRealtime()
            var lastDecodedCount = -1L
            val bufferInfo = MediaCodec.BufferInfo()
            val transform = FloatArray(16)
            while (!outputDone) {
                check(!cancelled()) { "cancelled" }
                if (decoded != lastDecodedCount) {
                    lastDecodedCount = decoded
                    lastDecodeProgressAt = SystemClock.elapsedRealtime()
                } else if (SystemClock.elapsedRealtime() -
                    lastDecodeProgressAt > 20_000L
                ) {
                    error(
                        "cinematic render decoder stalled decoded=$decoded " +
                            "rendered=$rendered inputDone=$inputDone"
                    )
                }
                if (!inputDone) {
                    val inputIndex = decoder.dequeueInputBuffer(10_000L)
                    if (inputIndex >= 0) {
                        val input = decoder.getInputBuffer(inputIndex)
                        val sampleSize = if (input != null) {
                            extractor.readSampleData(input, 0)
                        } else -1
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(
                                inputIndex, 0, 0, 0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(
                                inputIndex, 0, sampleSize,
                                extractor.sampleTime, 0
                            )
                            extractor.advance()
                        }
                    }
                }
                val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outputIndex >= 0 -> {
                        val eos = bufferInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (bufferInfo.size > 0) {
                            // Decoder backpressure: never release a
                            // decoded frame into the SurfaceTexture
                            // without a slot to copy it into. Flush
                            // ready centres (which drains the encoder)
                            // to recycle slots first; holding the
                            // decoder output buffer is what throttles
                            // the decoder, and no frame is dropped.
                            if (slotPool.isEmpty()) {
                                flushReady(force = false)
                            }
                            if (slotPool.isEmpty()) {
                                drainEncoder(false)
                                flushReady(force = false)
                            }
                            check(slotPool.isNotEmpty()) {
                                "render slot pool exhausted after flush " +
                                    "decoded=$decoded rendered=$rendered " +
                                    "window=${slots.size} " +
                                    "windowRendered=${slots.count { it.rendered }}"
                            }
                            frameLatch.drainPermits()
                            decoder.releaseOutputBuffer(outputIndex, true)
                            // Wait for the frame to actually land in the
                            // SurfaceTexture instead of sampling whatever
                            // (or nothing) was there: a missed frame
                            // here silently desyncs mask and image.
                            if (!frameLatch.tryAcquire(
                                    2, java.util.concurrent.TimeUnit.SECONDS
                                )
                            ) {
                                Log.w(
                                    TAG,
                                    "cinematic render decoder frame latch " +
                                        "timeout decoded=$decoded"
                                )
                            }
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(transform)
                            // Guaranteed by the backpressure check
                            // above, before the decoder buffer was
                            // released.
                            val slot = slotPool.removeFirst()
                            slot.ptsUs = bufferInfo.presentationTimeUs
                            slot.rendered = false
                            glRef.drawOesToSlot(
                                oesTexture, transform, slot,
                                info.outWidth, info.outHeight, info.rotation
                            )
                            glRef.readAnalysis(
                                slot, info.outWidth, info.outHeight,
                                analysisBitmap
                            )
                            val analysisPixels = IntArray(
                                analysisBitmap.width * analysisBitmap.height
                            )
                            analysisBitmap.getPixels(
                                analysisPixels, 0, analysisBitmap.width,
                                0, 0, analysisBitmap.width, analysisBitmap.height
                            )
                            val result = segmenter.segment(
                                analysisBitmap,
                                CinematicMath.MASK_LONG_SIDE
                            )
                            if (result == null) {
                                // No frame is skipped: a failed mask is
                                // an empty mask for this exact frame,
                                // and neighbours fill it bidirectionally.
                                slot.maskWidth = analysis.first
                                slot.maskHeight = analysis.second
                                slot.mask = FloatArray(analysis.first * analysis.second)
                            } else {
                                maskMsTotal += result.inferenceMs
                                maskCount++
                                var fusedMask = fusionSegmenter
                                    ?.segment(analysisBitmap, 256)
                                    ?.let { selfie ->
                                        CinematicTwoStage.fuseMax(
                                            result.mask, result.width,
                                            result.height, selfie.mask,
                                            selfie.width, selfie.height
                                        )
                                    } ?: result.mask
                                // Second pass: subject crop, then
                                // uncertain trimap tiles. Offline has
                                // no realtime budget; hair/fingers get
                                // model pixels instead of an upscale.
                                val bounds = CinematicRedesign.subjectBounds(
                                    fusedMask, result.width, result.height
                                )
                                if (bounds != null && bounds.width >= 24 &&
                                    bounds.height >= 24
                                ) {
                                    val cropBitmap = Bitmap.createBitmap(
                                        analysisBitmap,
                                        bounds.left, bounds.top,
                                        bounds.width, bounds.height
                                    )
                                    try {
                                        segmenter.segment(cropBitmap, 512)?.let { crop ->
                                            fusedMask = CinematicRedesign.mergeRefinedCrop(
                                                fusedMask, result.width, result.height,
                                                crop.mask, crop.width, crop.height,
                                                bounds
                                            )
                                            cropRefinements++
                                        }
                                    } finally {
                                        cropBitmap.recycle()
                                    }
                                    val tiles = CinematicRedesign.uncertainTiles(
                                        fusedMask, result.width, result.height,
                                        tileSize = 192, maxTiles = 2
                                    )
                                    for (tile in tiles) {
                                        if (tile.width < 24 || tile.height < 24) continue
                                        val tileBitmap = Bitmap.createBitmap(
                                            analysisBitmap,
                                            tile.left, tile.top,
                                            tile.width, tile.height
                                        )
                                        try {
                                            segmenter.segment(tileBitmap, 384)?.let { refined ->
                                                fusedMask = CinematicRedesign.mergeRefinedCrop(
                                                    fusedMask, result.width, result.height,
                                                    refined.mask, refined.width,
                                                    refined.height, tile
                                                )
                                                cropRefinements++
                                            }
                                        } finally {
                                            tileBitmap.recycle()
                                        }
                                    }
                                }
                                // Depth for this exact frame.
                                val depthResult = depthEstimator?.estimate(
                                    analysisBitmap
                                )
                                val rawDepth = depthResult?.let {
                                    depthMsTotal += it.inferenceMs
                                    depthCount++
                                    CinematicRedesign.resizePlane(
                                        it.disparity, it.width, it.height,
                                        result.width, result.height
                                    )
                                }
                                val normalisedDepth = rawDepth?.let {
                                    CinematicRedesign.normaliseDepth(it)
                                }
                                val argb = if (analysisBitmap.width == result.width &&
                                    analysisBitmap.height == result.height
                                ) analysisPixels else null
                                var tracked = tracker.update(
                                    fusedMask, result.width, result.height,
                                    tapX = if (decoded == 0L) tapX else null,
                                    tapY = if (decoded == 0L) tapY else null,
                                    argb = argb,
                                    depth = normalisedDepth
                                )
                                val tapMaskValue = if (tapX != null && tapY != null) {
                                    val tx = (tapX.coerceIn(0f, 1f) *
                                        (result.width - 1)).toInt()
                                    val ty = (tapY.coerceIn(0f, 1f) *
                                        (result.height - 1)).toInt()
                                    fusedMask.getOrElse(ty * result.width + tx) { 0f }
                                } else 1f
                                if (tapX != null && tapY != null && decoded == 0L &&
                                    (!tracked.found || tapMaskValue < 0.20f) &&
                                    argb != null
                                ) {
                                    val prompt = CinematicRedesign.promptRegionMask(
                                        argb, result.width, result.height,
                                        tapX, tapY, normalisedDepth
                                    )
                                    if (CinematicMath.subjectStats(prompt)
                                            .areaFraction > 0.0008f
                                    ) {
                                        tracker.reset()
                                        tracked = tracker.update(
                                            prompt, result.width, result.height,
                                            tapX = tapX, tapY = tapY,
                                            argb = argb, depth = normalisedDepth
                                        )
                                        Log.i(
                                            TAG,
                                            "cinematic render prompt-object subject " +
                                                "area=${tracked.state.areaFraction}"
                                        )
                                    }
                                }
                                if (tracked.found && tapX != null) {
                                    seedX = tracked.state.centroidX
                                    seedY = tracked.state.centroidY
                                }
                                val luma = if (argb != null) {
                                    CinematicRedesign.lumaPlane(
                                        argb, result.width, result.height
                                    )
                                } else FloatArray(result.width * result.height)
                                val guidedMask = if (tracked.found) {
                                    CinematicRedesign.guidedFilter(
                                        luma, tracked.mask,
                                        result.width, result.height,
                                        radius = 4, epsilon = 0.0015f
                                    )
                                } else FloatArray(result.width * result.height)
                                // Local background estimate B for
                                // every frame; GL compose solves F
                                // from the full-res sharp pixel.
                                val backgroundColourGlBytes =
                                    if (argb != null && tracked.found) {
                                        CinematicRedesign
                                            .backgroundColourToGlBytes(
                                                CinematicRedesign
                                                    .estimateBackgroundColour(
                                                        argb, guidedMask,
                                                        result.width,
                                                        result.height
                                                    ),
                                                result.width, result.height
                                            )
                                    } else null
                                val alignedDepth = if (rawDepth != null) {
                                    val (aligned, alignment) =
                                        CinematicRedesign.alignDepth(
                                            rawDepth,
                                            previousDepth?.takeIf {
                                                it.size == rawDepth.size
                                            }
                                        )
                                    previousDepth = aligned
                                    if (decoded % 30L == 0L) {
                                        Log.i(
                                            TAG,
                                            "cinematic render depth provider=" +
                                                "${depthEstimator?.providerName} " +
                                                "avgMs=${if (depthCount > 0) depthMsTotal / depthCount else 0f} " +
                                                "alignScale=${alignment.scale} " +
                                                "alignOffset=${alignment.offset} " +
                                                "cropRefinements=$cropRefinements"
                                        )
                                    }
                                    CinematicRedesign.guidedFilter(
                                        luma, aligned,
                                        result.width, result.height,
                                        radius = 4, epsilon = 0.004f
                                    )
                                } else {
                                    previousDepth = null
                                    CinematicRedesign.fallbackDepthFromMask(
                                        guidedMask, result.width, result.height
                                    )
                                }
                                slot.maskWidth = result.width
                                slot.maskHeight = result.height
                                slot.mask = guidedMask
                                slot.luma = luma
                                slot.depth = alignedDepth
                                slot.backgroundColourGlBytes =
                                    backgroundColourGlBytes
                                slot.focusDisparity = rackFocus.update(
                                    CinematicRedesign.focusDisparity(
                                        alignedDepth, guidedMask
                                    )
                                )
                            }
                            slots.addLast(slot)
                            decoded++
                            flushReady(force = false)
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastLogAt >= 5_000L) {
                                lastLogAt = now
                                Log.i(
                                    TAG,
                                    "cinematic render progress decoded=$decoded " +
                                        "rendered=$rendered total~$totalFrames " +
                                        "model=${segmenter.modelName} " +
                                        "provider=${segmenter.delegateName} " +
                                        "maskAvgMs=${if (maskCount > 0) maskMsTotal / maskCount else 0f} " +
                                        "window=${slots.size} pool=${slotPool.size} " +
                                        "maskArea=$lastMaskArea " +
                                        "maskCentroidY=$lastMaskCentroidY"
                                )
                            }
                        } else {
                            decoder.releaseOutputBuffer(outputIndex, false)
                        }
                        if (eos) outputDone = true
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.i(TAG, "decoder format ${decoder.outputFormat}")
                    }
                }
            }
            flushReady(force = true)
            check(decoded > 0L) {
                "cinematic render decoded zero frames from master"
            }
            check(rendered == decoded) {
                "rendered $rendered of $decoded decoded frames"
            }
            Log.i(
                TAG,
                "cinematic render frames done decoded=$decoded rendered=$rendered"
            )
            encoder.signalEndOfInputStream()
            drainEncoder(endOfStream = true)
            check(muxerStarted) {
                "cinematic render encoder produced no output format " +
                    "rendered=$rendered"
            }
            muxer.stop()
            check(tempVideo.length() > 0L) {
                "cinematic render temp video empty"
            }
            return RenderStats(
                decoded, rendered,
                if (maskCount > 0) maskMsTotal / maskCount else 0f
            )
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
            try { decoderSurface?.release() } catch (_: Exception) {}
            try { encoderSurface?.release() } catch (_: Exception) {}
            try { surfaceTexture?.release() } catch (_: Exception) {}
            try { frameHandlerThread?.quitSafely() } catch (_: Exception) {}
            gl?.release()
        }
    }

    private data class CopyStats(val videoSamples: Long, val audioSamples: Long)

    /**
     * Remux: rendered video samples + master audio samples, both copied
     * compressed. Audio PTS/flags are the master's own, so sync is the
     * master's sync and no audio generation is lost.
     */
    private fun remuxWithMasterAudio(
        renderedVideo: File,
        outputFd: java.io.FileDescriptor
    ): CopyStats {
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            videoExtractor.setDataSource(renderedVideo.absolutePath)
            audioExtractor.setDataSource(context, master, null)
            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until videoExtractor.trackCount) {
                val mime = videoExtractor.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) { videoTrack = i; break }
            }
            for (i in 0 until audioExtractor.trackCount) {
                val mime = audioExtractor.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { audioTrack = i; break }
            }
            check(videoTrack >= 0) { "rendered video track missing" }
            videoExtractor.selectTrack(videoTrack)
            if (audioTrack >= 0) audioExtractor.selectTrack(audioTrack)

            muxer = MediaMuxer(
                outputFd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            val outVideo = muxer.addTrack(videoExtractor.getTrackFormat(videoTrack))
            val outAudio = if (audioTrack >= 0) {
                muxer.addTrack(audioExtractor.getTrackFormat(audioTrack))
            } else -1
            muxer.start()

            // A 1080p keyframe at render bitrate can exceed 1 MB;
            // readSampleData throws if the buffer is smaller than the
            // sample, which would fail the render in the remux pass.
            val maxSample = listOf(
                videoExtractor.getTrackFormat(videoTrack),
                if (audioTrack >= 0) {
                    audioExtractor.getTrackFormat(audioTrack)
                } else null
            ).filterNotNull().maxOfOrNull { format ->
                if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                } else 0
            } ?: 0
            val buffer = ByteBuffer.allocate(
                maxOf(4 * 1024 * 1024, maxSample)
            )
            val info = MediaCodec.BufferInfo()
            var videoSamples = 0L
            var audioSamples = 0L
            var videoDone = false
            var audioDone = audioTrack < 0
            while (!videoDone || !audioDone) {
                check(!cancelled()) { "cancelled" }
                val videoPts = if (videoDone) Long.MAX_VALUE
                else videoExtractor.sampleTime
                val audioPts = if (audioDone) Long.MAX_VALUE
                else audioExtractor.sampleTime
                if (videoPts < 0L) videoDone = true
                if (audioPts < 0L) audioDone = true
                if (videoDone && audioDone) break
                if (!videoDone && (audioDone || videoPts <= audioPts)) {
                    buffer.clear()
                    val size = videoExtractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        videoDone = true
                    } else {
                        info.set(
                            0, size, videoExtractor.sampleTime,
                            videoExtractor.sampleFlags
                        )
                        muxer.writeSampleData(outVideo, buffer, info)
                        videoSamples++
                        videoExtractor.advance()
                    }
                } else if (!audioDone) {
                    buffer.clear()
                    val size = audioExtractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        audioDone = true
                    } else {
                        info.set(
                            0, size, audioExtractor.sampleTime,
                            audioExtractor.sampleFlags
                        )
                        muxer.writeSampleData(outAudio, buffer, info)
                        audioSamples++
                        audioExtractor.advance()
                    }
                }
            }
            muxer.stop()
            return CopyStats(videoSamples, audioSamples)
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    companion object {
        private const val TAG = "CinematicRender"
    }
}

/** Minimal EGL/GLES2 context for the offline renderer. */
internal class OfflineGl(
    private val width: Int,
    private val height: Int,
    windowSurface: Surface? = null
) {
    val display: EGLDisplay
    private val config: EGLConfig
    private val context: EGLContext
    private val pbuffer: EGLSurface
    private var current: EGLSurface
    private var oesProgram = 0
    private var downProgram = 0
    private var kawaseProgram = 0
    private var composeProgram = 0
    private var copyProgram = 0
    private val eglSurfaces = mutableMapOf<Surface, EGLSurface>()

    private val positions: FloatBuffer = floatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    private val texCoords: FloatBuffer = floatBuffer(
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    )

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) {
            "eglInitialize failed"
        }
        // EGL_RECORDABLE_ANDROID (0x3142) is a CONFIG attribute, not a
        // window-surface attribute. Passing it to
        // eglCreateWindowSurface fails with EGL_BAD_ATTRIBUTE
        // (0x3004) on the Edge 60 Pro -- the exact field error that
        // killed every offline render at the first composed frame.
        // Choose a recordable config up front, probe each candidate
        // against the real encoder window surface (native-visual
        // matching included), and fall back to plain configs only if
        // no recordable config can create context+pbuffer+window.
        fun attribs(recordable: Boolean, alpha: Int): IntArray {
            val list = mutableListOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, alpha,
                EGL14.EGL_DEPTH_SIZE, 0,
                EGL14.EGL_STENCIL_SIZE, 0
            )
            if (recordable) {
                list += EGL_RECORDABLE_ANDROID
                list += 1
            }
            list += EGL14.EGL_NONE
            return list.toIntArray()
        }
        fun configAttrib(cfg: EGLConfig, attribute: Int): Int {
            val value = IntArray(1)
            return if (EGL14.eglGetConfigAttrib(
                    display, cfg, attribute, value, 0
                )
            ) value[0] else -1
        }
        val candidates = mutableListOf<EGLConfig>()
        for (set in listOf(
            attribs(recordable = true, alpha = 8),
            attribs(recordable = false, alpha = 8),
            attribs(recordable = true, alpha = 0),
            attribs(recordable = false, alpha = 0)
        )) {
            val found = arrayOfNulls<EGLConfig>(64)
            val count = IntArray(1)
            if (EGL14.eglChooseConfig(
                    display, set, 0, found, 0, found.size, count, 0
                )
            ) {
                for (i in 0 until count[0]) {
                    found[i]?.let { cfg ->
                        if (candidates.none { it === cfg }) candidates += cfg
                    }
                }
            }
        }
        check(candidates.isNotEmpty()) { "no EGL config" }
        fun score(cfg: EGLConfig): Int {
            var score = 0
            if (configAttrib(cfg, EGL_RECORDABLE_ANDROID) == 1) score += 8
            if (configAttrib(cfg, EGL14.EGL_ALPHA_SIZE) == 8) score += 4
            if (configAttrib(cfg, EGL_NATIVE_VISUAL_ID) != 0 &&
                configAttrib(cfg, EGL_NATIVE_VISUAL_ID) != -1
            ) score += 2
            if (configAttrib(cfg, EGL14.EGL_CONFIG_CAVEAT) ==
                EGL14.EGL_NONE
            ) score += 1
            return score
        }
        var chosenConfig: EGLConfig? = null
        var chosenContext: EGLContext? = null
        var chosenPbuffer: EGLSurface? = null
        var lastError = 0
        for (cfg in candidates.sortedByDescending { score(it) }) {
            val ctx = EGL14.eglCreateContext(
                display, cfg, EGL14.EGL_NO_CONTEXT,
                intArrayOf(
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE
                ), 0
            )
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                lastError = EGL14.eglGetError()
                continue
            }
            val pbuf = EGL14.eglCreatePbufferSurface(
                display, cfg,
                intArrayOf(
                    EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16,
                    EGL14.EGL_NONE
                ), 0
            )
            if (pbuf == EGL14.EGL_NO_SURFACE) {
                lastError = EGL14.eglGetError()
                EGL14.eglDestroyContext(display, ctx)
                continue
            }
            var window: EGLSurface? = null
            if (windowSurface != null) {
                // Surface attributes: EGL_NONE only. Recordable lives
                // on the config (above), never here.
                window = EGL14.eglCreateWindowSurface(
                    display, cfg, windowSurface,
                    intArrayOf(EGL14.EGL_NONE), 0
                )
                if (window == EGL14.EGL_NO_SURFACE) {
                    lastError = EGL14.eglGetError()
                    EGL14.eglDestroySurface(display, pbuf)
                    EGL14.eglDestroyContext(display, ctx)
                    continue
                }
            }
            chosenConfig = cfg
            chosenContext = ctx
            chosenPbuffer = pbuf
            if (windowSurface != null && window != null) {
                eglSurfaces[windowSurface] = window
            }
            break
        }
        check(chosenConfig != null && chosenContext != null &&
            chosenPbuffer != null) {
            "no usable EGL config candidates=${candidates.size} " +
                "lastError=0x${Integer.toHexString(lastError)}"
        }
        config = chosenConfig
        context = chosenContext
        pbuffer = chosenPbuffer
        current = pbuffer
        Log.i(
            TAG,
            "offline EGL config recordable=" +
                "${configAttrib(config, EGL_RECORDABLE_ANDROID)} " +
                "nativeVisual=${configAttrib(config, EGL_NATIVE_VISUAL_ID)} " +
                "rgba=${configAttrib(config, EGL14.EGL_RED_SIZE)}/" +
                "${configAttrib(config, EGL14.EGL_GREEN_SIZE)}/" +
                "${configAttrib(config, EGL14.EGL_BLUE_SIZE)}/" +
                "${configAttrib(config, EGL14.EGL_ALPHA_SIZE)} " +
                "surfaceType=${configAttrib(config, EGL14.EGL_SURFACE_TYPE)} " +
                "candidates=${candidates.size}"
        )
        makeCurrent()
    }

    fun makeCurrent(surface: Surface? = null) {
        val target = if (surface == null) {
            pbuffer
        } else {
            // Encoder surface wrapper is created once per render call
            // (usually already probed in init) and cached by identity.
            // Recordable is a config attribute chosen in init; passing
            // it as a surface attribute is EGL_BAD_ATTRIBUTE (0x3004).
            eglSurfaces.getOrPut(surface) {
                val created = EGL14.eglCreateWindowSurface(
                    display, config, surface,
                    intArrayOf(EGL14.EGL_NONE), 0
                )
                check(created != EGL14.EGL_NO_SURFACE) {
                    "eglCreateWindowSurface failed " +
                        "error=0x${Integer.toHexString(EGL14.eglGetError())}"
                }
                created
            }
        }
        check(
            EGL14.eglMakeCurrent(display, target, target, context)
        ) {
            "eglMakeCurrent failed " +
                "error=0x${Integer.toHexString(EGL14.eglGetError())}"
        }
        current = target
    }

    fun currentSurface(): EGLSurface = current

    fun swapBuffers(surface: Surface) {
        val target = eglSurfaces[surface]
            ?: error("encoder EGL surface missing")
        check(EGL14.eglSwapBuffers(display, target)) {
            "eglSwapBuffers failed " +
                "error=0x${Integer.toHexString(EGL14.eglGetError())}"
        }
    }

    private companion object {
        // EGL_ANDROID_recordable config attribute: required for
        // MediaCodec input surfaces on several drivers; not in the
        // EGL14 constants. Never pass it as a surface attribute.
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val EGL_NATIVE_VISUAL_ID = 0x302E
        const val GL_RGBA16F_EXT = 0x881A
        const val GL_HALF_FLOAT_OES = 0x8D61
        private const val TAG = "CinematicRender"
    }

    fun createPrograms() {
        oesProgram = program(
            CinematicOfflineShaders.oesVertex,
            CinematicOfflineShaders.oesFragment
        )
        downProgram = program(
            GlVideoShaders.cinematicVertex,
            GlVideoShaders.cinematicDownsampleFragment
        )
        kawaseProgram = program(
            GlVideoShaders.cinematicVertex,
            GlVideoShaders.cinematicDiskBokehFragment
        )
        composeProgram = program(
            GlVideoShaders.cinematicVertex,
            GlVideoShaders.cinematicComposeFragment
        )
        copyProgram = program(
            GlVideoShaders.cinematicVertex,
            CinematicOfflineShaders.copyFragment
        )
    }

    class GlSlot(val texture: Int, val fbo: Int)

    fun createSlot(
        w: Int,
        h: Int,
        preferHalfFloat: Boolean = false
    ): CinematicOfflineRendererSlot {
        val texture = createTexture(w, h, preferHalfFloat)
        val fbos = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texture, 0
        )
        val complete = GLES20.glCheckFramebufferStatus(
            GLES20.GL_FRAMEBUFFER
        ) == GLES20.GL_FRAMEBUFFER_COMPLETE
        if (!complete && preferHalfFloat) {
            // Driver cannot render RGBA16F: fall back to RGBA8 for
            // this slot instead of failing the whole render.
            Log.w(TAG, "offline RGBA16F FBO incomplete, falling back RGBA8")
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glDeleteFramebuffers(1, fbos, 0)
            GLES20.glDeleteTextures(1, intArrayOf(texture), 0)
            return createSlot(w, h, preferHalfFloat = false)
        }
        check(complete) { "offline FBO incomplete" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return CinematicOfflineRendererSlot(texture, fbos[0])
    }

    private var halfFloatLogged = false

    private fun createTexture(
        w: Int,
        h: Int,
        preferHalfFloat: Boolean = false
    ): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[0])
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        if (preferHalfFloat) {
            // FP16 where supported: probe with a real FBO below in
            // createSlot; texture allocation alone is not proof.
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GL_RGBA16F_EXT, w, h, 0,
                GLES20.GL_RGBA, GL_HALF_FLOAT_OES, null
            )
            if (!halfFloatLogged) {
                halfFloatLogged = true
                Log.i(TAG, "offline bokeh targets requesting RGBA16F")
            }
        } else {
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
        }
        return textures[0]
    }

    fun createOesTexture(): Int {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        return textures[0]
    }

    fun createMaskTexture(): Int = createTexture(2, 2)

    fun uploadBackgroundColour(
        texture: Int,
        glBytes: ByteArray,
        w: Int,
        h: Int
    ) {
        if (w <= 0 || h <= 0 || glBytes.size < w * h * 4) return
        val bytes = ByteBuffer.allocateDirect(w * h * 4)
            .order(ByteOrder.nativeOrder())
        bytes.put(glBytes, 0, w * h * 4).position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes
        )
    }

    fun uploadPackedMask(
        texture: Int,
        mask: FloatArray,
        coc: FloatArray?,
        foreground: FloatArray?,
        depth: FloatArray?,
        w: Int,
        h: Int
    ) {
        // Shared packing with preview: R=matte, G=CoC,
        // B=foreground, A=disparity; rows flipped for GL.
        val bytes = ByteBuffer.allocateDirect(w * h * 4)
            .order(ByteOrder.nativeOrder())
        bytes.put(
            CinematicMath.packedMaskToGlBytes(mask, coc, foreground, depth, w, h)
        )
        bytes.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bytes
        )
    }

    fun drawOesToSlot(
        oesTexture: Int,
        transform: FloatArray,
        slot: CinematicOfflineRendererSlot,
        w: Int,
        h: Int,
        rotation: Int
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, slot.fbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(oesProgram)
        bindQuad(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniform1i(
            GLES20.glGetUniformLocation(oesProgram, "uTex"), 0
        )
        GLES20.glUniformMatrix4fv(
            GLES20.glGetUniformLocation(oesProgram, "uStm"),
            1, false, transform, 0
        )
        val radians = Math.toRadians(rotation.toDouble())
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(oesProgram, "uRotCos"),
            kotlin.math.cos(radians).toFloat()
        )
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(oesProgram, "uRotSin"),
            kotlin.math.sin(radians).toFloat()
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    fun readAnalysis(
        slot: CinematicOfflineRendererSlot,
        sceneW: Int,
        sceneH: Int,
        bitmap: Bitmap
    ) {
        // Downsample scene into a scratch slot at analysis size, then
        // read it back. The scratch is reused across frames.
        val scratch = analysisSlot ?: createSlot(bitmap.width, bitmap.height)
            .also { analysisSlot = it }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, scratch.fbo)
        GLES20.glViewport(0, 0, bitmap.width, bitmap.height)
        GLES20.glUseProgram(copyProgram)
        bindQuad(copyProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, slot.texture)
        GLES20.glUniform1i(
            GLES20.glGetUniformLocation(copyProgram, "uTex"), 0
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        val buffer = ByteBuffer.allocateDirect(bitmap.width * bitmap.height * 4)
            .order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(
            0, 0, bitmap.width, bitmap.height,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        buffer.position(0)
        val flipped = CinematicMath.flipRgbaRows(
            ByteArray(buffer.remaining()).also { buffer.get(it) },
            bitmap.width, bitmap.height
        )
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(flipped))
    }

    private var analysisSlot: CinematicOfflineRendererSlot? = null

    fun compose(
        sceneTexture: Int,
        maskTexture: Int,
        blurSlots: List<CinematicOfflineRendererSlot>,
        composed: CinematicOfflineRendererSlot,
        outW: Int,
        outH: Int,
        blurW: Int,
        blurH: Int,
        intensity: Float,
        maskW: Int,
        maskH: Int,
        timeSeconds: Float = 0f,
        backgroundColourTexture: Int = 0
    ) {
        val effect = intensity.coerceIn(0f, 1f)
        fun downsampleLayer(target: CinematicOfflineRendererSlot, layerMode: Float) {
            drawPass(downProgram, target, blurW, blurH) {
                bindTexture(downProgram, "uSceneTex", 0, sceneTexture)
                bindTexture(downProgram, "uMaskTex", 1, maskTexture)
                uniform2f(
                    downProgram, "uSceneTexel",
                    1f / outW.coerceAtLeast(1), 1f / outH.coerceAtLeast(1)
                )
                uniform2f(
                    downProgram, "uMaskTexel",
                    1f / maskW.coerceAtLeast(1), 1f / maskH.coerceAtLeast(1)
                )
                uniform1f(downProgram, "uMaskDilate", 1.5f)
                uniform1f(downProgram, "uLayerMode", layerMode)
            }
        }
        fun diskBlur(
            source: CinematicOfflineRendererSlot,
            ping: CinematicOfflineRendererSlot,
            snapshot: CinematicOfflineRendererSlot,
            radiusScale: Float
        ): CinematicOfflineRendererSlot {
            var src = source
            var dst = ping
            val baseRadius = (0.65f + effect * 4.2f) * radiusScale
            repeat(6) { pass ->
                val radius = baseRadius * (1f + pass * 0.55f)
                drawPass(kawaseProgram, dst, blurW, blurH) {
                    bindTexture(kawaseProgram, "uTex", 0, src.texture)
                    uniform2f(
                        kawaseProgram, "uOffset",
                        radius / blurW, radius / blurH
                    )
                }
                val tmp = src; src = dst; dst = tmp
                if (pass == 1) {
                    drawPass(kawaseProgram, snapshot, blurW, blurH) {
                        bindTexture(kawaseProgram, "uTex", 0, src.texture)
                        uniform2f(kawaseProgram, "uOffset", 0f, 0f)
                    }
                }
            }
            return src
        }
        downsampleLayer(blurSlots[0], 0f)
        val bgLarge = diskBlur(blurSlots[0], blurSlots[1], blurSlots[2], 1f)
        downsampleLayer(blurSlots[3], 1f)
        val foreground = diskBlur(blurSlots[3], blurSlots[4], blurSlots[5], 0.8f)
        drawPass(composeProgram, composed, outW, outH) {
            bindTexture(composeProgram, "uSceneTex", 0, sceneTexture)
            bindTexture(composeProgram, "uBlurTex", 1, bgLarge.texture)
            bindTexture(composeProgram, "uMaskTex", 2, maskTexture)
            bindTexture(composeProgram, "uBlurSmallTex", 3, blurSlots[2].texture)
            bindTexture(composeProgram, "uForegroundTex", 4, foreground.texture)
            bindTexture(
                composeProgram, "uBackgroundColourTex", 5,
                if (backgroundColourTexture != 0) {
                    backgroundColourTexture
                } else maskTexture
            )
            uniform1f(
                composeProgram, "uHasBackgroundColour",
                if (backgroundColourTexture != 0) 1f else 0f
            )
            uniform2f(composeProgram, "uSubjectCentroid", 0.5f, 0.5f)
            uniform2f(
                composeProgram, "uMaskTexel",
                1f / maskW.coerceAtLeast(1), 1f / maskH.coerceAtLeast(1)
            )
            uniform1f(composeProgram, "uMaskDilate", 1.5f)
            uniform1f(composeProgram, "uEffectAlpha", 1f)
            uniform1f(composeProgram, "uDebugView", 0f)
            uniform1f(composeProgram, "uGuidedTaps", 25f)
            uniform1f(composeProgram, "uTime", timeSeconds)
        }
    }

    fun drawTextureToViewport(texture: Int, w: Int, h: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(copyProgram)
        bindQuad(copyProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(
            GLES20.glGetUniformLocation(copyProgram, "uTex"), 0
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private inline fun drawPass(
        program: Int,
        target: CinematicOfflineRendererSlot,
        w: Int,
        h: Int,
        bind: () -> Unit
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.fbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(program)
        bindQuad(program)
        bind()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun bindTexture(program: Int, name: String, unit: Int, texture: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, name), unit)
    }

    private fun uniform1f(program: Int, name: String, value: Float) {
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, name), value)
    }

    private fun uniform1i(program: Int, name: String, value: Int) {
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, name), value)
    }

    private fun uniform2f(program: Int, name: String, x: Float, y: Float) {
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, name), x, y)
    }

    private fun bindQuad(program: Int) {
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        val tex = GLES20.glGetAttribLocation(program, "aTex")
        if (pos >= 0) {
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, positions)
        }
        if (tex >= 0) {
            GLES20.glEnableVertexAttribArray(tex)
            GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        }
    }

    private fun program(vertex: String, fragment: String): Int {
        fun shader(type: Int, source: String): Int {
            val id = GLES20.glCreateShader(type)
            GLES20.glShaderSource(id, source)
            GLES20.glCompileShader(id)
            val status = IntArray(1)
            GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) {
                "offline shader compile: ${GLES20.glGetShaderInfoLog(id)}"
            }
            return id
        }
        val id = GLES20.glCreateProgram()
        GLES20.glAttachShader(id, shader(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(id, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(id)
        val status = IntArray(1)
        GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) {
            "offline program link: ${GLES20.glGetProgramInfoLog(id)}"
        }
        return id
    }

    fun release() {
        try {
            makeCurrent()
            eglSurfaces.values.forEach {
                EGL14.eglDestroySurface(display, it)
            }
            eglSurfaces.clear()
            EGL14.eglDestroySurface(display, pbuffer)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
        } catch (_: Exception) {}
    }

    private fun floatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(values)
                position(0)
            }

}

/** GL texture/FBO slot shared by the offline renderer. */
internal class CinematicOfflineRendererSlot(
    val texture: Int,
    val fbo: Int,
    var ptsUs: Long = -1L,
    var mask: FloatArray? = null,
    var maskWidth: Int = 0,
    var maskHeight: Int = 0,
    var luma: FloatArray? = null,
    var depth: FloatArray? = null,
    var backgroundColourGlBytes: ByteArray? = null,
    var focusDisparity: Float = 0.65f,
    var rendered: Boolean = false
)

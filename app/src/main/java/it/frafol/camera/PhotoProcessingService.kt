package it.frafol.camera

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import it.frafol.camera.AppLog as Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

data class PhotoProcessingRequest(
    val jpegBytes: ByteArray,
    val fallbackRotationDeg: Int,
    val mirrorHorizontal: Boolean,
    val strength: Float,
    val jpegQuality: Int,
    val displayNamePrefix: String,
    val colorBoost: Float = 0f,
    val colorBoostExtra: Float = 0f,
    val cropZoom: Float = 1f,
    val neuralDenoise: Boolean = false,
    val fallbackSensorIso: Int = 0,
    val fallbackExposureSeconds: Double = 0.0,
    val resultLabel: String = "Photo saved to Gallery",
    /**
     * Motion Photo MP4 extracted around the shutter, composed onto the
     * processed JPEG after saving. Processing re-encodes the JPEG, so
     * composing before queueing would strip the XMP container and
     * orphan the video; the MP4 therefore travels with the request
     * (persisted beside the queued JPEG) and composition is last.
     */
    val motionMp4Bytes: ByteArray? = null,
    val motionPresentationUs: Long = -1L
)

data class PhotoProcessingResult(val uri: Uri, val label: String)

/** Pure queue policy, kept separate so ordering/retry decisions are unit-testable. */
internal object PhotoQueuePolicy {
    /** Total processing attempts before a queued photo is given up on (poison-photo guard). */
    const val MAX_ATTEMPTS = 3

    /** Attempt number about to be made (1-based), counted before processing. */
    fun attemptsBeforeProcessing(currentAttempts: Int): Int =
        currentAttempts.coerceAtLeast(0) + 1

    fun attemptsAfterFailure(currentAttempts: Int): Int = attemptsBeforeProcessing(currentAttempts)

    fun shouldGiveUp(attempts: Int): Boolean = attempts >= MAX_ATTEMPTS

    /**
     * A manifest already at the cap means every processing attempt died
     * with the process (or failed): save the original unprocessed
     * instead of starting another attempt that may crash again.
     */
    fun shouldSaveOriginalWithoutProcessing(currentAttempts: Int): Boolean =
        currentAttempts.coerceAtLeast(0) >= MAX_ATTEMPTS

    /**
     * Queue files may be deleted only after the original is safely in
     * the Gallery. If saving failed (e.g. storage full), the JPEG and
     * manifest stay queued for the next launch: that path only retries
     * saving the original, never processing, so it cannot crash-loop.
     */
    fun shouldDeleteQueuedFiles(savedUriPresent: Boolean): Boolean = savedUriPresent

    /** Oldest first (by enqueue date, not by random UUID file name); name breaks ties deterministically. */
    fun <T> sortedByDate(items: List<T>, createdAtMs: (T) -> Long, name: (T) -> String): List<T> =
        items.sortedWith(compareBy<T> { createdAtMs(it) }.thenBy { name(it) })
}

/** Durable, app-private input queue plus a service that survives the camera Activity closing. */
object PhotoProcessingQueue {
    private const val TAG = "PhotoProcessingQueue"
    private const val DIR_NAME = "photo-processing-queue"
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _completed = MutableSharedFlow<PhotoProcessingResult>(extraBufferCapacity = 8)
    val completed = _completed.asSharedFlow()
    private val _failed = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Localized message for a photo that could not be saved at all (shown as a toast). */
    val failed = _failed.asSharedFlow()

    private fun directory(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME)

    fun enqueue(context: Context, request: PhotoProcessingRequest): String? {
        val app = context.applicationContext
        val dir = directory(app)
        val id = UUID.randomUUID().toString()
        val metadata = File(dir, "$id.json")
        val jpeg = File(dir, "$id.jpg")
        val temp = File(dir, "$id.jpg.tmp")
        val motionMp4 = File(dir, "$id.mp4")
        val motionTemp = File(dir, "$id.mp4.tmp")
        try {
            if (!dir.exists() && !dir.mkdirs()) throw IllegalStateException("Cannot create photo queue")
            val json = JSONObject()
                .put("id", id)
                .put("createdAt", System.currentTimeMillis())
                .put("attempts", 0)
                .put("rotation", request.fallbackRotationDeg)
                .put("mirror", request.mirrorHorizontal)
                .put("strength", request.strength.toDouble())
                .put("quality", request.jpegQuality)
                .put("prefix", request.displayNamePrefix)
                .put("colorBoost", request.colorBoost.toDouble())
                .put("colorBoostExtra", request.colorBoostExtra.toDouble())
                .put("cropZoom", request.cropZoom.toDouble())
                .put("neural", request.neuralDenoise)
                .put("iso", request.fallbackSensorIso)
                .put("exposureSeconds", request.fallbackExposureSeconds)
                .put("resultLabel", request.resultLabel)
                .put("motionPresentationUs", request.motionPresentationUs)
            FileOutputStream(metadata).use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }

            // Start the foreground service while the shutter interaction still has the app in front.
            ContextCompat.startForegroundService(app, Intent(app, PhotoProcessingService::class.java))
            writerScope.launch {
                try {
                    // Motion MP4 first: the service starts on the JPEG
                    // appearing, and composition needs the MP4 beside it.
                    val motionBytes = request.motionMp4Bytes
                    if (motionBytes != null && motionBytes.isNotEmpty()) {
                        try {
                            FileOutputStream(motionTemp).use { out ->
                                out.write(motionBytes)
                                out.fd.sync()
                            }
                            if (!motionTemp.renameTo(motionMp4)) {
                                throw IllegalStateException("Cannot commit queued Motion MP4")
                            }
                            Log.i(TAG, "queued Motion MP4 id=$id bytes=${motionBytes.size} presentationUs=${request.motionPresentationUs}")
                        } catch (motionError: Throwable) {
                            // The photo itself must not be lost over its
                            // motion clip: queue the JPEG without it.
                            Log.e(TAG, "could not persist Motion MP4 id=$id; queueing plain photo", motionError)
                            motionTemp.delete()
                            motionMp4.delete()
                        }
                    }
                    FileOutputStream(temp).use { out ->
                        out.write(request.jpegBytes)
                        out.fd.sync()
                    }
                    if (!temp.renameTo(jpeg)) throw IllegalStateException("Cannot commit queued JPEG")
                    Log.i(TAG, "queued photo id=$id bytes=${request.jpegBytes.size} neural=${request.neuralDenoise}")
                } catch (error: Throwable) {
                    // enqueue() already returned, so the caller believes this photo is
                    // safe. Persisting the queue copy failed: save the untouched
                    // original to the Gallery instead of silently dropping the shot,
                    // and tell the user if even that is impossible.
                    Log.e(TAG, "could not persist queued photo id=$id; saving original", error)
                    val savedRawUri = try {
                        PhotoEnhancer.saveRaw(app, request.jpegBytes, request.displayNamePrefix + ".jpg")
                    } catch (saveError: Throwable) {
                        Log.e(TAG, "could not save original for queued photo id=$id", saveError)
                        null
                    }
                    // Even on this fallback the Motion clip is preserved:
                    // compose it onto the saved original.
                    val uri = if (savedRawUri != null &&
                        request.motionMp4Bytes != null && request.motionPresentationUs >= 0L
                    ) {
                        MotionPhotoComposer.composeSavedPhoto(
                            app, savedRawUri, request.displayNamePrefix,
                            request.motionMp4Bytes, request.motionPresentationUs
                        ) ?: savedRawUri
                    } else {
                        savedRawUri
                    }
                    metadata.delete()
                    temp.delete()
                    motionTemp.delete()
                    motionMp4.delete()
                    if (uri != null) {
                        completed(uri, request.resultLabel)
                    } else {
                        failed(tr("Photo error: {0}", tr("try again")))
                    }
                }
            }
            return id
        } catch (error: Throwable) {
            Log.e(TAG, "could not queue post-processing", error)
            metadata.delete()
            temp.delete()
            jpeg.delete()
            motionTemp.delete()
            motionMp4.delete()
            return null
        }
    }

    /** Called only while the Activity is visible, to resume work left by a process restart. */
    fun resumePending(context: Context) {
        val app = context.applicationContext
        val pending = directory(app).listFiles()?.any { it.extension == "json" } == true
        if (!pending) return
        try {
            ContextCompat.startForegroundService(app, Intent(app, PhotoProcessingService::class.java))
            Log.i(TAG, "resuming persisted photo queue")
        } catch (error: Throwable) {
            Log.e(TAG, "could not resume persisted photo queue", error)
        }
    }

    /** Pending manifests, oldest photo first. Legacy manifests without a date use the file time. */
    internal fun jobs(context: Context): List<File> {
        val manifests = directory(context).listFiles()
            ?.filter { it.isFile && it.extension == "json" }
            .orEmpty()
        if (manifests.size < 2) return manifests
        val createdAt = manifests.associateWith { manifest ->
            read(manifest)?.optLong("createdAt", 0L)?.takeIf { it > 0L } ?: manifest.lastModified()
        }
        return PhotoQueuePolicy.sortedByDate(manifests, { createdAt[it] ?: it.lastModified() }, { it.name })
    }

    internal fun count(context: Context): Int = directory(context).listFiles()
        ?.count { it.isFile && it.extension == "json" } ?: 0

    /**
     * Increments the attempt counter and fsyncs it to disk BEFORE the
     * photo is processed, returning the new count, or null if the count
     * could not be persisted. Counting only after a caught failure left
     * a crash loop: a photo that killed the process mid-processing was
     * retried forever because its attempt was never recorded.
     */
    internal fun beginAttempt(manifest: File, json: JSONObject): Int? {
        val attempts = PhotoQueuePolicy.attemptsBeforeProcessing(json.optInt("attempts", 0))
        return try {
            if (json.optLong("createdAt", 0L) <= 0L) json.put("createdAt", manifest.lastModified())
            json.put("attempts", attempts)
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            val temp = File(manifest.parentFile, manifest.name + ".tmp")
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!temp.renameTo(manifest)) {
                temp.delete()
                FileOutputStream(manifest).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
            }
            // Best effort: make the rename itself durable.
            try {
                java.io.RandomAccessFile(manifest.parentFile, "r").use {
                    it.channel.force(true)
                }
            } catch (_: Exception) {}
            attempts
        } catch (error: Throwable) {
            Log.e(TAG, "could not persist attempt for ${manifest.name}", error)
            null
        }
    }

    internal fun read(file: File): JSONObject? = try {
        JSONObject(file.readText(Charsets.UTF_8))
    } catch (error: Throwable) {
        Log.e(TAG, "invalid queue item ${file.name}", error)
        null
    }

    internal fun completed(uri: Uri, label: String) {
        _completed.tryEmit(PhotoProcessingResult(uri, label))
    }

    internal fun failed(message: String) {
        _failed.tryEmit(message)
    }
}

class PhotoProcessingService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val drainMutex = Mutex()
    private var progressJob: Job? = null
    private var foreground = false
    private var notificationManager: NotificationManager? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, tr("Photo processing"), NotificationManager.IMPORTANCE_LOW).apply {
                    description = tr("Photos waiting: {0}", 1)
                    setShowBadge(false)
                }
            )
        }
        progressJob = serviceScope.launch {
            PhotoProcessingMonitor.snapshot.collect { updateNotification(it) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val type = if (Build.VERSION.SDK_INT >= 35) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            try {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(PhotoProcessingSnapshot()),
                    type
                )
            } catch (error: Exception) {
                // InvalidForegroundServiceTypeException exists only on
                // API 34+; match by name so minSdk 28 lint/runtime stay
                // safe and other failures still propagate.
                if (error.javaClass.simpleName !=
                    "InvalidForegroundServiceTypeException"
                ) throw error
                // Some vendor Android builds reject the newer mediaProcessing type even
                // when it is declared in the manifest. Fall back to the already-declared
                // dataSync type so queued photos are not stranded.
                if (type != ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING) throw error
                Log.w(TAG, "mediaProcessing foreground type rejected; retrying with dataSync", error)
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(PhotoProcessingSnapshot()),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            }
            foreground = true
        } catch (error: Throwable) {
            Log.e(TAG, "foreground notification could not be started", error)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        serviceScope.launch {
            val retryOnNextLaunch = drainMutex.withLock { processPendingJobs() }
            if (retryOnNextLaunch || PhotoProcessingQueue.jobs(this@PhotoProcessingService).isEmpty()) {
                if (stopSelfResult(startId)) {
                    foreground = false
                    ServiceCompat.stopForeground(this@PhotoProcessingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
            }
        }
        return START_STICKY
    }

    /**
     * Drains the queue oldest-first. Returns true when a failed item was preserved
     * for a retry on the next app launch. A photo that keeps failing is dropped
     * after [PhotoQueuePolicy.MAX_ATTEMPTS] attempts (with a last try at saving the
     * untouched original, and a notice to the user) instead of blocking every
     * later photo forever; other queued photos still process in the same drain.
     */
    /**
     * Composes the queued Motion Photo MP4 (if any) onto a just-saved
     * JPEG. Returns the composed URI, or [savedUri] unchanged when
     * there is no motion clip or composition failed (plain JPEG kept).
     */
    private fun composeMotionIfPresent(
        savedUri: Uri?,
        displayNamePrefix: String,
        motionMp4: File,
        motionPresentationUs: Long
    ): Uri? {
        if (savedUri == null || motionPresentationUs < 0L || !motionMp4.isFile) {
            if (motionPresentationUs >= 0L) {
                Log.w(TAG, "Motion MP4 missing for $displayNamePrefix; plain photo kept")
            }
            return savedUri
        }
        val mp4Bytes = try {
            motionMp4.readBytes()
        } catch (error: Throwable) {
            Log.e(TAG, "could not read queued Motion MP4 for $displayNamePrefix", error)
            return savedUri
        }
        return MotionPhotoComposer.composeSavedPhoto(
            this, savedUri, displayNamePrefix, mp4Bytes, motionPresentationUs
        ) ?: savedUri
    }

    private suspend fun processPendingJobs(): Boolean {
        var retryOnNextLaunch = false
        val attemptedThisDrain = mutableSetOf<String>()
        while (true) {
            val manifest = PhotoProcessingQueue.jobs(this)
                .firstOrNull { it.nameWithoutExtension !in attemptedThisDrain }
                ?: return retryOnNextLaunch
            attemptedThisDrain.add(manifest.nameWithoutExtension)
            val json = PhotoProcessingQueue.read(manifest)
            if (json == null) {
                File(manifest.parentFile, manifest.nameWithoutExtension + ".jpg").delete()
                File(manifest.parentFile, manifest.nameWithoutExtension + ".mp4").delete()
                manifest.delete()
                continue
            }
            val id = json.optString("id", manifest.nameWithoutExtension)
            val jpeg = File(manifest.parentFile, "$id.jpg")
            val displayNamePrefix = json.optString("prefix", "Camera")
            val resultLabel = json.optString("resultLabel", "Photo saved to Gallery")
            val motionMp4 = File(manifest.parentFile, "$id.mp4")
            val motionPresentationUs = json.optLong("motionPresentationUs", -1L)
            // The writer may still be persisting the JPEG; if it fails it removes
            // the manifest (after saving the original itself), so stop waiting then.
            val ready = withTimeoutOrNull(INPUT_READY_TIMEOUT_MS) {
                while (!jpeg.isFile && manifest.isFile) delay(200L)
                jpeg.isFile
            } == true
            if (!ready) {
                if (manifest.isFile) {
                    Log.e(TAG, "queued JPEG did not become ready id=$id")
                    File(manifest.parentFile, "$id.jpg.tmp").delete()
                    motionMp4.delete()
                    manifest.delete()
                    PhotoProcessingQueue.failed(tr("Photo error: {0}", tr("try again")))
                }
                continue
            }

            // Count this attempt on disk before touching the photo, so a
            // process death during processing still consumes it. At the
            // cap (or if the count cannot be persisted) save the
            // original unprocessed instead of risking another crash.
            val currentAttempts = json.optInt("attempts", 0)
            val attempts = if (
                PhotoQueuePolicy.shouldSaveOriginalWithoutProcessing(currentAttempts)
            ) {
                currentAttempts
            } else {
                PhotoProcessingQueue.beginAttempt(manifest, json)
            }
            if (attempts == null ||
                PhotoQueuePolicy.shouldSaveOriginalWithoutProcessing(currentAttempts)
            ) {
                Log.e(
                    TAG,
                    "queued photo id=$id attempts=$currentAttempts; saving original unprocessed"
                )
                val savedUri = try {
                    withContext(Dispatchers.IO) {
                        PhotoEnhancer.saveRaw(
                            this@PhotoProcessingService, jpeg.readBytes(),
                            "$displayNamePrefix.jpg"
                        )
                    }
                } catch (error: Throwable) {
                    Log.e(TAG, "saving original for queued photo id=$id failed", error)
                    null
                }
                val composedUri = composeMotionIfPresent(
                    savedUri, displayNamePrefix, motionMp4, motionPresentationUs
                )
                if (PhotoQueuePolicy.shouldDeleteQueuedFiles(savedUri != null)) {
                    jpeg.delete()
                    motionMp4.delete()
                    manifest.delete()
                } else {
                    // Saving the original failed too (storage full is the
                    // usual cause, and it also makes beginAttempt fail):
                    // keep both files for the next launch instead of
                    // deleting the only copy. The retry only re-attempts
                    // this save, so there is no processing crash loop.
                    Log.e(TAG, "keeping queued photo id=$id for next launch; original not saved yet")
                    retryOnNextLaunch = true
                }
                if (composedUri != null) {
                    PhotoProcessingQueue.completed(composedUri, resultLabel)
                } else {
                    PhotoProcessingQueue.failed(tr("Photo error: {0}", tr("try again")))
                }
                continue
            }

            var bytes: ByteArray? = null
            try {
                val jpegBytes = withContext(Dispatchers.IO) { jpeg.readBytes() }
                bytes = jpegBytes
                val request = PhotoProcessingRequest(
                    jpegBytes = jpegBytes,
                    fallbackRotationDeg = json.optInt("rotation", 0),
                    mirrorHorizontal = json.optBoolean("mirror", false),
                    strength = json.optDouble("strength", 0.0).toFloat(),
                    jpegQuality = json.optInt("quality", 95),
                    displayNamePrefix = displayNamePrefix,
                    colorBoost = json.optDouble("colorBoost", 0.0).toFloat(),
                    colorBoostExtra = json.optDouble("colorBoostExtra", 0.0).toFloat(),
                    cropZoom = json.optDouble("cropZoom", 1.0).toFloat(),
                    neuralDenoise = json.optBoolean("neural", false),
                    fallbackSensorIso = json.optInt("iso", 0),
                    fallbackExposureSeconds = json.optDouble("exposureSeconds", 0.0),
                    resultLabel = resultLabel
                )
                Log.i(TAG, "processing persisted photo id=$id neural=${request.neuralDenoise}")
                val uri = withContext(Dispatchers.IO) {
                    PhotoEnhancer.processAndSave(
                        context = this@PhotoProcessingService,
                        jpegBytes = request.jpegBytes,
                        fallbackRotationDeg = request.fallbackRotationDeg,
                        mirrorHorizontal = request.mirrorHorizontal,
                        strength = request.strength,
                        jpegQuality = request.jpegQuality,
                        displayNamePrefix = request.displayNamePrefix,
                        colorBoost = request.colorBoost,
                        colorBoostExtra = request.colorBoostExtra,
                        cropZoom = request.cropZoom,
                        neuralDenoise = request.neuralDenoise,
                        fallbackSensorIso = request.fallbackSensorIso,
                        fallbackExposureSeconds = request.fallbackExposureSeconds
                    ) ?: PhotoEnhancer.saveRaw(
                        this@PhotoProcessingService,
                        request.jpegBytes,
                        request.displayNamePrefix + ".jpg"
                    )
                }
                if (uri != null) {
                    val composedUri = composeMotionIfPresent(
                        uri, displayNamePrefix, motionMp4, motionPresentationUs
                    )
                    PhotoProcessingQueue.completed(composedUri ?: uri, request.resultLabel)
                    jpeg.delete()
                    motionMp4.delete()
                    manifest.delete()
                    Log.i(TAG, "background post-processing finished id=$id uri=$uri")
                    continue
                }
                Log.e(TAG, "could not save queued photo id=$id")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Log.e(TAG, "background post-processing failed id=$id", error)
            }

            // Failure path (save returned null, or processing threw).
            // The attempt was already counted before processing.
            if (!PhotoQueuePolicy.shouldGiveUp(attempts)) {
                Log.e(TAG, "queued photo id=$id failed attempt $attempts/${PhotoQueuePolicy.MAX_ATTEMPTS}; leaving it for retry")
                retryOnNextLaunch = true
                continue
            }
            Log.e(TAG, "giving up on queued photo id=$id after $attempts attempts")
            val original = bytes
            val savedUri = if (original != null && original.isNotEmpty()) {
                try {
                    withContext(Dispatchers.IO) {
                        PhotoEnhancer.saveRaw(this@PhotoProcessingService, original, "$displayNamePrefix.jpg")
                    }
                } catch (error: Throwable) {
                    Log.e(TAG, "last-resort save of queued photo id=$id failed", error)
                    null
                }
            } else {
                null
            }
            val composedUri = composeMotionIfPresent(
                savedUri, displayNamePrefix, motionMp4, motionPresentationUs
            )
            if (PhotoQueuePolicy.shouldDeleteQueuedFiles(savedUri != null)) {
                jpeg.delete()
                motionMp4.delete()
                manifest.delete()
            } else {
                // Last-resort save failed: keep the only copy queued.
                // Attempts are already at the cap, so the next launch
                // goes straight to saving the original unprocessed and
                // cannot crash-loop in processing.
                Log.e(TAG, "keeping queued photo id=$id for next launch; original not saved yet")
                retryOnNextLaunch = true
            }
            if (composedUri != null) {
                PhotoProcessingQueue.completed(composedUri, resultLabel)
            } else {
                PhotoProcessingQueue.failed(tr("Photo error: {0}", tr("try again")))
            }
        }
    }

    private fun updateNotification(snapshot: PhotoProcessingSnapshot) {
        if (!foreground) return
        notificationManager?.notify(NOTIFICATION_ID, buildNotification(snapshot))
    }

    private fun buildNotification(snapshot: PhotoProcessingSnapshot): Notification {
        val pending = PhotoProcessingQueue.count(this)
        val title = tr("Photo processing")
        val text = when {
            snapshot.active && snapshot.totalUnits > 0 ->
                "${tr(snapshot.stage)}: ${snapshot.completedUnits}/${snapshot.totalUnits}"
            snapshot.active -> tr(snapshot.stage.ifBlank { "Photo processing" })
            pending > 0 -> tr("Photos waiting: {0}", pending)
            else -> tr("Photo processing")
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setRequestPromotedOngoing(true)
            .setOnlyAlertOnce(true)
        val liveProgress = NotificationCompat.ProgressStyle()
        if (snapshot.totalUnits > 0) {
            val percent = (snapshot.completedUnits.toFloat() * 100f / snapshot.totalUnits).toInt().coerceIn(0, 100)
            builder.setProgress(snapshot.totalUnits, snapshot.completedUnits.coerceAtMost(snapshot.totalUnits), false)
            builder.setShortCriticalText("$percent%")
            liveProgress.setProgress(percent)
        } else {
            builder.setProgress(0, 0, true)
            liveProgress.setProgressIndeterminate(true)
        }
        builder.setStyle(liveProgress)
        return builder.build()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.e(TAG, "media processing foreground service timed out")
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        foreground = false
        progressJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PhotoProcessingService"
        private const val CHANNEL_ID = "photo_processing"
        private const val NOTIFICATION_ID = 4082
        private val INPUT_READY_TIMEOUT_MS = TimeUnit.MINUTES.toMillis(3)
    }
}

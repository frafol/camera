package it.frafol.camera

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service that keeps a long timelapse alive with the screen dimmed.
 * The camera and encoder stay owned by the activity/engine; this service only
 * provides the camera-type foreground state, a partial wake lock and the
 * notification Stop action.
 */
class TimelapseService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(Intent(ACTION_STOP_TIMELAPSE).setPackage(packageName))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        return try {
            acquireWakeLock()
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(this), type)
            START_NOT_STICKY
        } catch (error: Exception) {
            AppLog.e("TimelapseService", "Could not start timelapse foreground service", error)
            sendBroadcast(
                Intent(ACTION_START_FAILED)
                    .setPackage(packageName)
                    .putExtra(EXTRA_ERROR, error.localizedMessage ?: "Timelapse service failed")
            )
            releaseWakeLock()
            stopSelf(startId)
            START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:Timelapse")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        } catch (error: Exception) {
            AppLog.w("TimelapseService", "Could not acquire timelapse wake lock", error)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    companion object {
        const val ACTION_STOP_TIMELAPSE = "it.frafol.camera.action.STOP_TIMELAPSE"
        const val ACTION_START_FAILED = "it.frafol.camera.action.TIMELAPSE_START_FAILED"
        const val EXTRA_ERROR = "error"
        private const val ACTION_STOP = "it.frafol.camera.action.STOP_TIMELAPSE_SERVICE"
        private const val CHANNEL_ID = "timelapse"
        private const val NOTIFICATION_ID = 4107

        fun start(context: Context) {
            ensureChannel(context)
            ContextCompat.startForegroundService(
                context,
                Intent(context, TimelapseService::class.java)
            )
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, TimelapseService::class.java))
            } catch (_: Exception) {}
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    tr("Timelapse"),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = tr("Timelapse recording in progress")
                    setShowBadge(false)
                }
            )
        }

        private fun buildNotification(context: Context): android.app.Notification {
            val openIntent = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val stopIntent = PendingIntent.getService(
                context,
                1,
                Intent(context, TimelapseService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle(tr("Timelapse recording"))
                .setContentText(tr("Tap to return to Camera, or stop and save the video"))
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .addAction(android.R.drawable.ic_media_pause, tr("Stop and save"), stopIntent)
                .build()
        }
    }
}

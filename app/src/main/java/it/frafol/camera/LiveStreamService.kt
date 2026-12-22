package it.frafol.camera

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class LiveStreamService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenDimWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(Intent(ACTION_STOP_STREAM).setPackage(packageName))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        return try {
            acquireKeepAliveLocks()
            val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    if (intent?.getBooleanExtra(EXTRA_AUDIO_ENABLED, false) == true) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        0
                    }
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(this, LiveStreamStatus(isStarting = true)),
                serviceType
            )
            START_NOT_STICKY
        } catch (error: Exception) {
            AppLog.e("LiveStreamService", "Could not start the foreground stream service", error)
            sendBroadcast(
                Intent(ACTION_START_FAILED)
                    .setPackage(packageName)
                    .putExtra(EXTRA_ERROR, error.localizedMessage ?: "Could not start the live service")
            )
            stopSelf(startId)
            START_NOT_STICKY
        }
    }

    private fun acquireKeepAliveLocks() {
        if (screenDimWakeLock?.isHeld != true) {
            try {
                screenDimWakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "$packageName:LiveStreamDisplay")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            } catch (error: Exception) {
                AppLog.w("LiveStreamService", "Could not keep the display awake during LIVE", error)
            }
        }
        if (wakeLock?.isHeld != true) {
            try {
                wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:LiveStream")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            } catch (error: Exception) {
                AppLog.w("LiveStreamService", "Could not acquire the CPU wake lock", error)
            }
        }
        if (wifiLock?.isHeld != true) {
            try {
                val manager = getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = manager.createWifiLock(mode, "$packageName:LiveStream").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (error: Exception) {
                AppLog.w("LiveStreamService", "Could not acquire the Wi-Fi lock", error)
            }
        }
    }

    private fun releaseKeepAliveLocks() {
        try {
            screenDimWakeLock?.takeIf { it.isHeld }?.release()
        } catch (error: Exception) {
            AppLog.w("LiveStreamService", "Could not release the display wake lock", error)
        }
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (error: Exception) {
            AppLog.w("LiveStreamService", "Could not release the CPU wake lock", error)
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (error: Exception) {
            AppLog.w("LiveStreamService", "Could not release the Wi-Fi lock", error)
        }
        screenDimWakeLock = null
        wakeLock = null
        wifiLock = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseKeepAliveLocks()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP_STREAM = "it.frafol.camera.action.STOP_LIVE_STREAM"
        const val ACTION_START_FAILED = "it.frafol.camera.action.LIVE_STREAM_START_FAILED"
        const val EXTRA_ERROR = "live_stream_error"
        private const val ACTION_START = "it.frafol.camera.action.START_LIVE_STREAM"
        private const val ACTION_STOP = "it.frafol.camera.action.STOP_LIVE_STREAM_SERVICE"
        private const val EXTRA_AUDIO_ENABLED = "live_stream_audio_enabled"
        private const val CHANNEL_ID = "live_stream"
        private const val NOTIFICATION_ID = 8701

        fun start(context: Context, audioEnabled: Boolean) {
            ensureNotificationChannel(context)
            ContextCompat.startForegroundService(
                context,
                Intent(context, LiveStreamService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_AUDIO_ENABLED, audioEnabled)
            )
        }

        fun updateNotification(context: Context, status: LiveStreamStatus) {
            try {
                NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, buildNotification(context, status))
            } catch (error: SecurityException) {
                AppLog.w("LiveStreamService", "Notification permission is unavailable", error)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LiveStreamService::class.java))
        }

        private fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, tr("LIVE STREAM"), NotificationManager.IMPORTANCE_LOW).apply {
                        description = tr("TRANSMISSION ACTIVE")
                        setShowBadge(false)
                    }
                )
            }
        }

        private fun buildNotification(context: Context, status: LiveStreamStatus) =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(tr("LIVE STREAM"))
                .setContentText(
                    status.address?.let { "$it · ${tr("Connected viewers: {0}", status.connectedViewers)}" }
                        ?: tr("TRANSMISSION ACTIVE")
                )
                .setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        0,
                        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setRequestPromotedOngoing(true)
                .setShortCriticalText(tr("LIVE"))
                .setStyle(NotificationCompat.ProgressStyle().setProgressIndeterminate(true))
                .addAction(
                    android.R.drawable.ic_media_pause,
                    tr("Stop transmission"),
                    PendingIntent.getService(
                        context,
                        1,
                        Intent(context, LiveStreamService::class.java).setAction(ACTION_STOP),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
                .build()
    }
}

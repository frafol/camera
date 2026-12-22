package it.frafol.camera

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class UpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!UpdateChecker.isEnabled(applicationContext)) return Result.success()
        I18n.init(applicationContext)
        return try {
            when (val result = UpdateChecker.check(applicationContext, manual = false)) {
                is UpdateChecker.CheckResult.Available -> {
                    notifyUpdate(result.info)
                    Result.success()
                }
                UpdateChecker.CheckResult.UpToDate -> {
                    clearUpdateNotification()
                    Result.success()
                }
                is UpdateChecker.CheckResult.Failed -> {
                    AppLog.w(TAG, "Periodic update check failed: ${result.reason}")
                    Result.retry()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            AppLog.w(TAG, "Periodic update check failed", error)
            Result.retry()
        }
    }

    private fun notifyUpdate(info: UpdateChecker.UpdateInfo) {
        if (!UpdateChecker.isEnabled(applicationContext)) return
        val notifications = NotificationManagerCompat.from(applicationContext)
        if (!notifications.areNotificationsEnabled()) {
            AppLog.i(TAG, "Update found, but notifications are disabled")
            return
        }
        ensureNotificationChannel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = notificationManager().getNotificationChannel(CHANNEL_ID)
            if (channel?.importance == NotificationManager.IMPORTANCE_NONE) return
        }

        val preferences = applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        if (preferences.getString(KEY_NOTIFIED_TAG, null) == info.tag) return

        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            action = ACTION_OPEN_UPDATES
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(tr("Update available"))
            .setContentText(
                tr("Version {0} is available (you have {1}).", info.tag.removePrefix("v"), BuildConfig.VERSION_NAME)
            )
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    tr("Version {0} is available (you have {1}).", info.tag.removePrefix("v"), BuildConfig.VERSION_NAME)
                )
            )
            .setContentIntent(pendingIntent)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()

        try {
            notifications.notify(NOTIFICATION_ID, notification)
            preferences.edit().putString(KEY_NOTIFIED_TAG, info.tag).apply()
        } catch (error: SecurityException) {
            AppLog.w(TAG, "Notification permission is unavailable", error)
        }
    }

    private fun clearUpdateNotification() {
        NotificationManagerCompat.from(applicationContext).cancel(NOTIFICATION_ID)
        applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().remove(KEY_NOTIFIED_TAG).apply()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        notificationManager().createNotificationChannel(
            NotificationChannel(CHANNEL_ID, tr("APP UPDATES"), NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = tr("Automatic updates")
                setShowBadge(false)
            }
        )
    }

    private fun notificationManager() =
        applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val ACTION_OPEN_UPDATES = "it.frafol.camera.action.OPEN_UPDATES"

        private const val TAG = "UpdateCheckWorker"
        private const val WORK_NAME = "daily-stable-update-check"
        private const val CHANNEL_ID = "app_updates"
        private const val NOTIFICATION_ID = 8702
        private const val REQUEST_CODE = 8702
        private const val PREFERENCES = "automatic_updates"
        private const val KEY_NOTIFIED_TAG = "notified_tag"

        fun configure(context: Context, enabled: Boolean = UpdateChecker.isEnabled(context)) {
            val app = context.applicationContext
            val workManager = WorkManager.getInstance(app)
            if (!enabled) {
                workManager.cancelUniqueWork(WORK_NAME)
                NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID)
                app.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
                    .edit().remove(KEY_NOTIFIED_TAG).apply()
                return
            }

            val request = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()
            workManager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

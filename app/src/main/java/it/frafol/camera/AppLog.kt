package it.frafol.camera

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** App-owned logcat output plus a private, exportable log for the current app session. */
object AppLog {
    private const val PREFS = "camera_settings_v1"
    private const val PREF_ENABLED = "appDiagnosticsEnabled"
    private const val MAX_BYTES = 8L * 1024L * 1024L
    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "camera-diagnostics-writer").apply { isDaemon = true }
    }
    @Volatile private var sessionFile: File? = null
    @Volatile private var enabled = false
    private var truncated = false

    /** Called once from Application.onCreate. Every process launch starts a fresh session file. */
    fun startSession(context: Context) {
        val app = context.applicationContext
        val file = File(app.filesDir, "diagnostics/app-session.log")
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(file, false).use { }
        } catch (_: Exception) {}
        synchronized(lock) {
            sessionFile = file
            truncated = false
            enabled = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(PREF_ENABLED, false)
        }
        if (enabled) {
            val version = try {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "unknown"
            } catch (_: Exception) { "unknown" }
            i("AppSession", "started version=$version model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} android=${android.os.Build.VERSION.SDK_INT}")
        }
    }

    fun setEnabled(value: Boolean) {
        if (value) {
            enabled = true
            i("AppSession", "diagnostic logging enabled")
        } else {
            i("AppSession", "diagnostic logging disabled")
            enabled = false
        }
    }

    fun isEnabled(): Boolean = enabled

    fun hasSessionLog(context: Context): Boolean = sessionFile?.let { it.isFile && it.length() > 0L } == true

    /** Copies the current session log into the URI selected by Android's document picker. */
    fun exportTo(context: Context, uri: Uri): Boolean {
        flush()
        val file = sessionFile?.takeIf { it.isFile } ?: return false
        return try {
            synchronized(lock) {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                } ?: return false
            }
            true
        } catch (t: Throwable) {
            e("AppSession", "could not export session log", t)
            false
        }
    }

    fun flush(timeoutMs: Long = 3_000L) {
        val latch = CountDownLatch(1)
        try {
            writer.execute { latch.countDown() }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {}
    }

    fun v(tag: String, message: String): Int = write(Log.VERBOSE, tag, message, null)
    fun v(tag: String, message: String, throwable: Throwable): Int = write(Log.VERBOSE, tag, message, throwable)
    fun d(tag: String, message: String): Int = write(Log.DEBUG, tag, message, null)
    fun d(tag: String, message: String, throwable: Throwable): Int = write(Log.DEBUG, tag, message, throwable)
    fun i(tag: String, message: String): Int = write(Log.INFO, tag, message, null)
    fun i(tag: String, message: String, throwable: Throwable): Int = write(Log.INFO, tag, message, throwable)
    fun w(tag: String, message: String): Int = write(Log.WARN, tag, message, null)
    fun w(tag: String, message: String, throwable: Throwable): Int = write(Log.WARN, tag, message, throwable)
    fun w(tag: String, throwable: Throwable): Int = write(Log.WARN, tag, throwable.message ?: "warning", throwable)
    fun e(tag: String, message: String): Int = write(Log.ERROR, tag, message, null)
    fun e(tag: String, message: String, throwable: Throwable): Int = write(Log.ERROR, tag, message, throwable)
    fun e(tag: String, throwable: Throwable): Int = write(Log.ERROR, tag, throwable.message ?: "error", throwable)
    fun isLoggable(tag: String, priority: Int): Boolean = Log.isLoggable(tag, priority)

    private fun write(priority: Int, tag: String, message: String, throwable: Throwable?): Int {
        val stack = throwable?.let { "\n${Log.getStackTraceString(it)}" }.orEmpty()
        val androidResult = Log.println(priority, tag, message + stack)
        if (!enabled) return androidResult
        val file = sessionFile ?: return androidResult
        val level = when (priority) {
            Log.VERBOSE -> "V"
            Log.DEBUG -> "D"
            Log.INFO -> "I"
            Log.WARN -> "W"
            Log.ERROR -> "E"
            else -> priority.toString()
        }
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val entry = "$timestamp $level/$tag: $message$stack\n".toByteArray(Charsets.UTF_8)
        try {
            writer.execute {
                synchronized(lock) {
                    // The caller already checked the enabled state. Keep queued records when
                    // logging is switched off so a quick toggle cannot discard earlier events.
                    if (file !== sessionFile) return@synchronized
                    try {
                        if (file.length() + entry.size > MAX_BYTES) {
                            if (!truncated) {
                                FileOutputStream(file, true).use {
                                    it.write("\n[diagnostic log reached 8 MB; later entries omitted]\n".toByteArray(Charsets.UTF_8))
                                }
                                truncated = true
                            }
                            return@synchronized
                        }
                        FileOutputStream(file, true).use { it.write(entry) }
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
        return androidResult
    }
}

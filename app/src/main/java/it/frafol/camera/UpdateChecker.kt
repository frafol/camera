package it.frafol.camera

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Checks GitHub for a newer stable release (never pre-releases) and, only when the user agrees, downloads the APK matching this app's package id. */
object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val PREFS = "automatic_updates"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PENDING_APK = "pending_apk"
    private const val RELEASES_URL = "https://api.github.com/repos/frafol/camera/releases?per_page=30"
    private val STABLE_TAG = Regex("^v?\\d+(\\.\\d+){0,3}$")
    private const val MAX_APK_BYTES = 150L * 1024L * 1024L

    fun isEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /** A newer STABLE release that the user can choose to download. Nothing is downloaded until asked. */
    data class UpdateInfo(
        val version: String,
        val tag: String,
        val notes: String,
        val downloadUrl: String,
        val size: Long,
        val variant: String
    )

    /**
     * Only looks at GitHub: returns the newest stable release if it is strictly newer than the installed
     * version name, otherwise null. Pre-releases, drafts and "-build" tags are never considered.
     */
    suspend fun check(context: Context): UpdateInfo? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!isEnabled(app)) return@withContext null
        val variant = variantForPackage(app.packageName) ?: return@withContext null
        val localVersion = parseVersion(BuildConfig.VERSION_NAME) ?: return@withContext null

        var connection: HttpURLConnection? = null
        try {
            connection = (URL(RELEASES_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "Camera-Android-UpdateChecker")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) return@withContext null

            val releases = JSONArray(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            var best: JSONObject? = null
            var bestVersion: List<Int>? = null
            for (i in 0 until releases.length()) {
                val r = releases.optJSONObject(i) ?: continue
                if (r.optBoolean("draft", false) || r.optBoolean("prerelease", false)) continue
                val tag = r.optString("tag_name").trim()
                if (!STABLE_TAG.matches(tag)) continue          // "v1.0.1-build12" etc. are not releases
                val v = parseVersion(tag) ?: continue
                if (bestVersion == null || compareVersions(v, bestVersion) > 0) {
                    best = r
                    bestVersion = v
                }
            }
            val release = best ?: return@withContext null
            val remote = bestVersion ?: return@withContext null

            if (compareVersions(remote, localVersion) <= 0) {
                clearPending(app)
                return@withContext null
            }

            val assetName = "Camera-$variant.apk"
            val assets = release.optJSONArray("assets") ?: return@withContext null
            var asset: JSONObject? = null
            for (i in 0 until assets.length()) {
                val candidate = assets.optJSONObject(i) ?: continue
                if (candidate.optString("name") == assetName) {
                    asset = candidate
                    break
                }
            }
            val downloadUrl = asset?.optString("browser_download_url")?.takeIf { it.startsWith("https://") }
                ?: return@withContext null
            val size = asset?.optLong("size", -1L) ?: -1L
            if (size > MAX_APK_BYTES) return@withContext null

            val tag = release.optString("tag_name").trim()
            UpdateInfo(
                version = remote.joinToString("."),
                tag = tag,
                notes = release.optString("body").trim(),
                downloadUrl = downloadUrl,
                size = size,
                variant = variant
            )
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** Downloads and validates the APK of [info]. Called only after the user accepted the update popup. */
    suspend fun download(context: Context, info: UpdateInfo): File? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            val updatesDir = File(app.cacheDir, "updates").apply { mkdirs() }
            val safeTag = info.tag.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val apkFile = File(updatesDir, "$safeTag-${info.variant}.apk")
            if (!apkFile.isFile || apkFile.length() <= 0L || info.size > 0L && apkFile.length() != info.size) {
                downloadApk(info.downloadUrl, apkFile, info.size)
            }
            val archiveInfo = app.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
                ?: throw IllegalStateException("Downloaded file is not a valid APK")
            if (archiveInfo.packageName != app.packageName) {
                throw IllegalStateException("APK package ${archiveInfo.packageName} does not match ${app.packageName}")
            }
            if (archiveInfo.longVersionCode <= installedVersionCode(app)) {
                apkFile.delete()
                return@withContext null
            }
            apkFile
        } catch (e: Exception) {
            Log.w(TAG, "Update download failed", e)
            null
        }
    }

    private fun clearPending(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_PENDING_APK).apply()
    }

    /** Complete a deferred install after the user enables "Install unknown apps" for this app. */
    fun installPendingIfAllowed(context: Context) {
        if (!isEnabled(context) || !canInstallPackages(context)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PENDING_APK, null) ?: return
        prefs.edit().remove(KEY_PENDING_APK).apply()
        val apk = File(path)
        if (!apk.isFile || apk.length() <= 0L) return
        // only if it is really newer than what is installed (e.g. the user may have installed another build meanwhile)
        val archive = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        if (archive == null || archive.packageName != context.packageName ||
            archive.longVersionCode <= installedVersionCode(context)
        ) {
            apk.delete()
            return
        }
        launchInstaller(context, apk)
    }

    /** Hands the APK to Android's package installer (the user confirms there). */
    fun install(context: Context, apk: File) {
        if (!apk.isFile || apk.length() <= 0L) return
        if (!canInstallPackages(context)) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_PENDING_APK, apk.absolutePath).apply()
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(settingsIntent)
            } catch (e: Exception) {
                Log.w(TAG, "Cannot open the install-permission settings", e)
            }
            return
        }
        launchInstaller(context, apk)
    }

    private fun launchInstaller(context: Context, apk: File) {
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Cannot launch Android package installer", e)
        }
    }

    private fun canInstallPackages(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    private fun downloadApk(url: String, destination: File, expectedSize: Long) {
        var connection: HttpURLConnection? = null
        val temp = File(destination.parentFile, destination.name + ".download")
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 45_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Camera-Android-UpdateChecker")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("APK download returned HTTP ${connection.responseCode}")
            }
            val contentLength = connection.contentLengthLong
            if (contentLength > MAX_APK_BYTES || expectedSize > 0L && contentLength > 0L && contentLength != expectedSize) {
                throw IllegalStateException("Unexpected APK size")
            }
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > MAX_APK_BYTES || expectedSize > 0L && total > expectedSize) {
                            throw IllegalStateException("APK exceeds expected size")
                        }
                        output.write(buffer, 0, count)
                    }
                    if (total <= 0L || expectedSize > 0L && total != expectedSize) {
                        throw IllegalStateException("Incomplete APK download")
                    }
                }
            }
            if (!temp.renameTo(destination)) {
                temp.copyTo(destination, overwrite = true)
                temp.delete()
            }
        } finally {
            connection?.disconnect()
            temp.delete()
        }
    }

    private fun installedVersionCode(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private fun variantForPackage(packageName: String): String? = when (packageName) {
        "it.frafol.camera" -> "generic"
        "com.motorola.camera3" -> "motorola"
        "org.codeaurora.snapcam" -> "snapcam"
        "com.samsung.android.scan3d" -> "samsung"
        "com.ss.android.ugc.aweme" -> "aweme"
        else -> null
    }

    private fun parseVersion(value: String): List<Int>? {
        val match = Regex("^v?(\\d+(?:\\.\\d+){0,3})(?:[-+].*)?$").matchEntire(value.trim()) ?: return null
        return match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }.takeIf { it.isNotEmpty() }
    }

    private fun compareVersions(left: List<Int>, right: List<Int>): Int {
        val count = maxOf(left.size, right.size)
        for (i in 0 until count) {
            val a = left.getOrElse(i) { 0 }
            val b = right.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return 0
    }
}

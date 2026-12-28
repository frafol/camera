package it.frafol.camera

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import it.frafol.camera.AppLog as Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Checks the latest stable GitHub release and prepares the APK matching this app's package id. */
object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val PREFS = "automatic_updates"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PENDING_APK = "pending_apk"
    private const val RELEASE_URL = "https://api.github.com/repos/frafol/camera/releases/latest"
    private const val RELEASES_URL = "https://api.github.com/repos/frafol/camera/releases?per_page=100"
    // The APK passed 170 MB when the WebRTC native libraries landed; a 150 MB cap here
    // silently hid every newer release from both the update check and the version picker.
    internal const val SUMS_ASSET_NAME = "SHA256SUMS.txt"
    internal const val MAX_APK_BYTES = 512L * 1024L * 1024L

    fun isEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
        UpdateCheckWorker.configure(context, enabled)
    }

    /** A newer stable release for this package, ready to be downloaded (nothing is downloaded yet). */
    data class UpdateInfo(
        val tag: String,
        val variant: String,
        val url: String,
        val size: Long,
        val notes: String,
        val prerelease: Boolean = false,
        /** GitHub asset identity: a release may replace an APK without changing its tag/version. */
        val assetId: Long = 0L,
        /** SHA256SUMS.txt asset of the same release; null on releases published before checksums. */
        val sumsUrl: String? = null
    )

    sealed interface CheckResult {
        data object UpToDate : CheckResult
        data class Available(val info: UpdateInfo) : CheckResult
        data class Failed(val reason: String) : CheckResult
    }

    /** Lists compatible releases whose numeric version is equal to or newer than this app. */
    suspend fun availableReleases(context: Context): List<UpdateInfo> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val variant = variantForPackage(app.packageName)
            ?: throw IllegalStateException("No release variant for this app")
        val localVersion = parseVersion(BuildConfig.VERSION_NAME)
            ?: throw IllegalStateException("The installed app version is invalid")
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(RELEASES_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 25_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "Camera-Android-UpdateChecker")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("HTTP ${connection.responseCode}")
            }

            val releases = org.json.JSONArray(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val choices = mutableListOf<Pair<String, UpdateInfo>>()
            val assetName = "Camera-$variant.apk"
            for (i in 0 until releases.length()) {
                val release = releases.optJSONObject(i) ?: continue
                if (release.optBoolean("draft", false)) continue
                val tag = release.optString("tag_name").trim()
                val remoteVersion = parseVersion(tag) ?: continue
                val prerelease = release.optBoolean("prerelease", false)
                if (!shouldShowInReleasePicker(remoteVersion, localVersion, prerelease)) continue
                val assets = release.optJSONArray("assets") ?: continue
                var asset: JSONObject? = null
                for (j in 0 until assets.length()) {
                    val candidate = assets.optJSONObject(j) ?: continue
                    if (candidate.optString("name") == assetName) {
                        asset = candidate
                        break
                    }
                }
                val downloadUrl = asset?.optString("browser_download_url")
                    ?.takeIf { it.startsWith("https://") } ?: continue
                val sumsUrl = findAssetUrl(assets, SUMS_ASSET_NAME)
                val expectedSize = asset?.optLong("size", -1L) ?: -1L
                if (expectedSize > MAX_APK_BYTES) continue
                choices += release.optString("published_at") to UpdateInfo(
                    tag = tag,
                    variant = variant,
                    url = downloadUrl,
                    size = expectedSize,
                    notes = release.optString("body").trim().take(700),
                    prerelease = prerelease,
                    assetId = asset?.optLong("id", 0L) ?: 0L,
                    sumsUrl = sumsUrl
                )
            }
            sortReleaseChoices(choices)
        } catch (e: Exception) {
            Log.w(TAG, "Could not load release list", e)
            throw e
        } finally {
            connection?.disconnect()
        }
    }

    internal fun sortReleaseChoices(choices: List<Pair<String, UpdateInfo>>): List<UpdateInfo> =
        choices.sortedWith { left, right ->
            val lv = parseVersion(left.second.tag).orEmpty()
            val rv = parseVersion(right.second.tag).orEmpty()
            val versionOrder = compareVersions(rv, lv)
            if (versionOrder != 0) {
                versionOrder
            } else {
                val leftBuild = releaseBuildNumber(left.second.tag)
                val rightBuild = releaseBuildNumber(right.second.tag)
                val buildOrder = if (leftBuild != null && rightBuild != null) {
                    rightBuild.compareTo(leftBuild)
                } else 0
                if (buildOrder != 0) {
                    buildOrder
                } else {
                    val prereleaseOrder = right.second.prerelease.compareTo(left.second.prerelease)
                    if (prereleaseOrder != 0) prereleaseOrder else right.first.compareTo(left.first)
                }
            }
        }.map { it.second }

    internal fun shouldShowInReleasePicker(
        remoteVersion: List<Int>,
        installedVersion: List<Int>,
        prerelease: Boolean
    ): Boolean = prerelease || compareVersions(remoteVersion, installedVersion) >= 0

    private fun releaseBuildNumber(tag: String): Int? =
        Regex("(?i)-build(\\d+)").find(tag)?.groupValues?.getOrNull(1)?.toIntOrNull()

    /**
     * Looks for a newer stable release. Nothing is downloaded or installed here: the UI first tells the person
     * that an update exists. [manual] = the person pressed "Check for updates", so it also works when the
     * automatic check at startup is switched off.
     */
    suspend fun check(context: Context, manual: Boolean): CheckResult = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        // Startup/manual check: drop stale APKs and partial downloads from
        // earlier updates, keeping only a pending-install APK.
        cleanupStaleCache(app)
        if (!manual && !isEnabled(app)) return@withContext CheckResult.UpToDate
        val variant = variantForPackage(app.packageName) ?: return@withContext CheckResult.UpToDate

        var connection: HttpURLConnection? = null
        try {
            connection = (URL(RELEASE_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "Camera-Android-UpdateChecker")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext CheckResult.Failed("HTTP ${connection.responseCode}")
            }

            val release = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            if (release.optBoolean("draft", false) || release.optBoolean("prerelease", true)) {
                return@withContext CheckResult.UpToDate
            }

            val tag = release.optString("tag_name").trim()
            val remoteVersion = parseVersion(tag) ?: return@withContext CheckResult.UpToDate
            val localVersion = parseVersion(BuildConfig.VERSION_NAME) ?: return@withContext CheckResult.UpToDate
            if (compareVersions(remoteVersion, localVersion) <= 0) return@withContext CheckResult.UpToDate

            val assetName = "Camera-$variant.apk"
            val assets = release.optJSONArray("assets") ?: return@withContext CheckResult.UpToDate
            var asset: JSONObject? = null
            for (i in 0 until assets.length()) {
                val candidate = assets.optJSONObject(i) ?: continue
                if (candidate.optString("name") == assetName) {
                    asset = candidate
                    break
                }
            }
            val downloadUrl = asset?.optString("browser_download_url")?.takeIf { it.startsWith("https://") }
                ?: return@withContext CheckResult.UpToDate
            val expectedSize = asset?.optLong("size", -1L) ?: -1L
            if (expectedSize > MAX_APK_BYTES) return@withContext CheckResult.UpToDate

            CheckResult.Available(
                UpdateInfo(
                    tag = tag,
                    variant = variant,
                    url = downloadUrl,
                    size = expectedSize,
                    notes = release.optString("body").trim().take(700),
                    prerelease = false,
                    assetId = asset?.optLong("id", 0L) ?: 0L,
                    sumsUrl = findAssetUrl(assets, SUMS_ASSET_NAME)
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed", e)
            CheckResult.Failed(e.message ?: e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Downloads [info]'s APK (reporting 0..1 through [onProgress]) and verifies it. Cancelling the calling
     * coroutine aborts the download and removes the partial file. Throws on any failure.
     */
    suspend fun download(context: Context, info: UpdateInfo, onProgress: (Float) -> Unit): File =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val updatesDir = File(app.cacheDir, "updates").apply { mkdirs() }
            val safeTag = info.tag.replace(Regex("[^A-Za-z0-9._-]"), "_")
            // Version tags and sizes can remain equal across experimental builds. Key the cache by
            // GitHub's immutable asset ID so selecting a newer APK never reuses an older download.
            val assetKey = info.assetId.takeIf { it > 0L }?.toString() ?: System.currentTimeMillis().toString()
            // Refuse unverified releases before spending the download: releases published
            // before checksums existed stay listed, but their APK is never installed.
            val sumsUrl = info.sumsUrl ?: throw IllegalStateException(MISSING_SUMS_ERROR)
            val expectedSha256 = parseSha256Sums(fetchSums(sumsUrl), "Camera-${info.variant}.apk")
                ?: throw IllegalStateException(MISSING_SUMS_ERROR)
            val apkFile = File(updatesDir, "$safeTag-${info.variant}-$assetKey.apk")
            // Before downloading: remove stale APK/.download files, keeping
            // this target (verified-cache reuse) and any pending install.
            cleanupStaleCache(app, keep = apkFile)
            if (!apkFile.isFile || apkFile.length() <= 0L || info.size > 0L && apkFile.length() != info.size) {
                downloadApk(info.url, apkFile, info.size, onProgress)
            }
            onProgress(1f)

            if (!verifySha256(apkFile, expectedSha256)) {
                apkFile.delete()
                throw IllegalStateException(CHECKSUM_MISMATCH_ERROR)
            }

            // A manually selected experimental APK may keep the same versionCode. Let Android's
            // package installer decide whether it can replace the installed package.
            val archiveInfo = app.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            if (archiveInfo == null) {
                apkFile.delete()
                throw IllegalStateException("Downloaded file is not a valid APK")
            }
            if (archiveInfo.packageName != app.packageName) {
                apkFile.delete()
                throw IllegalStateException("APK package ${archiveInfo.packageName} does not match ${app.packageName}")
            }
            if (archiveInfo.longVersionCode < installedVersionCode(app)) {
                apkFile.delete()
                throw IllegalStateException("The downloaded APK is older than the installed app")
            }
            apkFile
        }

    /**
     * Removes stale update downloads (old APKs and `.download` partials)
     * from the updates cache. The pending-install APK (waiting for the
     * "install unknown apps" permission) and [keep] (the current download
     * target) are preserved. Returns how many files were removed.
     */
    internal fun cleanupStaleCache(context: Context, keep: File? = null): Int {
        val app = context.applicationContext
        val pendingPath = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_APK, null)
        return cleanupStaleCache(File(app.cacheDir, "updates"), pendingPath, keep)
    }

    internal fun cleanupStaleCache(dir: File, pendingPath: String?, keep: File? = null): Int {
        if (!dir.isDirectory) return 0
        val preserve = listOfNotNull(pendingPath?.let { File(it) }, keep)
            .map { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            .toSet()
        var removed = 0
        dir.listFiles().orEmpty().forEach { file ->
            if (!file.isFile) return@forEach
            val stale = file.name.endsWith(".apk", ignoreCase = true) ||
                file.name.endsWith(".download", ignoreCase = true)
            if (!stale) return@forEach
            val path = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (path in preserve) return@forEach
            if (file.delete()) removed++
        }
        return removed
    }

    /** Complete a deferred install after the user enables "Install unknown apps" for this app. */
    fun installPendingIfAllowed(context: Context) {
        if (!canInstallPackages(context)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val path = prefs.getString(KEY_PENDING_APK, null) ?: return
        prefs.edit().remove(KEY_PENDING_APK).apply()
        val apk = File(path)
        if (apk.isFile && apk.length() > 0L) launchInstaller(context, apk)
    }

    /** Downloads automatically; Android's package installer performs the user-approved installation. */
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

    private suspend fun downloadApk(url: String, destination: File, expectedSize: Long, onProgress: (Float) -> Unit) {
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
            val totalForProgress = if (expectedSize > 0L) expectedSize else contentLength
            if (contentLength > MAX_APK_BYTES || expectedSize > 0L && contentLength > 0L && contentLength != expectedSize) {
                throw IllegalStateException("Unexpected APK size")
            }
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    var lastPublished = 0L
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive() // "Cancel" aborts right here
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (totalForProgress > 0L && total - lastPublished > 128 * 1024) {
                            lastPublished = total
                            onProgress((total.toFloat() / totalForProgress).coerceIn(0f, 0.99f))
                        }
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


    // Error messages double as i18n keys: UpdateUi passes them through tr().
    internal const val MISSING_SUMS_ERROR =
        "Update verification failed: this release has no SHA256SUMS.txt, so the download was not installed."
    internal const val CHECKSUM_MISMATCH_ERROR =
        "Update verification failed: the downloaded APK does not match its SHA-256 checksum, so it was not installed."

    private fun findAssetUrl(assets: org.json.JSONArray, name: String): String? {
        for (i in 0 until assets.length()) {
            val candidate = assets.optJSONObject(i) ?: continue
            if (candidate.optString("name") == name) {
                return candidate.optString("browser_download_url").takeIf { it.startsWith("https://") }
            }
        }
        return null
    }

    private fun fetchSums(url: String): String {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Camera-Android-UpdateChecker")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException(MISSING_SUMS_ERROR)
            }
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size > 64 * 1024) throw IllegalStateException(MISSING_SUMS_ERROR)
            return String(bytes, Charsets.UTF_8)
        } finally {
            connection?.disconnect()
        }
    }

    /** Parses sha256sum output (`<hex>  <name>` or `<hex> *<name>`) for [assetName]. */
    internal fun parseSha256Sums(text: String, assetName: String): String? {
        for (line in text.lineSequence()) {
            val match = Regex("^([0-9a-fA-F]{64})[ \\t]+\\*?(.+?)\\s*$").matchEntire(line.trim()) ?: continue
            val name = match.groupValues[2].trim().removePrefix("./").substringAfterLast('/')
            if (name == assetName) return match.groupValues[1].lowercase()
        }
        return null
    }

    internal fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun verifySha256(file: File, expectedHex: String): Boolean =
        expectedHex.length == 64 && sha256Hex(file).equals(expectedHex, ignoreCase = true)

    private fun installedVersionCode(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    internal fun variantForPackage(packageName: String): String? =
        RELEASE_VARIANTS[packageName]

    /**
     * Every variant the release workflow publishes, package name to asset
     * suffix. UpdateCheckerTest parses the workflow matrix and fails if
     * this map and the workflow drift apart: a missing entry silently
     * strands that variant without updates.
     */
    internal val RELEASE_VARIANTS: Map<String, String> = mapOf(
        "it.frafol.camera" to "generic",
        "com.motorola.camera3" to "motorola",
        "org.codeaurora.snapcam" to "snapcam",
        "com.samsung.android.scan3d" to "samsung",
        "com.samsung.android.ruler" to "samsung-ruler",
        "com.ss.android.ugc.aweme" to "aweme"
    )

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

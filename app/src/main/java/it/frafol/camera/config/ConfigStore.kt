package it.frafol.camera.config

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import it.frafol.camera.BuildConfig
import it.frafol.camera.TransitionTuning
import java.io.File
import java.time.Instant

/** Named presets on disk plus the one-step undo backup. All IO is called off the main thread. */
class ConfigStore(private val context: Context) {
    private val dir: File get() = File(context.filesDir, "configs").apply { mkdirs() }
    private val backupFile: File get() = File(dir, ".undo-backup.camcfg")

    fun list(): List<ConfigDocument> = dir.listFiles { f -> f.extension == ConfigFormat.EXTENSION }
        .orEmpty().mapNotNull { f -> runCatching { ConfigFormat.parse(f.readText()) }.getOrNull() }
        .sortedBy { it.name.lowercase() }

    private fun fileFor(name: String): File =
        File(dir, name.replace(Regex("[^A-Za-z0-9 _-]"), "_").trim().ifBlank { "Config" } + "." + ConfigFormat.EXTENSION)

    fun save(doc: ConfigDocument, values: Map<String, ConfigValue>): File {
        val f = fileFor(doc.name)
        f.writeText(serialize(doc.name, doc.author, doc.description, doc.phoneModel, doc.deviceProfileId, values))
        return f
    }

    fun delete(name: String): Boolean = fileFor(name).delete()
    fun rename(old: String, new: String): Boolean {
        val doc = list().firstOrNull { it.name == old } ?: return false
        save(doc.copy(name = new), doc.values)
        if (fileFor(old) != fileFor(new)) delete(old)
        return true
    }
    fun duplicate(name: String): Boolean {
        val doc = list().firstOrNull { it.name == name } ?: return false
        var copy = "$name (2)"; var n = 3
        while (fileFor(copy).exists()) copy = "$name (${n++})"
        save(doc.copy(name = copy), doc.values)
        return true
    }

    fun serialize(
        name: String, author: String?, description: String?,
        phoneModel: String, profileId: String, values: Map<String, ConfigValue>
    ): String = ConfigFormat.serialize(
        name, author, description, BuildConfig.VERSION_NAME,
        Instant.now().toString(), phoneModel, profileId, values
    )

    fun currentPhoneModel(): String = listOf(Build.MANUFACTURER, Build.MODEL)
        .filter { !it.isNullOrBlank() }.joinToString(" ").trim()

    /** Snapshot of current values for [keys], kept so the last import can be undone. */
    fun writeUndoBackup(t: ConfigTargets, keys: Set<String>) {
        backupFile.writeText(
            serialize("Undo backup", null, null, currentPhoneModel(), t.profile.id, ConfigRegistry.snapshot(t, keys))
        )
    }
    fun hasUndoBackup(): Boolean = backupFile.exists()
    fun readUndoBackup(): ConfigDocument? =
        runCatching { ConfigFormat.parse(backupFile.readText()) }.getOrNull()
    fun clearUndoBackup() { backupFile.delete() }

    /** Restore device-profile defaults (same values as Reset, plus Pro/Live defaults). */
    fun restoreProfileDefaults(t: ConfigTargets) {
        t.settings.resetAll()
        // Pro look/manual back to neutral defaults through the registry defaults.
        val proDefaults = ConfigRegistry.entries.filter { it.section == "pro" }
            .associate { it.key to it.defaultValue }
        ConfigRegistry.apply(t, proDefaults)
        t.setLive(it.frafol.camera.LiveStreamSettings())
        TransitionTuning.reset(context)
    }

    fun readUri(uri: Uri): String {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(ConfigFormat.MAX_BYTES + 1)
            var total = 0
            while (total < buf.size) {
                val n = input.read(buf, total, buf.size - total)
                if (n < 0) break
                total += n
            }
            if (total > ConfigFormat.MAX_BYTES) throw ConfigFormatException("File too large")
            buf.copyOf(total)
        } ?: throw ConfigFormatException("Could not open file")
        return bytes.toString(Charsets.UTF_8)
    }

    fun writeUri(uri: Uri, text: String) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ?: throw ConfigFormatException("Could not write file")
    }

    /** Cache file for sharing through the existing FileProvider. */
    fun shareFile(name: String, text: String): File {
        val shareDir = File(context.cacheDir, "configs").apply { mkdirs() }
        return File(shareDir, fileFor(name).name).apply { writeText(text) }
    }
}

/** A .camcfg/.xml opened from another app, waiting for the import screen. */
object ConfigIntents {
    var pendingUri by androidx.compose.runtime.mutableStateOf<Uri?>(null)
}

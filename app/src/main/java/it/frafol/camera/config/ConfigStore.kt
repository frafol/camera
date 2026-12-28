package it.frafol.camera.config

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import it.frafol.camera.BuildConfig
import it.frafol.camera.TransitionTuning
import java.io.File
import java.io.IOException
import java.time.Instant

/**
 * Collision-free preset file names.
 *
 * The old sanitizing replaced every unsafe character with "_", so distinct
 * names ("A/B", "A_B", "A:B", any non-ASCII name) silently overwrote each
 * other. Now unsafe UTF-8 bytes are percent-encoded and "%" itself is
 * encoded, so distinct names always map to distinct files. Names made only
 * of safe characters keep their historical file name, and [ConfigStore]
 * still finds pre-existing presets by the name inside the document, so old
 * files stay loadable, renamable and deletable.
 */
object ConfigFileNames {
    fun encode(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isBlank()) return "Config"
        val out = StringBuilder()
        for (byte in trimmed.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt().toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == ' ' || c == '_' || c == '-') {
                out.append(c)
            } else {
                out.append('%').append("%02X".format(byte.toInt() and 0xFF))
            }
        }
        // A leading dot would hide the file / clash with the undo backup.
        return out.toString().replaceFirst(".", "%2E")
    }

    /** Historical sanitized base name, for locating presets saved before encoding. */
    fun legacy(name: String): String =
        name.replace(Regex("[^A-Za-z0-9 _-]"), "_").trim().ifBlank { "Config" }

    /** True when saving [name] would overwrite a different existing preset. */
    fun needsOverwriteConfirmation(
        existingNames: Collection<String>,
        name: String,
        excluding: String? = null
    ): Boolean = existingNames.any {
        it.equals(name.trim(), ignoreCase = true) && !it.equals(excluding, ignoreCase = true)
    }
}

/** Named presets on disk plus the one-step undo backup. All IO is called off the main thread. */
class ConfigStore(private val context: Context) {
    private val dir: File get() = File(context.filesDir, "configs").apply { mkdirs() }
    private val backupFile: File get() = File(dir, ".undo-backup.camcfg")

    fun list(): List<ConfigDocument> = dir.listFiles { f -> f.extension == ConfigFormat.EXTENSION }
        .orEmpty().mapNotNull { f -> runCatching { ConfigFormat.parse(f.readText()) }.getOrNull() }
        .sortedBy { it.name.lowercase() }

    private fun encodedFile(name: String): File =
        File(dir, ConfigFileNames.encode(name) + "." + ConfigFormat.EXTENSION)

    /**
     * The file holding preset [name]: matched by the document name inside
     * (so presets saved with the old sanitized names keep working), then
     * the legacy sanitized path, then the encoded path for new presets.
     * A case-only difference on a case-insensitive filesystem gets a hash
     * suffix instead of overwriting the other preset.
     */
    private fun fileFor(name: String): File {
        val files = dir.listFiles { f -> f.extension == ConfigFormat.EXTENSION }.orEmpty()
        for (f in files) {
            val docName = runCatching { ConfigFormat.parse(f.readText()).name }.getOrNull()
            if (docName == name) return f
        }
        val legacy = File(dir, ConfigFileNames.legacy(name) + "." + ConfigFormat.EXTENSION)
        if (legacy.exists()) {
            val docName = runCatching { ConfigFormat.parse(legacy.readText()).name }.getOrNull()
            if (docName == null || docName == name) return legacy
        }
        val encoded = encodedFile(name)
        val clash = files.any {
            it.name.equals(encoded.name, ignoreCase = true) && it.name != encoded.name
        }
        return if (clash) {
            File(
                dir,
                ConfigFileNames.encode(name) + "-" +
                    Integer.toHexString(name.hashCode()) + "." + ConfigFormat.EXTENSION
            )
        } else encoded
    }

    fun save(doc: ConfigDocument, values: Map<String, ConfigValue>): File {
        val f = fileFor(doc.name)
        f.writeText(serialize(doc.name, doc.author, doc.description, doc.phoneModel, doc.deviceProfileId, values))
        return f
    }

    fun delete(name: String): Boolean = fileFor(name).delete()
    fun rename(old: String, new: String): Boolean {
        val doc = list().firstOrNull { it.name == old } ?: return false
        val oldFile = fileFor(old)
        save(doc.copy(name = new), doc.values)
        val newFile = fileFor(new)
        if (oldFile.absolutePath != newFile.absolutePath) oldFile.delete()
        return true
    }
    fun duplicate(name: String): Boolean {
        val doc = list().firstOrNull { it.name == name } ?: return false
        val existing = list().map { it.name }
        var copy = "$name (2)"; var n = 3
        while (existing.any { it.equals(copy, ignoreCase = true) } || encodedFile(copy).exists()) {
            copy = "$name (${n++})"
        }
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
        t.settings.sanitize(t.caps)
        // Pro look/manual back to neutral defaults through the registry defaults.
        val proDefaults = ConfigRegistry.entries.filter { it.section == "pro" }
            .associate { it.key to it.defaultValue }
        ConfigRegistry.apply(t, proDefaults)
        t.setLive(it.frafol.camera.LiveStreamSettings())
        TransitionTuning.reset(context)
    }

    fun readUri(uri: Uri): String {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(ConfigFormat.MAX_BYTES + 1)
                var total = 0
                while (total < buf.size) {
                    val n = input.read(buf, total, buf.size - total)
                    if (n < 0) break
                    total += n
                }
                if (total > ConfigFormat.MAX_BYTES) throw ConfigFormatException("File too large")
                buf.copyOf(total)
            }
        } catch (e: ConfigFormatException) {
            throw e
        } catch (e: IOException) {
            throw ConfigFormatException("Could not open file")
        } catch (e: SecurityException) {
            // Permission revoked between picking and reading: message, no crash.
            throw ConfigFormatException("Could not open file")
        } ?: throw ConfigFormatException("Could not open file")
        return bytes.toString(Charsets.UTF_8)
    }

    fun writeUri(uri: Uri, text: String) {
        try {
            context.contentResolver.openOutputStream(uri, "wt")
                ?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                ?: throw ConfigFormatException("Could not write file")
        } catch (e: ConfigFormatException) {
            throw e
        } catch (e: IOException) {
            throw ConfigFormatException("Could not write file")
        } catch (e: SecurityException) {
            throw ConfigFormatException("Could not write file")
        }
    }

    /** Cache file for sharing through the existing FileProvider. */
    fun shareFile(name: String, text: String): File {
        val shareDir = File(context.cacheDir, "configs").apply { mkdirs() }
        return File(shareDir, ConfigFileNames.encode(name) + "." + ConfigFormat.EXTENSION).apply { writeText(text) }
    }
}

/** A .camcfg/.xml opened from another app, waiting for the import screen. */
object ConfigIntents {
    var pendingUri by androidx.compose.runtime.mutableStateOf<Uri?>(null)
}

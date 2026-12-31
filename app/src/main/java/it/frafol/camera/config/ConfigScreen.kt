package it.frafol.camera.config

import android.content.Intent
import java.io.IOException
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import it.frafol.camera.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class ChecklistKind { SAVE_PRESET, EXPORT_FILE, SHARE, IMPORT }

private class ChecklistState(
    val kind: ChecklistKind,
    val title: String,
    val values: Map<String, ConfigValue>,
    val sourceDevice: ImportSourceDevice,
    val quality: Map<String, MappingQuality> = emptyMap(),
    val notes: Map<String, String> = emptyMap(),
    val warnings: Map<String, String> = emptyMap(),
    val issues: List<GCamImportIssue> = emptyList(),
    val gcamResult: GCamImportResult? = null
) {
    val otherPhone: Boolean get() = sourceDevice != ImportSourceDevice.SAME_DEVICE
}

@Composable
fun ConfigScreen(
    targets: ConfigTargets,
    initialImportText: String?,
    onConsumeInitialImport: () -> Unit,
    onApplied: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { ConfigStore(context) }
    var presets by remember { mutableStateOf<List<ConfigDocument>>(emptyList()) }
    var checklist by remember { mutableStateOf<ChecklistState?>(null) }
    var nameDialog by remember { mutableStateOf<String?>(null) } // pending preset name flow marker
    var renameTarget by remember { mutableStateOf<String?>(null) }
    var confirmRestore by remember { mutableStateOf(false) }
    // (preset name, action) waiting for overwrite confirmation.
    var confirmOverwrite by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var hasUndo by remember { mutableStateOf(false) }
    var presetName by remember { mutableStateOf("") }
    var presetAuthor by remember { mutableStateOf("") }
    var presetDesc by remember { mutableStateOf("") }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
    fun refresh() {
        scope.launch {
            val (list, undo) = withContext(Dispatchers.IO) { store.list() to store.hasUndoBackup() }
            presets = list; hasUndo = undo
        }
    }
    LaunchedEffect(Unit) { refresh() }

    fun openImport(text: String, fallbackName: String) {
        scope.launch {
            try {
                val trimmed = text.removePrefix("\uFEFF").trimStart()
                if (trimmed.startsWith("<")) {
                    val result = withContext(Dispatchers.Default) {
                        GCamImport.convert(GCamImport.parseDocument(text), targets)
                    }
                    checklist = ChecklistState(
                        ChecklistKind.IMPORT, tr("Import GCam config"), result.values,
                        sourceDevice = result.sourceDevice, quality = result.quality,
                        notes = result.notes, warnings = result.warnings,
                        issues = result.issues, gcamResult = result
                    )
                } else {
                    val doc = withContext(Dispatchers.Default) { ConfigFormat.parse(text) }
                    checklist = ChecklistState(
                        ChecklistKind.IMPORT, doc.name.ifBlank { fallbackName }, doc.values,
                        sourceDevice = when {
                            doc.deviceProfileId.isBlank() -> ImportSourceDevice.UNKNOWN_DEVICE
                            doc.deviceProfileId == targets.profile.id -> ImportSourceDevice.SAME_DEVICE
                            else -> ImportSourceDevice.DIFFERENT_DEVICE
                        },
                        issues = doc.ignoredKeys.map {
                            GCamImportIssue(it, GCamIssueKind.UNKNOWN_KEY, "Unknown or invalid config key; it is not applied.")
                        }
                    )
                }
            } catch (e: ConfigFormatException) {
                toast(tr(e.message ?: "Invalid config file"))
            } catch (e: Exception) {
                toast(tr("Invalid config file"))
            }
        }
    }

    LaunchedEffect(initialImportText) {
        if (initialImportText != null) {
            openImport(initialImportText, tr("Imported config"))
            onConsumeInitialImport()
        }
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val text = withContext(Dispatchers.IO) { store.readUri(uri) }
                openImport(text, tr("Imported config"))
            } catch (e: ConfigFormatException) { toast(tr(e.message ?: "Invalid config file")) }
            catch (e: IOException) { toast(tr("Could not open file")) }
            catch (e: SecurityException) { toast(tr("Could not open file")) }
            catch (e: Exception) { toast(tr("Could not open file")) }
        }
    }
    var pendingExportText by remember { mutableStateOf<String?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val text = pendingExportText; pendingExportText = null
        if (uri != null && text != null) scope.launch {
            try {
                withContext(Dispatchers.IO) { store.writeUri(uri, text) }
                toast(tr("Config exported."))
            } catch (e: Exception) { toast(tr("Could not export config.")) }
        }
    }

    fun currentChecklist(kind: ChecklistKind, title: String) {
        checklist = ChecklistState(kind, title, ConfigRegistry.snapshot(targets), ImportSourceDevice.SAME_DEVICE)
    }

    fun finishChecklist(state: ChecklistState, selected: Set<String>) {
        val values = state.values.filterKeys { it in selected }
        when (state.kind) {
            ChecklistKind.SAVE_PRESET -> {
                fun doSave() {
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                store.save(
                                    ConfigDocument(presetName.trim(), presetAuthor, presetDesc, "", "", store.currentPhoneModel(), targets.profile.id, 1, values, emptyList()),
                                    values
                                )
                            }
                            checklist = null; refresh(); toast(tr("Config saved."))
                        } catch (e: IOException) { toast(tr("Could not write file")) }
                        catch (e: SecurityException) { toast(tr("Could not write file")) }
                    }
                }
                if (ConfigFileNames.needsOverwriteConfirmation(presets.map { it.name }, presetName)) {
                    confirmOverwrite = presetName.trim() to { doSave() }
                } else doSave()
            }
            ChecklistKind.EXPORT_FILE -> {
                pendingExportText = store.serialize(
                    presetName.ifBlank { "Camera config" }, presetAuthor, presetDesc,
                    store.currentPhoneModel(), targets.profile.id, values
                )
                checklist = null
                exportLauncher.launch(presetName.ifBlank { "camera-config" } + "." + ConfigFormat.EXTENSION)
            }
            ChecklistKind.SHARE -> {
                val text = store.serialize(
                    presetName.ifBlank { "Camera config" }, presetAuthor, presetDesc,
                    store.currentPhoneModel(), targets.profile.id, values
                )
                scope.launch {
                    try {
                        val file = withContext(Dispatchers.IO) { store.shareFile(presetName.ifBlank { "camera-config" }, text) }
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        checklist = null
                        context.startActivity(Intent.createChooser(intent, tr("Share config")))
                    } catch (e: IOException) { toast(tr("Could not write file")) }
                    catch (e: SecurityException) { toast(tr("Could not write file")) }
                }
            }
            ChecklistKind.IMPORT -> {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { store.writeUndoBackup(targets, values.keys) }
                    } catch (e: IOException) {
                        toast(tr("Could not write file")); return@launch
                    } catch (e: SecurityException) {
                        toast(tr("Could not write file")); return@launch
                    }
                    ConfigRegistry.apply(targets, values)
                    checklist = null; refresh(); onApplied()
                    toast(tr("Config applied."))
                }
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(tr("Configs"), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                IconButton(
                    onClick = { if (checklist != null) checklist = null else onDismiss() },
                    modifier = Modifier.size(40.dp).clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = tr("Close"), modifier = Modifier.size(22.dp))
                }
            }
            val state = checklist
            if (state != null) {
                ChecklistView(
                    targets = targets, state = state,
                    onCancel = { checklist = null },
                    onConfirm = { selected -> finishChecklist(state, selected) }
                )
            } else {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        tr("Named presets of your camera settings. Export and import let you choose exactly which settings travel."),
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f), fontSize = 13.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { nameDialog = "save" }) { Text(tr("Save current")) }
                        OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) { Text(tr("Import file")) }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { nameDialog = "export" }) { Text(tr("Export file")) }
                        OutlinedButton(onClick = { nameDialog = "share" }) { Text(tr("Share")) }
                    }
                    if (hasUndo) {
                        OutlinedButton(onClick = {
                            scope.launch {
                                val backup = withContext(Dispatchers.IO) { store.readUndoBackup() }
                                if (backup != null) {
                                    ConfigRegistry.apply(targets, backup.values)
                                    withContext(Dispatchers.IO) { store.clearUndoBackup() }
                                    refresh(); onApplied(); toast(tr("Import undone."))
                                }
                            }
                        }) { Text(tr("Undo last import")) }
                    }
                    OutlinedButton(onClick = { confirmRestore = true }) {
                        Text(tr("Restore device profile defaults"))
                    }
                    if (presets.isEmpty()) {
                        Text(tr("No saved configs yet."), color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f))
                    }
                    presets.forEach { doc ->
                        Surface(
                            Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer
                        ) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(doc.name, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                                val meta = listOfNotNull(
                                    doc.author?.takeIf { it.isNotBlank() },
                                    doc.phoneModel.takeIf { it.isNotBlank() },
                                    doc.description?.takeIf { it.isNotBlank() }
                                ).joinToString(" • ")
                                if (meta.isNotBlank()) Text(meta, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = {
                                        checklist = ChecklistState(
                                            ChecklistKind.IMPORT, doc.name, doc.values,
                                            sourceDevice = when {
                                                doc.deviceProfileId.isBlank() -> ImportSourceDevice.UNKNOWN_DEVICE
                                                doc.deviceProfileId == targets.profile.id -> ImportSourceDevice.SAME_DEVICE
                                                else -> ImportSourceDevice.DIFFERENT_DEVICE
                                            },
                                            issues = doc.ignoredKeys.map {
                                                GCamImportIssue(it, GCamIssueKind.UNKNOWN_KEY, "Unknown or invalid config key; it is not applied.")
                                            }
                                        )
                                    }) { Text(tr("Load")) }
                                    TextButton(onClick = { renameTarget = doc.name; presetName = doc.name }) { Text(tr("Rename")) }
                                    TextButton(onClick = {
                                        scope.launch {
                                            try { withContext(Dispatchers.IO) { store.duplicate(doc.name) } }
                                            catch (e: IOException) { toast(tr("Could not write file")) }
                                            catch (e: SecurityException) { toast(tr("Could not write file")) }
                                            refresh()
                                        }
                                    }) { Text(tr("Duplicate")) }
                                    TextButton(onClick = {
                                        scope.launch {
                                            try { withContext(Dispatchers.IO) { store.delete(doc.name) } }
                                            catch (e: IOException) { toast(tr("Could not write file")) }
                                            catch (e: SecurityException) { toast(tr("Could not write file")) }
                                            refresh()
                                        }
                                    }) { Text(tr("Delete")) }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }

    if (nameDialog != null || renameTarget != null) {
        AlertDialog(
            onDismissRequest = { nameDialog = null; renameTarget = null },
            title = { Text(tr(if (renameTarget != null) "Rename config" else "Config details")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(presetName, { presetName = it }, label = { Text(tr("Name")) }, singleLine = true)
                    if (renameTarget == null) {
                        OutlinedTextField(presetAuthor, { presetAuthor = it }, label = { Text(tr("Author (optional)")) }, singleLine = true)
                        OutlinedTextField(presetDesc, { presetDesc = it }, label = { Text(tr("Description (optional)")) })
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = presetName.isNotBlank(),
                    onClick = {
                        val action = nameDialog; val rename = renameTarget
                        nameDialog = null; renameTarget = null
                        if (rename != null) {
                            fun doRename() {
                                scope.launch {
                                    try { withContext(Dispatchers.IO) { store.rename(rename, presetName.trim()) } }
                                    catch (e: IOException) { toast(tr("Could not write file")) }
                                    catch (e: SecurityException) { toast(tr("Could not write file")) }
                                    refresh()
                                }
                            }
                            if (ConfigFileNames.needsOverwriteConfirmation(
                                    presets.map { it.name }, presetName, excluding = rename
                                )
                            ) {
                                confirmOverwrite = presetName.trim() to { doRename() }
                            } else doRename()
                        } else when (action) {
                            "save" -> currentChecklist(ChecklistKind.SAVE_PRESET, tr("Save config"))
                            "export" -> currentChecklist(ChecklistKind.EXPORT_FILE, tr("Export config"))
                            "share" -> currentChecklist(ChecklistKind.SHARE, tr("Share config"))
                        }
                    }
                ) { Text(tr("Continue")) }
            },
            dismissButton = {
                TextButton(onClick = { nameDialog = null; renameTarget = null }) { Text(tr("Cancel")) }
            }
        )
    }
    confirmOverwrite?.let { (name, action) ->
        AlertDialog(
            onDismissRequest = { confirmOverwrite = null },
            title = { Text(tr("Overwrite config")) },
            text = { Text(tr("A config named {0} already exists. Overwrite it?", name)) },
            confirmButton = {
                TextButton(onClick = { confirmOverwrite = null; action() }) { Text(tr("Overwrite")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmOverwrite = null }) { Text(tr("Cancel")) }
            }
        )
    }
    if (confirmRestore) {
        AlertDialog(
            onDismissRequest = { confirmRestore = false },
            title = { Text(tr("Restore device profile defaults")) },
            text = { Text(tr("All settings return to this phone profile defaults. Saved configs are kept.")) },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestore = false
                    store.restoreProfileDefaults(targets)
                    onApplied(); toast(tr("Defaults restored."))
                }) { Text(tr("Restore")) }
            },
            dismissButton = { TextButton(onClick = { confirmRestore = false }) { Text(tr("Cancel")) } }
        )
    }
}

@Composable
private fun ChecklistView(
    targets: ConfigTargets,
    state: ChecklistState,
    onCancel: () -> Unit,
    onConfirm: (Set<String>) -> Unit
) {
    val current = remember(state) { ConfigRegistry.snapshot(targets) }
    val disabledReasons = remember(state) {
        state.values.mapValues { (key, value) ->
            val entry = ConfigRegistry.find(key)
            entry?.validate(value) ?: entry?.unsupportedReason(targets, value)
        }.filterValues { it != null }
    }
    val importPrefs = remember { GCamImportPreferences(targets.context) }
    var selected by remember(state) {
        mutableStateOf(
            GCamChecklistPolicy.initialSelection(
                values = state.values,
                disabledKeys = disabledReasons.keys,
                quality = state.quality,
                sourceDevice = state.sourceDevice,
                preselectApproximate = importPrefs.preselectApproximateMappings,
                preselectDeviceSpecificWhenSourceUnknown =
                    state.gcamResult != null &&
                        importPrefs.preselectDeviceSpecificWhenSourceUnknown,
                deviceSpecific = { ConfigRegistry.find(it)?.deviceSpecific == true }
            )
        )
    }
    var showFullReport by remember(state) { mutableStateOf(state.values.isEmpty()) }
    Column(Modifier.fillMaxSize()) {
        Text(state.title, Modifier.padding(horizontal = 18.dp), fontSize = 17.sp, fontWeight = FontWeight.Bold)
        if (state.kind == ChecklistKind.IMPORT &&
            (state.sourceDevice == ImportSourceDevice.DIFFERENT_DEVICE || state.gcamResult != null)
        ) {
            Text(
                tr(
                    if (state.sourceDevice == ImportSourceDevice.DIFFERENT_DEVICE) {
                        "This config comes from another phone model. Device-specific values are unchecked."
                    } else {
                        "The source device cannot be verified from this file. Device-specific values follow your GCam import preference."
                    }
                ),
                Modifier.padding(horizontal = 18.dp, vertical = 4.dp), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
            )
        }
        state.gcamResult?.let { result ->
            Text(
                tr(
                    "Recognized: {0} • Exact: {1} • Approximate: {2} • Unsupported: {3} • Invalid: {4}",
                    result.converted.size, result.exactCount, result.approximateCount,
                    result.unsupportedCount, result.invalidCount
                ),
                Modifier.padding(horizontal = 18.dp, vertical = 4.dp), fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f)
            )
            if (result.values.isEmpty()) {
                Text(
                    tr("No mappable settings found in this GCam config."),
                    Modifier.padding(horizontal = 18.dp, vertical = 4.dp), fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
        Row(Modifier.padding(horizontal = 10.dp)) {
            TextButton(onClick = { selected = GCamChecklistPolicy.selectAll(state.values, disabledReasons.keys) }) { Text(tr("Select all")) }
            TextButton(onClick = { selected = emptySet() }) { Text(tr("Deselect all")) }
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for (section in ConfigRegistry.SECTIONS) {
                val items = ConfigRegistry.entries.filter { it.section == section && it.key in state.values }
                if (items.isEmpty()) continue
                val enabledKeys = items.map { it.key }.filter { it !in disabledReasons }
                val checkedCount = enabledKeys.count { it in selected }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TriStateCheckbox(
                        state = when {
                            enabledKeys.isEmpty() || checkedCount == 0 -> ToggleableState.Off
                            checkedCount == enabledKeys.size -> ToggleableState.On
                            else -> ToggleableState.Indeterminate
                        },
                        onClick = {
                            selected = if (checkedCount == enabledKeys.size) selected - enabledKeys.toSet()
                            else selected + enabledKeys
                        },
                        enabled = enabledKeys.isNotEmpty()
                    )
                    Text(
                        ConfigRegistry.sectionLabel(section), fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary, fontSize = 13.sp
                    )
                }
                for (entry in items) {
                    val reason = disabledReasons[entry.key]
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = reason == null) {
                                selected = if (entry.key in selected) selected - entry.key else selected + entry.key
                            }
                            .padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = entry.key in selected,
                            onCheckedChange = { on ->
                                selected = if (on) selected + entry.key else selected - entry.key
                            },
                            enabled = reason == null
                        )
                        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                            Text(tr(entry.labelKey), fontSize = 14.sp)
                            val detail = when {
                                reason != null -> tr(reason)
                                state.kind == ChecklistKind.IMPORT ->
                                    "${current[entry.key]?.display() ?: "-"} → ${state.values[entry.key]?.display()}"
                                else -> state.values[entry.key]?.display() ?: ""
                            }
                            Text(detail, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
                            val note = state.notes[entry.key]
                            if (note != null) {
                                val quality = if (state.quality[entry.key] == MappingQuality.EXACT) tr("Exact mapping") else tr("Approximate mapping")
                                Text("$quality • ${tr(note)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                            }
                            state.warnings[entry.key]?.let { warning ->
                                Text(tr(warning), fontSize = 11.sp, color = MaterialTheme.colorScheme.error)
                            }
                            if (entry.deviceSpecific) {
                                Text(tr("Device-specific"), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f))
                            }
                        }
                    }
                }
            }
            if (state.issues.isNotEmpty()) {
                TextButton(onClick = { showFullReport = !showFullReport }) {
                    Text(
                        tr(if (showFullReport) "Hide full import report" else "Show full import report") +
                            " (${state.issues.size})"
                    )
                }
                if (showFullReport) {
                    for (issue in state.issues) {
                        Column(Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp, bottom = 4.dp)) {
                            Text(issue.key, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                tr(issue.reasonKey) +
                                    (issue.originalValue?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onCancel) { Text(tr("Cancel")) }
            Button(onClick = { onConfirm(selected) }, enabled = selected.isNotEmpty()) {
                Text(tr(if (state.kind == ChecklistKind.IMPORT) "Apply" else "Continue"))
            }
        }
    }
}

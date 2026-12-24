package it.frafol.camera

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * State of the in-app update flow. The app NEVER downloads or installs anything silently: it first shows the
 * "update available" screen, the person taps Install, the download shows its progress (and can be cancelled),
 * and only then Android's own installer is opened.
 */
object UpdateUi {
    enum class Phase { IDLE, AVAILABLE, DOWNLOADING, ERROR }

    var phase by mutableStateOf(Phase.IDLE)
        private set
    var info by mutableStateOf<UpdateChecker.UpdateInfo?>(null)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var errorText by mutableStateOf("")
        private set
    /** True while a (manual or automatic) check is running. */
    var checking by mutableStateOf(false)
        private set
    var releasePickerVisible by mutableStateOf(false)
        private set
    var loadingReleases by mutableStateOf(false)
        private set
    var releaseListFailed by mutableStateOf(false)
        private set
    var releaseChoices by mutableStateOf<List<UpdateChecker.UpdateInfo>>(emptyList())
        private set

    private var downloadJob: Job? = null
    private var autoChecked = false

    /** Check at app start (once per process), only if automatic updates are enabled. */
    fun autoCheck(context: Context, scope: CoroutineScope) {
        if (autoChecked) return
        autoChecked = true
        if (!UpdateChecker.isEnabled(context)) return
        check(context, scope, manual = false)
    }

    /** [manual] = pressed "Check for updates": always reports the outcome. */
    fun check(context: Context, scope: CoroutineScope, manual: Boolean) {
        if (checking || phase == Phase.DOWNLOADING) return
        val app = context.applicationContext
        checking = true
        scope.launch {
            try {
                when (val r = UpdateChecker.check(app, manual)) {
                    is UpdateChecker.CheckResult.Available -> {
                        info = r.info
                        progress = 0f
                        phase = Phase.AVAILABLE
                    }
                    is UpdateChecker.CheckResult.UpToDate -> {
                        if (manual) Toast.makeText(app, tr("The app is up to date"), Toast.LENGTH_SHORT).show()
                    }
                    is UpdateChecker.CheckResult.Failed -> {
                        if (manual) Toast.makeText(app, tr("Could not check for updates"), Toast.LENGTH_SHORT).show()
                    }
                }
            } finally {
                checking = false
            }
        }
    }

    fun startDownload(context: Context, scope: CoroutineScope) {
        val target = info ?: return
        if (phase == Phase.DOWNLOADING) return
        val app = context.applicationContext
        progress = 0f
        phase = Phase.DOWNLOADING
        downloadJob = scope.launch {
            try {
                val apk = UpdateChecker.download(app, target) { progress = it }
                phase = Phase.IDLE
                UpdateChecker.install(app, apk)
            } catch (e: CancellationException) {
                phase = Phase.IDLE
                throw e
            } catch (e: Exception) {
                errorText = tr(e.message ?: e.javaClass.simpleName)
                phase = Phase.ERROR
            }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        phase = Phase.IDLE
        progress = 0f
    }

    fun openReleasePicker(context: Context, scope: CoroutineScope) {
        releasePickerVisible = true
        loadingReleases = true
        releaseListFailed = false
        releaseChoices = emptyList()
        scope.launch {
            try {
                releaseChoices = UpdateChecker.availableReleases(context.applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                releaseListFailed = true
            } finally {
                loadingReleases = false
            }
        }
    }

    fun selectRelease(release: UpdateChecker.UpdateInfo) {
        info = release
        progress = 0f
        releasePickerVisible = false
        phase = Phase.AVAILABLE
    }

    fun closeReleasePicker() {
        releasePickerVisible = false
    }

    fun dismiss() {
        if (phase == Phase.DOWNLOADING) return
        phase = Phase.IDLE
    }
}

private fun formatMb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1_048_576f)

/** The update screen. Put it once at the top of the UI tree. */
@Composable
fun UpdateDialogHost() {
    val context = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    if (UpdateUi.releasePickerVisible) {
        AlertDialog(
            onDismissRequest = { UpdateUi.closeReleasePicker() },
            title = { Text(tr("Available versions")) },
            text = {
                when {
                    UpdateUi.loadingReleases -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(tr("Loading releases…"), fontSize = 13.sp)
                    }
                    UpdateUi.releaseListFailed -> Text(tr("Could not load releases"), fontSize = 13.sp)
                    UpdateUi.releaseChoices.isEmpty() -> Text(tr("No compatible releases available"), fontSize = 13.sp)
                    else -> Column(
                        modifier = Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        UpdateUi.releaseChoices.forEach { release ->
                            TextButton(
                                onClick = { UpdateUi.selectRelease(release) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        release.tag.removePrefix("v") + if (release.prerelease) " · ${tr("Pre-release")}" else "",
                                        fontSize = 14.sp
                                    )
                                    if (release.size > 0L) {
                                        Text(formatMb(release.size), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                if (UpdateUi.releaseListFailed) {
                    TextButton(onClick = { UpdateUi.openReleasePicker(context, scope) }) { Text(tr("Retry")) }
                }
            },
            dismissButton = { TextButton(onClick = { UpdateUi.closeReleasePicker() }) { Text(tr("Close")) } }
        )
        return
    }
    val phase = UpdateUi.phase
    if (phase == UpdateUi.Phase.IDLE) return
    val info = UpdateUi.info ?: return

    when (phase) {
        UpdateUi.Phase.AVAILABLE -> AlertDialog(
            onDismissRequest = { UpdateUi.dismiss() },
            title = { Text(tr("Update available")) },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())
                ) {
                    Text(
                        tr("Version {0} is available (you have {1}).", info.tag.removePrefix("v"), BuildConfig.VERSION_NAME) +
                            if (info.size > 0L) " " + formatMb(info.size) else "",
                        fontSize = 14.sp
                    )
                    if (info.notes.isNotBlank()) {
                        Text(info.notes, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f))
                    }
                }
            },
            confirmButton = { TextButton(onClick = { UpdateUi.startDownload(context, scope) }) { Text(tr("Install")) } },
            dismissButton = { TextButton(onClick = { UpdateUi.dismiss() }) { Text(tr("Later")) } }
        )

        UpdateUi.Phase.DOWNLOADING -> AlertDialog(
            // Not dismissable by tapping outside: only the Cancel button stops the download
            onDismissRequest = {},
            title = { Text(tr("Downloading update")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    LinearProgressIndicator(progress = { UpdateUi.progress }, modifier = Modifier.fillMaxWidth())
                    val pct = (UpdateUi.progress * 100f).toInt()
                    Text(
                        if (info.size > 0L) "$pct%  ·  ${formatMb((info.size * UpdateUi.progress).toLong())} / ${formatMb(info.size)}" else "$pct%",
                        fontSize = 13.sp
                    )
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { UpdateUi.cancelDownload() }) { Text(tr("Cancel")) } }
        )

        UpdateUi.Phase.ERROR -> AlertDialog(
            onDismissRequest = { UpdateUi.dismiss() },
            title = { Text(tr("Update failed")) },
            text = { Text(UpdateUi.errorText, fontSize = 13.sp) },
            confirmButton = { TextButton(onClick = { UpdateUi.startDownload(context, scope) }) { Text(tr("Retry")) } },
            dismissButton = { TextButton(onClick = { UpdateUi.dismiss() }) { Text(tr("Close")) } }
        )

        UpdateUi.Phase.IDLE -> Unit
    }
}

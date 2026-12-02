package it.frafol.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

enum class Compatibility { SUPPORTED, COMPATIBLE, LIMITED }

/** One line of the device check: an icon state + text. */
data class CheckLine(val ok: Boolean?, val title: String, val detail: String)

/** Result of the first-run hardware check. */
data class DeviceCheck(
    val device: String,
    val androidVersion: String,
    val profileName: String,
    val compatibility: Compatibility,
    val lines: List<CheckLine>
)

object DeviceChecker {
    fun run(context: Context): DeviceCheck {
        val profile = DeviceProfiles.resolve(context)
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        var backCount = 0
        var levelName = "?"
        var levelOk = false
        try {
            val plan = MultiCameraHelper.analyze(context)
            val mainId = plan.logicalId ?: manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            backCount = manager.cameraIdList.count {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (mainId != null) {
                val level = manager.getCameraCharacteristics(mainId).get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                levelName = when (level) {
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL 3"
                    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                    else -> "?"
                }
                levelOk = level != null && level != CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY
            }
            val lenses = plan.lensIds.keys.sortedBy { it.zoomFactor }.joinToString(" · ") { it.label }
                .ifBlank { "1x" }
            val compat = when {
                !profile.isFallback && levelOk -> Compatibility.SUPPORTED
                levelOk -> Compatibility.COMPATIBLE
                else -> Compatibility.LIMITED
            }
            val camGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val micGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            return DeviceCheck(
                device = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
                androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                profileName = profile.name,
                compatibility = compat,
                lines = listOf(
                    CheckLine(
                        if (profile.isFallback) null else true,
                        tr("Device profile"),
                        if (profile.isFallback) tr("No dedicated profile: using the generic profile") else profile.name
                    ),
                    CheckLine(levelOk, tr("Camera2 hardware level"), levelName),
                    CheckLine(backCount > 0, tr("Rear cameras"), backCount.toString()),
                    CheckLine(
                        if (plan.lensIds.size >= 2) true else null,
                        tr("Detected lenses"), lenses
                    ),
                    CheckLine(
                        if (camGranted) true else null,
                        tr("Camera permission"), if (camGranted) tr("Granted") else tr("Will be requested next")
                    ),
                    CheckLine(
                        if (micGranted) true else null,
                        tr("Microphone permission"), if (micGranted) tr("Granted") else tr("Will be requested next")
                    )
                )
            )
        } catch (e: Exception) {
            return DeviceCheck(
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                androidVersion = "Android ${Build.VERSION.RELEASE}",
                profileName = profile.name,
                compatibility = Compatibility.LIMITED,
                lines = listOf(CheckLine(false, tr("Camera scan failed"), e.message ?: ""))
            )
        }
    }
}

/** First-run screen: device compatibility check + language selection. */
@Composable
fun SetupScreen(onFinished: () -> Unit) {
    val context = LocalContext.current
    val check = remember { DeviceChecker.run(context) }
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Appear(0, Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraLarge) {
                        Icon(
                            Icons.Rounded.CameraAlt, null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(20.dp).size(40.dp)
                        )
                    }
                    Text(tr("Welcome to Camera"), style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                    Text(
                        tr("Let's check your phone and pick a language. This only takes a moment."),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
                }
                Appear(1, Modifier.fillMaxWidth()) { DeviceCheckCard(check) }
                Appear(2, Modifier.fillMaxWidth()) { LanguageCard() }
            }
            Appear(3, Modifier.fillMaxWidth()) {
                Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                    Button(
                        onClick = onFinished,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp).height(52.dp)
                    ) { Text(tr("Get started"), style = MaterialTheme.typography.labelLarge) }
                }
            }
        }
    }
}

@Composable
fun DeviceCheckCard(check: DeviceCheck) {
    val (icon, tint, title, text) = when (check.compatibility) {
        Compatibility.SUPPORTED -> Quad(Icons.Rounded.CheckCircle, MaterialTheme.colorScheme.primary,
            tr("Your device is supported"), tr("This phone has a dedicated profile with all lenses and tuning."))
        Compatibility.COMPATIBLE -> Quad(Icons.Rounded.CheckCircle, MaterialTheme.colorScheme.tertiary,
            tr("Your device is compatible"), tr("No dedicated profile yet: the app uses what Camera2 and CameraX expose."))
        Compatibility.LIMITED -> Quad(Icons.Rounded.Warning, MaterialTheme.colorScheme.error,
            tr("Limited compatibility"), tr("This phone has a limited camera API. Some features may be unavailable."))
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Rounded.PhoneAndroid, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Column {
                    Text(check.device, style = MaterialTheme.typography.titleMedium)
                    Text(check.androidVersion, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(icon, null, tint = tint, modifier = Modifier.size(28.dp))
                    Column {
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            check.lines.forEach { line ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val (ic, col) = when (line.ok) {
                        true -> Icons.Rounded.CheckCircle to MaterialTheme.colorScheme.primary
                        false -> Icons.Rounded.Error to MaterialTheme.colorScheme.error
                        null -> Icons.Rounded.Warning to MaterialTheme.colorScheme.outline
                    }
                    Icon(ic, null, tint = col, modifier = Modifier.size(20.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(line.title, style = MaterialTheme.typography.bodyMedium)
                        Text(line.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private data class Quad(val a: ImageVector, val b: Color, val c: String, val d: String)

/** Language picker. Bundled/downloaded languages switch instantly; the others are downloaded (machine translated). */
@Composable
fun LanguageCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var downloading by remember { mutableStateOf<AppLanguage?>(null) }
    var progress by remember { mutableFloatStateOf(0f) }
    var failed by remember { mutableStateOf<AppLanguage?>(null) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        shape = MaterialTheme.shapes.large
    ) {
        Column(modifier = Modifier.padding(vertical = 12.dp)) {
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Rounded.Language, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Column {
                    Text(tr("Language"), style = MaterialTheme.typography.titleMedium)
                    Text(
                        tr("Languages that are not installed are downloaded and translated automatically."),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            I18n.LANGUAGES.forEach { lang ->
                val selected = I18n.current == lang.code
                val offline = I18n.isAvailableOffline(context, lang.code)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = downloading == null) {
                            if (selected) return@clickable
                            if (!I18n.select(context, lang.code)) {
                                downloading = lang
                                progress = 0f
                                scope.launch {
                                    val ok = try {
                                        I18n.downloadAndSelect(context.applicationContext, lang.code) { progress = it }
                                    } catch (e: Throwable) { false }
                                    downloading = null
                                    if (!ok) failed = lang
                                }
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RadioButton(selected = selected, onClick = null, modifier = Modifier.padding(12.dp))
                    Text(lang.nativeName, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    if (!offline) {
                        Icon(
                            Icons.Rounded.CloudDownload, contentDescription = tr("Download"),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 12.dp)
                        )
                    }
                }
            }
        }
    }

    downloading?.let { lang ->
        AlertDialog(
            onDismissRequest = {},
            confirmButton = {},
            title = { Text(tr("Downloading {0}", lang.nativeName)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(tr("Translating the app. This is done only once and the language is then saved on your phone."))
                    LinearProgressIndicator(progress = progress, modifier = Modifier.fillMaxWidth())
                }
            }
        )
    }
    failed?.let { lang ->
        AlertDialog(
            onDismissRequest = { failed = null },
            confirmButton = { TextButton(onClick = { failed = null }) { Text(tr("OK")) } },
            title = { Text(tr("Download failed")) },
            text = { Text(tr("Could not download {0}. Check your internet connection and try again.", lang.nativeName)) }
        )
    }
}

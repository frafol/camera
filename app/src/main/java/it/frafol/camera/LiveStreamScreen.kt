package it.frafol.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Nfc
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.util.Locale

@Composable
fun LiveStreamScreen(
    status: LiveStreamStatus,
    settings: LiveStreamSettings,
    supportedResolutions: List<LiveStreamResolution>,
    supportedFps: List<Int>,
    onSettingsChanged: (LiveStreamSettings) -> Unit,
    cameraControls: @Composable () -> Unit,
    highSpeedCameraSession: Boolean = false,
    onStart: (Boolean) -> Unit,
    onStop: () -> Unit,
    onCreateShareLink: () -> LiveShareLink? = { null },
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlass.current
    var showQr by remember { mutableStateOf(false) }
    var qrUrl by remember { mutableStateOf<String?>(null) }
    var showNfcShare by remember { mutableStateOf(false) }
    var nfcShareLink by remember { mutableStateOf<LiveShareLink?>(null) }
    val hasAudioPermission = ContextCompat.checkSelfPermission(
        context, Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED
    val audioPermissionRequest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        // Denied microphone permission must not block the video: start anyway
        // (USB audio then simply stays off when the desktop asks for it).
        onStart(granted)
    }
    // Turning the microphone on while already streaming: ask for the
    // permission first and only apply the switch when granted, so the
    // controller can create/enable the audio track live.
    val lateAudioPermissionRequest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) onSettingsChanged(settings.copy(audioEnabled = true))
    }
    val shape = RoundedCornerShape(28.dp)

    Box(modifier.fillMaxSize().background(Color(0xFF08090C)), contentAlignment = Alignment.Center) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 90.dp)
                .then(if (glass) Modifier.liquidGlass(shape, 1.25f) else Modifier),
            shape = shape,
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = if (glass) Color.Transparent else Color(0xE51A1C22)
            )
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(Icons.Rounded.RadioButtonChecked, null, tint = Color(0xFFFF4E56), modifier = Modifier.size(36.dp))
                Text(tr("LIVE STREAM"), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 23.sp)
                Text(
                    text = when {
                        status.isStarting -> tr("Starting local WebRTC server…")
                        status.isRunning -> tr("TRANSMISSION ACTIVE")
                        status.error != null -> tr("TRANSMISSION ERROR")
                        else -> tr("TRANSMISSION STOPPED")
                    },
                    color = when {
                        status.error != null -> Color(0xFFFF8A80)
                        status.isRunning -> Color(0xFF80E6A2)
                        else -> Color.White.copy(alpha = 0.65f)
                    },
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
                status.error?.let {
                    Text(tr(it), color = Color(0xFFFF8A80), fontSize = 12.sp, textAlign = TextAlign.Center)
                }
                if (highSpeedCameraSession) {
                    Text(
                        tr("This camera uses constrained high-speed mode; some manual controls may be unavailable."),
                        color = Color(0xFFFFD180),
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
                if (status.isRunning) {
                    Text(
                        status.address ?: tr("No local network address"),
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    status.url?.let { url ->
                        Text(
                            url,
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(tr("Port {0}", status.port ?: settings.port), color = Color.White.copy(alpha = 0.62f), fontSize = 11.sp)
                    if (status.pairingCode != null) {
                        Text(
                            tr("Camera Link pairing code"),
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            status.pairingCode,
                            color = Color(0xFF80E6A2),
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            tr(
                                if (settings.connectionMode == LiveConnectionMode.WIFI) {
                                    "In Camera Link on the computer press Connect via Wi-Fi and enter this IP, port and code. No ADB pairing needed."
                                } else {
                                    "In Camera Link on the computer press Connect and enter this code the first time; later connections from the same computer are trusted automatically. Update Camera Link if it does not ask for a code."
                                }
                            ),
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    if (settings.connectionMode == LiveConnectionMode.USB_ADB) {
                        Text(
                            tr("Open Camera Link on the computer and press Connect. Microphone audio is switched on from Camera Link. Or run this once and open the URL above in Chrome or Edge:"),
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            "adb forward tcp:${status.port ?: settings.port} tcp:${status.port ?: settings.port}",
                            color = Color(0xFF80E6A2),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            tr("No USB tethering is used, so the computer keeps its own internet connection."),
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    // Copy/QR share one row with equal weights; NFC gets its
                    // own full-width row below. Three intrinsic-width
                    // buttons in one row squeezed NFC into a vertical
                    // sliver on the Edge (longest translations are worse).
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            enabled = status.url != null,
                            onClick = {
                                val clipboard = context.getSystemService(ClipboardManager::class.java)
                                status.url?.let { clipboard?.setPrimaryClip(ClipData.newPlainText("Live stream URL", it)) }
                            }
                        ) {
                            Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(16.dp))
                            Text(
                                tr("Copy URL"),
                                modifier = Modifier.padding(start = 6.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (settings.connectionMode == LiveConnectionMode.WIFI) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    qrUrl = onCreateShareLink()?.url ?: status.url
                                    showQr = true
                                },
                                enabled = status.url != null
                            ) {
                                Icon(Icons.Rounded.QrCode2, null, modifier = Modifier.size(17.dp))
                                Text(
                                    tr("QR code"),
                                    modifier = Modifier.padding(start = 6.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    if (settings.connectionMode == LiveConnectionMode.WIFI) {
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                nfcShareLink = onCreateShareLink()
                                showNfcShare = true
                            },
                            enabled = status.url != null
                        ) {
                            Icon(Icons.Rounded.Nfc, null, modifier = Modifier.size(17.dp))
                            Text(
                                tr("Share via NFC"),
                                modifier = Modifier.padding(start = 6.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    if (status.microphoneActive) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Rounded.RadioButtonChecked, null,
                                tint = Color(0xFFFF4E56), modifier = Modifier.size(14.dp)
                            )
                            Text(
                                tr("Microphone active"),
                                color = Color(0xFFFF8A80),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Text(
                        tr("Connected viewers: {0}", status.connectedViewers),
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        "${status.resolution.label} · ${status.fps} FPS · H.264 · " +
                            tr("Target bitrate: {0} Mbps", String.format(Locale.US, "%.1f", status.bitrateBps / 1_000_000f)),
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 12.sp
                    )
                    LiveStreamSettingsControls(
                        settings = settings,
                        supportedResolutions = supportedResolutions,
                        supportedFps = supportedFps,
                        audioControlsEnabled = true,
                        onSettingsChanged = onSettingsChanged,
                        onAudioEnabledChange = { enabled ->
                            if (enabled && !hasAudioPermission) {
                                lateAudioPermissionRequest.launch(
                                    Manifest.permission.RECORD_AUDIO
                                )
                            } else {
                                onSettingsChanged(
                                    settings.copy(audioEnabled = enabled)
                                )
                            }
                        }
                    )
                    if (settings.connectionMode == LiveConnectionMode.WIFI) {
                        OutlinedButton(
                            enabled = status.url != null,
                            onClick = {
                                status.url?.let { url ->
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                    context.startActivity(intent)
                                }
                            }
                        ) {
                            Icon(Icons.Rounded.OpenInBrowser, null, modifier = Modifier.size(17.dp))
                            Text(tr("Open viewer"), modifier = Modifier.padding(start = 6.dp))
                        }
                    }
                    Button(onClick = onStop, enabled = !status.isStarting, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Rounded.Stop, null, modifier = Modifier.size(18.dp))
                        Text(tr("Stop transmission"), modifier = Modifier.padding(start = 8.dp))
                    }
                } else {
                    Text(
                        tr(
                            if (settings.connectionMode == LiveConnectionMode.USB_ADB) {
                                "Stream camera video and microphone audio to Camera Link or OBS on the computer through the USB cable."
                            } else {
                                "Stream camera video to a browser or OBS on your local network."
                            }
                        ),
                        color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp, textAlign = TextAlign.Center
                    )
                    if (settings.connectionMode == LiveConnectionMode.USB_ADB) {
                        Text(
                            tr("Enable USB debugging, connect the cable, start the transmission here, then press Connect in Camera Link on the computer. No USB tethering is used."),
                            color = Color.White.copy(alpha = 0.62f),
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                    LiveStreamSettingsControls(
                        settings = settings,
                        supportedResolutions = supportedResolutions,
                        supportedFps = supportedFps,
                        audioControlsEnabled = true,
                        onSettingsChanged = onSettingsChanged
                    )
                    Button(
                        onClick = {
                            if (!hasAudioPermission && settings.audioEnabled) {
                                audioPermissionRequest.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                onStart(hasAudioPermission)
                            }
                        },
                        enabled = !status.isStarting,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.RadioButtonChecked, null, modifier = Modifier.size(18.dp))
                        Text(tr("Start transmission"), modifier = Modifier.padding(start = 8.dp))
                    }
                    Text(
                        tr(
                            if (settings.connectionMode != LiveConnectionMode.WIFI) {
                                "The video travels only through the USB cable. No cloud, relay or tethering is used."
                            } else {
                                "The video is sent directly over the local network. No cloud or relay is used."
                            }
                        ),
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center
                    )
                }
                cameraControls()
            }
        }
    }

    if (showQr) {
        val bitmap = remember(qrUrl) { qrUrl?.let(::createStreamQr) }
        AlertDialog(
            onDismissRequest = { showQr = false },
            title = { Text(tr("Open stream on another device")) },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    bitmap?.let { Image(it.asImageBitmap(), contentDescription = tr("Live stream QR code"), modifier = Modifier.size(220.dp)) }
                    Spacer(Modifier.height(8.dp))
                    Text(qrUrl.orEmpty(), fontSize = 11.sp, textAlign = TextAlign.Center)
                }
            },
            confirmButton = { TextButton(onClick = { showQr = false }) { Text(tr("Close")) } }
        )
    }
    if (showNfcShare) {
        NfcLiveShareDialog(
            link = nfcShareLink,
            onRenew = { nfcShareLink = onCreateShareLink() },
            onShowQr = { url ->
                qrUrl = url
                showNfcShare = false
                showQr = true
            },
            onDismiss = { showNfcShare = false }
        )
    }
}

@Composable
private fun NfcLiveShareDialog(
    link: LiveShareLink?,
    onRenew: () -> Unit,
    onShowQr: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val readEvents by NfcLiveShare.readEvents.collectAsState()
    val initialReadEvents = remember(link?.url) { readEvents }
    var nowMs by remember(link?.url) { mutableStateOf(SystemClock.elapsedRealtime()) }
    var availability by remember(link?.url) {
        mutableStateOf(NfcLiveShare.availability(context))
    }
    val expired = link == null || nowMs >= link.expiresAtElapsedMs
    val sent = readEvents > initialReadEvents

    LaunchedEffect(link?.url) {
        while (true) {
            nowMs = SystemClock.elapsedRealtime()
            availability = NfcLiveShare.availability(context)
            kotlinx.coroutines.delay(500L)
        }
    }

    DisposableEffect(link?.url, availability, expired) {
        val shouldArm = link != null &&
            availability == NfcLiveShareAvailability.SUPPORTED &&
            !expired
        if (shouldArm) {
            NfcLiveShare.arm(link.url, link.expiresAtElapsedMs)
            activity?.let { NfcLiveShare.setPreferredService(it, true) }
        } else {
            NfcLiveShare.disarm()
            activity?.let { NfcLiveShare.setPreferredService(it, false) }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    NfcLiveShare.disarm()
                    activity?.let { NfcLiveShare.setPreferredService(it, false) }
                }
                Lifecycle.Event.ON_RESUME -> {
                    availability = NfcLiveShare.availability(context)
                    if (link != null &&
                        availability == NfcLiveShareAvailability.SUPPORTED &&
                        SystemClock.elapsedRealtime() < link.expiresAtElapsedMs
                    ) {
                        NfcLiveShare.arm(link.url, link.expiresAtElapsedMs)
                        activity?.let { NfcLiveShare.setPreferredService(it, true) }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            NfcLiveShare.disarm()
            activity?.let { NfcLiveShare.setPreferredService(it, false) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Share via NFC")) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    Icons.Rounded.Nfc,
                    null,
                    modifier = Modifier.size(42.dp),
                    tint = if (sent) Color(0xFF80E6A2) else MaterialTheme.colorScheme.primary
                )
                Text(
                    when {
                        sent -> tr(
                            "Link sent via NFC. The other phone should open the live stream."
                        )
                        expired -> tr(
                            "This NFC link has expired. Create a new link to try again."
                        )
                        availability == NfcLiveShareAvailability.DISABLED -> tr(
                            "NFC is turned off. Turn it on, or use the QR code or copy the link."
                        )
                        availability == NfcLiveShareAvailability.UNSUPPORTED -> tr(
                            "NFC tag emulation is not available on this phone. Use the QR code or copy the link."
                        )
                        else -> tr(
                            "Tap the other phone against this phone to open the live stream. No app is needed on the other phone."
                        )
                    },
                    textAlign = TextAlign.Center
                )
                if (!expired && link != null && !sent) {
                    val remainingSeconds =
                        ((link.expiresAtElapsedMs - nowMs + 999L) / 1_000L).coerceAtLeast(0L)
                    Text(
                        tr(
                            "Link expires in {0}",
                            SlowMotionLiveNotificationPolicy.formatRemaining(
                                remainingSeconds * 1_000L
                            )
                        ),
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.65f)
                    )
                    Text(tr("Waiting for the other phone…"), fontSize = 12.sp)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = link != null && !expired,
                        onClick = { link?.let { onShowQr(it.url) } }
                    ) {
                        Icon(Icons.Rounded.QrCode2, null, modifier = Modifier.size(16.dp))
                        Text(tr("QR code"), modifier = Modifier.padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = link != null && !expired,
                        onClick = {
                            val clipboard =
                                context.getSystemService(ClipboardManager::class.java)
                            link?.let {
                                clipboard?.setPrimaryClip(
                                    ClipData.newPlainText("Live stream URL", it.url)
                                )
                            }
                        }
                    ) {
                        Icon(Icons.Rounded.ContentCopy, null, modifier = Modifier.size(16.dp))
                        Text(tr("Copy URL"), modifier = Modifier.padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (availability == NfcLiveShareAvailability.DISABLED) {
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            try {
                                context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                            } catch (_: Exception) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_WIRELESS_SETTINGS)
                                    )
                                } catch (_: Exception) {
                                }
                            }
                        }
                    ) {
                        Text(tr("Open NFC settings"))
                    }
                }
                if (expired) {
                    Button(onClick = onRenew, modifier = Modifier.fillMaxWidth()) {
                        Text(tr("New link"))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(tr("Close")) }
        }
    )
}

@Composable
private fun LiveStreamSettingsControls(
    settings: LiveStreamSettings,
    supportedResolutions: List<LiveStreamResolution>,
    supportedFps: List<Int>,
    audioControlsEnabled: Boolean,
    onSettingsChanged: (LiveStreamSettings) -> Unit,
    onAudioEnabledChange: ((Boolean) -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(tr("Resolution"), color = Color.White, fontSize = 12.sp)
        supportedResolutions.forEach { resolution ->
            FilterChip(
                selected = settings.resolution == resolution,
                onClick = {
                    onSettingsChanged(
                        settings.copy(
                            resolution = resolution,
                            bitrateBps = recommendedBitrateBps(resolution, settings.fps)
                        )
                    )
                },
                label = { Text(resolution.label) },
                leadingIcon = if (settings.resolution == resolution) {
                    { Icon(Icons.Rounded.Check, null, modifier = Modifier.size(15.dp)) }
                } else null
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(tr("Frame rate"), color = Color.White, fontSize = 12.sp)
        supportedFps.forEach { fps ->
            FilterChip(
                selected = settings.fps == fps,
                onClick = {
                    onSettingsChanged(
                        settings.copy(
                            fps = fps,
                            bitrateBps = recommendedBitrateBps(settings.resolution, fps)
                        )
                    )
                },
                label = { Text("$fps FPS") }
            )
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(tr("Bitrate"), color = Color.White, fontSize = 12.sp)
        bitrateOptionsBps(settings.resolution, settings.fps).forEach { bitrate ->
            FilterChip(
                selected = settings.bitrateBps == bitrate,
                onClick = { onSettingsChanged(settings.copy(bitrateBps = bitrate)) },
                label = { Text("${bitrate / 1_000_000} Mbps") }
            )
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            checked = settings.lowLatency,
            onCheckedChange = { onSettingsChanged(settings.copy(lowLatency = it)) }
        )
        Text(tr("Low-latency profile"), color = Color.White, fontSize = 12.sp)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(
            // The in-app switch gates companion audio on both transports:
            // Camera Link can only switch the mic on while this is on.
            checked = settings.audioEnabled,
            enabled = audioControlsEnabled,
            onCheckedChange = { enabled ->
                if (onAudioEnabledChange != null) onAudioEnabledChange(enabled)
                else onSettingsChanged(settings.copy(audioEnabled = enabled))
            }
        )
        Text(
            tr("Microphone audio"),
            color = Color.White, fontSize = 12.sp
        )
    }
}

private fun createStreamQr(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(
        text,
        BarcodeFormat.QR_CODE,
        360,
        360,
        mapOf(EncodeHintType.MARGIN to 1)
    )
    return Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888).apply {
        for (x in 0 until matrix.width) {
            for (y in 0 until matrix.height) {
                setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
            }
        }
    }
}

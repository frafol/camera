package it.frafol.camera

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.roundToInt

/** Button shown over the QR code found in the preview. [previewAspect] = portrait width/height of the preview box. */
@Composable
fun QrDetectionLayer(hit: QrScanner.Hit?, visible: Boolean, previewAspect: Float, onClick: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val boxW = if (maxWidth / maxHeight > previewAspect) maxHeight * previewAspect else maxWidth
        val boxH = if (maxWidth / maxHeight > previewAspect) maxHeight else maxWidth / previewAspect
        val density = LocalDensity.current
        val fx = hit?.cx ?: 0.5f
        val fy = hit?.cy ?: 0.5f
        val cxPx = with(density) { ((maxWidth - boxW) / 2 + boxW * fx).toPx() }
        val cyPx = with(density) { ((maxHeight - boxH) / 2 + boxH * fy).toPx() }
        val glass = LocalLiquidGlass.current
        Box(
            Modifier.fillMaxSize().layout { measurable, constraints ->
                val p = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    val margin = 12.dp.roundToPx()
                    val x = (cxPx - p.width / 2f).roundToInt().coerceIn(margin, max(margin, constraints.maxWidth - p.width - margin))
                    val y = (cyPx - p.height / 2f).roundToInt().coerceIn(margin, max(margin, constraints.maxHeight - p.height - margin))
                    p.place(x, y)
                }
            }
        ) {
            AnimatedVisibility(
                visible = visible && hit != null,
                enter = fadeIn() + scaleIn(spring(dampingRatio = 0.45f, stiffness = 400f), initialScale = 0.6f),
                exit = fadeOut() + scaleOut(targetScale = 0.8f)
            ) {
                val shape = RoundedCornerShape(50)
                val content = if (glass) Color.White else MaterialTheme.colorScheme.onPrimaryContainer
                Row(
                    modifier = (if (glass) Modifier.liquidGlass(shape, 1.8f)
                    else Modifier.clip(shape).background(MaterialTheme.colorScheme.primaryContainer))
                        .clickable(onClick = onClick)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
                    Text(
                        text = hit?.let { QrScanner.label(it.text) } ?: "",
                        color = content,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 200.dp)
                    )
                    Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = content, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/** What to do with the code: open it (links and similar), copy it or share it. Nothing happens without a tap. */
@Composable
fun QrActionsDialog(text: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uri = remember(text) { QrScanner.toOpenableUri(text) }
    val isWeb = remember(text) { QrScanner.isWebLink(text) }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.QrCodeScanner, contentDescription = null) },
        title = { Text(tr("QR code found")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(text, maxLines = 6, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.size(2.dp))
                if (uri != null) {
                    Button(
                        onClick = {
                            openQrUri(context, uri)
                            onDismiss()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(8.dp))
                        Text(if (isWeb) tr("Open in browser") else tr("Open"))
                    }
                }
                OutlinedButton(
                    onClick = {
                        copyQr(context, text)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(tr("Copy"))
                }
                OutlinedButton(
                    onClick = {
                        shareQr(context, text)
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(tr("Share"))
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Close")) } }
    )
}

private fun openQrUri(context: Context, uri: android.net.Uri) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, tr("No app can open this"), Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        Toast.makeText(context, tr("No app can open this"), Toast.LENGTH_SHORT).show()
    }
}

private fun copyQr(context: Context, text: String) {
    try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("QR", text))
        Toast.makeText(context, tr("Copied"), Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {}
}

private fun shareQr(context: Context, text: String) {
    try {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}
}

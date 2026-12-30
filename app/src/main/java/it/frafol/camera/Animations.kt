package it.frafol.camera

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext

/**
 * A photo or video that has just been saved. [id] changes on every capture so
 * the card re-animates; [savedAtMs] lets a MediaStore refresh tell a genuinely
 * newer gallery item from the one already shown in the dock.
 */
data class CapturedMedia(
    val uri: Uri?,
    val isVideo: Boolean,
    val label: String,
    val id: Long = System.nanoTime(),
    val savedAtMs: Long = System.currentTimeMillis()
)

/**
 * Completion bus for work that finishes in a background service (Cinematic
 * render, slow-motion interpolation). Only published, finished media is ever
 * emitted here: pending/processing outputs stay out of the gallery dock.
 * If the Activity is gone when a job finishes, the startup/resume MediaStore
 * refresh finds the same item instead.
 */
object LatestMediaBus {
    private val _completed = MutableSharedFlow<CapturedMedia>(extraBufferCapacity = 16)
    val completed = _completed.asSharedFlow()

    fun publish(media: CapturedMedia) {
        if (media.uri != null) _completed.tryEmit(media)
    }
}

/**
 * Quick black "shutter blink" over the viewfinder. [tick] must change on every capture
 * (the animation starts at the moment of the shot, not when the file is saved).
 */
@Composable
fun ShutterBlink(tick: Int, modifier: Modifier = Modifier) {
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(tick) {
        if (tick > 0) {
            alpha.snapTo(0.92f)
            alpha.animateTo(0f, tween(durationMillis = 280, easing = FastOutSlowInEasing))
        }
    }
    if (alpha.value > 0.001f) {
        Box(modifier.fillMaxSize().graphicsLayer { this.alpha = alpha.value }.background(Color.Black))
    }
}

/** Expanding ring that radiates from the shutter button on every capture / record start / stop. */
@Composable
fun ShutterRipple(tick: Int, color: Color, modifier: Modifier = Modifier) {
    val progress = remember { Animatable(1f) }
    LaunchedEffect(tick) {
        if (tick > 0) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(durationMillis = 520, easing = LinearOutSlowInEasing))
        }
    }
    if (progress.value < 1f) {
        Box(
            modifier
                .graphicsLayer {
                    val s = 1f + 0.55f * progress.value
                    scaleX = s; scaleY = s
                    alpha = 0.75f * (1f - progress.value)
                }
                .border(3.dp, color, CircleShape)
        )
    }
}

/**
 * "Saved" card: the thumbnail of the picture / video that was just taken pops in near the top-left,
 * stays for a moment and fades away. Tap it to open the file in the Gallery.
 */
@Composable
fun CapturedMediaCard(media: CapturedMedia?, onExpired: (Long) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var shown by remember { mutableStateOf<CapturedMedia?>(null) }
    var visible by remember { mutableStateOf(false) }
    var thumbnail by remember { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(media?.id) {
        if (media == null) { visible = false; return@LaunchedEffect }
        shown = media
        thumbnail = null
        visible = true
        thumbnail = withContext(Dispatchers.IO) { loadThumbnail(context, media.uri, media.isVideo) }
        delay(3200)
        visible = false
        delay(450)
        onExpired(media.id)
    }

    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = scaleIn(
            initialScale = 0.35f,
            transformOrigin = TransformOrigin(0.5f, 0.2f),
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow)
        ) + fadeIn(tween(160)) + slideInVertically(tween(380, easing = FastOutSlowInEasing)) { it / 3 },
        exit = scaleOut(targetScale = 0.85f, animationSpec = tween(260)) + fadeOut(tween(260)) +
            slideOutVertically(tween(260)) { -it / 4 }
    ) {
        val current = shown ?: return@AnimatedVisibility
        Surface(
            color = Color(0xE61B1B22),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
            modifier = Modifier.clip(RoundedCornerShape(20.dp)).clickable { openInGallery(context, current) }
        ) {
            Row(
                modifier = Modifier.padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF2A2C34)),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = thumbnail
                    if (bmp != null) {
                        Image(bmp.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    } else {
                        Icon(
                            if (current.isVideo) Icons.Rounded.PlayCircle else Icons.Rounded.CheckCircle,
                            null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp)
                        )
                    }
                    if (current.isVideo && bmp != null) {
                        Icon(Icons.Rounded.PlayCircle, null, tint = Color.White, modifier = Modifier.size(26.dp))
                    }
                }
                Column(modifier = Modifier.padding(end = 10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                        Text(current.label, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Text(tr("Tap to open"), color = Color.White.copy(alpha = 0.65f), fontSize = 11.sp)
                }
            }
        }
    }
}

/**
 * Thumbnail decode always runs on the caller's IO dispatcher: a video frame
 * extraction must never block the main thread / preview.
 */
internal fun loadThumbnail(context: Context, uri: Uri?, isVideo: Boolean = false): Bitmap? {
    if (uri == null) return null
    return try {
        val resolver: ContentResolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.loadThumbnail(uri, Size(256, 256), null)
        } else if (isVideo) {
            @Suppress("DEPRECATION")
            MediaStore.Video.Thumbnails.getThumbnail(
                resolver,
                ContentUris.parseId(uri),
                MediaStore.Video.Thumbnails.MINI_KIND,
                null
            )
        } else {
            @Suppress("DEPRECATION")
            MediaStore.Images.Thumbnails.getThumbnail(
                resolver,
                ContentUris.parseId(uri),
                MediaStore.Images.Thumbnails.MINI_KIND,
                null
            )
        }
    } catch (_: Exception) { null }
}

/**
 * Persistent gallery shortcut: the latest published photo OR video, with its
 * thumbnail (play badge for video), tap to open and a share button that is
 * always available for that item, including the one found at startup.
 */
@Composable
fun LatestMediaDockButton(
    media: CapturedMedia?,
    description: String,
    rotationDeg: Float = 0f,
    onOpen: () -> Unit,
    onShare: () -> Unit
) {
    val context = LocalContext.current
    var thumbnail by remember(media?.uri, media?.isVideo) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(media?.uri, media?.isVideo) {
        thumbnail = null
        thumbnail = withContext(Dispatchers.IO) {
            loadThumbnail(context, media?.uri, media?.isVideo == true)
        }
    }
    Box(modifier = Modifier.size(width = 78.dp, height = 56.dp)) {
        Surface(
            color = Color(0xFF3A4A5E),
            shape = CircleShape,
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
            modifier = Modifier.align(Alignment.CenterStart)
                .size(56.dp).clip(CircleShape).clickable(onClick = onOpen)
        ) {
            Box(contentAlignment = Alignment.Center) {
                val bmp = thumbnail
                if (bmp != null) {
                    Image(
                        bmp.asImageBitmap(),
                        null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().graphicsLayer { rotationZ = rotationDeg }
                    )
                } else {
                    Icon(
                        if (media?.isVideo == true) Icons.Rounded.PlayCircle else Icons.Rounded.PhotoLibrary,
                        description,
                        tint = Color(0xFFDCE6F5),
                        modifier = Modifier.size(26.dp).graphicsLayer { rotationZ = rotationDeg }
                    )
                }
                if (media?.isVideo == true && bmp != null) {
                    Icon(
                        Icons.Rounded.PlayCircle,
                        null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp).graphicsLayer { rotationZ = rotationDeg }
                    )
                }
            }
        }
        if (media?.uri != null) {
            Surface(
                color = MaterialTheme.colorScheme.primary,
                shape = CircleShape,
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.85f)),
                modifier = Modifier.align(Alignment.CenterEnd)
                    .size(30.dp).clip(CircleShape).clickable(onClick = onShare)
            ) {
                Icon(
                    Icons.Rounded.Share,
                    tr("Share"),
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.padding(6.dp).graphicsLayer { rotationZ = rotationDeg }
                )
            }
        }
    }
}

fun shareMedia(context: Context, media: CapturedMedia?) {
    val uri = media?.uri ?: return
    try {
        val mimeType = context.contentResolver.getType(uri) ?: if (media.isVideo) "video/mp4" else "image/jpeg"
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, media.label, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, tr("Share")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {}
}

private fun openInGallery(context: Context, media: CapturedMedia) {
    val uri = media.uri ?: return
    try {
        // The resolver's concrete MIME type lets Android use the user's saved default app
        // for JPEG/MP4 instead of resolving a broad image/* or video/* intent each time.
        val mimeType = context.contentResolver.getType(uri)
            ?: if (media.isVideo) "video/mp4" else "image/jpeg"
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {}
}

/**
 * Opens the gallery: the last item captured in this session if known (direct viewer),
 * otherwise the device's gallery app, otherwise any image viewer.
 */
fun openGallery(context: Context, last: CapturedMedia?) {
    if (last?.uri != null) {
        try {
            openInGallery(context, last)
            return
        } catch (_: Exception) {}
    }
    try {
        val galleryIntent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_GALLERY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(galleryIntent)
        return
    } catch (_: Exception) {}
    try {
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {}
}

/** Fades and slides its content in after [index] * 90 ms: used for the staggered entrance of the Setup screen. */
@Composable
fun Appear(index: Int, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(index * 90L)
        visible = true
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = fadeIn(tween(420)) + slideInVertically(tween(520, easing = FastOutSlowInEasing)) { it / 6 } +
            scaleIn(initialScale = 0.96f, animationSpec = tween(520, easing = FastOutSlowInEasing))
    ) { content() }
}

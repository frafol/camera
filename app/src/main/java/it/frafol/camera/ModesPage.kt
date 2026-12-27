package it.frafol.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class ModeGroup(val title: String, val modes: List<CaptureMode>)

/** One-line explanation shown on each card. All keys go through tr() so they can be translated. */
private fun CaptureMode.blurb(): String = when (this) {
    CaptureMode.PHOTO -> tr("Everyday photos with the lens you choose")
    CaptureMode.PORTRAIT -> tr("Neural bokeh with adjustable aperture and lighting")
    CaptureMode.PRO -> tr("Manual ISO, shutter and focus, look editor, histogram and zebra")
    CaptureMode.NIGHT -> tr("Low light with the phone's night pipeline or multi-frame stacking")
    CaptureMode.MACRO -> tr("Close-ups with manual focus and focus peaking")
    CaptureMode.VIDEO -> tr("4K / 60 FPS video with seamless lens switching")
    CaptureMode.HORIZON_LOCK -> tr("Video with the horizon kept level while you move")
    CaptureMode.DUAL_RECORDING -> tr("Front and rear cameras together, picture-in-picture")
    CaptureMode.LIVE -> tr("Stream the camera to a local network with WebRTC")
    CaptureMode.SQUARE -> tr("1:1 photos, cropped from the full-resolution frame")
    CaptureMode.HDR -> tr("Three exposures fused for shadows and highlights")
    CaptureMode.BURST -> tr("A rapid series of photos with one press")
    CaptureMode.LONG_EXPOSURE -> tr("Silky water and light trails by stacking frames")
    CaptureMode.DOCUMENT -> tr("Flat, clean scans of paper documents")
    CaptureMode.STARS -> tr("Live sky map over the camera: stars, constellations and planets")
    CaptureMode.PHOTOSPHERE -> tr("Guided multi-shot 360 sphere, stitched on the phone")
    CaptureMode.TIMELAPSE -> tr("One frame every few seconds, saved as a 30 fps MP4")
    CaptureMode.SLOW_MOTION -> tr("120/240 fps played back at 30 fps, native or interpolated")
    CaptureMode.CINEMATIC -> tr("1080p30 video with a blurred background, subject kept sharp")
}

private fun groupsFor(modes: List<CaptureMode>): List<ModeGroup> {
    val photo = listOf(CaptureMode.PHOTO, CaptureMode.PORTRAIT, CaptureMode.PRO, CaptureMode.NIGHT, CaptureMode.MACRO)
    val creative = listOf(CaptureMode.HDR, CaptureMode.LONG_EXPOSURE, CaptureMode.BURST, CaptureMode.SQUARE, CaptureMode.DOCUMENT, CaptureMode.STARS, CaptureMode.PHOTOSPHERE)
    val video = listOf(CaptureMode.VIDEO, CaptureMode.HORIZON_LOCK, CaptureMode.DUAL_RECORDING, CaptureMode.TIMELAPSE, CaptureMode.SLOW_MOTION, CaptureMode.CINEMATIC, CaptureMode.LIVE)
    return listOf(
        ModeGroup(tr("Photo"), photo.filter { it in modes }),
        ModeGroup(tr("Creative"), creative.filter { it in modes }),
        ModeGroup(tr("Video"), video.filter { it in modes })
    ).filter { it.modes.isNotEmpty() }
}

/**
 * Page with every capture mode as a card. Scrolls vertically; tapping a card selects the mode and closes the
 * page. Uses the Liquid Glass look when that setting is on.
 */
@Composable
fun ModesPage(
    modes: List<CaptureMode>,
    selected: CaptureMode,
    modifier: Modifier = Modifier,
    onSelect: (CaptureMode) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlass.current
    val groups = remember(modes) { groupsFor(modes) }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xF2101216))
            .clickable(enabled = false) {}
    ) {
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(tr("Modes"), color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text(tr("Choose how you want to shoot"), color = Color.White.copy(alpha = 0.6f), fontSize = 13.sp)
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(44.dp)
                        .then(if (glass) Modifier.liquidGlass(CircleShape, 1.2f) else Modifier.clip(CircleShape).background(Color(0xFF2B2B35)))
                ) {
                    Icon(Icons.Rounded.Close, contentDescription = tr("Close"), tint = Color.White)
                }
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                groups.forEach { group ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            group.title.uppercase(),
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier.padding(top = 10.dp, start = 4.dp)
                        )
                    }
                    items(group.modes, key = { it.name }) { mode ->
                        ModeCard(mode, mode == selected, glass) { onSelect(mode) }
                    }
                }
                item(span = { GridItemSpan(maxLineSpan) }) { Spacer(Modifier.navigationBarsPadding().height(8.dp)) }
            }
        }
    }
}

@Composable
private fun ModeCard(mode: CaptureMode, selected: Boolean, glass: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    val primary = MaterialTheme.colorScheme.primary
    val base = Modifier.fillMaxWidth().aspectRatio(1.05f)
    val styled = if (glass) {
        base.liquidGlass(shape, if (selected) 1.9f else 1f)
            .then(if (selected) Modifier.background(primary.copy(alpha = 0.28f)) else Modifier)
    } else {
        base.clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color(0xFF1E2025))
            .border(1.dp, if (selected) primary.copy(alpha = 0.7f) else Color.White.copy(alpha = 0.08f), shape)
    }
    val fg = if (selected && !glass) MaterialTheme.colorScheme.onPrimaryContainer else Color.White
    Column(
        modifier = styled.clip(shape).clickable(onClick = onClick).padding(16.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Box(
            modifier = Modifier.size(46.dp).clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        listOf(primary.copy(alpha = if (selected) 0.85f else 0.45f), primary.copy(alpha = if (selected) 0.55f else 0.18f))
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(mode.icon(), contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
        Column {
            Text(mode.label, color = fg, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Text(
                mode.blurb(),
                color = fg.copy(alpha = 0.68f),
                fontSize = 11.sp,
                lineHeight = 14.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

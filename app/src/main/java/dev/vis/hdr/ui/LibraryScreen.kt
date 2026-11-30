package dev.vis.hdr.ui

import android.graphics.Bitmap
import android.text.format.DateUtils
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.vis.hdr.data.Library
import dev.vis.hdr.data.LibraryItem
import dev.vis.hdr.ui.components.ShapeBadge
import dev.vis.hdr.ui.components.SubScreen
import dev.vis.hdr.ui.components.segmentedShape
import dev.vis.hdr.ui.theme.HdrGradient

@Composable
fun LibraryScreen(vm: HdrViewModel) {
    val videos by vm.library.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf<LibraryItem?>(null) }
    SubScreen("Library", onBack = null) { m ->
        if (videos.isEmpty()) {
            item {
                Column(m.padding(top = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    ShapeBadge(Icons.Rounded.PhotoLibrary, MaterialShapes.Cookie9Sided, size = 96.dp)
                    Spacer(Modifier.height(16.dp))
                    Text("Nothing here yet", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Videos are saved to Movies/HDRify and photos to Pictures/HDRify. They show up here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        item {
            if (videos.isNotEmpty()) {
                Column(m, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    videos.forEachIndexed { i, v -> VideoRow(v, i, videos.size, onDelete = { confirm = v }) }
                }
            }
        }
    }
    confirm?.let { v ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            icon = { Icon(Icons.Rounded.Delete, null) },
            title = { Text(if (v.isImage) "Delete this photo?" else "Delete this video?") },
            text = { Text("${v.name} will be removed from your phone.") },
            confirmButton = { TextButton(onClick = { vm.delete(v); confirm = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun VideoRow(v: LibraryItem, index: Int, count: Int, onDelete: () -> Unit) {
    val context = LocalContext.current
    var thumb by remember(v.uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(v.uri) { thumb = Library.thumbnail(context, v.uri) }
    Surface(
        onClick = { openMedia(context, v.uri, v.mime) },
        shape = segmentedShape(index, count),
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(112.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp)).background(Color.Black)) {
                thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                Box(
                    Modifier.align(Alignment.BottomStart).padding(6.dp).clip(CircleShape).background(HdrGradient).padding(horizontal = 6.dp, vertical = 1.dp),
                ) { Text(if (v.isImage) "Ultra HDR" else "HDR10+", style = MaterialTheme.typography.labelSmall, color = Color.White) }
                if (!v.isImage) Icon(Icons.Rounded.PlayArrow, null, Modifier.align(Alignment.Center).size(28.dp), tint = Color.White)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(v.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    (if (v.isImage) "" else "${formatDuration(v.durationMs)} · ") + "${formatBytes(v.sizeBytes)} · ${v.width}×${v.height}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    DateUtils.getRelativeTimeSpanString(v.addedSec * 1000).toString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = { shareMedia(context, v.uri, v.mime) }) { Icon(Icons.Rounded.Share, "Share") }
            IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, "Delete") }
        }
    }
}

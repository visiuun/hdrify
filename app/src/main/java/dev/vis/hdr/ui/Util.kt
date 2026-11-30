package dev.vis.hdr.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import java.util.Locale

fun formatDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s >= 3600 -> String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else -> String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }
}

fun formatEta(ms: Long): String {
    val s = ms / 1000
    return when {
        s < 60 -> "${s.coerceAtLeast(1)} s"
        s < 3600 -> "${(s + 30) / 60} min"
        else -> String.format(Locale.US, "%d h %d min", s / 3600, s / 60 % 60)
    }
}

fun formatBytes(b: Long): String = when {
    b < 0 -> "?"
    b < 1024 * 1024 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
    b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
}

fun openUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
        Toast.makeText(context, "No app can open this link", Toast.LENGTH_SHORT).show()
    }
}

/** Opens a result in the gallery / player; HDR shows as HDR there. */
fun openMedia(context: Context, uri: Uri, mime: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (_: Exception) {
        Toast.makeText(context, "No app can open this", Toast.LENGTH_SHORT).show()
    }
}

fun shareMedia(context: Context, uri: Uri, mime: String) {
    val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(i, "Share"))
}

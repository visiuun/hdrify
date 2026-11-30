package dev.vis.hdr.data

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import dev.vis.hdr.video.Converter
import dev.vis.hdr.video.ImageConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LibraryItem(
    val uri: Uri,
    val name: String,
    val isImage: Boolean,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val addedSec: Long,
) {
    val mime: String get() = if (isImage) "image/jpeg" else "video/mp4"
}

/**
 * What this app saved to Movies/HDRify and Pictures/HDRify.
 * Android lets an app see the files it created without any storage permission.
 */
object Library {
    private val videos: Uri get() = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val images: Uri get() = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    suspend fun load(context: Context): List<LibraryItem> = withContext(Dispatchers.IO) {
        val out = ArrayList<LibraryItem>()
        context.contentResolver.query(
            videos,
            arrayOf(
                MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.DATE_ADDED,
            ),
            "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?", arrayOf("${Converter.OUTPUT_DIR}%"), null,
        )?.use { c ->
            while (c.moveToNext()) {
                out += LibraryItem(
                    ContentUris.withAppendedId(videos, c.getLong(0)), c.getString(1).orEmpty(), false,
                    c.getLong(2), c.getLong(3), c.getInt(4), c.getInt(5), c.getLong(6),
                )
            }
        }
        context.contentResolver.query(
            images,
            arrayOf(
                MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.DATE_ADDED,
            ),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("${ImageConverter.OUTPUT_DIR}%"), null,
        )?.use { c ->
            while (c.moveToNext()) {
                out += LibraryItem(
                    ContentUris.withAppendedId(images, c.getLong(0)), c.getString(1).orEmpty(), true,
                    0, c.getLong(2), c.getInt(3), c.getInt(4), c.getLong(5),
                )
            }
        }
        out.sortedByDescending { it.addedSec }
    }

    suspend fun thumbnail(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.loadThumbnail(uri, Size(480, 270), null) }.getOrNull()
    }

    suspend fun delete(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
    }
}

package dev.vis.hdr.video

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class VideoInfo(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val durationUs: Long,
    val frameRate: Float,
    val mime: String,
    /** The source is already HDR (PQ or HLG); converting it again makes no sense. */
    val isHdr: Boolean,
    val audioMime: String?,
    val isImage: Boolean = false,
) {
    /** Width and height as the video is watched (after rotation). */
    val displayWidth get() = if (rotation % 180 == 0) width else height
    val displayHeight get() = if (rotation % 180 == 0) height else width
    val codecLabel: String get() = when (mime) {
        MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
        MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"
        MediaFormat.MIMETYPE_VIDEO_VP9 -> "VP9"
        MediaFormat.MIMETYPE_VIDEO_AV1 -> "AV1"
        MediaFormat.MIMETYPE_VIDEO_VP8 -> "VP8"
        MediaFormat.MIMETYPE_VIDEO_MPEG4 -> "MPEG-4"
        "image/jpeg" -> "JPEG"
        else -> mime.substringAfter('/').uppercase()
    }
}

object VideoProbe {
    fun isImage(context: Context, uri: Uri): Boolean = context.contentResolver.getType(uri)?.startsWith("image/") == true

    /** Size and type of a photo from its header (the pixels aren't decoded). */
    fun probeImage(context: Context, uri: Uri): VideoInfo {
        var name = "photo"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        var w = 0
        var h = 0
        var mime = context.contentResolver.getType(uri) ?: "image/*"
        try {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(context.contentResolver, uri)) { _, info, _ ->
                w = info.size.width; h = info.size.height; mime = info.mimeType
                throw HeaderOnly()
            }
        } catch (_: HeaderOnly) {
        }
        if (w <= 0) throw IllegalArgumentException("Not an image Android can read")
        return VideoInfo(uri, name, size, w, h, 0, 0L, 0f, mime, isHdr = false, audioMime = null, isImage = true)
    }

    private class HeaderOnly : RuntimeException()

    fun probe(context: Context, uri: Uri): VideoInfo {
        var name = "video"
        var size = -1L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        val ex = MediaExtractor()
        try {
            ex.setDataSource(context, uri, null)
            val v = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
                ?: throw IllegalArgumentException("This file has no video track")
            val f = ex.getTrackFormat(v)
            val audio = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
            val transfer = f.int(MediaFormat.KEY_COLOR_TRANSFER, 0)
            return VideoInfo(
                uri = uri,
                name = name,
                sizeBytes = size,
                width = f.getInteger(MediaFormat.KEY_WIDTH),
                height = f.getInteger(MediaFormat.KEY_HEIGHT),
                rotation = f.int(MediaFormat.KEY_ROTATION, 0),
                durationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L,
                frameRate = frameRate(f),
                mime = f.getString(MediaFormat.KEY_MIME).orEmpty(),
                isHdr = transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG,
                audioMime = audio?.getString(MediaFormat.KEY_MIME),
            )
        } finally {
            ex.release()
        }
    }

    fun frameRate(f: MediaFormat): Float = runCatching {
        if (!f.containsKey(MediaFormat.KEY_FRAME_RATE)) return@runCatching 30f
        try { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() } catch (_: ClassCastException) { f.getFloat(MediaFormat.KEY_FRAME_RATE) }
    }.getOrDefault(30f).takeIf { it in 1f..480f } ?: 30f
}

fun MediaFormat.int(key: String, default: Int): Int = if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(default) else default

/** A 10-bit HEVC encoder that can take GPU frames. */
class EncoderChoice(
    val name: String,
    val profile: Int,
    val hdrEditing: Boolean,
    val hardware: Boolean,
    private val caps: MediaCodecInfo.CodecCapabilities,
) {
    val video: MediaCodecInfo.VideoCapabilities get() = caps.videoCapabilities!!
    val supportsVbr: Boolean get() = caps.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true

    /** Largest even size with the same shape that the encoder accepts. */
    fun fit(w: Int, h: Int): Pair<Int, Int> {
        val v = video
        var scale = 1.0
        repeat(40) {
            val ww = even((w * scale).roundToInt(), v.widthAlignment)
            val hh = even((h * scale).roundToInt(), v.heightAlignment)
            if (ww > 0 && hh > 0 && v.isSizeSupported(ww, hh)) return ww to hh
            scale *= 0.94
        }
        val ww = even(min(w, v.supportedWidths.upper), v.widthAlignment)
        val hh = even(min(h, v.supportedHeights.upper), v.heightAlignment)
        return ww to hh
    }

    private fun even(x: Int, align: Int): Int {
        val a = max(2, align)
        return x / a * a
    }
}

object Encoders {
    /** Any HEVC encoder at Main profile (pipeline tests on emulators). */
    fun pickAny(): EncoderChoice? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .firstOrNull { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } }
        ?.let { EncoderChoice(it.name, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain, false, it.isHardwareAccelerated, it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)) }

    /** Prefers hardware encoders that declare FEATURE_HdrEditing (GPU -> HDR10 surface input). */
    fun pick(): EncoderChoice? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } }
        .mapNotNull { info ->
            val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: return@mapNotNull null
            val profiles = caps.profileLevels.map { it.profile }.toSet()
            val profile = when {
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 in profiles -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 in profiles -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus in profiles -> MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                else -> return@mapNotNull null
            }
            EncoderChoice(
                name = info.name,
                profile = profile,
                hdrEditing = caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing),
                hardware = info.isHardwareAccelerated,
                caps = caps,
            )
        }
        .sortedWith(compareByDescending<EncoderChoice> { it.hdrEditing }.thenByDescending { it.hardware })
        .firstOrNull()
}

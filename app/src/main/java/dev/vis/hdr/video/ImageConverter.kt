package dev.vis.hdr.video

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Gainmap
import android.graphics.ImageDecoder
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import dev.vis.hdr.ai.Agcm
import dev.vis.hdr.gpu.Egl
import dev.vis.hdr.gpu.HdrRenderer
import dev.vis.hdr.gpu.PreviewEngine
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * SDR photo -> Ultra HDR JPEG (JPEG + gain map, ISO 21496-1), Android's own HDR photo format.
 *
 * The original photo stays the SDR base, untouched apart from JPEG re-encoding, so SDR screens show it as
 * before. The AI result (same GPU pipeline as video) becomes a three-channel gain map: on an HDR screen each
 * pixel is brightened, and re-coloured, toward the HDR rendition as far as the screen's headroom allows.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class ImageConverter(
    private val context: Context,
    private val agcm: Agcm,
    private val request: ConvertRequest,
    private val onProgress: (ConvertProgress) -> Unit,
) {
    fun run(): ConvertResult {
        val started = SystemClock.elapsedRealtime()
        onProgress(ConvertProgress(0.05f, 0, 0f, null))
        val base = decode()
        if (base.hasGainmap()) throw ConvertException("This photo is already HDR")

        // The gain map is smoother than the photo; half size (at most 2048 px) is plenty and keeps the GPU pass small.
        val scale = min(0.5f, GAIN_MAX / max(base.width, base.height).toFloat())
        val gw = max(1, (base.width * scale).roundToInt())
        val gh = max(1, (base.height * scale).roundToInt())
        val small = Bitmap.createScaledBitmap(base, gw, gh, true)
        onProgress(ConvertProgress(0.2f, 0, 0f, null))

        val egl = Egl(tenBit = false, lowPriority = true)
        val packed: IntArray
        val meta: Hdr10PlusFrame
        val gpu: String
        try {
            gpu = egl.renderer
            val r = HdrRenderer(agcm, external = false, gw, gh, gw, gh, temporal = false)
            try {
                r.upload(small)
                meta = Hdr10PlusFrame.from(r.render(null, request.look))
                packed = r.readPq()
            } finally {
                r.release()
            }
        } finally {
            egl.release()
        }
        onProgress(ConvertProgress(0.55f, 1, 0f, null))

        val gainmap = gainmap(small, packed)
        base.gainmap = gainmap
        onProgress(ConvertProgress(0.75f, 1, 0f, null))

        val name = request.displayName.substringBeforeLast('.').take(80) + "_HDR.jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, OUTPUT_DIR)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw ConvertException("Couldn't create a file in Pictures")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                if (!base.compress(Bitmap.CompressFormat.JPEG, request.quality.jpegQuality, out)) throw ConvertException("Couldn't write the JPEG")
            } ?: throw ConvertException("Couldn't open the output file")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        onProgress(ConvertProgress(1f, 1, 0f, 0))
        return ConvertResult(
            output = uri, displayName = name, frames = 1, width = base.width, height = base.height,
            peakNits = meta.peakNits.roundToInt(), encoder = "Ultra HDR JPEG", gpu = gpu,
            audioCopied = false, elapsedMs = SystemClock.elapsedRealtime() - started,
        )
    }

    private fun decode(): Bitmap {
        val src = ImageDecoder.createSource(context.contentResolver, request.input)
        return ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            val px = info.size.width.toLong() * info.size.height
            if (px > MAX_PIXELS) {
                val s = sqrt(MAX_PIXELS.toDouble() / px)
                d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
            }
        }.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
    }

    /**
     * Per-channel gain = (HDR + eps) / (SDR + eps) in linear light, with SDR white = 1 (203 nits for HDR),
     * stored as log2 between ratioMin and ratioMax in an 8-bit RGB bitmap.
     */
    private fun gainmap(sdr: Bitmap, packed: IntArray): Gainmap {
        val w = sdr.width
        val h = sdr.height
        val px = IntArray(w * h).also { sdr.getPixels(it, 0, w, 0, 0, w, h) }
        val srgb = FloatArray(256) { srgbToLinear(it / 255f) }
        val hdrLut = FloatArray(1024) { (Pq.nits10[it] / PreviewEngine.SDR_WHITE_NITS).toFloat() }
        val logs = FloatArray(w * h * 3)
        val lo = FloatArray(3) { Float.MAX_VALUE }
        val hi = FloatArray(3) { -Float.MAX_VALUE }
        val inv2 = 1f / ln(2f)
        for (i in 0 until w * h) {
            val p = packed[i]
            val r = hdrLut[p and 0x3FF]
            val g = hdrLut[(p shr 10) and 0x3FF]
            val b = hdrLut[(p shr 20) and 0x3FF]
            // BT.2020 -> sRGB primaries (the base image's space); out-of-gamut parts clip to 0.
            val hdr = floatArrayOf(
                max(0f, 1.6605f * r - 0.5876f * g - 0.0728f * b),
                max(0f, -0.1246f * r + 1.1329f * g - 0.0083f * b),
                max(0f, -0.0182f * r - 0.1006f * g + 1.1187f * b),
            )
            val c = px[i]
            val s = floatArrayOf(srgb[(c shr 16) and 0xFF], srgb[(c shr 8) and 0xFF], srgb[c and 0xFF])
            for (k in 0 until 3) {
                val l = ln((hdr[k] + EPS) / (s[k] + EPS)) * inv2
                logs[i * 3 + k] = l
                if (l < lo[k]) lo[k] = l
                if (l > hi[k]) hi[k] = l
            }
        }
        for (k in 0 until 3) {
            lo[k] = max(lo[k], -4f) // never darker than 1/16 of SDR
            if (hi[k] - lo[k] < 1e-3f) hi[k] = lo[k] + 1e-3f
        }
        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            var v = 0xFF shl 24
            for (k in 0 until 3) {
                val n = ((logs[i * 3 + k] - lo[k]) / (hi[k] - lo[k])).coerceIn(0f, 1f)
                v = v or ((n * 255f + 0.5f).toInt() shl (16 - 8 * k))
            }
            out[i] = v
        }
        val contents = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        val maxRatio = 2f.pow(hi.max())
        return Gainmap(contents).apply {
            setRatioMin(2f.pow(lo[0]), 2f.pow(lo[1]), 2f.pow(lo[2]))
            setRatioMax(2f.pow(hi[0]), 2f.pow(hi[1]), 2f.pow(hi[2]))
            setGamma(1f, 1f, 1f)
            setEpsilonSdr(EPS, EPS, EPS)
            setEpsilonHdr(EPS, EPS, EPS)
            minDisplayRatioForHdrTransition = 1f
            displayRatioForFullHdr = max(maxRatio, 1.0001f)
        }
    }

    private fun srgbToLinear(v: Float): Float = if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)

    companion object {
        const val OUTPUT_DIR = "Pictures/HDRify"
        private const val GAIN_MAX = 2048f
        private const val MAX_PIXELS = 50_000_000L
        private const val EPS = 1f / 64f
    }
}

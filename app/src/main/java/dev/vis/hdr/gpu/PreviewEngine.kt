package dev.vis.hdr.gpu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.util.Half
import dev.vis.hdr.ai.Agcm
import dev.vis.hdr.video.Hdr10PlusFrame
import dev.vis.hdr.video.Look
import dev.vis.hdr.video.Pq
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

object Models {
    @Volatile private var agcm: Agcm? = null
    fun agcm(context: Context): Agcm = agcm ?: synchronized(this) {
        agcm ?: context.assets.open("agcm.bin").use { Agcm.load(it) }.also { agcm = it }
    }
}

class GpuInfo(val renderer: String, val pqOutput: Boolean, val error: String?)

class PreviewResult(
    /** Linear extended sRGB (scRGB), SDR white (203 nits) = 1.0; values above 1 are HDR highlights. */
    val bitmap: Bitmap,
    val metadata: Hdr10PlusFrame,
    val gpuMs: Long,
)

/** Runs the same GPU pipeline as the converter on single frames, off-screen, on its own GL thread. */
object PreviewEngine {
    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "hdr-preview") }
    private val dispatcher = thread.asCoroutineDispatcher()
    private var egl: Egl? = null
    private var renderer: HdrRenderer? = null

    /** Reference white for showing PQ content next to SDR (ITU-R BT.2408). */
    const val SDR_WHITE_NITS = 203.0

    private fun egl(): Egl = egl ?: Egl(tenBit = false).also { egl = it }

    suspend fun gpuInfo(): GpuInfo = withContext(dispatcher) {
        try {
            val e = egl()
            GpuInfo(e.renderer, e.hasPqColorspace, null)
        } catch (t: Throwable) {
            GpuInfo("", false, t.message ?: "GPU unavailable")
        }
    }

    /**
     * @param headroom how far above SDR white the screen can go (1 = SDR screen). Highlights roll off into it
     * instead of clipping, so the preview stays honest on screens that can't show the full HDR range.
     */
    suspend fun render(context: Context, frame: Bitmap, look: Look, headroom: Float): PreviewResult = withContext(dispatcher) {
        val e = egl()
        e.makeCurrent()
        val agcm = Models.agcm(context)
        val r = renderer?.takeIf { it.inWidth == frame.width && it.inHeight == frame.height }
            ?: run {
                renderer?.release()
                HdrRenderer(agcm, external = false, frame.width, frame.height, frame.width, frame.height, temporal = false).also { renderer = it }
            }
        val t0 = System.nanoTime()
        val src = if (frame.config == Bitmap.Config.ARGB_8888) frame else frame.copy(Bitmap.Config.ARGB_8888, false)
        r.upload(src)
        val stats = r.render(null, look)
        val packed = r.readPq()
        val gpuMs = (System.nanoTime() - t0) / 1_000_000
        val meta = Hdr10PlusFrame.from(stats)
        // An all-black result from a picture that isn't black means the GPU job failed (e.g. a driver timeout).
        if (meta.maxScl.max() == 0 && !isBlack(src)) {
            renderer?.release(); renderer = null
            throw GpuException("The GPU didn't return a picture (took $gpuMs ms). Try again, or restart the app.")
        }
        PreviewResult(toDisplay(packed, frame.width, frame.height, headroom, meta.peakNits), meta, gpuMs)
    }

    private fun isBlack(b: Bitmap): Boolean {
        val px = IntArray(64)
        for (i in 0 until 64) px[i] = b.getPixel((i % 8) * (b.width - 1) / 7, (i / 8) * (b.height - 1) / 7)
        return px.all { (it and 0xFFFFFF) == 0 }
    }

    /** PQ BT.2020 codes -> linear BT.709 relative to SDR white, as a half-float bitmap. */
    private fun toDisplay(packed: IntArray, w: Int, h: Int, headroom: Float, peakNits: Double): Bitmap {
        val top = headroom.coerceAtLeast(1f)
        // HDR screen: keep everything up to 75% of its headroom, roll the rest off into it.
        // SDR screen: extended Reinhard with the frame's peak as white, so nothing clips and brightness
        // relationships survive (a simulation; the file itself keeps the full range).
        val sdr = top < 1.5f
        val white = (peakNits / SDR_WHITE_NITS).toFloat().coerceAtLeast(1.01f)
        val white2 = white * white
        val knee = top * 0.75f
        val span = top - knee
        val lut = FloatArray(1024) { (Pq.nits10[it] / SDR_WHITE_NITS).toFloat() }
        val buf = ByteBuffer.allocateDirect(w * h * 8).order(ByteOrder.nativeOrder())
        val sb = buf.asShortBuffer()
        val one = Half.toHalf(1f)
        for (i in packed.indices) {
            val p = packed[i]
            val r = lut[p and 0x3FF]
            val g = lut[(p shr 10) and 0x3FF]
            val b = lut[(p shr 20) and 0x3FF]
            // BT.2020 -> BT.709 primaries; out-of-gamut values stay negative (extended range).
            var rr = 1.6605f * r - 0.5876f * g - 0.0728f * b
            var gg = -0.1246f * r + 1.1329f * g - 0.0083f * b
            var bb = -0.0182f * r - 0.1006f * g + 1.1187f * b
            val m = maxOf(rr, gg, bb)
            if (sdr && m > 0f) {
                val k = (1f + m / white2) / (1f + m)
                rr *= k; gg *= k; bb *= k
            } else if (m > knee) {
                val k = (knee + span * (1f - kotlin.math.exp(-(m - knee) / span))) / m
                rr *= k; gg *= k; bb *= k
            }
            sb.put(Half.toHalf(rr))
            sb.put(Half.toHalf(gg))
            sb.put(Half.toHalf(bb))
            sb.put(one)
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB))
        buf.position(0)
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }
}

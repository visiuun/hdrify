package dev.vis.hdr.video

import dev.vis.hdr.gpu.FrameStats
import java.io.ByteArrayOutputStream
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** PQ (SMPTE ST 2084) transfer. */
object Pq {
    private const val M1 = 0.1593017578125
    private const val M2 = 78.84375
    private const val C1 = 0.8359375
    private const val C2 = 18.8515625
    private const val C3 = 18.6875

    fun toNits(code: Double): Double {
        val p = code.coerceIn(0.0, 1.0).pow(1 / M2)
        return (maxOf(p - C1, 0.0) / (C2 - C3 * p)).pow(1 / M1) * 10000
    }

    fun fromNits(nits: Double): Double {
        val y = (nits / 10000).coerceIn(0.0, 1.0).pow(M1)
        return ((C1 + C2 * y) / (1 + C3 * y)).pow(M2)
    }

    /** Nits for every 10-bit code value. */
    val nits10: DoubleArray by lazy { DoubleArray(1024) { toNits(it / 1023.0) } }
}

/** One frame of SMPTE ST 2094-40 (HDR10+) dynamic metadata, profile A (no Bézier curve). */
class Hdr10PlusFrame(
    /** Brightest R, G, B in the frame, in 0.1 nit units. */
    val maxScl: IntArray,
    /** Mean of max(R, G, B), 0.1 nit units. */
    val averageMaxRgb: Int,
    /** maxRGB at each of [PERCENTAGES], 0.1 nit units. */
    val percentiles: IntArray,
) {
    val peakNits: Double get() = maxScl.max() / 10.0

    companion object {
        val PERCENTAGES = intArrayOf(1, 5, 10, 25, 50, 75, 90, 95, 99)

        fun from(stats: FrameStats): Hdr10PlusFrame {
            val nits = Pq.nits10
            fun units(n: Double) = (n * 10).roundToInt().coerceIn(0, 100_000)
            val total = stats.samples.coerceAtLeast(1)
            var sum = 0.0
            for (i in stats.histogram.indices) sum += stats.histogram[i] * nits[i]
            val pct = IntArray(PERCENTAGES.size)
            var acc = 0L
            var bin = 0
            for ((k, p) in PERCENTAGES.withIndex()) {
                // The last entry is conventionally the 99.98th percentile (what HDR10+ tools write).
                val target = if (p == 99) total * 0.9998 else total * p / 100.0
                while (bin < stats.histogram.size - 1 && acc + stats.histogram[bin] < target) { acc += stats.histogram[bin]; bin++ }
                pct[k] = units(nits[bin])
            }
            val maxScl = IntArray(3) { units(nits[stats.maxCode[it].coerceIn(0, 1023)]) }
            // Percentiles never exceed the peak.
            val peak = maxScl.max()
            for (k in pct.indices) pct[k] = min(pct[k], peak)
            return Hdr10PlusFrame(maxScl, min(units(sum / total), peak), pct)
        }
    }
}

/** Writes HEVC SEI NAL units (with 4-byte start codes, Annex B) for HDR10, HDR10+ and the static HDR10 info. */
object HevcSei {
    private const val NAL_PREFIX_SEI = 39
    private const val SEI_USER_DATA_T35 = 4
    private const val SEI_MASTERING_DISPLAY = 137
    private const val SEI_CONTENT_LIGHT = 144

    private class Bits {
        private val out = ByteArrayOutputStream()
        private var cur = 0
        private var n = 0
        fun put(bits: Int, value: Long) {
            for (i in bits - 1 downTo 0) {
                cur = (cur shl 1) or ((value ushr i) and 1L).toInt()
                if (++n == 8) { out.write(cur); cur = 0; n = 0 }
            }
        }
        fun put(bits: Int, value: Int) = put(bits, value.toLong())
        fun bytes(): ByteArray { while (n != 0) put(1, 0); return out.toByteArray() }
    }

    /** ITU-T T.35 payload of HDR10+ (application 4, version 1), byte aligned. */
    fun hdr10PlusPayload(f: Hdr10PlusFrame): ByteArray = Bits().run {
        put(8, 0xB5) // itu_t_t35_country_code: United States
        put(16, 0x003C) // terminal_provider_code: Samsung
        put(16, 0x0001) // terminal_provider_oriented_code
        put(8, 4) // application_identifier
        put(8, 1) // application_version
        put(2, 1) // num_windows
        put(27, 0) // targeted_system_display_maximum_luminance: 0 for profile A
        put(1, 0) // targeted_system_display_actual_peak_luminance_flag
        f.maxScl.forEach { put(17, it) }
        put(17, f.averageMaxRgb)
        put(4, Hdr10PlusFrame.PERCENTAGES.size)
        for (i in Hdr10PlusFrame.PERCENTAGES.indices) {
            put(7, Hdr10PlusFrame.PERCENTAGES[i])
            put(17, f.percentiles[i])
        }
        put(10, 0) // fraction_bright_pixels
        put(1, 0) // mastering_display_actual_peak_luminance_flag
        put(1, 0) // tone_mapping_flag: no Bézier curve (profile A)
        put(1, 0) // color_saturation_mapping_flag
        bytes()
    }

    fun hdr10Plus(f: Hdr10PlusFrame): ByteArray = nal(SEI_USER_DATA_T35, hdr10PlusPayload(f))

    /**
     * Mastering display colour volume (P3-D65 primaries, as HDR10 masters usually declare) plus content
     * light level. Coordinates in 0.00002 units, luminance in 0.0001 nits. HEVC orders the primaries G, B, R.
     */
    fun staticInfo(peakNits: Int, maxCll: Int, maxFall: Int): ByteArray {
        val md = Bits().run {
            for ((x, y) in listOf(0.265 to 0.690, 0.150 to 0.060, 0.680 to 0.320)) { put(16, (x * 50000).roundToInt()); put(16, (y * 50000).roundToInt()) }
            put(16, (0.3127 * 50000).roundToInt()); put(16, (0.3290 * 50000).roundToInt())
            put(32, peakNits * 10_000L)
            put(32, MIN_MASTERING_LUMINANCE)
            bytes()
        }
        val cll = Bits().run { put(16, maxCll); put(16, maxFall); bytes() }
        return nal(SEI_MASTERING_DISPLAY, md) + nal(SEI_CONTENT_LIGHT, cll)
    }

    /** The same mastering display / light level as CTA-861.3 type 1, for MediaFormat.KEY_HDR_STATIC_INFO. */
    fun staticInfoForMediaFormat(peakNits: Int, maxCll: Int, maxFall: Int): ByteArray {
        val b = java.nio.ByteBuffer.allocate(25).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put(0) // descriptor id
        for ((x, y) in listOf(0.680 to 0.320, 0.265 to 0.690, 0.150 to 0.060, 0.3127 to 0.3290)) {
            b.putShort((x * 50000).roundToInt().toShort()); b.putShort((y * 50000).roundToInt().toShort())
        }
        b.putShort(peakNits.toShort())
        b.putShort((MIN_MASTERING_LUMINANCE).toShort())
        b.putShort(maxCll.toShort())
        b.putShort(maxFall.toShort())
        return b.array()
    }

    private const val MIN_MASTERING_LUMINANCE = 50L // 0.005 nits

    private fun nal(payloadType: Int, payload: ByteArray): ByteArray {
        val rbsp = ByteArrayOutputStream()
        rbsp.write(NAL_PREFIX_SEI shl 1) // forbidden_zero_bit 0, nal_unit_type, nuh_layer_id high bit 0
        rbsp.write(1) // nuh_layer_id low bits 0, nuh_temporal_id_plus1 = 1
        var t = payloadType
        while (t >= 255) { rbsp.write(0xFF); t -= 255 }
        rbsp.write(t)
        var s = payload.size
        while (s >= 255) { rbsp.write(0xFF); s -= 255 }
        rbsp.write(s)
        rbsp.write(payload)
        rbsp.write(0x80) // rbsp_trailing_bits
        return START_CODE + escape(rbsp.toByteArray())
    }

    /** Inserts emulation prevention bytes (00 00 0x -> 00 00 03 0x for x <= 3). */
    fun escape(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(b.size + 8)
        var zeros = 0
        for (v in b) {
            val x = v.toInt() and 0xFF
            if (zeros >= 2 && x <= 3) { out.write(3); zeros = 0 }
            out.write(x)
            zeros = if (x == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    fun unescape(b: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArrayOutputStream(to - from)
        var zeros = 0
        var i = from
        while (i < to) {
            val x = b[i].toInt() and 0xFF
            if (zeros >= 2 && x == 3) { zeros = 0; i++; continue }
            out.write(x)
            zeros = if (x == 0) zeros + 1 else 0
            i++
        }
        return out.toByteArray()
    }

    val START_CODE = byteArrayOf(0, 0, 0, 1)
}

/** Splits an Annex B access unit and puts SEI NAL units in front of its first picture slice. */
object NalInjector {
    class Nal(val start: Int, val end: Int, val type: Int)

    fun split(au: ByteArray, length: Int = au.size): List<Nal> {
        val starts = ArrayList<Pair<Int, Int>>() // (start code position, payload position)
        var i = 0
        while (i + 2 < length) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0) {
                if (au[i + 2].toInt() == 1) { starts += i to i + 3; i += 3; continue }
                if (i + 3 < length && au[i + 2].toInt() == 0 && au[i + 3].toInt() == 1) { starts += i to i + 4; i += 4; continue }
            }
            i++
        }
        return starts.mapIndexed { k, (_, payload) ->
            var end = if (k + 1 < starts.size) starts[k + 1].first else length
            while (end > payload && au[end - 1].toInt() == 0) end-- // trailing_zero_8bits
            Nal(payload, end, (au[payload].toInt() shr 1) and 0x3F)
        }
    }

    /** SEI payload types already carried by the access unit's prefix SEI NAL units. */
    fun seiTypes(au: ByteArray, nals: List<Nal>): Set<Int> {
        val found = HashSet<Int>()
        for (n in nals) {
            if (n.type != 39) continue
            val r = HevcSei.unescape(au, n.start + 2, n.end)
            var p = 0
            while (p < r.size && !(p == r.size - 1 && r[p].toInt() and 0xFF == 0x80)) {
                var t = 0
                while (p < r.size && r[p].toInt() and 0xFF == 0xFF) { t += 255; p++ }
                if (p >= r.size) break
                t += r[p++].toInt() and 0xFF
                var s = 0
                while (p < r.size && r[p].toInt() and 0xFF == 0xFF) { s += 255; p++ }
                if (p >= r.size) break
                s += r[p++].toInt() and 0xFF
                found += t
                p += s
            }
        }
        return found
    }

    /**
     * Returns the access unit rebuilt with 4-byte start codes (what MediaMuxer expects) and [sei] placed
     * before the first VCL NAL unit (types 0-31), after any parameter sets and existing SEI.
     */
    fun inject(au: ByteArray, length: Int, sei: ByteArray): ByteArray {
        val nals = split(au, length)
        val out = ByteArrayOutputStream(length + sei.size + 16)
        var inserted = false
        for (n in nals) {
            if (!inserted && n.type < 32) { out.write(sei); inserted = true }
            out.write(HevcSei.START_CODE)
            out.write(au, n.start, n.end - n.start)
        }
        if (!inserted) out.write(sei)
        return out.toByteArray()
    }
}

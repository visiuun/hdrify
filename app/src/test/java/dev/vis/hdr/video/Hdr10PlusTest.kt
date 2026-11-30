package dev.vis.hdr.video

import dev.vis.hdr.gpu.FrameStats
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Hdr10PlusTest {
    /** Reads bits back the way hdr10plus_tool's parser does. */
    private class Reader(val b: ByteArray) {
        var pos = 0
        fun bits(n: Int): Long {
            var v = 0L
            repeat(n) { v = (v shl 1) or ((b[pos / 8].toInt() shr (7 - pos % 8)) and 1).toLong(); pos++ }
            return v
        }
    }

    private fun frame(): Hdr10PlusFrame {
        val hist = IntArray(1024)
        // Half the samples at 100 nits, half at 1000 nits, one bright speck at the max.
        hist[(Pq.fromNits(100.0) * 1023).toInt()] = 5000
        hist[(Pq.fromNits(1000.0) * 1023).toInt()] = 5000
        val max = (Pq.fromNits(1000.0) * 1023).toInt()
        return Hdr10PlusFrame.from(FrameStats(intArrayOf(max, max - 20, max - 40), hist))
    }

    @Test
    fun payloadRoundTrips() {
        val f = frame()
        val r = Reader(HevcSei.hdr10PlusPayload(f))
        assertEquals(0xB5L, r.bits(8))
        assertEquals(0x3CL, r.bits(16))
        assertEquals(1L, r.bits(16))
        assertEquals(4L, r.bits(8))
        assertEquals(1L, r.bits(8))
        assertEquals(1L, r.bits(2))
        assertEquals(0L, r.bits(27))
        assertEquals(0L, r.bits(1))
        val maxScl = IntArray(3) { r.bits(17).toInt() }
        assertArrayEquals(f.maxScl, maxScl)
        assertEquals(f.averageMaxRgb.toLong(), r.bits(17))
        assertEquals(9L, r.bits(4))
        for (i in 0 until 9) {
            assertEquals(Hdr10PlusFrame.PERCENTAGES[i].toLong(), r.bits(7))
            assertEquals(f.percentiles[i].toLong(), r.bits(17))
        }
        assertEquals(0L, r.bits(10))
        assertEquals(0L, r.bits(3))
    }

    @Test
    fun statisticsAreSensible() {
        val f = frame()
        assertTrue("peak ${f.peakNits}", f.peakNits in 990.0..1010.0)
        // Units are 0.1 nit: the median sits on the 100 nit group, the 99th on the 1000 nit group.
        assertTrue(f.percentiles[4] in 950..1050)
        assertTrue(f.percentiles[8] in 9900..10100)
        assertTrue(f.averageMaxRgb in 5300..5700)
    }

    @Test
    fun emulationPrevention() {
        assertArrayEquals(byteArrayOf(0, 0, 3, 1, 0, 0, 3, 0, 5), HevcSei.escape(byteArrayOf(0, 0, 1, 0, 0, 0, 5)))
        val e = HevcSei.escape(byteArrayOf(0, 0, 0, 0, 3))
        assertArrayEquals(byteArrayOf(0, 0, 3, 0, 0, 3, 3), e)
    }

    @Test
    fun injectsBeforeFirstSlice() {
        val vps = byteArrayOf(0, 0, 0, 1, 0x40, 1, 9, 9)
        val slice = byteArrayOf(0, 0, 1, 0x26, 1, 7, 7, 7) // IDR_W_RADL, 3-byte start code
        val au = vps + slice
        val sei = HevcSei.hdr10Plus(frame())
        val out = NalInjector.inject(au, au.size, sei)
        val nals = NalInjector.split(out)
        assertEquals(listOf(32, 39, 19), nals.map { it.type })
        assertTrue(4 in NalInjector.seiTypes(out, nals))
    }

    /**
     * End to end with ffmpeg if it's installed: inject our SEI into a real x265 stream and let ffprobe parse it.
     * Run with -Dhdr.ffmpeg=true (skipped otherwise).
     */
    @Test
    fun ffprobeReadsInjectedMetadata() {
        if (System.getProperty("hdr.ffmpeg") != "true") return
        val dir = File("build/tmp/hdr10plus").apply { mkdirs() }
        val src = File(dir, "in.hevc")
        val pb = ProcessBuilder(
            "ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=10", "-frames:v", "10",
            "-c:v", "libx265", "-pix_fmt", "yuv420p10le", "-x265-params", "log-level=none", "-f", "hevc", src.path,
        ).inheritIO().start()
        assertEquals(0, pb.waitFor())
        val bytes = src.readBytes()
        val nals = NalInjector.split(bytes)
        // Rebuild: split into access units at each first slice segment (first_slice_segment_in_pic_flag).
        val out = java.io.ByteArrayOutputStream()
        val sei = HevcSei.staticInfo(1000, 1000, 400) + HevcSei.hdr10Plus(frame())
        for (n in nals) {
            val vclStart = n.type < 32 && (bytes[n.start + 2].toInt() and 0x80) != 0
            if (vclStart) out.write(sei)
            out.write(HevcSei.START_CODE)
            out.write(bytes, n.start, n.end - n.start)
        }
        val dst = File(dir, "out.hevc").apply { writeBytes(out.toByteArray()) }
        val probe = ProcessBuilder("ffprobe", "-v", "error", "-show_frames", "-read_intervals", "%+#1", dst.path).redirectErrorStream(true).start()
        val text = probe.inputStream.bufferedReader().readText()
        probe.waitFor()
        println(text)
        assertTrue("HDR10+ side data missing:\n$text", text.contains("SMPTE2094-40") || text.contains("HDR10+"))
        assertTrue("mastering display missing", text.contains("Mastering display metadata"))
    }
}

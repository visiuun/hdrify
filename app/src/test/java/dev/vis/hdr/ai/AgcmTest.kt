package dev.vis.hdr.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Checks the network against PyTorch (fixture from tools/export_agcm.py): a CPU copy of the GPU condition
 * network, then the per-pixel MLP evaluated from the exact std140 arrays the fragment shader receives.
 */
class AgcmTest {
    private val agcm = File("src/main/assets/agcm.bin").inputStream().use { Agcm.load(it) }

    private class Fixture(val w: Int, val h: Int, val rgb: FloatArray, val fea: FloatArray, val out: FloatArray)

    private fun fixture(): Fixture {
        val b = ByteBuffer.wrap(javaClass.getResourceAsStream("/agcm_fixture.bin")!!.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val w = b.int
        val h = b.int
        val rgb = FloatArray(w * h * 3) { (b.get().toInt() and 0xFF) / 255f }
        val fea = FloatArray(6) { b.float }
        val out = FloatArray(w * h * 3) { b.float }
        return Fixture(w, h, rgb, fea, out)
    }

    /** Same maths as Shaders.convPool + Shaders.stats, in [c][y][x] layout. */
    private fun condition(f: Fixture): FloatArray {
        val cw = f.w / 4
        val ch = f.h / 4
        var x = FloatArray(3 * cw * ch)
        for (c in 0 until 3) for (y in 0 until ch) for (xx in 0 until cw) {
            var s = 0f
            for (dy in 0 until 4) for (dx in 0 until 4) s += f.rgb[((y * 4 + dy) * f.w + xx * 4 + dx) * 3 + c]
            x[c * cw * ch + y * cw + xx] = s / 16f
        }
        var iw = cw
        var ih = ch
        var cin = 3
        var norm: Array<FloatArray>? = null
        for ((conv, normName) in agcm.conditionLayers) {
            val wt = agcm.tensor("$conv.weight")
            val bias = agcm.tensor("$conv.bias")
            val cout = wt.dims[0]
            val ow = (iw + 1) / 2
            val oh = (ih + 1) / 2
            val y = FloatArray(cout * ow * oh)
            for (co in 0 until cout) for (oy in 0 until oh) for (ox in 0 until ow) {
                var acc = 0f
                for (ky in -1..1) for (kx in -1..1) {
                    val px = ox * 2 + kx
                    val py = oy * 2 + ky
                    if (px < 0 || py < 0 || px >= iw || py >= ih) continue
                    var s = bias[co]
                    for (ci in 0 until cin) {
                        var v = x[ci * iw * ih + py * iw + px]
                        norm?.let { v = v * it[ci][0] + it[ci][1] }
                        s += wt.at(co, ci) * v
                    }
                    acc += s
                }
                acc /= 9f
                y[co * ow * oh + oy * ow + ox] = if (acc >= 0) acc else 0.2f * acc
            }
            val plane = ow * oh
            norm = if (normName != null) {
                val g = agcm.tensor("$normName.weight")
                val be = agcm.tensor("$normName.bias")
                Array(cout) { c ->
                    var m = 0.0; var m2 = 0.0
                    for (i in 0 until plane) { val v = y[c * plane + i].toDouble(); m += v; m2 += v * v }
                    m /= plane
                    val k = g[c] / sqrt(max(m2 / plane - m * m, 0.0) + 1e-5).toFloat()
                    floatArrayOf(k, be[c] - m.toFloat() * k)
                }
            } else null
            x = y; iw = ow; ih = oh; cin = cout
        }
        val means = FloatArray(cin) { c -> (0 until iw * ih).map { x[c * iw * ih + it] }.average().toFloat() }
        return agcm.conditionHead(means)
    }

    /** Per-pixel MLP exactly as the fragment shader evaluates it from the packed uniform blocks. */
    private fun pixel(folded: Agcm.Folded, r: Float, g: Float, b: Float): FloatArray {
        val n = folded.net
        val hd = folded.hidden
        val x = floatArrayOf(r, g, b, 1f)
        val h1 = FloatArray(64)
        for (i in 0 until 16) for (row in 0 until 4) {
            var s = 0f
            for (c in 0 until 4) s += n[i * 16 + c * 4 + row] * x[c]
            h1[i * 4 + row] = max(s, 0f)
        }
        val o = FloatArray(4) { n[Agcm.B3_OFF + it] }
        for (i in 0 until 16) {
            val a = FloatArray(4) { n[Agcm.B2_OFF + i * 4 + it] }
            for (j in 0 until 16) for (row in 0 until 4) {
                var s = 0f
                for (c in 0 until 4) s += hd[(i * 16 + j) * 16 + c * 4 + row] * h1[j * 4 + c]
                a[row] += s
            }
            for (row in 0 until 4) {
                var s = 0f
                for (c in 0 until 4) s += n[Agcm.W3_OFF + i * 16 + c * 4 + row] * max(a[c], 0f)
                o[row] += s
            }
        }
        return o
    }

    @Test
    fun conditionMatchesPyTorch() {
        val f = fixture()
        val fea = condition(f)
        for (i in 0 until 6) assertEquals("condition[$i]", f.fea[i], fea[i], 2e-4f)
    }

    @Test
    fun foldedNetworkMatchesPyTorch() {
        val f = fixture()
        val folded = agcm.fold(f.fea)
        var worst = 0f
        for (p in 0 until f.w * f.h) {
            val o = pixel(folded, f.rgb[p * 3], f.rgb[p * 3 + 1], f.rgb[p * 3 + 2])
            for (c in 0 until 3) worst = max(worst, abs(o[c] - f.out[p * 3 + c]))
        }
        // Well under one 10-bit code value (1/1023).
        assertTrue("max error $worst", worst < 2e-4f)
    }

    @Test
    fun uniformBlocksFitStd140Limits() {
        val folded = agcm.fold(FloatArray(6))
        assertEquals(256 * 16, folded.hidden.size) // 16 KiB: the minimum every GLES 3 GPU supports
        assertEquals(Agcm.NET_FLOATS, folded.net.size)
    }
}

package dev.vis.hdr.ai

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * AGCM (Adaptive Global Color Mapping) from HDRTVNet++ (MIT licence): a small neural network that turns
 * an SDR frame into HDR10 (BT.2020 primaries, PQ transfer). It has two parts:
 *
 *  - the condition network looks at a 1/4-size copy of the frame (five 1x1 conv + pool + instance-norm
 *    blocks, then global average) and produces 6 numbers describing the scene;
 *  - the base network is a per-pixel MLP (3 -> 64 -> 64 -> 3) whose layers are scaled and shifted by
 *    those 6 numbers (global feature modulation).
 *
 * Both run on the GPU (see [dev.vis.hdr.gpu.HdrRenderer]). This class holds the weights, finishes the
 * condition vector, and folds the modulation into plain MLP weights packed the way the shader reads them.
 */
class Agcm private constructor(private val t: Map<String, Tensor>) {

    class Tensor(val dims: IntArray, val data: FloatArray) {
        operator fun get(i: Int) = data[i]
        /** [out, in] matrix element. */
        fun at(o: Int, i: Int) = data[o * dims[1] + i]
    }

    fun tensor(name: String): Tensor = t[name] ?: error("AGCM weight $name missing")

    /** Condition-network layers in order: (conv, norm or null). Conv weights are [out, in]. */
    val conditionLayers: List<Pair<String, String?>> = listOf(
        "classifier.model.0" to "classifier.model.3",
        "classifier.model.4" to "classifier.model.7",
        "classifier.model.8" to "classifier.model.11",
        "classifier.model.12" to "classifier.model.15",
        "classifier.model.16" to null,
    )

    /** Last condition conv (128 -> 6), applied to the spatial mean of the final block. */
    fun conditionHead(means: FloatArray): FloatArray {
        val w = tensor("classifier.model.20.weight")
        val b = tensor("classifier.model.20.bias")
        return FloatArray(COND) { o -> var s = b[o]; for (i in 0 until 128) s += w.at(o, i) * means[i]; s }
    }

    /** Folded per-pixel MLP for one condition vector, packed as std140 uniform blocks. */
    class Folded(
        /** Hidden block: mat4 W2[256], column-major, 16 KiB. */
        val hidden: FloatArray,
        /** Net block: mat4 W1[16]; vec4 B2[16]; mat4 W3[16]; vec4 B3. */
        val net: FloatArray,
    )

    /**
     * conv -> (x * scale + shift + x) is the same as a conv with rows multiplied by (1 + scale) and
     * bias (1 + scale) * b + shift, so the modulation costs nothing per pixel.
     */
    fun fold(fea: FloatArray): Folded {
        fun linear(name: String, n: Int) = FloatArray(n) { o ->
            val w = tensor("$name.weight"); var s = tensor("$name.bias")[o]
            for (i in 0 until COND) s += w.at(o, i) * fea[i]
            s
        }
        val s1 = linear("cond_scale_first", NF); val h1 = linear("cond_shift_first", NF)
        val s2 = linear("cond_scale_HR", NF); val h2 = linear("cond_shift_HR", NF)
        val s3 = linear("cond_scale_last", 3); val h3 = linear("cond_shift_last", 3)

        val w1 = tensor("conv_first.weight"); val b1 = tensor("conv_first.bias")
        val w2 = tensor("HRconv.weight"); val b2 = tensor("HRconv.bias")
        val w3 = tensor("conv_last.weight"); val b3 = tensor("conv_last.bias")

        // W2[i*16+j] maps input channels 4j..4j+3 to output channels 4i..4i+3; column c = input 4j+c.
        val hidden = FloatArray(256 * 16)
        for (i in 0 until 16) for (j in 0 until 16) {
            val base = (i * 16 + j) * 16
            for (c in 0 until 4) for (r in 0 until 4) {
                val o = 4 * i + r
                hidden[base + c * 4 + r] = w2.at(o, 4 * j + c) * (1f + s2[o])
            }
        }

        val net = FloatArray(NET_FLOATS)
        // W1[i]: columns 0..2 are the R, G, B weights, column 3 the bias (input is vec4(rgb, 1)).
        for (i in 0 until 16) for (r in 0 until 4) {
            val o = 4 * i + r
            val g = 1f + s1[o]
            for (c in 0 until 3) net[i * 16 + c * 4 + r] = w1.at(o, c) * g
            net[i * 16 + 12 + r] = b1[o] * g + h1[o]
        }
        // B2[i]
        for (o in 0 until NF) net[B2_OFF + o] = b2[o] * (1f + s2[o]) + h2[o]
        // W3[j]: rows 0..2 are the output colours, column c = hidden channel 4j+c.
        for (j in 0 until 16) for (c in 0 until 4) for (r in 0 until 3) {
            net[W3_OFF + j * 16 + c * 4 + r] = w3.at(r, 4 * j + c) * (1f + s3[r])
        }
        for (r in 0 until 3) net[B3_OFF + r] = b3[r] * (1f + s3[r]) + h3[r]
        return Folded(hidden, net)
    }

    /**
     * All condition-network weights in one float array for the GPU, with the offset of each tensor.
     */
    fun conditionPack(): Pair<FloatArray, Map<String, Int>> {
        val names = conditionLayers.flatMap { (conv, norm) ->
            listOf("$conv.weight", "$conv.bias") + (norm?.let { listOf("$it.weight", "$it.bias") } ?: emptyList())
        }
        val offsets = LinkedHashMap<String, Int>()
        var n = 0
        for (name in names) { offsets[name] = n; n += tensor(name).data.size }
        val out = FloatArray(n)
        for (name in names) tensor(name).data.copyInto(out, offsets.getValue(name))
        return out to offsets
    }

    companion object {
        const val NF = 64
        const val COND = 6
        const val B2_OFF = 16 * 16
        const val W3_OFF = B2_OFF + 16 * 4
        const val B3_OFF = W3_OFF + 16 * 16
        const val NET_FLOATS = B3_OFF + 4

        /** Reads the flat weight file written by tools/export_agcm.py. */
        fun load(input: InputStream): Agcm {
            val bytes = input.readBytes()
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val magic = ByteArray(4).also { b.get(it) }
            require(String(magic) == "AGCM") { "Not an AGCM weight file" }
            require(b.int == 1) { "Unsupported AGCM weight version" }
            val count = b.int
            val map = LinkedHashMap<String, Tensor>()
            repeat(count) {
                val name = ByteArray(b.int).also { b.get(it) }.decodeToString()
                val dims = IntArray(b.int) { b.int }
                val data = FloatArray(dims.fold(1) { a, d -> a * d }) { b.float }
                map[name] = Tensor(dims, data)
            }
            return Agcm(map)
        }
    }
}

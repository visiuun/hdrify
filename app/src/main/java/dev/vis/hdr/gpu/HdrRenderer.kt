package dev.vis.hdr.gpu

import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.opengl.GLUtils
import android.opengl.Matrix
import dev.vis.hdr.ai.Agcm
import dev.vis.hdr.video.Look
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What the histogram pass measured on one finished frame (PQ code values, 10-bit). */
class FrameStats(val maxCode: IntArray, val histogram: IntArray) {
    val samples: Long get() = histogram.fold(0L) { a, n -> a + n }
}

/**
 * The SDR -> HDR10 pipeline on the GPU, for one input size. Call from the thread that owns the [Egl] context.
 *
 * @param external true for a decoder SurfaceTexture (samplerExternalOES), false for a bitmap ([upload]).
 * @param temporal smooth the scene condition between frames so video doesn't flicker; snaps on scene cuts.
 */
class HdrRenderer(
    private val agcm: Agcm,
    private val external: Boolean,
    val inWidth: Int,
    val inHeight: Int,
    val outWidth: Int,
    val outHeight: Int,
    private val temporal: Boolean,
    /** Tests: force the colour cube on or off; by default it's used when the frame has far more pixels than the cube. */
    forceLut: Boolean? = null,
) {
    private val useLut = forceLut ?: (outWidth.toLong() * outHeight > 2L * Shaders.LUT_SIZE * Shaders.LUT_SIZE * Shaders.LUT_SIZE)
    val inputTexture: Int

    /** The finished frame (PQ, 2:10:10:10). */
    val outputTexture: Int get() = outTex

    /** Forget the smoothed scene condition (after jumping in the video). */
    fun resetTemporal() { fea = null }

    private val condW: Int
    private val condH: Int
    private val condTex: Int
    private val condFbo: Int
    private val outTex: Int
    private val outFbo: Int

    private val downProg = Gl.program(Shaders.vertex, Shaders.downscale(external))
    private val mainProg = Gl.program(Shaders.vertex, if (useLut) Shaders.apply(external) else Shaders.direct(external))
    private val lutProg = Gl.compute(Shaders.lut)
    private val lutTex: Int
    private var lutKey: List<Float>? = null
    private val copyProg = Gl.program(Shaders.vertex, Shaders.copy)
    private val firstProg = Gl.compute(Shaders.convPool(first = true))
    private val convProg = Gl.compute(Shaders.convPool(first = false))
    private val statsProg = Gl.compute(Shaders.stats)
    private val histProg = Gl.compute(Shaders.histogram)

    private val weights: Int
    private val offsets: Map<String, Int>
    private val actA: Int
    private val actB: Int
    private val norm: Int
    private val hist: Int
    private val hiddenUbo: Int
    private val netUbo: Int

    /** Spatial size after each condition block. */
    private val sizes: List<Pair<Int, Int>>
    private val channels = listOf(16, 32, 64, 128, 128)

    private var fea: FloatArray? = null
    private var frame = 0
    private val hiddenBytes = ByteBuffer.allocateDirect(256 * 64).order(ByteOrder.nativeOrder())
    private val netBytes = ByteBuffer.allocateDirect(Agcm.NET_FLOATS * 4).order(ByteOrder.nativeOrder())
    private fun fill(b: ByteBuffer, a: FloatArray): ByteBuffer { b.clear(); b.asFloatBuffer().put(a); return b }
    private val histStep: Int

    init {
        inputTexture = if (external) {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            t[0]
        } else {
            Gl.texture2D(GLES30.GL_RGBA8, inWidth, inHeight, GLES20.GL_LINEAR)
        }

        // The network was trained on 1/4-size condition images. Keep huge inputs bounded and tiny ones
        // large enough that every pooling layer still has more than one pixel.
        var cw = max(1, inWidth / 4).toDouble()
        var ch = max(1, inHeight / 4).toDouble()
        val shrink = min(1.0, MAX_COND / max(cw, ch))
        cw *= shrink; ch *= shrink
        val grow = max(1.0, MIN_COND / min(cw, ch))
        condW = (cw * grow).roundToInt()
        condH = (ch * grow).roundToInt()
        // Half float keeps the averaged condition image unquantised; 8-bit only if the GPU can't render to it.
        var tex = Gl.texture2D(GLES30.GL_RGBA16F, condW, condH, GLES20.GL_NEAREST)
        var fbo = runCatching { Gl.framebuffer(tex) }.getOrNull()
        if (fbo == null) {
            GLES20.glDeleteTextures(1, intArrayOf(tex), 0)
            tex = Gl.texture2D(GLES30.GL_RGBA8, condW, condH, GLES20.GL_NEAREST)
            fbo = Gl.framebuffer(tex)
        }
        condTex = tex
        condFbo = fbo

        outTex = Gl.texture2D(GLES30.GL_RGB10_A2, outWidth, outHeight, GLES20.GL_NEAREST)
        outFbo = Gl.framebuffer(outTex)

        val s = ArrayList<Pair<Int, Int>>()
        var w = condW; var h = condH
        repeat(channels.size) { w = (w + 1) / 2; h = (h + 1) / 2; s += w to h }
        sizes = s
        val maxAct = channels.indices.maxOf { channels[it] * sizes[it].first * sizes[it].second }

        val (pack, offs) = agcm.conditionPack()
        offsets = offs
        weights = Gl.buffer(GLES31.GL_SHADER_STORAGE_BUFFER, pack.size * 4, GLES20.GL_STATIC_DRAW)
        GLES20.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, pack.size * 4, floats(pack))
        actA = Gl.buffer(GLES31.GL_SHADER_STORAGE_BUFFER, maxAct * 4)
        actB = Gl.buffer(GLES31.GL_SHADER_STORAGE_BUFFER, maxAct * 4)
        norm = Gl.buffer(GLES31.GL_SHADER_STORAGE_BUFFER, 128 * 8)
        hist = Gl.buffer(GLES31.GL_SHADER_STORAGE_BUFFER, HIST_BYTES)

        val maxBlock = IntArray(1).also { GLES20.glGetIntegerv(GLES31.GL_MAX_UNIFORM_BLOCK_SIZE, it, 0) }[0]
        if (maxBlock < 16384) throw GpuException("GPU uniform blocks are too small ($maxBlock bytes)")
        hiddenUbo = Gl.buffer(GLES30.GL_UNIFORM_BUFFER, 256 * 64)
        netUbo = Gl.buffer(GLES30.GL_UNIFORM_BUFFER, Agcm.NET_FLOATS * 4)
        for (p in listOf(lutProg, mainProg)) {
            val h = GLES30.glGetUniformBlockIndex(p, "Hidden")
            val n = GLES30.glGetUniformBlockIndex(p, "Net")
            if (h >= 0) GLES30.glUniformBlockBinding(p, h, 0)
            if (n >= 0) GLES30.glUniformBlockBinding(p, n, 1)
        }

        val lt = IntArray(1)
        GLES20.glGenTextures(1, lt, 0)
        lutTex = lt[0]
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glTexStorage3D(GLES30.GL_TEXTURE_3D, 1, GLES30.GL_RGBA16F, Shaders.LUT_SIZE, Shaders.LUT_SIZE, Shaders.LUT_SIZE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES20.GL_CLAMP_TO_EDGE)

        histStep = max(1, ceil(sqrt(outWidth.toDouble() * outHeight / HIST_TARGET_SAMPLES)).toInt())
        Gl.check("renderer setup")
    }

    /** Uploads a bitmap as the input frame (bitmap mode only). */
    fun upload(bitmap: Bitmap) {
        check(!external)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexture)
        GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, bitmap)
        Gl.check("upload")
    }

    /**
     * Runs the AI and the grade on the current input into the output texture, and measures it.
     * [texMatrix] is the SurfaceTexture transform, or null for a bitmap.
     */
    fun render(texMatrix: FloatArray?, look: Look): FrameStats {
        val m = texMatrix ?: IDENTITY
        // 1 + 2. Scene reading: condition image, then the condition network -> 6 numbers. For video it is
        // smoothed over time anyway, so every other frame is enough (halves the GPU -> CPU round trips).
        val previous = fea
        val f = if (previous != null && temporal && frame++ % CONDITION_EVERY != 0) previous else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, condFbo)
            GLES20.glViewport(0, 0, condW, condH)
            GLES20.glUseProgram(downProg)
            bindInput(downProg, m)
            GLES20.glUniform2f(loc(downProg, "uOffset"), 0.25f / condW, 0.25f / condH)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
            smooth(condition())
        }

        // 3. Bake network + look into the colour cube (only when the scene reading or the look changed),
        //    then one lookup per pixel.
        val key = f.toList() + listOf(look.exposure, look.highlights, look.vibrance, look.peakNits.toFloat())
        val last = lutKey
        if (last == null || key.indices.any { kotlin.math.abs(key[it] - last[it]) > LUT_EPSILON }) {
            if (useLut) buildLut(f, look) else uploadNetwork(f, look, mainProg)
            lutKey = key
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(mainProg)
        bindInput(mainProg, m)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, hiddenUbo)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 1, netUbo)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES20.glUniform1i(loc(mainProg, "uLut"), 1)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        Gl.check("render")

        // 4. HDR10+ statistics of what was actually produced
        return measure()
    }

    private fun buildLut(f: FloatArray, look: Look) {
        uploadNetwork(f, look, lutProg)
        GLES31.glBindImageTexture(0, lutTex, 0, true, 0, 0x88B9 /* GL_WRITE_ONLY */, GLES30.GL_RGBA16F)
        val groups = (Shaders.LUT_SIZE + Shaders.LUT_LOCAL - 1) / Shaders.LUT_LOCAL
        GLES31.glDispatchCompute(groups, groups, groups)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
        Gl.check("colour cube")
    }

    /** Folds the scene reading into the network weights and sets the look, for [prog]. */
    private fun uploadNetwork(f: FloatArray, look: Look, prog: Int) {
        val folded = agcm.fold(f)
        GLES20.glBindBuffer(GLES30.GL_UNIFORM_BUFFER, hiddenUbo)
        GLES20.glBufferSubData(GLES30.GL_UNIFORM_BUFFER, 0, folded.hidden.size * 4, fill(hiddenBytes, folded.hidden))
        GLES20.glBindBuffer(GLES30.GL_UNIFORM_BUFFER, netUbo)
        GLES20.glBufferSubData(GLES30.GL_UNIFORM_BUFFER, 0, folded.net.size * 4, fill(netBytes, folded.net))
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 0, hiddenUbo)
        GLES30.glBindBufferBase(GLES30.GL_UNIFORM_BUFFER, 1, netUbo)
        GLES20.glUseProgram(prog)
        val peak = look.peakNits.toFloat()
        GLES20.glUniform1f(loc(prog, "uGain"), 2.0.pow(look.exposure.toDouble()).toFloat())
        GLES20.glUniform1f(loc(prog, "uHighlights"), look.highlights)
        GLES20.glUniform1f(loc(prog, "uVibrance"), look.vibrance)
        GLES20.glUniform1f(loc(prog, "uPeak"), peak)
        GLES20.glUniform1f(loc(prog, "uKnee"), peak * KNEE)
    }

    /** Draws the finished frame onto the current window surface (the encoder input). */
    fun drawToSurface() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outWidth, outHeight)
        GLES20.glUseProgram(copyProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex)
        GLES20.glUniform1i(loc(copyProg, "uTex"), 0)
        GLES20.glUniformMatrix4fv(loc(copyProg, "uTexMatrix"), 1, false, IDENTITY, 0)
        GLES20.glUniform1i(loc(copyProg, "uFlipY"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
        Gl.check("draw to surface")
    }

    /** The finished frame as packed 2:10:10:10 PQ code values, top row first (bitmap mode). */
    fun readPq(): IntArray {
        val buf = ByteBuffer.allocateDirect(outWidth * outHeight * 4).order(ByteOrder.nativeOrder())
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
        GLES20.glReadPixels(0, 0, outWidth, outHeight, GLES20.GL_RGBA, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, buf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        Gl.check("read pixels")
        return IntArray(outWidth * outHeight).also { buf.asIntBuffer().get(it) }
    }

    /** The raw (unsmoothed) condition vector of the last frame, for tests. */
    var lastCondition: FloatArray = FloatArray(Agcm.COND)
        private set

    private fun condition(): FloatArray {
        var input = -1
        var output = actA
        for (layer in channels.indices) {
            val (conv, normName) = agcm.conditionLayers[layer]
            val cin = if (layer == 0) 3 else channels[layer - 1]
            val cout = channels[layer]
            val (iw, ih) = if (layer == 0) condW to condH else sizes[layer - 1]
            val (ow, oh) = sizes[layer]
            val prog = if (layer == 0) firstProg else convProg
            GLES20.glUseProgram(prog)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, weights)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 2, output)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, norm)
            if (layer == 0) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, condTex)
                GLES20.glUniform1i(loc(prog, "uTex"), 0)
            } else {
                GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, input)
            }
            GLES30.glUniform2i(loc(prog, "uIn"), iw, ih)
            GLES30.glUniform2i(loc(prog, "uOut"), ow, oh)
            GLES20.glUniform1i(loc(prog, "uCin"), cin)
            GLES20.glUniform1i(loc(prog, "uWOff"), offsets.getValue("$conv.weight"))
            GLES20.glUniform1i(loc(prog, "uBOff"), offsets.getValue("$conv.bias"))
            // Blocks 1-4 end in an instance norm; it's applied as the next layer reads its input.
            GLES20.glUniform1i(loc(prog, "uUseNorm"), if (layer > 0) 1 else 0)
            GLES31.glDispatchCompute((ow + Shaders.LOCAL - 1) / Shaders.LOCAL, (oh + Shaders.LOCAL - 1) / Shaders.LOCAL, cout)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)

            GLES20.glUseProgram(statsProg)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 0, weights)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 1, output)
            GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 3, norm)
            GLES20.glUniform1i(loc(statsProg, "uPlane"), ow * oh)
            if (normName != null) {
                GLES20.glUniform1i(loc(statsProg, "uMode"), 0)
                GLES20.glUniform1i(loc(statsProg, "uGOff"), offsets.getValue("$normName.weight"))
                GLES20.glUniform1i(loc(statsProg, "uBetaOff"), offsets.getValue("$normName.bias"))
            } else {
                GLES20.glUniform1i(loc(statsProg, "uMode"), 1)
                GLES20.glUniform1i(loc(statsProg, "uGOff"), 0)
                GLES20.glUniform1i(loc(statsProg, "uBetaOff"), 0)
            }
            GLES31.glDispatchCompute(cout, 1, 1)
            GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT or GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)

            input = output
            output = if (output == actA) actB else actA
        }
        Gl.check("condition network")
        // The last block's spatial means (128 floats) -> the 128 -> 6 head on the CPU.
        val means = FloatArray(128)
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, norm)
        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, 128 * 8, GLES30.GL_MAP_READ_BIT) as ByteBuffer
        val fb = mapped.order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until 128) means[i] = fb.get(i * 2)
        GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        return agcm.conditionHead(means).also { lastCondition = it }
    }

    /** Exponential smoothing; a big jump (a cut to another scene) is taken immediately. */
    private fun smooth(now: FloatArray): FloatArray {
        val prev = fea
        val next = if (!temporal || prev == null || now.indices.maxOf { kotlin.math.abs(now[it] - prev[it]) } > SCENE_CUT) {
            now.copyOf()
        } else {
            FloatArray(now.size) { prev[it] + (now[it] - prev[it]) * SMOOTHING }
        }
        fea = next
        return next
    }

    private fun measure(): FrameStats {
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, hist)
        GLES20.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, HIST_BYTES, ZEROS.position(0))
        GLES20.glUseProgram(histProg)
        GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, 4, hist)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex)
        GLES20.glUniform1i(loc(histProg, "uTex"), 0)
        GLES30.glUniform2i(loc(histProg, "uSize"), outWidth, outHeight)
        GLES20.glUniform1i(loc(histProg, "uStep"), histStep)
        val gx = (outWidth + histStep - 1) / histStep
        val gy = (outHeight + histStep - 1) / histStep
        GLES31.glDispatchCompute((gx + 15) / 16, (gy + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT)
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, hist)
        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, HIST_BYTES, GLES30.GL_MAP_READ_BIT) as ByteBuffer
        val ib = mapped.order(ByteOrder.nativeOrder()).asIntBuffer()
        val maxCode = IntArray(3) { ib.get(it) }
        val histogram = IntArray(Shaders.HIST_BINS) { ib.get(4 + it) }
        GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
        Gl.check("histogram")
        return FrameStats(maxCode, histogram)
    }

    private fun bindInput(prog: Int, m: FloatArray) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, inputTexture)
        GLES20.glUniform1i(loc(prog, "uTex"), 0)
        GLES20.glUniformMatrix4fv(loc(prog, "uTexMatrix"), 1, false, m, 0)
        GLES20.glUniform1i(loc(prog, "uFlipY"), 0)
    }

    private val locations = HashMap<Long, Int>()
    private fun loc(prog: Int, name: String): Int =
        locations.getOrPut((prog.toLong() shl 32) xor name.hashCode().toLong()) { GLES20.glGetUniformLocation(prog, name) }

    fun release() {
        GLES20.glDeleteProgram(downProg); GLES20.glDeleteProgram(mainProg); GLES20.glDeleteProgram(lutProg); GLES20.glDeleteTextures(1, intArrayOf(lutTex), 0); GLES20.glDeleteProgram(copyProg)
        GLES20.glDeleteProgram(firstProg); GLES20.glDeleteProgram(convProg); GLES20.glDeleteProgram(statsProg); GLES20.glDeleteProgram(histProg)
        GLES20.glDeleteTextures(3, intArrayOf(inputTexture, condTex, outTex), 0)
        GLES20.glDeleteFramebuffers(2, intArrayOf(condFbo, outFbo), 0)
        GLES20.glDeleteBuffers(7, intArrayOf(weights, actA, actB, norm, hist, hiddenUbo, netUbo), 0)
    }

    private companion object {
        // 4K and 1080p read the scene at the same size; the global statistics barely change and it's 4x cheaper.
        const val MAX_COND = 480.0
        const val MIN_COND = 48.0
        const val KNEE = 0.7f
        const val SCENE_CUT = 0.03f
        /** Smaller changes of the smoothed scene reading than this keep the current colour cube. */
        const val LUT_EPSILON = 5e-4f
        const val CONDITION_EVERY = 2
        const val SMOOTHING = 0.15f
        const val HIST_TARGET_SAMPLES = 260_000.0
        const val HIST_BYTES = (4 + Shaders.HIST_BINS) * 4
        val ZEROS: ByteBuffer = ByteBuffer.allocateDirect(HIST_BYTES)
        val IDENTITY = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

        fun floats(a: FloatArray): ByteBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).also { it.asFloatBuffer().put(a) }
    }
}

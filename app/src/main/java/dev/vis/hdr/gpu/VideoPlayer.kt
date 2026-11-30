package dev.vis.hdr.gpu

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import dev.vis.hdr.video.Hdr10PlusFrame
import dev.vis.hdr.video.Look
import dev.vis.hdr.video.Pq
import dev.vis.hdr.video.VideoInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A hardware decoder feeding a SurfaceTexture, shared by the live player and the frame grabber. */
/** Decoders to try for [format], most likely to work first: the platform's pick, then hardware, then software. */
internal fun decoderCandidates(format: MediaFormat): List<String> {
    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
    val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
    val loose = MediaFormat.createVideoFormat(mime, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT))
    val firsts = listOfNotNull(
        runCatching { list.findDecoderForFormat(MediaFormat(format).apply { removeKey(MediaFormat.KEY_FRAME_RATE) }) }.getOrNull(),
        runCatching { list.findDecoderForFormat(loose) }.getOrNull(),
    )
    val all = list.codecInfos.filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }
        .sortedByDescending { it.isHardwareAccelerated }.map { it.name }
    return (firsts + all).distinct()
}

internal class FrameDecoder(context: Context, uri: Uri, texture: Int, decoderName: String? = null) {
    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val thread = HandlerThread("hdr-player-frames").apply { start() }
    private val lock = Object()
    private var ready = false
    val surfaceTexture = SurfaceTexture(texture)
    private val surface: Surface
    private val info = MediaCodec.BufferInfo()
    val name: String
    val format: MediaFormat
    private var inputDone = false
    var ended = false
        private set

    init {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
        extractor.selectTrack(track)
        format = extractor.getTrackFormat(track)
        surfaceTexture.setOnFrameAvailableListener({ synchronized(lock) { ready = true; lock.notifyAll() } }, Handler(thread.looper))
        surface = Surface(surfaceTexture)
        val name = decoderName ?: decoderCandidates(format).firstOrNull() ?: throw IllegalStateException("No decoder for this video")
        this.name = name
        codec = MediaCodec.createByCodecName(name)
        // HDR sources: ask the decoder to tone-map to SDR so the original shows correctly (Android 12+, where supported).
        val config = MediaFormat(format).apply { setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO) }
        try {
            codec.configure(config, surface, null, 0)
        } catch (e: Exception) {
            // Decoders that don't know the tone-mapping request reject it; decode as-is then.
            codec.reset()
            codec.configure(format, surface, null, 0)
        }
        codec.start()
    }

    fun seek(us: Long, mode: Int = MediaExtractor.SEEK_TO_PREVIOUS_SYNC) {
        extractor.seekTo(us, mode)
        try {
            codec.flush()
        } catch (e: IllegalStateException) {
            // The codec died or the system reclaimed it; the caller moves on to another decoder.
            Log.w("FrameDecoder", "$name can't seek", e)
            failed = true
        }
        inputDone = false
        ended = false
    }

    /**
     * Decodes until a frame at or after [minUs] is on the SurfaceTexture. Returns its time, or -1 at the end.
     * Earlier frames (after a seek) are dropped without rendering.
     */
    fun next(minUs: Long = Long.MIN_VALUE, stop: () -> Boolean = { false }): Long = try {
        nextFrame(minUs, stop)
    } catch (e: MediaCodec.CodecException) {
        Log.w("FrameDecoder", "$name failed", e)
        failed = true
        -1
    } catch (e: IllegalStateException) {
        Log.w("FrameDecoder", "$name failed", e)
        failed = true
        -1
    }

    /** The decoder errored (e.g. a hardware decoder that can't do 10-bit); try another one. */
    var failed = false
        private set

    private fun nextFrame(minUs: Long, stop: () -> Boolean): Long {
        var idle = 0
        while (!stop()) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(2_000)
                if (i >= 0) {
                    val n = extractor.readSampleData(codec.getInputBuffer(i)!!, 0)
                    if (n < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 2_000)
            if (o < 0) {
                // Nothing for ~3 s with input exhausted or a broken decoder: give up on this one.
                if (++idle > 700) { failed = true; return -1 }
                continue
            }
            idle = 0
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            val show = (info.size > 0 || !eos) && info.presentationTimeUs >= minUs
            codec.releaseOutputBuffer(o, show)
            if (show) {
                synchronized(lock) {
                    val deadline = SystemClock.elapsedRealtime() + 2_000
                    while (!ready) {
                        val left = deadline - SystemClock.elapsedRealtime()
                        if (left <= 0) return -1
                        lock.wait(left)
                    }
                    ready = false
                }
                surfaceTexture.updateTexImage()
                return info.presentationTimeUs
            }
            if (eos) { ended = true; return -1 }
        }
        return -1
    }

    fun release() {
        runCatching { codec.stop() }; runCatching { codec.release() }
        runCatching { extractor.release() }
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
        thread.quitSafely()
    }
}

internal fun oesTexture(): Int {
    val t = IntArray(1)
    GLES20.glGenTextures(1, t, 0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    return t[0]
}

/**
 * Plays a video through the whole AI pipeline in real time onto a SurfaceView, original and HDR side by side.
 * On HDR screens it draws onto a BT.2020 PQ surface, so the right side is real HDR.
 */
class VideoPlayer(private val context: Context, private val info: VideoInfo) {
    @Volatile var look: Look? = null
    @Volatile var split = 0.5f
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile var positionUs = 0L
        private set

    class Style(val radiusPx: Float, val background: Int, val hdrScreen: Boolean)

    /** Starts playing from [fromUs] onto [surface]. Callbacks run on the player thread. */
    fun start(
        surface: Surface,
        width: Int,
        height: Int,
        fromUs: Long,
        style: Style,
        onFrame: (positionUs: Long, meta: Hdr10PlusFrame) -> Unit,
        onEnd: () -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        running = true
        positionUs = fromUs
        thread = Thread({
            try {
                play(surface, width, height, fromUs, style, onFrame, onEnd)
            } catch (t: Throwable) {
                Log.e("VideoPlayer", "Playback failed", t)
                if (running) onError(t.message ?: "Playback failed")
            }
        }, "hdr-player").apply { start() }
    }

    /** Where the next [start] begins (ignored while playing). */
    fun resumeFrom(us: Long) { if (thread == null) positionUs = us }

    /** Stops and waits for the player thread; returns where it stopped. */
    fun stop(): Long {
        running = false
        thread?.join(3_000)
        thread = null
        return positionUs
    }

    private fun play(
        surface: Surface, width: Int, height: Int, fromUs: Long, style: Style,
        onFrame: (Long, Hdr10PlusFrame) -> Unit, onEnd: () -> Unit,
    ) {
        // Real HDR output when the screen is HDR and the driver can tag a window as BT.2020 PQ.
        var pq = false
        var egl: Egl? = null
        var eglSurface: android.opengl.EGLSurface? = null
        if (style.hdrScreen) {
            runCatching {
                val e = Egl(tenBit = true)
                if (!e.hasPqColorspace) { e.release(); error("no PQ") }
                eglSurface = e.createPqWindowSurface(surface)
                egl = e
                pq = true
            }
        }
        if (egl == null) {
            val e = Egl(tenBit = false)
            eglSurface = e.createWindowSurface(surface)
            egl = e
        }
        val gl = egl!!
        val win = eglSurface!!
        gl.makeCurrent(win)
        val agcm = Models.agcm(context)
        // The network runs on a preview-sized frame (at most 1280 px) so playback keeps up.
        val scale = min(1f, 1280f / max(info.width, info.height))
        val renderer = HdrRenderer(
            agcm, external = true, info.width, info.height,
            max(2, (info.width * scale).roundToInt()), max(2, (info.height * scale).roundToInt()), temporal = true,
        )
        val display = Gl.program(Shaders.vertex, Shaders.display)
        var decoder: FrameDecoder? = null
        var first = -1L
        for (name in candidatesFor(context, info.uri)) {
            val d = runCatching { FrameDecoder(context, info.uri, renderer.inputTexture, name) }.getOrNull() ?: continue
            if (fromUs > 0) d.seek(fromUs)
            first = d.next(fromUs) { !running }
            if (first >= 0) { decoder = d; break }
            d.release()
            if (!running) break
        }
        if (decoder == null) {
            renderer.release()
            runCatching { gl.destroySurface(win) }
            gl.release()
            if (running) error("No decoder on this phone can play this video")
            return
        }
        val m = FloatArray(16)
        val identity = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
        fun loc(n: String) = GLES20.glGetUniformLocation(display, n)
        try {
            var startWall = -1L
            var startPts = 0L
            var lastReport = 0L
            while (running) {
                val pts = if (first >= 0) first.also { first = -1 } else decoder.next { !running }
                if (pts < 0) {
                    if (running && decoder.ended) { positionUs = 0; onEnd() }
                    break
                }
                decoder.surfaceTexture.getTransformMatrix(m)
                val l = look ?: break
                val stats = renderer.render(m, l)
                val meta = Hdr10PlusFrame.from(stats)

                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, width, height)
                GLES20.glUseProgram(display)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, renderer.inputTexture)
                GLES20.glUniform1i(loc("uSrc"), 0)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, renderer.outputTexture)
                GLES20.glUniform1i(loc("uHdr"), 1)
                GLES20.glUniformMatrix4fv(loc("uSrcMatrix"), 1, false, m, 0)
                GLES20.glUniformMatrix4fv(loc("uTexMatrix"), 1, false, identity, 0)
                GLES20.glUniform1i(loc("uFlipY"), 0)
                GLES20.glUniform1f(loc("uSplit"), split)
                GLES20.glUniform1i(loc("uPqOut"), if (pq) 1 else 0)
                GLES20.glUniform1f(loc("uWhite"), (meta.peakNits / PreviewEngine.SDR_WHITE_NITS).toFloat().coerceAtLeast(1.01f))
                GLES20.glUniform1i(loc("uRotation"), ((info.rotation % 360 + 360) % 360) / 90)
                GLES20.glUniform2f(loc("uSize"), width.toFloat(), height.toFloat())
                GLES20.glUniform1f(loc("uRadius"), style.radiusPx)
                val bg = style.background
                GLES20.glUniform3f(loc("uBackground"), ((bg shr 16) and 0xFF) / 255f, ((bg shr 8) and 0xFF) / 255f, (bg and 0xFF) / 255f)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)

                // Keep the video's own timing; if the GPU is slower, play slower rather than skip.
                val now = SystemClock.elapsedRealtime()
                if (startWall < 0) { startWall = now; startPts = pts }
                val due = startWall + (pts - startPts) / 1000
                if (due > now) Thread.sleep(due - now) else if (now - due > 250) { startWall = now; startPts = pts }
                gl.swap(win, System.nanoTime())
                positionUs = pts
                if (now - lastReport > 200) { lastReport = now; onFrame(pts, meta) }
            }
        } finally {
            decoder.release()
            renderer.release()
            GLES20.glDeleteProgram(display)
            runCatching { gl.destroySurface(win) }
            gl.release()
        }
    }
}

internal fun candidatesFor(context: Context, uri: Uri): List<String> {
    val ex = MediaExtractor()
    return try {
        ex.setDataSource(context, uri, null)
        val t = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
        decoderCandidates(ex.getTrackFormat(t))
    } finally {
        ex.release()
    }
}

/** Still frames straight from a video decoder, for videos the system frame grabber can't read. */
object FrameGrabber {
    fun grab(context: Context, info: VideoInfo, us: Long, maxSize: Int): Bitmap? = runCatching {
        val egl = Egl(tenBit = false)
        try {
            val tex = oesTexture()
            var decoder: FrameDecoder? = null
            var pts = -1L
            for (name in candidatesFor(context, info.uri)) {
                val d = runCatching { FrameDecoder(context, info.uri, tex, name) }.getOrNull() ?: continue
                d.seek(us)
                pts = d.next(us)
                if (pts < 0 && !d.failed) { d.seek(0); pts = d.next() }
                if (pts >= 0) { decoder = d; break }
                d.release()
            }
            if (decoder == null) return@runCatching null
            try {
                val m = FloatArray(16).also { decoder.surfaceTexture.getTransformMatrix(it) }
                val scale = min(1f, maxSize.toFloat() / max(info.width, info.height))
                val w = max(2, (info.width * scale).roundToInt())
                val h = max(2, (info.height * scale).roundToInt())
                val out = Gl.texture2D(GLES30.GL_RGBA8, w, h, GLES20.GL_LINEAR)
                val fbo = Gl.framebuffer(out)
                val prog = Gl.program(Shaders.vertex, Shaders.grab)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                GLES20.glViewport(0, 0, w, h)
                GLES20.glUseProgram(prog)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
                GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexMatrix"), 1, false, m, 0)
                // Render top row first so the read-back rows come out top-down.
                GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uFlipY"), 1)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
                val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                GLES20.glDeleteProgram(prog)
                GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                GLES20.glDeleteTextures(2, intArrayOf(out, tex), 0)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { buf.position(0); copyPixelsFromBuffer(buf) }
                if (info.rotation % 360 == 0) bmp
                else Bitmap.createBitmap(bmp, 0, 0, w, h, android.graphics.Matrix().apply { postRotate(info.rotation.toFloat()) }, true)
            } finally {
                decoder.release()
            }
        } finally {
            egl.release()
        }
    }.onFailure { Log.w("FrameGrabber", "Couldn't grab a frame", it) }.getOrNull()

    /**
     * Last resort: decode to a CPU buffer (8-bit YUV or 10-bit P010) and convert it ourselves, tone-mapping
     * PQ / HLG HDR down to sRGB. Doesn't depend on the decoder being able to draw onto a Surface.
     */
    fun grabCpu(context: Context, info: VideoInfo, us: Long, maxSize: Int): Bitmap? {
        for (name in runCatching { candidatesFor(context, info.uri) }.getOrDefault(emptyList())) {
            val bmp = runCatching { grabCpuWith(context, info, us, maxSize, name) }
                .onFailure { Log.w("FrameGrabber", "$name couldn't decode to memory", it) }.getOrNull()
            if (bmp != null) return bmp
        }
        return null
    }

    private fun grabCpuWith(context: Context, info: VideoInfo, us: Long, maxSize: Int, name: String): Bitmap? {
        val ex = MediaExtractor()
        val codec = MediaCodec.createByCodecName(name)
        try {
            ex.setDataSource(context, info.uri, null)
            val track = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            codec.configure(format, null, null, 0)
            codec.start()
            ex.seekTo(us, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val bi = MediaCodec.BufferInfo()
            var inputDone = false
            val deadline = SystemClock.elapsedRealtime() + 6_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(bi, 5_000)
                if (o < 0) continue
                val eos = bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (bi.size > 0 && (bi.presentationTimeUs >= us || eos || inputDone)) {
                    val image = codec.getOutputImage(o)
                    val bmp = image?.use { toBitmap(it, codec.outputFormat, maxSize) }
                    codec.releaseOutputBuffer(o, false)
                    if (bmp == null) return null
                    return if (info.rotation % 360 == 0) bmp
                    else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, android.graphics.Matrix().apply { postRotate(info.rotation.toFloat()) }, true)
                }
                codec.releaseOutputBuffer(o, false)
                if (eos) return null
            }
            return null
        } finally {
            runCatching { codec.stop() }
            codec.release()
            ex.release()
        }
    }

    private fun toBitmap(image: android.media.Image, format: MediaFormat, maxSize: Int): Bitmap {
        val crop = image.cropRect
        val w0 = crop.width()
        val h0 = crop.height()
        val step = max(1, (max(w0, h0) + maxSize - 1) / maxSize)
        val w = w0 / step
        val h = h0 / step
        val planes = image.planes
        val yP = planes[0]
        val uP = planes[1]
        val vP = planes[2]
        val tenBit = image.format == android.graphics.ImageFormat.YCBCR_P010 || (yP.pixelStride == 2 && uP.pixelStride >= 2 && image.format != android.graphics.ImageFormat.YUV_420_888)
        val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else 0
        val bt2020 = format.containsKey(MediaFormat.KEY_COLOR_STANDARD) && format.getInteger(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT2020
        val full = format.containsKey(MediaFormat.KEY_COLOR_RANGE) && format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
        // Y'CbCr -> R'G'B' coefficients (BT.2020 or BT.709)
        val kr = if (bt2020) 0.2627f else 0.2126f
        val kb = if (bt2020) 0.0593f else 0.0722f
        val kg = 1f - kr - kb
        fun sample(p: android.media.Image.Plane, x: Int, yy: Int): Float {
            val b = p.buffer
            val idx = yy * p.rowStride + x * p.pixelStride
            return if (tenBit) (((b.get(idx + 1).toInt() and 0xFF) shl 8) or (b.get(idx).toInt() and 0xFF)) / 65535f
            else (b.get(idx).toInt() and 0xFF) / 255f
        }
        val pq = transfer == MediaFormat.COLOR_TRANSFER_ST2084
        val hdr = pq || transfer == MediaFormat.COLOR_TRANSFER_HLG
        fun lin(e: Float): Float = if (pq) Pq.toNits(e.toDouble()).toFloat() else {
            val c = e.coerceIn(0f, 1f)
            (if (c <= 0.5f) c * c / 3f else ((kotlin.math.exp((c - 0.55991073f) / 0.17883277f) + 0.28466892f) / 12f)) * 1000f
        }
        fun enc(c: Float): Float = if (c <= 0.0031308f) c * 12.92f else 1.055f * Math.pow(c.toDouble(), 1 / 2.4).toFloat() - 0.055f
        val out = IntArray(w * h)
        for (j in 0 until h) for (i in 0 until w) {
            val sx = crop.left + i * step
            val sy = crop.top + j * step
            var yv = sample(yP, sx, sy)
            var cb = sample(uP, sx / 2, sy / 2) - 0.5f
            var cr = sample(vP, sx / 2, sy / 2) - 0.5f
            if (!full) {
                yv = (yv - 16f / 255f) * 255f / 219f
                cb *= 255f / 224f
                cr *= 255f / 224f
            }
            var r = yv + 2f * (1f - kr) * cr
            var b = yv + 2f * (1f - kb) * cb
            var g = (yv - kr * r - kb * b) / kg
            if (hdr) {
                // To linear nits, BT.2020 -> BT.709, Reinhard into SDR (white ~ 1000 nits), then sRGB.
                val lr = lin(r) / 203f
                val lg = lin(g) / 203f
                val lb = lin(b) / 203f
                val r7 = 1.6605f * lr - 0.5876f * lg - 0.0728f * lb
                val g7 = -0.1246f * lr + 1.1329f * lg - 0.0083f * lb
                val b7 = -0.0182f * lr - 0.1006f * lg + 1.1187f * lb
                val m = max(max(r7, g7), max(b7, 1e-6f))
                val k = (1f + m / 24f) / (1f + m)
                r = enc(max(0f, r7 * k))
                g = enc(max(0f, g7 * k))
                b = enc(max(0f, b7 * k))
            }
            out[j * w + i] = (0xFF shl 24) or ((r.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16) or
                ((g.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 8) or (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }
}

package dev.vis.hdr.video

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.Surface
import dev.vis.hdr.ai.Agcm
import dev.vis.hdr.gpu.Egl
import dev.vis.hdr.gpu.HdrRenderer
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.roundToInt

class ConvertRequest(
    val input: Uri,
    val displayName: String,
    val look: Look,
    val quality: Quality,
    val keepAudio: Boolean,
    /** A photo (Ultra HDR JPEG out) rather than a video. */
    val isImage: Boolean = false,
    /** Debug builds only (README screenshots on emulators): 8-bit pipeline test instead of HDR10. */
    val pipelineTest: Boolean = false,
)

class ConvertProgress(val fraction: Float, val framesDone: Int, val fps: Float, val etaMs: Long?)

class ConvertResult(
    val output: Uri,
    val displayName: String,
    val frames: Int,
    val width: Int,
    val height: Int,
    val peakNits: Int,
    val encoder: String,
    val gpu: String,
    val audioCopied: Boolean,
    val elapsedMs: Long,
)

class ConvertException(message: String, cause: Throwable? = null) : Exception(message, cause)
class CancelledException : Exception("Cancelled")

/**
 * SDR video -> HDR10+ MP4.
 *
 * Decoder -> SurfaceTexture -> [HdrRenderer] (AI + grade + metadata measurement, on the GPU) ->
 * 10-bit EGL surface tagged BT.2020 PQ -> HEVC Main10 encoder -> HDR10+ SEI written into every frame ->
 * MP4 with the original audio copied over untouched.
 */
class Converter(
    private val context: Context,
    private val agcm: Agcm,
    private val request: ConvertRequest,
    private val onProgress: (ConvertProgress) -> Unit,
    /**
     * Tests only: 8-bit HEVC and a plain EGL surface, for emulators that have neither a 10-bit encoder nor
     * BT.2020 PQ surfaces. Exercises the whole decode -> GPU -> encode -> HDR10+ SEI -> mux loop; not HDR.
     */
    private val pipelineTest: Boolean = false,
) {
    @Volatile private var cancelled = false
    @Volatile private var drainError: Throwable? = null

    fun cancel() { cancelled = true }

    fun run(): ConvertResult {
        val started = SystemClock.elapsedRealtime()
        val info = VideoProbe.probe(context, request.input)
        if (info.isHdr) throw ConvertException("This video is already HDR")
        val enc = (if (pipelineTest) Encoders.pickAny() else Encoders.pick()) ?: throw ConvertException("This phone has no 10-bit HEVC encoder, which HDR10+ needs")
        val (outW, outH) = enc.fit(info.width, info.height)
        val peak = request.look.peakNits

        val outName = request.displayName.substringBeforeLast('.').take(80) + "_HDR10+.mp4"
        val outUri = createOutput(outName)
        var success = false

        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var egl: Egl? = null
        var renderer: HdrRenderer? = null
        var surfaceTexture: SurfaceTexture? = null
        var decoderSurface: Surface? = null
        var encoderSurface: Surface? = null
        var muxer: MediaMuxer? = null
        val frameThread = HandlerThread("hdr-frames").apply { start() }
        var audio: AudioCopier? = null
        var drainThread: Thread? = null
        try {
            extractor.setDataSource(context, request.input, null)
            val videoTrack = (0 until extractor.trackCount).first { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/") }
            extractor.selectTrack(videoTrack)
            val inFormat = extractor.getTrackFormat(videoTrack)

            // GPU first: measure the result on frames from across the video, so the HDR10 metadata states the
            // real brightest pixel (MaxCLL) and brightest frame average (MaxFALL). Players and TVs use these to
            // decide how hard to drive the screen; "unknown" makes some of them hold back.
            egl = Egl(tenBit = !pipelineTest, lowPriority = true)
            renderer = HdrRenderer(agcm, external = true, info.width, info.height, outW, outH, temporal = true)
            val light = measure(renderer, info)
            renderer.resetTemporal()
            onProgress(ConvertProgress(0f, 0, 0f, null))

            // Encoder: HEVC Main10, BT.2020 / PQ / limited range, with HDR10 static info.
            val fps = info.frameRate
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_PROFILE, enc.profile)
                val bitrate = (request.quality.bitsPerPixel * outW * outH * fps).roundToInt()
                setInteger(MediaFormat.KEY_BIT_RATE, enc.video.bitrateRange.clamp(bitrate))
                if (enc.supportsVbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setFloat(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 1) // not real time: as fast as possible, never drop
                setColor(this, peak, light.first, light.second)
            }
            encoder = MediaCodec.createByCodecName(enc.name)
            try {
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e: Exception) {
                throw ConvertException("The HEVC encoder (${enc.name}) rejected 10-bit HDR at ${outW}x$outH", e)
            }
            encoderSurface = encoder.createInputSurface()
            encoder.start()

            // GPU: 10-bit window surface on the encoder input, tagged BT.2020 PQ.
            val eglSurface = if (pipelineTest) egl.createWindowSurface(encoderSurface) else egl.createPqWindowSurface(encoderSurface)
            egl.makeCurrent(eglSurface)
            val gpuName = egl.renderer

            val frameLock = Object()
            var frameReady = false
            surfaceTexture = SurfaceTexture(renderer.inputTexture).apply {
                setDefaultBufferSize(info.width, info.height)
                setOnFrameAvailableListener({ synchronized(frameLock) { frameReady = true; frameLock.notifyAll() } }, Handler(frameThread.looper))
            }
            decoderSurface = Surface(surfaceTexture)

            val decFormat = MediaFormat(inFormat).apply {
                setInteger(MediaFormat.KEY_PRIORITY, 1)
                setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0)
            }
            val decName = dev.vis.hdr.gpu.decoderCandidates(inFormat).firstOrNull()
                ?: throw ConvertException("This phone can't decode ${info.codecLabel} video")
            decoder = MediaCodec.createByCodecName(decName)
            decoder.configure(decFormat, decoderSurface, null, 0)
            decoder.start()

            val fd = context.contentResolver.openFileDescriptor(outUri, "rw") ?: throw ConvertException("Couldn't create the output file")
            muxer = fd.use { MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4) }
            muxer.setOrientationHint(info.rotation)
            if (request.keepAudio && info.audioMime != null) audio = AudioCopier(context, request.input)

            // Encoder output runs on its own thread so a full encoder never blocks the GPU loop.
            val metadata = ConcurrentHashMap<Long, Hdr10PlusFrame>()
            val drain = EncoderDrain(encoder, muxer, metadata, audio, peak, light.first, light.second)
            drainThread = Thread({
                try { drain.run { cancelled || drainError != null } } catch (t: Throwable) { drainError = t }
            }, "hdr-encoder").apply { start() }

            val decInfo = MediaCodec.BufferInfo()
            val texMatrix = FloatArray(16)
            var inputDone = false
            var decodeDone = false
            var frames = 0
            var firstPts = -1L
            val duration = max(1L, info.durationUs)
            val loopStart = SystemClock.elapsedRealtime()
            var lastReport = 0L
            while (!decodeDone) {
                if (cancelled) throw CancelledException()
                drainError?.let { throw ConvertException("Encoding failed: ${it.message}", it) }
                if (!inputDone) {
                    val ii = decoder.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val buf = decoder.getInputBuffer(ii)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            decoder.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(ii, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val oi = decoder.dequeueOutputBuffer(decInfo, 5_000)
                if (oi < 0) continue
                val eos = decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val render = decInfo.size > 0 || !eos
                decoder.releaseOutputBuffer(oi, render)
                if (render) {
                    synchronized(frameLock) {
                        val deadline = SystemClock.elapsedRealtime() + 5_000
                        while (!frameReady) {
                            val left = deadline - SystemClock.elapsedRealtime()
                            if (left <= 0) throw ConvertException("The video decoder stopped sending frames")
                            frameLock.wait(left)
                        }
                        frameReady = false
                    }
                    surfaceTexture.updateTexImage()
                    surfaceTexture.getTransformMatrix(texMatrix)
                    val pts = decInfo.presentationTimeUs
                    if (firstPts < 0) firstPts = pts
                    val stats = renderer.render(texMatrix, request.look)
                    metadata[pts] = Hdr10PlusFrame.from(stats)
                    renderer.drawToSurface()
                    egl.swap(eglSurface, pts * 1000)
                    frames++

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReport > 250) {
                        lastReport = now
                        val frac = ((pts - firstPts).toFloat() / duration).coerceIn(0f, 1f)
                        val elapsed = now - loopStart
                        val fpsNow = frames * 1000f / max(1L, elapsed)
                        val eta = if (frac > 0.02f) (elapsed / frac * (1 - frac)).toLong() else null
                        onProgress(ConvertProgress(frac, frames, fpsNow, eta))
                    }
                }
                if (eos) {
                    encoder.signalEndOfInputStream()
                    decodeDone = true
                }
            }
            drainThread.join()
            drainError?.let { throw ConvertException("Encoding failed: ${it.message}", it) }
            if (cancelled) throw CancelledException()
            if (drain.written == 0) throw ConvertException("The encoder produced no frames")
            audio?.finish(muxer, drain.audioTrack)
            muxer.stop()
            muxer.release()
            muxer = null
            finishOutput(outUri)
            success = true
            onProgress(ConvertProgress(1f, frames, 0f, 0))
            return ConvertResult(
                output = outUri, displayName = outName, frames = frames, width = outW, height = outH,
                peakNits = drain.peakNits.roundToInt(), encoder = enc.name, gpu = gpuName,
                audioCopied = drain.audioTrack >= 0, elapsedMs = SystemClock.elapsedRealtime() - started,
            )
        } finally {
            if (!success) {
                cancelled = true // stops the encoder thread before its codec goes away
                runCatching { drainThread?.join(3_000) }
            }
            runCatching { decoder?.stop() }; runCatching { decoder?.release() }
            runCatching { encoder?.stop() }; runCatching { encoder?.release() }
            runCatching { muxer?.release() }
            runCatching { audio?.release() }
            runCatching { extractor.release() }
            runCatching { renderer?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { decoderSurface?.release() }
            runCatching { egl?.release() }
            runCatching { encoderSurface?.release() }
            frameThread.quitSafely()
            if (!success) runCatching { context.contentResolver.delete(outUri, null, null) }
        }
    }

    /**
     * Runs the AI on up to [SAMPLES] frames spread over the video and returns (MaxCLL, MaxFALL) in nits:
     * the brightest pixel and the brightest frame average (of max(R,G,B)), as CTA-861.3 defines them.
     */
    private fun measure(renderer: HdrRenderer, info: VideoInfo): Pair<Int, Int> {
        val peak = request.look.peakNits
        val fallback = peak to peak / 4
        var maxCll = 0.0
        var maxFall = 0.0
        val m = FloatArray(16)
        val n = if (info.durationUs > 0) SAMPLES else 1
        var i = 0
        // Optional: a decoder that errors or gets reclaimed by the system just moves us to the next one, and if
        // none works the conversion goes ahead with conservative values rather than failing.
        val candidates = runCatching { dev.vis.hdr.gpu.candidatesFor(context, request.input) }.getOrDefault(emptyList())
        for (name in candidates) {
            if (i >= n) break
            val decoder = try {
                dev.vis.hdr.gpu.FrameDecoder(context, request.input, renderer.inputTexture, name)
            } catch (e: Exception) {
                Log.w(TAG, "Light-level pass: $name unavailable", e)
                continue
            }
            try {
                while (i < n) {
                    if (cancelled) throw CancelledException()
                    val at = info.durationUs * (2 * i + 1) / (2 * n)
                    // The nearest keyframe is plenty for measuring brightness and needs only one frame decoded.
                    decoder.seek(at, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                    if (decoder.failed) break
                    val pts = decoder.next { cancelled }
                    if (decoder.failed) break
                    i++
                    if (pts < 0) continue
                    decoder.surfaceTexture.getTransformMatrix(m)
                    val f = Hdr10PlusFrame.from(renderer.render(m, request.look))
                    maxCll = max(maxCll, f.peakNits)
                    maxFall = max(maxFall, f.averageMaxRgb / 10.0)
                }
            } catch (e: CancelledException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Light-level pass: $name failed", e)
            } finally {
                decoder.release()
            }
        }
        if (maxCll <= 0) return fallback
        val cll = maxCll.roundToInt().coerceIn(1, peak)
        return cll to maxFall.roundToInt().coerceIn(1, cll)
    }

    private fun createOutput(name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, OUTPUT_DIR)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw ConvertException("Couldn't create a file in Movies")
    }

    private fun finishOutput(uri: Uri) {
        context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
    }

    companion object {
        const val OUTPUT_DIR = "Movies/HDRify"
        private const val SAMPLES = 12
        private const val TAG = "Converter"

        fun setColor(f: MediaFormat, peak: Int, maxCll: Int, maxFall: Int) {
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084)
            f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            f.setByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO, ByteBuffer.wrap(HevcSei.staticInfoForMediaFormat(peak, maxCll, maxFall)))
        }
    }

    /** Pulls encoded frames, adds the HDR10+ SEI for each, and writes them (with audio interleaved). */
    private class EncoderDrain(
        private val encoder: MediaCodec,
        private val muxer: MediaMuxer,
        private val metadata: ConcurrentHashMap<Long, Hdr10PlusFrame>,
        private val audio: AudioCopier?,
        private val peak: Int,
        private val maxCll: Int,
        private val maxFall: Int,
    ) {
        var written = 0
        var audioTrack = -1
        var peakNits = 0.0
        private var videoTrack = -1
        private var last: Hdr10PlusFrame? = null

        fun run(stop: () -> Boolean) {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val idx = encoder.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (stop()) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = encoder.outputFormat
                        // Make sure the MP4 'colr' box says BT.2020 PQ even if the encoder left it out.
                        if (!f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) setColor(f, peak, maxCll, maxFall)
                        videoTrack = muxer.addTrack(f)
                        audioTrack = audio?.addTrack(muxer) ?: -1
                        muxer.start()
                    }
                    idx >= 0 -> {
                        val buf = encoder.getOutputBuffer(idx)!!
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) {
                            check(videoTrack >= 0) { "Encoder sent frames before its format" }
                            val au = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(au)
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val meta = metadata.remove(info.presentationTimeUs) ?: last
                            var sei = meta?.let { HevcSei.hdr10Plus(it) } ?: ByteArray(0)
                            meta?.let { last = it; peakNits = max(peakNits, it.peakNits) }
                            if (key) {
                                // Every keyframe carries HDR10 static info so players can start anywhere.
                                val nals = NalInjector.split(au)
                                val present = NalInjector.seiTypes(au, nals)
                                if (137 !in present || 144 !in present) sei = HevcSei.staticInfo(peak, maxCll, maxFall) + sei
                            }
                            val out = if (sei.isEmpty()) au else NalInjector.inject(au, au.size, sei)
                            audio?.writeUntil(muxer, audioTrack, info.presentationTimeUs)
                            val outInfo = MediaCodec.BufferInfo().apply { set(0, out.size, info.presentationTimeUs, info.flags) }
                            muxer.writeSampleData(videoTrack, ByteBuffer.wrap(out), outInfo)
                            written++
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }
    }

    /** Copies the source audio track as-is (no re-encode). Formats MP4 can't hold are skipped. */
    private class AudioCopier(context: Context, uri: Uri) {
        private val ex = MediaExtractor()
        private val format: MediaFormat?
        private val buffer: ByteBuffer
        private val info = MediaCodec.BufferInfo()
        private var done = false

        init {
            ex.setDataSource(context, uri, null)
            val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") }
            format = t?.let { ex.selectTrack(it); ex.getTrackFormat(it) }
            buffer = ByteBuffer.allocateDirect(max(format?.int(MediaFormat.KEY_MAX_INPUT_SIZE, 0) ?: 0, 1 shl 20))
        }

        fun addTrack(muxer: MediaMuxer): Int = format?.let {
            try { muxer.addTrack(it) } catch (e: Exception) {
                Log.w(TAG, "Audio ${it.getString(MediaFormat.KEY_MIME)} can't go into MP4", e)
                -1
            }
        } ?: -1

        /** AAC priming can start at a negative time; shifting it to 0 keeps the priming frame (< 1 video frame of offset). */
        private var shift = Long.MIN_VALUE

        fun writeUntil(muxer: MediaMuxer, track: Int, untilUs: Long) {
            if (track < 0 || done) return
            while (true) {
                if (ex.sampleTrackIndex < 0) { done = true; return }
                val raw = ex.sampleTime
                if (shift == Long.MIN_VALUE) shift = if (raw < 0) -raw else 0L
                val t = raw + shift
                if (t > untilUs) return
                buffer.clear()
                val n = ex.readSampleData(buffer, 0)
                if (n < 0) { done = true; return }
                val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, n, t.coerceAtLeast(0), flags)
                muxer.writeSampleData(track, buffer, info)
                ex.advance()
            }
        }

        fun finish(muxer: MediaMuxer, track: Int) = writeUntil(muxer, track, Long.MAX_VALUE)
        fun release() = ex.release()
    }
}

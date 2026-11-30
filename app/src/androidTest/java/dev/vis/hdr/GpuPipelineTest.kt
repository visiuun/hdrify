package dev.vis.hdr

import android.graphics.Bitmap
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.vis.hdr.ai.Agcm
import dev.vis.hdr.gpu.Egl
import dev.vis.hdr.gpu.HdrRenderer
import dev.vis.hdr.video.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/** Runs the real shaders on the device GPU and compares them with PyTorch (tools/export_agcm.py fixture). */
@RunWith(AndroidJUnit4::class)
class GpuPipelineTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val testCtx = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun shadersMatchPyTorch() = matchPyTorch(lut = false)

    @Test
    fun colourCubeMatchesPyTorch() = matchPyTorch(lut = true)

    private fun matchPyTorch(lut: Boolean) {
        val b = ByteBuffer.wrap(testCtx.assets.open("agcm_fixture.bin").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val w = b.int
        val h = b.int
        val px = IntArray(w * h) { val r = b.get().toInt() and 0xFF; val g = b.get().toInt() and 0xFF; val bl = b.get().toInt() and 0xFF; (0xFF shl 24) or (r shl 16) or (g shl 8) or bl }
        val fea = FloatArray(6) { b.float }
        val ref = FloatArray(w * h * 3) { b.float }
        val bmp = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

        val egl = Egl(tenBit = false)
        try {
            Log.i(TAG, "GPU: ${egl.renderer}, BT.2020 PQ surfaces: ${egl.hasPqColorspace}")
            val agcm = ctx.assets.open("agcm.bin").use { Agcm.load(it) }
            val r = HdrRenderer(agcm, external = false, w, h, w, h, temporal = false, forceLut = lut)
            r.upload(bmp)
            // No grade: exposure 0, no highlight/colour change, peak 10000 nits so the roll-off never engages.
            val stats = r.render(null, Look(0f, 0f, 0f, 10000))
            for (i in 0 until 6) assertEquals("condition[$i]", fea[i], r.lastCondition[i], 1e-3f)
            val out = r.readPq()
            var worst = 0
            var sum = 0L
            for (p in 0 until w * h) {
                val v = out[p]
                val got = intArrayOf(v and 0x3FF, (v shr 10) and 0x3FF, (v shr 20) and 0x3FF)
                for (c in 0 until 3) {
                    val want = (ref[p * 3 + c].coerceIn(0f, 1f) * 1023f).toInt()
                    val d = abs(got[c] - want)
                    worst = max(worst, d)
                    sum += d
                }
            }
            Log.i(TAG, "${if (lut) "cube" else "direct"}: max code error $worst, mean ${sum.toDouble() / (w * h * 3)}; peak code ${stats.maxCode.max()}")
            assertTrue("GPU output differs from PyTorch by $worst code values", worst <= 2)
            assertEquals((w * h).toLong(), stats.samples)
            r.release()
        } finally {
            egl.release()
        }
    }

    /** Whole converter on a 2 s clip (8-bit test mode on emulators): frames, audio and HDR10+ SEI must come out. */
    @Test
    fun converterEndToEnd() {
        val clip = java.io.File(ctx.cacheDir, "clip.mp4")
        testCtx.assets.open("clip.mp4").use { i -> clip.outputStream().use { i.copyTo(it) } }
        val agcm = ctx.assets.open("agcm.bin").use { Agcm.load(it) }
        val tenBit = dev.vis.hdr.video.Encoders.pick() != null
        val req = dev.vis.hdr.video.ConvertRequest(android.net.Uri.fromFile(clip), "clip.mp4", dev.vis.hdr.video.Preset.VIVID.look(1000), dev.vis.hdr.video.Quality.HIGH, keepAudio = true)
        var last = 0f
        val result = dev.vis.hdr.video.Converter(ctx, agcm, req, { last = it.fraction }, pipelineTest = !tenBit).run()
        Log.i(TAG, "converted ${result.frames} frames ${result.width}x${result.height} peak ${result.peakNits} nits in ${result.elapsedMs} ms with ${result.encoder} (10-bit: $tenBit)")
        assertEquals(120, result.frames)
        assertTrue(result.audioCopied)
        assertTrue(last >= 0.99f)

        // Copy out for ffprobe: adb pull /sdcard/Android/data/<pkg>/files/out.mp4
        val out = java.io.File(ctx.getExternalFilesDir(null), "out.mp4")
        ctx.contentResolver.openInputStream(result.output)!!.use { i -> out.outputStream().use { i.copyTo(it) } }
        ctx.contentResolver.delete(result.output, null, null)

        val ex = android.media.MediaExtractor()
        ex.setDataSource(out.path)
        assertEquals(2, ex.trackCount)
        val v = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_HEVC }
        ex.selectTrack(v)
        val buf = ByteBuffer.allocate(4 shl 20)
        var samples = 0
        var withHdr10Plus = 0
        while (true) {
            val n = ex.readSampleData(buf, 0)
            if (n < 0) break
            val bytes = ByteArray(n).also { buf.position(0); buf.get(it) }
            // MediaExtractor returns HEVC as Annex B; payload type 4 is the ITU-T T.35 (HDR10+) SEI.
            if (4 in dev.vis.hdr.video.NalInjector.seiTypes(bytes, dev.vis.hdr.video.NalInjector.split(bytes))) withHdr10Plus++
            samples++
            ex.advance()
        }
        ex.release()
        assertEquals(120, samples)
        assertEquals("every frame carries HDR10+", samples, withHdr10Plus)
    }

    /** Photo -> Ultra HDR JPEG: the result must decode with a gain map that brightens. */
    @Test
    fun photoBecomesUltraHdr() {
        if (android.os.Build.VERSION.SDK_INT < 34) return
        val photo = java.io.File(ctx.cacheDir, "photo.jpg")
        testCtx.assets.open("photo.jpg").use { i -> photo.outputStream().use { i.copyTo(it) } }
        val agcm = ctx.assets.open("agcm.bin").use { Agcm.load(it) }
        val req = dev.vis.hdr.video.ConvertRequest(android.net.Uri.fromFile(photo), "photo.jpg", dev.vis.hdr.video.Preset.VIVID.look(1000), dev.vis.hdr.video.Quality.HIGH, keepAudio = false, isImage = true)
        val result = dev.vis.hdr.video.ImageConverter(ctx, agcm, req) { }.run()
        val out = java.io.File(ctx.getExternalFilesDir(null), "photo_hdr.jpg")
        ctx.contentResolver.openInputStream(result.output)!!.use { i -> out.outputStream().use { i.copyTo(it) } }
        ctx.contentResolver.delete(result.output, null, null)
        val bmp = android.graphics.BitmapFactory.decodeFile(out.path)
        assertTrue("no gain map in output", bmp.hasGainmap())
        val gm = bmp.gainmap!!
        Log.i(TAG, "Ultra HDR ${bmp.width}x${bmp.height}, gain map ${gm.gainmapContents.width}x${gm.gainmapContents.height} ratioMax ${gm.ratioMax.joinToString()} full HDR at ${gm.displayRatioForFullHdr}, peak ${result.peakNits} nits")
        assertEquals(1280, bmp.width)
        assertTrue(gm.displayRatioForFullHdr > 2f)
    }

    private fun asset(name: String): dev.vis.hdr.video.VideoInfo {
        val f = java.io.File(ctx.cacheDir, name)
        testCtx.assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } }
        return dev.vis.hdr.video.VideoProbe.probe(ctx, android.net.Uri.fromFile(f))
    }

    /** The preview fallbacks for videos the system frame grabber can't read (an HDR-tagged HEVC clip). */
    @Test
    fun frameGrabbersReadHdrClip() {
        val info = asset("hdr_clip.mp4")
        assertTrue("clip should probe as HDR", info.isHdr)
        val gpu = dev.vis.hdr.gpu.FrameGrabber.grab(ctx, info, 500_000, 1280)
        val cpu = dev.vis.hdr.gpu.FrameGrabber.grabCpu(ctx, info, 500_000, 1280)
        Log.i(TAG, "GPU grab ${gpu?.width}x${gpu?.height}, CPU grab ${cpu?.width}x${cpu?.height}")
        assertTrue("GPU grab failed", gpu != null && gpu.width == 640)
        assertTrue("CPU grab failed", cpu != null && cpu.width == 640)
        // Not a black frame
        val c = cpu!!.getPixel(320, 300)
        assertTrue("CPU frame is black", ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF) > 60)
    }

    /** Live playback through the AI onto a surface (an ImageReader stands in for the SurfaceView). */
    @Test
    fun livePlayerRendersFrames() {
        val info = asset("clip.mp4")
        val reader = android.media.ImageReader.newInstance(640, 360, android.graphics.PixelFormat.RGBA_8888, 3)
        val frames = java.util.concurrent.atomic.AtomicInteger()
        val handlerThread = android.os.HandlerThread("reader").apply { start() }
        reader.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.close(); frames.incrementAndGet() }, android.os.Handler(handlerThread.looper))
        val player = dev.vis.hdr.gpu.VideoPlayer(ctx, info)
        player.look = dev.vis.hdr.video.Preset.VIVID.look(1600)
        val ended = java.util.concurrent.CountDownLatch(1)
        var error: String? = null
        var lastMeta: dev.vis.hdr.video.Hdr10PlusFrame? = null
        player.start(
            reader.surface, 640, 360, 0, dev.vis.hdr.gpu.VideoPlayer.Style(40f, 0, false),
            onFrame = { _, m -> lastMeta = m }, onEnd = { ended.countDown() }, onError = { error = it; ended.countDown() },
        )
        ended.await(60, java.util.concurrent.TimeUnit.SECONDS)
        player.stop()
        reader.close()
        handlerThread.quitSafely()
        Log.i(TAG, "player showed ${frames.get()} frames, error=$error, peak ${lastMeta?.peakNits}")
        assertEquals(null, error)
        assertTrue("too few frames: ${frames.get()}", frames.get() >= 100)
    }

    @Test
    fun reportEncoders() {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }.forEach { info ->
            info.supportedTypes.filter { it == MediaFormat.MIMETYPE_VIDEO_HEVC }.forEach { t ->
                val caps = info.getCapabilitiesForType(t)
                Log.i(TAG, "${info.name}: profiles ${caps.profileLevels.map { it.profile }.distinct()} hdrEditing=${caps.isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)}")
            }
        }
    }

    private companion object { const val TAG = "GpuPipelineTest" }
}

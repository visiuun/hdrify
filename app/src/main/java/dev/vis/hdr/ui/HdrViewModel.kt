package dev.vis.hdr.ui

import android.app.Application
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.vis.hdr.data.Jobs
import dev.vis.hdr.data.Library
import dev.vis.hdr.data.LibraryItem
import dev.vis.hdr.data.Prefs
import dev.vis.hdr.data.Settings
import dev.vis.hdr.gpu.PreviewEngine
import dev.vis.hdr.video.ConvertRequest
import dev.vis.hdr.video.Encoders
import dev.vis.hdr.video.Hdr10PlusFrame
import dev.vis.hdr.video.VideoInfo
import dev.vis.hdr.video.VideoProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

enum class Tab { CONVERT, LIBRARY, SETTINGS }

class Selected(val info: VideoInfo, val positionUs: Long)

data class PreviewUi(
    val before: Bitmap? = null,
    val after: Bitmap? = null,
    val metadata: Hdr10PlusFrame? = null,
    val rendering: Boolean = false,
    val gpuMs: Long = 0,
    val error: String? = null,
)

/** What this phone can do, checked once at start. */
data class Support(
    val checked: Boolean = false,
    val gpu: String = "",
    val encoder: String? = null,
    /** Why HDR10+ video can't be made here, or null. */
    val videoProblem: String? = null,
    /** Why Ultra HDR photos can't be made here, or null. */
    val imageProblem: String? = null,
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class HdrViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs.get(app)
    val settings: StateFlow<Settings> = prefs.settings
    val jobs = Jobs.jobs

    private val _tab = MutableStateFlow(Tab.CONVERT)
    val tab = _tab.asStateFlow()

    private val _selected = MutableStateFlow<Selected?>(null)
    val selected = _selected.asStateFlow()

    private val _frame = MutableStateFlow<Bitmap?>(null)
    private val _preview = MutableStateFlow(PreviewUi())
    val preview = _preview.asStateFlow()

    private val _support = MutableStateFlow(Support())
    val support = _support.asStateFlow()

    private val _library = MutableStateFlow<List<LibraryItem>>(emptyList())
    val library = _library.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private var retriever: MediaMetadataRetriever? = null

    /**
     * Debug builds only: `am start -n ... --ez demo true` hides the "can't make HDR video" card and converts
     * videos in the 8-bit pipeline test mode, so README screenshots can be taken on an emulator.
     */
    private var demo = false
    private var noEncoder = false
    fun enableDemo() {
        if (!dev.vis.hdr.BuildConfig.DEBUG) return
        demo = true
        _support.update { if (it.checked) it.copy(videoProblem = null, imageProblem = null) else it }
    }

    /** Screen brightness above SDR white the preview may use (set by the UI from the display). */
    private val headroom = MutableStateFlow(1f)
    val screenHeadroom = headroom.asStateFlow()
    fun setHeadroom(h: Float) { headroom.value = h }

    init {
        viewModelScope.launch {
            val gpu = PreviewEngine.gpuInfo()
            val enc = withContext(Dispatchers.IO) { runCatching { Encoders.pick() }.getOrNull() }
            val video = when {
                gpu.error != null -> gpu.error
                !gpu.pqOutput -> "This phone's graphics driver can't hand HDR10 frames to the video encoder."
                enc == null -> "This phone has no 10-bit HEVC video encoder, which HDR10+ needs."
                else -> null
            }
            val image = when {
                gpu.error != null -> gpu.error
                android.os.Build.VERSION.SDK_INT < 34 -> "HDR photos (Ultra HDR) need Android 14 or newer."
                else -> null
            }
            noEncoder = enc == null
            _support.value = if (demo) Support(true, gpu.renderer, enc?.name ?: "c2.android.hevc.encoder", null, null)
            else Support(true, gpu.renderer, enc?.name, video, image)
        }
        // Re-render the preview whenever the frame or the look changes; a newer request replaces an older one.
        viewModelScope.launch {
            combine(_frame, settings.map { it.look }.distinctUntilChanged(), headroom) { f, l, h -> Triple(f, l, h) }
                .debounce(40)
                .mapLatest { (frame, look, room) ->
                    if (frame == null) return@mapLatest PreviewUi()
                    _preview.update { it.copy(before = frame, rendering = true, error = null) }
                    try {
                        val r = PreviewEngine.render(getApplication(), frame, look, room)
                        PreviewUi(frame, r.bitmap, r.metadata, false, r.gpuMs)
                    } catch (e: Throwable) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        PreviewUi(frame, null, null, false, 0, e.message ?: "The GPU preview failed")
                    }
                }
                .collect { _preview.value = it }
        }
        // A finished conversion shows up in Videos.
        viewModelScope.launch {
            Jobs.jobs.map { list -> list.count { it.result != null } }.distinctUntilChanged().collect { refreshLibrary() }
        }
    }

    fun showTab(t: Tab) { _tab.value = t; if (t == Tab.LIBRARY) refreshLibrary() }

    fun updateSettings(transform: (Settings) -> Settings) = prefs.update(transform)

    fun open(uri: Uri) {
        _tab.value = Tab.CONVERT
        viewModelScope.launch {
            val image = VideoProbe.isImage(getApplication(), uri)
            val info = withContext(Dispatchers.IO) {
                runCatching { if (image) VideoProbe.probeImage(getApplication(), uri) else VideoProbe.probe(getApplication(), uri) }
            }.getOrElse { _messages.send("Couldn't open that ${if (image) "photo" else "video"}: ${it.message}"); return@launch }
            if (info.isHdr) _messages.send("That video is already HDR")
            if (image) {
                _selected.value = Selected(info, 0L)
                val bmp = withContext(Dispatchers.IO) { runCatching { previewImage(uri) }.getOrNull() }
                if (bmp == null) _preview.update { it.copy(error = "Couldn't read that photo") }
                else if (bmp.hasGainmap()) { _messages.send("That photo is already HDR"); _frame.value = bmp }
                else _frame.value = bmp
                return@launch
            }
            withContext(Dispatchers.IO) {
                retriever?.release()
                retriever = MediaMetadataRetriever().apply { setDataSource(getApplication(), uri) }
            }
            val start = if (info.durationUs > 0) info.durationUs / 3 else 0L
            _selected.value = Selected(info, start)
            loadFrame(start)
        }
    }

    private fun previewImage(uri: Uri): Bitmap {
        val src = android.graphics.ImageDecoder.createSource(getApplication<Application>().contentResolver, uri)
        return android.graphics.ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
            val s = minOf(1f, PREVIEW_MAX / max(info.size.width, info.size.height).toFloat())
            d.setTargetSize(max(1, (info.size.width * s).roundToInt()), max(1, (info.size.height * s).roundToInt()))
        }
    }

    /** Moves the preview to [fraction] of the video. */
    /** Shows the still frame at [us] (after the live player pauses). */
    fun seekTo(us: Long) {
        val s = _selected.value ?: return
        if (s.info.durationUs <= 0) return
        seek(us.toFloat() / s.info.durationUs)
    }

    fun seek(fraction: Float) {
        val s = _selected.value ?: return
        val us = (s.info.durationUs * fraction.coerceIn(0f, 1f)).toLong()
        _selected.value = Selected(s.info, us)
        viewModelScope.launch { loadFrame(us) }
    }

    private suspend fun loadFrame(us: Long) {
        val s = _selected.value ?: return
        val bmp = withContext(Dispatchers.IO) {
            val r = retriever ?: return@withContext null
            // Preview at up to 1280 px; the conversion itself always works at full resolution.
            val w = s.info.displayWidth
            val h = s.info.displayHeight
            val scale = minOf(1f, PREVIEW_MAX / max(w, h).toFloat())
            val tw = max(2, (w * scale).roundToInt())
            val th = max(2, (h * scale).roundToInt())
            // Some phones' frame grabbers fail on 10-bit / HDR video; fall back step by step, finally to
            // decoding the frame ourselves on the GPU.
            runCatching { r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, tw, th) }.getOrNull()
                ?: runCatching { r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, tw, th) }.getOrNull()
                ?: runCatching {
                    val p = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.ARGB_8888 }
                    r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, p)?.let { Bitmap.createScaledBitmap(it, tw, th, true) }
                }.getOrNull()
                ?: dev.vis.hdr.gpu.FrameGrabber.grab(getApplication(), s.info, us, PREVIEW_MAX.toInt())
                ?: dev.vis.hdr.gpu.FrameGrabber.grabCpu(getApplication(), s.info, us, PREVIEW_MAX.toInt())
        }?.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
        if (bmp == null) {
            _preview.update { it.copy(error = "Couldn't read a frame for the preview") }
            return
        }
        if (_selected.value?.positionUs == us) _frame.value = bmp
    }

    fun clearSelection() {
        _selected.value = null
        _frame.value = null
        viewModelScope.launch(Dispatchers.IO) { retriever?.release(); retriever = null }
    }

    fun convert() {
        val s = _selected.value ?: return
        val st = settings.value
        Jobs.enqueue(getApplication(), ConvertRequest(s.info.uri, s.info.name, st.look, st.quality, st.keepAudio, isImage = s.info.isImage, pipelineTest = demo && noEncoder))
        clearSelection()
    }

    fun refreshLibrary() {
        viewModelScope.launch { _library.value = Library.load(getApplication()) }
    }

    fun delete(v: LibraryItem) {
        viewModelScope.launch {
            if (Library.delete(getApplication(), v.uri)) refreshLibrary() else _messages.send("Couldn't delete ${v.name}")
        }
    }

    fun toast(text: String) { _messages.trySend(text) }

    override fun onCleared() {
        retriever?.release()
    }

    private companion object {
        const val PREVIEW_MAX = 1280f
    }
}

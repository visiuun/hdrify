package dev.vis.hdr.data

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.vis.hdr.service.ConvertService
import dev.vis.hdr.video.ConvertProgress
import dev.vis.hdr.video.ConvertRequest
import dev.vis.hdr.video.ConvertResult
import dev.vis.hdr.video.Converter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

enum class JobState { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

data class Job(
    val id: Long,
    val request: ConvertRequest,
    val state: JobState = JobState.QUEUED,
    val progress: ConvertProgress? = null,
    val result: ConvertResult? = null,
    val error: String? = null,
) {
    val name: String get() = request.displayName
    val active: Boolean get() = state == JobState.QUEUED || state == JobState.RUNNING
}

/** The conversion queue. One video at a time, run by [ConvertService]. */
object Jobs {
    private val ids = AtomicLong(1)
    private val _jobs = MutableStateFlow<List<Job>>(emptyList())
    val jobs: StateFlow<List<Job>> = _jobs.asStateFlow()

    @Volatile internal var running: Converter? = null
    @Volatile private var runningId: Long = -1

    fun enqueue(context: Context, request: ConvertRequest): Long {
        val id = ids.getAndIncrement()
        _jobs.update { it + Job(id, request) }
        ContextCompat.startForegroundService(context, Intent(context, ConvertService::class.java))
        return id
    }

    fun cancel(id: Long) {
        val job = _jobs.value.firstOrNull { it.id == id } ?: return
        when (job.state) {
            JobState.QUEUED -> update(id) { it.copy(state = JobState.CANCELLED) }
            JobState.RUNNING -> if (runningId == id) running?.cancel()
            else -> {}
        }
    }

    fun dismiss(id: Long) = _jobs.update { list -> list.filterNot { it.id == id && !it.active } }

    internal fun next(): Job? = _jobs.value.firstOrNull { it.state == JobState.QUEUED }

    internal fun started(id: Long, converter: Converter) {
        running = converter
        runningId = id
        update(id) { it.copy(state = JobState.RUNNING) }
    }

    internal fun finished(id: Long) {
        if (runningId == id) { running = null; runningId = -1 }
    }

    internal fun update(id: Long, transform: (Job) -> Job) = _jobs.update { list -> list.map { if (it.id == id) transform(it) else it } }
}

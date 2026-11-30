package dev.vis.hdr.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.vis.hdr.BuildConfig
import dev.vis.hdr.MainActivity
import dev.vis.hdr.R
import dev.vis.hdr.data.JobState
import dev.vis.hdr.data.Jobs
import dev.vis.hdr.gpu.Models
import dev.vis.hdr.ui.formatEta
import dev.vis.hdr.video.CancelledException
import dev.vis.hdr.video.Converter

/** Runs the queue in the foreground so a long conversion keeps going with the screen off. */
class ConvertService : Service() {
    private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            Jobs.jobs.value.firstOrNull { it.state == JobState.RUNNING }?.let { Jobs.cancel(it.id) }
            return START_NOT_STICKY
        }
        channels(this)
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        startForeground(ONGOING_ID, progressNotification("Preparing…", null, 0f), type)
        if (worker?.isAlive != true) {
            worker = Thread(::work, "hdr-convert").apply { start() }
        }
        return START_NOT_STICKY
    }

    private fun work() {
        val wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HDRify:convert")
        wake.acquire(6 * 3600_000L)
        try {
            val agcm = Models.agcm(this)
            while (true) {
                val job = Jobs.next() ?: break
                val nm = getSystemService(NotificationManager::class.java)
                var last = 0L
                val onProgress: (dev.vis.hdr.video.ConvertProgress) -> Unit = { p ->
                    Jobs.update(job.id) { it.copy(progress = p) }
                    val now = System.currentTimeMillis()
                    if (now - last > 1000) {
                        last = now
                        val eta = p.etaMs?.let { " · ${formatEta(it)} left" }.orEmpty()
                        val text = if (job.request.isImage) "${(p.fraction * 100).toInt()}%" else "${(p.fraction * 100).toInt()}% · ${"%.1f".format(p.fps)} fps$eta"
                        nm.notify(ONGOING_ID, progressNotification(job.name, text, p.fraction))
                    }
                }
                val converter = Converter(this, agcm, job.request, onProgress, pipelineTest = BuildConfig.DEBUG && job.request.pipelineTest)
                Jobs.started(job.id, converter)
                nm.notify(ONGOING_ID, progressNotification(job.name, "Starting the GPU…", 0f))
                try {
                    val result = if (job.request.isImage) {
                        if (Build.VERSION.SDK_INT < 34) throw dev.vis.hdr.video.ConvertException("HDR photos need Android 14 or newer")
                        dev.vis.hdr.video.ImageConverter(this, agcm, job.request, onProgress).run()
                    } else {
                        converter.run()
                    }
                    Jobs.update(job.id) { it.copy(state = JobState.DONE, result = result) }
                    done(job.id, if (job.request.isImage) "Ultra HDR photo saved" else "HDR10+ video saved", result.displayName, result.output, job.request.isImage)
                } catch (_: CancelledException) {
                    Jobs.update(job.id) { it.copy(state = JobState.CANCELLED) }
                } catch (t: Throwable) {
                    android.util.Log.e("ConvertService", "Conversion failed", t)
                    val msg = t.message ?: t.javaClass.simpleName
                    Jobs.update(job.id) { it.copy(state = JobState.FAILED, error = msg) }
                    done(job.id, "Couldn't convert ${job.name}", msg, null)
                } finally {
                    Jobs.finished(job.id)
                }
            }
        } catch (t: Throwable) {
            android.util.Log.e("ConvertService", "Worker failed", t)
            Jobs.jobs.value.filter { it.active }.forEach { j -> Jobs.update(j.id) { it.copy(state = JobState.FAILED, error = t.message) } }
        } finally {
            if (wake.isHeld) wake.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun progressNotification(title: String, text: String?, fraction: Float): Notification =
        NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_hdr)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setProgress(1000, (fraction * 1000).toInt(), text == null)
            .setContentIntent(openApp())
            .addAction(
                0, "Cancel",
                PendingIntent.getService(this, 1, Intent(this, ConvertService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE),
            )
            .build()

    private fun done(id: Long, title: String, text: String, video: android.net.Uri?, image: Boolean = false) {
        val tap = if (video != null) {
            PendingIntent.getActivity(
                this, id.toInt(),
                Intent(Intent.ACTION_VIEW).setDataAndType(video, if (image) "image/jpeg" else "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                PendingIntent.FLAG_IMMUTABLE,
            )
        } else openApp()
        val n = NotificationCompat.Builder(this, CHANNEL_DONE)
            .setSmallIcon(R.drawable.ic_stat_hdr)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(tap)
            .build()
        try { NotificationManagerCompat.from(this).notify(DONE_BASE + id.toInt(), n) } catch (_: SecurityException) { }
    }

    companion object {
        private const val CHANNEL_PROGRESS = "convert"
        private const val CHANNEL_DONE = "done"
        private const val ONGOING_ID = 1
        private const val DONE_BASE = 1000
        private const val ACTION_CANCEL = "dev.vis.hdr.action.CANCEL"

        fun channels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_PROGRESS, "Converting", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Finished videos", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }
}

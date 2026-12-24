package app.hiflift.work

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.hiflift.MainActivity
import app.hiflift.R
import app.hiflift.data.AppSettings
import app.hiflift.data.ConversionHistory
import app.hiflift.data.DestinationMode
import app.hiflift.data.HistoryEntry
import app.hiflift.data.HistoryLog
import app.hiflift.data.OutputSession
import app.hiflift.data.OutputWriter
import app.hiflift.data.PhotoItem
import app.hiflift.data.SettingsStore
import app.hiflift.data.SourceScanner
import app.hiflift.engine.ConversionOutput
import app.hiflift.engine.ConvertOptions
import app.hiflift.engine.HifConverter
import app.hiflift.engine.PixelPool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class BatchConvertWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    private val jobs = JobFiles(appContext)
    private val history = ConversionHistory.get(appContext)

    // Totals across this job and any that were queued while it ran. Guarded by lock.
    private val lock = Mutex()
    private var total = 0
    private var converted = 0
    private var skipped = 0
    private var failed = 0
    private var bytesIn = 0L
    private var bytesOut = 0L
    private var lastError: String? = null
    private val outputs = ArrayList<String>()
    private val failures = ArrayList<Pair<PhotoItem, String>>()
    private var startedAt = 0L

    private val finished: Int get() = converted + skipped + failed

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo(0, 1, "Getting ready")

    override suspend fun doWork(): Result {
        val firstId = inputData.getString(KEY_JOB_ID) ?: return Result.success()
        // An earlier worker may have taken this job along with its own.
        var job: Job? = jobs.claim(firstId) ?: return Result.success()

        history.load()
        ensureChannel()
        startedAt = SystemClock.elapsedRealtime()
        val store = SettingsStore(applicationContext)
        try {
            while (job != null) {
                run(job, store.current())
                jobs.finish(job.id)
                // Take queued jobs now, while this foreground service is running. Android may refuse to
                // start a new one if the app has gone to the background in the meantime.
                job = jobs.nextWaiting()?.let(jobs::claim)
            }
        } catch (e: CancellationException) {
            // Cancelled from the notification: drop the queue too. When Android stops the worker for its own
            // reasons the files stay, and WorkManager resumes the batch later.
            if (stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP) jobs.discardAll()
            throw e
        } finally {
            PixelPool.trim()
        }

        jobs.writeResults(firstId, outputs, failures)
        if (converted >= 3) {
            val ms = ((SystemClock.elapsedRealtime() - startedAt) / converted).toInt()
            store.update { it.copy(msPerPhoto = ms) }
        }
        showCompletionNotification()
        // Always a success for WorkManager: a failure here would also fail jobs queued behind this one.
        return Result.success(
            workDataOf(
                KEY_JOB_ID to firstId,
                KEY_TOTAL to total,
                KEY_CONVERTED to converted,
                KEY_SKIPPED to skipped,
                KEY_FAILED to failed,
                KEY_BYTES_IN to bytesIn,
                KEY_BYTES_OUT to bytesOut,
                KEY_ERROR to lastError,
                KEY_FINISHED_AT to System.currentTimeMillis(),
            )
        )
    }

    private class Loaded(val index: Int, val item: PhotoItem, val previous: HistoryEntry?, val bytes: ByteArray)

    private suspend fun run(job: Job, settings: AppSettings) {
        lock.withLock { total += job.items.size }
        report("Starting")

        val known = history.entries.value
        val work = if (job.policy == DuplicatePolicy.SKIP) job.items.filter { it.stableKey !in known } else job.items
        if (work.size < job.items.size) lock.withLock { skipped += job.items.size - work.size }

        val recipe = OutputWriter.recipe(settings)
        spaceProblem(work, settings, HistoryLog.sizeRatio(known.values, recipe))?.let { problem ->
            lock.withLock {
                failed += work.size
                failures += work.map { it to problem }
                lastError = problem
            }
            return
        }

        val session = OutputSession(applicationContext, settings)
        val options = settings.toConvertOptions()
        val lanes = laneCount()
        val loaded = Channel<Loaded>(capacity = lanes)

        coroutineScope {
            // Reads ahead so the card reader and the processor work at the same time.
            launch(Dispatchers.IO) {
                try {
                    work.forEachIndexed { index, item ->
                        val bytes = try {
                            SourceScanner.readAllBytes(applicationContext, item.uri)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            fail(job, item, t)
                            return@forEachIndexed
                        }
                        loaded.send(Loaded(index, item, known[item.stableKey], bytes))
                    }
                } finally {
                    loaded.close()
                }
            }
            repeat(lanes) { lane ->
                launch(Dispatchers.Default) {
                    while (true) {
                        // When the phone is running hot, finish on one lane instead of being throttled on two.
                        while (lane > 0 && isHot()) delay(2_000)
                        val next = loaded.receiveCatching().getOrNull() ?: break
                        try {
                            convertOne(job, next, session, settings, options, recipe)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            fail(job, next.item, t)
                        }
                    }
                }
            }
        }
    }

    private suspend fun convertOne(
        job: Job,
        next: Loaded,
        session: OutputSession,
        settings: AppSettings,
        options: ConvertOptions,
        recipe: String,
    ) {
        val item = next.item
        report(item.name)
        val out: ConversionOutput = try {
            HifConverter.convert(next.bytes, options)
        } catch (_: OutOfMemoryError) {
            PixelPool.trim()
            System.gc()
            memoryRetry.withLock { HifConverter.convert(next.bytes, options) }
        }
        val replacing = next.previous?.outputUri
            ?.takeIf { job.policy == DuplicatePolicy.REPLACE && it.isNotEmpty() }?.let(Uri::parse)
        val saved = session.save(out, item, next.index + 1, replacing)
        jobs.markDone(job.id, item)
        history.mark(
            HistoryEntry(item.stableKey, saved.outputUri.toString(), next.bytes.size.toLong(), saved.sizeBytes, recipe)
        )
        // The photo itself is safe by now, so a failed RAW copy is worth a note but not a failure.
        val rawProblem = runCatching { session.copyPairedArw(item, out.captureTimeMillis) }.exceptionOrNull()
        lock.withLock {
            converted++
            bytesIn += next.bytes.size
            bytesOut += saved.sizeBytes
            outputs += saved.outputUri.toString()
            if (rawProblem != null) lastError = "${item.pairedArwName}: RAW copy failed (${reason(rawProblem)})"
        }
        report(item.name)
    }

    private suspend fun fail(job: Job, item: PhotoItem, t: Throwable) {
        val why = reason(t)
        jobs.markDone(job.id, item)
        lock.withLock {
            failed++
            failures += item to why
            lastError = "${item.name}: $why"
        }
        report(item.name)
    }

    private fun reason(t: Throwable): String = when (t) {
        is OutOfMemoryError -> "not enough memory"
        is java.io.FileNotFoundException -> "file not found. Is the card still connected?"
        else -> t.message ?: t.javaClass.simpleName
    }

    private fun laneCount(): Int {
        val am = applicationContext.getSystemService(ActivityManager::class.java) ?: return 1
        val info = ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        // Two 33 MP photos in flight need roughly 1 GB of pixel memory.
        return if (info.totalMem >= 7_000_000_000L && !info.lowMemory) 2 else 1
    }

    private fun isHot(): Boolean {
        val pm = applicationContext.getSystemService(PowerManager::class.java) ?: return false
        return pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
    }

    private fun spaceProblem(items: List<PhotoItem>, settings: AppSettings, learnedRatio: Double?): String? {
        if (settings.destinationMode != DestinationMode.PHONE_GALLERY || items.isEmpty()) return null
        val margin = 50L * 1024 * 1024
        val raws = if (settings.copyPairedArw) items.count { it.pairedArwUri != null } * TYPICAL_ARW_BYTES else 0L
        val photos = OutputWriter.estimatedBatchBytes(items.map { it.sizeBytes }, settings, learnedRatio?.times(1.15))
        val needed = photos + raws + margin
        val available = OutputWriter.availablePhoneBytes()
        if (available >= needed) return null
        fun mb(b: Long) = b / (1024 * 1024)
        return "Not enough space on the phone. This batch needs about ${mb(needed)} MB and ${mb(available)} MB is free."
    }

    private suspend fun report(currentName: String) = lock.withLock {
        val worked = converted + failed
        val left = total - finished
        val eta = if (worked >= 2) (SystemClock.elapsedRealtime() - startedAt) / worked * left else -1L
        setProgress(
            workDataOf(
                KEY_DONE to finished,
                KEY_TOTAL to total,
                KEY_CONVERTED to converted,
                KEY_SKIPPED to skipped,
                KEY_FAILED to failed,
                KEY_CURRENT to currentName,
                KEY_ETA_MS to eta,
            )
        )
        val text = if (eta > 0) "$finished of $total, ${formatEta(eta)} left" else "$finished of $total"
        // If Android refuses the foreground service the conversion still runs, only with less protection.
        try {
            setForeground(foregroundInfo(finished, total, text))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    private fun openAppIntent(requestCode: Int): PendingIntent = PendingIntent.getActivity(
        applicationContext,
        requestCode,
        Intent(applicationContext, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun foregroundInfo(done: Int, total: Int, text: String): ForegroundInfo {
        ensureChannel()
        val max = total.coerceAtLeast(1)
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_hiflift)
            .setContentTitle("Converting photos")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(max, done.coerceIn(0, max), false)
            .setContentIntent(openAppIntent(0))
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id),
            )
            .build()
        val type = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        return ForegroundInfo(NOTIFICATION_ID_PROGRESS, notification, type)
    }

    private fun showCompletionNotification() {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        val summary = buildList {
            add("$converted converted")
            if (skipped > 0) add("$skipped skipped")
            if (failed > 0) add("$failed failed")
        }.joinToString(", ")
        nm.notify(
            NOTIFICATION_ID_DONE,
            NotificationCompat.Builder(applicationContext, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_hiflift)
                .setContentTitle(if (failed > 0) "Conversion finished with problems" else "Conversion finished")
                .setContentText(summary)
                .setAutoCancel(true)
                .setContentIntent(openAppIntent(1))
                .build()
        )
    }

    private fun ensureChannel() {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Photo conversion", NotificationManager.IMPORTANCE_LOW)
                    .apply { description = "Progress while photos are being converted" }
            )
        }
    }

    companion object {
        const val WORK_NAME = "hiflift_batch_convert"
        const val CHANNEL_ID = "hiflift_convert"
        private const val NOTIFICATION_ID_PROGRESS = 1001
        private const val NOTIFICATION_ID_DONE = 1002

        /** Rough size of a compressed 33 MP ARW, for the free-space check only. */
        private const val TYPICAL_ARW_BYTES = 40L * 1024 * 1024

        /** Photos that ran out of memory are retried one at a time. */
        private val memoryRetry = Mutex()

        const val KEY_JOB_ID = "job_id"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_CONVERTED = "converted"
        const val KEY_SKIPPED = "skipped"
        const val KEY_FAILED = "failed"
        const val KEY_CURRENT = "current"
        const val KEY_ETA_MS = "eta_ms"
        const val KEY_BYTES_IN = "bytes_in"
        const val KEY_BYTES_OUT = "bytes_out"
        const val KEY_ERROR = "error"
        const val KEY_FINISHED_AT = "finished_at"

        /** Adds a batch. If one is already running, this one follows it. */
        fun enqueue(context: Context, items: List<PhotoItem>, policy: DuplicatePolicy) {
            val jobId = JobFiles(context).create(items, policy)
            val request = OneTimeWorkRequestBuilder<BatchConvertWorker>()
                .setInputData(workDataOf(KEY_JOB_ID to jobId))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            JobFiles(context).discardAll()
        }
    }
}

/** "about 4 min", "under a minute". */
fun formatEta(ms: Long): String {
    val minutes = (ms + 30_000) / 60_000
    return when {
        ms < 60_000 -> "under a minute"
        minutes < 60 -> "about $minutes min"
        else -> "about ${minutes / 60} h ${minutes % 60} min"
    }
}

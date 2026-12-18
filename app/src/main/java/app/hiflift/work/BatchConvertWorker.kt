package app.hiflift.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import androidx.documentfile.provider.DocumentFile
import app.hiflift.MainActivity
import app.hiflift.R
import app.hiflift.data.DestinationMode
import app.hiflift.data.OutputWriter
import app.hiflift.data.PhotoItem
import app.hiflift.data.SettingsStore
import app.hiflift.data.SourceScanner
import app.hiflift.engine.HifConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

enum class DuplicatePolicy {
    SKIP,
    REPLACE,
    KEEP_BOTH,
}

class BatchConvertWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        createForegroundInfo(0, 1, "Preparing conversion…")

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val jobFile = jobManifestFile(applicationContext, jobId)
        if (!jobFile.exists()) return Result.failure()

        val items = readJobManifest(jobFile)
        if (items.isEmpty()) return Result.success()

        val store = SettingsStore(applicationContext)
        val settings = store.current()
        val convertOptions = settings.toConvertOptions()
        val duplicatePolicy = inputData.getString(KEY_DUPLICATE_POLICY)
            ?.let { runCatching { DuplicatePolicy.valueOf(it) }.getOrNull() }
            ?: if (settings.skipAlreadyConverted) DuplicatePolicy.SKIP else DuplicatePolicy.KEEP_BOTH

        // Pre-flight space check for phone storage
        if (settings.destinationMode == DestinationMode.PHONE_GALLERY) {
            val needed = OutputWriter.estimatedBatchBytes(items, settings)
            val available = OutputWriter.availablePhoneBytes()
            if (available < needed) {
                return Result.failure(
                    workDataOf(
                        KEY_ERROR to "Not enough storage space on phone (need ~${needed / (1024 * 1024)} MB, have ${available / (1024 * 1024)} MB)."
                    )
                )
            }
        }

        ensureChannel()
        setForeground(createForegroundInfo(0, items.size, "Starting…"))

        var converted = 0
        var skipped = 0
        var failed = 0
        var finished = 0
        val outputUris = ArrayList<String>()
        var lastError: String? = null
        val lock = Mutex()

        // 3-stage pipeline:
        // Stage 1 (IO): reads HIF bytes from USB SD card ahead into a bounded channel (max 2 in RAM)
        // Stage 2 (2 concurrent workers): CPU decode + parallel tone-map + Qualcomm HW HEVC encode + save
        data class LoadedJob(val index: Int, val item: PhotoItem, val alreadyDone: Boolean, val bytes: ByteArray)
        val readChannel = Channel<LoadedJob>(capacity = 2)

        coroutineScope {
            // Stage 1: SD card / storage read-ahead producer
            val reader = launch(Dispatchers.IO) {
                try {
                    for ((index, item) in items.withIndex()) {
                        if (isStopped) break
                        val alreadyDone = item.stableKey in settings.convertedKeys
                        if (alreadyDone && duplicatePolicy == DuplicatePolicy.SKIP) {
                            lock.withLock {
                                skipped++
                                finished++
                                reportProgress(finished, items.size, converted, skipped, failed, "Skipped ${item.name}")
                            }
                            continue
                        }
                        try {
                            val bytes = SourceScanner.readAllBytes(applicationContext, item.uri)
                            readChannel.send(LoadedJob(index, item, alreadyDone, bytes))
                        } catch (t: Throwable) {
                            lock.withLock {
                                failed++
                                finished++
                                lastError = "${item.name}: ${t.message ?: t.javaClass.simpleName}"
                                reportProgress(finished, items.size, converted, skipped, failed, item.name)
                            }
                        }
                    }
                } finally {
                    readChannel.close()
                }
            }

            // Stage 2 & 3: 2 concurrent workers overlapping CPU decode with Qualcomm HW HEVC encode + save
            val workers = List(2) {
                launch(Dispatchers.Default) {
                    for (job in readChannel) {
                        if (isStopped) break
                        val item = job.item
                        lock.withLock {
                            setForeground(createForegroundInfo(finished, items.size, "${finished + 1}/${items.size}: ${item.name}"))
                        }
                        try {
                            val out = HifConverter.convert(job.bytes, convertOptions)
                            if (job.alreadyDone && duplicatePolicy == DuplicatePolicy.REPLACE) {
                                store.getOutputUri(item.stableKey)?.let { oldStr ->
                                    val oldUri = Uri.parse(oldStr)
                                    val deleted = runCatching {
                                        applicationContext.contentResolver.delete(oldUri, null, null) > 0
                                    }.getOrDefault(false)
                                    if (!deleted) {
                                        runCatching { DocumentFile.fromSingleUri(applicationContext, oldUri)?.delete() }
                                    }
                                }
                            }
                            val saved = OutputWriter.save(
                                context = applicationContext,
                                output = out,
                                originalItem = item,
                                sequenceIndex = job.index + 1,
                                settings = settings,
                            )
                            OutputWriter.copyPairedArwIfNeeded(
                                context = applicationContext,
                                originalItem = item,
                                captureTimeMillis = out.captureTimeMillis ?: item.effectiveTimeMillis,
                                settings = settings,
                            )
                            store.markConverted(item.stableKey, saved.outputUri.toString())
                            lock.withLock {
                                outputUris += saved.outputUri.toString()
                                converted++
                                finished++
                                reportProgress(finished, items.size, converted, skipped, failed, item.name)
                            }
                        } catch (t: Throwable) {
                            lock.withLock {
                                failed++
                                finished++
                                lastError = "${item.name}: ${t.message ?: t.javaClass.simpleName}"
                                reportProgress(finished, items.size, converted, skipped, failed, item.name)
                            }
                        }
                    }
                }
            }
            reader.join()
            workers.forEach { it.join() }
        }

        // Persist output URIs so the UI can share or open them after the worker finishes.
        val resultFile = jobOutputFile(applicationContext, jobId)
        resultFile.parentFile?.mkdirs()
        resultFile.writeText(outputUris.joinToString("\n"))
        jobFile.delete()

        showCompletionNotification(converted, skipped, failed)

        val outData = Data.Builder()
            .putString(KEY_JOB_ID, jobId)
            .putInt(KEY_CONVERTED, converted)
            .putInt(KEY_SKIPPED, skipped)
            .putInt(KEY_FAILED, failed)
            .putInt(KEY_TOTAL, items.size)
            .apply { if (lastError != null) putString(KEY_ERROR, lastError) }
            .build()

        return if (converted == 0 && failed > 0) Result.failure(outData) else Result.success(outData)
    }

    private suspend fun reportProgress(
        done: Int,
        total: Int,
        converted: Int,
        skipped: Int,
        failed: Int,
        currentName: String,
    ) {
        setProgress(
            workDataOf(
                KEY_DONE to done,
                KEY_TOTAL to total,
                KEY_CONVERTED to converted,
                KEY_SKIPPED to skipped,
                KEY_FAILED to failed,
                KEY_CURRENT to currentName,
            )
        )
    }

    private fun createForegroundInfo(done: Int, total: Int, text: String): ForegroundInfo {
        ensureChannel()
        val openIntent = PendingIntent.getActivity(
            applicationContext,
            0,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancelIntent = WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
        val notification: Notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Converting HIF photos")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(1), done.coerceIn(0, total.coerceAtLeast(1)), false)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        return ForegroundInfo(NOTIFICATION_ID_PROGRESS, notification, fgsType)
    }

    private fun showCompletionNotification(converted: Int, skipped: Int, failed: Int) {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        val openIntent = PendingIntent.getActivity(
            applicationContext,
            1,
            Intent(applicationContext, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val summary = buildString {
            append("Converted $converted")
            if (skipped > 0) append(" · Skipped $skipped")
            if (failed > 0) append(" · Failed $failed")
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("HifLift finished")
            .setContentText(summary)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        nm.notify(NOTIFICATION_ID_DONE, n)
    }

    private fun ensureChannel() {
        val nm = applicationContext.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Photo Conversion",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { description = "Background progress while converting Sony HIF photos" }
            )
        }
    }

    companion object {
        const val WORK_NAME = "hiflift_batch_convert"
        const val CHANNEL_ID = "hiflift_convert"
        private const val NOTIFICATION_ID_PROGRESS = 1001
        private const val NOTIFICATION_ID_DONE = 1002

        const val KEY_JOB_ID = "job_id"
        const val KEY_DONE = "done"
        const val KEY_TOTAL = "total"
        const val KEY_CONVERTED = "converted"
        const val KEY_SKIPPED = "skipped"
        const val KEY_FAILED = "failed"
        const val KEY_CURRENT = "current"
        const val KEY_ERROR = "error"
        const val KEY_DUPLICATE_POLICY = "duplicate_policy"

        fun enqueue(
            context: Context,
            items: List<PhotoItem>,
            duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SKIP,
        ): String {
            val jobId = UUID.randomUUID().toString()
            writeJobManifest(jobManifestFile(context, jobId), items)
            val req = OneTimeWorkRequestBuilder<BatchConvertWorker>()
                .setInputData(
                    workDataOf(
                        KEY_JOB_ID to jobId,
                        KEY_DUPLICATE_POLICY to duplicatePolicy.name,
                    )
                )
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
            return jobId
        }

        fun readOutputUris(context: Context, jobId: String): List<Uri> {
            val f = jobOutputFile(context, jobId)
            if (!f.exists()) return emptyList()
            return f.readLines().filter { it.isNotBlank() }.map { Uri.parse(it) }
        }

        private fun jobManifestFile(context: Context, jobId: String): File =
            File(File(context.filesDir, "jobs"), "$jobId.tsv")

        private fun jobOutputFile(context: Context, jobId: String): File =
            File(File(context.filesDir, "jobs"), "$jobId.out")

        private fun writeJobManifest(file: File, items: List<PhotoItem>) {
            file.parentFile?.mkdirs()
            file.writeText(
                items.joinToString("\n") { p ->
                    listOf(
                        p.uri.toString(),
                        p.name.replace('\t', ' '),
                        p.sizeBytes.toString(),
                        p.lastModified.toString(),
                        p.pairedArwUri?.toString().orEmpty(),
                        p.pairedArwName.orEmpty().replace('\t', ' '),
                    ).joinToString("\t")
                }
            )
        }

        private fun readJobManifest(file: File): List<PhotoItem> =
            file.readLines().mapNotNull { line ->
                val parts = line.split('\t')
                if (parts.size < 4) return@mapNotNull null
                PhotoItem(
                    uri = Uri.parse(parts[0]),
                    name = parts[1],
                    sizeBytes = parts[2].toLongOrNull() ?: 0L,
                    lastModified = parts[3].toLongOrNull() ?: 0L,
                    pairedArwUri = parts.getOrNull(4)?.takeIf { it.isNotBlank() }?.let(Uri::parse),
                    pairedArwName = parts.getOrNull(5)?.takeIf { it.isNotBlank() },
                )
            }
    }
}

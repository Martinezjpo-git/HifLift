package app.hiflift.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import app.hiflift.engine.ConversionOutput
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SaveResult(
    val outputUri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

object OutputWriter {
    fun resolveFilename(
        template: String,
        originalStem: String,
        captureTimeMillis: Long,
        sequenceIndex: Int,
        extension: String,
    ): String {
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(captureTimeMillis))
        val seqStr = String.format(Locale.US, "%04d", sequenceIndex)
        val raw = template
            .ifBlank { "{name}" }
            .replace("{name}", originalStem)
            .replace("{date}", dateStr)
            .replace("{seq}", seqStr)
            .replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .trim()
            .ifBlank { originalStem }
        return "$raw.$extension"
    }

    fun resolveSubfolder(template: String, captureTimeMillis: Long): String {
        val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(captureTimeMillis))
        return template
            .ifBlank { "HifLift/{date}" }
            .replace("{date}", dateStr)
            .trim('/')
            .split('/')
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")
    }

    /** Available bytes on the phone's shared storage (used for pre-flight space check). */
    fun availablePhoneBytes(): Long = runCatching {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        StatFs(dir.path).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    /** Rough upper-bound estimate of bytes needed for a batch of items before starting. */
    fun estimatedBatchBytes(items: List<PhotoItem>, settings: AppSettings): Long {
        val multiplier = when (settings.outputFormat) {
            app.hiflift.engine.OutputFormat.ULTRA_HDR_HEIC -> 1.3
            app.hiflift.engine.OutputFormat.ULTRA_HDR_JPEG -> 2.2
            app.hiflift.engine.OutputFormat.SDR_HEIC -> 1.0
        }
        val raw = items.sumOf { (it.sizeBytes.coerceAtLeast(1_500_000L) * multiplier).toLong() }
        // Add 50 MB safety margin
        return raw + 50L * 1024 * 1024
    }

    fun save(
        context: Context,
        output: ConversionOutput,
        originalItem: PhotoItem,
        sequenceIndex: Int,
        settings: AppSettings,
    ): SaveResult {
        val captureTime = output.captureTimeMillis ?: originalItem.effectiveTimeMillis
        val fileName = resolveFilename(
            template = settings.filenameTemplate,
            originalStem = originalItem.stem,
            captureTimeMillis = captureTime,
            sequenceIndex = sequenceIndex,
            extension = output.extension,
        )

        return when (settings.destinationMode) {
            DestinationMode.PHONE_GALLERY -> saveToPhoneGallery(
                context = context,
                bytes = output.bytes,
                fileName = fileName,
                mimeType = output.mimeType,
                subfolder = resolveSubfolder(settings.phoneSubfolder, captureTime),
                captureTimeMillis = captureTime,
            )
            DestinationMode.SD_CARD_FOLDER -> {
                val treeUriStr = settings.sdOutputTreeUri
                    ?: throw IllegalStateException("No SD card output folder chosen in Settings")
                saveToSafFolder(
                    context = context,
                    treeUri = Uri.parse(treeUriStr),
                    bytes = output.bytes,
                    fileName = fileName,
                    mimeType = output.mimeType,
                    subfolder = resolveSubfolder(settings.phoneSubfolder, captureTime),
                )
            }
        }
    }

    /** Optional helper: copies the paired .ARW file alongside when requested. */
    fun copyPairedArwIfNeeded(
        context: Context,
        originalItem: PhotoItem,
        captureTimeMillis: Long,
        settings: AppSettings,
    ) {
        if (!settings.copyPairedArw) return
        val arwUri = originalItem.pairedArwUri ?: return
        val arwName = originalItem.pairedArwName ?: "${originalItem.stem}.ARW"
        val subfolder = resolveSubfolder(settings.phoneSubfolder, captureTimeMillis)

        when (settings.destinationMode) {
            DestinationMode.PHONE_GALLERY -> {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, arwName)
                    put(MediaStore.Downloads.MIME_TYPE, "image/x-sony-arw")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$subfolder")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        resolver.openInputStream(arwUri)?.use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                } catch (_: Exception) {
                    resolver.delete(uri, null, null)
                }
            }
            DestinationMode.SD_CARD_FOLDER -> {
                val treeUriStr = settings.sdOutputTreeUri ?: return
                val root = DocumentFile.fromTreeUri(context, Uri.parse(treeUriStr)) ?: return
                val dir = ensureSubfolders(root, subfolder) ?: return
                if (dir.findFile(arwName) != null) return
                val target = dir.createFile("image/x-sony-arw", arwName) ?: return
                context.contentResolver.openOutputStream(target.uri)?.use { out ->
                    context.contentResolver.openInputStream(arwUri)?.use { inp -> inp.copyTo(out) }
                }
            }
        }
    }

    private fun saveToPhoneGallery(
        context: Context,
        bytes: ByteArray,
        fileName: String,
        mimeType: String,
        subfolder: String,
        captureTimeMillis: Long,
    ): SaveResult {
        val relativePath = "${Environment.DIRECTORY_PICTURES}/$subfolder"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.DATE_TAKEN, captureTimeMillis)
            put(MediaStore.Images.Media.DATE_MODIFIED, captureTimeMillis / 1000L)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore refused to create $fileName")
        try {
            resolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IllegalStateException("Cannot open output stream for $uri")
            val done = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(uri, done, null, null)
            return SaveResult(uri, fileName, bytes.size.toLong())
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            throw t
        }
    }

    private fun saveToSafFolder(
        context: Context,
        treeUri: Uri,
        bytes: ByteArray,
        fileName: String,
        mimeType: String,
        subfolder: String,
    ): SaveResult {
        val root = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IllegalStateException("Cannot access SD output folder")
        val targetDir = ensureSubfolders(root, subfolder)
            ?: throw IllegalStateException("Cannot create subfolder $subfolder on SD card")

        // Never overwrite an existing file (safety guarantee for SD cards).
        val uniqueName = makeUniqueName(targetDir, fileName)
        val created = targetDir.createFile(mimeType, uniqueName)
            ?: throw IllegalStateException("Cannot create $uniqueName on SD card")
        context.contentResolver.openOutputStream(created.uri)?.use { it.write(bytes) }
            ?: throw IllegalStateException("Cannot write $uniqueName on SD card")
        return SaveResult(created.uri, uniqueName, bytes.size.toLong())
    }

    private fun ensureSubfolders(root: DocumentFile, subfolder: String): DocumentFile? {
        var cur = root
        for (part in subfolder.split('/').filter { it.isNotBlank() }) {
            cur = cur.findFile(part)?.takeIf { it.isDirectory }
                ?: cur.createDirectory(part)
                ?: return null
        }
        return cur
    }

    private fun makeUniqueName(dir: DocumentFile, fileName: String): String {
        if (dir.findFile(fileName) == null) return fileName
        val stem = fileName.substringBeforeLast('.', fileName)
        val ext = fileName.substringAfterLast('.', "")
        var idx = 1
        while (idx < 9999) {
            val candidate = if (ext.isEmpty()) "${stem}_$idx" else "${stem}_$idx.$ext"
            if (dir.findFile(candidate) == null) return candidate
            idx++
        }
        return "${stem}_${System.currentTimeMillis()}.$ext"
    }
}

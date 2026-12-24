package app.hiflift.data

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.MediaStore
import app.hiflift.engine.ConversionOutput
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SaveResult(
    val outputUri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

object OutputWriter {
    /** Tokens both templates understand, with an example for the settings screen. */
    val tokens = listOf("{name}", "{date}", "{time}", "{year}", "{month}", "{seq}")

    private fun fill(template: String, stem: String, timeMillis: Long, seq: Int): String {
        val t = Date(timeMillis)
        fun f(pattern: String) = SimpleDateFormat(pattern, Locale.US).format(t)
        return template
            .replace("{name}", stem)
            .replace("{date}", f("yyyy-MM-dd"))
            .replace("{time}", f("HHmmss"))
            .replace("{year}", f("yyyy"))
            .replace("{month}", f("MM"))
            .replace("{seq}", String.format(Locale.US, "%04d", seq))
    }

    fun resolveFilename(
        template: String,
        originalStem: String,
        captureTimeMillis: Long,
        sequenceIndex: Int,
        extension: String,
    ): String {
        val raw = fill(template.ifBlank { "{name}" }, originalStem, captureTimeMillis, sequenceIndex)
            .replace(Regex("[^A-Za-z0-9._\\- ]"), "_")
            .trim()
            .ifBlank { originalStem }
        return "$raw.$extension"
    }

    fun resolveSubfolder(template: String, captureTimeMillis: Long): String =
        fill(template.ifBlank { "HifLift/{date}" }, "photos", captureTimeMillis, 1)
            .split('/')
            .map { it.trim().replace(Regex("[\\\\:*?\"<>|\\u0000-\\u001F]"), "_") }
            .filter { it.isNotBlank() && it != "." && it != ".." }
            .joinToString("/")

    /** Available bytes on the phone's shared storage (used for the pre-flight space check). */
    fun availablePhoneBytes(): Long = runCatching {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        StatFs(dir.path).availableBytes
    }.getOrDefault(Long.MAX_VALUE)

    /** Name of [recipe]-equal conversions in the history, see [HistoryLog.sizeRatio]. */
    fun recipe(settings: AppSettings): String =
        "${settings.outputFormat.name}/${settings.outputSize.name}/${if (settings.matchesSize) "match" else settings.activeQuality}"

    /**
     * Expected output size. [learnedRatio] comes from earlier conversions on this phone; without it a rough
     * upper bound for the format is used.
     */
    fun estimatedBatchBytes(inputBytes: List<Long>, settings: AppSettings, learnedRatio: Double? = null): Long {
        val ratio = learnedRatio ?: when (settings.outputFormat) {
            app.hiflift.engine.OutputFormat.MAX_JPEG -> 4.0
            app.hiflift.engine.OutputFormat.ULTRA_HDR_HEIC -> if (settings.matchesSize) 1.05 else 1.3
            app.hiflift.engine.OutputFormat.ULTRA_HDR_JPEG -> 2.2
            app.hiflift.engine.OutputFormat.SDR_HEIC -> 1.0
        }
        return inputBytes.sumOf { (it.coerceAtLeast(1_500_000L) * ratio).toLong() }
    }
}

/**
 * Saves the results of one batch. Folder listings on the SD card are read once and kept, because asking
 * the card reader about every existing file for every photo takes longer than converting it.
 */
class OutputSession(private val context: Context, private val settings: AppSettings) {
    private val resolver: ContentResolver = context.contentResolver

    private class SafFolder(val uri: Uri, val names: HashSet<String>)
    private val folders = HashMap<String, SafFolder>()

    fun save(
        output: ConversionOutput,
        item: PhotoItem,
        sequenceIndex: Int,
        /** Earlier conversion to delete once the new file is safely written. */
        replacing: Uri? = null,
    ): SaveResult {
        val time = captureTime(output.captureTimeMillis, item)
        val fileName = OutputWriter.resolveFilename(
            settings.filenameTemplate, item.stem, time, sequenceIndex, output.extension,
        )
        val subfolder = OutputWriter.resolveSubfolder(settings.phoneSubfolder, time)
        return when (settings.destinationMode) {
            DestinationMode.PHONE_GALLERY -> saveToGallery(output, fileName, subfolder, time, replacing)
            DestinationMode.SD_CARD_FOLDER -> {
                val saved = saveToFolder(output.bytes, fileName, output.mimeType, subfolder)
                if (replacing != null) deleteOutput(replacing)
                saved
            }
        }
    }

    /** Copies the paired .ARW alongside when that is switched on. Skips a copy that is already there. */
    fun copyPairedArw(item: PhotoItem, captureTimeMillis: Long?) {
        if (!settings.copyPairedArw) return
        val source = item.pairedArwUri ?: return
        val name = item.pairedArwName ?: "${item.stem}.ARW"
        val subfolder = OutputWriter.resolveSubfolder(settings.phoneSubfolder, captureTime(captureTimeMillis, item))
        val copy: (OutputStream) -> Unit = { out ->
            val input = resolver.openInputStream(source) ?: throw IllegalStateException("Cannot read $name")
            input.use { it.copyTo(out, bufferSize = 1 shl 20) }
        }
        when (settings.destinationMode) {
            DestinationMode.PHONE_GALLERY -> {
                val path = "${Environment.DIRECTORY_DOWNLOADS}/$subfolder/"
                if (existsInDownloads(name, path)) return
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, ARW_MIME)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("Cannot create $name")
                writeOrDelete(uri, { resolver.delete(uri, null, null) }, copy)
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            DestinationMode.SD_CARD_FOLDER -> {
                val folder = folderFor(subfolder)
                val uri = synchronized(folders) {
                    if (!folder.names.add(name.lowercase(Locale.US))) return
                    create(folder, ARW_MIME, name)
                }
                writeOrDelete(uri, { deleteDocument(uri) }, copy)
            }
        }
    }

    private fun captureTime(fromExif: Long?, item: PhotoItem): Long =
        fromExif ?: item.lastModified.takeIf { it > 0 } ?: System.currentTimeMillis()

    private fun existsInDownloads(name: String, path: String): Boolean = resolver.query(
        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
        arrayOf(name, path),
        null,
    )?.use { it.count > 0 } ?: false

    private fun saveToGallery(
        output: ConversionOutput,
        fileName: String,
        subfolder: String,
        captureTimeMillis: Long,
        replacing: Uri?,
    ): SaveResult {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
            put(MediaStore.MediaColumns.MIME_TYPE, output.mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$subfolder")
            put(MediaStore.MediaColumns.DATE_TAKEN, captureTimeMillis)
            put(MediaStore.MediaColumns.DATE_MODIFIED, captureTimeMillis / 1000L)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("The gallery refused to create $fileName")
        writeOrDelete(uri, { resolver.delete(uri, null, null) }) { it.write(output.bytes) }

        // The old copy goes only after the new one is complete. That frees its name, so ask for it again.
        val replaced = replacing != null && deleteOutput(replacing)
        val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        if (replaced) {
            val named = ContentValues(publish).apply { put(MediaStore.MediaColumns.DISPLAY_NAME, fileName) }
            if (runCatching { resolver.update(uri, named, null, null) }.getOrDefault(0) > 0) {
                return SaveResult(uri, fileName, output.bytes.size.toLong())
            }
        }
        resolver.update(uri, publish, null, null)
        return SaveResult(uri, fileName, output.bytes.size.toLong())
    }

    private fun saveToFolder(bytes: ByteArray, fileName: String, mimeType: String, subfolder: String): SaveResult {
        val folder = folderFor(subfolder)
        val (uri, name) = synchronized(folders) {
            // Never overwrite an existing file on the card.
            val free = uniqueName(fileName, folder.names)
            folder.names += free.lowercase(Locale.US)
            create(folder, mimeType, free) to free
        }
        writeOrDelete(uri, { deleteDocument(uri) }) { it.write(bytes) }
        return SaveResult(uri, name, bytes.size.toLong())
    }

    private fun create(folder: SafFolder, mimeType: String, name: String): Uri =
        DocumentsContract.createDocument(resolver, folder.uri, mimeType, name)
            ?: throw IllegalStateException("Cannot create $name in the output folder")

    /** Opens or creates [subfolder] below the chosen tree. Locked so two workers never create it twice. */
    private fun folderFor(subfolder: String): SafFolder = synchronized(folders) {
        folders.getOrPut(subfolder) {
            val tree = Uri.parse(
                settings.sdOutputTreeUri ?: throw IllegalStateException("Choose an output folder in Settings first")
            )
            var dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            for (part in subfolder.split('/').filter { it.isNotBlank() }) {
                dir = findFolder(tree, dir, part)
                    ?: DocumentsContract.createDocument(resolver, dir, DocumentsContract.Document.MIME_TYPE_DIR, part)
                    ?: throw IllegalStateException("Cannot create folder $part in the output folder")
            }
            val names = HashSet<String>()
            forEachChild(tree, dir) { _, name, _ -> names += name.lowercase(Locale.US) }
            SafFolder(dir, names)
        }
    }

    private fun findFolder(tree: Uri, parent: Uri, name: String): Uri? {
        var found: Uri? = null
        forEachChild(tree, parent) { id, childName, isDir ->
            if (isDir && childName.equals(name, ignoreCase = true)) {
                found = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            }
        }
        return found
    }

    private fun forEachChild(tree: Uri, parent: Uri, block: (id: String, name: String, isDir: Boolean) -> Unit) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        resolver.query(children, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                block(c.getString(0), name, c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR)
            }
        }
    }

    private fun writeOrDelete(uri: Uri, delete: () -> Unit, write: (OutputStream) -> Unit) {
        try {
            val stream = resolver.openOutputStream(uri) ?: throw IllegalStateException("Cannot write to $uri")
            stream.use(write)
        } catch (t: Throwable) {
            runCatching(delete)
            throw t
        }
    }

    private fun deleteDocument(uri: Uri): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)

    private fun deleteOutput(uri: Uri): Boolean =
        if (DocumentsContract.isDocumentUri(context, uri)) deleteDocument(uri)
        else runCatching { resolver.delete(uri, null, null) > 0 }.getOrDefault(false)

    companion object {
        private const val ARW_MIME = "image/x-sony-arw"

        /** [fileName], or the first of "name_1.ext", "name_2.ext"... that is not in [taken] (lower case). */
        internal fun uniqueName(fileName: String, taken: Set<String>): String {
            if (fileName.lowercase(Locale.US) !in taken) return fileName
            val stem = fileName.substringBeforeLast('.', fileName)
            val ext = fileName.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            var i = 1
            while ("${stem}_$i$ext".lowercase(Locale.US) in taken) i++
            return "${stem}_$i$ext"
        }
    }
}

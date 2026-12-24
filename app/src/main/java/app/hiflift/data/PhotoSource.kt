package app.hiflift.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import app.hiflift.engine.ArraySource
import app.hiflift.engine.ByteSource
import app.hiflift.engine.ChannelSource
import app.hiflift.engine.HifInspection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/** A HIF on the card, as the folder listing describes it. */
data class PhotoItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val folderPath: String = "",
    val pairedArwUri: Uri? = null,
    val pairedArwName: String? = null,
) {
    /** Stable across card re-inserts and available straight from the folder listing. */
    val stableKey: String = "$name|$sizeBytes|$lastModified"

    val stem: String get() = name.substringBeforeLast('.', name)
}

/** What the file's own header says. Read in the background and cached on disk. */
data class PhotoMeta(
    val isHdr: Boolean,
    val transferLabel: String,
    val captureTimeMillis: Long?,
    val width: Int,
    val height: Int,
    val exifSummary: String,
    val rating: Int?,
) {
    companion object {
        fun of(i: HifInspection) =
            PhotoMeta(i.isHdr, i.transferLabel, i.captureTimeMillis, i.width, i.height, i.exifSummary, i.rating)
    }
}

object SourceScanner {
    private val supportedExtensions = setOf("hif", "heif")

    /** Card folders that never hold photos. */
    private val skippedFolders = setOf("ANDROID", "LOST.DIR", "PRIVATE", "AVF_INFO", "MISC", "M4ROOT", "THMBNL")

    fun openByteSource(context: Context, uri: Uri): ByteSource {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
        if (pfd != null) {
            try {
                val fis = FileInputStream(pfd.fileDescriptor)
                val ch = fis.channel
                if (ch.size() > 0) {
                    return ChannelSource(ch) {
                        runCatching { fis.close() }
                        runCatching { pfd.close() }
                    }
                }
                fis.close()
                pfd.close()
            } catch (_: Exception) {
                runCatching { pfd.close() }
            }
        }
        return ArraySource(readAllBytes(context, uri))
    }

    fun readAllBytes(context: Context, uri: Uri): ByteArray {
        // Knowing the length up front avoids growing and copying a 10 MB buffer several times.
        val sized = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val n = pfd.statSize
                if (n in 1..(Int.MAX_VALUE - 16L)) readExactly(FileInputStream(pfd.fileDescriptor), n.toInt()) else null
            }
        }.getOrNull()
        return sized ?: context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Cannot read $uri")
    }

    private fun readExactly(input: FileInputStream, size: Int): ByteArray? {
        val out = ByteArray(size)
        var at = 0
        while (at < size) {
            val n = input.read(out, at, minOf(1 shl 20, size - at))
            if (n < 0) return null
            at += n
        }
        return out
    }

    private class Entry(val id: String, val name: String, val isDir: Boolean, val size: Long, val modified: Long) {
        val extension: String get() = name.substringAfterLast('.', "").lowercase(Locale.US)
        val stem: String get() = name.substringBeforeLast('.').uppercase(Locale.US)
    }

    /**
     * Lists every HIF below [treeUri]. Sibling folders are queried in parallel, and [onFound] receives the
     * running total as each folder completes.
     */
    suspend fun scanTree(context: Context, treeUri: Uri, onFound: (Int) -> Unit = {}): List<PhotoItem> =
        withContext(Dispatchers.IO) {
            val found = Collections.synchronizedList(ArrayList<PhotoItem>())
            val total = AtomicInteger(0)
            val gate = Semaphore(4)
            coroutineScope {
                fun scan(docId: String, relPath: String) {
                    launch {
                        val entries = gate.withPermit {
                            try {
                                listChildren(context, treeUri, docId)
                            } catch (e: Exception) {
                                // One unreadable subfolder should not hide the rest of the card.
                                if (relPath.isEmpty()) throw e else emptyList()
                            }
                        }
                        val photos = photosIn(entries, treeUri, relPath)
                        if (photos.isNotEmpty()) {
                            found.addAll(photos)
                            onFound(total.addAndGet(photos.size))
                        }
                        for (e in entries) {
                            if (e.isDir && e.name.uppercase(Locale.US) !in skippedFolders) {
                                scan(e.id, if (relPath.isEmpty()) e.name else "$relPath/${e.name}")
                            }
                        }
                    }
                }
                scan(DocumentsContract.getTreeDocumentId(treeUri), "")
            }
            ArrayList(found)
        }

    private fun listChildren(context: Context, treeUri: Uri, docId: String): List<Entry> {
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val out = ArrayList<Entry>()
        val cursor = context.contentResolver.query(uri, projection, null, null, null)
            ?: throw IllegalStateException("card not connected")
        cursor.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                if (name.startsWith(".")) continue
                out += Entry(
                    id = c.getString(0),
                    name = name,
                    isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    size = if (c.isNull(3)) 0L else c.getLong(3),
                    modified = if (c.isNull(4)) 0L else c.getLong(4),
                )
            }
        }
        return out
    }

    private fun photosIn(entries: List<Entry>, treeUri: Uri, relPath: String): List<PhotoItem> {
        val raw = entries.filter { !it.isDir && it.extension == "arw" }.associateBy { it.stem }
        return entries.filter { !it.isDir && it.extension in supportedExtensions }.map { e ->
            val arw = raw[e.stem]
            PhotoItem(
                uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, e.id),
                name = e.name,
                sizeBytes = e.size,
                lastModified = e.modified,
                folderPath = relPath,
                pairedArwUri = arw?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it.id) },
                pairedArwName = arw?.name,
            )
        }
    }

    /** Creates a PhotoItem for a file opened through Share or Open with. */
    fun fromSingleUri(context: Context, uri: Uri): PhotoItem? {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "image.hif"
        var size = 0L
        var modified = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    fun col(n: String) = c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }
                    col(OpenableColumns.DISPLAY_NAME)?.let { name = c.getString(it) }
                    col(OpenableColumns.SIZE)?.let { size = c.getLong(it) }
                    col(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.let { modified = c.getLong(it) }
                }
            }
        }
        return PhotoItem(uri = uri, name = name, sizeBytes = size, lastModified = modified)
    }

    fun treeLabel(context: Context, treeUri: Uri): String {
        val name = DocumentFile.fromTreeUri(context, treeUri)?.name
        if (!name.isNullOrBlank()) return name
        return treeUri.lastPathSegment?.substringAfterLast(':')?.ifBlank { null } ?: "Selected folder"
    }
}

package app.hiflift.data

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import app.hiflift.engine.ArraySource
import app.hiflift.engine.ByteSource
import app.hiflift.engine.ChannelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PhotoItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
    val folderPath: String = "",
    val pairedArwUri: Uri? = null,
    val pairedArwName: String? = null,
    // Populated asynchronously when inspected
    val isHdr: Boolean? = null,
    val transferLabel: String? = null,
    val captureTimeMillis: Long? = null,
    val width: Int = 0,
    val height: Int = 0,
    val exifSummary: String = "",
    val rating: Int? = null,
) {
    /** Stable key across SD card re-inserts (available immediately on directory scan). */
    val stableKey: String get() = "$name|$sizeBytes|$lastModified"

    val stem: String get() = name.substringBeforeLast('.', name)

    val effectiveTimeMillis: Long get() = captureTimeMillis ?: lastModified

    val dateBucket: String
        get() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(effectiveTimeMillis))
}

object SourceScanner {
    private val supportedExtensions = setOf("hif", "heif")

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
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Cannot open $uri")
        return ArraySource(bytes)
    }

    fun readAllBytes(context: Context, uri: Uri): ByteArray =
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalStateException("Cannot read $uri")

    /**
     * Scans a SAF tree URI (USB SD card reader or local folder) recursively using DocumentsContract
     * queries directly (much faster than DocumentFile.listFiles() on large Sony DCIM cards).
     */
    suspend fun scanTree(context: Context, treeUri: Uri): List<PhotoItem> = withContext(Dispatchers.IO) {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val result = ArrayList<PhotoItem>()
        scanDir(context, treeUri, rootDocId, "", result)
        result.sortByDescending { it.lastModified }
        result
    }

    private fun scanDir(
        context: Context,
        treeUri: Uri,
        docId: String,
        relPath: String,
        out: MutableList<PhotoItem>,
    ) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        data class RawEntry(val id: String, val name: String, val mime: String, val size: Long, val mod: Long)
        val entries = ArrayList<RawEntry>()

        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
            val iId = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val iName = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val iMime = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val iSize = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
            val iMod = c.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            while (c.moveToNext()) {
                val name = c.getString(iName) ?: continue
                if (name.startsWith(".")) continue
                entries += RawEntry(
                    id = c.getString(iId),
                    name = name,
                    mime = c.getString(iMime) ?: "",
                    size = if (c.isNull(iSize)) 0L else c.getLong(iSize),
                    mod = if (c.isNull(iMod)) 0L else c.getLong(iMod),
                )
            }
        }

        // Index .ARW files in this folder by uppercase stem to pair with HIFs.
        val arwByStem = HashMap<String, RawEntry>()
        for (e in entries) {
            if (e.mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
            val ext = e.name.substringAfterLast('.', "").lowercase(Locale.US)
            if (ext == "arw") {
                arwByStem[e.name.substringBeforeLast('.').uppercase(Locale.US)] = e
            }
        }

        for (e in entries) {
            if (e.mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                // Skip Android system / trash folders
                if (e.name.equals("Android", true) || e.name.equals("LOST.DIR", true) || e.name.equals("PRIVATE", true)) continue
                val sub = if (relPath.isEmpty()) e.name else "$relPath/${e.name}"
                scanDir(context, treeUri, e.id, sub, out)
            } else {
                val ext = e.name.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext in supportedExtensions) {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, e.id)
                    val stem = e.name.substringBeforeLast('.').uppercase(Locale.US)
                    val arw = arwByStem[stem]
                    out += PhotoItem(
                        uri = uri,
                        name = e.name,
                        sizeBytes = e.size,
                        lastModified = e.mod,
                        folderPath = relPath,
                        pairedArwUri = arw?.let { DocumentsContract.buildDocumentUriUsingTree(treeUri, it.id) },
                        pairedArwName = arw?.name,
                    )
                }
            }
        }
    }

    /** Creates a PhotoItem for a single content URI opened via Share / Open With. */
    fun fromSingleUri(context: Context, uri: Uri): PhotoItem? {
        var name = "image.hif"
        var size = 0L
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val iName = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val iSize = c.getColumnIndex(OpenableColumns.SIZE)
                if (iName >= 0 && !c.isNull(iName)) name = c.getString(iName)
                if (iSize >= 0 && !c.isNull(iSize)) size = c.getLong(iSize)
            }
        }
        return PhotoItem(
            uri = uri,
            name = name,
            sizeBytes = size,
            lastModified = System.currentTimeMillis(),
        )
    }

    fun treeLabel(context: Context, treeUri: Uri): String {
        val doc = DocumentFile.fromTreeUri(context, treeUri)
        val name = doc?.name
        if (!name.isNullOrBlank()) return name
        return treeUri.lastPathSegment?.substringAfterLast(':') ?: "Selected folder"
    }
}

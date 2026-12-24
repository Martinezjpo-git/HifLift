package app.hiflift.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import app.hiflift.engine.HifConverter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thumbnails and header metadata for photos on the card, cached in memory and on disk. A card that has been
 * opened once shows its grid without reading the photos again.
 */
class PhotoLibrary(private val context: Context, scope: CoroutineScope) {
    private val thumbDir = File(context.cacheDir, "thumbs")
    private val metaFile = File(context.cacheDir, "photo-meta-2.tsv") // -2: ratings from XMP

    private val memory = object : LruCache<String, Bitmap>(128 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val visibleGate = Semaphore(4)
    private val visibleLoads = AtomicInteger(0)

    private val _meta = MutableStateFlow<Map<String, PhotoMeta>>(emptyMap())
    val meta: StateFlow<Map<String, PhotoMeta>> = _meta.asStateFlow()

    private val fresh = ConcurrentHashMap<String, PhotoMeta>()
    private val freshSignal = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch(Dispatchers.IO) {
            val saved = HashMap<String, PhotoMeta>()
            runCatching {
                if (metaFile.exists()) metaFile.forEachLine { line -> MetaCodec.decode(line)?.let { saved[it.first] = it.second } }
            }
            _meta.value = saved + _meta.value
            // Results are published in groups: updating the grid once per photo makes scrolling stutter.
            for (signal in freshSignal) {
                delay(200)
                val batch = HashMap<String, PhotoMeta>()
                for (key in fresh.keys.toList()) fresh.remove(key)?.let { batch[key] = it }
                if (batch.isEmpty()) continue
                _meta.value = _meta.value + batch
                runCatching {
                    metaFile.appendText(batch.entries.joinToString("") { MetaCodec.encode(it.key, it.value) + "\n" })
                }
            }
        }
        scope.launch(Dispatchers.IO) { trimDisk() }
    }

    /** Thumbnail if it is already in memory. Lets a tile that scrolls back in draw without a blank frame. */
    fun peek(item: PhotoItem): Bitmap? = memory.get(item.stableKey)

    suspend fun thumbnail(item: PhotoItem): Bitmap? {
        peek(item)?.let { return it }
        visibleLoads.incrementAndGet()
        try {
            return visibleGate.withPermit { peek(item) ?: load(item, embeddedOnly = false) }
        } finally {
            visibleLoads.decrementAndGet()
        }
    }

    private suspend fun load(item: PhotoItem, embeddedOnly: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        val key = item.stableKey
        val file = File(thumbDir, fileName(key))
        val known = _meta.value.containsKey(key) || fresh.containsKey(key)
        if (known && file.exists()) {
            BitmapFactory.decodeFile(file.path)?.let { bmp ->
                if (!embeddedOnly) memory.put(key, bmp)
                return@withContext bmp
            }
        }
        val read = runCatching {
            SourceScanner.openByteSource(context, item.uri).use { HifConverter.readCard(it, embeddedOnly, THUMB_SIDE) }
        }.getOrNull() ?: return@withContext null
        fresh[key] = PhotoMeta.of(read.inspection)
        freshSignal.trySend(Unit)
        val bmp = read.thumbnail ?: return@withContext null
        if (!embeddedOnly) memory.put(key, bmp)
        runCatching {
            thumbDir.mkdirs()
            val tmp = File(thumbDir, file.name + "." + System.nanoTime() + ".tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 86, it) }
            tmp.renameTo(file)
        }
        bmp
    }

    /**
     * Reads headers and thumbnails for photos the person has not scrolled to yet, so filters cover the whole
     * card. Steps aside for visible tiles and whenever [busy] says the card reader is needed elsewhere.
     */
    suspend fun index(items: List<PhotoItem>, busy: () -> Boolean, onProgress: (done: Int, total: Int) -> Unit) {
        val todo = items.filter { it.stableKey !in _meta.value }
        todo.forEachIndexed { i, item ->
            while (visibleLoads.get() > 0 || busy()) delay(80)
            if (item.stableKey !in _meta.value && !fresh.containsKey(item.stableKey)) load(item, embeddedOnly = true)
            onProgress(i + 1, todo.size)
        }
    }

    fun trimMemory() = memory.trimToSize(24 * 1024)

    private fun trimDisk() {
        val files = thumbDir.listFiles() ?: return
        var bytes = files.sumOf { it.length() }
        if (bytes <= MAX_DISK_BYTES) return
        for (f in files.sortedBy { it.lastModified() }) {
            bytes -= f.length()
            f.delete()
            if (bytes <= MAX_DISK_BYTES * 3 / 4) break
        }
    }

    private fun fileName(key: String): String =
        MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) } + ".jpg"

    private companion object {
        const val THUMB_SIDE = 480
        const val MAX_DISK_BYTES = 250L * 1024 * 1024
    }
}

/** One line of the metadata cache. */
internal object MetaCodec {
    private const val NEWLINE = '\u001F'

    fun encode(key: String, m: PhotoMeta): String = listOf(
        key.replace('\t', ' '),
        if (m.isHdr) "1" else "0",
        m.transferLabel,
        m.captureTimeMillis?.toString().orEmpty(),
        m.width.toString(),
        m.height.toString(),
        m.rating?.toString().orEmpty(),
        m.exifSummary.replace('\t', ' ').replace('\n', NEWLINE),
    ).joinToString("\t")

    fun decode(line: String): Pair<String, PhotoMeta>? {
        val p = line.split('\t')
        if (p.size < 8) return null
        return p[0] to PhotoMeta(
            isHdr = p[1] == "1",
            transferLabel = p[2],
            captureTimeMillis = p[3].toLongOrNull(),
            width = p[4].toIntOrNull() ?: 0,
            height = p[5].toIntOrNull() ?: 0,
            rating = p[6].toIntOrNull(),
            exifSummary = p[7].replace(NEWLINE, '\n'),
        )
    }
}

package app.hiflift.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Which photos have been converted and where the results went. Shared by the UI and the background worker. */
class ConversionHistory private constructor(private val context: Context) {
    private val log = HistoryLog(File(context.filesDir, "history.tsv"))
    private val lock = Mutex()
    private var loaded = false

    private val _entries = MutableStateFlow<Map<String, HistoryEntry>>(emptyMap())
    val entries: StateFlow<Map<String, HistoryEntry>> = _entries.asStateFlow()

    suspend fun load() = lock.withLock { loadLocked() }

    private suspend fun loadLocked() {
        if (loaded) return
        withContext(Dispatchers.IO) {
            if (!log.exists()) importLegacy()
            _entries.value = log.read()
        }
        loaded = true
    }

    /** 0.3.0 kept keys in preferences and output locations in a separate file. */
    private suspend fun importLegacy() {
        val store = SettingsStore(context)
        val keys = store.legacyConvertedKeys()
        val oldMap = File(context.filesDir, "converted_outputs.tsv")
        val uris = if (oldMap.exists()) {
            oldMap.readLines().filter { '\t' in it }.associate { it.substringBefore('\t') to it.substringAfter('\t') }
        } else emptyMap()
        log.writeAll(keys.map { HistoryEntry(it, uris[it].orEmpty(), 0, 0, "") })
        store.dropLegacyConvertedKeys()
        oldMap.delete()
    }

    suspend fun mark(entry: HistoryEntry) = lock.withLock {
        loadLocked()
        withContext(Dispatchers.IO) { log.append(entry) }
        _entries.value = LinkedHashMap(_entries.value).apply { remove(entry.key); put(entry.key, entry) }
    }

    suspend fun clear() = lock.withLock {
        withContext(Dispatchers.IO) { log.clear() }
        _entries.value = emptyMap()
        loaded = true
    }

    companion object {
        @Volatile private var instance: ConversionHistory? = null

        fun get(context: Context): ConversionHistory = instance ?: synchronized(this) {
            instance ?: ConversionHistory(context.applicationContext).also { instance = it }
        }
    }
}

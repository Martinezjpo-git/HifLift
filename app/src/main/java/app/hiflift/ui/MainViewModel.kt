package app.hiflift.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.hiflift.data.AppSettings
import app.hiflift.data.ConversionHistory
import app.hiflift.data.DestinationMode
import app.hiflift.data.DuplicateMode
import app.hiflift.data.HistoryLog
import app.hiflift.data.OutputWriter
import app.hiflift.data.PhotoItem
import app.hiflift.data.PhotoLibrary
import app.hiflift.data.SettingsStore
import app.hiflift.data.SortOrder
import app.hiflift.data.SourceScanner
import app.hiflift.work.BatchConvertWorker
import app.hiflift.work.DuplicatePolicy
import app.hiflift.work.JobFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface BatchUiState {
    data object Idle : BatchUiState
    data class Running(
        val done: Int,
        val total: Int,
        val failed: Int,
        val currentName: String,
        val etaMillis: Long,
        val queuedBatches: Int,
    ) : BatchUiState

    data class Finished(
        val jobId: String,
        val converted: Int,
        val skipped: Int,
        val failed: Int,
        val bytesIn: Long,
        val bytesOut: Long,
        val outputUris: List<Uri>,
        val failures: List<Pair<PhotoItem, String>>,
        val error: String?,
    ) : BatchUiState
}

data class DuplicatePrompt(val items: List<PhotoItem>, val alreadyConverted: Int) {
    val total: Int get() = items.size
    val new: Int get() = total - alreadyConverted
}

data class SourceState(
    val photos: List<PhotoItem> = emptyList(),
    val scanning: Boolean = false,
    /** Photos seen so far while scanning. */
    val found: Int = 0,
    val error: String? = null,
    /** Set when the photos came from another app instead of the chosen folder. */
    val shared: Boolean = false,
)

/** The list being paged through. Kept as it was on opening, so converting a photo does not make it jump. */
data class PreviewState(val photos: List<PhotoItem>, val startIndex: Int)

data class UiState(
    val preview: PreviewState? = null,
    val showSettings: Boolean = false,
    val duplicatePrompt: DuplicatePrompt? = null,
    val newPhotosDismissed: Boolean = false,
    /** Header reading progress, or null when done. */
    val indexing: Pair<Int, Int>? = null,
    val message: String? = null,
)

/** What a batch of the selected photos will produce. */
data class BatchEstimate(val bytes: Long, val fromHistory: Boolean, val millis: Long)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val store = SettingsStore(application)
    private val history = ConversionHistory.get(application)
    private val workManager = WorkManager.getInstance(application)
    private val library = PhotoLibrary(application, viewModelScope)
    val previews = PreviewLoader(application, viewModelScope)

    val settings: StateFlow<AppSettings?> = store.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _source = MutableStateFlow(SourceState())
    val source: StateFlow<SourceState> = _source.asStateFlow()

    private val _filter = MutableStateFlow(PhotoFilter.ALL)
    val filter: StateFlow<PhotoFilter> = _filter.asStateFlow()

    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val _batch = MutableStateFlow<BatchUiState>(BatchUiState.Idle)
    val batch: StateFlow<BatchUiState> = _batch.asStateFlow()

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    val meta get() = library.meta
    val historyCount: StateFlow<Int> =
        history.entries.map { it.size }.stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    private var lastModel = GalleryModel.Empty

    /** Grid contents, worked out off the main thread. */
    val gallery: StateFlow<GalleryModel> = combine(
        _source.map { it.photos }.distinctUntilChanged(),
        library.meta,
        history.entries,
        _filter,
        store.settings.map { it.sortOrder }.distinctUntilChanged(),
    ) { photos, meta, done, filter, sort ->
        GalleryModel.build(photos, meta, done.keys, filter, sort, lastModel).also { lastModel = it }
    }.conflate().flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, GalleryModel.Empty)

    private var scanJob: Job? = null
    private var indexJob: Job? = null
    private var sawRunning = false

    init {
        viewModelScope.launch {
            history.load()
            val uri = store.current().sourceTreeUri
            if (uri != null && !_source.value.shared) scan(Uri.parse(uri))
        }
        viewModelScope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(BatchConvertWorker.WORK_NAME).collect(::onWork)
        }
    }

    // ---- Batches ----

    private suspend fun onWork(all: List<WorkInfo>) {
        val active = all.firstOrNull { it.state == WorkInfo.State.RUNNING }
            ?: all.firstOrNull { it.state == WorkInfo.State.ENQUEUED }
        if (active != null) {
            sawRunning = true
            val p = active.progress
            val waiting = withContext(Dispatchers.IO) { JobFiles(app).waitingCount() }
            _batch.value = BatchUiState.Running(
                done = p.getInt(BatchConvertWorker.KEY_DONE, 0),
                total = p.getInt(BatchConvertWorker.KEY_TOTAL, 0),
                failed = p.getInt(BatchConvertWorker.KEY_FAILED, 0),
                currentName = p.getString(BatchConvertWorker.KEY_CURRENT).orEmpty(),
                etaMillis = p.getLong(BatchConvertWorker.KEY_ETA_MS, -1L),
                queuedBatches = if (active.state == WorkInfo.State.RUNNING) waiting else 0,
            )
            return
        }
        // Batches absorbed by an earlier worker finish with no output of their own.
        val latest = all.filter { it.state == WorkInfo.State.SUCCEEDED && it.outputData.getLong(BatchConvertWorker.KEY_FINISHED_AT, 0) > 0 }
            .maxByOrNull { it.outputData.getLong(BatchConvertWorker.KEY_FINISHED_AT, 0) }
        val cancelled = sawRunning && all.any { it.state == WorkInfo.State.CANCELLED }
        when {
            cancelled -> {
                _batch.value = BatchUiState.Idle
                _ui.update { it.copy(message = "Conversion cancelled. Photos already converted are kept.") }
                workManager.pruneWork()
            }
            latest != null -> {
                val o = latest.outputData
                val jobId = o.getString(BatchConvertWorker.KEY_JOB_ID).orEmpty()
                val files = JobFiles(app)
                val (uris, failures) = withContext(Dispatchers.IO) { files.outputs(jobId) to files.failures(jobId) }
                _batch.value = BatchUiState.Finished(
                    jobId = jobId,
                    converted = o.getInt(BatchConvertWorker.KEY_CONVERTED, 0),
                    skipped = o.getInt(BatchConvertWorker.KEY_SKIPPED, 0),
                    failed = o.getInt(BatchConvertWorker.KEY_FAILED, 0),
                    bytesIn = o.getLong(BatchConvertWorker.KEY_BYTES_IN, 0),
                    bytesOut = o.getLong(BatchConvertWorker.KEY_BYTES_OUT, 0),
                    outputUris = uris,
                    failures = failures,
                    error = o.getString(BatchConvertWorker.KEY_ERROR),
                )
            }
            else -> _batch.value = BatchUiState.Idle
        }
        sawRunning = false
    }

    fun convertSelected() {
        val keys = _selected.value
        requestConvert(_source.value.photos.filter { it.stableKey in keys })
    }

    fun convertNew() {
        val done = history.entries.value
        enqueue(_source.value.photos.filter { it.stableKey !in done }, DuplicatePolicy.SKIP)
    }

    fun convertSingle(item: PhotoItem) = requestConvert(listOf(item))

    fun retryFailed() {
        val finished = _batch.value as? BatchUiState.Finished ?: return
        workManager.pruneWork()
        enqueue(finished.failures.map { it.first }, DuplicatePolicy.KEEP_BOTH)
    }

    private fun requestConvert(items: List<PhotoItem>) {
        val done = history.entries.value
        val again = items.count { it.stableKey in done }
        if (again == 0) return enqueue(items, DuplicatePolicy.KEEP_BOTH)
        when (settings.value?.duplicateMode ?: DuplicateMode.ASK) {
            DuplicateMode.REPLACE -> enqueue(items, DuplicatePolicy.REPLACE)
            DuplicateMode.KEEP_BOTH -> enqueue(items, DuplicatePolicy.KEEP_BOTH)
            DuplicateMode.SKIP -> if (again < items.size) enqueue(items, DuplicatePolicy.SKIP) else {
                say(if (items.size == 1) "Already converted. Change this under Settings." else "All of these are already converted.")
            }
            DuplicateMode.ASK -> _ui.update { it.copy(duplicatePrompt = DuplicatePrompt(items, again)) }
        }
    }

    fun answerDuplicates(policy: DuplicatePolicy?) {
        val prompt = _ui.value.duplicatePrompt ?: return
        _ui.update { it.copy(duplicatePrompt = null) }
        if (policy != null) enqueue(prompt.items, policy)
    }

    private fun enqueue(items: List<PhotoItem>, policy: DuplicatePolicy) {
        if (items.isEmpty()) return
        val s = settings.value ?: return
        if (s.destinationMode == DestinationMode.SD_CARD_FOLDER && s.sdOutputTreeUri == null) {
            _ui.update { it.copy(showSettings = true, message = "Choose an output folder first") }
            return
        }
        val queued = _batch.value is BatchUiState.Running
        _selected.value = emptySet()
        viewModelScope.launch {
            // Oldest first, so {seq} counts in shooting order.
            val times = library.meta.value
            val ordered = items.sortedWith(
                compareBy({ times[it.stableKey]?.captureTimeMillis ?: it.lastModified }, { it.name })
            )
            withContext(Dispatchers.IO) { BatchConvertWorker.enqueue(app, ordered, policy) }
            val n = items.size
            if (queued) say("$n ${if (n == 1) "photo" else "photos"} added to the queue")
            else if (_ui.value.preview != null) say("Converting ${items.first().name}")
        }
    }

    fun cancelBatch() {
        viewModelScope.launch(Dispatchers.IO) { BatchConvertWorker.cancelAll(app) }
    }

    fun dismissBatchResult() {
        _batch.value = BatchUiState.Idle
        // Otherwise WorkManager reports the same result again on the next launch.
        workManager.pruneWork()
    }

    fun estimate(keys: Set<String>): BatchEstimate {
        val s = settings.value ?: AppSettings()
        val sizes = _source.value.photos.filter { it.stableKey in keys }.map { it.sizeBytes }
        val learned = HistoryLog.sizeRatio(history.entries.value.values, OutputWriter.recipe(s))
        return BatchEstimate(
            bytes = OutputWriter.estimatedBatchBytes(sizes, s, learned),
            fromHistory = learned != null,
            millis = s.msPerPhoto.toLong() * sizes.size,
        )
    }

    // ---- Source ----

    fun onSourceTreePicked(uri: Uri) {
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, both) }.onFailure {
            runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        _selected.value = emptySet()
        viewModelScope.launch {
            val label = withContext(Dispatchers.IO) { SourceScanner.treeLabel(app, uri) }
            store.update { it.copy(sourceTreeUri = uri.toString(), sourceLabel = label) }
            _source.value = SourceState()
            scan(uri)
        }
    }

    fun onSdOutputTreePicked(uri: Uri) {
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, both) }
        viewModelScope.launch {
            val label = withContext(Dispatchers.IO) { SourceScanner.treeLabel(app, uri) }
            store.update {
                it.copy(
                    destinationMode = DestinationMode.SD_CARD_FOLDER,
                    sdOutputTreeUri = uri.toString(),
                    sdOutputLabel = label,
                )
            }
        }
    }

    fun onIncomingUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scanJob?.cancel()
        _source.value = SourceState(shared = true, scanning = true)
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) { uris.mapNotNull { SourceScanner.fromSingleUri(app, it) } }
                .distinctBy { it.stableKey }
            _source.value = SourceState(photos = items, shared = true)
            _selected.value = if (items.size > 1) items.mapTo(HashSet()) { it.stableKey } else emptySet()
            if (items.size == 1) _ui.update { it.copy(preview = PreviewState(items, 0)) }
            startIndexing(items)
        }
    }

    fun refresh() {
        val uri = settings.value?.sourceTreeUri ?: return
        _ui.update { it.copy(newPhotosDismissed = false) }
        scan(Uri.parse(uri))
    }

    /** Called when the app comes back to the front: a card that was missing may be plugged in now. */
    fun onResume() {
        if (_source.value.error != null) refresh()
    }

    private fun scan(uri: Uri) {
        scanJob?.cancel()
        indexJob?.cancel()
        scanJob = viewModelScope.launch {
            _source.update { it.copy(scanning = true, found = 0, error = null, shared = false) }
            try {
                val found = SourceScanner.scanTree(app, uri) { n -> _source.update { it.copy(found = n) } }
                _source.value = SourceState(photos = found)
                val keys = found.mapTo(HashSet()) { it.stableKey }
                _selected.update { sel -> sel.filterTo(HashSet()) { it in keys } }
                startIndexing(found)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _source.value = SourceState(error = "Plug the card reader in again, or choose another folder.")
            }
        }
    }

    private fun startIndexing(items: List<PhotoItem>) {
        indexJob?.cancel()
        indexJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                delay(400) // let the first screen of tiles go first
                library.index(items, busy = { _batch.value is BatchUiState.Running || _ui.value.preview != null }) { done, total ->
                    if (done % 5 == 0 || done == total) _ui.update { it.copy(indexing = done to total) }
                }
            } finally {
                _ui.update { it.copy(indexing = null) }
            }
        }
    }

    fun peekThumbnail(item: PhotoItem): Bitmap? = library.peek(item)
    suspend fun loadThumbnail(item: PhotoItem): Bitmap? = library.thumbnail(item)
    fun trimMemory() = library.trimMemory()

    // ---- Selection ----

    fun setFilter(filter: PhotoFilter) { _filter.value = filter }
    fun toggle(key: String) = _selected.update { if (key in it) it - key else it + key }
    fun setSelection(keys: Set<String>) { _selected.value = keys }
    fun clearSelection() { _selected.value = emptySet() }
    fun selectAllVisible() { _selected.value = gallery.value.photos.mapTo(HashSet()) { it.key } }
    fun toggleDay(keys: List<String>) = _selected.update { sel -> if (sel.containsAll(keys)) sel - keys.toSet() else sel + keys }

    // ---- Preview, settings, messages ----

    fun openPreview(key: String) {
        val model = gallery.value
        val index = model.positions[key] ?: return
        _ui.update { it.copy(preview = PreviewState(model.photos.map { p -> p.item }, index)) }
    }

    fun closePreview() {
        _ui.update { it.copy(preview = null) }
        previews.closeAll()
    }

    fun setShowSettings(show: Boolean) = _ui.update { it.copy(showSettings = show) }
    fun dismissNewPhotos() = _ui.update { it.copy(newPhotosDismissed = true) }
    fun clearMessage() = _ui.update { it.copy(message = null) }
    private fun say(text: String) = _ui.update { it.copy(message = text) }

    fun updateSettings(change: (AppSettings) -> AppSettings) {
        viewModelScope.launch { store.update(change) }
    }

    fun setSort(order: SortOrder) = updateSettings { it.copy(sortOrder = order) }

    fun clearHistory() {
        viewModelScope.launch {
            history.clear()
            say("Conversion history cleared")
        }
    }
}

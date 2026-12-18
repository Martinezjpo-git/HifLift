package app.hiflift.ui

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.hiflift.data.AppSettings
import app.hiflift.data.DestinationMode
import app.hiflift.data.PhotoItem
import app.hiflift.data.SettingsStore
import app.hiflift.data.SourceScanner
import app.hiflift.engine.HifConverter
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.SdrStyle
import app.hiflift.work.BatchConvertWorker
import app.hiflift.work.DuplicatePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

enum class PhotoFilter(val label: String) {
    ALL("All"),
    NEW_ONLY("New"),
    HDR_ONLY("HDR"),
    LAST_SHOOT("Last shoot"),
}

sealed interface BatchUiState {
    data object Idle : BatchUiState
    data class Running(
        val done: Int,
        val total: Int,
        val converted: Int,
        val skipped: Int,
        val failed: Int,
        val currentName: String,
    ) : BatchUiState

    data class Finished(
        val converted: Int,
        val skipped: Int,
        val failed: Int,
        val outputUris: List<Uri>,
        val error: String?,
    ) : BatchUiState
}

data class DuplicatePrompt(
    val items: List<PhotoItem>,
    val alreadyConvertedCount: Int,
) {
    val totalCount: Int get() = items.size
    val newCount: Int get() = totalCount - alreadyConvertedCount
    val isSingle: Boolean get() = totalCount == 1
}

data class MainUiState(
    val settings: AppSettings = AppSettings(),
    val photos: List<PhotoItem> = emptyList(),
    val isScanning: Boolean = false,
    val scanError: String? = null,
    val selectedKeys: Set<String> = emptySet(),
    val filter: PhotoFilter = PhotoFilter.ALL,
    val previewItem: PhotoItem? = null,
    val showSettings: Boolean = false,
    val batchState: BatchUiState = BatchUiState.Idle,
    val bannerDismissed: Boolean = false,
    val duplicatePrompt: DuplicatePrompt? = null,
    val message: String? = null,
) {
    val newPhotos: List<PhotoItem>
        get() = photos.filter { it.stableKey !in settings.convertedKeys }

    val filteredPhotos: List<PhotoItem>
        get() = when (filter) {
            PhotoFilter.ALL -> photos
            PhotoFilter.NEW_ONLY -> newPhotos
            PhotoFilter.HDR_ONLY -> photos.filter { it.isHdr == true }
            PhotoFilter.LAST_SHOOT -> {
                val latestDay = photos.maxByOrNull { it.effectiveTimeMillis }?.dateBucket
                if (latestDay == null) photos else photos.filter { it.dateBucket == latestDay }
            }
        }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val store = SettingsStore(application)
    private val workManager = WorkManager.getInstance(application)

    private val _state = MutableStateFlow(MainUiState())
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    // In-memory LRU thumbnail cache (~32 MB)
    private val thumbCache = object : LruCache<String, Bitmap>(32 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val decodeGate = Semaphore(3)
    private val inspectedKeys = HashSet<String>()

    init {
        viewModelScope.launch {
            store.settings.collect { s ->
                val prevUri = _state.value.settings.sourceTreeUri
                _state.update { it.copy(settings = s) }
                if (s.sourceTreeUri != null && s.sourceTreeUri != prevUri && _state.value.photos.isEmpty()) {
                    scanTree(Uri.parse(s.sourceTreeUri))
                }
            }
        }
        observeWork()
    }

    private fun observeWork() {
        viewModelScope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(BatchConvertWorker.WORK_NAME).collect { list ->
                val info = list.firstOrNull() ?: return@collect
                when (info.state) {
                    WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING -> {
                        val p = info.progress
                        _state.update {
                            it.copy(
                                batchState = BatchUiState.Running(
                                    done = p.getInt(BatchConvertWorker.KEY_DONE, 0),
                                    total = p.getInt(BatchConvertWorker.KEY_TOTAL, 1).coerceAtLeast(1),
                                    converted = p.getInt(BatchConvertWorker.KEY_CONVERTED, 0),
                                    skipped = p.getInt(BatchConvertWorker.KEY_SKIPPED, 0),
                                    failed = p.getInt(BatchConvertWorker.KEY_FAILED, 0),
                                    currentName = p.getString(BatchConvertWorker.KEY_CURRENT) ?: "Preparing…",
                                )
                            )
                        }
                    }
                    WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED -> {
                        val o = info.outputData
                        val jobId = o.getString(BatchConvertWorker.KEY_JOB_ID)
                        val uris = if (jobId != null) BatchConvertWorker.readOutputUris(app, jobId) else emptyList()
                        _state.update {
                            it.copy(
                                selectedKeys = emptySet(),
                                batchState = BatchUiState.Finished(
                                    converted = o.getInt(BatchConvertWorker.KEY_CONVERTED, 0),
                                    skipped = o.getInt(BatchConvertWorker.KEY_SKIPPED, 0),
                                    failed = o.getInt(BatchConvertWorker.KEY_FAILED, 0),
                                    outputUris = uris,
                                    error = o.getString(BatchConvertWorker.KEY_ERROR),
                                )
                            )
                        }
                    }
                    WorkInfo.State.CANCELLED -> {
                        _state.update { it.copy(batchState = BatchUiState.Idle, message = "Conversion cancelled") }
                    }
                    WorkInfo.State.BLOCKED -> Unit
                }
            }
        }
    }

    fun onSourceTreePicked(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, flags) }
            .onFailure {
                runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            }
        val label = SourceScanner.treeLabel(app, uri)
        viewModelScope.launch {
            store.update { it.copy(sourceTreeUri = uri.toString(), sourceLabel = label) }
            _state.update { it.copy(bannerDismissed = false, selectedKeys = emptySet()) }
            scanTree(uri)
        }
    }

    fun onSdOutputTreePicked(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, flags) }
        val label = SourceScanner.treeLabel(app, uri)
        viewModelScope.launch {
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
        val items = uris.mapNotNull { SourceScanner.fromSingleUri(app, it) }
        if (items.isEmpty()) return
        _state.update {
            it.copy(
                photos = items,
                selectedKeys = items.map { p -> p.stableKey }.toSet(),
                previewItem = if (items.size == 1) items.first() else null,
                scanError = null,
            )
        }
    }

    fun refreshSource() {
        val uriStr = _state.value.settings.sourceTreeUri ?: return
        _state.update { it.copy(bannerDismissed = false) }
        scanTree(Uri.parse(uriStr))
    }

    private fun scanTree(uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(isScanning = true, scanError = null) }
            try {
                val found = SourceScanner.scanTree(app, uri)
                inspectedKeys.clear()
                _state.update { it.copy(photos = found, isScanning = false) }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        isScanning = false,
                        scanError = "Couldn't read folder (${t.message ?: "card disconnected?"}). Tap Source to reconnect.",
                    )
                }
            }
        }
    }

    suspend fun loadThumbnail(item: PhotoItem): Bitmap? {
        thumbCache.get(item.stableKey)?.let { return it }
        return decodeGate.withPermit {
            thumbCache.get(item.stableKey)?.let { return@withPermit it }
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    SourceScanner.openByteSource(app, item.uri).use { src ->
                        HifConverter.decodeThumbnail(src, maxDim = 420)
                    }
                }.getOrNull()
            }
            if (bmp != null) thumbCache.put(item.stableKey, bmp)
            inspectLazy(item)
            bmp
        }
    }

    private fun inspectLazy(item: PhotoItem) {
        if (!inspectedKeys.add(item.stableKey)) return
        viewModelScope.launch(Dispatchers.IO) {
            val info = runCatching {
                SourceScanner.openByteSource(app, item.uri).use { src -> HifConverter.inspect(src) }
            }.getOrNull() ?: return@launch
            _state.update { st ->
                val updated = st.photos.map { p ->
                    if (p.stableKey == item.stableKey) {
                        p.copy(
                            isHdr = info.isHdr,
                            transferLabel = info.transferLabel,
                            captureTimeMillis = info.captureTimeMillis,
                            width = info.width,
                            height = info.height,
                            exifSummary = info.exifSummary,
                            rating = info.rating,
                        )
                    } else p
                }
                val updatedPreview = if (st.previewItem?.stableKey == item.stableKey) {
                    updated.firstOrNull { it.stableKey == item.stableKey }
                } else st.previewItem
                st.copy(photos = updated, previewItem = updatedPreview)
            }
        }
    }

    fun setFilter(filter: PhotoFilter) = _state.update { it.copy(filter = filter) }
    fun toggleSelect(key: String) = _state.update { st ->
        val next = if (key in st.selectedKeys) st.selectedKeys - key else st.selectedKeys + key
        st.copy(selectedKeys = next)
    }

    fun selectAllVisible() = _state.update { st ->
        st.copy(selectedKeys = st.filteredPhotos.map { it.stableKey }.toSet())
    }

    fun clearSelection() = _state.update { it.copy(selectedKeys = emptySet()) }
    fun openPreview(item: PhotoItem) = _state.update { it.copy(previewItem = item) }
    fun closePreview() = _state.update { it.copy(previewItem = null) }
    fun setShowSettings(show: Boolean) = _state.update { it.copy(showSettings = show) }
    fun dismissBanner() = _state.update { it.copy(bannerDismissed = true) }
    fun dismissBatchResult() = _state.update { it.copy(batchState = BatchUiState.Idle) }
    fun clearMessage() = _state.update { it.copy(message = null) }

    fun convertSelected() {
        val st = _state.value
        val targets = st.photos.filter { it.stableKey in st.selectedKeys }
        requestConvert(targets)
    }

    fun convertNewPhotos() {
        enqueueBatch(_state.value.newPhotos, DuplicatePolicy.SKIP)
    }

    fun convertSingle(item: PhotoItem) {
        requestConvert(listOf(item))
    }

    private fun requestConvert(items: List<PhotoItem>) {
        if (items.isEmpty()) {
            _state.update { it.copy(message = "Select at least one HIF photo") }
            return
        }
        val convertedKeys = _state.value.settings.convertedKeys
        val alreadyCount = items.count { it.stableKey in convertedKeys }
        if (alreadyCount > 0) {
            _state.update { it.copy(duplicatePrompt = DuplicatePrompt(items, alreadyCount)) }
        } else {
            enqueueBatch(items, DuplicatePolicy.KEEP_BOTH)
        }
    }

    fun confirmDuplicatePolicy(policy: DuplicatePolicy) {
        val prompt = _state.value.duplicatePrompt ?: return
        _state.update { it.copy(duplicatePrompt = null) }
        enqueueBatch(prompt.items, policy)
    }

    fun dismissDuplicatePrompt() {
        _state.update { it.copy(duplicatePrompt = null) }
    }

    private fun enqueueBatch(items: List<PhotoItem>, policy: DuplicatePolicy) {
        if (items.isEmpty()) {
            _state.update { it.copy(message = "Select at least one HIF photo") }
            return
        }
        val s = _state.value.settings
        if (s.destinationMode == DestinationMode.SD_CARD_FOLDER && s.sdOutputTreeUri == null) {
            _state.update { it.copy(showSettings = true, message = "Choose an SD card output folder first") }
            return
        }
        BatchConvertWorker.enqueue(app, items, policy)
    }

    fun cancelBatch() {
        workManager.cancelUniqueWork(BatchConvertWorker.WORK_NAME)
    }

    fun setFormat(format: OutputFormat) = viewModelScope.launch { store.update { it.copy(outputFormat = format) } }
    fun setQuality(quality: Int) = viewModelScope.launch { store.update { it.copy(quality = quality) } }
    fun setSdrStyle(style: SdrStyle) = viewModelScope.launch { store.update { it.copy(sdrStyle = style) } }
    fun setDestinationMode(mode: DestinationMode) = viewModelScope.launch { store.update { it.copy(destinationMode = mode) } }
    fun setPhoneSubfolder(subfolder: String) = viewModelScope.launch { store.update { it.copy(phoneSubfolder = subfolder) } }
    fun setFilenameTemplate(template: String) = viewModelScope.launch { store.update { it.copy(filenameTemplate = template) } }
    fun setSkipConverted(skip: Boolean) = viewModelScope.launch { store.update { it.copy(skipAlreadyConverted = skip) } }
    fun setCopyPairedArw(copy: Boolean) = viewModelScope.launch { store.update { it.copy(copyPairedArw = copy) } }
    fun setTenBitHeic(tenBit: Boolean) = viewModelScope.launch { store.update { it.copy(tenBitHeic = tenBit) } }
    fun setHdrBoost(enabled: Boolean) = viewModelScope.launch { store.update { it.copy(hdrBoost = enabled) } }
    fun clearConvertedHistory() = viewModelScope.launch {
        store.clearConvertedHistory()
        _state.update { it.copy(message = "Conversion history cleared") }
    }
}

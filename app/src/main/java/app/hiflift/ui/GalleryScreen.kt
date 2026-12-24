package app.hiflift.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hiflift.data.AppSettings
import app.hiflift.data.SortOrder
import app.hiflift.work.formatEta
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    vm: MainViewModel,
    settings: AppSettings,
    source: SourceState,
    model: GalleryModel,
    selected: Set<String>,
    filter: PhotoFilter,
    batch: BatchUiState,
    ui: UiState,
    gridState: LazyGridState,
    snackbar: SnackbarHostState,
    onPickSource: () -> Unit,
    onShare: (BatchUiState.Finished) -> Unit,
    onOpenResults: (BatchUiState.Finished) -> Unit,
) {
    val selecting = selected.isNotEmpty()
    val scope = rememberCoroutineScope()
    BackHandler(enabled = selecting, onBack = vm::clearSelection)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { if (selecting) Text("${selected.size} selected") else GalleryTitle(settings, source, ui) },
                navigationIcon = {
                    if (selecting) {
                        IconButton(onClick = vm::clearSelection) { Icon(Icons.Default.Close, "Stop selecting") }
                    }
                },
                actions = {
                    if (selecting) {
                        IconButton(onClick = vm::selectAllVisible) { Icon(Icons.Default.DoneAll, "Select all shown") }
                    } else {
                        if (source.photos.isNotEmpty()) SortMenu(settings.sortOrder, vm::setSort)
                        IconButton(onClick = onPickSource) { Icon(Icons.Default.FolderOpen, "Choose card or folder") }
                    }
                    IconButton(onClick = { vm.setShowSettings(true) }) { Icon(Icons.Default.Settings, "Settings") }
                },
            )
        },
        bottomBar = {
            val newCount = model.counts[PhotoFilter.NEW_ONLY] ?: 0
            Dock(
                vm = vm,
                settings = settings,
                batch = batch,
                selected = selected,
                newCount = if (ui.newPhotosDismissed || source.scanning || source.shared) 0 else newCount,
                onShare = onShare,
                onOpenResults = onOpenResults,
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (source.photos.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    PhotoFilter.entries.forEach { f ->
                        val count = model.counts[f] ?: 0
                        // Filters that would show nothing only take up room.
                        if (f == filter || f == PhotoFilter.ALL || count > 0) {
                            FilterChip(
                                selected = filter == f,
                                onClick = {
                                    vm.setFilter(f)
                                    scope.launch { gridState.scrollToItem(0) }
                                },
                                label = { Text("${f.label} $count") },
                            )
                        }
                    }
                }
            }
            when {
                source.error != null -> Message("The card can't be read", source.error, "Choose a folder", onPickSource, "Try again", vm::refresh)
                source.photos.isEmpty() && source.scanning -> Scanning(source.found)
                source.photos.isEmpty() && settings.sourceTreeUri != null -> Message(
                    "No HIF photos here",
                    "Nothing in ${settings.sourceLabel ?: "this folder"} ends in .HIF. On a Sony card, choose the card itself or its DCIM folder.",
                    "Choose another folder", onPickSource, "Look again", vm::refresh,
                )
                source.photos.isEmpty() -> Message(
                    "Open your camera card",
                    "Plug in a USB-C card reader, or pick a folder on this phone. Your originals are only read, never changed.",
                    "Choose card or folder", onPickSource,
                )
                model.photos.isEmpty() && model.total > 0 -> Message(
                    if (filter == PhotoFilter.NEW_ONLY) "Everything is converted" else "Nothing under \"${filter.label}\"",
                    if (ui.indexing != null) "Photo details are still being read, so more may appear." else "All ${photos(model.total)} are still here under All.",
                    "Show all", { vm.setFilter(PhotoFilter.ALL) },
                )
                else -> PullToRefreshBox(
                    isRefreshing = source.scanning,
                    onRefresh = vm::refresh,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    PhotoGrid(
                        model = model,
                        selected = selected,
                        columns = settings.gridColumns,
                        state = gridState,
                        peekThumbnail = vm::peekThumbnail,
                        loadThumbnail = vm::loadThumbnail,
                        onOpen = vm::openPreview,
                        onToggle = vm::toggle,
                        onSelection = vm::setSelection,
                        onToggleDay = vm::toggleDay,
                        onColumns = { n -> if (n in 2..6) vm.updateSettings { it.copy(gridColumns = n) } },
                    )
                }
            }
        }
    }
}

@Composable
private fun GalleryTitle(settings: AppSettings, source: SourceState, ui: UiState) {
    Column {
        Text("HifLift", style = MaterialTheme.typography.titleLarge)
        val indexing = ui.indexing
        val line = when {
            source.shared -> "Shared with HifLift"
            indexing != null -> "Reading photo details, ${indexing.first} of ${indexing.second}"
            source.photos.isNotEmpty() -> "${photos(source.photos.size)} on ${settings.sourceLabel ?: "card"}"
            else -> settings.sourceLabel ?: "Sony HIF to Ultra HDR"
        }
        Text(
            text = line,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SortMenu(current: SortOrder, onSort: (SortOrder) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.AutoMirrored.Filled.Sort, "Sort") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SortOrder.entries.forEach { order ->
                DropdownMenuItem(
                    text = { Text(order.label) },
                    onClick = { open = false; onSort(order) },
                    trailingIcon = { if (order == current) Icon(Icons.Default.Check, "Selected") },
                )
            }
        }
    }
}

/**
 * Everything that can be done next, in one place at the bottom where a thumb reaches it. Batch progress and
 * the selection share it, so photos can be queued while others convert.
 */
@Composable
private fun Dock(
    vm: MainViewModel,
    settings: AppSettings,
    batch: BatchUiState,
    selected: Set<String>,
    newCount: Int,
    onShare: (BatchUiState.Finished) -> Unit,
    onOpenResults: (BatchUiState.Finished) -> Unit,
) {
    val selecting = selected.isNotEmpty()
    val showNew = !selecting && newCount > 0 && batch is BatchUiState.Idle
    if (batch is BatchUiState.Idle && !selecting && !showNew) return
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
    ) {
        Column(
            Modifier.fillMaxWidth().animateContentSize().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (batch) {
                BatchUiState.Idle -> Unit
                is BatchUiState.Running -> RunningRow(batch, vm::cancelBatch)
                is BatchUiState.Finished -> FinishedPanel(batch, onShare, onOpenResults, vm::retryFailed, vm::dismissBatchResult)
            }
            if (selecting) {
                if (batch !is BatchUiState.Idle) HorizontalDivider()
                val estimate = remember(selected, settings) { vm.estimate(selected) }
                DockAction(
                    title = buildString {
                        append(photos(selected.size))
                        append(if (estimate.fromHistory) ", about " else ", up to ")
                        append(formatBytes(estimate.bytes))
                        if (estimate.millis >= 60_000) append(", ${formatEta(estimate.millis)}")
                    },
                    detail = recipeText(settings),
                    action = if (batch is BatchUiState.Running) "Add to queue" else "Convert",
                    onAction = vm::convertSelected,
                )
            } else if (showNew) {
                DockAction(
                    title = if (newCount == 1) "1 new photo" else "$newCount new photos",
                    detail = recipeText(settings),
                    action = if (newCount == 1) "Convert" else "Convert all",
                    onAction = vm::convertNew,
                    onDismiss = vm::dismissNewPhotos,
                )
            }
        }
    }
}

@Composable
private fun DockAction(title: String, detail: String, action: String, onAction: () -> Unit, onDismiss: (() -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onDismiss != null) TextButton(onClick = onDismiss) { Text("Later") }
        Button(onClick = onAction) { Text(action) }
    }
}

@Composable
private fun RunningRow(b: BatchUiState.Running, onCancel: () -> Unit) {
    val progress = if (b.total > 0) b.done.toFloat() / b.total else 0f
    Row(verticalAlignment = Alignment.CenterVertically) {
        SunriseMeter(progress, Modifier.size(44.dp))
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(
                text = if (b.total > 0) "Converting, ${b.done} of ${b.total} done" else "Getting ready",
                style = MaterialTheme.typography.titleSmall,
            )
            val detail = buildList {
                if (b.etaMillis > 0) add("${formatEta(b.etaMillis)} left") else if (b.currentName.isNotEmpty()) add(b.currentName)
                if (b.failed > 0) add("${b.failed} failed")
                if (b.queuedBatches > 0) add(if (b.queuedBatches == 1) "1 more batch queued" else "${b.queuedBatches} more batches queued")
            }.joinToString(", ")
            if (detail.isNotEmpty()) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
        }
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun FinishedPanel(
    b: BatchUiState.Finished,
    onShare: (BatchUiState.Finished) -> Unit,
    onOpen: (BatchUiState.Finished) -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    var showFailures by remember(b.jobId) { mutableStateOf(false) }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val title = buildList {
                    if (b.converted > 0 || b.failed + b.skipped == 0) add("${b.converted} converted")
                    if (b.skipped > 0) add("${b.skipped} skipped")
                    if (b.failed > 0) add("${b.failed} failed")
                }.joinToString(", ")
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (b.converted > 0 && b.bytesIn > 0) {
                    Text(
                        "${formatBytes(b.bytesIn)} of HIF became ${formatBytes(b.bytesOut)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (b.error != null) {
                    Text(b.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
            IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Dismiss") }
        }
        if (showFailures) {
            Column(Modifier.height(140.dp).verticalScroll(rememberScrollState())) {
                b.failures.forEach { (item, why) ->
                    Text("${item.name}: $why", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 3.dp))
                }
            }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (b.outputUris.isNotEmpty()) {
                Button(onClick = { onShare(b) }) { Text("Share") }
                OutlinedButton(onClick = { onOpen(b) }) { Text("View") }
            }
            if (b.failures.isNotEmpty()) {
                OutlinedButton(onClick = onRetry) { Text("Retry ${b.failures.size}") }
                TextButton(onClick = { showFailures = !showFailures }) { Text(if (showFailures) "Hide reasons" else "Why?") }
            }
        }
    }
}

@Composable
private fun Scanning(found: Int) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        LinearProgressIndicator(Modifier.width(160.dp))
        Spacer(Modifier.height(16.dp))
        Text(if (found == 0) "Looking for HIF photos" else "${photos(found)} found so far", style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Message(
    title: String,
    body: String,
    action: String,
    onAction: () -> Unit,
    secondAction: String? = null,
    onSecondAction: () -> Unit = {},
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 40.dp, vertical = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        SunriseMeter(0.55f, Modifier.size(112.dp))
        Spacer(Modifier.height(20.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAction) { Text(action) }
        if (secondAction != null) TextButton(onClick = onSecondAction) { Text(secondAction) }
    }
}

/** Shows [message], then reports it as seen. A newer message replaces it straight away. */
@Composable
fun MessageEffect(message: String?, host: SnackbarHostState, onShown: () -> Unit) {
    LaunchedEffect(message) {
        if (message != null) {
            host.showSnackbar(message)
            onShown()
        }
    }
}

package app.hiflift

import android.Manifest
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hiflift.data.PhotoItem
import app.hiflift.engine.PixelPool
import app.hiflift.ui.BatchUiState
import app.hiflift.ui.DarkroomTheme
import app.hiflift.ui.DuplicatePrompt
import app.hiflift.ui.GalleryScreen
import app.hiflift.ui.GridEntry
import app.hiflift.ui.HifLiftTheme
import app.hiflift.ui.MainViewModel
import app.hiflift.ui.MessageEffect
import app.hiflift.ui.PreviewScreen
import app.hiflift.ui.SettingsSheet
import app.hiflift.ui.photos
import app.hiflift.work.DuplicatePolicy
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // After a rotation the view model already has these photos.
        if (savedInstanceState == null) handleIncoming(intent)
        setContent { App() }
    }

    @Composable
    private fun App() {
        // Settings arrive within a few milliseconds. Waiting for them avoids drawing the wrong theme first.
        val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
        val source by vm.source.collectAsStateWithLifecycle()
        val model by vm.gallery.collectAsStateWithLifecycle()
        val selected by vm.selected.collectAsStateWithLifecycle()
        val filter by vm.filter.collectAsStateWithLifecycle()
        val batch by vm.batch.collectAsStateWithLifecycle()
        val ui by vm.ui.collectAsStateWithLifecycle()
        val meta by vm.meta.collectAsStateWithLifecycle()
        val historyCount by vm.historyCount.collectAsStateWithLifecycle()

        val pickSource = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) vm.onSourceTreePicked(uri)
        }
        val pickOutput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) vm.onSdOutputTreePicked(uri)
        }
        val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
        // Asked when the first batch starts, which is when a progress notification means something.
        LaunchedEffect(batch is BatchUiState.Running) {
            val granted = ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
            if (batch is BatchUiState.Running && granted != PackageManager.PERMISSION_GRANTED) {
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // Kept above both screens so the grid is where you left it after closing a photo.
        val grid = rememberLazyGridState()
        val snackbar = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()

        HifLiftTheme(wallpaperColors = settings.wallpaperColors) {
            MessageEffect(ui.message, snackbar, vm::clearMessage)
            AnimatedContent(
                targetState = ui.preview,
                contentKey = { it != null },
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(140)) },
                label = "screen",
            ) { preview ->
                if (preview != null) {
                    DarkroomTheme {
                        PreviewScreen(
                            vm = vm,
                            preview = preview,
                            settings = settings,
                            meta = meta,
                            selected = selected,
                            snackbar = snackbar,
                            onLeave = { item ->
                                val at = model.entries.indexOfFirst { it is GridEntry.Photo && it.photo.key == item.stableKey }
                                val visible = grid.layoutInfo.visibleItemsInfo.any { it.key == item.stableKey }
                                if (at >= 0 && !visible) scope.launch { grid.scrollToItem(at) }
                            },
                        )
                    }
                } else {
                    GalleryScreen(
                        vm = vm,
                        settings = settings,
                        source = source,
                        model = model,
                        selected = selected,
                        filter = filter,
                        batch = batch,
                        ui = ui,
                        gridState = grid,
                        snackbar = snackbar,
                        onPickSource = { pickSource.launch(null) },
                        onShare = { share(it.outputUris) },
                        onOpenResults = { open(it.outputUris) },
                    )
                }
            }
            if (ui.showSettings) {
                SettingsSheet(
                    settings = settings,
                    historyCount = historyCount,
                    onChange = vm::updateSettings,
                    onPickOutputFolder = { pickOutput.launch(null) },
                    onClearHistory = vm::clearHistory,
                    onDismiss = { vm.setShowSettings(false) },
                )
            }
            ui.duplicatePrompt?.let { DuplicateDialog(it, vm::answerDuplicates) }
        }
    }

    @Composable
    private fun DuplicateDialog(prompt: DuplicatePrompt, onAnswer: (DuplicatePolicy?) -> Unit) {
        val single = prompt.total == 1
        AlertDialog(
            onDismissRequest = { onAnswer(null) },
            title = { Text(if (single) "Already converted" else "${prompt.alreadyConverted} of ${prompt.total} already converted") },
            text = {
                Text(
                    when {
                        single -> "${prompt.items.first().name} was converted before. Replace that copy, or keep both?"
                        prompt.new > 0 -> "Convert only the ${prompt.new} new ones, or replace the earlier copies as well?"
                        else -> "Replace the earlier copies, or keep both?"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = { onAnswer(DuplicatePolicy.REPLACE) }) { Text(if (single) "Replace" else "Replace all") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { onAnswer(null) }) { Text("Cancel") }
                    if (prompt.new > 0) {
                        TextButton(onClick = { onAnswer(DuplicatePolicy.SKIP) }) { Text("Convert ${photos(prompt.new)}") }
                    } else {
                        TextButton(onClick = { onAnswer(DuplicatePolicy.KEEP_BOTH) }) { Text("Keep both") }
                    }
                }
            },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        vm.onResume()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            vm.trimMemory()
            PixelPool.trim()
        }
    }

    private fun handleIncoming(intent: Intent?) {
        val uris = when (intent?.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        vm.onIncomingUris(uris)
    }

    private fun share(uris: List<Uri>) {
        if (uris.isEmpty()) return
        // A few hundred links do not fit in one intent.
        val some = uris.take(MAX_SHARED)
        val send = if (some.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, some.first())
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(some))
        }
        send.type = "image/*"
        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val title = if (some.size < uris.size) "Share the first ${some.size} photos" else "Share ${photos(some.size)}"
        startActivity(Intent.createChooser(send, title))
    }

    private fun open(uris: List<Uri>) {
        val first = uris.firstOrNull() ?: return
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(first, contentResolver.getType(first) ?: "image/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(view) }
    }

    private companion object {
        const val MAX_SHARED = 100
    }
}

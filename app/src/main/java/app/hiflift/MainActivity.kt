package app.hiflift

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hiflift.ui.GalleryScreen
import app.hiflift.ui.HifLiftTheme
import app.hiflift.ui.MainViewModel
import app.hiflift.ui.PreviewScreen
import app.hiflift.ui.SettingsSheet
import app.hiflift.work.DuplicatePolicy

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            HifLiftTheme {
                val state by vm.state.collectAsStateWithLifecycle()

                val notifPermission = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission()
                ) { /* User choice respected */ }

                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }

                val pickSource = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocumentTree()
                ) { uri -> if (uri != null) vm.onSourceTreePicked(uri) }

                val pickSdOutput = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocumentTree()
                ) { uri -> if (uri != null) vm.onSdOutputTreePicked(uri) }

                val preview = state.previewItem
                if (preview != null) {
                    PreviewScreen(
                        item = preview,
                        settings = state.settings,
                        onClose = vm::closePreview,
                        onFormatChange = vm::setFormat,
                        onQualityChange = vm::setQuality,
                        onSdrStyleChange = vm::setSdrStyle,
                        onHdrBoostChange = vm::setHdrBoost,
                        onConvert = { vm.convertSingle(preview) },
                    )
                } else {
                    GalleryScreen(
                        state = state,
                        loadThumbnail = vm::loadThumbnail,
                        onPickSource = { pickSource.launch(null) },
                        onRefresh = vm::refreshSource,
                        onOpenSettings = { vm.setShowSettings(true) },
                        onFilterChange = vm::setFilter,
                        onToggleSelect = vm::toggleSelect,
                        onSelectAll = vm::selectAllVisible,
                        onClearSelection = vm::clearSelection,
                        onOpenPreview = vm::openPreview,
                        onConvertSelected = vm::convertSelected,
                        onConvertNew = vm::convertNewPhotos,
                        onDismissBanner = vm::dismissBanner,
                        onCancelBatch = vm::cancelBatch,
                        onDismissBatchResult = vm::dismissBatchResult,
                        onShareUris = ::shareUris,
                        onOpenGallery = ::openGallery,
                        onClearMessage = vm::clearMessage,
                    )
                }

                if (state.showSettings) {
                    SettingsSheet(
                        settings = state.settings,
                        onDismiss = { vm.setShowSettings(false) },
                        onFormatChange = vm::setFormat,
                        onQualityChange = vm::setQuality,
                        onSdrStyleChange = vm::setSdrStyle,
                        onDestinationModeChange = vm::setDestinationMode,
                        onPickSdOutputFolder = { pickSdOutput.launch(null) },
                        onSubfolderChange = vm::setPhoneSubfolder,
                        onFilenameTemplateChange = vm::setFilenameTemplate,
                        onSkipConvertedChange = vm::setSkipConverted,
                        onCopyPairedArwChange = vm::setCopyPairedArw,
                        onTenBitHeicChange = vm::setTenBitHeic,
                        onHdrBoostChange = vm::setHdrBoost,
                        onClearHistory = vm::clearConvertedHistory,
                    )
                }

                val dup = state.duplicatePrompt
                if (dup != null) {
                    AlertDialog(
                        onDismissRequest = vm::dismissDuplicatePrompt,
                        title = {
                            Text(
                                if (dup.isSingle) "Already converted"
                                else "${dup.alreadyConvertedCount} of ${dup.totalCount} already converted"
                            )
                        },
                        text = {
                            Text(
                                if (dup.isSingle) {
                                    "\"${dup.items.first().name}\" was already converted. Do you want to replace the existing photo in Gallery or keep both?"
                                } else if (dup.newCount > 0) {
                                    "${dup.alreadyConvertedCount} selected photo${if (dup.alreadyConvertedCount == 1) "" else "s"} were already converted. Skip them and convert only the ${dup.newCount} new ones, or replace them in Gallery?"
                                } else {
                                    "All ${dup.totalCount} selected photos were already converted. Replace them in Gallery or keep both copies?"
                                }
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = { vm.confirmDuplicatePolicy(DuplicatePolicy.REPLACE) }) {
                                Text(if (dup.isSingle) "Replace in Gallery" else "Replace all")
                            }
                        },
                        dismissButton = {
                            Row {
                                TextButton(onClick = vm::dismissDuplicatePrompt) {
                                    Text("Cancel")
                                }
                                if (!dup.isSingle && dup.newCount > 0) {
                                    TextButton(onClick = { vm.confirmDuplicatePolicy(DuplicatePolicy.SKIP) }) {
                                        Text("Skip ${dup.alreadyConvertedCount}")
                                    }
                                } else {
                                    TextButton(onClick = { vm.confirmDuplicatePolicy(DuplicatePolicy.KEEP_BOTH) }) {
                                        Text("Keep both")
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val uris = when (intent.action) {
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> emptyList()
        }
        if (uris.isNotEmpty()) {
            vm.onIncomingUris(uris)
        }
    }

    private fun shareUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val shareIntent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        startActivity(Intent.createChooser(shareIntent, "Share converted photos"))
    }

    private fun openGallery() {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            type = "image/*"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        runCatching { startActivity(intent) }
    }
}

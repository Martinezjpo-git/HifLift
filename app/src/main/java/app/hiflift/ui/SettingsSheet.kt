package app.hiflift.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.hiflift.data.AppSettings
import app.hiflift.data.DestinationMode
import app.hiflift.data.DuplicateMode
import app.hiflift.data.OutputWriter
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.OutputSize
import app.hiflift.engine.SdrStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: AppSettings,
    historyCount: Int,
    onChange: ((AppSettings) -> AppSettings) -> Unit,
    onPickOutputFolder: () -> Unit,
    onClearHistory: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).navigationBarsPadding().padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Section("Format") {
                ChoiceChips(OutputFormat.entries, settings.outputFormat, { it.shortLabel }, { v -> onChange { it.copy(outputFormat = v) } })
                Note(settings.outputFormat.description)
                ChoiceChips(OutputSize.entries, settings.outputSize, { it.label }, { v -> onChange { it.copy(outputSize = v) } })
                Note(settings.outputSize.description)
                if (settings.outputFormat.isHeic) {
                    SwitchRow(
                        title = "Match the camera's file size",
                        detail = "Picks the best quality that keeps each photo about as large as the original.",
                        checked = settings.matchSourceSize,
                        onChange = { v -> onChange { it.copy(matchSourceSize = v) } },
                    )
                }
                if (!settings.matchesSize) {
                    QualitySlider(settings.activeQuality, { v -> onChange { it.withActiveQuality(v) } }, from = if (settings.outputFormat == OutputFormat.MAX_JPEG) 90 else 60)
                }
                if (settings.outputFormat == OutputFormat.MAX_JPEG) {
                    SwitchRow(
                        title = "Full-colour HDR",
                        detail = "Keeps bright colours saturated. Turn off only if your gallery app doesn't show these photos in HDR.",
                        checked = settings.colourHdr,
                        onChange = { v -> onChange { it.copy(colourHdr = v) } },
                    )
                }
            }
            Section("Look") {
                ChoiceChips(SdrStyle.entries, settings.sdrStyle, { it.label }, { v -> onChange { it.copy(sdrStyle = v) } })
                Note(settings.sdrStyle.description)
                SwitchRow(
                    title = "HDR boost for SDR photos",
                    detail = "Simulates HDR by brightening highlights. For real HDR, turn on HLG Still Image in the camera and shoot HEIF without RAW.",
                    checked = settings.hdrBoost,
                    onChange = { v -> onChange { it.copy(hdrBoost = v) } },
                )
            }
            HorizontalDivider()
            Section("Save to") {
                ChoiceChips(DestinationMode.entries, settings.destinationMode, { it.label }, { v -> onChange { it.copy(destinationMode = v) } })
                if (settings.destinationMode == DestinationMode.SD_CARD_FOLDER) {
                    OutlinedButton(onClick = onPickOutputFolder, modifier = Modifier.fillMaxWidth()) {
                        Text(settings.sdOutputLabel?.let { "Folder: $it" } ?: "Choose output folder")
                    }
                }
                TemplateField("Folder", settings.phoneSubfolder) { v -> onChange { it.copy(phoneSubfolder = v) } }
                TemplateField("File name", settings.filenameTemplate) { v -> onChange { it.copy(filenameTemplate = v) } }
                Note("You can use ${OutputWriter.tokens.joinToString(" ")}")
                Note("Example: ${examplePath(settings)}")
            }
            Section("If a photo was converted before") {
                ChoiceChips(DuplicateMode.entries, settings.duplicateMode, { it.label }, { v -> onChange { it.copy(duplicateMode = v) } })
                if (historyCount > 0) {
                    TextButton(onClick = { confirmClear = true }) { Text("Forget conversion history ($historyCount)") }
                }
            }
            HorizontalDivider()
            SwitchRow(
                title = "Copy the RAW file too",
                detail = "Copies the matching .ARW next to each converted photo. On the phone it goes to Downloads.",
                checked = settings.copyPairedArw,
                onChange = { v -> onChange { it.copy(copyPairedArw = v) } },
            )
            SwitchRow(
                title = "10-bit files for SDR photos",
                detail = "HEIC only, with the Natural look and HDR boost off. Samsung Gallery shows a black screen when you zoom in on these files.",
                checked = settings.tenBitHeic,
                onChange = { v -> onChange { it.copy(tenBitHeic = v) } },
            )
            SwitchRow(
                title = "Use wallpaper colours",
                detail = "Off keeps the app neutral grey, which is better for judging colour.",
                checked = settings.wallpaperColors,
                onChange = { v -> onChange { it.copy(wallpaperColors = v) } },
            )
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Forget conversion history?") },
            text = { Text("All photos on the card will count as new again. Converted files are not deleted.") },
            confirmButton = { TextButton(onClick = { confirmClear = false; onClearHistory() }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

private fun examplePath(s: AppSettings): String {
    val now = System.currentTimeMillis()
    val folder = OutputWriter.resolveSubfolder(s.phoneSubfolder, now)
    val file = OutputWriter.resolveFilename(s.filenameTemplate, "DSC01234", now, 1, s.outputFormat.extension)
    val root = if (s.destinationMode == DestinationMode.PHONE_GALLERY) "Pictures" else s.sdOutputLabel ?: "Output folder"
    return listOf(root, folder, file).filter { it.isNotEmpty() }.joinToString("/")
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun Note(text: String) =
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/** Shows its own text while typing. Waiting for each letter to come back from storage drops some of them. */
@Composable
private fun TemplateField(label: String, saved: String, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(saved) }
    OutlinedTextField(
        value = text,
        onValueChange = {
            text = it
            onSave(it)
        },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

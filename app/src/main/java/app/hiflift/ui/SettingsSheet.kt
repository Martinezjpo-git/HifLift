package app.hiflift.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.hiflift.data.AppSettings
import app.hiflift.data.DestinationMode
import app.hiflift.data.OutputWriter
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.SdrStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    settings: AppSettings,
    onDismiss: () -> Unit,
    onFormatChange: (OutputFormat) -> Unit,
    onQualityChange: (Int) -> Unit,
    onSdrStyleChange: (SdrStyle) -> Unit,
    onDestinationModeChange: (DestinationMode) -> Unit,
    onPickSdOutputFolder: () -> Unit,
    onSubfolderChange: (String) -> Unit,
    onFilenameTemplateChange: (String) -> Unit,
    onSkipConvertedChange: (Boolean) -> Unit,
    onCopyPairedArwChange: (Boolean) -> Unit,
    onTenBitHeicChange: (Boolean) -> Unit,
    onHdrBoostChange: (Boolean) -> Unit,
    onClearHistory: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Conversion Settings",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )

            // Output format
            Text("Output format", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutputFormat.entries.forEach { fmt ->
                    FilterChip(
                        selected = settings.outputFormat == fmt,
                        onClick = { onFormatChange(fmt) },
                        label = { Text(fmt.shortLabel) },
                    )
                }
            }
            Text(
                text = settings.outputFormat.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Quality
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Quality", style = MaterialTheme.typography.titleSmall)
                Text("${settings.quality}%", style = MaterialTheme.typography.labelLarge)
            }
            Slider(
                value = settings.quality.toFloat(),
                onValueChange = { onQualityChange(it.toInt()) },
                valueRange = 60f..100f,
            )

            // Tone mapping / look style
            Text("Look & tone mapping", style = MaterialTheme.typography.titleSmall)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SdrStyle.entries.forEach { style ->
                    FilterChip(
                        selected = settings.sdrStyle == style,
                        onClick = { onSdrStyleChange(style) },
                        label = { Text(style.label) },
                    )
                }
            }
            Text(
                text = settings.sdrStyle.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            // Destination
            Text("Save destination", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DestinationMode.entries.forEach { mode ->
                    FilterChip(
                        selected = settings.destinationMode == mode,
                        onClick = { onDestinationModeChange(mode) },
                        label = { Text(mode.label) },
                    )
                }
            }
            Text(
                text = "Originals on your SD card are never modified or deleted.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (settings.destinationMode == DestinationMode.SD_CARD_FOLDER) {
                OutlinedButton(
                    onClick = onPickSdOutputFolder,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                    Spacer(Modifier.padding(horizontal = 4.dp))
                    Text(settings.sdOutputLabel?.let { "SD output: $it" } ?: "Choose SD card output folder")
                }
            }

            // Folder & filename templates
            OutlinedTextField(
                value = settings.phoneSubfolder,
                onValueChange = onSubfolderChange,
                label = { Text("Subfolder template (tokens: {date})") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = settings.filenameTemplate,
                onValueChange = onFilenameTemplateChange,
                label = { Text("Filename template ({name}, {date}, {seq})") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val now = System.currentTimeMillis()
            val samplePath = "${OutputWriter.resolveSubfolder(settings.phoneSubfolder, now)}/" +
                OutputWriter.resolveFilename(
                    template = settings.filenameTemplate,
                    originalStem = "DSC01234",
                    captureTimeMillis = now,
                    sequenceIndex = 1,
                    extension = settings.outputFormat.extension,
                )
            Text(
                text = "Example: Pictures/$samplePath",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()

            // Toggles
            ToggleRow(
                title = "HDR Boost for SDR photos",
                subtitle = "Generates an HDR gain map from 10-bit Sony highlights so photos glow in Super HDR on your S24 Ultra screen and Samsung Gallery",
                checked = settings.hdrBoost,
                onCheckedChange = onHdrBoostChange,
            )
            ToggleRow(
                title = "10-bit HEIC (archival)",
                subtitle = "Preserves full 10-bit depth, but Samsung Gallery's zoom-in tile viewer has a bug with 10-bit HEIC (Google Photos & Windows work fine)",
                checked = settings.tenBitHeic,
                onCheckedChange = onTenBitHeicChange,
            )
            ToggleRow(
                title = "Skip already converted files",
                subtitle = "Recognises files already converted from this card (${settings.convertedKeys.size} tracked)",
                checked = settings.skipAlreadyConverted,
                onCheckedChange = onSkipConvertedChange,
            )
            ToggleRow(
                title = "Copy paired .ARW alongside",
                subtitle = "When shooting RAW+HIF, also copy the matching .ARW file",
                checked = settings.copyPairedArw,
                onCheckedChange = onCopyPairedArwChange,
            )

            if (settings.convertedKeys.isNotEmpty()) {
                TextButton(onClick = onClearHistory) {
                    Text("Reset converted history (${settings.convertedKeys.size})")
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

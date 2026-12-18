package app.hiflift.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.HdrOn
import androidx.compose.material.icons.filled.Transform
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hiflift.data.AppSettings
import app.hiflift.data.PhotoItem
import app.hiflift.data.SourceScanner
import app.hiflift.engine.ConvertOptions
import app.hiflift.engine.HifConverter
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.SdrStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun PreviewScreen(
    item: PhotoItem,
    settings: AppSettings,
    onClose: () -> Unit,
    onFormatChange: (OutputFormat) -> Unit,
    onQualityChange: (Int) -> Unit,
    onSdrStyleChange: (SdrStyle) -> Unit,
    onHdrBoostChange: (Boolean) -> Unit,
    onConvert: () -> Unit,
) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current

    // Request HDR window mode while previewing so the S24 Ultra lights up gain map highlights.
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val prev = activity?.window?.colorMode
        activity?.window?.colorMode = ActivityInfo.COLOR_MODE_HDR
        onDispose {
            if (prev != null) activity.window.colorMode = prev
        }
    }

    var showHdr by remember { mutableStateOf(true) }
    var rawBytes by remember(item.uri) { mutableStateOf<ByteArray?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isHdrImage by remember { mutableStateOf(false) }
    var headroom by remember { mutableFloatStateOf(1f) }
    var isLoading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var estimatedSize by remember { mutableStateOf<Long?>(null) }

    var zoom by remember(item.uri) { mutableFloatStateOf(1f) }
    var pan by remember(item.uri) { mutableStateOf(Offset.Zero) }

    // Load source bytes once per photo
    LaunchedEffect(item.uri) {
        isLoading = true
        errorText = null
        rawBytes = withContext(Dispatchers.IO) {
            runCatching { SourceScanner.readAllBytes(context, item.uri) }.getOrNull()
        }
        if (rawBytes == null) {
            isLoading = false
            errorText = "Couldn't read ${item.name}"
        }
    }

    // Re-render preview whenever bytes, look style, HDR boost, or Before/After toggle changes
    LaunchedEffect(rawBytes, settings.sdrStyle, settings.hdrBoost, showHdr) {
        val bytes = rawBytes ?: return@LaunchedEffect
        isLoading = true
        errorText = null
        val isSourceHdr = item.isHdr == true
        val effectiveStyle = if (!isSourceHdr && !showHdr) SdrStyle.NATURAL else settings.sdrStyle
        val res = runCatching {
            HifConverter.decodePreview(
                bytes = bytes,
                maxDim = 4096,
                style = effectiveStyle,
                makeGainmap = showHdr,
                hdrBoost = settings.hdrBoost && showHdr,
            )
        }
        res.onSuccess { r ->
            val old = previewBitmap
            previewBitmap = r.base
            isHdrImage = r.isHdr || (item.isHdr == true)
            headroom = r.headroom
            isLoading = false
            old?.recycle()
        }.onFailure { t ->
            isLoading = false
            errorText = t.message ?: "Failed to decode HIF"
        }
    }

    // Estimate output file size (debounced when dragging the quality slider)
    LaunchedEffect(rawBytes, settings.outputFormat, settings.quality, settings.sdrStyle, settings.hdrBoost) {
        val bytes = rawBytes ?: return@LaunchedEffect
        estimatedSize = null
        delay(250)
        estimatedSize = runCatching {
            HifConverter.estimateOutputSize(
                bytes = bytes,
                options = ConvertOptions(
                    format = settings.outputFormat,
                    quality = settings.quality,
                    sdrStyle = settings.sdrStyle,
                    hdrBoost = settings.hdrBoost,
                ),
            )
        }.getOrNull()
    }

    DisposableEffect(Unit) {
        onDispose { previewBitmap?.recycle() }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black,
        contentColor = Color.White,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            // Interactive zoomable image canvas (up to 10x zoom on 4096px detail)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(item.uri) {
                        detectTransformGestures { _, panChange, zoomChange, _ ->
                            val nextZoom = (zoom * zoomChange).coerceIn(1f, 10f)
                            zoom = nextZoom
                            pan = if (nextZoom > 1f) pan + panChange else Offset.Zero
                        }
                    }
                    .pointerInput(item.uri) {
                        detectTapGestures(
                            onDoubleTap = {
                                when {
                                    zoom < 2.2f -> zoom = 3f
                                    zoom < 5.0f -> zoom = 6f
                                    else -> { zoom = 1f; pan = Offset.Zero }
                                }
                            }
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                val bmp = previewBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = item.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = zoom,
                                scaleY = zoom,
                                translationX = pan.x,
                                translationY = pan.y,
                            ),
                    )
                }
                if (isLoading) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
                if (errorText != null) {
                    Text(
                        text = errorText!!,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(24.dp),
                    )
                }
            }

            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color.Black.copy(alpha = 0.65f))
                    .statusBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildList {
                        if (item.width > 0) add("${item.width}×${item.height}")
                        if (item.sizeBytes > 0) add("HIF ${formatBytes(item.sizeBytes)}")
                        if (isHdrImage) add(String.format(Locale.US, "HDR %.1fx", headroom))
                    }.joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(meta, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                    }
                }
                // Before/After toggle: HDR vs SDR base for HDR photos, Styled vs Original for SDR photos
                FilterChip(
                    selected = showHdr,
                    onClick = { showHdr = !showHdr },
                    label = {
                        Text(
                            if (isHdrImage) {
                                if (showHdr) "HDR" else "SDR base"
                            } else {
                                if (showHdr) settings.sdrStyle.label else "Original"
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(Icons.Default.HdrOn, contentDescription = null)
                    },
                )
            }

            // Bottom controls sheet
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                if (item.exifSummary.isNotBlank()) {
                    Text(
                        text = item.exifSummary.replace("\n", "  ·  "),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.LightGray,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                }

                // Look / tone-mapping style picker
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Look", style = MaterialTheme.typography.labelMedium, color = Color.LightGray)
                    SdrStyle.entries.forEach { style ->
                        FilterChip(
                            selected = settings.sdrStyle == style,
                            onClick = { onSdrStyleChange(style); showHdr = true },
                            label = { Text(style.label) },
                        )
                    }
                }

                // Format picker + HDR Boost toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Format", style = MaterialTheme.typography.labelMedium, color = Color.LightGray)
                    OutputFormat.entries.forEach { fmt ->
                        FilterChip(
                            selected = settings.outputFormat == fmt,
                            onClick = { onFormatChange(fmt) },
                            label = { Text(fmt.shortLabel) },
                        )
                    }
                    FilterChip(
                        selected = settings.hdrBoost,
                        onClick = { onHdrBoostChange(!settings.hdrBoost); showHdr = true },
                        label = { Text("HDR Boost") },
                        leadingIcon = { Icon(Icons.Default.HdrOn, contentDescription = null) },
                    )
                }

                // Quality slider + estimated output size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Quality ${settings.quality}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                    )
                    Spacer(Modifier.width(12.dp))
                    Slider(
                        value = settings.quality.toFloat(),
                        onValueChange = { onQualityChange(it.toInt()) },
                        valueRange = 60f..100f,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = estimatedSize?.let { "~${formatBytes(it)}" } ?: "…",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Spacer(Modifier.height(4.dp))
                Button(
                    onClick = {
                        onConvert()
                        onClose()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Transform, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Convert to ${settings.outputFormat.shortLabel}")
                }
            }
        }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

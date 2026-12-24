package app.hiflift.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.hiflift.data.AppSettings
import app.hiflift.data.PhotoItem
import app.hiflift.data.PhotoMeta
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.OutputSize
import app.hiflift.engine.PreviewSession
import app.hiflift.engine.RenderResult
import app.hiflift.engine.SdrStyle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PreviewScreen(
    vm: MainViewModel,
    preview: PreviewState,
    settings: AppSettings,
    meta: Map<String, PhotoMeta>,
    selected: Set<String>,
    snackbar: SnackbarHostState,
    onLeave: (PhotoItem) -> Unit,
) {
    val context = LocalContext.current
    val pager = rememberPagerState(preview.startIndex) { preview.photos.size }
    val current = preview.photos[pager.currentPage.coerceIn(preview.photos.indices)]
    val close = {
        onLeave(current)
        vm.closePreview()
    }
    BackHandler(onBack = close)

    // Ask for the extended brightness range while a photo fills the screen.
    DisposableEffect(Unit) {
        val window = (context as? Activity)?.window
        val before = window?.colorMode
        window?.colorMode = ActivityInfo.COLOR_MODE_HDR
        onDispose { if (window != null && before != null) window.colorMode = before }
    }

    // Decode what is on screen first, then the next photo.
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { page ->
            vm.previews.keepOnly(listOfNotNull(preview.photos.getOrNull(page), preview.photos.getOrNull(page + 1)))
            preview.photos.getOrNull(page)?.let(vm.previews::open)
            preview.photos.getOrNull(page + 1)?.let(vm.previews::open)
        }
    }

    var chrome by remember { mutableStateOf(true) }
    var compare by remember { mutableStateOf(false) }
    var split by remember { mutableFloatStateOf(0.5f) }
    val sessions = remember { mutableStateMapOf<String, PreviewSession>() }
    var result by remember { mutableStateOf<RenderResult?>(null) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            pageSpacing = 16.dp,
            key = { preview.photos[it].stableKey },
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val item = preview.photos[page]
            PhotoPage(
                vm = vm,
                item = item,
                active = page == pager.settledPage,
                settings = settings,
                compare = compare && page == pager.settledPage,
                split = split,
                onSplit = { split = it },
                onTap = { chrome = !chrome },
                onSession = { s -> if (s != null) sessions[item.stableKey] = s else sessions.remove(item.stableKey) },
                onResult = { r -> if (page == pager.settledPage) result = r },
            )
        }

        CompositionLocalProvider(LocalContentColor provides Color.White) {
            AnimatedVisibility(chrome, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
                TopBar(
                    item = current,
                    meta = meta[current.stableKey],
                    pager = pager,
                    headroom = result?.takeIf { it.isHdr }?.headroom,
                    isSelected = current.stableKey in selected,
                    onBack = close,
                    onToggle = { vm.toggle(current.stableKey) },
                )
            }
            Column(Modifier.align(Alignment.BottomCenter)) {
                SnackbarHost(snackbar)
                AnimatedVisibility(chrome, enter = fadeIn(), exit = fadeOut()) {
                    Controls(
                        vm = vm,
                        settings = settings,
                        session = sessions[current.stableKey],
                        photoKey = current.stableKey,
                        compare = compare,
                        onCompare = { compare = it },
                        onConvert = { vm.convertSingle(current) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PhotoPage(
    vm: MainViewModel,
    item: PhotoItem,
    active: Boolean,
    settings: AppSettings,
    compare: Boolean,
    split: Float,
    onSplit: (Float) -> Unit,
    onTap: () -> Unit,
    onSession: (PreviewSession?) -> Unit,
    onResult: (RenderResult?) -> Unit,
) {
    val zoom = remember { ZoomState() }
    val scope = rememberCoroutineScope()
    var session by remember { mutableStateOf<PreviewSession?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var shown by remember { mutableStateOf<Bitmap?>(null) }
    var plain by remember { mutableStateOf<Bitmap?>(null) }
    val thumb = remember { vm.peekThumbnail(item) }

    LaunchedEffect(active) {
        if (!active) {
            zoom.reset()
            session = null
            onSession(null)
            return@LaunchedEffect
        }
        onResult(null)
        try {
            session = vm.previews.open(item).await().also(onSession)
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "This photo could not be opened"
        }
    }

    // Changing the look only re-renders pixels that are already decoded.
    LaunchedEffect(session, settings.sdrStyle, settings.hdrBoost, settings.outputFormat, settings.colourHdr) {
        val s = session ?: return@LaunchedEffect
        try {
            val r = s.render(
                settings.sdrStyle,
                gainmap = settings.outputFormat != OutputFormat.SDR_HEIC,
                hdrBoost = settings.hdrBoost,
                colourHdr = settings.outputFormat == OutputFormat.MAX_JPEG && settings.colourHdr,
            )
            zoom.image = Size(r.base.width.toFloat(), r.base.height.toFloat())
            shown = r.base
            onResult(r)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "This photo could not be shown"
        }
    }

    // The other half of a comparison: the camera's own look without any HDR.
    LaunchedEffect(session, compare) {
        val s = session ?: return@LaunchedEffect
        if (compare && plain == null) {
            plain = runCatching { s.render(SdrStyle.NATURAL, gainmap = false, hdrBoost = false).base }.getOrNull()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { zoom.box = Size(it.width.toFloat(), it.height.toFloat()) }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = { at ->
                        scope.launch { zoom.doubleTap(at - Offset(size.width / 2f, size.height / 2f)) }
                    },
                )
            }
            .zoomGestures(zoom),
        contentAlignment = Alignment.Center,
    ) {
        val photo = shown ?: thumb
        if (photo != null) {
            val image = remember(photo) { photo.asImageBitmap() }
            Image(image, item.name, Modifier.fillMaxSize().zoomLayer(zoom), contentScale = ContentScale.Fit)
        }
        val before = plain
        if (compare && before != null && shown != null) {
            val image = remember(before) { before.asImageBitmap() }
            Box(
                Modifier.fillMaxSize().drawWithContent {
                    clipRect(right = size.width * split) { this@drawWithContent.drawContent() }
                }
            ) {
                Image(image, null, Modifier.fillMaxSize().zoomLayer(zoom), contentScale = ContentScale.Fit)
            }
            SplitHandle(split, constraints.maxWidth, onSplit)
        }
        if (error != null) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.background(Scrim, RoundedCornerShape(14.dp)).padding(20.dp)) {
                Text("Can't show ${item.name}", style = MaterialTheme.typography.titleSmall, color = Color.White)
                Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = Color.White)
            }
        } else if (active && shown == null) {
            LinearProgressIndicator(Modifier.width(120.dp))
        }
    }
}

/** Draggable divider: camera SDR on the left, the converted look on the right. */
@Composable
private fun SplitHandle(split: Float, widthPx: Int, onSplit: (Float) -> Unit) {
    var at by remember { mutableFloatStateOf(split) }
    Box(Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .offset { IntOffset((widthPx * split).roundToInt() - 24.dp.roundToPx(), 0) }
                .width(48.dp)
                .fillMaxHeight()
                .pointerInput(widthPx) {
                    detectHorizontalDragGestures(onDragStart = { }) { change, dx ->
                        change.consume()
                        at = (at + dx / widthPx).coerceIn(0.02f, 0.98f)
                        onSplit(at)
                    }
                }
                .semantics { contentDescription = "Comparison divider" },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.width(2.dp).fillMaxHeight().background(Color.White))
            Box(Modifier.size(26.dp).background(Sun, CircleShape).border(3.dp, Color.White, CircleShape))
        }
    }
}

@Composable
private fun TopBar(
    item: PhotoItem,
    meta: PhotoMeta?,
    pager: PagerState,
    headroom: Float?,
    isSelected: Boolean,
    onBack: () -> Unit,
    onToggle: () -> Unit,
) {
    var details by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().background(Scrim).statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp).animateContentSize(),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to grid") }
            Column(
                Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                    .clickable(onClickLabel = if (details) "Hide details" else "Show details") { details = !details }
                    .padding(vertical = 4.dp),
            ) {
                Text(item.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val camera = meta?.exifSummary?.lines()?.lastOrNull()?.replace("  ·  ", "  ").orEmpty()
                Text(
                    text = camera.ifEmpty { "${pager.currentPage + 1} of ${pager.pageCount}" },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFC8C8C8),
                    maxLines = 1,
                )
            }
            if (headroom != null) {
                Text(
                    text = String.format(Locale.US, "HDR %.1f×", headroom),
                    style = MaterialTheme.typography.labelMedium,
                    color = OnSun,
                    modifier = Modifier.background(Sun, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            IconButton(onClick = onToggle) {
                Icon(
                    imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "Deselect" else "Select for a batch",
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else Color.White,
                )
            }
        }
        if (details) {
            Column(Modifier.padding(start = 48.dp, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val lines = buildList {
                    meta?.exifSummary?.lines()?.dropLast(1)?.filter { it.isNotBlank() }?.let(::addAll)
                    if (meta != null && meta.width > 0) add("${meta.width} × ${meta.height}, ${formatBytes(item.sizeBytes)}, ${meta.transferLabel}")
                    if (meta != null && !meta.isHdr) add("Shot in SDR, so any HDR is simulated. HLG Still Image in the camera records real HDR.")
                    if (item.folderPath.isNotEmpty()) add(item.folderPath)
                    if (item.pairedArwName != null) add("With ${item.pairedArwName}")
                    add("Photo ${pager.currentPage + 1} of ${pager.pageCount}")
                }
                lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFFC8C8C8)) }
            }
        }
    }
}

@Composable
private fun Controls(
    vm: MainViewModel,
    settings: AppSettings,
    session: PreviewSession?,
    photoKey: String,
    compare: Boolean,
    onCompare: (Boolean) -> Unit,
    onConvert: () -> Unit,
) {
    var panel by remember { mutableStateOf(false) }
    var estimate by remember(photoKey) { mutableStateOf<Long?>(null) }
    val options = settings.toConvertOptions()
    LaunchedEffect(session, options) {
        val s = session ?: return@LaunchedEffect
        delay(150)
        estimate = try {
            s.estimateSize(options)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = 0.72f))
            .navigationBarsPadding()
            .padding(vertical = 12.dp)
            .animateContentSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        LookStrip(session, photoKey, settings.sdrStyle) { style -> vm.updateSettings { it.copy(sdrStyle = style) } }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = compare,
                onClick = { onCompare(!compare) },
                label = { Text("Compare") },
                leadingIcon = { Icon(Icons.Default.Compare, null, Modifier.size(18.dp)) },
            )
            // Only means something for SDR photos: HDR ones carry real highlight data.
            if (session?.isHdrSource == false && settings.outputFormat != OutputFormat.SDR_HEIC) {
                FilterChip(
                    selected = settings.hdrBoost,
                    onClick = { vm.updateSettings { it.copy(hdrBoost = !it.hdrBoost) } },
                    label = { Text("HDR boost") },
                )
            }
            FilterChip(
                selected = panel,
                onClick = { panel = !panel },
                label = { Text(outputText(settings)) },
                leadingIcon = { Icon(Icons.Default.Tune, null, Modifier.size(18.dp)) },
            )
        }

        if (panel) {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ChoiceChips(OutputFormat.entries, settings.outputFormat, { it.shortLabel }, { f -> vm.updateSettings { it.copy(outputFormat = f) } })
                ChoiceChips(OutputSize.entries, settings.outputSize, { it.label }, { s -> vm.updateSettings { it.copy(outputSize = s) } })
                if (settings.outputFormat.isHeic) {
                    FilterChip(
                        selected = settings.matchSourceSize,
                        onClick = { vm.updateSettings { it.copy(matchSourceSize = !it.matchSourceSize) } },
                        label = { Text("Match camera file size") },
                    )
                }
                if (!settings.matchesSize) {
                    QualitySlider(
                        settings.activeQuality,
                        { q -> vm.updateSettings { it.withActiveQuality(q) } },
                        Modifier.padding(top = 4.dp),
                        from = if (settings.outputFormat == OutputFormat.MAX_JPEG) 90 else 60,
                    )
                }
            }
        }

        Button(onClick = onConvert, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(52.dp)) {
            Text(estimate?.let { "Convert, about ${formatBytes(it)}" } ?: "Convert")
        }
    }
}

private fun outputText(s: AppSettings) = buildString {
    append(s.outputFormat.shortLabel)
    if (s.outputSize != OutputSize.FULL) append(" ${s.outputSize.label}")
    append(if (s.matchesSize) ", camera size" else ", ${s.activeQuality}")
}

/** The looks, each shown on the photo being viewed. */
@Composable
private fun LookStrip(session: PreviewSession?, photoKey: String, current: SdrStyle, onPick: (SdrStyle) -> Unit) {
    val thumbs = remember(photoKey) { mutableStateMapOf<SdrStyle, Bitmap>() }
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        for (style in SdrStyle.entries) {
            if (style !in thumbs) thumbs[style] = runCatching { s.renderThumb(style) }.getOrNull() ?: return@LaunchedEffect
        }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SdrStyle.entries.forEach { style ->
            val on = style == current
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.RadioButton) { onPick(style) }
                    .semantics { this.selected = on },
            ) {
                Box(
                    Modifier.size(width = 84.dp, height = 60.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFF2A2A2A))
                        .border(if (on) 3.dp else 0.dp, if (on) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(10.dp)),
                ) {
                    thumbs[style]?.let { bmp ->
                        val image = remember(bmp) { bmp.asImageBitmap() }
                        Image(image, null, Modifier.fillMaxSize().padding(if (on) 3.dp else 0.dp).clip(RoundedCornerShape(7.dp)), contentScale = ContentScale.Crop)
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    style.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (on) MaterialTheme.colorScheme.primary else Color(0xFFC8C8C8),
                )
            }
        }
    }
}

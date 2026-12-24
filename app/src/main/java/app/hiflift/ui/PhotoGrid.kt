package app.hiflift.ui

import android.graphics.Bitmap
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hiflift.data.PhotoItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * The photo grid. Tap opens (or toggles while selecting), a long press starts selecting, dragging on from
 * there selects everything passed over, and a pinch changes the number of columns.
 */
@Composable
fun PhotoGrid(
    model: GalleryModel,
    selected: Set<String>,
    columns: Int,
    state: LazyGridState,
    peekThumbnail: (PhotoItem) -> Bitmap?,
    loadThumbnail: suspend (PhotoItem) -> Bitmap?,
    onOpen: (String) -> Unit,
    onToggle: (String) -> Unit,
    onSelection: (Set<String>) -> Unit,
    onToggleDay: (List<String>) -> Unit,
    onColumns: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selecting = selected.isNotEmpty()
    val haptics = LocalHapticFeedback.current
    var autoScroll by remember { mutableFloatStateOf(0f) }

    // The gesture blocks below outlive single recompositions, so they read the latest values through these.
    val now by rememberUpdatedState(model)
    val nowSelected by rememberUpdatedState(selected)
    val nowColumns by rememberUpdatedState(columns)
    val open by rememberUpdatedState(onOpen)
    val toggle by rememberUpdatedState(onToggle)
    val select by rememberUpdatedState(onSelection)
    val setColumns by rememberUpdatedState(onColumns)

    fun photoAt(at: Offset): String? = state.layoutInfo.visibleItemsInfo.firstOrNull { info ->
        at.x >= info.offset.x && at.x < info.offset.x + info.size.width &&
            at.y >= info.offset.y && at.y < info.offset.y + info.size.height
    }?.key?.toString()?.takeIf { it in now.positions }

    LaunchedEffect(autoScroll != 0f) {
        while (isActive && autoScroll != 0f) {
            state.scrollBy(autoScroll)
            delay(10)
        }
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = state,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        contentPadding = PaddingValues(bottom = 24.dp),
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                // Two fingers: watched before the grid sees them, so a pinch does not scroll.
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var spread = 1f
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            spread *= event.calculateZoom()
                            if (spread > 1.3f) { setColumns(nowColumns - 1); spread = 1f }
                            if (spread < 0.77f) { setColumns(nowColumns + 1); spread = 1f }
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { at ->
                    photoAt(at)?.let { if (nowSelected.isNotEmpty()) toggle(it) else open(it) }
                }
            }
            .pointerInput(Unit) {
                var from = -1
                var before: Set<String> = emptySet()
                val edge = 72.dp.toPx()
                detectDragGesturesAfterLongPress(
                    onDragStart = { at ->
                        from = photoAt(at)?.let { now.positions[it] } ?: -1
                        if (from >= 0) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            before = nowSelected
                            select(before + now.photos[from].key)
                        }
                    },
                    onDragEnd = { from = -1; autoScroll = 0f },
                    onDragCancel = { from = -1; autoScroll = 0f },
                    onDrag = { change, _ ->
                        if (from >= 0) {
                            val y = change.position.y
                            autoScroll = when {
                                y < edge -> -(edge - y) / 6f
                                y > size.height - edge -> (y - (size.height - edge)) / 6f
                                else -> 0f
                            }
                            photoAt(change.position)?.let { now.positions[it] }?.let { to ->
                                val range = if (to >= from) from..to else to..from
                                select(before + range.mapNotNull { now.photos.getOrNull(it)?.key })
                            }
                            change.consume()
                        }
                    },
                )
            },
    ) {
        items(
            items = model.entries,
            key = { e -> when (e) { is GridEntry.Day -> e.key; is GridEntry.Photo -> e.photo.key } },
            span = { e -> if (e is GridEntry.Day) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
            contentType = { e -> e is GridEntry.Day },
        ) { entry ->
            when (entry) {
                is GridEntry.Day -> DayHeader(
                    title = entry.title,
                    count = entry.photoKeys.size,
                    selecting = selecting,
                    allSelected = selecting && selected.containsAll(entry.photoKeys),
                    onToggle = { onToggleDay(entry.photoKeys) },
                )
                is GridEntry.Photo -> PhotoTile(
                    photo = entry.photo,
                    selecting = selecting,
                    isSelected = entry.photo.key in selected,
                    showName = columns <= 3,
                    peekThumbnail = peekThumbnail,
                    loadThumbnail = loadThumbnail,
                    onOpen = onOpen,
                    onToggle = onToggle,
                    modifier = Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null),
                )
            }
        }
    }
}

@Composable
private fun DayHeader(title: String, count: Int, selecting: Boolean, allSelected: Boolean, onToggle: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(
            text = "$count",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 8.dp),
        )
        IconButton(onClick = onToggle) {
            Icon(
                imageVector = if (allSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                contentDescription = if (allSelected) "Deselect $title" else "Select $title",
                tint = when {
                    allSelected -> MaterialTheme.colorScheme.primary
                    selecting -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.outline
                },
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun PhotoTile(
    photo: GridPhoto,
    selecting: Boolean,
    isSelected: Boolean,
    showName: Boolean,
    peekThumbnail: (PhotoItem) -> Bitmap?,
    loadThumbnail: suspend (PhotoItem) -> Bitmap?,
    onOpen: (String) -> Unit,
    onToggle: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val item = photo.item
    var thumb by remember(photo.key) { mutableStateOf(peekThumbnail(item)) }
    LaunchedEffect(photo.key) { if (thumb == null) thumb = loadThumbnail(item) }

    val inset by animateDpAsState(if (isSelected) 10.dp else 0.dp, label = "inset")
    val corner by animateDpAsState(if (isSelected) 12.dp else 0.dp, label = "corner")
    val description = buildString {
        append(item.name)
        if (photo.meta?.isHdr == true) append(", HDR")
        if (photo.converted) append(", converted")
    }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .background(if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh)
            // Touch is handled by the grid. These are the same actions for TalkBack.
            .semantics(mergeDescendants = true) {
                contentDescription = description
                selected = isSelected
                onClick(if (selecting) "Select" else "Open") { if (selecting) onToggle(photo.key) else onOpen(photo.key); true }
                onLongClick("Select") { onToggle(photo.key); true }
            },
    ) {
        Box(Modifier.fillMaxSize().padding(inset).clip(RoundedCornerShape(corner))) {
            val bmp = thumb
            if (bmp != null) {
                val image = remember(bmp) { bmp.asImageBitmap() }
                Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            }
            Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                val stars = photo.meta?.rating ?: 0
                if (stars > 0) Mark("★$stars", Color.White, Scrim)
                if (item.pairedArwUri != null) Mark("RAW", Color.White, Scrim)
                if (photo.meta?.isHdr == true) Mark("HDR", OnSun, Sun)
            }
            if (photo.converted) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).size(18.dp)
                        .background(Scrim, CircleShape).padding(2.dp),
                )
            }
            if (showName || thumb == null) {
                Text(
                    text = item.stem,
                    fontSize = 10.sp,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                        .background(Scrim, RoundedCornerShape(3.dp)).padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
        if (selecting) {
            Icon(
                imageVector = if (isSelected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (isSelected) MaterialTheme.colorScheme.primary else Color.White,
                modifier = Modifier.padding(5.dp).size(22.dp)
                    .background(if (isSelected) MaterialTheme.colorScheme.surface else Scrim, CircleShape),
            )
        }
    }
}

@Composable
private fun Mark(text: String, color: Color, background: Color) {
    Text(
        text = text,
        color = color,
        fontSize = 9.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.background(background, RoundedCornerShape(3.dp)).padding(horizontal = 4.dp),
    )
}

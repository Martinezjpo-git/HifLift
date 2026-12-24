package app.hiflift.ui

import androidx.compose.runtime.Immutable
import app.hiflift.data.PhotoItem
import app.hiflift.data.PhotoMeta
import app.hiflift.data.SortOrder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

enum class PhotoFilter(val label: String) {
    ALL("All"),
    NEW_ONLY("New"),
    HDR_ONLY("HDR"),
    RATED("Rated"),
    WITH_RAW("With RAW"),
    LAST_SHOOT("Last shoot"),
}

/** One photo as the grid shows it. */
@Immutable
data class GridPhoto(val item: PhotoItem, val meta: PhotoMeta?, val converted: Boolean) {
    val key: String get() = item.stableKey
    val timeMillis: Long get() = meta?.captureTimeMillis ?: item.lastModified
}

@Immutable
sealed interface GridEntry {
    data class Day(val key: String, val title: String, val photoKeys: List<String>) : GridEntry
    data class Photo(val photo: GridPhoto) : GridEntry
}

@Immutable
class GalleryModel(
    val entries: List<GridEntry>,
    /** Photos in display order, after filtering. */
    val photos: List<GridPhoto>,
    val counts: Map<PhotoFilter, Int>,
    val total: Int,
    internal val byKey: Map<String, GridPhoto>,
) {
    /** Position of each photo in [photos]. */
    val positions: Map<String, Int> = HashMap<String, Int>(photos.size * 2).apply {
        photos.forEachIndexed { i, p -> put(p.key, i) }
    }

    companion object {
        val Empty = GalleryModel(emptyList(), emptyList(), emptyMap(), 0, emptyMap())

        /**
         * Filters, sorts and groups. Unchanged photos keep their instance from [previous], so a tile only
         * redraws when something about that photo changed.
         */
        fun build(
            items: List<PhotoItem>,
            meta: Map<String, PhotoMeta>,
            converted: Set<String>,
            filter: PhotoFilter,
            sort: SortOrder,
            previous: GalleryModel = Empty,
            zone: ZoneId = ZoneId.systemDefault(),
            today: LocalDate = LocalDate.now(zone),
        ): GalleryModel {
            val all = items.map { item ->
                val fresh = GridPhoto(item, meta[item.stableKey], item.stableKey in converted)
                previous.byKey[item.stableKey]?.takeIf { it == fresh } ?: fresh
            }
            fun dayOf(p: GridPhoto): LocalDate = Instant.ofEpochMilli(p.timeMillis).atZone(zone).toLocalDate()
            val lastDay = all.maxByOrNull { it.timeMillis }?.let(::dayOf)

            fun matches(p: GridPhoto, f: PhotoFilter) = when (f) {
                PhotoFilter.ALL -> true
                PhotoFilter.NEW_ONLY -> !p.converted
                PhotoFilter.HDR_ONLY -> p.meta?.isHdr == true
                PhotoFilter.RATED -> (p.meta?.rating ?: 0) > 0
                PhotoFilter.WITH_RAW -> p.item.pairedArwUri != null
                PhotoFilter.LAST_SHOOT -> dayOf(p) == lastDay
            }
            val counts = PhotoFilter.entries.associateWith { f -> all.count { matches(it, f) } }
            val byName = compareBy<GridPhoto> { it.item.name }
            val order = when (sort) {
                SortOrder.NEWEST -> compareByDescending<GridPhoto> { it.timeMillis }.then(byName.reversed())
                SortOrder.OLDEST -> compareBy<GridPhoto> { it.timeMillis }.then(byName)
                SortOrder.NAME -> byName
                SortOrder.LARGEST -> compareByDescending<GridPhoto> { it.item.sizeBytes }.then(byName)
            }
            val shown = all.filter { matches(it, filter) }.sortedWith(order)

            val entries = ArrayList<GridEntry>(shown.size + 32)
            if (sort == SortOrder.NEWEST || sort == SortOrder.OLDEST) {
                for ((day, photos) in shown.groupBy(::dayOf)) {
                    entries += GridEntry.Day("day:$day", dayTitle(day, today), photos.map { it.key })
                    photos.mapTo(entries) { GridEntry.Photo(it) }
                }
            } else {
                shown.mapTo(entries) { GridEntry.Photo(it) }
            }
            return GalleryModel(entries, shown, counts, all.size, all.associateBy { it.key })
        }

        fun dayTitle(day: LocalDate, today: LocalDate): String = when {
            day == today -> "Today"
            day == today.minusDays(1) -> "Yesterday"
            day.year == today.year -> day.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.getDefault()))
            else -> day.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.getDefault()))
        }
    }
}

package app.hiflift.data

import java.io.File

/** One converted photo. [outputUri] is empty when an older version did not record it. */
data class HistoryEntry(
    val key: String,
    val outputUri: String,
    val inputBytes: Long,
    val outputBytes: Long,
    /** Format and size the file was written with, used to predict later batches. */
    val recipe: String,
)

/**
 * Append-only record of conversions. Marking a photo writes one line, where rewriting the whole set after
 * each photo gets slower as the history grows. The last line for a key wins.
 */
class HistoryLog(private val file: File) {
    fun exists(): Boolean = file.exists()

    fun read(): LinkedHashMap<String, HistoryEntry> {
        val map = LinkedHashMap<String, HistoryEntry>()
        if (!file.exists()) return map
        var lines = 0
        file.forEachLine { line ->
            val entry = decode(line) ?: return@forEachLine
            lines++
            map.remove(entry.key) // keep insertion order by most recent conversion
            map[entry.key] = entry
        }
        if (lines > 200 && lines > map.size * 2) writeAll(map.values)
        return map
    }

    fun append(entry: HistoryEntry) {
        file.parentFile?.mkdirs()
        file.appendText(encode(entry) + "\n")
    }

    fun writeAll(entries: Collection<HistoryEntry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.bufferedWriter().use { w -> entries.forEach { w.write(encode(it)); w.write("\n") } }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    fun clear() {
        file.parentFile?.mkdirs()
        file.writeText("")
    }

    companion object {
        private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ')

        fun encode(e: HistoryEntry): String =
            listOf(clean(e.key), clean(e.outputUri), e.inputBytes, e.outputBytes, clean(e.recipe)).joinToString("\t")

        fun decode(line: String): HistoryEntry? {
            val p = line.split('\t')
            if (p.size < 5 || p[0].isEmpty()) return null
            return HistoryEntry(p[0], p[1], p[2].toLongOrNull() ?: 0, p[3].toLongOrNull() ?: 0, p[4])
        }

        /** Output size divided by input size for recent conversions with the same [recipe], or null without data. */
        fun sizeRatio(entries: Collection<HistoryEntry>, recipe: String): Double? {
            val recent = entries.filter { it.recipe == recipe && it.inputBytes > 0 && it.outputBytes > 0 }.takeLast(50)
            val input = recent.sumOf { it.inputBytes }
            return if (recent.isEmpty() || input == 0L) null else recent.sumOf { it.outputBytes }.toDouble() / input
        }
    }
}

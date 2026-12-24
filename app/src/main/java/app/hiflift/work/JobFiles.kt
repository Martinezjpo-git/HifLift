package app.hiflift.work

import android.content.Context
import android.net.Uri
import app.hiflift.data.PhotoItem
import java.io.File
import java.util.UUID

enum class DuplicatePolicy {
    SKIP,
    REPLACE,
    KEEP_BOTH,
}

class Job(val id: String, val policy: DuplicatePolicy, val items: List<PhotoItem>)

/**
 * Work lists on disk. WorkManager's own data is limited to 10 KB, and a file survives the process being
 * killed half way through a batch.
 *
 * - `id.tsv`: waiting
 * - `id.run`: being converted
 * - `id.done`: keys finished so far, so an interrupted batch resumes where it stopped
 * - `id.out`: links to the converted files
 * - `id.fail`: photos that could not be converted, with the reason
 */
class JobFiles(context: Context) {
    private val dir = File(context.filesDir, "jobs").apply { mkdirs() }

    private fun file(id: String, ext: String) = File(dir, "$id.$ext")

    fun create(items: List<PhotoItem>, policy: DuplicatePolicy): String {
        sweep()
        val id = UUID.randomUUID().toString()
        val tmp = file(id, "tmp")
        tmp.writeText(policy.name + "\n" + items.joinToString("\n", transform = ::encode))
        tmp.renameTo(file(id, "tsv"))
        return id
    }

    /** Takes a waiting job, or picks up one of this id that was interrupted. Null when someone else finished it. */
    fun claim(id: String): Job? {
        val run = file(id, "run")
        if (!file(id, "tsv").renameTo(run) && !run.exists()) return null
        val lines = run.readLines()
        val done = file(id, "done").let { if (it.exists()) it.readLines().toHashSet() else emptySet<String>() }
        val policy = DuplicatePolicy.entries.firstOrNull { it.name == lines.firstOrNull() } ?: DuplicatePolicy.SKIP
        return Job(id, policy, lines.drop(1).mapNotNull(::decode).filter { it.stableKey !in done })
    }

    /** Oldest job still waiting, if any. */
    fun nextWaiting(): String? = dir.listFiles { f -> f.extension == "tsv" }
        ?.minByOrNull { it.lastModified() }?.nameWithoutExtension

    fun waitingCount(): Int = dir.listFiles { f -> f.extension == "tsv" }?.size ?: 0

    @Synchronized
    fun markDone(id: String, item: PhotoItem) = file(id, "done").appendText(item.stableKey + "\n")

    fun finish(id: String) {
        file(id, "run").delete()
        file(id, "done").delete()
    }

    /** Forgets everything that is waiting or running. Results already written stay. */
    fun discardAll() {
        dir.listFiles { f -> f.extension in setOf("tsv", "run", "done", "tmp") }?.forEach { it.delete() }
    }

    fun writeResults(id: String, outputs: List<String>, failures: List<Pair<PhotoItem, String>>) {
        file(id, "out").writeText(outputs.joinToString("\n"))
        file(id, "fail").writeText(
            failures.joinToString("\n") { (item, why) -> encode(item) + "\t" + why.replace('\t', ' ').replace('\n', ' ') }
        )
    }

    fun outputs(id: String): List<Uri> = file(id, "out").let { f ->
        if (f.exists()) f.readLines().filter { it.isNotBlank() }.map(Uri::parse) else emptyList()
    }

    fun failures(id: String): List<Pair<PhotoItem, String>> = file(id, "fail").let { f ->
        if (!f.exists()) emptyList() else f.readLines().mapNotNull { line ->
            decode(line)?.let { it to line.substringAfterLast('\t') }
        }
    }

    private fun sweep() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        dir.listFiles { f -> f.extension in setOf("out", "fail", "tmp", "done") && f.lastModified() < cutoff }
            ?.forEach { it.delete() }
    }

    private fun encode(p: PhotoItem): String = listOf(
        p.uri.toString(),
        p.name.replace('\t', ' '),
        p.sizeBytes.toString(),
        p.lastModified.toString(),
        p.pairedArwUri?.toString().orEmpty(),
        p.pairedArwName.orEmpty().replace('\t', ' '),
    ).joinToString("\t")

    private fun decode(line: String): PhotoItem? {
        val p = line.split('\t')
        if (p.size < 6) return null
        return PhotoItem(
            uri = Uri.parse(p[0]),
            name = p[1],
            sizeBytes = p[2].toLongOrNull() ?: 0L,
            lastModified = p[3].toLongOrNull() ?: 0L,
            pairedArwUri = p[4].takeIf { it.isNotBlank() }?.let(Uri::parse),
            pairedArwName = p[5].takeIf { it.isNotBlank() },
        )
    }
}

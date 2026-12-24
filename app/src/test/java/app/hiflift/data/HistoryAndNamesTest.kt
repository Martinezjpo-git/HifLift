package app.hiflift.data

import app.hiflift.work.formatEta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryAndNamesTest {
    @get:Rule val folder = TemporaryFolder()

    private fun entry(key: String, uri: String = "content://x/$key", out: Long = 5) = HistoryEntry(key, uri, 10, out, "HEIC/FULL/95")

    @Test
    fun laterLinesReplaceEarlierOnes() {
        val log = HistoryLog(folder.root.resolve("h.tsv"))
        log.append(entry("a|1|1"))
        log.append(entry("b|1|1"))
        log.append(entry("a|1|1", uri = "content://x/new"))
        val read = log.read()
        assertEquals(listOf("b|1|1", "a|1|1"), read.keys.toList())
        assertEquals("content://x/new", read["a|1|1"]?.outputUri)
    }

    @Test
    fun longLogsAreCompacted() {
        val file = folder.root.resolve("h.tsv")
        val log = HistoryLog(file)
        repeat(500) { log.append(entry("same", out = it.toLong())) }
        assertEquals(499L, log.read()["same"]?.outputBytes)
        assertEquals(1, file.readLines().size)
    }

    @Test
    fun sizeRatioLearnsOnlyFromTheSameRecipe() {
        val entries = listOf(entry("a", out = 4), entry("b", out = 6), entry("c", out = 100).copy(recipe = "JPEG/FULL/95"))
        assertEquals(0.5, HistoryLog.sizeRatio(entries, "HEIC/FULL/95")!!, 1e-9)
        assertNull(HistoryLog.sizeRatio(entries, "HEIC/SHARE/95"))
        // Entries imported from 0.3.0 carry no sizes.
        assertNull(HistoryLog.sizeRatio(listOf(HistoryEntry("k", "", 0, 0, "")), ""))
    }

    @Test
    fun metadataSurvivesTheDiskCache() {
        val meta = PhotoMeta(true, "HLG", 123L, 7008, 4672, "SONY ILCE-7CM2\nFE 35mm\t1.8\n35 mm", 4)
        val (key, back) = MetaCodec.decode(MetaCodec.encode("DSC1.HIF|9|8", meta))!!
        assertEquals("DSC1.HIF|9|8", key)
        assertEquals(meta.copy(exifSummary = "SONY ILCE-7CM2\nFE 35mm 1.8\n35 mm"), back)
        assertNull(MetaCodec.decode("half a line"))
    }

    @Test
    fun takenNamesGetTheNextFreeNumber() {
        assertEquals("a.heic", OutputSession.uniqueName("a.heic", emptySet()))
        assertEquals("A_2.heic", OutputSession.uniqueName("A.heic", setOf("a.heic", "a_1.heic")))
    }

    @Test
    fun templatesCannotEscapeTheFolder() {
        assertEquals("x/y", OutputWriter.resolveSubfolder("../x/./y/", 0))
        assertTrue(OutputWriter.resolveSubfolder("", 1765929600000L).startsWith("HifLift/2025-12-"))
        assertEquals("DSC1_0007.jpg", OutputWriter.resolveFilename("{name}_{seq}", "DSC1", 0, 7, "jpg"))
        assertEquals("a_b.heic", OutputWriter.resolveFilename("a/b", "DSC1", 0, 1, "heic"))
    }

    @Test
    fun etaReadsNaturally() {
        assertEquals("under a minute", formatEta(40_000))
        assertEquals("about 4 min", formatEta(4 * 60_000L + 10_000))
        assertEquals("about 1 h 5 min", formatEta(65 * 60_000L))
    }
}

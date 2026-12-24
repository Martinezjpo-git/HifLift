package app.hiflift.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class SizeMatchTest {
    /** Tile sizes of an encoder whose files grow by about 8% per quality step, for an uneven photo. */
    private fun tile(i: Int, q: Int) = ((1000 + 700 * (i % 14)) * 1.08.pow(q - 70)).toInt()
    private fun photo(q: Int) = List(140) { tile(it, q) }
    private fun size(q: Int) = photo(q).sumOf { it.toLong() }

    private fun choose(first: Int, budget: Long): Int = runBlocking {
        val sample = SizeMatch.sampleTiles(140)
        SizeMatch.choose(first, photo(first), budget, sample) { q -> sample.sumOf { tile(it, q).toLong() } }
    }

    @Test
    fun picksTheBestQualityThatFits() {
        for (wanted in listOf(72, 83, 90, 99)) for (first in listOf(75, 95)) {
            assertEquals(wanted, choose(first, size(wanted) + 50))
        }
    }

    @Test
    fun staysWithinTheQualityRange() {
        assertEquals(SizeMatch.MIN_QUALITY, choose(95, 1_000))
        assertEquals(100, choose(95, size(100) * 3))
        assertTrue(SizeMatch.fits(size(100), size(100) * 3, 100))
        assertTrue(SizeMatch.fits(size(70), size(70) / 2, 70))
    }

    @Test
    fun keepsAFirstPassThatIsCloseEnough() {
        assertTrue(SizeMatch.fits(95, 100, 90))
        assertTrue(!SizeMatch.fits(110, 100, 90))
        assertTrue(!SizeMatch.fits(70, 100, 90))
    }

    @Test
    fun samplesAreSpreadOverThePhoto() {
        val s = SizeMatch.sampleTiles(140)
        assertEquals(16, s.toSet().size)
        assertTrue(s.first() < 14 && s.last() >= 126)
        assertEquals(listOf(0, 1, 2), SizeMatch.sampleTiles(3).toList())
    }

    @Test
    fun aSmallerOutputAimsForASmallerFile() {
        val o = ConvertOptions(matchSourceSize = true)
        assertEquals(1000L, o.targetBytes(1000, 400, 400))
        assertTrue(o.targetBytes(1000, 400, 100)!! in 250..350)
        assertEquals(null, o.copy(format = OutputFormat.MAX_JPEG).targetBytes(1000, 400, 400))
        assertEquals(null, ConvertOptions().targetBytes(1000, 400, 400))
    }
}

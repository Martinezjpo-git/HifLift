package app.hiflift.engine

import kotlin.math.min

/**
 * Finds the encoder quality that brings a photo to a given size.
 *
 * How large a quality setting turns out depends on the photo and on the phone's encoder, so it is measured:
 * the whole photo is encoded once, and a few tiles spread over it are tried at other settings. Those tiles
 * are compared with their own size in the first pass, which cancels out how unusual they are.
 */
internal object SizeMatch {
    /** Below this, detail suffers more than the saved space is worth. */
    const val MIN_QUALITY = 70
    private const val SAMPLE_TILES = 16

    /** Close enough to [budget] to keep. Errs on the small side, so files do not outgrow the original. */
    fun fits(size: Long, budget: Long, quality: Int): Boolean =
        size in (budget * 88 / 100)..(budget * 104 / 100) ||
            (size < budget && quality >= 100) || (size > budget && quality <= MIN_QUALITY)

    fun sampleTiles(total: Int): IntArray {
        val n = min(SAMPLE_TILES, total)
        return IntArray(n) { ((it + 0.5) * total / n).toInt() }
    }

    /** Highest quality whose expected size stays within [budget]. [sampleSize] encodes the sample tiles. */
    suspend fun choose(
        firstQuality: Int,
        firstTiles: List<Int>,
        budget: Long,
        sample: IntArray,
        sampleSize: suspend (quality: Int) -> Long,
    ): Int {
        val scale = firstTiles.sumOf { it.toLong() }.toDouble() / sample.sumOf { firstTiles[it].toLong() }.coerceAtLeast(1)
        val tooBig = firstTiles.sumOf { it.toLong() } > budget
        var lo = if (tooBig) MIN_QUALITY else firstQuality.coerceAtLeast(MIN_QUALITY)
        var hi = if (tooBig) (firstQuality - 1).coerceAtLeast(MIN_QUALITY) else 100
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (sampleSize(mid) * scale <= budget) lo = mid else hi = mid - 1
        }
        return lo
    }
}

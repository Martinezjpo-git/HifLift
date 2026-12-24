package app.hiflift.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * The highest-quality file that phones still open everywhere: an Ultra HDR JPEG with full colour
 * resolution and a full-size gain map.
 *
 * Two things set it apart from a normal Ultra HDR file. The gain map has three channels, so bright colours
 * keep their saturation; a brightness-only map leaves them as washed out as the SDR image has to be. And
 * the map is worked out from the SDR image as it decodes after compression, so on an HDR screen it also
 * corrects the rounding and compression errors of that image.
 */
internal object MaxQualityJpeg {
    private const val OFFSET = 1f / 256f

    /** Output rows a worker handles at a time: four rows of 8x8 blocks. */
    private const val BAND = 32

    suspend fun encode(
        src: PixelImage,
        transfer: SourceTransfer,
        plan: LookPlan,
        orientation: Int,
        quality: Int,
        colourGain: Boolean,
        exifTiff: ByteArray?,
    ): ByteArray {
        val swap = Orient.swapsAxes(orientation)
        val w = if (swap) src.height else src.width
        val h = if (swap) src.width else src.height
        val bands = (h + BAND - 1) / BAND
        val gainQuality = min(quality, 98)
        val setup = Setup(
            src, transfer, plan, orientation, w, h,
            range = if (plan.isHdr) gainRange(src, transfer, plan) else null,
            channels = if (colourGain) 3 else 1,
            baseQuant = listOf(Jpeg.quantTable(quality, false), Jpeg.quantTable(quality, true)),
            gainQuant = if (colourGain) listOf(Jpeg.quantTable(gainQuality, false), Jpeg.quantTable(gainQuality, true))
            else listOf(Jpeg.quantTable(gainQuality, false)),
        )

        // Code lengths come from a sample of the photo, which saves holding every coefficient in memory.
        val sampleStep = max(1, bands / 24)
        val counts = parallel(setup, (0 until bands step sampleStep).toList()) { worker, band -> worker.count(band) }
        val base = List(2) { SymbolCounts() }
        val gain = List(setup.gainQuant.size) { SymbolCounts() }
        for (c in counts) {
            base.forEachIndexed { i, t -> t.merge(c.baseCounts[i]) }
            gain.forEachIndexed { i, t -> t.merge(c.gainCounts[i]) }
        }
        val tables = Tables(
            base.map { HuffmanTable(it.dc) }, base.map { HuffmanTable(it.ac) },
            gain.map { HuffmanTable(it.dc) }, gain.map { HuffmanTable(it.ac) },
        )

        val blockRows = (h + 7) / 8
        val baseRows = arrayOfNulls<BitSink>(blockRows)
        val gainRows = arrayOfNulls<BitSink>(blockRows)
        parallel(setup, (0 until bands).toList()) { worker, band -> worker.write(band, tables, baseRows, gainRows) }

        return UltraHdrContainer.write(
            base = CodedJpeg(w, h, 3, setup.baseQuant, tables.baseDc, tables.baseAc, baseRows.map { it!! }),
            gain = if (setup.range == null) null
            else CodedJpeg(w, h, setup.channels, setup.gainQuant, tables.gainDc, tables.gainAc, gainRows.map { it!! }),
            range = setup.range,
            headroomLog2 = ColorMath.log2(plan.effectivePeak.coerceAtLeast(1.01f)),
            exifTiff = exifTiff,
        )
    }

    /** Lowest and highest gain the photo needs, from a grid of samples, ignoring the most extreme 0.01%. */
    suspend fun gainRange(src: PixelImage, transfer: SourceTransfer, plan: LookPlan): GainRange {
        val step = max(1, min(src.width, src.height) / 500)
        val rows = (src.height + step - 1) / step
        val next = AtomicInteger(0)
        val bins = 2048
        val lo = -3f; val span = 9f
        val parts = coroutineScope {
            List(threads()) {
                async(Dispatchers.Default) {
                    val hist = IntArray(bins)
                    val reader = RowReader(transfer, src.buffer.view(src.stride * src.height), src.stride, src.width)
                    val n = (src.width + step - 1) / step
                    val p = Array(6) { FloatArray(n) }
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= rows) break
                        val m = reader.read(i * step, p[0], p[1], p[2], step)
                        plan.split(p[0], p[1], p[2], p[3], p[4], p[5], m)
                        for (c in 0..2) for (x in 0 until m) {
                            val g = fastLog2(p[c + 3][x] + OFFSET) - fastLog2(p[c][x] + OFFSET)
                            hist[((g - lo) / span * bins).toInt().coerceIn(0, bins - 1)]++
                        }
                    }
                    hist
                }
            }.awaitAll()
        }
        val hist = IntArray(bins) { i -> parts.sumOf { it[i] } }
        val drop = hist.sumOf { it.toLong() } / 10_000
        fun edge(order: IntProgression): Int {
            var seen = 0L
            for (i in order) { seen += hist[i]; if (seen > drop) return i }
            return order.last
        }
        // The margin leaves room to correct errors where the ideal gain is right at an edge.
        val min = lo + edge(0 until bins) * span / bins - 0.06f
        val max = lo + (edge(bins - 1 downTo 0) + 1) * span / bins + 0.06f
        return GainRange(min(min, -0.06f), max(max, 0.06f), OFFSET)
    }

    /** log2 to within 0.0005, several times faster than the library call. Input must be positive. */
    fun fastLog2(v: Float): Float {
        val bits = v.toRawBits()
        val e = (bits ushr 23) - 127
        val m = Float.fromBits((bits and 0x7FFFFF) or 0x3F800000) - 1f
        // Polynomial for log2(1 + m), exact at both ends.
        val p = m * (1.4418283f + m * (-0.7116629f + m * (0.4256564f + m * (-0.2006059f + m * 0.0447841f))))
        return e + p
    }

    private fun threads() = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    private suspend fun parallel(setup: Setup, bands: List<Int>, work: (Worker, Int) -> Unit): List<Worker> {
        val next = AtomicInteger(0)
        return coroutineScope {
            List(min(threads(), bands.size)) {
                async(Dispatchers.Default) {
                    val worker = Worker(setup)
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= bands.size) break
                        ensureActive()
                        work(worker, bands[i])
                    }
                    worker
                }
            }.awaitAll()
        }
    }

    private class Setup(
        val src: PixelImage,
        val transfer: SourceTransfer,
        val plan: LookPlan,
        val orientation: Int,
        val w: Int,
        val h: Int,
        val range: GainRange?,
        val channels: Int,
        val baseQuant: List<IntArray>,
        val gainQuant: List<IntArray>,
    )

    private class Tables(
        val baseDc: List<HuffmanTable>, val baseAc: List<HuffmanTable>,
        val gainDc: List<HuffmanTable>, val gainAc: List<HuffmanTable>,
    )

    private class Worker(private val s: Setup) {
        val baseCounts = List(2) { SymbolCounts() }
        val gainCounts = List(s.gainQuant.size) { SymbolCounts() }

        private val reader = RowReader(s.transfer, s.src.buffer.view(s.src.stride * s.src.height), s.src.stride, s.src.width)

        // One band in output orientation, padded to whole blocks. Base first, then the HDR target.
        private val pw = (s.w + 7) / 8 * 8
        private val planes = Array(6) { FloatArray(pw * BAND) }
        private val span = Array(6) { FloatArray(max(s.src.width, BAND)) }

        private val baseCoder = Array(3) { PlaneCoder(s.baseQuant[if (it == 0) 0 else 1]) }
        private val gainCoder = Array(s.channels) { PlaneCoder(s.gainQuant[if (it == 0) 0 else 1]) }
        private val blocks = Array(3) { FloatArray(64) }
        private val seen = Array(3) { FloatArray(64) }

        fun count(band: Int) = eachRow(band) { row ->
            eachBlock(row) { c, isGain ->
                if (isGain) gainCoder[c].count(gainCounts[min(c, 1)]) else baseCoder[c].count(baseCounts[min(c, 1)])
            }
        }

        fun write(band: Int, t: Tables, baseRows: Array<BitSink?>, gainRows: Array<BitSink?>) = eachRow(band) { row ->
            val base = BitSink(pw * 6)
            val gain = BitSink(if (s.range != null) pw * 4 else 16)
            eachBlock(row) { c, isGain ->
                val k = min(c, 1)
                if (isGain) gainCoder[c].write(gain, t.gainDc[k], t.gainAc[k])
                else baseCoder[c].write(base, t.baseDc[k], t.baseAc[k])
            }
            base.finish(); gain.finish()
            baseRows[band * (BAND / 8) + row] = base
            gainRows[band * (BAND / 8) + row] = gain
        }

        private inline fun eachRow(band: Int, body: (Int) -> Unit) {
            val rows = load(band)
            for (row in 0 until (rows + 7) / 8) {
                baseCoder.forEach { it.restart() }
                gainCoder.forEach { it.restart() }
                body(row)
            }
        }

        /** Fills [planes] with the band's pixels. Returns the number of real rows. */
        private fun load(band: Int): Int {
            val y0 = band * BAND
            val rows = min(BAND, s.h - y0)
            val o = s.orientation
            val sw = s.src.width; val sh = s.src.height
            if (!Orient.swapsAxes(o)) {
                val flipX = o == 2 || o == 3
                for (r in 0 until rows) {
                    val sy = if (o == 3 || o == 4) sh - 1 - (y0 + r) else y0 + r
                    reader.read(sy, span[0], span[1], span[2])
                    s.plan.split(span[0], span[1], span[2], span[3], span[4], span[5], sw)
                    for (p in 0..5) {
                        val from = span[p]; val to = planes[p]; val at = r * pw
                        if (flipX) for (x in 0 until sw) to[at + sw - 1 - x] = from[x] else System.arraycopy(from, 0, to, at, sw)
                    }
                }
            } else {
                // Output rows are source columns: read a narrow strip of every source row.
                val fromRight = o == 7 || o == 8
                val x0 = if (fromRight) sw - y0 - rows else y0
                for (sy in 0 until sh) {
                    reader.readSpan(sy, x0, rows, span[0], span[1], span[2])
                    s.plan.split(span[0], span[1], span[2], span[3], span[4], span[5], rows)
                    val dx = if (o == 6 || o == 7) sh - 1 - sy else sy
                    for (p in 0..5) for (i in 0 until rows) {
                        planes[p][(if (fromRight) rows - 1 - i else i) * pw + dx] = span[p][i]
                    }
                }
            }
            // Repeat the last column and row to fill the edge blocks.
            for (p in planes) {
                for (r in 0 until rows) p.fill(p[r * pw + s.w - 1], r * pw + s.w, (r + 1) * pw)
                for (r in rows until (rows + 7) / 8 * 8) System.arraycopy(p, (rows - 1) * pw, p, r * pw, pw)
            }
            return rows
        }

        /** Transforms every block of one row and hands it to [emit] as (component, isGain). */
        private inline fun eachBlock(row: Int, emit: (Int, Boolean) -> Unit) {
            val y = blocks[0]; val cb = blocks[1]; val cr = blocks[2]
            val range = s.range
            for (bx in 0 until pw / 8) {
                val at = row * 8 * pw + bx * 8
                for (i in 0 until 64) {
                    val p = at + (i ushr 3) * pw + (i and 7)
                    toYcc(encode(planes[0][p]), encode(planes[1][p]), encode(planes[2][p]), i, y, cb, cr)
                }
                for (c in 0..2) {
                    baseCoder[c].transform(blocks[c])
                    if (range != null) baseCoder[c].decoded(seen[c])
                    emit(c, false)
                }
                if (range == null) continue
                val scale = 255f / (range.maxLog2 - range.minLog2)
                for (i in 0 until 64) {
                    val p = at + (i ushr 3) * pw + (i and 7)
                    // Rebuild the pixel exactly as a decoder will: round each plane, then convert.
                    val dy = byte(seen[0][i] + 128f)
                    val du = byte(seen[1][i] + 128f) - 128
                    val dv = byte(seen[2][i] + 128f) - 128
                    val r = byte(dy + 1.402f * dv); val g = byte(dy - 0.344136f * du - 0.714136f * dv); val b = byte(dy + 1.772f * du)
                    if (s.channels == 3) {
                        toYcc(
                            gainCode(planes[3][p], LOG_BASE[r], range.minLog2, scale),
                            gainCode(planes[4][p], LOG_BASE[g], range.minLog2, scale),
                            gainCode(planes[5][p], LOG_BASE[b], range.minLog2, scale),
                            i, y, cb, cr,
                        )
                    } else {
                        val target = ColorMath.P3_KR * planes[3][p] + ColorMath.P3_KG * planes[4][p] + ColorMath.P3_KB * planes[5][p]
                        val base = ColorMath.P3_KR * LINEAR[r] + ColorMath.P3_KG * LINEAR[g] + ColorMath.P3_KB * LINEAR[b]
                        y[i] = gainCode(target, fastLog2(base + OFFSET), range.minLog2, scale) - 128f
                    }
                }
                for (c in 0 until s.channels) {
                    gainCoder[c].transform(blocks[c])
                    emit(c, true)
                }
            }
        }

        private fun gainCode(target: Float, logBase: Float, lo: Float, scale: Float): Float =
            min(max((fastLog2(target + OFFSET) - logBase - lo) * scale, 0f), 255f)

        private fun toYcc(r: Float, g: Float, b: Float, i: Int, y: FloatArray, cb: FloatArray, cr: FloatArray) {
            val l = 0.299f * r + 0.587f * g + 0.114f * b
            y[i] = l - 128f
            cb[i] = (b - l) * 0.56433409f
            cr[i] = (r - l) * 0.71326676f
        }

        private fun byte(v: Float): Int = min(max((v + 0.5f).toInt(), 0), 255)

        /** Linear 0..1 to sRGB-encoded 0..255, without rounding to whole steps. */
        private fun encode(v: Float): Float {
            val at = v * (OETF_N - 1)
            val i = min(at.toInt(), OETF_N - 2)
            val a = OETF[i]
            return a + (OETF[i + 1] - a) * (at - i)
        }
    }

    private const val OETF_N = 16384
    private val OETF: FloatArray by lazy { FloatArray(OETF_N) { ColorMath.srgbOetf(it / (OETF_N - 1f)) * 255f } }
    private val LINEAR: FloatArray by lazy { FloatArray(256) { ColorMath.srgbEotf(it / 255f) } }
    private val LOG_BASE: FloatArray by lazy { FloatArray(256) { ColorMath.log2(LINEAR[it] + OFFSET) } }
}

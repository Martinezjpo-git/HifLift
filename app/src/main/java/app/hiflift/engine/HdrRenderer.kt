package app.hiflift.engine

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Gainmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class RenderResult(
    /** 8-bit Display-P3 SDR base. Has a [Gainmap] attached when [isHdr]. */
    val base: Bitmap,
    val isHdr: Boolean,
    /** HDR headroom (peak / SDR white), 1.0 for SDR. */
    val headroom: Float,
    val sourceKind: SourceKind,
)

/** Single-channel, log2-encoded gain map. Rows are tightly packed. */
class GainPixels(val data: ByteArray, val width: Int, val height: Int)

/** Three-channel gain map, packed RGBA. */
internal class ColourGain(val data: IntArray, val width: Int, val height: Int, val range: GainRange) {
    fun toGainmap(peak: Float): Gainmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(java.nio.IntBuffer.wrap(data))
        val lo = 2.0.pow(range.minLog2.toDouble()).toFloat()
        val hi = 2.0.pow(range.maxLog2.toDouble()).toFloat()
        return Gainmap(bmp).apply {
            setRatioMin(lo, lo, lo)
            setRatioMax(hi, hi, hi)
            setGamma(1f, 1f, 1f)
            setEpsilonSdr(range.offset, range.offset, range.offset)
            setEpsilonHdr(range.offset, range.offset, range.offset)
            minDisplayRatioForHdrTransition = 1f
            displayRatioForFullHdr = peak
        }
    }
}

/**
 * Metadata for the brightness gain map: ratios run from 1 to [peak], gamma 1, no offsets. The full effect
 * needs a screen that can show [headroom] times SDR white.
 */
data class GainMeta(val peak: Float, val headroom: Float = peak)

/** Rendered output that still lives in pooled memory. Call [release] when done. */
class RenderedPixels(
    val base: PixelImage,
    val gain: GainPixels?,
    val headroom: Float,
    val sourceKind: SourceKind,
    /** Largest ratio in [gain]. */
    val gainPeak: Float = headroom,
) {
    val isHdr: Boolean get() = gain != null
    val gainMeta: GainMeta get() = GainMeta(gainPeak, headroom)

    fun toBitmap(): Bitmap {
        val bmp = base.toBitmap(ColorMath.DISPLAY_P3)
        if (gain != null) bmp.gainmap = gain.toGainmap(gainMeta)
        return bmp
    }

    fun release() = base.release()
}

private fun GainPixels.toGainmap(meta: GainMeta): Gainmap {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ALPHA_8)
    val stride = bmp.rowBytes
    val packed = if (stride == width) data else ByteArray(stride * height).also { padded ->
        for (y in 0 until height) System.arraycopy(data, y * width, padded, y * stride, width)
    }
    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
    return Gainmap(bmp).apply {
        setRatioMin(1f, 1f, 1f)
        setRatioMax(meta.peak, meta.peak, meta.peak)
        setGamma(1f, 1f, 1f)
        setEpsilonSdr(0f, 0f, 0f)
        setEpsilonHdr(0f, 0f, 0f)
        minDisplayRatioForHdrTransition = 1f
        displayRatioForFullHdr = meta.headroom
    }
}

/**
 * Turns a decoded HIF bitmap into an Ultra HDR image: an SDR base rendered with the chosen
 * [SdrStyle] plus a single-channel gain map that restores the original highlights on HDR screens.
 * Orientation is baked into the pixels (EXIF orientation should then be written as 1).
 */
object HdrRenderer {
    /** Rows a worker claims at a time. A multiple of every gain-map cell size. */
    private const val BLOCK_ROWS = 32

    private val workers: Int get() = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    fun classify(src: Bitmap, nclx: Nclx?): Pair<SourceKind, ColorSpace.Rgb> {
        val cs = src.colorSpace as? ColorSpace.Rgb
        val hlg = ColorSpace.get(ColorSpace.Named.BT2020_HLG)
        val pq = ColorSpace.get(ColorSpace.Named.BT2020_PQ)
        val bt2020 = ColorSpace.get(ColorSpace.Named.BT2020) as ColorSpace.Rgb
        return when {
            cs == hlg -> SourceKind.HLG to bt2020
            cs == pq -> SourceKind.PQ to bt2020
            // Decoder left the bitmap untagged/sRGB but the file says HLG/PQ: trust the file.
            (cs == null || cs == ColorSpace.get(ColorSpace.Named.SRGB)) && nclx?.isHlg == true -> SourceKind.HLG to bt2020
            (cs == null || cs == ColorSpace.get(ColorSpace.Named.SRGB)) && nclx?.isPq == true -> SourceKind.PQ to bt2020
            else -> SourceKind.SDR to (cs ?: ColorSpace.get(ColorSpace.Named.SRGB) as ColorSpace.Rgb)
        }
    }

    internal fun transferFor(src: Bitmap, nclx: Nclx?): SourceTransfer {
        val (kind, primaries) = classify(src, nclx)
        val layout = PixelLayout.of(src.config)
            ?: throw IllegalArgumentException("Unsupported decoded bitmap config ${src.config}")
        val eotf = primaries.eotf
        return SourceTransfer(kind, layout, ColorMath.matrixToP3(primaries)) { eotf.applyAsDouble(it.toDouble()).toFloat() }
    }

    suspend fun render(
        src: Bitmap,
        nclx: Nclx?,
        style: SdrStyle,
        orientation: Int,
        makeGainmap: Boolean,
        hdrBoost: Boolean = false,
    ): RenderResult = withContext(Dispatchers.Default) {
        val transfer = transferFor(src, nclx)
        val image = PixelImage.copyOf(src)
        try {
            val peaks = measurePeaks(image, transfer)
            val plan = LookPlan(transfer, style, peaks.luminance, makeGainmap, hdrBoost, peaks.channel)
            val out = render(image, transfer, plan, orientation, gainShift = 1)
            try {
                RenderResult(out.toBitmap(), out.isHdr, out.headroom, out.sourceKind)
            } finally {
                out.release()
            }
        } finally {
            image.release()
        }
    }

    internal class Peaks(val luminance: Float, val channel: Float)

    /** The [quantile] of luminance on a grid of samples, relative to SDR white. */
    internal suspend fun measurePeak(src: PixelImage, transfer: SourceTransfer, quantile: Float = 0.999f): Float =
        measurePeaks(src, transfer, quantile).luminance

    /** The [quantile] of luminance and of the strongest channel, relative to SDR white. */
    internal suspend fun measurePeaks(src: PixelImage, transfer: SourceTransfer, quantile: Float = 0.999f): Peaks {
        if (transfer.kind == SourceKind.SDR) return Peaks(1f, 1f)
        val w = src.width; val h = src.height
        val step = max(1, min(w, h) / 600)
        val rows = (h + step - 1) / step
        val next = AtomicInteger(0)
        val parts = coroutineScope {
            List(workers) {
                async(Dispatchers.Default) {
                    val hist = PeakHistogram(transfer.nominalPeak)
                    val reader = RowReader(transfer, src.buffer.view(src.stride * h), src.stride, w)
                    val n = (w + step - 1) / step
                    val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n)
                    while (true) {
                        val i = next.getAndIncrement()
                        if (i >= rows) break
                        hist.add(r, g, b, reader.read(i * step, r, g, b, step))
                    }
                    hist
                }
            }.awaitAll()
        }
        val all = parts.first()
        for (i in 1 until parts.size) all.merge(parts[i])
        return Peaks(all.percentile(quantile), all.channelPercentile(quantile))
    }

    /**
     * Renders [src] with [plan] into pooled memory. Gain-map cells are `1 shl gainShift` pixels square.
     *
     * Workers claim small blocks instead of one fixed band each, so the slower efficiency cores on a phone
     * do not hold up the frame.
     */
    internal suspend fun render(
        src: PixelImage,
        transfer: SourceTransfer,
        plan: LookPlan,
        orientation: Int,
        gainShift: Int,
    ): RenderedPixels {
        val w = src.width; val h = src.height
        val swap = Orient.swapsAxes(orientation)
        val ow = if (swap) h else w
        val oh = if (swap) w else h
        val cell = 1 shl gainShift
        val gw = (w + cell - 1) shr gainShift
        val gh = (h + cell - 1) shr gainShift
        val gow = if (swap) gh else gw
        val gain = if (plan.isHdr) ByteArray(gw * gh) else null

        val outBuf = PixelPool.acquire(ow * oh * 4)
        try {
            val blocks = (h + BLOCK_ROWS - 1) / BLOCK_ROWS
            val next = AtomicInteger(0)
            coroutineScope {
                repeat(min(workers, blocks)) {
                    launch(Dispatchers.Default) {
                        val reader = RowReader(transfer, src.buffer.view(src.stride * h), src.stride, w)
                        val out = outBuf.view(ow * oh * 4).asIntBuffer()
                        val r = FloatArray(w); val g = FloatArray(w); val b = FloatArray(w)
                        val block = IntArray(w * BLOCK_ROWS)
                        val run = IntArray(max(BLOCK_ROWS, if (orientation == 2 || orientation == 3) w else 0))
                        val sumH = if (gain != null) FloatArray(gw) else null
                        val sumS = if (gain != null) FloatArray(gw) else null
                        while (true) {
                            val bi = next.getAndIncrement()
                            if (bi >= blocks) break
                            ensureActive()
                            val y0 = bi * BLOCK_ROWS
                            val y1 = min(h, y0 + BLOCK_ROWS)
                            for (y in y0 until y1) {
                                reader.read(y, r, g, b)
                                plan.renderRow(r, g, b, w, block, (y - y0) * w, sumH, sumS, gainShift)
                                if (gain != null && ((y + 1) and (cell - 1) == 0 || y == h - 1)) {
                                    val gy = y shr gainShift
                                    val rowsIn = y - (gy shl gainShift) + 1
                                    for (gx in 0 until gw) {
                                        val colsIn = min(cell, w - (gx shl gainShift))
                                        val q = plan.gainOf(sumH!![gx], sumS!![gx], rowsIn * colsIn)
                                        gain[Orient.dy(orientation, gx, gy, gw, gh) * gow + Orient.dx(orientation, gx, gy, gw, gh)] = q
                                    }
                                    sumH!!.fill(0f); sumS!!.fill(0f)
                                }
                            }
                            when {
                                orientation == 1 || orientation !in 2..8 -> {
                                    out.position(y0 * ow)
                                    out.put(block, 0, (y1 - y0) * w)
                                }
                                swap -> {
                                    // A block of source rows becomes a strip of columns: write short runs into each row.
                                    val n = y1 - y0
                                    val reversed = orientation == 6 || orientation == 7
                                    val col = if (reversed) h - y1 else y0
                                    for (x in 0 until w) {
                                        if (reversed) for (i in 0 until n) run[n - 1 - i] = block[i * w + x]
                                        else for (i in 0 until n) run[i] = block[i * w + x]
                                        out.position(Orient.dy(orientation, x, y0, w, h) * ow + col)
                                        out.put(run, 0, n)
                                    }
                                }
                                else -> for (y in y0 until y1) {
                                    val from = (y - y0) * w
                                    out.position(Orient.dy(orientation, 0, y, w, h) * ow)
                                    if (orientation == 4) out.put(block, from, w) else {
                                        for (x in 0 until w) run[w - 1 - x] = block[from + x]
                                        out.put(run, 0, w)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            PixelPool.release(outBuf)
            throw t
        }
        return RenderedPixels(
            base = PixelImage(outBuf, ow, oh, ow * 4, PixelLayout.RGBA_8888),
            gain = gain?.let { GainPixels(it, gow, if (swap) gw else gh) },
            headroom = if (plan.isHdr) plan.effectivePeak else 1f,
            sourceKind = transfer.kind,
            gainPeak = if (plan.isHdr) plan.gainPeak else 1f,
        )
    }

    /** Half-size full-colour gain map for showing on screen what [MaxQualityJpeg] stores. */
    internal suspend fun colourGain(
        src: PixelImage,
        transfer: SourceTransfer,
        plan: LookPlan,
        orientation: Int,
    ): ColourGain {
        val w = src.width; val h = src.height
        val range = MaxQualityJpeg.gainRange(src, transfer, plan)
        val gw = (w + 1) / 2; val gh = (h + 1) / 2
        val swap = Orient.swapsAxes(orientation)
        val ow = if (swap) gh else gw
        val out = IntArray(gw * gh)
        val scale = 255f / (range.maxLog2 - range.minLog2)
        val next = AtomicInteger(0)
        coroutineScope {
            repeat(min(workers, gh)) {
                launch(Dispatchers.Default) {
                    val reader = RowReader(transfer, src.buffer.view(src.stride * h), src.stride, w)
                    val p = Array(6) { FloatArray(w) }
                    val sums = Array(6) { FloatArray(gw) }
                    while (true) {
                        val gy = next.getAndIncrement()
                        if (gy >= gh) break
                        ensureActive()
                        sums.forEach { it.fill(0f) }
                        val y1 = min(h, gy * 2 + 2)
                        for (y in gy * 2 until y1) {
                            reader.read(y, p[0], p[1], p[2])
                            plan.split(p[0], p[1], p[2], p[3], p[4], p[5], w)
                            for (c in 0..5) { val s = sums[c]; val v = p[c]; for (x in 0 until w) s[x shr 1] += v[x] }
                        }
                        for (gx in 0 until gw) {
                            val n = (y1 - gy * 2) * min(2, w - gx * 2)
                            var packed = 0xFF shl 24
                            for (c in 0..2) {
                                val g = MaxQualityJpeg.fastLog2(sums[c + 3][gx] / n + range.offset) -
                                    MaxQualityJpeg.fastLog2(sums[c][gx] / n + range.offset)
                                packed = packed or (((g - range.minLog2) * scale + 0.5f).toInt().coerceIn(0, 255) shl (8 * c))
                            }
                            out[Orient.dy(orientation, gx, gy, gw, gh) * ow + Orient.dx(orientation, gx, gy, gw, gh)] = packed
                        }
                    }
                }
            }
        }
        return ColourGain(out, ow, if (swap) gw else gh, range)
    }
}

package app.hiflift.engine

import android.graphics.Bitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * A decoded photo held in memory so looks, comparisons and size estimates do not decode the file again.
 * Decoding is by far the slowest step of a preview, and it only has to happen once.
 */
class PreviewSession private constructor(
    val width: Int,
    val height: Int,
    val isHdrSource: Boolean,
    private val sourceBytes: Long,
    private val orientation: Int,
    private val peaks: HdrRenderer.Peaks,
    private val large: PixelImage,
    private val largeTransfer: SourceTransfer,
    private val medium: PixelImage,
    private val tiny: PixelImage,
    private val smallTransfer: SourceTransfer,
) {
    // Serialises work and keeps close() from freeing pixels that are still being read.
    private val lock = Mutex()
    private var closed = false

    /** Screen-sized rendering. */
    suspend fun render(style: SdrStyle, gainmap: Boolean, hdrBoost: Boolean, colourHdr: Boolean = false): RenderResult =
        use { draw(large, largeTransfer, style, gainmap, hdrBoost, colourHdr) }

    /** Small rendering for a look picker. */
    suspend fun renderThumb(style: SdrStyle): Bitmap =
        use { draw(tiny, smallTransfer, style, gainmap = false, hdrBoost = false).base }

    private suspend fun draw(
        src: PixelImage, transfer: SourceTransfer, style: SdrStyle, gainmap: Boolean, hdrBoost: Boolean,
        colourHdr: Boolean = false,
    ): RenderResult {
        val plan = LookPlan(
            transfer, style, peaks.luminance, gainmap, hdrBoost,
            channelPeak = peaks.channel, brightnessMap = !colourHdr,
        )
        val out = HdrRenderer.render(src, transfer, plan, orientation, gainShift = 1)
        try {
            val bitmap = out.toBitmap()
            if (colourHdr && out.isHdr) {
                bitmap.gainmap = HdrRenderer.colourGain(src, transfer, plan, orientation).toGainmap(out.headroom)
            }
            return RenderResult(bitmap, out.isHdr, out.headroom, out.sourceKind)
        } finally {
            out.release()
        }
    }

    /** Estimates the converted file size by encoding a small version with the real encoder and scaling up. */
    suspend fun estimateSize(options: ConvertOptions): Long = use {
        val (w, h) = options.size.fit(width, height)
        if (HardwareHeicEncoder.isAvailable()) {
            options.targetBytes(sourceBytes, width.toLong() * height, w.toLong() * h)?.let { return@use it }
        }
        val plan = LookPlan(
            smallTransfer, options.sdrStyle, peaks.luminance, options.format != OutputFormat.SDR_HEIC, options.hdrBoost,
            channelPeak = peaks.channel, brightnessMap = options.format != OutputFormat.MAX_JPEG,
        )
        val encoded = if (options.format == OutputFormat.MAX_JPEG) {
            MaxQualityJpeg.encode(medium, smallTransfer, plan, orientation, options.quality, options.colourHdr, null).size
        } else {
            val out = HdrRenderer.render(medium, smallTransfer, plan, orientation, gainShift = 1)
            try {
                HifConverter.encode(out, exifTiff = null, options = options).size
            } finally {
                out.release()
            }
        }
        val ratio = (w.toDouble() * h / (medium.width.toDouble() * medium.height)).coerceAtLeast(1.0)
        // Larger images compress slightly better per pixel (~area^0.86).
        (encoded * ratio.pow(0.86)).toLong()
    }

    private suspend fun <T> use(block: suspend () -> T): T = withContext(Dispatchers.Default) {
        lock.withLock {
            // Cancels the caller: whoever asked has moved on to another photo.
            if (closed) throw CancellationException("Preview was closed")
            block()
        }
    }

    suspend fun close() = withContext(NonCancellable) {
        lock.withLock {
            if (!closed) {
                closed = true
                large.release(); medium.release(); tiny.release()
            }
        }
    }

    companion object {
        /** Longest side kept for the full-screen view. */
        const val MAX_SIDE = 4096

        suspend fun open(bytes: ByteArray): PreviewSession = withContext(Dispatchers.Default) {
            val info = SourceInfo(bytes)
            val longest = info.dimensions?.let { maxOf(it.first, it.second) } ?: Int.MAX_VALUE
            val decoded = HifConverter.decodeSafe(bytes, if (longest > MAX_SIDE) MAX_SIDE else 0, prefer10Bit = !info.isHdr)
            val transfer: SourceTransfer
            val large: PixelImage
            try {
                transfer = HdrRenderer.transferFor(decoded, info.nclx)
                large = PixelImage.copyOf(decoded)
            } finally {
                decoded.recycle()
            }
            val held = arrayListOf(large)
            try {
                val peaks = HdrRenderer.measurePeaks(large, transfer)
                val side = max(large.width, large.height)
                val medium = Downscale.box(large, (side / 1024).coerceAtLeast(1)).also { held += it }
                val tiny = Downscale.box(medium, (max(medium.width, medium.height) / 200).coerceAtLeast(1)).also { held += it }
                PreviewSession(
                    width = info.dimensions?.first ?: large.width,
                    height = info.dimensions?.second ?: large.height,
                    isHdrSource = info.isHdr,
                    sourceBytes = bytes.size.toLong(),
                    orientation = info.orientation,
                    peaks = peaks,
                    large = large,
                    largeTransfer = transfer,
                    medium = medium,
                    tiny = tiny,
                    smallTransfer = transfer.withLayout(PixelLayout.RGBA_1010102),
                )
            } catch (t: Throwable) {
                held.forEach { it.release() }
                throw t
            }
        }
    }
}

/** Integer-factor box downscaling of packed pixels, averaging code values. */
internal object Downscale {
    /** Always returns a new RGBA_1010102 image. Pixels past the last whole cell are dropped. */
    suspend fun box(src: PixelImage, requestedFactor: Int): PixelImage {
        val factor = requestedFactor.coerceIn(1, min(src.width, src.height))
        val w = max(1, src.width / factor)
        val h = max(1, src.height / factor)
        val out = PixelPool.acquire(w * h * 4)
        try {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
            coroutineScope {
                List(threads) { t ->
                    async(Dispatchers.Default) {
                        rows(src, factor, w, h * t / threads, h * (t + 1) / threads, out)
                    }
                }.awaitAll()
            }
        } catch (t: Throwable) {
            PixelPool.release(out)
            throw t
        }
        return PixelImage(out, w, h, w * 4, PixelLayout.RGBA_1010102)
    }

    private fun rows(src: PixelImage, f: Int, w: Int, from: Int, to: Int, dst: PixelBuffer) {
        val view = src.buffer.view(src.stride * src.height)
        val out = dst.view(w * 4 * to.coerceAtLeast(1)).asIntBuffer()
        val r = FloatArray(w); val g = FloatArray(w); val b = FloatArray(w)
        val line = IntArray(w)
        val cols = w * f
        val half = src.layout == PixelLayout.RGBA_F16
        val ints = if (half) null else view.asIntBuffer()
        val shorts = if (half) view.asShortBuffer() else null
        val iRow = IntArray(if (half) 0 else cols)
        val sRow = ShortArray(if (half) cols * 4 else 0)
        val shift = if (src.layout == PixelLayout.RGBA_8888) 8 else 10
        val mask = (1 shl shift) - 1
        val k = 1023f / (f * f) / (if (half) 1f else mask.toFloat())
        for (y in from until to) {
            r.fill(0f); g.fill(0f); b.fill(0f)
            for (sy in y * f until min(src.height, y * f + f)) {
                if (half) {
                    shorts!!.position(sy * (src.stride / 2)); shorts.get(sRow)
                    for (x in 0 until cols) {
                        val c = x / f; val o = x * 4
                        r[c] += SourceTransfer.halfToFloat(sRow[o].toInt() and 0xFFFF)
                        g[c] += SourceTransfer.halfToFloat(sRow[o + 1].toInt() and 0xFFFF)
                        b[c] += SourceTransfer.halfToFloat(sRow[o + 2].toInt() and 0xFFFF)
                    }
                } else {
                    ints!!.position(sy * (src.stride / 4)); ints.get(iRow)
                    for (x in 0 until cols) {
                        val c = x / f; val v = iRow[x]
                        r[c] += (v and mask).toFloat()
                        g[c] += ((v ushr shift) and mask).toFloat()
                        b[c] += ((v ushr (2 * shift)) and mask).toFloat()
                    }
                }
            }
            for (x in 0 until w) {
                val ri = (r[x] * k + 0.5f).toInt().coerceIn(0, 1023)
                val gi = (g[x] * k + 0.5f).toInt().coerceIn(0, 1023)
                val bi = (b[x] * k + 0.5f).toInt().coerceIn(0, 1023)
                line[x] = (3 shl 30) or (bi shl 20) or (gi shl 10) or ri
            }
            out.position(y * w)
            out.put(line)
        }
    }
}

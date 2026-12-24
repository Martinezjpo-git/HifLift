package app.hiflift.engine

import android.graphics.Bitmap
import android.graphics.Matrix
import com.radzivon.bartoshyk.avif.coder.Coder
import com.radzivon.bartoshyk.avif.coder.HeicChromaSubsampling
import com.radzivon.bartoshyk.avif.coder.HeifQualityArg
import com.radzivon.bartoshyk.avif.coder.HevcEncodingOptions
import com.radzivon.bartoshyk.avif.coder.HevcSpeed
import com.radzivon.bartoshyk.avif.coder.PreferredColorConfig
import com.radzivon.bartoshyk.avif.coder.ScaleMode
import com.radzivon.bartoshyk.avif.coder.ScalingQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.pow

enum class OutputFormat(
    val label: String,
    val shortLabel: String,
    val extension: String,
    val mimeType: String,
    val description: String,
) {
    ULTRA_HDR_HEIC(
        label = "Ultra HDR HEIC",
        shortLabel = "HDR HEIC",
        extension = "heic",
        mimeType = "image/heic",
        description = "HDR with the same efficient compression your camera uses. Best for everyday use.",
    ),
    MAX_JPEG(
        label = "Maximum quality",
        shortLabel = "Maximum",
        extension = "jpg",
        mimeType = "image/jpeg",
        description = "A JPEG with full colour detail and full-colour HDR. About three to four times the size of the camera file.",
    ),
    ULTRA_HDR_JPEG(
        label = "Ultra HDR JPEG",
        shortLabel = "HDR JPEG",
        extension = "jpg",
        mimeType = "image/jpeg",
        description = "Opens everywhere, and shows HDR where the app supports it. Larger file.",
    ),
    SDR_HEIC(
        label = "SDR HEIC",
        shortLabel = "SDR HEIC",
        extension = "heic",
        mimeType = "image/heic",
        description = "Compact Display-P3 file without HDR.",
    );

    val isHeic: Boolean get() = extension == "heic"
}

/** Longest side of the converted photo. */
enum class OutputSize(val label: String, val maxSide: Int, val description: String) {
    FULL("Full", 0, "Every pixel from the camera"),
    LARGE("4K", 3840, "3840 px on the long side, enough for a TV or an A4 print"),
    SHARE("Share", 2048, "2048 px on the long side, quick to send and upload");

    /** Dimensions after fitting [w] x [h] inside this size. Never enlarges. */
    fun fit(w: Int, h: Int): Pair<Int, Int> {
        val longest = maxOf(w, h)
        if (maxSide == 0 || longest <= maxSide) return w to h
        val k = maxSide.toDouble() / longest
        return (w * k).toInt().coerceAtLeast(1) to (h * k).toInt().coerceAtLeast(1)
    }
}

data class ConvertOptions(
    val format: OutputFormat = OutputFormat.ULTRA_HDR_HEIC,
    val quality: Int = 95,
    val sdrStyle: SdrStyle = SdrStyle.NATURAL,
    val preserveMetadata: Boolean = true,
    val tenBitHeic: Boolean = false,
    val hdrBoost: Boolean = true,
    val size: OutputSize = OutputSize.FULL,
    /** For [OutputFormat.MAX_JPEG]: store HDR per colour channel. Off stores brightness only. */
    val colourHdr: Boolean = true,
    /** HEIC only: choose the quality so that the file is about as large as the original. */
    val matchSourceSize: Boolean = false,
) {
    /** Size to aim for, or null to use [quality] as it is. */
    internal fun targetBytes(sourceBytes: Long, sourceArea: Long, area: Long): Long? =
        if (!matchSourceSize || !format.isHeic || sourceArea <= 0) null
        else (sourceBytes * (area.toDouble() / sourceArea).coerceAtMost(1.0).pow(0.86)).toLong()
}

data class HifInspection(
    val width: Int,
    val height: Int,
    val isHdr: Boolean,
    val transferLabel: String,
    val orientation: Int,
    val captureTimeMillis: Long?,
    val exifSummary: String,
    val rating: Int?,
    val hasThumbnail: Boolean,
)

/** What the grid needs from a file, gathered in one pass. */
class CardRead(val inspection: HifInspection, val thumbnail: Bitmap?)

class ConversionOutput(
    val bytes: ByteArray,
    val extension: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val isHdr: Boolean,
    val headroom: Float,
    val captureTimeMillis: Long?,
)

/** Header facts shared by conversion and preview. */
internal class SourceInfo(bytes: ByteArray) {
    private val heif = HeifFile.open(ArraySource(bytes))
    val nclx = heif.nclx()
    val exif = heif.exifTiff()?.let { Exif(it) }
    val dimensions = heif.dimensions()
    val orientation = pixelOrientation(heif.irot(), exif)
    val isHdr = nclx?.isHlg == true || nclx?.isPq == true
}

/** The decoder applies 'irot' itself, so EXIF orientation only counts when there is no rotation box. */
private fun pixelOrientation(irot: Int?, exif: Exif?): Int =
    if (irot != null && irot != 0) 1 else (exif?.orientation ?: 1)

object HifConverter {
    private val coder = Coder()

    /** Most EXIF a single JPEG segment can hold. */
    private const val JPEG_EXIF_LIMIT = 65_520

    suspend fun inspect(src: ByteSource): HifInspection = withContext(Dispatchers.IO) { inspect(HeifFile.open(src)) }

    private fun inspect(heif: HeifFile): HifInspection {
        val nclx = heif.nclx()
        val dims = heif.dimensions() ?: (0 to 0)
        val exif = heif.exifTiff()?.let { Exif(it) }
        return HifInspection(
            width = dims.first,
            height = dims.second,
            isHdr = nclx?.isHlg == true || nclx?.isPq == true,
            transferLabel = when {
                nclx?.isHlg == true -> "HLG"
                nclx?.isPq == true -> "PQ"
                else -> "SDR"
            },
            orientation = pixelOrientation(heif.irot(), exif),
            captureTimeMillis = exif?.captureTimeMillis,
            exifSummary = exif?.summary().orEmpty(),
            rating = heif.xmpRating() ?: exif?.rating,
            hasThumbnail = heif.bestThumbnailId() != null,
        )
    }

    /**
     * Reads metadata and the grid thumbnail in a single pass over the file. A file without an embedded
     * thumbnail needs a full decode, which is skipped when [embeddedOnly] is set.
     */
    suspend fun readCard(source: ByteSource, embeddedOnly: Boolean, maxDim: Int = 480): CardRead =
        withContext(Dispatchers.IO) {
            val src = HeadCachedSource(source)
            val heif = HeifFile.open(src)
            val inspection = inspect(heif)
            val wanted = inspection.hasThumbnail || !embeddedOnly
            CardRead(inspection, if (wanted) runCatching { thumbnail(src, heif, maxDim) }.getOrNull() else null)
        }

    /** Fast grid thumbnail: uses the embedded 'thmb' item when available, falling back to a sampled decode. */
    suspend fun decodeThumbnail(src: ByteSource, maxDim: Int = 480): Bitmap? = withContext(Dispatchers.IO) {
        runCatching { thumbnail(src, HeifFile.open(src), maxDim) }.getOrNull()
    }

    private fun thumbnail(src: ByteSource, heif: HeifFile, maxDim: Int): Bitmap {
        val exif = heif.exifTiff()?.let { Exif(it) }
        val irot = heif.irot()
        val thumbId = heif.bestThumbnailId()
        val data = if (thumbId != null) heif.extractItemAsHeif(thumbId) else src.read(0, src.size.toInt())
        val raw = coder.decodeSampled(
            HeifFile.normalizeMatrixForDecoder(data),
            maxDim,
            maxDim,
            PreferredColorConfig.RGBA_8888,
            ScaleMode.FIT,
            ScalingQuality.DEFAULT,
        )
        // extractItemAsHeif strips irot, so a thumbnail takes the EXIF orientation (or irot as a fallback).
        val orientation = if (thumbId != null) exif?.orientation ?: irotToExif(irot) else pixelOrientation(irot, exif)
        return rotateBitmapIfNeeded(raw, orientation)
    }

    /** Converts one photo, keeping EXIF and capture time and, for HDR formats, writing a gain map. */
    suspend fun convert(bytes: ByteArray, options: ConvertOptions): ConversionOutput = withContext(Dispatchers.Default) {
        val info = SourceInfo(bytes)
        val limit = scaledLimit(info, options.size)
        val wantsGainmap = options.format != OutputFormat.SDR_HEIC && (info.isHdr || options.hdrBoost)

        // SDR HIF with the camera's own look and no gain map: hand the decoded pixels straight to the encoder.
        if (!info.isHdr && !wantsGainmap && options.sdrStyle == SdrStyle.NATURAL &&
            options.format.isHeic && HardwareHeicEncoder.isAvailable(options.tenBitHeic)
        ) {
            encodeUntouched(bytes, info, limit, options)?.let { return@withContext it }
        }

        val decoded = decodeSafe(bytes, limit, prefer10Bit = !info.isHdr)
        val transfer: SourceTransfer
        val source: PixelImage
        try {
            transfer = HdrRenderer.transferFor(decoded, info.nclx)
            source = PixelImage.copyOf(decoded)
        } finally {
            decoded.recycle()
        }
        ensureActive()
        val rendered = try {
            val peaks = HdrRenderer.measurePeaks(source, transfer)
            val plan = LookPlan(
                transfer = transfer,
                style = options.sdrStyle,
                peak = peaks.luminance,
                makeGainmap = options.format != OutputFormat.SDR_HEIC,
                hdrBoost = options.hdrBoost,
                channelPeak = peaks.channel,
                brightnessMap = options.format != OutputFormat.MAX_JPEG,
            )
            if (options.format == OutputFormat.MAX_JPEG) {
                val swap = Orient.swapsAxes(info.orientation)
                val w = if (swap) source.height else source.width
                val h = if (swap) source.width else source.height
                val jpeg = MaxQualityJpeg.encode(
                    source, transfer, plan, info.orientation, options.quality, options.colourHdr,
                    patchedExif(info, options, w, h)?.let { Exif(it).fitting(JPEG_EXIF_LIMIT) },
                )
                return@withContext output(jpeg, options, info, w, h, if (plan.isHdr) plan.effectivePeak else 1f)
            }
            HdrRenderer.render(source, transfer, plan, info.orientation, gainShift(source, options.format))
        } finally {
            source.release()
        }
        try {
            ensureActive()
            val exif = patchedExif(info, options, rendered.base.width, rendered.base.height)
            output(encode(rendered, exif, options, target(bytes, info, options, rendered.base)), options, info, rendered.base.width, rendered.base.height, rendered.headroom)
        } finally {
            rendered.release()
        }
    }

    /** Fast path without rendering. Returns null when the pixels or the encoder do not allow it. */
    private suspend fun encodeUntouched(
        bytes: ByteArray,
        info: SourceInfo,
        limit: Int,
        options: ConvertOptions,
    ): ConversionOutput? {
        val oriented = rotateBitmapIfNeeded(decodeSafe(bytes, limit, prefer10Bit = true), info.orientation)
        val nclx = HardwareHeicEncoder.nclxFor(oriented.colorSpace)
        val image = try {
            if (oriented.config == Bitmap.Config.RGBA_F16) return null
            PixelImage.copyOf(oriented)
        } finally {
            oriented.recycle()
        }
        try {
            val encoded = HardwareHeicEncoder.encodeHeic(
                pixels = image,
                nclx = nclx,
                gain = null,
                gainMeta = null,
                exifTiff = patchedExif(info, options, image.width, image.height),
                quality = options.quality,
                tenBit = options.tenBitHeic,
                targetBytes = target(bytes, info, options, image),
            )
            return output(encoded, options, info, image.width, image.height, headroom = 1f)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        } finally {
            image.release()
        }
    }

    private fun target(source: ByteArray, info: SourceInfo, options: ConvertOptions, out: PixelImage): Long? =
        options.targetBytes(
            source.size.toLong(),
            info.dimensions?.let { it.first.toLong() * it.second } ?: 0L,
            out.width.toLong() * out.height,
        )

    private fun output(encoded: ByteArray, o: ConvertOptions, info: SourceInfo, w: Int, h: Int, headroom: Float) =
        ConversionOutput(
            bytes = encoded,
            extension = o.format.extension,
            mimeType = o.format.mimeType,
            width = w,
            height = h,
            isHdr = headroom > 1f,
            headroom = headroom,
            captureTimeMillis = info.exif?.captureTimeMillis,
        )

    private fun patchedExif(info: SourceInfo, options: ConvertOptions, w: Int, h: Int): ByteArray? =
        if (options.preserveMetadata) info.exif?.patched(newOrientation = 1, width = w, height = h) else null

    /** Longest side to ask the decoder for, or 0 to decode every pixel. */
    private fun scaledLimit(info: SourceInfo, size: OutputSize): Int {
        val longest = info.dimensions?.let { maxOf(it.first, it.second) } ?: 0
        return if (size.maxSide in 1 until longest) size.maxSide else 0
    }

    /**
     * Gain-map cell size as a power of two. HEIC gets a quarter-resolution map for large photos (it only
     * holds smooth luminance ratios); JPEG keeps half resolution.
     */
    private fun gainShift(img: PixelImage, format: OutputFormat): Int =
        if (format == OutputFormat.ULTRA_HDR_HEIC && maxOf(img.width, img.height) > 4096) 2 else 1

    internal fun decodeSafe(bytes: ByteArray, maxSide: Int, prefer10Bit: Boolean): Bitmap {
        val patched = HeifFile.normalizeMatrixForDecoder(bytes)
        val configs = if (prefer10Bit) {
            listOf(PreferredColorConfig.RGBA_1010102, PreferredColorConfig.RGBA_F16, PreferredColorConfig.DEFAULT)
        } else {
            listOf(PreferredColorConfig.RGBA_F16, PreferredColorConfig.RGBA_1010102, PreferredColorConfig.DEFAULT)
        }
        var lastError: Throwable? = null
        for (cfg in configs) {
            try {
                return if (maxSide > 0) {
                    coder.decodeSampled(patched, maxSide, maxSide, cfg, ScaleMode.FIT, ScalingQuality.DEFAULT)
                } else {
                    coder.decode(patched, cfg)
                }
            } catch (e: OutOfMemoryError) {
                throw e
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("This file could not be decoded: ${lastError?.message ?: "unknown format"}", lastError)
    }

    /** Encodes in hardware when possible, and otherwise with the bundled software encoder. */
    internal suspend fun encode(
        rendered: RenderedPixels,
        exifTiff: ByteArray?,
        options: ConvertOptions,
        targetBytes: Long? = null,
    ): ByteArray {
        val tenBit = options.tenBitHeic && !rendered.isHdr
        if (options.format.isHeic && HardwareHeicEncoder.isAvailable(tenBit)) {
            try {
                return HardwareHeicEncoder.encodeHeic(
                    pixels = rendered.base,
                    nclx = HardwareHeicEncoder.nclxFor(ColorMath.DISPLAY_P3),
                    gain = rendered.gain,
                    gainMeta = rendered.gainMeta,
                    exifTiff = exifTiff,
                    quality = options.quality,
                    tenBit = tenBit,
                    targetBytes = targetBytes,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Fall through to software.
            }
        }
        val bitmap = rendered.toBitmap()
        try {
            return encodeBitmap(bitmap, exifTiff, options)
        } finally {
            bitmap.recycle()
        }
    }

    private fun encodeBitmap(
        bitmap: Bitmap,
        exifTiff: ByteArray?,
        options: ConvertOptions,
    ): ByteArray {
        val q = options.quality.coerceIn(50, 100)
        return when (options.format) {
            OutputFormat.ULTRA_HDR_HEIC, OutputFormat.SDR_HEIC -> {
                val exifBuf = exifTiff?.let {
                    ByteBuffer.allocateDirect(it.size).apply { put(it); rewind() }
                }
                val encOpts = HevcEncodingOptions(
                    quality = HeifQualityArg.Quality(q),
                    chromaSubsampling = HeicChromaSubsampling.YUV420,
                    speed = HevcSpeed.FAST,
                    ignoreGainmapErrors = false,
                )
                try {
                    coder.encodeHeic(bitmap, exif = exifBuf, options = encOpts)
                } catch (_: Throwable) {
                    // Fallback: allow encoding without gainmap if native encoder rejects a corner case.
                    exifBuf?.rewind()
                    coder.encodeHeic(bitmap, exif = exifBuf, options = encOpts.copy(ignoreGainmapErrors = true))
                }
            }
            OutputFormat.MAX_JPEG -> error("Written by MaxQualityJpeg")
            OutputFormat.ULTRA_HDR_JPEG -> {
                val out = ByteArrayOutputStream()
                // On Android 14+, Bitmap.compress(JPEG) writes Ultra HDR (base + gainmap + MPF + XMP).
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)) { "JPEG compression failed" }
                val jpeg = out.toByteArray()
                val exif = exifTiff?.let { Exif(it).fitting(JPEG_EXIF_LIMIT) }
                if (exif != null) injectExifIntoJpeg(jpeg, exif) else jpeg
            }
        }
    }

    /** Inserts an EXIF APP1 segment right after SOI (FF D8) without disturbing MPF/XMP segments. */
    internal fun injectExifIntoJpeg(jpeg: ByteArray, exifTiff: ByteArray): ByteArray {
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return jpeg
        val header = byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0)
        val segLen = 2 + header.size + exifTiff.size
        if (segLen > 0xFFFF) return jpeg
        val out = ByteArrayOutputStream(jpeg.size + segLen + 2)
        out.write(0xFF); out.write(0xD8)
        out.write(0xFF); out.write(0xE1)
        out.write((segLen shr 8) and 0xFF); out.write(segLen and 0xFF)
        out.write(header)
        out.write(exifTiff)

        // Skip any existing empty Exif APP1 immediately after SOI so we don't duplicate it.
        var pos = 2
        if (pos + 10 < jpeg.size && jpeg[pos] == 0xFF.toByte() && jpeg[pos + 1] == 0xE1.toByte()) {
            val len = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            val isExif = jpeg[pos + 4] == 'E'.code.toByte() && jpeg[pos + 5] == 'x'.code.toByte() &&
                jpeg[pos + 6] == 'i'.code.toByte() && jpeg[pos + 7] == 'f'.code.toByte()
            if (isExif && pos + 2 + len <= jpeg.size) {
                pos += 2 + len
            }
        }
        out.write(jpeg, pos, jpeg.size - pos)
        return out.toByteArray()
    }

    private fun irotToExif(irotCcw: Int?): Int = when (irotCcw) {
        90 -> 8
        180 -> 3
        270 -> 6
        else -> 1
    }

    private fun rotateBitmapIfNeeded(src: Bitmap, orientation: Int): Bitmap {
        if (orientation == 1) return src
        val m = Matrix()
        when (orientation) {
            2 -> m.setScale(-1f, 1f)
            3 -> m.setRotate(180f)
            4 -> { m.setRotate(180f); m.postScale(-1f, 1f) }
            5 -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.setRotate(90f)
            7 -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            8 -> m.setRotate(-90f)
            else -> return src
        }
        val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (rotated !== src) src.recycle()
        return rotated
    }
}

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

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
        description = "Smallest size with ISO gain map; native HDR on Galaxy S24 Ultra",
    ),
    ULTRA_HDR_JPEG(
        label = "Ultra HDR JPEG",
        shortLabel = "HDR JPEG",
        extension = "jpg",
        mimeType = "image/jpeg",
        description = "Works everywhere (Instagram, WhatsApp, Windows) with HDR in Gallery",
    ),
    SDR_HEIC(
        label = "SDR HEIC",
        shortLabel = "SDR HEIC",
        extension = "heic",
        mimeType = "image/heic",
        description = "Compact Display-P3 HEIC without gain map",
    ),
}

data class ConvertOptions(
    val format: OutputFormat = OutputFormat.ULTRA_HDR_HEIC,
    val quality: Int = 95,
    val sdrStyle: SdrStyle = SdrStyle.NATURAL,
    val preserveMetadata: Boolean = true,
    val tenBitHeic: Boolean = false,
    val hdrBoost: Boolean = true,
)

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

data class ConversionOutput(
    val bytes: ByteArray,
    val extension: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val isHdr: Boolean,
    val headroom: Float,
    val captureTimeMillis: Long?,
)

object HifConverter {
    private val coder = Coder()

    suspend fun inspect(src: ByteSource): HifInspection = withContext(Dispatchers.IO) {
        val heif = HeifFile.open(src)
        val nclx = heif.nclx()
        val dims = heif.dimensions() ?: (0 to 0)
        val exif = heif.exifTiff()?.let { Exif(it) }
        val irot = heif.irot()
        val orientation = if (irot != null && irot != 0) 1 else (exif?.orientation ?: 1)
        val isHdr = nclx?.isHlg == true || nclx?.isPq == true
        val transferLabel = when {
            nclx?.isHlg == true -> "HLG HDR"
            nclx?.isPq == true -> "PQ HDR"
            else -> "SDR"
        }
        HifInspection(
            width = dims.first,
            height = dims.second,
            isHdr = isHdr,
            transferLabel = transferLabel,
            orientation = orientation,
            captureTimeMillis = exif?.captureTimeMillis,
            exifSummary = exif?.summary().orEmpty(),
            rating = exif?.rating,
            hasThumbnail = heif.bestThumbnailId() != null,
        )
    }

    /** Fast grid thumbnail: uses the embedded 'thmb' item when available, falling back to sampled decode. */
    suspend fun decodeThumbnail(src: ByteSource, maxDim: Int = 480): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val heif = HeifFile.open(src)
            val exif = heif.exifTiff()?.let { Exif(it) }
            val irot = heif.irot()
            val thumbId = heif.bestThumbnailId()
            val rawBitmap = if (thumbId != null) {
                val mini = HeifFile.normalizeMatrixForDecoder(heif.extractItemAsHeif(thumbId))
                coder.decodeSampled(
                    mini,
                    maxDim,
                    maxDim,
                    PreferredColorConfig.RGBA_8888,
                    ScaleMode.FIT,
                    ScalingQuality.DEFAULT,
                )
            } else {
                val all = HeifFile.normalizeMatrixForDecoder(src.read(0, src.size.toInt()))
                coder.decodeSampled(
                    all,
                    maxDim,
                    maxDim,
                    PreferredColorConfig.RGBA_8888,
                    ScaleMode.FIT,
                    ScalingQuality.DEFAULT,
                )
            }
            val orientation = if (thumbId != null) {
                // extractItemAsHeif strips irot, so apply EXIF orientation (or irot fallback).
                exif?.orientation ?: irotToExif(irot)
            } else {
                if (irot != null && irot != 0) 1 else (exif?.orientation ?: 1)
            }
            rotateBitmapIfNeeded(rawBitmap, orientation)
        }.getOrNull()
    }

    /** Decodes a screen-sized preview with optional HDR gain map for the full-screen viewer. */
    suspend fun decodePreview(
        bytes: ByteArray,
        maxDim: Int = 2048,
        style: SdrStyle = SdrStyle.NATURAL,
        makeGainmap: Boolean = true,
        hdrBoost: Boolean = true,
    ): RenderResult = withContext(Dispatchers.Default) {
        val heif = HeifFile.open(ArraySource(bytes))
        val nclx = heif.nclx()
        val exif = heif.exifTiff()?.let { Exif(it) }
        val irot = heif.irot()
        val orientation = if (irot != null && irot != 0) 1 else (exif?.orientation ?: 1)

        val decoded = decodeSafe(bytes, maxDim, maxDim)
        try {
            HdrRenderer.render(
                src = decoded,
                nclx = nclx,
                style = style,
                orientation = orientation,
                makeGainmap = makeGainmap,
                hdrBoost = hdrBoost,
            )
        } finally {
            decoded.recycle()
        }
    }

    /** Estimates output file size in bytes by encoding a 1024px preview and scaling by pixel area. */
    suspend fun estimateOutputSize(
        bytes: ByteArray,
        options: ConvertOptions,
    ): Long = withContext(Dispatchers.Default) {
        val heif = HeifFile.open(ArraySource(bytes))
        val fullDims = heif.dimensions()
        val preview = decodePreview(
            bytes = bytes,
            maxDim = 1024,
            style = options.sdrStyle,
            makeGainmap = options.format != OutputFormat.SDR_HEIC,
            hdrBoost = options.hdrBoost,
        )
        try {
            val encoded = encodeBitmap(preview.base, exifTiff = null, options = options)
            val fullPixels = if (fullDims != null && fullDims.first > 0 && fullDims.second > 0) {
                fullDims.first.toDouble() * fullDims.second.toDouble()
            } else {
                preview.base.width.toDouble() * preview.base.height.toDouble()
            }
            val previewPixels = (preview.base.width.toDouble() * preview.base.height.toDouble()).coerceAtLeast(1.0)
            val areaRatio = (fullPixels / previewPixels).coerceAtLeast(1.0)
            // Compression efficiency improves slightly at higher resolutions (~area^0.86).
            val scaled = encoded.size.toDouble() * Math.pow(areaRatio, 0.86)
            scaled.toLong().coerceAtLeast(encoded.size.toLong())
        } finally {
            preview.base.recycle()
        }
    }

    /** Full-resolution conversion preserving EXIF, 10-bit depth, HDR gain map, and capture time. */
    suspend fun convert(
        bytes: ByteArray,
        options: ConvertOptions,
    ): ConversionOutput = withContext(Dispatchers.Default) {
        val heif = HeifFile.open(ArraySource(bytes))
        val nclx = heif.nclx()
        val exifObj = heif.exifTiff()?.let { Exif(it) }
        val irot = heif.irot()
        val orientation = if (irot != null && irot != 0) 1 else (exifObj?.orientation ?: 1)
        val sourceIsHdr = nclx?.isHlg == true || nclx?.isPq == true

        // Zero-copy fast path for SDR HIF when Natural look + no HDR boost is selected.
        val wantsGainmap = options.format != OutputFormat.SDR_HEIC && (sourceIsHdr || options.hdrBoost)
        if (!sourceIsHdr && !wantsGainmap && options.sdrStyle == SdrStyle.NATURAL &&
            options.format != OutputFormat.ULTRA_HDR_JPEG && HardwareHeicEncoder.isAvailable(options.tenBitHeic)
        ) {
            val decoded10 = decodeSafe(bytes, 0, 0, prefer10Bit = true)
            val oriented = try {
                rotateBitmapIfNeeded(decoded10, orientation)
            } catch (t: Throwable) {
                decoded10.recycle()
                throw t
            }
            try {
                val patchedExif = if (options.preserveMetadata) {
                    exifObj?.patched(
                        newOrientation = 1,
                        width = oriented.width,
                        height = oriented.height,
                    )
                } else null
                val encoded = runCatching {
                    HardwareHeicEncoder.encodeHeic(
                        bitmap = oriented,
                        exifTiff = patchedExif,
                        quality = options.quality,
                        tenBit = options.tenBitHeic,
                    )
                }.getOrElse {
                    encodeBitmap(oriented, patchedExif, options)
                }
                return@withContext ConversionOutput(
                    bytes = encoded,
                    extension = options.format.extension,
                    mimeType = options.format.mimeType,
                    width = oriented.width,
                    height = oriented.height,
                    isHdr = false,
                    headroom = 1f,
                    captureTimeMillis = exifObj?.captureTimeMillis,
                )
            } finally {
                oriented.recycle()
            }
        }

        val decoded = decodeSafe(bytes, 0, 0, prefer10Bit = !sourceIsHdr)
        val rendered = try {
            HdrRenderer.render(
                src = decoded,
                nclx = nclx,
                style = options.sdrStyle,
                orientation = orientation,
                makeGainmap = options.format != OutputFormat.SDR_HEIC,
                hdrBoost = options.hdrBoost,
            )
        } finally {
            decoded.recycle()
        }

        try {
            val patchedExif = if (options.preserveMetadata) {
                exifObj?.patched(
                    newOrientation = 1,
                    width = rendered.base.width,
                    height = rendered.base.height,
                )
            } else null

            // Use hardware encoder for BOTH SDR HEIC and Ultra HDR HEIC (with Gainmap!) when available.
            val useTenBit = options.tenBitHeic && !rendered.isHdr
            val encoded = if (options.format != OutputFormat.ULTRA_HDR_JPEG && HardwareHeicEncoder.isAvailable(useTenBit)) {
                runCatching {
                    HardwareHeicEncoder.encodeHeic(
                        bitmap = rendered.base,
                        exifTiff = patchedExif,
                        quality = options.quality,
                        tenBit = useTenBit,
                    )
                }.getOrElse {
                    encodeBitmap(rendered.base, patchedExif, options)
                }
            } else {
                encodeBitmap(rendered.base, patchedExif, options)
            }
            ConversionOutput(
                bytes = encoded,
                extension = options.format.extension,
                mimeType = options.format.mimeType,
                width = rendered.base.width,
                height = rendered.base.height,
                isHdr = rendered.isHdr,
                headroom = rendered.headroom,
                captureTimeMillis = exifObj?.captureTimeMillis,
            )
        } finally {
            rendered.base.recycle()
        }
    }

    private fun decodeSafe(bytes: ByteArray, w: Int, h: Int, prefer10Bit: Boolean = false): Bitmap {
        val patched = HeifFile.normalizeMatrixForDecoder(bytes)
        val configs = if (prefer10Bit) {
            listOf(
                PreferredColorConfig.RGBA_1010102,
                PreferredColorConfig.RGBA_F16,
                PreferredColorConfig.DEFAULT,
            )
        } else {
            listOf(
                PreferredColorConfig.RGBA_F16,
                PreferredColorConfig.RGBA_1010102,
                PreferredColorConfig.DEFAULT,
            )
        }
        var lastError: Throwable? = null
        for (cfg in configs) {
            try {
                return if (w > 0 && h > 0) {
                    coder.decodeSampled(patched, w, h, cfg, ScaleMode.FIT, ScalingQuality.DEFAULT)
                } else {
                    coder.decode(patched, cfg)
                }
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw IllegalStateException("Failed to decode HIF image", lastError)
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
            OutputFormat.ULTRA_HDR_JPEG -> {
                val out = ByteArrayOutputStream()
                // On Android 14+, Bitmap.compress(JPEG) writes Ultra HDR (base + gainmap + MPF + XMP).
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, q, out)) { "JPEG compression failed" }
                val jpeg = out.toByteArray()
                if (exifTiff != null && exifTiff.size <= 65520) {
                    injectExifIntoJpeg(jpeg, exifTiff)
                } else {
                    jpeg
                }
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

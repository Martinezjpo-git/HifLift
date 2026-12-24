package app.hiflift

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hiflift.engine.ConvertOptions
import app.hiflift.engine.HardwareHeicEncoder
import app.hiflift.engine.HdrRenderer
import app.hiflift.engine.HifConverter
import app.hiflift.engine.LookPlan
import app.hiflift.engine.MaxQualityJpeg
import app.hiflift.engine.Nclx
import app.hiflift.engine.OutputFormat
import app.hiflift.engine.PixelImage
import app.hiflift.engine.SdrStyle
import com.radzivon.bartoshyk.avif.coder.Coder
import com.radzivon.bartoshyk.avif.coder.HeicChromaSubsampling
import com.radzivon.bartoshyk.avif.coder.HeifQualityArg
import com.radzivon.bartoshyk.avif.coder.HevcEncodingOptions
import com.radzivon.bartoshyk.avif.coder.HevcSpeed
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class HifConversionInstrumentedTest {

    private fun createHlg10BitBitmap(width: Int = 256, height: Int = 192): Bitmap {
        val hlg = ColorSpace.get(ColorSpace.Named.BT2020_HLG)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.RGBA_1010102, false, hlg)
        val buf = ByteBuffer.allocateDirect(bmp.rowBytes * height).order(ByteOrder.nativeOrder())
        val ints = buf.asIntBuffer()
        val stride = bmp.rowBytes / 4
        for (y in 0 until height) {
            for (x in 0 until width) {
                // Horizontal gradient from dark (0.04) to bright HDR highlight (0.98)
                val v = ((x.toFloat() / (width - 1)) * 960f + 40f).toInt().coerceIn(0, 1023)
                val r = v
                val g = (v * 0.9f).toInt().coerceIn(0, 1023)
                val b = ((y.toFloat() / (height - 1)) * 900f).toInt().coerceIn(0, 1023)
                ints.put(y * stride + x, (3 shl 30) or (b shl 20) or (g shl 10) or r)
            }
        }
        buf.rewind()
        bmp.copyPixelsFromBuffer(buf)
        return bmp
    }

    @Test
    fun rendersHlg10BitToUltraHdrGainmapAndJpeg() = runBlocking {
        val src = createHlg10BitBitmap(256, 192)
        val nclx = Nclx(primaries = 9, transfer = 18, matrix = 9, fullRange = true)
        val rendered = HdrRenderer.render(
            src = src,
            nclx = nclx,
            style = SdrStyle.NATURAL,
            orientation = 1,
            makeGainmap = true,
        )
        src.recycle()

        try {
            assertEquals(256, rendered.base.width)
            assertEquals(192, rendered.base.height)
            assertTrue("Expected HDR render with headroom > 1.2, got ${rendered.headroom}", rendered.isHdr && rendered.headroom > 1.2f)
            assertTrue("Rendered bitmap must carry a Gainmap", rendered.base.hasGainmap())

            // Compress to Ultra HDR JPEG via Android's native pipeline and verify Gainmap survives round-trip
            val out = ByteArrayOutputStream()
            assertTrue(rendered.base.compress(Bitmap.CompressFormat.JPEG, 92, out))
            val jpeg = out.toByteArray()
            assertTrue("JPEG should be non-empty", jpeg.size > 1000)

            val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertNotNull(decoded)
            assertTrue("Decoded Ultra HDR JPEG should preserve Gainmap", decoded.hasGainmap())
            decoded.recycle()
        } finally {
            rendered.base.recycle()
        }
    }

    @Test
    fun rendersOrientation90Correctly() = runBlocking {
        val src = createHlg10BitBitmap(160, 120)
        val rendered = HdrRenderer.render(
            src = src,
            nclx = Nclx(9, 18, 9, true),
            style = SdrStyle.PUNCHY,
            orientation = 6, // 90 deg CW
            makeGainmap = true,
        )
        src.recycle()
        try {
            assertEquals(120, rendered.base.width)
            assertEquals(160, rendered.base.height)
            assertTrue(rendered.base.hasGainmap())
            val gm = rendered.base.gainmap!!
            assertEquals(60, gm.gainmapContents.width)
            assertEquals(80, gm.gainmapContents.height)
        } finally {
            rendered.base.recycle()
        }
    }

    @Test
    fun convertsSyntheticHlg422ToUltraHdrHeicOnArm() = runBlocking {
        // avif-coder bundles HEIC encoder for ARM64 / ARMv7 (real phones like Galaxy S24 Ultra), not x86_64 emulators.
        assumeTrue(
            "HEIC encoder is ARM-only in avif-coder",
            Build.SUPPORTED_ABIS.firstOrNull()?.startsWith("arm") == true,
        )
        val bmp = createHlg10BitBitmap(256, 192)
        val hif = Coder().encodeHeic(
            bitmap = bmp,
            options = HevcEncodingOptions(
                quality = HeifQualityArg.Quality(92),
                chromaSubsampling = HeicChromaSubsampling.YUV422,
                speed = HevcSpeed.FAST,
            ),
        )
        bmp.recycle()

        val out = HifConverter.convert(
            bytes = hif,
            options = ConvertOptions(
                format = OutputFormat.ULTRA_HDR_HEIC,
                quality = 90,
                sdrStyle = SdrStyle.NATURAL,
            ),
        )
        assertTrue("Output HEIC should be non-empty", out.bytes.size > 1000)
        assertEquals(256, out.width)
        assertEquals(192, out.height)
        assertTrue("Expected HDR output", out.isHdr && out.headroom > 1.2f)

        val decoded = Coder().decode(out.bytes)
        assertTrue("Decoded Ultra HDR HEIC should carry a Gainmap", decoded.hasGainmap())
        decoded.recycle()
    }

    /** The phone's own decoder must find the full-colour, full-size gain map. */
    @Test
    fun maximumQualityOpensAsUltraHdr() = runBlocking {
        val src = createHlg10BitBitmap(640, 480)
        val transfer = HdrRenderer.transferFor(src, Nclx(9, 18, 9, true))
        val image = PixelImage.copyOf(src)
        src.recycle()
        val jpeg = try {
            val plan = LookPlan(transfer, SdrStyle.NATURAL, HdrRenderer.measurePeak(image, transfer), true, false)
            MaxQualityJpeg.encode(image, transfer, plan, orientation = 6, quality = 98, colourGain = true, exifTiff = null)
        } finally {
            image.release()
        }
        val back = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(jpeg))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        assertEquals(480, back.width)
        assertEquals(640, back.height)
        assertEquals(ColorSpace.get(ColorSpace.Named.DISPLAY_P3), back.colorSpace)
        assertTrue("No gain map found", back.hasGainmap())
        val map = back.gainmap!!.gainmapContents
        assertEquals(480, map.width)
        assertTrue("Gain map lost its colour: ${map.config}", map.config != Bitmap.Config.ALPHA_8)
        back.recycle()
    }

    /** A size-matched HEIC must land near its target and still open as HDR on this phone. */
    @Test
    fun sizeMatchedHeicOpensAsUltraHdr() = runBlocking {
        assumeTrue("No hardware HEVC encoder", HardwareHeicEncoder.isAvailable())
        val src = createHlg10BitBitmap(2048, 1536)
        val transfer = HdrRenderer.transferFor(src, Nclx(9, 18, 9, true))
        val image = PixelImage.copyOf(src)
        src.recycle()
        val peaks = HdrRenderer.measurePeaks(image, transfer)
        val plan = LookPlan(transfer, SdrStyle.NATURAL, peaks.luminance, true, false, peaks.channel)
        val out = try { HdrRenderer.render(image, transfer, plan, 1, gainShift = 1) } finally { image.release() }
        val options = ConvertOptions(quality = 95)
        val heic = try {
            val target = HifConverter.encode(out, null, options.copy(quality = 80)).size.toLong()
            val made = HifConverter.encode(out, null, options, targetBytes = target)
            assertTrue("${made.size} for a target of $target", made.size in (target * 7 / 10)..(target * 12 / 10))
            made
        } finally {
            out.release()
        }
        val back = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(heic))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        assertEquals(2048, back.width)
        if (Build.VERSION.SDK_INT >= 36) assertTrue("No gain map found", back.hasGainmap())
        back.recycle()
    }

    /**
     * 0.3.0 read the rendered pixels with Bitmap.getPixels, which converts to sRGB, and then tagged them as
     * Display-P3. Every colour came out more saturated than the preview.
     */
    @Test
    fun hardwareHeicKeepsDisplayP3Colours() = runBlocking {
        assumeTrue("No hardware HEVC encoder", HardwareHeicEncoder.isAvailable())
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val red = Color.valueOf(0.75f, 0.25f, 0.22f, 1f, p3)
        val bmp = Bitmap.createBitmap(1024, 768, Bitmap.Config.ARGB_8888, false, p3)
        bmp.eraseColor(red.pack())
        val image = PixelImage.copyOf(bmp)
        val heic = try {
            HardwareHeicEncoder.encodeHeic(image, HardwareHeicEncoder.nclxFor(p3), null, null, null, quality = 95)
        } finally {
            image.release()
            bmp.recycle()
        }
        val back = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(heic))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val got = back.getColor(512, 384).convert(p3)
        assertEquals(red.red(), got.red(), 0.02f)
        assertEquals(red.green(), got.green(), 0.02f)
        assertEquals(red.blue(), got.blue(), 0.02f)
        back.recycle()
    }

    @Test
    fun diagnoseRealSonyHif(): Unit = runBlocking {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val f = java.io.File(ctx.externalCacheDir, "sample.heif")
        assumeTrue("No sample.heif staged at ${f.absolutePath}", f.exists())
        val bytes = f.readBytes()

        // 1) Benchmark fast Natural SDR 8-bit HW HEIC
        val tSdr0 = System.currentTimeMillis()
        val sdr = HifConverter.convert(
            bytes,
            ConvertOptions(OutputFormat.ULTRA_HDR_HEIC, 95, SdrStyle.NATURAL, hdrBoost = false),
        )
        val dtSdr = System.currentTimeMillis() - tSdr0
        android.util.Log.i("HifDiag", "FAST SDR HW HEIC: ${dtSdr}ms, ${sdr.width}x${sdr.height}, bytes=${sdr.bytes.size}")

        // 2) Benchmark Hardware Ultra HDR HEIC (Punchy + HDR Boost Gainmap!)
        val tHdr0 = System.currentTimeMillis()
        val hdr = HifConverter.convert(
            bytes,
            ConvertOptions(OutputFormat.ULTRA_HDR_HEIC, 95, SdrStyle.PUNCHY, hdrBoost = true),
        )
        val dtHdr = System.currentTimeMillis() - tHdr0
        android.util.Log.i("HifDiag", "HW ULTRA HDR HEIC: ${dtHdr}ms, ${hdr.width}x${hdr.height}, bytes=${hdr.bytes.size}, isHdr=${hdr.isHdr}, headroom=${hdr.headroom}")

        // Verify Android's native ImageDecoder opens our HW Ultra HDR HEIC with its Gainmap!
        val outFile = java.io.File(ctx.externalCacheDir, "out_hdr_test.heic")
        outFile.writeBytes(hdr.bytes)
        val src = android.graphics.ImageDecoder.createSource(outFile)
        val decodedNative = android.graphics.ImageDecoder.decodeBitmap(src) { dec, _, _ ->
            dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        }
        android.util.Log.i(
            "HifDiag",
            "NATIVE ImageDecoder: ${decodedNative.width}x${decodedNative.height} config=${decodedNative.config} hasGainmap=${decodedNative.hasGainmap()} cs=${decodedNative.colorSpace}"
        )
        assertEquals(7008, decodedNative.width)
        assertEquals(4672, decodedNative.height)
        assertTrue("Expected native ImageDecoder to detect Ultra HDR Gainmap!", decodedNative.hasGainmap())
        decodedNative.recycle()

        // Also verify BitmapRegionDecoder (zoom-in tile decoding)
        val regionDecoder = android.graphics.BitmapRegionDecoder.newInstance(outFile.absolutePath)
        val region = regionDecoder.decodeRegion(android.graphics.Rect(1000, 1000, 2024, 2024), null)
        assertNotNull("Region decode returned null", region)
        val centerPixel = region.getPixel(512, 512)
        android.util.Log.i(
            "HifDiag",
            "BitmapRegionDecoder OK! ${region.width}x${region.height} centerPixel=0x${Integer.toHexString(centerPixel)}"
        )
        assertTrue("Zoomed region should not be all-black", (centerPixel and 0x00FFFFFF) != 0)
        region.recycle()
        regionDecoder.recycle()
        outFile.delete()
    }
}

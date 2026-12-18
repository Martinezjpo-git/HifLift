package app.hiflift

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.hiflift.engine.ConvertOptions
import app.hiflift.engine.HdrRenderer
import app.hiflift.engine.HifConverter
import app.hiflift.engine.Nclx
import app.hiflift.engine.OutputFormat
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

    @Test
    fun diagnoseRealSonyHif(): Unit = runBlocking {
        val ctx = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val f = java.io.File(ctx.externalCacheDir, "sample.heif")
        assumeTrue("No sample.heif staged at ${f.absolutePath}", f.exists())
        val bytes = f.readBytes()
        val heif = app.hiflift.engine.HeifFile.open(app.hiflift.engine.ArraySource(bytes))
        val info = HifConverter.inspect(app.hiflift.engine.ArraySource(bytes))
        android.util.Log.i("HifDiag", "Inspect: $info, nclx=${heif.nclx()}, irot=${heif.irot()}, primary=${heif.primaryId}, items=${heif.items.values.map { "${it.id}:${it.type}" }}")
        val patched = app.hiflift.engine.HeifFile.normalizeMatrixForDecoder(bytes)
        val coder = Coder()
        try {
            val bmp = coder.decode(patched, com.radzivon.bartoshyk.avif.coder.PreferredColorConfig.RGBA_F16)
            android.util.Log.i("HifDiag", "DECODE OK! ${bmp.width}x${bmp.height} ${bmp.config} ${bmp.colorSpace}")
            bmp.recycle()
            val conv = HifConverter.convert(bytes, ConvertOptions(OutputFormat.ULTRA_HDR_HEIC, 90, SdrStyle.NATURAL))
            android.util.Log.i("HifDiag", "CONVERT OK! ${conv.width}x${conv.height} bytes=${conv.bytes.size} isHdr=${conv.isHdr}")
        } catch (t: Throwable) {
            android.util.Log.e("HifDiag", "DECODE FAILED: ${t.javaClass.name}: ${t.message}", t)
            throw t
        }
    }
}

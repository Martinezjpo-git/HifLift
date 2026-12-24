package app.hiflift.engine

import app.hiflift.data.OutputWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class EngineUnitTest {

    @Test
    fun colorMathRoundTripsSrgb() {
        for (v in listOf(0f, 0.02f, 0.18f, 0.5f, 1.0f)) {
            val lin = ColorMath.srgbEotf(v)
            val back = ColorMath.srgbOetf(lin)
            assertEquals(v, back, 1e-4f)
        }
    }

    @Test
    fun hlgInverseOetfMonotonic() {
        val low = ColorMath.hlgInverseOetf(0.25f)
        val mid = ColorMath.hlgInverseOetf(0.5f)
        val high = ColorMath.hlgInverseOetf(1.0f)
        assertTrue(low < mid && mid < high)
        assertEquals(1.0f, high, 1e-3f)
    }

    @Test
    fun miniHeifRoundTripParsesNclxAndDimensions() {
        // Build an 'ispe' box (6000x4000) and an HLG 'colr' nclx box (primaries=9, transfer=18, matrix=9, fullRange=1)
        val ispe = ByteBuffer.allocate(20).apply {
            putInt(20); put("ispe".toByteArray()); putInt(0); putInt(6000); putInt(4000)
        }.array()
        val colr = ByteBuffer.allocate(19).apply {
            putInt(19); put("colr".toByteArray()); put("nclx".toByteArray())
            putShort(9); putShort(18); putShort(9); put(0x80.toByte())
        }.array()
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val heifBytes = MiniHeifWriter.write("hvc1", listOf(ispe, colr), listOf(false, false), payload)

        val parsed = HeifFile.open(ArraySource(heifBytes))
        assertEquals(6000 to 4000, parsed.dimensions())
        val nclx = parsed.nclx()
        assertEquals(true, nclx?.isHlg)
        assertEquals(9, nclx?.primaries)
        assertArrayEquals(payload, parsed.itemData(parsed.primaryId))
    }

    @Test
    fun filenameAndSubfolderTemplatesResolveCleanly() {
        val ts = 1765929600000L // 2025-12-17 UTC
        val name = OutputWriter.resolveFilename("{name}_{seq}", "DSC01234", ts, 7, "heic")
        assertEquals("DSC01234_0007.heic", name)

        val folder = OutputWriter.resolveSubfolder("HifLift/{date}", ts)
        assertTrue(folder.startsWith("HifLift/2025-12-"))
    }

    @Test
    fun injectExifIntoJpegInsertsApp1AfterSoi() {
        val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02)
        val fakeTiff = byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0)
        val out = HifConverter.injectExifIntoJpeg(fakeJpeg, fakeTiff)
        assertEquals(0xFF.toByte(), out[0])
        assertEquals(0xD8.toByte(), out[1])
        assertEquals(0xFF.toByte(), out[2])
        assertEquals(0xE1.toByte(), out[3])
        assertEquals('E'.code.toByte(), out[6])
        assertEquals('x'.code.toByte(), out[7])
    }

    @Test
    fun ratingIsReadFromXmp() {
        fun r(s: String) = parseXmpRating(s.toByteArray())
        assertEquals(4, r("<rdf:Description>\n  <xmp:Rating>4</xmp:Rating>\n </rdf:Description>"))
        assertEquals(3, r("<rdf:Description xmp:Rating=\"3\"/>"))
        assertEquals(0, r("<xmp:Rating>0</xmp:Rating>"))
        assertEquals(null, r("<xmp:Rating>-1</xmp:Rating>"))
        assertEquals(null, r("<x:xmpmeta/>"))
    }
}

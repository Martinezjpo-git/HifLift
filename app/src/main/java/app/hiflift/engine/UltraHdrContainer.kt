package app.hiflift.engine

import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** How a stored gain value turns back into light: `hdr = (sdr + offset) * 2^(min + g * (max - min)) - offset`. */
internal class GainRange(val minLog2: Float, val maxLog2: Float, val offset: Float)

/** Tables and coded rows of one JPEG image, before headers are added. */
internal class CodedJpeg(
    val width: Int,
    val height: Int,
    /** 3 for colour (no subsampling), 1 for greyscale. */
    val components: Int,
    val quant: List<IntArray>,
    val dc: List<HuffmanTable>,
    val ac: List<HuffmanTable>,
    /** Entropy-coded data, one restart interval per row of blocks. */
    val rows: List<BitSink>,
)

/**
 * Writes Ultra HDR JPEGs: an ordinary Display-P3 JPEG followed by a gain map JPEG, tied together with
 * MPF, `hdrgm` XMP and ISO 21496-1 metadata as in Google's Ultra HDR Image Format 1.1.
 */
internal object UltraHdrContainer {
    private const val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000"
    private const val ISO_ID = "urn:iso:std:iso:ts:21496:-1\u0000"
    private const val MPF_PAYLOAD = 86

    fun write(
        base: CodedJpeg,
        gain: CodedJpeg?,
        range: GainRange?,
        /** log2 of the display headroom at which the gain map applies fully. */
        headroomLog2: Float,
        exifTiff: ByteArray?,
    ): ByteArray {
        val secondary = gain?.let { gainImage(it, range!!, headroomLog2) }
        val secondarySize = secondary?.let { it.size + scanSize(gain) } ?: 0

        val head = ByteArrayOutputStream(80_000)
        head.write(0xFF); head.write(0xD8)
        if (exifTiff != null) segment(head, 0xE1, "Exif\u0000\u0000".latin() + exifTiff)
        if (gain != null) segment(head, 0xE1, (XMP_ID + primaryXmp(secondarySize)).latin())
        segment(head, 0xE2, "ICC_PROFILE\u0000".latin() + byteArrayOf(1, 1) + DisplayP3Icc.bytes)
        if (gain != null) segment(head, 0xE2, ISO_ID.latin() + ByteArray(4))
        tables(head, base)
        if (gain != null) {
            // MPF offsets count from the byte after its own "MPF\0" signature.
            val mpfAt = head.size()
            val primarySize = mpfAt + 4 + MPF_PAYLOAD + scanHeader(base).size + scanSize(base)
            segment(head, 0xE2, mpf(primarySize, secondarySize, primarySize - (mpfAt + 8)))
        }
        head.write(scanHeader(base))

        val out = ByteArray(head.size() + scanSize(base) + secondarySize)
        var at = head.toByteArray().let { it.copyInto(out); it.size }
        at = scan(base, out, at)
        if (secondary != null) {
            secondary.copyInto(out, at)
            at = scan(gain, out, at + secondary.size)
        }
        check(at == out.size) { "JPEG layout mismatch" }
        return out
    }

    /** Everything of the gain map image up to its coded data. */
    private fun gainImage(g: CodedJpeg, r: GainRange, headroomLog2: Float): ByteArray {
        val o = ByteArrayOutputStream(4096)
        o.write(0xFF); o.write(0xD8)
        segment(o, 0xE1, (XMP_ID + gainXmp(r, headroomLog2)).latin())
        segment(o, 0xE2, ISO_ID.latin() + isoMetadata(r, headroomLog2))
        tables(o, g)
        o.write(scanHeader(g))
        return o.toByteArray()
    }

    private fun tables(o: ByteArrayOutputStream, j: CodedJpeg) {
        j.quant.forEachIndexed { i, q ->
            segment(o, 0xDB, byteArrayOf(i.toByte()) + ByteArray(64) { q[Jpeg.ZIGZAG[it]].toByte() })
        }
        val sof = ByteArrayOutputStream()
        sof.write(8); sof.u16(j.height); sof.u16(j.width); sof.write(j.components)
        for (c in 0 until j.components) {
            sof.write(c + 1); sof.write(0x11); sof.write(if (c == 0) 0 else 1)
        }
        segment(o, 0xC0, sof.toByteArray())
        for (i in j.dc.indices) {
            huffman(o, i, j.dc[i])
            huffman(o, 0x10 or i, j.ac[i])
        }
        segment(o, 0xDD, ByteArrayOutputStream().apply { u16((j.width + 7) / 8) }.toByteArray())
    }

    private fun huffman(o: ByteArrayOutputStream, id: Int, t: HuffmanTable) =
        segment(o, 0xC4, byteArrayOf(id.toByte()) + ByteArray(16) { t.lengths[it + 1].toByte() } + t.symbols)

    private fun scanHeader(j: CodedJpeg): ByteArray {
        val s = ByteArrayOutputStream()
        s.write(j.components)
        for (c in 0 until j.components) { s.write(c + 1); s.write(if (c == 0) 0 else 0x11) }
        s.write(0); s.write(63); s.write(0)
        return ByteArrayOutputStream().also { segment(it, 0xDA, s.toByteArray()) }.toByteArray()
    }

    /** Coded rows, the restart markers between them and the end marker. */
    private fun scanSize(j: CodedJpeg) = j.rows.sumOf { it.length } + (j.rows.size - 1) * 2 + 2

    private fun scan(j: CodedJpeg, out: ByteArray, from: Int): Int {
        var at = from
        j.rows.forEachIndexed { i, row ->
            row.data.copyInto(out, at, 0, row.length)
            at += row.length
            out[at++] = 0xFF.toByte()
            out[at++] = (if (i == j.rows.lastIndex) 0xD9 else 0xD0 + (i and 7)).toByte()
        }
        return at
    }

    private fun primaryXmp(gainSize: Int) = """
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.2"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:Container="http://ns.google.com/photos/1.0/container/" xmlns:Item="http://ns.google.com/photos/1.0/container/item/" xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/" hdrgm:Version="1.0"><Container:Directory><rdf:Seq><rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/></rdf:li><rdf:li rdf:parseType="Resource"><Container:Item Item:Semantic="GainMap" Item:Mime="image/jpeg" Item:Length="$gainSize"/></rdf:li></rdf:Seq></Container:Directory></rdf:Description></rdf:RDF></x:xmpmeta>""".trim()

    private fun gainXmp(r: GainRange, headroomLog2: Float): String {
        fun f(v: Float) = String.format(Locale.US, "%.6f", v)
        return """
<x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.2"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/" hdrgm:Version="1.0" hdrgm:GainMapMin="${f(r.minLog2)}" hdrgm:GainMapMax="${f(r.maxLog2)}" hdrgm:Gamma="1.000000" hdrgm:OffsetSDR="${f(r.offset)}" hdrgm:OffsetHDR="${f(r.offset)}" hdrgm:HDRCapacityMin="0.000000" hdrgm:HDRCapacityMax="${f(headroomLog2)}" hdrgm:BaseRenditionIsHDR="False"/></rdf:RDF></x:xmpmeta>""".trim()
    }

    private fun isoMetadata(r: GainRange, headroomLog2: Float): ByteArray {
        val o = ByteArrayOutputStream()
        fun frac(v: Float) { o.u32((v * 1_000_000.0).roundToLong()); o.u32(1_000_000) }
        o.u16(0); o.u16(0)
        o.write(0x40) // one set of values for all channels, in the base image's colour space
        frac(0f); frac(headroomLog2)
        frac(r.minLog2); frac(r.maxLog2); frac(1f); frac(r.offset); frac(r.offset)
        return o.toByteArray()
    }

    private fun mpf(primarySize: Int, secondarySize: Int, secondaryOffset: Int): ByteArray {
        val o = ByteArrayOutputStream()
        o.write("MPF\u0000".latin())
        o.write(byteArrayOf(0x4D, 0x4D, 0, 0x2A)); o.u32(8)
        o.u16(3)
        o.u16(0xB000); o.u16(7); o.u32(4); o.write("0100".latin())
        o.u16(0xB001); o.u16(4); o.u32(1); o.u32(2)
        o.u16(0xB002); o.u16(7); o.u32(32); o.u32(50)
        o.u32(0)
        o.u32(0x030000); o.u32(primarySize.toLong()); o.u32(0); o.u32(0)
        o.u32(0); o.u32(secondarySize.toLong()); o.u32(secondaryOffset.toLong()); o.u32(0)
        return o.toByteArray().also { check(it.size == MPF_PAYLOAD) }
    }

    private fun segment(o: ByteArrayOutputStream, marker: Int, payload: ByteArray) {
        require(payload.size <= 65533) { "JPEG segment too long" }
        o.write(0xFF); o.write(marker); o.u16(payload.size + 2); o.write(payload)
    }

    private fun String.latin() = toByteArray(Charsets.ISO_8859_1)
}

private fun ByteArrayOutputStream.u16(v: Int) { write(v ushr 8); write(v) }
private fun ByteArrayOutputStream.u32(v: Long) { u16((v ushr 16).toInt() and 0xFFFF); u16(v.toInt() and 0xFFFF) }

/** A small ICC v4 profile for Display P3. */
internal object DisplayP3Icc {
    val bytes: ByteArray by lazy {
        fun tag(sig: String, fill: ByteArrayOutputStream.() -> Unit) = ByteArrayOutputStream().apply {
            write(sig.toByteArray()); u32(0); fill()
            while (size() % 4 != 0) write(0)
        }.toByteArray()
        fun ByteArrayOutputStream.s15(v: Double) = u32((v * 65536).roundToInt().toLong())
        fun xyz(x: Double, y: Double, z: Double) = tag("XYZ ") { s15(x); s15(y); s15(z) }
        fun text(s: String) = tag("mluc") {
            u32(1); u32(12); write("enUS".toByteArray()); u32(s.length * 2L); u32(28); write(s.toByteArray(Charsets.UTF_16BE))
        }
        val curve = tag("para") { u16(3); u16(0); s15(2.4); s15(1 / 1.055); s15(0.055 / 1.055); s15(1 / 12.92); s15(0.04045) }
        val tags = listOf(
            "desc" to text("Display P3"),
            "cprt" to text("Public domain"),
            "wtpt" to xyz(0.96420, 1.0, 0.82491),
            // Display P3 primaries adapted to D50.
            "rXYZ" to xyz(0.51512, 0.24120, -0.00105),
            "gXYZ" to xyz(0.29198, 0.69225, 0.04189),
            "bXYZ" to xyz(0.15710, 0.06657, 0.78407),
            "rTRC" to curve, "gTRC" to curve, "bTRC" to curve,
            "chad" to tag("sf32") {
                for (v in doubleArrayOf(1.04788, 0.02292, -0.05022, 0.02959, 0.99048, -0.01707, -0.00925, 0.01508, 0.75168)) s15(v)
            },
        )
        val index = ByteArrayOutputStream()
        val body = ByteArrayOutputStream()
        val start = 128 + 4 + tags.size * 12
        val placed = HashMap<ByteArray, Int>()
        index.u32(tags.size.toLong())
        for ((name, data) in tags) {
            val at = placed.getOrPut(data) { (start + body.size()).also { body.write(data) } }
            index.write(name.toByteArray()); index.u32(at.toLong()); index.u32(data.size.toLong())
        }
        ByteArrayOutputStream().apply {
            u32((start + body.size()).toLong())
            u32(0); u32(0x04300000); write("mntrRGB XYZ ".toByteArray())
            u16(2026); u16(1); u16(1); u16(0); u16(0); u16(0)
            write("acsp".toByteArray())
            repeat(7) { u32(0) } // platform, flags, device, model, attributes, intent
            s15(0.96420); s15(1.0); s15(0.82491)
            while (size() < 128) write(0)
            write(index.toByteArray()); write(body.toByteArray())
        }.toByteArray()
    }
}

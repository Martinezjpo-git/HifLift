package app.hiflift.engine

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** Random-access byte source (a SAF file descriptor channel or an in-memory array). */
interface ByteSource : Closeable {
    val size: Long
    fun read(pos: Long, len: Int): ByteArray
    override fun close() {}
}

class ArraySource(private val data: ByteArray) : ByteSource {
    override val size: Long get() = data.size.toLong()
    override fun read(pos: Long, len: Int): ByteArray {
        require(pos >= 0 && pos + len <= data.size) { "Read beyond end of file" }
        return data.copyOfRange(pos.toInt(), pos.toInt() + len)
    }
}

class ChannelSource(private val channel: FileChannel, private val onClose: () -> Unit = {}) : ByteSource {
    override val size: Long = channel.size()
    override fun read(pos: Long, len: Int): ByteArray {
        require(pos >= 0 && pos + len <= size) { "Read beyond end of file" }
        val buf = ByteBuffer.allocate(len)
        var p = pos
        while (buf.hasRemaining()) {
            val n = channel.read(buf, p)
            if (n < 0) throw IllegalStateException("Unexpected EOF")
            p += n
        }
        return buf.array()
    }

    override fun close() {
        channel.close(); onClose()
    }
}

/** Big-endian cursor over a byte array. */
class BoxReader(val buf: ByteArray, var pos: Int = 0, val end: Int = buf.size) {
    fun remaining() = end - pos
    fun u8(): Int = buf[pos++].toInt() and 0xFF
    fun u16(): Int = (u8() shl 8) or u8()
    fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()
    fun u64(): Long = (u32() shl 32) or u32()
    fun uN(bytes: Int): Long = when (bytes) {
        0 -> 0L; 1 -> u8().toLong(); 2 -> u16().toLong(); 4 -> u32(); 8 -> u64()
        else -> throw IllegalArgumentException("Bad field size $bytes")
    }
    fun fourcc(): String = String(buf, pos, 4, Charsets.ISO_8859_1).also { pos += 4 }
    fun cstring(): String {
        val start = pos
        while (pos < end && buf[pos] != 0.toByte()) pos++
        val s = String(buf, start, pos - start, Charsets.UTF_8)
        if (pos < end) pos++
        return s
    }
    fun skip(n: Int) { pos += n }
}

data class Box(val type: String, val start: Int, val headerSize: Int, val size: Int) {
    val payloadStart get() = start + headerSize
    val end get() = start + size
}

fun childBoxes(buf: ByteArray, from: Int, to: Int): List<Box> {
    val out = ArrayList<Box>()
    var p = from
    while (p + 8 <= to) {
        val r = BoxReader(buf, p, to)
        var size = r.u32()
        val type = r.fourcc()
        var header = 8
        if (size == 1L) { size = r.u64(); header = 16 } else if (size == 0L) size = (to - p).toLong()
        if (size < header || p + size > to) break
        out += Box(type, p, header, size.toInt())
        p += size.toInt()
    }
    return out
}

data class Nclx(val primaries: Int, val transfer: Int, val matrix: Int, val fullRange: Boolean) {
    val isHlg get() = transfer == 18
    val isPq get() = transfer == 16
}

class HeifItem(val id: Int, val type: String, val name: String, val contentType: String?)
class ItemLocation(val constructionMethod: Int, val baseOffset: Long, val extents: List<Pair<Long, Long>>)
class ItemProperty(val type: String, val raw: ByteArray) {
    /** Payload after the 8-byte box header. */
    val payload: ByteArray get() = raw.copyOfRange(8, raw.size)
}

/**
 * Minimal HEIF/ISOBMFF reader. Only the 'meta' box is parsed; item payloads are read lazily, so
 * metadata/thumbnail extraction on a 10 MB HIF only touches a few hundred KB of the card.
 */
class HeifFile private constructor(private val src: ByteSource, private val meta: ByteArray, private val metaFileOffset: Long) {
    val items = LinkedHashMap<Int, HeifItem>()
    val locations = HashMap<Int, ItemLocation>()
    val refs = ArrayList<Triple<String, Int, List<Int>>>()
    val properties = ArrayList<ItemProperty>()
    val associations = HashMap<Int, List<Pair<Int, Boolean>>>() // itemId -> (1-based prop idx, essential)
    var primaryId = -1; private set
    private var idatRange: IntRange? = null

    companion object {
        fun open(src: ByteSource): HeifFile {
            // Walk top-level boxes reading only their headers.
            var pos = 0L
            while (pos + 8 <= src.size) {
                val hdr = src.read(pos, minOf(16L, src.size - pos).toInt())
                val r = BoxReader(hdr)
                var size = r.u32()
                val type = r.fourcc()
                var header = 8
                if (size == 1L) { size = r.u64(); header = 16 } else if (size == 0L) size = src.size - pos
                if (type == "meta") {
                    require(size < 64L * 1024 * 1024) { "meta box too large" }
                    val meta = src.read(pos, size.toInt())
                    return HeifFile(src, meta, pos).also { it.parse() }
                }
                if (size < header) break
                pos += size
            }
            throw IllegalArgumentException("Not a HEIF file (no meta box)")
        }

        fun isHeif(head: ByteArray): Boolean {
            if (head.size < 12) return false
            val type = String(head, 4, 4, Charsets.ISO_8859_1)
            return type == "ftyp"
        }
    }

    private fun parse() {
        val top = Box("meta", 0, 8, meta.size)
        // meta is a FullBox: 4 bytes version/flags precede children.
        for (b in childBoxes(meta, top.payloadStart + 4, top.end)) {
            when (b.type) {
                "pitm" -> {
                    val r = BoxReader(meta, b.payloadStart, b.end); val v = r.u8(); r.skip(3)
                    primaryId = if (v == 0) r.u16() else r.u32().toInt()
                }
                "iinf" -> parseIinf(b)
                "iloc" -> parseIloc(b)
                "iref" -> parseIref(b)
                "iprp" -> parseIprp(b)
                "idat" -> idatRange = b.payloadStart until b.end
            }
        }
    }

    private fun parseIinf(b: Box) {
        val r = BoxReader(meta, b.payloadStart, b.end)
        val v = r.u8(); r.skip(3)
        if (v == 0) r.u16() else r.u32()
        for (e in childBoxes(meta, r.pos, b.end)) {
            if (e.type != "infe") continue
            val er = BoxReader(meta, e.payloadStart, e.end)
            val ev = er.u8(); er.skip(3)
            if (ev < 2) continue
            val id = if (ev == 2) er.u16() else er.u32().toInt()
            er.u16() // protection index
            val type = er.fourcc()
            val name = er.cstring()
            val ct = if (type == "mime" && er.remaining() > 0) er.cstring() else null
            items[id] = HeifItem(id, type, name, ct)
        }
    }

    private fun parseIloc(b: Box) {
        val r = BoxReader(meta, b.payloadStart, b.end)
        val v = r.u8(); r.skip(3)
        val a = r.u8(); val c = r.u8()
        val offsetSize = a shr 4; val lengthSize = a and 15
        val baseOffsetSize = c shr 4; val indexSize = if (v == 1 || v == 2) c and 15 else 0
        val count = if (v < 2) r.u16() else r.u32().toInt()
        repeat(count) {
            val id = if (v < 2) r.u16() else r.u32().toInt()
            val method = if (v == 1 || v == 2) r.u16() and 15 else 0
            r.u16() // data reference index
            val base = r.uN(baseOffsetSize)
            val n = r.u16()
            val ext = ArrayList<Pair<Long, Long>>(n)
            repeat(n) {
                if (indexSize > 0) r.uN(indexSize)
                ext += r.uN(offsetSize) to r.uN(lengthSize)
            }
            locations[id] = ItemLocation(method, base, ext)
        }
    }

    private fun parseIref(b: Box) {
        val r0 = BoxReader(meta, b.payloadStart, b.end)
        val v = r0.u8(); r0.skip(3)
        for (rb in childBoxes(meta, r0.pos, b.end)) {
            val r = BoxReader(meta, rb.payloadStart, rb.end)
            val from = if (v == 0) r.u16() else r.u32().toInt()
            val n = r.u16()
            val to = List(n) { if (v == 0) r.u16() else r.u32().toInt() }
            refs += Triple(rb.type, from, to)
        }
    }

    private fun parseIprp(b: Box) {
        for (c in childBoxes(meta, b.payloadStart, b.end)) {
            if (c.type == "ipco") {
                for (p in childBoxes(meta, c.payloadStart, c.end)) {
                    properties += ItemProperty(p.type, meta.copyOfRange(p.start, p.end))
                }
            } else if (c.type == "ipma") {
                val r = BoxReader(meta, c.payloadStart, c.end)
                val v = r.u8(); val flags = (r.u8() shl 16) or r.u16()
                val n = r.u32().toInt()
                repeat(n) {
                    val id = if (v < 1) r.u16() else r.u32().toInt()
                    val cnt = r.u8()
                    val list = List(cnt) {
                        if (flags and 1 != 0) { val x = r.u16(); (x and 0x7FFF) to (x and 0x8000 != 0) }
                        else { val x = r.u8(); (x and 0x7F) to (x and 0x80 != 0) }
                    }
                    associations[id] = (associations[id] ?: emptyList()) + list
                }
            }
        }
    }

    fun propertiesOf(id: Int): List<ItemProperty> =
        associations[id].orEmpty().mapNotNull { (idx, _) -> properties.getOrNull(idx - 1) }

    fun associationsOf(id: Int): List<Pair<ItemProperty, Boolean>> =
        associations[id].orEmpty().mapNotNull { (idx, ess) -> properties.getOrNull(idx - 1)?.let { it to ess } }

    fun itemData(id: Int): ByteArray {
        val loc = locations[id] ?: throw IllegalArgumentException("No location for item $id")
        val out = ByteArrayOutputStream()
        for ((off, len) in loc.extents) {
            val start = loc.baseOffset + off
            when (loc.constructionMethod) {
                0 -> {
                    val l = if (len == 0L) src.size - start else len
                    out.write(src.read(start, l.toInt()))
                }
                1 -> {
                    val idat = idatRange ?: throw IllegalStateException("idat missing")
                    val s = idat.first + start.toInt()
                    out.write(meta, s, len.toInt())
                }
                else -> throw UnsupportedOperationException("iloc construction method ${loc.constructionMethod}")
            }
        }
        return out.toByteArray()
    }

    fun nclx(id: Int = primaryId): Nclx? {
        val p = propertiesOf(id).firstOrNull { it.type == "colr" && String(it.raw, 8, 4, Charsets.ISO_8859_1) == "nclx" }
            ?: firstTileOf(id)?.let { tile -> propertiesOf(tile).firstOrNull { it.type == "colr" && String(it.raw, 8, 4, Charsets.ISO_8859_1) == "nclx" } }
            ?: return null
        val r = BoxReader(p.raw, 12)
        return Nclx(r.u16(), r.u16(), r.u16(), (r.u8() and 0x80) != 0)
    }

    fun iccProfile(id: Int = primaryId): ByteArray? {
        val p = propertiesOf(id).firstOrNull { it.type == "colr" && String(it.raw, 8, 4, Charsets.ISO_8859_1).let { t -> t == "prof" || t == "rICC" } }
            ?: return null
        return p.raw.copyOfRange(12, p.raw.size)
    }

    fun dimensions(id: Int = primaryId): Pair<Int, Int>? {
        val p = propertiesOf(id).firstOrNull { it.type == "ispe" } ?: return null
        val r = BoxReader(p.raw, 12)
        return r.u32().toInt() to r.u32().toInt()
    }

    /** Rotation in degrees counter-clockwise from 'irot', or null when absent. */
    fun irot(id: Int = primaryId): Int? =
        propertiesOf(id).firstOrNull { it.type == "irot" }?.let { (it.raw[8].toInt() and 3) * 90 }

    fun hasImir(id: Int = primaryId): Boolean = propertiesOf(id).any { it.type == "imir" }

    private fun firstTileOf(id: Int): Int? =
        if (items[id]?.type == "grid") refs.firstOrNull { it.first == "dimg" && it.second == id }?.third?.firstOrNull() else null

    /** Item ids referencing [to] with reference type [type] (e.g. thumbnails: 'thmb', metadata: 'cdsc'). */
    fun referencing(type: String, to: Int = primaryId): List<Int> =
        refs.filter { it.first == type && to in it.third }.map { it.second }

    /** EXIF as a TIFF stream (starts with "II*\0" or "MM\0*"). */
    fun exifTiff(): ByteArray? {
        val id = referencing("cdsc").firstOrNull { items[it]?.type == "Exif" }
            ?: items.values.firstOrNull { it.type == "Exif" }?.id ?: return null
        val data = itemData(id)
        if (data.size < 8) return null
        val off = BoxReader(data).u32().toInt()
        var start = 4 + off
        // Be lenient: locate the TIFF header if the offset is wrong.
        if (!isTiffHeader(data, start)) {
            start = (4 until data.size - 4).firstOrNull { isTiffHeader(data, it) } ?: return null
        }
        return data.copyOfRange(start, data.size)
    }

    fun xmp(): ByteArray? {
        val id = items.values.firstOrNull { it.type == "mime" && it.contentType?.contains("rdf+xml") == true }?.id ?: return null
        return itemData(id)
    }

    private fun isTiffHeader(d: ByteArray, i: Int): Boolean = i + 4 <= d.size &&
        ((d[i] == 'I'.code.toByte() && d[i + 1] == 'I'.code.toByte() && d[i + 2] == 42.toByte() && d[i + 3] == 0.toByte()) ||
            (d[i] == 'M'.code.toByte() && d[i + 1] == 'M'.code.toByte() && d[i + 2] == 0.toByte() && d[i + 3] == 42.toByte()))

    /** Largest thumbnail item ('thmb' reference) id, if any. */
    fun bestThumbnailId(): Int? = referencing("thmb").maxByOrNull { id -> dimensions(id)?.let { it.first * it.second } ?: 0 }

    /**
     * Re-wraps a single coded item (e.g. the HEVC thumbnail) into a minimal standalone HEIF so any
     * HEIF decoder can decode it on its own.
     */
    fun extractItemAsHeif(id: Int): ByteArray {
        val item = items[id] ?: throw IllegalArgumentException("No item $id")
        val data = itemData(id)
        val props = associationsOf(id).filter { (p, _) -> p.type != "irot" && p.type != "imir" }
        return MiniHeifWriter.write(item.type, props.map { it.first.raw }, props.map { it.second }, data)
    }
}

/** Writes a one-item HEIF (ftyp + meta + mdat). */
object MiniHeifWriter {
    fun write(itemType: String, propsRaw: List<ByteArray>, essential: List<Boolean>, data: ByteArray): ByteArray {
        val ftyp = box("ftyp", bytesOf("heic") + u32(0) + bytesOf("mif1") + bytesOf("heic") + bytesOf("miaf"))
        fun metaWith(mdatPayloadOffset: Long): ByteArray {
            val hdlr = fullBox("hdlr", 0, 0, u32(0) + bytesOf("pict") + ByteArray(12) + byteArrayOf(0))
            val pitm = fullBox("pitm", 0, 0, u16(1))
            val infe = fullBox("infe", 2, 0, u16(1) + u16(0) + bytesOf(itemType) + byteArrayOf(0))
            val iinf = fullBox("iinf", 0, 0, u16(1) + infe)
            val ipco = box("ipco", propsRaw.fold(ByteArray(0)) { a, b -> a + b })
            var assoc = u32(1) + u16(1) + byteArrayOf(propsRaw.size.toByte())
            propsRaw.indices.forEach { i -> assoc += byteArrayOf((((if (essential[i]) 0x80 else 0)) or (i + 1)).toByte()) }
            val ipma = fullBox("ipma", 0, 0, assoc)
            val iprp = box("iprp", ipco + ipma)
            val iloc = fullBox(
                "iloc", 0, 0,
                byteArrayOf(0x44, 0x00) + u16(1) + u16(1) + u16(0) + u16(1) + u32(mdatPayloadOffset) + u32(data.size.toLong())
            )
            return fullBox("meta", 0, 0, hdlr + pitm + iloc + iinf + iprp)
        }
        val metaLen = metaWith(0).size
        val mdatOffset = (ftyp.size + metaLen + 8).toLong()
        val meta = metaWith(mdatOffset)
        return ftyp + meta + box("mdat", data)
    }

    private fun bytesOf(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    private fun box(type: String, payload: ByteArray) = u32((payload.size + 8).toLong()) + bytesOf(type) + payload
    private fun fullBox(type: String, v: Int, flags: Int, payload: ByteArray) =
        box(type, byteArrayOf(v.toByte(), (flags shr 16).toByte(), (flags shr 8).toByte(), flags.toByte()) + payload)
}

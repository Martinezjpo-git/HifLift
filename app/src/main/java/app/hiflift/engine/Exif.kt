package app.hiflift.engine

import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Tiny EXIF (TIFF) reader/patcher. We keep the camera's EXIF byte-for-byte and only patch
 * Orientation / pixel dimensions in place, so nothing (GPS, lens, maker notes) is lost.
 */
class Exif(val tiff: ByteArray) {
    private val le = tiff.size >= 2 && tiff[0] == 'I'.code.toByte()

    class Entry(val tag: Int, val type: Int, val count: Long, val valueOffset: Int /* absolute pos of value or of 4-byte field */)

    private fun u16(p: Int): Int = if (le) (tiff[p].toInt() and 0xFF) or ((tiff[p + 1].toInt() and 0xFF) shl 8)
    else ((tiff[p].toInt() and 0xFF) shl 8) or (tiff[p + 1].toInt() and 0xFF)

    private fun u32(p: Int): Long = if (le) (u16(p).toLong() or (u16(p + 2).toLong() shl 16))
    else ((u16(p).toLong() shl 16) or u16(p + 2).toLong())

    private fun put16(p: Int, v: Int) {
        if (le) { tiff[p] = v.toByte(); tiff[p + 1] = (v shr 8).toByte() } else { tiff[p] = (v shr 8).toByte(); tiff[p + 1] = v.toByte() }
    }

    private fun put32(p: Int, v: Long) {
        if (le) { put16(p, (v and 0xFFFF).toInt()); put16(p + 2, (v shr 16).toInt()) } else { put16(p, (v shr 16).toInt()); put16(p + 2, (v and 0xFFFF).toInt()) }
    }

    private val typeSize = intArrayOf(0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8)

    private fun readIfd(off: Int): List<Entry> {
        if (off <= 0 || off + 2 > tiff.size) return emptyList()
        val n = u16(off)
        val out = ArrayList<Entry>(n)
        for (i in 0 until n) {
            val e = off + 2 + i * 12
            if (e + 12 > tiff.size) break
            val tag = u16(e); val type = u16(e + 2); val count = u32(e + 4)
            val size = (typeSize.getOrElse(type) { 1 }) * count
            val vo = if (size <= 4) e + 8 else u32(e + 8).toInt()
            out += Entry(tag, type, count, vo)
        }
        return out
    }

    private val ifd0: List<Entry> by lazy { if (tiff.size < 8) emptyList() else readIfd(u32(4).toInt()) }
    private val exifIfd: List<Entry> by lazy { ifd0.firstOrNull { it.tag == 0x8769 }?.let { readIfd(u32(it.valueOffset).toInt()) } ?: emptyList() }

    private fun find(tag: Int) = ifd0.firstOrNull { it.tag == tag } ?: exifIfd.firstOrNull { it.tag == tag }

    private fun ascii(tag: Int): String? = find(tag)?.let { e ->
        if (e.valueOffset < 0 || e.valueOffset + e.count > tiff.size) return null
        String(tiff, e.valueOffset, e.count.toInt(), Charsets.ISO_8859_1).trimEnd('\u0000', ' ').ifBlank { null }
    }

    private fun intVal(tag: Int): Long? = find(tag)?.let { e ->
        when (e.type) { 3 -> u16(e.valueOffset).toLong(); 4 -> u32(e.valueOffset); 1 -> (tiff[e.valueOffset].toLong() and 0xFF); else -> null }
    }

    private fun rational(tag: Int): Double? = find(tag)?.let { e ->
        if (e.type != 5 && e.type != 10) return null
        val n = u32(e.valueOffset).toDouble(); val d = u32(e.valueOffset + 4).toDouble()
        if (d == 0.0) null else n / d
    }

    val orientation: Int get() = intVal(0x0112)?.toInt()?.takeIf { it in 1..8 } ?: 1
    val make get() = ascii(0x010F)
    val model get() = ascii(0x0110)
    val lens get() = ascii(0xA434)
    val fNumber get() = rational(0x829D)
    val exposureTime get() = rational(0x829A)
    val iso get() = intVal(0x8827)
    val focalLength get() = rational(0x920A)
    val rating: Int? get() = intVal(0x4746)?.toInt()
    val dateTimeOriginal: String? get() = ascii(0x9003) ?: ascii(0x0132)
    private val offsetTime: String? get() = ascii(0x9011)

    /** Capture time in epoch millis (camera local time, offset applied when present). */
    val captureTimeMillis: Long?
        get() {
            val s = dateTimeOriginal ?: return null
            return try {
                val f = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
                val off = offsetTime
                f.timeZone = if (off != null && off.matches(Regex("[+-]\\d{2}:\\d{2}"))) TimeZone.getTimeZone("GMT$off") else TimeZone.getDefault()
                f.parse(s)?.time
            } catch (_: Exception) { null }
        }

    fun summary(): String = buildList {
        listOfNotNull(make, model).joinToString(" ").ifBlank { null }?.let(::add)
        lens?.let(::add)
        val parts = buildList {
            focalLength?.let { add("${it.toInt()} mm") }
            fNumber?.let { add("f/" + String.format(Locale.US, "%.1f", it)) }
            exposureTime?.let { add(if (it >= 1) String.format(Locale.US, "%.1f s", it) else "1/${(1 / it).toInt()} s") }
            iso?.let { add("ISO $it") }
        }
        if (parts.isNotEmpty()) add(parts.joinToString("  ·  "))
    }.joinToString("\n")

    /** Returns a patched copy: orientation reset (pixels already rotated) and new dimensions. */
    fun patched(newOrientation: Int?, width: Int?, height: Int?): ByteArray {
        val copy = Exif(tiff.copyOf())
        copy.apply {
            if (newOrientation != null) find(0x0112)?.let { if (it.type == 3) put16(it.valueOffset, newOrientation) }
            fun setDim(tag: Int, v: Int?) {
                if (v == null) return
                find(tag)?.let { e -> if (e.type == 3) put16(e.valueOffset, v) else if (e.type == 4) put32(e.valueOffset, v.toLong()) }
            }
            setDim(0xA002, width); setDim(0xA003, height)
        }
        return copy.tiff
    }
}

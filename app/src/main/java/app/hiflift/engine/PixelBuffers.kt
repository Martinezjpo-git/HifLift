package app.hiflift.engine

import android.graphics.Bitmap
import android.os.SharedMemory
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** How packed pixels are laid out in a [PixelBuffer]. */
enum class PixelLayout(val bytesPerPixel: Int) {
    /** 10 bits per channel, R in the low bits (Bitmap.Config.RGBA_1010102). */
    RGBA_1010102(4),

    /** Four IEEE half floats per pixel (Bitmap.Config.RGBA_F16). */
    RGBA_F16(8),

    /** 8 bits per channel, R first in memory (Bitmap.Config.ARGB_8888). */
    RGBA_8888(4);

    companion object {
        fun of(config: Bitmap.Config?): PixelLayout? = when (config) {
            Bitmap.Config.RGBA_1010102 -> RGBA_1010102
            Bitmap.Config.RGBA_F16 -> RGBA_F16
            Bitmap.Config.ARGB_8888 -> RGBA_8888
            else -> null
        }
    }
}

/**
 * A block of pixel memory that lives outside the Java heap.
 *
 * On Android `ByteBuffer.allocateDirect` is backed by a (non-movable) array on the managed heap, so a
 * single 33 MP half-float frame uses about half of a 512 MB large heap. SharedMemory maps anonymous
 * pages instead, and [PixelPool] can reuse and free them at a known time.
 */
class PixelBuffer internal constructor(
    val capacity: Int,
    private val memory: SharedMemory?,
    private val mapping: ByteBuffer,
) {
    /** Independent little-endian cursor over the first [bytes] bytes. Safe to use from several threads. */
    fun view(bytes: Int = capacity): ByteBuffer {
        val v = mapping.duplicate()
        v.clear()
        v.limit(bytes)
        return v.order(ByteOrder.LITTLE_ENDIAN)
    }

    internal fun free() {
        if (memory != null) {
            SharedMemory.unmap(mapping)
            memory.close()
        }
    }
}

/**
 * Keeps a few large buffers alive between photos, so a batch does not map, zero and fault in hundreds
 * of megabytes for every file.
 */
object PixelPool {
    private const val MAX_IDLE_BYTES = 640L * 1024 * 1024
    private val idle = ArrayList<PixelBuffer>()

    fun acquire(bytes: Int): PixelBuffer {
        require(bytes > 0) { "Empty pixel buffer" }
        synchronized(idle) {
            // Smallest idle buffer that fits, unless it would waste more than half of itself.
            val best = idle.filter { it.capacity >= bytes && it.capacity / 2 <= bytes }.minByOrNull { it.capacity }
            if (best != null) {
                idle.remove(best)
                return best
            }
        }
        return allocate(bytes)
    }

    private fun allocate(bytes: Int): PixelBuffer {
        repeat(2) { attempt ->
            try {
                val mem = SharedMemory.create("hiflift-pixels", bytes)
                try {
                    return PixelBuffer(bytes, mem, mem.mapReadWrite())
                } catch (e: Exception) {
                    mem.close()
                    throw e
                }
            } catch (_: Exception) {
                if (attempt == 0) trim()
            }
        }
        return PixelBuffer(bytes, null, ByteBuffer.allocateDirect(bytes))
    }

    fun release(buffer: PixelBuffer) {
        val evicted = ArrayList<PixelBuffer>()
        synchronized(idle) {
            idle.add(buffer)
            while (idle.size > 1 && idle.sumOf { it.capacity.toLong() } > MAX_IDLE_BYTES) {
                evicted += idle.removeAt(0)
            }
        }
        evicted.forEach { it.free() }
    }

    /** Frees every idle buffer. Buffers that are in use are not affected. */
    fun trim() {
        val all = synchronized(idle) { ArrayList(idle).also { idle.clear() } }
        all.forEach { it.free() }
    }
}

/** Pixels plus the geometry needed to read them. */
class PixelImage(
    val buffer: PixelBuffer,
    val width: Int,
    val height: Int,
    /** Distance between rows, in bytes. */
    val stride: Int,
    val layout: PixelLayout,
) {
    fun release() = PixelPool.release(buffer)

    /** Copies into a new software Bitmap. Only valid for [PixelLayout.RGBA_8888] images with tight rows. */
    fun toBitmap(colorSpace: android.graphics.ColorSpace): Bitmap {
        check(layout == PixelLayout.RGBA_8888)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, false, colorSpace)
        if (bmp.rowBytes == stride) {
            bmp.copyPixelsFromBuffer(buffer.view(stride * height))
        } else {
            val padded = PixelPool.acquire(bmp.rowBytes * height)
            try {
                val row = ByteArray(width * 4)
                val src = buffer.view(stride * height)
                val dst = padded.view(bmp.rowBytes * height)
                for (y in 0 until height) {
                    src.position(y * stride); src.get(row)
                    dst.position(y * bmp.rowBytes); dst.put(row)
                }
                dst.rewind()
                bmp.copyPixelsFromBuffer(dst)
            } finally {
                PixelPool.release(padded)
            }
        }
        return bmp
    }

    companion object {
        /** Copies [src] off-heap. The caller can recycle [src] as soon as this returns. */
        fun copyOf(src: Bitmap): PixelImage {
            val layout = PixelLayout.of(src.config)
                ?: throw IllegalArgumentException("Unsupported decoded bitmap config ${src.config}")
            val bytes = src.rowBytes * src.height
            val buf = PixelPool.acquire(bytes)
            try {
                src.copyPixelsToBuffer(buf.view(bytes))
            } catch (t: Throwable) {
                PixelPool.release(buf)
                throw t
            }
            return PixelImage(buf, src.width, src.height, src.rowBytes, layout)
        }
    }
}

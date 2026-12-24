package app.hiflift.ui

import android.content.Context
import app.hiflift.data.PhotoItem
import app.hiflift.data.SourceScanner
import app.hiflift.engine.PixelPool
import app.hiflift.engine.PreviewSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the photo on screen and the one after it decoded, so swiping forward does not wait.
 * Call from the main thread only.
 */
class PreviewLoader(private val context: Context, private val scope: CoroutineScope) {
    private class Slot(val session: Deferred<PreviewSession>)

    private val slots = HashMap<String, Slot>()
    @Volatile private var wanted: Set<String> = emptySet()

    // One decode at a time: each one already uses every core.
    private val decoding = Mutex()

    fun open(item: PhotoItem): Deferred<PreviewSession> {
        val key = item.stableKey
        wanted = wanted + key
        return slots.getOrPut(key) {
            Slot(scope.async(Dispatchers.IO) {
                decoding.withLock {
                    // Skip photos that were swiped past while this one waited its turn.
                    if (key !in wanted) throw CancellationException("No longer on screen")
                    PreviewSession.open(SourceScanner.readAllBytes(context, item.uri))
                }
            })
        }.session
    }

    /** Declares which photos matter now and releases the rest. */
    fun keepOnly(items: List<PhotoItem>) {
        wanted = items.mapTo(HashSet()) { it.stableKey }
        for (key in slots.keys - wanted) {
            val slot = slots.remove(key) ?: continue
            // Not cancelled: a decode that is under way has to finish before its memory can be freed.
            scope.launch {
                runCatching { slot.session.await().close() }
                if (wanted.isEmpty()) PixelPool.trim()
            }
        }
    }

    /** Leaving the preview: also hands the pixel memory back to the system. */
    fun closeAll() = keepOnly(emptyList())
}

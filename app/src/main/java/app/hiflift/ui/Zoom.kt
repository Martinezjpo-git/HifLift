package app.hiflift.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import kotlin.math.max
import kotlin.math.min

/** Geometry of a pinch-zoomed image. Offsets are pixels from the centred position. */
object ZoomMath {
    const val MAX = 10f

    /** Size of [image] when fitted inside [box]. */
    fun fitted(box: Size, image: Size): Size {
        if (image.width <= 0f || image.height <= 0f) return box
        val k = min(box.width / image.width, box.height / image.height)
        return Size(image.width * k, image.height * k)
    }

    /** Keeps the image covering the screen, or centred along an axis where it is smaller. */
    fun clamp(offset: Offset, scale: Float, box: Size, image: Size): Offset {
        val f = fitted(box, image)
        val x = max(0f, (f.width * scale - box.width) / 2)
        val y = max(0f, (f.height * scale - box.height) / 2)
        return Offset(offset.x.coerceIn(-x, x), offset.y.coerceIn(-y, y))
    }

    /** Offset that keeps the point under [focus] (measured from the centre) still while the scale changes. */
    fun zoomAround(offset: Offset, focus: Offset, from: Float, to: Float): Offset = focus - (focus - offset) * (to / from)
}

@Stable
class ZoomState {
    var scale by mutableFloatStateOf(1f)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    var box: Size = Size.Zero
    var image: Size = Size.Zero

    val zoomed: Boolean get() = scale > 1.01f

    /** Returns false when nothing moved, so a swipe at the edge of the photo can turn the page. */
    fun transform(focus: Offset, pan: Offset, zoom: Float): Boolean {
        val next = (scale * zoom).coerceIn(1f, ZoomMath.MAX)
        val moved = ZoomMath.zoomAround(offset, focus, scale, next) + pan
        val clamped = ZoomMath.clamp(moved, next, box, image)
        val changed = next != scale || clamped.x != offset.x || (clamped.y != offset.y && kotlin.math.abs(pan.y) > kotlin.math.abs(pan.x))
        scale = next
        offset = clamped
        return changed
    }

    /** 1x, 3x, 6x and back, keeping the tapped point in place. */
    suspend fun doubleTap(focus: Offset) {
        val from = scale
        val start = offset
        val to = if (from < 2.2f) 3f else if (from < 5f) 6f else 1f
        val end = if (to == 1f) Offset.Zero else ZoomMath.clamp(ZoomMath.zoomAround(start, focus, from, to), to, box, image)
        Animatable(0f).animateTo(1f, spring(stiffness = 500f)) {
            val t = value.coerceIn(0f, 1f)
            scale = from + (to - from) * t
            offset = start + (end - start) * t
        }
    }

    fun reset() {
        scale = 1f
        offset = Offset.Zero
    }
}

/** Pinch and drag. One finger moves the photo only while it is zoomed in; otherwise the pager gets it. */
fun Modifier.zoomGestures(state: ZoomState): Modifier = pointerInput(state) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        do {
            val event = awaitPointerEvent()
            val fingers = event.changes.count { it.pressed }
            if (fingers >= 2 || (fingers == 1 && state.zoomed)) {
                val centre = Offset(size.width / 2f, size.height / 2f)
                val moved = state.transform(
                    focus = event.calculateCentroid(useCurrent = false).let { if (it == Offset.Unspecified) Offset.Zero else it - centre },
                    pan = event.calculatePan(),
                    zoom = event.calculateZoom(),
                )
                if (moved || fingers >= 2) event.changes.forEach { if (it.positionChanged()) it.consume() }
            }
        } while (event.changes.any { it.pressed })
    }
}

fun Modifier.zoomLayer(state: ZoomState): Modifier = graphicsLayer {
    scaleX = state.scale
    scaleY = state.scale
    translationX = state.offset.x
    translationY = state.offset.y
}

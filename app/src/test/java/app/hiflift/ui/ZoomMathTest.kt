package app.hiflift.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomMathTest {
    private val box = Size(1000f, 2000f)
    private val photo = Size(3000f, 2000f)

    @Test
    fun photoCannotBeDraggedOffScreen() {
        // Fitted to 1000 x 667. At 3x that is 3000 x 2000: 1000 px of travel sideways, none vertically.
        val at = ZoomMath.clamp(Offset(9999f, 500f), 3f, box, photo)
        assertEquals(1000f, at.x, 1f)
        assertEquals(0f, at.y, 1f)
        assertEquals(Offset.Zero, ZoomMath.clamp(Offset(50f, 50f), 1f, box, photo))
    }

    @Test
    fun thePointUnderTheFingersStaysPut() {
        val focus = Offset(200f, -100f)
        val before = Offset(30f, 10f)
        val after = ZoomMath.zoomAround(before, focus, from = 2f, to = 5f)
        // Photo coordinate under the focus, before and after.
        val a = (focus - before) / 2f
        val b = (focus - after) / 5f
        assertEquals(a.x, b.x, 1e-3f)
        assertEquals(a.y, b.y, 1e-3f)
    }
}

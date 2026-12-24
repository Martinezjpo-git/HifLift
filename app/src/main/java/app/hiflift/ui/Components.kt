package app.hiflift.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import app.hiflift.data.AppSettings
import app.hiflift.engine.OutputSize
import java.util.Locale
import kotlin.math.roundToInt

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, if (mb < 100) "%.1f MB" else "%.0f MB", mb)
    return String.format(Locale.US, "%.1f GB", mb / 1024.0)
}

fun photos(n: Int): String = if (n == 1) "1 photo" else "$n photos"

/** One line describing what Convert will produce. */
fun recipeText(s: AppSettings): String = buildList {
    add(s.outputFormat.shortLabel)
    if (s.outputSize != OutputSize.FULL) add(s.outputSize.label)
    add(if (s.matchesSize) "camera file size" else "quality ${s.activeQuality}")
    add(s.sdrStyle.label)
}.joinToString(", ")

/** The app icon as a progress meter: the sun climbs over the horizon as the batch completes. */
@Composable
fun SunriseMeter(progress: Float, modifier: Modifier = Modifier) {
    val shown by animateFloatAsState(progress.coerceIn(0f, 1f), tween(600), label = "sunrise")
    val line = MaterialTheme.colorScheme.onSurface
    Canvas(modifier.clearAndSetSemantics { }) {
        val horizon = size.height * 0.72f
        val r = size.minDimension * 0.30f
        val stroke = 2.dp.toPx()
        clipRect(bottom = horizon) {
            drawCircle(Sun, r, Offset(size.width / 2, horizon + r - shown * (r * 2 + size.height * 0.06f)))
        }
        drawLine(line, Offset(0f, horizon), Offset(size.width, horizon), stroke, StrokeCap.Round)
        drawLine(
            line.copy(alpha = 0.45f),
            Offset(size.width * 0.18f, horizon + stroke * 2.5f), Offset(size.width * 0.82f, horizon + stroke * 2.5f),
            stroke, StrokeCap.Round,
        )
    }
}

/** A row of chips with exactly one selected. Scrolls sideways when it does not fit. */
@Composable
fun <T> ChoiceChips(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            FilterChip(selected = option == selected, onClick = { onSelect(option) }, label = { Text(label(option)) })
        }
    }
}

/** Saves when the finger lifts. Writing settings on every step of a drag makes the slider lag. */
@Composable
fun QualitySlider(quality: Int, onChange: (Int) -> Unit, modifier: Modifier = Modifier, from: Int = 60) {
    var value by remember(quality) { mutableFloatStateOf(quality.toFloat()) }
    Column(modifier) {
        Text("Quality ${value.roundToInt()}", style = MaterialTheme.typography.titleSmall)
        Slider(
            value = value,
            onValueChange = { value = it },
            onValueChangeFinished = { onChange(value.roundToInt()) },
            valueRange = from.toFloat()..100f,
        )
    }
}

@Composable
fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

internal val Scrim = Color.Black.copy(alpha = 0.55f)

package app.hiflift.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Amber appears only where a photo or setting carries HDR light. Controls use the dusk violet, and
 * everything around the photos is a neutral grey so it does not tint how their colour is judged.
 */
val Sun = Color(0xFFFFC857)
val OnSun = Color(0xFF241A00)

private val Night = darkColorScheme(
    primary = Color(0xFFBBA8F5),
    onPrimary = Color(0xFF26164F),
    primaryContainer = Color(0xFF3D2C70),
    onPrimaryContainer = Color(0xFFE9E0FF),
    secondary = Color(0xFFC9C5D0),
    onSecondary = Color(0xFF2B2A30),
    secondaryContainer = Color(0xFF3A383F),
    onSecondaryContainer = Color(0xFFEAE7F0),
    tertiary = Sun,
    onTertiary = OnSun,
    background = Color(0xFF141414),
    onBackground = Color(0xFFEDEDED),
    surface = Color(0xFF141414),
    onSurface = Color(0xFFEDEDED),
    surfaceVariant = Color(0xFF2A2A2A),
    onSurfaceVariant = Color(0xFFB4B4B4),
    surfaceContainerLowest = Color(0xFF0E0E0E),
    surfaceContainerLow = Color(0xFF1B1B1B),
    surfaceContainer = Color(0xFF202020),
    surfaceContainerHigh = Color(0xFF282828),
    surfaceContainerHighest = Color(0xFF323232),
    outline = Color(0xFF7D7D7D),
    outlineVariant = Color(0xFF3B3B3B),
    error = Color(0xFFFF9C8F),
    onError = Color(0xFF4A0D06),
)

private val Day = lightColorScheme(
    primary = Color(0xFF543D9E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6DEFF),
    onPrimaryContainer = Color(0xFF1C0B4E),
    secondary = Color(0xFF5B5962),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE4E1EA),
    onSecondaryContainer = Color(0xFF1B1A20),
    tertiary = Color(0xFF7B5800),
    onTertiary = Color.White,
    background = Color(0xFFF7F7F7),
    onBackground = Color(0xFF1A1A1A),
    surface = Color(0xFFF7F7F7),
    onSurface = Color(0xFF1A1A1A),
    surfaceVariant = Color(0xFFE3E3E3),
    onSurfaceVariant = Color(0xFF555555),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF1F1F1),
    surfaceContainer = Color(0xFFECECEC),
    surfaceContainerHigh = Color(0xFFE6E6E6),
    surfaceContainerHighest = Color(0xFFDFDFDF),
    outline = Color(0xFF7A7A7A),
    outlineVariant = Color(0xFFCBCBCB),
    error = Color(0xFFB3261E),
    onError = Color.White,
)

private val Type = Typography().run {
    copy(
        titleLarge = titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
        titleMedium = titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp),
        // Counts and sizes change while you watch them; fixed-width digits keep them from jittering.
        bodySmall = bodySmall.copy(fontFeatureSettings = "tnum", letterSpacing = 0.1.sp),
        bodyMedium = bodyMedium.copy(fontFeatureSettings = "tnum"),
        labelMedium = labelMedium.copy(fontFeatureSettings = "tnum"),
    )
}

private val Corners = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun HifLiftTheme(
    wallpaperColors: Boolean = false,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val scheme = when {
        wallpaperColors && darkTheme -> dynamicDarkColorScheme(context)
        wallpaperColors -> dynamicLightColorScheme(context)
        darkTheme -> Night
        else -> Day
    }
    MaterialTheme(colorScheme = scheme, typography = Type, shapes = Corners, content = content)
}

/** The preview is always dark, whatever the phone uses: a bright surround makes photos look dim. */
@Composable
fun DarkroomTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = Night, typography = Type, shapes = Corners, content = content)

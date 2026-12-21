package chat.convert.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Convert Design System tokens for Compose (Android + Windows).
 * Mirrors src/styles/convert.css and DESIGN_SYSTEM.md: the same indigo accent, neutral surfaces,
 * mint presence colour and state colours in both themes.
 */
@Immutable
data class ConvertColors(
    val accent: Color,
    val accentSoft: Color,
    val canvas: Color,
    val sidebar: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val bubbleIn: Color,
    val bubbleInText: Color,
    val bubbleOut: Color,
    val bubbleOutText: Color,
    val bubbleMeta: Color,
    val tickRead: Color,
    val online: Color,
    val warning: Color,
    val danger: Color,
    val onAccent: Color,
    val chatCanvas: Color,
    val wallpaperDot: Color,
)

val LightConvertColors = ConvertColors(
    accent = Color(0xFF5B57E8),
    accentSoft = Color(0xFFECECFF),
    canvas = Color(0xFFF3F4F9),
    sidebar = Color(0xFFFFFFFF),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFF2F3F8),
    border = Color(0x14121830),
    textPrimary = Color(0xFF12162A),
    textSecondary = Color(0xFF5C657C),
    textTertiary = Color(0xFF8B93A8),
    bubbleIn = Color(0xFFFFFFFF),
    bubbleInText = Color(0xFF12162A),
    bubbleOut = Color(0xFFE4E3FF),
    bubbleOutText = Color(0xFF191A54),
    bubbleMeta = Color(0xFF8B93A8),
    tickRead = Color(0xFF5B57E8),
    online = Color(0xFF16A37A),
    warning = Color(0xFFC47A10),
    danger = Color(0xFFDD3D47),
    onAccent = Color(0xFFFFFFFF),
    chatCanvas = Color(0xFFEEF0F7),
    wallpaperDot = Color(0x17121830),
)

val DarkConvertColors = ConvertColors(
    accent = Color(0xFF8B8CF8),
    accentSoft = Color(0x298B8CF8),
    canvas = Color(0xFF0C0F16),
    sidebar = Color(0xFF131722),
    surface = Color(0xFF171C28),
    surfaceAlt = Color(0xFF1E2432),
    border = Color(0x12FFFFFF),
    textPrimary = Color(0xFFE9ECF5),
    textSecondary = Color(0xFF9AA3B8),
    textTertiary = Color(0xFF6B7489),
    bubbleIn = Color(0xFF1B2130),
    bubbleInText = Color(0xFFE9ECF5),
    bubbleOut = Color(0xFF3A3F86),
    bubbleOutText = Color(0xFFF1F1FF),
    bubbleMeta = Color(0xFF8A93AA),
    tickRead = Color(0xFFA9B0FF),
    online = Color(0xFF3ECFA4),
    warning = Color(0xFFE6A23C),
    danger = Color(0xFFF0656E),
    onAccent = Color(0xFF10112B),
    chatCanvas = Color(0xFF0D111A),
    wallpaperDot = Color(0x14FFFFFF),
)

val LocalConvertColors = staticCompositionLocalOf { LightConvertColors }

private val DarkColors = darkColorScheme(
    primary = DarkConvertColors.accent,
    onPrimary = DarkConvertColors.onAccent,
    primaryContainer = Color(0xFF343A78),
    onPrimaryContainer = Color(0xFFECECFF),
    secondary = Color(0xFF8FD3C7),
    onSecondary = Color(0xFF06231D),
    secondaryContainer = Color(0xFF21323A),
    onSecondaryContainer = Color(0xFFCDEFE7),
    tertiary = Color(0xFFE6A23C),
    background = DarkConvertColors.canvas,
    onBackground = DarkConvertColors.textPrimary,
    surface = DarkConvertColors.surface,
    onSurface = DarkConvertColors.textPrimary,
    surfaceVariant = DarkConvertColors.surfaceAlt,
    onSurfaceVariant = DarkConvertColors.textSecondary,
    surfaceContainer = DarkConvertColors.sidebar,
    surfaceContainerHigh = DarkConvertColors.surfaceAlt,
    surfaceContainerHighest = Color(0xFF283042),
    surfaceContainerLow = DarkConvertColors.canvas,
    outline = Color(0xFF3A4358),
    outlineVariant = Color(0xFF283042),
    error = DarkConvertColors.danger,
    onError = Color(0xFF2B0709),
    errorContainer = Color(0xFF4A1A1E),
    onErrorContainer = Color(0xFFFFDADB),
)

private val LightColors = lightColorScheme(
    primary = LightConvertColors.accent,
    onPrimary = LightConvertColors.onAccent,
    primaryContainer = Color(0xFFECECFF),
    onPrimaryContainer = Color(0xFF1B1C5C),
    secondary = Color(0xFF129A6C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDF5EC),
    onSecondaryContainer = Color(0xFF073B2A),
    tertiary = Color(0xFFC47A10),
    background = LightConvertColors.canvas,
    onBackground = LightConvertColors.textPrimary,
    surface = LightConvertColors.surface,
    onSurface = LightConvertColors.textPrimary,
    surfaceVariant = LightConvertColors.surfaceAlt,
    onSurfaceVariant = LightConvertColors.textSecondary,
    surfaceContainer = Color(0xFFF7F8FC),
    surfaceContainerHigh = Color(0xFFFFFFFF),
    surfaceContainerHighest = Color(0xFFE9EBF3),
    surfaceContainerLow = LightConvertColors.sidebar,
    outline = Color(0xFFC5CAD8),
    outlineVariant = Color(0xFFE2E5EE),
    error = LightConvertColors.danger,
    onError = Color.White,
    errorContainer = Color(0xFFFFE1E2),
    onErrorContainer = Color(0xFF5A0F14),
)

private val ConvertTypography = Typography(
    displayLarge = TextStyle(fontSize = 40.sp, lineHeight = 46.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp),
    headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
    headlineMedium = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    headlineSmall = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    titleSmall = TextStyle(fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
)

private val ConvertShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(9.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(22.dp),
)

/**
 * @param themeSetting "system" (default), "light" or "dark" — chosen in Settings → Оформление and persisted.
 */
@Composable
fun ConvertTheme(themeSetting: String = "system", content: @Composable () -> Unit) {
    val dark = when (themeSetting) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val convertColors = if (dark) DarkConvertColors else LightConvertColors
    CompositionLocalProvider(LocalConvertColors provides convertColors) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            typography = ConvertTypography,
            shapes = ConvertShapes,
            content = content,
        )
    }
}

/** Shortcut for Convert tokens inside composables. */
val convertColors: ConvertColors
    @Composable get() = LocalConvertColors.current

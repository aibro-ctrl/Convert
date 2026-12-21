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
 * Convert Messenger design tokens for Compose (Android + Windows).
 * Mirrors src/styles/convert.css and DESIGN_SYSTEM.md: the same purple → blue gradient identity,
 * neutral surfaces and state colours in both themes.
 */
@Immutable
data class ConvertColors(
    val accent: Color,
    val accent2: Color,
    val gradientStart: Color,
    val gradientEnd: Color,
    val accentSoft: Color,
    val canvas: Color,
    val rail: Color,
    val sidebar: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val surfaceHigh: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val bubbleIn: Color,
    val bubbleInText: Color,
    val bubbleOutStart: Color,
    val bubbleOutEnd: Color,
    val bubbleOutText: Color,
    val bubbleMeta: Color,
    val tickRead: Color,
    val online: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val onAccent: Color,
    val chatCanvas: Color,
)

val LightConvertColors = ConvertColors(
    accent = Color(0xFF6938EF),
    accent2 = Color(0xFF2477E8),
    gradientStart = Color(0xFF8B4DFF),
    gradientEnd = Color(0xFF2477E8),
    accentSoft = Color(0xFFEFEAFF),
    canvas = Color(0xFFF5F6FA),
    rail = Color(0xFFFFFFFF),
    sidebar = Color(0xFFFFFFFF),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFF0F2F8),
    surfaceHigh = Color(0xFFE9ECF4),
    border = Color(0x14171927),
    textPrimary = Color(0xFF171927),
    textSecondary = Color(0xFF737B91),
    textTertiary = Color(0xFF9AA1B4),
    bubbleIn = Color(0xFFFFFFFF),
    bubbleInText = Color(0xFF171927),
    bubbleOutStart = Color(0xFF7A45FF),
    bubbleOutEnd = Color(0xFF2E6EF0),
    bubbleOutText = Color(0xFFFFFFFF),
    bubbleMeta = Color(0xFF8E95AA),
    tickRead = Color(0xFFFFFFFF),
    online = Color(0xFF12A66A),
    success = Color(0xFF12A66A),
    warning = Color(0xFFD98A1C),
    danger = Color(0xFFE5485E),
    onAccent = Color(0xFFFFFFFF),
    chatCanvas = Color(0xFFF5F6FA),
)

val DarkConvertColors = ConvertColors(
    accent = Color(0xFF713BFF),
    accent2 = Color(0xFF2785FF),
    gradientStart = Color(0xFF8B55FF),
    gradientEnd = Color(0xFF2785FF),
    accentSoft = Color(0x2E713BFF),
    canvas = Color(0xFF11131C),
    rail = Color(0xFF0D0F17),
    sidebar = Color(0xFF151824),
    surface = Color(0xFF1B1E2B),
    surfaceAlt = Color(0xFF222637),
    surfaceHigh = Color(0xFF292D40),
    border = Color(0x0FFFFFFF),
    textPrimary = Color(0xFFF5F6FC),
    textSecondary = Color(0xFF9BA2B7),
    textTertiary = Color(0xFF6D758B),
    bubbleIn = Color(0xFF1B1E2B),
    bubbleInText = Color(0xFFF5F6FC),
    bubbleOutStart = Color(0xFF7B44FF),
    bubbleOutEnd = Color(0xFF3177FF),
    bubbleOutText = Color(0xFFFFFFFF),
    bubbleMeta = Color(0xFF8B93AA),
    tickRead = Color(0xFFFFFFFF),
    online = Color(0xFF35D58A),
    success = Color(0xFF35D58A),
    warning = Color(0xFFFFB454),
    danger = Color(0xFFFF526B),
    onAccent = Color(0xFFFFFFFF),
    chatCanvas = Color(0xFF11131C),
)

val LocalConvertColors = staticCompositionLocalOf { LightConvertColors }

private val DarkColors = darkColorScheme(
    primary = DarkConvertColors.accent,
    onPrimary = DarkConvertColors.onAccent,
    primaryContainer = Color(0xFF34215F),
    onPrimaryContainer = Color(0xFFE9DEFF),
    secondary = DarkConvertColors.accent2,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFF1B2F52),
    onSecondaryContainer = Color(0xFFD6E6FF),
    tertiary = Color(0xFFFFB454),
    background = DarkConvertColors.canvas,
    onBackground = DarkConvertColors.textPrimary,
    surface = DarkConvertColors.surface,
    onSurface = DarkConvertColors.textPrimary,
    surfaceVariant = DarkConvertColors.surfaceAlt,
    onSurfaceVariant = DarkConvertColors.textSecondary,
    surfaceContainerLowest = Color(0xFF0D0F17),
    surfaceContainerLow = DarkConvertColors.sidebar,
    surfaceContainer = DarkConvertColors.sidebar,
    surfaceContainerHigh = DarkConvertColors.surfaceAlt,
    surfaceContainerHighest = DarkConvertColors.surfaceHigh,
    outline = Color(0xFF3A4158),
    outlineVariant = Color(0xFF262B3C),
    error = DarkConvertColors.danger,
    onError = Color(0xFF2B070C),
    errorContainer = Color(0xFF4A1B25),
    onErrorContainer = Color(0xFFFFD9DE),
)

private val LightColors = lightColorScheme(
    primary = LightConvertColors.accent,
    onPrimary = LightConvertColors.onAccent,
    primaryContainer = LightConvertColors.accentSoft,
    onPrimaryContainer = Color(0xFF2A1466),
    secondary = LightConvertColors.accent2,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE3EDFF),
    onSecondaryContainer = Color(0xFF0E2B55),
    tertiary = Color(0xFFD98A1C),
    background = LightConvertColors.canvas,
    onBackground = LightConvertColors.textPrimary,
    surface = LightConvertColors.surface,
    onSurface = LightConvertColors.textPrimary,
    surfaceVariant = LightConvertColors.surfaceAlt,
    onSurfaceVariant = LightConvertColors.textSecondary,
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9FC),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFF7F8FC),
    surfaceContainerHighest = LightConvertColors.surfaceHigh,
    outline = Color(0xFFC9CEDC),
    outlineVariant = Color(0xFFE4E7EF),
    error = LightConvertColors.danger,
    onError = Color.White,
    errorContainer = Color(0xFFFFE3E6),
    onErrorContainer = Color(0xFF5A1019),
)

private val ConvertTypography = Typography(
    displayLarge = TextStyle(fontSize = 40.sp, lineHeight = 46.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp),
    headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
    headlineMedium = TextStyle(fontSize = 26.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontSize = 19.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleMedium = TextStyle(fontSize = 15.5.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.15).sp),
    titleSmall = TextStyle(fontSize = 13.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
)

private val ConvertShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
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

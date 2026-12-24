package chat.convert.app

import androidx.compose.foundation.Canvas
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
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


/**
 * Painted full-screen backdrops. Each style is drawn procedurally with Compose Canvas (no bundled
 * bitmaps), so it scales crisply on every phone and automatically adapts to light/dark themes.
 */
@Composable
fun ConvertBackdrop(style: String, modifier: Modifier = Modifier) {
    val colors = convertColors
    val dark = colors.textPrimary.luminance() > 0.5f
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        fun base(top: Color, bottom: Color) {
            drawRect(Brush.verticalGradient(listOf(top, bottom)))
        }
        fun blob(cx: Float, cy: Float, radius: Float, color: Color, alpha: Float) {
            drawCircle(
                Brush.radialGradient(
                    listOf(color.copy(alpha = alpha), color.copy(alpha = 0f)),
                    center = Offset(cx, cy), radius = radius,
                ),
                radius = radius, center = Offset(cx, cy),
            )
        }
        fun ridge(yBase: Float, amplitude: Float, color: Color, phase: Float = 0f) {
            val path = Path().apply {
                moveTo(0f, h)
                lineTo(0f, yBase)
                var x = 0f
                val step = w / 5f
                var i = 0
                while (x < w) {
                    val nx = x + step
                    val cy = yBase + kotlin.math.sin(i * 1.7f + phase) * amplitude
                    quadraticTo(x + step / 2f, cy + amplitude * 0.5f, nx, yBase + kotlin.math.cos(i * 1.2f + phase) * amplitude)
                    x = nx; i++
                }
                lineTo(w, h)
                close()
            }
            drawPath(path, color)
        }
        fun petals(cx: Float, cy: Float, count: Int, spread: Float, color: Color, seed: Int) {
            for (i in 0 until count) {
                val angle = (i * 137.5f + seed * 31f) % 360f
                val rad = (kotlin.math.sin(i * 1.7f + seed) * 0.5f + 0.6f) * spread
                val px = cx + kotlin.math.cos(Math.toRadians(angle.toDouble())).toFloat() * rad * 1.4f
                val py = cy + kotlin.math.sin(Math.toRadians(angle.toDouble())).toFloat() * rad
                drawOval(color.copy(alpha = 0.22f + (i % 4) * 0.08f), topLeft = Offset(px, py), size = Size(15f + (i % 3) * 5f, 8f + (i % 2) * 4f))
            }
        }
        when (style) {
            "sunset" -> {
                if (dark) base(Color(0xFF2B1230), Color(0xFF5E2130)) else base(Color(0xFFFFF0E4), Color(0xFFFFDDE9))
                blob(w * 0.72f, h * 0.18f, w * 0.6f, Color(0xFFFFB36B), if (dark) 0.28f else 0.55f)
                drawCircle(Brush.radialGradient(listOf(Color(0xFFFFE0A8), Color(0xFFFF9A62)), center = Offset(w * 0.72f, h * 0.2f), radius = w * 0.2f), radius = w * 0.14f, center = Offset(w * 0.72f, h * 0.2f))
                ridge(h * 0.72f, h * 0.025f, if (dark) Color(0xFF431B39) else Color(0xFFFFC4B8))
                ridge(h * 0.82f, h * 0.035f, if (dark) Color(0xFF32132B) else Color(0xFFF7A8B8), 0.9f)
                ridge(h * 0.93f, h * 0.02f, if (dark) Color(0xFF21101F) else Color(0xFFE88AA0), 1.8f)
            }
            "ocean" -> {
                if (dark) base(Color(0xFF041A2C), Color(0xFF0A3A52)) else base(Color(0xFFE5F7FF), Color(0xFFC9EBFF))
                blob(w * 0.15f, h * 0.15f, w * 0.7f, Color(0xFF34D3E8), if (dark) 0.24f else 0.5f)
                blob(w * 0.9f, h * 0.55f, w * 0.6f, Color(0xFF5C8DFF), if (dark) 0.26f else 0.35f)
                for (i in 0 until 6) {
                    val y = h * 0.58f + i * h * 0.075f
                    ridge(y, h * 0.018f + i * 2f, if (dark) Color(0xFF0E4F73).copy(alpha = 0.55f - i * 0.05f) else Color(0xFF7CC8F5).copy(alpha = 0.55f - i * 0.06f), i * 0.7f)
                }
                for (i in 0 until 12) {
                    val bx = ((i * 97) % 100) / 100f * w
                    val by = ((i * 53) % 70) / 100f * h
                    drawCircle(Color.White.copy(alpha = if (dark) 0.14f else 0.4f), radius = 3f + (i % 4) * 2f, center = Offset(bx, by))
                }
            }
            "sakura" -> {
                if (dark) base(Color(0xFF251523), Color(0xFF3D1D34)) else base(Color(0xFFFFF6F8), Color(0xFFFFE3EE))
                blob(w * 0.2f, h * 0.2f, w * 0.75f, Color(0xFFFF8FBF), if (dark) 0.22f else 0.38f)
                blob(w * 0.85f, h * 0.35f, w * 0.6f, Color(0xFFFFC2DD), if (dark) 0.18f else 0.42f)
                val branch = if (dark) Color(0xFF6B4357) else Color(0xFF9C6B7E)
                drawLine(branch.copy(alpha = 0.5f), Offset(w * 0.72f, -10f), Offset(w * 0.44f, h * 0.42f), strokeWidth = 9f, cap = StrokeCap.Round)
                drawLine(branch.copy(alpha = 0.45f), Offset(w * 0.56f, h * 0.22f), Offset(w * 0.28f, h * 0.2f), strokeWidth = 6f, cap = StrokeCap.Round)
                drawLine(branch.copy(alpha = 0.4f), Offset(w * 0.48f, h * 0.37f), Offset(w * 0.2f, h * 0.52f), strokeWidth = 5f, cap = StrokeCap.Round)
                petals(w * 0.62f, h * 0.22f, 26, w * 0.18f, Color(0xFFFF8FBF), 3)
                petals(w * 0.32f, h * 0.2f, 20, w * 0.14f, Color(0xFFFFB4D2), 7)
                petals(w * 0.34f, h * 0.5f, 22, w * 0.22f, Color(0xFFFF9CC4), 11)
                ridge(h * 0.94f, h * 0.02f, if (dark) Color(0xFF1B0F1A) else Color(0xFFF6B7CE), 0.4f)
            }
            "midnight" -> {
                if (dark) {
                    base(Color(0xFF050816), Color(0xFF101636))
                    for (i in 0 until 46) {
                        val sx = ((i * 73) % 100) / 100f * w
                        val sy = ((i * 37) % 68) / 100f * h
                        val r = if (i % 7 == 0) 2.4f else 1.2f
                        drawCircle(Color(0xFFDCE6FF).copy(alpha = 0.35f + (i % 5) * 0.1f), radius = r, center = Offset(sx, sy))
                    }
                    drawCircle(Brush.radialGradient(listOf(Color(0xFFFFF4C4), Color(0xFFF6D98A)), center = Offset(w * 0.8f, h * 0.16f), radius = w * 0.16f), radius = w * 0.1f, center = Offset(w * 0.8f, h * 0.16f))
                    drawCircle(Color(0xFF0B1030), radius = w * 0.085f, center = Offset(w * 0.84f, h * 0.145f))
                    blob(w * 0.1f, h * 0.55f, w * 0.7f, Color(0xFF4A5CFF), 0.18f)
                    ridge(h * 0.8f, h * 0.05f, Color(0xFF0C112B), 0.5f)
                    ridge(h * 0.9f, h * 0.04f, Color(0xFF070B1E), 1.4f)
                } else {
                    base(Color(0xFFEDF1FF), Color(0xFFD9E1FF))
                    blob(w * 0.25f, h * 0.2f, w * 0.8f, Color(0xFF8FA8FF), 0.4f)
                    blob(w * 0.85f, h * 0.4f, w * 0.6f, Color(0xFFC8B6FF), 0.38f)
                    for (i in 0 until 24) {
                        val sx = ((i * 73) % 100) / 100f * w
                        val sy = ((i * 37) % 55) / 100f * h
                        drawCircle(Color.White.copy(alpha = 0.65f), radius = if (i % 6 == 0) 2.6f else 1.4f, center = Offset(sx, sy))
                    }
                    ridge(h * 0.9f, h * 0.04f, Color(0xFFB8C7FF).copy(alpha = 0.5f), 0.8f)
                }
            }
            "none" -> {
                base(colors.canvas, colors.canvas)
            }
            else -> { // aurora
                if (dark) base(Color(0xFF080B1C), Color(0xFF17102F)) else base(Color(0xFFF1F3FF), Color(0xFFFFF2FB))
                blob(w * 0.12f, h * 0.16f, w * 0.85f, Color(0xFF7C5CFF), if (dark) 0.34f else 0.42f)
                blob(w * 0.92f, h * 0.18f, w * 0.7f, Color(0xFF22D3EE), if (dark) 0.24f else 0.36f)
                blob(w * 0.7f, h * 0.78f, w * 0.9f, Color(0xFFFF6FB5), if (dark) 0.2f else 0.28f)
                blob(w * 0.1f, h * 0.9f, w * 0.7f, Color(0xFF5B8CFF), if (dark) 0.22f else 0.3f)
                for (i in 0 until 3) {
                    val path = Path().apply {
                        moveTo(-40f, h * (0.32f + i * 0.17f))
                        cubicTo(w * 0.25f, h * (0.12f + i * 0.17f), w * 0.55f, h * (0.62f + i * 0.14f), w + 60f, h * (0.24f + i * 0.2f))
                    }
                    drawPath(
                        path,
                        Brush.horizontalGradient(
                            listOf(Color(0xFF9D7BFF), Color(0xFF5CE1E6), Color(0xFFFF7AC6)).map { it.copy(alpha = if (dark) 0.2f - i * 0.045f else 0.26f - i * 0.05f) }
                        ),
                        style = Stroke(width = 26f - i * 5f, cap = StrokeCap.Round),
                    )
                }
            }
        }
    }
}

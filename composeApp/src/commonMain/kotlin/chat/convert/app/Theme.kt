package chat.convert.app

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF7C9CFF),
    onPrimary = Color(0xFF0B1230),
    primaryContainer = Color(0xFF24356B),
    onPrimaryContainer = Color(0xFFDDE4FF),
    secondary = Color(0xFF8FD3C7),
    background = Color(0xFF0B1020),
    onBackground = Color(0xFFE6EAFF),
    surface = Color(0xFF111831),
    onSurface = Color(0xFFE6EAFF),
    surfaceVariant = Color(0xFF1B2547),
    onSurfaceVariant = Color(0xFFB9C4E5),
    error = Color(0xFFFF6B6B),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF3F5BD9),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDE4FF),
    onPrimaryContainer = Color(0xFF101B4A),
    secondary = Color(0xFF2B7A70),
    background = Color(0xFFF7F8FC),
    surface = Color.White,
    surfaceVariant = Color(0xFFECEFF8),
    onSurfaceVariant = Color(0xFF46506B),
)

@Composable
fun ConvertTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors, content = content)
}

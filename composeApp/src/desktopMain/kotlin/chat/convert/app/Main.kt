package chat.convert.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Tray
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.SystemTray

fun main() = application {
    val windowState = rememberWindowState(width = 1200.dp, height = 820.dp, position = WindowPosition(Alignment.Center))
    val trayAvailable = remember { SystemTray.isSupported() }
    var hiddenToTray by remember { mutableStateOf(false) }
    val icon = painterResource("icon.png")

    if (!hiddenToTray) {
        Window(
            onCloseRequest = {
                if (trayAvailable) hiddenToTray = true else exitApplication()
            },
            title = "Convert",
            icon = icon,
            state = windowState,
        ) {
            App()
        }
    }

    if (trayAvailable) {
        Tray(
            icon = icon,
            tooltip = "Convert",
            menu = {
                Item("Открыть Convert", onClick = {
                    hiddenToTray = false
                    windowState.isMinimized = false
                })
                Separator()
                Item("Выход", onClick = { exitApplication() })
            },
        )
    }
}

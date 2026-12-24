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
import java.io.File
import java.time.Instant

/**
 * Packaged desktop builds have no attached console, so an uncaught startup error would otherwise be
 * invisible (or show only a generic "Java Exception" dialog). Keep a small crash log in the user's
 * home directory; it contains no tokens or message contents.
 */
private fun installCrashLogger() {
    val logFile = File(System.getProperty("user.home"), ".convert/startup-error.log")
    Thread.setDefaultUncaughtExceptionHandler { thread, error ->
        runCatching {
            logFile.parentFile?.mkdirs()
            logFile.appendText("${Instant.now()} [${thread.name}] ${error.javaClass.name}: ${error.message}\n${error.stackTraceToString()}\n\n")
        }
        error.printStackTrace()
    }
}

fun main() {
    installCrashLogger()
    application {
        val windowState = rememberWindowState(width = 1200.dp, height = 820.dp, position = WindowPosition(Alignment.Center))
        val trayAvailable = remember { SystemTray.isSupported() }
        var hiddenToTray by remember { mutableStateOf(false) }
        val icon = painterResource("icon.png")

        // Keep the Compose tree alive while hidden in the tray: AppController polls realtime events
        // and incoming calls, so notifications and ring events continue to arrive in the background.
        Window(
            onCloseRequest = {
                if (trayAvailable) hiddenToTray = true else exitApplication()
            },
            visible = !hiddenToTray,
            title = "Convert",
            icon = icon,
            state = windowState,
        ) {
            App()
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
}

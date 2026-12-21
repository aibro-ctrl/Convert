package chat.convert.app

import androidx.compose.runtime.Composable
import chat.convert.shared.storage.ChatCache
import chat.convert.shared.storage.SessionStore

class PickedFile(val name: String, val bytes: ByteArray, val contentType: String)

class PlatformServices(
    val sessionStore: SessionStore,
    val cache: ChatCache,
    val defaultBaseUrl: String,
)

expect object PlatformInfo {
    val platform: String
    val deviceName: String
    val version: String
    val defaultBaseUrl: String
}

expect object PlatformBridge {
    fun notify(title: String, body: String)
    fun openUrl(url: String)
    fun setAutostart(enabled: Boolean): Boolean
    fun setUnreadBadge(count: Int)
    fun pushToken(): String?
}

@Composable
expect fun rememberPlatformServices(): PlatformServices

@Composable
expect fun rememberFilePicker(onPicked: (PickedFile?) -> Unit): () -> Unit

@Composable
expect fun PlatformCallScreen(url: String, onEnded: () -> Unit)

/** Loads a remote image (avatars) into a Compose bitmap; returns null when unavailable. */
expect suspend fun loadImageBitmap(url: String): androidx.compose.ui.graphics.ImageBitmap?

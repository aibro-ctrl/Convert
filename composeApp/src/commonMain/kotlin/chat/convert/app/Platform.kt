package chat.convert.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import chat.convert.shared.storage.ChatCache
import chat.convert.shared.storage.SessionStore

class PickedFile(val name: String, val bytes: ByteArray, val contentType: String)

/** Small persistent key/value storage for mesh preferences, public pins and the outgoing queue. */
interface MeshStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

class InMemoryMeshStorage : MeshStorage {
    private val values = mutableMapOf<String, String>()
    override fun get(key: String): String? = values[key]
    override fun put(key: String, value: String) { values[key] = value }
}

class PlatformServices(
    val sessionStore: SessionStore,
    val cache: ChatCache,
    val defaultBaseUrl: String,
    val meshStorage: MeshStorage = InMemoryMeshStorage(),
)

expect object PlatformInfo {
    val platform: String
    val deviceName: String
    val version: String
    val defaultBaseUrl: String
    /** Build-time bootstrap directory URLs (for public server discovery from any network). */
    val directoryUrls: List<String>
}

expect object PlatformBridge {
    fun notify(title: String, body: String)
    fun openUrl(url: String)
    fun copyToClipboard(text: String): Boolean
    fun startRingtone()
    fun stopRingtone()
    /** Removes an ongoing incoming-call notification once the call is accepted, declined or ended. */
    fun cancelCallNotifications()
    /** Queues a WebRTC signaling frame received before the call WebView is mounted. */
    fun queueCallSignal(callId: String, fromUserId: String, dataJson: String)
    /** Drains queued signaling frames for a call as a JSON array. */
    fun takeCallSignals(callId: String): String
    fun clearCallSignals(callId: String)
    fun setAutostart(enabled: Boolean): Boolean
    fun setUnreadBadge(count: Int)
    fun pushToken(): String?
    /** Writes decrypted attachment bytes to app-private cache and returns a local file URL for UI. */
    fun cacheDecryptedFile(fileName: String, bytes: ByteArray): String?
    /** Synchronously probes the local network for Convert nodes (call from an IO dispatcher). */
    fun discoverServerUrls(): List<String>
}

@Composable
expect fun rememberPlatformServices(): PlatformServices

@Composable
expect fun rememberFilePicker(onPicked: (PickedFile?) -> Unit): () -> Unit

@Composable
expect fun PlatformCallScreen(url: String, onEnded: () -> Unit)

/** Loads a remote image (avatars) into a Compose bitmap; returns null when unavailable. */
expect suspend fun loadImageBitmap(url: String): androidx.compose.ui.graphics.ImageBitmap?

/** Decodes PNG/JPEG bytes (for example a TOTP or QR-login code) into a Compose bitmap. */
expect fun decodeImageBitmap(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap?

/** Encodes a QR code fully on the client (keys/safety numbers never leave the device). */
expect fun encodeQrBitmap(text: String, size: Int = 420): androidx.compose.ui.graphics.ImageBitmap?

/** Platform audio recorder used for voice messages. Returns false from [start] when recording is unavailable. */
expect class VoiceRecorder() {
    val isRecording: Boolean
    fun start(): Boolean
    fun stop(): PickedFile?
    fun cancel()
}

/** Simple streaming audio player for voice messages. */
expect class AudioPlayer() {
    fun play(url: String, onComplete: () -> Unit)
    fun stop()
}

/** Asks for a runtime permission ("microphone" or "camera"); desktop grants media access immediately. */
@Composable
expect fun rememberPermissionRequest(permission: String, onResult: (Boolean) -> Unit): () -> Unit

/** System camera capture for round video messages ("кружки") and photos. */
@Composable
expect fun rememberVideoNotePicker(onPicked: (PickedFile?) -> Unit): () -> Unit

@Composable
expect fun rememberPhotoPicker(onPicked: (PickedFile?) -> Unit): () -> Unit

/** Captures a photo with the system camera and decodes a QR code from it; returns null on cancel/error. */
@Composable
expect fun rememberQrScanner(onResult: (String?) -> Unit): () -> Unit

/** Picks an image and lets the user position/scale it before uploading a square avatar. */
@Composable
expect fun rememberAvatarPicker(onPicked: (PickedFile?) -> Unit): () -> Unit

/** Renders a round video message. Android plays it inline with VideoView; desktop shows a compact placeholder. */
@Composable
expect fun PlatformVideoNote(url: String, modifier: Modifier)

/** Intercepts the system back gesture/button on Android; no-op on desktop. */
@androidx.compose.runtime.Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

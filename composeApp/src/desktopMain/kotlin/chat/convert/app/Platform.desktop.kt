package chat.convert.app

import androidx.compose.ui.graphics.toComposeImageBitmap

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.unit.dp
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import chat.convert.shared.db.ConvertDatabase
import chat.convert.shared.network.convertJson
import chat.convert.shared.storage.ChatCache
import chat.convert.shared.storage.SessionStore
import chat.convert.shared.storage.StoredSession
import com.multiplatform.webview.web.WebView
import com.multiplatform.webview.web.rememberWebViewState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Clip
import javax.sound.sampled.DataLine
import javax.sound.sampled.LineEvent
import javax.sound.sampled.TargetDataLine
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.swing.JFileChooser
import javax.swing.filechooser.FileNameExtensionFilter

actual object PlatformInfo {
    actual val platform: String = "windows"
    actual val deviceName: String = run {
        val osName = System.getProperty("os.name", "").let { name ->
            when {
                name.contains("Mac", ignoreCase = true) -> "macOS"
                name.contains("Win", ignoreCase = true) -> "Windows"
                name.contains("Linux", ignoreCase = true) -> "Linux"
                else -> name.ifBlank { "Desktop" }
            }
        }
        val host = System.getenv("COMPUTERNAME") ?: System.getenv("HOSTNAME")?.takeIf { it.isNotBlank() && it != "localhost" }
            ?: System.getProperty("user.name", "PC")
        "$osName · $host"
    }
    actual val version: String = "2.0.0"
    actual val defaultBaseUrl: String = System.getenv("CONVERT_API_URL")?.takeIf { it.isNotBlank() } ?: "http://localhost:8080"
    actual val directoryUrls: List<String> = (System.getenv("CONVERT_DIRECTORY_URLS") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
}

private fun convertHome(): Path {
    val dir = Path.of(System.getProperty("user.home"), ".convert")
    Files.createDirectories(dir)
    return dir
}

private class DesktopSessionStore : SessionStore {
    private val file = convertHome().resolve("session.json")

    override fun load(): StoredSession? = runCatching {
        if (!Files.exists(file)) null else convertJson.decodeFromString(StoredSession.serializer(), Files.readString(file))
    }.getOrNull()

    override fun save(session: StoredSession) {
        Files.writeString(file, convertJson.encodeToString(StoredSession.serializer(), session))
        runCatching {
            Files.setPosixFilePermissions(file, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        }
    }

    override fun clear() {
        runCatching { Files.deleteIfExists(file) }
    }
}

private class DesktopMeshStorage : MeshStorage {
    private val file = convertHome().resolve("mesh.json")
    private val lock = Any()

    private fun readAll(): Map<String, String> = runCatching {
        if (!Files.exists(file)) emptyMap() else convertJson.decodeFromString<Map<String, String>>(Files.readString(file))
    }.getOrDefault(emptyMap())

    override fun get(key: String): String? = synchronized(lock) { readAll()[key] }

    override fun put(key: String, value: String) {
        synchronized(lock) {
            val next = readAll().toMutableMap()
            next[key] = value
            Files.writeString(file, convertJson.encodeToString(next))
            runCatching { Files.setPosixFilePermissions(file, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)) }
        }
    }
}

@Composable
actual fun rememberPlatformServices(): PlatformServices = remember {
    val dbFile = convertHome().resolve("convert.db").toFile()
    val isNew = !dbFile.exists()
    val driver = JdbcSqliteDriver("jdbc:sqlite:${dbFile.absolutePath}")
    if (isNew) ConvertDatabase.Schema.create(driver)
    PlatformBridge.init()
    PlatformServices(
        sessionStore = DesktopSessionStore(),
        cache = ChatCache(driver),
        defaultBaseUrl = PlatformInfo.defaultBaseUrl,
        meshStorage = DesktopMeshStorage(),
    )
}

private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "mp4" -> "video/mp4"
    "webm" -> "video/webm"
    "mov" -> "video/quicktime"
    "mp3" -> "audio/mpeg"
    "ogg" -> "audio/ogg"
    "wav" -> "audio/wav"
    "m4a" -> "audio/mp4"
    "pdf" -> "application/pdf"
    "txt" -> "text/plain"
    "zip" -> "application/zip"
    "doc" -> "application/msword"
    "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    else -> "application/octet-stream"
}

@Composable
actual fun rememberFilePicker(onPicked: (PickedFile?) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    return {
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching {
                    val chooser = JFileChooser().apply {
                        dialogTitle = "Выберите файл для отправки"
                        fileSelectionMode = JFileChooser.FILES_ONLY
                        isMultiSelectionEnabled = false
                        addChoosableFileFilter(FileNameExtensionFilter("Изображения, видео, аудио и документы", "jpg", "jpeg", "png", "gif", "webp", "mp4", "webm", "mov", "mp3", "ogg", "wav", "m4a", "pdf", "txt", "zip", "doc", "docx", "xlsx"))
                    }
                    if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                        val file = chooser.selectedFile
                        if (file.length() > 50L * 1024 * 1024) error("Файл больше 50 МБ")
                        PickedFile(file.name, file.readBytes(), guessMime(file.name))
                    } else null
                }.getOrNull()
            }
            onPicked(picked)
        }
    }
}

@Composable
actual fun PlatformCallScreen(url: String, onEnded: () -> Unit) {
    val state = rememberWebViewState(url = url)
    Box(modifier = Modifier.fillMaxSize()) {
        WebView(state = state, modifier = Modifier.fillMaxSize())
        Button(
            onClick = onEnded,
            modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC0392B), contentColor = Color.White),
        ) { Text("Завершить звонок") }
    }
}

actual object PlatformBridge {
    private var trayIcon: TrayIcon? = null

    fun init() {
        if (trayIcon != null || !SystemTray.isSupported()) return
        runCatching {
            val image = BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB)
            val g = image.createGraphics()
            g.color = java.awt.Color(63, 91, 217)
            g.fillRoundRect(0, 0, 16, 16, 5, 5)
            g.color = java.awt.Color.WHITE
            g.drawString("C", 4, 12)
            g.dispose()
            val icon = TrayIcon(image, "Конверт")
            icon.isImageAutoSize = true
            SystemTray.getSystemTray().add(icon)
            trayIcon = icon
        }
    }

    actual fun notify(title: String, body: String) {
        runCatching { trayIcon?.displayMessage(title, body, TrayIcon.MessageType.INFO) }
        // Incoming calls should be noticeable even when the window is hidden in the tray.
        if (title.contains("звонок", ignoreCase = true) || title.contains("звонка", ignoreCase = true)) {
            runCatching {
                java.awt.Toolkit.getDefaultToolkit().beep()
                Thread {
                    Thread.sleep(280)
                    runCatching {
                        java.awt.Toolkit.getDefaultToolkit().beep()
                        Thread.sleep(280)
                        java.awt.Toolkit.getDefaultToolkit().beep()
                    }
                }.apply { isDaemon = true }.start()
            }
        }
    }

    actual fun openUrl(url: String) {
        runCatching {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                val resolved = chat.convert.shared.network.MediaUrlResolver.resolve(url) ?: url
                Desktop.getDesktop().browse(URI(resolved))
            }
        }
    }

    actual fun copyToClipboard(text: String): Boolean = runCatching {
        java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(text), null)
        true
    }.getOrDefault(false)

    private var ringtoneRunning = false

    actual fun startRingtone() {
        if (ringtoneRunning) return
        ringtoneRunning = true
        Thread {
            while (ringtoneRunning) {
                runCatching { java.awt.Toolkit.getDefaultToolkit().beep() }
                runCatching { Thread.sleep(900) }
            }
        }.apply { isDaemon = true; name = "convert-ringtone" }.start()
    }

    actual fun stopRingtone() {
        ringtoneRunning = false
    }

    actual fun cancelCallNotifications() {
        // System tray balloons dismiss on their own; nothing persistent to clear here.
    }

    actual fun queueCallSignal(callId: String, fromUserId: String, dataJson: String) {}
    actual fun takeCallSignals(callId: String): String = "[]"
    actual fun clearCallSignals(callId: String) {}

    actual fun setAutostart(enabled: Boolean): Boolean {
        val os = System.getProperty("os.name", "").lowercase()
        if (!os.contains("win")) return false
        return runCatching {
            if (enabled) {
                val exe = ProcessHandle.current().info().command().orElse("")
                if (exe.isBlank()) return false
                val process = ProcessBuilder(
                    "reg", "add", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run",
                    "/v", "Convert", "/t", "REG_SZ", "/d", "\"$exe\" --minimized", "/f",
                ).redirectErrorStream(true).start()
                process.waitFor() == 0
            } else {
                val process = ProcessBuilder(
                    "reg", "delete", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run",
                    "/v", "Convert", "/f",
                ).redirectErrorStream(true).start()
                process.waitFor() == 0
            }
        }.getOrDefault(false)
    }

    actual fun setUnreadBadge(count: Int) {
        // Tray tooltip is the portable Windows badge without native WinRT dependencies.
        runCatching { trayIcon?.toolTip = if (count > 0) "Конверт — $count новых" else "Конверт" }
    }

    actual fun pushToken(): String? = null

    actual fun discoverServerUrls(): List<String> {
        val found = LinkedHashSet<String>()
        runCatching {
            val socket = java.net.DatagramSocket().apply {
                broadcast = true
                soTimeout = 250
            }
            try {
                val targets = LinkedHashSet<String>()
                targets += "255.255.255.255"
                java.net.NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.interfaceAddresses }
                    .mapNotNull { it.broadcast?.hostAddress }
                    .forEach { targets += it }
                val request = "CONVERT_DISCOVER_V1".toByteArray(Charsets.UTF_8)
                for (target in targets) {
                    runCatching {
                        socket.send(java.net.DatagramPacket(request, request.size, java.net.InetAddress.getByName(target), 47811))
                    }
                }
                val deadline = System.currentTimeMillis() + 1200
                val buffer = ByteArray(512)
                val regex = Regex("\"baseUrl\"\\s*:\\s*\"([^\"]+)\"")
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val packet = java.net.DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        regex.find(text)?.groupValues?.getOrNull(1)?.let { found += it }
                    } catch (_: java.net.SocketTimeoutException) {
                    }
                }
            } finally {
                runCatching { socket.close() }
            }
        }
        return found.toList()
    }
    actual fun cacheDecryptedFile(fileName: String, bytes: ByteArray): String? = runCatching {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "convert-attachments").apply { mkdirs() }
        val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "file" }
        val file = java.io.File(dir, "${java.util.UUID.randomUUID()}-$safe")
        file.writeBytes(bytes)
        file.toURI().toString()
    }.getOrNull()
}

actual fun decodeImageBitmap(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap? =
    runCatching { org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull()

actual fun encodeQrBitmap(text: String, size: Int): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
    val hints = mapOf(
        com.google.zxing.EncodeHintType.MARGIN to 1,
        com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8",
    )
    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints)
    val image = BufferedImage(matrix.width, matrix.height, BufferedImage.TYPE_INT_RGB)
    for (y in 0 until matrix.height) {
        for (x in 0 until matrix.width) {
            image.setRGB(x, y, if (matrix[x, y]) 0x000000 else 0xFFFFFF)
        }
    }
    org.jetbrains.skia.Image.makeFromEncoded(
        ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    ).toComposeImageBitmap()
}.getOrNull()

actual suspend fun loadImageBitmap(url: String): androidx.compose.ui.graphics.ImageBitmap? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    runCatching {
        val resolved = chat.convert.shared.network.MediaUrlResolver.resolve(url) ?: url
        val connection = java.net.URL(resolved).openConnection()
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("Accept", "image/*")
        val bytes = connection.getInputStream().use { it.readBytes() }
        org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap()
    }.getOrNull()
}

// Desktop: voice notes are recorded as WAV through javax.sound; circles/photos are picked as files.
actual class VoiceRecorder {
    private val lock = Any()
    private var line: TargetDataLine? = null
    private var worker: Thread? = null
    private var format: AudioFormat? = null
    private var pcm = ByteArrayOutputStream()
    private var recording = false

    actual val isRecording: Boolean get() = synchronized(lock) { recording }

    actual fun start(): Boolean = synchronized(lock) {
        if (recording) return true
        runCatching {
            val fmt = AudioFormat(16_000f, 16, 1, true, false)
            val info = DataLine.Info(TargetDataLine::class.java, fmt)
            if (!AudioSystem.isLineSupported(info)) return false
            val target = AudioSystem.getLine(info) as TargetDataLine
            target.open(fmt)
            target.start()
            val buffer = ByteArrayOutputStream()
            pcm = buffer
            format = fmt
            line = target
            recording = true
            worker = Thread({
                val chunk = ByteArray(4096)
                while (synchronized(lock) { recording }) {
                    val read = runCatching { target.read(chunk, 0, chunk.size) }.getOrDefault(-1)
                    if (read <= 0) continue
                    synchronized(lock) { if (recording) buffer.write(chunk, 0, read) }
                }
            }, "convert-voice-recorder").apply { isDaemon = true; start() }
            true
        }.getOrElse {
            runCatching { line?.stop(); line?.close() }
            line = null
            worker = null
            format = null
            recording = false
            false
        }
    }

    private fun stopLine() {
        val target: TargetDataLine?
        val thread: Thread?
        synchronized(lock) {
            recording = false
            target = line
            thread = worker
            line = null
            worker = null
        }
        runCatching { target?.stop(); target?.close() }
        runCatching { thread?.join(800) }
    }

    actual fun stop(): PickedFile? {
        if (!isRecording) return null
        stopLine()
        val bytes: ByteArray
        val fmt: AudioFormat
        synchronized(lock) {
            bytes = pcm.toByteArray()
            fmt = format ?: return null
            format = null
            pcm = ByteArrayOutputStream()
        }
        if (bytes.isEmpty()) return null
        return runCatching {
            val file = File.createTempFile("convert-voice-", ".wav")
            try {
                val stream = AudioInputStream(ByteArrayInputStream(bytes), fmt, (bytes.size / fmt.frameSize).toLong())
                AudioSystem.write(stream, AudioFileFormat.Type.WAVE, file)
                PickedFile("voice-${System.currentTimeMillis()}.wav", file.readBytes(), "audio/wav")
            } finally {
                runCatching { file.delete() }
            }
        }.getOrNull()
    }

    actual fun cancel() {
        stopLine()
        synchronized(lock) {
            pcm = ByteArrayOutputStream()
            format = null
        }
    }
}

actual class AudioPlayer {
    private var clip: Clip? = null
    private var worker: Thread? = null

    actual fun play(url: String, onComplete: () -> Unit) {
        stop()
        worker = Thread({
            try {
                val bytes = when {
                    url.startsWith("file:") -> File(URI(url)).readBytes()
                    else -> java.net.URI(url).toURL().openStream().use { it.readBytes() }
                }
                val stream = AudioSystem.getAudioInputStream(ByteArrayInputStream(bytes))
                val current = AudioSystem.getClip()
                clip = current
                current.addLineListener { event ->
                    if (event.type == LineEvent.Type.STOP) {
                        runCatching { current.close() }
                        if (clip === current) clip = null
                        onComplete()
                    }
                }
                current.open(stream)
                current.start()
            } catch (_: Throwable) {
                onComplete()
            }
        }, "convert-voice-player").apply { isDaemon = true; start() }
    }

    actual fun stop() {
        runCatching { clip?.stop(); clip?.close() }
        clip = null
        worker?.interrupt()
        worker = null
    }
}

@Composable
actual fun rememberPermissionRequest(permission: String, onResult: (Boolean) -> Unit): () -> Unit =
    remember { { onResult(true) } }

private fun pickLocalFile(title: String, extensions: List<String>, mimeFor: (String) -> String, onPicked: (PickedFile?) -> Unit) {
    runCatching {
        val chooser = JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = JFileChooser.FILES_ONLY
            if (extensions.isNotEmpty()) fileFilter = FileNameExtensionFilter(title, *extensions.toTypedArray())
        }
        if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) { onPicked(null); return }
        val file = chooser.selectedFile
        if (file == null || !file.exists()) { onPicked(null); return }
        if (file.length() > 50L * 1024 * 1024) { onPicked(null); return }
        val name = file.name
        val ext = name.substringAfterLast('.', "").lowercase()
        onPicked(PickedFile(name, file.readBytes(), mimeFor(ext)))
    }.onFailure { onPicked(null) }
}

@Composable
actual fun rememberVideoNotePicker(onPicked: (PickedFile?) -> Unit): () -> Unit = remember {
    {
        pickLocalFile(
            "Выберите видеосообщение",
            listOf("mp4", "webm", "mov", "mkv"),
            { ext -> if (ext == "webm") "video/webm" else if (ext == "mov") "video/quicktime" else "video/mp4" },
            onPicked,
        )
    }
}

@Composable
actual fun rememberPhotoPicker(onPicked: (PickedFile?) -> Unit): () -> Unit = remember {
    {
        pickLocalFile(
            "Выберите фото",
            listOf("jpg", "jpeg", "png", "webp", "gif"),
            { ext -> when (ext) { "png" -> "image/png"; "webp" -> "image/webp"; "gif" -> "image/gif"; else -> "image/jpeg" } },
            onPicked,
        )
    }
}

@Composable
actual fun PlatformVideoNote(url: String, modifier: Modifier) {
    Box(
        modifier.clip(CircleShape).background(Brush.linearGradient(listOf(Color(0xFF713BFF), Color(0xFF2785FF)))).clickable { if (url.isNotBlank()) PlatformBridge.openUrl(url) },
        contentAlignment = Alignment.Center,
    ) {
        Text("▶", color = Color.White)
    }
}


@Composable
actual fun rememberQrScanner(onResult: (String?) -> Unit): () -> Unit {
    return { onResult(null) }
}

@androidx.compose.runtime.Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    // Desktop windows use the on-screen back button; there is no system back gesture to intercept.
}

@Composable
actual fun rememberAvatarPicker(onPicked: (PickedFile?) -> Unit): () -> Unit = rememberFilePicker(onPicked)

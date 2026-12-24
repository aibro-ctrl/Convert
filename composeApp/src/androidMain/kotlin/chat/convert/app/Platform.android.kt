package chat.convert.app

import androidx.compose.ui.graphics.asImageBitmap

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import java.io.File
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import chat.convert.shared.db.ConvertDatabase
import chat.convert.shared.network.convertJson
import chat.convert.shared.storage.ChatCache
import chat.convert.shared.storage.SessionStore
import chat.convert.shared.storage.StoredSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal var convertAppContext: Context? = null

actual object PlatformInfo {
    actual val platform: String = "android"
    actual val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    actual val version: String = "2.0.0"
    actual val defaultBaseUrl: String = BuildConfig.DEFAULT_API_URL
    actual val directoryUrls: List<String> = buildList {
        addAll(BuildConfig.DEFAULT_DIRECTORY_URLS.split(',').map { it.trim() }.filter { it.isNotEmpty() })
        // Debug builds can reach a dev backend through `adb reverse tcp:8080 tcp:8080`.
        if (BuildConfig.DEBUG) add("http://127.0.0.1:8080")
    }
}

private class AndroidSessionStore(context: Context) : SessionStore {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "convert_session",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun load(): StoredSession? = prefs.getString("session", null)?.let {
        runCatching { convertJson.decodeFromString(StoredSession.serializer(), it) }.getOrNull()
    }

    override fun save(session: StoredSession) {
        prefs.edit().putString("session", convertJson.encodeToString(StoredSession.serializer(), session)).apply()
    }

    override fun clear() {
        prefs.edit().remove("session").apply()
    }
}

private class AndroidMeshStorage(context: Context) : MeshStorage {
    private val prefs = EncryptedSharedPreferences.create(
        context,
        "convert_mesh",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override fun get(key: String): String? = prefs.getString(key, null)
    override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
}

@Composable
actual fun rememberPlatformServices(): PlatformServices {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        PlatformBridge.init(context)
        PlatformServices(
            sessionStore = AndroidSessionStore(context),
            cache = ChatCache(AndroidSqliteDriver(ConvertDatabase.Schema, context, "convert.db")),
            defaultBaseUrl = BuildConfig.DEFAULT_API_URL,
            meshStorage = AndroidMeshStorage(context),
        )
    }
}

@Composable
actual fun rememberFilePicker(onPicked: (PickedFile?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) { onPicked(null); return@rememberLauncherForActivityResult }
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = context.contentResolver
                    var name = "file"
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) name = cursor.getString(0) ?: name
                    }
                    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    val mime = resolver.getType(uri) ?: "application/octet-stream"
                    PickedFile(name, bytes, mime)
                }.getOrNull()
            }
            onPicked(picked)
        }
    }
    return { launcher.launch("*/*") }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun PlatformCallScreen(url: String, onEnded: () -> Unit) {
    val context = LocalContext.current
    val permissionsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    LaunchedEffect(Unit) {
        permissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA))
    }
    var webView: WebView? = remember { null }
    Box(modifier = Modifier.fillMaxSize()) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // Always load the freshest call screen: WebView otherwise may keep an older cached /call page.
                    settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    setBackgroundColor(android.graphics.Color.rgb(11, 16, 32))
                    webChromeClient = object : WebChromeClient() {
                        override fun onPermissionRequest(request: PermissionRequest) {
                            val origin = request.origin?.toString().orEmpty()
                            val trusted = origin.startsWith("https://") || origin.startsWith("http://10.0.2.2") || origin.startsWith("http://localhost") || origin.startsWith("http://127.0.0.1")
                            if (trusted) {
                                request.grant(request.resources.filter {
                                    it == PermissionRequest.RESOURCE_AUDIO_CAPTURE || it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                                }.toTypedArray())
                            } else {
                                request.deny()
                            }
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val target = request?.url?.toString().orEmpty()
                            if (target.startsWith("convert-call://ended")) {
                                onEnded()
                                return true
                            }
                            return false
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            super.onPageFinished(view, loadedUrl)
                            if (view?.title == "CONVERT_CALL_ENDED") onEnded()
                        }
                    }
                    loadUrl(url)
                    webView = this
                }
            },
        )
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webView?.stopLoading()
                webView?.loadUrl("about:blank")
                webView?.destroy()
            }
            webView = null
        }
    }
}

actual object PlatformBridge {
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        convertAppContext = context.applicationContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Convert", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Сообщения и входящие звонки Convert"
            },
        )
    }

    actual fun notify(title: String, body: String) {
        val context = appContext ?: return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(chat.convert.app.R.drawable.ic_convert_notification)
            .setColor(0xFF713BFF.toInt())
            .setColorized(false)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(System.currentTimeMillis().toInt(), notification) }
    }

    actual fun openUrl(url: String) {
        val context = appContext ?: return
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    actual fun setAutostart(enabled: Boolean): Boolean = false
    actual fun setUnreadBadge(count: Int) {}

    actual fun pushToken(): String? = appContext?.getSharedPreferences("convert_push", Context.MODE_PRIVATE)?.getString("fcm_token", null)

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
                val deadline = System.currentTimeMillis() + 1500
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
        val context = appContext ?: return@runCatching null
        val dir = java.io.File(context.cacheDir, "attachments").apply { mkdirs() }
        val safe = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120).ifBlank { "file" }
        val file = java.io.File(dir, "${java.util.UUID.randomUUID()}-$safe")
        file.writeBytes(bytes)
        file.toURI().toString()
    }.getOrNull()

    private const val CHANNEL_ID = "convert_messages"
}

actual fun decodeImageBitmap(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap? =
    runCatching { android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()

actual suspend fun loadImageBitmap(url: String): androidx.compose.ui.graphics.ImageBitmap? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    runCatching {
        val connection = java.net.URL(url).openConnection()
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("Accept", "image/*")
        connection.getInputStream().use { stream ->
            android.graphics.BitmapFactory.decodeStream(stream)?.asImageBitmap()
        }
    }.getOrNull()
}

actual class VoiceRecorder {
    private var recorder: MediaRecorder? = null
    private var output: File? = null

    actual val isRecording: Boolean get() = recorder != null

    @SuppressLint("MissingPermission")
    actual fun start(): Boolean {
        val context = convertAppContext ?: return false
        if (recorder != null) return true
        return runCatching {
            val file = File(context.cacheDir, "voice-${System.currentTimeMillis()}.m4a")
            val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(96_000)
            r.setAudioSamplingRate(44_100)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            output = file
            true
        }.getOrElse {
            runCatching { recorder?.release() }
            recorder = null
            runCatching { output?.delete() }
            output = null
            false
        }
    }

    actual fun stop(): PickedFile? {
        val r = recorder ?: return null
        val file = output
        recorder = null
        output = null
        val ok = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        if (!ok || file == null || !file.exists() || file.length() <= 0L) {
            runCatching { file?.delete() }
            return null
        }
        val bytes = runCatching { file.readBytes() }.getOrNull()
        runCatching { file.delete() }
        if (bytes == null || bytes.isEmpty()) return null
        return PickedFile("voice-${System.currentTimeMillis()}.m4a", bytes, "audio/mp4")
    }

    actual fun cancel() {
        val r = recorder
        recorder = null
        val file = output
        output = null
        runCatching { r?.stop() }
        runCatching { r?.release() }
        runCatching { file?.delete() }
    }
}

actual class AudioPlayer {
    private var player: MediaPlayer? = null
    private var currentUrl: String? = null
    val playingUrl: String? get() = currentUrl

    actual fun play(url: String, onComplete: () -> Unit) {
        if (currentUrl == url && player != null) { stop(); return }
        stop()
        runCatching {
            val mp = MediaPlayer()
            mp.setAudioStreamType(android.media.AudioManager.STREAM_MUSIC)
            mp.setDataSource(url)
            mp.setOnPreparedListener { runCatching { it.start() } }
            mp.setOnCompletionListener { completed ->
                player = null
                currentUrl = null
                runCatching { completed.release() }
                onComplete()
            }
            mp.setOnErrorListener { _, _, _ ->
                player = null
                currentUrl = null
                onComplete()
                true
            }
            mp.prepareAsync()
            player = mp
            currentUrl = url
        }.onFailure {
            player = null
            currentUrl = null
            onComplete()
        }
    }

    actual fun stop() {
        val mp = player
        player = null
        currentUrl = null
        runCatching { if (mp?.isPlaying == true) mp.stop() }
        runCatching { mp?.release() }
    }
}

@Composable
actual fun rememberPermissionRequest(permission: String, onResult: (Boolean) -> Unit): () -> Unit {
    val context = LocalContext.current
    val androidPermission = if (permission == "microphone") Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> onResult(granted) }
    return {
        if (ContextCompat.checkSelfPermission(context, androidPermission) == PackageManager.PERMISSION_GRANTED) onResult(true)
        else runCatching { launcher.launch(androidPermission) }.onFailure { onResult(false) }
    }
}

@Composable
actual fun rememberVideoNotePicker(onPicked: (PickedFile?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = pendingUri
        pendingUri = null
        if (result.resultCode != Activity.RESULT_OK || uri == null) {
            if (uri != null) runCatching { context.contentResolver.delete(uri, null, null) }
            onPicked(null)
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching {
                    val resolver = context.contentResolver
                    var mime = resolver.getType(uri) ?: "video/mp4"
                    var name = "circle-${System.currentTimeMillis()}.mp4"
                    resolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0)?.let { if (it.isNotBlank()) name = it }
                    }
                    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    runCatching { resolver.delete(uri, null, null) }
                    if (bytes.isEmpty()) null else PickedFile(name, bytes, mime)
                }.getOrNull()
            }
            onPicked(picked)
        }
    }
    return {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "circle-${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore unavailable")
            pendingUri = uri
            val intent = Intent(MediaStore.ACTION_VIDEO_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1)
                putExtra(MediaStore.EXTRA_DURATION_LIMIT, 60)
                putExtra("android.intent.extras.CAMERA_FACING", 1)
            }
            launcher.launch(intent)
        }.onFailure {
            pendingUri = null
            onPicked(null)
        }
    }
}

@Composable
actual fun rememberPhotoPicker(onPicked: (PickedFile?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = pendingUri
        pendingUri = null
        if (!ok || uri == null) { onPicked(null); return@rememberLauncherForActivityResult }
        scope.launch {
            val picked = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    if (bytes.isEmpty()) null else PickedFile("photo-${System.currentTimeMillis()}.jpg", bytes, "image/jpeg")
                }.getOrNull()
            }
            onPicked(picked)
        }
    }
    return {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "photo-${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("MediaStore unavailable")
            pendingUri = uri
            launcher.launch(uri)
        }.onFailure {
            pendingUri = null
            onPicked(null)
        }
    }
}

@Composable
actual fun rememberQrScanner(onResult: (String?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val uri = pendingUri
        pendingUri = null
        if (!ok || uri == null) { onResult(null); return@rememberLauncherForActivityResult }
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    val bmp = context.contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) }
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    if (bmp == null) return@runCatching null
                    val pixels = IntArray(bmp.width * bmp.height)
                    bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    val source = com.google.zxing.RGBLuminanceSource(bmp.width, bmp.height, pixels)
                    val bitmap = com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))
                    runCatching { com.google.zxing.qrcode.QRCodeReader().decode(bitmap).text }.getOrNull()
                }.getOrNull()
            }
            onResult(text)
        }
    }
    return {
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "qr-${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("MediaStore unavailable")
            pendingUri = uri
            launcher.launch(uri)
        }.onFailure {
            pendingUri = null
            onResult(null)
        }
    }
}

@Composable
actual fun PlatformVideoNote(url: String, modifier: Modifier) {
    val context = LocalContext.current
    var playing by remember(url) { mutableStateOf(false) }
    var player by remember(url) { mutableStateOf<ExoPlayer?>(null) }
    LaunchedEffect(playing, url) {
        if (playing && url.isNotBlank()) {
            val exo = ExoPlayer.Builder(context).build().apply {
                setMediaItem(MediaItem.fromUri(url))
                repeatMode = Player.REPEAT_MODE_ONE
                addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        playing = false
                    }
                })
                prepare()
                playWhenReady = true
            }
            player = exo
        } else {
            player?.release()
            player = null
        }
    }
    DisposableEffect(url) {
        onDispose {
            player?.release()
            player = null
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                }
            },
            update = { view -> view.player = player },
            modifier = Modifier.fillMaxSize(),
        )
        if (!playing) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.10f)).clickable(enabled = url.isNotBlank()) { playing = true },
                contentAlignment = Alignment.Center,
            ) { Text("▶", color = Color.White, fontSize = 34.sp) }
        } else {
            Box(Modifier.fillMaxSize().clickable { playing = false })
        }
    }
}

@androidx.compose.runtime.Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    androidx.activity.compose.BackHandler(enabled = enabled, onBack = onBack)
}

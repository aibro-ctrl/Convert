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
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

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

private const val LOCAL_CALL_ORIGIN = "http://127.0.0.1:47812"

private fun guessMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
    "html" -> "text/html"
    "js", "mjs" -> "text/javascript"
    "css" -> "text/css"
    "svg" -> "image/svg+xml"
    "json" -> "application/json"
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "ico" -> "image/x-icon"
    "woff2" -> "font/woff2"
    "woff" -> "font/woff"
    else -> "application/octet-stream"
}

/** Proxies the local loopback call page and its static assets from the real Convert server. */
private fun proxyCallAsset(remoteBase: String, uri: android.net.Uri): android.webkit.WebResourceResponse? {
    if (uri.host != "127.0.0.1" || uri.port != 47812) return null
    var path = uri.encodedPath.orEmpty().ifBlank { "/" }
    if (path == "/call" || path == "/call/") path = "/"
    val query = uri.encodedQuery?.let { "?$it" } ?: ""
    val target = runCatching { java.net.URL(remoteBase.trimEnd('/') + path + query) }.getOrNull()
        ?: return android.webkit.WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
    return runCatching {
        val conn = target.openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "*/*")
        val code = conn.responseCode
        val contentType = conn.contentType?.substringBefore(';')?.trim().orEmpty().ifBlank { guessMime(path) }
        val message = conn.responseMessage ?: if (code in 200..299) "OK" else "Error"
        val headers = mapOf("Cache-Control" to "no-store")
        if (code in 200..299) {
            android.webkit.WebResourceResponse(contentType, "utf-8", code, message, headers, conn.inputStream)
        } else {
            val err = conn.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0))
            android.webkit.WebResourceResponse(contentType, "utf-8", code, message, headers, err)
        }
    }.getOrElse {
        android.webkit.WebResourceResponse("text/plain", "utf-8", 502, "Bad Gateway", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
    }
}

private class LocalWebSocketProxy(private val targetHost: String, private val targetPort: Int) {
    private val server = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
    val port: Int = server.localPort
    @Volatile private var running = true
    private val thread = Thread {
        while (running) {
            val client = runCatching { server.accept() }.getOrNull() ?: continue
            Thread {
                val remote = runCatching {
                    java.net.Socket().apply {
                        connect(java.net.InetSocketAddress(targetHost, targetPort), 12000)
                        tcpNoDelay = true
                    }
                }.getOrNull()
                if (remote == null) { runCatching { client.close() }; return@Thread }
                val up = Thread { pipe(client, remote, stripOrigin = true) }.apply { isDaemon = true; start() }
                pipe(remote, client, stripOrigin = false)
                runCatching { up.interrupt() }
                runCatching { client.close() }
                runCatching { remote.close() }
            }.apply { isDaemon = true; start() }
        }
    }.apply { isDaemon = true; name = "convert-call-ws"; start() }

    private fun pipe(from: java.net.Socket, to: java.net.Socket, stripOrigin: Boolean) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buffer = ByteArray(16 * 1024)
            if (stripOrigin) {
                // The WebView sends Origin http://127.0.0.1:<port>, which the server CORS guard rejects.
                // Strip it from the HTTP upgrade request before forwarding; WebSocket frames stay intact.
                val header = java.io.ByteArrayOutputStream()
                while (running && header.size() < 64 * 1024) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    header.write(buffer, 0, read)
                    val bytes = header.toByteArray()
                    val marker = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    var end = -1
                    for (i in 0..(bytes.size - marker.size)) {
                        var ok = true
                        for (j in marker.indices) if (bytes[i + j] != marker[j]) { ok = false; break }
                        if (ok) { end = i + marker.size; break }
                    }
                    if (end >= 0) {
                        val headText = String(bytes, 0, end, Charsets.UTF_8)
                        val cleaned = Regex("(?im)^Origin:[^\r\n]*\r?\n").replace(headText, "")
                        output.write(cleaned.toByteArray(Charsets.UTF_8))
                        if (end < bytes.size) output.write(bytes, end, bytes.size - end)
                        output.flush()
                        break
                    }
                }
            }
            while (running) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
                output.flush()
            }
        } catch (_: Exception) {
        }
    }

    fun close() {
        running = false
        runCatching { server.close() }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
actual fun PlatformCallScreen(url: String, onEnded: () -> Unit) {
    val context = LocalContext.current
    val initiallyGranted = remember {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    var permissionsReady by remember { mutableStateOf(initiallyGranted) }
    val permissionsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsReady = true
    }
    LaunchedEffect(Unit) {
        if (!initiallyGranted) {
            permissionsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA))
        }
    }
    val hash = remember(url) { url.indexOf('#').let { if (it >= 0) url.substring(it) else "" } }
    val remoteBase = remember(url) {
        val fragment = url.substringAfter('#', "")
        runCatching { android.net.Uri.parse("http://localhost/?$fragment").getQueryParameter("api") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: BuildConfig.DEFAULT_API_URL
    }
    // Loopback HTTP is a trustworthy origin for Chromium, so WebRTC getUserMedia works even when the server is plain HTTP.
    val wsProxy = remember(remoteBase) {
        val uri = runCatching { android.net.Uri.parse(remoteBase) }.getOrNull()
        val host = uri?.host
        val port = when {
            uri?.port != null && uri.port > 0 -> uri.port
            uri?.scheme == "https" -> 443
            else -> 80
        }
        if (host.isNullOrBlank()) null else runCatching { LocalWebSocketProxy(host, port) }.getOrNull()
    }
    val localWs = wsProxy?.let { "ws://127.0.0.1:${it.port}" }
    val localHash = remember(hash, localWs) {
        if (localWs == null) hash
        else hash.replace(Regex("([#&]ws=)[^&]*"), "$1${android.net.Uri.encode(localWs)}")
    }
    val localUrl = remember(localHash) { "$LOCAL_CALL_ORIGIN/call$localHash" }
    val callId = remember(url) {
        runCatching { android.net.Uri.parse("http://localhost/?${url.substringAfter('#', "")}").getQueryParameter("callId") }.getOrNull().orEmpty()
    }
    var webView by remember { mutableStateOf<WebView?>(null) }
    DisposableEffect(wsProxy) {
        onDispose { wsProxy?.close() }
    }
    Box(modifier = Modifier.fillMaxSize()) {
        if (permissionsReady) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        setBackgroundColor(android.graphics.Color.rgb(11, 16, 32))
                        addJavascriptInterface(object {
                            @android.webkit.JavascriptInterface
                            fun end() { post { onEnded() } }

                            @android.webkit.JavascriptInterface
                            fun ended() { post { onEnded() } }

                            @android.webkit.JavascriptInterface
                            fun takeSignals(): String = PlatformBridge.takeCallSignals(callId)
                        }, "ConvertCall")
                        webChromeClient = object : WebChromeClient() {
                            override fun onPermissionRequest(request: PermissionRequest) {
                                val origin = request.origin?.toString().orEmpty()
                                val configuredOrigin = runCatching { java.net.URI(BuildConfig.DEFAULT_API_URL).let { "${it.scheme}://${it.authority}" } }.getOrDefault("")
                                val trusted = origin.startsWith(LOCAL_CALL_ORIGIN) || origin.startsWith("https://") ||
                                    origin.startsWith("http://10.0.2.2") || origin.startsWith("http://localhost") ||
                                    origin.startsWith("http://127.0.0.1") || (configuredOrigin.isNotEmpty() && origin.startsWith(configuredOrigin))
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
                            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): android.webkit.WebResourceResponse? {
                                val uri = request?.url ?: return null
                                if (uri.host == "127.0.0.1" && uri.port == 47812) return proxyCallAsset(remoteBase, uri)
                                return super.shouldInterceptRequest(view, request)
                            }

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
                        loadUrl(localUrl)
                        webView = this
                    }
                },
            )
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching {
                webView?.stopLoading()
                webView?.loadUrl("about:blank")
                webView?.removeJavascriptInterface("ConvertCall")
                webView?.destroy()
            }
            webView = null
        }
    }
}

actual object PlatformBridge {
    private var appContext: Context? = null
    private var ringtonePlayer: MediaPlayer? = null
    private val callSignalQueues = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<String>>()

    private const val CHANNEL_ID = "convert_messages_v2"
    private const val CALL_CHANNEL_ID = "convert_calls_v2"
    private const val CALL_NOTIFICATION_ID = 77012

    fun init(context: Context) {
        appContext = context.applicationContext
        convertAppContext = context.applicationContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val messageSound = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
        val callSound = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE)
            ?: android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
        val messageAttrs = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val callAttrs = android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Сообщения Конверт", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Сообщения, упоминания и реакции Конверт"
                setSound(messageSound, messageAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 220, 120, 220)
                enableLights(true)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(CALL_CHANNEL_ID, "Звонки Конверт", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Входящие звонки Конверт"
                setSound(callSound, callAttrs)
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 600, 400, 600, 400)
                enableLights(true)
            },
        )
        // Remove legacy silent channels from earlier builds so users don't keep the old settings.
        runCatching { manager.deleteNotificationChannel("convert_messages") }
        runCatching { manager.deleteNotificationChannel("convert_calls") }
    }

    actual fun notify(title: String, body: String) {
        val context = appContext ?: return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val pending = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val isCall = title.contains("звонок", ignoreCase = true) || title.contains("звонка", ignoreCase = true)
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (isCall) {
            val callSound = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE)
                ?: android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
            val attrs = android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            manager.createNotificationChannel(
                NotificationChannel(CALL_CHANNEL_ID, "Звонки Конверт", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Входящие звонки Конверт"
                    setSound(callSound, attrs)
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 600, 400, 600, 400)
                    enableLights(true)
                },
            )
        }
        val builder = NotificationCompat.Builder(context, if (isCall) CALL_CHANNEL_ID else CHANNEL_ID)
            .setSmallIcon(chat.convert.app.R.drawable.ic_convert_notification)
            .setColor(0xFF713BFF.toInt())
            .setColorized(false)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (isCall) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_HIGH)
            .setCategory(if (isCall) NotificationCompat.CATEGORY_CALL else NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setOnlyAlertOnce(isCall)
        if (isCall) {
            builder.setFullScreenIntent(pending, true).setOngoing(true)
            startRingtone()
        }
        val notification = builder.build()
        runCatching { NotificationManagerCompat.from(context).notify(if (isCall) CALL_NOTIFICATION_ID else System.currentTimeMillis().toInt(), notification) }
    }

    actual fun startRingtone() {
        if (ringtonePlayer != null) return
        val context = appContext ?: return
        runCatching {
            val uri = android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_RINGTONE)
                ?: android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
            val player = MediaPlayer()
            player.setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            player.setDataSource(context, uri)
            player.isLooping = true
            player.prepare()
            player.start()
            ringtonePlayer = player
        }
    }

    actual fun stopRingtone() {
        runCatching {
            ringtonePlayer?.let { if (it.isPlaying) it.stop(); it.release() }
        }
        ringtonePlayer = null
    }

    actual fun cancelCallNotifications() {
        val context = appContext ?: return
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { manager.cancel(CALL_NOTIFICATION_ID) }
        // Also clear anything posted by the legacy/FCM call channels or older app versions.
        runCatching {
            manager.activeNotifications.forEach { entry ->
                val channel = entry.notification.channelId
                if (channel == CALL_CHANNEL_ID || channel == "convert_calls") {
                    manager.cancel(entry.key, entry.id)
                }
            }
        }
    }

    actual fun queueCallSignal(callId: String, fromUserId: String, dataJson: String) {
        if (callId.isBlank() || fromUserId.isBlank()) return
        val queue = callSignalQueues.computeIfAbsent(callId) { java.util.concurrent.ConcurrentLinkedQueue() }
        runCatching {
            val entry = org.json.JSONObject().put("fromUserId", fromUserId).put("dataJson", dataJson)
            queue.add(entry.toString())
            while (queue.size > 160) queue.poll()
        }
    }

    actual fun takeCallSignals(callId: String): String {
        val queue = callSignalQueues[callId] ?: return "[]"
        val result = org.json.JSONArray()
        while (true) {
            val item = queue.poll() ?: break
            runCatching { result.put(org.json.JSONObject(item)) }
        }
        return result.toString()
    }

    actual fun clearCallSignals(callId: String) {
        if (callId.isNotBlank()) callSignalQueues.remove(callId)
    }

    actual fun openUrl(url: String) {
        val context = appContext ?: return
        val resolved = chat.convert.shared.network.MediaUrlResolver.resolve(url) ?: url
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(resolved)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    actual fun copyToClipboard(text: String): Boolean = runCatching {
        val context = appContext ?: return@runCatching false
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText("Конверт", text))
        true
    }.getOrDefault(false)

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

}

/** Decodes an image and applies its EXIF orientation so photos are never shown sideways. */
internal fun decodeOrientedBitmap(bytes: ByteArray): Bitmap? = runCatching {
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
    val orientation = runCatching {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    if (orientation == ExifInterface.ORIENTATION_NORMAL || orientation == ExifInterface.ORIENTATION_UNDEFINED) return@runCatching bitmap
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
        else -> return@runCatching bitmap
    }
    runCatching { Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true) }.getOrNull() ?: bitmap
}.getOrNull()

actual fun decodeImageBitmap(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap? =
    decodeOrientedBitmap(bytes)?.asImageBitmap()

actual fun encodeQrBitmap(text: String, size: Int): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
    val hints = mapOf(
        com.google.zxing.EncodeHintType.MARGIN to 1,
        com.google.zxing.EncodeHintType.CHARACTER_SET to "UTF-8",
    )
    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size, hints)
    val bitmap = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
    for (y in 0 until matrix.height) {
        for (x in 0 until matrix.width) {
            bitmap.setPixel(x, y, if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
        }
    }
    bitmap.asImageBitmap()
}.getOrNull()

actual suspend fun loadImageBitmap(url: String): androidx.compose.ui.graphics.ImageBitmap? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    runCatching {
        val resolved = chat.convert.shared.network.MediaUrlResolver.resolve(url) ?: url
        val connection = java.net.URL(resolved).openConnection()
        connection.connectTimeout = 8000
        connection.readTimeout = 8000
        connection.setRequestProperty("Accept", "image/*")
        val bytes = connection.getInputStream().use { it.readBytes() }
        decodeOrientedBitmap(bytes)?.asImageBitmap()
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
            mp.setDataSource(chat.convert.shared.network.MediaUrlResolver.resolve(url) ?: url)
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
    var scanning by remember { mutableStateOf(false) }
    val requestPermission = rememberPermissionRequest("camera") { granted ->
        if (granted) scanning = true
        else Toast.makeText(context, "Разрешите доступ к камере, чтобы сканировать QR-код", Toast.LENGTH_LONG).show()
    }
    if (scanning) {
        QrScannerDialog(
            onResult = { value -> scanning = false; onResult(value) },
            onCancel = { scanning = false; onResult(null) },
        )
    }
    return {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            scanning = true
        } else {
            requestPermission()
        }
    }
}

@Composable
private fun QrScannerDialog(onResult: (String?) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val finished = remember { AtomicBoolean(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var boundProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { boundProvider?.unbindAll() }
            executor.shutdown()
        }
    }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    val previewView = PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                    }
                    val providerFuture = ProcessCameraProvider.getInstance(ctx)
                    providerFuture.addListener({
                        runCatching {
                            val provider = providerFuture.get()
                            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(executor) { imageProxy ->
                                try {
                                    if (!finished.get()) {
                                        val text = decodeQrFromImageProxy(imageProxy)
                                        if (!text.isNullOrBlank() && finished.compareAndSet(false, true)) {
                                            previewView.post { onResult(text) }
                                        }
                                    }
                                } finally {
                                    imageProxy.close()
                                }
                            }
                            provider.unbindAll()
                            runCatching {
                                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                            }.recoverCatching {
                                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
                            }.getOrThrow()
                            boundProvider = provider
                        }.onFailure { failure ->
                            previewView.post { error = "Не удалось открыть камеру: ${failure.message ?: "ошибка"}" }
                        }
                    }, ContextCompat.getMainExecutor(ctx))
                    previewView
                },
            )
            Box(
                Modifier.align(Alignment.Center).size(250.dp).border(3.dp, Color.White, RoundedCornerShape(18.dp)),
            )
            Text(
                "Наведите камеру на QR-код",
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 56.dp),
            )
            TextButton(onClick = onCancel, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 44.dp)) {
                Text("Отмена", color = Color.White, fontSize = 16.sp)
            }
            error?.let { message ->
                Text(
                    message,
                    color = Color(0xFFFF6B6B),
                    fontSize = 14.sp,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                )
            }
        }
    }
}

private data class RotatedLuma(val data: ByteArray, val width: Int, val height: Int)

private fun rotateLuma(input: ByteArray, width: Int, height: Int, degrees: Int): RotatedLuma {
    return when (((degrees % 360) + 360) % 360) {
        90 -> {
            val out = ByteArray(width * height)
            for (y in 0 until height) for (x in 0 until width) out[x * height + (height - 1 - y)] = input[y * width + x]
            RotatedLuma(out, height, width)
        }
        180 -> {
            val out = ByteArray(width * height)
            for (y in 0 until height) for (x in 0 until width) out[(height - 1 - y) * width + (width - 1 - x)] = input[y * width + x]
            RotatedLuma(out, width, height)
        }
        270 -> {
            val out = ByteArray(width * height)
            for (y in 0 until height) for (x in 0 until width) out[(width - 1 - x) * height + y] = input[y * width + x]
            RotatedLuma(out, height, width)
        }
        else -> RotatedLuma(input, width, height)
    }
}

private fun decodeQrFromImageProxy(image: ImageProxy): String? {
    val plane = image.planes.firstOrNull() ?: return null
    val width = image.width
    val height = image.height
    if (width <= 0 || height <= 0) return null
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val luma = ByteArray(width * height)
    val row = ByteArray(rowStride)
    for (y in 0 until height) {
        buffer.position(y * rowStride)
        val toRead = minOf(rowStride, buffer.remaining())
        buffer.get(row, 0, toRead)
        System.arraycopy(row, 0, luma, y * width, width)
    }
    val rotated = rotateLuma(luma, width, height, image.imageInfo.rotationDegrees)
    val source = PlanarYUVLuminanceSource(rotated.data, rotated.width, rotated.height, 0, 0, rotated.width, rotated.height, false)
    val reader = QRCodeReader()
    val normal = runCatching {
        reader.decode(BinaryBitmap(HybridBinarizer(source))).text
    }.getOrNull()
    if (!normal.isNullOrBlank()) return normal
    return runCatching {
        reader.decode(BinaryBitmap(HybridBinarizer(source.invert()))).text
    }.getOrNull()
}

@Composable
actual fun rememberAvatarPicker(onPicked: (PickedFile?) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cropBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) { onPicked(null); return@rememberLauncherForActivityResult }
        scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
                    decodeOrientedBitmap(bytes)
                }.getOrNull()
            }
            if (decoded == null) onPicked(null) else cropBitmap = decoded
        }
    }
    cropBitmap?.let { bitmap ->
        AvatarCropDialog(
            bitmap = bitmap,
            onCancel = { cropBitmap = null; onPicked(null) },
            onDone = { bytes ->
                cropBitmap = null
                if (bytes == null) onPicked(null)
                else onPicked(PickedFile("avatar-${System.currentTimeMillis()}.jpg", bytes, "image/jpeg"))
            },
        )
    }
    return { launcher.launch("image/*") }
}

@Composable
private fun AvatarCropDialog(bitmap: Bitmap, onCancel: () -> Unit, onDone: (ByteArray?) -> Unit) {
    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    var zoom by remember(bitmap) { mutableStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(0f) }
    val bw = bitmap.width.toFloat()
    val bh = bitmap.height.toFloat()
    fun clampOffset(candidate: Offset, nextZoom: Float): Offset {
        if (viewport <= 0f) return candidate
        val baseScale = max(viewport / bw, viewport / bh)
        val total = baseScale * nextZoom
        val maxX = ((bw * total - viewport) / 2f).coerceAtLeast(0f)
        val maxY = ((bh * total - viewport) / 2f).coerceAtLeast(0f)
        return Offset(candidate.x.coerceIn(-maxX, maxX), candidate.y.coerceIn(-maxY, maxY))
    }
    Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = Color(0xFF11131C), modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("Фото профиля", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Text("Перетащите фото и масштабируйте двумя пальцами", color = Color(0xFF9BA2B7), fontSize = 13.sp)
                Spacer(Modifier.height(18.dp))
                Box(
                    modifier = Modifier.size(300.dp).clip(CircleShape).background(Color.Black)
                        .onSizeChanged { viewport = it.width.toFloat() }
                        .pointerInput(bitmap) {
                            detectTransformGestures { _, pan, zoomChange, _ ->
                                val nextZoom = (zoom * zoomChange).coerceIn(1f, 4f)
                                zoom = nextZoom
                                offset = clampOffset(offset + pan, nextZoom)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (viewport > 0f) {
                        Image(
                            bitmap = imageBitmap,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize().graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = offset.x
                                translationY = offset.y
                            },
                        )
                    }
                }
                Spacer(Modifier.height(20.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("Отмена") }
                    Button(
                        onClick = { onDone(cropAvatarBitmap(bitmap, offset, zoom, viewport)) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Готово") }
                }
            }
        }
    }
}

private fun cropAvatarBitmap(bitmap: Bitmap, offset: Offset, zoom: Float, viewport: Float): ByteArray? = runCatching {
    if (viewport <= 0f) return@runCatching null
    val bw = bitmap.width.toFloat()
    val bh = bitmap.height.toFloat()
    val baseScale = max(viewport / bw, viewport / bh)
    val total = baseScale * zoom
    val cropSize = (viewport / total).roundToInt().coerceAtLeast(1).coerceAtMost(minOf(bitmap.width, bitmap.height))
    val centerX = bw / 2f - offset.x / total
    val centerY = bh / 2f - offset.y / total
    val left = (centerX - cropSize / 2f).roundToInt().coerceIn(0, (bitmap.width - cropSize).coerceAtLeast(0))
    val top = (centerY - cropSize / 2f).roundToInt().coerceIn(0, (bitmap.height - cropSize).coerceAtLeast(0))
    val out = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    canvas.drawBitmap(bitmap, Rect(left, top, left + cropSize, top + cropSize), Rect(0, 0, 512, 512), paint)
    val stream = ByteArrayOutputStream()
    out.compress(Bitmap.CompressFormat.JPEG, 90, stream)
    out.recycle()
    stream.toByteArray()
}.getOrNull()

@Composable
actual fun PlatformVideoNote(url: String, modifier: Modifier) {
    val context = LocalContext.current
    val playUrl = remember(url) { chat.convert.shared.network.MediaUrlResolver.resolve(url) ?: url }
    var playing by remember(playUrl) { mutableStateOf(false) }
    var failed by remember(playUrl) { mutableStateOf(false) }
    var player by remember(playUrl) { mutableStateOf<ExoPlayer?>(null) }
    DisposableEffect(playUrl) {
        val exo = if (playUrl.isNotBlank()) ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(playUrl))
            repeatMode = Player.REPEAT_MODE_ONE
            volume = 0f
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    playing = false
                    failed = true
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        playing = false
                        seekTo(0)
                    }
                }
            })
            // Prepared but paused: the first decoded frame is the preview (no black shutter/play tile).
            prepare()
            playWhenReady = false
        } else null
        player = exo
        onDispose {
            exo?.release()
            player = null
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
                    setKeepContentOnPlayerReset(true)
                }
            },
            update = { view -> view.player = player },
            modifier = Modifier.fillMaxSize().clickable(enabled = playUrl.isNotBlank() && !failed) {
                val exo = player ?: return@clickable
                if (exo.isPlaying) {
                    exo.pause()
                    playing = false
                } else {
                    if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
                    exo.play()
                    playing = true
                }
            },
        )
        if (!playing && !failed) {
            Box(
                Modifier.size(42.dp).clip(androidx.compose.foundation.shape.CircleShape).background(Color.Black.copy(alpha = 0.38f)),
                contentAlignment = Alignment.Center,
            ) { Text("▶", color = Color.White, fontSize = 20.sp) }
        }
        if (failed) Text("Не удалось воспроизвести", color = Color.White, fontSize = 12.sp)
    }
}

@androidx.compose.runtime.Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) {
    androidx.activity.compose.BackHandler(enabled = enabled, onBack = onBack)
}

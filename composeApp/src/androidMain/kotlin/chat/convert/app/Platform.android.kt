package chat.convert.app

import androidx.compose.ui.graphics.asImageBitmap

import android.Manifest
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

actual object PlatformInfo {
    actual val platform: String = "android"
    actual val deviceName: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    actual val version: String = "2.0.0"
    actual val defaultBaseUrl: String = BuildConfig.DEFAULT_API_URL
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

@Composable
actual fun rememberPlatformServices(): PlatformServices {
    val context = LocalContext.current.applicationContext
    return remember(context) {
        PlatformBridge.init(context)
        PlatformServices(
            sessionStore = AndroidSessionStore(context),
            cache = ChatCache(AndroidSqliteDriver(ConvertDatabase.Schema, context, "convert.db")),
            defaultBaseUrl = BuildConfig.DEFAULT_API_URL,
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
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    setBackgroundColor(android.graphics.Color.rgb(11, 16, 32))
                    webChromeClient = object : WebChromeClient() {
                        override fun onPermissionRequest(request: PermissionRequest) {
                            val origin = request.origin?.toString().orEmpty()
                            val trusted = origin.startsWith("https://") || origin.startsWith("http://10.0.2.2") || origin.startsWith("http://localhost")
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
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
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

    private const val CHANNEL_ID = "convert_messages"
}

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

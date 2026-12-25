package chat.convert.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import chat.convert.shared.model.*
import chat.convert.shared.network.ConvertApi
import chat.convert.shared.network.TotpSetupResponse
import chat.convert.shared.network.RealtimeClient
import chat.convert.shared.network.createPlatformHttpClient
import chat.convert.shared.validation.Validation
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.time.TimeSource
import kotlin.math.roundToInt
import org.koin.dsl.module

private enum class MainTab(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Chats("Чаты", Icons.Default.Chat),
    Contacts("Контакты", Icons.Default.Contacts),
    Notifications("События", Icons.Default.Notifications),
    Calls("Звонки", Icons.Default.Call),
    Settings("Настройки", Icons.Default.Settings),
}

@Composable
fun App() {
    val services = rememberPlatformServices()
    // A local Koin application (not the global startKoin context) is used on purpose:
    // Android can recreate the Activity while the process keeps running, and a second global
    // startKoin would crash with KoinApplicationAlreadyStartedException.
    val koinApplication = remember {
        val scope = kotlinx.coroutines.CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val appModule = module {
            single { createPlatformHttpClient() }
            single { ConvertApi(get(), services.defaultBaseUrl, services.sessionStore) }
            single { RealtimeClient(get(), get()) }
            single { services.meshStorage }
            single { AppController(get(), get(), services.cache, get(), scope, get()) }
        }
        org.koin.dsl.koinApplication { modules(appModule) }
    }
    val koin = koinApplication.koin
    val controller: AppController = remember(koin) { koin.get() }
    DisposableEffect(controller) {
        controller.bootstrap()
        onDispose {
            runCatching { controller.close() }
            runCatching { koinApplication.close() }
        }
    }
    val settings by controller.settings.collectAsState()
    ConvertTheme(themeSetting = settings.theme) { AppContent(controller) }
}

@Composable
private fun AppContent(controller: AppController) {
    val auth by controller.auth.collectAsState()
    var appUpdate by remember { mutableStateOf<AppUpdateInfo?>(null) }
    var updateDismissed by remember { mutableStateOf(false) }
    LaunchedEffect(controller) {
        while (true) {
            val info = runCatching { controller.api.appUpdates() }.getOrNull()
            val candidate = if (PlatformInfo.platform == "android") info?.android else info?.desktop
            if (candidate != null && candidate.url.isNotBlank() && isNewerVersion(candidate.version, PlatformInfo.version)) {
                appUpdate = candidate
            }
            delay(6 * 60 * 60 * 1000L)
        }
    }
    Box(
        Modifier.fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        when (val state = auth) {
            AuthState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            AuthState.LoggedOut -> AuthScreen(controller)
            is AuthState.LoggedIn -> {
                MainScreen(controller, state.user)
                val activeCall by controller.activeCall.collectAsState()
                val incoming by controller.incomingCalls.collectAsState()
                val backupPrompt by controller.keyBackupPrompt.collectAsState()
                val call = activeCall
                if (call != null) {
                    ActiveCallOverlay(controller, call)
                } else {
                    incoming.firstOrNull()?.let { IncomingCallDialog(controller, it) }
                    if (backupPrompt) KeyBackupPasswordDialog(controller)
                }
            }
        }
        val update = appUpdate
        if (update != null && !updateDismissed) {
            AlertDialog(
                onDismissRequest = { updateDismissed = true },
                title = { Text("Доступно обновление ${update.version}") },
                text = {
                    Text(
                        "Текущая версия: ${PlatformInfo.version}. " +
                            (update.notes.ifBlank { "Установите новую версию приложения, чтобы получить все изменения." })
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        runCatching { PlatformBridge.openUrl(update.url) }
                        updateDismissed = true
                    }) { Text("Скачать обновление") }
                },
                dismissButton = { TextButton(onClick = { updateDismissed = true }) { Text("Позже") } },
            )
        }
    }
}

private fun isNewerVersion(candidate: String, current: String): Boolean {
    fun parts(v: String) = v.trim().removePrefix("v").split('.', '-', ' ').mapNotNull { it.toIntOrNull() }
    val a = parts(candidate)
    val b = parts(current)
    if (a.isEmpty()) return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

private enum class AuthMode { Login, Register, Recover, Reset }

private fun passwordScore(value: String): Pair<Int, String> {
    var score = 0
    if (value.length >= 8) score++
    if (value.length >= 12) score++
    if (value.any { it.isUpperCase() } && value.any { it.isLowerCase() }) score++
    if (value.any { it.isDigit() } && value.any { !it.isLetterOrDigit() }) score++
    if (value.isNotEmpty() && value.length < 8) score = minOf(score, 1)
    val labels = listOf("Слишком короткий", "Слабый", "Средний", "Хороший", "Отличный")
    return score.coerceIn(0, 4) to labels[score.coerceIn(0, 4)]
}

@Composable
private fun AuthTabs(mode: AuthMode, onSelect: (AuthMode) -> Unit) {
    val colors = convertColors
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(colors.surfaceAlt).padding(5.dp)) {
        listOf(AuthMode.Login to "Вход", AuthMode.Register to "Регистрация").forEach { (item, label) ->
            val active = mode == item
            Box(
                Modifier.weight(1f).height(44.dp).clip(RoundedCornerShape(14.dp))
                    .then(if (active) Modifier.background(Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))) else Modifier)
                    .clickable { onSelect(item) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = if (active) colors.onAccent else colors.textSecondary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun AuthField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    leadingText: String? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    isPassword: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    error: String? = null,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = convertColors
    var visible by remember { mutableStateOf(false) }
    Column(modifier) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = true,
            enabled = enabled,
            isError = error != null,
            visualTransformation = if (isPassword && !visible) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (isPassword) KeyboardType.Password else keyboardType),
            leadingIcon = leadingIcon ?: leadingText?.let { text -> { Text(text, color = colors.textTertiary, fontWeight = FontWeight.Bold) } },
            trailingIcon = trailing ?: if (isPassword) {
                {
                    TextButton(onClick = { visible = !visible }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text(if (visible) "Скрыть" else "Показать", fontSize = 11.sp, color = colors.accent, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else null,
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = colors.accent,
                unfocusedBorderColor = colors.border,
                disabledBorderColor = colors.border,
                errorBorderColor = colors.danger,
                focusedContainerColor = colors.surfaceAlt,
                unfocusedContainerColor = colors.surfaceAlt,
                disabledContainerColor = colors.surfaceAlt,
                errorContainerColor = colors.surfaceAlt,
                focusedLabelColor = colors.accent,
                unfocusedLabelColor = colors.textSecondary,
                focusedTextColor = colors.textPrimary,
                unfocusedTextColor = colors.textPrimary,
                disabledTextColor = colors.textSecondary,
                cursorColor = colors.accent,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        if (error != null) {
            Text(error, color = colors.danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 6.dp, top = 3.dp))
        }
    }
}

@Composable
private fun PasswordStrength(score: Int) {
    val colors = convertColors
    val (_, label) = passwordScore(if (score == 0) "" else "x".repeat(if (score >= 3) 12 else if (score == 2) 8 else 6))
    val color = when (score) { 1 -> colors.danger; 2 -> Color(0xFFF0A23C); 3 -> Color(0xFF57B8FF); 4 -> colors.success; else -> colors.surfaceHigh }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        repeat(4) { index ->
            Box(Modifier.weight(1f).height(4.dp).clip(RoundedCornerShape(4.dp)).background(if (index < score) color else colors.surfaceHigh))
        }
        Spacer(Modifier.width(4.dp))
        Text(if (score == 0) "Минимум 8 символов" else label, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
    }
}

@Composable
private fun AuthBanner(text: String) {
    val colors = convertColors
    Surface(
        color = colors.danger.copy(alpha = 0.12f),
        shape = RoundedCornerShape(14.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.danger.copy(alpha = 0.3f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Warning, null, tint = colors.danger, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, color = colors.danger, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun AuthScreen(controller: AppController) {
    var mode by remember { mutableStateOf(AuthMode.Login) }
    var identifier by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var terms by remember { mutableStateOf(false) }
    var touched by remember { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var sentEmail by remember { mutableStateOf<String?>(null) }
    var recoverSent by remember { mutableStateOf(false) }
    var totpCode by remember { mutableStateOf("") }
    var qrMode by remember { mutableStateOf(false) }
    var resetToken by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var newPasswordConfirm by remember { mutableStateOf("") }
    var resetDone by remember { mutableStateOf(false) }
    var usernameState by remember { mutableStateOf("idle") }
    var showServer by remember { mutableStateOf(false) }
    var showServerAdvanced by remember { mutableStateOf(false) }
    var serverInput by remember { mutableStateOf(controller.serverUrl.value) }
    val loading by controller.authLoading.collectAsState()
    val mesh by controller.mesh.collectAsState()
    var directoryInput by remember { mutableStateOf(mesh.customDirectoryUrl.orEmpty()) }
    LaunchedEffect(mesh.customDirectoryUrl) { directoryInput = mesh.customDirectoryUrl.orEmpty() }
    val error by controller.authError.collectAsState()
    val totpRequired by controller.totpRequired.collectAsState()
    val qrLoginState by controller.qrLogin.collectAsState()
    val colors = convertColors
    val usernameRegex = remember { Regex("^[A-Za-z0-9_.-]{3,32}$") }
    val emailValid = remember(email) { Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(email.trim()) }
    val (pwScore, _) = passwordScore(password)
    val authScroll = rememberScrollState()
    val authScope = rememberCoroutineScope()

    LaunchedEffect(showServer, showServerAdvanced) {
        if (showServer) {
            delay(180)
            authScroll.animateScrollTo(authScroll.maxValue)
        }
    }

    LaunchedEffect(username) {
        val value = username.trim()
        if (value.isEmpty()) { usernameState = "idle"; return@LaunchedEffect }
        if (!usernameRegex.matches(value)) { usernameState = "invalid"; return@LaunchedEffect }
        usernameState = "checking"
        delay(420)
        controller.checkUsername(value) { available, valid ->
            usernameState = if (!valid) "invalid" else if (available) "available" else "taken"
        }
    }
    LaunchedEffect(mode) {
        localError = null
        controller.clearAuthError()
        recoverSent = false
        resetDone = false
        if (mode != AuthMode.Login) {
            qrMode = false
            controller.cancelQrLogin()
        }
    }
    DisposableEffect(Unit) {
        onDispose { controller.cancelQrLogin() }
    }

    Box(Modifier.fillMaxSize().background(colors.canvas)) {
        // Soft brand glows behind the card (same purple → blue identity as the web login screen).
        Box(
            Modifier.size(320.dp).align(Alignment.TopStart).offset(x = (-140).dp, y = (-150).dp).clip(CircleShape)
                .background(Brush.radialGradient(listOf(colors.gradientStart.copy(alpha = 0.30f), Color.Transparent))),
        )
        Box(
            Modifier.size(320.dp).align(Alignment.BottomEnd).offset(x = 130.dp, y = 150.dp).clip(CircleShape)
                .background(Brush.radialGradient(listOf(colors.accent2.copy(alpha = 0.26f), Color.Transparent))),
        )

        Column(
            Modifier.fillMaxSize().verticalScroll(authScroll).padding(horizontal = 20.dp).padding(top = 24.dp, bottom = 120.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(8.dp))
            ConvertLogo(84)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text("Конверт", style = MaterialTheme.typography.headlineLarge, color = colors.textPrimary)
                Spacer(Modifier.width(7.dp))
                Text("Messenger", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Light, color = colors.textSecondary, modifier = Modifier.padding(bottom = 2.dp))
            }
            Text(
                "Общайтесь. Звоните. Будьте ближе.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp, bottom = 18.dp),
            )

            Surface(
                shape = RoundedCornerShape(28.dp),
                color = colors.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                shadowElevation = 10.dp,
                modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
            ) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val banner = localError ?: error
                    if (sentEmail != null) {
                        // Email confirmation screen shown when the Supabase project requires email verification.
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(76.dp).clip(RoundedCornerShape(26.dp)).background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))), contentAlignment = Alignment.Center) {
                                Icon(Icons.Default.Email, null, tint = colors.onAccent, modifier = Modifier.size(34.dp))
                            }
                            Spacer(Modifier.height(16.dp))
                            Text("Подтвердите email", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "Аккаунт создан. Мы отправили письмо с подтверждением на ${sentEmail}. Перейдите по ссылке из письма, затем войдите.",
                                style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            GradientButton("Перейти ко входу", onClick = {
                                identifier = email
                                password = ""
                                sentEmail = null
                                mode = AuthMode.Login
                            }, modifier = Modifier.fillMaxWidth())
                        }
                    } else {
                        if (mode != AuthMode.Recover && mode != AuthMode.Reset) {
                            AuthTabs(mode) { selected ->
                                mode = selected
                                localError = null
                                touched = false
                            }
                        }
                        if (banner != null) AuthBanner(banner)

                        when (mode) {
                            AuthMode.Login -> {
                                if (qrMode) {
                                    Text("Вход по QR-коду", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                                    Text("Откройте Конверт на телефоне: Настройки → Устройства → Подтвердить вход по QR и отсканируйте код.", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                    val qr = qrLoginState.start
                                    val qrBitmap = remember(qr?.qrPngBase64) {
                                        qr?.qrPngBase64?.takeIf { it.isNotBlank() }?.let { runCatching { decodeImageBitmap(chat.convert.shared.e2ee.E2eeB64.decode(it)) }.getOrNull() }
                                    }
                                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp)).background(colors.surfaceAlt), contentAlignment = Alignment.Center) {
                                        when {
                                            qrLoginState.approved -> Text("Вход подтверждён…", color = colors.success, fontWeight = FontWeight.SemiBold)
                                            qrBitmap != null -> Image(bitmap = qrBitmap, contentDescription = "QR-код для входа", modifier = Modifier.fillMaxSize().padding(10.dp))
                                            qrLoginState.error != null -> Text(qrLoginState.error!!, color = colors.danger, modifier = Modifier.padding(16.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                            else -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                CircularProgressIndicator(Modifier.size(28.dp), color = colors.accent)
                                                Text("Получаем QR-код…", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                                            }
                                        }
                                    }
                                    if (qr != null && !qrLoginState.approved) {
                                        Text("Ждём подтверждения на телефоне… Код действует ${qr.expiresIn.coerceAtLeast(1)} сек.", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { controller.startQrLogin() }, enabled = !qrLoginState.loading, modifier = Modifier.weight(1f)) { Text("Обновить QR") }
                                        TextButton(onClick = { qrMode = false; controller.cancelQrLogin() }, modifier = Modifier.weight(1f)) { Text("Войти паролем") }
                                    }
                                } else {
                                    Text("Добро пожаловать!", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                                    Text("Войдите в свой аккаунт, чтобы продолжить", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                                    AuthField(identifier, { identifier = it; localError = null }, "Email или имя пользователя", leadingIcon = { Icon(Icons.Default.Email, null, tint = colors.textTertiary) }, keyboardType = KeyboardType.Email, enabled = !loading)
                                    AuthField(password, { password = it; localError = null }, "Пароль", isPassword = true, enabled = !loading)
                                    if (totpRequired) {
                                        AuthField(totpCode, { totpCode = it.filter { ch -> ch.isDigit() }.take(6); localError = null }, "Код из приложения-аутентификатора", leadingIcon = { Icon(Icons.Default.Lock, null, tint = colors.textTertiary) }, keyboardType = KeyboardType.Number, enabled = !loading)
                                        Text("Введите 6-значный код из Google Authenticator или другого TOTP-приложения.", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                        TextButton(onClick = { email = if (identifier.contains('@')) identifier.trim() else ""; mode = AuthMode.Recover }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                                            Text("Забыли пароль?", color = colors.accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                        }
                                    }
                                    GradientButton(
                                        text = "Войти",
                                        onClick = {
                                            if (identifier.isBlank() || password.isBlank()) localError = "Введите email или имя пользователя и пароль"
                                            else if (totpRequired && totpCode.length != 6) localError = "Введите 6-значный код подтверждения"
                                            else { localError = null; controller.login(identifier.trim(), password, if (totpRequired) totpCode else null) }
                                        },
                                        enabled = !loading, loading = loading, modifier = Modifier.fillMaxWidth(),
                                        icon = { Icon(Icons.Default.ArrowForward, null, tint = colors.onAccent, modifier = Modifier.size(18.dp)) },
                                    )
                                    OutlinedButton(
                                        onClick = { qrMode = true; totpCode = ""; localError = null; controller.startQrLogin() },
                                        enabled = !loading,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Icon(Icons.Default.QrCode2, null, modifier = Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Войти по QR-коду") }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Нет аккаунта?", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                        TextButton(onClick = { mode = AuthMode.Register; password = ""; confirm = ""; touched = false; localError = null }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                            Text("Зарегистрируйтесь", color = colors.accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                        }
                                    }
                                }
                            }

                            AuthMode.Register -> {
                                Text("Создайте аккаунт", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                                Text("Несколько шагов — и вы в Конверт", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.fillMaxWidth())
                                AuthField(displayName, { displayName = it }, "Отображаемое имя", leadingIcon = { Icon(Icons.Default.Person, null, tint = colors.textTertiary) }, enabled = !loading, error = if (touched && displayName.length > 80) "Слишком длинное имя" else null)
                                AuthField(
                                    username, { username = it.filterNot { ch -> ch.isWhitespace() } }, "Имя пользователя",
                                    leadingText = "@", enabled = !loading,
                                    trailing = when (usernameState) {
                                        "checking" -> { { CircularProgressIndicator(Modifier.size(18.dp).padding(end = 8.dp), strokeWidth = 2.dp, color = colors.textTertiary) } }
                                        "available" -> { { Icon(Icons.Default.CheckCircle, "Имя свободно", tint = colors.success, modifier = Modifier.padding(end = 10.dp).size(20.dp)) } }
                                        "taken", "invalid" -> { { Icon(Icons.Default.Warning, "Имя недоступно", tint = colors.danger, modifier = Modifier.padding(end = 10.dp).size(20.dp)) } }
                                        else -> null
                                    },
                                    error = when {
                                        touched && username.isBlank() -> "Придумайте имя пользователя"
                                        touched && !usernameRegex.matches(username.trim()) -> "3–32 символа: латиница, цифры, _ . -"
                                        touched && usernameState == "taken" -> "Это имя уже занято"
                                        else -> null
                                    },
                                )
                                val hintColor = if (usernameState == "available") colors.success else colors.danger
                                val hintText = when (usernameState) { "available" -> "Имя свободно"; "taken" -> "Это имя уже занято"; "checking" -> "Проверяем доступность…"; else -> null }
                                if (hintText != null) Text(hintText, style = MaterialTheme.typography.bodySmall, color = hintColor, modifier = Modifier.padding(start = 6.dp))
                                AuthField(email, { email = it }, "Email", leadingIcon = { Icon(Icons.Default.Email, null, tint = colors.textTertiary) }, keyboardType = KeyboardType.Email, enabled = !loading, error = if (touched && !emailValid) "Введите корректный email" else null)
                                AuthField(password, { password = it }, "Пароль", isPassword = true, enabled = !loading, error = if (touched && password.length < 8) "Пароль должен быть не короче 8 символов" else null)
                                PasswordStrength(pwScore)
                                AuthField(confirm, { confirm = it }, "Повторите пароль", isPassword = true, enabled = !loading, error = if (touched && confirm != password) "Пароли не совпадают" else null)
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                    Checkbox(
                                        checked = terms, onCheckedChange = { terms = it },
                                        colors = CheckboxDefaults.colors(checkedColor = colors.accent, uncheckedColor = colors.textTertiary, checkmarkColor = colors.onAccent),
                                        modifier = Modifier.size(26.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text("Я принимаю условия использования и политику конфиденциальности", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, modifier = Modifier.padding(top = 2.dp))
                                }
                                GradientButton(
                                    text = "Создать аккаунт",
                                    onClick = {
                                        touched = true
                                        localError = when {
                                            !usernameRegex.matches(username.trim()) -> "Проверьте имя пользователя"
                                            usernameState == "taken" -> "Это имя уже занято"
                                            !emailValid -> "Введите корректный email"
                                            password.length < 8 -> "Пароль должен быть не короче 8 символов"
                                            password != confirm -> "Пароли не совпадают"
                                            !terms -> "Нужно принять условия использования"
                                            else -> null
                                        }
                                        if (localError == null) {
                                            controller.register(email.trim(), password, username.trim(), displayName.trim()) { pendingEmail ->
                                                sentEmail = pendingEmail
                                            }
                                        }
                                    },
                                    enabled = !loading, loading = loading, modifier = Modifier.fillMaxWidth(),
                                    icon = { Icon(Icons.Default.ArrowForward, null, tint = colors.onAccent, modifier = Modifier.size(18.dp)) },
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Уже есть аккаунт?", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    TextButton(onClick = { mode = AuthMode.Login; localError = null }, contentPadding = PaddingValues(horizontal = 6.dp)) {
                                        Text("Войти", color = colors.accent, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    }
                                }
                            }

                            AuthMode.Recover -> {
                                if (recoverSent) {
                                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.size(76.dp).clip(RoundedCornerShape(26.dp)).background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))), contentAlignment = Alignment.Center) {
                                            Icon(Icons.Default.Email, null, tint = colors.onAccent, modifier = Modifier.size(34.dp))
                                        }
                                        Spacer(Modifier.height(16.dp))
                                        Text("Проверьте почту", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary)
                                        Spacer(Modifier.height(8.dp))
                                        Text("Если аккаунт с адресом ${email.trim()} существует, мы отправили на него ссылку для сброса пароля.", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                        Spacer(Modifier.height(16.dp))
                                        GradientButton("Ввести код из письма", onClick = { resetToken = ""; newPassword = ""; newPasswordConfirm = ""; resetDone = false; mode = AuthMode.Reset }, modifier = Modifier.fillMaxWidth())
                                        TextButton(onClick = { mode = AuthMode.Login; recoverSent = false }) { Text("Вернуться ко входу", color = colors.textSecondary) }
                                    }
                                } else {
                                    TextButton(onClick = { mode = AuthMode.Login }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Назад ко входу", color = colors.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text("Восстановление пароля", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, modifier = Modifier.fillMaxWidth())
                                    Text("Укажите email аккаунта — мы пришлём ссылку для создания нового пароля", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    AuthField(email, { email = it; localError = null }, "Email", leadingIcon = { Icon(Icons.Default.Email, null, tint = colors.textTertiary) }, keyboardType = KeyboardType.Email, enabled = !loading)
                                    GradientButton("Отправить ссылку", onClick = {
                                        if (!emailValid) localError = "Введите корректный email"
                                        else { localError = null; controller.recover(email.trim()) { recoverSent = true } }
                                    }, enabled = !loading && email.isNotBlank(), loading = loading, modifier = Modifier.fillMaxWidth())
                                    TextButton(onClick = { resetToken = ""; newPassword = ""; newPasswordConfirm = ""; resetDone = false; mode = AuthMode.Reset }, modifier = Modifier.align(Alignment.CenterHorizontally)) {
                                        Text("Уже есть код или ссылка для сброса", color = colors.accent, fontSize = 13.sp)
                                    }
                                }
                            }

                            AuthMode.Reset -> {
                                if (resetDone) {
                                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                                        Box(Modifier.size(76.dp).clip(RoundedCornerShape(26.dp)).background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))), contentAlignment = Alignment.Center) {
                                            Icon(Icons.Default.CheckCircle, null, tint = colors.onAccent, modifier = Modifier.size(34.dp))
                                        }
                                        Spacer(Modifier.height(16.dp))
                                        Text("Пароль изменён", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary)
                                        Spacer(Modifier.height(8.dp))
                                        Text("Теперь войдите с новым паролем.", style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                                        Spacer(Modifier.height(16.dp))
                                        GradientButton("Ко входу", onClick = { mode = AuthMode.Login; password = ""; totpCode = "" }, modifier = Modifier.fillMaxWidth())
                                    }
                                } else {
                                    TextButton(onClick = { mode = AuthMode.Login }, contentPadding = PaddingValues(horizontal = 0.dp)) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = colors.textSecondary, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Назад ко входу", color = colors.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    Text("Новый пароль", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, modifier = Modifier.fillMaxWidth())
                                    Text("Вставьте код из письма или ссылки восстановления и придумайте новый пароль.", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                    AuthField(resetToken, { resetToken = it.trim(); localError = null }, "Код восстановления", leadingIcon = { Icon(Icons.Default.Key, null, tint = colors.textTertiary) }, enabled = !loading)
                                    AuthField(newPassword, { newPassword = it; localError = null }, "Новый пароль (минимум 8 символов)", isPassword = true, enabled = !loading, error = if (newPassword.isNotEmpty() && newPassword.length < 8) "Пароль должен быть не короче 8 символов" else null)
                                    AuthField(newPasswordConfirm, { newPasswordConfirm = it; localError = null }, "Повторите новый пароль", isPassword = true, enabled = !loading, error = if (newPasswordConfirm.isNotEmpty() && newPasswordConfirm != newPassword) "Пароли не совпадают" else null)
                                    GradientButton("Сохранить новый пароль", onClick = {
                                        localError = when {
                                            resetToken.isBlank() -> "Вставьте код восстановления"
                                            newPassword.length < 8 -> "Пароль должен быть не короче 8 символов"
                                            newPassword != newPasswordConfirm -> "Пароли не совпадают"
                                            else -> null
                                        }
                                        if (localError == null) controller.resetPassword(resetToken, newPassword) { resetDone = true }
                                    }, enabled = !loading && resetToken.isNotBlank() && newPassword.length >= 8 && newPasswordConfirm.isNotEmpty(), loading = loading, modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }
                    }
                }
            }

            Text(
                "Пароль передаётся только по защищённому соединению и не хранится в приложении",
                style = MaterialTheme.typography.bodySmall, color = colors.textTertiary, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.padding(top = 16.dp, start = 16.dp, end = 16.dp),
            )
            TextButton(onClick = { showServer = !showServer }) {
                Text(if (showServer) "Скрыть состояние сети" else "Состояние сети", color = colors.textTertiary, fontSize = 12.sp)
            }
            if (showServer) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = colors.surface,
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                    modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                when {
                                    mesh.connected -> "Защищённое соединение установлено · узел выбран автоматически"
                                    mesh.ready -> "Автоматический выбор узла подключения"
                                    else -> "Подключение…"
                                },
                                color = colors.textPrimary, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { controller.refreshMesh() }) { Text("Проверить", color = colors.accent, fontSize = 12.sp) }
                        }
                        Text("Адреса и служебные данные узлов скрыты. Подключение автоматически выбирает лучший доступный узел и переключается на резервный при обновлении.", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                        if (mesh.latencyMs != null) Text("Задержка: ${mesh.latencyMs} мс", color = colors.textSecondary, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun AppNotificationCard(message: String, isError: Boolean, onDismiss: () -> Unit) {
    val colors = convertColors
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
        shadowElevation = 10.dp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp).widthIn(max = 430.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(32.dp).clip(RoundedCornerShape(11.dp))
                    .background(if (isError) colors.danger.copy(alpha = 0.16f) else colors.accentSoft),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (isError) Icons.Default.Warning else Icons.Default.CheckCircle,
                    null,
                    tint = if (isError) colors.danger else colors.accent,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Text(message, color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            IconButton(onClick = onDismiss, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Default.Close, "Закрыть уведомление", tint = colors.textTertiary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun MainScreen(controller: AppController, user: User) {
    val conversations by controller.conversations.collectAsState()
    val active by controller.activeConversation.collectAsState()
    val notifications by controller.notifications.collectAsState()
    val incoming by controller.incomingCalls.collectAsState()
    val connected by controller.connected.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var tab by remember { mutableStateOf(MainTab.Chats) }
    val unread = conversations.sumOf { it.unreadCount }
    PlatformBackHandler(enabled = active != null || tab != MainTab.Chats) {
        if (active != null) controller.closeConversation() else tab = MainTab.Chats
    }
    LaunchedEffect(controller) {
        controller.events.collectLatest { event ->
            snackbar.showSnackbar(
                when (event) {
                    is UiEvent.Info -> event.message
                    is UiEvent.Error -> "Ошибка: ${event.message}"
                },
            )
        }
    }
    LaunchedEffect(unread) { PlatformBridge.setUnreadBadge(unread) }
    LaunchedEffect(Unit) { controller.refreshNotifications() }

    val appSettings by controller.settings.collectAsState()
    Box(Modifier.fillMaxSize()) {
        ConvertBackdrop(appSettings.themeBackdrop, Modifier.fillMaxSize())
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 900.dp
        if (wide) {
            Scaffold(containerColor = Color.Transparent, snackbarHost = { SnackbarHost(snackbar) { data ->
                val raw = data.visuals.message
                AppNotificationCard(raw.removePrefix("Ошибка: "), raw.startsWith("Ошибка: ")) { data.dismiss() }
            } }) { padding ->
                Row(Modifier.fillMaxSize().padding(padding)) {
                    val railColors = convertColors
                    val railSettings by controller.settings.collectAsState()
                    Column(Modifier.width(92.dp).fillMaxHeight().background(railColors.rail).padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        ConvertLogo(46)
                        Spacer(Modifier.height(18.dp))
                        MainTab.entries.forEach { item ->
                            val selected = tab == item
                            val shape = RoundedCornerShape(18.dp)
                            Column(
                                Modifier.padding(vertical = 3.dp).size(width = 70.dp, height = 64.dp).clip(shape)
                                    .background(if (selected) Brush.linearGradient(listOf(railColors.gradientStart, railColors.accent, railColors.gradientEnd)) else Brush.linearGradient(listOf(Color.Transparent, Color.Transparent)))
                                    .clickable { tab = item },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                BadgedBox(badge = {
                                    if (item == MainTab.Chats && unread > 0) Badge(containerColor = if (selected) Color.White else railColors.accent, contentColor = if (selected) railColors.accent else Color.White) { Text(if (unread > 99) "99+" else "$unread") }
                                    if (item == MainTab.Notifications && notifications.any { !it.read }) Badge(containerColor = railColors.danger)
                                }) {
                                    Icon(item.icon, item.title, tint = if (selected) Color.White else railColors.textSecondary, modifier = Modifier.size(21.dp))
                                }
                                Spacer(Modifier.height(3.dp))
                                Text(item.title, color = if (selected) Color.White else railColors.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = {
                            val next = when (railSettings.theme) { "light" -> "dark"; "dark" -> "system"; else -> "light" }
                            controller.setSetting { it.copy(theme = next) }
                        }) { Icon(if (railSettings.theme == "light") Icons.Default.DarkMode else Icons.Default.LightMode, "Сменить тему", tint = railColors.textSecondary) }
                    }
                    ConversationListPane(controller, conversations, active?.id, Modifier.width(360.dp).fillMaxHeight())
                    VerticalDivider(color = railColors.border)
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when (tab) {
                            MainTab.Chats -> if (active != null) ChatPane(controller, active!!, user) else EmptyChatPlaceholder()
                            MainTab.Contacts -> ContactsPane(controller, user)
                            MainTab.Notifications -> NotificationsPane(controller, notifications)
                            MainTab.Calls -> CallsPane(controller, user)
                            MainTab.Settings -> SettingsPane(controller, user) { tab = MainTab.Chats }
                        }
                    }
                }
            }
        } else {
            Scaffold(
                containerColor = Color.Transparent,
                snackbarHost = {
                    SnackbarHost(snackbar) { data ->
                        val raw = data.visuals.message
                        AppNotificationCard(raw.removePrefix("Ошибка: "), raw.startsWith("Ошибка: ")) { data.dismiss() }
                    }
                },
                bottomBar = {
                    if (active == null) {
                        LivelyBottomBar(
                            selected = tab,
                            unreadChats = unread,
                            hasUnreadNotifications = notifications.any { !it.read },
                            animated = appSettings.animations,
                            onSelect = { tab = it },
                        )
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    if (active != null) {
                        ChatPane(controller, active!!, user)
                    } else when (tab) {
                        MainTab.Chats -> ConversationListPane(controller, conversations, null, Modifier.fillMaxSize())
                        MainTab.Contacts -> ContactsPane(controller, user)
                        MainTab.Notifications -> NotificationsPane(controller, notifications)
                        MainTab.Calls -> CallsPane(controller, user)
                        MainTab.Settings -> SettingsPane(controller, user) { tab = MainTab.Chats }
                    }
                }
            }
        }
    }
    }
    if (incoming.isNotEmpty()) {
        LaunchedEffect(incoming.size) { controller.refreshIncomingCalls() }
    }
    if (!connected) {
        LaunchedEffect(Unit) { }
    }
}

@Composable
private fun LivelyBottomBar(
    selected: MainTab,
    unreadChats: Int,
    hasUnreadNotifications: Boolean,
    animated: Boolean,
    onSelect: (MainTab) -> Unit,
) {
    val colors = convertColors
    val tabs = MainTab.entries
    val selectedIndex = tabs.indexOf(selected)
    val infinite = rememberInfiniteTransition(label = "bottom-bar-glow")
    val pulse by infinite.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(tween(1600), RepeatMode.Reverse),
        label = "unread-pulse",
    )
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Surface(
            shape = RoundedCornerShape(26.dp),
            color = colors.sidebar.copy(alpha = 0.92f),
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
            shadowElevation = 16.dp,
            modifier = Modifier.fillMaxWidth().height(66.dp),
        ) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val itemWidth = maxWidth / tabs.size
                val pillX by animateDpAsState(
                    targetValue = itemWidth * selectedIndex,
                    animationSpec = if (animated) spring(dampingRatio = 0.72f, stiffness = 420f) else tween(0),
                    label = "bottom-pill",
                )
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = pillX)
                        .padding(horizontal = 5.dp, vertical = 7.dp)
                        .width(itemWidth - 10.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(20.dp))
                        .background(Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd)))
                        .shadow(10.dp, RoundedCornerShape(20.dp), ambientColor = colors.accent.copy(alpha = 0.4f), spotColor = colors.accent.copy(alpha = 0.45f)),
                )
                Row(Modifier.fillMaxSize()) {
                    tabs.forEachIndexed { index, item ->
                        val active = selected == item
                        val tint by animateColorAsState(if (active) Color.White else colors.textSecondary, label = "tab-tint")
                        val iconScale by animateFloatAsState(
                            targetValue = if (active) 1.12f else 1f,
                            animationSpec = if (animated) spring(dampingRatio = 0.55f, stiffness = 520f) else tween(0),
                            label = "tab-scale",
                        )
                        Column(
                            Modifier.weight(1f).fillMaxHeight().clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onSelect(item) },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            val badgeCount = if (item == MainTab.Chats) unreadChats else 0
                            val showDot = item == MainTab.Notifications && hasUnreadNotifications
                            androidx.compose.material3.BadgedBox(
                                badge = {
                                    if (badgeCount > 0) {
                                        Badge(
                                            containerColor = if (active) Color.White else colors.danger,
                                            contentColor = if (active) colors.accent else Color.White,
                                            modifier = Modifier.graphicsLayer { scaleX = if (animated) pulse else 1f; scaleY = if (animated) pulse else 1f },
                                        ) { Text(if (badgeCount > 99) "99+" else "$badgeCount") }
                                    } else if (showDot) {
                                        Badge(containerColor = if (active) Color.White else colors.danger)
                                    }
                                },
                            ) {
                                Icon(
                                    item.icon, item.title, tint = tint,
                                    modifier = Modifier.size(22.dp).graphicsLayer { scaleX = iconScale; scaleY = iconScale },
                                )
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                item.title, color = tint, fontSize = 10.5.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyChatPlaceholder() {
    val colors = convertColors
    Box(Modifier.fillMaxSize().background(colors.canvas), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ConvertLogo(88)
            Spacer(Modifier.height(4.dp))
            Text("Добро пожаловать в Конверт", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary)
            Text(
                "Выберите чат слева или начните новый разговор.\nСообщения синхронизируются между Android, Windows и вебом.",
                style = MaterialTheme.typography.bodyMedium, color = colors.textSecondary, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Поиск", "Новый чат", "Настройки").forEach { hint ->
                    Surface(shape = RoundedCornerShape(10.dp), color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, colors.border)) {
                        Text(hint, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
                    }
                }
            }
        }
    }
}

/** Конверт brand mark: letter К on a 3D envelope. */
@Composable
private fun ConvertLogo(size: Int = 46) {
    Canvas(Modifier.size(size.dp)) {
        val w = this.size.width
        val h = this.size.height
        val corner = androidx.compose.ui.geometry.CornerRadius(w * 0.26f, w * 0.26f)
        // Rounded gradient tile
        drawRoundRect(
            brush = Brush.linearGradient(listOf(Color(0xFF7B4BFF), Color(0xFF4E55FF), Color(0xFF2486FF)), start = Offset(0f, 0f), end = Offset(w, h)),
            topLeft = Offset(0f, 0f),
            size = Size(w, h),
            cornerRadius = corner,
        )
        // 3D depth of the envelope
        drawRoundRect(
            color = Color(0xFF1E2468).copy(alpha = 0.45f),
            topLeft = Offset(w * 0.185f, h * 0.365f),
            size = Size(w * 0.66f, h * 0.42f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.11f, w * 0.11f),
        )
        // Envelope body
        val bodyLeft = w * 0.17f
        val bodyTop = h * 0.30f
        val bodyW = w * 0.66f
        val bodyH = h * 0.44f
        drawRoundRect(
            brush = Brush.linearGradient(listOf(Color(0xFFBDA8FF), Color(0xFF8B7BFF), Color(0xFF3E8CFF)), start = Offset(bodyLeft, bodyTop), end = Offset(bodyLeft + bodyW, bodyTop + bodyH)),
            topLeft = Offset(bodyLeft, bodyTop),
            size = Size(bodyW, bodyH),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.11f, w * 0.11f),
        )
        // Top flap
        val flap = Path().apply {
            moveTo(bodyLeft + w * 0.04f, bodyTop + h * 0.05f)
            lineTo(w * 0.5f, h * 0.56f)
            lineTo(bodyLeft + bodyW - w * 0.04f, bodyTop + h * 0.05f)
            close()
        }
        drawPath(flap, Brush.linearGradient(listOf(Color(0xFFF0EAFF), Color(0xFFAFC6FF)), start = Offset(w * 0.5f, h * 0.3f), end = Offset(w * 0.5f, h * 0.6f)))
        // Letter К
        val kStroke = w * 0.075f
        val kTop = h * 0.52f
        val kBottom = h * 0.78f
        val kX = w * 0.42f
        drawLine(Color.White, Offset(kX, kTop), Offset(kX, kBottom), strokeWidth = kStroke, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(kX, (kTop + kBottom) / 2f), Offset(w * 0.61f, kTop), strokeWidth = kStroke, cap = StrokeCap.Round)
        drawLine(Color.White, Offset(kX, (kTop + kBottom) / 2f), Offset(w * 0.63f, kBottom), strokeWidth = kStroke, cap = StrokeCap.Round)
    }
}

private val avatarCache = mutableMapOf<String, ImageBitmap>()

internal val AVATAR_FRAMES = listOf(
    "none" to "Без рамки",
    "leaves" to "Листья",
    "web" to "Паутина",
    "snow" to "Снежинка",
    "sun" to "Солнце",
    "moon" to "Луна",
    "stars" to "Звёзды",
    "hearts" to "Сердечки",
    "fire" to "Пламя",
    "frost" to "Мороз",
    "flower" to "Цветы",
    "aurora" to "Аврора",
    "gold" to "Золото",
    "neon" to "Неон",
    "blossom" to "Сакура",
    "ocean" to "Океан",
    "ember" to "Угли",
)

internal val NICKNAME_COLORS = listOf(
    null to "Авто",
    "#7C3AED" to "Фиолетовый",
    "#2563EB" to "Синий",
    "#0891B2" to "Бирюзовый",
    "#059669" to "Изумруд",
    "#D97706" to "Янтарь",
    "#E11D48" to "Роза",
    "#DB2777" to "Розовый",
)

private fun JsonObject?.settingString(key: String): String? =
    this?.get(key)?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

internal val User.avatarFrame: String? get() = settings.settingString("avatarFrame")
internal val User.nicknameColorHex: String? get() = settings.settingString("nicknameColor")

internal fun parseHexColor(hex: String?): Color? {
    val clean = hex?.trim()?.removePrefix("#") ?: return null
    if (!Regex("^[0-9a-fA-F]{6}$").matches(clean)) return null
    val r = clean.substring(0, 2).toInt(16) / 255f
    val g = clean.substring(2, 4).toInt(16) / 255f
    val b = clean.substring(4, 6).toInt(16) / 255f
    return Color(r, g, b, 1f)
}

@Composable
private fun AvatarFrameOverlay(frame: String, modifier: Modifier = Modifier) {
    if (frame.isBlank() || frame == "none") return
    val dp = androidx.compose.ui.platform.LocalDensity.current
    Canvas(modifier) {
        val stroke = 2.7.dp.toPx()
        val r = (size.minDimension - stroke) / 2f
        val c = Offset(size.width / 2f, size.height / 2f)
        fun point(degrees: Float, radius: Float): Offset {
            val rad = Math.toRadians(degrees.toDouble())
            return Offset(c.x + kotlin.math.cos(rad).toFloat() * radius, c.y + kotlin.math.sin(rad).toFloat() * radius)
        }
        when (frame) {
            "leaves" -> {
                drawCircle(Color(0xFF2F9E63), radius = r, center = c, style = Stroke(width = stroke))
                for (i in 0 until 12) {
                    rotate(i * 30f, pivot = c) {
                        val color = when (i % 3) { 0 -> Color(0xFF86EFAC); 1 -> Color(0xFF34D399); else -> Color(0xFF22C55E) }
                        drawOval(color, topLeft = Offset(c.x - stroke * 2.0f, c.y - r - stroke * 3.0f), size = Size(stroke * 4.0f, stroke * 3.8f))
                    }
                }
            }
            "web" -> {
                drawCircle(Color(0xFF94A3B8), radius = r, center = c, style = Stroke(width = stroke))
                drawCircle(Color(0xFFE2E8F0), radius = r * 0.90f, center = c, style = Stroke(width = stroke * 0.35f))
                drawCircle(Color(0xFFE2E8F0), radius = r * 1.06f, center = c, style = Stroke(width = stroke * 0.32f))
                for (i in 0 until 10) {
                    val a = point(i * 36f, r * 0.78f)
                    val b = point(i * 36f, r * 1.18f)
                    drawLine(Color(0xFFE2E8F0), a, b, strokeWidth = stroke * 0.45f, cap = StrokeCap.Round)
                }
            }
            "snow" -> {
                drawCircle(Color(0xFF93C5FD), radius = r, center = c, style = Stroke(width = stroke))
                drawCircle(Color(0xFFE0F2FE).copy(alpha = 0.85f), radius = r * 0.92f, center = c, style = Stroke(width = stroke * 0.35f))
                for (i in 0 until 6) {
                    val base = point(i * 60f, r * 1.12f)
                    val inner = point(i * 60f, r * 0.86f)
                    drawLine(Color(0xFFE0F2FE), base, inner, strokeWidth = stroke * 0.55f, cap = StrokeCap.Round)
                    drawLine(Color(0xFFE0F2FE), base, point(i * 60f - 14f, r * 1.02f), strokeWidth = stroke * 0.45f, cap = StrokeCap.Round)
                    drawLine(Color(0xFFE0F2FE), base, point(i * 60f + 14f, r * 1.02f), strokeWidth = stroke * 0.45f, cap = StrokeCap.Round)
                    drawCircle(Color.White, radius = stroke * 0.4f, center = point(i * 60f, r * 1.2f))
                }
            }
            "sun" -> {
                drawCircle(Color(0xFFF59E0B), radius = r, center = c, style = Stroke(width = stroke * 1.25f))
                drawCircle(Color(0xFFFDE68A), radius = r * 0.9f, center = c, style = Stroke(width = stroke * 0.45f))
                for (i in 0 until 16) {
                    drawLine(if (i % 2 == 0) Color(0xFFFBBF24) else Color(0xFFF97316), point(i * 22.5f, r * 1.08f), point(i * 22.5f, r * 1.28f), strokeWidth = stroke * 0.7f, cap = StrokeCap.Round)
                }
            }
            "moon" -> {
                drawCircle(Color(0xFFA5B4FC), radius = r, center = c, style = Stroke(width = stroke))
                for (a in listOf(20f, 120f, 210f, 305f)) drawCircle(Color(0xFFFDE68A), radius = stroke * 0.55f, center = point(a, r * 1.05f))
                drawCircle(Color(0xFFFEF3C7), radius = stroke * 1.15f, center = point(45f, r * 1.05f))
            }
            "stars" -> {
                drawCircle(Color(0xFF8B5CF6), radius = r, center = c, style = Stroke(width = stroke))
                for (i in 0 until 6) {
                    rotate(i * 60f, pivot = c) {
                        val star = Path()
                        val cx0 = c.x
                        val cy0 = c.y - r - stroke * 0.5f
                        for (k in 0 until 10) {
                            val rad = if (k % 2 == 0) stroke * 1.65f else stroke * 0.78f
                            val ang = Math.toRadians((k * 36 - 90).toDouble())
                            val x = cx0 + kotlin.math.cos(ang).toFloat() * rad
                            val y = cy0 + kotlin.math.sin(ang).toFloat() * rad
                            if (k == 0) star.moveTo(x, y) else star.lineTo(x, y)
                        }
                        star.close()
                        drawPath(star, if (i % 2 == 0) Color(0xFFFACC15) else Color(0xFFFDE047))
                    }
                }
            }
            "hearts" -> {
                drawCircle(Color(0xFFFB7185), radius = r, center = c, style = Stroke(width = stroke))
                for (i in 0 until 8) {
                    rotate(i * 45f, pivot = c) {
                        val hx = c.x
                        val hy = c.y - r - stroke * 0.6f
                        val heart = Path().apply {
                            moveTo(hx, hy + stroke * 1.4f)
                            cubicTo(hx - stroke * 2.2f, hy - stroke * 0.3f, hx - stroke * 1.0f, hy - stroke * 1.8f, hx, hy - stroke * 0.5f)
                            cubicTo(hx + stroke * 1.0f, hy - stroke * 1.8f, hx + stroke * 2.2f, hy - stroke * 0.3f, hx, hy + stroke * 1.4f)
                            close()
                        }
                        drawPath(heart, if (i % 2 == 0) Color(0xFFF472B6) else Color(0xFFFB7185))
                    }
                }
            }
            "fire" -> {
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFFFDE047), Color(0xFFF97316), Color(0xFFEF4444), Color(0xFFFACC15), Color(0xFFFDE047)), center = c),
                    radius = r, center = c, style = Stroke(width = stroke * 1.2f),
                )
                for (i in 0 until 10) {
                    rotate(i * 36f, pivot = c) {
                        val y0 = c.y - r - stroke * 1.8f
                        val flame = Path().apply {
                            moveTo(c.x, y0 - stroke * 1.8f)
                            cubicTo(c.x - stroke * 1.5f, y0, c.x - stroke * 1.0f, y0 + stroke * 1.2f, c.x, y0 + stroke * 1.4f)
                            cubicTo(c.x + stroke * 1.0f, y0 + stroke * 1.2f, c.x + stroke * 1.5f, y0, c.x, y0 - stroke * 1.8f)
                            close()
                        }
                        drawPath(flame, if (i % 2 == 0) Color(0xFFFACC15) else Color(0xFFFB923C))
                    }
                }
            }
            "frost" -> {
                drawCircle(Color(0xFF38BDF8), radius = r, center = c, style = Stroke(width = stroke))
                for (i in 0 until 12) {
                    rotate(i * 30f, pivot = c) {
                        val y0 = c.y - r - stroke * 0.4f
                        val diamond = Path().apply {
                            moveTo(c.x, y0 - stroke * 1.7f); lineTo(c.x + stroke * 1.0f, y0); lineTo(c.x, y0 + stroke * 1.7f); lineTo(c.x - stroke * 1.0f, y0); close()
                        }
                        drawPath(diamond, if (i % 2 == 0) Color(0xFFBAE6FD) else Color(0xFF7DD3FC))
                    }
                }
            }
            "flower" -> {
                drawCircle(Color(0xFF34D399), radius = r, center = c, style = Stroke(width = stroke))
                for (i in 0 until 8) {
                    rotate(i * 45f, pivot = c) {
                        drawOval(if (i % 2 == 0) Color(0xFFF472B6) else Color(0xFFF9A8D4), topLeft = Offset(c.x - stroke * 1.25f, c.y - r - stroke * 2.0f), size = Size(stroke * 2.5f, stroke * 3.0f))
                        drawCircle(Color(0xFFFDE047), radius = stroke * 0.5f, center = Offset(c.x, c.y - r - stroke * 0.5f))
                    }
                }
            }
            "gold" -> {
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFFFFF1A8), Color(0xFFF6B93B), Color(0xFFFFE07A), Color(0xFFD98A1C), Color(0xFFFFF1A8)), center = c),
                    radius = r, center = c, style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawCircle(Color(0xFFFFF6C8).copy(alpha = 0.85f), radius = r - stroke * 1.4f, center = c, style = Stroke(width = stroke * 0.35f))
                // little crown sparkles
                listOf(0f to -r, r * 0.72f to r * 0.55f, -r * 0.78f to r * 0.6f).forEach { (dx, dy) ->
                    drawCircle(Color(0xFFFFF3B0), radius = stroke * 0.75f, center = Offset(c.x + dx, c.y + dy))
                }
            }
            "neon" -> {
                drawArc(Brush.sweepGradient(listOf(Color(0xFF22D3EE), Color(0xFF8B5CF6), Color(0xFF22D3EE)), center = c), 0f, 300f, false, topLeft = Offset(c.x - r, c.y - r), size = Size(r * 2, r * 2), style = Stroke(width = stroke, cap = StrokeCap.Round))
                drawArc(Color(0xFFFF4FD8), 190f, 150f, false, topLeft = Offset(c.x - r, c.y - r), size = Size(r * 2, r * 2), style = Stroke(width = stroke * 0.6f, cap = StrokeCap.Round))
                drawCircle(Color(0xFFE0FBFF), radius = stroke * 0.85f, center = Offset(c.x + r * 0.7f, c.y - r * 0.72f))
            }
            "blossom" -> {
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFFFFC2DD), Color(0xFFFF7FB5), Color(0xFFFFE3EF), Color(0xFFF472B6), Color(0xFFFFC2DD)), center = c),
                    radius = r, center = c, style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                for (i in 0 until 5) {
                    val a = Math.toRadians((i * 72 - 30).toDouble())
                    val px = c.x + kotlin.math.cos(a).toFloat() * r
                    val py = c.y + kotlin.math.sin(a).toFloat() * r
                    drawCircle(Color(0xFFFFE4F0), radius = stroke * 0.85f, center = Offset(px, py))
                }
            }
            "ocean" -> {
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFF67E8F9), Color(0xFF0EA5E9), Color(0xFF2563EB), Color(0xFF67E8F9)), center = c),
                    radius = r, center = c, style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(Color(0xFFCFFAFE).copy(alpha = 0.9f), 200f, 95f, false, topLeft = Offset(c.x - r, c.y - r), size = Size(r * 2, r * 2), style = Stroke(width = stroke * 0.55f, cap = StrokeCap.Round))
                drawCircle(Color.White.copy(alpha = 0.85f), radius = stroke * 0.55f, center = Offset(c.x + r * 0.72f, c.y - r * 0.68f))
            }
            "ember" -> {
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFFFFD166), Color(0xFFF97316), Color(0xFFEF4444), Color(0xFFFFB347), Color(0xFFFFD166)), center = c),
                    radius = r, center = c, style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                listOf(-0.5f to -0.86f, 0.55f to -0.83f, 0.84f to -0.25f).forEach { (dx, dy) ->
                    drawCircle(Color(0xFFFFD166), radius = stroke * 0.65f, center = Offset(c.x + r * dx, c.y + r * dy))
                }
            }
            else -> { // aurora
                drawCircle(
                    Brush.sweepGradient(listOf(Color(0xFF8B5CF6), Color(0xFF22D3EE), Color(0xFFFF7AC6), Color(0xFF8B5CF6)), center = c),
                    radius = r, center = c, style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawCircle(Color(0xFFA78BFA).copy(alpha = 0.55f), radius = r - stroke * 1.8f, center = c, style = Stroke(width = stroke * 0.42f))
                drawCircle(Color.White.copy(alpha = 0.9f), radius = stroke * 0.7f, center = Offset(c.x + r * 0.72f, c.y - r * 0.7f))
            }
        }
    }
}

@Composable
private fun Avatar(name: String, size: Int = 48, url: String? = null, frame: String? = null) {
    // Signed media URLs rotate their expiry/signature; key the cache by the stable object path so
    // polling never clears an already loaded avatar (which looked like flickering every few seconds).
    val stableKey = remember(url) { url?.substringBefore('?')?.takeIf { it.isNotBlank() } }
    var bitmap by remember(stableKey) { mutableStateOf(stableKey?.let { avatarCache[it] }) }
    LaunchedEffect(stableKey, url) {
        if (stableKey != null && url != null && bitmap == null) {
            val loaded = runCatching { loadImageBitmap(url) }.getOrNull()
            if (loaded != null) {
                if (avatarCache.size > 240) avatarCache.clear()
                avatarCache[stableKey] = loaded
                bitmap = loaded
            }
        }
    }
    val palettes = listOf(
        Color(0xFF8B5CF6) to Color(0xFF5B5BF0),
        Color(0xFF0E9F8E) to Color(0xFF2BC4A8),
        Color(0xFFE0663A) to Color(0xFFF29A4A),
        Color(0xFFC2458F) to Color(0xFFE86FA9),
        Color(0xFF2D7FF0) to Color(0xFF57A8FF),
        Color(0xFF9457D6) to Color(0xFFC07EF0),
    )
    val (startColor, endColor) = palettes[((name.hashCode() % palettes.size) + palettes.size) % palettes.size]
    val hasFrame = !frame.isNullOrBlank() && frame != "none"
    Box(Modifier.size(size.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize().padding(if (hasFrame) 3.dp else 0.dp).clip(CircleShape)
                .background(Brush.linearGradient(listOf(startColor, endColor))),
            contentAlignment = Alignment.Center,
        ) {
            val image = bitmap
            if (image != null) {
                Image(bitmap = image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Text(
                    name.trim().split(Regex("\\s+")).map { it.firstOrNull()?.uppercase() ?: "" }.take(2).joinToString("").ifBlank { "?" },
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    fontSize = (size * 0.36f).sp,
                )
            }
        }
        if (hasFrame) AvatarFrameOverlay(frame!!, Modifier.matchParentSize())
    }
}

/** Gradient primary action used across auth, dialogs and empty states. */
@Composable
private fun GradientButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, loading: Boolean = false, icon: (@Composable () -> Unit)? = null) {
    val colors = convertColors
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .height(52.dp)
            .clip(shape)
            .background(
                if (enabled) Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))
                else Brush.horizontalGradient(listOf(colors.surfaceHigh, colors.surfaceHigh)),
                shape,
            ),
    ) {
        TextButton(onClick = onClick, enabled = enabled && !loading, modifier = Modifier.fillMaxSize(), shape = shape) {
            if (loading) {
                CircularProgressIndicator(Modifier.size(20.dp), color = colors.onAccent, strokeWidth = 2.2.dp)
            } else {
                Text(text, color = if (enabled) colors.onAccent else colors.textTertiary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                if (icon != null) {
                    Spacer(Modifier.width(8.dp))
                    icon()
                }
            }
        }
    }
}

@Composable
private fun GradientIconButton(icon: androidx.compose.ui.graphics.vector.ImageVector, contentDescription: String, onClick: () -> Unit, size: Int = 44) {
    val colors = convertColors
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier.size(size.dp).clip(shape).background(Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))).clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription, tint = colors.onAccent, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun SwipeAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, background: Brush, onClick: () -> Unit) {
    Box(
        Modifier.width(64.dp).fillMaxHeight().background(background).clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(icon, label, tint = Color.White, modifier = Modifier.size(19.dp))
            Spacer(Modifier.height(4.dp))
            Text(label, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SwipeableChatRow(
    conv: Conversation,
    selected: Boolean,
    actionPx: Float,
    index: Int,
    animated: Boolean,
    onOpen: () -> Unit,
    onPin: () -> Unit,
    onArchive: () -> Unit,
    onMute: () -> Unit,
) {
    val colors = convertColors
    val scope = rememberCoroutineScope()
    val offset = remember(conv.id) { Animatable(0f) }
    val shape = RoundedCornerShape(20.dp)
    var menuOpen by remember(conv.id) { mutableStateOf(false) }
    var appeared by remember(conv.id) { mutableStateOf(!animated) }
    LaunchedEffect(conv.id) {
        if (!appeared) { delay((index.coerceAtMost(8) * 28).toLong()); appeared = true }
    }
    val appear by animateFloatAsState(if (appeared) 1f else 0f, tween(if (animated) 320 else 0), label = "row-appear")
    val pressScale by animateFloatAsState(
        if (selected) 1.012f else 1f,
        spring(dampingRatio = 0.62f, stiffness = 480f),
        label = "row-press",
    )
    val unread = conv.unreadCount > 0
    val titleColor = if (conv.isDirect) parseHexColor(conv.otherUser?.nicknameColorHex) ?: colors.textPrimary else colors.textPrimary
    val cardColor = if (selected) colors.surface.copy(alpha = 0.94f) else colors.surface.copy(alpha = 0.80f)
    val itemBrush = if (selected) {
        Brush.linearGradient(listOf(colors.accent.copy(alpha = 0.20f), colors.accent2.copy(alpha = 0.07f), colors.surface.copy(alpha = 0.94f)))
    } else {
        Brush.linearGradient(listOf(cardColor, cardColor))
    }

    val settle: (Float) -> Unit = { target ->
        scope.launch { offset.animateTo(target, tween(200)) }
    }

    Box(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)
            .graphicsLayer {
                alpha = appear
                translationY = (1f - appear) * 26f
                scaleX = pressScale
                scaleY = pressScale
            }
            .height(76.dp).clip(shape),
    ) {
        if (offset.value < -1f) {
            Row(Modifier.align(Alignment.CenterEnd).fillMaxHeight()) {
                SwipeAction(if (conv.isPinned) "Открепить" else "Закрепить", Icons.Default.PushPin, Brush.linearGradient(listOf(colors.gradientStart, colors.accent))) {
                    settle(0f); onPin()
                }
                SwipeAction(if (conv.isArchived) "Вернуть" else "В архив", Icons.Default.Archive, Brush.linearGradient(listOf(Color(0xFF4C5878), Color(0xFF3A4460)))) {
                    settle(0f); onArchive()
                }
            }
        }
        if (offset.value > 1f) {
            Row(Modifier.align(Alignment.CenterStart).fillMaxHeight()) {
                SwipeAction(if (conv.isMuted) "Звук" else "Без звука", if (conv.isMuted) Icons.Default.Notifications else Icons.Default.NotificationsOff, Brush.linearGradient(listOf(Color(0xFF45506C), Color(0xFF343D55)))) {
                    settle(0f); onMute()
                }
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .clip(shape)
                .background(itemBrush, shape)
                .then(
                    if (selected) Modifier.border(1.2.dp, Brush.linearGradient(listOf(colors.gradientStart.copy(alpha = 0.75f), colors.gradientEnd.copy(alpha = 0.6f))), shape)
                    else Modifier.border(1.dp, colors.border, shape)
                )
                .pointerInput(conv.id) {
                    detectHorizontalDragGestures(
                        onDragStart = { },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            val next = (offset.value + dragAmount).coerceIn(-2 * actionPx, actionPx)
                            scope.launch { offset.snapTo(next) }
                        },
                        onDragEnd = {
                            val target = when {
                                offset.value < -actionPx * 0.6f -> -2 * actionPx
                                offset.value > actionPx * 0.4f -> actionPx
                                else -> 0f
                            }
                            settle(target)
                        },
                        onDragCancel = { settle(0f) },
                    )
                }
                .combinedClickable(
                    onClick = {
                        if (offset.value != 0f) settle(0f) else onOpen()
                    },
                    onLongClick = { menuOpen = true },
                    onLongClickLabel = "Действия с чатом",
                ),
        ) {
            if (unread) {
                Box(
                    Modifier.align(Alignment.CenterStart).padding(start = 4.dp).width(4.dp).height(38.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Brush.verticalGradient(listOf(colors.gradientStart, colors.accent2))),
                )
            }
            Row(Modifier.fillMaxSize().padding(horizontal = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    Avatar(
                        conv.title, 50, conv.avatarUrl ?: conv.otherUser?.avatarUrl,
                        frame = if (conv.isDirect) conv.otherUser?.avatarFrame else null,
                    )
                    if (conv.otherUser?.isOnline == true) {
                        val dotColor by animateColorAsState(colors.online, label = "online-dot")
                        Box(Modifier.size(15.dp).clip(CircleShape).background(dotColor).border(2.5.dp, colors.surface, CircleShape).align(Alignment.BottomEnd))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (conv.isFavorites) {
                            Icon(Icons.Default.Star, "Избранное", Modifier.size(14.dp), tint = colors.accent)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            conv.title,
                            fontWeight = if (unread) FontWeight.ExtraBold else FontWeight.SemiBold,
                            color = titleColor,
                            fontSize = 15.5.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                        if (conv.isMuted) {
                            Icon(Icons.Default.NotificationsOff, null, Modifier.size(14.dp), tint = colors.textTertiary)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(formatShortTime(conv.lastMessageAt ?: conv.updatedAt), style = MaterialTheme.typography.labelSmall, color = if (unread) colors.accent else colors.textTertiary, fontWeight = if (unread) FontWeight.SemiBold else FontWeight.Normal)
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (conv.isPinned) {
                            Icon(Icons.Default.PushPin, "Закреплён", Modifier.size(13.dp), tint = colors.accent)
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            when {
                                !conv.draft.isNullOrBlank() -> "Черновик: ${conv.draft}"
                                conv.type == "public" && !conv.joined -> "Публичный чат · нажмите, чтобы войти"
                                else -> conv.preview
                            },
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (!conv.draft.isNullOrBlank()) colors.danger else if (unread) colors.textPrimary.copy(alpha = 0.86f) else colors.textSecondary,
                            style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                        )
                        if (unread) {
                            Spacer(Modifier.width(6.dp))
                            Box(
                                Modifier.height(23.dp).widthIn(min = 23.dp).clip(RoundedCornerShape(12.dp))
                                    .background(if (conv.isMuted) Brush.linearGradient(listOf(colors.surfaceHigh, colors.surfaceHigh)) else Brush.linearGradient(listOf(colors.gradientStart, colors.accent2))),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    if (conv.unreadCount > 99) "99+" else "${conv.unreadCount}",
                                    color = if (conv.isMuted) colors.textSecondary else Color.White,
                                    fontSize = 11.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (conv.joined) {
                    DropdownMenuItem(text = { Text(if (conv.isPinned) "Открепить" else "Закрепить") }, leadingIcon = { Icon(Icons.Default.PushPin, null) }, onClick = { menuOpen = false; onPin() })
                    DropdownMenuItem(text = { Text(if (conv.isArchived) "Вернуть из архива" else "В архив") }, leadingIcon = { Icon(Icons.Default.Archive, null) }, onClick = { menuOpen = false; onArchive() })
                    DropdownMenuItem(text = { Text(if (conv.isMuted) "Включить уведомления" else "Отключить уведомления") }, leadingIcon = { Icon(if (conv.isMuted) Icons.Default.Notifications else Icons.Default.NotificationsOff, null) }, onClick = { menuOpen = false; onMute() })
                } else {
                    DropdownMenuItem(text = { Text("Присоединиться к чату") }, leadingIcon = { Icon(Icons.Default.Login, null) }, onClick = { menuOpen = false; onOpen() })
                }
            }
        }
    }
}

@Composable
private fun ConversationListPane(controller: AppController, conversations: List<Conversation>, activeId: String?, modifier: Modifier = Modifier) {
    var query by remember { mutableStateOf("") }
    var showNewChat by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("all") }
    val syncing by controller.syncing.collectAsState()
    val listLoading by controller.conversationsLoading.collectAsState()
    val appSettings by controller.settings.collectAsState()
    val auth by controller.auth.collectAsState()
    val myId = (auth as? AuthState.LoggedIn)?.user?.id
    var peopleHits by remember { mutableStateOf<List<User>>(emptyList()) }
    var messageHits by remember { mutableStateOf<List<GlobalMessageHit>>(emptyList()) }
    var globalSearching by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val colors = convertColors
    LaunchedEffect(query, filter) { listState.scrollToItem(0) }
    LaunchedEffect(query) {
        val q = query.trim()
        if (q.length < 2) {
            peopleHits = emptyList()
            messageHits = emptyList()
            globalSearching = false
            return@LaunchedEffect
        }
        delay(280)
        globalSearching = true
        val usersDeferred = async { controller.searchUsers(q) }
        val messagesDeferred = async { controller.searchGlobalMessages(q) }
        peopleHits = usersDeferred.await().filter { it.id != myId }.take(6)
        messageHits = messagesDeferred.await().take(20)
        globalSearching = false
    }
    val actionPx = with(LocalDensity.current) { 64.dp.toPx() }
    val unarchived = conversations.filter { !it.isArchived }
    val filters = listOf(
        "all" to "Все",
        "direct" to "Личные",
        "groups" to "Группы",
        "archive" to "Архив",
        "favorites" to "Избранное",
    )
    val counts = mapOf(
        "all" to unarchived.size,
        "direct" to unarchived.count { it.type == "direct" },
        "groups" to unarchived.count { it.type == "group" },
        "archive" to conversations.count { it.isArchived },
        "favorites" to unarchived.count { it.isFavorites },
    )
    val filtered = conversations
        .filter { conv ->
            when (filter) {
                "archive" -> conv.isArchived
                "direct" -> !conv.isArchived && conv.type == "direct"
                "groups" -> !conv.isArchived && conv.type == "group"
                "favorites" -> !conv.isArchived && conv.isFavorites
                else -> !conv.isArchived
            }
        }
        .filter { conv ->
            query.isBlank() || conv.title.contains(query, ignoreCase = true) || conv.preview.contains(query, ignoreCase = true) || (conv.draft?.contains(query, ignoreCase = true) == true) || conv.otherUser?.username?.contains(query, ignoreCase = true) == true
        }
        .sortedWith(compareByDescending<Conversation> { it.isPinned }.thenByDescending { it.lastMessageAt ?: it.updatedAt })

    Box(modifier) {
        if (appSettings.themeBackdrop != "none") {
            ConvertBackdrop(appSettings.themeBackdrop, Modifier.fillMaxSize())
        }
        Column(
            Modifier.fillMaxSize()
                .background(
                    if (appSettings.themeBackdrop != "none") colors.canvas.copy(alpha = 0.10f)
                    else colors.sidebar
                ),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 14.dp, top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(10.dp).clip(CircleShape)
                                .background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent2))),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Чаты", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold, color = colors.textPrimary)
                    }
                    Spacer(Modifier.height(1.dp))
                    Text(
                        if (unarchived.isEmpty()) "Начните разговор" else "${unarchived.size} чатов · ${unarchived.sumOf { it.unreadCount }} новых",
                        style = MaterialTheme.typography.bodySmall, color = colors.textSecondary,
                    )
                }
                Surface(
                    shape = CircleShape, color = colors.surface.copy(alpha = 0.72f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                ) {
                    IconButton(onClick = { controller.refreshAll() }, enabled = !syncing, modifier = Modifier.size(42.dp)) {
                        Icon(Icons.Default.Refresh, "Обновить", tint = colors.textSecondary, modifier = Modifier.size(19.dp))
                    }
                }
                Spacer(Modifier.width(8.dp))
                val addShape = RoundedCornerShape(15.dp)
                Box(
                    Modifier.size(42.dp).clip(addShape)
                        .background(Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd)))
                        .clickable { showNewChat = true },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Default.Add, "Новый чат", tint = colors.onAccent, modifier = Modifier.size(21.dp)) }
            }
            Surface(
                shape = RoundedCornerShape(19.dp),
                color = colors.surface.copy(alpha = 0.82f),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            ) {
                androidx.compose.foundation.text.BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                    cursorBrush = Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent2)),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp),
                    decorationBox = { inner ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Search, null, tint = colors.textTertiary, modifier = Modifier.size(19.dp))
                            Spacer(Modifier.width(9.dp))
                            Box(Modifier.weight(1f)) {
                                if (query.isEmpty()) Text("Поиск чатов и людей", color = colors.textTertiary, style = MaterialTheme.typography.bodyMedium)
                                inner()
                            }
                            if (query.isNotEmpty()) {
                                Icon(
                                    Icons.Default.Close, "Очистить", tint = colors.textSecondary,
                                    modifier = Modifier.size(18.dp).clickable { query = "" },
                                )
                            }
                        }
                    },
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                filters.forEach { (key, label) ->
                    val active = filter == key
                    val count = counts[key] ?: 0
                    val chipScale by animateFloatAsState(if (active) 1f else 0.96f, spring(dampingRatio = 0.65f, stiffness = 500f), label = "chip-scale")
                    val chipShape = RoundedCornerShape(14.dp)
                    Box(
                        Modifier.graphicsLayer { scaleX = chipScale; scaleY = chipScale }
                            .clip(chipShape)
                            .then(
                                if (active) Modifier.background(Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd)))
                                else Modifier.background(colors.surface.copy(alpha = 0.55f)).border(1.dp, colors.border, chipShape)
                            )
                            .clickable { filter = key }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                label,
                                color = if (active) Color.White else colors.textSecondary,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                            )
                            if (count > 0) {
                                Spacer(Modifier.width(6.dp))
                                Box(
                                    Modifier.clip(RoundedCornerShape(9.dp))
                                        .background(if (active) Color.White.copy(alpha = 0.24f) else colors.surfaceHigh)
                                        .padding(horizontal = 6.dp, vertical = 1.dp),
                                ) {
                                    Text("$count", color = if (active) Color.White else colors.textTertiary, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
            if (filtered.isEmpty() && listLoading && conversations.isEmpty() && query.isBlank()) {
                Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    CircularProgressIndicator(color = colors.accent, strokeWidth = 2.5.dp)
                    Spacer(Modifier.height(12.dp))
                    Text("Загрузка чатов…", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
            } else {
                val hasGlobalResults = query.trim().length >= 2 && (peopleHits.isNotEmpty() || messageHits.isNotEmpty() || globalSearching)
                if (filtered.isEmpty() && !hasGlobalResults) {
                    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        Box(
                            Modifier.size(72.dp).clip(RoundedCornerShape(24.dp)).background(colors.accentSoft),
                            contentAlignment = Alignment.Center,
                        ) { Icon(if (filter == "archive") Icons.Default.Archive else Icons.Default.ChatBubbleOutline, null, Modifier.size(34.dp), tint = colors.accent) }
                        Spacer(Modifier.height(14.dp))
                        Text(
                            when {
                                query.isNotBlank() -> "Ничего не найдено"
                                filter == "archive" -> "Архив пуст"
                                else -> "Чатов пока нет"
                            },
                            fontWeight = FontWeight.Bold, color = colors.textPrimary,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (filter == "archive") "Сюда попадают чаты, которые вы убрали из списка." else "Создайте личный диалог или группу.",
                            style = MaterialTheme.typography.bodySmall, color = colors.textSecondary,
                        )
                    }
                }
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 2.dp, bottom = 18.dp)) {
                    if (query.trim().length >= 2) {
                        item(key = "search-people-header") {
                            Row(Modifier.padding(start = 22.dp, end = 16.dp, top = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Люди", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                if (globalSearching) Text("поиск…", style = MaterialTheme.typography.labelSmall, color = colors.textTertiary)
                            }
                        }
                        if (!globalSearching && peopleHits.isEmpty()) {
                            item(key = "search-people-empty") { Text("Пользователи не найдены", style = MaterialTheme.typography.bodySmall, color = colors.textTertiary, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp)) }
                        }
                        items(peopleHits.size, key = { "search-user-${peopleHits[it].id}" }) { idx ->
                            val hit = peopleHits[idx]
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp).clip(RoundedCornerShape(16.dp))
                                    .background(colors.surface.copy(alpha = 0.78f))
                                    .clickable { controller.startDirect(hit); query = ""; filter = "all" }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Avatar(hit.displayNameOrUsername, 42, hit.avatarUrl, frame = hit.avatarFrame)
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(hit.displayNameOrUsername, color = parseHexColor(hit.nicknameColorHex) ?: colors.textPrimary, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("@${hit.username}" + (if (hit.remote) " · федеративный пользователь" else ""), style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Icon(Icons.Default.ChatBubbleOutline, null, tint = colors.accent, modifier = Modifier.size(18.dp))
                            }
                        }
                        item(key = "search-messages-header") {
                            Row(Modifier.padding(start = 22.dp, end = 16.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("Сообщения", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                if (globalSearching) Text("поиск…", style = MaterialTheme.typography.labelSmall, color = colors.textTertiary)
                            }
                        }
                        if (!globalSearching && messageHits.isEmpty()) {
                            item(key = "search-messages-empty") { Text("Совпадений в чатах нет", style = MaterialTheme.typography.bodySmall, color = colors.textTertiary, modifier = Modifier.padding(horizontal = 22.dp, vertical = 6.dp)) }
                        }
                        items(messageHits.size, key = { "search-msg-${messageHits[it].message.id}" }) { idx ->
                            val hit = messageHits[idx]
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp).clip(RoundedCornerShape(16.dp))
                                    .background(colors.surface.copy(alpha = 0.78f))
                                    .clickable { query = ""; filter = "all"; controller.openConversationAt(hit.conversation, hit.message.id) }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(hit.conversation.title, color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(hit.message.senderName, color = colors.textTertiary, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                                }
                                Text(hit.readable.replace('\n', ' '), color = colors.textSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (filtered.isNotEmpty()) {
                            item(key = "search-chats-header") { Text("Чаты", style = MaterialTheme.typography.labelMedium, color = colors.textSecondary, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 22.dp, top = 12.dp, bottom = 4.dp)) }
                        }
                    }
                    itemsIndexed(filtered, key = { _, conv -> "conv-${conv.id}" }) { index, conv ->
                        val prev = filtered.getOrNull(index - 1)
                        val pinnedNow = conv.isPinned && conv.joined
                        val pinnedPrev = prev?.let { it.isPinned && it.joined } == true
                        if (index == 0 || (pinnedNow && !pinnedPrev) || (!pinnedNow && pinnedPrev && filtered.indexOfFirst { c -> c.isPinned && c.joined } >= 0)) {
                            val label = if (pinnedNow && !pinnedPrev) "Закреплённые" else if (pinnedPrev && !pinnedNow) "Все чаты" else if (pinnedNow) "Закреплённые" else "Все чаты"
                            if (index == 0 || pinnedNow != pinnedPrev) {
                                Row(Modifier.padding(start = 22.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(5.dp).clip(CircleShape).background(colors.accent))
                                    Spacer(Modifier.width(7.dp))
                                    Text(label, style = MaterialTheme.typography.labelMedium, color = colors.textSecondary, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                        SwipeableChatRow(
                            conv = conv,
                            selected = conv.id == activeId,
                            actionPx = actionPx,
                            index = index,
                            animated = appSettings.animations,
                            onOpen = { controller.openConversation(conv) },
                            onPin = { controller.togglePinned(conv) },
                            onArchive = { controller.toggleArchived(conv) },
                            onMute = { controller.toggleMute(conv) },
                        )
                    }
                }
            }
        }
    }
    if (showNewChat) NewChatDialog(controller) { showNewChat = false }
}

private fun formatShortTime(iso: String?): String {
    if (iso.isNullOrBlank()) return ""
    // The server sends UTC ISO timestamps; show them in the device time zone and add the date for older items.
    return runCatching {
        val zone = kotlinx.datetime.TimeZone.currentSystemDefault()
        val instant = kotlinx.datetime.Instant.parse(iso)
        val dateTime = instant.toLocalDateTime(zone)
        val today = kotlinx.datetime.Clock.System.now().toLocalDateTime(zone).date
        val hh = dateTime.hour.toString().padStart(2, '0')
        val mm = dateTime.minute.toString().padStart(2, '0')
        if (dateTime.date == today) "$hh:$mm" else "${dateTime.dayOfMonth.toString().padStart(2, '0')}.${dateTime.monthNumber.toString().padStart(2, '0')}"
    }.getOrElse { if (iso.length >= 16) iso.substring(11, 16) else iso }
}

@Composable
private fun NewChatDialog(controller: AppController, onDismiss: () -> Unit) {
    var groupMode by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<User>>(emptyList()) }
    var groupName by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<List<User>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(query) {
        if (query.trim().length < 1) { results = emptyList(); return@LaunchedEffect }
        searching = true
        delay(300)
        results = controller.searchUsers(query.trim())
        searching = false
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (groupMode) "Новая группа" else "Новый чат", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !groupMode, onClick = { groupMode = false }, label = { Text("Личный") })
                    FilterChip(selected = groupMode, onClick = { groupMode = true }, label = { Text("Группа") })
                }
                if (groupMode) {
                    OutlinedTextField(groupName, { groupName = it }, label = { Text("Название группы") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (selected.isNotEmpty()) Text("Выбрано: ${selected.size} (включая федеративных пользователей)", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedTextField(query, { query = it }, label = { Text("Имя или @username — поиск по вашему узлу и федерации") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(results, key = { it.id }) { u ->
                        Row(Modifier.fillMaxWidth().clickable {
                            if (groupMode) {
                                selected = if (selected.any { it.id == u.id }) selected.filterNot { it.id == u.id } else selected + u
                            } else {
                                onDismiss()
                                controller.startDirect(u)
                            }
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(u.displayNameOrUsername, 38, u.avatarUrl, frame = u.avatarFrame)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(u.displayNameOrUsername, fontWeight = FontWeight.Medium)
                                val where = if (u.remote) "федеративный пользователь" else "этот узел"
                                Text("@${u.username} · $where", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (groupMode) Checkbox(checked = selected.any { it.id == u.id }, onCheckedChange = null)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                    if (groupMode) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val localIds = selected.filter { !it.remote }.map { it.id }
                                val addresses = selected.filter { it.remote }.mapNotNull { it.address?.takeIf { a -> a.isNotBlank() } }
                                controller.createGroup(groupName, localIds, addresses) { onDismiss() }
                            },
                            enabled = groupName.isNotBlank(),
                        ) { Text(if (selected.isEmpty()) "Создать пустую группу" else "Создать группу") }
                    }
                }
            }
        }
    }
}

private fun formatDurationSeconds(seconds: Int): String {
    val safe = seconds.coerceAtLeast(0)
    return "${safe / 60}:${(safe % 60).toString().padStart(2, '0')}"
}

/** Human-friendly one-line preview: voice notes, circles and files never leak raw URLs into reply quotes. */
private fun previewOfMessage(message: Message): String {
    if (message.deleted) return "Сообщение удалено"
    return when (message.type) {
        "voice", "audio" -> "Голосовое сообщение"
        "video_note" -> "Видеосообщение (кружок)"
        "video" -> "Видео"
        "image" -> "Изображение"
        "file" -> message.attachments.firstOrNull()?.fileName?.let { "Файл: $it" } ?: "Файл"
        "poll" -> "Опрос"
        else -> {
            val raw = message.content.trim()
            val fileMatch = Regex("^📎\\s*\\[([^\\]]+)]\\([^)]+\\)$").find(raw)
            when {
                fileMatch != null -> "Файл: ${fileMatch.groupValues[1]}"
                raw.startsWith("![") && raw.contains("](") -> "Изображение"
                raw.startsWith("http://") || raw.startsWith("https://") -> "Вложение"
                raw.isBlank() && message.attachments.isNotEmpty() -> message.attachments.first().fileName
                else -> raw.take(120)
            }
        }
    }
}

@Composable
private fun ChatPane(controller: AppController, conv: Conversation, me: User) {
    val messages by controller.messages.collectAsState()
    val loading by controller.messagesLoading.collectAsState()
    val hasMore by controller.hasMore.collectAsState()
    val loadingOlder by controller.loadingOlder.collectAsState()
    val typingMap by controller.typing.collectAsState()
    val appSettings by controller.settings.collectAsState()
    val focusMessageId by controller.focusMessageId.collectAsState()
    val colors = convertColors
    val messageTextSize = when (appSettings.messageTextSize) { "sm" -> 13.5f; "lg" -> 16.5f; else -> 14.5f }
    var text by remember(conv.id) { mutableStateOf("") }
    var replyTo by remember(conv.id) { mutableStateOf<Message?>(null) }
    var editing by remember(conv.id) { mutableStateOf<Message?>(null) }
    var reactionTarget by remember { mutableStateOf<Message?>(null) }
    var forwardTargets by remember { mutableStateOf<List<Message>>(emptyList()) }
    var selectionMode by remember(conv.id) { mutableStateOf(false) }
    var selectedMessageIds by remember(conv.id) { mutableStateOf<Set<String>>(emptySet()) }
    var showManage by remember { mutableStateOf(false) }
    var showAssistant by remember(conv.id) { mutableStateOf(false) }
    var peerProfile by remember { mutableStateOf<User?>(null) }
    var showSearch by remember(conv.id) { mutableStateOf(false) }
    var searchQuery by remember(conv.id) { mutableStateOf("") }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val pickFile = rememberFilePicker { file -> if (file != null) controller.uploadAndSend(file, replyTo?.id) { replyTo = null } }
    val pickPhoto = rememberPhotoPicker { file -> if (file != null) controller.uploadAndSend(file, replyTo?.id) { replyTo = null } }
    val pickCircle = rememberVideoNotePicker { file -> if (file != null) controller.uploadAndSend(file, replyTo?.id, "video_note") { replyTo = null } }
    val recorder = remember(conv.id) { VoiceRecorder() }
    val player = remember(conv.id) { AudioPlayer() }
    var recording by remember(conv.id) { mutableStateOf(false) }
    var recordSeconds by remember(conv.id) { mutableStateOf(0) }
    var recError by remember(conv.id) { mutableStateOf<String?>(null) }
    var playingMessageId by remember(conv.id) { mutableStateOf<String?>(null) }
    var attachOpen by remember { mutableStateOf(false) }
    var showEmoji by remember { mutableStateOf(false) }
    val recordingNow by rememberUpdatedState(recording)
    val requestMic = rememberPermissionRequest("microphone") { granted ->
        if (!granted) recError = "Разрешите доступ к микрофону в настройках приложения"
        else if (recorder.start()) { recError = null; recording = true; recordSeconds = 0 }
        else recError = "Не удалось начать запись на этом устройстве"
    }
    val requestCameraForCircle = rememberPermissionRequest("camera") { granted ->
        if (!granted) recError = "Разрешите доступ к камере в настройках приложения" else pickCircle()
    }
    val requestCameraForPhoto = rememberPermissionRequest("camera") { granted ->
        if (!granted) recError = "Разрешите доступ к камере в настройках приложения" else pickPhoto()
    }
    val stopRecordingAndSend = {
        if (recording) {
            recording = false
            val file = recorder.stop()
            if (file != null) controller.uploadAndSend(file, replyTo?.id, "voice") { replyTo = null }
        }
    }
    DisposableEffect(conv.id) {
        onDispose {
            runCatching { recorder.cancel() }
            runCatching { player.stop() }
        }
    }
    LaunchedEffect(recording) {
        if (recording) {
            while (recording) {
                delay(1000)
                recordSeconds += 1
                if (recordSeconds >= 300) {
                    recording = false
                    val file = recorder.stop()
                    if (file != null) controller.uploadAndSend(file, replyTo?.id, "voice") { replyTo = null }
                }
            }
        }
    }
    val typingNames = typingMap[conv.id].orEmpty().filter { it != me.id }
    val canSend = conv.joined
    val visibleMessages = if (searchQuery.isBlank()) messages else messages.filter { m ->
        m.content.contains(searchQuery.trim(), ignoreCase = true) ||
            m.senderName.contains(searchQuery.trim(), ignoreCase = true)
    }
    val friendTarget = if (conv.isDirect) (conv.otherUser?.id ?: conv.memberIds.firstOrNull { it != me.id }) else null
    var friendStatus by remember(conv.id) { mutableStateOf("loading") }
    var friendRefresh by remember(conv.id) { mutableStateOf(0) }
    LaunchedEffect(conv.id, friendRefresh) {
        if (friendTarget == null) { friendStatus = "none"; return@LaunchedEffect }
        val fl = runCatching { controller.api.friends() }.getOrDefault(emptyList())
        if (fl.any { it.id == friendTarget }) {
            friendStatus = "friend"
        } else {
            val inc = runCatching { controller.api.incomingFriendRequests() }.getOrDefault(emptyList())
            friendStatus = when {
                inc.any { it.id == friendTarget } -> "incoming"
                friendStatus == "outgoing" -> "outgoing"
                else -> "none"
            }
        }
    }

    var focusPages by remember(conv.id) { mutableStateOf(0) }
    LaunchedEffect(messages.size, conv.id) {
        if (searchQuery.isBlank() && focusMessageId == null && messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }
    LaunchedEffect(messages, focusMessageId, hasMore, loading, loadingOlder, conv.id) {
        val target = focusMessageId ?: return@LaunchedEffect
        if (loading) return@LaunchedEffect
        val index = messages.indexOfFirst { it.id == target }
        if (index >= 0) {
            focusPages = 0
            listState.animateScrollToItem(index + 1)
            controller.clearFocusMessage()
        } else if (hasMore && !loadingOlder && focusPages < 10) {
            focusPages += 1
            controller.loadOlderMessages()
        } else if (!hasMore) {
            focusPages = 0
            controller.clearFocusMessage()
        }
    }

    Column(Modifier.fillMaxSize()) {
        Surface(color = convertColors.sidebar.copy(alpha = 0.86f), tonalElevation = 0.dp) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val colors = convertColors
                IconButton(onClick = { controller.closeConversation() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                Avatar(
                    conv.title, 40, conv.avatarUrl ?: conv.otherUser?.avatarUrl,
                    frame = if (conv.isDirect) conv.otherUser?.avatarFrame else null,
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        conv.title, style = MaterialTheme.typography.titleMedium,
                        color = (if (conv.isDirect) parseHexColor(conv.otherUser?.nicknameColorHex) else null) ?: colors.textPrimary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                    )
                    Text(
                        when {
                            typingNames.isNotEmpty() -> "печатает…"
                            conv.type == "direct" -> if (conv.otherUser?.isOnline == true) "в сети" else "не в сети"
                            else -> "${conv.memberIds.size} участников"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (typingNames.isNotEmpty() || (conv.type == "direct" && conv.otherUser?.isOnline == true)) colors.accent else colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // Primary actions stay in the bar; secondary ones live in the ⋮ menu to keep the title readable on phones.
                IconButton(onClick = { showSearch = !showSearch; if (!showSearch) searchQuery = "" }) {
                    Icon(if (showSearch) Icons.Default.Close else Icons.Default.Search, "Поиск в чате", tint = if (showSearch) colors.accent else colors.textSecondary)
                }
                if (friendTarget != null && friendStatus == "none") {
                    IconButton(onClick = {
                        friendStatus = "outgoing"
                        controller.sendFriendRequest(friendTarget, conv.otherUser?.address) { friendRefresh++ }
                    }) { Icon(Icons.Default.PersonAdd, "Добавить в друзья", tint = colors.textSecondary) }
                } else if (friendTarget != null && friendStatus == "incoming") {
                    IconButton(onClick = { controller.acceptFriendRequestFrom(friendTarget) { friendRefresh++ } }) {
                        Icon(Icons.Default.Check, "Принять заявку в друзья", tint = colors.accent)
                    }
                }
                IconButton(onClick = { controller.startCall(conv, "audio") }, enabled = conv.joined) { Icon(Icons.Default.Call, "Аудиозвонок", tint = colors.textSecondary) }
                IconButton(onClick = { controller.startCall(conv, "video") }, enabled = conv.joined) { Icon(Icons.Default.Videocam, "Видеозвонок", tint = colors.textSecondary) }
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Меню", tint = colors.textSecondary) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        if (friendTarget != null && friendStatus != "friend") {
                            DropdownMenuItem(
                                text = { Text(when (friendStatus) {
                                    "incoming" -> "Принять заявку в друзья"
                                    "outgoing" -> "Заявка отправлена"
                                    else -> "Добавить в друзья"
                                }) },
                                enabled = friendStatus != "outgoing",
                                onClick = {
                                    menu = false
                                    if (friendStatus == "incoming") {
                                        controller.acceptFriendRequestFrom(friendTarget) { friendRefresh++ }
                                    } else {
                                        friendStatus = "outgoing"
                                        controller.sendFriendRequest(friendTarget, conv.otherUser?.address) { friendRefresh++ }
                                    }
                                },
                                leadingIcon = { Icon(if (friendStatus == "incoming") Icons.Default.Check else Icons.Default.PersonAdd, null) },
                            )
                        }
                        if (conv.isDirect && conv.otherUser != null) {
                            DropdownMenuItem(
                                text = { Text("Профиль и безопасность") },
                                onClick = { menu = false; peerProfile = conv.otherUser },
                                leadingIcon = { Icon(Icons.Default.Person, null) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (conv.isMuted) "Включить звук" else "Отключить звук") },
                            onClick = { menu = false; controller.toggleMute(conv) },
                            leadingIcon = { Icon(if (conv.isMuted) Icons.Default.Notifications else Icons.Default.NotificationsOff, null) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (conv.isPinned) "Открепить чат" else "Закрепить чат") },
                            onClick = { menu = false; controller.togglePinned(conv) },
                            leadingIcon = { Icon(Icons.Default.PushPin, null) },
                        )
                        DropdownMenuItem(
                            text = { Text(if (conv.isArchived) "Вернуть из архива" else "В архив") },
                            onClick = { menu = false; controller.toggleArchived(conv) },
                            leadingIcon = { Icon(Icons.Default.Archive, null) },
                        )
                        if (conv.type != "direct") {
                            DropdownMenuItem(
                                text = { Text("Участники и название") },
                                onClick = { menu = false; showManage = true },
                                leadingIcon = { Icon(Icons.Default.Group, null) },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (conv.type == "direct" || conv.type == "public") "Удалить из списка" else "Покинуть чат") },
                            onClick = { menu = false; controller.leaveConversation(conv) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Logout, null) },
                        )
                        if (conv.type != "direct" && conv.createdBy == me.id) {
                            DropdownMenuItem(
                                text = { Text("Удалить чат для всех") },
                                onClick = { menu = false; controller.deleteConversation(conv) },
                                leadingIcon = { Icon(Icons.Default.Delete, null) },
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = convertColors.border)
        AnimatedVisibility(visible = showSearch) {
            Surface(color = colors.sidebar.copy(alpha = 0.82f), tonalElevation = 0.dp) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(16.dp), color = colors.surface.copy(alpha = 0.9f),
                        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                        modifier = Modifier.weight(1f),
                    ) {
                        androidx.compose.foundation.text.BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                            cursorBrush = Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent2)),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            decorationBox = { inner ->
                                Box {
                                    if (searchQuery.isEmpty()) Text("Поиск по сообщениям", color = colors.textTertiary, style = MaterialTheme.typography.bodyMedium)
                                    inner()
                                }
                            },
                        )
                    }
                    if (searchQuery.isNotBlank()) {
                        Text("${visibleMessages.size}", color = colors.accent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                    }
                    TextButton(onClick = { showSearch = false; searchQuery = "" }) { Text("Закрыть", color = colors.textSecondary, fontSize = 12.sp) }
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (selectionMode) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surface.copy(alpha = 0.95f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                    shadowElevation = 10.dp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp),
                ) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Выбрано: ${selectedMessageIds.size}", color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        TextButton(onClick = { selectionMode = false; selectedMessageIds = emptySet() }) { Text("Отмена", fontSize = 12.sp) }
                        Button(
                            onClick = {
                                val selected = messages.filter { it.id in selectedMessageIds }
                                if (selected.isNotEmpty()) forwardTargets = selected
                            },
                            enabled = selectedMessageIds.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) { Text("Переслать", fontSize = 12.sp) }
                    }
                }
            }
            if (loading && messages.isEmpty()) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else if (searchQuery.isNotBlank() && visibleMessages.isEmpty()) {
                Text("Ничего не найдено", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (messages.isEmpty()) {
                Text("Сообщений пока нет. Напишите первым!", Modifier.align(Alignment.Center), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        if (hasMore) {
                            Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                                TextButton(onClick = { controller.loadOlderMessages() }, enabled = !loadingOlder) { Text(if (loadingOlder) "Загрузка…" else "Загрузить ещё") }
                            }
                        }
                    }
                    items(visibleMessages, key = { it.id }) { message ->
                        MessageRow(
                            message = message,
                            me = me,
                            showSender = conv.type != "direct" && message.senderId != me.id,
                            onReply = { replyTo = message; editing = null },
                            onEdit = { editing = message; replyTo = null; text = message.content },
                            onDelete = { controller.deleteMessage(message.id) },
                            onForward = { forwardTargets = listOf(message) },
                            onCopy = { controller.copyMessageText(message.content) },
                            onFix = { controller.fixMessage(message) },
                            onPin = { controller.toggleMessagePin(message) },
                            pinned = conv.pinnedMessageId == message.id,
                            selectionMode = selectionMode,
                            selected = message.id in selectedMessageIds,
                            onToggleSelect = {
                                selectedMessageIds = if (message.id in selectedMessageIds) selectedMessageIds - message.id else selectedMessageIds + message.id
                            },
                            onSelect = {
                                selectionMode = true
                                selectedMessageIds = setOf(message.id)
                            },
                            onReact = { emoji -> controller.toggleReaction(message, emoji) },
                            onFavorite = { controller.addMessageToFavorites(message) },
                            onAddReaction = { reactionTarget = message },
                            onVote = { index -> controller.votePoll(message.id, index) },
                            contentSizeSp = messageTextSize,
                            playing = playingMessageId == message.id,
                            onPlayVoice = {
                                if (playingMessageId == message.id) {
                                    player.stop()
                                    playingMessageId = null
                                } else {
                                    val audioUrl = message.content.ifBlank { message.attachments.firstOrNull()?.url ?: "" }
                                    if (audioUrl.isNotBlank()) {
                                        playingMessageId = message.id
                                        player.play(audioUrl) { if (playingMessageId == message.id) playingMessageId = null }
                                    }
                                }
                            },
                        )
                    }
                    if (typingNames.isNotEmpty()) {
                        item {
                            Text("${conv.title.substringBefore(' ')} печатает…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(6.dp))
                        }
                    }
                }
            }
        }
        if (!canSend) {
            Surface(tonalElevation = 2.dp) {
                Text("Вступите в комнату, чтобы отправлять сообщения", Modifier.fillMaxWidth().padding(14.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            val colors = convertColors
            Surface(color = colors.canvas.copy(alpha = 0.88f), tonalElevation = 0.dp, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
                Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 10.dp, top = 6.dp, bottom = 10.dp)) {
                    val reply = replyTo
                    val edit = editing
                    if (reply != null || edit != null) {
                        Surface(
                            color = colors.surface, shape = RoundedCornerShape(16.dp), border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.width(3.dp).height(32.dp).clip(RoundedCornerShape(3.dp)).background(Brush.verticalGradient(listOf(colors.gradientStart, colors.accent2))))
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(if (edit != null) "Редактирование" else "Ответ · ${reply?.senderName ?: ""}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold, color = colors.accent)
                                    Text(previewOfMessage(edit ?: reply!!).take(100), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                                }
                                IconButton(onClick = { replyTo = null; editing = null; text = "" }) { Icon(Icons.Default.Close, "Отмена", tint = colors.textSecondary) }
                            }
                        }
                    }
                    if (recError != null) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(recError ?: "", style = MaterialTheme.typography.bodySmall, color = colors.danger, modifier = Modifier.weight(1f))
                            TextButton(onClick = { recError = null }) { Text("Скрыть", color = colors.textSecondary, fontSize = 12.sp) }
                        }
                    }
                    if (recording) {
                        Surface(
                            color = colors.surface, shape = RoundedCornerShape(22.dp), border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(10.dp).clip(CircleShape).background(colors.danger))
                                Spacer(Modifier.width(10.dp))
                                Text(formatDurationSeconds(recordSeconds), color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Spacer(Modifier.width(10.dp))
                                Text("Запись голосового…", color = colors.textSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                IconButton(onClick = { recording = false; recorder.cancel(); recordSeconds = 0 }, modifier = Modifier.size(40.dp)) {
                                    Box(Modifier.size(36.dp).clip(CircleShape).background(colors.surfaceAlt), contentAlignment = Alignment.Center) {
                                        Icon(Icons.Default.Close, "Отменить запись", tint = colors.textSecondary, modifier = Modifier.size(18.dp))
                                    }
                                }
                                Spacer(Modifier.width(6.dp))
                                Box(
                                    Modifier.size(40.dp).clip(CircleShape).background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))).clickable { stopRecordingAndSend() },
                                    contentAlignment = Alignment.Center,
                                ) { Icon(Icons.AutoMirrored.Filled.Send, "Отправить голосовое", tint = Color.White, modifier = Modifier.size(18.dp)) }
                            }
                        }
                    }
                    Row(verticalAlignment = Alignment.Bottom) {
                        if (conv.type != "direct" && !conv.isFavorites && conv.features.assistant) {
                            IconButton(onClick = { showAssistant = true }, enabled = !recording, modifier = Modifier.size(46.dp)) {
                                Icon(Icons.Default.SmartToy, "Помощник комнаты", tint = colors.accent)
                            }
                        }
                        Box {
                            IconButton(onClick = { attachOpen = true }, enabled = !recording, modifier = Modifier.size(46.dp)) { Icon(Icons.Default.AttachFile, "Прикрепить", tint = colors.textSecondary) }
                            DropdownMenu(expanded = attachOpen, onDismissRequest = { attachOpen = false }) {
                                DropdownMenuItem(
                                    text = { Column { Text("Кружок"); Text("Видеосообщение до 60 секунд", style = MaterialTheme.typography.labelSmall, color = colors.textTertiary) } },
                                    leadingIcon = { Icon(Icons.Default.Videocam, null, tint = colors.accent) },
                                    onClick = { attachOpen = false; requestCameraForCircle() },
                                )
                                DropdownMenuItem(
                                    text = { Column { Text("Фото и видео"); Text("Из галереи или проводника", style = MaterialTheme.typography.labelSmall, color = colors.textTertiary) } },
                                    leadingIcon = { Icon(Icons.Default.Image, null, tint = colors.accent2) },
                                    onClick = { attachOpen = false; pickFile() },
                                )
                                DropdownMenuItem(
                                    text = { Column { Text("Камера"); Text("Сделать снимок", style = MaterialTheme.typography.labelSmall, color = colors.textTertiary) } },
                                    leadingIcon = { Icon(Icons.Default.PhotoCamera, null, tint = colors.success) },
                                    onClick = { attachOpen = false; requestCameraForPhoto() },
                                )
                                DropdownMenuItem(
                                    text = { Column { Text("Файл"); Text("Документ до 50 МБ", style = MaterialTheme.typography.labelSmall, color = colors.textTertiary) } },
                                    leadingIcon = { Icon(Icons.Default.InsertDriveFile, null, tint = Color(0xFFFFB454)) },
                                    onClick = { attachOpen = false; pickFile() },
                                )
                            }
                        }
                        OutlinedTextField(
                            value = text,
                            onValueChange = { value ->
                                text = value
                                if (value.isNotBlank()) {
                                    scope.launch { delay(700); if (text.isNotBlank()) controller.sendTyping() }
                                }
                            },
                            enabled = !recording,
                            placeholder = { Text(if (recording) "Идёт запись голосового сообщения…" else if (editing != null) "Изменить сообщение…" else "Написать сообщение…", color = colors.textTertiary) },
                            trailingIcon = {
                                IconButton(onClick = { showEmoji = true }, enabled = !recording, modifier = Modifier.size(40.dp)) {
                                    Icon(if (showEmoji) Icons.Default.Keyboard else Icons.Default.EmojiEmotions, "Эмодзи", tint = colors.textSecondary, modifier = Modifier.size(21.dp))
                                }
                            },
                            maxLines = 5,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(24.dp),
                            textStyle = MaterialTheme.typography.bodyMedium,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = colors.accent.copy(alpha = 0.6f),
                                unfocusedBorderColor = colors.border,
                                disabledBorderColor = colors.border,
                                focusedContainerColor = colors.surface,
                                unfocusedContainerColor = colors.surface,
                                disabledContainerColor = colors.surface,
                                cursorColor = colors.accent,
                                focusedTextColor = colors.textPrimary,
                                unfocusedTextColor = colors.textPrimary,
                                disabledTextColor = colors.textSecondary,
                            ),
                        )
                        Spacer(Modifier.width(6.dp))
                        val canSubmit = (text.isNotBlank() || editing != null) && !recording
                        if (recording) {
                            Box(
                                Modifier.size(46.dp).clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd)))
                                    .clickable { stopRecordingAndSend() },
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.AutoMirrored.Filled.Send, "Отправить голосовое", tint = Color.White, modifier = Modifier.size(20.dp)) }
                        } else if (canSubmit) {
                            Box(
                                Modifier.size(46.dp).clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd)))
                                    .clickable {
                                        val currentText = text
                                        val editMessage = editing
                                        val replyMessage = replyTo
                                        text = ""
                                        if (editMessage != null) {
                                            editing = null
                                            controller.sendMessage(currentText, editingId = editMessage.id, onError = {
                                                if (text.isBlank()) text = currentText
                                            })
                                        } else {
                                            replyTo = null
                                            controller.sendMessage(currentText, replyToId = replyMessage?.id, onError = {
                                                if (text.isBlank()) text = currentText
                                            })
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.AutoMirrored.Filled.Send, "Отправить", tint = Color.White, modifier = Modifier.size(20.dp)) }
                        } else {
                            // One hold-to-record button: quick tap locks a voice note, holding 3 seconds switches to a circle.
                            Box(
                                Modifier.size(46.dp).clip(CircleShape)
                                    .background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd)))
                                    .pointerInput(conv.id) {
                                        awaitEachGesture {
                                            val down = awaitFirstDown(requireUnconsumed = false)
                                            down.consume()
                                            val mark = TimeSource.Monotonic.markNow()
                                            requestMic()
                                            val released = withTimeoutOrNull(3000) {
                                                while (true) {
                                                    val event = awaitPointerEvent()
                                                    event.changes.forEach { it.consume() }
                                                    val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                                                    if (change == null || !change.pressed) break
                                                }
                                                true
                                            }
                                            if (released == null) {
                                                // Held for 3 seconds while still pressed: switch the same gesture to a circle.
                                                if (recordingNow) {
                                                    recording = false
                                                    recorder.cancel()
                                                    recordSeconds = 0
                                                }
                                                requestCameraForCircle()
                                            } else if (mark.elapsedNow().inWholeMilliseconds >= 250 && recordingNow) {
                                                stopRecordingAndSend()
                                            }
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.Default.Mic, "Голосовое или кружок: удерживайте 3 секунды", tint = Color.White, modifier = Modifier.size(21.dp)) }
                        }
                    }
                }
            }
        }
    }

    if (showEmoji) {
        EmojiPickerDialog(
            onDismiss = { showEmoji = false },
            onPick = { emoji -> text = text + emoji },
        )
    }

    reactionTarget?.let { target ->
        ReactionPickerDialog(onDismiss = { reactionTarget = null }) { emoji ->
            controller.toggleReaction(target, emoji)
            reactionTarget = null
        }
    }
    if (showManage) MembersDialog(controller, conv, me) { showManage = false }
    if (showAssistant) RoomAssistantDialog(controller, conv) { showAssistant = false }
    peerProfile?.let { target -> PeerProfileDialog(controller, target, me) { peerProfile = null } }
    if (forwardTargets.isNotEmpty()) {
        ForwardMessageDialog(controller, forwardTargets) {
            forwardTargets = emptyList()
            selectionMode = false
            selectedMessageIds = emptySet()
        }
    }
}

private val EMOJI_CATEGORIES: List<Pair<String, List<String>>> = listOf(
    "Популярные" to listOf("👍", "❤️", "😂", "😮", "😢", "🔥", "👏", "🙏", "🤔", "😍", "🤯", "😱", "😴", "🤮", "💯", "🎉", "🤝", "👎", "😁", "😘", "🤗", "😊", "😎", "🥳"),
    "Эмоции" to listOf("😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂", "🙂", "🙃", "😉", "😊", "😇", "🥰", "😍", "🤩", "😘", "😗", "😚", "😙", "😋", "😛", "😜", "🤪", "😝", "🤑", "🤗", "🤭", "🤫", "🤔", "🤐", "🤨", "😐", "😑", "😶", "😏", "😒", "🙄", "😬", "🤥", "😌", "😔", "😪", "🤤", "😴", "😷", "🤒", "🤕", "🤢", "🤮", "🤧", "🥵", "🥶", "😵", "😵‍💫", "🤯", "🤠", "🥳", "😎", "🤓", "🧐"),
    "Жесты" to listOf("👋", "🤚", "🖐", "✋", "🖖", "👌", "🤌", "🤏", "✌️", "🤞", "🤟", "🤘", "🤙", "👈", "👉", "👆", "👇", "☝️", "👍", "👎", "✊", "👊", "🤛", "🤜", "👏", "🙌", "👐", "🤲", "🤝", "🙏", "✍️", "💪", "🦾", "👂", "👃"),
    "Животные" to listOf("🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼", "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵", "🙈", "🙉", "🙊", "🐔", "🐧", "🐦", "🐤", "🦆", "🦅", "🦉", "🐺", "🐴", "🦄", "🐝", "🐛", "🦋", "🐌", "🐞", "🐢", "🐍", "🐙", "🦑", "🦐", "🦀", "🐬"),
    "Еда" to listOf("🍏", "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓", "🍒", "🍑", "🥭", "🍍", "🥝", "🍅", "🥑", "🥦", "🌶", "🌽", "🥕", "🍞", "🥐", "🧀", "🥚", "🍳", "🥓", "🍔", "🍟", "🍕", "🌭", "🌮", "🥗", "🍝", "🍜", "🍣", "🍱", "🍰", "🎂", "🍫", "🍿", "☕️", "🍵", "🥤", "🍺", "🍷"),
    "Символы" to listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "💔", "❣️", "💕", "💞", "💓", "💗", "💖", "💘", "💝", "💯", "✅", "❌", "⚠️", "⭐️", "🔥", "✨", "🎉", "🎊", "🎁", "🏆", "🥇", "⚽️", "🏀", "🎮", "🎲", "🎵", "🎶", "⏰", "💡", "📌", "📍", "📎", "🔗", "🔒", "🔔", "💬", "💤"),
)

@Composable
private fun EmojiPickerDialog(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val colors = convertColors
    var category by remember { mutableStateOf(EMOJI_CATEGORIES.first().first) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = colors.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
            shadowElevation = 12.dp,
            modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Эмодзи", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = colors.textPrimary, modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Закрыть", tint = colors.textSecondary) }
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    EMOJI_CATEGORIES.forEach { (name, _) ->
                        val active = category == name
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) colors.accentSoft else Color.Transparent,
                            modifier = Modifier.clickable { category = name },
                        ) {
                            Text(name, Modifier.padding(horizontal = 11.dp, vertical = 7.dp), color = if (active) colors.accent else colors.textSecondary, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                val emojis = EMOJI_CATEGORIES.firstOrNull { it.first == category }?.second ?: emptyList()
                LazyVerticalGrid(
                    columns = GridCells.Fixed(8),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp).padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(count = emojis.size) { index ->
                        val emoji = emojis[index]
                        Box(
                            Modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).clickable {
                                onPick(emoji)
                            },
                            contentAlignment = Alignment.Center,
                        ) { Text(emoji, fontSize = 22.sp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceBubble(mine: Boolean, playing: Boolean, hasUrl: Boolean, onPlay: () -> Unit) {
    val colors = convertColors
    val fg = if (mine) colors.bubbleOutText else colors.bubbleInText
    Row(Modifier.widthIn(min = 200.dp, max = 300.dp).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(42.dp).clip(CircleShape)
                .background(if (mine) Color.White.copy(alpha = 0.22f) else colors.accentSoft)
                .clickable(enabled = hasUrl) { onPlay() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                if (playing) "Пауза" else "Воспроизвести голосовое",
                tint = if (mine) Color.White else colors.accent,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(if (playing) "Воспроизведение…" else "Голосовое сообщение", color = fg, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
            Spacer(Modifier.height(5.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
                val heights = listOf(6, 11, 16, 9, 14, 8, 12, 17, 10, 15, 7, 13, 9, 16, 8, 12, 10, 6, 14, 9)
                heights.forEachIndexed { index, h ->
                    val active = playing && index < (heights.size * 2) / 3
                    Box(
                        Modifier.width(3.dp).height(h.dp).clip(RoundedCornerShape(2.dp))
                            .background(if (active) (if (mine) Color.White else colors.accent) else fg.copy(alpha = 0.32f)),
                    )
                }
            }
        }
    }
}

@Composable
private fun MediaCard(title: String, subtitle: String, icon: androidx.compose.ui.graphics.vector.ImageVector, mine: Boolean, onClick: () -> Unit) {
    val colors = convertColors
    val fg = if (mine) colors.bubbleOutText else colors.bubbleInText
    Row(
        Modifier.padding(top = 2.dp).widthIn(min = 210.dp, max = 300.dp).clip(RoundedCornerShape(14.dp))
            .background(if (mine) Color.White.copy(alpha = 0.16f) else colors.accentSoft.copy(alpha = 0.55f))
            .clickable { onClick() }.padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(19.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = fg, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = fg.copy(alpha = 0.7f), fontSize = 11.sp, maxLines = 1)
        }
        Icon(Icons.Default.ChevronRight, null, tint = fg.copy(alpha = 0.55f), modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun MessageImage(url: String, mine: Boolean) {
    val colors = convertColors
    val stableKey = remember(url) { url.substringBefore('?') }
    var bitmap by remember(stableKey) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(stableKey, url) {
        if (bitmap == null) {
            val loaded = runCatching { loadImageBitmap(url) }.getOrNull()
            if (loaded != null) bitmap = loaded
        }
    }
    val image = bitmap
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = "Изображение",
            contentScale = ContentScale.Crop,
            modifier = Modifier.widthIn(max = 280.dp).heightIn(max = 320.dp).clip(RoundedCornerShape(14.dp)).clickable { PlatformBridge.openUrl(url) },
        )
    } else {
        MediaCard(title = "Изображение", subtitle = "Нажмите, чтобы открыть", icon = Icons.Default.Image, mine = mine, onClick = { PlatformBridge.openUrl(url) })
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun MessageMenuItem(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    shortcut: String? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = convertColors
    val tint = if (danger) colors.danger else colors.textSecondary
    DropdownMenuItem(
        text = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    color = if (danger) colors.danger else colors.textPrimary,
                    fontWeight = FontWeight.Medium,
                    fontSize = 14.5.sp,
                    modifier = Modifier.weight(1f),
                )
                if (shortcut != null) Text(shortcut, color = colors.textTertiary, fontSize = 12.sp)
            }
        },
        leadingIcon = { Icon(icon, null, tint = tint, modifier = Modifier.size(19.dp)) },
        onClick = onClick,
    )
}

@Composable
private fun MessageRow(
    message: Message,
    me: User,
    showSender: Boolean,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onForward: () -> Unit = {},
    onCopy: () -> Unit = {},
    onFix: () -> Unit = {},
    onPin: () -> Unit = {},
    pinned: Boolean = false,
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onToggleSelect: () -> Unit = {},
    onSelect: () -> Unit = {},
    onReact: (String) -> Unit,
    onFavorite: () -> Unit = {},
    onAddReaction: () -> Unit,
    onVote: (Int) -> Unit,
    contentSizeSp: Float = 14.5f,
    playing: Boolean = false,
    onPlayVoice: () -> Unit = {},
) {
    val mine = message.senderId == me.id
    val colors = convertColors
    var menu by remember { mutableStateOf(false) }
    val senderColorHex = if (mine) me.nicknameColorHex else message.senderNicknameColor
    val senderColor = parseHexColor(senderColorHex) ?: colors.textSecondary
    val senderFrame = if (mine) me.avatarFrame else message.senderAvatarFrame
    val senderAvatarUrl = if (mine) (me.avatarUrl ?: message.senderAvatarUrl) else message.senderAvatarUrl
    val senderLabel = if (mine) me.displayNameOrUsername else message.senderName
    var appeared by remember(message.id) { mutableStateOf(false) }
    LaunchedEffect(message.id) { appeared = true }
    val appear by animateFloatAsState(if (appeared) 1f else 0f, tween(220), label = "message-appear")
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp).graphicsLayer { alpha = appear; translationY = (1f - appear) * 14f }
            .then(if (selectionMode) Modifier.clip(RoundedCornerShape(14.dp)).clickable { onToggleSelect() }.padding(horizontal = 4.dp, vertical = 2.dp) else Modifier),
        verticalAlignment = Alignment.Bottom,
    ) {
        if (selectionMode) {
            Box(
                Modifier.size(24.dp).clip(CircleShape).background(if (selected) colors.accent else colors.surface)
                    .border(1.dp, if (selected) colors.accent else colors.border, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) Icon(Icons.Default.Check, "Выбрано", tint = Color.White, modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(7.dp))
        }
        if (!mine) {
            Avatar(senderLabel, 34, senderAvatarUrl, frame = senderFrame)
            Spacer(Modifier.width(7.dp))
        }
        Column(
            Modifier.weight(1f),
            horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
        ) {
        if (showSender && !mine) Text(
            message.senderName, style = MaterialTheme.typography.labelSmall, color = senderColor,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 6.dp, bottom = 2.dp),
        )
        val bubbleShape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = if (mine) 20.dp else 7.dp, bottomEnd = if (mine) 7.dp else 20.dp)
        val isCircle = message.type == "video_note" && !message.deleted
        val bubbleContent = if (isCircle) Color.White else if (mine) colors.bubbleOutText else colors.bubbleInText
        androidx.compose.foundation.layout.Box(
            Modifier
                .widthIn(max = 620.dp)
                .clip(bubbleShape)
                .background(
                    when {
                        isCircle -> Brush.linearGradient(listOf(Color.Transparent, Color.Transparent))
                        mine -> Brush.linearGradient(listOf(colors.bubbleOutStart, colors.bubbleOutEnd))
                        else -> Brush.linearGradient(listOf(colors.bubbleIn, colors.bubbleIn))
                    },
                )
                .then(if (selected) Modifier.border(2.dp, colors.accent, bubbleShape) else if (!mine && !isCircle) Modifier.border(1.dp, colors.border, bubbleShape) else Modifier)
                .padding(horizontal = if (isCircle) 0.dp else 13.dp, vertical = if (isCircle) 0.dp else 9.dp),
        ) {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides bubbleContent) {
            Column {
                if (message.replyToId != null && !message.replyToPreview.isNullOrBlank()) {
                    Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.14f), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                        Text(message.replyToPreview ?: "", Modifier.padding(6.dp), style = MaterialTheme.typography.bodySmall, color = bubbleContent.copy(alpha = 0.85f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (message.forwarded) {
                    val fromName = message.forwardedFromDisplayName?.takeIf { it.isNotBlank() } ?: message.forwardedFromUsername?.takeIf { it.isNotBlank() }
                    Text(
                        if (fromName != null) "Переслано от $fromName" else "Переслано",
                        style = MaterialTheme.typography.labelSmall,
                        color = bubbleContent.copy(alpha = 0.72f),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
                if (message.deleted) {
                    Text("[сообщение удалено]", color = colors.bubbleMeta)
                } else {
                    val firstUrl = message.content.ifBlank { message.attachments.firstOrNull()?.url ?: "" }
                    val imageMarkdown = Regex("^!\\[[^\\]]*]\\(([^)]+)\\)$").find(message.content.trim())
                    val fileMarkdown = Regex("^📎\\s*\\[([^\\]]+)]\\(([^)]+)\\)$").find(message.content.trim())
                    when {
                        message.type == "voice" || message.type == "audio" -> VoiceBubble(mine = mine, playing = playing, hasUrl = firstUrl.isNotBlank(), onPlay = onPlayVoice)
                        message.type == "video_note" -> {
                            Box(Modifier.size(188.dp).clip(CircleShape)) {
                                PlatformVideoNote(firstUrl, Modifier.fillMaxSize())
                            }
                        }
                        message.type == "video" -> MediaCard(
                            title = "Видео",
                            subtitle = "Нажмите, чтобы открыть",
                            icon = Icons.Default.PlayCircle,
                            mine = mine,
                            onClick = { if (firstUrl.isNotBlank()) PlatformBridge.openUrl(firstUrl) },
                        )
                        fileMarkdown != null -> MediaCard(
                            title = fileMarkdown.groupValues[1],
                            subtitle = "Файл",
                            icon = Icons.Default.InsertDriveFile,
                            mine = mine,
                            onClick = { PlatformBridge.openUrl(fileMarkdown.groupValues[2]) },
                        )
                        imageMarkdown != null -> MessageImage(imageMarkdown.groupValues[1], mine)
                        message.type == "image" && message.attachments.isNotEmpty() -> MessageImage(firstUrl, mine)
                        message.type == "file" && message.attachments.isNotEmpty() -> message.attachments.forEach { att ->
                            MediaCard(
                                title = att.fileName,
                                subtitle = "Файл · ${formatSize(att.sizeBytes)}",
                                icon = Icons.Default.InsertDriveFile,
                                mine = mine,
                                onClick = { att.url?.let { PlatformBridge.openUrl(it) } ?: firstUrl.takeIf { it.isNotBlank() }?.let { PlatformBridge.openUrl(it) } },
                            )
                        }
                        else -> {
                            if (message.content.isNotBlank()) {
                                val isPlainUrl = message.content.trim().startsWith("http://") || message.content.trim().startsWith("https://")
                                if (isPlainUrl) {
                                    MediaCard(title = "Вложение", subtitle = "Нажмите, чтобы открыть", icon = Icons.Default.InsertDriveFile, mine = mine, onClick = { PlatformBridge.openUrl(message.content.trim()) })
                                } else if (message.content.startsWith("🏆 Таблица лидеров") || message.content.startsWith("🏆 Рейтинг питомцев")) {
                                    LeaderboardContent(message.content)
                                } else {
                                    Text(message.content, style = MaterialTheme.typography.bodyMedium, fontSize = contentSizeSp.sp, lineHeight = (contentSizeSp * 1.4f).sp)
                                }
                            }
                            (if (message.type == "image") emptyList() else message.attachments).forEach { att ->
                                MediaCard(
                                    title = att.fileName,
                                    subtitle = "${if (att.contentType.startsWith("image/")) "Изображение" else "Файл"} · ${formatSize(att.sizeBytes)}",
                                    icon = if (att.contentType.startsWith("image/")) Icons.Default.Image else Icons.Default.InsertDriveFile,
                                    mine = mine,
                                    onClick = { att.url?.let { PlatformBridge.openUrl(it) } },
                                )
                            }
                        }
                    }
                    message.poll?.let { poll ->
                        Spacer(Modifier.height(6.dp))
                        Text(poll.question, fontWeight = FontWeight.SemiBold)
                        if (poll.anonymous) Text("Анонимный опрос", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        poll.options.forEach { option ->
                            val fraction = if (poll.totalVotes > 0) option.votes.toFloat() / poll.totalVotes else 0f
                            Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                                OutlinedButton(onClick = { onVote(option.index) }, enabled = !option.votedByMe, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                                    Text("${option.text} — ${option.votes}", modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                                    if (option.votedByMe) Icon(Icons.Default.Check, null, Modifier.size(16.dp))
                                }
                                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 2.dp))
                            }
                        }
                        Text("Всего голосов: ${poll.totalVotes}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    }
                }
                Row(
                    modifier = if (isCircle) Modifier.align(Alignment.CenterHorizontally).offset(y = (-34).dp).clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.62f)).padding(horizontal = 8.dp, vertical = 2.dp) else Modifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(formatShortTime(message.createdAt), style = MaterialTheme.typography.labelSmall, color = if (mine) colors.bubbleOutText.copy(alpha = 0.8f) else colors.bubbleMeta)
                    if (message.editedAt != null) Text(" · изменено", style = MaterialTheme.typography.labelSmall, color = if (mine || isCircle) colors.bubbleOutText.copy(alpha = 0.8f) else colors.bubbleMeta)
                    if (mine) {
                        val read = message.readBy.any { it != me.id }
                        Text(
                            if (read) " ✓✓" else " ✓",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (read) colors.tickRead else (colors.bubbleOutText.copy(alpha = 0.55f)),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    if (!message.deleted) {
                        IconButton(onClick = onAddReaction, modifier = Modifier.size(28.dp)) { Icon(Icons.Default.AddReaction, "Реакция", Modifier.size(16.dp)) }
                        Box {
                            IconButton(onClick = { menu = true }, modifier = Modifier.size(28.dp)) { Icon(Icons.Default.MoreVert, "Действия", Modifier.size(16.dp)) }
                            val menuColors = convertColors
                            DropdownMenu(
                                expanded = menu,
                                onDismissRequest = { menu = false },
                                shape = RoundedCornerShape(18.dp),
                                containerColor = menuColors.surface,
                                modifier = Modifier.width(280.dp),
                            ) {
                                val shortcut = if (PlatformInfo.platform == "macos") "⌘" else "Ctrl+"
                                MessageMenuItem("Ответить", Icons.AutoMirrored.Filled.Reply, "${shortcut}R") { menu = false; onReply() }
                                MessageMenuItem("Копировать текст", Icons.Default.ContentCopy, "${shortcut}C") { menu = false; onCopy() }
                                if (mine) MessageMenuItem("Исправить", Icons.Default.Refresh) { menu = false; onFix() }
                                if (mine) MessageMenuItem("Редактировать", Icons.Default.Edit) { menu = false; onEdit() }
                                MessageMenuItem(if (pinned) "Открепить" else "Закрепить", Icons.Default.PushPin) { menu = false; onPin() }
                                MessageMenuItem("Переслать", Icons.Default.Send) { menu = false; onForward() }
                                MessageMenuItem("Выбрать", Icons.Default.CheckCircle) { menu = false; onSelect() }
                                MessageMenuItem("В избранное", Icons.Default.Star) { menu = false; onFavorite() }
                                if (mine || me.role == "admin" || me.role == "moderator") {
                                    HorizontalDivider(color = menuColors.border, modifier = Modifier.padding(vertical = 4.dp))
                                    MessageMenuItem("Удалить", Icons.Default.Delete, danger = true) { menu = false; onDelete() }
                                }
                            }
                        }
                    }
                }
                if (message.reactions.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 2.dp)) {
                        message.reactions.forEach { (emoji, users) ->
                            val selectedByMe = users.contains(me.id)
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (selectedByMe) colors.accent.copy(alpha = 0.28f) else colors.surface.copy(alpha = 0.55f),
                                contentColor = bubbleContent,
                                modifier = Modifier.clickable { onReact(emoji) },
                            ) { Text("$emoji ${users.size}", Modifier.padding(horizontal = 7.dp, vertical = 3.dp), fontSize = 12.sp) }
                        }
                    }
                }
            }
            }
        }
        }
        if (mine) {
            Spacer(Modifier.width(7.dp))
            Avatar(me.displayNameOrUsername, 34, me.avatarUrl, frame = me.avatarFrame)
        }
    }
}

@Composable
private fun ForwardMessageDialog(controller: AppController, messages: List<Message>, onDismiss: () -> Unit) {
    val colors = convertColors
    val conversations by controller.conversations.collectAsState()
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var sending by remember { mutableStateOf(false) }
    val available = conversations
        .filter { it.joined && !it.isArchived && !it.isFavorites }
        .filter { query.isBlank() || it.title.contains(query, ignoreCase = true) || it.preview.contains(query, ignoreCase = true) }
        .sortedWith(compareByDescending<Conversation> { it.isPinned }.thenByDescending { it.lastMessageAt ?: it.updatedAt })
    Dialog(onDismissRequest = { if (!sending) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(24.dp), color = colors.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
            shadowElevation = 16.dp,
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth().heightIn(max = 680.dp),
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(38.dp).clip(RoundedCornerShape(12.dp)).background(colors.accentSoft),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Default.Send, null, tint = colors.accent, modifier = Modifier.size(18.dp)) }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (messages.size > 1) "Переслать ${messages.size} сообщений" else "Переслать сообщение", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                        Text("Выберите один или несколько чатов", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                    }
                    IconButton(onClick = { if (!sending) onDismiss() }) { Icon(Icons.Default.Close, "Закрыть", tint = colors.textSecondary) }
                }
                Surface(
                    shape = RoundedCornerShape(14.dp), color = colors.surfaceAlt,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.textPrimary),
                        cursorBrush = Brush.horizontalGradient(listOf(colors.gradientStart, colors.accent2)),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
                        decorationBox = { inner ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Search, null, tint = colors.textTertiary, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Box(Modifier.weight(1f)) {
                                    if (query.isEmpty()) Text("Поиск чатов", color = colors.textTertiary, style = MaterialTheme.typography.bodyMedium)
                                    inner()
                                }
                            }
                        },
                    )
                }
                LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (available.isEmpty()) {
                        item { Text("Чаты не найдены", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp)) }
                    }
                    items(available, key = { it.id }) { conv ->
                        val checked = conv.id in selected
                        val shape = RoundedCornerShape(16.dp)
                        Row(
                            Modifier.fillMaxWidth().clip(shape)
                                .background(if (checked) colors.accentSoft else Color.Transparent)
                                .clickable(enabled = !sending) {
                                    selected = if (checked) selected - conv.id else selected + conv.id
                                }
                                .padding(horizontal = 8.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Avatar(
                                conv.title, 42, conv.avatarUrl ?: conv.otherUser?.avatarUrl,
                                frame = if (conv.isDirect) conv.otherUser?.avatarFrame else null,
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    conv.title, color = (if (conv.isDirect) parseHexColor(conv.otherUser?.nicknameColorHex) else null) ?: colors.textPrimary,
                                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    if (conv.isDirect) "Личный чат" else "${conv.memberIds.size} участников",
                                    style = MaterialTheme.typography.bodySmall, color = colors.textSecondary,
                                )
                            }
                            Box(
                                Modifier.size(24.dp).clip(CircleShape)
                                    .background(if (checked) Brush.linearGradient(listOf(colors.gradientStart, colors.accent2)) else Brush.linearGradient(listOf(colors.surfaceHigh, colors.surfaceHigh)))
                                    .border(1.dp, if (checked) Color.Transparent else colors.border, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (checked) Icon(Icons.Default.Check, "Выбран", tint = Color.White, modifier = Modifier.size(15.dp))
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { if (!sending) onDismiss() }, enabled = !sending) { Text("Отмена", color = colors.textSecondary) }
                    Spacer(Modifier.width(6.dp))
                    androidx.compose.material3.Button(
                        onClick = {
                            sending = true
                            controller.forwardMessages(messages, selected.toList()) { sent ->
                                sending = false
                                if (sent > 0) onDismiss()
                            }
                        },
                        enabled = !sending && selected.isNotEmpty(),
                        shape = RoundedCornerShape(14.dp),
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = Color.White),
                    ) {
                        if (sending) CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        else Text(if (selected.isEmpty()) "Переслать" else "Переслать · ${selected.size}")
                    }
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> "${bytes / (1024 * 1024)} МБ"
    bytes >= 1024 -> "${bytes / 1024} КБ"
    else -> "$bytes Б"
}

@Composable
private fun ReactionPickerDialog(onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val emojis = listOf("👍", "❤️", "😂", "😮", "😢", "🔥", "🎉", "👏")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Реакция") },
        text = { Column { emojis.chunked(4).forEach { row -> Row { row.forEach { e -> TextButton(onClick = { onPick(e) }) { Text(e, fontSize = 24.sp) } } } } } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } },
    )
}

@Composable
private fun MembersDialog(controller: AppController, conv: Conversation, me: User, onDismiss: () -> Unit) {
    var name by remember(conv.id) { mutableStateOf(conv.name ?: "") }
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<User>>(emptyList()) }
    val myRoomRole = conv.members.firstOrNull { it.userId == me.id }?.role
    val canConfigure = conv.createdBy == me.id || myRoomRole in setOf("owner", "admin")
    val canManage = me.role == "admin" || myRoomRole in setOf("owner", "admin", "moderator")
    var features by remember(conv.id, conv.features) { mutableStateOf(conv.features) }
    LaunchedEffect(query) {
        if (query.trim().length >= 2) { delay(300); results = controller.searchUsers(query.trim()).filter { u -> conv.memberIds.none { it == u.id } } } else results = emptyList()
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 680.dp)) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Участники чата", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (conv.type != "direct" && canManage) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(name, { name = it }, label = { Text("Название чата") }, singleLine = true, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { controller.renameConversation(conv, name) }, enabled = name.isNotBlank() && name != conv.name) { Text("Сохранить") }
                    }
                }
                if (conv.type != "direct" && !conv.isFavorites) {
                    HorizontalDivider()
                    Text("Помощник комнаты", fontWeight = FontWeight.SemiBold)
                    Text(
                        if (canConfigure) "Включите нужные возможности для этого чата." else "Опции включает создатель комнаты или его помощники.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val featureRows = listOf(
                        Triple("assistant", "Помощник комнаты", "Полное отключение всех функций помощника"),
                        Triple("games", "Игры", "Анаграммы, викторина и «Крокодил»"),
                        Triple("pets", "Тамагочи", "Питомец в профиле"),
                        Triple("birthdays", "Дни рождения", "Поздравления в день рождения"),
                        Triple("captcha", "Капча", "Проверка новых участников"),
                        Triple("horoscope", "Гороскоп", "Ежедневный гороскоп"),
                        Triple("secretSanta", "Тайный Санта", "Жеребьёвка и пожелания"),
                    )
                    featureRows.forEach { (key, title, hint) ->
                        val checked = when (key) {
                            "assistant" -> features.assistant
                            "games" -> features.games; "pets" -> features.pets; "birthdays" -> features.birthdays
                            "captcha" -> features.captcha; "horoscope" -> features.horoscope; else -> features.secretSanta
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(title, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = checked,
                                enabled = canConfigure,
                                onCheckedChange = { value ->
                                    val next = when (key) {
                                        "assistant" -> features.copy(assistant = value)
                                        "games" -> features.copy(games = value); "pets" -> features.copy(pets = value)
                                        "birthdays" -> features.copy(birthdays = value); "captcha" -> features.copy(captcha = value)
                                        "horoscope" -> features.copy(horoscope = value); else -> features.copy(secretSanta = value)
                                    }
                                    features = next
                                    controller.updateRoomFeatures(conv, next)
                                },
                            )
                        }
                    }
                }
                HorizontalDivider()
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 260.dp)) {
                    items(conv.members, key = { it.userId }) { member ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(member.displayName ?: member.username, 36, member.avatarUrl)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(member.displayName ?: member.username, fontWeight = FontWeight.Medium)
                                Text(
                                    "@${member.username} · " + when (member.role) {
                                        "owner" -> "создатель"; "admin" -> "помощник"; "moderator" -> "модератор"; else -> "участник"
                                    },
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (canConfigure && member.role != "owner" && member.userId != me.id) {
                                TextButton(onClick = { controller.changeMemberRole(conv, member.userId, if (member.role == "admin") "member" else "admin") }) {
                                    Text(if (member.role == "admin") "Снять" else "Помощник", fontSize = 12.sp)
                                }
                            }
                            if (canManage && member.role != "owner" && member.userId != me.id) {
                                TextButton(onClick = { controller.removeMember(conv, member.userId) }) { Text("Удалить") }
                            }
                        }
                    }
                }
                if (canManage && conv.type != "direct") {
                    HorizontalDivider()
                    Text("Добавить участника", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(query, { query = it }, label = { Text("Поиск пользователей") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    LazyColumn(Modifier.heightIn(max = 180.dp)) {
                        items(results, key = { it.id }) { u ->
                            Row(Modifier.fillMaxWidth().clickable { controller.addMember(conv, u.id, u.address); query = "" }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Avatar(u.displayNameOrUsername, 32, u.avatarUrl, frame = u.avatarFrame)
                                Spacer(Modifier.width(8.dp))
                                Text("${u.displayNameOrUsername} (@${u.username})", Modifier.weight(1f))
                                Icon(Icons.Default.Add, "Добавить")
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { Button(onClick = onDismiss) { Text("Готово") } }
            }
        }
    }
}

@Composable
private fun ContactActionIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    background: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(13.dp)).background(background).clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = tint, modifier = Modifier.size(18.dp)) }
}

@Composable
private fun ContactSectionTitle(text: String, count: Int? = null) {
    val colors = convertColors
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, color = colors.textSecondary, fontWeight = FontWeight.Bold, fontSize = 12.sp, letterSpacing = 0.06.sp)
        if (count != null) {
            Spacer(Modifier.width(7.dp))
            Box(Modifier.clip(RoundedCornerShape(9.dp)).background(colors.accentSoft).padding(horizontal = 7.dp, vertical = 2.dp)) {
                Text("$count", color = colors.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ContactUserCard(
    user: User,
    subtitle: String,
    online: Boolean = user.isOnline,
    onClick: (() -> Unit)? = null,
    actions: @Composable () -> Unit,
) {
    val colors = convertColors
    val shape = RoundedCornerShape(22.dp)
    Surface(
        shape = shape,
        color = colors.surface.copy(alpha = 0.84f),
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
        shadowElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable { onClick() } else Modifier),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(user.displayNameOrUsername, 50, user.avatarUrl, frame = user.avatarFrame)
            Spacer(Modifier.width(11.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        user.displayNameOrUsername,
                        color = parseHexColor(user.nicknameColorHex) ?: colors.textPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (online) {
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.size(8.dp).clip(CircleShape).background(colors.online))
                    }
                }
                Text(subtitle, color = colors.textSecondary, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
        }
    }
}

@Composable
private fun ContactsPane(controller: AppController, me: User) {
    val colors = convertColors
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<User>>(emptyList()) }
    var friends by remember { mutableStateOf<List<User>>(emptyList()) }
    var incoming by remember { mutableStateOf<List<User>>(emptyList()) }
    var sent by remember { mutableStateOf<Set<String>>(emptySet()) }
    var loading by remember { mutableStateOf(true) }
    var refreshKey by remember { mutableStateOf(0) }
    LaunchedEffect(refreshKey) {
        loading = true
        friends = runCatching { controller.api.friends() }.getOrDefault(emptyList())
        incoming = runCatching { controller.api.incomingFriendRequests() }.getOrDefault(emptyList())
        loading = false
    }
    LaunchedEffect(query) {
        if (query.trim().length >= 2) { delay(280); results = controller.searchUsers(query.trim()) } else results = emptyList()
    }
    val friendIds = friends.map { it.id }.toSet()
    val incomingIds = incoming.map { it.id }.toSet()
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("Контакты", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, fontWeight = FontWeight.ExtraBold)
                    Text(
                        if (friends.isEmpty()) "Найдите друзей по логину" else "${friends.size} ${if (friends.size == 1) "друг" else "друзей"} · ${friends.count { it.isOnline }} в сети",
                        color = colors.textSecondary,
                        fontSize = 12.5.sp,
                    )
                }
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(15.dp)).background(colors.surface.copy(alpha = 0.86f))
                        .border(1.dp, colors.border, RoundedCornerShape(15.dp)).clickable { refreshKey++ },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Default.Refresh, "Обновить контакты", tint = colors.accent, modifier = Modifier.size(20.dp)) }
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Поиск людей по имени или @логину", color = colors.textTertiary, fontSize = 14.sp) },
                leadingIcon = { Icon(Icons.Default.Search, null, tint = colors.textTertiary) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Очистить поиск", tint = colors.textSecondary, modifier = Modifier.size(18.dp)) }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(18.dp),
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = colors.accent,
                    unfocusedBorderColor = colors.border,
                    focusedContainerColor = colors.surface.copy(alpha = 0.88f),
                    unfocusedContainerColor = colors.surface.copy(alpha = 0.82f),
                    cursorColor = colors.accent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (results.isNotEmpty()) {
            item { ContactSectionTitle("РЕЗУЛЬТАТЫ ПОИСКА", results.size) }
            items(results, key = { "search-${it.id}" }) { u ->
                ContactUserCard(
                    user = u,
                    subtitle = "@${u.username}" + if (u.remote) " · федеративный" else "",
                    actions = {
                        ContactActionIcon(Icons.Default.Call, "Позвонить", colors.accent, colors.accentSoft) { controller.callUser(u, "audio") }
                        ContactActionIcon(Icons.Default.Chat, "Написать", colors.textPrimary, colors.surfaceAlt) { controller.startDirect(u) }
                        when {
                            friendIds.contains(u.id) -> Text("В друзьях", color = colors.textSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            incomingIds.contains(u.id) -> CompactPillButton("Принять", colors.success) { controller.acceptFriendRequestFrom(u.id) { refreshKey++ } }
                            sent.contains(u.id) -> Text("Отправлено", color = colors.textTertiary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            else -> CompactPillButton("В друзья", colors.accent) { sent = sent + u.id; controller.sendFriendRequest(u.id, u.address) { refreshKey++ } }
                        }
                    },
                )
            }
        }
        if (incoming.isNotEmpty()) {
            item { ContactSectionTitle("ЗАЯВКИ В ДРУЗЬЯ", incoming.size) }
            items(incoming, key = { "incoming-${it.id}" }) { u ->
                ContactUserCard(
                    user = u,
                    subtitle = "@${u.username} · хочет добавить вас",
                    online = false,
                    actions = {
                        CompactPillButton("Принять", colors.success) { controller.acceptFriendRequestFrom(u.id) { refreshKey++ } }
                        ContactActionIcon(Icons.Default.Close, "Отклонить", colors.danger, colors.danger.copy(alpha = 0.12f)) {
                            controller.rejectFriendRequestFrom(u.id) { refreshKey++ }
                        }
                    },
                )
            }
        }
        item { ContactSectionTitle("ДРУЗЬЯ", friends.size) }
        if (loading && friends.isEmpty()) {
            items(3) { index ->
                Surface(shape = RoundedCornerShape(22.dp), color = colors.surface.copy(alpha = 0.7f), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(50.dp).clip(CircleShape).background(colors.surfaceAlt))
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.width(125.dp + 14.dp * index).height(13.dp).clip(RoundedCornerShape(6.dp)).background(colors.surfaceAlt))
                            Box(Modifier.width(80.dp).height(11.dp).clip(RoundedCornerShape(6.dp)).background(colors.surfaceAlt))
                        }
                    }
                }
            }
        } else if (friends.isEmpty() && query.length < 2) {
            item {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = colors.surface.copy(alpha = 0.78f),
                    border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.fillMaxWidth().padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(58.dp).clip(CircleShape).background(colors.accentSoft), contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.PersonAdd, null, tint = colors.accent, modifier = Modifier.size(28.dp))
                        }
                        Text("Пока нет друзей", color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("Найдите человека по логину выше и отправьте заявку — после подтверждения он появится здесь.", color = colors.textSecondary, fontSize = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
        }
        items(friends, key = { "friend-${it.id}" }) { u ->
            ContactUserCard(
                user = u,
                subtitle = "@${u.username}",
                actions = {
                    ContactActionIcon(Icons.Default.Call, "Позвонить ${u.username}", colors.online, colors.online.copy(alpha = 0.14f)) { controller.callUser(u, "audio") }
                    ContactActionIcon(Icons.Default.Videocam, "Видеозвонок ${u.username}", colors.accent2, colors.accent2.copy(alpha = 0.14f)) { controller.callUser(u, "video") }
                    ContactActionIcon(Icons.Default.Chat, "Написать ${u.username}", colors.accent, colors.accentSoft) { controller.startDirect(u) }
                    ContactActionIcon(Icons.Default.Delete, "Удалить ${u.username} из друзей", colors.danger, colors.danger.copy(alpha = 0.10f)) {
                        controller.removeFriend(u.id); refreshKey++
                    }
                },
            )
        }
        item { Spacer(Modifier.height(10.dp)) }
    }
}

@Composable
private fun CompactPillButton(text: String, color: Color, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.14f)).clickable { onClick() }.padding(horizontal = 11.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
}

private data class NotificationGroup(
    val key: String,
    val items: List<Notification>,
    val latest: Notification,
    val unread: Boolean,
) {
    val isCallGroup: Boolean get() = latest.type == "incoming_call"
}

private fun groupNotifications(items: List<Notification>): List<NotificationGroup> {
    val groups = mutableListOf<NotificationGroup>()
    val callIndex = mutableMapOf<String, Int>()
    for (n in items) {
        if (n.type == "incoming_call") {
            val actor = n.actorId ?: n.actorUsername ?: "unknown"
            val index = callIndex[actor]
            if (index != null) {
                val g = groups[index]
                val merged = g.items + n
                val latest = if (n.createdAt > g.latest.createdAt) n else g.latest
                groups[index] = NotificationGroup(g.key, merged, latest, merged.any { !it.read })
                continue
            }
            callIndex[actor] = groups.size
            groups.add(NotificationGroup("call:$actor", listOf(n), n, !n.read))
        } else {
            groups.add(NotificationGroup(n.id, listOf(n), n, !n.read))
        }
    }
    return groups
}

private fun formatCallDuration(seconds: Long): String {
    val s = seconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return when {
        h > 0 -> "$h ч $m мин"
        m > 0 -> "$m мин $sec сек"
        else -> "$sec сек"
    }
}

private fun formatCallDateTime(iso: String): String {
    if (iso.isBlank()) return ""
    return runCatching {
        val zone = kotlinx.datetime.TimeZone.currentSystemDefault()
        val dt = kotlinx.datetime.Instant.parse(iso).toLocalDateTime(zone)
        val dd = dt.dayOfMonth.toString().padStart(2, '0')
        val mm = dt.monthNumber.toString().padStart(2, '0')
        val hh = dt.hour.toString().padStart(2, '0')
        val mi = dt.minute.toString().padStart(2, '0')
        "$dd.$mm.${dt.year}, $hh:$mi"
    }.getOrElse { iso.replace("T", " ").take(16) }
}

private data class CallHistoryGroup(
    val key: String,
    val calls: List<Call>,
    val latest: Call,
    val missedCount: Int,
)

private fun callTitle(call: Call, me: User): String {
    call.conversationName?.takeIf { it.isNotBlank() }?.let { return it }
    val others = call.participants.filter { it.userId != me.id }
    val preferred = if (others.size == 1) others.first() else others.firstOrNull { !it.displayName.isNullOrBlank() || it.username.isNotBlank() }
    return preferred?.displayName?.takeIf { it.isNotBlank() } ?: preferred?.username?.takeIf { it.isNotBlank() } ?: call.startedByName ?: "Звонок"
}

private fun callDirection(call: Call, me: User): Pair<String, Boolean> {
    val outgoing = call.startedBy == me.id
    val mine = call.participants.firstOrNull { it.userId == me.id }
    val missed = !outgoing && call.status == "ended" && (call.answeredAt == null || mine?.state == "missed")
    val declined = call.status == "ended" && call.answeredAt == null && call.endedReason == "declined"
    return when {
        missed -> "Пропущенный" to true
        declined -> (if (outgoing) "Отклонён собеседником" else "Отклонён") to false
        outgoing -> "Исходящий" to false
        else -> "Входящий" to false
    }
}

private fun callDurationLabel(call: Call): String = when {
    call.status == "active" -> "идёт сейчас"
    call.durationSeconds != null -> formatCallDuration(call.durationSeconds ?: 0L)
    call.answeredAt != null && call.endedAt != null -> runCatching {
        val ended = call.endedAt.orEmpty()
        val answered = call.answeredAt.orEmpty()
        formatCallDuration((kotlinx.datetime.Instant.parse(ended).toEpochMilliseconds() - kotlinx.datetime.Instant.parse(answered).toEpochMilliseconds()) / 1000)
    }.getOrDefault("")
    else -> ""
}

private fun pluralCallCount(n: Int): String {
    val mod10 = n % 10
    val mod100 = n % 100
    return when {
        mod10 == 1 && mod100 != 11 -> "$n звонок"
        mod10 in 2..4 && (mod100 < 12 || mod100 > 14) -> "$n звонка"
        else -> "$n звонков"
    }
}

@Composable
private fun CallsPane(controller: AppController, me: User) {
    var calls by remember { mutableStateOf<List<Call>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableStateOf(0) }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(refreshKey) {
        loading = true
        runCatching { controller.api.callHistoryAll() }
            .onSuccess { calls = it.filter { c -> c.status != "ringing" }; error = null }
            .onFailure { error = it.message ?: "Не удалось загрузить историю звонков" }
        loading = false
    }
    val groups = remember(calls, me.id) {
        calls.groupBy { it.conversationId }
            .map { (key, list) ->
                val sorted = list.sortedByDescending { it.startedAt }
                CallHistoryGroup(
                    key = key,
                    calls = sorted,
                    latest = sorted.first(),
                    missedCount = sorted.count { callDirection(it, me).second },
                )
            }
            .sortedByDescending { it.latest.startedAt }
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Звонки", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    if (groups.isEmpty()) "История звонков" else "${pluralCallCount(calls.size)} · ${groups.size} диалогов",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            IconButton(onClick = { refreshKey++ }) { Icon(Icons.Default.Refresh, "Обновить историю звонков") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (loading && calls.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else if (groups.isEmpty() && error == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Call, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
                    Text("Звонков пока нет", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(groups, key = { it.key }) { group ->
                val latest = group.latest
                val (direction, missed) = callDirection(latest, me)
                val title = callTitle(latest, me)
                val duration = callDurationLabel(latest)
                val isOpen = group.key in expanded
                val hasHistory = group.calls.size > 1
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                if (hasHistory) {
                                    expanded = if (isOpen) expanded - group.key else expanded + group.key
                                } else {
                                    controller.openConversationById(latest.conversationId)
                                }
                            }.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.size(42.dp).clip(CircleShape).background(
                                    if (missed || group.missedCount > 0) Color(0xFFE5484D) else MaterialTheme.colorScheme.primary,
                                ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(if (latest.kind == "video") Icons.Default.Videocam else Icons.Default.Call, null, tint = Color.White, modifier = Modifier.size(20.dp))
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                    if (hasHistory && !isOpen) {
                                        Text(
                                            pluralCallCount(group.calls.size),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                                Text(
                                    buildString {
                                        append(direction)
                                        append(" · ")
                                        append(formatCallDateTime(latest.startedAt))
                                        if (duration.isNotBlank()) append(" · $duration")
                                    },
                                    color = if (missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (group.missedCount > 0 && hasHistory && !isOpen) {
                                    Text("Пропущено: ${group.missedCount}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                            if (hasHistory) {
                                Text(if (isOpen) "▾" else "▸", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
                            }
                            IconButton(onClick = { controller.callConversationById(latest.conversationId, "audio", title) }) {
                                Icon(Icons.Default.Call, "Позвонить", tint = MaterialTheme.colorScheme.primary)
                            }
                            IconButton(onClick = { controller.callConversationById(latest.conversationId, "video", title) }) {
                                Icon(Icons.Default.Videocam, "Видеозвонок", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (isOpen && hasHistory) {
                            Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                group.calls.forEach { call ->
                                    val (itemDir, itemMissed) = callDirection(call, me)
                                    val itemDuration = callDurationLabel(call)
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                            .clickable { controller.openConversationById(call.conversationId) }
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(itemDir, fontWeight = FontWeight.Medium, fontSize = 12.sp,
                                            color = if (itemMissed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.width(120.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(formatCallDateTime(call.startedAt), fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                                        Text(itemDuration.ifBlank { "—" }, fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SwipeableNotificationGroup(controller: AppController, group: NotificationGroup) {
    val colors = convertColors
    val scope = rememberCoroutineScope()
    val offset = remember(group.key) { Animatable(0f) }
    val actionPx = with(androidx.compose.ui.platform.LocalDensity.current) { 86.dp.toPx() }
    val ids = group.items.map { it.id }
    val n = group.latest
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))) {
        if (offset.value < -2f) {
            Row(
                Modifier.matchParentSize().background(colors.success.copy(alpha = 0.88f)).padding(end = 16.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (group.unread) "Прочитано" else "Прочитано", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
        if (offset.value > 2f) {
            Row(
                Modifier.matchParentSize().background(colors.danger.copy(alpha = 0.9f)).padding(start = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Delete, null, tint = Color.White, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text("Удалить", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
            }
        }
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = colors.surface.copy(alpha = 0.9f),
            border = androidx.compose.foundation.BorderStroke(1.dp, if (group.unread) colors.accent.copy(alpha = 0.35f) else colors.border),
            shadowElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .pointerInput(group.key) {
                    detectHorizontalDragGestures(
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            scope.launch { offset.snapTo((offset.value + dragAmount).coerceIn(-actionPx, actionPx)) }
                        },
                        onDragEnd = {
                            scope.launch {
                                val value = offset.value
                                if (value < -actionPx * 0.55f) {
                                    if (group.unread) controller.markNotificationsRead(ids)
                                    offset.animateTo(0f, tween(180))
                                } else if (value > actionPx * 0.55f) {
                                    controller.deleteNotifications(ids)
                                } else {
                                    offset.animateTo(0f, tween(180))
                                }
                            }
                        },
                        onDragCancel = { scope.launch { offset.animateTo(0f, tween(180)) } },
                    )
                }
                .clickable {
                    if (group.unread) controller.markNotificationsRead(ids)
                    n.conversationId?.let { controller.openConversationById(it, n.messageId) }
                },
        ) {
            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(32.dp).clip(RoundedCornerShape(11.dp)).background(if (group.unread) colors.accentSoft else colors.surfaceAlt),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            when (n.type) {
                                "friend_request", "friend_accepted" -> Icons.Default.Person
                                "incoming_call" -> Icons.Default.Call
                                "mention" -> Icons.Default.Notifications
                                "message" -> Icons.Default.Chat
                                else -> Icons.Default.Notifications
                            },
                            null,
                            tint = if (group.unread) colors.accent else colors.textSecondary,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    Spacer(Modifier.width(9.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            when (n.type) {
                                "friend_request" -> "Заявка в друзья"
                                "friend_accepted" -> "Заявка принята"
                                "mention" -> "Упоминание"
                                "room_invite" -> "Приглашение в чат"
                                "incoming_call" -> if (group.items.size > 1) "Пропущенные звонки" else "Пропущенный звонок"
                                "message" -> "Новое сообщение"
                                else -> "Событие"
                            },
                            fontWeight = FontWeight.Bold, fontSize = 14.5.sp, color = colors.textPrimary,
                        )
                        Text(formatShortTime(n.createdAt), style = MaterialTheme.typography.labelSmall, color = colors.textTertiary)
                    }
                    if (group.unread) {
                        Box(Modifier.size(9.dp).clip(CircleShape).background(colors.accent))
                    }
                    if (group.isCallGroup && group.items.size > 1) {
                        Spacer(Modifier.width(7.dp))
                        Box(Modifier.clip(RoundedCornerShape(9.dp)).background(colors.accentSoft).padding(horizontal = 7.dp, vertical = 2.dp)) {
                            Text("${group.items.size}", color = colors.accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Text(buildString {
                    n.actorDisplayName?.let { append("$it: ") }
                    if (group.isCallGroup) {
                        if (group.items.size > 1) append("Пропущено звонков: ${group.items.size}")
                        else append("Звонил(а) вам")
                        n.conversationName?.let { append(" · $it") }
                    } else {
                        append(n.content ?: n.conversationName ?: "Откройте чат, чтобы посмотреть подробности")
                    }
                }, color = colors.textSecondary, fontSize = 13.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                if (n.type == "friend_request" && group.unread) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 2.dp)) {
                        CompactPillButton("Принять", colors.success) { controller.acceptFriendRequest(n) }
                        CompactPillButton("Отклонить", colors.danger) { controller.rejectFriendRequest(n) }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationsPane(controller: AppController, notifications: List<Notification>) {
    val colors = convertColors
    LaunchedEffect(Unit) { controller.refreshNotifications() }
    val groups = groupNotifications(notifications)
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Уведомления", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, fontWeight = FontWeight.ExtraBold)
                Text("Свайп влево — прочитано, вправо — удалить", color = colors.textSecondary, fontSize = 12.sp)
            }
            CompactPillButton(
                "Прочитать все",
                if (notifications.any { !it.read }) colors.accent else colors.textTertiary,
            ) { controller.markAllNotificationsRead() }
        }
        if (groups.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(58.dp).clip(CircleShape).background(colors.surface.copy(alpha = 0.8f)), contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Notifications, null, tint = colors.textTertiary, modifier = Modifier.size(28.dp))
                    }
                    Text("Уведомлений пока нет", color = colors.textSecondary)
                }
            }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            items(groups, key = { it.key }) { group -> SwipeableNotificationGroup(controller, group) }
        }
    }
}

@Composable
private fun ProfilePane(controller: AppController, user: User) {
    var displayName by remember(user.id) { mutableStateOf(user.displayName ?: "") }
    var statusText by remember(user.id) { mutableStateOf(user.statusText ?: "") }
    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var newPasswordConfirm by remember { mutableStateOf("") }
    var passwordError by remember { mutableStateOf<String?>(null) }
    var totpEnabled by remember { mutableStateOf<Boolean?>(null) }
    var totpSetup by remember { mutableStateOf<TotpSetupResponse?>(null) }
    var totpCode by remember { mutableStateOf("") }
    var totpBusy by remember { mutableStateOf(false) }
    var totpMessage by remember { mutableStateOf<String?>(null) }
    var totpError by remember { mutableStateOf<String?>(null) }
    val achievements by controller.achievements.collectAsState()
    LaunchedEffect(user.id) {
        controller.totpStatus { enabled, err -> if (err == null) totpEnabled = enabled else totpError = err }
        controller.refreshAchievements()
    }
    val pickAvatar = rememberAvatarPicker { file -> if (file != null) controller.uploadAvatar(file) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Профиль", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(user.displayNameOrUsername, 68, user.avatarUrl, frame = user.avatarFrame)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            user.displayNameOrUsername, style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = parseHexColor(user.nicknameColorHex) ?: MaterialTheme.colorScheme.onSurface,
                        )
                        Text("@${user.username} · ${user.email}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(roleLabel(user.role), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(onClick = { pickAvatar() }) { Icon(Icons.Default.Upload, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Аватар") }
                }
                if (user.isBanned) Text("Аккаунт заблокирован до ${user.bannedUntil}", color = MaterialTheme.colorScheme.error)
                if (user.isMuted) Text("Отправка сообщений ограничена до ${user.mutedUntil}", color = MaterialTheme.colorScheme.error)
            }
        }
        ProfileAppearanceCard(controller, user)
        val unlockedAchievements = ACHIEVEMENT_CATALOG.filter { achievements[it.id]?.isUnlocked == true }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.EmojiEvents, null, tint = convertColors.accent, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Достижения", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text("${unlockedAchievements.size} из ${ACHIEVEMENT_CATALOG.size}", color = convertColors.textSecondary, style = MaterialTheme.typography.bodySmall)
                }
                if (unlockedAchievements.isEmpty()) {
                    Text("Пока нет открытых достижений — они появятся за активность в чатах, звонках и сообщениях.", color = convertColors.textSecondary, style = MaterialTheme.typography.bodySmall)
                } else {
                    unlockedAchievements.take(6).forEach { ach ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(ach.icon, fontSize = 20.sp)
                            Column(Modifier.weight(1f)) {
                                Text(ach.name, color = convertColors.textPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                Text(ach.description, color = convertColors.textTertiary, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (unlockedAchievements.size > 6) {
                        Text("И ещё ${unlockedAchievements.size - 6} достижений в разделе «Достижения» настроек", color = convertColors.textSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        BotProfileCard(controller)
        OwnPetCard(controller, user.id)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Личные данные", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(displayName, { displayName = it }, label = { Text("Отображаемое имя") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(statusText, { statusText = it }, label = { Text("Статус") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = { controller.updateProfile(displayName, statusText) }) { Text("Сохранить профиль") }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Безопасность", fontWeight = FontWeight.SemiBold)
                Text("Смена пароля", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
                AuthField(currentPassword, { currentPassword = it; passwordError = null }, "Текущий пароль", isPassword = true)
                AuthField(newPassword, { newPassword = it; passwordError = null }, "Новый пароль (минимум 8 символов)", isPassword = true, error = if (newPassword.isNotEmpty() && newPassword.length < 8) "Пароль должен быть не короче 8 символов" else null)
                AuthField(newPasswordConfirm, { newPasswordConfirm = it; passwordError = null }, "Повторите новый пароль", isPassword = true, error = if (newPasswordConfirm.isNotEmpty() && newPasswordConfirm != newPassword) "Пароли не совпадают" else null)
                if (passwordError != null) Text(passwordError!!, color = convertColors.danger, style = MaterialTheme.typography.bodySmall)
                Button(
                    onClick = {
                        passwordError = when {
                            currentPassword.isBlank() -> "Введите текущий пароль"
                            newPassword.length < 8 -> "Пароль должен быть не короче 8 символов"
                            newPassword != newPasswordConfirm -> "Пароли не совпадают"
                            else -> null
                        }
                        if (passwordError == null) {
                            controller.changePassword(currentPassword, newPassword)
                            currentPassword = ""; newPassword = ""; newPasswordConfirm = ""
                        }
                    },
                    enabled = currentPassword.isNotBlank() && newPassword.length >= 8 && newPassword == newPasswordConfirm,
                ) { Text("Изменить пароль") }

                HorizontalDivider(color = convertColors.border)
                Text("Двухфакторная аутентификация", fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
                Text("Google Authenticator, Aegis или другое TOTP-приложение. При входе потребуется 6-значный код.", color = convertColors.textSecondary, style = MaterialTheme.typography.bodySmall)
                totpError?.let { Text(it, color = convertColors.danger, style = MaterialTheme.typography.bodySmall) }
                totpMessage?.let { Text(it, color = convertColors.success, style = MaterialTheme.typography.bodySmall) }
                when {
                    totpEnabled == true -> {
                        Text("2FA включена", color = convertColors.success, fontWeight = FontWeight.SemiBold)
                        AuthField(totpCode, { totpCode = it.filter { ch -> ch.isDigit() }.take(6); totpError = null; totpMessage = null }, "Код из приложения для отключения", keyboardType = KeyboardType.Number)
                        OutlinedButton(
                            onClick = {
                                if (totpCode.length != 6) { totpError = "Введите 6-значный код"; return@OutlinedButton }
                                totpBusy = true
                                controller.totpDisable(totpCode) { ok, err ->
                                    totpBusy = false
                                    if (ok) { totpEnabled = false; totpSetup = null; totpCode = ""; totpMessage = "2FA отключена"; totpError = null }
                                    else totpError = err ?: "Не удалось отключить 2FA"
                                }
                            },
                            enabled = !totpBusy && totpCode.length == 6,
                        ) { Text("Отключить 2FA", color = convertColors.danger) }
                    }
                    totpSetup == null -> {
                        Button(
                            onClick = {
                                totpBusy = true; totpError = null; totpMessage = null
                                controller.totpSetup { setup, err ->
                                    totpBusy = false
                                    if (setup != null) totpSetup = setup else totpError = err ?: "Не удалось начать настройку"
                                }
                            },
                            enabled = !totpBusy && totpEnabled == false,
                        ) { Text(if (totpBusy) "Подготовка…" else "Подключить 2FA") }
                    }
                    else -> {
                        val setup = totpSetup!!
                        val qrBitmap = remember(setup.qrPngBase64) {
                            runCatching { decodeImageBitmap(chat.convert.shared.e2ee.E2eeB64.decode(setup.qrPngBase64)) }.getOrNull()
                        }
                        if (qrBitmap != null) {
                            Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(16.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                                Image(bitmap = qrBitmap, contentDescription = "QR-код для Google Authenticator", modifier = Modifier.fillMaxSize().padding(8.dp))
                            }
                        }
                        Text("Секретный ключ (если не удаётся отсканировать): ${setup.secret}", color = convertColors.textSecondary, style = MaterialTheme.typography.bodySmall)
                        AuthField(totpCode, { totpCode = it.filter { ch -> ch.isDigit() }.take(6); totpError = null }, "6-значный код из приложения", keyboardType = KeyboardType.Number)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    if (totpCode.length != 6) { totpError = "Введите 6-значный код"; return@Button }
                                    totpBusy = true
                                    controller.totpConfirm(totpCode) { ok, err ->
                                        totpBusy = false
                                        if (ok) { totpEnabled = true; totpSetup = null; totpCode = ""; totpMessage = "2FA включена"; totpError = null }
                                        else totpError = err ?: "Неверный код"
                                    }
                                },
                                enabled = !totpBusy && totpCode.length == 6,
                            ) { Text("Подтвердить и включить") }
                            TextButton(onClick = { totpSetup = null; totpCode = ""; totpError = null }) { Text("Отмена") }
                        }
                    }
                }
            }
        }
        OutlinedButton(onClick = { controller.logout() }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.AutoMirrored.Filled.Logout, null); Spacer(Modifier.width(6.dp)); Text("Выйти из аккаунта") }
    }
}

@Composable
private fun BotProfileCard(controller: AppController) {
    val colors = convertColors
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    var profile by remember { mutableStateOf<BotProfile?>(null) }
    var birthday by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    suspend fun reload() {
        val p = controller.api.botProfile()
        profile = p
        birthday = p.birthday ?: ""
    }
    LaunchedEffect(Unit) { runCatching { reload() } }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Помощник Конверта", fontWeight = FontWeight.SemiBold)
            Text("День рождения для гороскопа и поздравлений. Настройка поздравлений — в конфиденциальности, тамагочи — в отдельном разделе настроек.", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
            notice?.let { Text(it, color = colors.accent, style = MaterialTheme.typography.bodySmall) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(birthday, { birthday = it.filter { ch -> ch.isDigit() || ch == '.' }.take(5) }, label = { Text("День рождения (ДД.ММ)") }, singleLine = true, modifier = Modifier.weight(1f))
                Button(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try { controller.api.updateBotProfile(birthday = birthday); runCatching { reload() }; notice = "День рождения сохранён" }
                        catch (e: Exception) { notice = e.message ?: "Не удалось сохранить дату" }
                        finally { busy = false }
                    }
                }) { Text("Сохранить") }
            }
        }
    }
}

@Composable
private fun ProfileAppearanceCard(controller: AppController, user: User) {
    val colors = convertColors
    val currentColor = user.nicknameColorHex
    val currentFrame = user.avatarFrame ?: "none"
    val nameColor = parseHexColor(currentColor) ?: colors.textPrimary
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Оформление профиля", fontWeight = FontWeight.SemiBold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(user.displayNameOrUsername, 66, user.avatarUrl, frame = currentFrame)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(user.displayNameOrUsername, color = nameColor, fontWeight = FontWeight.ExtraBold, fontSize = 20.sp)
                    Text("Так вас увидят в чатах, списке чатов и профиле", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("Цвет ника", color = colors.textPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                NICKNAME_COLORS.forEach { (hex, label) ->
                    val active = hex == currentColor
                    val swatch = parseHexColor(hex)
                    val shape = CircleShape
                    Box(
                        Modifier.size(38.dp).clip(shape)
                            .then(if (active) Modifier.border(2.5.dp, colors.accent, shape) else Modifier)
                            .padding(if (active) 4.dp else 2.dp).clip(shape)
                            .background(
                                if (swatch != null) Brush.linearGradient(listOf(swatch, swatch.copy(alpha = 0.72f)))
                                else Brush.sweepGradient(listOf(colors.gradientStart, colors.accent2, colors.gradientStart))
                            )
                            .clickable { controller.updateProfileAppearance(nicknameColor = hex, avatarFrame = currentFrame) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (swatch == null) Text("A", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                }
            }
            Text("Рамка аватарки", color = colors.textPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AVATAR_FRAMES.forEach { (id, label) ->
                    val active = id == currentFrame
                    Column(
                        Modifier.clip(RoundedCornerShape(16.dp))
                            .background(if (active) colors.accentSoft else Color.Transparent)
                            .clickable { controller.updateProfileAppearance(nicknameColor = currentColor, avatarFrame = id) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Avatar(user.displayNameOrUsername, 52, user.avatarUrl, frame = id)
                        Spacer(Modifier.height(5.dp))
                        Text(label, fontSize = 10.5.sp, color = if (active) colors.accent else colors.textSecondary, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, maxLines = 1)
                    }
                }
            }
        }
    }
}

private fun roleLabel(role: String): String = when (role) {
    "admin" -> "Администратор"
    "moderator" -> "Модератор"
    "vip" -> "VIP"
    else -> "Пользователь"
}

private data class Ach(val id: String, val name: String, val description: String, val icon: String, val maxProgress: Int)

private val ACHIEVEMENT_CATALOG = listOf(
    Ach("first_message", "Первое слово", "Отправить первое сообщение", "✍️", 1),
    Ach("voice_master", "Голосовуха", "Отправить 250 голосовых сообщений", "🎤", 250),
    Ach("reaction_brain", "Реакция мозга", "Использовать все доступные эмодзи-реакции на сообщения", "🧠", 10),
    Ach("soul_of_party", "Душа компании", "Создать свой первый групповой чат", "🎉", 1),
    Ach("magnet", "Магнит", "Пригласить 10 участников в групповой чат", "🧲", 10),
    Ach("popular_person", "Популярная персона", "Получить 20 реакций на одно свое сообщение", "⭐", 20),
    Ach("rescuer", "Спасатель", "Пригласить участника в существующий групповой чат", "🚑", 1),
    Ach("silent_listener", "Тихий слушатель", "Прочитать 1000 сообщений в групповых чатах", "👂", 1000),
    Ach("initiator", "Заводила", "Начать беседу в 10 разных чатах", "🔥", 10),
    Ach("chatterbox", "Болтун", "Написать 10 000 сообщений", "💬", 10000),
    Ach("night_owl", "Полуночник", "Написать сообщение между 2:00 и 5:00 ночи", "🦉", 1),
    Ach("speed_shooter", "Скорострел", "Отправить 10 сообщений подряд в течение 15 секунд", "⚡", 10),
    Ach("quote_king", "Король цитирования", "Ответить на 300 различных сообщений", "👑", 300),
    Ach("history_keeper", "Хранитель истории", "Закрепить 20 сообщений в разных чатах", "📌", 20),
    Ach("photographer", "Фотограф", "Отправить 500 фотографий", "📸", 500),
    Ach("reactor", "Реактор", "Поставить 500 реакций в одной комнате", "💥", 500),
    Ach("documentalist", "Документалист", "Отправить 200 файлов", "📄", 200),
    Ach("collector", "Коллекционер", "Сохранить 100 сообщений в Избранное", "⭐", 100),
    Ach("self_director", "Сам себе режиссер", "Отправить 50 кружочков в одной комнате", "🎬", 50),
    Ach("oops_all", "Ой, всё!", "Удалить сообщение через 2 секунды после отправки", "🤦", 1),
    Ach("paradox", "Парадокс", "Написать «скоро буду»", "⏰", 1),
    Ach("chips_pretzel", "Чипс-крендель", "Стать другом с 50 пользователями", "🥨", 50),
    Ach("ninja", "Ниндзя", "Написать и удалить сообщение так, чтобы его никто не увидел", "🥷", 1),
    Ach("nostalgia", "Ностальгия", "Найти в истории чата сообщение, которому больше года", "📜", 1),
    Ach("beacon", "Маяк", "Упомянуть (@) 5 человек в одном сообщении", "🔦", 1),
    Ach("perfect_taste", "Безупречный вкус", "Установить кастомную тему для чата", "🎨", 1),
    Ach("striker", "Стрикер", "Не терять ежедневную активность 30 дней подряд", "🔥", 30),
    Ach("new_year_miracle", "Новогоднее чудо", "Написать сообщение 1 января в 00:01", "🎄", 1),
    Ach("first_game_point", "Первый балл", "Заработать первое очко в игре помощника комнаты", "🎯", 1),
    Ach("word_wizard", "Мастер анаграмм", "Набрать 10 очков в «Анаграммах»", "🔤", 10),
    Ach("quiz_erudite", "Эрудит", "Набрать 25 очков в «Викторине»", "🧠", 25),
    Ach("crocodile_actor", "Мастер пантомимы", "Набрать 10 очков в «Крокодиле»", "🐊", 10),
    Ach("game_champion", "Чемпион игр", "Набрать 50 очков во всех играх вместе", "🏆", 50),
    Ach("pet_owner", "Заботливый хозяин", "Завести питомца в разделе «Тамагочи»", "🐾", 1),
    Ach("pet_caretaker", "Лучший друг", "Выполнить 10 действий ухода за питомцем", "🍖", 10),
    Ach("pet_growth", "Взросление", "Поднять питомца до 5 уровня", "⭐", 5),
    Ach("pet_fighter", "Боевой питомец", "Выиграть 5 боёв питомцев", "⚔️", 5),
    Ach("pet_arena_legend", "Легенда арены", "Достичь рейтинга питомца 100", "🍀", 100),
    Ach("pet_streak", "Неразлучные", "Заходить к питомцу 7 дней подряд", "🔥", 7),
)

@Composable
private fun BackdropPicker(selected: String, onSelect: (String) -> Unit) {
    val colors = convertColors
    val options = listOf(
        "none" to "Без фона",
        "aurora" to "Аврора",
        "sunset" to "Закат",
        "ocean" to "Океан",
        "sakura" to "Сакура",
        "midnight" to "Ночное небо",
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        options.forEach { (id, label) ->
            val active = selected == id
            val shape = RoundedCornerShape(18.dp)
            Column(
                Modifier.width(96.dp).clip(shape)
                    .then(if (active) Modifier.border(2.dp, colors.accent, shape) else Modifier.border(1.dp, colors.border, shape))
                    .clickable { onSelect(id) }
                    .padding(6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(
                    Modifier.fillMaxWidth().height(82.dp).clip(RoundedCornerShape(13.dp)).then(
                        if (id == "none") Modifier.background(colors.surfaceAlt) else Modifier
                    ),
                ) {
                    if (id != "none") ConvertBackdrop(id, Modifier.fillMaxSize())
                    if (active) {
                        Box(
                            Modifier.align(Alignment.TopEnd).padding(5.dp).size(18.dp).clip(CircleShape).background(colors.accent),
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Default.Check, null, tint = Color.White, modifier = Modifier.size(12.dp)) }
                    }
                }
                Spacer(Modifier.height(5.dp))
                Text(label, fontSize = 11.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium, color = if (active) colors.accent else colors.textSecondary, maxLines = 1)
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val colors = convertColors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = colors.textPrimary)
        if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
        Surface(shape = RoundedCornerShape(18.dp), color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, colors.border), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
        }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String? = null, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = convertColors
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            if (subtitle != null) Text(subtitle, color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = colors.accent,
                uncheckedThumbColor = colors.textSecondary, uncheckedTrackColor = colors.surfaceHigh,
                uncheckedBorderColor = colors.border,
            ),
        )
    }
}

@Composable
private fun ChoiceRow(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val colors = convertColors
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            val active = selected == value
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (active) colors.accentSoft else colors.surfaceAlt,
                border = androidx.compose.foundation.BorderStroke(1.dp, if (active) colors.accent else colors.border),
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { onSelect(value) },
            ) {
                Text(
                    label, Modifier.padding(vertical = 10.dp, horizontal = 4.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (active) colors.accent else colors.textSecondary,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun AchievementsSection(controller: AppController) {
    val colors = convertColors
    val unlocked by controller.achievements.collectAsState()
    LaunchedEffect(Unit) { controller.refreshAchievements() }
    val unlockedCount = ACHIEVEMENT_CATALOG.count { unlocked[it.id]?.isUnlocked == true }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Surface(shape = RoundedCornerShape(20.dp), color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, colors.border), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.EmojiEvents, null, tint = Color.White, modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Достижения", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary, fontWeight = FontWeight.Bold)
                    Text("Открыто $unlockedCount из ${ACHIEVEMENT_CATALOG.size}", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
            }
        }
        ACHIEVEMENT_CATALOG.forEach { ach ->
            val state = unlocked[ach.id]
            val isUnlocked = state?.isUnlocked == true
            val progress = (state?.progress ?: 0).coerceIn(0, ach.maxProgress)
            Surface(shape = RoundedCornerShape(16.dp), color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, if (isUnlocked) colors.accent.copy(alpha = 0.45f) else colors.border), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(if (isUnlocked) colors.accentSoft else colors.surfaceAlt), contentAlignment = Alignment.Center) {
                        Text(if (isUnlocked) ach.icon else "🔒", fontSize = 20.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(ach.name, color = if (isUnlocked) colors.textPrimary else colors.textSecondary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(ach.description, color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                        if (!isUnlocked && ach.maxProgress > 1) {
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { progress.toFloat() / ach.maxProgress },
                                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp)),
                                color = colors.accent, trackColor = colors.surfaceHigh,
                            )
                            Spacer(Modifier.height(3.dp))
                            Text("$progress / ${ach.maxProgress}", color = colors.textTertiary, fontSize = 11.sp)
                        }
                    }
                    if (isUnlocked) {
                        Icon(Icons.Default.CheckCircle, "Получено", tint = colors.success, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

private val meshStatusLabels = mapOf(
    "IDLE" to "Ожидание",
    "DISCOVERING" to "Поиск серверов",
    "SELECTING" to "Выбор лучшего сервера",
    "VERIFYING" to "Проверка идентичности",
    "CONNECTING" to "Подключение",
    "CONNECTED" to "Подключено",
    "RECONNECTING" to "Переподключение",
    "SWITCHING" to "Смена сервера",
    "OFFLINE" to "Офлайн",
    "AUTH_REQUIRED" to "Требуется вход",
    "SERVER_UNAVAILABLE" to "Сервер недоступен",
)

private val meshServerStatusLabels = mapOf(
    "ONLINE" to "Доступен",
    "DEGRADED" to "Работает с ограничениями",
    "OVERLOADED" to "Перегружен",
    "OFFLINE" to "Недоступен",
    "MAINTENANCE" to "Обслуживание",
    "UNVERIFIED" to "Не проверен",
)

private val meshExclusionLabels = mapOf(
    "STATUS_OFFLINE" to "сервер не отвечает",
    "STATUS_OVERLOADED" to "сервер перегружен",
    "STATUS_MAINTENANCE" to "сервер на обслуживании",
    "STATUS_DEGRADED" to "сервер работает с ограничениями",
    "STATUS_UNVERIFIED" to "сервер не проверен",
    "NO_LATENCY" to "нет измерения задержки",
    "LATENCY_TOO_HIGH" to "слишком высокая задержка",
    "HEALTH_STALE" to "устаревшие данные о состоянии",
    "PROTOCOL_UNSUPPORTED" to "несовместимая версия протокола",
    "MISSING_CAPABILITY" to "не поддерживает сообщения",
    "MANUAL_SERVER_MISMATCH" to "не выбран вручную",
)

private val meshRegionLabels = mapOf(
    "europe" to "Европа",
    "russia" to "Россия",
    "moscow" to "Россия, Москва",
    "spb" to "Россия, Санкт-Петербург",
    "netherlands" to "Нидерланды",
    "amsterdam" to "Нидерланды, Амстердам",
    "north-america" to "Северная Америка",
    "south-america" to "Южная Америка",
    "asia-pacific" to "АТР",
    "middle-east" to "Ближний Восток",
    "africa" to "Африка",
    "default" to "Регион не указан",
    "local" to "Локальная сеть",
)

private fun meshRegionLabel(region: String?): String {
    val raw = region?.trim().orEmpty()
    if (raw.isEmpty()) return "Регион не указан"
    return meshRegionLabels[raw.lowercase()] ?: raw
}

@Composable
private fun MeshInfoRow(label: String, value: String, hint: String? = null) {
    val colors = convertColors
    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            Text(label, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            if (hint != null) Text(hint, color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(10.dp))
        Text(value, color = colors.textSecondary, style = MaterialTheme.typography.bodySmall, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(0.9f))
    }
}

@Composable
private fun AdminUsersSection(controller: AppController, me: User) {
    val colors = convertColors
    val scope = rememberCoroutineScope()
    var users by remember { mutableStateOf<List<User>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var refreshKey by remember { mutableStateOf(0) }
    var profileUser by remember { mutableStateOf<User?>(null) }
    LaunchedEffect(refreshKey) {
        loading = true; error = null
        runCatching { controller.api.adminListUsers() }
            .onSuccess { users = it; loading = false }
            .onFailure { error = it.message ?: "Не удалось загрузить пользователей"; loading = false }
    }
    fun action(block: suspend () -> Unit, ok: String) {
        scope.launch {
            runCatching { block() }.onSuccess { error = null; refreshKey++ }.onFailure { error = it.message ?: "Ошибка" }
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Пользователи", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, fontWeight = FontWeight.Bold)
        Text("Роли, блокировки и ограничения отправки сообщений. Изменения применяются сразу.", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(query, { query = it }, label = { Text("Поиск по имени или @username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (error != null) Text(error!!, color = colors.danger, style = MaterialTheme.typography.bodySmall)
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        val q = query.trim().lowercase()
        val filtered = users.filter { q.isEmpty() || it.username.lowercase().contains(q) || (it.displayName ?: "").lowercase().contains(q) }
        if (!loading && filtered.isEmpty()) Text("Пользователи не найдены", color = colors.textTertiary)
        filtered.forEach { u ->
            val isMe = u.id == me.id
            var roleMenu by remember(u.id) { mutableStateOf(false) }
            Surface(shape = RoundedCornerShape(16.dp), color = colors.surface, border = androidx.compose.foundation.BorderStroke(1.dp, colors.border), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Avatar(u.displayNameOrUsername, 40, u.avatarUrl, frame = u.avatarFrame)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(u.displayNameOrUsername + if (isMe) " · это вы" else "", fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
                            Text("@${u.username} · ${roleLabel(u.role)}" + if (u.isBanned) " · заблокирован" else if (u.isMuted) " · в муте" else "", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = { profileUser = u }) { Text("Профиль", color = colors.accent) }
                        Box {
                            TextButton(onClick = { roleMenu = true }) { Text("Роль", color = colors.accent) }
                            DropdownMenu(expanded = roleMenu, onDismissRequest = { roleMenu = false }) {
                                listOf("user" to "Пользователь", "vip" to "VIP", "moderator" to "Модератор", "admin" to "Администратор").forEach { (role, label) ->
                                    DropdownMenuItem(text = { Text(label) }, onClick = {
                                        roleMenu = false
                                        action({ controller.api.adminSetRole(u.id, role) }, "Роль изменена")
                                    })
                                }
                            }
                        }
                    }
                    if (!isMe) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { action({ if (u.isBanned) controller.api.adminUnban(u.id) else controller.api.adminBan(u.id) }, "") }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text(if (u.isBanned) "Разбанить" else "Забанить", fontSize = 12.sp) }
                            TextButton(onClick = { action({ if (u.isMuted) controller.api.adminUnmute(u.id) else controller.api.adminMute(u.id, 24) }, "") }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text(if (u.isMuted) "Размутить" else "Замутить", fontSize = 12.sp) }
                            TextButton(onClick = { action({ controller.api.adminDeleteUser(u.id) }, "") }, contentPadding = PaddingValues(horizontal = 6.dp)) { Text("Удалить", color = colors.danger, fontSize = 12.sp) }
                        }
                    }
                }
            }
        }
    }
    profileUser?.let { target ->
        AdminUserProfileDialog(target, target.id == me.id, onDismiss = { profileUser = null })
    }
}

@Composable
private fun AdminUserProfileDialog(u: User, isMe: Boolean, onDismiss: () -> Unit) {
    val colors = convertColors
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.widthIn(max = 560.dp).fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Avatar(u.displayNameOrUsername, 52, u.avatarUrl, frame = u.avatarFrame)
                    Column(Modifier.weight(1f)) {
                        Text(u.displayNameOrUsername, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = colors.textPrimary)
                        Text("@${u.username}${if (isMe) " · это вы" else ""}", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                    }
                }
                HorizontalDivider(color = colors.border)
                AdminProfileRow("Имя пользователя", u.displayNameOrUsername)
                AdminProfileRow("Логин", "@${u.username}")
                AdminProfileRow("Email", u.email?.takeIf { it.isNotBlank() } ?: "не указан")
                AdminProfileRow("Роль", roleLabel(u.role))
                AdminProfileRow("ID пользователя", u.id)
                AdminProfileRow("Статус", when {
                    u.isBanned -> "Заблокирован до ${formatAdminDate(u.bannedUntil)}"
                    u.isMuted -> "В муте до ${formatAdminDate(u.mutedUntil)}"
                    u.isOnline -> "В сети"
                    else -> "Не в сети"
                })
                AdminProfileRow("Последняя активность", formatAdminDate(u.lastSeenAt) ?: "—")
                AdminProfileRow("Регистрация", formatAdminDate(u.createdAt) ?: "—")
                AdminProfileRow("Сервер", u.serverName ?: u.homeServerId ?: if (u.remote) "Удалённый узел" else "Текущий сервер")
                if (!u.statusText.isNullOrBlank()) AdminProfileRow("Статус профиля", u.statusText!!)
                Spacer(Modifier.height(4.dp))
                GradientButton("Закрыть", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

private fun formatAdminDate(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    return raw.replace("T", " ").substringBefore('.').take(16).let { if (it.length >= 16) "$it UTC" else it }
}

@Composable
private fun AdminProfileRow(label: String, value: String) {
    val colors = convertColors
    Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
        Text(label, color = colors.textTertiary, style = MaterialTheme.typography.labelSmall)
        Text(value, color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SettingsPane(controller: AppController, user: User, onClose: () -> Unit = {}) {
    val settings by controller.settings.collectAsState()
    val serverUrl by controller.serverUrl.collectAsState()
    val mesh by controller.mesh.collectAsState()
    val colors = convertColors
    val sections = buildList {
        add(Triple("appearance", "Оформление", Icons.Default.Palette))
        add(Triple("chats", "Чаты", Icons.Default.Chat))
        add(Triple("notifications", "Уведомления", Icons.Default.Notifications))
        add(Triple("achievements", "Достижения", Icons.Default.Star))
        add(Triple("tamagotchi", "Тамагочи", Icons.Default.Pets))
        add(Triple("devices", "Устройства", Icons.Default.Devices))
        add(Triple("server", "Сервер и сеть", Icons.Default.Public))
        if (user.role == "admin") add(Triple("users", "Пользователи", Icons.Default.Group))
        add(Triple("about", "О приложении", Icons.Default.Info))
    }
    var section by remember { mutableStateOf("profile") }
    var serverInput by remember(serverUrl) { mutableStateOf(serverUrl) }
    var directoryInput by remember(mesh.customDirectoryUrl) { mutableStateOf(mesh.customDirectoryUrl ?: "") }
    var devices by remember { mutableStateOf<List<DeviceInfo>>(emptyList()) }
    var devicesLoading by remember { mutableStateOf(false) }
    var devicesError by remember { mutableStateOf<String?>(null) }
    var qrApproveInput by remember { mutableStateOf("") }
    var qrApproveMessage by remember { mutableStateOf<String?>(null) }
    var qrApproveOk by remember { mutableStateOf(false) }
    fun approveQr(raw: String) {
        val value = raw.trim()
        if (value.isBlank()) { qrApproveMessage = "Отсканируйте QR-код или вставьте ссылку"; qrApproveOk = false; return }
        qrApproveMessage = "Подтверждаем вход…"
        controller.approveQrLogin(value) { ok, err ->
            qrApproveOk = ok
            qrApproveMessage = if (ok) "Вход на другом устройстве подтверждён" else (err ?: "Не удалось подтвердить вход")
        }
    }
    val scanQr = rememberQrScanner { raw ->
        if (raw != null) approveQr(raw) else if (qrApproveMessage == null) { qrApproveMessage = "QR-код не распознан. Попробуйте ещё раз или вставьте ссылку"; qrApproveOk = false }
    }
    LaunchedEffect(section) {
        if (section == "devices") {
            devicesLoading = true
            devicesError = null
            controller.loadDevices { list, error -> devices = list; devicesError = error; devicesLoading = false }
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val containerWidth = maxWidth
        val wide = containerWidth >= 760.dp
        var mobileDetail by remember { mutableStateOf(false) }
        val openSection: (String) -> Unit = { key -> section = key; mobileDetail = true }
        Row(Modifier.fillMaxSize()) {
            if (wide || !mobileDetail) {
                Column(
                    Modifier.width(if (wide) 300.dp else containerWidth).fillMaxHeight().background(colors.sidebar)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 14.dp),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onClose) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад к чатам", tint = colors.textPrimary)
                        }
                        Text("Настройки", style = MaterialTheme.typography.headlineSmall, color = colors.textPrimary, modifier = Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = RoundedCornerShape(14.dp), color = colors.surface,
                        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(Modifier.fillMaxWidth().clickable { openSection("profile") }.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(user.displayName ?: user.username, 48, user.avatarUrl, frame = user.avatarFrame)
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(user.displayName?.takeIf { it.isNotBlank() } ?: user.username, color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("@${user.username}", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Icon(Icons.Default.ChevronRight, null, tint = colors.textTertiary)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    sections.forEach { (key, label, icon) ->
                        val active = section == key
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) Color.Transparent else Color.Transparent,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(14.dp))
                                .then(if (active) Modifier.background(Brush.linearGradient(listOf(colors.gradientStart, colors.accent, colors.gradientEnd))) else Modifier)
                                .clickable { openSection(key) },
                        ) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    Modifier.size(34.dp).clip(RoundedCornerShape(11.dp))
                                        .background(if (active) Color.White.copy(alpha = 0.2f) else colors.accentSoft),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(icon, null, tint = if (active) Color.White else colors.accent, modifier = Modifier.size(18.dp))
                                }
                                Spacer(Modifier.width(12.dp))
                                Text(label, color = if (active) Color.White else colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                                Icon(Icons.Default.ChevronRight, null, tint = if (active) Color.White.copy(alpha = 0.8f) else colors.textTertiary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                if (wide) VerticalDivider(color = colors.border)
            }
            if (wide || mobileDetail) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 12.dp, top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { if (wide) onClose() else mobileDetail = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад", tint = colors.textPrimary)
                        }
                        Text(if (section == "profile") "Профиль" else sections.firstOrNull { it.first == section }?.second ?: "Настройки", color = colors.textPrimary, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    }
                    if (section == "profile") {
                        ProfilePane(controller, user)
                    } else {
                        Column(
                            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                when (section) {
                    "appearance" -> {
                        SettingsSection("Тема", "Применяется ко всем экранам и сохраняется на устройстве.") {
                            ChoiceRow(listOf("system" to "Система", "light" to "Светлая", "dark" to "Тёмная"), settings.theme) { value -> controller.setSetting { it.copy(theme = value) } }
                        }
                        SettingsSection("Фон приложения", "Нарисованные фоны для экранов чатов, списка чатов и остальных разделов.") {
                            BackdropPicker(settings.themeBackdrop) { value -> controller.setSetting { it.copy(themeBackdrop = value) } }
                        }
                        SettingsSection("Размер текста сообщений", "Влияет на текст в пузырях чата.") {
                            ChoiceRow(listOf("sm" to "Мелкий", "md" to "Обычный", "lg" to "Крупный"), settings.messageTextSize) { value -> controller.setSetting { it.copy(messageTextSize = value) } }
                        }
                        SettingsSection("Интерфейс") {
                            ToggleRow("Анимации интерфейса", "Плавные появления и переходы", settings.animations) { v -> controller.setSetting { it.copy(animations = v) } }
                            ToggleRow("Показывать статус «в сети»", "Зелёная точка и «в сети» рядом с именем", settings.showOnlineStatus) { v -> controller.setSetting { it.copy(showOnlineStatus = v) } }
                        }
                    }
                    "chats" -> {
                        SettingsSection("Чаты") {
                            ToggleRow("Компактный список чатов", "Меньше отступов между строками", settings.compactChats) { v -> controller.setSetting { it.copy(compactChats = v) } }
                            ToggleRow("Автозагрузка медиа", "Автоматически загружать изображения и файлы", settings.autoDownloadMedia) { v -> controller.setSetting { it.copy(autoDownloadMedia = v) } }
                            ToggleRow("Автовоспроизведение видео", "Запускать видео при появлении в чате", settings.autoplayVideo) { v -> controller.setSetting { it.copy(autoplayVideo = v) } }
                        }
                        SettingsSection("Отправка сообщений") {
                            ToggleRow(if (PlatformInfo.platform == "android") "Отправлять по Enter" else "Enter отправляет сообщение", "Выключено — Enter переносит строку, отправка по Shift+Enter", settings.enterToSend) { v -> controller.setSetting { it.copy(enterToSend = v) } }
                        }
                        SettingsSection("Голосовые и кружки", "Голосовые записываются на Android, Web и Desktop (WAV); кружок на Desktop отправляется готовым файлом.") {
                            Text("Голосовое — кнопка микрофона в строке ввода (на Desktop записывается WAV 16 кГц). Кружок — кнопка камеры или «Прикрепить → Кружок». Длительность кружка — до 60 секунд, голосового — до 5 минут.", style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                        }
                    }
                    "notifications" -> {
                        SettingsSection("Уведомления") {
                            ToggleRow("Системные уведомления", "Показывать новые сообщения и звонки", settings.desktopNotifications) { v -> controller.setSetting { it.copy(desktopNotifications = v) } }
                            ToggleRow("Звуки сообщений", "Мягкий сигнал при входящем сообщении", settings.sounds) { v -> controller.setSetting { it.copy(sounds = v) } }
                            ToggleRow("Текст сообщения в уведомлении", "Выключено — показывается только имя отправителя", settings.messagePreview) { v -> controller.setSetting { it.copy(messagePreview = v) } }
                        }
                        SettingsSection("Запуск") {
                            ToggleRow("Автозапуск при входе в систему", "Доступно в установленной версии для Windows", settings.autostart) { checked ->
                                if (PlatformBridge.setAutostart(checked)) controller.setSetting { it.copy(autostart = checked) }
                            }
                            ToggleRow("Сворачивать в трей при закрытии окна", "Windows и macOS", settings.minimizeToTray) { v -> controller.setSetting { it.copy(minimizeToTray = v) } }
                        }
                    }
                    "achievements" -> AchievementsSection(controller)
                    "tamagotchi" -> TamagotchiSection(controller)
                    "devices" -> {
                        SettingsSection("Устройства", "Активные сессии вашего аккаунта. Удалённое устройство потребует повторный вход.") {
                            if (devicesLoading) {
                                Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = colors.accent)
                                    Spacer(Modifier.width(10.dp))
                                    Text("Загрузка…", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                                }
                            } else if (devicesError != null) {
                                Text(devicesError ?: "", color = colors.danger, style = MaterialTheme.typography.bodySmall)
                            } else if (devices.isEmpty()) {
                                Text("Устройства не найдены", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                            } else devices.forEachIndexed { index, device ->
                                Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (device.platform == "android") Icons.Default.PhoneAndroid else Icons.Default.Computer, null, tint = colors.accent, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(device.deviceName.ifBlank { device.platform }, color = colors.textPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                                        Text("${device.platform} · активность ${formatShortTime(device.lastSeenAt)}", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                                    }
                                    if (index != 0) {
                                        TextButton(onClick = { controller.removeDevice(device.id) { controller.loadDevices { list, _ -> devices = list } } }) {
                                            Text("Выйти", color = colors.danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    } else {
                                        Text("Это устройство", color = colors.textTertiary, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            HorizontalDivider(color = colors.border, modifier = Modifier.padding(vertical = 8.dp))
                            Text("Подтвердить вход по QR", color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("Отсканируйте QR-код со страницы входа на веб-сайте или в приложении для ПК — это разрешит вход на этом аккаунте.", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GradientButton("Сканировать QR", onClick = { scanQr() }, modifier = Modifier.weight(1f))
                            }
                            OutlinedTextField(
                                qrApproveInput,
                                { qrApproveInput = it; qrApproveMessage = null },
                                label = { Text("Или вставьте ссылку/код из QR") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedButton(onClick = { approveQr(qrApproveInput) }, enabled = qrApproveInput.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Подтвердить вход") }
                            qrApproveMessage?.let { Text(it, color = if (qrApproveOk) colors.success else if (it.startsWith("Подтверждаем")) colors.textSecondary else colors.danger, style = MaterialTheme.typography.bodySmall) }
                        }
                        TextButton(onClick = { controller.logout() }) { Text("Выйти на всех устройствах", color = colors.danger) }
                    }
                    "server" -> {
                        SettingsSection("Подключение", "Состояние защищённого соединения и автоматический выбор узла.") {
                            MeshInfoRow("Статус", if (mesh.connected) "Подключено" else (meshStatusLabels[mesh.status] ?: mesh.status), if (mesh.ready) null else "Идёт поиск узла")
                            MeshInfoRow("Подключение", "Автоматически", "Узел выбирается по минимальной задержке и доступности")
                            MeshInfoRow("Задержка", mesh.latencyMs?.let { "$it мс" } ?: "—", "Измеряется клиентом до выбранного узла")
                            MeshInfoRow("Домашний узел", if (mesh.homeServer != null) "Назначен автоматически" else "Назначится при входе", "Назначается автоматически при регистрации аккаунта; трафик маршрутизируется к домашнему узлу")
                            MeshInfoRow("Последняя синхронизация", mesh.lastSyncAtMs?.let { kotlinx.datetime.Instant.fromEpochMilliseconds(it).toString().substringAfter('T').take(8) + " UTC" } ?: "—", "Пропущенные события восстанавливаются по курсору")
                            MeshInfoRow("Очередь сообщений", mesh.pendingMessages.toString(), "Исходящие, ожидающие подтверждения")
                        }

                        SettingsSection("Автоматический выбор", "Клиент сам выбирает лучший узел и переключается на резервный при сбое или обновлении.") {
                            ToggleRow("Автоматический выбор узла", "Рекомендуется: минимальная задержка и резервирование", mesh.autoSelection) { enabled -> controller.setMeshAutoSelection(enabled) }
                            Spacer(Modifier.height(4.dp))
                            GradientButton(
                                text = if (mesh.checking) "Проверяю…" else "Проверить сейчас",
                                onClick = { controller.refreshMesh() },
                                enabled = !mesh.checking,
                                loading = mesh.checking,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (mesh.checking || mesh.checkMessage != null) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (mesh.checking) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accent)
                                    Text(
                                        mesh.checkMessage ?: "Проверяем соединение…",
                                        color = when (mesh.checkOk) { true -> colors.success; false -> colors.danger; null -> colors.textSecondary },
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { controller.failoverMesh() }, enabled = mesh.connected, modifier = Modifier.weight(1f)) { Text("На резервный", fontSize = 13.sp) }
                                TextButton(onClick = { controller.resetMeshPreferences() }, modifier = Modifier.weight(1f)) { Text("Сбросить настройки", fontSize = 13.sp) }
                            }
                        }

                        Text("Адреса и служебные данные узлов скрыты. При обновлении сервера подключение переключается на резервный узел без потери сессии.", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                    }
                    "users" -> if (user.role == "admin") AdminUsersSection(controller, user)
                    "about" -> SettingsSection("О приложении") {
                        Text("Конверт ${PlatformInfo.version} · ${PlatformInfo.platform} · ${PlatformInfo.deviceName}", color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                        Text("Пользователь: @${user.username} (${user.id})", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))
                        Text("Пароли и токены хранятся в защищённом хранилище устройства. Клиентское шифрование включено как неаудированная база; независимый аудит не проводился, поэтому E2EE не заявляется как проверенное.", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                    }
                }
                if (section == "about" || section == "profile") {
                    OutlinedButton(onClick = { controller.logout() }, modifier = Modifier.fillMaxWidth()) { Text("Выйти из аккаунта") }
                }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingSwitch(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun KeyBackupPasswordDialog(controller: AppController) {
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!busy) controller.dismissKeyBackupPrompt() },
        title = { Text("История на новых устройствах", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Подтвердите пароль аккаунта, чтобы зашифровать ключи этого устройства и открывать свои сообщения в веб-версии и на других устройствах. Пароль не сохраняется и нужен только для шифрования резервной копии.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it; error = null },
                    label = { Text("Пароль") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && password.isNotBlank(),
                onClick = {
                    busy = true
                    controller.enableKeyBackup(password) { err ->
                        busy = false
                        error = err
                        if (err == null) password = ""
                    }
                },
            ) { Text(if (busy) "Сохранение…" else "Включить") }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { controller.dismissKeyBackupPrompt() }) { Text("Позже") }
        },
    )
}

@Composable
private fun IncomingCallDialog(controller: AppController, call: Call) {
    AlertDialog(
        onDismissRequest = { controller.declineCall(call) },
        icon = { Icon(if (call.kind == "video") Icons.Default.Videocam else Icons.Default.Call, null) },
        title = { Text(if (call.kind == "video") "Входящий видеозвонок" else "Входящий звонок") },
        text = { Text("${call.startedByName ?: "Пользователь"} · ${call.conversationName ?: "Конверт"}") },
        confirmButton = { Button(onClick = { controller.acceptCall(call) }) { Text("Принять") } },
        dismissButton = { OutlinedButton(onClick = { controller.declineCall(call) }) { Text("Отклонить") } },
    )
}

@Composable
private fun ActiveCallOverlay(controller: AppController, state: ActiveCallState) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        PlatformCallScreen(url = controller.platformCallUrl(state), onEnded = { controller.finishCall() })
    }
}

private fun JsonObject.jStr(key: String): String = this[key]?.jsonPrimitive?.contentOrNull.orEmpty()
private fun JsonObject.jInt(key: String): Int = this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
private fun JsonObject.jBool(key: String): Boolean = this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false

private val PET_SPECIES = listOf(
    "cat" to "🐱 Кот", "dog" to "🐶 Пёс", "dragon" to "🐉 Дракончик", "fox" to "🦊 Лис", "panda" to "🐼 Панда",
    "turtle" to "🐢 Черепаха", "parrot" to "🦜 Попугай", "snake" to "🐍 Змей", "rabbit" to "🐰 Кролик", "penguin" to "🐧 Пингвин",
)

private val PET_ACTIONS = listOf(
    "feed" to "🍖 Кормить", "play" to "🎾 Играть", "walk" to "🚶 Гулять", "clean" to "🧹 Убрать",
    "heal" to "💊 Лечить", "sleep" to "💤 Спать", "vacation" to "🏖 Отпуск",
)

@Composable
private fun PetProfileCard(pet: JsonObject, detailed: Boolean = true) {
    val colors = convertColors
    val name = pet.jStr("name")
    if (name.isBlank()) return
    Surface(
        shape = RoundedCornerShape(18.dp), color = colors.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(pet.jStr("emoji").ifBlank { "🐾" }, fontSize = 34.sp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(name, color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        listOfNotNull(
                            pet.jStr("speciesName").takeIf { it.isNotBlank() },
                            "ур. ${pet.jInt("level")}",
                            pet.jStr("stage").takeIf { it.isNotBlank() },
                        ).joinToString(" · "),
                        color = colors.textSecondary, style = MaterialTheme.typography.bodySmall,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("★ ${pet.jInt("rating")}", color = colors.accent, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("${pet.jInt("wins")}П / ${pet.jInt("losses")}П", color = colors.textTertiary, fontSize = 11.sp)
                }
            }
            val alive = pet["alive"]?.let { it.jsonPrimitive.contentOrNull != "false" } ?: true
            if (!alive) Text("Питомец больше не с вами", color = colors.danger, fontSize = 12.sp)
            val status = listOfNotNull(
                pet.jStr("healthStatus").takeIf { it.isNotBlank() },
                pet.jStr("sick").takeIf { it.isNotBlank() }?.let { "болеет: $it" },
                pet.jStr("mood").takeIf { it.isNotBlank() },
            )
            if (status.isNotEmpty()) Text(status.joinToString(" · "), color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
            if (detailed && alive) {
                listOf(
                    "🍖 Еда" to pet.jInt("food"),
                    "🎾 Радость" to pet.jInt("fun"),
                    "🧹 Чистота" to pet.jInt("clean"),
                    "⚡ Энергия" to pet.jInt("energy"),
                    "❤️ Здоровье" to pet.jInt("health"),
                ).forEach { (label, value) ->
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth()) {
                            Text(label, color = colors.textSecondary, fontSize = 11.5.sp, modifier = Modifier.weight(1f))
                            Text("$value%", color = colors.textTertiary, fontSize = 11.5.sp)
                        }
                        LinearProgressIndicator(
                            progress = { (value.coerceIn(0, 100)) / 100f },
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp)),
                            color = if (value < 30) colors.danger else colors.accent,
                            trackColor = colors.surfaceHigh,
                        )
                    }
                }
                Text(
                    "Монеты: ${pet.jInt("coins")} · Серия дней: ${pet.jInt("dailyStreak")}",
                    color = colors.textTertiary, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun OwnPetCard(controller: AppController, userId: String) {
    var pet by remember(userId) { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(userId) {
        pet = runCatching { controller.api.userPet(userId) }.getOrNull()?.takeIf { it.jStr("name").isNotBlank() }
    }
    val loaded = pet ?: return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Питомец", fontWeight = FontWeight.SemiBold)
            PetProfileCard(loaded, detailed = false)
            Text("Уход и прокачка — в «Настройки → Тамагочи».", color = convertColors.textSecondary, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun TamagotchiSection(controller: AppController) {
    val colors = convertColors
    val scope = rememberCoroutineScope()
    var pet by remember { mutableStateOf<JsonObject?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var species by remember { mutableStateOf("cat") }
    var nameInput by remember { mutableStateOf("") }
    var renameInput by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }

    suspend fun refresh() {
        val loaded = runCatching { controller.api.botPet() }.getOrNull()
        pet = loaded?.takeIf { it.jStr("name").isNotBlank() }
        pet?.let { if (renameInput.isBlank()) renameInput = it.jStr("name") }
    }
    LaunchedEffect(Unit) { refresh(); loading = false }

    fun runAction(block: suspend () -> JsonObject, closeAfter: Boolean = false) {
        scope.launch {
            busy = true; error = null
            try {
                val result = block()
                info = listOf(result.jStr("message"), result.jStr("battleText")).firstOrNull { it.isNotBlank() }
                refresh()
                controller.refreshAchievements()
            } catch (e: Exception) {
                error = e.message ?: "Не удалось выполнить действие"
            } finally { busy = false }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (pet == null) {
            SettingsSection("Завести питомца", "Выберите вид и имя. Питомец появится в вашем профиле, а уход и бои доступны здесь.") {
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PET_SPECIES.forEach { (id, label) ->
                        val active = id == species
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) colors.accentSoft else colors.surface,
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (active) colors.accent else colors.border),
                            modifier = Modifier.clickable { species = id },
                        ) { Text(label, Modifier.padding(horizontal = 12.dp, vertical = 9.dp), color = if (active) colors.accent else colors.textPrimary, fontSize = 13.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Medium) }
                    }
                }
                OutlinedTextField(nameInput, { nameInput = it.take(24) }, label = { Text("Кличка (необязательно)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                GradientButton(
                    text = if (busy) "Заводим…" else "Завести питомца",
                    onClick = { runAction({ controller.api.adoptPet(species, nameInput.trim()) }) },
                    enabled = !busy,
                    loading = busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            val current = pet!!
            SettingsSection("Мой питомец", "Карточка питомца видна в профиле. Уход, игры и бои повышают уровень и рейтинг.") {
                PetProfileCard(current)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(renameInput, { renameInput = it.take(24) }, label = { Text("Кличка") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { runAction({ controller.api.renamePet(renameInput.trim()) }) }, enabled = !busy && renameInput.trim().length >= 2) { Text("Переименовать") }
                }
                Text("Действия", color = colors.textPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PET_ACTIONS.forEach { (action, label) ->
                        OutlinedButton(onClick = { runAction({ controller.api.petAction(action) }) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                            Text(label, fontSize = 12.5.sp)
                        }
                    }
                }
                Text("Бои", color = colors.textPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(target, { target = it }, label = { Text("Соперник (@username)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = { runAction({ controller.api.battlePet(target.trim().removePrefix("@")) }) }, enabled = !busy && target.isNotBlank()) { Text("Вызвать") }
                }
                OutlinedButton(onClick = { runAction({ controller.api.rankedPetBattle() }) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("⚔️ Рейтинговый бой") }
            }
        }
        info?.let { Text(it, color = colors.success, style = MaterialTheme.typography.bodySmall) }
        error?.let { Text(it, color = colors.danger, style = MaterialTheme.typography.bodySmall) }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun SafetyCard(controller: AppController, peerUserId: String) {
    val colors = convertColors
    var safety by remember(peerUserId) { mutableStateOf<SafetyInfo?>(null) }
    var loading by remember(peerUserId) { mutableStateOf(true) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(peerUserId) {
        loading = true
        safety = controller.safetyInfo(peerUserId)
        loading = false
    }
    val code = safety?.code.orEmpty()
    val qr = remember(code) { if (code.isNotBlank()) encodeQrBitmap(code, 420) else null }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Безопасность переписки", fontWeight = FontWeight.SemiBold)
            when {
                loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = colors.accent)
                    Text("Вычисляем код…", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                }
                safety == null -> Text("Не удалось получить код безопасности", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                code.isBlank() -> Text("У собеседника пока нет зарегистрированных E2EE-устройств", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                else -> {
                    Text("Сверьте код с собеседником по другому каналу. Если коды совпадают, ключи устройств не подменены.", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                    Surface(shape = RoundedCornerShape(12.dp), color = colors.surfaceAlt, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            code,
                            Modifier.padding(12.dp),
                            color = colors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        )
                    }
                    if (qr != null) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(210.dp).clip(RoundedCornerShape(16.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                                Image(bitmap = qr, contentDescription = "QR-код для сверки кода безопасности", modifier = Modifier.fillMaxSize().padding(8.dp))
                            }
                        }
                    }
                    Text("Активных E2EE-устройств: ${safety?.devices ?: 0}", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                    Text("Если ключ устройства собеседника менялся, код изменится — сверьте его перед отправкой чувствительных данных.", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            controller.copyMessageText(code)
                            copied = true
                        }) { Text(if (copied) "Код скопирован" else "Скопировать код") }
                    }
                }
            }
        }
    }
}

@Composable
private fun PeerProfileDialog(controller: AppController, target: User, me: User, onDismiss: () -> Unit) {
    val colors = convertColors
    var pet by remember(target.id) { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(target.id) {
        pet = runCatching { controller.api.userPet(target.id) }.getOrNull()?.takeIf { it.jStr("name").isNotBlank() }
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 720.dp)) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Avatar(target.displayNameOrUsername, 56, target.avatarUrl, frame = target.avatarFrame)
                    Column(Modifier.weight(1f)) {
                        Text(
                            target.displayNameOrUsername,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = parseHexColor(target.nicknameColorHex) ?: colors.textPrimary,
                        )
                        Text("@${target.username}${if (target.id == me.id) " · это вы" else ""}", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                        if (target.isBot) Text("Бот", color = colors.accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (!target.statusText.isNullOrBlank()) Text(target.statusText!!, color = colors.textPrimary, style = MaterialTheme.typography.bodyMedium)
                Text(
                    when {
                        target.isBanned -> "Заблокирован"
                        target.isMuted -> "Отправка сообщений ограничена"
                        target.isOnline -> "В сети"
                        else -> "Не в сети"
                    },
                    color = if (target.isBanned || target.isMuted) colors.danger else colors.textSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
                pet?.let { PetProfileCard(it, detailed = false) }
                if (target.id != me.id) SafetyCard(controller, target.id)
                GradientButton("Закрыть", onClick = onDismiss, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun RoomAssistantDialog(controller: AppController, conv: Conversation, onDismiss: () -> Unit) {
    val colors = convertColors
    val scope = rememberCoroutineScope()
    val features = conv.features
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var difficulty by remember { mutableStateOf("средне") }
    var battleTarget by remember { mutableStateOf("") }
    var santa by remember { mutableStateOf<JsonObject?>(null) }
    var wish by remember { mutableStateOf("") }

    suspend fun loadSanta() {
        if (!features.assistant || !features.secretSanta) return
        runCatching { controller.api.santaState(conv.id) }.onSuccess {
            santa = it
            if (wish.isBlank()) wish = it.jStr("myWish")
        }
    }
    LaunchedEffect(conv.id, features.secretSanta) { loadSanta() }

    fun run(block: suspend () -> JsonObject?, ok: String? = null, closeAfter: Boolean = false) {
        scope.launch {
            busy = true; error = null
            try {
                val res = block()
                if (res != null && res["state"] is JsonObject && features.secretSanta) {
                    santa = res["state"] as JsonObject
                }
                if (ok != null) info = ok
                loadSanta()
                controller.refreshAchievements()
                if (closeAfter) onDismiss()
            } catch (e: Exception) {
                error = e.message ?: "Не удалось выполнить действие"
            } finally { busy = false }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.widthIn(max = 540.dp).fillMaxWidth().heightIn(max = 700.dp)) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.SmartToy, null, tint = colors.accent, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Помощник комнаты", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = colors.textPrimary, modifier = Modifier.weight(1f))
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "Закрыть", tint = colors.textSecondary) }
                }
                val nothing = !features.games && !features.horoscope && !features.secretSanta && !features.pets && !features.captcha && !features.birthdays
                if (nothing) {
                    Text("Все функции помощника сейчас выключены. Создатель комнаты или назначенный помощник может включить их в разделе «Управление чатом».", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                }
                if (features.games) {
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceAlt, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("🎮 Игры", color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("Выберите сложность и запустите игру. Все раунды, подсказки и ответы приходят в чат. В чате можно написать ответ, «лидеры» или «стоп».", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("легко" to "Легко", "средне" to "Средне", "сложно" to "Сложно").forEach { (key, label) ->
                                    val active = difficulty == key
                                    if (active) Button(onClick = { difficulty = key }, enabled = !busy, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Text(label, fontSize = 12.5.sp) }
                                    else OutlinedButton(onClick = { difficulty = key }, enabled = !busy, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) { Text(label, fontSize = 12.5.sp) }
                                }
                            }
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf("anagram" to "Анаграммы", "quiz" to "Викторина", "crocodile" to "Крокодил").forEach { (kind, label) ->
                                    OutlinedButton(onClick = { run({ controller.api.startRoomGame(conv.id, kind, difficulty) }, "$label запущены — играйте в чате", true) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                                        Text(label, fontSize = 12.5.sp)
                                    }
                                }
                            }
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { run({ controller.api.roomGameAction(conv.id, "guess", "лидеры") }, "Рейтинг отправлен в чат", true) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("🏆 Рейтинг в чат", fontSize = 12.5.sp) }
                                OutlinedButton(onClick = { run({ controller.api.roomGameAction(conv.id, "stop") }, "Игра остановлена", true) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("⏹ Стоп", fontSize = 12.5.sp) }
                            }
                        }
                    }
                }
                if (features.horoscope) {
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceAlt, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("🔮 Гороскоп", color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            OutlinedButton(onClick = { run({ controller.api.postRoomHoroscope(conv.id) }, "Гороскоп отправлен в чат", true) }, enabled = !busy) { Text("Отправить гороскоп в чат") }
                        }
                    }
                }
                if (features.pets) {
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceAlt, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("🐾 Тамагочи", color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            Text("Уход и прокачка — в «Настройки → Тамагочи». В чат можно отправить карточку питомца, рейтинг или вызвать соперника на бой.", color = colors.textSecondary, style = MaterialTheme.typography.bodySmall)
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedButton(onClick = { run({ controller.api.postRoomPet(conv.id) }, "Карточка питомца отправлена", true) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("Показать питомца", fontSize = 12.5.sp) }
                                OutlinedButton(onClick = { run({ controller.api.postRoomPetRating(conv.id) }, "Рейтинг питомцев отправлен", true) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("🏆 Рейтинг питомцев", fontSize = 12.5.sp) }
                                OutlinedButton(onClick = { run({ controller.api.postRoomPetBattle(conv.id) }, "Рейтинговый бой проведён", true) }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("⚔️ Рейтинговый бой", fontSize = 12.5.sp) }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(battleTarget, { battleTarget = it }, label = { Text("Ник соперника") }, singleLine = true, modifier = Modifier.weight(1f))
                                OutlinedButton(onClick = { run({ controller.api.postRoomPetBattle(conv.id, battleTarget.trim()) }, "Бой проведён", true) }, enabled = !busy && battleTarget.isNotBlank()) { Text("Вызвать") }
                            }
                        }
                    }
                }
                if (features.secretSanta && santa != null) {
                    val state = santa!!
                    val joined = state.jBool("joined")
                    val drawn = state.jBool("drawn")
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceAlt, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("🎅 Тайный Санта", color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            OutlinedTextField(wish, { wish = it }, label = { Text("Пожелание (что хотите получить)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(onClick = { run({ controller.api.santaAction(conv.id, "join", wish) }, if (joined) "Пожелание обновлено" else "Вы записаны в Тайного Санту") }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text(if (joined) "Обновить пожелание" else "Участвовать", fontSize = 12.5.sp) }
                                if (joined && !drawn) OutlinedButton(onClick = { run({ controller.api.santaAction(conv.id, "leave") }, "Вы вышли из Тайного Санты") }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("Выйти", fontSize = 12.5.sp) }
                                if (!drawn) OutlinedButton(onClick = { run({ controller.api.santaAction(conv.id, "draw") }, "Жеребьёвка проведена") }, enabled = !busy, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) { Text("Жеребьёвка", fontSize = 12.5.sp) }
                            }
                            val recipient = state["recipient"] as? JsonObject
                            if (recipient != null) {
                                Text(
                                    "Ваш подопечный: ${recipient.jStr("name")} (@${recipient.jStr("username")})" +
                                        if (recipient.jStr("wish").isNotBlank()) "\nПожелание: ${recipient.jStr("wish")}" else "",
                                    color = colors.textPrimary, style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
                if (features.captcha || features.birthdays) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (features.birthdays) Text("🎂 Поздравления с днём рождения включены", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                        if (features.captcha) Text("🛡 Капча для новых участников включена", color = colors.textTertiary, style = MaterialTheme.typography.bodySmall)
                    }
                }
                info?.let { Text(it, color = colors.success, style = MaterialTheme.typography.bodySmall) }
                error?.let { Text(it, color = colors.danger, style = MaterialTheme.typography.bodySmall) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

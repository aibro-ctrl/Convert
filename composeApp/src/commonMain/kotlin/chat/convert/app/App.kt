package chat.convert.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import chat.convert.shared.model.*
import chat.convert.shared.network.ConvertApi
import chat.convert.shared.network.RealtimeClient
import chat.convert.shared.network.createPlatformHttpClient
import chat.convert.shared.validation.Validation
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.toLocalDateTime
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.dsl.module

private enum class MainTab(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Chats("Чаты", Icons.Default.Chat),
    Contacts("Контакты", Icons.Default.Contacts),
    Notifications("События", Icons.Default.Notifications),
    Profile("Профиль", Icons.Default.Person),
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
            single { AppController(get(), get(), services.cache, get(), scope) }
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
    when (val state = auth) {
        AuthState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        AuthState.LoggedOut -> AuthScreen(controller)
        is AuthState.LoggedIn -> {
            MainScreen(controller, state.user)
            val activeCall by controller.activeCall.collectAsState()
            val incoming by controller.incomingCalls.collectAsState()
            val call = activeCall
            if (call != null) {
                ActiveCallOverlay(controller, call)
            } else {
                incoming.firstOrNull()?.let { IncomingCallDialog(controller, it) }
            }
        }
    }
}

@Composable
private fun AuthScreen(controller: AppController) {
    var mode by remember { mutableStateOf("login") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var showServer by remember { mutableStateOf(false) }
    var serverInput by remember { mutableStateOf(controller.serverUrl.value) }
    val loading by controller.authLoading.collectAsState()
    val error by controller.authError.collectAsState()

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
        Card(Modifier.widthIn(max = 460.dp).padding(20.dp).verticalScroll(rememberScrollState())) {
            Column(Modifier.padding(28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Convert", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text(
                    when (mode) { "register" -> "Создайте аккаунт"; "recover" -> "Восстановление пароля"; else -> "Войдите в аккаунт" },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (mode == "register") {
                    OutlinedTextField(username, { username = it }, label = { Text("Имя пользователя") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(displayName, { displayName = it }, label = { Text("Отображаемое имя (необязательно)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email), modifier = Modifier.fillMaxWidth())
                if (mode != "recover") {
                    OutlinedTextField(password, { password = it }, label = { Text("Пароль") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                }
                if (error != null) {
                    Text(error ?: "", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Button(
                    onClick = {
                        when (mode) {
                            "register" -> controller.register(email, password, username, displayName)
                            "recover" -> controller.recover(email)
                            else -> controller.login(email, password)
                        }
                    },
                    enabled = !loading,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Text(
                        when (mode) { "register" -> "Зарегистрироваться"; "recover" -> "Отправить ссылку"; else -> "Войти" }
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    if (mode == "login") {
                        TextButton(onClick = { mode = "register"; controller.clearAuthError() }) { Text("Регистрация") }
                        TextButton(onClick = { mode = "recover"; controller.clearAuthError() }) { Text("Забыли пароль?") }
                    } else {
                        TextButton(onClick = { mode = "login"; controller.clearAuthError() }) { Text("Назад ко входу") }
                    }
                }
                HorizontalDivider()
                TextButton(onClick = { showServer = !showServer }) { Text(if (showServer) "Скрыть адрес сервера" else "Адрес сервера: ${controller.serverUrl.value}") }
                if (showServer) {
                    OutlinedTextField(serverInput, { serverInput = it }, label = { Text("https://api.example.com") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedButton(onClick = { controller.setServerUrl(serverInput) }, modifier = Modifier.fillMaxWidth()) { Text("Применить адрес") }
                }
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

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 900.dp
        if (wide) {
            Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
                Row(Modifier.fillMaxSize().padding(padding)) {
                    NavigationRail {
                        Spacer(Modifier.height(8.dp))
                        MainTab.entries.forEach { item ->
                            NavigationRailItem(
                                selected = tab == item,
                                onClick = { tab = item },
                                icon = {
                                    BadgedBox(badge = {
                                        if (item == MainTab.Chats && unread > 0) Badge { Text(if (unread > 99) "99+" else "$unread") }
                                        if (item == MainTab.Notifications && notifications.any { !it.read }) Badge()
                                    }) { Icon(item.icon, item.title) }
                                },
                                label = { Text(item.title) },
                            )
                        }
                    }
                    ConversationListPane(controller, conversations, active?.id, Modifier.width(340.dp).fillMaxHeight())
                    VerticalDivider()
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when (tab) {
                            MainTab.Chats -> if (active != null) ChatPane(controller, active!!, user) else EmptyChatPlaceholder()
                            MainTab.Contacts -> ContactsPane(controller, user)
                            MainTab.Notifications -> NotificationsPane(controller, notifications)
                            MainTab.Profile -> ProfilePane(controller, user)
                            MainTab.Settings -> SettingsPane(controller, user)
                        }
                    }
                }
            }
        } else {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = {
                    if (active == null) {
                        NavigationBar {
                            MainTab.entries.forEach { item ->
                                NavigationBarItem(
                                    selected = tab == item,
                                    onClick = { tab = item },
                                    icon = {
                                        BadgedBox(badge = {
                                            if (item == MainTab.Chats && unread > 0) Badge { Text(if (unread > 99) "99+" else "$unread") }
                                            if (item == MainTab.Notifications && notifications.any { !it.read }) Badge()
                                        }) { Icon(item.icon, item.title) }
                                    },
                                    label = { Text(item.title, fontSize = 11.sp) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = convertColors.accent,
                                        selectedTextColor = convertColors.accent,
                                        indicatorColor = convertColors.accentSoft,
                                        unselectedIconColor = convertColors.textSecondary,
                                        unselectedTextColor = convertColors.textSecondary,
                                    ),
                                )
                            }
                        }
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
                        MainTab.Profile -> ProfilePane(controller, user)
                        MainTab.Settings -> SettingsPane(controller, user)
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
private fun EmptyChatPlaceholder() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Chat, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Выберите чат или начните новый разговор", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Avatar(name: String, size: Int = 44) {
    val palettes = listOf(
        Color(0xFF5B57E8) to Color(0xFF8A5CF5),
        Color(0xFF0E9F8E) to Color(0xFF2BC4A8),
        Color(0xFFE0663A) to Color(0xFFF29A4A),
        Color(0xFFC2458F) to Color(0xFFE86FA9),
        Color(0xFF2D7FF0) to Color(0xFF57A8FF),
        Color(0xFF9457D6) to Color(0xFFC07EF0),
    )
    val (start, end) = palettes[((name.hashCode() % palettes.size) + palettes.size) % palettes.size]
    Box(
        Modifier.size(size.dp).clip(CircleShape).background(Brush.linearGradient(listOf(start, end))),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().split(Regex("\\s+")).map { it.firstOrNull()?.uppercase() ?: "" }.take(2).joinToString("").ifBlank { "?" },
            fontWeight = FontWeight.Bold,
            color = Color.White,
            fontSize = (size * 0.36f).sp,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationListPane(controller: AppController, conversations: List<Conversation>, activeId: String?, modifier: Modifier = Modifier) {
    var query by remember { mutableStateOf("") }
    var showNewChat by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("all") }
    var menuFor by remember { mutableStateOf<String?>(null) }
    val syncing by controller.syncing.collectAsState()
    val colors = convertColors
    val unarchived = conversations.filter { !it.isArchived }
    val filters = listOf(
        "all" to "Все",
        "direct" to "Личные",
        "groups" to "Группы",
        "favorites" to "Избранное",
        "archive" to "Архив",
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
            query.isBlank() || conv.title.contains(query, ignoreCase = true) || conv.preview.contains(query, ignoreCase = true)
        }
        .sortedWith(compareByDescending<Conversation> { it.isPinned }.thenByDescending { it.lastMessageAt ?: it.updatedAt })
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Сообщения", style = MaterialTheme.typography.headlineSmall)
                Text(if (unarchived.isEmpty()) "Начните разговор" else "${unarchived.size} чатов", style = MaterialTheme.typography.bodySmall, color = colors.textTertiary)
            }
            IconButton(onClick = { controller.refreshAll() }, enabled = !syncing) { Icon(Icons.Default.Refresh, "Обновить") }
            FilledTonalIconButton(
                onClick = { showNewChat = true },
                shape = RoundedCornerShape(12.dp),
                colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = colors.accentSoft, contentColor = colors.accent),
            ) { Icon(Icons.Default.Add, "Новый чат") }
        }
        OutlinedTextField(
            query, { query = it },
            placeholder = { Text("Поиск чатов и сообщений") },
            leadingIcon = { Icon(Icons.Default.Search, null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Очистить") } },
            singleLine = true,
            shape = RoundedCornerShape(13.dp),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = colors.surfaceAlt,
                focusedContainerColor = colors.surface,
                unfocusedBorderColor = Color.Transparent,
                focusedBorderColor = colors.accent,
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        )
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            filters.forEach { (key, label) ->
                val active = filter == key
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (active) colors.accentSoft else Color.Transparent,
                    modifier = Modifier.clickable { filter = key },
                ) {
                    Text(
                        label,
                        Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                        color = if (active) colors.accent else colors.textSecondary,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
        if (filtered.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Icon(if (filter == "archive") Icons.Default.Archive else Icons.Default.ChatBubbleOutline, null, Modifier.size(42.dp), tint = colors.textTertiary)
                Spacer(Modifier.height(10.dp))
                Text(
                    when {
                        query.isNotBlank() -> "Ничего не найдено"
                        filter == "archive" -> "Архив пуст"
                        else -> "Чатов пока нет"
                    },
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (filter == "archive") "Сюда попадают чаты, которые вы убрали из списка." else "Создайте личный диалог или группу.",
                    style = MaterialTheme.typography.bodySmall, color = colors.textSecondary,
                )
            }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 6.dp)) {
            items(filtered, key = { it.id }) { conv ->
                val selected = conv.id == activeId
                Box {
                    Surface(
                        color = if (selected) colors.accentSoft else Color.Transparent,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth().clickable { controller.openConversation(conv) },
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box {
                                Avatar(conv.title)
                                if (conv.otherUser?.isOnline == true) {
                                    Box(Modifier.size(13.dp).clip(CircleShape).background(colors.online).align(Alignment.BottomEnd))
                                }
                            }
                            Spacer(Modifier.width(11.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        conv.title,
                                        fontWeight = if (conv.unreadCount > 0) FontWeight.Bold else FontWeight.SemiBold,
                                        color = if (selected) colors.accent else colors.textPrimary,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                                    )
                                    if (conv.isMuted) {
                                        Icon(Icons.Default.NotificationsOff, null, Modifier.size(14.dp), tint = colors.textTertiary)
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(formatShortTime(conv.lastMessageAt ?: conv.updatedAt), style = MaterialTheme.typography.labelSmall, color = colors.textTertiary)
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (conv.isPinned) {
                                        Icon(Icons.Default.PushPin, "Закреплён", Modifier.size(13.dp), tint = colors.accent)
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    if (conv.isFavorites) {
                                        Icon(Icons.Default.Star, "Избранное", Modifier.size(13.dp), tint = colors.accent)
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        when {
                                            !conv.draft.isNullOrBlank() -> "Черновик: ${conv.draft}"
                                            conv.type == "public" && !conv.joined -> "Публичный чат · нажмите, чтобы войти"
                                            else -> conv.preview
                                        },
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                        color = if (!conv.draft.isNullOrBlank()) colors.danger else colors.textSecondary,
                                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                                    )
                                    if (conv.unreadCount > 0) {
                                        Spacer(Modifier.width(6.dp))
                                        Badge(containerColor = if (conv.isMuted) colors.surfaceAlt else colors.accent, contentColor = if (conv.isMuted) colors.textSecondary else colors.onAccent) {
                                            Text(if (conv.unreadCount > 99) "99+" else "${conv.unreadCount}")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    // Long press / secondary click opens chat actions on Compose Android & Windows.
                    Box(
                        Modifier.matchParentSize().combinedClickable(
                            onClick = { controller.openConversation(conv) },
                            onLongClick = { menuFor = conv.id },
                            onLongClickLabel = "Действия с чатом",
                        ),
                    )
                    DropdownMenu(expanded = menuFor == conv.id, onDismissRequest = { menuFor = null }) {
                        if (conv.joined) {
                            DropdownMenuItem(
                                text = { Text(if (conv.isPinned) "Открепить" else "Закрепить") },
                                leadingIcon = { Icon(Icons.Default.PushPin, null) },
                                onClick = { menuFor = null; controller.togglePinned(conv) },
                            )
                            DropdownMenuItem(
                                text = { Text(if (conv.isArchived) "Вернуть из архива" else "В архив") },
                                leadingIcon = { Icon(Icons.Default.Archive, null) },
                                onClick = { menuFor = null; controller.toggleArchived(conv) },
                            )
                            DropdownMenuItem(
                                text = { Text(if (conv.isMuted) "Включить уведомления" else "Отключить уведомления") },
                                leadingIcon = { Icon(if (conv.isMuted) Icons.Default.Notifications else Icons.Default.NotificationsOff, null) },
                                onClick = { menuFor = null; controller.toggleMute(conv) },
                            )
                            DropdownMenuItem(
                                text = { Text(if (conv.type == "direct" || conv.type == "public") "Удалить из списка" else "Покинуть чат") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Filled.Logout, null) },
                                onClick = { menuFor = null; controller.leaveConversation(conv) },
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text("Присоединиться к чату") },
                                leadingIcon = { Icon(Icons.Default.Login, null) },
                                onClick = { menuFor = null; controller.openConversation(conv) },
                            )
                        }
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
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(query) {
        if (query.trim().length < 2) { results = emptyList(); return@LaunchedEffect }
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
                    if (selected.isNotEmpty()) Text("Выбрано: ${selected.size}", style = MaterialTheme.typography.labelMedium)
                }
                OutlinedTextField(query, { query = it }, label = { Text("Поиск пользователей (мин. 2 символа)") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                LazyColumn(Modifier.heightIn(max = 300.dp)) {
                    items(results, key = { it.id }) { u ->
                        Row(Modifier.fillMaxWidth().clickable {
                            if (groupMode) {
                                selected = if (u.id in selected) selected - u.id else selected + u.id
                            } else {
                                onDismiss()
                                controller.startDirect(u)
                            }
                        }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(u.displayNameOrUsername, 38)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(u.displayNameOrUsername, fontWeight = FontWeight.Medium)
                                Text("@${u.username}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (groupMode) Checkbox(checked = u.id in selected, onCheckedChange = null)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Отмена") }
                    if (groupMode) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                controller.createGroup(groupName, selected.toList()) { onDismiss() }
                            },
                            enabled = groupName.isNotBlank() && selected.isNotEmpty(),
                        ) { Text("Создать группу") }
                    }
                }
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
    val messageTextSize = when (appSettings.messageTextSize) { "sm" -> 13.5f; "lg" -> 16.5f; else -> 14.5f }
    var text by remember(conv.id) { mutableStateOf("") }
    var replyTo by remember(conv.id) { mutableStateOf<Message?>(null) }
    var editing by remember(conv.id) { mutableStateOf<Message?>(null) }
    var reactionTarget by remember { mutableStateOf<Message?>(null) }
    var showManage by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val pickFile = rememberFilePicker { file -> if (file != null) controller.uploadAndSend(file, replyTo?.id) { replyTo = null } }
    val typingNames = typingMap[conv.id].orEmpty().filter { it != me.id }
    val canSend = conv.joined

    LaunchedEffect(messages.size, conv.id) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
    }

    Column(Modifier.fillMaxSize()) {
        Surface(color = convertColors.sidebar, tonalElevation = 0.dp) {
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val colors = convertColors
                IconButton(onClick = { controller.closeConversation() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад") }
                Avatar(conv.title, 38)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(conv.title, style = MaterialTheme.typography.titleMedium, color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                IconButton(onClick = { controller.startCall(conv, "audio") }, enabled = conv.joined) { Icon(Icons.Default.Call, "Аудиозвонок", tint = colors.textSecondary) }
                IconButton(onClick = { controller.startCall(conv, "video") }, enabled = conv.joined) { Icon(Icons.Default.Videocam, "Видеозвонок", tint = colors.textSecondary) }
                var menu by remember { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Меню", tint = colors.textSecondary) }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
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
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (loading && messages.isEmpty()) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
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
                    items(messages, key = { it.id }) { message ->
                        MessageRow(
                            message = message,
                            me = me,
                            showSender = conv.type != "direct" && message.senderId != me.id,
                            onReply = { replyTo = message; editing = null },
                            onEdit = { editing = message; replyTo = null; text = message.content },
                            onDelete = { controller.deleteMessage(message.id) },
                            onReact = { emoji -> controller.toggleReaction(message, emoji) },
                            onAddReaction = { reactionTarget = message },
                            onVote = { index -> controller.votePoll(message.id, index) },
                            contentSizeSp = messageTextSize,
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
            Surface(tonalElevation = 3.dp) {
                Column(Modifier.fillMaxWidth().padding(8.dp)) {
                    val reply = replyTo
                    val edit = editing
                    if (reply != null || edit != null) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (edit != null) Icons.Default.Edit else Icons.AutoMirrored.Filled.Reply, null, Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Column(Modifier.weight(1f)) {
                                Text(if (edit != null) "Редактирование" else "Ответ ${reply?.senderName ?: ""}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                Text((edit ?: reply)?.content?.take(100) ?: "Вложение", maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { replyTo = null; editing = null; text = "" }) { Icon(Icons.Default.Close, "Отмена") }
                        }
                    }
                    Row(verticalAlignment = Alignment.Bottom) {
                        IconButton(onClick = { pickFile() }) { Icon(Icons.Default.AttachFile, "Прикрепить файл") }
                        OutlinedTextField(
                            value = text,
                            onValueChange = { value ->
                                text = value
                                if (value.isNotBlank()) {
                                    scope.launch { delay(700); if (text.isNotBlank()) controller.sendTyping() }
                                }
                            },
                            placeholder = { Text(if (editing != null) "Изменить сообщение…" else "Сообщение…") },
                            maxLines = 5,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(20.dp),
                        )
                        IconButton(
                            onClick = {
                                val currentText = text
                                val editMessage = editing
                                val replyMessage = replyTo
                                text = ""
                                if (editMessage != null) {
                                    editing = null
                                    controller.sendMessage(currentText, editingId = editMessage.id)
                                } else {
                                    replyTo = null
                                    controller.sendMessage(currentText, replyToId = replyMessage?.id)
                                }
                            },
                            enabled = text.isNotBlank() || editing != null,
                        ) { Icon(Icons.AutoMirrored.Filled.Send, "Отправить") }
                    }
                }
            }
        }
    }

    reactionTarget?.let { target ->
        ReactionPickerDialog(onDismiss = { reactionTarget = null }) { emoji ->
            controller.toggleReaction(target, emoji)
            reactionTarget = null
        }
    }
    if (showManage) MembersDialog(controller, conv, me) { showManage = false }
}

@Composable
private fun MessageRow(
    message: Message,
    me: User,
    showSender: Boolean,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onReact: (String) -> Unit,
    onAddReaction: () -> Unit,
    onVote: (Int) -> Unit,
    contentSizeSp: Float = 14.5f,
) {
    val mine = message.senderId == me.id
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
        if (showSender) Text(message.senderName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(start = 8.dp, bottom = 2.dp))
        val colors = convertColors
        Surface(
            color = if (mine) colors.bubbleOut else colors.bubbleIn,
            contentColor = if (mine) colors.bubbleOutText else colors.bubbleInText,
            border = androidx.compose.foundation.BorderStroke(1.dp, if (mine) colors.accent.copy(alpha = 0.18f) else colors.border),
            shape = RoundedCornerShape(topStart = 17.dp, topEnd = 17.dp, bottomStart = if (mine) 17.dp else 6.dp, bottomEnd = if (mine) 6.dp else 17.dp),
            shadowElevation = if (mine) 0.dp else 1.dp,
            modifier = Modifier.widthIn(max = 620.dp),
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                if (message.replyToId != null && !message.replyToPreview.isNullOrBlank()) {
                    Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                        Text(message.replyToPreview ?: "", Modifier.padding(6.dp), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (message.forwarded) Text("Переслано", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (message.deleted) {
                    Text("[сообщение удалено]", color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    if (message.content.isNotBlank()) {
                        Text(message.content, style = MaterialTheme.typography.bodyMedium, fontSize = contentSizeSp.sp, lineHeight = (contentSizeSp * 1.4f).sp)
                    }
                    message.attachments.forEach { att ->
                        Row(Modifier.padding(top = 6.dp).clickable { att.url?.let { PlatformBridge.openUrl(it) } }, verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (att.contentType.startsWith("image/")) Icons.Default.Image else Icons.Default.InsertDriveFile, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("${att.fileName} · ${formatSize(att.sizeBytes)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(formatShortTime(message.createdAt), style = MaterialTheme.typography.labelSmall, color = if (mine) colors.bubbleOutText.copy(alpha = 0.6f) else colors.bubbleMeta)
                    if (message.editedAt != null) Text(" · изменено", style = MaterialTheme.typography.labelSmall, color = if (mine) colors.bubbleOutText.copy(alpha = 0.6f) else colors.bubbleMeta)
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
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("Ответить") }, onClick = { menu = false; onReply() }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.Reply, null) })
                                if (mine) DropdownMenuItem(text = { Text("Редактировать") }, onClick = { menu = false; onEdit() }, leadingIcon = { Icon(Icons.Default.Edit, null) })
                                if (mine || me.role == "admin" || me.role == "moderator") {
                                    DropdownMenuItem(text = { Text("Удалить") }, onClick = { menu = false; onDelete() }, leadingIcon = { Icon(Icons.Default.Delete, null) })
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
                                color = if (selectedByMe) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.surface,
                                modifier = Modifier.clickable { onReact(emoji) },
                            ) { Text("$emoji ${users.size}", Modifier.padding(horizontal = 7.dp, vertical = 3.dp), fontSize = 12.sp) }
                        }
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
    val canManage = me.role == "admin" || conv.members.firstOrNull { it.userId == me.id }?.role in setOf("owner", "admin", "moderator")
    LaunchedEffect(query) {
        if (query.trim().length >= 2) { delay(300); results = controller.searchUsers(query.trim()).filter { u -> conv.memberIds.none { it == u.id } } } else results = emptyList()
    }
    Dialog(onDismissRequest = onDismiss) {
        Card(Modifier.widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 680.dp)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Участники чата", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (conv.type != "direct" && canManage) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(name, { name = it }, label = { Text("Название чата") }, singleLine = true, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { controller.renameConversation(conv, name) }, enabled = name.isNotBlank() && name != conv.name) { Text("Сохранить") }
                    }
                }
                LazyColumn(Modifier.weight(1f, fill = false).heightIn(max = 260.dp)) {
                    items(conv.members, key = { it.userId }) { member ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Avatar(member.displayName ?: member.username, 36)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(member.displayName ?: member.username, fontWeight = FontWeight.Medium)
                                Text("@${member.username} · ${member.role}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            Row(Modifier.fillMaxWidth().clickable { controller.addMember(conv, u.id); query = "" }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Avatar(u.displayNameOrUsername, 32)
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
private fun ContactsPane(controller: AppController, me: User) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<User>>(emptyList()) }
    var friends by remember { mutableStateOf<List<User>>(emptyList()) }
    var refreshKey by remember { mutableStateOf(0) }
    LaunchedEffect(refreshKey) { friends = runCatching { controller.api.friends() }.getOrDefault(emptyList()) }
    LaunchedEffect(query) {
        if (query.trim().length >= 2) { delay(300); results = controller.searchUsers(query.trim()) } else results = emptyList()
    }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Контакты", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        OutlinedTextField(query, { query = it }, label = { Text("Поиск пользователей") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        if (results.isNotEmpty()) {
            Text("Результаты поиска", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            LazyColumn(Modifier.heightIn(max = 260.dp)) {
                items(results, key = { it.id }) { u ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Avatar(u.displayNameOrUsername, 40)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(u.displayNameOrUsername, fontWeight = FontWeight.Medium)
                            Text("@${u.username}" + if (u.isOnline) " · в сети" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        TextButton(onClick = { controller.startDirect(u) }) { Text("Написать") }
                        if (u.id != me.id && friends.none { it.id == u.id }) {
                            TextButton(onClick = { controller.sendFriendRequest(u.id) }) { Text("В друзья") }
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Друзья (${friends.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            IconButton(onClick = { refreshKey++ }) { Icon(Icons.Default.Refresh, "Обновить") }
        }
        if (friends.isEmpty()) Text("Список друзей пуст. Найдите пользователя через поиск.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxSize()) {
            items(friends, key = { it.id }) { u ->
                Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(u.displayNameOrUsername, 40)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(u.displayNameOrUsername, fontWeight = FontWeight.Medium)
                        Text("@${u.username}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { controller.startDirect(u) }) { Text("Написать") }
                    TextButton(onClick = { controller.removeFriend(u.id); refreshKey++ }) { Text("Удалить") }
                }
            }
        }
    }
}

@Composable
private fun NotificationsPane(controller: AppController, notifications: List<Notification>) {
    LaunchedEffect(Unit) { controller.refreshNotifications() }
    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Уведомления", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(onClick = { controller.markAllNotificationsRead() }, enabled = notifications.any { !it.read }) { Text("Прочитать все") }
        }
        if (notifications.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Уведомлений пока нет", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(notifications, key = { it.id }) { n ->
                Card(Modifier.fillMaxWidth().clickable {
                    if (!n.read) controller.markNotificationReadPublic(n.id)
                    n.conversationId?.let { controller.openConversationById(it) }
                }) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (!n.read) Box(Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                when (n.type) {
                                    "friend_request" -> "Заявка в друзья"
                                    "friend_accepted" -> "Заявка принята"
                                    "mention" -> "Упоминание"
                                    "room_invite" -> "Приглашение в чат"
                                    "incoming_call" -> "Входящий звонок"
                                    "message" -> "Новое сообщение"
                                    else -> "Событие"
                                },
                                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                            )
                            Text(formatShortTime(n.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(buildString {
                            n.actorDisplayName?.let { append("$it: ") }
                            append(n.content ?: n.conversationName ?: "Откройте чат, чтобы посмотреть подробности")
                        }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (n.type == "friend_request" && !n.read) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { controller.acceptFriendRequest(n) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) { Text("Принять") }
                                OutlinedButton(onClick = { controller.rejectFriendRequest(n) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) { Text("Отклонить") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfilePane(controller: AppController, user: User) {
    var displayName by remember(user.id) { mutableStateOf(user.displayName ?: "") }
    var statusText by remember(user.id) { mutableStateOf(user.statusText ?: "") }
    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    val pickAvatar = rememberFilePicker { file -> if (file != null) controller.uploadAvatar(file) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Профиль", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(user.displayNameOrUsername, 64)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(user.displayNameOrUsername, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text("@${user.username} · ${user.email}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(roleLabel(user.role), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                    }
                    OutlinedButton(onClick = { pickAvatar() }) { Icon(Icons.Default.Upload, null, Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("Аватар") }
                }
                if (user.isBanned) Text("Аккаунт заблокирован до ${user.bannedUntil}", color = MaterialTheme.colorScheme.error)
                if (user.isMuted) Text("Отправка сообщений ограничена до ${user.mutedUntil}", color = MaterialTheme.colorScheme.error)
            }
        }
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
                OutlinedTextField(currentPassword, { currentPassword = it }, label = { Text("Текущий пароль") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(newPassword, { newPassword = it }, label = { Text("Новый пароль (минимум 8 символов)") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
                Button(onClick = { controller.changePassword(currentPassword, newPassword); currentPassword = ""; newPassword = "" }, enabled = currentPassword.isNotBlank() && newPassword.length >= 8) { Text("Изменить пароль") }
            }
        }
        OutlinedButton(onClick = { controller.logout() }, modifier = Modifier.fillMaxWidth()) { Icon(Icons.AutoMirrored.Filled.Logout, null); Spacer(Modifier.width(6.dp)); Text("Выйти из аккаунта") }
    }
}

private fun roleLabel(role: String): String = when (role) {
    "admin" -> "Администратор"
    "moderator" -> "Модератор"
    "vip" -> "VIP"
    else -> "Пользователь"
}

@Composable
private fun SettingsPane(controller: AppController, user: User) {
    val settings by controller.settings.collectAsState()
    val serverUrl by controller.serverUrl.collectAsState()
    var serverInput by remember(serverUrl) { mutableStateOf(serverUrl) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Text("Настройки", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Оформление", fontWeight = FontWeight.SemiBold)
                Text("Тема применяется ко всем экранам и сохраняется на устройстве.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val colors = convertColors
                    listOf(
                        Triple("system", "Система", Icons.Default.SettingsBrightness),
                        Triple("light", "Светлая", Icons.Default.LightMode),
                        Triple("dark", "Тёмная", Icons.Default.DarkMode),
                    ).forEach { (value, label, icon) ->
                        val active = settings.theme == value
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) colors.accentSoft else colors.surfaceAlt,
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (active) colors.accent else colors.border),
                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { controller.setSetting { it.copy(theme = value) } },
                        ) {
                            Row(Modifier.padding(vertical = 10.dp, horizontal = 6.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, null, Modifier.size(16.dp), tint = if (active) colors.accent else colors.textSecondary)
                                Spacer(Modifier.width(5.dp))
                                Text(label, style = MaterialTheme.typography.labelLarge, color = if (active) colors.accent else colors.textSecondary, maxLines = 1)
                            }
                        }
                    }
                }
                Text("Размер текста сообщений", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val colors = convertColors
                    listOf("sm" to "Мелкий", "md" to "Обычный", "lg" to "Крупный").forEach { (value, label) ->
                        val active = settings.messageTextSize == value
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (active) colors.accentSoft else colors.surfaceAlt,
                            border = androidx.compose.foundation.BorderStroke(1.dp, if (active) colors.accent else colors.border),
                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { controller.setSetting { it.copy(messageTextSize = value) } },
                        ) {
                            Text(
                                label,
                                Modifier.padding(vertical = 10.dp),
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                style = MaterialTheme.typography.labelLarge,
                                color = if (active) colors.accent else colors.textSecondary,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Сервер", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(serverInput, { serverInput = it }, label = { Text("Адрес API") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("После смены сервера потребуется войти заново.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { controller.setServerUrl(serverInput); controller.logout() }, enabled = serverInput.isNotBlank() && serverInput.trimEnd('/') != serverUrl) { Text("Сменить сервер и выйти") }
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Уведомления и запуск", fontWeight = FontWeight.SemiBold)
                SettingSwitch("Системные уведомления", settings.desktopNotifications) { checked -> controller.setSetting { it.copy(desktopNotifications = checked) } }
                SettingSwitch("Автозапуск при входе в систему", settings.autostart) { checked ->
                    val applied = PlatformBridge.setAutostart(checked)
                    if (applied) controller.setSetting { it.copy(autostart = checked) }
                }
                SettingSwitch("Сворачивать в трей при закрытии окна", settings.minimizeToTray) { checked -> controller.setSetting { it.copy(minimizeToTray = checked) } }
                Text("Автозапуск доступен в установленной версии для Windows.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("О приложении", fontWeight = FontWeight.SemiBold)
                Text("Convert ${PlatformInfo.version} · ${PlatformInfo.platform} · ${PlatformInfo.deviceName}")
                Text("Пользователь: @${user.username} (${user.id})", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Пароли и токены хранятся в защищённом хранилище устройства. Сквозное шифрование (E2EE) не заявлено: транспорт защищён TLS, доступ ограничен RLS и приватным хранилищем файлов.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        OutlinedButton(onClick = { controller.logout() }, modifier = Modifier.fillMaxWidth()) { Text("Выйти из аккаунта") }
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
private fun IncomingCallDialog(controller: AppController, call: Call) {
    AlertDialog(
        onDismissRequest = { controller.declineCall(call) },
        icon = { Icon(if (call.kind == "video") Icons.Default.Videocam else Icons.Default.Call, null) },
        title = { Text(if (call.kind == "video") "Входящий видеозвонок" else "Входящий звонок") },
        text = { Text("${call.startedByName ?: "Пользователь"} · ${call.conversationName ?: "Convert"}") },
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

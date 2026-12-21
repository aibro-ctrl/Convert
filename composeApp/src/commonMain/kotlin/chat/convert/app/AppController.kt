package chat.convert.app

import chat.convert.shared.model.*
import chat.convert.shared.network.ApiException
import chat.convert.shared.network.ConvertApi
import chat.convert.shared.network.RealtimeClient
import chat.convert.shared.network.convertJson
import chat.convert.shared.network.randomUuid
import chat.convert.shared.storage.ChatCache
import chat.convert.shared.storage.StoredSession
import chat.convert.shared.validation.Validation
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

sealed interface AuthState {
    data object Loading : AuthState
    data object LoggedOut : AuthState
    data class LoggedIn(val user: User) : AuthState
}

data class ActiveCallState(
    val call: Call,
    val token: CallToken,
    val isCaller: Boolean,
    val conversationTitle: String,
)

class AppController(
    val api: ConvertApi,
    private val realtime: RealtimeClient,
    private val cache: ChatCache,
    private val http: io.ktor.client.HttpClient,
    private val scope: CoroutineScope,
) {
    private val _auth = MutableStateFlow<AuthState>(AuthState.Loading)
    val auth: StateFlow<AuthState> = _auth.asStateFlow()
    private val _authLoading = MutableStateFlow(false)
    val authLoading: StateFlow<Boolean> = _authLoading.asStateFlow()
    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()
    private val _serverUrl = MutableStateFlow(api.baseUrl)
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    private val _conversationsLoading = MutableStateFlow(false)
    val conversationsLoading: StateFlow<Boolean> = _conversationsLoading.asStateFlow()
    private val _activeConversation = MutableStateFlow<Conversation?>(null)
    val activeConversation: StateFlow<Conversation?> = _activeConversation.asStateFlow()
    private val _messages = MutableStateFlow<List<Message>>(emptyList())
    val messages: StateFlow<List<Message>> = _messages.asStateFlow()
    private val _messagesLoading = MutableStateFlow(false)
    val messagesLoading: StateFlow<Boolean> = _messagesLoading.asStateFlow()
    private val _hasMore = MutableStateFlow(false)
    val hasMore: StateFlow<Boolean> = _hasMore.asStateFlow()
    private val _loadingOlder = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = _loadingOlder.asStateFlow()

    private val _notifications = MutableStateFlow<List<Notification>>(emptyList())
    val notifications: StateFlow<List<Notification>> = _notifications.asStateFlow()
    private val _incomingCalls = MutableStateFlow<List<Call>>(emptyList())
    val incomingCalls: StateFlow<List<Call>> = _incomingCalls.asStateFlow()
    private val _activeCall = MutableStateFlow<ActiveCallState?>(null)
    val activeCall: StateFlow<ActiveCallState?> = _activeCall.asStateFlow()
    private val _typing = MutableStateFlow<Map<String, Set<String>>>(emptyMap())
    val typing: StateFlow<Map<String, Set<String>>> = _typing.asStateFlow()
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()
    private val _achievements = MutableStateFlow<Map<String, Achievement>>(emptyMap())
    val achievements: StateFlow<Map<String, Achievement>> = _achievements.asStateFlow()
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()
    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private var pollingJob: Job? = null
    private var activeCallId: String? = null

    init {
        scope.launch {
            realtime.events.collect { handleRealtimeEvent(it) }
        }
        scope.launch {
            realtime.connected.collect { isConnected ->
                _connected.value = isConnected
                if (isConnected && _auth.value is AuthState.LoggedIn) refreshAll()
            }
        }
    }

    private fun emitInfo(message: String) { _events.tryEmit(UiEvent.Info(message)) }
    private fun emitError(message: String) { _events.tryEmit(UiEvent.Error(message)) }

    fun setServerUrl(url: String) {
        val normalized = ConvertApi.normalizeBaseUrl(url)
        api.updateBaseUrl(normalized)
        _serverUrl.value = normalized
    }

    /** Releases sockets, timers and the controller scope when the Compose application is disposed. */
    fun close() {
        realtime.stop()
        pollingJob?.cancel()
        pollingJob = null
        scope.cancel()
    }

    fun bootstrap() {
        scope.launch {
            val stored = api.restoreSession()
            if (stored?.accessToken.isNullOrBlank()) {
                clearSessionState()
                _auth.value = AuthState.LoggedOut
                return@launch
            }
            _auth.value = AuthState.Loading
            try {
                val user = api.me()
                onLoggedIn(user)
            } catch (e: Exception) {
                // Try one token refresh before giving up (e.g. access token expired while app was closed).
                if (api.refreshAccessToken()) {
                    runCatching { api.me() }.onSuccess { onLoggedIn(it) }.onFailure { clearSessionState(); _auth.value = AuthState.LoggedOut }
                } else {
                    clearSessionState()
                    _auth.value = AuthState.LoggedOut
                }
            }
        }
    }

    /** Drops every in-memory and cached trace of a previous account so a new login never flashes stale chats. */
    private fun clearSessionState() {
        _conversations.value = emptyList()
        _conversationsLoading.value = false
        _messages.value = emptyList()
        _activeConversation.value = null
        _notifications.value = emptyList()
        _incomingCalls.value = emptyList()
        _activeCall.value = null
        _achievements.value = emptyMap()
        runCatching { cache.clear() }
    }

    private fun onLoggedIn(user: User) {
        // Start each session from a clean slate: never pre-fill the list with the previous session's cache,
        // otherwise the chat list of another account flashes for a moment before the fresh response arrives.
        clearSessionState()
        _auth.value = AuthState.LoggedIn(user)
        _authError.value = null
        _conversationsLoading.value = true
        realtime.start(scope)
        startPolling()
        scope.launch {
            runCatching { api.registerDevice(PlatformInfo.platform, PlatformInfo.deviceName, PlatformBridge.pushToken()) }
            refreshAll()
        }
    }

    /** `identifier` may be an email or a username — the backend resolves usernames to the account email. */
    fun login(email: String, password: String) {
        scope.launch {
            _authError.value = null
            if (email.isBlank()) { _authError.value = "Введите email или имя пользователя"; return@launch }
            if (password.isBlank()) { _authError.value = "Введите пароль"; return@launch }
            _authLoading.value = true
            try {
                val result = api.login(email, password)
                onLoggedIn(result.user)
            } catch (e: Exception) {
                _authError.value = friendlyError(e)
            } finally {
                _authLoading.value = false
            }
        }
    }

    fun register(email: String, password: String, username: String, displayName: String, onEmailConfirmation: (String) -> Unit = {}) {
        scope.launch {
            _authError.value = null
            Validation.email(email)?.let { _authError.value = it; return@launch }
            Validation.username(username)?.let { _authError.value = it; return@launch }
            Validation.password(password)?.let { _authError.value = it; return@launch }
            if (!email.contains('@') || !email.substringAfter('@').contains('.')) { _authError.value = "Некорректный email"; return@launch }
            _authLoading.value = true
            try {
                val result = api.register(email.trim(), password, username.trim(), displayName.ifBlank { null })
                if (result.emailConfirmationRequired) {
                    onEmailConfirmation(email.trim())
                } else {
                    onLoggedIn(result.user)
                }
            } catch (e: Exception) {
                _authError.value = friendlyError(e)
            } finally {
                _authLoading.value = false
            }
        }
    }

    /** Async username availability check used by the registration form. */
    fun checkUsername(username: String, onResult: (Boolean, Boolean) -> Unit) {
        scope.launch {
            try {
                val res = api.checkUsername(username)
                onResult(res.available, res.valid)
            } catch (e: Exception) {
                onResult(false, false)
            }
        }
    }

    fun recover(email: String, onSent: () -> Unit = {}) {
        scope.launch {
            _authError.value = null
            Validation.email(email)?.let { _authError.value = it; return@launch }
            _authLoading.value = true
            try {
                api.recover(email)
                onSent()
                emitInfo("Если аккаунт существует, письмо со ссылкой для сброса пароля отправлено")
            } catch (e: Exception) {
                _authError.value = friendlyError(e)
            } finally {
                _authLoading.value = false
            }
        }
    }

    fun clearAuthError() { _authError.value = null }

    fun logout() {
        scope.launch {
            runCatching { api.logout() }
            realtime.stop()
            pollingJob?.cancel()
            pollingJob = null
            clearSessionState()
            _auth.value = AuthState.LoggedOut
        }
    }

    private fun currentUserId(): String? = (api.userId ?: (api.restoreSession()?.userId))

    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive) {
                delay(6000)
                if (_auth.value is AuthState.LoggedIn) {
                    runCatching { refreshConversations(silent = true) }
                    runCatching { refreshIncomingCalls() }
                    val active = _activeConversation.value
                    if (active != null) runCatching { refreshMessages(active.id, silent = true) }
                }
            }
        }
    }

    fun refreshAll() {
        scope.launch {
            _syncing.value = true
            try {
                _conversationsLoading.value = true
                refreshConversations(silent = true)
                refreshNotifications()
                refreshIncomingCalls()
                refreshAchievements()
            } finally {
                _conversationsLoading.value = false
                _syncing.value = false
            }
        }
    }

    suspend fun refreshConversations(silent: Boolean = false) {
        if (!silent) { _syncing.value = true; _conversationsLoading.value = true }
        try {
            val list = api.conversations()
            _conversations.value = list
            cache.cacheConversations(list)
            _activeConversation.value?.let { active ->
                list.firstOrNull { it.id == active.id }?.let { _activeConversation.value = it }
            }
        } catch (e: Exception) {
            if (!silent) emitError(friendlyError(e))
        } finally {
            if (!silent) { _syncing.value = false; _conversationsLoading.value = false }
        }
    }

    fun openConversation(conversation: Conversation) {
        scope.launch {
            if (conversation.type == "public" && !conversation.joined) {
                try {
                    val joined = api.joinConversation(conversation.id)
                    upsertConversation(joined)
                    openConversation(joined)
                } catch (e: Exception) {
                    emitError(friendlyError(e))
                }
                return@launch
            }
            _activeConversation.value = conversation
            _messages.value = cache.cachedMessages(conversation.id)
            _hasMore.value = false
            refreshMessages(conversation.id)
        }
    }

    fun closeConversation() {
        _activeConversation.value = null
        _messages.value = emptyList()
        _typing.value = emptyMap()
    }

    suspend fun refreshMessages(conversationId: String, silent: Boolean = false) {
        if (!silent) _messagesLoading.value = true
        try {
            val page = api.messages(conversationId, limit = 60)
            if (_activeConversation.value?.id == conversationId) {
                _messages.value = page.messages
                _hasMore.value = page.hasMore
                cache.cacheMessages(page.messages)
                val last = page.messages.lastOrNull()
                val conv = _activeConversation.value
                if (last != null && conv != null && (conv.unreadCount > 0 || (last.senderId != currentUserId() && conv.lastReadMessageId != last.id))) {
                    runCatching { api.markRead(conversationId, last.id) }
                    val updated = conv.copy(unreadCount = 0, mentionsCount = 0, lastReadAt = last.createdAt, lastReadMessageId = last.id)
                    _activeConversation.value = updated
                    upsertConversation(updated)
                }
            }
        } catch (e: Exception) {
            if (!silent) emitError(friendlyError(e))
        } finally {
            if (!silent) _messagesLoading.value = false
        }
    }

    fun loadOlderMessages() {
        val conv = _activeConversation.value ?: return
        val oldest = _messages.value.firstOrNull() ?: return
        if (_loadingOlder.value || !_hasMore.value) return
        scope.launch {
            _loadingOlder.value = true
            try {
                val page = api.messages(conv.id, limit = 60, before = oldest.id)
                _messages.value = (page.messages + _messages.value).distinctBy { it.id }.sortedBy { it.createdAt }
                _hasMore.value = page.hasMore
            } catch (e: Exception) {
                emitError(friendlyError(e))
            } finally {
                _loadingOlder.value = false
            }
        }
    }

    /** Sends text or an already uploaded attachment. Returns true when the server accepted the message. */
    fun sendMessage(content: String, replyToId: String? = null, attachmentIds: List<String> = emptyList(), type: String = "text", editingId: String? = null, onDone: () -> Unit = {}) {
        val conv = _activeConversation.value ?: return
        val trimmed = content.trim()
        Validation.message(trimmed, attachmentIds.isNotEmpty())?.let { emitError(it); return }
        scope.launch {
            try {
                val result = if (editingId != null) {
                    api.editMessage(editingId, trimmed)
                } else {
                    api.sendMessage(conv.id, randomUuid(), trimmed, type, replyToId, attachmentIds)
                }
                if (editingId == null) upsertMessage(result) else replaceMessage(result)
                upsertConversation(conv.copy(lastMessage = result, lastMessageAt = result.createdAt))
                onDone()
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun uploadAndSend(file: PickedFile, replyToId: String? = null, typeOverride: String? = null, onDone: () -> Unit = {}) {
        val conv = _activeConversation.value ?: return
        scope.launch {
            emitInfo(if (typeOverride == "voice") "Отправка голосового сообщения…" else if (typeOverride == "video_note") "Отправка кружка…" else "Загрузка файла «${file.name}»…")
            try {
                val uploaded = api.uploadFile(file.bytes, file.name, file.contentType)
                val type = typeOverride ?: when {
                    file.contentType.startsWith("image/") -> "image"
                    file.contentType.startsWith("video/") -> "video"
                    file.contentType.startsWith("audio/") -> "voice"
                    else -> "file"
                }
                val message = api.sendMessage(conv.id, randomUuid(), "", type, replyToId, listOf(uploaded.id))
                upsertMessage(message)
                upsertConversation(conv.copy(lastMessage = message, lastMessageAt = message.createdAt))
                onDone()
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun deleteMessage(messageId: String) {
        scope.launch {
            try {
                api.deleteMessage(messageId)
                _messages.value = _messages.value.filterNot { it.id == messageId }
                cache.removeMessage(messageId)
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun toggleReaction(message: Message, emoji: String) {
        val mine = message.reactions[emoji]?.contains(currentUserId()) == true
        scope.launch {
            try {
                if (mine) api.removeReaction(message.id, emoji) else api.addReaction(message.id, emoji)
                val updatedReactions = message.reactions.toMutableMap()
                val users = (updatedReactions[emoji] ?: emptyList()).toMutableList()
                if (mine) users.remove(currentUserId() ?: "") else users.add(currentUserId() ?: "")
                if (users.isEmpty()) updatedReactions.remove(emoji) else updatedReactions[emoji] = users
                replaceMessage(message.copy(reactions = updatedReactions))
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun votePoll(messageId: String, optionIndex: Int) {
        scope.launch {
            try {
                val poll = api.votePoll(messageId, optionIndex)
                _messages.value = _messages.value.map { if (it.id == messageId) it.copy(poll = poll) else it }
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    suspend fun searchUsers(query: String): List<User> = runCatching { api.searchUsers(query) }.getOrElse { emptyList() }

    fun startDirect(user: User) {
        scope.launch {
            try {
                val conv = api.directConversation(user.id)
                upsertConversation(conv)
                openConversation(conv)
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun createGroup(name: String, memberIds: List<String>, onDone: () -> Unit) {
        Validation.groupName(name)?.let { emitError(it); return }
        scope.launch {
            try {
                val conv = api.createConversation("group", name = name.trim(), memberIds = memberIds)
                upsertConversation(conv)
                onDone()
                openConversation(conv)
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun renameConversation(conversation: Conversation, name: String) {
        scope.launch {
            try {
                val updated = api.updateConversation(conversation.id, name = name.trim())
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
                emitInfo("Название обновлено")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun addMember(conversation: Conversation, userId: String) {
        scope.launch {
            try {
                val updated = api.addMembers(conversation.id, listOf(userId))
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun removeMember(conversation: Conversation, userId: String) {
        scope.launch {
            try {
                api.removeMember(conversation.id, userId)
                val updated = conversation.copy(members = conversation.members.filterNot { it.userId == userId }, memberIds = conversation.memberIds.filterNot { it == userId })
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun leaveConversation(conversation: Conversation) {
        scope.launch {
            try {
                api.leaveConversation(conversation.id)
                _conversations.value = _conversations.value.filterNot { it.id == conversation.id }
                cache.removeConversation(conversation.id)
                if (_activeConversation.value?.id == conversation.id) closeConversation()
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun deleteConversation(conversation: Conversation) {
        scope.launch {
            try {
                api.deleteConversation(conversation.id)
                _conversations.value = _conversations.value.filterNot { it.id == conversation.id }
                cache.removeConversation(conversation.id)
                if (_activeConversation.value?.id == conversation.id) closeConversation()
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    /** Per-user pin toggle; the server stores it only for the current member row. */
    fun togglePinned(conversation: Conversation) {
        scope.launch {
            try {
                val updated = api.setConversationPrefs(conversation.id, pinned = !conversation.isPinned)
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun toggleArchived(conversation: Conversation) {
        scope.launch {
            try {
                val updated = api.setConversationPrefs(conversation.id, archived = !conversation.isArchived)
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
                emitInfo(if (updated.isArchived) "Чат в архиве" else "Чат возвращён из архива")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun toggleMute(conversation: Conversation) {
        scope.launch {
            try {
                api.setMuted(conversation.id, !conversation.isMuted)
                val updated = conversation.copy(isMuted = !conversation.isMuted)
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun sendTyping() {
        val conv = _activeConversation.value ?: return
        scope.launch { realtime.sendTyping(conv.id, true) }
    }

    // ---- notifications ----
    /** Id of the current device row is not exposed by the API; the newest row is treated as "this device". */
    fun currentDeviceId(): String? = null

    fun loadDevices(onLoaded: (List<DeviceInfo>, String?) -> Unit) {
        scope.launch {
            runCatching { api.devices() }
                .onSuccess { list -> onLoaded(list.sortedByDescending { it.lastSeenAt ?: it.createdAt ?: "" }.let { sorted -> if (sorted.size >= 1) listOf(sorted.first()) + sorted.drop(1) else sorted }, null) }
                .onFailure { onLoaded(emptyList(), friendlyError(it)) }
        }
    }

    fun removeDevice(id: String, onDone: () -> Unit = {}) {
        scope.launch {
            try { api.deleteDevice(id); onDone() } catch (e: Exception) { emitError(friendlyError(e)) }
        }
    }

    fun refreshAchievements() {
        scope.launch {
            runCatching { api.achievements() }.onSuccess { _achievements.value = it.achievements }
        }
    }

    fun refreshNotifications() {
        scope.launch {
            runCatching { api.notifications() }.onSuccess { _notifications.value = it.notifications }
        }
    }
    fun markAllNotificationsRead() {
        scope.launch {
            runCatching { api.markAllNotificationsRead() }
            _notifications.value = _notifications.value.map { it.copy(read = true) }
        }
    }
    fun acceptFriendRequest(notification: Notification) {
        val actor = notification.actorId ?: return
        scope.launch {
            runCatching { api.acceptFriendRequest(actor) }.onSuccess {
                markNotificationRead(notification.id)
                emitInfo("Заявка в друзья принята")
            }.onFailure { emitError(friendlyError(it)) }
        }
    }
    fun rejectFriendRequest(notification: Notification) {
        val actor = notification.actorId ?: return
        scope.launch {
            runCatching { api.rejectFriendRequest(actor) }.onSuccess { markNotificationRead(notification.id) }
        }
    }
    private fun markNotificationRead(id: String) {
        scope.launch {
            runCatching { api.markNotificationRead(id) }
        }
        _notifications.value = _notifications.value.map { if (it.id == id) it.copy(read = true) else it }
    }
    fun markNotificationReadPublic(id: String) = markNotificationRead(id)

    fun openConversationById(conversationId: String) {
        _conversations.value.firstOrNull { it.id == conversationId }?.let { openConversation(it) }
    }

    // ---- contacts ----
    fun blockUser(userId: String, block: Boolean) {
        scope.launch {
            try {
                if (block) api.blockUser(userId) else api.unblockUser(userId)
                emitInfo(if (block) "Пользователь заблокирован" else "Пользователь разблокирован")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }
    fun removeFriend(userId: String) {
        scope.launch { runCatching { api.removeFriend(userId) }.onSuccess { emitInfo("Удалён из друзей") }.onFailure { emitError(friendlyError(it)) } }
    }
    fun sendFriendRequest(userId: String) {
        scope.launch { runCatching { api.sendFriendRequest(userId) }.onSuccess { emitInfo("Заявка отправлена") }.onFailure { emitError(friendlyError(it)) } }
    }

    // ---- profile ----
    fun updateProfile(displayName: String, statusText: String) {
        scope.launch {
            try {
                val updated = api.updateProfile(displayName.ifBlank { null }, statusText.ifBlank { null })
                _auth.value = AuthState.LoggedIn(updated)
                emitInfo("Профиль сохранён")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }
    fun uploadAvatar(file: PickedFile) {
        scope.launch {
            try {
                val (updated, _) = api.updateAvatar(file.bytes, file.name, file.contentType)
                _auth.value = AuthState.LoggedIn(updated)
                emitInfo("Аватар обновлён")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }
    fun changePassword(current: String, newPassword: String) {
        scope.launch {
            try {
                Validation.password(newPassword)?.let { emitError(it); return@launch }
                api.changePassword(current, newPassword)
                emitInfo("Пароль изменён")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }
    fun setSetting(transform: (AppSettings) -> AppSettings) {
        _settings.value = transform(_settings.value)
    }

    // ---- calls ----
    fun refreshIncomingCalls() {
        scope.launch { runCatching { api.incomingCalls() }.onSuccess { list -> _incomingCalls.value = list.filter { it.id != activeCallId } } }
    }

    fun startCall(conversation: Conversation, kind: String) {
        scope.launch {
            try {
                val response = api.startCall(conversation.id, kind)
                activeCallId = response.call.id
                _activeCall.value = ActiveCallState(response.call, response.token, isCaller = true, conversationTitle = conversation.title)
                _incomingCalls.value = _incomingCalls.value.filterNot { it.id == response.call.id }
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun acceptCall(call: Call) {
        scope.launch {
            try {
                val response = api.acceptCall(call.id)
                activeCallId = call.id
                _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
                _activeCall.value = ActiveCallState(response.call, response.token, isCaller = false, conversationTitle = call.conversationName ?: "Звонок")
            } catch (e: Exception) {
                emitError(friendlyError(e))
                _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
            }
        }
    }

    fun declineCall(call: Call) {
        scope.launch {
            _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
            runCatching { api.declineCall(call.id) }
        }
    }

    /** Called when the WebView/Web call UI ends or the user presses "Завершить". */
    fun finishCall() {
        val callId = activeCallId ?: _activeCall.value?.call?.id
        activeCallId = null
        _activeCall.value = null
        if (callId != null) scope.launch { runCatching { api.leaveCall(callId) } }
    }

    fun cancelActiveCall() {
        val callId = activeCallId ?: return
        activeCallId = null
        _activeCall.value = null
        scope.launch { runCatching { api.endCall(callId) } }
    }

    // ---- realtime ----
    suspend fun handleRealtimeEvent(event: RealtimeEvent) {
        val payload = event.payload ?: return
        try {
            when (event.type) {
                "message.created" -> {
                    val message = convertJson.decodeFromJsonElement(Message.serializer(), payload)
                    onIncomingMessage(message)
                }
                "message.updated" -> {
                    val message = convertJson.decodeFromJsonElement(Message.serializer(), payload)
                    if (_activeConversation.value?.id == message.conversationId) replaceMessage(message)
                    refreshConversationSilently(message.conversationId)
                }
                "message.deleted" -> {
                    val id = payload["id"]?.jsonPrimitive?.contentOrNull
                    val convId = payload["conversationId"]?.jsonPrimitive?.contentOrNull
                    if (id != null && _activeConversation.value?.id == convId) {
                        _messages.value = _messages.value.filterNot { it.id == id }
                        cache.removeMessage(id)
                    }
                    refreshConversationSilently(convId)
                }
                "message.reaction", "message.read", "messages.cleared" -> {
                    val convId = payload["conversationId"]?.jsonPrimitive?.contentOrNull
                    if (convId != null && _activeConversation.value?.id == convId) refreshMessages(convId, silent = true)
                    refreshConversationSilently(convId)
                }
                "conversation.created", "conversation.updated" -> {
                    val conv = convertJson.decodeFromJsonElement(Conversation.serializer(), payload)
                    upsertConversation(conv)
                    if (_activeConversation.value?.id == conv.id) _activeConversation.value = conv
                }
                "conversation.deleted" -> {
                    val id = payload["conversationId"]?.jsonPrimitive?.contentOrNull ?: return
                    _conversations.value = _conversations.value.filterNot { it.id == id }
                    cache.removeConversation(id)
                    if (_activeConversation.value?.id == id) closeConversation()
                }
                "call.incoming" -> {
                    val call = convertJson.decodeFromJsonElement(Call.serializer(), payload)
                    if (call.id != activeCallId && call.startedBy != currentUserId() && _incomingCalls.value.none { it.id == call.id }) {
                        _incomingCalls.value = _incomingCalls.value + call
                        PlatformBridge.notify("Входящий звонок", "${call.startedByName ?: "Пользователь"} · ${call.conversationName ?: "Convert"}")
                    }
                }
                "call.ended", "call.declined" -> {
                    val call = convertJson.decodeFromJsonElement(Call.serializer(), payload)
                    _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
                    if (activeCallId == call.id) {
                        activeCallId = null
                        _activeCall.value = null
                        emitInfo("Звонок завершён")
                    }
                }
                "call.accepted", "call.updated" -> {
                    val call = convertJson.decodeFromJsonElement(Call.serializer(), payload)
                    _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
                    if (activeCallId == call.id) _activeCall.value = _activeCall.value?.copy(call = call)
                }
                "typing" -> {
                    val convId = payload["conversationId"]?.jsonPrimitive?.contentOrNull ?: return
                    val userId = payload["userId"]?.jsonPrimitive?.contentOrNull ?: return
                    val typing = payload["typing"]?.jsonPrimitive?.booleanOrNull ?: true
                    val current = _typing.value[convId].orEmpty()
                    _typing.value = _typing.value + (convId to if (typing && userId != currentUserId()) current + userId else current - userId)
                    if (typing) {
                        scope.launch {
                            delay(4500)
                            val set = _typing.value[convId].orEmpty()
                            _typing.value = _typing.value + (convId to (set - userId))
                        }
                    }
                }
                "notification.created", "friend.accepted", "friend.rejected" -> {
                    refreshNotifications()
                    if (event.type == "friend.accepted") emitInfo("Заявка в друзья принята")
                }
            }
        } catch (e: Exception) {
            // Unknown/newer event types are ignored; REST polling will reconcile state.
        }
    }

    private fun onIncomingMessage(message: Message) {
        if (_activeConversation.value?.id == message.conversationId) {
            upsertMessage(message)
            if (message.senderId != currentUserId()) {
                val mine = message.createdAt > (_activeConversation.value?.lastReadAt ?: "")
                if (mine) scope.launch { runCatching { api.markRead(message.conversationId, message.id) } }
            }
        }
        val existing = _conversations.value.firstOrNull { it.id == message.conversationId }
        if (existing != null) {
            val isActive = _activeConversation.value?.id == message.conversationId
            val updated = existing.copy(
                lastMessage = message,
                lastMessageAt = message.createdAt,
                unreadCount = if (message.senderId == currentUserId() || isActive) 0 else existing.unreadCount + 1,
            )
            upsertConversation(updated)
            if (message.senderId != currentUserId() && !isActive && !updated.isMuted) {
                val title = updated.title
                val text = if (updated.isGroup) "${message.senderName}: ${message.content.ifBlank { "Вложение" }}" else message.content.ifBlank { "Вложение" }
                PlatformBridge.notify(title, text.take(160))
            }
        } else {
            scope.launch { refreshConversations(silent = true) }
        }
    }

    private fun upsertMessage(message: Message) {
        val current = _messages.value
        val index = current.indexOfFirst { it.id == message.id || (message.clientId != null && it.clientId == message.clientId) }
        _messages.value = if (index >= 0) current.toMutableList().also { it[index] = message }.sortedBy { it.createdAt }
        else (current + message).sortedBy { it.createdAt }
        cache.cacheMessages(listOf(message))
    }

    private fun replaceMessage(message: Message) = upsertMessage(message)

    private fun upsertConversation(conversation: Conversation) {
        val current = _conversations.value
        val exists = current.any { it.id == conversation.id }
        _conversations.value = (if (exists) current.map { if (it.id == conversation.id) conversation else it } else current + conversation)
            .sortedByDescending { it.lastMessageAt ?: it.updatedAt }
        cache.cacheConversations(listOf(conversation))
    }

    private fun refreshConversationSilently(conversationId: String?) {
        if (conversationId == null) return
        scope.launch { runCatching { refreshConversations(silent = true) } }
    }

    fun platformCallUrl(state: ActiveCallState): String {
        val base = api.baseUrl.trimEnd('/')
        val url = state.token.livekitUrl
        val title = state.conversationTitle
        return "$base/call#url=${encodeParam(url)}&token=${encodeParam(state.token.token)}&kind=${state.call.kind}&title=${encodeParam(title)}"
    }

    private fun encodeParam(value: String): String = buildString {
        for (ch in value) {
            when {
                ch.isLetterOrDigit() || ch in "-_.~" -> append(ch)
                else -> for (b in ch.toString().encodeToByteArray()) append('%').also { append(HEX[(b.toInt() shr 4) and 0xF]) }.also { append(HEX[b.toInt() and 0xF]) }
            }
        }
    }

    fun friendlyError(error: Throwable): String = when (error) {
        is ApiException -> error.message ?: "Ошибка запроса"
        else -> error.message?.takeIf { it.isNotBlank() } ?: "Не удалось выполнить операцию"
    }

    companion object {
        private const val HEX = "0123456789ABCDEF"
    }
}

sealed interface UiEvent {
    data class Info(val message: String) : UiEvent
    data class Error(val message: String) : UiEvent
}

data class AppSettings(
    val desktopNotifications: Boolean = true,
    val autostart: Boolean = false,
    val minimizeToTray: Boolean = true,
    /** "system", "light" or "dark" — see Settings → Оформление. */
    val theme: String = "system",
    /** Message text size: "sm", "md" or "lg". */
    val messageTextSize: String = "md",
    /** Interface motion; off disables message/composer animations. */
    val animations: Boolean = true,
    /** Soft sound on incoming messages. */
    val sounds: Boolean = true,
    /** Show message text in system notifications. */
    val messagePreview: Boolean = true,
    /** Desktop only: true — Enter sends, Shift+Enter adds a line; false — Ctrl+Enter sends. */
    val enterToSend: Boolean = true,
    /** Automatically load images and files in chats. */
    val autoDownloadMedia: Boolean = true,
    /** Automatically play videos when they appear in the chat. */
    val autoplayVideo: Boolean = false,
    /** Denser chat list rows. */
    val compactChats: Boolean = false,
    /** Show online / last seen statuses. */
    val showOnlineStatus: Boolean = true,
)

package chat.convert.app

import chat.convert.shared.e2ee.E2eeAttachmentRef
import chat.convert.shared.e2ee.E2eeB64
import chat.convert.shared.e2ee.E2eeClient
import chat.convert.shared.e2ee.E2eeCrypto
import chat.convert.shared.e2ee.E2eePayload
import chat.convert.shared.e2ee.E2eeStorage
import chat.convert.shared.mesh.HttpMeshTransport
import chat.convert.shared.mesh.JsonOutgoingQueueStore
import chat.convert.shared.mesh.MeshConnectResult
import chat.convert.shared.mesh.MeshConnectionManager
import chat.convert.shared.mesh.MeshConnectionStatus
import chat.convert.shared.mesh.MeshDirectoryEntry
import chat.convert.shared.mesh.MeshEventTypes
import chat.convert.shared.mesh.MeshPinnedServerStore
import chat.convert.shared.mesh.MeshScoredCandidate
import chat.convert.shared.mesh.MeshSelectionConfig
import chat.convert.shared.mesh.OfflineMessageQueue
import chat.convert.shared.model.*
import chat.convert.shared.network.ApiException
import chat.convert.shared.network.ConvertApi
import chat.convert.shared.network.QrStartResponse
import chat.convert.shared.network.TotpSetupResponse
import chat.convert.shared.network.RealtimeClient
import chat.convert.shared.network.convertJson
import chat.convert.shared.network.randomUuid
import chat.convert.shared.storage.ChatCache
import chat.convert.shared.storage.StoredSession
import chat.convert.shared.validation.Validation
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    /** Unwrapped per-call media key; only shared inside E2EE call-key envelopes. */
    val e2eeKey: String? = null,
)

data class GlobalMessageHit(
    val conversation: Conversation,
    val message: Message,
    val readable: String,
)

@Serializable
data class MeshClientPrefs(
    val autoSelection: Boolean = true,
    val preferredRegion: String? = null,
    val manualServerId: String? = null,
    val customDirectoryUrl: String? = null,
)

data class MeshServerItem(
    val serverId: String,
    val name: String,
    val baseUrl: String,
    val region: String,
    val fingerprint: String,
    val status: String,
    val latencyMs: Int? = null,
    val score: Int? = null,
    val eligible: Boolean = false,
    val exclusionReason: String? = null,
    val capabilities: List<String> = emptyList(),
)

data class QrLoginState(
    val loading: Boolean = false,
    val start: QrStartResponse? = null,
    val error: String? = null,
    val approved: Boolean = false,
)

/** 60-digit safety code shown in user profiles; computed on-device from identity keys. */
data class SafetyInfo(
    val code: String,
    val devices: Int,
)

data class MeshUiState(
    val status: String = "IDLE",
    val ready: Boolean = false,
    val connected: Boolean = false,
    val gatewayName: String? = null,
    val gatewayUrl: String? = null,
    val gatewayRegion: String? = null,
    val homeServer: String? = null,
    val gatewayStatus: String? = null,
    val latencyMs: Int? = null,
    val lastSyncAtMs: Long? = null,
    val pendingMessages: Int = 0,
    val servers: List<MeshServerItem> = emptyList(),
    val autoSelection: Boolean = true,
    val preferredRegion: String? = null,
    val manualServerId: String? = null,
    val customDirectoryUrl: String? = null,
    val directoryUrls: List<String> = emptyList(),
    val lastEvent: String? = null,
    val checking: Boolean = false,
    val checkMessage: String? = null,
    val checkOk: Boolean? = null,
)

/** Persistent public-key fingerprints for TOFU pinning (never stores private keys). */
private class StoragePinnedServerStore(private val storage: MeshStorage) : MeshPinnedServerStore {
    private val pins: MutableMap<String, String> = runCatching {
        convertJson.decodeFromString<Map<String, String>>(storage.get("pins") ?: "{}").toMutableMap()
    }.getOrDefault(mutableMapOf())

    override fun fingerprintOf(serverId: String): String? = pins[serverId]

    override fun pin(serverId: String, fingerprint: String) {
        pins[serverId] = fingerprint
        runCatching { storage.put("pins", convertJson.encodeToString(pins.toMap())) }
    }
}

private const val BACKUP_DEVICE_KEY = "backup_uploaded_device"
private const val BACKUP_PROMPT_DISMISSED_KEY = "backup_prompt_dismissed_device"

class AppController(
    val api: ConvertApi,
    private val realtime: RealtimeClient,
    private val cache: ChatCache,
    private val http: io.ktor.client.HttpClient,
    private val scope: CoroutineScope,
    private val meshStorage: MeshStorage,
) {
    private val _auth = MutableStateFlow<AuthState>(AuthState.Loading)
    val auth: StateFlow<AuthState> = _auth.asStateFlow()
    private val _authLoading = MutableStateFlow(false)
    val authLoading: StateFlow<Boolean> = _authLoading.asStateFlow()
    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()
    private val _totpRequired = MutableStateFlow(false)
    val totpRequired: StateFlow<Boolean> = _totpRequired.asStateFlow()
    private val _qrLogin = MutableStateFlow(QrLoginState())
    val qrLogin: StateFlow<QrLoginState> = _qrLogin.asStateFlow()
    private val _keyBackupPrompt = MutableStateFlow(false)
    val keyBackupPrompt: StateFlow<Boolean> = _keyBackupPrompt.asStateFlow()
    private var qrLoginJob: Job? = null
    private val _serverUrl = MutableStateFlow(api.baseUrl)
    val serverUrl: StateFlow<String> = _serverUrl.asStateFlow()

    private val _conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val conversations: StateFlow<List<Conversation>> = _conversations.asStateFlow()
    private val _focusMessageId = MutableStateFlow<String?>(null)
    val focusMessageId: StateFlow<String?> = _focusMessageId.asStateFlow()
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
    private val _settings = MutableStateFlow(loadAppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _mesh = MutableStateFlow(MeshUiState())
    val mesh: StateFlow<MeshUiState> = _mesh.asStateFlow()
    private var meshPrefs: MeshClientPrefs = loadMeshPrefs()
    private val e2eeStorage = object : E2eeStorage {
        override fun get(key: String): String? = meshStorage.get("secure:$key")
        override fun put(key: String, value: String) { meshStorage.put("secure:$key", value) }
    }
    private val e2ee = E2eeClient(api, e2eeStorage)
    private val meshQueue = OfflineMessageQueue(JsonOutgoingQueueStore(meshStorage.get("queue")) { meshStorage.put("queue", it) })
    private val meshPins = StoragePinnedServerStore(meshStorage)
    private var discoveredServerUrls: List<String> = emptyList()
    private var lastLanDiscoveryAtMs: Long = 0L
    private var meshManager: MeshConnectionManager = buildMeshManager()
    private val meshMutex = Mutex()
    private var meshReady = false

    private var pollingJob: Job? = null
    private var activeCallId: String? = null

    init {
        api.onNetworkFailure = {
            val before = meshManager.currentRecord?.serverId
            val result = runCatching { connectMeshInternal(true) }.getOrNull()
            val after = meshManager.currentRecord?.serverId
            result?.connected == true && after != null && after != before
        }
        chat.convert.shared.network.MediaUrlResolver.install { api.resolveMediaUrl(it) }
        scope.launch {
            realtime.events.collect { handleRealtimeEvent(it) }
        }
        scope.launch {
            realtime.connected.collect { isConnected ->
                _connected.value = isConnected
                if (isConnected && _auth.value is AuthState.LoggedIn) refreshAll()
            }
        }
        // Mesh discovery/health loop runs for the whole lifetime of the controller, independent of login:
        // before login it only verifies and lists servers; after login it also restores the session.
        scope.launch {
            while (isActive) {
                runCatching { connectMeshInternal(false) }
                delay(20_000)
            }
        }
    }

    // ---- Convert Mesh (discovery, health, gateway selection/failover) ----

    private fun loadAppSettings(): AppSettings = runCatching {
        convertJson.decodeFromString<AppSettings>(meshStorage.get("app_settings") ?: "{}")
    }.getOrDefault(AppSettings())

    private fun loadMeshPrefs(): MeshClientPrefs = runCatching {
        convertJson.decodeFromString<MeshClientPrefs>(meshStorage.get("prefs") ?: "{}")
    }.getOrDefault(MeshClientPrefs())

    private fun saveMeshPrefs() {
        runCatching { meshStorage.put("prefs", convertJson.encodeToString(meshPrefs)) }
    }

    private fun buildMeshManager(): MeshConnectionManager {
        val transport = HttpMeshTransport(
            http = http,
            getAccessToken = { api.currentAccessToken() },
            getRefreshToken = { api.currentRefreshToken() },
            onTokensRefreshed = { access, refresh -> api.applyRefreshedTokens(access, refresh) },
            getHomeServerId = { api.homeServerId },
        )
        val directories = directoryUrls()
        val selection = MeshSelectionConfig(
            preferredRegion = if (meshPrefs.autoSelection) meshPrefs.preferredRegion else null,
            manualServerId = if (meshPrefs.autoSelection) null else meshPrefs.manualServerId,
        )
        return MeshConnectionManager(
            directoryUrls = directories,
            transport = transport,
            queue = meshQueue,
            selectionConfig = selection,
            pins = meshPins,
            failureThreshold = 2,
            recoveryThreshold = 2,
            failureCooldownMs = 30_000,
        )
    }

    private fun directoryUrls(): List<String> {
        val custom = meshPrefs.customDirectoryUrl?.takeIf { it.isNotBlank() }
        if (custom != null) return listOf(custom)
        val builtIn = listOfNotNull(
            api.baseUrl.takeIf { it.isNotBlank() }?.trimEnd('/'),
            PlatformInfo.defaultBaseUrl.takeIf { it.isNotBlank() }?.trimEnd('/'),
        ) + PlatformInfo.directoryUrls
        // Prefer LAN-discovered nodes first so the nearest local server wins when present.
        return (discoveredServerUrls + builtIn).map { it.trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
    }

    /** Finds Convert nodes on the local network and adds their URLs to mesh discovery. */
    private suspend fun discoverLanServers() {
        if (meshPrefs.customDirectoryUrl != null) return
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastLanDiscoveryAtMs < 5_000L) return
        lastLanDiscoveryAtMs = now
        val found = runCatching {
            withContext(Dispatchers.IO) { PlatformBridge.discoverServerUrls() }
        }.getOrDefault(emptyList())
        val normalized = found.mapNotNull { runCatching { ConvertApi.normalizeBaseUrl(it) }.getOrNull() }.filter { it.isNotBlank() }
        if (normalized.isEmpty()) return
        val next = (normalized + discoveredServerUrls).distinct()
        if (next != discoveredServerUrls) {
            discoveredServerUrls = next
            meshManager.updateDirectoryUrls(directoryUrls())
        }
    }

    private fun toMeshServer(candidate: MeshScoredCandidate, entries: Map<String, MeshDirectoryEntry>): MeshServerItem {
        val entry = entries[candidate.serverId]
        return MeshServerItem(
            serverId = candidate.serverId,
            name = entry?.record?.name ?: candidate.serverId,
            baseUrl = entry?.record?.baseUrl ?: "",
            region = candidate.region,
            fingerprint = entry?.record?.fingerprint ?: "",
            status = candidate.status,
            latencyMs = candidate.latencyMs,
            score = candidate.score,
            eligible = candidate.eligible,
            exclusionReason = candidate.exclusionReason,
            capabilities = entry?.record?.capabilities ?: emptyList(),
        )
    }

    private fun publishMeshState() {
        val decision = meshManager.lastDecision
        val entries = meshManager.verifiedEntries().associateBy { it.record.serverId }
        val servers = buildList {
            decision?.ranked?.forEach { add(toMeshServer(it, entries)) }
            decision?.excluded?.forEach { add(toMeshServer(it, entries)) }
        }
        val gateway = meshManager.currentRecord
        val gatewayCandidate = gateway?.let { record -> decision?.ranked?.firstOrNull { it.serverId == record.serverId } }
        val activeDirectories: List<String> = meshPrefs.customDirectoryUrl?.let { listOf(it) } ?: listOf(api.baseUrl.trimEnd('/'))
        val previousUi = _mesh.value
        _mesh.value = MeshUiState(
            checking = previousUi.checking,
            checkMessage = previousUi.checkMessage,
            checkOk = previousUi.checkOk,
            status = meshManager.status.name,
            ready = meshReady,
            connected = meshManager.status == MeshConnectionStatus.CONNECTED && gateway != null,
            gatewayName = gateway?.name,
            gatewayUrl = gateway?.baseUrl,
            gatewayRegion = gateway?.region,
            homeServer = api.homeServerId,
            gatewayStatus = gatewayCandidate?.status,
            latencyMs = gatewayCandidate?.latencyMs,
            lastSyncAtMs = meshManager.lastSyncAtMs,
            pendingMessages = meshQueue.pendingCount(),
            servers = servers,
            autoSelection = meshPrefs.autoSelection,
            preferredRegion = meshPrefs.preferredRegion,
            manualServerId = meshPrefs.manualServerId,
            customDirectoryUrl = meshPrefs.customDirectoryUrl,
            directoryUrls = activeDirectories,
            lastEvent = meshManager.events().lastOrNull()?.type,
        )
        meshReady = true
    }

    private suspend fun connectMeshInternal(failover: Boolean): MeshConnectResult = meshMutex.withLock {
        runCatching { discoverLanServers() }
        val previous = meshManager.currentRecord
        val eventCountBefore = meshManager.events().size
        val now = Clock.System.now().toEpochMilliseconds()
        val result = if (failover) meshManager.onCurrentServerFailed(now) else meshManager.connect(now)
        val record = meshManager.currentRecord
        // Before login there is no session to restore, but the login form still needs a reachable
        // server: route API calls to the fastest verified node discovered on this network.
        if (record == null && _auth.value !is AuthState.LoggedIn) {
            val best = meshManager.preferredRecord
                ?: meshManager.lastDecision?.ranked?.firstOrNull()?.serverId?.let { id -> meshManager.verifiedEntries().firstOrNull { it.record.serverId == id }?.record }
            if (best != null) {
                api.updateBaseUrl(best.baseUrl)
                _serverUrl.value = best.baseUrl
                publishMeshState()
            }
        }
        if (meshManager.status == MeshConnectionStatus.CONNECTED && record != null) {
            val baseChanged = api.baseUrl.trimEnd('/') != record.baseUrl.trimEnd('/')
            val gatewayChanged = previous != null && previous.serverId != record.serverId
            // Regional gateway mode: the selected node relays API calls to the account's home server.
            // When the selected node IS the home server, calls go directly to its own /api/v1.
            api.updateBaseUrl(record.baseUrl)
            val homeEntry = api.homeServerId?.let { homeId ->
                meshManager.verifiedEntries().firstOrNull { it.record.serverId == homeId }?.record
            }
            api.updateHomeBaseUrl(homeEntry?.baseUrl ?: record.baseUrl.takeIf { api.homeServerId == record.serverId })
            api.setGatewayHomeId(api.homeServerId?.takeIf { it != record.serverId })
            _serverUrl.value = record.baseUrl
            if ((baseChanged || gatewayChanged) && _auth.value is AuthState.LoggedIn) {
                if (gatewayChanged) realtime.reconnect()
            }
            if (gatewayChanged) {
                val newEvents = meshManager.events().drop(eventCountBefore)
                val wasFailover = newEvents.any { it.type == MeshEventTypes.FAILOVER }
                emitInfo(if (wasFailover) "Соединение переключено на резервный сервер" else "Выбран более подходящий сервер")
            }
        }
        publishMeshState()
        result
    }

    fun refreshMesh() {
        if (_mesh.value.checking) return
        _mesh.value = _mesh.value.copy(checking = true, checkMessage = "Проверяем серверы…", checkOk = null)
        scope.launch {
            var ok = false
            val message = runCatching { connectMeshInternal(false) }
                .fold(
                    onSuccess = { result ->
                        if (result.connected) {
                            ok = true
                            "Сервер проверен: соединение активно"
                        } else {
                            val excluded = meshManager.lastDecision?.excluded?.mapNotNull { it.exclusionReason }?.distinct().orEmpty()
                            val reason = when {
                                meshManager.verifiedEntries().isEmpty() -> "серверы не найдены"
                                result.status == MeshConnectionStatus.SERVER_UNAVAILABLE && excluded.contains("STATUS_DEGRADED") ->
                                    "сервер работает с ограничениями (недоступны звонки/медиа)"
                                result.status == MeshConnectionStatus.AUTH_REQUIRED -> "не удалось восстановить сессию"
                                else -> "нет доступных серверов"
                            }
                            "Не удалось подключиться: $reason"
                        }
                    },
                    onFailure = { "Не удалось подключиться: ${friendlyError(it)}" },
                )
            _mesh.value = _mesh.value.copy(checking = false, checkMessage = message, checkOk = ok)
            if (ok) emitInfo(message) else emitError(message)
        }
    }

    fun failoverMesh() {
        scope.launch { runCatching { connectMeshInternal(true) }.onFailure { emitError(friendlyError(it)) } }
    }

    private fun applyMeshPreferences(message: String? = null) {
        saveMeshPrefs()
        meshManager = buildMeshManager()
        meshReady = false
        scope.launch {
            runCatching { connectMeshInternal(false) }
            if (message != null) emitInfo(message)
        }
    }

    fun setMeshAutoSelection(enabled: Boolean) {
        val next = meshPrefs.copy(autoSelection = enabled, manualServerId = if (enabled) null else meshPrefs.manualServerId)
        if (next == meshPrefs) return
        meshPrefs = next
        applyMeshPreferences()
    }

    fun selectMeshServer(serverId: String) {
        meshPrefs = meshPrefs.copy(autoSelection = false, manualServerId = serverId)
        applyMeshPreferences("Сервер выбран вручную")
    }

    fun setMeshPreferredRegion(region: String?) {
        val normalized = region?.trim()?.takeIf { it.isNotEmpty() }
        if (normalized == meshPrefs.preferredRegion) return
        meshPrefs = meshPrefs.copy(preferredRegion = normalized)
        applyMeshPreferences()
    }

    fun setMeshCustomDirectory(url: String?) {
        val trimmed = url?.trim().orEmpty()
        val normalized = if (trimmed.isEmpty()) null else runCatching { ConvertApi.normalizeBaseUrl(trimmed) }.getOrNull()
        if (normalized == meshPrefs.customDirectoryUrl) return
        meshPrefs = meshPrefs.copy(customDirectoryUrl = normalized)
        applyMeshPreferences(if (normalized == null) "Каталог серверов сброшен" else "Каталог серверов сохранён")
    }

    fun resetMeshPreferences() {
        meshPrefs = MeshClientPrefs()
        applyMeshPreferences("Сетевые настройки сброшены. Автоматический выбор сервера включён.")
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
            // Mesh selection must run after restoring the session so it can validate the stored
            // token and choose the best reachable node; a stored baseUrl never overrides discovery.
            runCatching { connectMeshInternal(false) }
            suspend fun failSession(error: Throwable? = null) {
                val status = (error as? ApiException)?.status
                if (status != null && status in 401..403) api.clearSession()
                clearSessionState()
                _auth.value = AuthState.LoggedOut
            }
            try {
                val user = api.me()
                onLoggedIn(user)
            } catch (e: Exception) {
                // Try one token refresh before giving up (e.g. access token expired while app was closed).
                if (api.refreshAccessToken()) {
                    runCatching { api.me() }.onSuccess { onLoggedIn(it) }.onFailure { failSession(it) }
                } else {
                    failSession(e)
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
        scope.launch { runCatching { connectMeshInternal(false) } }
        scope.launch {
            runCatching { api.registerDevice(PlatformInfo.platform, PlatformInfo.deviceName, PlatformBridge.pushToken()) }
            val device = runCatching { e2ee.ensureRegistered() }.getOrNull()
            if (device != null) {
                val deviceKey = device.deviceId.toString()
                if (e2ee.hasBackupPassword()) {
                    if (runCatching { e2ee.backupCurrentDevice() }.getOrDefault(false)) {
                        meshStorage.put(BACKUP_DEVICE_KEY, deviceKey)
                        meshStorage.put(BACKUP_PROMPT_DISMISSED_KEY, "")
                    } else {
                        emitError("Не удалось сохранить резервную копию ключей шифрования")
                    }
                } else if (meshStorage.get(BACKUP_DEVICE_KEY) != deviceKey && meshStorage.get(BACKUP_PROMPT_DISMISSED_KEY) != deviceKey) {
                    _keyBackupPrompt.value = true
                }
            }
            refreshAll()
        }
    }

    /** Enables the encrypted key backup on a session restored without a password (no logout required). */
    fun enableKeyBackup(password: String, onResult: (String?) -> Unit) {
        scope.launch {
            if (password.isBlank()) { onResult("Введите пароль"); return@launch }
            try {
                api.verifyPassword(password)
                e2ee.primeBackupPassword(password)
                val ok = e2ee.backupCurrentDevice()
                if (!ok) { onResult("Не удалось сохранить резервную копию ключей. Попробуйте ещё раз."); return@launch }
                e2ee.currentDeviceId()?.let { meshStorage.put(BACKUP_DEVICE_KEY, it.toString()) }
                _keyBackupPrompt.value = false
                emitInfo("Доступ к истории на новых устройствах включён")
                onResult(null)
            } catch (e: Exception) {
                onResult(friendlyError(e))
            }
        }
    }

    fun dismissKeyBackupPrompt() {
        e2ee.currentDeviceId()?.let { meshStorage.put(BACKUP_PROMPT_DISMISSED_KEY, it.toString()) }
        _keyBackupPrompt.value = false
    }

    /** `identifier` may be an email or a username — the backend resolves usernames to the account email. */
    fun login(email: String, password: String, totpCode: String? = null) {
        scope.launch {
            _authError.value = null
            if (email.isBlank()) { _authError.value = "Введите email или имя пользователя"; return@launch }
            if (password.isBlank()) { _authError.value = "Введите пароль"; return@launch }
            _authLoading.value = true
            try {
                runCatching { connectMeshInternal(false) }
                val result = api.login(email, password, totpCode)
                _totpRequired.value = false
                e2ee.primeBackupPassword(password)
                onLoggedIn(result.user)
            } catch (e: Exception) {
                val code = (e as? ApiException)?.code
                if (code == "TOTP_REQUIRED" || code == "TOTP_INVALID") _totpRequired.value = true
                _authError.value = friendlyError(e)
            } finally {
                _authLoading.value = false
            }
        }
    }

    fun clearTotpRequired() { _totpRequired.value = false }

    fun resetPassword(token: String, newPassword: String, onSuccess: () -> Unit) {
        scope.launch {
            _authError.value = null
            try {
                Validation.password(newPassword)?.let { _authError.value = it; return@launch }
                api.resetPassword(token.trim(), newPassword)
                emitInfo("Пароль изменён. Войдите с новым паролем")
                onSuccess()
            } catch (e: Exception) {
                _authError.value = friendlyError(e)
            }
        }
    }

    fun startQrLogin() {
        qrLoginJob?.cancel()
        _qrLogin.value = QrLoginState(loading = true)
        qrLoginJob = scope.launch {
            try {
                runCatching { connectMeshInternal(false) }
                val startInfo = api.qrStart()
                _qrLogin.value = QrLoginState(start = startInfo)
                val deadline = Clock.System.now().toEpochMilliseconds() + (startInfo.expiresIn.coerceAtLeast(30) + 5) * 1000
                while (isActive && Clock.System.now().toEpochMilliseconds() < deadline) {
                    delay(2000)
                    val poll = try { api.qrPoll(startInfo.id, startInfo.secret) } catch (e: ApiException) {
                        if (e.code == "QR_EXPIRED" || e.code == "QR_INVALID" || e.status == 410) {
                            _qrLogin.value = _qrLogin.value.copy(error = "QR-код истёк. Обновите код.")
                            return@launch
                        }
                        throw e
                    }
                    val approvedUser = poll.user
                    if (!poll.accessToken.isNullOrBlank() && approvedUser != null) {
                        _qrLogin.value = _qrLogin.value.copy(approved = true)
                        onLoggedIn(approvedUser)
                        return@launch
                    }
                }
                _qrLogin.value = _qrLogin.value.copy(error = "QR-код истёк. Обновите код.")
            } catch (e: Exception) {
                _qrLogin.value = QrLoginState(error = friendlyError(e))
            }
        }
    }

    fun cancelQrLogin() {
        qrLoginJob?.cancel()
        qrLoginJob = null
        _qrLogin.value = QrLoginState()
    }

    fun approveQrLogin(raw: String, onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            try {
                val (id, secret) = parseQrLoginPayload(raw)
                api.qrApprove(id, secret)
                onResult(true, null)
            } catch (e: Exception) {
                onResult(false, friendlyError(e))
            }
        }
    }

    private fun parseQrLoginPayload(raw: String): Pair<String, String> {
        val text = raw.trim()
        val query = if (text.contains("?")) text.substringAfter("?") else text
        val parts = query.split("&").mapNotNull { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) null else pair.substring(0, i) to pair.substring(i + 1)
        }.toMap()
        val id = parts["id"]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("В QR-коде нет идентификатора входа")
        val secret = parts["secret"]?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("В QR-коде нет ключа подтверждения")
        return id to secret
    }

    fun totpStatus(onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            runCatching { api.totpStatus() }
                .onSuccess { onResult(it, null) }
                .onFailure { onResult(false, friendlyError(it)) }
        }
    }

    fun totpSetup(onResult: (TotpSetupResponse?, String?) -> Unit) {
        scope.launch {
            runCatching { api.totpSetup() }
                .onSuccess { onResult(it, null) }
                .onFailure { onResult(null, friendlyError(it)) }
        }
    }

    fun totpConfirm(code: String, onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            runCatching { api.totpConfirm(code) }
                .onSuccess { onResult(it, null) }
                .onFailure { onResult(false, friendlyError(it)) }
        }
    }

    fun totpDisable(code: String, onResult: (Boolean, String?) -> Unit) {
        scope.launch {
            runCatching { api.totpDisable(code) }
                .onSuccess { onResult(it, null) }
                .onFailure { onResult(false, friendlyError(it)) }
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
                runCatching { connectMeshInternal(false) }
                val result = api.register(email.trim(), password, username.trim(), displayName.ifBlank { null })
                if (result.emailConfirmationRequired) {
                    onEmailConfirmation(email.trim())
                } else {
                    e2ee.primeBackupPassword(password)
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
                if (_auth.value !is AuthState.LoggedIn) runCatching { connectMeshInternal(false) }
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
                runCatching { connectMeshInternal(false) }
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
            e2ee.clearBackupPassword()
            _keyBackupPrompt.value = false
            _auth.value = AuthState.LoggedOut
        }
    }

    private fun currentUserId(): String? = (api.userId ?: (api.restoreSession()?.userId))

    private fun startPolling() {
        pollingJob?.cancel()
        pollingJob = scope.launch {
            while (isActive) {
                delay(2500)
                if (_auth.value is AuthState.LoggedIn) {
                    runCatching { refreshConversations(silent = true) }
                    runCatching { refreshIncomingCalls() }
                    runCatching { reconcileActiveCall() }
                    val active = _activeConversation.value
                    if (active != null) runCatching { refreshMessages(active.id, silent = true) }
                }
            }
        }
    }

    /** Clears a locally active call if the server says it has already ended (missed realtime event). */
    private suspend fun reconcileActiveCall() {
        val callId = activeCallId ?: return
        try {
            val fresh = api.getCall(callId)
            if (activeCallId != callId) return
            if (fresh.status == "ended" || fresh.status == "declined") {
                activeCallId = null
                _activeCall.value = null
                PlatformBridge.stopRingtone()
                PlatformBridge.cancelCallNotifications()
                PlatformBridge.clearCallSignals(callId)
                emitInfo("Звонок завершён")
            } else {
                _activeCall.value = _activeCall.value?.copy(call = fresh)
            }
        } catch (e: Exception) {
            if (activeCallId == callId && (e as? ApiException)?.status in listOf(404, 410)) {
                activeCallId = null
                _activeCall.value = null
                PlatformBridge.stopRingtone()
                PlatformBridge.cancelCallNotifications()
                PlatformBridge.clearCallSignals(callId)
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
            val fetched = api.conversations().toMutableList()
            // Every account has a personal "Избранное" chat even before the first saved message.
            if (fetched.none { it.isFavorites }) {
                runCatching { api.favorites() }.getOrNull()?.let { fav -> fetched.add(0, fav) }
            }
            val list = fetched.map { decryptConversationPreview(it) }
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

    fun openConversation(conversation: Conversation, focusMessageId: String? = null) {
        scope.launch {
            if (conversation.type == "public" && !conversation.joined) {
                try {
                    val joined = api.joinConversation(conversation.id)
                    upsertConversation(joined)
                    openConversation(joined, focusMessageId)
                } catch (e: Exception) {
                    emitError(friendlyError(e))
                }
                return@launch
            }
            _focusMessageId.value = focusMessageId
            _activeConversation.value = conversation
            _messages.value = cache.cachedMessages(conversation.id)
            _hasMore.value = false
            refreshMessages(conversation.id)
        }
    }

    fun openConversationAt(conversation: Conversation, messageId: String) {
        openConversation(conversation, messageId)
    }

    fun clearFocusMessage() {
        _focusMessageId.value = null
    }

    fun closeConversation() {
        _activeConversation.value = null
        _messages.value = emptyList()
        _typing.value = emptyMap()
    }

    /** Media links stored in old history may still point to HTTPS/another port of the same test node. */
    private fun resolveAttachmentUrl(raw: String): String {
        val resolved = chat.convert.shared.network.MediaUrlResolver.resolve(raw) ?: raw
        if (resolved != raw) return resolved
        val base = api.baseUrl.trimEnd('/')
        val target = runCatching { io.ktor.http.Url(raw) }.getOrNull() ?: return raw
        val current = runCatching { io.ktor.http.Url(base) }.getOrNull() ?: return raw
        if (target.host.equals(current.host, ignoreCase = true) && target.protocol.name != current.protocol.name) {
            val query = if (target.encodedQuery.isNotEmpty()) "?" + target.encodedQuery else ""
            return base + target.encodedPath + query
        }
        return raw
    }

    private suspend fun decryptMessageLocal(message: Message): Message {
        val decrypted = runCatching { e2ee.decryptEnvelope(message.content) }.getOrNull()
        if (decrypted == null) {
            val looksLikeEnvelope = message.content.trimStart().startsWith("{") && message.content.contains("convert.e2ee.v1")
            return if (looksLikeEnvelope) message.copy(content = "Сообщение зашифровано: ключ этого устройства недоступен") else message
        }
        val payload = decrypted
        val attachments = if (payload.attachments.isEmpty()) message.attachments else message.attachments.map { att ->
            val ref = payload.attachments.firstOrNull { it.id == att.id }
            if (ref == null) att else {
                val localUrl = runCatching {
                    val url = att.url ?: return@runCatching null
                    val cipher = http.get(resolveAttachmentUrl(url)).body<ByteArray>()
                    val plain = e2ee.decryptAttachment(ref, cipher)
                    PlatformBridge.cacheDecryptedFile(ref.fileName ?: att.fileName, plain)
                }.getOrNull()
                att.copy(
                    fileName = ref.fileName ?: att.fileName,
                    contentType = ref.contentType ?: att.contentType,
                    url = localUrl ?: att.url,
                )
            }
        }
        return message.copy(content = payload.text, attachments = attachments)
    }

    private suspend fun encryptForConversation(conversation: Conversation, content: String, type: String): String {
        // Public channels and polls keep compatible mode; private chats including federated use E2EE.
        if (conversation.type == "public" || type == "poll") return content
        val members = conversation.memberIds.ifEmpty { conversation.members.map { it.userId } }
        if (members.isEmpty()) throw IllegalStateException("Не удалось определить участников чата для шифрования")
        val envelope = runCatching { e2ee.encryptForMembers(members, E2eePayload(text = content, type = type)) }.getOrNull()
            ?: runCatching { e2ee.ensureRegistered(); e2ee.encryptForMembers(members, E2eePayload(text = content, type = type)) }.getOrNull()
        return envelope ?: throw IllegalStateException("Не удалось зашифровать сообщение. Проверьте соединение и попробуйте снова.")
    }

    suspend fun refreshMessages(conversationId: String, silent: Boolean = false) {
        if (!silent) _messagesLoading.value = true
        try {
            val page = api.messages(conversationId, limit = 60)
            val decrypted = page.messages.map { decryptMessageLocal(it) }
            if (_activeConversation.value?.id == conversationId) {
                _messages.value = decrypted
                _hasMore.value = page.hasMore
                cache.cacheMessages(decrypted)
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
                val older = page.messages.map { decryptMessageLocal(it) }
                _messages.value = (older + _messages.value).distinctBy { it.id }.sortedBy { it.createdAt }
                _hasMore.value = page.hasMore
            } catch (e: Exception) {
                emitError(friendlyError(e))
            } finally {
                _loadingOlder.value = false
            }
        }
    }

    /** Sends text or an already uploaded attachment. Returns true when the server accepted the message. */
    fun sendMessage(content: String, replyToId: String? = null, attachmentIds: List<String> = emptyList(), type: String = "text", editingId: String? = null, onDone: () -> Unit = {}, onError: (String) -> Unit = {}) {
        val conv = _activeConversation.value ?: return
        val trimmed = content.trim()
        Validation.message(trimmed, attachmentIds.isNotEmpty())?.let { emitError(it); return }
        scope.launch {
            try {
                val wireContent = if (attachmentIds.isEmpty() || trimmed.isNotEmpty()) encryptForConversation(conv, trimmed, type) else trimmed
                val result = if (editingId != null) {
                    api.editMessage(editingId, wireContent)
                } else {
                    api.sendMessage(conv.id, randomUuid(), wireContent, type, replyToId, attachmentIds)
                }
                val local = decryptMessageLocal(result)
                if (editingId == null) upsertMessage(local) else replaceMessage(local)
                upsertConversation(conv.copy(lastMessage = local, lastMessageAt = local.createdAt))
                if (editingId == null) reportClientAchievements(trimmed, type)
                // Room games listen to chat messages: a plain answer triggers guess logic on the server.
                // The message itself stays an E2EE envelope in the chat history.
                if (editingId == null && type == "text" && attachmentIds.isEmpty() && trimmed.isNotEmpty() &&
                    conv.type != "direct" && !conv.isFavorites && conv.features.assistant && conv.features.games
                ) {
                    runCatching { api.roomGameAction(conv.id, "guess", trimmed) }
                }
                refreshAchievements()
                onDone()
            } catch (e: Exception) {
                val message = friendlyError(e)
                emitError(message)
                onError(message)
            }
        }
    }

    fun uploadAndSend(file: PickedFile, replyToId: String? = null, typeOverride: String? = null, onDone: () -> Unit = {}) {
        val conv = _activeConversation.value ?: return
        scope.launch {
            emitInfo(if (typeOverride == "voice") "Отправка голосового сообщения…" else if (typeOverride == "video_note") "Отправка кружка…" else "Загрузка файла «${file.name}»…")
            try {
                val type = typeOverride ?: when {
                    file.contentType.startsWith("image/") -> "image"
                    file.contentType.startsWith("video/") -> "video"
                    file.contentType.startsWith("audio/") -> "voice"
                    else -> "file"
                }
                val members = conv.memberIds.ifEmpty { conv.members.map { it.userId } }
                val useE2ee = conv.type != "public"
                val message: Message
                if (useE2ee) {
                    // Attachment bytes are encrypted with a random AES-256-GCM key; the key/iv travel
                    // only inside the per-device message envelope.
                    val encrypted = e2ee.encryptAttachment(file.bytes)
                    val uploaded = api.uploadFile(encrypted.ciphertext, file.name + ".enc", "application/octet-stream")
                    val ref = E2eeAttachmentRef(uploaded.id, encrypted.key, encrypted.iv, file.name, file.contentType)
                    val envelope = e2ee.encryptForMembers(members, E2eePayload(text = "", type = type, attachments = listOf(ref)))
                        ?: throw IllegalStateException("E2EE key initialization failed")
                    val sent = api.sendMessage(conv.id, randomUuid(), envelope, type, replyToId, listOf(uploaded.id))
                    // Local copy: cache plaintext directly for immediate display without re-downloading.
                    val localUrl = PlatformBridge.cacheDecryptedFile(file.name, file.bytes)
                    val plainAttachments = sent.attachments.map { it.copy(fileName = file.name, contentType = file.contentType, url = localUrl ?: it.url) }
                    message = sent.copy(content = "", attachments = plainAttachments.ifEmpty { sent.attachments })
                } else {
                    val uploaded = api.uploadFile(file.bytes, file.name, file.contentType)
                    message = decryptMessageLocal(api.sendMessage(conv.id, randomUuid(), "", type, replyToId, listOf(uploaded.id)))
                }
                upsertMessage(message)
                upsertConversation(conv.copy(lastMessage = message, lastMessageAt = message.createdAt))
                refreshAchievements()
                onDone()
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun addMessageToFavorites(message: Message) {
        scope.launch {
            try {
                val plain = decryptMessageLocal(message)
                val fav = api.favorites()
                val type = if (plain.type == "poll") "text" else plain.type
                val wire = encryptForConversation(fav, plain.content, type)
                api.sendMessage(fav.id, randomUuid(), wire, type)
                emitInfo("Сообщение добавлено в избранное")
                refreshAchievements()
                refreshConversations(silent = true)
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun copyMessageText(text: String) {
        if (PlatformBridge.copyToClipboard(text)) emitInfo("Сообщение скопировано") else emitError("Не удалось скопировать сообщение")
    }

    /** Fixes keyboard layout/typos in an own message and saves the edit via the normal encrypted edit flow. */
    fun fixMessage(message: Message) {
        if (message.senderId != currentUserId()) { emitError("Исправлять можно только свои сообщения"); return }
        if (message.type != "text" && message.type != "poll") { emitInfo("Исправить можно только текстовые сообщения"); return }
        val fixed = quickFixText(message.content)
        if (fixed == message.content) { emitInfo("Текст не требует исправления"); return }
        val conv = _activeConversation.value?.takeIf { it.id == message.conversationId }
            ?: _conversations.value.firstOrNull { it.id == message.conversationId }
            ?: run { emitError("Чат не найден"); return }
        scope.launch {
            try {
                val wireContent = encryptForConversation(conv, fixed, message.type)
                val result = api.editMessage(message.id, wireContent)
                val local = decryptMessageLocal(result)
                replaceMessage(local)
                upsertConversation(conv.copy(lastMessage = local, lastMessageAt = local.createdAt))
                emitInfo("Сообщение исправлено")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    /** Re-encrypts one or more messages for each target conversation and sends copies there. */
    fun forwardMessages(messages: List<Message>, targetIds: List<String>, onDone: (Int) -> Unit = {}) {
        scope.launch {
            try {
                val conversations = _conversations.value.ifEmpty { runCatching { api.conversations() }.getOrDefault(emptyList()) }
                var sent = 0
                for (original in messages) {
                    val plain = decryptMessageLocal(original)
                    val type = if (plain.type == "poll") "text" else plain.type
                    if (plain.content.isBlank() && plain.type != "poll") {
                        emitError("Нельзя переслать вложение без текста")
                        continue
                    }
                    for (targetId in targetIds.distinct()) {
                        val target = conversations.firstOrNull { it.id == targetId } ?: continue
                        val wire = if (plain.type == "poll") plain.content else encryptForConversation(target, plain.content, type)
                        api.sendMessage(target.id, randomUuid(), wire, type, metadata = buildJsonObject { put("forwardedFromId", original.id) })
                        sent += 1
                    }
                }
                if (sent > 0) {
                    emitInfo("Переслано в ${if (sent == 1) "1 чат" else "$sent чатов"}")
                    refreshAchievements()
                    refreshConversations(silent = true)
                }
                onDone(sent)
            } catch (e: Exception) {
                emitError(friendlyError(e))
                onDone(0)
            }
        }
    }

    fun forwardMessage(message: Message, targetIds: List<String>, onDone: (Int) -> Unit = {}) {
        forwardMessages(listOf(message), targetIds, onDone)
    }

    fun toggleMessagePin(message: Message) {
        val conv = _activeConversation.value ?: _conversations.value.firstOrNull { it.id == message.conversationId } ?: return
        scope.launch {
            try {
                val updated = if (conv.pinnedMessageId == message.id) {
                    api.unpinMessage(conv.id, message.id)
                } else {
                    api.pinMessage(conv.id, message.id)
                }
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
                emitInfo(if (updated.pinnedMessageId == message.id) "Сообщение закреплено" else "Сообщение откреплено")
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
                refreshAchievements()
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
                refreshAchievements()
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
                val address = user.address
                if (user.remote && !address.isNullOrBlank()) {
                    val conv = api.createFederatedConversation(address)
                    upsertConversation(conv)
                    openConversation(conv)
                    return@launch
                }
                val conv = api.directConversation(user.id)
                upsertConversation(conv)
                openConversation(conv)
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun callUser(user: User, kind: String) {
        scope.launch {
            try {
                val address = user.address
                val conv = if (user.remote && !address.isNullOrBlank()) {
                    api.createFederatedConversation(address)
                } else {
                    api.directConversation(user.id)
                }
                upsertConversation(conv)
                openConversation(conv)
                val response = api.startCall(conv.id, kind)
                activeCallId = response.call.id
                PlatformBridge.clearCallSignals(response.call.id)
                _activeCall.value = ActiveCallState(response.call, response.token, isCaller = true, conversationTitle = conv.title)
                _incomingCalls.value = _incomingCalls.value.filterNot { it.id == response.call.id }
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun startFederatedChat(address: String, onDone: () -> Unit = {}) {
        val trimmed = address.trim()
        if (!trimmed.contains('@')) { emitError("Укажите адрес вида username@server"); return }
        scope.launch {
            try {
                val conv = api.createFederatedConversation(trimmed)
                upsertConversation(conv)
                onDone()
                openConversation(conv)
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun createGroup(name: String, memberIds: List<String>, memberAddresses: List<String> = emptyList(), onDone: () -> Unit = {}) {
        Validation.groupName(name)?.let { emitError(it); return }
        scope.launch {
            try {
                val conv = if (memberAddresses.isNotEmpty()) {
                    api.createFederatedGroup(name.trim(), null, memberIds, memberAddresses)
                } else {
                    api.createConversation("group", name = name.trim(), memberIds = memberIds)
                }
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

    fun addMember(conversation: Conversation, userId: String, address: String? = null) {
        scope.launch {
            try {
                val updated = api.addMembers(conversation.id, listOf(userId), listOfNotNull(address?.takeIf { it.isNotBlank() }))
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

    fun changeMemberRole(conversation: Conversation, userId: String, role: String) {
        scope.launch {
            try {
                api.changeMemberRole(conversation.id, userId, role)
                val updated = api.conversation(conversation.id)
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
                emitInfo(if (role == "admin") "Назначен помощник комнаты" else "Роль участника обновлена")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun updateRoomFeatures(conversation: Conversation, patch: RoomFeatures) {
        scope.launch {
            try {
                val updated = api.updateRoomFeatures(
                    conversation.id,
                    assistant = patch.assistant,
                    games = patch.games, pets = patch.pets, birthdays = patch.birthdays,
                    captcha = patch.captcha, horoscope = patch.horoscope, secretSanta = patch.secretSanta,
                )
                upsertConversation(updated)
                if (_activeConversation.value?.id == updated.id) _activeConversation.value = updated
                emitInfo("Настройки помощника сохранены")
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

    /** Computes the deterministic 60-digit safety code shared with [peerUserId]. */
    suspend fun safetyInfo(peerUserId: String): SafetyInfo? = runCatching {
        val ownKey = e2ee.ensureRegistered().identityPublic.trim()
        val peerKeys = api.e2eeBundles(peerUserId).bundles
            .map { it.identityKey.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
        if (peerKeys.isEmpty()) return@runCatching SafetyInfo("", 0)
        val material = "convert-safety-v1:$ownKey|${peerKeys.joinToString("|")}"
        val digest = E2eeCrypto.sha256(material.encodeToByteArray()) + E2eeCrypto.sha256("$material:2".encodeToByteArray())
        val groups = (0 until 12).map { i ->
            val o = i * 4
            val value = ((digest[o].toLong() and 0xFF) shl 24) or
                ((digest[o + 1].toLong() and 0xFF) shl 16) or
                ((digest[o + 2].toLong() and 0xFF) shl 8) or
                (digest[o + 3].toLong() and 0xFF)
            (value % 100000L).toString().padStart(5, '0')
        }
        SafetyInfo(groups.joinToString(" "), peerKeys.size)
    }.getOrNull()

    fun refreshNotifications() {
        scope.launch {
            runCatching { api.notifications() }.onSuccess { _notifications.value = it.notifications }
        }
    }
    fun markAllNotificationsRead() {
        _notifications.value = _notifications.value.map { it.copy(read = true) }
        scope.launch {
            runCatching { api.markAllNotificationsRead() }
                .onFailure { emitError(friendlyError(it)) }
        }
    }
    fun acceptFriendRequest(notification: Notification) {
        val actor = notification.actorId ?: return
        scope.launch {
            runCatching { api.acceptFriendRequest(actor) }.onSuccess {
                markNotificationRead(notification.id)
                emitInfo("Заявка в друзья принята")
                refreshAchievements()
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
        _notifications.value = _notifications.value.map { if (it.id == id) it.copy(read = true) else it }
        scope.launch {
            runCatching { api.markNotificationRead(id) }
        }
    }
    fun markNotificationReadPublic(id: String) = markNotificationRead(id)

    fun markNotificationsRead(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        _notifications.value = _notifications.value.map { if (it.id in idSet) it.copy(read = true) else it }
        scope.launch {
            idSet.forEach { id -> runCatching { api.markNotificationRead(id) } }
        }
    }

    fun deleteNotification(id: String) {
        _notifications.value = _notifications.value.filterNot { it.id == id }
        scope.launch {
            runCatching { api.deleteNotification(id) }
                .onFailure { emitError(friendlyError(it)) }
        }
    }

    fun deleteNotifications(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val idSet = ids.toSet()
        _notifications.value = _notifications.value.filterNot { it.id in idSet }
        scope.launch {
            idSet.forEach { id -> runCatching { api.deleteNotification(id) } }
        }
    }

    fun openConversationById(conversationId: String, messageId: String? = null) {
        _conversations.value.firstOrNull { it.id == conversationId }?.let { openConversation(it, messageId) }
    }

    /** Searches recent messages across up to 24 chats, decrypting E2EE envelopes locally. */
    suspend fun searchGlobalMessages(query: String): List<GlobalMessageHit> {
        val needle = query.trim()
        if (needle.length < 2) return emptyList()
        val pool = _conversations.value
            .filter { it.joined && !it.isArchived }
            .sortedByDescending { it.lastMessageAt ?: it.updatedAt }
            .take(24)
        val perChat = coroutineScope {
            pool.map { conv ->
                async {
                    val page = runCatching { api.messages(conv.id, limit = 60) }.getOrNull() ?: return@async emptyList()
                    val hits = mutableListOf<GlobalMessageHit>()
                    for (message in page.messages.asReversed()) {
                        if (message.deleted) continue
                        val decrypted = runCatching { e2ee.decryptEnvelope(message.content) }.getOrNull()
                        val readable = decrypted?.text ?: if (message.content.contains("convert.e2ee.v1")) "" else message.content
                        if (readable.isBlank() || !readable.contains(needle, ignoreCase = true)) continue
                        hits += GlobalMessageHit(conv, message, readable)
                        if (hits.size >= 4) break
                    }
                    hits
                }
            }.awaitAll()
        }
        return perChat.flatten().sortedByDescending { it.message.createdAt }.take(20)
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
    fun sendFriendRequest(userId: String, address: String? = null, onDone: () -> Unit = {}) {
        scope.launch { runCatching { api.sendFriendRequest(userId, address) }.onSuccess { emitInfo("Заявка отправлена. Пользователь должен её подтвердить"); onDone() }.onFailure { emitError(friendlyError(it)) } }
    }

    fun acceptFriendRequestFrom(userId: String, onDone: () -> Unit = {}) {
        scope.launch { runCatching { api.acceptFriendRequest(userId) }.onSuccess { emitInfo("Заявка принята"); refreshAchievements(); onDone() }.onFailure { emitError(friendlyError(it)) } }
    }

    fun rejectFriendRequestFrom(userId: String, onDone: () -> Unit = {}) {
        scope.launch { runCatching { api.rejectFriendRequest(userId) }.onSuccess { emitInfo("Заявка отклонена"); onDone() }.onFailure { emitError(friendlyError(it)) } }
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

    /** Saves nickname colour and/or avatar frame into the profile settings JSON (visible to all clients). */
    fun updateProfileAppearance(nicknameColor: String? = null, avatarFrame: String? = null, onDone: (Boolean) -> Unit = {}) {
        val current = (_auth.value as? AuthState.LoggedIn)?.user ?: run { onDone(false); return }
        scope.launch {
            try {
                val merged = current.settings?.toMutableMap() ?: mutableMapOf()
                if (nicknameColor.isNullOrBlank()) merged.remove("nicknameColor") else merged["nicknameColor"] = JsonPrimitive(nicknameColor)
                if (avatarFrame.isNullOrBlank() || avatarFrame == "none") merged.remove("avatarFrame") else merged["avatarFrame"] = JsonPrimitive(avatarFrame)
                val updated = api.updateProfile(settings = JsonObject(merged))
                _auth.value = AuthState.LoggedIn(updated)
                emitInfo("Оформление профиля обновлено")
                onDone(true)
            } catch (e: Exception) {
                emitError(friendlyError(e))
                onDone(false)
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
                e2ee.changeBackupPassword(newPassword)
                emitInfo("Пароль изменён")
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }
    fun setSetting(transform: (AppSettings) -> AppSettings) {
        val previous = _settings.value
        val next = transform(previous)
        _settings.value = next
        runCatching { meshStorage.put("app_settings", convertJson.encodeToString(next)) }
        if (next.themeBackdrop != previous.themeBackdrop) {
            scope.launch {
                runCatching { api.unlockAchievement("perfect_taste") }
                refreshAchievements()
            }
        }
    }

    /** Reports achievements that depend on plaintext only available on the client (E2EE). */
    private fun reportClientAchievements(content: String, type: String) {
        val text = content.trim()
        if (text.contains("@")) {
            val mentions = Regex("@[A-Za-z0-9_.-]{2,32}").findAll(text).map { it.value.lowercase() }.toSet().size
            if (mentions >= 5) scope.launch { runCatching { api.unlockAchievement("beacon") } }
        }
        if (text.contains("скоро буду", ignoreCase = true) || text.contains("скоро приду", ignoreCase = true)) {
            scope.launch { runCatching { api.unlockAchievement("paradox") } }
        }
        val now = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())
        if (now.monthNumber == 1 && now.dayOfMonth == 1 && now.hour == 0 && now.minute <= 1) {
            scope.launch { runCatching { api.unlockAchievement("new_year_miracle") } }
        }
    }

    // ---- calls ----
    fun refreshIncomingCalls() {
        scope.launch {
            runCatching { api.incomingCalls() }.onSuccess { list ->
                val previous = _incomingCalls.value
                val filtered = list.filter { it.id != activeCallId }
                val fresh = filtered.filter { incoming -> previous.none { it.id == incoming.id } }
                _incomingCalls.value = filtered
                if (filtered.isEmpty()) {
                    PlatformBridge.stopRingtone()
                    PlatformBridge.cancelCallNotifications()
                } else if (fresh.isNotEmpty() && _activeCall.value == null) {
                    fresh.forEach { call ->
                        PlatformBridge.notify("Входящий звонок", "${call.startedByName ?: "Пользователь"} · ${call.conversationName ?: "Конверт"}")
                    }
                }
            }
        }
    }

    fun callConversationById(conversationId: String, kind: String, fallbackTitle: String) {
        scope.launch {
            try {
                val conv = _conversations.value.firstOrNull { it.id == conversationId }
                    ?: api.conversations().firstOrNull { it.id == conversationId }
                if (conv == null) { emitError("Чат этого звонка недоступен"); return@launch }
                val response = api.startCall(conv.id, kind)
                activeCallId = response.call.id
                PlatformBridge.clearCallSignals(response.call.id)
                _activeCall.value = ActiveCallState(response.call, response.token, isCaller = true, conversationTitle = conv.title.ifBlank { fallbackTitle })
                _incomingCalls.value = _incomingCalls.value.filterNot { it.id == response.call.id }
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun startCall(conversation: Conversation, kind: String) {
        scope.launch {
            try {
                val response = api.startCall(conversation.id, kind)
                activeCallId = response.call.id
                PlatformBridge.clearCallSignals(response.call.id)
                _activeCall.value = ActiveCallState(response.call, response.token, isCaller = true, conversationTitle = conversation.title)
                _incomingCalls.value = _incomingCalls.value.filterNot { it.id == response.call.id }
            } catch (e: Exception) {
                emitError(friendlyError(e))
            }
        }
    }

    fun acceptCall(call: Call) {
        PlatformBridge.stopRingtone()
        PlatformBridge.cancelCallNotifications()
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
        PlatformBridge.stopRingtone()
        PlatformBridge.cancelCallNotifications()
        PlatformBridge.clearCallSignals(call.id)
        scope.launch {
            _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
            runCatching { api.declineCall(call.id) }
        }
    }

    /** Called when the WebView/Web call UI ends or the user presses "Завершить". */
    fun finishCall() {
        PlatformBridge.stopRingtone()
        PlatformBridge.cancelCallNotifications()
        val callId = activeCallId ?: _activeCall.value?.call?.id
        activeCallId = null
        _activeCall.value = null
        if (callId != null) {
            PlatformBridge.clearCallSignals(callId)
            scope.launch { runCatching { api.leaveCall(callId) } }
        }
    }

    fun cancelActiveCall() {
        PlatformBridge.stopRingtone()
        PlatformBridge.cancelCallNotifications()
        val callId = activeCallId ?: return
        activeCallId = null
        _activeCall.value = null
        PlatformBridge.clearCallSignals(callId)
        scope.launch { runCatching { api.endCall(callId) } }
    }

    // ---- realtime ----
    suspend fun handleRealtimeEvent(event: RealtimeEvent) {
        val payload = event.payload ?: return
        try {
            when (event.type) {
                "message.created" -> {
                    val rawMessage = convertJson.decodeFromJsonElement(Message.serializer(), payload)
                    onIncomingMessage(decryptMessageLocal(rawMessage))
                }
                "message.updated" -> {
                    val rawMessage = convertJson.decodeFromJsonElement(Message.serializer(), payload)
                    val message = decryptMessageLocal(rawMessage)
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
                "call.signal" -> {
                    val callId = payload["callId"]?.jsonPrimitive?.contentOrNull ?: return
                    val fromUserId = payload["fromUserId"]?.jsonPrimitive?.contentOrNull ?: return
                    val data = payload["data"] ?: return
                    PlatformBridge.queueCallSignal(callId, fromUserId, data.toString())
                }
                "call.incoming" -> {
                    val call = convertJson.decodeFromJsonElement(Call.serializer(), payload)
                    if (call.id != activeCallId && call.startedBy != currentUserId() && _incomingCalls.value.none { it.id == call.id }) {
                        PlatformBridge.clearCallSignals(call.id)
                        _incomingCalls.value = _incomingCalls.value + call
                        PlatformBridge.notify("Входящий звонок", "${call.startedByName ?: "Пользователь"} · ${call.conversationName ?: "Конверт"}")
                    }
                }
                "call.ended", "call.declined" -> {
                    val call = convertJson.decodeFromJsonElement(Call.serializer(), payload)
                    PlatformBridge.clearCallSignals(call.id)
                    _incomingCalls.value = _incomingCalls.value.filterNot { it.id == call.id }
                    if (_incomingCalls.value.isEmpty()) {
                        PlatformBridge.stopRingtone()
                        PlatformBridge.cancelCallNotifications()
                    }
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
                val prefs = _settings.value
                if (prefs.desktopNotifications) {
                    val title = updated.title
                    val preview = message.content.ifBlank { "Вложение" }
                    val text = when {
                        !prefs.messagePreview -> "Новое сообщение"
                        updated.isGroup -> "${message.senderName}: $preview"
                        else -> preview
                    }
                    PlatformBridge.notify(title, text.take(160))
                }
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

    private suspend fun decryptConversationPreview(conversation: Conversation): Conversation {
        val last = conversation.lastMessage ?: return conversation
        val payload = runCatching { e2ee.decryptEnvelope(last.content) }.getOrNull() ?: return conversation
        return conversation.copy(lastMessage = last.copy(content = payload.text))
    }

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
        val ws = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val token = api.currentAccessToken().orEmpty()
        val selfId = api.userId ?: ""
        val title = state.conversationTitle
        val home = api.gatewayHomeId.orEmpty()
        val me = (_auth.value as? AuthState.LoggedIn)?.user
        val selfName = me?.displayName?.takeIf { it.isNotBlank() } ?: me?.username ?: "Вы"
        val people = state.call.participants
            .filter { it.state != "declined" && it.state != "left" && it.state != "missed" }
            .joinToString("|") { p -> "${p.userId}~${p.displayName?.takeIf { it.isNotBlank() } ?: p.username}" }
        return "$base/call#api=${encodeParam(base)}&ws=${encodeParam(ws)}&token=${encodeParam(token)}&callId=${encodeParam(state.call.id)}&userId=${encodeParam(selfId)}&kind=${encodeParam(state.call.kind)}&title=${encodeParam(title)}&caller=${if (state.isCaller) "1" else "0"}&home=${encodeParam(home)}&people=${encodeParam(people)}&selfName=${encodeParam(selfName)}"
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

@Serializable
data class AppSettings(
    val desktopNotifications: Boolean = true,
    val autostart: Boolean = false,
    val minimizeToTray: Boolean = true,
    /** "system", "light" or "dark" — see Settings → Оформление. */
    val theme: String = "system",
    /** Painted app backdrop: "none", "aurora", "sunset", "ocean", "sakura" or "midnight". */
    val themeBackdrop: String = "aurora",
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

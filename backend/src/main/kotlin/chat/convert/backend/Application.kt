package chat.convert.backend

import chat.convert.backend.api.AdminMeshResponse
import chat.convert.backend.api.CallE2eeBody
import chat.convert.backend.api.CallE2eeResponse
import chat.convert.backend.api.AdminMeshServer
import chat.convert.backend.api.*
import chat.convert.backend.auth.AuthException
import chat.convert.backend.auth.AuthGateway
import chat.convert.backend.auth.AuthUser
import chat.convert.backend.auth.RegistrationGuard
import chat.convert.backend.auth.TotpService
import chat.convert.backend.auth.QrLoginService
import chat.convert.backend.auth.SupabaseAuthGateway
import chat.convert.backend.calls.LiveKitTokenService
import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.uuid
import chat.convert.backend.mesh.FederationAccountResolution
import chat.convert.backend.mesh.FederationAck
import chat.convert.backend.mesh.FederationEnvelope
import chat.convert.backend.mesh.FederationInboxResponse
import chat.convert.backend.mesh.FederationOutboxResponse
import chat.convert.backend.mesh.FederationPublicUser
import chat.convert.backend.mesh.FederationUserResolution
import chat.convert.backend.mesh.FederationUserSearchResponse
import chat.convert.backend.mesh.FederationSendRequest
import chat.convert.backend.mesh.FederationService
import chat.convert.backend.mesh.MeshFailoverResolver
import chat.convert.backend.mesh.MeshGatewayProxy
import chat.convert.backend.mesh.MeshRegistration
import chat.convert.backend.mesh.MeshService
import chat.convert.backend.realtime.RealtimeBus
import chat.convert.backend.realtime.RealtimeHub
import chat.convert.backend.repo.CallE2eeRepository
import chat.convert.backend.federation.FederatedChatService
import chat.convert.backend.federation.FederatedStartRequest
import chat.convert.backend.repo.*
import chat.convert.backend.storage.FileStorage
import chat.convert.backend.storage.LocalFileStorage
import chat.convert.backend.storage.MediaUrlSigner
import chat.convert.backend.storage.SupabaseFileStorage
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.plugins.forwardedheaders.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.utils.io.*
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val backendLog = LoggerFactory.getLogger("ConvertBackend")

class ConvertApp(
    val config: AppConfig,
    val db: Db,
    val auth: AuthGateway,
    val storage: FileStorage,
) {
    val signer = MediaUrlSigner.fromConfig(config)
    private val mediaResolver: (String?) -> String? = { signer.resolve(it) }
    val users = UsersRepository(db, mediaResolver, config.superadminUsername)
    val registrationGuard = RegistrationGuard(config.registerPowDifficulty)
    val totp = TotpService(db, ensureSchema = config.migrateOnStart)
    val qrLogin = QrLoginService(config.publicUrl)
    val messages = MessagesRepository(db, { bucket, path -> signer.url(bucket, path) }, mediaResolver)
    val conversations = ConversationsRepository(db, messages, mediaResolver)
    val notifications = NotificationsRepository(db)
    val push = PushService(config).also { service -> service.targetsProvider = { userId -> notifications.pushTargets(userId) } }
    val achievements = AchievementsRepository(db)
    val botFeatures = BotFeaturesService(db, messages)
    val calls = CallsRepository(db, messages, conversations)
    val callE2ee = CallE2eeRepository(db)
    val sync = SyncRepository(db)
    val e2ee = E2eeRepository(db)
    val realtimeBus = RealtimeBus(db)
    val hub = RealtimeHub(realtimeBus)
    val livekit = LiveKitTokenService(config)
    /** Stage 1 mesh node (identity, signed directory, health). Null when MESH_ENABLED=false. */
    val mesh: MeshService? = if (config.meshEnabled) MeshService(config, db, auth, storage, hub) else null
    /** Stable home-server id returned in auth responses (null when mesh is disabled). */
    val homeServerId: String? get() = mesh?.identity?.serverId
    /** Verified hot-standby targets for home servers that become unreachable. */
    val failoverResolver: MeshFailoverResolver? = mesh?.let { MeshFailoverResolver(it, config.meshFailoverTargets) }
    /** Reverse proxy that lets any verified node act as a regional gateway to a user's home server. */
    val gatewayProxy: MeshGatewayProxy? = mesh?.let { MeshGatewayProxy(it, config.maxUploadBytes + 8L * 1024 * 1024, failoverResolver) }
    /** Federation v1 signed envelope transport (outbox with retries, idempotent inbox). */
    val federation: FederationService? = mesh?.let { service ->
        FederationService(service, db, failoverResolver) { username ->
            users.findByUsername(username)?.let { u ->
                FederationPublicUser(
                    id = u.id,
                    username = u.username,
                    displayName = u.displayName.takeIf { u.privacyProfile == "everyone" && !it.isNullOrBlank() },
                    avatarUrl = u.avatarUrl.takeIf { u.privacyProfile == "everyone" },
                    status = u.status,
                    privacyProfile = u.privacyProfile,
                )
            }
        }
    }
    /** Direct chats between users of different Mesh nodes (federated conversation projections). */
    val federatedChat: FederatedChatService? = if (mesh != null && federation != null) FederatedChatService(db, users, federation, mesh, { bucket, path -> signer.url(bucket, path) }) else null

    suspend fun ApplicationCall.requirePrincipal(): Principal {
        val header = request.header(HttpHeaders.Authorization) ?: throw ServiceException(401, "Токен не предоставлен", "NO_TOKEN")
        if (!header.startsWith("Bearer ", ignoreCase = true)) throw ServiceException(401, "Недействительный токен", "INVALID_TOKEN")
        val token = header.substringAfter(' ').trim()
        if (token.isEmpty()) throw ServiceException(401, "Токен не предоставлен", "NO_TOKEN")
        val authUser = auth.getUser(token) ?: throw ServiceException(401, "Недействительный токен", "INVALID_TOKEN")
        val profile = users.findById(authUser.id, authUser.id) ?: db.tx { c ->
            users.findOrCreateForAuth(c, authUser.id, authUser.email, null, null, config.firstUserAdmin)
        }.let { users.findById(authUser.id, authUser.id)!! }
        return Principal(users.enforceConfiguredSuperAdmin(profile), token)
    }

    /** Sends a durable realtime event to one user: first appended to the sync log, then pushed live. */
    suspend fun emitToUser(userId: UUID, type: String, payload: JsonObject? = null, conversationId: String? = null, durable: Boolean = true) {
        if (durable) appendSync(listOf(userId), type, payload, conversationId)
        hub.sendToUser(userId, RealtimeEvent(type, payload, conversationId, Instant.now().toString()))
    }

    /** Sends a durable realtime event to several users (per-user sync rows, one live broadcast). */
    suspend fun emitToUsers(userIds: Collection<UUID>, type: String, payload: JsonObject? = null, conversationId: String? = null, durable: Boolean = true) {
        val ids = userIds.distinct()
        if (ids.isEmpty()) return
        if (durable) appendSync(ids, type, payload, conversationId)
        hub.broadcast(ids, type, payload, conversationId)
    }

    private fun appendSync(userIds: Collection<UUID>, type: String, payload: JsonObject?, conversationId: String?) {
        try {
            sync.append(userIds, type, payload, conversationId)
        } catch (e: Exception) {
            // Realtime delivery and the primary REST operation must not fail just because the sync log
            // is temporarily unavailable; log loudly so the incident is visible.
            backendLog.error("Failed to append sync event {}", type, e)
        }
    }

    suspend fun ApplicationCall.optionalPrincipal(): Principal? {
        val header = request.header(HttpHeaders.Authorization) ?: return null
        if (!header.startsWith("Bearer ", ignoreCase = true)) return null
        val token = header.substringAfter(' ').trim()
        val authUser = auth.getUser(token) ?: return null
        val profile = users.findById(authUser.id, authUser.id) ?: return null
        return Principal(users.enforceConfiguredSuperAdmin(profile), token)
    }
}

fun main() {
    val config = AppConfig.fromEnv()
    val db = Db.connect(config)
    val auth = CachingAuthGateway(SupabaseAuthGateway(config))
    val storage: FileStorage = if (config.storageMode == "supabase") SupabaseFileStorage(config) else LocalFileStorage(config.localStorageDir)
    val app = ConvertApp(config, db, auth, storage)
    val discovery = if (config.meshEnabled) LanDiscovery.start(
        config.port,
        config.meshBaseUrl.ifBlank { config.publicUrl },
        config.meshName,
        app.mesh?.identity?.serverId ?: "convert-node",
    ) else null
    Runtime.getRuntime().addShutdownHook(Thread { runCatching { discovery?.close() } })
    embeddedServer(Netty, port = config.port, host = "0.0.0.0") { module(app) }.start(wait = true)
}

fun Application.module(app: ConvertApp) {
    val config = app.config

    install(ContentNegotiation) { json(appJson) }
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
        header("X-Frame-Options", "DENY")
        header("Referrer-Policy", "no-referrer")
        header("Permissions-Policy", "camera=(self), microphone=(self), geolocation=()")
    }
    install(XForwardedHeaders)
    install(CallLogging) {
        format { call -> "${call.request.httpMethod.value} ${call.request.path()} -> ${call.response.status()?.value ?: "-"}" }
    }
    install(CORS) {
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Options)
        allowHeader(HttpHeaders.Authorization)
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Accept)
        exposeHeader(HttpHeaders.ContentLength)
        allowCredentials = true
        config.corsOrigins.forEach { origin ->
            val url = Url(origin)
            allowHost(url.hostWithPort, schemes = listOf(url.protocol.name))
        }
    }
    install(RateLimit) {
        register(RateLimitName("api")) {
            rateLimiter(limit = 600, refillPeriod = 60.seconds)
            requestKey { call -> call.request.header("X-Forwarded-For")?.substringBefore(',')?.trim() ?: call.request.local.remoteAddress }
        }
        register(RateLimitName("auth")) {
            rateLimiter(limit = 20, refillPeriod = 60.seconds)
            requestKey { call -> call.request.header("X-Forwarded-For")?.substringBefore(',')?.trim() ?: call.request.local.remoteAddress }
        }
        register(RateLimitName("upload")) {
            rateLimiter(limit = 40, refillPeriod = 60.seconds)
            requestKey { call -> call.request.header("X-Forwarded-For")?.substringBefore(',')?.trim() ?: call.request.local.remoteAddress }
        }
    }
    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 45.seconds
        maxFrameSize = 256L * 1024
        masking = false
    }
    install(StatusPages) {
        exception<ServiceException> { call, cause ->
            call.respond(HttpStatusCode.fromValue(cause.status), ErrorResponse(cause.message ?: "Ошибка запроса", cause.code))
        }
        exception<AuthException> { call, cause ->
            val status = when {
                cause.message?.contains("Invalid login credentials", ignoreCase = true) == true -> HttpStatusCode.BadRequest
                cause.status in 400..499 -> HttpStatusCode.fromValue(cause.status)
                else -> HttpStatusCode.BadGateway
            }
            call.respond(status, ErrorResponse(humanizeAuthError(cause.message), "AUTH_ERROR"))
        }
        exception<BadRequestException> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("Некорректный запрос", "BAD_REQUEST"))
        }
        exception<java.sql.SQLException> { call, cause ->
            val readOnly = generateSequence<Throwable>(cause) { it.cause }.any { error ->
                (error as? java.sql.SQLException)?.sqlState == "25006" ||
                    error.message?.contains("read-only transaction", ignoreCase = true) == true
            }
            if (readOnly) {
                // Hot standby still in recovery: the gateway/client retries once the replica promotes.
                backendLog.info("Read-only standby rejected {} -> 503 HOME_STANDBY_READ_ONLY", call.request.path())
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("Домашний узел переключается на резервный, повторите запрос", "HOME_STANDBY_READ_ONLY"))
            } else {
                backendLog.error("Unhandled SQL error on ${call.request.path()}", cause)
                call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Внутренняя ошибка сервера", "SERVER_ERROR"))
            }
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            backendLog.error("Unhandled error on ${call.request.path()}", cause)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse("Внутренняя ошибка сервера", "SERVER_ERROR"))
        }
    }

    val meshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val meshStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    fun startMeshServices() {
        if (!meshStarted.compareAndSet(false, true)) return
        app.realtimeBus.start(meshScope) { targets, event -> app.hub.deliverRemote(targets, event) }
        app.mesh?.start(meshScope)
        app.federation?.start(meshScope)
    }
    if (!app.config.meshReplicaMode) {
        startMeshServices()
        if (app.config.meshFailoverTargets.isNotEmpty()) {
            meshScope.launch(Dispatchers.IO) {
                val warmClient = HttpClient(CIO) {
                    expectSuccess = false
                    install(HttpTimeout) {
                        connectTimeoutMillis = 3_000
                        requestTimeoutMillis = 8_000
                        socketTimeoutMillis = 8_000
                    }
                }
                try {
                    while (isActive) {
                        runCatching { app.failoverResolver?.warm(warmClient) }
                        delay(15_000)
                    }
                } finally {
                    warmClient.close()
                }
            }
        }
    } else {
        // Standby backend starts against a read-only streaming replica: LISTEN/mesh/federation
        // writes are not allowed there. Poll recovery state so a promoted replica enables all
        // background services in-place without paying the slow JVM restart during failover.
        meshScope.launch {
            while (app.config.meshReplicaMode && isActive) {
                val inRecovery = runCatching {
                    app.db.readOnly { c -> c.queryOne("select pg_is_in_recovery()") { it.getBoolean(1) } == true }
                }.getOrNull()
                if (inRecovery == false) {
                    backendLog.info("Hot standby database promoted; enabling realtime, mesh and federation services")
                    app.mesh?.markPromoted()
                    startMeshServices()
                    break
                }
                kotlinx.coroutines.delay(2_000)
            }
        }
    }
    app.federatedChat?.apply {
        onConversationCreated = { userId, conv -> app.emitToUser(userId, "conversation.created", jsonPayload(conv), conv.id) }
        onConversationDeleted = { userId, convId -> app.emitToUser(userId, "conversation.deleted", buildJsonObject { put("conversationId", convId) }, convId) }
        onMessageCreated = { userId, msg -> app.emitToUser(userId, "message.created", jsonPayload(msg), msg.conversationId) }
        onOutboxSuggested = { meshScope.launch { runCatching { app.federation?.processOutboxOnce(force = false) } } }
        onReactionUpdated = { ownerId, conversationId, messageId, emoji, userId, added ->
            app.emitToUser(ownerId, "message.reaction", buildJsonObject {
                put("messageId", messageId); put("conversationId", conversationId)
                put("emoji", emoji); put("userId", userId); put("added", added)
            }, conversationId)
        }
        onFriendUpdated = { userId, type ->
            val payload = buildJsonObject {
                put("updated", true)
                if (type == "friend.request") put("type", "friend_request")
            }
            app.emitToUser(userId, type, payload)
            if (type == "friend.request") app.emitToUser(userId, "notification.created", payload)
        }
    }
    meshScope.launch(Dispatchers.IO) {
        delay(10_000)
        while (isActive && !app.config.meshReplicaMode) {
            runCatching {
                for ((conversationId, message) in app.botFeatures.processBirthdaysToday()) {
                    val members = app.db.readOnly { c -> app.conversations.activeMemberIds(c, conversationId) }
                    app.emitToUsers(members, "message.created", jsonPayload(message), conversationId.toString())
                }
            }.onFailure { backendLog.warn("Birthday job failed: {}", it.message) }
            delay(30 * 60 * 1000L)
        }
    }
    meshScope.launch(Dispatchers.IO) {
        delay(3_000)
        while (isActive && !app.config.meshReplicaMode) {
            runCatching {
                for (event in app.botFeatures.advanceGames()) {
                    if (event.directUserId != null) {
                        app.emitToUser(event.directUserId, "message.created", jsonPayload(event.message), event.conversationId.toString())
                    } else {
                        emitBotMessage(app, event.conversationId, event.message)
                    }
                }
            }.onFailure { backendLog.warn("Game tick failed: {}", it.message) }
            delay(3_000)
        }
    }
    monitor.subscribe(ApplicationStopping) { meshScope.cancel() }

    routing {
        get("/") {
            if (!call.serveWebFile(app, "")) call.respond(buildJsonObject { put("service", "convert-backend"); put("version", "2.0.0"); put("api", "/api/v1") })
        }
        get("/assets/{path...}") { call.serveWebAsset(app, call.parameters.getAll("path")?.joinToString("/").orEmpty()) }
        get("/favicon.svg") { if (!call.serveWebFile(app, "favicon.svg")) throw ServiceException(404, "Не найдено", "NOT_FOUND") }
        get("/version.json") { if (!call.serveWebFile(app, "version.json")) throw ServiceException(404, "Не найдено", "NOT_FOUND") }
        get("/{path...}") {
            val path = call.request.path()
            if (path.startsWith("/api/") || path == "/health" || path == "/call" || path.startsWith("/call/")) {
                throw ServiceException(404, "Не найдено", "NOT_FOUND")
            }
            // SPA fallback (reset-password, qr-login, deep links) — only when a Web build is present.
            if (!call.serveWebFile(app, "index.html")) throw ServiceException(404, "Не найдено", "NOT_FOUND")
        }
        get("/health") { call.respond(health()) }
        get("/api/v1/health") { call.respond(health()) }
        get("/call") {
            val html = javaClass.classLoader.getResourceAsStream("static/call.html")?.bufferedReader()?.use { it.readText() }
                ?: throw ServiceException(500, "Страница звонка не найдена")
            call.respondText(html, ContentType.Text.Html)
        }
        get("/call/livekit-client.esm.mjs") {
            val js = javaClass.classLoader.getResourceAsStream("static/livekit-client.esm.mjs")?.bufferedReader()?.use { it.readText() }
                ?: throw ServiceException(500, "Клиент LiveKit не найден")
            call.response.header("Cache-Control", "public, max-age=86400")
            call.respondText(js, ContentType.parse("text/javascript"))
        }
        for (script in listOf("livekit-e2ee-worker.js", "livekit-fm-worker.js")) {
            get("/call/$script") {
                val js = javaClass.classLoader.getResourceAsStream("static/$script")?.bufferedReader()?.use { it.readText() }
                    ?: throw ServiceException(404, "Скрипт не найден")
                call.response.header("Cache-Control", "public, max-age=86400")
                call.respondText(js, ContentType.parse("text/javascript"))
            }
        }

        // Signed media proxy: no user JWT is needed because the URL itself is short-lived and HMAC-signed.
        get("/api/v1/media/{bucket}/{path...}") {
            val bucket = call.parameters["bucket"] ?: throw ServiceException(400, "Некорректный путь")
            val path = call.parameters.getAll("path")?.joinToString("/") ?: throw ServiceException(400, "Некорректный путь")
            if (bucket != config.storageBucket || path.contains("..")) throw ServiceException(400, "Некорректный путь")
            val expires = call.request.queryParameters["expires"]?.toLongOrNull()
            val signature = call.request.queryParameters["signature"]
            if (!app.signer.verify(bucket, path, expires, signature)) throw ServiceException(403, "Ссылка недействительна или истекла", "SIGNED_URL_INVALID")
            val bytes = app.storage.download(bucket, path) ?: throw ServiceException(404, "Файл не найден")
            call.response.header("Cache-Control", "private, max-age=3600")
            call.response.header("Accept-Ranges", "bytes")
            val total = bytes.size.toLong()
            val rangeHeader = call.request.headers["Range"]
            val range = parseRangeHeader(rangeHeader, total)
            if (range != null && range.first > range.second) {
                call.response.header(HttpHeaders.ContentRange, "bytes */$total")
                call.response.status(HttpStatusCode.RequestedRangeNotSatisfiable)
                call.respondText("")
            } else if (range != null) {
                val (from, to) = range
                val chunk = bytes.copyOfRange(from.toInt(), (to + 1).toInt())
                call.response.status(HttpStatusCode.PartialContent)
                call.response.header(HttpHeaders.ContentRange, "bytes $from-$to/$total")
                call.respondBytes(chunk, contentTypeFor(path))
            } else if (rangeHeader != null) {
                call.response.header(HttpHeaders.ContentRange, "bytes */$total")
                call.response.status(HttpStatusCode.RequestedRangeNotSatisfiable)
                call.respondText("")
            } else {
                call.respondBytes(bytes, contentTypeFor(path))
            }
        }

        // ---- Convert Mesh Stage 1: public signed node identity, health and directory ----
        val mesh = app.mesh
        if (mesh != null) {
            get("/api/v1/mesh/node") { call.respond(mesh.node()) }
            get("/api/v1/mesh/health") { call.respond(mesh.signedHealth()) }
            get("/api/v1/mesh/directory") { call.respond(mesh.directory()) }
            post("/api/v1/mesh/register") {
                val registration = call.receive<MeshRegistration>()
                val result = mesh.validateRegistration(registration)
                call.respond(if (result.accepted) HttpStatusCode.OK else HttpStatusCode.Conflict, result)
            }
            val proxy = app.gatewayProxy
            if (proxy != null) {
                // Regional gateway: forwards the request to the verified home server's own API.
                // Authentication and data stay on the home server; the gateway only relays bytes.
                route("/api/v1/gateway/{homeServerId}/livekit/{path...}") {
                    handle { proxy.forwardLiveKitHttp(call) }
                }
                route("/api/v1/gateway/{homeServerId}/{path...}") {
                    handle { proxy.forward(call) }
                }
            }
            val federation = app.federation
            if (federation != null) {
                // Public federation endpoint: authentication is the envelope's Ed25519 signature + pinned source.
                post("/api/v1/federation/v1/envelope") {
                    val envelope = call.receive<FederationEnvelope>()
                    val ack = federation.receive(envelope)
                    if (ack.accepted && !ack.duplicate) app.federatedChat?.process(envelope)
                    call.respond(ack)
                }
                // Signed service discovery for gateway media relay: returns this node's LiveKit endpoint.
                get("/api/v1/federation/v1/services/media") {
                    val headers = call.request.headers
                    val ok = federation.verifyNodeRequest(
                        method = "GET",
                        pathAndQuery = call.request.uri,
                        nodeId = headers["X-Convert-Node"],
                        timestamp = headers["X-Convert-Timestamp"],
                        nonce = headers["X-Convert-Nonce"],
                        signature = headers["X-Convert-Signature"],
                        body = ByteArray(0),
                    )
                    if (!ok) throw ServiceException(403, "Запрос узла не прошёл проверку", "FEDERATION_AUTH_FAILED")
                    call.respond(buildJsonObject { put("livekitUrl", app.config.livekitUrl) })
                }
                // Server-to-server E2EE prekey bundle fetch: trusted nodes only, signed request.
                get("/api/v1/federation/v1/e2ee/users/{id}/bundles") {
                    val headers = call.request.headers
                    val ok = federation.verifyNodeRequest(
                        method = "GET",
                        pathAndQuery = call.request.uri,
                        nodeId = headers["X-Convert-Node"],
                        timestamp = headers["X-Convert-Timestamp"],
                        nonce = headers["X-Convert-Nonce"],
                        signature = headers["X-Convert-Signature"],
                        body = ByteArray(0),
                    )
                    if (!ok) throw ServiceException(403, "Запрос узла не прошёл проверку", "FEDERATION_AUTH_FAILED")
                    val target = call.parameters["id"]?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
                        ?: throw ServiceException(400, "Некорректный пользователь")
                    call.respond(app.e2ee.bundlesFor(target))
                }
                // Server-to-server exact account lookup: tells a peer which trusted home node owns an email/username.
                // Only the identifier is exchanged; credentials are verified by the owning home server.
                get("/api/v1/federation/v1/accounts/lookup") {
                    val headers = call.request.headers
                    val ok = federation.verifyNodeRequest(
                        method = "GET",
                        pathAndQuery = call.request.uri,
                        nodeId = headers["X-Convert-Node"],
                        timestamp = headers["X-Convert-Timestamp"],
                        nonce = headers["X-Convert-Nonce"],
                        signature = headers["X-Convert-Signature"],
                        body = ByteArray(0),
                    )
                    if (!ok) throw ServiceException(403, "Запрос узла не прошёл проверку", "FEDERATION_AUTH_FAILED")
                    val identifier = call.request.queryParameters["identifier"]?.trim()?.take(254).orEmpty()
                    val user = app.users.findByLogin(identifier) ?: throw ServiceException(404, "Аккаунт не найден", "ACCOUNT_NOT_FOUND")
                    val homeId = app.homeServerId ?: throw ServiceException(404, "Федерация отключена", "FEDERATION_DISABLED")
                    call.respond(FederationAccountResolution(homeId, federation.federationPublicUser(user)))
                }
                // Server-to-server login search: trusted nodes with a fresh Ed25519-signed request.
                get("/api/v1/federation/v1/users/search") {
                    val headers = call.request.headers
                    val ok = federation.verifyNodeRequest(
                        method = "GET",
                        pathAndQuery = call.request.uri,
                        nodeId = headers["X-Convert-Node"],
                        timestamp = headers["X-Convert-Timestamp"],
                        nonce = headers["X-Convert-Nonce"],
                        signature = headers["X-Convert-Signature"],
                        body = ByteArray(0),
                    )
                    if (!ok) throw ServiceException(403, "Запрос узла не прошёл проверку", "FEDERATION_AUTH_FAILED")
                    val q = call.request.queryParameters["q"]?.trim().orEmpty().take(64)
                    val users = if (q.isEmpty()) emptyList() else app.users.search(q, java.util.UUID(0L, 0L))
                        .map { federation.federationPublicUser(it.copy(email = null)) }
                    call.respond(FederationUserSearchResponse(users.take(20)))
                }
                // Server-to-server user resolution: only trusted nodes with a fresh Ed25519-signed request.
                get("/api/v1/federation/v1/users/{username}") {
                    val headers = call.request.headers
                    val ok = federation.verifyNodeRequest(
                        method = "GET",
                        pathAndQuery = call.request.uri,
                        nodeId = headers["X-Convert-Node"],
                        timestamp = headers["X-Convert-Timestamp"],
                        nonce = headers["X-Convert-Nonce"],
                        signature = headers["X-Convert-Signature"],
                        body = ByteArray(0),
                    )
                    if (!ok) throw ServiceException(403, "Запрос узла не прошёл проверку", "FEDERATION_AUTH_FAILED")
                    val username = chat.convert.backend.repo.UsersRepository.sanitizeUsername(call.parameters["username"].orEmpty())
                    val user = app.users.findByUsername(username) ?: throw ServiceException(404, "Пользователь не найден", "USER_NOT_FOUND")
                    val publicUser = FederationPublicUser(
                        id = user.id,
                        username = user.username,
                        displayName = user.displayName.takeIf { user.privacyProfile == "everyone" && !it.isNullOrBlank() },
                        avatarUrl = user.avatarUrl.takeIf { user.privacyProfile == "everyone" },
                        status = user.status,
                        privacyProfile = user.privacyProfile,
                    )
                    val homeId = app.homeServerId ?: throw ServiceException(404, "Федерация отключена", "FEDERATION_DISABLED")
                    call.respond(FederationUserResolution("@$username@$homeId", homeId, publicUser))
                }
            }
        }

        route("/api/v1") {
            rateLimit(RateLimitName("auth")) {
                get("/auth/check-username") { call.handleCheckUsername(app) }
                post("/auth/register/challenge") { call.handleRegisterChallenge(app) }
                post("/auth/register") { call.handleRegister(app) }
                post("/auth/login") { call.handleLogin(app) }
                post("/auth/qr/start") { call.handleQrStart(app) }
                get("/auth/qr/{id}") { call.handleQrPoll(app) }
                post("/auth/qr/approve") { call.handleQrApprove(app) }
                post("/auth/recover") { call.handleRecover(app) }
                post("/auth/reset-password") { call.handleResetPassword(app) }
            }
            route("/auth") {
                post("/refresh") { call.handleRefresh(app) }
                get("/me") { call.handleMe(app) }
                post("/logout") { call.handleLogout(app) }
                post("/activity") { call.handleActivity(app) }
                post("/change-password") { call.handleChangePassword(app) }
                post("/verify-password") { call.handleVerifyPassword(app) }
                post("/change-email") { call.handleChangeEmail(app) }
                get("/totp/status") { call.handleTotpStatus(app) }
                post("/totp/setup") { call.handleTotpSetup(app) }
                post("/totp/confirm") { call.handleTotpConfirm(app) }
                post("/totp/disable") { call.handleTotpDisable(app) }
            }

            rateLimit(RateLimitName("api")) {
                // ---- durable event synchronization (cursor-based recovery after reconnect/failover) ----
                get("/sync") { call.handleSync(app) }
                // ---- users ----
                get("/users/search") { call.handleSearchUsers(app) }
                get("/users/resolve") { call.handleResolveUser(app) }
                get("/users/me") { call.handleMe(app) }
                patch("/users/me") { call.handleUpdateProfile(app) }
                get("/users/me/blocked") { call.handleBlocked(app) }
                get("/users/friends") { call.handleFriends(app) }
                delete("/users/friends/{id}") { call.handleRemoveFriend(app) }
                route("/users/me/avatar") { post { call.handleAvatarUpload(app) } }
                get("/users/{id}") { call.handleGetUser(app) }
                get("/users/{id}/pet") { call.handleGetUserPet(app) }
                post("/users/{id}/block") { call.handleBlock(app, true) }
                delete("/users/{id}/block") { call.handleBlock(app, false) }

                get("/friends/requests") { call.handleIncomingRequests(app) }
                post("/friends/requests/{id}") { call.handleSendFriendRequest(app) }
                post("/friends/requests/{id}/accept") { call.handleFriendRequestDecision(app, true) }
                post("/friends/requests/{id}/reject") { call.handleFriendRequestDecision(app, false) }

                // ---- devices / notifications ----
                get("/devices") { call.handleListDevices(app) }
                post("/devices") { call.handleRegisterDevice(app) }
                delete("/devices/{id}") { call.handleDeleteDevice(app) }
                get("/notifications") { call.handleNotifications(app) }
                post("/notifications/read-all") { call.handleNotificationsReadAll(app) }
                post("/notifications/{id}/read") { call.handleNotificationRead(app) }
                delete("/notifications/{id}") { call.handleNotificationDelete(app) }

                // ---- conversations ----
                get("/conversations") { call.handleConversations(app) }
                post("/conversations") { call.handleCreateConversation(app) }
                post("/conversations/federated") { call.handleCreateFederatedConversation(app) }
                post("/conversations/favorites") { call.handleFavorites(app) }
                get("/conversations/{id}") { call.handleConversation(app) }
                patch("/conversations/{id}") { call.handleUpdateConversation(app) }
                delete("/conversations/{id}") { call.handleDeleteConversation(app) }
                delete("/conversations/{id}/messages") { call.handleClearConversation(app) }
                post("/conversations/{id}/join") { call.handleJoinConversation(app) }
                post("/conversations/{id}/leave") { call.handleLeaveConversation(app) }
                post("/conversations/{id}/members") { call.handleAddMembers(app) }
                delete("/conversations/{id}/members/{userId}") { call.handleRemoveMember(app) }
                patch("/conversations/{id}/members/{userId}") { call.handleChangeMemberRole(app) }
                post("/conversations/{id}/read") { call.handleRead(app) }
                post("/conversations/{id}/mute") { call.handleMuteConversation(app) }
                patch("/conversations/{id}/preferences") { call.handleConversationPrefs(app) }
                get("/conversations/{id}/pins") { call.handlePins(app) }
                post("/conversations/{id}/pin") { call.handlePin(app, true) }
                delete("/conversations/{id}/pin") { call.handlePin(app, false) }
                delete("/conversations/{id}/pin/{messageId}") { call.handlePin(app, false) }
                get("/conversations/{id}/messages") { call.handleListMessages(app) }
                post("/conversations/{id}/messages") { call.handleSendMessage(app) }
                get("/conversations/{id}/messages/search") { call.handleSearchMessages(app) }
                post("/conversations/{id}/polls") { call.handleCreatePoll(app) }

                // ---- messages ----
                patch("/messages/{id}") { call.handleEditMessage(app) }
                delete("/messages/{id}") { call.handleDeleteMessage(app) }
                post("/messages/{id}/reactions") { call.handleReaction(app, true) }
                delete("/messages/{id}/reactions/{emoji}") { call.handleReaction(app, false) }
                post("/messages/{id}/forward") { call.handleForward(app) }
                get("/polls/{id}") { call.handleGetPoll(app) }
                post("/polls/{id}/vote") { call.handleVote(app) }

                // ---- files ----
                rateLimit(RateLimitName("upload")) {
                    post("/files") { call.handleFileUpload(app) }
                }
                get("/files/{id}") { call.handleGetFile(app) }

                // ---- native room helper modules (bot features) ----
                patch("/conversations/{id}/features") { call.handleConversationFeatures(app) }
                get("/conversations/{id}/captcha") { call.handleCaptchaStatus(app) }
                post("/conversations/{id}/captcha") { call.handleCaptchaSolve(app) }
                post("/conversations/{id}/bot/horoscope") { call.handleBotHoroscopePost(app) }
                post("/conversations/{id}/bot/pet") { call.handleBotPetPost(app) }
                post("/conversations/{id}/bot/pet/rating") { call.handleBotPetRatingPost(app) }
                post("/conversations/{id}/bot/pet/battle") { call.handleBotPetRoomBattle(app) }
                get("/conversations/{id}/bot/game") { call.handleGameState(app) }
                post("/conversations/{id}/bot/game/start") { call.handleGameStart(app) }
                post("/conversations/{id}/bot/game/action") { call.handleGameAction(app) }
                get("/conversations/{id}/bot/santa") { call.handleSantaState(app) }
                post("/conversations/{id}/bot/santa") { call.handleSantaAction(app) }
                get("/bot/profile") { call.handleBotProfile(app) }
                patch("/bot/profile") { call.handleBotProfileUpdate(app) }
                get("/bot/horoscope") { call.handleBotHoroscope(app) }
                get("/bot/pet") { call.handleBotPet(app) }
                post("/bot/pet/adopt") { call.handleBotPetAdopt(app) }
                post("/bot/pet/action") { call.handleBotPetAction(app) }
                post("/bot/pet/rename") { call.handleBotPetRename(app) }
                post("/bot/pet/battle") { call.handleBotPetBattle(app) }
                post("/bot/pet/ranked") { call.handleBotPetRanked(app) }
                get("/bot/pet/leaderboard") { call.handleBotPetLeaderboard(app) }
                get("/app/updates") { call.handleAppUpdates(app) }

                // ---- achievements ----
                get("/achievements/me") { call.handleAchievements(app) }
                get("/achievements/users/{id}") { call.handleUserAchievements(app) }
                post("/achievements/progress") { call.handleAchievementProgress(app) }
                post("/achievements/unlock") { call.handleAchievementUnlock(app) }
                get("/achievements/stats") { call.handleAchievementStats(app) }
                post("/achievements/activity") { call.handleAchievementActivity(app) }

                // ---- calls ----
                get("/calls/incoming") { call.handleIncomingCalls(app) }
                get("/calls/history") { call.handleCallHistory(app) }
                post("/conversations/{id}/calls") { call.handleStartCall(app) }
                get("/calls/{id}") { call.handleGetCall(app) }
                post("/calls/{id}/accept") { call.handleAcceptCall(app) }
                post("/calls/{id}/decline") { call.handleDeclineCall(app) }
                post("/calls/{id}/end") { call.handleEndCall(app) }
                post("/calls/{id}/leave") { call.handleLeaveCall(app) }
                post("/calls/{id}/token") { call.handleCallToken(app) }
                put("/calls/{id}/e2ee") { call.handlePutCallE2ee(app) }
                post("/calls/{id}/e2ee") { call.handleGetCallE2ee(app) }

                // ---- Federation v1 outbox/inbox administration ----
                route("/federation/v1") {
                    post("/envelopes") { call.handleFederationSend(app) }
                    get("/outbox") { call.handleFederationOutbox(app) }
                    post("/outbox/flush") { call.handleFederationFlush(app) }
                    get("/inbox") { call.handleFederationInbox(app) }
                }

                // ---- E2EE key directory (public keys; private keys never reach the server) ----
                route("/e2ee") {
                    get("/devices") { call.handleE2eeDevices(app) }
                    put("/devices/{deviceId}") { call.handleE2eeRegister(app) }
                    delete("/devices/{deviceId}") { call.handleE2eeRevoke(app) }
                    post("/devices/{deviceId}/prekeys") { call.handleE2eePrekeys(app) }
                    get("/users/{id}/bundles") { call.handleE2eeBundles(app) }
                    get("/users/{id}/history") { call.handleE2eeHistory(app) }
                    get("/backup") { call.handleE2eeBackupGet(app) }
                    put("/backup") { call.handleE2eeBackupPut(app) }
                    delete("/backup") { call.handleE2eeBackupDelete(app) }
                }

                // ---- admin ----
                get("/admin/mesh") { call.handleAdminMesh(app) }
                post("/admin/mesh/sync") { call.handleAdminMeshSync(app) }
                get("/admin/users") { call.handleAdminListUsers(app) }
                patch("/admin/users/{id}/role") { call.handleSetRole(app) }
                post("/admin/users/{id}/ban") { call.handleBan(app, true) }
                post("/admin/users/{id}/unban") { call.handleBan(app, false) }
                post("/admin/users/{id}/mute") { call.handleMute(app, true) }
                post("/admin/users/{id}/unmute") { call.handleMute(app, false) }
                delete("/admin/users/{id}") { call.handleDeleteUser(app) }
                post("/admin/maintenance/clear-messages") { call.handleClearMessages(app) }
            }
        }

        webSocket("/api/v1/ws") { handleWebSocket(app) }
        val gatewayProxy = app.gatewayProxy
        if (gatewayProxy != null) {
            webSocket("/api/v1/gateway/{homeServerId}/livekit/{path...}") {
                val homeId = call.parameters["homeServerId"]?.trim().orEmpty()
                val segments = call.parameters.getAll("path")?.filter { it.isNotEmpty() } ?: emptyList()
                if (homeId.isEmpty() || segments.any { it == "." || it == ".." }) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "invalid livekit gateway path"))
                } else {
                    gatewayProxy.forwardLiveKitWebSocket(this, homeId, segments, call.request.queryParameters.entries().associate { it.key to it.value.firstOrNull().orEmpty() })
                }
            }
            // Regional gateway realtime relay: frames (including the auth frame) go to the home server.
            webSocket("/api/v1/gateway/{homeServerId}/ws") {
                val homeId = call.parameters["homeServerId"]?.trim().orEmpty()
                if (homeId.isEmpty()) {
                    close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "home server required"))
                } else {
                    gatewayProxy.forwardWebSocket(this, homeId)
                }
            }
        }
    }
}

private suspend fun ApplicationCall.auth(app: ConvertApp): Principal = with(app) { requirePrincipal() }

private fun Application.health() = HealthDto(timestamp = Instant.now().toString())

private fun humanizeAuthError(message: String?): String {
    val m = message.orEmpty()
    return when {
        m.contains("Invalid login credentials", ignoreCase = true) -> "Неверный email, имя пользователя или пароль"
        m.contains("already registered", ignoreCase = true) || m.contains("already been registered", ignoreCase = true) -> "Пользователь с таким email уже существует"
        m.contains("Email not confirmed", ignoreCase = true) -> "Email не подтверждён"
        m.contains("Password should be", ignoreCase = true) -> "Пароль должен содержать не менее 8 символов"
        m.isBlank() -> "Ошибка аутентификации"
        else -> m.take(200)
    }
}

/** Serves a file from the configured Web SPA directory; returns false when Web hosting is not configured. */
private suspend fun ApplicationCall.serveWebFile(app: ConvertApp, relative: String): Boolean {
    val root = app.config.webStaticDir.trim().takeIf { it.isNotEmpty() } ?: return false
    val base = java.nio.file.Paths.get(root).toAbsolutePath().normalize()
    val target = base.resolve(relative.ifEmpty { "index.html" }).normalize()
    if (!target.startsWith(base) || !java.nio.file.Files.isRegularFile(target)) return false
    var bytes = java.nio.file.Files.readAllBytes(target)
    val isIndex = target.fileName.toString() == "index.html"
    val isVersion = target.fileName.toString() == "version.json"
    if (isIndex || isVersion) {
        response.header(HttpHeaders.CacheControl, "no-store, max-age=0")
        response.header(
            "Content-Security-Policy",
            "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline' https://fonts.googleapis.com; " +
                "font-src 'self' data: https://fonts.gstatic.com; img-src 'self' data: blob: https: http:; " +
                "media-src 'self' blob: https: http:; connect-src 'self' https: wss: http: ws:; worker-src 'self' blob:; " +
                "frame-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'",
        )
    } else response.header(HttpHeaders.CacheControl, "public, max-age=2592000, immutable")
    response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    val compressible = target.fileName.toString().substringAfterLast('.', "").lowercase() in setOf("html", "js", "mjs", "css", "svg", "json", "map")
    if (compressible && request.headers[HttpHeaders.AcceptEncoding]?.contains("gzip", ignoreCase = true) == true) {
        val out = java.io.ByteArrayOutputStream(bytes.size / 4 + 1024)
        java.util.zip.GZIPOutputStream(out).use { it.write(bytes) }
        bytes = out.toByteArray()
        response.header(HttpHeaders.ContentEncoding, "gzip")
    }
    respondBytes(bytes, contentTypeFor(target.toString()))
    return true
}

private suspend fun ApplicationCall.serveWebAsset(app: ConvertApp, path: String) {
    if (path.contains("..")) throw ServiceException(400, "Некорректный путь")
    if (!serveWebFile(app, "assets/" + path)) throw ServiceException(404, "Не найдено", "NOT_FOUND")
}

private fun contentTypeFor(path: String): ContentType = when (path.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> ContentType.Image.JPEG
    "png" -> ContentType.Image.PNG
    "gif" -> ContentType.Image.GIF
    "webp" -> ContentType("image", "webp")
    "mp4" -> ContentType.Video.MP4
    "webm" -> ContentType("video", "webm")
    "mp3" -> ContentType.Audio.MPEG
    "html" -> ContentType.Text.Html
    "js", "mjs" -> ContentType.parse("text/javascript")
    "css" -> ContentType.Text.CSS
    "svg" -> ContentType.Image.SVG
    "json", "map" -> ContentType.Application.Json
    "woff2" -> ContentType("font", "woff2")
    "woff" -> ContentType("font", "woff")
    "ico" -> ContentType("image", "x-icon")
    "ogg" -> ContentType("audio", "ogg")
    "wav" -> ContentType("audio", "wav")
    "m4a" -> ContentType("audio", "mp4")
    "pdf" -> ContentType.Application.Pdf
    "txt" -> ContentType.Text.Plain
    "zip" -> ContentType.Application.Zip
    else -> ContentType.Application.OctetStream
}

private suspend fun ApplicationCall.handleSync(app: ConvertApp) {
    val p = auth(app)
    val rawCursor = request.queryParameters["cursor"]?.trim()
    val cursor = when {
        rawCursor.isNullOrEmpty() -> null
        else -> rawCursor.toLongOrNull()?.takeIf { it >= 0 } ?: throw ServiceException(400, "Некорректный курсор синхронизации", "SYNC_CURSOR_INVALID")
    }
    val limit = request.queryParameters["limit"]?.toIntOrNull() ?: 200
    respond(app.sync.page(p.id, cursor, limit))
}

// ---------------------------------------------------------------------------
// Authentication and account routes
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleRegisterChallenge(app: ConvertApp) {
    val issued = app.registrationGuard.issue(clientIp())
    respond(buildJsonObject {
        put("challenge", issued.challenge)
        put("difficulty", issued.difficulty)
        put("expiresIn", issued.expiresInSeconds)
    })
}

private fun ApplicationCall.clientIp(): String =
    request.header("X-Forwarded-For")?.substringBefore(',')?.trim()?.takeIf { it.isNotBlank() } ?: request.local.remoteAddress

private suspend fun ApplicationCall.handleRegister(app: ConvertApp) {
    val req = receive<RegisterRequest>()
    val email = req.email.trim().lowercase()
    val username = req.username.trim()
    if (!Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(email) || email.length > 254) throw ServiceException(400, "Некорректный email")
    if (req.password.length !in 8..128) throw ServiceException(400, "Пароль должен содержать от 8 до 128 символов")
    if (!Regex("^[A-Za-z0-9_.-]{3,32}$").matches(username)) throw ServiceException(400, "Имя пользователя: 3–32 символа, латиница, цифры, _ . -")
    req.displayName?.let { if (it.length > 80) throw ServiceException(400, "Слишком длинное отображаемое имя") }
    app.registrationGuard.verify(clientIp(), req.challenge, req.nonce)
    if (app.db.readOnly { c -> app.users.usernameExists(c, username) || app.users.emailExists(c, email) }) {
        throw ServiceException(409, "Пользователь с таким email или именем уже существует", "ALREADY_EXISTS")
    }
    // One account works on every federation node: do not create a duplicate on a node that does not own it.
    val remote = app.federation?.findRemoteAccount(email) ?: app.federation?.findRemoteAccount(username)
    if (remote != null) {
        throw ServiceException(409, "Аккаунт с таким email или именем уже существует на другом сервере. Войдите в него.", "ACCOUNT_EXISTS_OTHER_SERVER")
    }
    val session = try {
        app.auth.signUp(email, req.password, buildJsonObject { put("username", username); put("display_name", req.displayName ?: username) })
    } catch (e: AuthException) {
        throw ServiceException(if (e.status == 422 || e.message.orEmpty().contains("registered", true)) 409 else 400, humanizeAuthError(e.message), "REGISTER_FAILED")
    }
    if (app.db.readOnly { c -> app.users.usernameExists(c, username) || app.users.emailExists(c, email) }) {
        runCatching { app.auth.adminDeleteUser(session.user.id) }
        throw ServiceException(409, "Пользователь с таким email или именем уже существует", "ALREADY_EXISTS")
    }
    val user = app.db.tx { c -> app.users.findOrCreateForAuth(c, session.user.id, session.user.email.ifBlank { email }, username, req.displayName ?: username, app.config.firstUserAdmin) }
    if (session.confirmationRequired) {
        respond(HttpStatusCode.Created, AuthResponse(user = user.copy(email = email), accessToken = "", refreshToken = null, emailConfirmationRequired = true, homeServerId = app.homeServerId))
    } else {
        respond(HttpStatusCode.Created, AuthResponse(user = user, accessToken = session.accessToken, refreshToken = session.refreshToken, expiresIn = session.expiresIn, homeServerId = app.homeServerId))
    }
}

private suspend fun ApplicationCall.handleCheckUsername(app: ConvertApp) {
    val username = request.queryParameters["username"]?.trim().orEmpty()
    val valid = Regex("^[A-Za-z0-9_.-]{3,32}$").matches(username)
    val available = valid && app.db.readOnly { c -> !app.users.usernameExists(c, username) }
    respond(buildJsonObject { put("available", available); put("valid", valid) })
}

private suspend fun ApplicationCall.handleLogin(app: ConvertApp) {
    val req = receive<LoginRequest>()
    val identifier = (req.identifier ?: req.email).trim()
    if (identifier.isBlank() || req.password.isBlank()) throw ServiceException(400, "Укажите email или имя пользователя и пароль")
    // Resolve email or username locally first. If this node does not own the account, discover the
    // owning home server through the signed federation directory and relay the login request there.
    val localEmail = app.users.findEmailByIdentifier(identifier)
    val email: String
    if (localEmail != null) {
        email = localEmail
    } else {
        val remote = app.federation?.findRemoteAccount(identifier)
            ?: throw ServiceException(401, "Неверный email, имя пользователя или пароль", "INVALID_CREDENTIALS")
        val proxy = app.gatewayProxy ?: throw ServiceException(502, "Федеративный вход недоступен", "FEDERATION_DISABLED")
        val body = appJson.encodeToString(LoginRequest.serializer(), req).toByteArray(Charsets.UTF_8)
        val (status, bytes) = proxy.relayJsonPost(remote.first.serverId, "auth/login", body)
        respondText(bytes.decodeToString(), ContentType.Application.Json, HttpStatusCode.fromValue(status))
        return
    }
    val session = app.auth.signIn(email, req.password)
    val user = app.db.tx { c -> app.users.findOrCreateForAuth(c, session.user.id, session.user.email.ifBlank { email }, null, null, app.config.firstUserAdmin) }
    val userId = UUID.fromString(user.id)
    if (app.totp.requires(userId)) {
        val code = req.totpCode?.trim().orEmpty()
        if (code.isEmpty()) {
            runCatching { app.auth.signOut(session.accessToken) }
            throw ServiceException(401, "Введите код подтверждения из приложения-аутентификатора", "TOTP_REQUIRED")
        }
        if (!app.totp.verifyForLogin(userId, code)) {
            runCatching { app.auth.signOut(session.accessToken) }
            throw ServiceException(401, "Неверный код подтверждения", "TOTP_INVALID")
        }
    }
    app.users.touch(session.user.id)
    respond(AuthResponse(user = app.users.findById(session.user.id, session.user.id) ?: user, accessToken = session.accessToken, refreshToken = session.refreshToken, expiresIn = session.expiresIn, homeServerId = app.homeServerId))
}

private suspend fun ApplicationCall.handleQrStart(app: ConvertApp) {
    val start = app.qrLogin.start()
    respond(buildJsonObject {
        put("id", start.id)
        put("secret", start.secret)
        put("payload", start.payload)
        put("expiresIn", start.expiresInSeconds)
        put("qrPngBase64", start.qrPngBase64)
    })
}

private suspend fun ApplicationCall.handleQrPoll(app: ConvertApp) {
    val id = parameters["id"]?.trim().orEmpty()
    val secret = request.queryParameters["secret"]?.trim().orEmpty()
    if (id.isEmpty() || secret.isEmpty()) throw ServiceException(400, "Некорректный QR-запрос", "QR_INVALID")
    when (val result = app.qrLogin.poll(id, secret)) {
        is QrLoginService.PollResult.Pending -> respond(buildJsonObject { put("status", "pending") })
        is QrLoginService.PollResult.Expired -> throw ServiceException(410, "QR-код истёк. Обновите код на странице входа.", "QR_EXPIRED")
        is QrLoginService.PollResult.Approved -> {
            val session = try {
                app.auth.createSessionForUser(result.userId)
            } catch (e: AuthException) {
                throw ServiceException(400, e.message ?: "QR-вход недоступен", "QR_UNAVAILABLE")
            }
            val user = app.db.tx { c -> app.users.findOrCreateForAuth(c, session.user.id, session.user.email, null, null, app.config.firstUserAdmin) }
            app.users.touch(session.user.id)
            respond(AuthResponse(user = app.users.findById(session.user.id, session.user.id) ?: user, accessToken = session.accessToken, refreshToken = session.refreshToken, expiresIn = session.expiresIn, homeServerId = app.homeServerId))
        }
    }
}

private suspend fun ApplicationCall.handleQrApprove(app: ConvertApp) {
    val p = auth(app)
    val req = receive<QrApproveRequest>()
    if (!app.qrLogin.approve(req.id.trim(), req.secret.trim(), p.id)) {
        throw ServiceException(400, "QR-код недействителен или истёк", "QR_INVALID")
    }
    respond(buildJsonObject { put("status", "approved") })
}

private suspend fun ApplicationCall.handleTotpStatus(app: ConvertApp) {
    val p = auth(app)
    respond(buildJsonObject { put("enabled", app.totp.isEnabled(p.id)) })
}

private suspend fun ApplicationCall.handleTotpSetup(app: ConvertApp) {
    val p = auth(app)
    val username = app.db.readOnly { c -> c.queryOne("select username from profiles where id = ?", p.id) { it.getString("username") } } ?: "user"
    val setup = app.totp.beginSetup(p.id, username)
    respond(buildJsonObject {
        put("secret", setup.secret)
        put("otpauthUri", setup.otpauthUri)
        put("qrPngBase64", setup.qrPngBase64)
    })
}

private suspend fun ApplicationCall.handleTotpConfirm(app: ConvertApp) {
    val p = auth(app)
    val req = receive<ConfirmTotpRequest>()
    if (!app.totp.confirm(p.id, req.code)) throw ServiceException(400, "Неверный код. Проверьте время на устройстве и попробуйте снова.", "TOTP_INVALID")
    respond(buildJsonObject { put("enabled", true) })
}

private suspend fun ApplicationCall.handleTotpDisable(app: ConvertApp) {
    val p = auth(app)
    val req = receive<DisableTotpRequest>()
    if (!app.totp.disable(p.id, req.code)) throw ServiceException(400, "Неверный код подтверждения", "TOTP_INVALID")
    respond(buildJsonObject { put("enabled", false) })
}

private suspend fun ApplicationCall.handleRefresh(app: ConvertApp) {
    val req = receive<RefreshRequest>()
    val token = req.token() ?: throw ServiceException(400, "Refresh token не предоставлен")
    val session = try { app.auth.refresh(token) } catch (e: AuthException) { throw ServiceException(401, "Сессия истекла, войдите снова", "REFRESH_FAILED") }
    val user = app.db.tx { c -> app.users.findOrCreateForAuth(c, session.user.id, session.user.email, null, null, app.config.firstUserAdmin) }
    respond(AuthResponse(user = user.copy(email = session.user.email.ifBlank { user.email }), accessToken = session.accessToken, refreshToken = session.refreshToken, expiresIn = session.expiresIn, homeServerId = app.homeServerId))
}

private suspend fun ApplicationCall.handleMe(app: ConvertApp) {
    val p = auth(app)
    app.users.touch(p.id)
    respond(buildJsonObject {
        put("user", appJson.encodeToJsonElement(UserDto.serializer(), app.users.findById(p.id, p.id)!!))
        put("homeServerId", app.homeServerId)
    })
}

private suspend fun ApplicationCall.handleLogout(app: ConvertApp) {
    val header = request.header(HttpHeaders.Authorization)
    val token = header?.takeIf { it.startsWith("Bearer ", true) }?.substringAfter(' ')?.trim()
    if (token != null) {
        val authUser = app.auth.getUser(token)
        runCatching { app.auth.signOut(token) }
        if (authUser != null) {
            app.db.tx { c -> c.exec("update profiles set last_seen_at = ? where id = ?", Instant.now().minusSeconds(600), authUser.id) }
        }
    }
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleActivity(app: ConvertApp) {
    val p = auth(app)
    app.users.touch(p.id)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleRecover(app: ConvertApp) {
    val req = receive<RecoverRequest>()
    val email = req.email.trim().lowercase()
    if (email.isBlank()) throw ServiceException(400, "Укажите email")
    app.auth.recover(email, "${app.config.publicUrl.trimEnd('/')}/reset-password")
    respond(buildJsonObject { put("success", true); put("message", "Если аккаунт существует, письмо со ссылкой отправлено") })
}

private suspend fun ApplicationCall.handleResetPassword(app: ConvertApp) {
    val req = receive<ResetPasswordRequest>()
    if (req.newPassword.length !in 8..128) throw ServiceException(400, "Пароль должен содержать от 8 до 128 символов")
    if (req.accessToken.isBlank()) throw ServiceException(400, "Отсутствует токен восстановления")
    try { app.auth.updatePassword(req.accessToken, req.newPassword) } catch (e: AuthException) { throw ServiceException(400, "Ссылка восстановления недействительна или истекла", "RESET_FAILED") }
    respond(OkResponse())
}

// Used by an already signed-in device to confirm the account password before enabling the encrypted
// cross-device E2EE key backup. The temporary auth session is revoked immediately.
private suspend fun ApplicationCall.handleVerifyPassword(app: ConvertApp) {
    val p = auth(app)
    val req = receive<VerifyPasswordRequest>()
    if (req.password.isBlank()) throw ServiceException(400, "Введите пароль", "PASSWORD_REQUIRED")
    val email = app.db.readOnly { c -> app.users.findRawById(p.id, c, includeEmail = true)?.email }.orEmpty()
    if (email.isBlank()) throw ServiceException(400, "Аккаунт не найден", "ACCOUNT_NOT_FOUND")
    val session = app.auth.signIn(email, req.password)
    runCatching { app.auth.signOut(session.accessToken) }
    respond(buildJsonObject { put("valid", true) })
}

private suspend fun ApplicationCall.handleChangePassword(app: ConvertApp) {
    val p = auth(app)
    val req = receive<ChangePasswordRequest>()
    if (req.newPassword.length !in 8..128) throw ServiceException(400, "Новый пароль должен содержать от 8 до 128 символов")
    val email = p.user.email ?: app.db.readOnly { c -> app.users.findRawById(p.id, c)?.email } ?: throw ServiceException(400, "Email не найден")
    try { app.auth.signIn(email, req.currentPassword) } catch (e: AuthException) { throw ServiceException(400, "Неверный текущий пароль", "INVALID_PASSWORD") }
    app.auth.adminUpdateUser(p.id, password = req.newPassword)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleChangeEmail(app: ConvertApp) {
    val p = auth(app)
    val req = receive<ChangeEmailRequest>()
    val email = req.newEmail.trim().lowercase()
    if (!Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$").matches(email)) throw ServiceException(400, "Некорректный email")
    val oldEmail = p.user.email ?: app.db.readOnly { c -> app.users.findRawById(p.id, c)?.email } ?: throw ServiceException(400, "Email не найден")
    try { app.auth.signIn(oldEmail, req.password) } catch (e: AuthException) { throw ServiceException(400, "Неверный пароль", "INVALID_PASSWORD") }
    app.db.tx { c -> if (c.queryOne("select 1 as x from profiles where lower(email) = lower(?) and id <> ?", email, p.id) { true } == true) throw ServiceException(409, "Email уже используется") }
    app.auth.adminUpdateUser(p.id, email = email)
    app.users.updateEmail(p.id, email)
    respond(buildJsonObject { put("user", appJson.encodeToJsonElement(UserDto.serializer(), app.users.findById(p.id, p.id)!!)) })
}

// ---------------------------------------------------------------------------
// Users, friends, social
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleSearchUsers(app: ConvertApp) {
    val p = auth(app)
    val q = request.queryParameters["q"]?.trim()?.take(64).orEmpty()
    if (q.length < 1) { respond(buildJsonObject { put("users", JsonArray(emptyList())) }); return }
    val localOnly = request.queryParameters["localOnly"]?.lowercase() in setOf("1", "true", "yes")
    val homeId = app.homeServerId
    val local = app.users.search(q, p.id).map {
        it.copy(
            homeServerId = homeId,
            serverName = app.config.meshName.takeIf { _ -> homeId != null },
            address = homeId?.let { id -> "@${it.username}@$id" },
            remote = false,
        )
    }
    val remote = if (localOnly || app.federation == null || app.mesh == null) emptyList() else coroutineScope {
        val ownId = app.mesh.identity.serverId
        val peers = app.mesh.store.list().map { it.record }.filter {
            it.serverId != ownId && it.verify() && app.mesh.isTrusted(it)
        }
        peers.map { record ->
            async {
                app.federation!!.searchUsersOn(record, q).mapNotNull { u ->
                    // Never duplicate a user already returned by this node.
                    if (local.any { it.id == u.id }) null else UserDto(
                        id = u.id,
                        username = u.username,
                        displayName = u.displayName,
                        avatarUrl = u.avatarUrl,
                        status = u.status,
                        createdAt = "",
                        privacyProfile = u.privacyProfile,
                        homeServerId = record.serverId,
                        serverName = record.name,
                        address = "@${u.username}@${record.serverId}",
                        remote = true,
                    )
                }
            }
        }.awaitAll().flatten().distinctBy { it.address ?: it.id }
    }
    // Local matches first, then peers in directory order; cap total results.
    val combined = (local + remote).take(60)
    respond(buildJsonObject { put("users", appJson.encodeToJsonElement(combined)) })
}

private suspend fun ApplicationCall.handleGetUser(app: ConvertApp) {
    val p = auth(app)
    val id = parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: throw ServiceException(400, "Некорректный идентификатор")
    if (id != p.id && app.users.isBlocked(p.id, id)) throw ServiceException(403, "Пользователь недоступен")
    val found = app.users.findById(id, p.id) ?: throw ServiceException(404, "Пользователь не найден")
    respond(buildJsonObject { put("user", appJson.encodeToJsonElement(UserDto.serializer(), found)) })
}

private suspend fun ApplicationCall.handleUpdateProfile(app: ConvertApp) {
    val p = auth(app)
    val req = receive<UpdateProfileRequest>()
    val updated = app.users.updateProfile(p.id, req.displayName, req.statusText, req.avatarUrl, req.privacyLastSeen, req.privacyReadReceipts, req.privacyProfile, req.settings)
    respond(buildJsonObject { put("user", appJson.encodeToJsonElement(UserDto.serializer(), updated)) })
}

private suspend fun ApplicationCall.handleBlocked(app: ConvertApp) {
    val p = auth(app)
    respond(buildJsonObject { put("users", appJson.encodeToJsonElement(app.users.blockedUsers(p.id))) })
}

private suspend fun ApplicationCall.handleFriends(app: ConvertApp) {
    val p = auth(app)
    val local = app.users.friends(p.id)
    val remote = app.federatedChat?.federatedFriends(p.id).orEmpty()
    respond(buildJsonObject { put("friends", appJson.encodeToJsonElement(local + remote)) })
}

private suspend fun ApplicationCall.handleRemoveFriend(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    app.users.removeFriend(p.id, id)
    app.federatedChat?.removeFederatedFriend(p.id, id)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleBlock(app: ConvertApp, block: Boolean) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    if (block) app.users.block(p.id, id) else app.users.unblock(p.id, id)
    app.emitToUser(p.id, "user.blocked", buildJsonObject { put("userId", id.toString()); put("blocked", block) })
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleIncomingRequests(app: ConvertApp) {
    val p = auth(app)
    val local = app.users.incomingRequests(p.id)
    val remote = app.federatedChat?.federatedIncomingRequests(p.id).orEmpty()
    respond(buildJsonObject { put("requests", appJson.encodeToJsonElement(local + remote)) })
}

private suspend fun ApplicationCall.handleSendFriendRequest(app: ConvertApp) {
    val p = auth(app)
    val target = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    val req = runCatching { receive<FriendRequestBody>() }.getOrDefault(FriendRequestBody())
    val federated = app.federatedChat
    val key = if (federated != null) {
        federated.sendFriendRequest(p.user, target, req.address)
    } else {
        app.users.sendFriendRequest(p.id, target)
    }
    // A local target gets the notification immediately; a remote target gets it when the envelope arrives.
    if (app.users.findById(target, null) != null) {
        app.emitToUsers(listOf(target), "notification.created", buildJsonObject { put("type", "friend_request"); put("requestKey", key) })
    }
    respond(buildJsonObject { put("success", true); put("requestKey", key) })
}

private suspend fun ApplicationCall.handleFriendRequestDecision(app: ConvertApp, accept: Boolean) {
    val p = auth(app)
    val requester = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    val localIncoming = app.users.incomingRequests(p.id).any { it.id == requester.toString() }
    val handled: Boolean
    if (localIncoming) {
        if (accept) app.users.acceptFriendRequest(p.id, requester) else app.users.rejectFriendRequest(p.id, requester)
        handled = true
    } else {
        handled = app.federatedChat?.respondToFriendRequest(p.id, requester, accept) ?: false
    }
    if (!handled) throw ServiceException(404, "Заявка не найдена")
    if (accept) runCatching { app.achievements.sync(p.id); app.achievements.sync(requester, touchActivity = false) }
    app.emitToUsers(listOf(requester, p.id), if (accept) "friend.accepted" else "friend.rejected", buildJsonObject { put("userId", p.id.toString()); put("otherId", requester.toString()) })
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleListDevices(app: ConvertApp) {
    val p = auth(app)
    respond(buildJsonObject { put("devices", appJson.encodeToJsonElement(app.notifications.listDevices(p.id))) })
}

private suspend fun ApplicationCall.handleDeleteDevice(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано устройство"))
    app.notifications.deleteDevice(p.id, id)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleRegisterDevice(app: ConvertApp) {
    val p = auth(app)
    app.notifications.registerDevice(p.id, receive<DeviceRequest>())
    respond(OkResponse())
}

// ---------------------------------------------------------------------------
// Notifications
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleNotifications(app: ConvertApp) {
    val p = auth(app)
    respond(buildJsonObject { put("notifications", appJson.encodeToJsonElement(app.notifications.list(p.id))); put("unread", app.notifications.unreadCount(p.id)) })
}

private suspend fun ApplicationCall.handleNotificationRead(app: ConvertApp) {
    val p = auth(app)
    app.notifications.markRead(p.id, UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано уведомление")))
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleNotificationsReadAll(app: ConvertApp) {
    val p = auth(app)
    app.notifications.markAllRead(p.id)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleNotificationDelete(app: ConvertApp) {
    val p = auth(app)
    app.notifications.delete(p.id, UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано уведомление")))
    respond(OkResponse())
}

// ---------------------------------------------------------------------------
// Files and avatars
// ---------------------------------------------------------------------------

private val allowedMimePrefixes = listOf("image/", "video/", "audio/")
private val allowedExactMimes = setOf(
    "application/pdf", "text/plain", "application/zip", "application/x-7z-compressed", "application/octet-stream",
    "application/msword", "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/vnd.openxmlformats-officedocument.presentationml.presentation",
)
private val forbiddenImageMimes = setOf("image/svg+xml", "image/svg")

private fun isAllowedMime(mime: String, imageOnly: Boolean = false): Boolean {
    val m = mime.substringBefore(';').trim().lowercase()
    if (m in forbiddenImageMimes) return false
    if (imageOnly) return m in setOf("image/jpeg", "image/png", "image/gif", "image/webp")
    return m in allowedExactMimes || allowedMimePrefixes.any { m.startsWith(it) }
}

private suspend fun ApplicationCall.receiveSingleFile(maxBytes: Long): Triple<String, String, ByteArray> {
    val declared = request.header(HttpHeaders.ContentLength)?.toLongOrNull()
    if (declared != null && declared > maxBytes + 1024 * 1024) throw ServiceException(413, "Файл слишком большой", "FILE_TOO_LARGE")
    var fileName = "file"
    var contentType = "application/octet-stream"
    var bytes: ByteArray? = null
    receiveMultipart().forEachPart { part ->
        if (part is PartData.FileItem && bytes == null) {
            fileName = part.originalFileName?.substringAfterLast('/')?.substringAfterLast('\\')?.take(200)?.ifBlank { "file" } ?: "file"
            contentType = part.contentType?.toString()?.substringBefore(';')?.trim()?.lowercase() ?: "application/octet-stream"
            bytes = part.provider().toByteArray()
            if (bytes!!.size > maxBytes) throw ServiceException(413, "Файл слишком большой", "FILE_TOO_LARGE")
        }
        part.dispose()
    }
    val data = bytes ?: throw ServiceException(400, "Файл не передан", "NO_FILE")
    if (data.isEmpty()) throw ServiceException(400, "Файл пуст", "EMPTY_FILE")
    return Triple(fileName, contentType, data)
}

private suspend fun ApplicationCall.handleAvatarUpload(app: ConvertApp) {
    val p = auth(app)
    val (fileName, contentType, bytes) = receiveSingleFile(5L * 1024 * 1024)
    if (!isAllowedMime(contentType, imageOnly = true)) throw ServiceException(415, "Аватар должен быть JPEG, PNG, GIF или WebP", "UNSUPPORTED_MEDIA_TYPE")
    val stored = try { app.storage.upload(p.id, fileName, contentType, bytes) } catch (e: Exception) { backendLog.error("Avatar upload failed", e); throw ServiceException(502, "Не удалось сохранить файл", "STORAGE_ERROR") }
    val reference = app.signer.reference(stored.bucket, stored.path)
    val old = app.db.readOnly { c -> c.queryOne("select avatar_url from profiles where id = ?", p.id) { it.getString("avatar_url") } }
    if (old?.startsWith("media://") == true) {
        val rem = old.removePrefix("media://"); runCatching { app.storage.delete(rem.substringBefore('/'), rem.substringAfter('/')) }
    }
    val updated = app.users.updateAvatar(p.id, reference)
    app.hub.broadcastAll("user.updated", jsonPayload(updated))
    respond(buildJsonObject {
        put("user", appJson.encodeToJsonElement(UserDto.serializer(), updated))
        put("avatarUrl", updated.avatarUrl)
    })
}

private suspend fun ApplicationCall.handleFileUpload(app: ConvertApp) {
    val p = auth(app)
    val (fileName, contentType, bytes) = receiveSingleFile(app.config.maxUploadBytes)
    if (!isAllowedMime(contentType)) throw ServiceException(415, "Недопустимый тип файла", "UNSUPPORTED_MEDIA_TYPE")
    val stored = try { app.storage.upload(p.id, fileName, contentType, bytes) } catch (e: Exception) { backendLog.error("File upload failed", e); throw ServiceException(502, "Не удалось сохранить файл", "STORAGE_ERROR") }
    val id = app.db.tx { c ->
        c.queryOne(
            "insert into message_attachments (uploader_id, bucket, object_path, file_name, content_type, size_bytes) values (?, ?, ?, ?, ?, ?) returning id",
            p.id, stored.bucket, stored.path, fileName, contentType, bytes.size.toLong(),
        ) { it.uuid("id") }!!
    }
    val dto = AttachmentDto(id.toString(), fileName, contentType, bytes.size.toLong(), app.signer.url(stored.bucket, stored.path))
    respond(HttpStatusCode.Created, buildJsonObject {
        put("id", dto.id); put("url", dto.url); put("path", stored.path); put("fileName", dto.fileName); put("contentType", dto.contentType); put("sizeBytes", dto.sizeBytes)
        put("attachment", appJson.encodeToJsonElement(dto))
    })
}

private suspend fun ApplicationCall.handleGetFile(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан файл"))
    val row = app.db.readOnly { c ->
        c.queryOne(
            """select a.id, a.uploader_id, a.bucket, a.object_path, a.file_name, a.content_type, a.size_bytes, m.conversation_id
               from message_attachments a left join messages m on m.id = a.message_id where a.id = ?""",
            id,
        ) { rs ->
            listOf(rs.uuid("uploader_id"), rs.getString("bucket"), rs.getString("object_path"), rs.getString("file_name"), rs.getString("content_type"), rs.getLong("size_bytes"), rs.getObject("conversation_id") as? UUID)
        }
    } ?: throw ServiceException(404, "Файл не найден")
    val uploader = row[0] as UUID
    val conversationId = row[6] as? UUID
    val allowed = uploader == p.id || (conversationId != null && app.db.readOnly { c -> app.messages.membership(c, conversationId, p.id) } != null)
    if (!allowed) throw ServiceException(403, "Нет доступа к файлу")
    val dto = AttachmentDto(id.toString(), row[3] as String, row[4] as String, row[5] as Long, app.signer.url(row[1] as String, row[2] as String))
    respond(dto)
}

// ---------------------------------------------------------------------------
// Conversations and messages
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleConversations(app: ConvertApp) {
    val p = auth(app)
    val typeFilter = request.queryParameters["type"]?.takeIf { it.isNotBlank() }
    val local = app.conversations.list(p.id, typeFilter)
    val federated = if (typeFilter == null || typeFilter == "direct") app.federatedChat?.list(p.id).orEmpty() else emptyList()
    val merged = (local + federated).sortedByDescending { it.lastMessageAt ?: it.updatedAt }
    respond(buildJsonObject { put("conversations", appJson.encodeToJsonElement(merged)) })
}

private suspend fun ApplicationCall.handleConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val fed = app.federatedChat?.get(id, p.id)
    if (fed != null) {
        respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(fed)) })
        return
    }
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(app.conversations.get(id, p.id))) })
}

private suspend fun ApplicationCall.handleCreateFederatedConversation(app: ConvertApp) {
    val p = auth(app)
    val req = receive<FederatedStartRequest>()
    val service = app.federatedChat ?: throw ServiceException(404, "Федерация отключена", "FEDERATION_DISABLED")
    val created = if (req.type.equals("group", ignoreCase = true)) service.startGroup(p.user, req) else service.startConversation(p.user, req.address)
    app.emitToUser(p.id, "conversation.created", jsonPayload(created), created.id)
    respond(HttpStatusCode.Created, buildJsonObject { put("conversation", appJson.encodeToJsonElement(created)); put("room", appJson.encodeToJsonElement(created)) })
}

private suspend fun ApplicationCall.handleCreateConversation(app: ConvertApp) {
    val p = auth(app)
    val req = receive<CreateConversationRequest>()
    val created = app.conversations.create(p.id, req)
    runCatching { app.achievements.sync(p.id) }
    app.emitToUsers(created.memberIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }, "conversation.created", jsonPayload(created), created.id)
    respond(HttpStatusCode.Created, buildJsonObject { put("conversation", appJson.encodeToJsonElement(created)); put("room", appJson.encodeToJsonElement(created)) })
}

private suspend fun ApplicationCall.handleFavorites(app: ConvertApp) {
    val p = auth(app)
    val conv = app.conversations.favorites(p.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(conv)); put("room", appJson.encodeToJsonElement(conv)) })
}

private suspend fun ApplicationCall.handleUpdateConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<UpdateConversationRequest>()
    val fed = app.federatedChat?.get(id, p.id)
    if (fed != null) {
        if (fed.type != "group") throw ServiceException(400, "Личный федеративный чат нельзя переименовать")
        val updated = app.federatedChat!!.updateGroup(p.user, id, req)
        app.emitToUser(p.id, "conversation.updated", jsonPayload(updated), updated.id)
        respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(updated)) })
        return
    }
    val updated = app.conversations.update(id, p.id, req)
    app.emitToUsers(updated.memberIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }, "conversation.updated", jsonPayload(updated), updated.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(updated)) })
}

private suspend fun ApplicationCall.handleDeleteConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    if (app.federatedChat?.get(id, p.id) != null) {
        app.federatedChat.delete(p.id, id)
        app.emitToUser(p.id, "conversation.deleted", buildJsonObject { put("conversationId", id.toString()) }, id.toString())
        respond(OkResponse())
        return
    }
    val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }
    app.conversations.delete(id, p)
    app.emitToUsers(memberIds, "conversation.deleted", buildJsonObject { put("conversationId", id.toString()) }, id.toString())
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleClearConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val count = app.messages.clearConversation(id, p)
    app.emitToUsers(app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }, "messages.cleared", buildJsonObject { put("conversationId", id.toString()); put("count", count) }, id.toString())
    respond(buildJsonObject { put("success", true); put("deleted", count) })
}

private suspend fun ApplicationCall.handleJoinConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val conv = app.conversations.join(id, p.id)
    app.emitToUsers(conv.memberIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }, "conversation.updated", jsonPayload(conv), conv.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(conv)); put("room", appJson.encodeToJsonElement(conv)) })
}

private suspend fun ApplicationCall.handleLeaveConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val before = app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }
    app.conversations.leave(id, p.id)
    app.emitToUsers(before, "conversation.left", buildJsonObject { put("conversationId", id.toString()); put("userId", p.id.toString()) }, id.toString())
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleAddMembers(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<AddMembersRequest>()
    val fed = app.federatedChat?.get(id, p.id)
    if (fed != null) {
        if (fed.type != "group") throw ServiceException(400, "Нельзя добавлять участников в личный чат")
        val conv = app.federatedChat!!.addMembers(p.user, id, req)
        app.emitToUser(p.id, "conversation.updated", jsonPayload(conv), conv.id)
        respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(conv)) })
        return
    }
    val conv = app.conversations.addMembers(id, p.id, req)
    runCatching { app.achievements.sync(p.id) }
    app.emitToUsers(conv.memberIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }, "conversation.updated", jsonPayload(conv), conv.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(conv)) })
}

private suspend fun ApplicationCall.handleRemoveMember(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val rawTarget = parameters["userId"] ?: throw ServiceException(400, "Не указан участник")
    val fed = app.federatedChat?.get(id, p.id)
    if (fed != null) {
        if (fed.type != "group") throw ServiceException(400, "Нельзя удалить участника из личного чата")
        val targetUuid = runCatching { UUID.fromString(rawTarget).toString() }.getOrElse { rawTarget }
        val updated = app.federatedChat!!.removeMember(p.user, id, targetUuid)
        if (updated != null) app.emitToUser(p.id, "conversation.updated", jsonPayload(updated), updated.id)
        else app.emitToUser(p.id, "conversation.deleted", buildJsonObject { put("conversationId", id.toString()) }, id.toString())
        respond(OkResponse())
        return
    }
    val target = UUID.fromString(rawTarget)
    val before = app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }
    app.conversations.removeMember(id, p.id, target)
    app.emitToUsers(before, "conversation.member_removed", buildJsonObject { put("conversationId", id.toString()); put("userId", target.toString()) }, id.toString())
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleChangeMemberRole(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val rawTarget = parameters["userId"] ?: throw ServiceException(400, "Не указан участник")
    val req = receive<UpdateMemberRequest>()
    if (app.federatedChat?.get(id, p.id) != null) {
        val updated = app.federatedChat!!.changeMemberRole(p.user, id, rawTarget, req.role)
        app.emitToUser(p.id, "conversation.updated", jsonPayload(updated), updated.id)
        respond(OkResponse())
        return
    }
    val target = UUID.fromString(rawTarget)
    app.conversations.changeMemberRole(id, p.id, target, req.role)
    app.emitToUsers(app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }, "conversation.updated", buildJsonObject { put("conversationId", id.toString()) }, id.toString())
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleRead(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = runCatching { receive<ReadRequest>() }.getOrElse { ReadRequest() }
    val messageId = req.messageId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    val fed = app.federatedChat
    if (fed != null && fed.get(id, p.id) != null) {
        fed.markRead(p.id, id)
        respond(buildJsonObject { put("success", true); put("unread", 0) })
        return
    }
    val unread = app.messages.markRead(id, p.id, messageId)
    val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }
    app.emitToUsers(memberIds, "message.read", buildJsonObject {
        put("conversationId", id.toString()); put("userId", p.id.toString()); req.messageId?.let { put("messageId", it) }
    }, id.toString())
    respond(buildJsonObject { put("success", true); put("unreadCount", unread) })
}

private suspend fun ApplicationCall.handleMuteConversation(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<MuteConversationRequest>()
    app.conversations.setMuted(id, p.id, req.muted)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleConversationPrefs(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val updated = app.conversations.updatePrefs(id, p.id, receive())
    app.emitToUsers(listOf(p.id), "conversation.updated", jsonPayload(updated), updated.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(updated)) })
}

private suspend fun ApplicationCall.handlePins(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    respond(buildJsonObject { put("messages", appJson.encodeToJsonElement(app.conversations.pinned(id, p.id))) })
}

private suspend fun ApplicationCall.handlePin(app: ConvertApp, pin: Boolean) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val conv = if (pin) {
        val req = receive<PinRequest>()
        app.conversations.pin(id, p.id, UUID.fromString(req.messageId), p.canPin)
    } else {
        val messageId = parameters["messageId"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        app.conversations.unpin(id, p.id, messageId, p.canPin)
    }
    runCatching { app.achievements.sync(p.id) }
    app.emitToUsers(conv.memberIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }, "conversation.updated", jsonPayload(conv), conv.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(conv)); put("room", appJson.encodeToJsonElement(conv)) })
}

private suspend fun ApplicationCall.handleListMessages(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val limit = request.queryParameters["limit"]?.toIntOrNull() ?: 50
    val before = request.queryParameters["before"]?.takeIf { it.isNotBlank() }?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    val fed = app.federatedChat
    if (fed != null && fed.get(id, p.id) != null) {
        val page = fed.messages(p.id, id, before, limit)
        respond(buildJsonObject {
            put("messages", appJson.encodeToJsonElement(page.messages)); put("hasMore", page.hasMore); page.nextBefore?.let { put("nextBefore", it) }
        })
        return
    }
    val page = app.messages.list(id, p.id, before, limit)
    respond(buildJsonObject {
        put("messages", appJson.encodeToJsonElement(page.messages)); put("hasMore", page.hasMore); page.nextBefore?.let { put("nextBefore", it) }
    })
}

private suspend fun ApplicationCall.handleSendMessage(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<SendMessageRequest>()
    val clientId = req.clientId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ServiceException(400, "clientId обязателен (UUID)")
    val fed = app.federatedChat
    if (fed != null && fed.get(id, p.id) != null) {
        val message = fed.sendMessage(p.user, id, req)
        app.emitToUser(p.id, "message.created", jsonPayload(message), id.toString())
        respond(HttpStatusCode.Created, message)
        return
    }
    app.botFeatures.requireCaptchaSolved(id, p.id)
    val message = app.messages.send(
        conversationId = id, senderId = p.id, clientId = clientId, rawContent = req.content, type = req.type,
        replyToId = req.replyToId?.let { runCatching { UUID.fromString(it) }.getOrNull() },
        attachmentIds = req.attachmentIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }, metadata = req.metadata,
    )
    runCatching { app.achievements.sync(p.id) }
    val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }
    app.emitToUsers(memberIds, "message.created", jsonPayload(message), id.toString())
    // Native push for offline devices; message content is never included when the message is encrypted
    // (client envelope JSON) - only a generic preview is sent.
    if (app.push.fcmEnabled || app.push.apnsEnabled) {
        val preview = if (message.content.startsWith("{") && message.content.contains("convert.e2ee.")) {
            "Новое зашифрованное сообщение"
        } else when (message.type) {
            "image" -> "Изображение"
            "video" -> "Видео"
            "voice", "audio" -> "Голосовое сообщение"
            "video_note" -> "Видеосообщение"
            "file" -> "Файл"
            "poll" -> "Опрос"
            else -> message.content.take(120)
        }
        val senderName = p.user.displayName ?: p.user.username
        for (recipient in memberIds.filter { it != p.id }) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching {
                    app.push.send(
                        recipient, senderName, preview,
                        mapOf("conversationId" to id.toString(), "messageId" to message.id, "type" to "message"),
                    )
                }
            }
        }
    }
    respond(HttpStatusCode.Created, message)
}

private suspend fun ApplicationCall.handleEditMessage(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано сообщение"))
    val message = app.messages.edit(id, p.id, receive<EditMessageRequest>().content)
    val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, UUID.fromString(message.conversationId)) }
    app.emitToUsers(memberIds, "message.updated", jsonPayload(message), message.conversationId)
    respond(message)
}

private suspend fun ApplicationCall.handleDeleteMessage(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано сообщение"))
    val convId = app.db.readOnly { c -> c.queryOne("select conversation_id from messages where id = ?", id) { it.uuid("conversation_id") } }
    app.messages.delete(id, p)
    runCatching { app.achievements.sync(p.id) }
    if (convId != null) {
        val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, convId) }
        app.emitToUsers(memberIds, "message.deleted", buildJsonObject { put("id", id.toString()); put("conversationId", convId.toString()) }, convId.toString())
    }
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleReaction(app: ConvertApp, add: Boolean) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано сообщение"))
    val emoji = if (add) receive<ReactionRequest>().emoji else java.net.URLDecoder.decode(parameters["emoji"] ?: "", Charsets.UTF_8)
    // Ordinary messages live in `messages`; federated chat copies live in `federated_messages`.
    val localConvId = app.db.readOnly { c -> c.queryOne("select conversation_id from messages where id = ?", id) { it.uuid("conversation_id") } }
    if (localConvId != null) {
        if (add) app.messages.addReaction(id, p.id, emoji) else app.messages.removeReaction(id, p.id, emoji)
        val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, localConvId) }
        app.emitToUsers(memberIds, "message.reaction", buildJsonObject {
            put("messageId", id.toString()); put("conversationId", localConvId.toString()); put("emoji", emoji); put("userId", p.id.toString()); put("added", add)
        }, localConvId.toString())
    } else {
        val federated = app.federatedChat ?: throw ServiceException(404, "Сообщение не найдено", "MESSAGE_NOT_FOUND")
        val outcome = federated.toggleReaction(p.id, id, p.id, emoji, add)
            ?: throw ServiceException(404, "Сообщение не найдено", "MESSAGE_NOT_FOUND")
        for ((convId, ownerId) in outcome.projections) {
            app.emitToUser(ownerId, "message.reaction", buildJsonObject {
                put("messageId", id.toString()); put("conversationId", convId.toString()); put("emoji", emoji); put("userId", p.id.toString()); put("added", add)
            }, convId.toString())
        }
    }
    runCatching { app.achievements.sync(p.id) }
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleSearchMessages(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val q = request.queryParameters["q"].orEmpty()
    respond(buildJsonObject { put("messages", appJson.encodeToJsonElement(app.messages.search(id, p.id, q))) })
}

private suspend fun ApplicationCall.handleForward(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указано сообщение"))
    val req = receive<ForwardRequest>()
    val targets = req.conversationIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
    val created = app.messages.forward(id, p.id, targets)
    runCatching { app.achievements.sync(p.id) }
    created.groupBy { it.conversationId }.forEach { (convId, list) ->
        val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, UUID.fromString(convId)) }
        list.forEach { app.emitToUsers(memberIds, "message.created", jsonPayload(it), convId) }
    }
    respond(HttpStatusCode.Created, buildJsonObject { put("messages", appJson.encodeToJsonElement(created)) })
}

private suspend fun ApplicationCall.handleCreatePoll(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<CreatePollRequest>()
    val message = app.messages.createPoll(id, p.id, req.question, req.options, req.anonymous)
    runCatching { app.achievements.sync(p.id) }
    val memberIds = app.db.readOnly { c -> app.conversations.activeMemberIds(c, id) }
    app.emitToUsers(memberIds, "message.created", jsonPayload(message), id.toString())
    respond(HttpStatusCode.Created, message)
}

private suspend fun ApplicationCall.handleGetPoll(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан опрос"))
    val convId = app.db.readOnly { c ->
        val cid = c.queryOne("select conversation_id from polls p join messages m on m.id = p.message_id where p.message_id = ?", id) { it.uuid("conversation_id") }
            ?: throw ServiceException(404, "Опрос не найден")
        app.messages.requireAccess(c, cid, p.id)
        cid
    }
    val poll = app.db.readOnly { c -> app.messages.loadPoll(c, id, p.id) } ?: throw ServiceException(404, "Опрос не найден")
    respond(buildJsonObject { put("poll", appJson.encodeToJsonElement(poll)) })
}

private suspend fun ApplicationCall.handleVote(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан опрос"))
    val poll = app.messages.votePoll(id, p.id, receive<VoteRequest>().optionIndex)
    respond(buildJsonObject { put("poll", appJson.encodeToJsonElement(poll)) })
}

// ---------------------------------------------------------------------------
// Achievements
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleAchievements(app: ConvertApp) {
    val p = auth(app)
    val data = runCatching { app.achievements.sync(p.id, touchActivity = true) }.getOrElse { app.achievements.get(p.id) }
    respond(buildJsonObject {
        put("userId", p.id.toString())
        put("achievements", appJson.encodeToJsonElement(data))
        put("lastUpdated", Instant.now().toString())
    })
}

private suspend fun ApplicationCall.handleUserAchievements(app: ConvertApp) {
    val p = auth(app)
    val target = runCatching { UUID.fromString(parameters["id"]) }.getOrNull() ?: throw ServiceException(400, "Не указан пользователь")
    val data = runCatching { app.achievements.sync(target, touchActivity = target == p.id) }.getOrElse { app.achievements.get(target) }
    respond(buildJsonObject {
        put("userId", target.toString())
        put("achievements", appJson.encodeToJsonElement(data))
        put("lastUpdated", Instant.now().toString())
    })
}

private suspend fun ApplicationCall.handleAchievementProgress(app: ConvertApp) {
    val p = auth(app)
    val req = receive<AchievementProgressRequest>()
    val dto = app.achievements.progress(p.id, req.achievementId, req.increment)
    respond(buildJsonObject { put("achievement", appJson.encodeToJsonElement(dto)) })
}

private suspend fun ApplicationCall.handleAchievementUnlock(app: ConvertApp) {
    val p = auth(app)
    val achievementId = receive<AchievementUnlockRequest>().achievementId
    val wasUnlocked = app.achievements.get(p.id)[achievementId]?.isUnlocked == true
    val dto = app.achievements.unlock(p.id, achievementId)
    respond(buildJsonObject { put("achievement", appJson.encodeToJsonElement(dto)); put("newUnlock", !wasUnlocked) })
}

private suspend fun ApplicationCall.handleAchievementStats(app: ConvertApp) {
    val p = auth(app)
    respond(app.achievements.stats(p.id))
}

private suspend fun ApplicationCall.handleAchievementActivity(app: ConvertApp) {
    val p = auth(app)
    respond(app.achievements.activity(p.id))
}

// ---------------------------------------------------------------------------
// Calls
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleIncomingCalls(app: ConvertApp) {
    val p = auth(app)
    app.calls.expireStale().forEach { stale ->
        val recipients = stale.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
        app.emitToUsers(recipients, "call.ended", jsonPayload(stale.copy(livekitUrl = app.config.livekitUrl)), stale.conversationId)
    }
    val list = app.calls.incoming(p.id).map { it.copy(livekitUrl = app.config.livekitUrl) }
    respond(buildJsonObject { put("calls", appJson.encodeToJsonElement(list)) })
}

private suspend fun ApplicationCall.handleCallHistory(app: ConvertApp) {
    val p = auth(app)
    val convParam = request.queryParameters["conversationId"]
    val list = if (convParam != null) {
        val convId = runCatching { UUID.fromString(convParam) }.getOrNull() ?: throw ServiceException(400, "Не указан чат")
        app.calls.history(convId, p.id)
    } else {
        app.calls.historyForUser(p.id)
    }.map { it.copy(livekitUrl = app.config.livekitUrl) }
    respond(buildJsonObject { put("calls", appJson.encodeToJsonElement(list)) })
}

private suspend fun ApplicationCall.handleStartCall(app: ConvertApp) {
    val p = auth(app)
    val convId = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = runCatching { receive<StartCallRequest>() }.getOrElse { StartCallRequest() }
    val started = app.calls.start(convId, p.id, req.kind)
    started.replaced?.let { old ->
        val oldRecipients = old.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
        app.emitToUsers(oldRecipients, "call.ended", jsonPayload(old.copy(livekitUrl = app.config.livekitUrl)), convId.toString())
    }
    val call = started.call.copy(livekitUrl = app.config.livekitUrl)
    val invited = call.participants.filter { it.userId != p.id.toString() && it.state == "invited" }.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
    app.emitToUsers(invited, "call.incoming", jsonPayload(call), convId.toString())
    if (app.push.fcmEnabled || app.push.apnsEnabled) {
        val callerName = p.user.displayName ?: p.user.username
        for (recipient in invited) {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                runCatching {
                    app.push.send(
                        recipient,
                        if (call.kind == "video") "Входящий видеозвонок" else "Входящий звонок",
                        callerName,
                        mapOf("type" to "call", "callId" to call.id, "conversationId" to convId.toString(), "kind" to call.kind),
                    )
                }
            }
        }
    }
    val token = tokenFor(app, call, p)
    respond(HttpStatusCode.Created, buildJsonObject {
        put("call", appJson.encodeToJsonElement(call)); put("token", appJson.encodeToJsonElement(token))
    })
}

private fun tokenFor(app: ConvertApp, call: CallDto, p: Principal): CallTokenDto {
    val room = app.calls.roomName(UUID.fromString(call.id))
    return CallTokenDto(
        callId = call.id,
        token = app.livekit.createJoinToken(p.id, p.user.displayName ?: p.user.username, room),
        livekitUrl = app.config.livekitUrl,
        roomName = room,
    )
}

private suspend fun ApplicationCall.handleGetCall(app: ConvertApp) {
    val p = auth(app)
    val call = app.calls.get(UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок")), p.id).copy(livekitUrl = app.config.livekitUrl)
    respond(buildJsonObject { put("call", appJson.encodeToJsonElement(call)) })
}

private suspend fun ApplicationCall.handleAcceptCall(app: ConvertApp) {
    val p = auth(app)
    val call = app.calls.accept(UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок")), p.id).copy(livekitUrl = app.config.livekitUrl)
    val recipients = call.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
    app.emitToUsers(recipients, "call.accepted", jsonPayload(call), call.conversationId)
    respond(buildJsonObject { put("call", appJson.encodeToJsonElement(call)); put("token", appJson.encodeToJsonElement(app.calls.let { tokenFor(app, call, p) })) })
}

private suspend fun ApplicationCall.handleDeclineCall(app: ConvertApp) {
    val p = auth(app)
    val call = app.calls.decline(UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок")), p.id).copy(livekitUrl = app.config.livekitUrl)
    val recipients = call.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
    app.emitToUsers(recipients, if (call.status == "ended") "call.ended" else "call.declined", jsonPayload(call), call.conversationId)
    respond(buildJsonObject { put("call", appJson.encodeToJsonElement(call)) })
}

private suspend fun ApplicationCall.handleEndCall(app: ConvertApp) {
    val p = auth(app)
    val call = app.calls.end(UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок")), p.id).copy(livekitUrl = app.config.livekitUrl)
    val recipients = call.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
    app.emitToUsers(recipients, "call.ended", jsonPayload(call), call.conversationId)
    respond(buildJsonObject { put("call", appJson.encodeToJsonElement(call)) })
}

private suspend fun ApplicationCall.handleLeaveCall(app: ConvertApp) {
    val p = auth(app)
    val call = app.calls.markLeft(UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок")), p.id).copy(livekitUrl = app.config.livekitUrl)
    val recipients = call.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
    app.emitToUsers(recipients, if (call.status == "ended") "call.ended" else "call.participant_left", jsonPayload(call), call.conversationId)
    respond(buildJsonObject { put("call", appJson.encodeToJsonElement(call)) })
}

private suspend fun ApplicationCall.handlePutCallE2ee(app: ConvertApp) {
    val p = auth(app)
    val callId = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок"))
    val call = app.calls.get(callId, p.id)
    if (call.startedBy != p.id.toString()) throw ServiceException(403, "Публиковать ключи звонка может только инициатор", "CALL_KEY_PUBLISH_FORBIDDEN")
    val participantIds = call.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }.toSet()
    app.callE2ee.publish(callId, participantIds, receive<CallE2eeBody>())
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleGetCallE2ee(app: ConvertApp) {
    val p = auth(app)
    val callId = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок"))
    app.calls.get(callId, p.id)
    respond(CallE2eeResponse(callId.toString(), app.callE2ee.forUser(callId, p.id)))
}

private suspend fun ApplicationCall.handleCallToken(app: ConvertApp) {
    val p = auth(app)
    val callId = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан звонок"))
    val call = app.calls.canJoinMedia(callId, p.id).copy(livekitUrl = app.config.livekitUrl)
    val recipients = call.participants.mapNotNull { runCatching { UUID.fromString(it.userId) }.getOrNull() }
    app.emitToUsers(recipients, "call.updated", jsonPayload(call), call.conversationId)
    respond(tokenFor(app, call, p))
}

// ---------------------------------------------------------------------------
// Federation v1
// ---------------------------------------------------------------------------

private fun ApplicationCall.federationOrThrow(app: ConvertApp): FederationService =
    app.federation ?: throw ServiceException(404, "Федерация отключена", "FEDERATION_DISABLED")

private suspend fun ApplicationCall.handleFederationSend(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    val federation = federationOrThrow(app)
    val req = receive<FederationSendRequest>()
    val item = federation.enqueue(req.destinationServerId, req.kind, req.payload)
    respond(HttpStatusCode.Created, item)
}

private suspend fun ApplicationCall.handleFederationOutbox(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    respond(FederationOutboxResponse(federationOrThrow(app).outbox()))
}

private suspend fun ApplicationCall.handleFederationFlush(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    val processed = federationOrThrow(app).processOutboxOnce(force = true)
    respond(buildJsonObject { put("delivered", processed) })
}

private suspend fun ApplicationCall.handleResolveUser(app: ConvertApp) {
    auth(app)
    val federation = federationOrThrow(app)
    val address = request.queryParameters["address"] ?: throw ServiceException(400, "Укажите адрес пользователя", "ADDRESS_REQUIRED")
    respond(federation.resolveUserAddress(address))
}

private suspend fun ApplicationCall.handleFederationInbox(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    respond(FederationInboxResponse(federationOrThrow(app).inbox()))
}

// ---------------------------------------------------------------------------
// E2EE key directory
// ---------------------------------------------------------------------------

private fun ApplicationCall.deviceIdParam(): Int =
    parameters["deviceId"]?.toIntOrNull()?.takeIf { it in 1..1_000_000 } ?: throw ServiceException(400, "Некорректный идентификатор устройства", "INVALID_DEVICE_ID")

private suspend fun ApplicationCall.handleE2eeDevices(app: ConvertApp) {
    val p = auth(app)
    respond(buildJsonObject { put("devices", appJson.encodeToJsonElement(app.e2ee.listOwnDevices(p.id))) })
}

private suspend fun ApplicationCall.handleE2eeRegister(app: ConvertApp) {
    val p = auth(app)
    val deviceId = deviceIdParam()
    val device = app.e2ee.registerDevice(p.id, deviceId, receive<RegisterE2eeDeviceRequest>())
    respond(buildJsonObject { put("device", appJson.encodeToJsonElement(device)) })
}

private suspend fun ApplicationCall.handleE2eePrekeys(app: ConvertApp) {
    val p = auth(app)
    val deviceId = deviceIdParam()
    val device = app.e2ee.addPrekeys(p.id, deviceId, receive<E2eePrekeysRequest>().oneTimePrekeys)
    respond(buildJsonObject { put("device", appJson.encodeToJsonElement(device)) })
}

private suspend fun ApplicationCall.handleE2eeRevoke(app: ConvertApp) {
    val p = auth(app)
    val deviceId = deviceIdParam()
    app.e2ee.revokeDevice(p.id, deviceId)
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleE2eeBundles(app: ConvertApp) {
    val p = auth(app)
    val target = parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ServiceException(400, "Некорректный пользователь")
    // Local users are served directly. For a remote peer in a federated direct chat, transparently
    // proxy the signed bundle request to the peer's home node so clients can encrypt cross-node.
    val localProfile = app.users.findById(target, p.id)
    if (localProfile != null) {
        respond(app.e2ee.bundlesFor(target))
        return
    }
    val peerServerId = app.db.readOnly { c ->
        c.queryOne(
            "select home_server_id from federated_known_users where user_id = ? limit 1",
            target,
        ) { it.getString("home_server_id") }
            ?: c.queryOne(
                "select peer_server_id from federated_conversations where peer_user_id = ? and deleted_at is null limit 1",
                target.toString(),
            ) { it.getString("peer_server_id") }
    }
    val federation = app.federation
    val record = peerServerId?.let { app.mesh?.store?.get(it)?.record }
    if (federation == null || record == null || !record.verify() || app.mesh?.isTrusted(record) != true) {
        respond(chat.convert.backend.repo.E2eeBundlesResponse(target.toString(), emptyList()))
        return
    }
    respond(federation.fetchE2eeBundles(record, target.toString()))
}

private suspend fun ApplicationCall.handleE2eeHistory(app: ConvertApp) {
    auth(app)
    val target = parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: throw ServiceException(400, "Некорректный пользователь")
    respond(app.e2ee.historyFor(target))
}

private suspend fun ApplicationCall.handleE2eeBackupGet(app: ConvertApp) {
    val p = auth(app)
    respond(buildJsonObject { put("backup", app.e2ee.backup(p.id)?.let { appJson.encodeToJsonElement(it) } ?: JsonNull) })
}

private suspend fun ApplicationCall.handleE2eeBackupPut(app: ConvertApp) {
    val p = auth(app)
    val saved = app.e2ee.saveBackup(p.id, receive<E2eeBackupRequest>())
    respond(buildJsonObject { put("backup", appJson.encodeToJsonElement(saved)) })
}

private suspend fun ApplicationCall.handleE2eeBackupDelete(app: ConvertApp) {
    val p = auth(app)
    app.e2ee.deleteBackup(p.id)
    respond(OkResponse())
}

// ---------------------------------------------------------------------------
// Admin
// ---------------------------------------------------------------------------

private suspend fun ApplicationCall.handleAdminMesh(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    val mesh = app.mesh ?: throw ServiceException(404, "Convert Mesh отключён", "MESH_DISABLED")
    val node = mesh.node()
    val servers = mesh.store.list().map { entry ->
        val record = entry.record
        AdminMeshServer(
            serverId = record.serverId,
            name = record.name,
            baseUrl = record.baseUrl,
            region = record.region,
            status = entry.health?.status ?: "UNKNOWN",
            observedStatus = entry.observedStatus,
            fingerprint = record.fingerprint,
            latencyMs = entry.latencyMs,
            lastSeenAt = entry.lastSeenAt,
            lastError = entry.lastError,
            trusted = mesh.isTrusted(record),
            self = record.serverId == mesh.identity.serverId,
        )
    }.sortedWith(compareBy<AdminMeshServer> { if (it.self) 0 else 1 }.thenBy { it.name })
    val federation = app.federation
    val outbox = federation?.outbox(500).orEmpty()
    val inbox = federation?.inbox(500).orEmpty()
    respond(
        AdminMeshResponse(
            serverId = node.record.serverId,
            name = node.record.name,
            region = node.record.region,
            version = node.record.softwareVersion,
            fingerprint = node.record.fingerprint,
            publicKey = node.record.publicKey,
            status = node.health.status,
            maintenance = app.config.meshMaintenance,
            allowlist = app.config.meshAllowlist.toList().sorted(),
            trustAnchorsConfigured = app.config.meshTrustAnchors.size,
            servers = servers,
            outboxPending = outbox.count { !it.delivered },
            outboxDelivered = outbox.count { it.delivered },
            outboxFailed = outbox.count { !it.delivered && it.lastError != null },
            inboxCount = inbox.size,
        ),
    )
}

private suspend fun ApplicationCall.handleAdminMeshSync(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    val mesh = app.mesh ?: throw ServiceException(404, "Convert Mesh отключён", "MESH_DISABLED")
    mesh.syncOnce()
    app.federation?.processOutboxOnce(force = true)
    respond(buildJsonObject { put("success", true) })
}

private suspend fun ApplicationCall.handleAdminListUsers(app: ConvertApp) {
    auth(app).requireAdmin()
    respond(buildJsonObject { put("users", appJson.encodeToJsonElement(app.users.adminList())) })
}

private suspend fun ApplicationCall.handleSetRole(app: ConvertApp) {
    val p = auth(app)
    val target = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    val updated = app.users.setRole(p, target, receive<UpdateRoleRequest>().role)
    respond(buildJsonObject { put("user", appJson.encodeToJsonElement(app.users.findById(target, p.id)!!)) })
}

private suspend fun ApplicationCall.handleBan(app: ConvertApp, ban: Boolean) {
    val p = auth(app)
    val target = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    val req = runCatching { receive<BanRequest>() }.getOrElse { BanRequest() }
    val user = if (ban) app.users.ban(p, target, req.hours, req.reason) else app.users.unban(p, target)
    app.emitToUser(target, "user.updated", jsonPayload(user))
    respond(buildJsonObject { put("user", appJson.encodeToJsonElement(user)) })
}

private suspend fun ApplicationCall.handleMute(app: ConvertApp, mute: Boolean) {
    val p = auth(app)
    val target = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    val req = runCatching { receive<MuteRequest>() }.getOrElse { MuteRequest() }
    val user = if (mute) app.users.mute(p, target, req.hours) else app.users.unmute(p, target)
    app.emitToUser(target, "user.updated", jsonPayload(user))
    respond(buildJsonObject { put("user", appJson.encodeToJsonElement(user)) })
}

private suspend fun ApplicationCall.handleDeleteUser(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    val target = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан пользователь"))
    if (target == p.id) throw ServiceException(400, "Нельзя удалить собственный аккаунт")
    app.users.deleteProfile(target, p.id)
    runCatching { app.auth.adminDeleteUser(target) }
    respond(OkResponse())
}

private suspend fun ApplicationCall.handleClearMessages(app: ConvertApp) {
    val p = auth(app)
    p.requireAdmin()
    val req = runCatching { receive<ClearMessagesRequest>() }.getOrElse { ClearMessagesRequest() }
    if (!req.confirm) throw ServiceException(400, "Требуется confirm=true")
    val count = app.db.tx { c ->
        if (req.conversationId != null) {
            val cid = UUID.fromString(req.conversationId)
            c.exec("update messages set deleted_at = now(), deleted_by = ?, content = '' where conversation_id = ? and deleted_at is null", p.id, cid)
        } else {
            c.exec("update messages set deleted_at = now(), deleted_by = ?, content = '' where deleted_at is null", p.id)
        }
    }
    app.hub.broadcastAll("messages.cleared", buildJsonObject { put("count", count); req.conversationId?.let { put("conversationId", it) } })
    respond(buildJsonObject { put("success", true); put("deleted", count) })
}

// ---------------------------------------------------------------------------
// WebSocket realtime
// ---------------------------------------------------------------------------

private suspend fun DefaultWebSocketServerSession.handleWebSocket(app: ConvertApp) {
    val first = withTimeoutOrNull(10_000) { incoming.receive() } as? Frame.Text
    if (first == null) { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "auth required")); return }
    val authFrame = runCatching { appJson.parseToJsonElement(first.readText()).jsonObject }.getOrNull()
    val token = authFrame?.get("token")?.jsonPrimitive?.contentOrNull
    if (authFrame?.get("type")?.jsonPrimitive?.contentOrNull != "auth" || token.isNullOrBlank()) {
        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "auth required")); return
    }
    val authUser: AuthUser = app.auth.getUser(token) ?: run { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "invalid token")); return }
    val profile = app.users.findById(authUser.id, authUser.id) ?: run {
        app.db.tx { c -> app.users.findOrCreateForAuth(c, authUser.id, authUser.email, null, null, app.config.firstUserAdmin) }
        app.users.findById(authUser.id, authUser.id)
    } ?: run { close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "profile missing")); return }
    val uid = UUID.fromString(profile.id)
    val wasOnline = app.hub.isOnline(uid)
    val handle = app.hub.register(uid, this)
    app.users.touch(uid)
    try {
        send(Frame.Text(appJson.encodeToString(RealtimeEvent("hello", buildJsonObject {
            put("userId", profile.id.toString())
            put("online", appJson.encodeToJsonElement(app.hub.onlineUserIds().map { it.toString() }))
        }, null, Instant.now().toString()))))
        if (!wasOnline) {
            app.hub.broadcastAll("presence", buildJsonObject {
                put("userId", profile.id.toString()); put("online", true)
            })
        }
        for (frame in incoming) {
            if (frame !is Frame.Text) continue
            val obj = runCatching { appJson.parseToJsonElement(frame.readText()).jsonObject }.getOrNull() ?: continue
            when (obj["type"]?.jsonPrimitive?.contentOrNull) {
                "ping" -> send(Frame.Text("""{"type":"pong"}"""))
                "typing" -> {
                    val conversationId = obj["conversationId"]?.jsonPrimitive?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
                    val typing = obj["typing"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
                    val localMember = app.db.readOnly { c -> app.messages.membership(c, conversationId, uid) != null }
                    val recipients = if (localMember) {
                        app.db.readOnly { c -> app.conversations.activeMemberIds(c, conversationId) }.filter { it != uid }
                    } else {
                        app.federatedChat?.localTypingRecipients(conversationId, uid)
                    }
                    if (recipients != null) {
                        app.hub.broadcast(recipients, "typing", buildJsonObject {
                            put("conversationId", conversationId.toString()); put("userId", profile.id.toString())
                            put("username", profile.username); profile.displayName?.let { put("displayName", it) }
                            put("typing", typing)
                        }, conversationId.toString())
                    }
                }
                "presence" -> app.hub.broadcastAll("presence", buildJsonObject {
                    put("userId", profile.id.toString()); put("online", app.hub.isOnline(uid))
                })
                "call.signal" -> {
                    val callId = obj["callId"]?.jsonPrimitive?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
                    val to = obj["toUserId"]?.jsonPrimitive?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: continue
                    val data = obj["data"] as? JsonObject ?: continue
                    if (to == uid) continue
                    val convId = app.db.readOnly { c ->
                        val cid = c.queryOne("select conversation_id from call_sessions where id = ? and status in ('ringing','active')", callId) { it.uuid("conversation_id") } ?: return@readOnly null
                        val fromOk = c.queryOne("select 1 as x from call_participants where call_id = ? and user_id = ? and state in ('joined','invited')", callId, uid) { true } == true
                        val toOk = c.queryOne("select 1 as x from call_participants where call_id = ? and user_id = ?", callId, to) { true } == true
                        if (fromOk && toOk) cid else null
                    } ?: continue
                    app.hub.sendToUser(
                        to,
                        RealtimeEvent(
                            "call.signal",
                            buildJsonObject {
                                put("callId", callId.toString())
                                put("fromUserId", uid.toString())
                                put("data", data)
                            },
                            convId.toString(),
                            Instant.now().toString(),
                        ),
                    )
                }
            }
        }
    } finally {
        app.hub.unregister(uid, handle)
        runCatching { app.users.touch(uid) }
        if (!app.hub.isOnline(uid)) {
            runCatching { app.hub.broadcastAll("presence", buildJsonObject { put("userId", profile.id.toString()); put("online", false) }) }
        }
    }
}

// Caching wrapper for token -> user lookups, avoiding a GoTrue round trip on every API request.
class CachingAuthGateway(private val delegate: AuthGateway, private val ttlSeconds: Long = 30) : AuthGateway by delegate {
    private data class Entry(val user: AuthUser, val expiresAt: Long)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    override suspend fun getUser(accessToken: String): AuthUser? {
        val now = System.currentTimeMillis()
        cache[accessToken]?.let { if (it.expiresAt > now) return it.user else cache.remove(accessToken) }
        val user = delegate.getUser(accessToken) ?: return null
        cache[accessToken] = Entry(user, now + ttlSeconds * 1000)
        if (cache.size > 5000) cache.entries.removeIf { it.value.expiresAt <= now }
        return user
    }

    override suspend fun signOut(accessToken: String) {
        cache.remove(accessToken)
        delegate.signOut(accessToken)
    }
}

@Suppress("unused")
private fun unusedUuid(u: UUID) = u

private inline fun <reified T> jsonPayload(value: T): JsonObject = appJson.encodeToJsonElement(value).jsonObject

/** Parses a single "bytes=from-to" range. Returns null for an absent/unsupported header and an empty sentinel for an unsatisfiable range. */
private fun parseRangeHeader(header: String?, total: Long): Pair<Long, Long>? {
    if (header.isNullOrBlank()) return null
    val spec = header.removePrefix("bytes=").substringBefore(',').trim()
    if (!header.startsWith("bytes=") || spec.isEmpty() || total <= 0) return EMPTY_RANGE
    val dash = spec.indexOf('-')
    if (dash < 0) return EMPTY_RANGE
    val startRaw = spec.substring(0, dash).trim()
    val endRaw = spec.substring(dash + 1).trim()
    return try {
        if (startRaw.isEmpty()) {
            val suffix = endRaw.toLong()
            if (suffix <= 0) EMPTY_RANGE else (maxOf(0L, total - suffix)) to (total - 1)
        } else {
            val start = startRaw.toLong()
            if (start < 0 || start >= total) return EMPTY_RANGE
            val end = if (endRaw.isEmpty()) total - 1 else minOf(endRaw.toLong(), total - 1)
            if (end < start) EMPTY_RANGE else start to end
        }
    } catch (_: NumberFormatException) {
        EMPTY_RANGE
    }
}

/** Sentinel meaning "416 Range Not Satisfiable" (from > to). */
private val EMPTY_RANGE = 1L to 0L


private suspend fun botAudience(app: ConvertApp, conversationId: UUID): List<UUID> {
    val local = app.db.readOnly { c -> app.conversations.activeMemberIds(c, conversationId) }
    if (local.isNotEmpty()) return local
    val federatedOwner = app.db.readOnly { c ->
        c.queryOne("select owner_user_id from federated_conversations where id = ? and deleted_at is null", conversationId) { it.uuid("owner_user_id") }
    }
    return listOfNotNull(federatedOwner)
}

private suspend fun emitBotMessage(app: ConvertApp, conversationId: UUID, message: MessageDto) {
    app.emitToUsers(botAudience(app, conversationId), "message.created", jsonPayload(message), conversationId.toString())
}

private suspend fun emitBotResult(app: ConvertApp, conversationId: UUID, result: JsonObject) {
    val rawList = (result["messages"] as? JsonArray)?.toList()?.filterIsInstance<JsonObject>().orEmpty()
    val raw = rawList.ifEmpty { listOfNotNull(result["message"] as? JsonObject) }
    val members = botAudience(app, conversationId)
    for (obj in raw) {
        val message = runCatching { appJson.decodeFromJsonElement(MessageDto.serializer(), obj) }.getOrNull() ?: continue
        app.emitToUsers(members, "message.created", jsonPayload(message), conversationId.toString())
    }
    val directObj = result["directMessage"] as? JsonObject
    val directUserId = (result["directUserId"] as? JsonPrimitive)?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    if (directObj != null && directUserId != null) {
        val direct = runCatching { appJson.decodeFromJsonElement(MessageDto.serializer(), directObj) }.getOrNull()
        if (direct != null) app.emitToUser(directUserId, "message.created", jsonPayload(direct), direct.conversationId)
    }
}

private suspend fun ApplicationCall.handleConversationFeatures(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<RoomFeaturesRequest>()
    val updated = if (app.federatedChat?.get(id, p.id) != null) {
        app.federatedChat!!.updateFeatures(id, p.id, req)
    } else {
        app.conversations.updateFeatures(id, p.id, req)
    }
    app.emitToUsers(botAudience(app, id), "conversation.updated", jsonPayload(updated), updated.id)
    respond(buildJsonObject { put("conversation", appJson.encodeToJsonElement(updated)) })
}

private suspend fun ApplicationCall.handleCaptchaStatus(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    respond(app.botFeatures.captchaStatus(id, p.id))
}

private suspend fun ApplicationCall.handleCaptchaSolve(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<CaptchaSolveRequest>()
    respond(app.botFeatures.solveCaptcha(id, p.id, req.answer))
}

private suspend fun ApplicationCall.handleBotHoroscopePost(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val msg = app.botFeatures.postHoroscopeToRoom(id, p.id)
    emitBotMessage(app, id, msg)
    respond(buildJsonObject { put("message", appJson.encodeToJsonElement(MessageDto.serializer(), msg)) })
}

private suspend fun ApplicationCall.handleGameState(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    respond(app.botFeatures.gameState(id, p.id))
}

private suspend fun ApplicationCall.handleGameStart(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<GameStartRequest>()
    val result = app.botFeatures.startGame(id, p.id, req.kind, req.difficulty)
    runCatching { app.achievements.sync(p.id) }
    emitBotResult(app, id, result)
    respond(result)
}

private suspend fun ApplicationCall.handleGameAction(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<GameActionRequest>()
    val result = app.botFeatures.gameAction(id, p.id, req.action, req.text)
    runCatching { app.achievements.sync(p.id) }
    emitBotResult(app, id, result)
    respond(result)
}

private suspend fun ApplicationCall.handleSantaState(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    respond(app.botFeatures.santaState(id, p.id))
}

private suspend fun ApplicationCall.handleSantaAction(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = receive<SantaActionRequest>()
    val result = app.botFeatures.santaAction(id, p.id, req.action, req.wish)
    emitBotResult(app, id, result)
    respond(result)
}

private suspend fun ApplicationCall.handleBotProfile(app: ConvertApp) {
    val p = auth(app)
    respond(app.botFeatures.getProfile(p.id))
}

private suspend fun ApplicationCall.handleBotProfileUpdate(app: ConvertApp) {
    val p = auth(app)
    val req = receive<BotProfileRequest>()
    respond(app.botFeatures.setProfile(p.id, req.birthday, req.birthdayGreetings))
}

private suspend fun ApplicationCall.handleBotHoroscope(app: ConvertApp) {
    val p = auth(app)
    respond(app.botFeatures.horoscope(p.id, request.queryParameters["sign"]))
}

private suspend fun ApplicationCall.handleBotPet(app: ConvertApp) {
    val p = auth(app)
    respond(app.botFeatures.getPet(p.id))
}

private suspend fun ApplicationCall.handleBotPetAdopt(app: ConvertApp) {
    val p = auth(app)
    val req = runCatching { receive<PetAdoptRequest>() }.getOrElse { PetAdoptRequest() }
    val res = app.botFeatures.adoptPet(p.id, req.species, req.name)
    runCatching { app.achievements.sync(p.id) }
    respond(res)
}

private suspend fun ApplicationCall.handleBotPetAction(app: ConvertApp) {
    val p = auth(app)
    val req = receive<PetActionRequest>()
    val res = app.botFeatures.petAction(p.id, req.action)
    runCatching { app.achievements.sync(p.id) }
    respond(res)
}

private suspend fun ApplicationCall.handleGetUserPet(app: ConvertApp) {
    auth(app)
    val id = parameters["id"]?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: throw ServiceException(400, "Некорректный идентификатор")
    respond(app.botFeatures.getPublicPet(id))
}

private suspend fun ApplicationCall.handleBotPetRename(app: ConvertApp) {
    val p = auth(app)
    val req = receive<PetRenameRequest>()
    val res = app.botFeatures.renamePet(p.id, req.name)
    runCatching { app.achievements.sync(p.id) }
    respond(res)
}

private suspend fun ApplicationCall.handleBotPetBattle(app: ConvertApp) {
    val p = auth(app)
    val req = receive<PetBattleRequest>()
    val raw = req.targetUserId.ifBlank { req.target }
    val target = runCatching { UUID.fromString(raw) }.getOrNull()
        ?: app.db.readOnly { c -> c.queryOne("select id from profiles where lower(username) = lower(?) and deleted_at is null", raw.removePrefix("@")) { it.uuid("id") } }
        ?: throw ServiceException(404, "Соперник с таким ником не найден")
    val res = app.botFeatures.battlePet(p.id, target)
    runCatching { app.achievements.sync(p.id); app.achievements.sync(target) }
    respond(res)
}

private suspend fun ApplicationCall.handleBotPetRanked(app: ConvertApp) {
    val p = auth(app)
    val res = app.botFeatures.rankedPetBattle(p.id)
    runCatching { app.achievements.sync(p.id) }
    respond(res)
}

private suspend fun ApplicationCall.handleBotPetLeaderboard(app: ConvertApp) {
    val p = auth(app)
    respond(app.botFeatures.petLeaderboard(p.id))
}

private suspend fun ApplicationCall.handleBotPetPost(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val msg = app.botFeatures.postPetToRoom(id, p.id)
    emitBotMessage(app, id, msg)
    respond(buildJsonObject { put("message", appJson.encodeToJsonElement(MessageDto.serializer(), msg)) })
}

private suspend fun ApplicationCall.handleBotPetRoomBattle(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val req = runCatching { receive<PetBattleRequest>() }.getOrElse { PetBattleRequest() }
    val msg = app.botFeatures.battlePetInRoom(id, p.id, req.target.ifBlank { req.targetUserId })
    runCatching { app.achievements.sync(p.id) }
    emitBotMessage(app, id, msg)
    respond(buildJsonObject { put("message", appJson.encodeToJsonElement(MessageDto.serializer(), msg)) })
}

private suspend fun ApplicationCall.handleBotPetRatingPost(app: ConvertApp) {
    val p = auth(app)
    val id = UUID.fromString(parameters["id"] ?: throw ServiceException(400, "Не указан чат"))
    val msg = app.botFeatures.postPetLeaderboardToRoom(id, p.id)
    emitBotMessage(app, id, msg)
    respond(buildJsonObject { put("message", appJson.encodeToJsonElement(MessageDto.serializer(), msg)) })
}

private suspend fun ApplicationCall.handleAppUpdates(app: ConvertApp) {
    val current = "2.0.0"
    fun env(name: String, fallback: String): String = System.getenv(name)?.takeIf { it.isNotBlank() } ?: fallback
    respond(buildJsonObject {
        put("desktop", buildJsonObject {
            put("version", env("APP_UPDATE_DESKTOP_VERSION", current))
            put("url", env("APP_UPDATE_DESKTOP_URL", ""))
            put("notes", env("APP_UPDATE_DESKTOP_NOTES", "Автоматическая проверка обновлений при запуске"))
        })
        put("android", buildJsonObject {
            put("version", env("APP_UPDATE_ANDROID_VERSION", current))
            put("url", env("APP_UPDATE_ANDROID_URL", ""))
            put("notes", env("APP_UPDATE_ANDROID_NOTES", "Автоматическая проверка обновлений при запуске"))
        })
        put("web", buildJsonObject {
            put("version", env("APP_UPDATE_WEB_VERSION", current))
        })
    })
}

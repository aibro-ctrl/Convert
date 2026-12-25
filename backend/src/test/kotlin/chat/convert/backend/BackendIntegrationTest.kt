package chat.convert.backend

import chat.convert.backend.api.AuthResponse
import chat.convert.backend.api.CallAcceptResponse
import chat.convert.backend.api.CallStartResponse
import chat.convert.backend.api.ConversationDto
import chat.convert.backend.api.ErrorResponse
import chat.convert.backend.api.MessagesPageDto
import chat.convert.backend.api.NotificationsResponse
import chat.convert.backend.repo.SyncResponse
import chat.convert.backend.auth.AuthException
import chat.convert.backend.auth.AuthGateway
import chat.convert.backend.auth.AuthSession
import chat.convert.backend.auth.AuthUser
import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.storage.LocalFileStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import chat.convert.backend.mesh.MeshFailoverResolver
import chat.convert.backend.mesh.MeshNodeResponse
import chat.convert.backend.mesh.meshJson
import kotlinx.coroutines.runBlocking
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.TestMethodOrder
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FakeAuthGateway : AuthGateway {
    data class Record(val user: AuthUser, val password: String)

    private val users = ConcurrentHashMap<UUID, Record>()
    private val tokens = ConcurrentHashMap<String, UUID>()
    private val refreshTokens = ConcurrentHashMap<String, UUID>()
    private val counter = AtomicInteger(0)
    var onUserCreated: ((UUID, String) -> Unit)? = null
    var onUserDeleted: ((UUID) -> Unit)? = null

    private fun session(record: Record): AuthSession {
        val id = record.user.id
        val access = "access-${UUID.randomUUID()}"
        val refresh = "refresh-${UUID.randomUUID()}"
        tokens[access] = id
        refreshTokens[refresh] = id
        return AuthSession(record.user, access, refresh, 3600)
    }

    override suspend fun signUp(email: String, password: String, metadata: JsonObject): AuthSession {
        if (users.values.any { it.user.email.equals(email, true) }) throw AuthException(422, "User already registered")
        val id = UUID.randomUUID()
        val user = AuthUser(id, email, emailConfirmed = true, metadata = metadata)
        users[id] = Record(user, password)
        onUserCreated?.invoke(id, email)
        return session(Record(user, password))
    }

    override suspend fun signIn(email: String, password: String): AuthSession {
        val record = users.values.firstOrNull { it.user.email.equals(email, true) }
        if (record == null || record.password != password) throw AuthException(400, "Invalid login credentials")
        return session(record)
    }

    override suspend fun refresh(refreshToken: String): AuthSession {
        val id = refreshTokens[refreshToken] ?: throw AuthException(401, "Invalid refresh token")
        return session(users[id] ?: throw AuthException(401, "User not found"))
    }

    override suspend fun getUser(accessToken: String): AuthUser? = tokens[accessToken]?.let { users[it]?.user }

    override suspend fun signOut(accessToken: String) {
        tokens.remove(accessToken)
    }

    override suspend fun recover(email: String, redirectTo: String) {}

    override suspend fun updatePassword(accessToken: String, newPassword: String) {
        val id = tokens[accessToken] ?: throw AuthException(401, "Invalid token")
        users[id]?.let { users[id] = it.copy(password = newPassword) }
    }

    override suspend fun adminUpdateUser(userId: UUID, email: String?, password: String?, metadata: JsonObject?) {
        val record = users[userId] ?: return
        val newEmail = email ?: record.user.email
        users[userId] = record.copy(user = record.user.copy(email = newEmail), password = password ?: record.password)
        onUserCreated?.invoke(userId, newEmail)
    }

    override suspend fun adminDeleteUser(userId: UUID) {
        users.remove(userId)
        onUserDeleted?.invoke(userId)
    }

    override suspend fun adminGetUser(userId: UUID): AuthUser? = users[userId]?.user
}

@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class BackendIntegrationTest {

    companion object {
        private lateinit var postgres: EmbeddedPostgres
        private lateinit var db: Db
        private lateinit var fakeAuth: FakeAuthGateway
        private lateinit var app: ConvertApp
        private lateinit var uploadDir: java.nio.file.Path

        @JvmStatic
        @BeforeAll
        fun setUp() {
            postgres = EmbeddedPostgres.builder().start()
            val dataSource = postgres.postgresDatabase
            dataSource.connection.use { c ->
                c.createStatement().use { st ->
                    st.execute("create role anon nologin")
                    st.execute("create role authenticated nologin")
                    st.execute("create schema if not exists auth")
                    st.execute("create table if not exists auth.users (id uuid primary key, email text, created_at timestamptz default now())")
                    st.execute("""create or replace function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$""")
                }
            }
            uploadDir = Files.createTempDirectory("convert-test-uploads")
            val config = AppConfig(
                databaseUrl = postgres.getJdbcUrl("postgres", "postgres"),
                databaseUser = "postgres",
                databasePassword = "",
                supabaseUrl = "http://localhost:8000",
                supabaseAnonKey = "test-anon",
                supabaseServiceKey = "test-service",
                publicUrl = "http://localhost:8080",
                storageMode = "local",
                localStorageDir = uploadDir,
                livekitUrl = "ws://localhost:7880",
                livekitApiKey = "test-key",
                livekitApiSecret = "test-secret-at-least-32-characters-long",
                corsOrigins = listOf("http://localhost:3000"),
                migrateOnStart = true,

                registerPowDifficulty = 0,
                meshEnabled = false,
            )
            db = Db.connect(config)
            fakeAuth = FakeAuthGateway()
            app = ConvertApp(config, db, fakeAuth, LocalFileStorage(uploadDir))
            fakeAuth.onUserCreated = { id, email ->
                db.tx { c -> c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", id, email) }
            }
            fakeAuth.onUserDeleted = { id -> db.tx { c -> c.exec("delete from auth.users where id = ?", id) } }
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            if (::db.isInitialized) db.close()
            if (::postgres.isInitialized) postgres.close()
            if (::uploadDir.isInitialized) uploadDir.toFile().deleteRecursively()
        }
    }

    private suspend inline fun <reified T> HttpResponse.decode(): T = appJson.decodeFromString(bodyAsText())

    private suspend fun HttpClient.register(client: HttpClient, email: String, username: String, password: String = "password123"): AuthResponse {
        val response = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$email","password":"$password","username":"$username"}""")
        }
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.decode()
    }

    @Test
    @Order(1)
    fun `full API scenario including authorization, idempotency, calls and RLS`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }

        // health
        val health = client.get("/api/v1/health")
        assertEquals(HttpStatusCode.OK, health.status)
        val callPage = client.get("/call")
        assertEquals(HttpStatusCode.OK, callPage.status)
        assertTrue(callPage.bodyAsText().contains("livekit-client.esm.mjs"))
        assertEquals(HttpStatusCode.OK, client.get("/call/livekit-client.esm.mjs").status)
        assertEquals(HttpStatusCode.OK, client.get("/call/livekit-e2ee-worker.js").status)

        val suffix = UUID.randomUUID().toString().take(8)
        val admin = client.register(client, "admin-$suffix@example.com", "admin_$suffix")
        val alice = client.register(client, "alice-$suffix@example.com", "alice_$suffix")
        val bob = client.register(client, "bob-$suffix@example.com", "bob_$suffix")
        val outsider = client.register(client, "eve-$suffix@example.com", "eve_$suffix")
        assertEquals("admin", admin.user.role)
        assertEquals("user", alice.user.role)
        assertTrue(admin.accessToken.isNotBlank())

        // wrong password
        val badLogin = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"alice-$suffix@example.com","password":"wrong-password"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badLogin.status)
        assertTrue(badLogin.decode<ErrorResponse>().error.contains("Неверный email", ignoreCase = true))

        // unauthorized access
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/conversations").status)

        // group conversation with alice and bob
        val createResp = client.post("/api/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"group","name":"Test group","memberIds":["${bob.user.id}"]}""")
        }
        assertEquals(HttpStatusCode.Created, createResp.status, createResp.bodyAsText())
        val group = createResp.decode<JsonObject>()["conversation"]!!.let { appJson.decodeFromJsonElement(ConversationDto.serializer(), it) }
        assertEquals(2, group.memberIds.size)

        // outsider cannot read or write
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/conversations/${group.id}") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/conversations/${group.id}/messages") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.status)
        val outsiderSend = client.post("/api/v1/conversations/${group.id}/messages") {
            header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"clientId":"${UUID.randomUUID()}","content":"intrusion"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, outsiderSend.status)

        // outsider cannot join a private/group chat
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/conversations/${group.id}/join") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.status)

        // idempotent send + mentions + unique client id
        val clientId = UUID.randomUUID().toString()
        val sendBody = """{"clientId":"$clientId","content":"hello @bob_$suffix","type":"text"}"""
        val firstSend = client.post("/api/v1/conversations/${group.id}/messages") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody(sendBody)
        }
        assertEquals(HttpStatusCode.Created, firstSend.status, firstSend.bodyAsText())
        val firstMessage = firstSend.decode<JsonObject>()
        val messageId = firstMessage["id"]!!.jsonPrimitive.content
        val duplicate = client.post("/api/v1/conversations/${group.id}/messages") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody(sendBody)
        }
        assertEquals(HttpStatusCode.Created, duplicate.status)
        assertEquals(messageId, duplicate.decode<JsonObject>()["id"]!!.jsonPrimitive.content)
        val dbCount = db.readOnly { c -> c.queryOne("select count(*) as c from messages where sender_id = ? and client_id = ?", UUID.fromString(alice.user.id), UUID.fromString(clientId)) { it.getInt("c") } }
        assertEquals(1, dbCount)

        // bob sees the message and the mention notification
        val page = client.get("/api/v1/conversations/${group.id}/messages") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.decode<MessagesPageDto>()
        assertEquals(messageId, page.messages.last().id)
        assertTrue(page.messages.last().mentions.contains(bob.user.id), "mention should resolve @username")
        val notifications = client.get("/api/v1/notifications") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.decode<NotificationsResponse>()
        assertTrue(notifications.notifications.any { it.type == "mention" && it.messageId == messageId })

        // reactions
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/messages/$messageId/reactions") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"emoji":"👍"}""")
        }.status)
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/messages/$messageId/reactions") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"emoji":"👍"}""")
        }.status) // idempotent
        val afterReaction = client.get("/api/v1/conversations/${group.id}/messages") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.decode<MessagesPageDto>().messages.last()
        assertEquals(listOf(bob.user.id), afterReaction.reactions["👍"])

        // read receipts + unread reset
        val readResponse = client.post("/api/v1/conversations/${group.id}/read") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"messageId":"$messageId"}""")
        }
        assertEquals(HttpStatusCode.OK, readResponse.status)
        assertFalse(client.get("/api/v1/conversations/${group.id}") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.decode<JsonObject>()["conversation"]!!.jsonObject["unreadCount"]!!.jsonPrimitive.content.toInt() > 0)

        // anonymous poll: one vote per user, no voter ids exposed or stored
        val pollResp = client.post("/api/v1/conversations/${group.id}/polls") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"question":"Lunch?","options":["Pizza","Sushi"],"anonymous":true}""")
        }
        assertEquals(HttpStatusCode.Created, pollResp.status, pollResp.bodyAsText())
        val pollId = pollResp.decode<JsonObject>()["id"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/polls/$pollId/vote") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"optionIndex":0}""")
        }.status)
        assertEquals(HttpStatusCode.Conflict, client.post("/api/v1/polls/$pollId/vote") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"optionIndex":1}""")
        }.status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/polls/$pollId/vote") {
            header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"optionIndex":0}""")
        }.status)
        val pollJson = client.get("/api/v1/polls/$pollId") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.decode<JsonObject>()["poll"]!!.jsonObject
        val firstOption = pollJson["options"]!!.let { appJson.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(chat.convert.backend.api.PollOptionDto.serializer()), it) }.first()
        assertEquals(1, firstOption.votes)
        assertTrue(firstOption.voters.isEmpty(), "anonymous poll must not expose voters")
        val anonymousRows = db.readOnly { c -> c.queryOne("select count(*) as c from poll_votes where poll_id = ? and user_id is not null", UUID.fromString(pollId)) { it.getInt("c") } }
        assertEquals(0, anonymousRows, "anonymous vote must not store the real user id")

        // edit/delete authorization
        assertEquals(HttpStatusCode.Forbidden, client.patch("/api/v1/messages/$messageId") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"content":"hacked"}""")
        }.status)
        val edited = client.patch("/api/v1/messages/$messageId") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"content":"hello edited"}""")
        }
        assertEquals(HttpStatusCode.OK, edited.status)
        assertTrue(edited.decode<JsonObject>()["editedAt"]!!.jsonPrimitive.content.isNotBlank())

        // forwarding into a direct conversation
        val directResp = client.post("/api/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"direct","memberId":"${bob.user.id}"}""")
        }
        assertEquals(HttpStatusCode.Created, directResp.status, directResp.bodyAsText())
        val directId = directResp.decode<JsonObject>()["conversation"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val forwardResp = client.post("/api/v1/messages/$messageId/forward") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"conversationIds":["$directId"]}""")
        }
        assertEquals(HttpStatusCode.Created, forwardResp.status, forwardResp.bodyAsText())
        val directMessages = client.get("/api/v1/conversations/$directId/messages") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.decode<MessagesPageDto>()
        assertTrue(directMessages.messages.any { it.forwarded && it.content == "hello edited" })
        // outsider still has no access to the direct chat
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/conversations/$directId/messages") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.status)

        // delete: only author/moderator
        assertEquals(HttpStatusCode.Forbidden, client.delete("/api/v1/messages/$messageId") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.status)
        assertEquals(HttpStatusCode.OK, client.delete("/api/v1/messages/$messageId") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.status)

        // calls: membership checks, token issuance, accept/end
        val startResp = client.post("/api/v1/conversations/${group.id}/calls") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"video"}""")
        }
        assertEquals(HttpStatusCode.Created, startResp.status, startResp.bodyAsText())
        val started = startResp.decode<CallStartResponse>()
        assertEquals(3, started.token.token.split('.').size)
        assertEquals("ws://localhost:7880", started.token.livekitUrl)
        val incomingBob = client.get("/api/v1/calls/incoming") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.decode<JsonObject>()["calls"]!!
        assertTrue(incomingBob.toString().contains(started.call.id))
        assertFalse(client.get("/api/v1/calls/incoming") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.bodyAsText().contains(started.call.id))
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/calls/${started.call.id}/accept") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.status)
        val accepted = client.post("/api/v1/calls/${started.call.id}/accept") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }
        assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        val acceptData = accepted.decode<CallAcceptResponse>()
        assertEquals("active", acceptData.call.status)
        assertTrue(acceptData.token.token.isNotBlank())
        val ended = client.post("/api/v1/calls/${started.call.id}/end") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }
        assertEquals(HttpStatusCode.OK, ended.status)
        assertEquals("ended", ended.decode<JsonObject>()["call"]!!.jsonObject["status"]!!.jsonPrimitive.content)
        assertFalse(client.get("/api/v1/calls/incoming") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.bodyAsText().contains(started.call.id))

        // moderation is admin-only
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/admin/users") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/admin/users") { header(HttpHeaders.Authorization, "Bearer ${admin.accessToken}") }.status)
        val mute = client.post("/api/v1/admin/users/${bob.user.id}/mute") {
            header(HttpHeaders.Authorization, "Bearer ${admin.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"hours":1}""")
        }
        assertEquals(HttpStatusCode.OK, mute.status)
        val mutedSend = client.post("/api/v1/conversations/${group.id}/messages") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"clientId":"${UUID.randomUUID()}","content":"muted"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, mutedSend.status)
        assertEquals("MUTED", mutedSend.decode<ErrorResponse>().code)

        // achievements: progress can only be written for the authenticated user
        val progress = client.post("/api/v1/achievements/progress") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"achievementId":"first_message","increment":1}""")
        }
        assertEquals(HttpStatusCode.OK, progress.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/api/v1/achievements/progress") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"achievementId":"not_a_real_achievement","increment":1}""")
        }.status)

        // ---- RLS: direct PostgREST-style access under the authenticated role ----
        val aliceId = UUID.fromString(alice.user.id)
        val bobId = UUID.fromString(bob.user.id)
        val eveId = UUID.fromString(outsider.user.id)
        val groupId = UUID.fromString(group.id)

        val eveVisible = db.tx { c -> rlsCounts(c, eveId) }
        assertEquals(0, eveVisible.first, "outsider must see zero conversations via RLS")
        assertEquals(0, eveVisible.second, "outsider must see zero messages via RLS")
        val bobVisible = db.tx { c -> rlsCounts(c, bobId) }
        assertTrue(bobVisible.first >= 1, "member must see conversations via RLS")
        assertTrue(bobVisible.second >= 1, "member must see messages via RLS")

        // profiles: authenticated cannot read email column or change another user's row
        val emailRead = db.tx { c ->
            c.exec("set local role authenticated")
            c.query("select set_config('request.jwt.claim.sub', ?, true)", eveId.toString()) { true }
            runCatching { c.query("select email from profiles limit 1") { it.getString("email") } }.isSuccess
        }
        assertFalse(emailRead, "email column must not be readable by authenticated role")

        val updateOther = db.tx { c ->
            c.exec("set local role authenticated")
            c.query("select set_config('request.jwt.claim.sub', ?, true)", eveId.toString()) { true }
            c.exec("update profiles set display_name = 'pwned' where id = ?", aliceId)
        }
        assertEquals(0, updateOther, "RLS must prevent updating another user's profile")
        val aliceName = db.readOnly { c -> c.queryOne("select display_name from profiles where id = ?", aliceId) { it.getString("display_name") } }
        assertNotEquals("pwned", aliceName)

        // audit: anonymous poll row has no real user id and was counted as Bob's vote for Bob only
        val voteCount = db.readOnly { c -> c.queryOne("select count(*) as c from poll_votes where poll_id = ?", UUID.fromString(pollId)) { it.getInt("c") } }
        assertEquals(1, voteCount)
        assertNotNull(client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.body<JsonObject>()["user"])
    }

    /** Runs count queries as the `authenticated` role with an RLS subject; returns conversations/messages visible. */
    private fun rlsCounts(c: java.sql.Connection, subject: UUID): Pair<Int, Int> {
        c.exec("set local role authenticated")
        c.query("select set_config('request.jwt.claim.sub', ?, true)", subject.toString()) { true }
        val conversations = c.queryOne("select count(*) as c from conversations") { it.getInt("c") } ?: 0
        val messages = c.queryOne("select count(*) as c from messages") { it.getInt("c") } ?: 0
        return conversations to messages
    }

    @Test
    @Order(3)
    fun `hot standby failover target is accepted only with the exact home identity`() = testApplication {
        val identityDir = Files.createTempDirectory("standby-identity")
        val identityFile = identityDir.resolve("node-identity.json")
        val meshConfig = app.config.copy(
            meshEnabled = true,
            meshServerId = "hot-standby-test",
            meshBaseUrl = "http://127.0.0.1:18080",
            meshIdentityFile = identityFile,
        )
        val mesh = chat.convert.backend.mesh.MeshService(meshConfig, app.db, app.auth, app.storage, app.hub)
        val nodeJson = runBlocking { meshJson.encodeToString(MeshNodeResponse.serializer(), mesh.node()) }
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/mesh/node") { exchange ->
            val bytes = nodeJson.toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val home = mesh.buildOwnRecord()
            val resolver = MeshFailoverResolver(mesh, mapOf(home.serverId to url))
            val client = HttpClient(CIO)
            try {
                assertEquals(url, resolver.resolve(home, client))
                // A different expected fingerprint must be rejected even if the standby serves a valid record.
                val fakeHome = home.copy(fingerprint = "sha256:" + "0".repeat(64))
                assertTrue(resolver.resolve(fakeHome, client) == null || resolver.resolve(fakeHome, client) != url)
            } finally {
                client.close()
            }
        } finally {
            server.stop(0)
            Files.deleteIfExists(identityFile)
            Files.deleteIfExists(identityDir)
        }
    }

    @Test
    @Order(2)
    fun `starting a new call replaces the old ringing or active call with a fresh id`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val alice = client.register(client, "callreplace-alice-$suffix@example.com", "callreplace_alice_$suffix")
        val bob = client.register(client, "callreplace-bob-$suffix@example.com", "callreplace_bob_$suffix")
        val createResp = client.post("/api/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"group","name":"Replace call","memberIds":["${bob.user.id}"]}""")
        }
        assertEquals(HttpStatusCode.Created, createResp.status, createResp.bodyAsText())
        val groupId = createResp.decode<JsonObject>()["conversation"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val firstResp = client.post("/api/v1/conversations/$groupId/calls") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"audio"}""")
        }
        assertEquals(HttpStatusCode.Created, firstResp.status, firstResp.bodyAsText())
        val firstCall = firstResp.decode<CallStartResponse>()
        val secondResp = client.post("/api/v1/conversations/$groupId/calls") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"video"}""")
        }
        assertEquals(HttpStatusCode.Created, secondResp.status, secondResp.bodyAsText())
        val secondCall = secondResp.decode<CallStartResponse>()
        assertNotEquals(firstCall.call.id, secondCall.call.id)
        val oldCall = client.get("/api/v1/calls/${firstCall.call.id}") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.decode<JsonObject>()["call"]!!.jsonObject
        assertEquals("ended", oldCall["status"]!!.jsonPrimitive.content)
        assertEquals("replaced", oldCall["endedReason"]!!.jsonPrimitive.content)
        val incoming = client.get("/api/v1/calls/incoming") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.bodyAsText()
        assertTrue(incoming.contains(secondCall.call.id))
        assertFalse(incoming.contains(firstCall.call.id))
        assertEquals(HttpStatusCode.OK, client.post("/api/v1/calls/${secondCall.call.id}/end") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.status)
    }

    @Test
    fun `call e2ee key envelopes are relayed only to their recipient devices`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val alice = client.register(client, "callk-alice-$suffix@example.com", "callk_alice_$suffix")
        val bob = client.register(client, "callk-bob-$suffix@example.com", "callk_bob_$suffix")
        val outsider = client.register(client, "callk-eve-$suffix@example.com", "callk_eve_$suffix")
        val convResp = client.post("/api/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"direct","memberId":"${bob.user.id}"}""")
        }
        assertEquals(HttpStatusCode.Created, convResp.status, convResp.bodyAsText())
        val convId = convResp.decode<JsonObject>()["conversation"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val started = client.post("/api/v1/conversations/$convId/calls") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"audio"}""")
        }.decode<CallStartResponse>()
        val accepted = client.post("/api/v1/calls/${started.call.id}/accept") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }
        assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())

        fun envelope(userId: String, deviceId: Int) =
            """{"userId":"$userId","deviceId":$deviceId,"epk":"ZXBrZXBocmVrZXBocmVrZXBocmVr","spkId":1,"opkId":2,"iv":"aW52aXZhdml2","ct":"Y2lwaGVydGV4dGNpcGhlcnRleHQ="}"""
        val publish = client.put("/api/v1/calls/${started.call.id}/e2ee") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"envelopes":[${envelope(alice.user.id, 1)},${envelope(bob.user.id, 1)},${envelope(bob.user.id, 2)}]}""")
        }
        assertEquals(HttpStatusCode.OK, publish.status, publish.bodyAsText())
        // Only the starter may publish.
        val bobPublish = client.put("/api/v1/calls/${started.call.id}/e2ee") {
            header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"envelopes":[${envelope(bob.user.id, 1)}]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, bobPublish.status)
        // Each participant reads only envelopes addressed to own user id; ciphertext is opaque.
        val bobKeys = client.post("/api/v1/calls/${started.call.id}/e2ee") { header(HttpHeaders.Authorization, "Bearer ${bob.accessToken}") }.bodyAsText()
        assertTrue(bobKeys.contains(bob.user.id))
        assertFalse(bobKeys.contains(alice.user.id))
        assertTrue(bobKeys.contains("\"deviceId\":2"))
        val aliceKeys = client.post("/api/v1/calls/${started.call.id}/e2ee") { header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}") }.bodyAsText()
        assertTrue(aliceKeys.contains(alice.user.id))
        assertFalse(aliceKeys.contains(bob.user.id))
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/calls/${started.call.id}/e2ee") { header(HttpHeaders.Authorization, "Bearer ${outsider.accessToken}") }.status)
        val badRecipient = client.put("/api/v1/calls/${started.call.id}/e2ee") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"envelopes":[${envelope(outsider.user.id, 1)}]}""")
        }
        assertEquals(HttpStatusCode.Forbidden, badRecipient.status)
        db.tx { c -> c.exec("delete from auth.users where id::text in (?, ?, ?)", alice.user.id, bob.user.id, outsider.user.id) }
    }

    @Test
    fun `e2ee key directory registers devices, hands out one-time prekeys atomically, tracks identity changes and stores opaque backups`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val alice = client.register(client, "e2ee-alice-$suffix@example.com", "e2ee_alice_$suffix")
        val bob = client.register(client, "e2ee-bob-$suffix@example.com", "e2ee_bob_$suffix")

        val identity1 = "QWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXoxMjM0NTY="
        val identity2 = "QWJjZGVmZ2hpamtsbW5vcHFyc3R1dnd4eXo5ODc2NTQ="
        val spkPub = "cHVibGljLXByZWtleS1wdWJsaWMta2V5LTAx"
        val spkSig = "c2lnbmF0dXJlLXNpZ25hdHVyZS1zaWduYXR1cmU="
        fun otp(id: Int, key: String) = """{"keyId":$id,"publicKey":"$key"}"""
        val otp1 = "b25ldGltZS1wcmVrZXktcHVibGljLTAx"
        val otp2 = "b25ldGltZS1wcmVrZXktcHVibGljLTAy"
        val otp3 = "b25ldGltZS1wcmVrZXktcHVibGljLTAz"

        fun HttpRequestBuilder.bearer(token: String) { header(HttpHeaders.Authorization, "Bearer $token") }
        suspend fun HttpResponse.json(): JsonObject = decode()

        // Register Alice's primary device with signed prekey and two one-time prekeys.
        val registerBody = """{"registrationId":1234,"identityKey":"$identity1","signedPrekey":{"keyId":7,"publicKey":"$spkPub","signature":"$spkSig"},"oneTimePrekeys":[${otp(1, otp1)},${otp(2, otp2)}]}"""
        val registered = client.put("/api/v1/e2ee/devices/1") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody(registerBody)
        }
        assertEquals(HttpStatusCode.OK, registered.status, registered.bodyAsText())
        val device = registered.json()["device"]!!.jsonObject
        assertEquals(1, device["deviceId"]!!.jsonPrimitive.int)
        assertEquals(2, device["oneTimePrekeyCount"]!!.jsonPrimitive.int)
        assertEquals(identity1, device["identityKey"]!!.jsonPrimitive.content)

        // Invalid keys and unauthenticated access are rejected.
        val invalid = client.put("/api/v1/e2ee/devices/2") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"registrationId":1,"identityKey":"short","signedPrekey":{"keyId":1,"publicKey":"$spkPub","signature":"$spkSig"}}""")
        }
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        assertEquals("INVALID_E2EE_KEY", invalid.json()["code"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/e2ee/users/${alice.user.id}/bundles").status)

        // Bob fetches prekey bundles: each fetch consumes exactly one one-time prekey, in order, then null.
        suspend fun fetchBundles(): JsonObject = client.get("/api/v1/e2ee/users/${alice.user.id}/bundles") { bearer(bob.accessToken) }.also {
            assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
        }.json()
        val bundle1 = fetchBundles()["bundles"]!!.jsonArray.single().jsonObject
        assertEquals(identity1, bundle1["identityKey"]!!.jsonPrimitive.content)
        assertEquals(7, bundle1["signedPrekey"]!!.jsonObject["keyId"]!!.jsonPrimitive.int)
        assertEquals(otp1, bundle1["oneTimePrekey"]!!.jsonObject["publicKey"]!!.jsonPrimitive.content)
        val bundle2 = fetchBundles()["bundles"]!!.jsonArray.single().jsonObject
        assertEquals(2, bundle2["oneTimePrekey"]!!.jsonObject["keyId"]!!.jsonPrimitive.int)
        val bundle3 = fetchBundles()["bundles"]!!.jsonArray.single().jsonObject
        assertTrue(bundle3["oneTimePrekey"] == null || bundle3["oneTimePrekey"] is kotlinx.serialization.json.JsonNull)
        // Server-side count reflects consumption.
        val ownDevices = client.get("/api/v1/e2ee/devices") { bearer(alice.accessToken) }.json()["devices"]!!.jsonArray
        assertEquals(0, ownDevices.single().jsonObject["oneTimePrekeyCount"]!!.jsonPrimitive.int)

        // Replenishment makes a new key available.
        val replenished = client.post("/api/v1/e2ee/devices/1/prekeys") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"oneTimePrekeys":[${otp(3, otp3)}]}""")
        }
        assertEquals(HttpStatusCode.OK, replenished.status, replenished.bodyAsText())
        assertEquals(3, fetchBundles()["bundles"]!!.jsonArray.single().jsonObject["oneTimePrekey"]!!.jsonObject["keyId"]!!.jsonPrimitive.int)

        // Re-registering the same device with a different identity key records an identity_changed event.
        val changed = client.put("/api/v1/e2ee/devices/1") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"registrationId":1234,"identityKey":"$identity2","signedPrekey":{"keyId":8,"publicKey":"$spkPub","signature":"$spkSig"}}""")
        }
        assertEquals(HttpStatusCode.OK, changed.status, changed.bodyAsText())
        assertEquals(identity2, changed.json()["device"]!!.jsonObject["identityKey"]!!.jsonPrimitive.content)
        val history = client.get("/api/v1/e2ee/users/${alice.user.id}/history") { bearer(bob.accessToken) }.json()["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("registered", "identity_changed"), history.map { it["event"]!!.jsonPrimitive.content })
        assertEquals(listOf(identity1, identity2), history.map { it["identityKey"]!!.jsonPrimitive.content })

        // Revoking removes the device from bundles, drops its prekeys and blocks further use of that deviceId.
        assertEquals(HttpStatusCode.OK, client.delete("/api/v1/e2ee/devices/1") { bearer(alice.accessToken) }.status)
        assertTrue(fetchBundles()["bundles"]!!.jsonArray.isEmpty())
        val afterRevoke = client.put("/api/v1/e2ee/devices/1") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody(registerBody)
        }
        assertEquals(HttpStatusCode.Conflict, afterRevoke.status)
        assertEquals("DEVICE_REVOKED", afterRevoke.json()["code"]!!.jsonPrimitive.content)
        val prekeysAfterRevoke = client.post("/api/v1/e2ee/devices/1/prekeys") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"oneTimePrekeys":[${otp(4, otp3)}]}""")
        }
        assertEquals(HttpStatusCode.Conflict, prekeysAfterRevoke.status)
        val historyAfterRevoke = client.get("/api/v1/e2ee/users/${alice.user.id}/history") { bearer(bob.accessToken) }.json()["events"]!!.jsonArray.map { it.jsonObject["event"]!!.jsonPrimitive.content }
        assertEquals(listOf("registered", "identity_changed", "revoked"), historyAfterRevoke)

        // A second device continues to work independently after the first is revoked.
        val second = client.put("/api/v1/e2ee/devices/2") {
            bearer(alice.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"registrationId":4321,"identityKey":"$identity1","signedPrekey":{"keyId":9,"publicKey":"$spkPub","signature":"$spkSig"},"oneTimePrekeys":[${otp(10, otp1)}]}""")
        }
        assertEquals(HttpStatusCode.OK, second.status, second.bodyAsText())
        val bundlesAfterSecond = fetchBundles()["bundles"]!!.jsonArray.single().jsonObject
        assertEquals(2, bundlesAfterSecond["deviceId"]!!.jsonPrimitive.int)

        // Encrypted key backup: stored verbatim, readable only by its owner, deletable.
        val backupCiphertext = "Y2lwaGVydGV4dC1jaXBoZXJ0ZXh0LWNpcGhlcnRleHQtb25seS1jbGllbnQtY2FuLXJlYWQ="
        val putBackup = client.put("/api/v1/e2ee/backup") {
            bearer(bob.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"ciphertext":"$backupCiphertext","nonce":"bm9uY2Utbm9uY2Utbm9uY2U=","salt":"c2FsdC1zYWx0LXNhbHQtMDE=","kdf":"argon2id","iterations":60000}""")
        }
        assertEquals(HttpStatusCode.OK, putBackup.status, putBackup.bodyAsText())
        val storedRaw = db.readOnly { c -> c.queryOne("select ciphertext from e2ee_key_backups where user_id = ?", UUID.fromString(bob.user.id)) { it.getString("ciphertext") } }
        assertEquals(backupCiphertext, storedRaw)
        val bobBackup = client.get("/api/v1/e2ee/backup") { bearer(bob.accessToken) }.json()["backup"]!!.jsonObject
        assertEquals(backupCiphertext, bobBackup["ciphertext"]!!.jsonPrimitive.content)
        assertEquals("argon2id", bobBackup["kdf"]!!.jsonPrimitive.content)
        assertTrue(client.get("/api/v1/e2ee/backup") { bearer(alice.accessToken) }.json()["backup"] is kotlinx.serialization.json.JsonNull)
        assertEquals(HttpStatusCode.BadRequest, client.put("/api/v1/e2ee/backup") {
            bearer(bob.accessToken)
            contentType(ContentType.Application.Json)
            setBody("""{"ciphertext":"$backupCiphertext","nonce":"bm9uY2Utbm9uY2Utbm9uY2U=","salt":"c2FsdC1zYWx0LXNhbHQtMDE=","kdf":"md5","iterations":60000}""")
        }.status)
        assertEquals(HttpStatusCode.OK, client.delete("/api/v1/e2ee/backup") { bearer(bob.accessToken) }.status)
        assertTrue(client.get("/api/v1/e2ee/backup") { bearer(bob.accessToken) }.json()["backup"] is kotlinx.serialization.json.JsonNull)

        db.tx { c -> c.exec("delete from auth.users where id::text in (?, ?)", alice.user.id, bob.user.id) }
    }

    @Test
    fun `sync log replays missed events by cursor with pagination and isolation`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val alice = client.register(client, "sync-alice-$suffix@example.com", "sync_alice_$suffix")
        val bob = client.register(client, "sync-bob-$suffix@example.com", "sync_bob_$suffix")
        val outsider = client.register(client, "sync-eve-$suffix@example.com", "sync_eve_$suffix")

        val created = client.post("/api/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"group","name":"Sync group","memberIds":["${bob.user.id}"]}""")
        }
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val groupId = created.decode<JsonObject>()["conversation"]!!.jsonObject["id"]!!.jsonPrimitive.content

        suspend fun sync(token: String, cursor: String? = null, limit: Int? = null): HttpResponse {
            val query = listOfNotNull(cursor?.let { "cursor=$it" }, limit?.let { "limit=$it" }).joinToString("&")
            return client.get("/api/v1/sync" + if (query.isEmpty()) "" else "?$query") { header(HttpHeaders.Authorization, "Bearer $token") }
        }

        // Initial sync (no cursor) returns no backlog and reports the current head cursor.
        val initialRaw = sync(bob.accessToken)
        assertEquals(HttpStatusCode.OK, initialRaw.status, initialRaw.bodyAsText())
        val initial = initialRaw.decode<SyncResponse>()
        assertTrue(initial.events.isEmpty())
        assertTrue(initial.nextCursor.toLong() > 0)

        // Two new messages while Bob is "offline".
        val ids = (1..2).map { index ->
            val send = client.post("/api/v1/conversations/$groupId/messages") {
                header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
                contentType(ContentType.Application.Json)
                setBody("""{"clientId":"${UUID.randomUUID()}","content":"missed-$index","type":"text"}""")
            }
            assertEquals(HttpStatusCode.Created, send.status, send.bodyAsText())
            send.decode<JsonObject>()["id"]!!.jsonPrimitive.content
        }

        // Paginated replay with limit=1: first page has one event and hasMore=true.
        val firstPageRaw = sync(bob.accessToken, initial.nextCursor, 1)
        assertEquals(HttpStatusCode.OK, firstPageRaw.status, firstPageRaw.bodyAsText())
        val firstPage = firstPageRaw.decode<SyncResponse>()
        assertEquals(1, firstPage.events.size)
        assertTrue(firstPage.hasMore)
        assertEquals("message.created", firstPage.events.first().type)
        assertEquals(ids[0], firstPage.events.first().payload!!["id"]!!.jsonPrimitive.content)
        assertEquals(groupId, firstPage.events.first().conversationId)
        assertEquals(firstPage.events.first().cursor, firstPage.nextCursor)

        // Second page continues strictly after the first cursor.
        val secondPage = sync(bob.accessToken, firstPage.nextCursor, 1).decode<SyncResponse>()
        assertEquals(1, secondPage.events.size)
        assertFalse(secondPage.hasMore)
        assertEquals(ids[1], secondPage.events.first().payload!!["id"]!!.jsonPrimitive.content)
        assertTrue(secondPage.events.first().id > firstPage.events.first().id)
        assertEquals(secondPage.events.first().cursor, secondPage.nextCursor)

        // Nothing new: empty page, cursor unchanged.
        val emptyPage = sync(bob.accessToken, secondPage.nextCursor).decode<SyncResponse>()
        assertTrue(emptyPage.events.isEmpty())
        assertFalse(emptyPage.hasMore)
        assertEquals(secondPage.nextCursor, emptyPage.nextCursor)

        // Events are isolated per user: outsider sees none even from cursor 0.
        val outsiderPage = sync(outsider.accessToken, "0").decode<SyncResponse>()
        assertTrue(outsiderPage.events.isEmpty(), outsiderPage.toString())
        // Alice receives her own message.created events too.
        val alicePage = sync(alice.accessToken, "0").decode<SyncResponse>()
        assertTrue(alicePage.events.any { it.type == "message.created" && it.payload!!["id"]!!.jsonPrimitive.content == ids[0] })

        // Invalid cursor and unauthenticated access are rejected.
        val invalid = sync(bob.accessToken, "not-a-number")
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        assertEquals("SYNC_CURSOR_INVALID", invalid.decode<ErrorResponse>().code)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/sync?cursor=0").status)
        // Limit is clamped server-side; a huge limit does not fail.
        assertEquals(HttpStatusCode.OK, sync(bob.accessToken, "0", 100000).status)

        db.tx { c -> c.exec("delete from auth.users where id::text in (?, ?, ?)", alice.user.id, bob.user.id, outsider.user.id) }
    }

    @Test
    fun `configured superadmin is enforced, protected and can moderate other admins`() = testApplication {
        val suffix = UUID.randomUUID().toString().take(8)
        val rootUsername = "root_$suffix"
        val rootApp = ConvertApp(app.config.copy(superadminUsername = rootUsername), db, fakeAuth, LocalFileStorage(uploadDir))
        application { module(rootApp) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        suspend fun me(token: String): JsonObject =
            client.get("/api/v1/auth/me") { header(HttpHeaders.Authorization, "Bearer $token") }.decode<JsonObject>()["user"]!!.jsonObject
        suspend fun patchRole(token: String, targetId: String, role: String): HttpResponse =
            client.patch("/api/v1/admin/users/$targetId/role") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"role":"$role"}""")
            }
        suspend fun adminAction(token: String, targetId: String, action: String): HttpResponse =
            client.post("/api/v1/admin/users/$targetId/$action") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"hours":1}""")
            }

        // Ensure the database already has a user, so the configured account starts as an ordinary user.
        val bootstrap = client.register(client, "bootstrap-$suffix@example.com", "bootstrap_$suffix")
        val rootAuth = client.register(client, "root-$suffix@example.com", rootUsername)
        assertEquals("user", rootAuth.user.role, "configured superadmin starts as a normal account before first use")
        val peerAdmin = client.register(client, "peer-$suffix@example.com", "peer_$suffix")
        assertEquals("user", peerAdmin.user.role)

        // First authenticated request promotes the configured account to admin.
        assertEquals("admin", me(rootAuth.accessToken)["role"]!!.jsonPrimitive.content)
        // A configured superadmin can promote and demote other administrators.
        assertEquals(HttpStatusCode.OK, patchRole(rootAuth.accessToken, peerAdmin.user.id, "admin").status)
        assertEquals("admin", me(peerAdmin.accessToken)["role"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, patchRole(rootAuth.accessToken, peerAdmin.user.id, "user").status)
        assertEquals(HttpStatusCode.OK, patchRole(rootAuth.accessToken, peerAdmin.user.id, "admin").status)

        // A regular administrator cannot demote, ban, mute or delete the configured superadmin.
        val demote = patchRole(peerAdmin.accessToken, rootAuth.user.id, "user")
        assertEquals(HttpStatusCode.Conflict, demote.status, demote.bodyAsText())
        assertEquals("SUPERADMIN_PROTECTED", runCatching { demote.decode<ErrorResponse>().code }.getOrNull())
        val ban = adminAction(peerAdmin.accessToken, rootAuth.user.id, "ban")
        assertEquals(HttpStatusCode.Forbidden, ban.status, ban.bodyAsText())
        val mute = adminAction(peerAdmin.accessToken, rootAuth.user.id, "mute")
        assertEquals(HttpStatusCode.Forbidden, mute.status, mute.bodyAsText())
        val delete = client.delete("/api/v1/admin/users/${rootAuth.user.id}") { header(HttpHeaders.Authorization, "Bearer ${peerAdmin.accessToken}") }
        assertEquals(HttpStatusCode.Forbidden, delete.status, delete.bodyAsText())
        assertEquals("admin", me(rootAuth.accessToken)["role"]!!.jsonPrimitive.content)

        // Even a direct database demotion is repaired on the next request.
        db.tx { c -> c.exec("update profiles set role = 'user' where id = ?", UUID.fromString(rootAuth.user.id)) }
        assertEquals("admin", me(rootAuth.accessToken)["role"]!!.jsonPrimitive.content)

        // The configured superadmin can moderate another administrator.
        assertEquals(HttpStatusCode.OK, adminAction(rootAuth.accessToken, peerAdmin.user.id, "ban").status)
        assertEquals(HttpStatusCode.OK, adminAction(rootAuth.accessToken, peerAdmin.user.id, "unban").status)
        assertEquals(HttpStatusCode.OK, adminAction(rootAuth.accessToken, peerAdmin.user.id, "mute").status)
        assertEquals(HttpStatusCode.OK, adminAction(rootAuth.accessToken, peerAdmin.user.id, "unmute").status)
        assertEquals(HttpStatusCode.OK, patchRole(rootAuth.accessToken, peerAdmin.user.id, "user").status)
        // A superadmin cannot be stripped by itself either.
        assertEquals(HttpStatusCode.BadRequest, patchRole(rootAuth.accessToken, rootAuth.user.id, "user").status)

        db.tx { c ->
            c.exec("delete from auth.users where id::text in (?, ?, ?)", bootstrap.user.id, rootAuth.user.id, peerAdmin.user.id)
        }
    }

    @Test
    fun `conversation preferences are private, idempotent and authorized`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val alice = client.register(client, "prefs-alice-$suffix@example.com", "prefs_alice_$suffix")
        val bob = client.register(client, "prefs-bob-$suffix@example.com", "prefs_bob_$suffix")
        val outsider = client.register(client, "prefs-eve-$suffix@example.com", "prefs_eve_$suffix")

        // registration helpers: username availability and sign-in by username (not only email)
        suspend fun checkUsername(name: String): JsonObject = client.get("/api/v1/auth/check-username?username=$name").decode()
        assertEquals(false, checkUsername("prefs_alice_$suffix").jsonObject["available"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, checkUsername("free_name_$suffix").jsonObject["available"]!!.jsonPrimitive.content.toBoolean())
        val invalidName = checkUsername("x")
        assertEquals(false, invalidName.jsonObject["available"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(false, invalidName.jsonObject["valid"]!!.jsonPrimitive.content.toBoolean())
        val loginByName = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"identifier":"prefs_alice_$suffix","password":"password123"}""")
        }
        assertEquals(HttpStatusCode.OK, loginByName.status, loginByName.bodyAsText())
        val wrongByName = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"identifier":"prefs_alice_$suffix","password":"wrong-password"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, wrongByName.status)
        val unknownName = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"identifier":"no_such_user_$suffix","password":"password123"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, unknownName.status)
        val created = client.post("/api/v1/conversations") {
            header(HttpHeaders.Authorization, "Bearer ${alice.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"type":"group","name":"Prefs group","memberIds":["${bob.user.id}"]}""")
        }
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val group = created.decode<JsonObject>()["conversation"]!!.let { appJson.decodeFromJsonElement(ConversationDto.serializer(), it) }

        suspend fun prefs(token: String, body: String): HttpResponse = client.patch("/api/v1/conversations/${group.id}/preferences") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        suspend fun HttpResponse.conversation(): ConversationDto =
            appJson.decodeFromJsonElement(ConversationDto.serializer(), decode<JsonObject>()["conversation"]!!)

        val pinned = prefs(alice.accessToken, """{"pinned":true,"draft":"незаконченное сообщение"}""")
        assertEquals(HttpStatusCode.OK, pinned.status, pinned.bodyAsText())
        val pinnedConv = pinned.conversation()
        assertTrue(pinnedConv.isPinned)
        assertFalse(pinnedConv.isArchived)
        assertNotNull(pinnedConv.pinnedAt)
        assertEquals("незаконченное сообщение", pinnedConv.draft)

        // archiving clears the pin, and the chat moves to the archive
        val archived = prefs(alice.accessToken, """{"archived":true}""").conversation()
        assertTrue(archived.isArchived)
        assertFalse(archived.isPinned)

        // list for Alice returns her private state, while Bob's copy stays untouched
        suspend fun listFor(token: String): List<ConversationDto> =
            client.get("/api/v1/conversations") { header(HttpHeaders.Authorization, "Bearer $token") }
                .decode<JsonObject>()["conversations"]!!.jsonArray
                .map { appJson.decodeFromJsonElement(ConversationDto.serializer(), it) }
        val aliceGroup = listFor(alice.accessToken).first { it.id == group.id }
        assertTrue(aliceGroup.isArchived)
        val bobGroup = listFor(bob.accessToken).first { it.id == group.id }
        assertFalse(bobGroup.isPinned)
        assertFalse(bobGroup.isArchived)
        assertEquals(null, bobGroup.draft)

        // drafts and pins are not leaked to other members and outsiders cannot change anything
        assertEquals(HttpStatusCode.Forbidden, prefs(outsider.accessToken, """{"pinned":true}""").status)
        // unarchive + unpin restores defaults; repeated unpin is idempotent
        val restored = prefs(alice.accessToken, """{"archived":false,"pinned":false,"draft":""}""").conversation()
        assertFalse(restored.isArchived)
        assertFalse(restored.isPinned)
        assertEquals(null, restored.draft)
        assertEquals(HttpStatusCode.OK, prefs(alice.accessToken, """{"pinned":false}""").status)
        // overlong drafts are rejected
        assertEquals(HttpStatusCode.BadRequest, prefs(alice.accessToken, """{"draft":"${"x".repeat(4001)}"}""").status)

        // leave the shared database empty so the first-user-becomes-admin scenario is independent of test order
        db.tx { c ->
            c.exec("delete from auth.users where id::text in (?, ?, ?)", alice.user.id, bob.user.id, outsider.user.id)
        }
    }
    @Test
    fun `registering the same device repeatedly without a push token keeps a single row`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val owner = client.register(client, "device-$suffix@example.com", "device_$suffix")
        val userId = UUID.fromString(owner.user.id)
        // Simulate legacy duplicate rows created by repeated logins on older clients.
        db.tx { c ->
            repeat(3) {
                c.exec("insert into user_devices (user_id, platform, device_name) values (?, 'android', 'Test Phone')", userId)
            }
        }
        suspend fun registerDevice() = client.post("/api/v1/devices") {
            header(HttpHeaders.Authorization, "Bearer ${owner.accessToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"platform":"android","deviceName":"Test Phone"}""")
        }
        assertEquals(HttpStatusCode.OK, registerDevice().status)
        assertEquals(HttpStatusCode.OK, registerDevice().status)
        val devices = client.get("/api/v1/devices") { header(HttpHeaders.Authorization, "Bearer ${owner.accessToken}") }
            .decode<JsonObject>()["devices"]!!.jsonArray
        assertEquals(1, devices.size)
        assertEquals("Test Phone", devices.single().jsonObject["deviceName"]!!.jsonPrimitive.content)
        db.tx { c -> c.exec("delete from auth.users where id = ?", userId) }
    }

    @Test
    fun `game and tamagotchi achievements update from real progress`() = testApplication {
        application { module(app) }
        val client = createClient {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
        val suffix = UUID.randomUUID().toString().take(8)
        val owner = client.register(client, "botach-$suffix@example.com", "botach_$suffix")
        fun HttpRequestBuilder.bearer() { header(HttpHeaders.Authorization, "Bearer ${owner.accessToken}") }

        val create = client.post("/api/v1/conversations") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"type":"group","name":"Bot achievements"}""")
        }
        assertEquals(HttpStatusCode.Created, create.status, create.bodyAsText())
        val conversationId = create.decode<JsonObject>()["conversation"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val features = client.patch("/api/v1/conversations/$conversationId/features") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"pets":true,"games":true}""")
        }
        assertEquals(HttpStatusCode.OK, features.status, features.bodyAsText())

        // Tamagotchi: adopting and feeding update the pet achievements.
        val adopt = client.post("/api/v1/bot/pet/adopt") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"species":"cat","name":"Барсик"}""")
        }
        assertEquals(HttpStatusCode.OK, adopt.status, adopt.bodyAsText())
        val feed = client.post("/api/v1/bot/pet/action") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"action":"play"}""")
        }
        assertEquals(HttpStatusCode.OK, feed.status, feed.bodyAsText())
        val afterPet = client.get("/api/v1/achievements/me") { bearer() }.decode<JsonObject>()["achievements"]!!.jsonObject
        assertTrue(afterPet["pet_owner"]!!.jsonObject["isUnlocked"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(afterPet["pet_caretaker"]!!.jsonObject["progress"]!!.jsonPrimitive.content.toInt() >= 1)

        // Games: a correct quiz answer increments the game achievement progress.
        val start = client.post("/api/v1/conversations/$conversationId/bot/game/start") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"quiz","difficulty":"легко"}""")
        }
        assertEquals(HttpStatusCode.OK, start.status, start.bodyAsText())
        val answer = db.readOnly { c ->
            c.queryOne("select answer from room_games where conversation_id = ?", UUID.fromString(conversationId)) { it.getString("answer") }
        } ?: error("No active game answer")
        val escaped = answer.replace("\\", "\\\\").replace("\"", "\\\"")
        val guess = client.post("/api/v1/conversations/$conversationId/bot/game/action") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"action":"guess","text":"$escaped"}""")
        }
        assertEquals(HttpStatusCode.OK, guess.status, guess.bodyAsText())
        assertTrue(guess.bodyAsText().contains("\"correct\":true"), guess.bodyAsText())
        val afterGame = client.get("/api/v1/achievements/me") { bearer() }.decode<JsonObject>()["achievements"]!!.jsonObject
        assertTrue(afterGame["first_game_point"]!!.jsonObject["isUnlocked"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(afterGame["quiz_erudite"]!!.jsonObject["progress"]!!.jsonPrimitive.content.toInt() >= 1)

        client.post("/api/v1/conversations/$conversationId/bot/game/action") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody("""{"action":"stop"}""")
        }
        db.tx { c -> c.exec("delete from auth.users where id = ?", UUID.fromString(owner.user.id)) }
    }

}

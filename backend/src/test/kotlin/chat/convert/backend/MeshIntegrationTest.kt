package chat.convert.backend

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.mesh.FederationAck
import chat.convert.backend.mesh.FederationEnvelope
import chat.convert.backend.mesh.HealthReport
import chat.convert.backend.mesh.MeshCrypto
import chat.convert.backend.mesh.MeshDirectoryResponse
import chat.convert.backend.mesh.MeshHealthService
import chat.convert.backend.mesh.MeshIdentity
import chat.convert.backend.mesh.MeshNodeResponse
import chat.convert.backend.mesh.MeshProtocol
import chat.convert.backend.mesh.MeshRegistration
import chat.convert.backend.mesh.MeshRegistrationResponse
import chat.convert.backend.mesh.ServerRecord
import chat.convert.backend.mesh.meshJson
import chat.convert.backend.storage.LocalFileStorage
import com.sun.net.httpserver.HttpServer
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real three-node integration: three independent backend processes (separate Netty ports, separate
 * PostgreSQL instances, separate identity files, separate storage roots and simulated LiveKit
 * endpoints) discover each other through signed directory exchange and health probes.
 */
class MeshIntegrationTest {

    private class Node(
        val name: String,
        val port: Int,
        val baseUrl: String,
        val postgres: EmbeddedPostgres,
        val uploadDir: Path,
        val identityFile: Path,
        val mediaServer: HttpServer,
        val db: Db,
        val app: ConvertApp,
        val server: EmbeddedServer<*, *>,
    ) {
        fun stop() {
            runCatching { server.stop(100, 500) }
            runCatching { app.hub.close() }
            runCatching { db.close() }
            runCatching { postgres.close() }
            runCatching { mediaServer.stop(0) }
            runCatching { uploadDir.toFile().deleteRecursively() }
        }
    }

    companion object {
        private val nodes = mutableListOf<Node>()
        private val http: HttpClient = HttpClient.newHttpClient()

        private fun freePort(): Int = ServerSocket(0).use { it.localPort }

        private fun startNode(name: String, bootstrap: List<String>, extraConfig: (AppConfig) -> AppConfig = { it }): Node {
            val port = freePort()
            val baseUrl = "http://127.0.0.1:$port"
            val postgres = EmbeddedPostgres.builder().start()
            postgres.postgresDatabase.connection.use { c ->
                c.createStatement().use { st ->
                    st.execute("create role anon nologin")
                    st.execute("create role authenticated nologin")
                    st.execute("create schema if not exists auth")
                    st.execute("create table if not exists auth.users (id uuid primary key, email text, created_at timestamptz default now())")
                    st.execute("""create or replace function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$""")
                }
            }
            val mediaPort = freePort()
            val media = HttpServer.create(InetSocketAddress("127.0.0.1", mediaPort), 0)
            media.createContext("/") { exchange -> exchange.sendResponseHeaders(200, -1); exchange.close() }
            media.start()
            val uploadDir = Files.createTempDirectory("convert-mesh-$name-uploads")
            val identityFile = Files.createTempDirectory("convert-mesh-$name-id").resolve("node-identity.json")
            val config = extraConfig(
                AppConfig(
                    port = port,
                    databaseUrl = postgres.getJdbcUrl("postgres", "postgres"),
                    databaseUser = "postgres",
                    databasePassword = "",
                    supabaseUrl = "http://127.0.0.1:1",
                    publicUrl = baseUrl,
                    storageMode = "local",
                    localStorageDir = uploadDir,
                    livekitUrl = "ws://127.0.0.1:$mediaPort",
                    livekitApiKey = "test-key",
                    livekitApiSecret = "test-secret-at-least-32-characters-long",
                    corsOrigins = listOf("http://localhost:3000"),
                    migrateOnStart = true,

                    registerPowDifficulty = 0,
                    meshEnabled = true,
                    meshName = "Node $name",
                    meshRegion = "region-$name",
                    meshBaseUrl = baseUrl,
                    meshBootstrapUrls = bootstrap,
                    meshIdentityFile = identityFile,
                    meshHealthIntervalSeconds = 2,
                    meshHealthTimeoutSeconds = 1,
                    meshFailureThreshold = 1,
                    meshRecoveryThreshold = 1,
                )
            )
            val db = Db.connect(config)
            val auth = FakeAuthGateway().apply {
                onUserCreated = { id, email ->
                    db.tx { c -> c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", id, email) }
                }
                onUserDeleted = { id -> db.tx { c -> c.exec("delete from auth.users where id = ?", id) } }
            }
            val app = ConvertApp(config, db, auth, LocalFileStorage(uploadDir))
            val server = embeddedServer(Netty, port = port, host = "127.0.0.1") { module(app) }.start(wait = false)
            // Wait for the HTTP listener before returning.
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val status = runCatching { get("$baseUrl/api/v1/mesh/node").statusCode() }.getOrNull()
                if (status == 200) break
                Thread.sleep(100)
            }
            return Node(name, port, baseUrl, postgres, uploadDir, identityFile, media, db, app, server).also { nodes += it }
        }

        private fun get(url: String): HttpResponse<String> = http.send(HttpRequest.newBuilder(URI(url)).GET().timeout(java.time.Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString())

        private fun getAuth(url: String, token: String): HttpResponse<String> = http.send(
            HttpRequest.newBuilder(URI(url)).header("Authorization", "Bearer $token").timeout(java.time.Duration.ofSeconds(8)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        private fun post(url: String, body: String): HttpResponse<String> = http.send(
            HttpRequest.newBuilder(URI(url)).header("Content-Type", "application/json").timeout(java.time.Duration.ofSeconds(8)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        private fun postAuth(url: String, token: String, body: String): HttpResponse<String> = http.send(
            HttpRequest.newBuilder(URI(url)).header("Content-Type", "application/json").header("Authorization", "Bearer $token")
                .timeout(java.time.Duration.ofSeconds(8)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )

        @JvmStatic
        @BeforeAll
        fun setUp() {
            val a = startNode("a", emptyList())
            startNode("b", listOf(a.baseUrl))
            startNode("c", listOf(a.baseUrl))
        }

        @JvmStatic
        @AfterAll
        fun tearDown() {
            nodes.forEach { it.stop() }
            nodes.clear()
        }
    }

    private suspend fun converge() {
        // A few explicit sync rounds make the test independent of the background timer.
        repeat(4) {
            nodes.forEach { node ->
                runCatching { node.app.mesh?.syncOnce() }.onFailure { error -> throw AssertionError("sync failed on ${node.name}: ${error.message}", error) }
            }
        }
    }

    private fun directory(node: Node): MeshDirectoryResponse =
        meshJson.decodeFromString(get("${node.baseUrl}/api/v1/mesh/directory").body())

    @Test
    fun `three independent nodes discover each other with verified signed records and real health`() = runBlocking {
        converge()
        val expectedIds = nodes.map { it.app.mesh!!.identity.serverId }.toSet()
        assertEquals(3, expectedIds.size)

        for (node in nodes) {
            val response = directory(node)
            assertEquals(MeshProtocol.VERSION, response.protocolVersion)
            val ids = response.entries.map { it.record.serverId }.toSet()
            assertEquals(expectedIds, ids, "node ${node.name} should know all three nodes, got $ids")
            for (entry in response.entries) {
                val record = entry.record
                assertTrue(record.verify(), "record signature for ${record.serverId} must verify")
                assertEquals(MeshProtocol.fingerprint(Base64.getUrlDecoder().decode(record.publicKey)), record.fingerprint)
                assertTrue(record.baseUrl.startsWith("http://127.0.0.1:"))
                assertTrue(record.serverId.isNotBlank() && record.region.startsWith("region-"))
                // No private infrastructure leaks into public records.
                assertTrue(!record.toString().contains("postgres") && !record.toString().contains("livekit"))
                val health = assertNotNull(entry.health, "health report for ${record.serverId}")
                assertTrue(health.verify(record), "health signature for ${record.serverId} must verify")
                assertEquals("ONLINE", health.status, "node ${node.name} sees ${record.name} as ${health.status} / $health")
                assertTrue(health.checks.values.all { it }, "all checks must pass: ${health.checks}")
                assertEquals(setOf("api", "auth", "db", "realtime", "storage", "media", "federation"), health.checks.keys)
                assertEquals("ONLINE", entry.observedStatus, "peer probe on ${node.name} for ${record.name}")
                assertNotNull(entry.latencyMs)
                assertTrue(entry.latencyMs!! >= 0)
                assertTrue(entry.lastError == null)
            }
            // Own entry is self-sourced and carries the identity fingerprint from the identity file.
            val own = response.entries.first { it.record.serverId == node.app.mesh!!.identity.serverId }
            assertEquals("self", own.source)
            assertEquals(node.app.mesh!!.identity.fingerprint, own.record.fingerprint)
        }
    }

    @Test
    fun `node endpoint exposes signed identity and multi-signal health`() {
        val node = nodes.first()
        val raw = get("${node.baseUrl}/api/v1/mesh/node")
        assertEquals(200, raw.statusCode())
        val body = meshJson.decodeFromString<MeshNodeResponse>(raw.body())
        assertEquals(MeshProtocol.VERSION, body.protocolVersion)
        assertTrue(body.record.verify())
        assertTrue(body.health.verify(body.record))
        assertEquals("ONLINE", body.health.status)
        assertTrue(body.health.maxConnections >= 1)
        assertTrue(body.health.memoryPermille in 0..1000)
        assertTrue(body.health.diskPermille in 0..1000)

        val healthRaw = get("${node.baseUrl}/api/v1/mesh/health")
        assertEquals(200, healthRaw.statusCode())
        val health = meshJson.decodeFromString<HealthReport>(healthRaw.body())
        assertTrue(health.verify(body.record))
    }

    @Test
    fun `tampered records, mismatched health and key changes are rejected`() = runBlocking {
        val a = nodes[0]
        val b = nodes[1]
        val bMesh = b.app.mesh!!
        val record = bMesh.buildOwnRecord(Instant.now())
        val health = bMesh.signedHealth(force = true)

        suspend fun register(reg: MeshRegistration): Pair<Int, MeshRegistrationResponse> {
            val resp = post("${a.baseUrl}/api/v1/mesh/register", meshJson.encodeToString(reg))
            return resp.statusCode() to meshJson.decodeFromString(resp.body())
        }

        // Valid registration is accepted (idempotent with normal discovery).
        val ok = register(MeshRegistration(record = record, health = health))
        assertEquals(200, ok.first, ok.second.toString())
        assertTrue(ok.second.accepted)

        // Tampered record field invalidates the Ed25519 signature.
        val tampered = register(MeshRegistration(record = record.copy(name = "Evil Node"), health = health))
        assertEquals(409, tampered.first)
        assertEquals("INVALID_RECORD_SIGNATURE", tampered.second.code)

        // Health report signed by another key / not matching the record is rejected.
        val attackerIdentity = MeshIdentity.loadOrCreate(Files.createTempDirectory("mesh-attacker").resolve("id.json"))
        val foreignHealth = attackerIdentity.signHealth(health)
        val badHealth = register(MeshRegistration(record = record, health = foreignHealth))
        assertEquals(409, badHealth.first)
        assertEquals("INVALID_HEALTH_SIGNATURE", badHealth.second.code)

        // A different server trying to take over B's server id with its own key is rejected.
        val attackerRecord = attackerIdentity.signRecord(
            record.copy(publicKey = MeshProtocol.b64(attackerIdentity.publicKey), fingerprint = attackerIdentity.fingerprint)
        )
        val attackerHealth = attackerIdentity.signHealth(health.copy(serverId = record.serverId, updatedAt = Instant.now().toString()))
        val takeover = register(MeshRegistration(record = attackerRecord, health = attackerHealth))
        assertEquals(409, takeover.first)
        assertEquals("SERVER_KEY_CHANGE", takeover.second.code)

        // The pinned record for B is unchanged.
        val entry = directory(a).entries.first { it.record.serverId == record.serverId }
        assertEquals(record.fingerprint, entry.record.fingerprint)
        assertEquals("Node b", entry.record.name)
    }

    @Test
    fun `gateway proxies auth and API calls to the verified home server without moving account ownership`() = runBlocking {
        converge()
        val home = nodes[0]
        val gateway = nodes[1]
        val homeId = home.app.mesh!!.identity.serverId
        val gatewayId = gateway.app.mesh!!.identity.serverId
        val suffix = UUID.randomUUID().toString().take(8)
        val email = "gw-$suffix@example.com"
        val username = "gw_$suffix"

        // Registration happens directly on the home server; the response names the authoritative home server.
        val registered = post("${home.baseUrl}/api/v1/auth/register", """{"email":"$email","password":"password123","username":"$username"}""")
        assertEquals(201, registered.statusCode(), registered.body())
        val regJson = meshJson.parseToJsonElement(registered.body()).jsonObject
        val token = regJson["accessToken"]!!.jsonPrimitive.content
        assertTrue(token.isNotBlank())
        assertEquals(homeId, regJson["homeServerId"]!!.jsonPrimitive.content)

        // Login through the regional gateway is authenticated by the home server.
        val viaGatewayLogin = post("${gateway.baseUrl}/api/v1/gateway/$homeId/auth/login", """{"identifier":"$username","password":"password123"}""")
        assertEquals(200, viaGatewayLogin.statusCode(), viaGatewayLogin.body())
        val loginJson = meshJson.parseToJsonElement(viaGatewayLogin.body()).jsonObject
        assertEquals(homeId, loginJson["homeServerId"]!!.jsonPrimitive.content)
        val gatewayToken = loginJson["accessToken"]!!.jsonPrimitive.content
        assertEquals(gatewayId, viaGatewayLogin.headers().firstValue("X-Convert-Gateway").orElse(""))
        assertEquals(homeId, viaGatewayLogin.headers().firstValue("X-Convert-Home-Server").orElse(""))

        // Authenticated reads are relayed to the home server; the home server validates the bearer token.
        val me = getAuth("${gateway.baseUrl}/api/v1/gateway/$homeId/auth/me", gatewayToken)
        assertEquals(200, me.statusCode(), me.body())
        assertEquals(username, meshJson.parseToJsonElement(me.body()).jsonObject["user"]!!.jsonObject["username"]!!.jsonPrimitive.content)
        assertEquals(homeId, meshJson.parseToJsonElement(me.body()).jsonObject["homeServerId"]!!.jsonPrimitive.content)

        // Writes through the gateway land on the home server's database, not on the gateway.
        val created = postAuth("${gateway.baseUrl}/api/v1/gateway/$homeId/conversations", token, """{"type":"group","name":"Via gateway"}""")
        assertEquals(201, created.statusCode(), created.body())
        val conversationId = meshJson.parseToJsonElement(created.body()).jsonObject["conversation"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val directList = getAuth("${home.baseUrl}/api/v1/conversations", token)
        assertEquals(200, directList.statusCode(), directList.body())
        val directIds = meshJson.parseToJsonElement(directList.body()).jsonObject["conversations"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content }
        assertTrue(conversationId in directIds, "conversation created through the gateway must be owned by the home server")
        val gatewayList = getAuth("${gateway.baseUrl}/api/v1/gateway/$homeId/conversations", token)
        assertEquals(200, gatewayList.statusCode(), gatewayList.body())

        // Home server rejections are relayed unchanged (401 from the home server, not from the gateway).
        assertEquals(401, get("${gateway.baseUrl}/api/v1/gateway/$homeId/auth/me").statusCode())
        assertEquals(401, getAuth("${gateway.baseUrl}/api/v1/gateway/$homeId/auth/me", "invalid-token").statusCode())

        // Unknown or unverified home server ids are never used as proxy targets.
        val unknown = getAuth("${gateway.baseUrl}/api/v1/gateway/no-such-server/auth/me", token)
        assertEquals(404, unknown.statusCode(), unknown.body())
        assertTrue(unknown.body().contains("HOME_SERVER_NOT_FOUND"))
        // Path traversal is rejected before any upstream request.
        val traversal = getAuth("${gateway.baseUrl}/api/v1/gateway/$homeId/auth/%2E%2E/%2E%2E/admin/users", token)
        assertTrue(traversal.statusCode() in setOf(400, 404), "unexpected status ${traversal.statusCode()}: ${traversal.body()}")

        home.db.tx { c -> c.exec("delete from auth.users where email = ?", email) }
        Unit
    }

    @Test
    fun `account login works through any federation node and resolves the owning home server`() = runBlocking {
        converge()
        val home = nodes[0]
        val other = nodes[1]
        val homeId = home.app.mesh!!.identity.serverId
        val suffix = UUID.randomUUID().toString().take(8)
        val email = "single-$suffix@example.com"
        val username = "single_$suffix"

        val registered = post("${home.baseUrl}/api/v1/auth/register", """{"email":"$email","password":"password123","username":"$username"}""")
        assertEquals(201, registered.statusCode(), registered.body())

        // A user who only knows the nearest node signs in there by username; the node discovers the home server.
        val viaOther = post("${other.baseUrl}/api/v1/auth/login", """{"identifier":"$username","password":"password123"}""")
        assertEquals(200, viaOther.statusCode(), viaOther.body())
        val loginJson = meshJson.parseToJsonElement(viaOther.body()).jsonObject
        assertEquals(homeId, loginJson["homeServerId"]!!.jsonPrimitive.content)
        val token = loginJson["accessToken"]!!.jsonPrimitive.content
        assertTrue(token.isNotBlank())

        // The returned session belongs to the home node and works through the regional gateway.
        val me = getAuth("${other.baseUrl}/api/v1/gateway/$homeId/auth/me", token)
        assertEquals(200, me.statusCode(), me.body())
        assertEquals(username, meshJson.parseToJsonElement(me.body()).jsonObject["user"]!!.jsonObject["username"]!!.jsonPrimitive.content)

        // Email login works through a third node too, while a wrong password is rejected by the home server.
        val viaThird = post("${nodes[2].baseUrl}/api/v1/auth/login", """{"identifier":"$email","password":"password123"}""")
        assertEquals(200, viaThird.statusCode(), viaThird.body())
        val wrong = post("${other.baseUrl}/api/v1/auth/login", """{"identifier":"$username","password":"wrong-password"}""")
        assertTrue(wrong.statusCode() in 400..401, "unexpected status ${wrong.statusCode()}: ${wrong.body()}")

        // Registering the same account on another node must not create a duplicate.
        val duplicate = post("${other.baseUrl}/api/v1/auth/register", """{"email":"$email","password":"password123","username":"${username}_dup"}""")
        assertEquals(409, duplicate.statusCode(), duplicate.body())
        assertTrue(duplicate.body().contains("ACCOUNT_EXISTS_OTHER_SERVER"), duplicate.body())
        assertTrue(home.db.readOnly { c -> c.queryOne("select count(*) as c from profiles where lower(email) = lower(?)", email) { it.getLong("c") } } == 1L)
        assertTrue(other.db.readOnly { c -> c.queryOne("select count(*) as c from profiles where lower(email) = lower(?)", email) { it.getLong("c") } } == 0L)

        home.db.tx { c -> c.exec("delete from auth.users where email = ?", email) }
        Unit
    }

    @Test
    fun `gateway relays realtime WebSocket frames to the home server`() = runBlocking {
        converge()
        val home = nodes[0]
        val gateway = nodes[1]
        val homeId = home.app.mesh!!.identity.serverId
        val suffix = UUID.randomUUID().toString().take(8)
        val email = "wsgw-$suffix@example.com"
        val username = "wsgw_$suffix"

        val registered = post("${home.baseUrl}/api/v1/auth/register", """{"email":"$email","password":"password123","username":"$username"}""")
        assertEquals(201, registered.statusCode(), registered.body())
        val token = meshJson.parseToJsonElement(registered.body()).jsonObject["accessToken"]!!.jsonPrimitive.content

        // Connect to the gateway's WebSocket relay; authentication is validated by the home server
        // from the forwarded first frame, not by the gateway.
        val received = LinkedBlockingQueue<String>()
        val partial = StringBuilder()
        val listener = object : WebSocket.Listener {
            override fun onOpen(webSocket: WebSocket) { webSocket.request(1) }
            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                partial.append(data)
                if (last) {
                    received.offer(partial.toString())
                    partial.setLength(0)
                }
                webSocket.request(1)
                return null
            }
        }
        val ws = java.net.http.HttpClient.newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(URI("ws://127.0.0.1:${gateway.port}/api/v1/gateway/$homeId/ws"), listener)
            .get(5, TimeUnit.SECONDS)
        try {
            ws.sendText("""{"type":"auth","token":"$token"}""", true).get(5, TimeUnit.SECONDS)
            val hello = received.poll(8, TimeUnit.SECONDS)
            assertNotNull(hello, "expected hello frame relayed through gateway")
            assertEquals("hello", meshJson.parseToJsonElement(hello).jsonObject["type"]!!.jsonPrimitive.content)
            ws.sendText("""{"type":"ping"}""", true).get(5, TimeUnit.SECONDS)
            var pong = false
            val deadline = System.currentTimeMillis() + 6000
            while (!pong && System.currentTimeMillis() < deadline) {
                val message = received.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break
                if (message.contains("\"pong\"")) pong = true
            }
            assertTrue(pong, "expected pong frame relayed through gateway")
        } finally {
            runCatching { ws.sendClose(WebSocket.NORMAL_CLOSURE, "bye").get(2, TimeUnit.SECONDS) }
        }
        home.db.tx { c -> c.exec("delete from auth.users where email = ?", email) }
        Unit
    }

    @Test
    fun `signed federation envelopes are delivered idempotently and tampering is rejected`() = runBlocking {
        converge()
        val source = nodes[0]
        val target = nodes[1]
        val sourceId = source.app.mesh!!.identity.serverId
        val targetId = target.app.mesh!!.identity.serverId
        val sourceFederation = source.app.federation!!
        val targetFederation = target.app.federation!!

        val payload = buildJsonObject {
            put("conversationId", "conv-1")
            put("ciphertext", "opaque-bytes")
        }
        val queued = sourceFederation.enqueue(targetId, "message.route", payload)
        assertEquals(targetId, queued.destinationServerId)
        assertTrue(!queued.delivered)
        assertEquals(0, queued.attempts)

        // Delivery goes over real HTTP to the target's federation endpoint with the sender's Ed25519 signature.
        val delivered = sourceFederation.processOutboxOnce(force = true)
        assertEquals(1, delivered)
        val outboxItem = sourceFederation.outbox().first { it.envelopeId == queued.envelopeId }
        assertTrue(outboxItem.delivered)
        assertNotNull(outboxItem.deliveredAt)

        val inboxEntry = targetFederation.inbox().first { it.envelope.envelopeId == queued.envelopeId }
        assertEquals(sourceId, inboxEntry.envelope.sourceServerId)
        assertEquals(targetId, inboxEntry.envelope.destinationServerId)
        assertEquals("message.route", inboxEntry.envelope.kind)
        assertEquals(payload, inboxEntry.envelope.payload)
        assertTrue(inboxEntry.envelope.signature.isNotBlank())

        // Retrying the exact same envelope is acknowledged as a duplicate and does not double-store it.
        val replay = post("${target.baseUrl}/api/v1/federation/v1/envelope", meshJson.encodeToString(inboxEntry.envelope))
        assertEquals(200, replay.statusCode(), replay.body())
        val ack = meshJson.decodeFromString<FederationAck>(replay.body())
        assertTrue(ack.accepted && ack.duplicate)

        // Tampered payload or signature invalidates Ed25519 verification at the receiver.
        val tampered = inboxEntry.envelope.copy(payload = buildJsonObject { put("conversationId", "conv-1"); put("ciphertext", "evil") })
        val tamperedResp = post("${target.baseUrl}/api/v1/federation/v1/envelope", meshJson.encodeToString(tampered))
        assertEquals(403, tamperedResp.statusCode(), tamperedResp.body())
        assertTrue(tamperedResp.body().contains("INVALID_ENVELOPE_SIGNATURE"))

        val badSig = inboxEntry.envelope.copy(signature = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(64)))
        val badSigResp = post("${target.baseUrl}/api/v1/federation/v1/envelope", meshJson.encodeToString(badSig))
        assertEquals(403, badSigResp.statusCode(), badSigResp.body())
        assertTrue(badSigResp.body().contains("INVALID_ENVELOPE_SIGNATURE"))

        // Unknown sources and envelopes addressed to another node are rejected.
        val foreign = inboxEntry.envelope.copy(envelopeId = UUID.randomUUID().toString(), sourceServerId = "unknown-node")
        val foreignResp = post("${target.baseUrl}/api/v1/federation/v1/envelope", meshJson.encodeToString(foreign))
        assertEquals(403, foreignResp.statusCode(), foreignResp.body())
        assertTrue(foreignResp.body().contains("FEDERATION_UNKNOWN_SOURCE"))

        val wrongDestination = inboxEntry.envelope.copy(envelopeId = UUID.randomUUID().toString(), destinationServerId = sourceId)
        val wrongResp = post("${target.baseUrl}/api/v1/federation/v1/envelope", meshJson.encodeToString(wrongDestination))
        assertEquals(409, wrongResp.statusCode(), wrongResp.body())
        assertTrue(wrongResp.body().contains("FEDERATION_WRONG_DESTINATION"))

        // Sending to an id that is not in the verified directory is refused by the outbox (no SSRF by id).
        val rejected = runCatching { sourceFederation.enqueue("no-such-node", "message.route", payload) }.exceptionOrNull()
        assertTrue(rejected is chat.convert.backend.repo.ServiceException)
        assertEquals(404, rejected.status)

        target.db.tx { c -> c.exec("delete from federation_inbox where envelope_id = ?", queued.envelopeId) }
        source.db.tx { c -> c.exec("delete from federation_outbox where envelope_id = ?", queued.envelopeId) }
        Unit
    }

    @Test
    fun `mesh allow-list and trust anchors restrict which nodes are accepted and federated`() = runBlocking {
        converge()
        val a = nodes[0]
        val aId = a.app.mesh!!.identity.serverId
        val aRecord = a.app.mesh!!.buildOwnRecord()
        val aHealth = a.app.mesh!!.signedHealth(force = true)
        val registration = meshJson.encodeToString(MeshRegistration(record = aRecord, health = aHealth))
        val extra = mutableListOf<Node>()
        try {
            val allowed = startNode("allowlisted", emptyList()) { it.copy(meshAllowlist = setOf(aId), meshPublicDiscovery = false) }.also { extra += it }
            val denied = startNode("denied", emptyList()) { it.copy(meshAllowlist = setOf("some-other-node"), meshPublicDiscovery = false) }.also { extra += it }
            val anchored = startNode("anchored", emptyList()) { it.copy(meshTrustAnchors = setOf(aRecord.fingerprint), meshPublicDiscovery = false) }.also { extra += it }
            val untrusted = startNode("untrusted", emptyList()) { it.copy(meshTrustAnchors = setOf("00".repeat(32)), meshPublicDiscovery = false) }.also { extra += it }

            fun registerAt(node: Node): Pair<Int, MeshRegistrationResponse> {
                val resp = post("${node.baseUrl}/api/v1/mesh/register", registration)
                return resp.statusCode() to meshJson.decodeFromString(resp.body())
            }

            val okAllowed = registerAt(allowed)
            assertEquals(200, okAllowed.first, okAllowed.second.toString())
            assertTrue(okAllowed.second.accepted)

            val okAnchored = registerAt(anchored)
            assertEquals(200, okAnchored.first, okAnchored.second.toString())
            assertTrue(okAnchored.second.accepted)

            val rejectedByList = registerAt(denied)
            assertEquals(409, rejectedByList.first)
            assertEquals("SERVER_NOT_ALLOWED", rejectedByList.second.code)
            assertTrue(directory(denied).entries.none { it.record.serverId == aId })

            val rejectedByAnchor = registerAt(untrusted)
            assertEquals(409, rejectedByAnchor.first)
            assertEquals("SERVER_UNTRUSTED", rejectedByAnchor.second.code)
            assertTrue(directory(untrusted).entries.none { it.record.serverId == aId })

            // Untrusted nodes never become gateway or federation targets.
            val proxyResp = getAuth("${untrusted.baseUrl}/api/v1/gateway/$aId/auth/me", "token")
            assertEquals(404, proxyResp.statusCode(), proxyResp.body())
            val fedResp = post("${untrusted.baseUrl}/api/v1/federation/v1/envelope", "{}")
            assertTrue(fedResp.statusCode() in setOf(400, 403), "unexpected status ${fedResp.statusCode()}")
        } finally {
            extra.forEach { node ->
                nodes.remove(node)
                node.stop()
            }
        }
    }

    @Test
    fun `federated user resolution uses signed node requests and respects the home server`() = runBlocking {
        converge()
        val home = nodes[0]
        val remote = nodes[1]
        val homeId = home.app.mesh!!.identity.serverId
        val suffix = UUID.randomUUID().toString().take(8)
        val email = "resolve-$suffix@example.com"
        val username = "res_$suffix"

        val registered = post("${home.baseUrl}/api/v1/auth/register", """{"email":"$email","password":"password123","username":"$username"}""")
        assertEquals(201, registered.statusCode(), registered.body())

        // Another verified node resolves username@homeServerId through a signed server-to-server request.
        val resolved = remote.app.federation!!.resolveUserAddress("$username@$homeId")
        assertEquals("@$username@$homeId", resolved.address)
        assertEquals(homeId, resolved.homeServerId)
        assertEquals(username, resolved.user.username)
        assertEquals("Node a", resolved.serverName)
        assertEquals(home.baseUrl, resolved.baseUrl)

        // A local address on the same node is answered locally without a network hop.
        val local = home.app.federation!!.resolveUserAddress("$username@$homeId")
        assertEquals(username, local.user.username)

        // Public node endpoint rejects unsigned / unauthenticated requests; no profile leaks.
        val unsigned = get("${home.baseUrl}/api/v1/federation/v1/users/$username")
        assertEquals(403, unsigned.statusCode(), unsigned.body())
        assertTrue(unsigned.body().contains("FEDERATION_AUTH_FAILED"))
        assertTrue(!unsigned.body().contains(email))

        // Unknown users and malformed addresses return explicit errors.
        val unknown = runCatching { remote.app.federation!!.resolveUserAddress("missing_$suffix@$homeId") }.exceptionOrNull()
        assertTrue(unknown is chat.convert.backend.repo.ServiceException && unknown.status == 404)
        val malformed = runCatching { remote.app.federation!!.resolveUserAddress("no-at-sign") }.exceptionOrNull()
        assertTrue(malformed is chat.convert.backend.repo.ServiceException && malformed.status == 400)
        val unknownServer = runCatching { remote.app.federation!!.resolveUserAddress("$username@no-such-node") }.exceptionOrNull()
        assertTrue(unknownServer is chat.convert.backend.repo.ServiceException && unknownServer.status == 404)

        home.db.tx { c -> c.exec("delete from auth.users where email = ?", email) }
        Unit
    }

    @Test
    fun `global user search finds logins on peer nodes and reports their home server`() = runBlocking {
        converge()
        val nodeA = nodes[0]
        val nodeB = nodes[1]
        val idB = nodeB.app.mesh!!.identity.serverId
        val suffix = UUID.randomUUID().toString().take(8)
        val emailA = "globalsearch-a-$suffix@example.com"
        val emailB = "globalsearch-b-$suffix@example.com"
        val aliceName = "gs_alice_$suffix"
        val bobName = "gs_bob_$suffix"

        val regA = post("${nodeA.baseUrl}/api/v1/auth/register", """{"email":"$emailA","password":"password123","username":"$aliceName"}""")
        val regB = post("${nodeB.baseUrl}/api/v1/auth/register", """{"email":"$emailB","password":"password123","username":"$bobName"}""")
        assertEquals(201, regA.statusCode(), regA.body())
        assertEquals(201, regB.statusCode(), regB.body())
        val tokenA = meshJson.parseToJsonElement(regA.body()).jsonObject["accessToken"]!!.jsonPrimitive.content

        // Search by exact login on node A finds Bob on node B with his server id and address.
        val found = getAuth("${nodeA.baseUrl}/api/v1/users/search?q=$bobName", tokenA)
        assertEquals(200, found.statusCode(), found.body())
        val users = meshJson.parseToJsonElement(found.body()).jsonObject["users"]!!.jsonArray.map { it.jsonObject }
        val bob = users.firstOrNull { it["username"]?.jsonPrimitive?.content == bobName }
        assertNotNull(bob, "Bob should be found across federated nodes: ${found.body()}")
        assertEquals(true, bob["remote"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(idB, bob["homeServerId"]!!.jsonPrimitive.content)
        assertEquals("@$bobName@$idB", bob["address"]!!.jsonPrimitive.content)
        assertEquals("Node b", bob["serverName"]!!.jsonPrimitive.content)

        // localOnly search excludes remote nodes (used by group invites and mentions).
        val localOnly = getAuth("${nodeA.baseUrl}/api/v1/users/search?q=$bobName&localOnly=true", tokenA)
        assertEquals(200, localOnly.statusCode(), localOnly.body())
        assertTrue(meshJson.parseToJsonElement(localOnly.body()).jsonObject["users"]!!.jsonArray.none {
            it.jsonObject["username"]?.jsonPrimitive?.content == bobName
        })

        // Peer search endpoint rejects unsigned callers.
        val unsigned = get("${nodeB.baseUrl}/api/v1/federation/v1/users/search?q=$bobName")
        assertEquals(403, unsigned.statusCode(), unsigned.body())

        nodeA.db.tx { c -> c.exec("delete from auth.users where email = ?", emailA) }
        nodeB.db.tx { c -> c.exec("delete from auth.users where email = ?", emailB) }
        Unit
    }

    @Test
    fun `admin mesh overview reports node, directory and federation counters`() = runBlocking {
        converge()
        val node = nodes[0]
        val suffix = UUID.randomUUID().toString().take(8)
        val email = "meshadmin-$suffix@example.com"
        val username = "meshadmin_$suffix"
        val registered = post("${node.baseUrl}/api/v1/auth/register", """{"email":"$email","password":"password123","username":"$username"}""")
        assertEquals(201, registered.statusCode(), registered.body())
        val token = meshJson.parseToJsonElement(registered.body()).jsonObject["accessToken"]!!.jsonPrimitive.content
        node.db.tx { c -> c.exec("update profiles set role = 'admin' where username = ?", username) }

        val overview = getAuth("${node.baseUrl}/api/v1/admin/mesh", token)
        assertEquals(200, overview.statusCode(), overview.body())
        val body = meshJson.parseToJsonElement(overview.body()).jsonObject
        assertEquals(node.app.mesh!!.identity.serverId, body["serverId"]!!.jsonPrimitive.content)
        assertEquals(node.app.mesh!!.identity.fingerprint, body["fingerprint"]!!.jsonPrimitive.content)
        assertEquals("ONLINE", body["status"]!!.jsonPrimitive.content)
        val servers = body["servers"]!!.jsonArray
        assertTrue(servers.size >= 3)
        assertTrue(servers.any { it.jsonObject["self"]!!.jsonPrimitive.content.toBoolean() })
        assertTrue(body.containsKey("outboxPending"))
        assertTrue(body.containsKey("inboxCount"))
        assertTrue(body.containsKey("allowlist"))

        val sync = postAuth("${node.baseUrl}/api/v1/admin/mesh/sync", token, "{}")
        assertEquals(200, sync.statusCode(), sync.body())
        assertTrue(sync.body().contains("\"success\":true"))

        // Non-admin users cannot read mesh administration data.
        assertEquals(401, get("${node.baseUrl}/api/v1/admin/mesh").statusCode())

        node.db.tx { c -> c.exec("delete from auth.users where email = ?", email) }
        Unit
    }

    @Test
    fun `gateway relays LiveKit HTTP signaling to the home media server using signed service discovery`() = runBlocking {
        converge()
        val home = nodes[0]
        val gateway = nodes[1]
        val homeId = home.app.mesh!!.identity.serverId
        // The simulated media HttpServer accepts any path with 200; the relay must resolve the home's
        // LiveKit URL through the signed /federation/v1/services/media endpoint and forward the path.
        val relayed = get("${gateway.baseUrl}/api/v1/gateway/$homeId/livekit/rtc")
        assertEquals(200, relayed.statusCode(), relayed.body())
        assertEquals(homeId, relayed.headers().firstValue("X-Convert-Home-Server").orElse(""))
        assertEquals(gateway.app.mesh!!.identity.serverId, relayed.headers().firstValue("X-Convert-Gateway").orElse(""))
        // The service-discovery endpoint itself rejects unsigned callers.
        val unsigned = get("${home.baseUrl}/api/v1/federation/v1/services/media")
        assertEquals(403, unsigned.statusCode())
        // Unknown home id is rejected before any network call.
        assertEquals(404, get("${gateway.baseUrl}/api/v1/gateway/no-such-home/livekit/rtc").statusCode())
    }

    @Test
    fun `federated direct chat delivers messages between ordinary chats on different nodes`() = runBlocking {
        converge()
        val nodeA = nodes[0]
        val nodeB = nodes[1]
        val idA = nodeA.app.mesh!!.identity.serverId
        val idB = nodeB.app.mesh!!.identity.serverId
        val suffix = UUID.randomUUID().toString().take(8)
        val emailA = "fed-alice-$suffix@example.com"
        val emailB = "fed-bob-$suffix@example.com"
        val aliceName = "fed_alice_$suffix"
        val bobName = "fed_bob_$suffix"

        val regA = post("${nodeA.baseUrl}/api/v1/auth/register", """{"email":"$emailA","password":"password123","username":"$aliceName"}""")
        val regB = post("${nodeB.baseUrl}/api/v1/auth/register", """{"email":"$emailB","password":"password123","username":"$bobName"}""")
        assertEquals(201, regA.statusCode(), regA.body())
        assertEquals(201, regB.statusCode(), regB.body())
        val tokenA = meshJson.parseToJsonElement(regA.body()).jsonObject["accessToken"]!!.jsonPrimitive.content
        val tokenB = meshJson.parseToJsonElement(regB.body()).jsonObject["accessToken"]!!.jsonPrimitive.content
        val aliceId = meshJson.parseToJsonElement(regA.body()).jsonObject["user"]!!.jsonObject["id"]!!.jsonPrimitive.content
        val bobId = meshJson.parseToJsonElement(regB.body()).jsonObject["user"]!!.jsonObject["id"]!!.jsonPrimitive.content

        // Alice starts an ordinary direct chat by federated address username@homeServerId.
        val started = postAuth("${nodeA.baseUrl}/api/v1/conversations/federated", tokenA, """{"address":"$bobName@$idB"}""")
        assertEquals(201, started.statusCode(), started.body())
        val convA = meshJson.parseToJsonElement(started.body()).jsonObject["conversation"]!!.jsonObject
        val convAId = convA["id"]!!.jsonPrimitive.content
        assertEquals("direct", convA["type"]!!.jsonPrimitive.content)
        assertEquals(bobName, convA["otherUser"]!!.jsonObject["username"]!!.jsonPrimitive.content)

        // Outbox delivers direct.init -> Bob gets a mirrored ordinary direct chat on node B.
        val initDelivered = nodeA.app.federation!!.processOutboxOnce(force = true)
        var convBId: String? = null
        repeat(20) {
            if (convBId == null) {
                val listB = getAuth("${nodeB.baseUrl}/api/v1/conversations", tokenB)
                assertEquals(200, listB.statusCode(), listB.body())
                convBId = meshJson.parseToJsonElement(listB.body()).jsonObject["conversations"]!!.jsonArray
                    .map { it.jsonObject }.firstOrNull { it["otherUser"]?.jsonObject?.get("username")?.jsonPrimitive?.content == aliceName }
                    ?.get("id")?.jsonPrimitive?.content
                if (convBId == null) Thread.sleep(150)
            }
        }
        assertNotNull(convBId, "Bob should receive the mirrored federated direct chat (delivered=$initDelivered)")

        // Alice sends a message; a duplicate clientId returns the same message without a second envelope.
        val clientId = UUID.randomUUID().toString()
        val sent = postAuth("${nodeA.baseUrl}/api/v1/conversations/$convAId/messages", tokenA, """{"clientId":"$clientId","content":"hello from A","type":"text"}""")
        assertEquals(201, sent.statusCode(), sent.body())
        val messageId = meshJson.parseToJsonElement(sent.body()).jsonObject["id"]!!.jsonPrimitive.content
        val duplicate = postAuth("${nodeA.baseUrl}/api/v1/conversations/$convAId/messages", tokenA, """{"clientId":"$clientId","content":"hello from A","type":"text"}""")
        assertEquals(201, duplicate.statusCode(), duplicate.body())
        assertEquals(messageId, meshJson.parseToJsonElement(duplicate.body()).jsonObject["id"]!!.jsonPrimitive.content)

        nodeA.app.federation!!.processOutboxOnce(force = true)
        var bobMessages: String? = null
        repeat(20) {
            if (bobMessages?.contains("hello from A") != true) {
                bobMessages = getAuth("${nodeB.baseUrl}/api/v1/conversations/$convBId/messages", tokenB).body()
                if (bobMessages?.contains("hello from A") != true) Thread.sleep(150)
            }
        }
        assertTrue(bobMessages!!.contains("hello from A"), "Bob should receive the federated message: $bobMessages")
        assertTrue(bobMessages!!.contains(aliceId), "message must carry remote sender id")
        // Bob sees one unread message, then read clears it.
        val listB = getAuth("${nodeB.baseUrl}/api/v1/conversations", tokenB).body()
        assertTrue(listB.contains("hello from A"), "last message preview should show the delivered text")
        assertEquals(200, postAuth("${nodeB.baseUrl}/api/v1/conversations/$convBId/read", tokenB, "{}").statusCode())

        // Bob replies; delivery works in the opposite direction too.
        val replyClientId = UUID.randomUUID().toString()
        val reply = postAuth("${nodeB.baseUrl}/api/v1/conversations/$convBId/messages", tokenB, """{"clientId":"$replyClientId","content":"reply from B","type":"text"}""")
        assertEquals(201, reply.statusCode(), reply.body())
        nodeB.app.federation!!.processOutboxOnce(force = true)
        var aliceMessages: String? = null
        repeat(20) {
            if (aliceMessages?.contains("reply from B") != true) {
                aliceMessages = getAuth("${nodeA.baseUrl}/api/v1/conversations/$convAId/messages", tokenA).body()
                if (aliceMessages?.contains("reply from B") != true) Thread.sleep(150)
            }
        }
        assertTrue(aliceMessages!!.contains("reply from B"), "Alice should receive Bob's reply: $aliceMessages")
        assertTrue(aliceMessages!!.contains("reply from B") && aliceMessages!!.contains(bobId))

        nodeA.db.tx { c -> c.exec("delete from auth.users where email = ?", emailA) }
        nodeB.db.tx { c -> c.exec("delete from auth.users where email = ?", emailB) }
        Unit
    }

    @Test
    fun `identity persists across restarts and never exposes the private key in public endpoints`() {
        val node = nodes[2]
        val file = node.identityFile
        assertTrue(Files.isRegularFile(file))
        val first = node.app.mesh!!.identity
        val loaded = MeshIdentity.loadOrCreate(file, null)
        assertEquals(first.serverId, loaded.serverId)
        assertEquals(first.fingerprint, loaded.fingerprint)
        assertTrue(loaded.selfCheck())

        val publicPayloads = listOf(
            get("${node.baseUrl}/api/v1/mesh/node").body(),
            get("${node.baseUrl}/api/v1/mesh/health").body(),
            get("${node.baseUrl}/api/v1/mesh/directory").body(),
        ).joinToString("\n")
        val storedPrivate = meshJson.decodeFromString<chat.convert.backend.mesh.StoredMeshIdentity>(Files.readString(file)).privateKey
        assertTrue(publicPayloads.isNotBlank())
        assertTrue(!publicPayloads.contains(storedPrivate), "private key material must never appear in public mesh endpoints")
        assertTrue(!publicPayloads.contains("privateKey") && !publicPayloads.contains("private_key"))
        // Private key and public key are both valid 32-byte Ed25519 values.
        assertEquals(32, MeshProtocol.unb64(storedPrivate).size)
        val storedPublic = meshJson.decodeFromString<chat.convert.backend.mesh.StoredMeshIdentity>(Files.readString(file)).publicKey
        val challenge = "identity-check".toByteArray()
        assertTrue(MeshCrypto.verify(MeshProtocol.unb64(storedPublic), challenge, MeshCrypto.sign(MeshProtocol.unb64(storedPrivate), challenge)))
    }

    @Test
    fun `health probe of a dead media service degrades the node instead of reporting online`() = runBlocking {
        val mediaPort = freePort()
        val temp = Files.createTempDirectory("mesh-health-id").resolve("id.json")
        val identity = MeshIdentity.loadOrCreate(temp)
        val pg = EmbeddedPostgres.builder().start()
        var db: Db? = null
        try {
            pg.postgresDatabase.connection.use { c ->
                c.createStatement().use { st ->
                    st.execute("create role anon nologin")
                    st.execute("create role authenticated nologin")
                    st.execute("create schema if not exists auth")
                    st.execute("create table if not exists auth.users (id uuid primary key, email text, created_at timestamptz default now())")
                    st.execute("""create or replace function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$""")
                }
            }
            val config = AppConfig(
                databaseUrl = pg.getJdbcUrl("postgres", "postgres"),
                databaseUser = "postgres",
                databasePassword = "",
                migrateOnStart = true,
                meshEnabled = true,
                meshName = "health",
                meshIdentityFile = temp,
                livekitUrl = "ws://127.0.0.1:$mediaPort",
                meshHealthTimeoutSeconds = 1,
            )
            db = Db.connect(config)
            val health = MeshHealthService(
                config, db, FakeAuthGateway(), LocalFileStorage(Files.createTempDirectory("mesh-health-store")),
                chat.convert.backend.realtime.RealtimeHub(), identity.serverId,
            )
            val first = health.current(true)
            assertEquals("DEGRADED", first.status)
            assertEquals(false, first.checks["media"])
            assertEquals(true, first.checks["db"])
            assertEquals(true, first.checks["storage"])
            assertEquals(true, first.checks["federation"])
        } finally {
            runCatching { db?.close() }
            pg.close()
        }
    }
}

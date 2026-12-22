package chat.convert.backend

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

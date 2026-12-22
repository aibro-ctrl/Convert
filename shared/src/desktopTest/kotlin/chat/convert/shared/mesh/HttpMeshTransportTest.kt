package chat.convert.shared.mesh

import chat.convert.shared.network.configureConvertClient
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HttpMeshTransportTest {
    private val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
    private val record = MeshServerRecord(
        serverId = "srv-test",
        name = "Test Node",
        baseUrl = "https://node.example",
        region = "europe",
        capabilities = listOf("messaging"),
    )

    @Test
    fun `fetches directory and measures health latency`() = runTest {
        val requested = mutableListOf<String>()
        val engine = MockEngine { request ->
            requested.add(request.url.toString())
            when (request.url.encodedPath) {
                "/api/v1/mesh/directory" -> respond(
                    """{"protocolVersion":1,"issuedAt":"2027-01-15T08:00:00Z","entries":[]}""",
                    HttpStatusCode.OK, jsonHeaders,
                )
                "/api/v1/mesh/health" -> respond(
                    """{"serverId":"srv-test","status":"ONLINE","checks":{},"updatedAt":"2027-01-15T08:00:00Z"}""",
                    HttpStatusCode.OK, jsonHeaders,
                )
                else -> respond("""{"error":"not found"}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }
        val transport = HttpMeshTransport(HttpClient(engine) { configureConvertClient() })
        val directory = transport.fetchDirectory("https://dir.example/api/v1")
        assertEquals(1, directory.protocolVersion)
        val probe = transport.probe(record)
        assertTrue(probe.success)
        assertEquals("ONLINE", probe.health?.status)
        assertTrue((probe.latencyMs ?: -1) >= 0)
        assertEquals("https://dir.example/api/v1/mesh/directory", requested[0])
        assertEquals("https://node.example/api/v1/mesh/health", requested[1])

        val downEngine = MockEngine { respond("""{"error":"down"}""", HttpStatusCode.ServiceUnavailable, jsonHeaders) }
        val down = HttpMeshTransport(HttpClient(downEngine) { configureConvertClient() })
        assertFalse(down.probe(record).success)
    }

    @Test
    fun `restores session with one refresh, syncs cursor events and sends idempotent messages`() = runTest {
        var accessToken = "expired-token"
        var refreshToken: String? = "refresh-1"
        val seenAuth = mutableListOf<String>()
        var sentBody = ""
        val engine = MockEngine { request ->
            val auth = request.headers[HttpHeaders.Authorization].orEmpty()
            val path = request.url.encodedPath
            seenAuth.add("$path $auth")
            when (path) {
                "/api/v1/auth/refresh" -> respond(
                    """{"accessToken":"fresh-token","refreshToken":"refresh-2"}""", HttpStatusCode.OK, jsonHeaders,
                )
                "/api/v1/auth/me" -> if (auth == "Bearer fresh-token") {
                    respond("""{"user":{"id":"u1"}}""", HttpStatusCode.OK, jsonHeaders)
                } else {
                    respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
                }
                "/api/v1/sync" -> if (auth == "Bearer fresh-token" && request.url.parameters["cursor"] == "42") {
                    respond(
                        """{"events":[{"id":43,"type":"message.created","payload":{"id":"m1"},"cursor":"43"}],"nextCursor":"43","hasMore":false}""",
                        HttpStatusCode.OK, jsonHeaders,
                    )
                } else {
                    respond("""{"error":"unexpected"}""", HttpStatusCode.BadRequest, jsonHeaders)
                }
                "/api/v1/conversations/conv-1/messages" -> {
                    assertEquals("Bearer fresh-token", auth)
                    assertEquals(HttpMethod.Post, request.method)
                    sentBody = (request.body as TextContent).text
                    respond("""{"id":"msg-77"}""", HttpStatusCode.Created, jsonHeaders)
                }
                else -> respond("""{"error":"not found"}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }
        val client = HttpClient(engine) { configureConvertClient() }
        val transport = HttpMeshTransport(
            http = client,
            getAccessToken = { accessToken },
            getRefreshToken = { refreshToken },
            onTokensRefreshed = { access, refresh -> accessToken = access; refreshToken = refresh },
        )

        assertTrue(transport.authenticate(record))
        assertEquals("fresh-token", accessToken)
        assertEquals("refresh-2", refreshToken)
        assertEquals(2, seenAuth.count { it.startsWith("/api/v1/auth/me") })

        val sync = transport.sync(record, "42")
        assertEquals("43", sync.cursor)
        assertEquals(1, sync.events.size)
        assertTrue(sync.events[0].contains("\"type\":\"message.created\""))
        assertTrue(sync.events[0].contains("\"cursor\":\"43\""))

        val queued = QueuedOutgoingMessage(
            clientMessageId = "client-1",
            conversationId = "conv-1",
            payload = "hello",
            createdAtMs = 0,
        )
        val ack = transport.send(record, queued)
        assertEquals(DeliveryAck("client-1", DeliveryState.SENT_HOME, "msg-77"), ack)
        assertTrue(sentBody.contains("\"clientId\":\"client-1\""))
        assertTrue(sentBody.contains("\"content\":\"hello\""))
    }

    @Test
    fun `routes auth, sync and send through the gateway prefix for a remote home server`() = runTest {
        val paths = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            paths.add(path)
            when {
                path.endsWith("/auth/me") -> respond("""{"user":{"id":"u1"}}""", HttpStatusCode.OK, jsonHeaders)
                path.endsWith("/sync") -> respond("""{"events":[],"nextCursor":"7","hasMore":false}""", HttpStatusCode.OK, jsonHeaders)
                path.endsWith("/conversations/conv-1/messages") -> respond("""{"id":"m1"}""", HttpStatusCode.Created, jsonHeaders)
                else -> respond("""{"error":"unexpected"}""", HttpStatusCode.NotFound, jsonHeaders)
            }
        }
        val client = HttpClient(engine) { configureConvertClient() }
        val transport = HttpMeshTransport(
            http = client,
            getAccessToken = { "token-1" },
            getHomeServerId = { "home-1" },
        )
        val gateway = record.copy(serverId = "gateway-1")
        assertTrue(transport.authenticate(gateway))
        assertEquals("7", transport.sync(gateway, "5").cursor)
        val message = QueuedOutgoingMessage(clientMessageId = "c1", conversationId = "conv-1", payload = "hi", createdAtMs = 0)
        assertEquals(DeliveryState.SENT_HOME, transport.send(gateway, message).state)
        assertEquals(
            listOf(
                "/api/v1/gateway/home-1/auth/me",
                "/api/v1/gateway/home-1/sync",
                "/api/v1/gateway/home-1/conversations/conv-1/messages",
            ),
            paths,
        )
        // When the selected node is the home server itself, calls go directly to its own /api/v1.
        paths.clear()
        assertTrue(transport.authenticate(record.copy(serverId = "home-1")))
        assertEquals(listOf("/api/v1/auth/me"), paths)
    }

    @Test
    fun `anonymous and refresh-less clients cannot authenticate`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders)
        }
        val client = HttpClient(engine) { configureConvertClient() }
        assertFalse(HttpMeshTransport(client, getAccessToken = { null }).authenticate(record))
        assertEquals(0, calls)
        assertFalse(HttpMeshTransport(client, getAccessToken = { "expired" }, getRefreshToken = { null }).authenticate(record))
        assertEquals(1, calls)
    }
}

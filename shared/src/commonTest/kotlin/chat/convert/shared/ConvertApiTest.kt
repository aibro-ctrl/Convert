package chat.convert.shared

import chat.convert.shared.model.ConversationsResponse
import chat.convert.shared.network.ApiException
import chat.convert.shared.network.ConvertApi
import chat.convert.shared.network.convertJson
import chat.convert.shared.network.randomUuid
import chat.convert.shared.storage.InMemorySessionStore
import chat.convert.shared.validation.Validation
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConvertApiTest {

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun validationRules() {
        assertNull(Validation.email("user@example.com"))
        assertNotNull(Validation.email("not-an-email"))
        assertNull(Validation.username("alice_01"))
        assertNotNull(Validation.username("a"))
        assertNotNull(Validation.username("пользователь"))
        assertNotNull(Validation.password("short"))
        assertNull(Validation.password("long-enough-password"))
        assertNotNull(Validation.message("   "))
        assertNull(Validation.message("   ", hasAttachments = true))
        assertNotNull(Validation.groupName(""))
    }

    @Test
    fun loginStoresSessionAndAuthenticatedRequestsCarryBearerToken() = runTest {
        var loginBody = ""
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/auth/login" -> {
                    loginBody = (request.body as io.ktor.http.content.TextContent).text
                    respond(
                        """{"user":{"id":"u1","email":"a@example.com","username":"alice","role":"user","createdAt":"2026-01-01T00:00:00Z"},"accessToken":"jwt-1","refreshToken":"refresh-1","expiresIn":3600}""",
                        HttpStatusCode.OK, jsonHeaders(),
                    )
                }
                "/api/v1/conversations" -> {
                    assertEquals("Bearer jwt-1", request.headers[HttpHeaders.Authorization])
                    respond(
                        """{"conversations":[{"id":"c1","type":"group","name":"Team","memberIds":["u1","u2"],"unreadCount":2,"isMuted":false,"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]}""",
                        HttpStatusCode.OK, jsonHeaders(),
                    )
                }
                else -> respond("""{"error":"not found"}""", HttpStatusCode.NotFound, jsonHeaders())
            }
        }
        val store = InMemorySessionStore()
        val api = ConvertApi(HttpClient(engine) { install(ContentNegotiation) { json(convertJson) }; expectSuccess = false }, "https://api.example.test", store)
        val auth = api.login("a@example.com", "password123")
        assertEquals("u1", auth.user.id)
        assertEquals("jwt-1", api.currentAccessToken())
        assertEquals("jwt-1", store.load()?.accessToken)
        assertTrue(loginBody.contains("a@example.com"))

        val conversations = api.conversations()
        assertEquals(1, conversations.size)
        assertEquals("Team", conversations.first().name)
        assertEquals(2, conversations.first().unreadCount)
        assertEquals("u2", conversations.first().memberIds.last())
    }

    @Test
    fun unauthorizedResponseTriggersSingleRefreshAndRetry() = runTest {
        var calls = 0
        val engine = MockEngine { request ->
            calls++
            when {
                request.url.encodedPath == "/api/v1/auth/refresh" -> respond(
                    """{"user":{"id":"u1","email":"a@example.com","username":"alice","createdAt":"2026-01-01T00:00:00Z"},"accessToken":"jwt-new","refreshToken":"refresh-new"}""",
                    HttpStatusCode.OK, jsonHeaders(),
                )
                request.url.encodedPath == "/api/v1/auth/me" && request.headers[HttpHeaders.Authorization] == "Bearer jwt-old" ->
                    respond("""{"error":"expired"}""", HttpStatusCode.Unauthorized, jsonHeaders())
                request.url.encodedPath == "/api/v1/auth/me" && request.headers[HttpHeaders.Authorization] == "Bearer jwt-new" ->
                    respond("""{"user":{"id":"u1","email":"a@example.com","username":"alice","createdAt":"2026-01-01T00:00:00Z"}}""", HttpStatusCode.OK, jsonHeaders())
                else -> respond("""{"error":"unexpected"}""", HttpStatusCode.BadRequest, jsonHeaders())
            }
        }
        val store = InMemorySessionStore(chat.convert.shared.storage.StoredSession(baseUrl = "https://api.example.test", accessToken = "jwt-old", refreshToken = "refresh-old", userId = "u1"))
        val api = ConvertApi(HttpClient(engine) { install(ContentNegotiation) { json(convertJson) }; expectSuccess = false }, "https://api.example.test", store)
        api.restoreSession()
        val me = api.me()
        assertEquals("alice", me.username)
        assertEquals("jwt-new", api.currentAccessToken())
        assertEquals("refresh-new", store.load()?.refreshToken)
        assertEquals(3, calls)
    }

    @Test
    fun homeServerIdIsPersistedAndGatewayModePrefixesApiCalls() = runTest {
        val paths = mutableListOf<String>()
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            paths.add(path)
            when (path) {
                "/api/v1/auth/me" -> respond(
                    """{"user":{"id":"u1","email":"a@example.com","username":"alice","createdAt":"2026-01-01T00:00:00Z"},"homeServerId":"home-1"}""",
                    HttpStatusCode.OK, jsonHeaders(),
                )
                "/api/v1/gateway/home-1/auth/me" -> respond(
                    """{"user":{"id":"u1","email":"a@example.com","username":"alice","createdAt":"2026-01-01T00:00:00Z"},"homeServerId":"home-1"}""",
                    HttpStatusCode.OK, jsonHeaders(),
                )
                else -> respond("""{"error":"unexpected"}""", HttpStatusCode.BadRequest, jsonHeaders())
            }
        }
        val store = InMemorySessionStore(chat.convert.shared.storage.StoredSession(baseUrl = "https://home.example", accessToken = "jwt", userId = "u1"))
        val api = ConvertApi(HttpClient(engine) { install(ContentNegotiation) { json(convertJson) }; expectSuccess = false }, "https://home.example", store)
        api.restoreSession()
        assertNull(api.homeServerId)
        // Direct call to the home server returns and persists the authoritative home server id.
        api.me()
        assertEquals("home-1", api.homeServerId)
        assertEquals("home-1", store.load()?.homeServerId)

        // Gateway mode: baseUrl is the selected gateway, all API calls are relayed with the home server id.
        api.updateBaseUrl("https://gateway.example")
        api.setGatewayHomeId("home-1")
        api.me()
        assertEquals("/api/v1/gateway/home-1/auth/me", paths.last())
        assertEquals("home-1", api.homeServerId)

        // Back to direct mode.
        api.updateBaseUrl("https://home.example")
        api.setGatewayHomeId(null)
        api.me()
        assertEquals("/api/v1/auth/me", paths.last())
    }

    @Test
    fun errorsAreExposedWithStatusAndCode() = runTest {
        val engine = MockEngine { respond("""{"error":"Нет доступа к чату","code":"FORBIDDEN"}""", HttpStatusCode.Forbidden, jsonHeaders()) }
        val api = ConvertApi(HttpClient(engine) { install(ContentNegotiation) { json(convertJson) }; expectSuccess = false }, "https://api.example.test", InMemorySessionStore())
        val error = assertFailsWith<ApiException> { api.conversation("c1") }
        assertEquals(403, error.status)
        assertEquals("FORBIDDEN", error.code)
        assertEquals("Нет доступа к чату", error.message)
    }

    @Test
    fun networkFailureTriggersGatewayRerouteAndRetriesOnce() = runTest {
        var calls = 0
        var failovers = 0
        val engine = MockEngine { request ->
            calls++
            if (calls == 1) throw java.io.IOException("connection refused")
            respond(
                """{"conversations":[{"id":"c1","type":"group","name":"Team","memberIds":["u1"],"unreadCount":0,"isMuted":false,"createdAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]}""",
                HttpStatusCode.OK, jsonHeaders(),
            )
        }
        val store = InMemorySessionStore(chat.convert.shared.storage.StoredSession(baseUrl = "https://home.example", accessToken = "jwt", userId = "u1"))
        val api = ConvertApi(HttpClient(engine) { install(ContentNegotiation) { json(convertJson) }; expectSuccess = false }, "https://home.example", store)
        api.restoreSession()
        api.updateBaseUrl("https://gateway2.example")
        api.setGatewayHomeId("home-1")
        api.onNetworkFailure = {
            failovers++
            true
        }
        val conversations = api.conversations()
        assertEquals(1, failovers)
        assertEquals(2, calls)
        assertEquals("Team", conversations.single().name)
    }

    @Test
    fun historicalMediaUrlsAreRelayedThroughCurrentGateway() {
        val api = ConvertApi(HttpClient(MockEngine { respond("{}") }), "https://gateway2.example", InMemorySessionStore())
        api.updateHomeBaseUrl("https://home.example")
        assertEquals(
            "https://home.example/api/v1/media/convert-media/a.jpg?signature=x",
            api.resolveMediaUrl("https://home.example/api/v1/media/convert-media/a.jpg?signature=x"),
        )
        api.setGatewayHomeId("home-1")
        assertEquals(
            "https://gateway2.example/api/v1/gateway/home-1/media/convert-media/a.jpg?signature=x",
            api.resolveMediaUrl("https://home.example/api/v1/media/convert-media/a.jpg?signature=x"),
        )
    }

    @Test
    fun randomUuidIsStableUuidShape() {
        val first = randomUuid()
        val second = randomUuid()
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$").matches(first))
        assertTrue(first != second)
    }
}

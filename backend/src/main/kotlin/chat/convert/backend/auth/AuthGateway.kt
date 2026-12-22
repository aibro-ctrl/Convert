package chat.convert.backend.auth

import chat.convert.backend.AppConfig
import chat.convert.backend.db.appJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.isSuccess
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID

data class AuthUser(val id: UUID, val email: String, val emailConfirmed: Boolean = true, val metadata: JsonObject = JsonObject(emptyMap()))

data class AuthSession(
    val user: AuthUser,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresIn: Long? = null,
    val confirmationRequired: Boolean = false,
)

class AuthException(val status: Int, message: String, val code: String? = null) : RuntimeException(message)

interface AuthGateway {
    suspend fun signUp(email: String, password: String, metadata: JsonObject): AuthSession
    suspend fun signIn(email: String, password: String): AuthSession
    suspend fun refresh(refreshToken: String): AuthSession
    suspend fun getUser(accessToken: String): AuthUser?
    suspend fun signOut(accessToken: String)
    suspend fun recover(email: String, redirectTo: String)
    suspend fun updatePassword(accessToken: String, newPassword: String)
    suspend fun adminUpdateUser(userId: UUID, email: String? = null, password: String? = null, metadata: JsonObject? = null)
    suspend fun adminDeleteUser(userId: UUID)
    suspend fun adminGetUser(userId: UUID): AuthUser?
    /** Issues a fresh session for an already authenticated user (used by approved QR login). */
    suspend fun createSessionForUser(userId: UUID): AuthSession =
        throw AuthException(501, "QR-вход не поддерживается текущим провайдером аутентификации")

    /** Real availability probe used by mesh health checks; gateways must override with a live check. */
    suspend fun healthCheck(): Boolean = true
}

/**
 * Supabase Auth (GoTrue) REST gateway. Service-role key is only ever used for administrative calls
 * and never leaves the backend process.
 */
class SupabaseAuthGateway(private val config: AppConfig, private val client: HttpClient = defaultHttpClient()) : AuthGateway {

    private val base = config.supabaseUrl.trimEnd('/')

    private fun anonHeaders(): Map<String, String> = mapOf(
        "apikey" to config.supabaseAnonKey,
        "Authorization" to "Bearer ${config.supabaseAnonKey}",
    )

    private fun serviceHeaders(): Map<String, String> = mapOf(
        "apikey" to config.supabaseServiceKey,
        "Authorization" to "Bearer ${config.supabaseServiceKey}",
    )

    private suspend fun HttpResponse.requireOk(context: String): JsonObject {
        val text = bodyAsText()
        if (!status.isSuccess()) {
            val parsed = runCatching { appJson.parseToJsonElement(text).jsonObject }.getOrNull()
            val message = parsed?.get("msg")?.jsonPrimitive?.contentOrNull
                ?: parsed?.get("error_description")?.jsonPrimitive?.contentOrNull
                ?: parsed?.get("error")?.jsonPrimitive?.contentOrNull
                ?: parsed?.get("message")?.jsonPrimitive?.contentOrNull
                ?: "Auth service error ($context)"
            throw AuthException(status.value, message)
        }
        return runCatching { appJson.parseToJsonElement(text).jsonObject }.getOrElse { JsonObject(emptyMap()) }
    }

    private fun parseUser(obj: JsonObject): AuthUser {
        val id = UUID.fromString(obj["id"]?.jsonPrimitive?.contentOrNull ?: error("Auth user id missing"))
        val email = obj["email"]?.jsonPrimitive?.contentOrNull ?: ""
        val confirmed = obj["email_confirmed_at"]?.jsonPrimitive?.contentOrNull != null ||
            obj["confirmed_at"]?.jsonPrimitive?.contentOrNull != null
        val metadata = obj["user_metadata"]?.let { runCatching { it.jsonObject }.getOrNull() } ?: JsonObject(emptyMap())
        return AuthUser(id, email, confirmed, metadata)
    }

    private fun parseSession(obj: JsonObject): AuthSession {
        val session = obj["session"]?.let { runCatching { it.jsonObject }.getOrNull() }
        val userObj = (session?.get("user") ?: obj["user"])?.jsonObject ?: error("Auth user missing")
        val access = session?.get("access_token")?.jsonPrimitive?.contentOrNull
            ?: obj["access_token"]?.jsonPrimitive?.contentOrNull
            ?: ""
        val refresh = session?.get("refresh_token")?.jsonPrimitive?.contentOrNull
            ?: obj["refresh_token"]?.jsonPrimitive?.contentOrNull
        val expires = session?.get("expires_in")?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            ?: obj["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        return AuthSession(parseUser(userObj), access, refresh, expires, confirmationRequired = access.isBlank())
    }

    override suspend fun signUp(email: String, password: String, metadata: JsonObject): AuthSession = withContext(Dispatchers.IO) {
        val response = client.post("$base/auth/v1/signup") {
            anonHeaders().forEach { (k, v) -> header(k, v) }
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                put("email", email)
                put("password", password)
                put("data", metadata)
            })
        }
        parseSession(response.requireOk("signup"))
    }

    override suspend fun signIn(email: String, password: String): AuthSession = withContext(Dispatchers.IO) {
        val response = client.post("$base/auth/v1/token") {
            anonHeaders().forEach { (k, v) -> header(k, v) }
            parameter("grant_type", "password")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("email", email); put("password", password) })
        }
        parseSession(response.requireOk("signin"))
    }

    override suspend fun refresh(refreshToken: String): AuthSession = withContext(Dispatchers.IO) {
        val response = client.post("$base/auth/v1/token") {
            anonHeaders().forEach { (k, v) -> header(k, v) }
            parameter("grant_type", "refresh_token")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("refresh_token", refreshToken) })
        }
        parseSession(response.requireOk("refresh"))
    }

    override suspend fun getUser(accessToken: String): AuthUser? = withContext(Dispatchers.IO) {
        val response = client.get("$base/auth/v1/user") {
            header("apikey", config.supabaseAnonKey)
            header("Authorization", "Bearer $accessToken")
        }
        if (!response.status.isSuccess()) return@withContext null
        val text = response.bodyAsText()
        val obj = runCatching { appJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return@withContext null
        runCatching { parseUser(obj) }.getOrNull()
    }

    override suspend fun signOut(accessToken: String) {
        withContext(Dispatchers.IO) {
            client.post("$base/auth/v1/logout") {
                header("apikey", config.supabaseAnonKey)
                header("Authorization", "Bearer $accessToken")
            }
        }
    }

    override suspend fun recover(email: String, redirectTo: String) {
        withContext(Dispatchers.IO) {
            val response = client.post("$base/auth/v1/recover") {
                anonHeaders().forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("email", email); put("redirect_to", redirectTo) })
            }
            // Do not reveal whether the email exists: GoTrue may answer 200 or 4xx for unknown users.
            if (response.status.value >= 500) response.requireOk("recover")
        }
    }

    override suspend fun updatePassword(accessToken: String, newPassword: String) {
        withContext(Dispatchers.IO) {
            val response = client.put("$base/auth/v1/user") {
                header("apikey", config.supabaseAnonKey)
                header("Authorization", "Bearer $accessToken")
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("password", newPassword) })
            }
            response.requireOk("update password")
        }
    }

    override suspend fun adminUpdateUser(userId: UUID, email: String?, password: String?, metadata: JsonObject?) {
        withContext(Dispatchers.IO) {
            val payload = buildJsonObject {
                email?.let { put("email", it) }
                password?.let { put("password", it) }
                metadata?.let { put("user_metadata", it) }
            }
            if (payload.isEmpty()) return@withContext
            val response = client.put("$base/auth/v1/admin/users/$userId") {
                serviceHeaders().forEach { (k, v) -> header(k, v) }
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            response.requireOk("admin update user")
        }
    }

    override suspend fun adminDeleteUser(userId: UUID) {
        withContext(Dispatchers.IO) {
            val response = client.delete("$base/auth/v1/admin/users/$userId") {
                serviceHeaders().forEach { (k, v) -> header(k, v) }
            }
            if (response.status.value != 404) response.requireOk("admin delete user")
        }
    }

    override suspend fun healthCheck(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val response = client.get("$base/auth/v1/health") { anonHeaders().forEach { (k, v) -> header(k, v) } }
            response.status.isSuccess()
        }.getOrDefault(false)
    }

    override suspend fun adminGetUser(userId: UUID): AuthUser? = withContext(Dispatchers.IO) {
        val response = client.get("$base/auth/v1/admin/users/$userId") {
            serviceHeaders().forEach { (k, v) -> header(k, v) }
        }
        if (!response.status.isSuccess()) return@withContext null
        runCatching { parseUser(appJson.parseToJsonElement(response.bodyAsText()).jsonObject) }.getOrNull()
    }

    companion object {
        fun defaultHttpClient(): HttpClient = HttpClient(CIO) {
            install(ContentNegotiation) { json(appJson) }
            expectSuccess = false
        }
    }
}


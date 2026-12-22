package chat.convert.backend

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient as JdkHttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Native push delivery: Firebase Cloud Messaging HTTP v1 (Android/Web) and APNs HTTP/2 (iOS).
 * Both providers are optional and are disabled when their environment keys are absent, so the
 * application builds and runs without owner-supplied credentials.
 */
class PushService(private val config: AppConfig) {
    private val log = LoggerFactory.getLogger("PushService")
    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient(CIO) {
        expectSuccess = false
        install(HttpTimeout) { connectTimeoutMillis = 5_000; requestTimeoutMillis = 10_000; socketTimeoutMillis = 10_000 }
    }
    private val jdkHttp = JdkHttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    private val fcmTokens = ConcurrentHashMap<String, Pair<String, Long>>()

    val fcmEnabled: Boolean = config.fcmServiceAccountJson.isNotBlank() && config.fcmProjectId.isNotBlank()
    val apnsEnabled: Boolean = config.apnsKeyId.isNotBlank() && config.apnsTeamId.isNotBlank() &&
        config.apnsPrivateKey.isNotBlank() && config.apnsBundleId.isNotBlank()

    private fun b64u(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun b64u(text: String): String = b64u(text.toByteArray(Charsets.UTF_8))

    private fun parsePemPrivateKey(pem: String, algorithm: String): PrivateKey {
        val body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
            .replace("-----BEGIN EC PRIVATE KEY-----", "").replace("-----END EC PRIVATE KEY-----", "")
            .replace(Regex("\\s+"), "")
        return KeyFactory.getInstance(algorithm).generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)))
    }

    private fun jwtRs256(header: String, claims: String, privateKey: PrivateKey): String {
        val signingInput = "${b64u(header)}.${b64u(claims)}"
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(privateKey)
        sig.update(signingInput.toByteArray(Charsets.UTF_8))
        return "$signingInput.${b64u(sig.sign())}"
    }

    private fun jwtEs256(header: String, claims: String, privateKey: PrivateKey): String {
        val signingInput = "${b64u(header)}.${b64u(claims)}"
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey)
        sig.update(signingInput.toByteArray(Charsets.UTF_8))
        val der = sig.sign()
        return "$signingInput.${b64u(derToRaw(der))}"
    }

    private fun derToRaw(der: ByteArray): ByteArray {
        var offset = 2
        if (der[1].toInt() and 0x80 != 0) offset = 2 + (der[1].toInt() and 0x7f)
        fun readInt(): ByteArray {
            val len = der[offset + 1].toInt() and 0xFF
            offset += 2
            var value = der.copyOfRange(offset, offset + len)
            offset += len
            value = BigInteger(1, value).toByteArray()
            val out = ByteArray(32)
            val src = if (value.size > 32) value.copyOfRange(value.size - 32, value.size) else value
            System.arraycopy(src, 0, out, 32 - src.size, src.size)
            return out
        }
        val r = readInt()
        val s = readInt()
        return r + s
    }

    private suspend fun fcmAccessToken(): String? {
        if (!fcmEnabled) return null
        val serviceAccount = runCatching { json.parseToJsonElement(config.fcmServiceAccountJson).jsonObject }.getOrNull() ?: return null
        val email = serviceAccount["client_email"]?.jsonPrimitive?.content ?: return null
        val privateKeyPem = serviceAccount["private_key"]?.jsonPrimitive?.content ?: return null
        val cached = fcmTokens[email]
        if (cached != null && cached.second > System.currentTimeMillis() + 60_000) return cached.first
        val now = Instant.now().epochSecond
        val header = """{"alg":"RS256","typ":"JWT"}"""
        val claims = buildJsonObject {
            put("iss", email)
            put("scope", "https://www.googleapis.com/auth/firebase.messaging")
            put("aud", "https://oauth2.googleapis.com/token")
            put("iat", now)
            put("exp", now + 3600)
        }.toString()
        val assertion = runCatching { jwtRs256(header, claims, parsePemPrivateKey(privateKeyPem, "RSA")) }.getOrNull() ?: return null
        val response = runCatching {
            http.post("https://oauth2.googleapis.com/token") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer&assertion=$assertion")
            }
        }.getOrNull() ?: return null
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            log.warn("FCM OAuth exchange failed: HTTP {} {}", response.status.value, text.take(200))
            return null
        }
        val token = runCatching { json.parseToJsonElement(text).jsonObject["access_token"]?.jsonPrimitive?.content }.getOrNull() ?: return null
        fcmTokens[email] = token to (now + 3300) * 1000
        return token
    }

    private suspend fun sendFcm(token: String, title: String, body: String, data: Map<String, String>): Boolean {
        val access = fcmAccessToken() ?: return false
        val payload = buildJsonObject {
            putJsonObject("message") {
                put("token", token)
                putJsonObject("notification") { put("title", title); put("body", body) }
                putJsonObject("data") { data.forEach { (k, v) -> put(k, v) } }
                putJsonObject("android") { put("priority", "high") }
                putJsonObject("webpush") {
                    putJsonObject("headers") { put("Urgency", "high") }
                }
            }
        }
        val response = runCatching {
            http.post("https://fcm.googleapis.com/v1/projects/${config.fcmProjectId}/messages:send") {
                header(HttpHeaders.Authorization, "Bearer $access")
                contentType(ContentType.Application.Json)
                setBody(payload.toString())
            }
        }.getOrNull() ?: return false
        val text = response.bodyAsText()
        if (!response.status.isSuccess()) {
            log.debug("FCM push failed: HTTP {} {}", response.status.value, text.take(200))
            return false
        }
        return true
    }

    private fun apnsJwt(): String? {
        if (!apnsEnabled) return null
        val now = Instant.now().epochSecond
        val header = buildJsonObject { put("alg", "ES256"); put("kid", config.apnsKeyId) }.toString()
        val claims = buildJsonObject { put("iss", config.apnsTeamId); put("iat", now) }.toString()
        val key = runCatching { parsePemPrivateKey(config.apnsPrivateKey, "EC") }.getOrNull() ?: return null
        return runCatching { jwtEs256(header, claims, key) }.getOrNull()
    }

    private fun sendApns(token: String, title: String, body: String, data: Map<String, String>): Boolean {
        val jwt = apnsJwt() ?: return false
        val host = if (config.apnsUseSandbox) "https://api.sandbox.push.apple.com" else "https://api.push.apple.com"
        val payload = buildJsonObject {
            putJsonObject("aps") {
                putJsonObject("alert") { put("title", title); put("body", body) }
                put("sound", "default")
            }
            data.forEach { (k, v) -> put(k, v) }
        }.toString()
        val request = HttpRequest.newBuilder(URI("$host/3/device/$token"))
            .timeout(Duration.ofSeconds(10))
            .header("authorization", "bearer $jwt")
            .header("apns-topic", config.apnsBundleId)
            .header("apns-push-type", "alert")
            .header("apns-priority", "10")
            .header("content-type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(payload))
            .build()
        return runCatching {
            val response = jdkHttp.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                log.debug("APNs push failed: HTTP {} {}", response.statusCode(), response.body().take(200))
                false
            } else true
        }.getOrDefault(false)
    }

    /** Sends a push notification to every registered token of a user. Never throws. */
    suspend fun send(userId: java.util.UUID, title: String, body: String, data: Map<String, String> = emptyMap()) {
        if (!fcmEnabled && !apnsEnabled) return
        val targets = runCatching { targetsProvider(userId) }.getOrDefault(emptyList())
        for ((platform, token) in targets) {
            if (token.matches(Regex("^[0-9a-fA-F]{64}$")) || platform == "ios") {
                if (apnsEnabled) sendApns(token, title, body.take(180), data)
            } else if (fcmEnabled) {
                sendFcm(token, title, body.take(180), data)
            }
        }
    }

    /** Set by ConvertApp to query the device table without a circular constructor dependency. */
    var targetsProvider: (java.util.UUID) -> List<Pair<String, String>> = { emptyList() }
}

package chat.convert.backend.calls

import chat.convert.backend.AppConfig
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * Issues short-lived LiveKit room-join tokens. The API secret never leaves the backend.
 * Media itself is transported by LiveKit (SFU) using DTLS-SRTP, with TURN/TLS fallback.
 */
class LiveKitTokenService(private val config: AppConfig) {

    fun createJoinToken(userId: UUID, displayName: String, roomName: String, ttlSeconds: Long = 900): String {
        require(ttlSeconds in 60..3600) { "Token TTL out of range" }
        require(config.livekitApiSecret.length >= 16) { "LIVEKIT_API_SECRET is too short" }
        val now = Instant.now()
        val grants: Map<String, Any> = mapOf(
            "roomJoin" to true,
            "room" to roomName,
            "canPublish" to true,
            "canSubscribe" to true,
            "canPublishData" to true,
            "canUpdateOwnMetadata" to true,
        )
        return JWT.create()
            .withIssuer(config.livekitApiKey)
            .withSubject(userId.toString())
            .withJWTId(UUID.randomUUID().toString())
            .withClaim("name", displayName)
            .withClaim("metadata", """{"platform":"convert"}""")
            .withClaim("video", grants)
            .withNotBefore(Date.from(now.minusSeconds(5)))
            .withIssuedAt(Date.from(now))
            .withExpiresAt(Date.from(now.plusSeconds(ttlSeconds)))
            .sign(Algorithm.HMAC256(config.livekitApiSecret))
    }
}

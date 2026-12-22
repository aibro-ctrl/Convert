package chat.convert.backend.auth

import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * "Login with QR" for Web/Desktop: the requesting client displays a short-lived QR containing a
 * one-time id/secret pair and polls for approval. An already signed-in mobile client approves it
 * (after scanning the QR), and only then does the requester receive session tokens.
 */
class QrLoginService(private val publicUrl: String) {
    private data class Entry(
        val secret: String,
        val expiresAtMs: Long,
        var approvedBy: UUID? = null,
        var consumed: Boolean = false,
    )

    sealed interface PollResult {
        data object Pending : PollResult
        data object Expired : PollResult
        data class Approved(val userId: UUID) : PollResult
    }

    data class Start(val id: String, val secret: String, val payload: String, val expiresInSeconds: Long, val qrPngBase64: String)

    private val random = SecureRandom()
    private val entries = ConcurrentHashMap<String, Entry>()
    private val ttlMs = 2 * 60 * 1000L

    fun start(nowMs: Long = System.currentTimeMillis()): Start {
        cleanup(nowMs)
        val id = UUID.randomUUID().toString().replace("-", "")
        val secretBytes = ByteArray(24).also { random.nextBytes(it) }
        val secret = Base64.getUrlEncoder().withoutPadding().encodeToString(secretBytes)
        val base = publicUrl.trim().trimEnd('/')
        val payload = "$base/qr-login?id=$id&secret=$secret"
        entries[id] = Entry(secret, nowMs + ttlMs)
        return Start(id, secret, payload, ttlMs / 1000, QrCodePng.base64(payload, 340))
    }

    fun poll(id: String, secret: String, nowMs: Long = System.currentTimeMillis()): PollResult {
        val entry = entries[id] ?: return PollResult.Expired
        if (entry.secret != secret || entry.expiresAtMs < nowMs || entry.consumed) return PollResult.Expired
        val approver = entry.approvedBy ?: return PollResult.Pending
        synchronized(entry) {
            if (entry.consumed) return PollResult.Expired
            entry.consumed = true
            entries.remove(id, entry)
        }
        return PollResult.Approved(approver)
    }

    fun approve(id: String, secret: String, userId: UUID, nowMs: Long = System.currentTimeMillis()): Boolean {
        val entry = entries[id] ?: return false
        if (entry.secret != secret || entry.expiresAtMs < nowMs || entry.consumed) return false
        entry.approvedBy = userId
        return true
    }

    private fun cleanup(nowMs: Long) {
        if (entries.size > 5000) entries.entries.removeIf { it.value.expiresAtMs < nowMs }
    }
}

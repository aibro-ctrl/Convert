package chat.convert.backend.auth

import chat.convert.backend.repo.ServiceException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Anti-bot protection for public registration.
 *
 * The server issues a random, short-lived, single-use challenge. To register, the client must find
 * a nonce such that SHA-256("<challenge>:<nonce>") starts with [difficulty] zero hex digits. This
 * makes bulk account creation computationally expensive without requiring a third-party captcha or
 * collecting personal data. Per-IP sliding-window limits additionally cap challenge issuance and
 * registration attempts. Challenges are consumed after a successful registration.
 */
class RegistrationGuard(
    private val difficulty: Int = 4,
    private val challengeTtlMs: Long = 5 * 60 * 1000L,
    private val maxChallengesPerWindow: Int = 60,
    private val challengeWindowMs: Long = 60 * 1000L,
    private val maxAttemptsPerWindow: Int = 20,
    private val attemptWindowMs: Long = 10 * 60 * 1000L,
) {
    private data class Challenge(val ip: String, val expiresAtMs: Long)

    private val random = SecureRandom()
    private val challenges = ConcurrentHashMap<String, Challenge>()
    private val challengeTimestamps = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val attemptTimestamps = ConcurrentHashMap<String, ArrayDeque<Long>>()

    val powDifficulty: Int get() = difficulty

    data class IssuedChallenge(val challenge: String, val difficulty: Int, val expiresInSeconds: Long)

    fun issue(ip: String, nowMs: Long = System.currentTimeMillis()): IssuedChallenge {
        cleanup(nowMs)
        synchronized(challengeTimestamps) {
            val window = challengeTimestamps.getOrPut(ip) { ArrayDeque() }
            prune(window, nowMs - challengeWindowMs)
            if (window.size >= maxChallengesPerWindow) {
                throw ServiceException(429, "Слишком много запросов на регистрацию. Попробуйте через минуту.", "REGISTER_RATE_LIMITED")
            }
            window.addLast(nowMs)
        }
        val bytes = ByteArray(24).also { random.nextBytes(it) }
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        challenges[token] = Challenge(ip, nowMs + challengeTtlMs)
        if (challenges.size > 50_000) cleanup(nowMs)
        return IssuedChallenge(token, difficulty, challengeTtlMs / 1000)
    }

    fun verify(
        ip: String,
        challenge: String?,
        nonce: String?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(attemptTimestamps) {
            val window = attemptTimestamps.getOrPut(ip) { ArrayDeque() }
            prune(window, nowMs - attemptWindowMs)
            if (window.size >= maxAttemptsPerWindow) {
                throw ServiceException(429, "Слишком много попыток регистрации. Попробуйте позже.", "REGISTER_RATE_LIMITED")
            }
            window.addLast(nowMs)
        }
        if (difficulty <= 0) return
        val token = challenge?.trim().orEmpty()
        val value = nonce?.trim().orEmpty()
        if (token.isEmpty() || value.isEmpty() || value.length > 64) {
            throw ServiceException(400, "Не удалось подтвердить, что регистрация выполняется человеком. Обновите страницу и попробуйте снова.", "ANTIBOT_FAILED")
        }
        val stored = challenges[token]
        if (stored == null || stored.ip != ip || stored.expiresAtMs < nowMs) {
            if (stored != null && stored.expiresAtMs < nowMs) challenges.remove(token, stored)
            throw ServiceException(400, "Проверка регистрации устарела. Попробуйте ещё раз.", "ANTIBOT_EXPIRED")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest("$token:$value".toByteArray(Charsets.UTF_8))
        if (!hasLeadingZeroNibbles(digest, difficulty)) {
            throw ServiceException(400, "Не удалось подтвердить, что регистрация выполняется человеком. Попробуйте ещё раз.", "ANTIBOT_FAILED")
        }
        // Single-use: a solved challenge cannot be replayed for another account.
        if (!challenges.remove(token, stored)) {
            throw ServiceException(400, "Проверка регистрации уже использована. Попробуйте ещё раз.", "ANTIBOT_EXPIRED")
        }
    }

    private fun hasLeadingZeroNibbles(digest: ByteArray, nibbles: Int): Boolean {
        var remaining = nibbles
        for (b in digest) {
            if (remaining <= 0) return true
            val byteValue = b.toInt() and 0xFF
            if (remaining >= 2) {
                if (byteValue != 0) return false
                remaining -= 2
            } else {
                if ((byteValue ushr 4) != 0) return false
                remaining -= 1
            }
        }
        return remaining <= 0
    }

    private fun prune(window: ArrayDeque<Long>, cutoffMs: Long) {
        while (window.isNotEmpty() && window.first() < cutoffMs) window.removeFirst()
    }

    private fun cleanup(nowMs: Long) {
        if (challenges.isNotEmpty()) {
            challenges.entries.removeIf { it.value.expiresAtMs < nowMs }
        }
        challengeTimestamps.entries.removeIf { (_, w) -> synchronized(challengeTimestamps) { prune(w, nowMs - challengeWindowMs); w.isEmpty() } }
        attemptTimestamps.entries.removeIf { (_, w) -> synchronized(attemptTimestamps) { prune(w, nowMs - attemptWindowMs); w.isEmpty() } }
    }
}

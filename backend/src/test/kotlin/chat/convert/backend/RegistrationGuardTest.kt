package chat.convert.backend

import chat.convert.backend.auth.RegistrationGuard
import chat.convert.backend.repo.ServiceException
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RegistrationGuardTest {
    private fun solve(challenge: String, difficulty: Int): String {
        var nonce = 0L
        while (true) {
            val digest = MessageDigest.getInstance("SHA-256").digest("$challenge:$nonce".toByteArray())
            var ok = true
            var remaining = difficulty
            for (b in digest) {
                if (remaining <= 0) break
                val v = b.toInt() and 0xFF
                if (remaining >= 2) {
                    if (v != 0) { ok = false; break }
                    remaining -= 2
                } else {
                    if ((v ushr 4) != 0) { ok = false; break }
                    remaining -= 1
                }
            }
            if (ok && remaining <= 0) return nonce.toString()
            nonce++
        }
    }

    @Test
    fun `challenge must be solved and is single use`() {
        val guard = RegistrationGuard(difficulty = 2)
        val now = 1_000_000L
        val issued = guard.issue("1.2.3.4", now)
        assertEquals(2, issued.difficulty)

        val wrong = assertFailsWith<ServiceException> { guard.verify("1.2.3.4", issued.challenge, "0", now + 1) }
        assertEquals("ANTIBOT_FAILED", wrong.code)

        val nonce = solve(issued.challenge, 2)
        guard.verify("1.2.3.4", issued.challenge, nonce, now + 2)

        val replay = assertFailsWith<ServiceException> { guard.verify("1.2.3.4", issued.challenge, nonce, now + 3) }
        assertEquals("ANTIBOT_EXPIRED", replay.code)
    }

    @Test
    fun `challenge is bound to the issuing ip and expires`() {
        val guard = RegistrationGuard(difficulty = 2, challengeTtlMs = 1000)
        val issued = guard.issue("1.2.3.4", 10_000)
        val nonce = solve(issued.challenge, 2)
        assertFailsWith<ServiceException> { guard.verify("5.6.7.8", issued.challenge, nonce, 10_001) }
        val expired = guard.issue("1.2.3.4", 20_000)
        val nonce2 = solve(expired.challenge, 2)
        assertFailsWith<ServiceException> { guard.verify("1.2.3.4", expired.challenge, nonce2, 30_000) }
    }
}

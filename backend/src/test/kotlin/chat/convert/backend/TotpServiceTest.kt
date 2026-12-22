package chat.convert.backend

import chat.convert.backend.auth.QrLoginService
import chat.convert.backend.auth.TotpService
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TotpServiceTest {
    @Test
    fun `totp matches rfc 6238 test vector and rejects wrong codes`() {
        val secret = TotpService.base32Encode("12345678901234567890".encodeToByteArray())
        assertEquals("287082", TotpService.codeAt(secret, 59L))
        assertTrue(TotpService.verifyCode(secret, "287082", 59L))
        assertTrue(TotpService.verifyCode(secret, "287082", 59L + 30L))
        assertFalse(TotpService.verifyCode(secret, "000000", 59L))
        assertFalse(TotpService.verifyCode(secret, "28708", 59L))
    }

    @Test
    fun `qr login requires approval and is single use`() {
        val service = QrLoginService("https://chat.example")
        val start = service.start(1_000_000L)
        assertTrue(start.payload.startsWith("https://chat.example/qr-login?id="))
        assertTrue(service.poll(start.id, start.secret, 1_000_001L) is QrLoginService.PollResult.Pending)
        val userId = UUID.randomUUID()
        assertFalse(service.approve(start.id, "wrong", userId, 1_000_002L))
        assertTrue(service.approve(start.id, start.secret, userId, 1_000_003L))
        val approved = service.poll(start.id, start.secret, 1_000_004L)
        assertTrue(approved is QrLoginService.PollResult.Approved && approved.userId == userId)
        assertTrue(service.poll(start.id, start.secret, 1_000_005L) is QrLoginService.PollResult.Expired)
    }
}

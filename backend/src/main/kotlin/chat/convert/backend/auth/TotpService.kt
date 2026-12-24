package chat.convert.backend.auth

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.queryOne
import chat.convert.backend.repo.ServiceException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 6238 TOTP (SHA-1, 6 digits, 30 s) compatible with Google Authenticator, Aegis, 1Password, etc.
 * Secret provisioning is confirmed with a live code before login starts requiring it.
 */
class TotpService(private val db: Db, ensureSchema: Boolean = true) {
    private val random = SecureRandom()

    init {
        if (ensureSchema) db.tx { c ->
            c.exec("""create table if not exists user_totp (
                user_id uuid primary key,
                secret text not null,
                confirmed boolean not null default false,
                created_at timestamptz not null default now(),
                confirmed_at timestamptz
            )""")
        }
    }

    data class Setup(val secret: String, val otpauthUri: String, val qrPngBase64: String)

    fun isEnabled(userId: UUID): Boolean = db.readOnly { c ->
        c.queryOne("select confirmed from user_totp where user_id = ?", userId) { it.getBoolean("confirmed") } == true
    }

    fun beginSetup(userId: UUID, username: String): Setup {
        if (isEnabled(userId)) throw ServiceException(409, "Двухфакторная аутентификация уже включена", "TOTP_ALREADY_ENABLED")
        val secret = base32Encode(ByteArray(20).also { random.nextBytes(it) })
        db.tx { c ->
            c.exec(
                """insert into user_totp (user_id, secret, confirmed, created_at, confirmed_at)
                   values (?, ?, false, now(), null)
                   on conflict (user_id) do update set secret = excluded.secret, confirmed = false, created_at = now(), confirmed_at = null""",
                userId, secret,
            )
        }
        val label = URLEncoder.encode("Convert:$username", Charsets.UTF_8).replace("+", "%20")
        val uri = "otpauth://totp/$label?secret=$secret&issuer=Convert&algorithm=SHA1&digits=6&period=30"
        return Setup(secret, uri, QrCodePng.base64(uri, 360))
    }

    fun confirm(userId: UUID, code: String): Boolean {
        val secret = pendingSecret(userId) ?: return false
        if (!verifyCode(secret, code, Instant.now().epochSecond)) return false
        db.tx { c -> c.exec("update user_totp set confirmed = true, confirmed_at = now() where user_id = ?", userId) }
        return true
    }

    fun disable(userId: UUID, code: String): Boolean {
        val secret = confirmedSecret(userId) ?: return false
        if (!verifyCode(secret, code, Instant.now().epochSecond)) return false
        db.tx { c -> c.exec("delete from user_totp where user_id = ?", userId) }
        return true
    }

    /** Returns true when the user has no confirmed TOTP, or the supplied code is valid. */
    fun verifyForLogin(userId: UUID, code: String): Boolean {
        val secret = confirmedSecret(userId) ?: return true
        return verifyCode(secret, code, Instant.now().epochSecond)
    }

    fun requires(userId: UUID): Boolean = confirmedSecret(userId) != null

    private fun confirmedSecret(userId: UUID): String? = db.readOnly { c ->
        c.queryOne("select secret from user_totp where user_id = ? and confirmed = true", userId) { it.getString("secret") }
    }

    private fun pendingSecret(userId: UUID): String? = db.readOnly { c ->
        c.queryOne("select secret from user_totp where user_id = ? and confirmed = false", userId) { it.getString("secret") }
    }

    companion object {
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        fun base32Encode(bytes: ByteArray): String {
            val out = StringBuilder((bytes.size * 8 + 4) / 5)
            var buffer = 0
            var bits = 0
            for (b in bytes) {
                buffer = (buffer shl 8) or (b.toInt() and 0xFF)
                bits += 8
                while (bits >= 5) {
                    out.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                    bits -= 5
                }
            }
            if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
            return out.toString()
        }

        fun base32Decode(text: String): ByteArray {
            val clean = text.trim().replace(" ", "").replace("=", "").uppercase()
            val out = ArrayList<Byte>(clean.length * 5 / 8)
            var buffer = 0
            var bits = 0
            for (ch in clean) {
                val value = ALPHABET.indexOf(ch)
                if (value < 0) continue
                buffer = (buffer shl 5) or value
                bits += 5
                if (bits >= 8) {
                    out.add(((buffer shr (bits - 8)) and 0xFF).toByte())
                    bits -= 8
                }
            }
            return out.toByteArray()
        }

        fun codeAt(secret: String, epochSeconds: Long): String {
            val key = base32Decode(secret)
            val counter = epochSeconds / 30
            val msg = ByteArray(8)
            var value = counter
            for (i in 7 downTo 0) {
                msg[i] = (value and 0xFF).toByte()
                value = value shr 8
            }
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            val hash = mac.doFinal(msg)
            val offset = hash[hash.size - 1].toInt() and 0x0F
            val binary = ((hash[offset].toInt() and 0x7F) shl 24) or
                ((hash[offset + 1].toInt() and 0xFF) shl 16) or
                ((hash[offset + 2].toInt() and 0xFF) shl 8) or
                (hash[offset + 3].toInt() and 0xFF)
            return (binary % 1_000_000).toString().padStart(6, '0')
        }

        fun verifyCode(secret: String, code: String, epochSeconds: Long, skewSteps: Int = 1): Boolean {
            val normalized = code.trim().replace(" ", "")
            if (!Regex("^\\d{6}$").matches(normalized)) return false
            for (step in -skewSteps..skewSteps) {
                val expected = codeAt(secret, epochSeconds + step * 30L)
                if (MessageDigest.isEqual(expected.toByteArray(), normalized.toByteArray())) return true
            }
            return false
        }
    }
}

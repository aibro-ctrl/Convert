package chat.convert.shared.e2ee

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKeyFactory
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

actual object E2eeCrypto {
    private val random = SecureRandom()

    private fun ecGenerator() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
    private fun privateKey(b64: String): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(E2eeB64.decode(b64)))
    private fun publicKey(b64: String): PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(E2eeB64.decode(b64)))

    actual fun generateSigningKeyPair(): Pair<String, String> {
        val pair = ecGenerator().generateKeyPair()
        return E2eeB64.encode(pair.public.encoded) to E2eeB64.encode(pair.private.encoded)
    }

    actual fun sign(privateKey: String, message: ByteArray): String {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(privateKey(privateKey))
        sig.update(message)
        return E2eeB64.encode(sig.sign())
    }

    actual fun verify(publicKey: String, message: ByteArray, signature: String): Boolean = runCatching {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initVerify(publicKey(publicKey))
        sig.update(message)
        sig.verify(E2eeB64.decode(signature))
    }.getOrDefault(false)

    actual fun generateAgreementKeyPair(): Pair<String, String> {
        val pair = ecGenerator().generateKeyPair()
        return E2eeB64.encode(pair.public.encoded) to E2eeB64.encode(pair.private.encoded)
    }

    actual fun agree(privateKey: String, publicKey: String): ByteArray {
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(privateKey(privateKey))
        ka.doPhase(publicKey(publicKey), true)
        return ka.generateSecret()
    }

    actual fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    actual fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(plaintext)
    }

    actual fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    actual fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
        mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        val out = ByteArray(length)
        var prev = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(prev)
            mac.update(info)
            mac.update(counter.toByte())
            prev = mac.doFinal()
            val take = minOf(prev.size, length - offset)
            System.arraycopy(prev, 0, out, offset, take)
            offset += take
            counter++
        }
        return out
    }

    actual fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    actual fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray {
        val spec = PBEKeySpec(password.decodeToString().toCharArray(), salt, iterations.coerceAtLeast(1), length * 8)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded } finally { spec.clearPassword() }
    }
}

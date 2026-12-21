package chat.convert.shared.mesh

import com.google.crypto.tink.subtle.Ed25519Verify
import java.security.MessageDigest

actual object MeshCrypto {
    actual fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    actual fun verifyEd25519(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        return runCatching {
            Ed25519Verify(publicKey).verify(signature, message)
            true
        }.getOrDefault(false)
    }
}

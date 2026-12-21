package chat.convert.shared.mesh

/**
 * Minimal cryptographic primitives needed by the mesh client: SHA-256 and Ed25519 verification.
 *
 * Implementations delegate to vetted platform providers (JDK on desktop, Google Tink on Android);
 * no custom cryptography is implemented in this project. Key generation/signing stays on nodes.
 */
expect object MeshCrypto {
    fun sha256(bytes: ByteArray): ByteArray
    fun verifyEd25519(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

package chat.convert.backend.mesh

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.util.UUID

@Serializable
data class StoredMeshIdentity(
    val serverId: String,
    val privateKey: String,
    val publicKey: String,
    val fingerprint: String,
    val createdAt: String,
)

/**
 * Persistent node identity (Ed25519). The private key never leaves this file and is never logged or
 * published. The file is written atomically with owner-only permissions where the filesystem allows it.
 */
class MeshIdentity private constructor(
    val serverId: String,
    private val privateKey: ByteArray,
    val publicKey: ByteArray,
    val fingerprint: String,
    val createdAt: String,
    val file: Path?,
) {
    private val log = LoggerFactory.getLogger("MeshIdentity")

    fun sign(message: ByteArray): ByteArray = MeshCrypto.sign(privateKey, message)

    fun signRecord(record: ServerRecord): ServerRecord {
        val canonical = record.copy(publicKey = MeshProtocol.b64(publicKey), fingerprint = fingerprint).canonical()
        val signature = MeshProtocol.b64(sign(canonical.signingPayload()))
        return canonical.copy(signature = signature)
    }

    fun signHealth(report: HealthReport): HealthReport {
        val signature = MeshProtocol.b64(sign(report.signingPayload()))
        return report.copy(signature = signature)
    }

    /** Self-check that the persisted private and public halves belong together. */
    fun selfCheck(): Boolean {
        val challenge = "convert-mesh-identity-check:$serverId".toByteArray(Charsets.UTF_8)
        return MeshCrypto.verify(publicKey, challenge, sign(challenge))
    }

    companion object {
        private val log = LoggerFactory.getLogger("MeshIdentity")

        fun loadOrCreate(file: Path, configuredServerId: String? = null, now: Instant = Instant.now()): MeshIdentity {
            val existing = read(file)
            if (existing != null) {
                val identity = fromStored(existing, file)
                require(identity.selfCheck()) { "Mesh identity in $file is corrupted: key pair mismatch" }
                if (!configuredServerId.isNullOrBlank() && configuredServerId != identity.serverId) {
                    log.warn("MESH_SERVER_ID ({}) differs from persisted identity ({}); keeping persisted identity", configuredServerId, identity.serverId)
                }
                return identity
            }
            val serverId = ServerRecord.newId(configuredServerId ?: UUID.randomUUID().toString())
            val (privateSeed, publicKey) = MeshCrypto.generate()
            val stored = StoredMeshIdentity(
                serverId = serverId,
                privateKey = MeshProtocol.b64(privateSeed),
                publicKey = MeshProtocol.b64(publicKey),
                fingerprint = MeshProtocol.fingerprint(publicKey),
                createdAt = now.toString(),
            )
            write(file, stored)
            log.info("Generated new mesh node identity {} ({}) in {}", serverId, stored.fingerprint, file)
            return MeshIdentity(serverId, privateSeed, publicKey, stored.fingerprint, stored.createdAt, file)
        }

        private fun read(file: Path): StoredMeshIdentity? {
            if (!Files.isRegularFile(file)) return null
            return runCatching { meshJson.decodeFromString<StoredMeshIdentity>(Files.readString(file)) }
                .getOrElse { error -> throw IllegalStateException("Cannot read mesh identity file $file: ${error.message}", error) }
        }

        private fun fromStored(stored: StoredMeshIdentity, file: Path): MeshIdentity {
            val priv = runCatching { MeshProtocol.unb64(stored.privateKey) }.getOrElse { throw IllegalStateException("Invalid mesh private key in $file") }
            val pub = runCatching { MeshProtocol.unb64(stored.publicKey) }.getOrElse { throw IllegalStateException("Invalid mesh public key in $file") }
            require(priv.size == 32 && pub.size == 32) { "Invalid mesh key length in $file" }
            require(stored.fingerprint == MeshProtocol.fingerprint(pub)) { "Mesh identity fingerprint mismatch in $file" }
            return MeshIdentity(stored.serverId, priv, pub, stored.fingerprint, stored.createdAt, file)
        }

        private fun write(file: Path, stored: StoredMeshIdentity) {
            val parent = file.toAbsolutePath().parent
            if (parent != null) Files.createDirectories(parent)
            val tmp = file.resolveSibling(file.fileName.toString() + ".tmp")
            Files.writeString(tmp, meshJson.encodeToString(stored))
            runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
            }
            runCatching { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")) }
        }
    }
}

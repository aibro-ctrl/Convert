package chat.convert.shared.e2ee

import chat.convert.shared.network.ConvertApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Base64url (no padding) helpers shared by Web and Kotlin clients. */
object E2eeB64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encode(bytes: ByteArray): String {
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xFF else -1
            sb.append(ALPHABET[b0 shr 2])
            sb.append(ALPHABET[((b0 and 0x03) shl 4) or (if (b1 >= 0) b1 shr 4 else 0)])
            if (b1 >= 0) sb.append(ALPHABET[((b1 and 0x0F) shl 2) or (if (b2 >= 0) b2 shr 6 else 0)])
            if (b2 >= 0) sb.append(ALPHABET[b2 and 0x3F])
            i += 3
        }
        return sb.toString()
    }

    fun decode(value: String): ByteArray {
        val clean = value.trim().trimEnd('=').replace('+', '-').replace('/', '_')
        val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val v = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '-' -> 62
                '_' -> 63
                else -> continue
            }
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}

@Serializable data class E2eeSignedPrekey(val keyId: Int, val publicKey: String, val signature: String)
@Serializable data class E2eeOneTimePrekey(val keyId: Int, val publicKey: String)
@Serializable data class E2eeRegisterBody(
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: E2eeSignedPrekey,
    val oneTimePrekeys: List<E2eeOneTimePrekey> = emptyList(),
)
@Serializable data class E2eeDeviceDto(
    val deviceId: Int,
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: E2eeSignedPrekey,
    val oneTimePrekeyCount: Int = 0,
    val createdAt: String = "",
    val updatedAt: String = "",
    val revokedAt: String? = null,
)
@Serializable data class E2eeDevicesResponse(val devices: List<E2eeDeviceDto> = emptyList())
@Serializable data class E2eePrekeyBundle(
    val userId: String,
    val deviceId: Int,
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: E2eeSignedPrekey,
    val oneTimePrekey: E2eeOneTimePrekey? = null,
)
@Serializable data class E2eeBundlesResponse(val userId: String, val bundles: List<E2eePrekeyBundle> = emptyList())
@Serializable data class E2eePrekeysBody(val oneTimePrekeys: List<E2eeOneTimePrekey>)

@Serializable data class E2eeBackupBody(
    val ciphertext: String,
    val nonce: String,
    val salt: String,
    val kdf: String,
    val iterations: Int,
    val updatedAt: String = "",
)
@Serializable data class E2eeBackupResponse(val backup: E2eeBackupBody? = null)

@Serializable
data class E2eeAttachmentRef(
    val id: String,
    val key: String,
    val iv: String,
    val fileName: String? = null,
    val contentType: String? = null,
)

@Serializable
data class E2eePayload(
    val kind: String = "message",
    val text: String = "",
    val type: String = "text",
    val attachments: List<E2eeAttachmentRef> = emptyList(),
    val callKey: String? = null,
)

@Serializable
data class E2eeDeviceEnvelope(
    val userId: String,
    val deviceId: Int,
    val epk: String,
    val spkId: Int,
    val opkId: Int? = null,
    val iv: String,
    val ct: String,
)

@Serializable
data class E2eeEnvelope(
    val c: String = E2eeProtocol.VERSION,
    val senderUserId: String,
    val senderDeviceId: Int,
    val envelopes: List<E2eeDeviceEnvelope>,
)

@Serializable
data class E2eeCallKeyBody(val envelopes: List<E2eeDeviceEnvelope> = emptyList())
@Serializable
data class E2eeCallKeyResponse(val callId: String, val envelopes: List<E2eeDeviceEnvelope> = emptyList())

@Serializable
data class StoredPrekey(val keyId: Int, val publicKey: String, val privateKey: String)

@Serializable
data class StoredE2eeDevice(
    val deviceId: Int,
    val registrationId: Int,
    val identityPublic: String,
    val identityPrivate: String,
    val signedPrekeyId: Int,
    val signedPrekeyPublic: String,
    val signedPrekeyPrivate: String,
    val oneTimePrekeys: List<StoredPrekey> = emptyList(),
)

/** Optional encrypted app state (e.g. device keys) storage. Never stores plaintext on the server. */
interface E2eeStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
}

class InMemoryE2eeStorage : E2eeStorage {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String) { map[key] = value }
}

object E2eeProtocol {
    const val VERSION = "convert.e2ee.v1"
    const val INFO = "convert-e2ee-v1"
    const val DEVICE_KEY = "e2ee_device_v1"
    const val BACKUP_DEVICES_KEY = "e2ee_backup_devices_v1"
    const val BACKUP_KDF = "pbkdf2-sha256"
    const val BACKUP_ITERATIONS = 210_000
    const val PREKEY_COUNT = 20
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
}

expect object E2eeCrypto {
    /** ECDSA P-256 key pair as (public SPKI base64url, private PKCS8 base64url). */
    fun generateSigningKeyPair(): Pair<String, String>
    fun sign(privateKey: String, message: ByteArray): String
    fun verify(publicKey: String, message: ByteArray, signature: String): Boolean
    /** ECDH P-256 key pair as (public SPKI base64url, private PKCS8 base64url). */
    fun generateAgreementKeyPair(): Pair<String, String>
    fun agree(privateKey: String, publicKey: String): ByteArray
    fun randomBytes(size: Int): ByteArray
    fun aesGcmEncrypt(key: ByteArray, iv: ByteArray, plaintext: ByteArray): ByteArray
    fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray
    fun sha256(data: ByteArray): ByteArray
    fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, length: Int): ByteArray
}

data class E2eeEncryptedAttachment(val key: String, val iv: String, val ciphertext: ByteArray)

/**
 * Client-side envelope encryption (unaudited baseline).
 * Protocol: per-device ephemeral ECDH P-256 against the device signed prekey (+ optional one-time prekey),
 * HKDF-SHA256 and AES-256-GCM. Identity keys are ECDSA P-256 and sign prekeys. The server only sees
 * per-device ciphertext envelopes and public prekeys. This is not a replacement for an audited
 * Signal/MLS implementation and the UI must not label it as audited E2EE.
 */
class E2eeClient(
    private val api: ConvertApi,
    private val storage: E2eeStorage,
    private val key: String = E2eeProtocol.DEVICE_KEY,
) {
    private fun loadDevice(): StoredE2eeDevice? = storage.get(key)?.let { runCatching { E2eeProtocol.json.decodeFromString<StoredE2eeDevice>(it) }.getOrNull() }
    private fun saveDevice(device: StoredE2eeDevice) { storage.put(key, E2eeProtocol.json.encodeToString(device)) }

    /** Ephemeral login password used to unlock/write the encrypted device-key backup; never persisted. */
    private var backupPassphrase: String? = null
    private var backupUploadedForDeviceId: Int? = null

    /** Call right after password login/registration. QR-only sessions have no password and cannot unlock the backup. */
    fun primeBackupPassword(password: String) { backupPassphrase = password; backupUploadedForDeviceId = null }
    fun clearBackupPassword() { backupPassphrase = null; backupUploadedForDeviceId = null }
    fun hasBackupPassword(): Boolean = backupPassphrase != null

    private fun loadCachedBackupDevices(): List<StoredE2eeDevice> =
        storage.get(E2eeProtocol.BACKUP_DEVICES_KEY)?.let {
            runCatching { E2eeProtocol.json.decodeFromString<List<StoredE2eeDevice>>(it) }.getOrNull()
        }.orEmpty()

    private fun saveCachedBackupDevices(devices: List<StoredE2eeDevice>) {
        storage.put(E2eeProtocol.BACKUP_DEVICES_KEY, E2eeProtocol.json.encodeToString(devices))
    }

    private fun decryptBackup(body: E2eeBackupBody, password: String): List<StoredE2eeDevice>? = runCatching {
        require(body.kdf == E2eeProtocol.BACKUP_KDF)
        val key = E2eeCrypto.pbkdf2Sha256(password.encodeToByteArray(), E2eeB64.decode(body.salt), body.iterations, 32)
        val plain = E2eeCrypto.aesGcmDecrypt(key, E2eeB64.decode(body.nonce), E2eeB64.decode(body.ciphertext))
        E2eeProtocol.json.decodeFromString<List<StoredE2eeDevice>>(plain.decodeToString())
    }.getOrNull()

    private fun encryptBackup(devices: List<StoredE2eeDevice>, password: String): E2eeBackupBody {
        val salt = E2eeCrypto.randomBytes(16)
        val nonce = E2eeCrypto.randomBytes(12)
        val key = E2eeCrypto.pbkdf2Sha256(password.encodeToByteArray(), salt, E2eeProtocol.BACKUP_ITERATIONS, 32)
        val plain = E2eeProtocol.json.encodeToString(devices).encodeToByteArray()
        val ciphertext = E2eeCrypto.aesGcmEncrypt(key, nonce, plain)
        return E2eeBackupBody(
            ciphertext = E2eeB64.encode(ciphertext),
            nonce = E2eeB64.encode(nonce),
            salt = E2eeB64.encode(salt),
            kdf = E2eeProtocol.BACKUP_KDF,
            iterations = E2eeProtocol.BACKUP_ITERATIONS,
        )
    }

    /**
     * Merges this device's private keys into the user's encrypted key backup. The backup is encrypted
     * under a PBKDF2 key derived from the login password, so another device can unlock history that was
     * encrypted for an older device before that device is online again. The server stores only ciphertext.
     */
    private suspend fun syncBackup(current: StoredE2eeDevice): Boolean {
        val password = backupPassphrase ?: return false
        if (backupUploadedForDeviceId == current.deviceId) return true
        val existing = try { api.e2eeBackupGet() } catch (e: Exception) { return false }
        val existingDevices = if (existing == null) emptyList() else decryptBackup(existing, password) ?: return false
        val merged = existingDevices.filter { it.deviceId != current.deviceId } + current
        saveCachedBackupDevices(merged)
        val saved = runCatching { api.e2eeBackupPut(encryptBackup(merged, password)) }.isSuccess
        if (saved) backupUploadedForDeviceId = current.deviceId
        return saved
    }

    /** Confirms a password on an already-restored session and uploads this device's keys into the backup. */
    suspend fun backupCurrentDevice(): Boolean = loadDevice()?.let { syncBackup(it) } ?: false

    /** Re-encrypts the cached device-key backup after a password change. */
    suspend fun changeBackupPassword(newPassword: String) {
        if (backupPassphrase == null) return
        backupPassphrase = newPassword
        backupUploadedForDeviceId = null
        loadDevice()?.let { runCatching { syncBackup(it) } }
    }

    private fun decryptionDevices(): List<StoredE2eeDevice> {
        val result = ArrayList<StoredE2eeDevice>()
        loadDevice()?.let { result += it }
        loadCachedBackupDevices().forEach { old -> if (result.none { it.deviceId == old.deviceId }) result += old }
        return result
    }

    fun currentDeviceId(): Int? = loadDevice()?.deviceId

    /** Creates or loads the local device keys and publishes public material to the home server. */
    suspend fun ensureRegistered(): StoredE2eeDevice {
        var device = loadDevice()
        val createdNew = device == null
        if (device == null) {
            val (identityPub, identityPriv) = E2eeCrypto.generateSigningKeyPair()
            val (spkPub, spkPriv) = E2eeCrypto.generateAgreementKeyPair()
            val spkId = 1 + (E2eeCrypto.randomBytes(2).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) } % 1_000_000)
            val prekeys = (1..E2eeProtocol.PREKEY_COUNT).map { id ->
                val (pub, priv) = E2eeCrypto.generateAgreementKeyPair()
                StoredPrekey(id, pub, priv)
            }
            val deviceId = 1 + (E2eeCrypto.randomBytes(3).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) } % 900_000)
            val registrationId = (E2eeCrypto.randomBytes(2).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) } % 16_000)
            device = StoredE2eeDevice(deviceId, registrationId, identityPub, identityPriv, spkId, spkPub, spkPriv, prekeys)
            saveDevice(device)
        }
        // Existing devices must not re-upload one-time prekeys the server already consumed.
        val existing = if (createdNew) null else runCatching { api.e2eeDevices().firstOrNull { it.deviceId == device!!.deviceId } }.getOrNull()
        if (createdNew || existing == null) {
            val signature = E2eeCrypto.sign(device.identityPrivate, device.signedPrekeyPublic.encodeToByteArray())
            val body = E2eeRegisterBody(
                registrationId = device.registrationId,
                identityKey = device.identityPublic,
                signedPrekey = E2eeSignedPrekey(device.signedPrekeyId, device.signedPrekeyPublic, signature),
                oneTimePrekeys = device.oneTimePrekeys.map { E2eeOneTimePrekey(it.keyId, it.publicKey) },
            )
            api.registerE2eeDevice(device.deviceId, body)
        } else if (existing.oneTimePrekeyCount <= 5) {
            var maxId = device.oneTimePrekeys.maxOfOrNull { it.keyId } ?: 0
            val fresh = (1..E2eeProtocol.PREKEY_COUNT).map {
                maxId += 1
                val (pub, priv) = E2eeCrypto.generateAgreementKeyPair()
                StoredPrekey(maxId, pub, priv)
            }
            device = device.copy(oneTimePrekeys = device.oneTimePrekeys + fresh)
            saveDevice(device)
            api.addE2eePrekeys(device.deviceId, fresh.map { E2eeOneTimePrekey(it.keyId, it.publicKey) })
        }
        if (backupPassphrase != null) runCatching { syncBackup(device) }
        return device
    }

    private fun deriveWrapKey(
        ephemeralPrivate: String,
        bundle: E2eePrekeyBundle,
    ): ByteArray {
        var ikm = E2eeCrypto.agree(ephemeralPrivate, bundle.signedPrekey.publicKey)
        bundle.oneTimePrekey?.let { opk -> ikm += E2eeCrypto.agree(ephemeralPrivate, opk.publicKey) }
        val salt = E2eeCrypto.sha256("${bundle.userId}:${bundle.deviceId}:${bundle.signedPrekey.keyId}:${bundle.oneTimePrekey?.keyId ?: 0}".encodeToByteArray()).copyOf(32)
        return E2eeCrypto.hkdfSha256(ikm, salt, E2eeProtocol.INFO.encodeToByteArray(), 32)
    }

    private fun aad(userId: String, deviceId: Int): ByteArray = "convert.e2ee.v1|$userId|$deviceId".encodeToByteArray()

    private fun deviceEnvelope(plaintext: ByteArray, bundle: E2eePrekeyBundle): E2eeDeviceEnvelope {
        val signed = E2eeCrypto.verify(bundle.identityKey, bundle.signedPrekey.publicKey.encodeToByteArray(), bundle.signedPrekey.signature)
        if (!signed) throw IllegalStateException("Invalid signed prekey signature for device ${bundle.deviceId}")
        val (ephPub, ephPriv) = E2eeCrypto.generateAgreementKeyPair()
        val wrapKey = deriveWrapKey(ephPriv, bundle)
        val iv = E2eeCrypto.randomBytes(12)
        val ct = E2eeCrypto.aesGcmEncrypt(wrapKey, iv, plaintext)
        return E2eeDeviceEnvelope(
            userId = bundle.userId,
            deviceId = bundle.deviceId,
            epk = ephPub,
            spkId = bundle.signedPrekey.keyId,
            opkId = bundle.oneTimePrekey?.keyId,
            iv = E2eeB64.encode(iv),
            ct = E2eeB64.encode(ct),
        )
    }

    /** Wraps [plaintext] for each bundle. Caller passes all bundles (typically one per device per user). */
    fun wrapForBundles(plaintext: ByteArray, bundles: List<E2eePrekeyBundle>): List<E2eeDeviceEnvelope> =
        bundles.map { deviceEnvelope(plaintext, it) }

    /** Encrypts a message payload for conversation members. Returns null when some member has no E2EE device. */
    suspend fun encryptForMembers(memberIds: List<String>, payload: E2eePayload): String? {
        val device = ensureRegistered()
        val senderUserId = api.userId ?: return null
        val plaintext = E2eeProtocol.json.encodeToString(payload).encodeToByteArray()
        val members = (memberIds + senderUserId).distinct()
        val allBundles = ArrayList<E2eePrekeyBundle>()
        for (memberId in members) {
            val bundles = api.e2eeBundles(memberId).bundles
            if (memberId != senderUserId && bundles.isEmpty()) return null
            if (bundles.isNotEmpty()) allBundles += bundles
        }
        if (allBundles.isEmpty()) return null
        val envelopes = wrapForBundles(plaintext, allBundles)
        return E2eeProtocol.json.encodeToString(E2eeEnvelope(senderUserId = senderUserId, senderDeviceId = device.deviceId, envelopes = envelopes))
    }

    /** True when every other conversation member has at least one registered E2EE device. */
    suspend fun canEncryptForMembers(memberIds: List<String>): Boolean {
        val senderUserId = api.userId ?: return false
        ensureRegistered()
        for (memberId in memberIds.distinct()) {
            if (memberId == senderUserId) continue
            if (api.e2eeBundles(memberId).bundles.isEmpty()) return false
        }
        return memberIds.any { it != senderUserId }
    }

    /** Decrypts an outer envelope for this or a backed-up own device. Returns null for non-envelope content. */
    fun decryptEnvelope(content: String): E2eePayload? {
        if (!content.startsWith("{") || !content.contains(E2eeProtocol.VERSION)) return null
        val outer = runCatching { E2eeProtocol.json.decodeFromString<E2eeEnvelope>(content) }.getOrNull() ?: return null
        val userId = api.userId ?: return null
        for (device in decryptionDevices()) {
            for (env in outer.envelopes) {
                if (env.userId != userId || env.deviceId != device.deviceId) continue
                val payload = runCatching {
                    val salt = E2eeCrypto.sha256("${env.userId}:${env.deviceId}:${env.spkId}:${env.opkId ?: 0}".encodeToByteArray()).copyOf(32)
                    val shared = E2eeCrypto.agree(device.signedPrekeyPrivate, env.epk)
                    val opk = env.opkId?.let { id -> device.oneTimePrekeys.firstOrNull { it.keyId == id } }
                    val opkShared = if (opk != null) E2eeCrypto.agree(opk.privateKey, env.epk) else ByteArray(0)
                    val key = E2eeCrypto.hkdfSha256(shared + opkShared, salt, E2eeProtocol.INFO.encodeToByteArray(), 32)
                    val plain = E2eeCrypto.aesGcmDecrypt(key, E2eeB64.decode(env.iv), E2eeB64.decode(env.ct))
                    E2eeProtocol.json.decodeFromString<E2eePayload>(plain.decodeToString())
                }.getOrNull()
                if (payload != null) return payload
            }
        }
        return null
    }

    suspend fun encryptAttachment(bytes: ByteArray): E2eeEncryptedAttachment {
        val key = E2eeCrypto.randomBytes(32)
        val iv = E2eeCrypto.randomBytes(12)
        val ct = E2eeCrypto.aesGcmEncrypt(key, iv, bytes)
        return E2eeEncryptedAttachment(E2eeB64.encode(key), E2eeB64.encode(iv), ct)
    }

    fun decryptAttachment(ref: E2eeAttachmentRef, ciphertext: ByteArray): ByteArray =
        E2eeCrypto.aesGcmDecrypt(E2eeB64.decode(ref.key), E2eeB64.decode(ref.iv), ciphertext)

    /** Encrypts a call media key for every participant device so the server only relays envelopes. */
    suspend fun encryptCallKey(participantIds: List<String>, callKeyB64: String): List<E2eeDeviceEnvelope> {
        ensureRegistered()
        val payload = E2eePayload(kind = "callKey", callKey = callKeyB64)
        val plaintext = E2eeProtocol.json.encodeToString(payload).encodeToByteArray()
        val bundles = ArrayList<E2eePrekeyBundle>()
        participantIds.distinct().forEach { bundles += api.e2eeBundles(it).bundles }
        return wrapForBundles(plaintext, bundles)
    }

    fun decryptCallKey(envelopes: List<E2eeDeviceEnvelope>): String? {
        val userId = api.userId ?: return null
        for (device in decryptionDevices()) {
            for (env in envelopes) {
                if (env.userId != userId || env.deviceId != device.deviceId) continue
                val payload = runCatching {
                    val salt = E2eeCrypto.sha256("${env.userId}:${env.deviceId}:${env.spkId}:${env.opkId ?: 0}".encodeToByteArray()).copyOf(32)
                    val shared = E2eeCrypto.agree(device.signedPrekeyPrivate, env.epk)
                    val opk = env.opkId?.let { id -> device.oneTimePrekeys.firstOrNull { it.keyId == id } }
                    val opkShared = if (opk != null) E2eeCrypto.agree(opk.privateKey, env.epk) else ByteArray(0)
                    val key = E2eeCrypto.hkdfSha256(shared + opkShared, salt, E2eeProtocol.INFO.encodeToByteArray(), 32)
                    val plain = E2eeCrypto.aesGcmDecrypt(key, E2eeB64.decode(env.iv), E2eeB64.decode(env.ct))
                    E2eeProtocol.json.decodeFromString<E2eePayload>(plain.decodeToString())
                }.getOrNull()
                if (payload?.callKey != null) return payload.callKey
            }
        }
        return null
    }

}

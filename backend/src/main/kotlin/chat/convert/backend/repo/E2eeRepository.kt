package chat.convert.backend.repo

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.time.Instant
import java.util.UUID

@Serializable
data class SignedPreKeyDto(val keyId: Int, val publicKey: String, val signature: String)

@Serializable
data class OneTimePreKeyDto(val keyId: Int, val publicKey: String)

@Serializable
data class RegisterE2eeDeviceRequest(
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: SignedPreKeyDto,
    val oneTimePrekeys: List<OneTimePreKeyDto> = emptyList(),
)

@Serializable
data class E2eeDeviceKeyDto(
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: SignedPreKeyDto,
)

@Serializable
data class E2eeDeviceDto(
    val deviceId: Int,
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: SignedPreKeyDto,
    val oneTimePrekeyCount: Int,
    val createdAt: String,
    val updatedAt: String,
    val revokedAt: String? = null,
)

@Serializable
data class E2eePreKeyBundleDto(
    val userId: String,
    val deviceId: Int,
    val registrationId: Int,
    val identityKey: String,
    val signedPrekey: SignedPreKeyDto,
    val oneTimePrekey: OneTimePreKeyDto? = null,
)

@Serializable
data class E2eeBundlesResponse(val userId: String, val bundles: List<E2eePreKeyBundleDto>)

@Serializable
data class E2eePrekeysRequest(val oneTimePrekeys: List<OneTimePreKeyDto>)

@Serializable
data class E2eeKeyHistoryDto(val id: Long, val deviceId: Int, val event: String, val identityKey: String?, val createdAt: String)

@Serializable
data class E2eeKeyHistoryResponse(val userId: String, val events: List<E2eeKeyHistoryDto>)

@Serializable
data class E2eeBackupRequest(
    val ciphertext: String,
    val nonce: String,
    val salt: String,
    val kdf: String,
    val iterations: Int,
)

@Serializable
data class E2eeBackupDto(
    val ciphertext: String,
    val nonce: String,
    val salt: String,
    val kdf: String,
    val iterations: Int,
    val updatedAt: String,
)

/**
 * Public-key directory for end-to-end encryption. All material stored here is public (identity keys,
 * signed prekeys, one-time prekeys) except the backup blob, which is already encrypted on the client
 * and is stored verbatim. Private keys never reach this repository.
 */
class E2eeRepository(private val db: Db) {

    private fun validateKey(value: String, field: String, max: Int = 2048) {
        val v = value.trim()
        if (v.length !in 16..max || !v.matches(Regex("^[A-Za-z0-9+/_=-]+$"))) {
            throw ServiceException(400, "Некорректный ключ: $field", "INVALID_E2EE_KEY")
        }
    }

    private fun validateDeviceId(deviceId: Int) {
        if (deviceId !in 1..1_000_000) throw ServiceException(400, "Некорректный идентификатор устройства", "INVALID_DEVICE_ID")
    }

    private fun validatePrekeys(keys: List<OneTimePreKeyDto>) {
        if (keys.size > 200) throw ServiceException(400, "Слишком много одноразовых ключей (максимум 200)", "TOO_MANY_PREKEYS")
        if (keys.map { it.keyId }.toSet().size != keys.size) throw ServiceException(400, "Идентификаторы одноразовых ключей должны быть уникальны", "DUPLICATE_PREKEY_ID")
        keys.forEach {
            if (it.keyId !in 1..2_147_483_647) throw ServiceException(400, "Некорректный идентификатор одноразового ключа", "INVALID_PREKEY_ID")
            validateKey(it.publicKey, "oneTimePrekey.publicKey")
        }
    }

    fun registerDevice(userId: UUID, deviceId: Int, req: RegisterE2eeDeviceRequest): E2eeDeviceDto {
        validateDeviceId(deviceId)
        if (req.registrationId !in 0..2_147_483_647) throw ServiceException(400, "Некорректный registrationId", "INVALID_REGISTRATION_ID")
        validateKey(req.identityKey, "identityKey")
        if (req.signedPrekey.keyId !in 1..2_147_483_647) throw ServiceException(400, "Некорректный идентификатор подписанного prekey", "INVALID_PREKEY_ID")
        validateKey(req.signedPrekey.publicKey, "signedPrekey.publicKey")
        validateKey(req.signedPrekey.signature, "signedPrekey.signature")
        validatePrekeys(req.oneTimePrekeys)

        return db.tx { c ->
            val existing = c.queryOne("select identity_key, revoked_at from e2ee_devices where user_id = ? and device_id = ?", userId, deviceId) {
                it.getString("identity_key") to it.instantOrNull("revoked_at")
            }
            if (existing != null && existing.second != null) {
                throw ServiceException(409, "Устройство отозвано; зарегистрируйте новый deviceId", "DEVICE_REVOKED")
            }
            val identity = req.identityKey.trim()
            if (existing == null) {
                c.exec(
                    """insert into e2ee_devices (user_id, device_id, registration_id, identity_key, signed_prekey_id, signed_prekey_public, signed_prekey_signature)
                       values (?, ?, ?, ?, ?, ?, ?)""",
                    userId, deviceId, req.registrationId, identity, req.signedPrekey.keyId, req.signedPrekey.publicKey.trim(), req.signedPrekey.signature.trim(),
                )
                history(c, userId, deviceId, "registered", identity)
            } else {
                if (existing.first != identity) history(c, userId, deviceId, "identity_changed", identity)
                c.exec(
                    """update e2ee_devices set registration_id = ?, identity_key = ?, signed_prekey_id = ?, signed_prekey_public = ?,
                           signed_prekey_signature = ?, updated_at = now() where user_id = ? and device_id = ?""",
                    req.registrationId, identity, req.signedPrekey.keyId, req.signedPrekey.publicKey.trim(), req.signedPrekey.signature.trim(), userId, deviceId,
                )
            }
            upsertPrekeys(c, userId, deviceId, req.oneTimePrekeys)
            loadDevice(c, userId, deviceId) ?: throw ServiceException(500, "Не удалось сохранить устройство")
        }
    }

    fun addPrekeys(userId: UUID, deviceId: Int, keys: List<OneTimePreKeyDto>): E2eeDeviceDto {
        validateDeviceId(deviceId)
        validatePrekeys(keys)
        if (keys.isEmpty()) throw ServiceException(400, "Список одноразовых ключей пуст", "EMPTY_PREKEYS")
        return db.tx { c ->
            val revoked = c.queryOne("select revoked_at is not null as revoked from e2ee_devices where user_id = ? and device_id = ?", userId, deviceId) { it.getBoolean("revoked") }
                ?: throw ServiceException(404, "Устройство не зарегистрировано", "DEVICE_NOT_FOUND")
            if (revoked) throw ServiceException(409, "Устройство отозвано", "DEVICE_REVOKED")
            val current = c.queryOne("select count(*) as c from e2ee_one_time_prekeys where user_id = ? and device_id = ?", userId, deviceId) { it.getInt("c") } ?: 0
            if (current + keys.size > 500) throw ServiceException(409, "Слишком много сохранённых одноразовых ключей", "PREKEY_STORAGE_FULL")
            upsertPrekeys(c, userId, deviceId, keys)
            c.exec("update e2ee_devices set updated_at = now() where user_id = ? and device_id = ?", userId, deviceId)
            loadDevice(c, userId, deviceId)!!
        }
    }

    fun listOwnDevices(userId: UUID): List<E2eeDeviceDto> = db.readOnly { c ->
        c.query("select * from e2ee_devices where user_id = ? order by device_id", userId) { it.toDevice(c, userId) }
    }

    fun revokeDevice(userId: UUID, deviceId: Int) {
        validateDeviceId(deviceId)
        db.tx { c ->
            val existing = c.queryOne("select identity_key, revoked_at from e2ee_devices where user_id = ? and device_id = ?", userId, deviceId) {
                it.getString("identity_key") to it.instantOrNull("revoked_at")
            } ?: throw ServiceException(404, "Устройство не зарегистрировано", "DEVICE_NOT_FOUND")
            if (existing.second == null) {
                c.exec("update e2ee_devices set revoked_at = now(), updated_at = now() where user_id = ? and device_id = ?", userId, deviceId)
                c.exec("delete from e2ee_one_time_prekeys where user_id = ? and device_id = ?", userId, deviceId)
                history(c, userId, deviceId, "revoked", existing.first)
            }
        }
    }

    /**
     * Returns active device bundles for a user and atomically consumes one one-time prekey per device
     * (if available). Consumption happens inside the same transaction, so two concurrent fetches can
     * never receive the same one-time prekey.
     */
    fun bundlesFor(targetUserId: UUID): E2eeBundlesResponse = db.tx { c ->
        val devices = c.query(
            "select device_id, registration_id, identity_key, signed_prekey_id, signed_prekey_public, signed_prekey_signature from e2ee_devices where user_id = ? and revoked_at is null order by device_id",
            targetUserId,
        ) {
            E2eeDeviceKeyDto(
                registrationId = it.getInt("registration_id"),
                identityKey = it.getString("identity_key"),
                signedPrekey = SignedPreKeyDto(it.getInt("signed_prekey_id"), it.getString("signed_prekey_public"), it.getString("signed_prekey_signature")),
            ) to it.getInt("device_id")
        }
        val bundles = devices.map { (device, deviceId) ->
            val otp = c.queryOne(
                """delete from e2ee_one_time_prekeys where (user_id, device_id, key_id) = (
                       select user_id, device_id, key_id from e2ee_one_time_prekeys
                       where user_id = ? and device_id = ? order by key_id limit 1 for update skip locked
                   ) returning key_id, public_key""",
                targetUserId, deviceId,
            ) { OneTimePreKeyDto(it.getInt("key_id"), it.getString("public_key")) }
            E2eePreKeyBundleDto(
                userId = targetUserId.toString(),
                deviceId = deviceId,
                registrationId = device.registrationId,
                identityKey = device.identityKey,
                signedPrekey = device.signedPrekey,
                oneTimePrekey = otp,
            )
        }
        E2eeBundlesResponse(targetUserId.toString(), bundles)
    }

    fun historyFor(userId: UUID): E2eeKeyHistoryResponse = db.readOnly { c ->
        val events = c.query("select id, device_id, event, identity_key, created_at from e2ee_key_history where user_id = ? order by id", userId) {
            E2eeKeyHistoryDto(
                id = it.getLong("id"),
                deviceId = it.getInt("device_id"),
                event = it.getString("event"),
                identityKey = it.strOrNull("identity_key"),
                createdAt = it.getTimestamp("created_at").toInstant().toString(),
            )
        }
        E2eeKeyHistoryResponse(userId.toString(), events)
    }

    fun saveBackup(userId: UUID, req: E2eeBackupRequest): E2eeBackupDto {
        if (req.kdf !in setOf("argon2id", "pbkdf2-sha256")) throw ServiceException(400, "Неподдерживаемая KDF", "INVALID_BACKUP")
        if (req.iterations !in 10_000..10_000_000) throw ServiceException(400, "Некорректное число итераций KDF", "INVALID_BACKUP")
        if (req.ciphertext.length !in 24..4_000_000 || req.nonce.length !in 12..256 || req.salt.length !in 12..512) {
            throw ServiceException(400, "Некорректный формат зашифрованного резервного бэкапа", "INVALID_BACKUP")
        }
        db.tx { c ->
            c.exec(
                """insert into e2ee_key_backups (user_id, ciphertext, nonce, salt, kdf, iterations, updated_at)
                   values (?, ?, ?, ?, ?, ?, now())
                   on conflict (user_id) do update set ciphertext = excluded.ciphertext, nonce = excluded.nonce, salt = excluded.salt,
                       kdf = excluded.kdf, iterations = excluded.iterations, updated_at = now()""",
                userId, req.ciphertext, req.nonce, req.salt, req.kdf, req.iterations,
            )
        }
        return backup(userId)!!
    }

    fun backup(userId: UUID): E2eeBackupDto? = db.readOnly { c ->
        c.queryOne("select * from e2ee_key_backups where user_id = ?", userId) {
            E2eeBackupDto(
                ciphertext = it.getString("ciphertext"),
                nonce = it.getString("nonce"),
                salt = it.getString("salt"),
                kdf = it.getString("kdf"),
                iterations = it.getInt("iterations"),
                updatedAt = it.getTimestamp("updated_at").toInstant().toString(),
            )
        }
    }

    fun deleteBackup(userId: UUID) {
        db.tx { c -> c.exec("delete from e2ee_key_backups where user_id = ?", userId) }
    }

    private fun history(c: Connection, userId: UUID, deviceId: Int, event: String, identityKey: String?) {
        c.exec("insert into e2ee_key_history (user_id, device_id, event, identity_key) values (?, ?, ?, ?)", userId, deviceId, event, identityKey)
    }

    private fun upsertPrekeys(c: Connection, userId: UUID, deviceId: Int, keys: List<OneTimePreKeyDto>) {
        keys.forEach { key ->
            c.exec(
                """insert into e2ee_one_time_prekeys (user_id, device_id, key_id, public_key) values (?, ?, ?, ?)
                   on conflict (user_id, device_id, key_id) do update set public_key = excluded.public_key, uploaded_at = now()""",
                userId, deviceId, key.keyId, key.publicKey.trim(),
            )
        }
    }

    private fun loadDevice(c: Connection, userId: UUID, deviceId: Int): E2eeDeviceDto? =
        c.queryOne("select * from e2ee_devices where user_id = ? and device_id = ?", userId, deviceId) { it.toDevice(c, userId) }

    private fun java.sql.ResultSet.toDevice(c: Connection, userId: UUID): E2eeDeviceDto {
        val deviceId = getInt("device_id")
        val count = c.queryOne("select count(*) as c from e2ee_one_time_prekeys where user_id = ? and device_id = ?", userId, deviceId) { it.getInt("c") } ?: 0
        return E2eeDeviceDto(
            deviceId = deviceId,
            registrationId = getInt("registration_id"),
            identityKey = getString("identity_key"),
            signedPrekey = SignedPreKeyDto(getInt("signed_prekey_id"), getString("signed_prekey_public"), getString("signed_prekey_signature")),
            oneTimePrekeyCount = count,
            createdAt = getTimestamp("created_at").toInstant().toString(),
            updatedAt = getTimestamp("updated_at").toInstant().toString(),
            revokedAt = instantOrNull("revoked_at")?.toString(),
        )
    }
}

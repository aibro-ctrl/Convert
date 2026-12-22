package chat.convert.backend.repo

import chat.convert.backend.api.CallE2eeBody
import chat.convert.backend.api.CallE2eeEnvelopeDto
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.query
import chat.convert.backend.db.strOrNull
import chat.convert.backend.mesh.meshJson
import kotlinx.serialization.encodeToString
import java.util.UUID

/** Opaque per-device call key envelopes relayed by the server; contents are never decrypted here. */
class CallE2eeRepository(private val db: Db) {
    fun publish(callId: UUID, participantIds: Set<UUID>, body: CallE2eeBody) {
        if (body.envelopes.size > 500) throw ServiceException(400, "Слишком много конвертов ключа звонка", "TOO_MANY_CALL_KEYS")
        body.envelopes.forEach { env ->
            val recipient = runCatching { UUID.fromString(env.userId) }.getOrNull()
            if (recipient == null || recipient !in participantIds) throw ServiceException(403, "Получатель не участвует в звонке", "CALL_KEY_RECIPIENT_FORBIDDEN")
            if (env.deviceId !in 1..1_000_000) throw ServiceException(400, "Некорректный идентификатор устройства", "INVALID_DEVICE_ID")
            if (env.ct.length !in 8..16_384 || env.epk.length !in 16..2048 || env.iv.length !in 8..256) throw ServiceException(400, "Некорректный конверт ключа звонка", "INVALID_CALL_KEY_ENVELOPE")
        }
        db.tx { c ->
            body.envelopes.forEach { env ->
                c.exec(
                    """insert into call_e2ee_envelopes (call_id, recipient_user_id, device_id, envelope_json)
                       values (?, ?, ?, ?::jsonb)
                       on conflict (call_id, recipient_user_id, device_id) do update set envelope_json = excluded.envelope_json, created_at = now()""",
                    callId, UUID.fromString(env.userId), env.deviceId, meshJson.encodeToString(CallE2eeEnvelopeDto.serializer(), env),
                )
            }
        }
    }

    fun forUser(callId: UUID, userId: UUID): List<CallE2eeEnvelopeDto> = db.readOnly { c ->
        c.query(
            "select envelope_json from call_e2ee_envelopes where call_id = ? and recipient_user_id = ? order by device_id",
            callId, userId,
        ) { meshJson.decodeFromString(CallE2eeEnvelopeDto.serializer(), it.getString("envelope_json")) }
    }

    fun deleteForCall(callId: UUID) {
        db.tx { c -> c.exec("delete from call_e2ee_envelopes where call_id = ?", callId) }
    }
}

package chat.convert.backend.repo

import chat.convert.backend.api.CallDto
import chat.convert.backend.api.CallParticipantDto
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import java.sql.Connection
import java.util.UUID

class CallsRepository(private val db: Db, private val messages: MessagesRepository, private val conversations: ConversationsRepository) {

    private fun load(conn: Connection, callId: UUID): CallDto? {
        val base = conn.queryOne(
            """select cs.id, cs.conversation_id, cs.started_by, cs.room_name, cs.kind, cs.status, cs.started_at, cs.answered_at,
                      cs.ended_at, cs.ended_reason, c.name as conversation_name, p.username as starter_name, p.display_name as starter_display_name
               from call_sessions cs
               join conversations c on c.id = cs.conversation_id
               join profiles p on p.id = cs.started_by
               where cs.id = ?""",
            callId,
        ) { rs ->
            CallDto(
                id = rs.uuid("id").toString(),
                conversationId = rs.uuid("conversation_id").toString(),
                conversationName = rs.strOrNull("conversation_name"),
                startedBy = rs.uuid("started_by").toString(),
                startedByName = rs.strOrNull("starter_display_name") ?: rs.strOrNull("starter_name"),
                kind = rs.getString("kind"),
                status = rs.getString("status"),
                startedAt = rs.instant("started_at").toString(),
                answeredAt = rs.instantOrNull("answered_at")?.toString(),
                endedAt = rs.instantOrNull("ended_at")?.toString(),
                endedReason = rs.strOrNull("ended_reason"),
            )
        } ?: return null
        val participants = conn.query(
            """select cp.user_id, cp.state, cp.joined_at, p.username, p.display_name, p.avatar_url
               from call_participants cp join profiles p on p.id = cp.user_id
               where cp.call_id = ? order by cp.invited_at""",
            callId,
        ) {
            CallParticipantDto(
                userId = it.uuid("user_id").toString(),
                username = it.getString("username"),
                displayName = it.strOrNull("display_name"),
                avatarUrl = it.strOrNull("avatar_url"),
                state = it.getString("state"),
                joinedAt = it.instantOrNull("joined_at")?.toString(),
            )
        }
        val duration = if (base.answeredAt != null && base.endedAt != null) {
            runCatching {
                java.time.Duration.between(java.time.Instant.parse(base.answeredAt), java.time.Instant.parse(base.endedAt)).seconds.coerceAtLeast(0)
            }.getOrNull()
        } else null
        return base.copy(participants = participants, durationSeconds = duration)
    }

    fun start(conversationId: UUID, userId: UUID, kind: String): CallDto {
        if (kind !in setOf("audio", "video")) throw ServiceException(400, "Недопустимый тип звонка")
        val callId = db.tx { c ->
            messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
            messages.requireNotBanned(c, userId)
            val active = c.queryOne("select id from call_sessions where conversation_id = ? and status in ('ringing','active') for update", conversationId) { it.uuid("id") }
            if (active != null) {
                val state = c.queryOne("select state from call_participants where call_id = ? and user_id = ?", active, userId) { it.getString("state") }
                if (state == null) throw ServiceException(409, "В чате уже идёт звонок", "CALL_ACTIVE")
                // Explicitly starting a call in a chat with an existing/stale session resets it into a fresh
                // ringing call: caller joins, every other participant is invited again and receives call.incoming.
                val freshRoom = "convert-${conversationId.toString().replace("-", "").take(16)}-${UUID.randomUUID().toString().replace("-", "").take(12)}"
                c.exec(
                    "update call_sessions set status = 'ringing', started_by = ?, room_name = ?, kind = ?, started_at = now(), answered_at = null, ended_at = null, ended_by = null, ended_reason = null where id = ?",
                    userId, freshRoom, kind, active,
                )
                c.exec("update call_participants set state = 'joined', joined_at = now(), left_at = null where call_id = ? and user_id = ?", active, userId)
                c.exec("update call_participants set state = 'invited', joined_at = null, left_at = null where call_id = ? and user_id <> ?", active, userId)
                val invitees = c.query("select user_id from call_participants where call_id = ? and user_id <> ?", active, userId) { it.uuid("user_id") }
                invitees.forEach { member ->
                    c.exec(
                        "insert into notifications (user_id, type, actor_id, conversation_id, action_data) values (?, 'incoming_call', ?, ?, jsonb_build_object('callId', ?::text, 'kind', ?::text))",
                        member, userId, conversationId, active.toString(), kind,
                    )
                }
                return@tx active
            }
            val roomName = "convert-${conversationId.toString().replace("-", "").take(16)}-${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val newId = c.queryOne(
                "insert into call_sessions (conversation_id, started_by, room_name, kind, status) values (?, ?, ?, ?, 'ringing') returning id",
                conversationId, userId, roomName, kind,
            ) { it.uuid("id") }!!
            c.exec("insert into call_participants (call_id, user_id, state, joined_at) values (?, ?, 'joined', now())", newId, userId)
            val others = conversations.activeMemberIds(c, conversationId).filter { it != userId }
            others.forEach { member ->
                c.exec("insert into call_participants (call_id, user_id, state) values (?, ?, 'invited') on conflict do nothing", newId, member)
                c.exec(
                    "insert into notifications (user_id, type, actor_id, conversation_id, action_data) values (?, 'incoming_call', ?, ?, jsonb_build_object('callId', ?::text, 'kind', ?::text))",
                    member, userId, conversationId, newId.toString(), kind,
                )
            }
            newId
        }
        return db.readOnly { c -> load(c, callId) } ?: throw ServiceException(500, "Не удалось создать звонок")
    }

    /** Finishes calls that kept ringing past the timeout so they become missed instead of ringing forever. */
    fun expireStale(seconds: Long = 60): List<CallDto> {
        val expired = db.tx { c ->
            val ids = c.query(
                "select id from call_sessions where status = 'ringing' and started_at < now() - (? * interval '1 second') for update",
                seconds,
            ) { it.uuid("id") }
            for (id in ids) {
                c.exec("update call_sessions set status = 'ended', ended_at = now(), ended_reason = 'no_answer' where id = ?", id)
                c.exec("update call_participants set state = case when state = 'joined' then 'left' when state = 'invited' then 'missed' else state end, left_at = coalesce(left_at, now()) where call_id = ?", id)
            }
            ids
        }
        return if (expired.isEmpty()) emptyList() else db.readOnly { c -> expired.mapNotNull { load(c, it) } }
    }

    fun incoming(userId: UUID): List<CallDto> = db.readOnly { c ->
        c.query(
            """select cs.id from call_sessions cs
               join call_participants cp on cp.call_id = cs.id and cp.user_id = ?
               where cs.status = 'ringing' and cp.state = 'invited' and cs.started_by <> ?
               order by cs.started_at desc limit 10""",
            userId, userId,
        ) { it.uuid("id") }.mapNotNull { load(c, it) }
    }

    fun get(callId: UUID, userId: UUID): CallDto = db.readOnly { c ->
        val convId = c.queryOne("select conversation_id from call_sessions where id = ?", callId) { it.uuid("conversation_id") }
            ?: throw ServiceException(404, "Звонок не найден")
        messages.requireAccess(c, convId, userId, allowPublicAutoJoin = false)
        load(c, callId) ?: throw ServiceException(404, "Звонок не найден")
    }

    fun history(conversationId: UUID, userId: UUID): List<CallDto> = db.readOnly { c ->
        messages.requireAccess(c, conversationId, userId)
        c.query("select id from call_sessions where conversation_id = ? order by started_at desc limit 30", conversationId) { it.uuid("id") }
            .mapNotNull { load(c, it) }
    }

    /** All calls the user participated in (outgoing, incoming, missed), newest first. */
    fun historyForUser(userId: UUID): List<CallDto> = db.readOnly { c ->
        c.query(
            """select cs.id from call_sessions cs
               join call_participants cp on cp.call_id = cs.id and cp.user_id = ?
               where cs.status <> 'ringing'
               order by cs.started_at desc limit 100""",
            userId,
        ) { it.uuid("id") }.mapNotNull { load(c, it) }
    }

    fun accept(callId: UUID, userId: UUID): CallDto = db.tx { c ->
        val row = c.queryOne("select status, conversation_id from call_sessions where id = ? for update", callId) {
            it.getString("status") to it.uuid("conversation_id")
        } ?: throw ServiceException(404, "Звонок не найден")
        if (row.first == "ended") throw ServiceException(410, "Звонок уже завершён", "CALL_ENDED")
        messages.requireAccess(c, row.second, userId, allowPublicAutoJoin = false)
        messages.requireNotBanned(c, userId)
        val participant = c.queryOne("select state from call_participants where call_id = ? and user_id = ?", callId, userId) { it.getString("state") }
            ?: throw ServiceException(403, "Вы не приглашены в этот звонок")
        if (participant == "declined") throw ServiceException(409, "Вы уже отклонили звонок")
        c.exec("update call_participants set state = 'joined', joined_at = coalesce(joined_at, now()), left_at = null where call_id = ? and user_id = ?", callId, userId)
        c.exec("update call_sessions set status = 'active', answered_at = coalesce(answered_at, now()) where id = ?", callId)
        c.exec("update notifications set read_at = coalesce(read_at, now()) where type = 'incoming_call' and user_id = ? and action_data ->> 'callId' = ?", userId, callId.toString())
        load(c, callId)!!
    }

    fun decline(callId: UUID, userId: UUID): CallDto = db.tx { c ->
        val row = c.queryOne("select status, conversation_id, started_by from call_sessions where id = ? for update", callId) {
            Triple(it.getString("status"), it.uuid("conversation_id"), it.uuid("started_by"))
        } ?: throw ServiceException(404, "Звонок не найден")
        messages.requireAccess(c, row.second, userId, allowPublicAutoJoin = false)
        if (row.first == "ended") return@tx load(c, callId)!!
        val participant = c.queryOne("select state from call_participants where call_id = ? and user_id = ?", callId, userId) { it.getString("state") }
            ?: throw ServiceException(403, "Вы не участник звонка")
        if (participant == "joined") throw ServiceException(400, "Нельзя отклонить звонок, к которому вы уже подключились")
        c.exec("update call_participants set state = 'declined', left_at = now() where call_id = ? and user_id = ?", callId, userId)
        c.exec("update notifications set read_at = coalesce(read_at, now()) where type = 'incoming_call' and user_id = ? and action_data ->> 'callId' = ?", userId, callId.toString())
        // End the call when no invitees are pending and nobody except the caller has joined (1:1 decline).
        val pending = c.queryOne("select count(*) as c from call_participants where call_id = ? and state = 'invited'", callId) { it.getInt("c") } ?: 0
        val joinedOthers = c.queryOne("select count(*) as c from call_participants where call_id = ? and state = 'joined' and user_id <> ?", callId, row.third) { it.getInt("c") } ?: 0
        if (pending == 0 && joinedOthers == 0) {
            c.exec("update call_sessions set status = 'ended', ended_at = now(), ended_by = ?, ended_reason = 'declined' where id = ?", userId, callId)
            c.exec("update call_participants set state = case when state = 'joined' then 'left' when state = 'invited' then 'missed' else state end, left_at = coalesce(left_at, now()) where call_id = ?", callId)
            c.exec("update notifications set read_at = coalesce(read_at, now()) where type = 'incoming_call' and action_data ->> 'callId' = ?", callId.toString())
        }
        load(c, callId)!!
    }

    fun end(callId: UUID, userId: UUID, reason: String = "ended"): CallDto = db.tx { c ->
        val row = c.queryOne("select status, conversation_id from call_sessions where id = ? for update", callId) {
            it.getString("status") to it.uuid("conversation_id")
        } ?: throw ServiceException(404, "Звонок не найден")
        messages.requireAccess(c, row.second, userId, allowPublicAutoJoin = false)
        val participant = c.queryOne("select state from call_participants where call_id = ? and user_id = ?", callId, userId) { it.getString("state") }
            ?: throw ServiceException(403, "Вы не участник звонка")
        if (participant == "invited") throw ServiceException(403, "Нельзя завершить звонок, не приняв его")
        if (row.first != "ended") {
            c.exec("update call_sessions set status = 'ended', ended_at = now(), ended_by = ?, ended_reason = ? where id = ?", userId, reason.take(64), callId)
            c.exec("update call_participants set state = case when state = 'joined' then 'left' when state = 'invited' then 'missed' else state end, left_at = coalesce(left_at, now()) where call_id = ?", callId)
            c.exec("update notifications set read_at = coalesce(read_at, now()) where type = 'incoming_call' and action_data ->> 'callId' = ?", callId.toString())
        }
        load(c, callId)!!
    }

    fun markLeft(callId: UUID, userId: UUID): CallDto = db.tx { c ->
        val row = c.queryOne("select status, conversation_id, started_by from call_sessions where id = ? for update", callId) {
            Triple(it.getString("status"), it.uuid("conversation_id"), it.uuid("started_by"))
        } ?: throw ServiceException(404, "Звонок не найден")
        messages.requireAccess(c, row.second, userId, allowPublicAutoJoin = false)
        c.exec("update call_participants set state = 'left', left_at = now() where call_id = ? and user_id = ? and state = 'joined'", callId, userId)
        val stillJoined = c.queryOne("select count(*) as c from call_participants where call_id = ? and state = 'joined'", callId) { it.getInt("c") } ?: 0
        // End the call when nobody else remains (or only one lonely participant is left after a 1:1 hangup),
        // so the other side is notified with call.ended instead of being stuck in an empty call.
        if (row.first != "ended" && stillJoined <= 1) {
            c.exec("update call_sessions set status = 'ended', ended_at = now(), ended_by = ?, ended_reason = 'all_left' where id = ?", userId, callId)
            c.exec("update call_participants set state = case when state = 'invited' then 'missed' else state end, left_at = coalesce(left_at, now()) where call_id = ?", callId)
            c.exec("update notifications set read_at = coalesce(read_at, now()) where type = 'incoming_call' and action_data ->> 'callId' = ?", callId.toString())
        }
        load(c, callId)!!
    }

    fun canJoinMedia(callId: UUID, userId: UUID): CallDto = db.tx { c ->
        val call = get(callId, userId)
        if (call.status == "ended") throw ServiceException(410, "Звонок завершён", "CALL_ENDED")
        val participant = c.queryOne("select state from call_participants where call_id = ? and user_id = ?", callId, userId) { it.getString("state") }
            ?: throw ServiceException(403, "Вы не приглашены в этот звонок")
        if (participant == "declined") throw ServiceException(409, "Вы отклонили звонок")
        if (participant == "invited") {
            c.exec("update call_participants set state = 'joined', joined_at = coalesce(joined_at, now()) where call_id = ? and user_id = ?", callId, userId)
            c.exec("update call_sessions set status = 'active', answered_at = coalesce(answered_at, now()) where id = ? and status = 'ringing'", callId)
        }
        call.copy(status = "active")
    }

    fun roomName(callId: UUID): String = db.readOnly { c ->
        c.queryOne("select room_name from call_sessions where id = ?", callId) { it.getString("room_name") }
            ?: throw ServiceException(404, "Звонок не найден")
    }
}

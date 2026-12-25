package chat.convert.backend.repo

import chat.convert.backend.api.AddMembersRequest
import chat.convert.backend.api.ConversationDto
import chat.convert.backend.api.ConversationPrefsRequest
import chat.convert.backend.api.CreateConversationRequest
import chat.convert.backend.api.MemberDto
import chat.convert.backend.api.MessageDto
import chat.convert.backend.api.RoomFeatures
import chat.convert.backend.api.RoomFeaturesRequest
import chat.convert.backend.api.UpdateConversationRequest
import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import chat.convert.backend.db.uuidOrNull
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

class ConversationsRepository(
    private val db: Db,
    private val messages: MessagesRepository,
    private val mediaResolver: (String?) -> String? = { it },
) {
    private val users = UsersRepository(db, mediaResolver)

    private data class MemberRow(
        val userId: UUID,
        val role: String,
        val joinedAt: Instant,
        val lastReadAt: Instant?,
        val lastReadMessageId: UUID?,
        val muted: Boolean,
        val isFavorites: Boolean,
        val pinnedAt: Instant? = null,
        val archivedAt: Instant? = null,
        val draft: String? = null,
    )

    private fun ResultSet.toMemberRow(): MemberRow = MemberRow(
        userId = uuid("user_id"),
        role = getString("role"),
        joinedAt = instant("joined_at"),
        lastReadAt = instantOrNull("last_read_at"),
        lastReadMessageId = uuidOrNull("last_read_message_id"),
        muted = getBoolean("muted"),
        isFavorites = getBoolean("is_favorites"),
        pinnedAt = instantOrNull("pinned_at"),
        archivedAt = instantOrNull("archived_at"),
        draft = strOrNull("draft"),
    )

    private fun memberRow(conn: Connection, conversationId: UUID, userId: UUID): MemberRow? =
        conn.queryOne(
            "select user_id, role, joined_at, last_read_at, last_read_message_id, muted, is_favorites, pinned_at, archived_at, draft from conversation_members where conversation_id = ? and user_id = ? and left_at is null",
            conversationId, userId,
        ) { it.toMemberRow() }

    fun isMember(conn: Connection, conversationId: UUID, userId: UUID): Boolean = memberRow(conn, conversationId, userId) != null

    fun activeMemberIds(conn: Connection, conversationId: UUID): List<UUID> =
        conn.query("select user_id from conversation_members where conversation_id = ? and left_at is null", conversationId) { it.uuid("user_id") }

    fun load(conn: Connection, conversationId: UUID, viewerId: UUID, access: Access? = null): ConversationDto? {
        val accessRow = access ?: messages.membership(conn, conversationId, viewerId) ?: return null
        val base = conn.queryOne(
            "select id, type, name, description, avatar_url, created_by, created_at, updated_at, last_message_at, pinned_message_id, is_favorites, features::text as features from conversations where id = ? and deleted_at is null",
            conversationId,
        ) { rs ->
            val features = runCatching {
                appJson.decodeFromString(RoomFeatures.serializer(), rs.getString("features") ?: "{}")
            }.getOrNull() ?: RoomFeatures()
            ConversationDto(
                id = rs.uuid("id").toString(),
                type = rs.getString("type"),
                name = rs.strOrNull("name"),
                description = rs.strOrNull("description"),
                avatarUrl = mediaResolver(rs.strOrNull("avatar_url")),
                createdBy = rs.uuidOrNull("created_by")?.toString(),
                createdAt = rs.instant("created_at").toString(),
                updatedAt = rs.instant("updated_at").toString(),
                lastMessageAt = rs.instantOrNull("last_message_at")?.toString(),
                pinnedMessageId = rs.uuidOrNull("pinned_message_id")?.toString(),
                isFavorites = rs.getBoolean("is_favorites"),
                features = features,
            )
        } ?: return null

        val members = conn.query(
            """select cm.user_id, cm.role, cm.joined_at, cm.last_read_at, cm.last_read_message_id, cm.muted, cm.is_favorites,
                      p.username, p.display_name, p.avatar_url, p.last_seen_at
               from conversation_members cm join profiles p on p.id = cm.user_id
               where cm.conversation_id = ? and cm.left_at is null
               order by case cm.role when 'owner' then 0 when 'admin' then 1 when 'moderator' then 2 else 3 end, p.username""",
            conversationId,
        ) { rs ->
            val seen = rs.instantOrNull("last_seen_at")
            val online = seen != null && seen.isAfter(Instant.now().minusSeconds(180))
            MemberDto(
                userId = rs.uuid("user_id").toString(),
                username = rs.getString("username"),
                displayName = rs.strOrNull("display_name"),
                avatarUrl = mediaResolver(rs.strOrNull("avatar_url")),
                role = rs.getString("role"),
                joinedAt = rs.instant("joined_at").toString(),
                lastReadAt = rs.instantOrNull("last_read_at")?.toString(),
                lastReadMessageId = rs.uuidOrNull("last_read_message_id")?.toString(),
                isMuted = rs.getBoolean("muted"),
                isOnline = online,
            )
        }

        val lastMessageId = conn.queryOne(
            "select id from messages where conversation_id = ? and deleted_at is null order by created_at desc, id desc limit 1",
            conversationId,
        ) { it.uuid("id") }
        val lastMessage = lastMessageId?.let { messages.loadMessage(conn, it, viewerId) }

        val since = accessRow.lastReadAt ?: Instant.EPOCH
        val unread = conn.queryOne(
            "select count(*) as c from messages where conversation_id = ? and deleted_at is null and created_at > ? and sender_id is distinct from ?",
            conversationId, since, viewerId,
        ) { it.getInt("c") } ?: 0
        val mentions = conn.queryOne(
            "select count(*) as c from notifications where user_id = ? and conversation_id = ? and type = 'mention' and read_at is null and deleted_at is null and created_at > ?",
            viewerId, conversationId, since,
        ) { it.getInt("c") } ?: 0

        val pinnedIds = conn.query("select message_id from pinned_messages where conversation_id = ? order by pinned_at desc", conversationId) { it.uuid("message_id").toString() }
        val otherUser = if (base.type == "direct") {
            members.firstOrNull { it.userId != viewerId.toString() }?.let { UUID.fromString(it.userId) }?.let { users.findById(it, viewerId, conn) }
        } else null
        val prefs = memberRow(conn, conversationId, viewerId)
        val displayName = if (base.type == "direct") otherUser?.let { it.displayName ?: it.username } else base.name
        val displayAvatar = if (base.type == "direct") otherUser?.avatarUrl else base.avatarUrl

        return base.copy(
            name = displayName,
            avatarUrl = displayAvatar,
            lastMessage = lastMessage,
            unreadCount = unread,
            mentionsCount = mentions,
            members = members,
            memberIds = members.map { it.userId },
            pinnedMessageIds = pinnedIds,
            isFavorites = base.isFavorites || accessRow.isFavorites,
            isMuted = accessRow.muted,
            isPinned = prefs?.pinnedAt != null,
            isArchived = prefs?.archivedAt != null,
            pinnedAt = prefs?.pinnedAt?.toString(),
            archivedAt = prefs?.archivedAt?.toString(),
            draft = prefs?.draft,
            lastReadAt = accessRow.lastReadAt?.toString(),
            lastReadMessageId = accessRow.lastReadMessageId?.toString(),
            otherUser = otherUser,
            joined = true,
        )
    }

    fun list(userId: UUID, type: String? = null): List<ConversationDto> = db.readOnly { c ->
        val rows = c.query(
            """select c.id, cm.user_id as member_uid, cm.role, cm.joined_at, cm.last_read_at, cm.last_read_message_id, cm.muted, cm.is_favorites, cm.left_at
               from conversations c
               left join conversation_members cm on cm.conversation_id = c.id and cm.user_id = ?
               where c.deleted_at is null
                 and ((cm.user_id is not null and cm.left_at is null) or (c.type = 'public' and ? = true))
               order by (cm.pinned_at is not null) desc, cm.pinned_at desc nulls last, c.last_message_at desc nulls last, c.created_at desc limit 200""",
            userId, true,
        ) { rs ->
            val id = rs.uuid("id")
            val access = if (rs.uuidOrNull("member_uid") != null && rs.instantOrNull("left_at") == null) {
                Access(
                    id,
                    "",
                    rs.getString("role"),
                    rs.getBoolean("muted"),
                    rs.instantOrNull("last_read_at"),
                    rs.getBoolean("is_favorites"),
                    rs.uuidOrNull("last_read_message_id"),
                )
            } else null
            id to access
        }
        rows.mapNotNull { (id, access) ->
            if (access == null) {
                // Public conversation the user has not joined yet.
                val base = c.queryOne(
                    "select id, type, name, description, avatar_url, created_by, created_at, updated_at, last_message_at, pinned_message_id, is_favorites from conversations where id = ? and deleted_at is null",
                    id,
                ) { rs ->
                    ConversationDto(
                        id = rs.uuid("id").toString(),
                        type = rs.getString("type"),
                        name = rs.strOrNull("name"),
                        description = rs.strOrNull("description"),
                        avatarUrl = rs.strOrNull("avatar_url"),
                        createdBy = rs.uuidOrNull("created_by")?.toString(),
                        createdAt = rs.instant("created_at").toString(),
                        updatedAt = rs.instant("updated_at").toString(),
                        lastMessageAt = rs.instantOrNull("last_message_at")?.toString(),
                        pinnedMessageId = rs.uuidOrNull("pinned_message_id")?.toString(),
                        isFavorites = rs.getBoolean("is_favorites"),
                        joined = false,
                    )
                }
                base?.copy(members = emptyList(), memberIds = emptyList())
            } else {
                load(c, id, userId, access)
            }
        }.filter { type == null || it.type == type }
    }

    fun get(conversationId: UUID, userId: UUID): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId)
        load(c, conversationId, userId, access) ?: throw ServiceException(404, "Чат не найден")
    }

    fun findDirect(conn: Connection, a: UUID, b: UUID): UUID? {
        val key = directKey(a, b)
        return conn.queryOne("select id from conversations where direct_key = ? and deleted_at is null", key) { it.uuid("id") }
    }

    private fun directKey(a: UUID, b: UUID): String = listOf(a.toString(), b.toString()).sorted().joinToString(":")

    fun create(userId: UUID, request: CreateConversationRequest): ConversationDto {
        val type = request.type.lowercase()
        if (type !in setOf("direct", "group", "public", "private")) throw ServiceException(400, "Недопустимый тип чата")
        if (type == "public") {
            val creator = db.readOnly { users.findRawById(userId, it) } ?: throw ServiceException(401, "Пользователь не найден")
            if (creator.role != "admin") throw ServiceException(403, "Публичные комнаты создаёт только администратор")
        }
        val id = db.tx { c ->
            if (type == "direct") {
                val target = request.memberId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: throw ServiceException(400, "Не указан собеседник")
                if (target == userId) throw ServiceException(400, "Нельзя создать чат с самим собой")
                users.findRawById(target, c) ?: throw ServiceException(404, "Пользователь не найден")
                if (users.isBlocked(c, userId, target)) throw ServiceException(403, "Пользователь недоступен")
                val key = directKey(userId, target)
                val existing = c.queryOne("select id from conversations where direct_key = ?", key) { it.uuid("id") }
                if (existing != null) {
                    c.exec("update conversation_members set left_at = null where conversation_id = ? and user_id = ?", existing, userId)
                    c.exec("update conversation_members set left_at = null where conversation_id = ? and user_id = ?", existing, target)
                    return@tx existing
                }
                val newId = c.queryOne("insert into conversations (type, created_by, direct_key) values ('direct', ?, ?) returning id", userId, key) { it.uuid("id") }!!
                c.exec("insert into conversation_members (conversation_id, user_id, role) values (?, ?, 'owner'), (?, ?, 'member')", newId, userId, newId, target)
                newId
            } else {
                if (type == "group") {
                    val name = request.name?.trim().orEmpty()
                    if (name.isEmpty() || name.length > 100) throw ServiceException(400, "Укажите название группы (до 100 символов)")
                }
                val name = request.name?.trim()?.take(100) ?: if (type == "public") "Публичная комната" else null
                val newId = c.queryOne(
                    "insert into conversations (type, name, description, created_by) values (?, ?, ?, ?) returning id",
                    type, name, request.description?.trim()?.take(500), userId,
                ) { it.uuid("id") }!!
                c.exec("insert into conversation_members (conversation_id, user_id, role) values (?, ?, 'owner')", newId, userId)
                val invited = (request.memberIds + listOfNotNull(request.memberId)).mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.distinct().filter { it != userId }.take(200)
                invited.forEach { member ->
                    if (users.findRawById(member, c) != null) {
                        c.exec("insert into conversation_members (conversation_id, user_id, role) values (?, ?, 'member') on conflict do nothing", newId, member)
                    }
                }
                newId
            }
        }
        return db.readOnly { c -> load(c, id, userId) } ?: throw ServiceException(500, "Не удалось создать чат")
    }

    fun update(conversationId: UUID, userId: UUID, request: UpdateConversationRequest): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        if (access.role !in setOf("owner", "admin", "moderator")) throw ServiceException(403, "Недостаточно прав для управления чатом")
        request.name?.let { if (it.isBlank() || it.length > 100) throw ServiceException(400, "Некорректное название") }
        c.exec(
            "update conversations set name = coalesce(?, name), description = coalesce(?, description), avatar_url = coalesce(?, avatar_url), updated_at = now() where id = ?",
            request.name?.trim(), request.description?.trim()?.take(500), request.avatarUrl, conversationId,
        )
        load(c, conversationId, userId, messages.requireAccess(c, conversationId, userId, false))!!
    }

    fun updateFeatures(conversationId: UUID, userId: UUID, request: RoomFeaturesRequest): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        if (access.type == "direct") throw ServiceException(400, "Для личного чата опции помощника недоступны")
        if (access.role !in setOf("owner", "admin")) throw ServiceException(403, "Только создатель или помощник может менять опции комнаты")
        val current = c.queryOne("select features::text as features from conversations where id = ? and deleted_at is null", conversationId) { rs ->
            runCatching { appJson.decodeFromString(RoomFeatures.serializer(), rs.getString("features") ?: "{}") }.getOrNull() ?: RoomFeatures()
        } ?: RoomFeatures()
        val merged = current.copy(
            assistant = request.assistant ?: current.assistant,
            games = request.games ?: current.games,
            pets = request.pets ?: current.pets,
            birthdays = request.birthdays ?: current.birthdays,
            captcha = request.captcha ?: current.captcha,
            horoscope = request.horoscope ?: current.horoscope,
            secretSanta = request.secretSanta ?: current.secretSanta,
        )
        c.exec("update conversations set features = ?::jsonb, updated_at = now() where id = ?", appJson.encodeToString(RoomFeatures.serializer(), merged), conversationId)
        load(c, conversationId, userId, messages.requireAccess(c, conversationId, userId, false))!!
    }

    fun addMembers(conversationId: UUID, userId: UUID, request: AddMembersRequest): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        if (access.type == "direct") throw ServiceException(400, "Нельзя добавлять участников в личный чат")
        if (access.role !in setOf("owner", "admin", "moderator")) throw ServiceException(403, "Недостаточно прав")
        val ids = (request.userIds + listOfNotNull(request.userId)).mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.distinct().take(100)
        if (ids.isEmpty()) throw ServiceException(400, "Не указаны участники")
        ids.forEach { member ->
            if (users.findRawById(member, c) == null) throw ServiceException(404, "Пользователь не найден")
            c.exec(
                """insert into conversation_members (conversation_id, user_id, role, left_at) values (?, ?, 'member', null)
                   on conflict (conversation_id, user_id) do update set left_at = null""",
                conversationId, member,
            )
            c.exec(
                "insert into notifications (user_id, type, actor_id, conversation_id, action_data) values (?, 'room_invite', ?, ?, '{}'::jsonb)",
                member, userId, conversationId,
            )
        }
        load(c, conversationId, userId, messages.requireAccess(c, conversationId, userId, false))!!
    }

    fun removeMember(conversationId: UUID, actorId: UUID, targetId: UUID): Boolean = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, actorId, allowPublicAutoJoin = false)
        val target = memberRow(c, conversationId, targetId) ?: throw ServiceException(404, "Участник не найден")
        if (target.role == "owner") throw ServiceException(403, "Нельзя удалить владельца чата")
        if (access.role !in setOf("owner", "admin", "moderator") && actorId != targetId) throw ServiceException(403, "Недостаточно прав")
        if (access.role == "moderator" && target.role == "admin" && actorId != targetId) throw ServiceException(403, "Модератор не может удалить администратора")
        c.exec("update conversation_members set left_at = now() where conversation_id = ? and user_id = ?", conversationId, targetId)
        true
    }

    fun changeMemberRole(conversationId: UUID, actorId: UUID, targetId: UUID, role: String): Boolean = db.tx { c ->
        if (role !in setOf("admin", "moderator", "member")) throw ServiceException(400, "Недопустимая роль участника")
        val access = messages.requireAccess(c, conversationId, actorId, allowPublicAutoJoin = false)
        if (access.role !in setOf("owner", "admin")) throw ServiceException(403, "Недостаточно прав")
        val target = memberRow(c, conversationId, targetId) ?: throw ServiceException(404, "Участник не найден")
        if (target.role == "owner") throw ServiceException(403, "Нельзя изменить роль владельца")
        c.exec("update conversation_members set role = ? where conversation_id = ? and user_id = ?", role, conversationId, targetId)
        true
    }

    fun join(conversationId: UUID, userId: UUID): ConversationDto = db.tx { c ->
        val type = c.queryOne("select type from conversations where id = ? and deleted_at is null", conversationId) { it.getString("type") }
            ?: throw ServiceException(404, "Чат не найден")
        if (type != "public") {
            if (memberRow(c, conversationId, userId) == null) throw ServiceException(403, "В этот чат можно войти только по приглашению")
        } else {
            if (users.isBanned(c, userId)) throw ServiceException(403, "Аккаунт заблокирован", "BANNED")
            c.exec(
                "insert into conversation_members (conversation_id, user_id, role) values (?, ?, 'member') on conflict (conversation_id, user_id) do update set left_at = null",
                conversationId, userId,
            )
        }
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        load(c, conversationId, userId, access)!!
    }

    fun leave(conversationId: UUID, userId: UUID): Boolean = db.tx { c ->
        val member = memberRow(c, conversationId, userId) ?: throw ServiceException(403, "Вы не участник этого чата")
        if (member.role == "owner") {
            val successor = c.queryOne(
                "select user_id from conversation_members where conversation_id = ? and left_at is null and user_id <> ? order by case role when 'admin' then 0 when 'moderator' then 1 else 2 end, joined_at limit 1",
                conversationId, userId,
            ) { it.uuid("user_id") }
            if (successor != null) {
                c.exec("update conversation_members set role = 'owner' where conversation_id = ? and user_id = ?", conversationId, successor)
            } else {
                c.exec("update conversations set deleted_at = now() where id = ?", conversationId)
            }
        }
        c.exec("update conversation_members set left_at = now() where conversation_id = ? and user_id = ?", conversationId, userId)
        true
    }

    fun delete(conversationId: UUID, principal: Principal): Boolean = db.tx { c ->
        val type = c.queryOne("select type from conversations where id = ? and deleted_at is null", conversationId) { it.getString("type") }
            ?: throw ServiceException(404, "Чат не найден")
        val member = memberRow(c, conversationId, principal.id)
        if (type == "direct") {
            if (member == null) throw ServiceException(403, "Нет доступа к чату")
            c.exec("update conversation_members set left_at = now() where conversation_id = ? and user_id = ?", conversationId, principal.id)
            return@tx true
        }
        val canDelete = principal.isAdmin || (type == "public" && principal.isModerator) || member?.role == "owner" || member?.role == "admin"
        if (!canDelete) throw ServiceException(403, "Недостаточно прав для удаления чата")
        c.exec("update conversations set deleted_at = now(), updated_at = now() where id = ?", conversationId)
        // End any active call in this conversation.
        c.exec("update call_sessions set status = 'ended', ended_at = now(), ended_by = ?, ended_reason = 'conversation_deleted' where conversation_id = ? and status in ('ringing','active')", principal.id, conversationId)
        true
    }

    /**
     * Per-user conversation preferences (pin, archive, draft). Only the member row of the caller is touched,
     * so one participant pinning or archiving a chat never affects anyone else.
     */
    fun updatePrefs(conversationId: UUID, userId: UUID, req: ConversationPrefsRequest): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        if (req.draft != null && req.draft.length > 4000) throw ServiceException(400, "Черновик слишком длинный")
        if (req.pinned != null) {
            c.exec(
                "update conversation_members set pinned_at = case when ? then coalesce(pinned_at, now()) else null end where conversation_id = ? and user_id = ?",
                req.pinned, conversationId, userId,
            )
            if (req.pinned) c.exec("update conversation_members set archived_at = null where conversation_id = ? and user_id = ?", conversationId, userId)
        }
        if (req.archived != null) {
            c.exec(
                "update conversation_members set archived_at = case when ? then coalesce(archived_at, now()) else null end where conversation_id = ? and user_id = ?",
                req.archived, conversationId, userId,
            )
            if (req.archived) c.exec("update conversation_members set pinned_at = null where conversation_id = ? and user_id = ?", conversationId, userId)
        }
        if (req.draft != null) {
            c.exec("update conversation_members set draft = ? where conversation_id = ? and user_id = ?", req.draft.ifBlank { null }, conversationId, userId)
        }
        load(c, conversationId, userId, access) ?: throw ServiceException(404, "Чат не найден")
    }

    fun setMuted(conversationId: UUID, userId: UUID, muted: Boolean): Boolean = db.tx { c ->
        messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        c.exec("update conversation_members set muted = ? where conversation_id = ? and user_id = ?", muted, conversationId, userId)
        true
    }

    fun favorites(userId: UUID): ConversationDto {
        val existing = db.readOnly { c ->
            c.queryOne("select id from conversations where created_by = ? and is_favorites = true and deleted_at is null limit 1", userId) { it.uuid("id") }
        }
        if (existing != null) {
            db.tx { c -> c.exec("update conversation_members set left_at = null where conversation_id = ? and user_id = ?", existing, userId) }
            return get(existing, userId)
        }
        val id = db.tx { c ->
            val newId = c.queryOne("insert into conversations (type, name, created_by, is_favorites) values ('private', '⭐ Избранное', ?, true) returning id", userId) { it.uuid("id") }!!
            c.exec("insert into conversation_members (conversation_id, user_id, role, is_favorites) values (?, ?, 'owner', true)", newId, userId)
            newId
        }
        return get(id, userId)
    }

    // ---- pinned messages ----
    fun pin(conversationId: UUID, userId: UUID, messageId: UUID, canPinGlobal: Boolean): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        if (!canPinGlobal && access.role !in setOf("owner", "admin", "moderator")) throw ServiceException(403, "Недостаточно прав для закрепления")
        val exists = c.queryOne("select 1 as x from messages where id = ? and conversation_id = ? and deleted_at is null", messageId, conversationId) { true } == true
        if (!exists) throw ServiceException(404, "Сообщение не найдено")
        c.exec("insert into pinned_messages (conversation_id, message_id, pinned_by) values (?, ?, ?) on conflict (conversation_id, message_id) do update set pinned_by = excluded.pinned_by, pinned_at = now()", conversationId, messageId, userId)
        c.exec("update conversations set pinned_message_id = ?, updated_at = now() where id = ?", messageId, conversationId)
        load(c, conversationId, userId, messages.requireAccess(c, conversationId, userId, false))!!
    }

    fun unpin(conversationId: UUID, userId: UUID, messageId: UUID?, canPinGlobal: Boolean): ConversationDto = db.tx { c ->
        val access = messages.requireAccess(c, conversationId, userId, allowPublicAutoJoin = false)
        if (!canPinGlobal && access.role !in setOf("owner", "admin", "moderator")) throw ServiceException(403, "Недостаточно прав для открепления")
        if (messageId != null) {
            c.exec("delete from pinned_messages where conversation_id = ? and message_id = ?", conversationId, messageId)
            val next = c.queryOne("select message_id from pinned_messages where conversation_id = ? order by pinned_at desc limit 1", conversationId) { it.uuid("message_id") }
            c.exec("update conversations set pinned_message_id = ?, updated_at = now() where id = ?", next, conversationId)
        } else {
            c.exec("delete from pinned_messages where conversation_id = ?", conversationId)
            c.exec("update conversations set pinned_message_id = null, updated_at = now() where id = ?", conversationId)
        }
        load(c, conversationId, userId, messages.requireAccess(c, conversationId, userId, false))!!
    }

    fun pinned(conversationId: UUID, userId: UUID): List<MessageDto> = db.readOnly { c ->
        messages.requireAccess(c, conversationId, userId)
        c.query("select message_id from pinned_messages where conversation_id = ? order by pinned_at desc", conversationId) { it.uuid("message_id") }
            .mapNotNull { messages.loadMessage(c, it, userId) }
    }
}

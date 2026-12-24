package chat.convert.backend.repo

import chat.convert.backend.api.AttachmentDto
import chat.convert.backend.api.MessageDto
import chat.convert.backend.api.MessagesPageDto
import chat.convert.backend.api.PinRequest
import chat.convert.backend.api.PollDto
import chat.convert.backend.api.PollOptionDto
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

data class Access(
    val conversationId: UUID,
    val type: String,
    val role: String,
    val muted: Boolean,
    val lastReadAt: Instant?,
    val isFavorites: Boolean = false,
    val lastReadMessageId: UUID? = null,
)

class MessagesRepository(
    private val db: Db,
    private val storageUrlBuilder: (bucket: String, path: String) -> String? = { _, _ -> null },
    private val mediaResolver: (String?) -> String? = { it },
) {
    private val users = UsersRepository(db, mediaResolver)

    fun membership(conn: Connection, conversationId: UUID, userId: UUID): Access? =
        conn.queryOne(
            """select cm.role, cm.muted, cm.last_read_at, cm.is_favorites, cm.last_read_message_id, c.type from conversation_members cm
               join conversations c on c.id = cm.conversation_id
               where cm.conversation_id = ? and cm.user_id = ? and cm.left_at is null and c.deleted_at is null""",
            conversationId, userId,
        ) { Access(conversationId, it.getString("type"), it.getString("role"), it.getBoolean("muted"), it.instantOrNull("last_read_at"), it.getBoolean("is_favorites"), it.uuidOrNull("last_read_message_id")) }

    /** Joins a public conversation on first read, mimicking Convert 1.x behaviour. */
    fun requireAccess(conn: Connection, conversationId: UUID, userId: UUID, allowPublicAutoJoin: Boolean = true): Access {
        membership(conn, conversationId, userId)?.let { return it }
        val conv = conn.queryOne("select type, deleted_at from conversations where id = ?", conversationId) { it.getString("type") to it.instantOrNull("deleted_at") }
            ?: throw ServiceException(404, "Чат не найден")
        if (conv.first == "public" && conv.second == null && allowPublicAutoJoin) {
            conn.exec(
                "insert into conversation_members (conversation_id, user_id, role, left_at) values (?, ?, 'member', null) on conflict (conversation_id, user_id) do update set left_at = null, joined_at = now()",
                conversationId, userId,
            )
            return membership(conn, conversationId, userId)!!
        }
        throw ServiceException(403, "Нет доступа к чату", "FORBIDDEN")
    }

    fun requireNotBanned(conn: Connection, userId: UUID) {
        if (users.isBanned(conn, userId)) throw ServiceException(403, "Аккаунт заблокирован", "BANNED")
    }

    fun requireNotMuted(conn: Connection, userId: UUID) {
        if (users.isMuted(conn, userId)) throw ServiceException(403, "Вы не можете отправлять сообщения (мут)", "MUTED")
    }

    private fun ResultSet.toMessageBase(): MessageDto {
        val metadata = strOrNull("metadata")?.let { runCatching { appJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val mentions = (metadata?.get("mentions") as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val senderSettings = strOrNull("sender_settings")?.let { runCatching { appJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
        val nicknameColor = senderSettings?.get("nicknameColor")?.jsonPrimitive?.contentOrNull
            ?.takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }
        val avatarFrame = senderSettings?.get("avatarFrame")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && it.length <= 32 }
        return MessageDto(
            id = uuid("id").toString(),
            conversationId = uuid("conversation_id").toString(),
            senderId = uuidOrNull("sender_id")?.toString(),
            senderUsername = strOrNull("sender_username"),
            senderDisplayName = strOrNull("sender_display_name"),
            senderAvatarUrl = mediaResolver(strOrNull("sender_avatar_url")),
            senderNicknameColor = nicknameColor,
            senderAvatarFrame = avatarFrame,
            content = getString("content") ?: "",
            type = getString("type"),
            replyToId = uuidOrNull("reply_to_id")?.toString(),
            forwardedFromId = uuidOrNull("forwarded_from_id")?.toString(),
            forwarded = uuidOrNull("forwarded_from_id") != null,
            mentions = mentions,
            createdAt = instant("created_at").toString(),
            editedAt = instantOrNull("edited_at")?.toString(),
            clientId = uuidOrNull("client_id")?.toString(),
            deleted = instantOrNull("deleted_at") != null,
        )
    }

    fun loadMessage(conn: Connection, messageId: UUID, viewerId: UUID?): MessageDto? {
        val base = conn.queryOne(
            """select m.*, p.username as sender_username, p.display_name as sender_display_name, p.avatar_url as sender_avatar_url, p.settings as sender_settings
               from messages m left join profiles p on p.id = m.sender_id where m.id = ?""",
            messageId,
        ) { it.toMessageBase() } ?: return null
        if (base.deleted) return base.copy(content = "", replyToPreview = null)
        val attachments = conn.query("select * from message_attachments where message_id = ? order by created_at", messageId) { rs ->
            val meta = rs.strOrNull("metadata")?.let { runCatching { appJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            AttachmentDto(
                id = rs.uuid("id").toString(),
                fileName = rs.getString("file_name"),
                contentType = rs.getString("content_type"),
                sizeBytes = rs.getLong("size_bytes"),
                url = storageUrlBuilder(rs.getString("bucket"), rs.getString("object_path")),
                width = meta?.get("width")?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                height = meta?.get("height")?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                durationMs = meta?.get("durationMs")?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
                metadata = meta,
            )
        }
        val reactions = LinkedHashMap<String, MutableList<String>>()
        conn.query("select emoji, user_id from message_reactions where message_id = ? order by created_at", messageId) {
            reactions.getOrPut(it.getString("emoji")) { mutableListOf() }.add(it.uuid("user_id").toString())
        }
        val readBy = conn.query("select user_id from message_reads where message_id = ? order by read_at limit 100", messageId) { it.uuid("user_id").toString() }
        val poll = loadPoll(conn, messageId, viewerId)
        val forwardedSender = base.forwardedFromId?.let { fid ->
            runCatching { UUID.fromString(fid) }.getOrNull()?.let { sourceId ->
                conn.queryOne(
                    "select p.username, p.display_name from messages fm left join profiles p on p.id = fm.sender_id where fm.id = ?",
                    sourceId,
                ) { it.strOrNull("username") to it.strOrNull("display_name") }
            }
        }
        val replyPreview = base.replyToId?.let { rid ->
            conn.queryOne("select content, deleted_at, type from messages where id = ?", UUID.fromString(rid)) {
                when {
                    it.instantOrNull("deleted_at") != null -> "[сообщение удалено]"
                    else -> humanizePreview(it.getString("type"), it.getString("content") ?: "")
                }
            }
        }
        return base.copy(
            attachments = attachments, reactions = reactions, readBy = readBy, poll = poll, replyToPreview = replyPreview,
            forwardedFromUsername = forwardedSender?.first,
            forwardedFromDisplayName = forwardedSender?.second,
        )
    }

    fun loadPoll(conn: Connection, messageId: UUID, viewerId: UUID?): PollDto? {
        val poll = conn.queryOne("select message_id, question, anonymous, created_by from polls where message_id = ?", messageId) {
            PollDto(
                messageId = it.uuid("message_id").toString(),
                question = it.getString("question"),
                anonymous = it.getBoolean("anonymous"),
                options = emptyList(),
                totalVotes = 0,
                createdBy = if (it.getBoolean("anonymous")) null else it.uuid("created_by").toString(),
            )
        } ?: return null
        val voterKey = viewerId?.let { pollVoterKey(messageId, it, poll.anonymous)?.toString() }
        val options = conn.query(
            """select o.id, o.option_index, o.text,
                      (select count(*) from poll_votes v where v.option_id = o.id) as votes,
                      exists(select 1 from poll_votes v2 where v2.option_id = o.id and v2.voter_key = ?) as voted
               from poll_options o where o.poll_id = ? order by o.option_index""",
            voterKey, messageId,
        ) {
            val optionId = it.uuid("id")
            PollOptionDto(
                id = optionId.toString(),
                index = it.getInt("option_index"),
                text = it.getString("text"),
                votes = it.getInt("votes"),
                votedByMe = it.getBoolean("voted"),
                voters = if (poll.anonymous) emptyList() else conn.query("select user_id from poll_votes where option_id = ? and user_id is not null", optionId) { v -> v.uuid("user_id").toString() },
            )
        }
        return poll.copy(options = options, totalVotes = options.sumOf { it.votes })
    }

    fun send(
        conversationId: UUID,
        senderId: UUID,
        clientId: UUID?,
        rawContent: String,
        type: String,
        replyToId: UUID?,
        attachmentIds: List<UUID>,
        metadata: JsonObject? = null,
        allowDuplicateClientIdReturn: Boolean = true,
    ): MessageDto = db.tx { c ->
        val access = requireAccess(c, conversationId, senderId)
        requireNotBanned(c, senderId)
        requireNotMuted(c, senderId)
        if (type !in setOf("text", "audio", "video", "video_note", "voice", "image", "file", "poll")) throw ServiceException(400, "Недопустимый тип сообщения")
        val content = rawContent.trim()
        if (content.length > 8000) throw ServiceException(400, "Сообщение слишком длинное")
        if (type != "poll" && content.isEmpty() && attachmentIds.isEmpty()) throw ServiceException(400, "Пустое сообщение")
        if (replyToId != null && c.queryOne("select 1 as x from messages where id = ? and conversation_id = ? and deleted_at is null", replyToId, conversationId) { true } != true) {
            throw ServiceException(400, "Сообщение для ответа не найдено")
        }
        if (clientId != null) {
            val existing = c.queryOne("select id from messages where sender_id = ? and client_id = ?", senderId, clientId) { it.uuid("id") }
            if (existing != null) {
                if (allowDuplicateClientIdReturn) return@tx loadMessage(c, existing, senderId)!!
                throw ServiceException(409, "Дубликат сообщения", "DUPLICATE")
            }
        }
        val mentions = resolveMentions(c, conversationId, senderId, content)
        val mergedMetadata = buildJsonObject {
            metadata?.forEach { (k, v) -> put(k, v) }
            put("mentions", buildJsonArray { mentions.forEach { add(kotlinx.serialization.json.JsonPrimitive(it.toString())) } })
        }
        val messageId = c.queryOne(
            """insert into messages (conversation_id, sender_id, client_id, content, type, reply_to_id, metadata)
               values (?, ?, ?, ?, ?, ?, ?)
               on conflict (sender_id, client_id) where client_id is not null do nothing
               returning id""",
            conversationId, senderId, clientId, content, type, replyToId, mergedMetadata,
        ) { it.uuid("id") } ?: run {
            val existing = c.queryOne("select id from messages where sender_id = ? and client_id = ?", senderId, clientId) { it.uuid("id") }
                ?: throw ServiceException(409, "Не удалось сохранить сообщение")
            return@tx loadMessage(c, existing, senderId)!!
        }
        if (type == "poll") {
            val poll = runCatching { appJson.parseToJsonElement(content).jsonObject }.getOrNull()
                ?: throw ServiceException(400, "Некорректные данные опроса")
            val question = poll["question"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val options = (poll["options"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.orEmpty()
            val anonymous = poll["anonymous"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            if (question.isBlank() || options.size !in 2..10) throw ServiceException(400, "Опрос должен содержать вопрос и от 2 до 10 вариантов")
            c.exec("insert into polls (message_id, question, anonymous, created_by) values (?, ?, ?, ?)", messageId, question.take(500), anonymous, senderId)
            options.forEachIndexed { index, text ->
                c.exec("insert into poll_options (poll_id, option_index, text) values (?, ?, ?)", messageId, index, text.take(200))
            }
        }
        val fwdSource = metadata?.get("forwardedFromId")?.jsonPrimitive?.contentOrNull?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (fwdSource != null) {
            c.exec("update messages set forwarded_from_id = ? where id = ?", fwdSource, messageId)
        }
        attachmentIds.distinct().forEach { attachmentId ->
            val updated = c.exec("update message_attachments set message_id = ? where id = ? and uploader_id = ? and message_id is null", messageId, attachmentId, senderId)
            if (updated == 0) throw ServiceException(400, "Вложение не найдено или уже прикреплено")
        }
        c.exec("update conversations set last_message_at = now(), updated_at = now() where id = ?", conversationId)
        // Sender has implicitly read their own message.
        c.exec("update conversation_members set last_read_at = now(), last_read_message_id = ? where conversation_id = ? and user_id = ?", messageId, conversationId, senderId)
        c.exec("insert into message_reads (message_id, user_id) values (?, ?) on conflict do nothing", messageId, senderId)

        mentions.filter { it != senderId }.forEach { mentioned ->
            val action = buildJsonObject {
                put("conversationId", conversationId.toString())
                put("messageId", messageId.toString())
                put("type", "mention")
            }
            c.exec(
                "insert into notifications (user_id, type, actor_id, conversation_id, message_id, content, action_data) values (?, 'mention', ?, ?, ?, ?, ?)",
                mentioned, senderId, conversationId, messageId, content.take(200), action,
            )
        }
        loadMessage(c, messageId, senderId)!!
    }

    private fun resolveMentions(conn: Connection, conversationId: UUID, senderId: UUID, content: String): List<UUID> {
        if (!content.contains('@')) return emptyList()
        val tokens = Regex("@([A-Za-z0-9_.-]{2,32})").findAll(content).map { it.groupValues[1].lowercase() }.toSet()
        if (tokens.isEmpty()) return emptyList()
        val result = LinkedHashSet<UUID>()
        tokens.forEach { token ->
            when (token) {
                "admin", "admins" -> conn.query(
                    "select user_id from conversation_members where conversation_id = ? and left_at is null and role in ('owner','admin')",
                    conversationId,
                ) { result.add(it.uuid("user_id")) }
                "moder", "moderator", "moderators" -> conn.query(
                    "select user_id from conversation_members where conversation_id = ? and left_at is null and role in ('owner','admin','moderator')",
                    conversationId,
                ) { result.add(it.uuid("user_id")) }
                else -> conn.queryOne(
                    """select p.id from profiles p join conversation_members cm on cm.user_id = p.id
                       where cm.conversation_id = ? and cm.left_at is null and lower(p.username) = ? and p.deleted_at is null""",
                    conversationId, token,
                ) { result.add(it.uuid("id")) }
            }
        }
        result.remove(senderId)
        return result.toList()
    }

    fun list(conversationId: UUID, userId: UUID, before: UUID?, limit: Int): MessagesPageDto = db.readOnly { c ->
        requireAccess(c, conversationId, userId)
        requireNotBanned(c, userId)
        val pageSize = limit.coerceIn(1, 100)
        val cursor = before?.let { bid ->
            c.queryOne("select created_at, id from messages where id = ? and conversation_id = ?", bid, conversationId) { it.instant("created_at") to it.uuid("id") }
                ?: throw ServiceException(400, "Некорректный курсор пагинации")
        }
        val rows = if (cursor == null) {
            c.query(
                """select m.id from messages m where m.conversation_id = ? and m.deleted_at is null
                   order by m.created_at desc, m.id desc limit ?""",
                conversationId, pageSize + 1,
            ) { it.uuid("id") }
        } else {
            c.query(
                """select m.id from messages m where m.conversation_id = ? and m.deleted_at is null
                   and (m.created_at, m.id) < (?, ?) order by m.created_at desc, m.id desc limit ?""",
                conversationId, cursor.first, cursor.second, pageSize + 1,
            ) { it.uuid("id") }
        }
        val hasMore = rows.size > pageSize
        val ids = rows.take(pageSize).reversed()
        val messages = ids.mapNotNull { loadMessage(c, it, userId) }
        MessagesPageDto(messages = messages, hasMore = hasMore, nextBefore = if (hasMore) ids.firstOrNull()?.toString() else null)
    }

    fun edit(messageId: UUID, userId: UUID, content: String): MessageDto = db.tx { c ->
        val trimmed = content.trim()
        if (trimmed.isEmpty() || trimmed.length > 8000) throw ServiceException(400, "Некорректный текст сообщения")
        val row = c.queryOne("select conversation_id, sender_id, type, deleted_at from messages where id = ?", messageId) {
            Triple(it.uuid("conversation_id"), it.uuidOrNull("sender_id"), it.instantOrNull("deleted_at"))
        } ?: throw ServiceException(404, "Сообщение не найдено")
        if (row.third != null) throw ServiceException(410, "Сообщение удалено")
        if (row.second != userId) throw ServiceException(403, "Редактировать можно только свои сообщения")
        requireAccess(c, row.first, userId)
        requireNotBanned(c, userId)
        requireNotMuted(c, userId)
        c.exec("update messages set content = ?, edited_at = now() where id = ?", trimmed, messageId)
        loadMessage(c, messageId, userId)!!
    }

    fun delete(messageId: UUID, principal: Principal): Boolean = db.tx { c ->
        val row = c.queryOne("select conversation_id, sender_id, deleted_at from messages where id = ?", messageId) {
            Triple(it.uuid("conversation_id"), it.uuidOrNull("sender_id"), it.instantOrNull("deleted_at"))
        } ?: throw ServiceException(404, "Сообщение не найдено")
        if (row.third != null) return@tx true
        val access = requireAccess(c, row.first, principal.id, allowPublicAutoJoin = false).let {
            if (it.role == "member" && principal.isModerator) it.copy(role = if (principal.isAdmin) "admin" else "moderator") else it
        }
        val allowed = row.second == principal.id || principal.isModerator || access.role in setOf("owner", "admin", "moderator")
        if (!allowed) throw ServiceException(403, "Недостаточно прав для удаления сообщения")
        c.exec("update messages set deleted_at = now(), deleted_by = ?, content = '', metadata = '{\"mentions\":[]}'::jsonb where id = ?", principal.id, messageId)
        c.exec("update polls set question = question where message_id = ?", messageId)
        true
    }

    fun addReaction(messageId: UUID, userId: UUID, emoji: String): Boolean = db.tx { c ->
        val clean = emoji.trim()
        if (clean.isEmpty() || clean.length > 32) throw ServiceException(400, "Некорректная реакция")
        val convId = c.queryOne("select conversation_id from messages where id = ? and deleted_at is null", messageId) { it.uuid("conversation_id") }
            ?: throw ServiceException(404, "Сообщение не найдено")
        requireAccess(c, convId, userId, allowPublicAutoJoin = false)
        requireNotBanned(c, userId)
        c.exec("insert into message_reactions (message_id, user_id, emoji) values (?, ?, ?) on conflict do nothing", messageId, userId, clean)
        true
    }

    fun removeReaction(messageId: UUID, userId: UUID, emoji: String): Boolean = db.tx { c ->
        val convId = c.queryOne("select conversation_id from messages where id = ?", messageId) { it.uuid("conversation_id") }
            ?: throw ServiceException(404, "Сообщение не найдено")
        requireAccess(c, convId, userId, allowPublicAutoJoin = false)
        c.exec("delete from message_reactions where message_id = ? and user_id = ? and emoji = ?", messageId, userId, emoji)
        true
    }

    fun markRead(conversationId: UUID, userId: UUID, messageId: UUID?): Int = db.tx { c ->
        requireAccess(c, conversationId, userId)
        val target = if (messageId != null) {
            c.queryOne("select id, created_at from messages where id = ? and conversation_id = ? and deleted_at is null", messageId, conversationId) {
                it.uuid("id") to it.instant("created_at")
            } ?: throw ServiceException(404, "Сообщение не найдено")
        } else {
            c.queryOne("select id, created_at from messages where conversation_id = ? and deleted_at is null order by created_at desc, id desc limit 1", conversationId) {
                it.uuid("id") to it.instant("created_at")
            } ?: return@tx 0
        }
        c.exec(
            """insert into message_reads (message_id, user_id)
               select m.id, ? from messages m
               where m.conversation_id = ? and m.deleted_at is null and (m.created_at, m.id) <= (?, ?) and m.sender_id is distinct from ?
               on conflict do nothing""",
            userId, conversationId, target.second, target.first, userId,
        )
        c.exec("update conversation_members set last_read_at = now(), last_read_message_id = ? where conversation_id = ? and user_id = ?", target.first, conversationId, userId)
        c.queryOne("select count(*) as c from messages where conversation_id = ? and deleted_at is null and (created_at, id) > (?, ?) and sender_id is distinct from ?", conversationId, target.second, target.first, userId) { it.getInt("c") } ?: 0
    }

    fun markDeliveredRead(conversationId: UUID, userId: UUID): Int = markRead(conversationId, userId, null)

    fun clearConversation(conversationId: UUID, principal: Principal): Int = db.tx { c ->
        val access = requireAccess(c, conversationId, principal.id, allowPublicAutoJoin = false)
        val allowed = principal.isModerator || access.role in setOf("owner", "admin", "moderator")
        if (!allowed) throw ServiceException(403, "Недостаточно прав для очистки истории")
        c.exec(
            "update messages set deleted_at = now(), deleted_by = ?, content = '', metadata = '{\"mentions\":[]}'::jsonb where conversation_id = ? and deleted_at is null",
            principal.id, conversationId,
        )
    }

    fun search(conversationId: UUID, userId: UUID, query: String): List<MessageDto> = db.readOnly { c ->
        requireAccess(c, conversationId, userId)
        requireNotBanned(c, userId)
        val q = query.trim()
        if (q.length < 2) return@readOnly emptyList()
        val pattern = "%${q.replace("%", "\\%").replace("_", "\\_")}%"
        c.query(
            """select id from messages where conversation_id = ? and deleted_at is null and content ilike ?
               order by created_at desc limit 50""",
            conversationId, pattern,
        ) { it.uuid("id") }.mapNotNull { loadMessage(c, it, userId) }
    }

    fun forward(messageId: UUID, userId: UUID, conversationIds: List<UUID>): List<MessageDto> {
        if (conversationIds.isEmpty()) throw ServiceException(400, "Не выбран получатель")
        if (conversationIds.size > 20) throw ServiceException(400, "Слишком много получателей")
        val source = db.readOnly { c ->
            val base = loadMessage(c, messageId, userId) ?: throw ServiceException(404, "Сообщение не найдено")
            if (base.deleted) throw ServiceException(410, "Сообщение удалено")
            val sourceConv = c.queryOne("select conversation_id from messages where id = ?", messageId) { it.uuid("conversation_id") }!!
            requireAccess(c, sourceConv, userId, allowPublicAutoJoin = false)
            val attachmentRows = c.query("select id from message_attachments where message_id = ?", messageId) { it.uuid("id") }
            Triple(base, sourceConv, attachmentRows)
        }
        val (msg, _, attachmentRows) = source
        return conversationIds.distinct().map { target ->
            val clientId = UUID.randomUUID()
            val newMessage = send(
                conversationId = target,
                senderId = userId,
                clientId = clientId,
                rawContent = msg.content,
                type = if (msg.type == "poll") "poll" else msg.type,
                replyToId = null,
                attachmentIds = emptyList(),
                metadata = buildJsonObject { put("forwardedFromId", messageId.toString()) },
            )
            db.tx { c ->
                c.exec("update messages set forwarded_from_id = ? where id = ?", messageId, UUID.fromString(newMessage.id))
                attachmentRows.forEach { att ->
                    c.exec(
                        """insert into message_attachments (message_id, uploader_id, bucket, object_path, file_name, content_type, size_bytes, metadata)
                           select ?, ?, bucket, object_path, file_name, content_type, size_bytes, metadata from message_attachments where id = ?""",
                        UUID.fromString(newMessage.id), userId, att,
                    )
                }
            }
            db.readOnly { c -> loadMessage(c, UUID.fromString(newMessage.id), userId)!! }
        }
    }

    // ---- polls ----
    fun createPoll(conversationId: UUID, userId: UUID, question: String, options: List<String>, anonymous: Boolean, clientId: UUID? = null): MessageDto {
        val payload = buildJsonObject {
            put("question", question.trim())
            put("anonymous", anonymous)
            put("options", buildJsonArray { options.forEach { add(kotlinx.serialization.json.JsonPrimitive(it.trim())) } })
        }
        return send(conversationId, userId, clientId, payload.toString(), "poll", null, emptyList())
    }

    fun votePoll(messageId: UUID, userId: UUID, optionIndex: Int): PollDto = db.tx { c ->
        val poll = c.queryOne("select p.message_id, p.question, p.anonymous, p.created_by, m.conversation_id from polls p join messages m on m.id = p.message_id where p.message_id = ? and m.deleted_at is null", messageId) {
            listOf(it.uuid("message_id"), it.getString("question"), it.getBoolean("anonymous"), it.uuid("created_by"), it.uuid("conversation_id"))
        } ?: throw ServiceException(404, "Опрос не найден")
        val anonymous = poll[2] as Boolean
        requireAccess(c, poll[4] as UUID, userId)
        requireNotBanned(c, userId)
        val optionId = c.queryOne("select id from poll_options where poll_id = ? and option_index = ?", messageId, optionIndex) { it.uuid("id") }
            ?: throw ServiceException(400, "Вариант ответа не найден")
        val voterKey = pollVoterKey(messageId, userId, anonymous)!!
        val alreadyVoted = c.queryOne("select 1 as x from poll_votes where poll_id = ? and voter_key = ?", messageId, voterKey.toString()) { true } == true
        if (alreadyVoted) throw ServiceException(409, "Вы уже проголосовали")
        // For anonymous polls user_id stays NULL: the real voter is not retained anywhere.
        c.exec(
            "insert into poll_votes (poll_id, user_id, voter_key, option_id) values (?, ?, ?, ?)",
            messageId, if (anonymous) null else userId, voterKey.toString(), optionId,
        )
        loadPoll(c, messageId, userId)!!
    }

    private fun pollVoterKey(messageId: UUID, userId: UUID, anonymous: Boolean): UUID? = when {
        !anonymous -> userId
        else -> UUID.nameUUIDFromBytes("convert-anon-poll:$messageId:$userId".toByteArray())
    }
}

/** Shell-friendly preview used for reply quotes: attachments read as words, never as raw URLs. */
internal fun humanizePreview(type: String, content: String): String {
    val raw = content.trim()
    return when (type) {
        "voice", "audio" -> "Голосовое сообщение"
        "video_note" -> "Видеосообщение (кружок)"
        "video" -> "Видео"
        "image" -> "Изображение"
        "file" -> "Файл"
        "poll" -> "Опрос"
        else -> {
            val fileMatch = Regex("^📎\\s*\\[([^\\]]+)]\\([^)]+\\)$").find(raw)
            when {
                fileMatch != null -> "Файл: ${fileMatch.groupValues[1]}"
                raw.startsWith("![") && raw.contains("](") -> "Изображение"
                raw.startsWith("http://") || raw.startsWith("https://") -> "Вложение"
                else -> raw.take(120)
            }
        }
    }
}

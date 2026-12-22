package chat.convert.backend.federation

import chat.convert.backend.api.AttachmentDto
import chat.convert.backend.api.ConversationDto
import chat.convert.backend.api.MessageDto
import chat.convert.backend.api.MessagesPageDto
import chat.convert.backend.api.SendMessageRequest
import chat.convert.backend.api.UserDto
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import chat.convert.backend.mesh.FederationEnvelope
import chat.convert.backend.mesh.FederationService
import chat.convert.backend.mesh.MeshService
import chat.convert.backend.mesh.meshJson
import chat.convert.backend.repo.ServiceException
import chat.convert.backend.repo.UsersRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.encodeToJsonElement
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

@Serializable data class FederatedStartRequest(val address: String)
@Serializable internal data class DirectInitPayload(
    val threadId: String, val fromAddress: String, val fromUserId: String, val fromUsername: String,
    val fromDisplayName: String? = null, val fromAvatarUrl: String? = null, val toUsername: String, val toUserId: String? = null,
)
@Serializable internal data class DirectMessagePayload(
    val threadId: String, val messageId: String, val clientId: String, val senderAddress: String, val senderId: String,
    val senderUsername: String, val senderDisplayName: String? = null, val senderAvatarUrl: String? = null,
    val content: String, val type: String = "text", val replyToId: String? = null, val createdAt: String,
)
data class FederatedConversationRow(
    val id: UUID, val threadId: UUID, val ownerUserId: UUID, val peerServerId: String, val peerUserId: String?,
    val peerUsername: String, val peerDisplayName: String?, val peerAvatarUrl: String?, val peerAddress: String,
    val createdAt: Instant, val updatedAt: Instant, val lastMessageAt: Instant, val lastReadAt: Instant?,
)

class FederatedChatService(
    private val db: Db,
    private val users: UsersRepository,
    private val federation: FederationService,
    private val mesh: MeshService,
) {
    private val log = LoggerFactory.getLogger("FederatedChat")
    var onConversationCreated: (suspend (UUID, ConversationDto) -> Unit)? = null
    var onMessageCreated: (suspend (UUID, MessageDto) -> Unit)? = null
    var onOutboxSuggested: (() -> Unit)? = null

    fun get(conversationId: UUID, ownerId: UUID): ConversationDto? = db.readOnly { c ->
        rowById(c, conversationId, ownerId)?.let { toConversation(c, it) }
    }

    fun list(ownerId: UUID): List<ConversationDto> = db.readOnly { c ->
        c.query("select * from federated_conversations where owner_user_id = ? and deleted_at is null order by last_message_at desc", ownerId) { it.toRow() }
            .map { toConversation(c, it) }
    }

    suspend fun startConversation(owner: UserDto, rawAddress: String): ConversationDto {
        val address = rawAddress.trim().removePrefix("@")
        if (address.isEmpty()) throw ServiceException(400, "Укажите адрес пользователя в формате username@server", "ADDRESS_REQUIRED")
        val resolved = federation.resolveUserAddress(address)
        if (resolved.homeServerId == mesh.identity.serverId) throw ServiceException(400, "Пользователь на этом же сервере — создайте обычный чат", "FEDERATED_LOCAL_USER")
        val ownerId = UUID.fromString(owner.id)
        val existing = db.readOnly { c ->
            c.queryOne("select * from federated_conversations where owner_user_id = ? and lower(peer_address) = lower(?) and deleted_at is null", ownerId, resolved.address) { it.toRow() }
        }
        if (existing != null) return db.readOnly { c -> toConversation(c, existing) }!!

        val localAddress = "@${owner.username}@${mesh.identity.serverId}"
        val convId = UUID.randomUUID()
        val threadId = UUID.randomUUID()
        val now = Instant.now()
        db.tx { c ->
            c.exec(
                """insert into federated_conversations
                   (id, thread_id, owner_user_id, peer_server_id, peer_user_id, peer_username, peer_display_name, peer_avatar_url, peer_address, created_at, updated_at, last_message_at, last_read_at)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                convId, threadId, ownerId, resolved.homeServerId, resolved.user.id, resolved.user.username,
                resolved.user.displayName, resolved.user.avatarUrl, resolved.address, now, now, now, now,
            )
        }
        val payload = DirectInitPayload(threadId.toString(), localAddress, owner.id, owner.username, owner.displayName, owner.avatarUrl, resolved.user.username, resolved.user.id)
        federation.enqueue(resolved.homeServerId, "direct.init", meshJson.encodeToJsonElement(payload).let { it as kotlinx.serialization.json.JsonObject })
        onOutboxSuggested?.invoke()
        return db.readOnly { c -> toConversation(c, rowById(c, convId, ownerId)!!) }!!
    }

    suspend fun sendMessage(owner: UserDto, conversationId: UUID, req: SendMessageRequest): MessageDto {
        val ownerId = UUID.fromString(owner.id)
        val row = db.readOnly { c -> rowById(c, conversationId, ownerId) } ?: throw ServiceException(404, "Федеративный чат не найден")
        val content = req.content.trim()
        if (req.type !in setOf("text", "audio", "video", "video_note", "voice", "image", "file")) throw ServiceException(400, "Недопустимый тип сообщения")
        if (content.length > 8000) throw ServiceException(400, "Сообщение слишком длинное")
        if (content.isEmpty()) throw ServiceException(400, "Пустое сообщение")
        val clientId = req.clientId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: UUID.randomUUID()
        val replyTo = req.replyToId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val now = Instant.now()
        val messageId = UUID.randomUUID()
        db.tx { c ->
            val existing = c.queryOne("select id from federated_messages where thread_id = ? and owner_user_id = ? and client_id = ?", row.threadId, ownerId, clientId) { it.uuid("id") }
            if (existing != null) return@tx
            c.exec(
                """insert into federated_messages
                   (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, reply_to_id, metadata, created_at)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)""",
                messageId, row.threadId, ownerId, clientId, owner.id, owner.username, owner.displayName, owner.avatarUrl, content, req.type, replyTo,
                (req.metadata ?: kotlinx.serialization.json.JsonObject(emptyMap())).toString(), now,
            )
            c.exec("update federated_conversations set updated_at = ?, last_message_at = ? where id = ?", now, now, conversationId)
        }
        val stored = db.readOnly { c ->
            c.queryOne("select * from federated_messages where thread_id = ? and owner_user_id = ? and client_id = ?", row.threadId, ownerId, clientId) { it.toMessage(row.id) }
        } ?: throw ServiceException(500, "Не удалось сохранить сообщение")
        if (stored.id != messageId.toString()) return stored
        val payload = DirectMessagePayload(
            row.threadId.toString(), messageId.toString(), clientId.toString(), "@${owner.username}@${mesh.identity.serverId}",
            owner.id, owner.username, owner.displayName, owner.avatarUrl, content, req.type, replyTo?.toString(), now.toString(),
        )
        federation.enqueue(row.peerServerId, "direct.message", meshJson.encodeToJsonElement(payload).let { it as kotlinx.serialization.json.JsonObject })
        onOutboxSuggested?.invoke()
        return stored
    }

    fun messages(ownerId: UUID, conversationId: UUID, before: UUID?, limit: Int): MessagesPageDto = db.readOnly { c ->
        val row = rowById(c, conversationId, ownerId) ?: throw ServiceException(404, "Федеративный чат не найден")
        val pageSize = limit.coerceIn(1, 100)
        val cursor = before?.let { id ->
            c.queryOne("select created_at, id from federated_messages where id = ? and thread_id = ? and owner_user_id = ?", id, row.threadId, ownerId) { it.instant("created_at") to it.uuid("id") }
                ?: throw ServiceException(400, "Некорректный курсор пагинации")
        }
        val rows = if (cursor == null) {
            c.query("select id from federated_messages where thread_id = ? and owner_user_id = ? and deleted_at is null order by created_at desc, id desc limit ?", row.threadId, ownerId, pageSize + 1) { it.uuid("id") }
        } else {
            c.query(
                """select id from federated_messages where thread_id = ? and owner_user_id = ? and deleted_at is null
                   and (created_at, id) < (?, ?) order by created_at desc, id desc limit ?""",
                row.threadId, ownerId, cursor.first, cursor.second, pageSize + 1,
            ) { it.uuid("id") }
        }
        val hasMore = rows.size > pageSize
        val ids = rows.take(pageSize).reversed()
        val messages = ids.mapNotNull { id -> c.queryOne("select * from federated_messages where id = ?", id) { it.toMessage(row.id) } }
        MessagesPageDto(messages = messages, hasMore = hasMore, nextBefore = if (hasMore) ids.firstOrNull()?.toString() else null)
    }

    fun markRead(ownerId: UUID, conversationId: UUID) {
        db.tx { c -> c.exec("update federated_conversations set last_read_at = now() where id = ? and owner_user_id = ?", conversationId, ownerId) }
    }

    fun delete(ownerId: UUID, conversationId: UUID) {
        db.tx { c -> c.exec("update federated_conversations set deleted_at = now() where id = ? and owner_user_id = ?", conversationId, ownerId) }
    }

    suspend fun process(envelope: FederationEnvelope) {
        when (envelope.kind) {
            "direct.init" -> processInit(envelope)
            "direct.message" -> processMessage(envelope)
            else -> return
        }
    }

    private suspend fun processInit(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(DirectInitPayload.serializer(), envelope.payload) }.getOrNull() ?: run { log.warn("direct.init decode failed {}", envelope.payload); return }
        val target = users.findByUsername(UsersRepository.sanitizeUsername(payload.toUsername)) ?: return
        val targetId = UUID.fromString(target.id)
        val threadId = runCatching { UUID.fromString(payload.threadId) }.getOrNull() ?: return
        val existing = db.readOnly { c -> c.queryOne("select * from federated_conversations where owner_user_id = ? and thread_id = ?", targetId, threadId) { it.toRow() } }
        if (existing != null) return
        val convId = UUID.randomUUID()
        val now = Instant.now()
        db.tx { c ->
            c.exec(
                """insert into federated_conversations
                   (id, thread_id, owner_user_id, peer_server_id, peer_user_id, peer_username, peer_display_name, peer_avatar_url, peer_address, created_at, updated_at, last_message_at, last_read_at)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                   on conflict (owner_user_id, peer_address) do nothing""",
                convId, threadId, targetId, envelope.sourceServerId, payload.fromUserId, payload.fromUsername,
                payload.fromDisplayName, payload.fromAvatarUrl, payload.fromAddress, now, now, now, now,
            )
        }
        val conv = db.readOnly { c -> rowById(c, convId, targetId)?.let { toConversation(c, it) } } ?: return
        onConversationCreated?.invoke(targetId, conv)
    }

    private suspend fun processMessage(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(DirectMessagePayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val threadId = runCatching { UUID.fromString(payload.threadId) }.getOrNull() ?: return
        val clientId = runCatching { UUID.fromString(payload.clientId) }.getOrNull() ?: return
        val messageId = runCatching { UUID.fromString(payload.messageId) }.getOrNull() ?: UUID.randomUUID()
        val row = db.readOnly { c ->
            c.queryOne("select * from federated_conversations where thread_id = ? and peer_address = ? and deleted_at is null", threadId, payload.senderAddress) { it.toRow() }
                ?: c.queryOne("select * from federated_conversations where thread_id = ? and peer_server_id = ? and deleted_at is null", threadId, envelope.sourceServerId) { it.toRow() }
        } ?: return
        val created = runCatching { Instant.parse(payload.createdAt) }.getOrNull() ?: Instant.now()
        val inserted = db.tx { c ->
            val existing = c.queryOne("select id from federated_messages where thread_id = ? and owner_user_id = ? and id = ?", row.threadId, row.ownerUserId, messageId) { it.uuid("id") }
            if (existing != null) return@tx false
            try {
                c.exec(
                    """insert into federated_messages
                       (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, reply_to_id, metadata, created_at)
                       values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '{}'::jsonb, ?)""",
                    messageId, row.threadId, row.ownerUserId, clientId, payload.senderId, payload.senderUsername, payload.senderDisplayName,
                    payload.senderAvatarUrl, payload.content.take(8000), payload.type.take(32),
                    payload.replyToId?.let { runCatching { UUID.fromString(it) }.getOrNull() }, created,
                )
                c.exec("update federated_conversations set updated_at = now(), last_message_at = greatest(last_message_at, ?) where id = ?", created, row.id)
                true
            } catch (e: Exception) {
                log.debug("Federated message insert skipped: {}", e.message)
                false
            }
        }
        if (!inserted) return
        val message = db.readOnly { c -> c.queryOne("select * from federated_messages where id = ?", messageId) { it.toMessage(row.id) } } ?: return
        onMessageCreated?.invoke(row.ownerUserId, message)
    }

    private fun rowById(c: Connection, conversationId: UUID, ownerId: UUID): FederatedConversationRow? =
        c.queryOne("select * from federated_conversations where id = ? and owner_user_id = ? and deleted_at is null", conversationId, ownerId) { it.toRow() }

    private fun toConversation(c: Connection, row: FederatedConversationRow): ConversationDto {
        val last = c.queryOne("select * from federated_messages where thread_id = ? and owner_user_id = ? and deleted_at is null order by created_at desc, id desc limit 1", row.threadId, row.ownerUserId) { it.toMessage(row.id) }
        val unread = c.queryOne(
            "select count(*) as c from federated_messages where thread_id = ? and owner_user_id = ? and sender_id <> ? and deleted_at is null and created_at > coalesce(?, '-infinity'::timestamptz)",
            row.threadId, row.ownerUserId, row.ownerUserId.toString(), row.lastReadAt,
        ) { it.getInt("c") } ?: 0
        val peerId = row.peerUserId ?: "${row.peerUsername}@${row.peerServerId}"
        val peer = UserDto(
            id = peerId, email = null, username = row.peerUsername, displayName = row.peerDisplayName,
            avatarUrl = row.peerAvatarUrl, role = "user", status = "offline", createdAt = row.createdAt.toString(),
        )
        return ConversationDto(
            id = row.id.toString(), type = "direct",
            name = row.peerDisplayName?.takeIf { it.isNotBlank() } ?: row.peerUsername,
            createdBy = row.ownerUserId.toString(), createdAt = row.createdAt.toString(), updatedAt = row.updatedAt.toString(),
            lastMessageAt = row.lastMessageAt.toString(), lastMessage = last, unreadCount = unread,
            members = emptyList(), memberIds = listOf(row.ownerUserId.toString(), peerId),
            lastReadAt = row.lastReadAt?.toString(), otherUser = peer, joined = true, federated = true,
        )
    }

    private fun ResultSet.toRow(): FederatedConversationRow = FederatedConversationRow(
        uuid("id"), uuid("thread_id"), uuid("owner_user_id"), getString("peer_server_id"), strOrNull("peer_user_id"),
        getString("peer_username"), strOrNull("peer_display_name"), strOrNull("peer_avatar_url"), getString("peer_address"),
        instant("created_at"), instant("updated_at"), instant("last_message_at"), instantOrNull("last_read_at"),
    )

    private fun ResultSet.toMessage(conversationId: UUID): MessageDto = MessageDto(
        id = uuid("id").toString(), conversationId = conversationId.toString(), senderId = getString("sender_id"),
        senderUsername = strOrNull("sender_username"), senderDisplayName = strOrNull("sender_display_name"),
        senderAvatarUrl = strOrNull("sender_avatar_url"), content = getString("content"), type = getString("type") ?: "text",
        replyToId = strOrNull("reply_to_id"), attachments = emptyList<AttachmentDto>(), createdAt = instant("created_at").toString(),
        clientId = strOrNull("client_id"),
    )
}

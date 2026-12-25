package chat.convert.backend.federation

import chat.convert.backend.api.AddMembersRequest
import chat.convert.backend.api.AttachmentDto
import chat.convert.backend.api.ConversationDto
import chat.convert.backend.api.MemberDto
import chat.convert.backend.api.MessageDto
import chat.convert.backend.api.MessagesPageDto
import chat.convert.backend.api.RoomFeatures
import chat.convert.backend.api.RoomFeaturesRequest
import chat.convert.backend.api.SendMessageRequest
import chat.convert.backend.api.UpdateConversationRequest
import chat.convert.backend.api.UserDto
import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

@Serializable data class FederatedStartRequest(
    val address: String = "",
    val type: String = "direct",
    val name: String? = null,
    val description: String? = null,
    val memberIds: List<String> = emptyList(),
    val memberAddresses: List<String> = emptyList(),
)

@Serializable data class FederatedGroupMember(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val homeServerId: String,
    val address: String,
    val role: String = "member",
)

@Serializable internal data class DirectInitPayload(
    val threadId: String, val fromAddress: String, val fromUserId: String, val fromUsername: String,
    val fromDisplayName: String? = null, val fromAvatarUrl: String? = null, val toUsername: String, val toUserId: String? = null,
)

@Serializable internal data class DirectMessagePayload(
    val threadId: String, val messageId: String, val clientId: String, val senderAddress: String, val senderId: String,
    val senderUsername: String, val senderDisplayName: String? = null, val senderAvatarUrl: String? = null,
    val content: String, val type: String = "text", val replyToId: String? = null, val createdAt: String,
    val attachments: List<AttachmentDto> = emptyList(),
)

@Serializable internal data class GroupSyncPayload(
    val threadId: String, val name: String, val description: String? = null, val avatarUrl: String? = null,
    val ownerId: String, val ownerAddress: String, val members: List<FederatedGroupMember>,
    val createdAt: String, val version: Int = 1,
)

@Serializable internal data class GroupMessagePayload(
    val threadId: String, val messageId: String, val clientId: String, val senderAddress: String, val senderId: String,
    val senderUsername: String, val senderDisplayName: String? = null, val senderAvatarUrl: String? = null,
    val content: String, val type: String = "text", val replyToId: String? = null, val createdAt: String,
    val attachments: List<AttachmentDto> = emptyList(),
)

@Serializable internal data class FriendRequestPayload(
    val fromUserId: String, val fromUsername: String, val fromDisplayName: String? = null,
    val fromAvatarUrl: String? = null, val fromAddress: String, val toUserId: String,
)

@Serializable internal data class FriendDecisionPayload(
    val actorId: String, val actorUsername: String, val actorDisplayName: String? = null,
    val actorAvatarUrl: String? = null, val actorAddress: String, val peerId: String,
)

@Serializable internal data class FederatedReactionPayload(
    val threadId: String, val messageId: String, val emoji: String, val userId: String, val added: Boolean,
)

data class FederatedReactionOutcome(
    val threadId: UUID,
    /** (local conversation projection id, local owner user id) pairs that need a realtime event. */
    val projections: List<Pair<UUID, UUID>>,
)

data class FederatedConversationRow(
    val id: UUID, val threadId: UUID, val ownerUserId: UUID, val peerServerId: String, val peerUserId: String?,
    val peerUsername: String, val peerDisplayName: String?, val peerAvatarUrl: String?, val peerAddress: String,
    val createdAt: Instant, val updatedAt: Instant, val lastMessageAt: Instant, val lastReadAt: Instant?,
    val conversationType: String = "direct",
    val groupName: String? = null,
    val groupDescription: String? = null,
    val groupAvatarUrl: String? = null,
    val groupOwnerId: String? = null,
    val groupOwnerAddress: String? = null,
    val groupVersion: Int = 1,
    val membersJson: String = "[]",
    val featuresJson: String = "{}",
)

class FederatedChatService(
    private val db: Db,
    private val users: UsersRepository,
    private val federation: FederationService,
    private val mesh: MeshService,
    /** Builds short-lived signed media URLs for attachment metadata copied into federated messages. */
    private val attachmentUrlBuilder: (bucket: String, path: String) -> String? = { _, _ -> null },
) {
    private val log = LoggerFactory.getLogger("FederatedChat")
    var onConversationCreated: (suspend (UUID, ConversationDto) -> Unit)? = null
    var onConversationDeleted: (suspend (UUID, String) -> Unit)? = null
    var onMessageCreated: (suspend (UUID, MessageDto) -> Unit)? = null
    var onOutboxSuggested: (() -> Unit)? = null
    /** Called with (local user id, event type such as friend.request / friend.accepted). */
    var onFriendUpdated: (suspend (UUID, String) -> Unit)? = null
    /** Called for realtime reaction fan-out: (ownerId, conversationId, messageId, emoji, userId, added). */
    var onReactionUpdated: (suspend (UUID, String, String, String, String, Boolean) -> Unit)? = null

    private val localServerId: String get() = mesh.identity.serverId
    private val attachmentListSerializer = ListSerializer(AttachmentDto.serializer())

    fun get(conversationId: UUID, ownerId: UUID): ConversationDto? = db.readOnly { c ->
        rowById(c, conversationId, ownerId)?.let { toConversation(c, it) }
    }

    fun getByThread(threadId: UUID, ownerId: UUID): ConversationDto? = db.readOnly { c ->
        c.queryOne("select * from federated_conversations where thread_id = ? and owner_user_id = ? and deleted_at is null", threadId, ownerId) { it.toRow() }
            ?.let { toConversation(c, it) }
    }

    fun list(ownerId: UUID): List<ConversationDto> = db.readOnly { c ->
        c.query("select * from federated_conversations where owner_user_id = ? and deleted_at is null order by last_message_at desc", ownerId) { it.toRow() }
            .map { toConversation(c, it) }
    }

    private fun localMember(user: UserDto): FederatedGroupMember = FederatedGroupMember(
        userId = user.id, username = user.username, displayName = user.displayName, avatarUrl = user.avatarUrl,
        homeServerId = localServerId, address = "${user.username}@$localServerId", role = "member",
    )

    /**
     * Local users who share a federated conversation projection and should receive same-node
     * typing hints. Returns null when [ownerId] is not a member of the conversation.
     */
    fun localTypingRecipients(conversationId: UUID, ownerId: UUID): List<UUID>? = db.readOnly { c ->
        val threadId = c.queryOne(
            "select thread_id from federated_conversations where id = ? and owner_user_id = ? and deleted_at is null",
            conversationId, ownerId,
        ) { it.uuid("thread_id") } ?: return@readOnly null
        c.query(
            "select distinct owner_user_id from federated_conversations where thread_id = ? and deleted_at is null",
            threadId,
        ) { it.uuid("owner_user_id") }.filter { it != ownerId }
    }

    private fun rememberKnownUsers(members: List<FederatedGroupMember>) {
        val remote = members.filter { it.homeServerId.isNotBlank() && it.homeServerId != localServerId }
        if (remote.isEmpty()) return
        db.tx { c ->
            for (m in remote) {
                val uid = runCatching { UUID.fromString(m.userId) }.getOrNull() ?: continue
                c.exec(
                    """insert into federated_known_users (user_id, username, display_name, avatar_url, home_server_id, address, updated_at)
                       values (?, ?, ?, ?, ?, ?, now())
                       on conflict (user_id) do update set username = excluded.username, display_name = excluded.display_name,
                         avatar_url = excluded.avatar_url, home_server_id = excluded.home_server_id, address = excluded.address, updated_at = now()""",
                    uid, m.username, m.displayName, m.avatarUrl, m.homeServerId, m.address,
                )
            }
        }
    }

    private suspend fun buildGroupMembers(owner: UserDto, memberIds: List<String>, memberAddresses: List<String>): List<FederatedGroupMember> {
        val result = LinkedHashMap<String, FederatedGroupMember>()
        val ownerMember = localMember(owner).copy(role = "owner")
        result[ownerMember.homeServerId + ":" + ownerMember.username.lowercase()] = ownerMember
        for (rawId in memberIds) {
            val id = runCatching { UUID.fromString(rawId.trim()) }.getOrNull() ?: continue
            if (id.toString() == owner.id) continue
            val user = users.findById(id, UUID.fromString(owner.id)) ?: continue
            val member = localMember(user)
            result[member.homeServerId + ":" + member.username.lowercase()] = member
        }
        for (raw in memberAddresses) {
            val address = raw.trim().removePrefix("@")
            if (address.isEmpty()) continue
            val resolved = federation.resolveUserAddress(address)
            // A local address resolves to this same node; treat it as a local member.
            if (resolved.homeServerId == localServerId) {
                val local = users.findByUsername(UsersRepository.sanitizeUsername(resolved.user.username)) ?: continue
                if (local.id == owner.id) continue
                val member = localMember(local)
                result[member.homeServerId + ":" + member.username.lowercase()] = member
            } else {
                val member = FederatedGroupMember(
                    userId = resolved.user.id, username = resolved.user.username, displayName = resolved.user.displayName,
                    avatarUrl = resolved.user.avatarUrl, homeServerId = resolved.homeServerId,
                    address = "${resolved.user.username}@${resolved.homeServerId}", role = "member",
                )
                result[member.homeServerId + ":" + member.username.lowercase()] = member
            }
        }
        rememberKnownUsers(result.values.toList())
        return result.values.toList()
    }

    suspend fun startConversation(owner: UserDto, rawAddress: String): ConversationDto {
        val address = rawAddress.trim().removePrefix("@")
        if (address.isEmpty()) throw ServiceException(400, "Укажите адрес пользователя в формате username@server", "ADDRESS_REQUIRED")
        val resolved = federation.resolveUserAddress(address)
        if (resolved.homeServerId == localServerId) throw ServiceException(400, "Пользователь на этом же сервере — создайте обычный чат", "FEDERATED_LOCAL_USER")
        val ownerId = UUID.fromString(owner.id)
        val existing = db.readOnly { c ->
            c.queryOne(
                "select * from federated_conversations where owner_user_id = ? and conversation_type = 'direct' and lower(peer_address) = lower(?) and deleted_at is null",
                ownerId, resolved.address,
            ) { it.toRow() }
        }
        if (existing != null) return db.readOnly { c -> toConversation(c, existing) }!!

        rememberKnownUsers(listOf(FederatedGroupMember(resolved.user.id, resolved.user.username, resolved.user.displayName, resolved.user.avatarUrl, resolved.homeServerId, "@${resolved.user.username}@${resolved.homeServerId}")))
        val localAddress = "@${owner.username}@$localServerId"
        val convId = UUID.randomUUID()
        val threadId = UUID.randomUUID()
        val now = Instant.now()
        db.tx { c ->
            c.exec(
                """insert into federated_conversations
                   (id, thread_id, owner_user_id, peer_server_id, peer_user_id, peer_username, peer_display_name, peer_avatar_url, peer_address, created_at, updated_at, last_message_at, last_read_at, conversation_type)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'direct')""",
                convId, threadId, ownerId, resolved.homeServerId, resolved.user.id, resolved.user.username,
                resolved.user.displayName, resolved.user.avatarUrl, resolved.address, now, now, now, now,
            )
        }
        val payload = DirectInitPayload(threadId.toString(), localAddress, owner.id, owner.username, owner.displayName, owner.avatarUrl, resolved.user.username, resolved.user.id)
        federation.enqueue(resolved.homeServerId, "direct.init", meshJson.encodeToJsonElement(payload).let { it as JsonObject })
        onOutboxSuggested?.invoke()
        return db.readOnly { c -> toConversation(c, rowById(c, convId, ownerId)!!) }!!
    }

    suspend fun startGroup(owner: UserDto, req: FederatedStartRequest): ConversationDto {
        val name = req.name?.trim().orEmpty()
        if (name.isEmpty() || name.length > 100) throw ServiceException(400, "Укажите название группы (до 100 символов)", "GROUP_NAME_REQUIRED")
        val members = buildGroupMembers(owner, req.memberIds, req.memberAddresses)
        val threadId = UUID.randomUUID()
        val now = Instant.now()
        val ownerId = UUID.fromString(owner.id)
        val payload = GroupSyncPayload(
            threadId = threadId.toString(), name = name, description = req.description?.trim()?.take(500),
            ownerId = owner.id, ownerAddress = "${owner.username}@$localServerId",
            members = members, createdAt = now.toString(), version = 1,
        )
        val localMembers = db.tx { c ->
            ensureGroupProjection(c, threadId, payload, now, ownerId)
            val locals = localMembersOf(c, members)
            for (m in locals) ensureGroupProjection(c, threadId, payload, now, m)
            locals
        }
        val payloadJson = meshJson.encodeToJsonElement(payload).let { it as JsonObject }
        for (dest in remoteGroupsDestinations(members)) federation.enqueue(dest, "group.init", payloadJson)
        onOutboxSuggested?.invoke()
        notifyGroupProjections(threadId, payload, excludeOwner = ownerId)
        return db.readOnly { c ->
            val projectionId = findProjectionId(c, threadId, ownerId) ?: throw ServiceException(500, "Не удалось создать группу")
            toConversation(c, rowById(c, projectionId, ownerId) ?: throw ServiceException(500, "Не удалось создать группу"))
        }
    }

    private suspend fun notifyGroupProjections(threadId: UUID, payload: GroupSyncPayload, excludeOwner: UUID? = null) {
        val localMembers = db.readOnly { c -> localMembersOf(c, payload.members) }
        for (m in localMembers) {
            if (m == excludeOwner) continue
            val conv = db.readOnly { c -> findProjectionId(c, threadId, m)?.let { id -> rowById(c, id, m)?.let { toConversation(c, it) } } } ?: continue
            onConversationCreated?.invoke(m, conv)
        }
    }

    private fun findProjectionId(c: Connection, threadId: UUID, ownerId: UUID): UUID? =
        c.queryOne("select id from federated_conversations where thread_id = ? and owner_user_id = ?", threadId, ownerId) { it.uuid("id") }

    private fun localMembersOf(c: Connection, members: List<FederatedGroupMember>): List<UUID> =
        members.mapNotNull { m ->
            val id = runCatching { UUID.fromString(m.userId) }.getOrNull() ?: return@mapNotNull null
            if (c.queryOne("select 1 as x from profiles where id = ? and deleted_at is null", id) { true } == true) id else null
        }

    private fun ensureGroupProjection(c: Connection, threadId: UUID, payload: GroupSyncPayload, createdAt: Instant, ownerId: UUID) {
        val membersJson = meshJson.encodeToString(ListSerializer(FederatedGroupMember.serializer()), payload.members)
        val ownerMember = payload.members.firstOrNull { it.userId == payload.ownerId }
        val existingId = c.queryOne("select id from federated_conversations where thread_id = ? and owner_user_id = ?", threadId, ownerId) { it.uuid("id") }
        if (existingId != null) {
            c.exec(
                """update federated_conversations set conversation_type = 'group', group_name = ?, group_description = ?, group_avatar_url = ?,
                       group_owner_id = ?, group_owner_address = ?, group_version = ?, members_json = ?::jsonb,
                       peer_server_id = '', peer_username = ?, peer_display_name = ?, peer_avatar_url = ?, peer_address = ?,
                       updated_at = now(), deleted_at = null
                   where id = ?""",
                payload.name, payload.description, payload.avatarUrl, payload.ownerId, payload.ownerAddress, payload.version, membersJson,
                payload.name, payload.name, payload.avatarUrl, "group:$threadId", existingId,
            )
        } else {
            c.exec(
                """insert into federated_conversations
                   (id, thread_id, owner_user_id, peer_server_id, peer_user_id, peer_username, peer_display_name, peer_avatar_url, peer_address,
                    created_at, updated_at, last_message_at, last_read_at, conversation_type,
                    group_name, group_description, group_avatar_url, group_owner_id, group_owner_address, group_version, members_json)
                   values (?, ?, ?, '', null, ?, ?, ?, ?, ?, ?, ?, now(), 'group', ?, ?, ?, ?, ?, ?, ?::jsonb)""",
                UUID.randomUUID(), threadId, ownerId, payload.name, payload.name, payload.avatarUrl, "group:$threadId",
                createdAt, Instant.now(), createdAt,
                payload.name, payload.description, payload.avatarUrl, payload.ownerId, payload.ownerAddress, payload.version, membersJson,
            )
        }
    }

    private fun groupMembers(row: FederatedConversationRow): List<FederatedGroupMember> =
        runCatching { meshJson.decodeFromString(ListSerializer(FederatedGroupMember.serializer()), row.membersJson) }.getOrDefault(emptyList())

    private fun remoteGroupsDestinations(members: List<FederatedGroupMember>): List<String> =
        members.mapNotNull { it.homeServerId }.filter { it.isNotBlank() && it != localServerId }.distinct()

    private fun applyGroupUpdateLocally(threadId: UUID, payload: GroupSyncPayload) {
        val created = Instant.parse(payload.createdAt).let { runCatching { it }.getOrDefault(Instant.now()) }
        db.tx { c ->
            val localIds = localMembersOf(c, payload.members)
            for (ownerId in localIds) ensureGroupProjection(c, threadId, payload, created, ownerId)
            // Remove local projections for users no longer in the group.
            val existing = c.query("select id, owner_user_id from federated_conversations where thread_id = ?", threadId) { it.uuid("id") to it.uuid("owner_user_id") }
            for ((id, ownerId) in existing) {
                if (ownerId !in localIds) c.exec("update federated_conversations set deleted_at = now() where id = ?", id)
            }
        }
    }

    fun updateFeatures(conversationId: UUID, actorId: UUID, req: RoomFeaturesRequest): ConversationDto = db.tx { c ->
        val row = rowById(c, conversationId, actorId) ?: throw ServiceException(404, "Федеративный чат не найден")
        if (row.conversationType != "group") throw ServiceException(400, "Для личного чата опции помощника недоступны")
        val actor = groupMembers(row).firstOrNull { it.userId == actorId.toString() } ?: throw ServiceException(403, "Вы не участник этого чата")
        if (actor.role !in setOf("owner", "admin")) throw ServiceException(403, "Только создатель или помощник может менять опции комнаты")
        val current = runCatching { appJson.decodeFromString(RoomFeatures.serializer(), row.featuresJson) }.getOrNull() ?: RoomFeatures()
        val merged = current.copy(
            assistant = req.assistant ?: current.assistant,
            games = req.games ?: current.games,
            pets = req.pets ?: current.pets,
            birthdays = req.birthdays ?: current.birthdays,
            captcha = req.captcha ?: current.captcha,
            horoscope = req.horoscope ?: current.horoscope,
            secretSanta = req.secretSanta ?: current.secretSanta,
        )
        c.exec(
            "update federated_conversations set features = ?::jsonb, updated_at = now() where thread_id = ?",
            appJson.encodeToString(RoomFeatures.serializer(), merged), row.threadId,
        )
        toConversation(c, rowById(c, conversationId, actorId) ?: row.copy(featuresJson = appJson.encodeToString(RoomFeatures.serializer(), merged)))
    }

    suspend fun changeMemberRole(actor: UserDto, conversationId: UUID, targetUserId: String, role: String): ConversationDto {
        if (role !in setOf("admin", "moderator", "member")) throw ServiceException(400, "Недопустимая роль участника")
        val actorId = UUID.fromString(actor.id)
        val row = db.readOnly { c -> rowById(c, conversationId, actorId) } ?: throw ServiceException(404, "Федеративный чат не найден")
        if (row.conversationType != "group") throw ServiceException(400, "Это не федеративная группа")
        val members = groupMembers(row)
        val actorMember = members.firstOrNull { it.userId == actor.id } ?: throw ServiceException(403, "Вы не участник этого чата")
        if (actorMember.role !in setOf("owner", "admin")) throw ServiceException(403, "Недостаточно прав")
        val target = members.firstOrNull { it.userId == targetUserId || it.username.equals(targetUserId, true) } ?: throw ServiceException(404, "Участник не найден")
        if (target.role == "owner") throw ServiceException(403, "Нельзя изменить роль владельца")
        val updatedMembers = members.map { if (it.userId == target.userId) it.copy(role = role) else it }
        val payload = GroupSyncPayload(
            threadId = row.threadId.toString(), name = row.groupName ?: row.peerUsername, description = row.groupDescription,
            avatarUrl = row.groupAvatarUrl, ownerId = row.groupOwnerId ?: actor.id,
            ownerAddress = row.groupOwnerAddress ?: "${actor.username}@$localServerId", members = updatedMembers,
            createdAt = row.createdAt.toString(), version = row.groupVersion + 1,
        )
        applyGroupUpdateLocally(row.threadId, payload)
        for (dest in remoteGroupsDestinations(updatedMembers)) federation.enqueue(dest, "group.update", meshJson.encodeToJsonElement(payload).let { it as JsonObject })
        onOutboxSuggested?.invoke()
        notifyGroupProjections(row.threadId, payload, excludeOwner = actorId)
        return db.readOnly { c -> rowById(c, conversationId, actorId)?.let { toConversation(c, it) } } ?: throw ServiceException(500, "Не удалось обновить роль")
    }

    suspend fun updateGroup(actor: UserDto, conversationId: UUID, req: UpdateConversationRequest): ConversationDto {
        val actorId = UUID.fromString(actor.id)
        val row = db.readOnly { c -> rowById(c, conversationId, actorId) } ?: throw ServiceException(404, "Федеративный чат не найден")
        if (row.conversationType != "group") throw ServiceException(400, "Это не федеративная группа")
        val members = groupMembers(row)
        val actorMember = members.firstOrNull { it.userId == actor.id } ?: throw ServiceException(403, "Нет доступа")
        if (actorMember.role !in setOf("owner", "admin", "moderator")) throw ServiceException(403, "Недостаточно прав")
        req.name?.let { if (it.isBlank() || it.length > 100) throw ServiceException(400, "Некорректное название") }
        val updated = GroupSyncPayload(
            threadId = row.threadId.toString(), name = req.name?.trim() ?: row.groupName ?: row.peerUsername,
            description = req.description?.trim()?.take(500) ?: row.groupDescription,
            avatarUrl = req.avatarUrl ?: row.groupAvatarUrl, ownerId = row.groupOwnerId ?: actor.id,
            ownerAddress = row.groupOwnerAddress ?: "${actor.username}@$localServerId", members = members,
            createdAt = row.createdAt.toString(), version = row.groupVersion + 1,
        )
        applyGroupUpdateLocally(row.threadId, updated)
        for (dest in remoteGroupsDestinations(members)) federation.enqueue(dest, "group.update", meshJson.encodeToJsonElement(updated).let { it as JsonObject })
        onOutboxSuggested?.invoke()
        notifyGroupProjections(row.threadId, updated, excludeOwner = actorId)
        return db.readOnly { c -> rowById(c, conversationId, actorId)?.let { toConversation(c, it) } } ?: throw ServiceException(500, "Не удалось обновить группу")
    }

    suspend fun addMembers(actor: UserDto, conversationId: UUID, req: AddMembersRequest): ConversationDto {
        val actorId = UUID.fromString(actor.id)
        val row = db.readOnly { c -> rowById(c, conversationId, actorId) } ?: throw ServiceException(404, "Федеративный чат не найден")
        if (row.conversationType != "group") throw ServiceException(400, "Это не федеративная группа")
        val current = groupMembers(row).toMutableList()
        val actorMember = current.firstOrNull { it.userId == actor.id } ?: throw ServiceException(403, "Нет доступа")
        if (actorMember.role !in setOf("owner", "admin", "moderator")) throw ServiceException(403, "Недостаточно прав")
        val additions = buildGroupMembers(actor, req.userIds, req.addresses)
        val existingKeys = current.map { it.homeServerId + ":" + it.username.lowercase() }.toSet()
        val newOnes = additions.filter { (it.homeServerId + ":" + it.username.lowercase()) !in existingKeys && it.userId != actor.id }
        if (newOnes.isEmpty()) return db.readOnly { c -> toConversation(c, row) }!!
        current.addAll(newOnes)
        val payload = GroupSyncPayload(
            threadId = row.threadId.toString(), name = row.groupName ?: row.peerUsername, description = row.groupDescription,
            avatarUrl = row.groupAvatarUrl, ownerId = row.groupOwnerId ?: actor.id,
            ownerAddress = row.groupOwnerAddress ?: "${actor.username}@$localServerId", members = current,
            createdAt = row.createdAt.toString(), version = row.groupVersion + 1,
        )
        val allDestinations = remoteGroupsDestinations(current)
        applyGroupUpdateLocally(row.threadId, payload)
        for (dest in allDestinations) federation.enqueue(dest, "group.update", meshJson.encodeToJsonElement(payload).let { it as JsonObject })
        onOutboxSuggested?.invoke()
        notifyGroupProjections(row.threadId, payload)
        return db.readOnly { c -> rowById(c, conversationId, actorId)?.let { toConversation(c, it) } } ?: throw ServiceException(500, "Не удалось добавить участников")
    }

    suspend fun removeMember(actor: UserDto, conversationId: UUID, targetUserId: String): ConversationDto? {
        val actorId = UUID.fromString(actor.id)
        val row = db.readOnly { c -> rowById(c, conversationId, actorId) } ?: throw ServiceException(404, "Федеративный чат не найден")
        if (row.conversationType != "group") throw ServiceException(400, "Это не федеративная группа")
        val current = groupMembers(row)
        val actorMember = current.firstOrNull { it.userId == actor.id } ?: throw ServiceException(403, "Нет доступа")
        val target = current.firstOrNull { it.userId == targetUserId || it.username.equals(targetUserId, true) } ?: throw ServiceException(404, "Участник не найден")
        if (target.userId == actor.id) {
            // Leaving a group is always allowed; the owner can leave only when another member remains.
            if (target.role == "owner" && current.size > 1) throw ServiceException(403, "Владелец не может выйти, пока в группе есть участники")
        } else if (actorMember.role !in setOf("owner", "admin", "moderator")) {
            throw ServiceException(403, "Недостаточно прав")
        }
        if (target.role == "owner" && target.userId != actor.id) throw ServiceException(403, "Нельзя удалить владельца")
        val remaining = current.filterNot { it.userId == target.userId }
        val payload = GroupSyncPayload(
            threadId = row.threadId.toString(), name = row.groupName ?: row.peerUsername, description = row.groupDescription,
            avatarUrl = row.groupAvatarUrl, ownerId = row.ownerIdString(), ownerAddress = row.groupOwnerAddress ?: "${actor.username}@$localServerId",
            members = remaining, createdAt = row.createdAt.toString(), version = row.groupVersion + 1,
        )
        val destinations = (remoteGroupsDestinations(current) + remoteGroupsDestinations(remaining)).distinct()
        applyGroupUpdateLocally(row.threadId, payload)
        val targetId = runCatching { UUID.fromString(target.userId) }.getOrNull()
        if (targetId != null && targetId.toString() == actor.id) return null
        for (dest in destinations) federation.enqueue(dest, "group.update", meshJson.encodeToJsonElement(payload).let { it as JsonObject })
        onOutboxSuggested?.invoke()
        notifyGroupProjections(row.threadId, payload, excludeOwner = actorId)
        return db.readOnly { c -> rowById(c, conversationId, actorId)?.let { toConversation(c, it) } }
    }

    private fun FederatedConversationRow.ownerIdString(): String = groupOwnerId ?: ""

    suspend fun sendMessage(owner: UserDto, conversationId: UUID, req: SendMessageRequest): MessageDto {
        val ownerId = UUID.fromString(owner.id)
        val row = db.readOnly { c -> rowById(c, conversationId, ownerId) } ?: throw ServiceException(404, "Федеративный чат не найден")
        val content = req.content.trim()
        if (req.type !in setOf("text", "audio", "video", "video_note", "voice", "image", "file")) throw ServiceException(400, "Недопустимый тип сообщения")
        if (content.length > 8000) throw ServiceException(400, "Сообщение слишком длинное")
        val attachmentIds = req.attachmentIds.mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }.distinct()
        if (attachmentIds.size != req.attachmentIds.distinct().size) throw ServiceException(400, "Некорректное вложение")
        if (content.isEmpty() && attachmentIds.isEmpty()) throw ServiceException(400, "Пустое сообщение")
        val clientId = req.clientId?.let { runCatching { UUID.fromString(it) }.getOrNull() } ?: UUID.randomUUID()
        val replyTo = req.replyToId?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val now = Instant.now()

        if (row.conversationType == "group") {
            val members = groupMembers(row)
            if (members.none { it.userId == owner.id }) throw ServiceException(403, "Нет доступа к группе")
            val attachments = db.tx { c -> loadAttachments(c, attachmentIds, ownerId) }
            val attachmentsJson = meshJson.encodeToString(attachmentListSerializer, attachments)
            val messageId = UUID.randomUUID()
            var insertedNew = false
            db.tx { c ->
                val existing = c.queryOne("select id from federated_messages where thread_id = ? and owner_user_id = ? and client_id = ?", row.threadId, ownerId, clientId) { it.uuid("id") }
                if (existing != null) return@tx
                val projections = c.query("select * from federated_conversations where thread_id = ? and conversation_type = 'group' and deleted_at is null", row.threadId) { it.toRow() }
                for (proj in projections) {
                    if (members.none { it.userId == proj.ownerUserId.toString() }) continue
                    val targetMessageId = if (proj.ownerUserId == ownerId) messageId else UUID.randomUUID()
                    try {
                        c.exec(
                            """insert into federated_messages
                               (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, reply_to_id, metadata, attachments, created_at)
                               values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)""",
                            targetMessageId, row.threadId, proj.ownerUserId, if (proj.ownerUserId == ownerId) clientId else UUID.randomUUID(),
                            owner.id, owner.username, owner.displayName, owner.avatarUrl, content, req.type, replyTo,
                            (req.metadata ?: JsonObject(emptyMap())).toString(), attachmentsJson, now,
                        )
                        c.exec("update federated_conversations set updated_at = ?, last_message_at = ? where id = ?", now, now, proj.id)
                        if (proj.ownerUserId == ownerId) insertedNew = true
                    } catch (e: Exception) { log.debug("Local group fanout skipped: {}", e.message) }
                }
            }
            val stored = db.readOnly { c ->
                c.queryOne("select * from federated_messages where thread_id = ? and owner_user_id = ? and client_id = ?", row.threadId, ownerId, clientId) { it.toMessage(row.id) }
            } ?: throw ServiceException(500, "Не удалось сохранить сообщение")
            if (!insertedNew) return stored
            val payload = GroupMessagePayload(
                row.threadId.toString(), messageId.toString(), clientId.toString(), "${owner.username}@$localServerId",
                owner.id, owner.username, owner.displayName, owner.avatarUrl, content, req.type, replyTo?.toString(), now.toString(), attachments,
            )
            val payloadJson = meshJson.encodeToJsonElement(payload).let { it as JsonObject }
            for (dest in remoteGroupsDestinations(members)) federation.enqueue(dest, "group.message", payloadJson)
            onOutboxSuggested?.invoke()
            return stored
        }

        // Direct federated chat.
        val attachments = db.tx { c -> loadAttachments(c, attachmentIds, ownerId) }
        val attachmentsJson = meshJson.encodeToString(attachmentListSerializer, attachments)
        val messageId = UUID.randomUUID()
        db.tx { c ->
            val existing = c.queryOne("select id from federated_messages where thread_id = ? and owner_user_id = ? and client_id = ?", row.threadId, ownerId, clientId) { it.uuid("id") }
            if (existing != null) return@tx
            c.exec(
                """insert into federated_messages
                   (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, reply_to_id, metadata, attachments, created_at)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)""",
                messageId, row.threadId, ownerId, clientId, owner.id, owner.username, owner.displayName, owner.avatarUrl, content, req.type, replyTo,
                (req.metadata ?: JsonObject(emptyMap())).toString(), attachmentsJson, now,
            )
            c.exec("update federated_conversations set updated_at = ?, last_message_at = ? where id = ?", now, now, conversationId)
        }
        val stored = db.readOnly { c ->
            c.queryOne("select * from federated_messages where thread_id = ? and owner_user_id = ? and client_id = ?", row.threadId, ownerId, clientId) { it.toMessage(row.id) }
        } ?: throw ServiceException(500, "Не удалось сохранить сообщение")
        if (stored.id != messageId.toString()) return stored
        val payload = DirectMessagePayload(
            row.threadId.toString(), messageId.toString(), clientId.toString(), "@${owner.username}@$localServerId",
            owner.id, owner.username, owner.displayName, owner.avatarUrl, content, req.type, replyTo?.toString(), now.toString(), attachments,
        )
        federation.enqueue(row.peerServerId, "direct.message", meshJson.encodeToJsonElement(payload).let { it as JsonObject })
        onOutboxSuggested?.invoke()
        return stored
    }

    private fun loadAttachments(c: Connection, ids: List<UUID>, uploaderId: UUID): List<AttachmentDto> {
        if (ids.isEmpty()) return emptyList()
        val result = ArrayList<AttachmentDto>(ids.size)
        for (id in ids) {
            val dto = c.queryOne(
                "select * from message_attachments where id = ? and uploader_id = ? and message_id is null",
                id, uploaderId,
            ) { rs ->
                val meta = rs.strOrNull("metadata")?.let { runCatching { meshJson.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                AttachmentDto(
                    id = rs.uuid("id").toString(), fileName = rs.getString("file_name"), contentType = rs.getString("content_type"),
                    sizeBytes = rs.getLong("size_bytes"), url = attachmentUrlBuilder(rs.getString("bucket"), rs.getString("object_path")),
                    width = meta?.get("width")?.let { runCatching { meshJson.decodeFromString<Int>(it.toString()) }.getOrNull() },
                    height = meta?.get("height")?.let { runCatching { meshJson.decodeFromString<Int>(it.toString()) }.getOrNull() },
                    durationMs = meta?.get("durationMs")?.let { runCatching { meshJson.decodeFromString<Long>(it.toString()) }.getOrNull() },
                    metadata = meta,
                )
            } ?: throw ServiceException(400, "Вложение не найдено или уже прикреплено")
            result.add(dto)
        }
        return result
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
        val messages = ids.mapNotNull { id -> c.queryOne("select fm.*, p.settings as local_sender_settings from federated_messages fm left join profiles p on p.id::text = fm.sender_id where fm.id = ?", id) { it.toMessage(row.id) } }
        MessagesPageDto(messages = messages, hasMore = hasMore, nextBefore = if (hasMore) ids.firstOrNull()?.toString() else null)
    }

    fun markRead(ownerId: UUID, conversationId: UUID) {
        db.tx { c -> c.exec("update federated_conversations set last_read_at = now() where id = ? and owner_user_id = ?", conversationId, ownerId) }
    }

    fun delete(ownerId: UUID, conversationId: UUID) {
        db.tx { c -> c.exec("update federated_conversations set deleted_at = now() where id = ? and owner_user_id = ?", conversationId, ownerId) }
    }

    private fun federatedFriendDto(
        userId: String, username: String, displayName: String?, avatarUrl: String?,
        serverId: String, address: String, online: Boolean = false,
    ): UserDto = UserDto(
        id = userId, username = username, displayName = displayName, avatarUrl = avatarUrl,
        status = if (online) "online" else "offline", createdAt = Instant.now().toString(),
        homeServerId = serverId, address = address, remote = serverId != localServerId,
    )

    fun federatedFriends(ownerId: UUID): List<UserDto> = db.readOnly { c ->
        c.query(
            """select friend_user_id, friend_username, friend_display_name, friend_avatar_url, friend_server_id, friend_address
               from federated_friendships where owner_user_id = ? and status = 'accepted' order by coalesce(friend_display_name, friend_username)""",
            ownerId,
        ) {
            federatedFriendDto(
                it.uuid("friend_user_id").toString(), it.getString("friend_username"), it.strOrNull("friend_display_name"),
                it.strOrNull("friend_avatar_url"), it.getString("friend_server_id"), it.getString("friend_address"),
            )
        }
    }

    fun federatedIncomingRequests(ownerId: UUID): List<UserDto> = db.readOnly { c ->
        c.query(
            """select friend_user_id, friend_username, friend_display_name, friend_avatar_url, friend_server_id, friend_address
               from federated_friendships where owner_user_id = ? and status = 'pending' and direction = 'incoming'
               order by created_at desc""",
            ownerId,
        ) {
            federatedFriendDto(
                it.uuid("friend_user_id").toString(), it.getString("friend_username"), it.strOrNull("friend_display_name"),
                it.strOrNull("friend_avatar_url"), it.getString("friend_server_id"), it.getString("friend_address"),
            )
        }
    }

    /** Sends a local or federated friend request; remote requests travel as signed `friend.request` envelopes. */
    suspend fun sendFriendRequest(from: UserDto, targetId: UUID, targetAddress: String?): String {
        val fromId = UUID.fromString(from.id)
        val localTarget = users.findById(targetId, null)
        if (localTarget != null) return users.sendFriendRequest(fromId, targetId)

        val address = targetAddress?.trim().orEmpty()
        if (address.isBlank()) throw ServiceException(400, "Укажите федеративный адрес пользователя", "ADDRESS_REQUIRED")
        val resolved = federation.resolveUserAddress(address)
        if (resolved.user.id != targetId.toString()) throw ServiceException(400, "Адрес не соответствует пользователю", "ADDRESS_MISMATCH")
        if (resolved.homeServerId == localServerId) return users.sendFriendRequest(fromId, targetId)

        val existing = db.readOnly { c ->
            c.queryOne(
                "select status, direction from federated_friendships where owner_user_id = ? and friend_user_id = ? and friend_server_id = ?",
                fromId, targetId, resolved.homeServerId,
            ) { it.getString("status") to it.getString("direction") }
        }
        if (existing?.first == "accepted") throw ServiceException(409, "Вы уже друзья", "ALREADY_FRIENDS")
        if (existing?.first == "pending" && existing.second == "outgoing") return "$fromId:$targetId"

        db.tx { c ->
            c.exec(
                """insert into federated_friendships
                   (owner_user_id, friend_user_id, friend_server_id, friend_username, friend_display_name, friend_avatar_url, friend_address, direction, status)
                   values (?, ?, ?, ?, ?, ?, ?, 'outgoing', 'pending')
                   on conflict (owner_user_id, friend_user_id, friend_server_id) do update set
                       friend_username = excluded.friend_username, friend_display_name = excluded.friend_display_name,
                       friend_avatar_url = excluded.friend_avatar_url, friend_address = excluded.friend_address,
                       direction = 'outgoing', status = 'pending', updated_at = now()""",
                fromId, targetId, resolved.homeServerId, resolved.user.username, resolved.user.displayName,
                resolved.user.avatarUrl, resolved.address,
            )
        }
        val payload = FriendRequestPayload(
            fromUserId = from.id, fromUsername = from.username, fromDisplayName = from.displayName,
            fromAvatarUrl = from.avatarUrl, fromAddress = "${from.username}@$localServerId", toUserId = targetId.toString(),
        )
        federation.enqueue(resolved.homeServerId, "friend.request", meshJson.encodeToJsonElement(payload) as JsonObject)
        onOutboxSuggested?.invoke()
        return "$fromId:$targetId"
    }

    /** Handles accept/reject for a federated incoming request. Returns false when no such request exists locally. */
    suspend fun respondToFriendRequest(ownerId: UUID, requesterId: UUID, accept: Boolean): Boolean {
        val rowServer = db.readOnly { c ->
            c.queryOne(
                """select friend_server_id from federated_friendships
                   where owner_user_id = ? and friend_user_id = ? and direction = 'incoming' and status = 'pending' limit 1""",
                ownerId, requesterId,
            ) { it.getString("friend_server_id") }
        } ?: return false
        val owner = users.findById(ownerId, ownerId) ?: throw ServiceException(404, "Пользователь не найден")
        db.tx { c ->
            if (accept) {
                c.exec(
                    "update federated_friendships set status = 'accepted', updated_at = now() where owner_user_id = ? and friend_user_id = ? and friend_server_id = ? and direction = 'incoming'",
                    ownerId, requesterId, rowServer,
                )
                c.exec(
                    "update notifications set read_at = now(), deleted_at = now() where user_id = ? and type = 'friend_request' and actor_id = ? and deleted_at is null",
                    ownerId, requesterId,
                )
            } else {
                c.exec(
                    "delete from federated_friendships where owner_user_id = ? and friend_user_id = ? and friend_server_id = ? and direction = 'incoming'",
                    ownerId, requesterId, rowServer,
                )
                c.exec(
                    "update notifications set read_at = now(), deleted_at = now() where user_id = ? and type = 'friend_request' and actor_id = ? and deleted_at is null",
                    ownerId, requesterId,
                )
            }
        }
        val payload = FriendDecisionPayload(
            actorId = owner.id, actorUsername = owner.username, actorDisplayName = owner.displayName,
            actorAvatarUrl = owner.avatarUrl, actorAddress = "${owner.username}@$localServerId", peerId = requesterId.toString(),
        )
        federation.enqueue(rowServer, if (accept) "friend.accept" else "friend.reject", meshJson.encodeToJsonElement(payload) as JsonObject)
        onOutboxSuggested?.invoke()
        onFriendUpdated?.invoke(ownerId, if (accept) "friend.accepted" else "friend.rejected")
        return true
    }

    /** Removes a federated friend locally and notifies the other node. Returns false when no federated row exists. */
    suspend fun removeFederatedFriend(ownerId: UUID, friendId: UUID): Boolean {
        val rowServer = db.readOnly { c ->
            c.queryOne(
                "select friend_server_id from federated_friendships where owner_user_id = ? and friend_user_id = ? and status = 'accepted' limit 1",
                ownerId, friendId,
            ) { it.getString("friend_server_id") }
        } ?: return false
        val owner = users.findById(ownerId, ownerId) ?: return false
        db.tx { c -> c.exec("delete from federated_friendships where owner_user_id = ? and friend_user_id = ? and friend_server_id = ?", ownerId, friendId, rowServer) }
        val payload = FriendDecisionPayload(
            actorId = owner.id, actorUsername = owner.username, actorDisplayName = owner.displayName,
            actorAvatarUrl = owner.avatarUrl, actorAddress = "${owner.username}@$localServerId", peerId = friendId.toString(),
        )
        federation.enqueue(rowServer, "friend.remove", meshJson.encodeToJsonElement(payload) as JsonObject)
        onOutboxSuggested?.invoke()
        onFriendUpdated?.invoke(ownerId, "friend.removed")
        return true
    }

    private suspend fun processFriendRequest(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(FriendRequestPayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val targetId = runCatching { UUID.fromString(payload.toUserId) }.getOrNull() ?: return
        val fromId = runCatching { UUID.fromString(payload.fromUserId) }.getOrNull() ?: return
        if (users.findById(targetId, targetId) == null) return
        db.tx { c ->
            c.exec(
                """insert into federated_friendships
                   (owner_user_id, friend_user_id, friend_server_id, friend_username, friend_display_name, friend_avatar_url, friend_address, direction, status)
                   values (?, ?, ?, ?, ?, ?, ?, 'incoming', 'pending')
                   on conflict (owner_user_id, friend_user_id, friend_server_id) do update set
                       friend_username = excluded.friend_username, friend_display_name = excluded.friend_display_name,
                       friend_avatar_url = excluded.friend_avatar_url, friend_address = excluded.friend_address, updated_at = now()""",
                targetId, fromId, envelope.sourceServerId,
                payload.fromUsername, payload.fromDisplayName, payload.fromAvatarUrl, payload.fromAddress,
            )
        }
        onFriendUpdated?.invoke(targetId, "friend.request")
    }

    private suspend fun processFriendAccept(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(FriendDecisionPayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val localPeer = runCatching { UUID.fromString(payload.peerId) }.getOrNull() ?: return
        val actorId = runCatching { UUID.fromString(payload.actorId) }.getOrNull() ?: return
        if (users.findById(localPeer, localPeer) == null) return
        db.tx { c ->
            val updated = c.exec(
                """update federated_friendships set status = 'accepted', friend_username = ?, friend_display_name = ?,
                       friend_avatar_url = ?, friend_address = ?, updated_at = now()
                   where owner_user_id = ? and friend_user_id = ? and friend_server_id = ?""",
                payload.actorUsername, payload.actorDisplayName, payload.actorAvatarUrl, payload.actorAddress,
                localPeer, actorId, envelope.sourceServerId,
            )
            if (updated == 0) {
                c.exec(
                    """insert into federated_friendships
                       (owner_user_id, friend_user_id, friend_server_id, friend_username, friend_display_name, friend_avatar_url, friend_address, direction, status)
                       values (?, ?, ?, ?, ?, ?, ?, 'outgoing', 'accepted')""",
                    localPeer, actorId, envelope.sourceServerId, payload.actorUsername, payload.actorDisplayName,
                    payload.actorAvatarUrl, payload.actorAddress,
                )
            }
            c.exec(
                "update notifications set read_at = now(), deleted_at = now() where user_id = ? and type = 'friend_accepted' and actor_id = ? and deleted_at is null",
                localPeer, actorId,
            )
        }
        onFriendUpdated?.invoke(localPeer, "friend.accepted")
    }

    private suspend fun processFriendReject(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(FriendDecisionPayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val localPeer = runCatching { UUID.fromString(payload.peerId) }.getOrNull() ?: return
        val actorId = runCatching { UUID.fromString(payload.actorId) }.getOrNull() ?: return
        db.tx { c -> c.exec("delete from federated_friendships where owner_user_id = ? and friend_user_id = ? and friend_server_id = ? and status = 'pending'", localPeer, actorId, envelope.sourceServerId) }
        onFriendUpdated?.invoke(localPeer, "friend.rejected")
    }

    private suspend fun processFriendRemove(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(FriendDecisionPayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val localPeer = runCatching { UUID.fromString(payload.peerId) }.getOrNull() ?: return
        val actorId = runCatching { UUID.fromString(payload.actorId) }.getOrNull() ?: return
        db.tx { c -> c.exec("delete from federated_friendships where owner_user_id = ? and friend_user_id = ? and friend_server_id = ?", localPeer, actorId, envelope.sourceServerId) }
        onFriendUpdated?.invoke(localPeer, "friend.removed")
    }

    private fun parseReactions(raw: String?): MutableMap<String, MutableList<String>> {
        val result = LinkedHashMap<String, MutableList<String>>()
        raw?.let { text ->
            runCatching { meshJson.parseToJsonElement(text).jsonObject }.getOrNull()?.forEach { (emoji, users) ->
                result[emoji] = users.jsonArray.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toMutableList()
            }
        }
        return result
    }

    private fun reactionsJson(map: Map<String, List<String>>): String =
        meshJson.encodeToString(JsonObject.serializer(), JsonObject(map.mapValues { (_, users) -> JsonArray(users.map { JsonPrimitive(it) }) }))

    private fun mutateReaction(raw: String?, emoji: String, userId: String, added: Boolean): String {
        val map = parseReactions(raw)
        val users = map.getOrPut(emoji) { mutableListOf() }
        if (added) {
            if (userId !in users) users.add(userId)
        } else {
            users.remove(userId)
        }
        if (users.isEmpty()) map.remove(emoji)
        return reactionsJson(map)
    }

    private suspend fun enqueueReaction(threadId: UUID, messageId: UUID, emoji: String, userId: UUID, added: Boolean) {
        val destinations = db.readOnly { c ->
            c.queryOne("select conversation_type, peer_server_id, members_json from federated_conversations where thread_id = ? limit 1", threadId) {
                Triple(it.getString("conversation_type"), it.getString("peer_server_id"), it.getString("members_json"))
            }
        } ?: return
        val servers = if (destinations.first == "group") {
            runCatching { meshJson.decodeFromString(ListSerializer(FederatedGroupMember.serializer()), destinations.third) }.getOrNull().orEmpty()
                .map { it.homeServerId }.filter { it.isNotBlank() && it != localServerId }.toSet()
        } else {
            setOf(destinations.second).filter { it.isNotBlank() && it != localServerId }.toSet()
        }
        if (servers.isEmpty()) return
        val payload = meshJson.encodeToJsonElement(FederatedReactionPayload(threadId.toString(), messageId.toString(), emoji, userId.toString(), added)) as JsonObject
        for (dest in servers) federation.enqueue(dest, "message.reaction", payload)
        onOutboxSuggested?.invoke()
    }

    /** Adds/removes a reaction on a federated message and synchronizes it to local projections and remote nodes. */
    suspend fun toggleReaction(ownerId: UUID, messageId: UUID, userId: UUID, emoji: String, add: Boolean): FederatedReactionOutcome? {
        val clean = emoji.trim()
        if (clean.isEmpty() || clean.length > 32) throw ServiceException(400, "Некорректная реакция", "INVALID_REACTION")
        val row = db.readOnly { c ->
            c.queryOne(
                """select m.thread_id from federated_messages m
                   join federated_conversations f on f.thread_id = m.thread_id and f.owner_user_id = m.owner_user_id
                   where m.id = ? and m.owner_user_id = ? and m.deleted_at is null limit 1""",
                messageId, ownerId,
            ) { it.uuid("thread_id") }
        } ?: return null
        val applied = db.tx { c ->
            val current = c.queryOne("select reactions from federated_messages where id = ? and thread_id = ? limit 1", messageId, row) { it.strOrNull("reactions") }
                ?: return@tx false
            val next = mutateReaction(current, clean, userId.toString(), add)
            c.exec("update federated_messages set reactions = ?::jsonb where id = ? and thread_id = ?", next, messageId, row)
            true
        }
        if (!applied) return null
        val projections = db.readOnly { c ->
            c.query("select id, owner_user_id from federated_conversations where thread_id = ?", row) { it.uuid("id") to it.uuid("owner_user_id") }
        }
        enqueueReaction(row, messageId, clean, userId, add)
        return FederatedReactionOutcome(row, projections)
    }

    private suspend fun processReaction(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(FederatedReactionPayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val threadId = runCatching { UUID.fromString(payload.threadId) }.getOrNull() ?: return
        val messageId = runCatching { UUID.fromString(payload.messageId) }.getOrNull() ?: return
        val changed = db.tx { c ->
            val current = c.queryOne("select reactions from federated_messages where id = ? and thread_id = ? limit 1", messageId, threadId) { it.strOrNull("reactions") }
                ?: return@tx false
            val next = mutateReaction(current, payload.emoji, payload.userId, payload.added)
            c.exec("update federated_messages set reactions = ?::jsonb where id = ? and thread_id = ?", next, messageId, threadId)
            true
        }
        if (!changed) return
        val projections = db.readOnly { c ->
            c.query("select id, owner_user_id from federated_conversations where thread_id = ?", threadId) { it.uuid("id") to it.uuid("owner_user_id") }
        }
        for ((convId, ownerId) in projections) {
            onReactionUpdated?.invoke(ownerId, convId.toString(), messageId.toString(), payload.emoji, payload.userId, payload.added)
        }
    }

    suspend fun process(envelope: FederationEnvelope) {
        when (envelope.kind) {
            "direct.init" -> processInit(envelope)
            "direct.message" -> processMessage(envelope)
            "group.init", "group.update" -> processGroupSync(envelope)
            "group.message" -> processGroupMessage(envelope)
            "friend.request" -> processFriendRequest(envelope)
            "friend.accept" -> processFriendAccept(envelope)
            "friend.reject" -> processFriendReject(envelope)
            "friend.remove" -> processFriendRemove(envelope)
            "message.reaction" -> processReaction(envelope)
            else -> return
        }
    }

    private suspend fun processInit(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(DirectInitPayload.serializer(), envelope.payload) }.getOrNull() ?: run { log.warn("direct.init decode failed {}", envelope.payload); return }
        val target = users.findByUsername(UsersRepository.sanitizeUsername(payload.toUsername)) ?: return
        rememberKnownUsers(listOf(FederatedGroupMember(payload.fromUserId, payload.fromUsername, payload.fromDisplayName, payload.fromAvatarUrl, envelope.sourceServerId, payload.fromAddress)))
        val targetId = UUID.fromString(target.id)
        val threadId = runCatching { UUID.fromString(payload.threadId) }.getOrNull() ?: return
        val existing = db.readOnly { c -> c.queryOne("select * from federated_conversations where owner_user_id = ? and thread_id = ?", targetId, threadId) { it.toRow() } }
        if (existing != null) return
        val convId = UUID.randomUUID()
        val now = Instant.now()
        db.tx { c ->
            c.exec(
                """insert into federated_conversations
                   (id, thread_id, owner_user_id, peer_server_id, peer_user_id, peer_username, peer_display_name, peer_avatar_url, peer_address, created_at, updated_at, last_message_at, last_read_at, conversation_type)
                   values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'direct')""",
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
        rememberKnownUsers(listOf(FederatedGroupMember(payload.senderId, payload.senderUsername, payload.senderDisplayName, payload.senderAvatarUrl, envelope.sourceServerId, payload.senderAddress)))
        val row = db.readOnly { c ->
            c.queryOne("select * from federated_conversations where thread_id = ? and conversation_type = 'direct' and peer_address = ? and deleted_at is null", threadId, payload.senderAddress) { it.toRow() }
                ?: c.queryOne("select * from federated_conversations where thread_id = ? and conversation_type = 'direct' and peer_server_id = ? and deleted_at is null", threadId, envelope.sourceServerId) { it.toRow() }
                ?: c.queryOne("select * from federated_conversations where thread_id = ?", threadId) { it.toRow() }
        } ?: return
        val created = runCatching { Instant.parse(payload.createdAt) }.getOrNull() ?: Instant.now()
        val attachmentsJson = meshJson.encodeToString(attachmentListSerializer, payload.attachments)
        val inserted = db.tx { c ->
            val existing = c.queryOne("select id from federated_messages where thread_id = ? and owner_user_id = ? and id = ?", row.threadId, row.ownerUserId, messageId) { it.uuid("id") }
            if (existing != null) return@tx false
            try {
                c.exec(
                    """insert into federated_messages
                       (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, reply_to_id, metadata, attachments, created_at)
                       values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '{}'::jsonb, ?::jsonb, ?)""",
                    messageId, row.threadId, row.ownerUserId, clientId, payload.senderId, payload.senderUsername, payload.senderDisplayName,
                    payload.senderAvatarUrl, payload.content.take(8000), payload.type.take(32),
                    payload.replyToId?.let { runCatching { UUID.fromString(it) }.getOrNull() }, attachmentsJson, created,
                )
                c.exec("update federated_conversations set updated_at = now(), last_message_at = greatest(last_message_at, ?) where id = ?", created, row.id)
                true
            } catch (e: Exception) {
                log.debug("Federated message insert skipped: {}", e.message)
                false
            }
        }
        if (!inserted) return
        val message = db.readOnly { c -> c.queryOne("select fm.*, p.settings as local_sender_settings from federated_messages fm left join profiles p on p.id::text = fm.sender_id where fm.id = ?", messageId) { it.toMessage(row.id) } } ?: return
        onMessageCreated?.invoke(row.ownerUserId, message)
    }

    private suspend fun processGroupSync(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(GroupSyncPayload.serializer(), envelope.payload) }.getOrNull()
            ?: run { log.warn("group sync decode failed"); return }
        val threadId = runCatching { UUID.fromString(payload.threadId) }.getOrNull() ?: return
        rememberKnownUsers(payload.members)
        val localMembers = db.readOnly { c -> localMembersOf(c, payload.members) }
        if (localMembers.isEmpty()) return
        val existing = db.readOnly { c ->
            c.query("select id, owner_user_id from federated_conversations where thread_id = ? and conversation_type = 'group'", threadId) { it.uuid("id") to it.uuid("owner_user_id") }
        }
        val existingRows = existing.map { it.second }
        applyGroupUpdateLocally(threadId, payload)
        for (memberId in localMembers) {
            val conv = db.readOnly { c -> findProjectionId(c, threadId, memberId)?.let { id -> rowById(c, id, memberId)?.let { toConversation(c, it) } } } ?: continue
            onConversationCreated?.invoke(memberId, conv)
        }
        for ((convId, ownerId) in existing.filter { it.second !in localMembers }) {
            onConversationDeleted?.invoke(ownerId, convId.toString())
        }
    }

    private suspend fun processGroupMessage(envelope: FederationEnvelope) {
        val payload = runCatching { meshJson.decodeFromJsonElement(GroupMessagePayload.serializer(), envelope.payload) }.getOrNull() ?: return
        val threadId = runCatching { UUID.fromString(payload.threadId) }.getOrNull() ?: return
        val clientId = runCatching { UUID.fromString(payload.clientId) }.getOrNull() ?: return
        val messageId = runCatching { UUID.fromString(payload.messageId) }.getOrNull() ?: UUID.randomUUID()
        val rows = db.readOnly { c ->
            c.query("select * from federated_conversations where thread_id = ? and conversation_type = 'group' and deleted_at is null", threadId) { it.toRow() }
        }
        if (rows.isEmpty()) return
        rememberKnownUsers(listOf(FederatedGroupMember(payload.senderId, payload.senderUsername, payload.senderDisplayName, payload.senderAvatarUrl, envelope.sourceServerId, payload.senderAddress)))
        val created = runCatching { Instant.parse(payload.createdAt) }.getOrNull() ?: Instant.now()
        val attachmentsJson = meshJson.encodeToString(attachmentListSerializer, payload.attachments)
        val insertedFor = mutableListOf<Pair<UUID, UUID>>() // (ownerId, messageId)
        db.tx { c ->
            for (row in rows) {
                val members = groupMembers(row)
                if (members.none { it.userId == payload.senderId || it.address == payload.senderAddress }) continue
                val already = c.queryOne("select id from federated_messages where thread_id = ? and owner_user_id = ? and (client_id = ? or id = ?)", row.threadId, row.ownerUserId, clientId, messageId) { it.uuid("id") }
                if (already != null) continue
                val targetId = if (insertedFor.isEmpty()) messageId else UUID.randomUUID()
                try {
                    c.exec(
                        """insert into federated_messages
                           (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, reply_to_id, metadata, attachments, created_at)
                           values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, '{}'::jsonb, ?::jsonb, ?)""",
                        targetId, row.threadId, row.ownerUserId, clientId, payload.senderId, payload.senderUsername, payload.senderDisplayName,
                        payload.senderAvatarUrl, payload.content.take(8000), payload.type.take(32),
                        payload.replyToId?.let { runCatching { UUID.fromString(it) }.getOrNull() }, attachmentsJson, created,
                    )
                    c.exec("update federated_conversations set updated_at = now(), last_message_at = greatest(last_message_at, ?) where id = ?", created, row.id)
                    insertedFor.add(row.ownerUserId to targetId)
                } catch (e: Exception) { log.debug("Group message insert skipped: {}", e.message) }
            }
        }
        for ((ownerId, id) in insertedFor) {
            val row = rows.firstOrNull { it.ownerUserId == ownerId } ?: continue
            val message = db.readOnly { c -> c.queryOne("select fm.*, p.settings as local_sender_settings from federated_messages fm left join profiles p on p.id::text = fm.sender_id where fm.id = ?", id) { it.toMessage(row.id) } } ?: continue
            onMessageCreated?.invoke(ownerId, message)
        }
    }

    private fun rowById(c: Connection, conversationId: UUID, ownerId: UUID): FederatedConversationRow? =
        c.queryOne("select * from federated_conversations where id = ? and owner_user_id = ? and deleted_at is null", conversationId, ownerId) { it.toRow() }

    private fun toConversation(c: Connection, row: FederatedConversationRow): ConversationDto {
        val last = c.queryOne("select * from federated_messages where thread_id = ? and owner_user_id = ? and deleted_at is null order by created_at desc, id desc limit 1", row.threadId, row.ownerUserId) { it.toMessage(row.id) }
        val unread = c.queryOne(
            "select count(*) as c from federated_messages where thread_id = ? and owner_user_id = ? and sender_id <> ? and deleted_at is null and created_at > coalesce(?, '-infinity'::timestamptz)",
            row.threadId, row.ownerUserId, row.ownerUserId.toString(), row.lastReadAt,
        ) { it.getInt("c") } ?: 0
        if (row.conversationType == "group") {
            val members = groupMembers(row)
            val memberDtos = members.map { m ->
                MemberDto(
                    userId = m.userId, username = m.username, displayName = m.displayName, avatarUrl = m.avatarUrl,
                    role = m.role, joinedAt = row.createdAt.toString(), isOnline = false,
                )
            }
            val features = runCatching { appJson.decodeFromString(RoomFeatures.serializer(), row.featuresJson) }.getOrNull() ?: RoomFeatures()
            return ConversationDto(
                id = row.id.toString(), type = "group", name = row.groupName ?: row.peerUsername,
                description = row.groupDescription, avatarUrl = row.groupAvatarUrl, createdBy = row.groupOwnerId,
                createdAt = row.createdAt.toString(), updatedAt = row.updatedAt.toString(),
                lastMessageAt = row.lastMessageAt.toString(), lastMessage = last, unreadCount = unread,
                members = memberDtos, memberIds = memberDtos.map { it.userId },
                lastReadAt = row.lastReadAt?.toString(), joined = true, federated = true, features = features,
            )
        }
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
        conversationType = strOrNull("conversation_type") ?: "direct",
        groupName = strOrNull("group_name"), groupDescription = strOrNull("group_description"),
        groupAvatarUrl = strOrNull("group_avatar_url"), groupOwnerId = strOrNull("group_owner_id"),
        groupOwnerAddress = strOrNull("group_owner_address"), groupVersion = getInt("group_version"),
        membersJson = strOrNull("members_json") ?: "[]",
        featuresJson = strOrNull("features") ?: "{}",
    )

    private fun ResultSet.toMessage(conversationId: UUID): MessageDto {
        val attachments = strOrNull("attachments")?.let { raw ->
            runCatching { meshJson.decodeFromString(attachmentListSerializer, raw) }.getOrNull()
        }.orEmpty()
        val localSettings = runCatching { strOrNull("local_sender_settings") }.getOrNull()
            ?.let { raw -> runCatching { meshJson.parseToJsonElement(raw) as? JsonObject }.getOrNull() }
        val nicknameColor = localSettings?.get("nicknameColor")?.jsonPrimitive?.contentOrNull
            ?.takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }
        val avatarFrame = localSettings?.get("avatarFrame")?.jsonPrimitive?.contentOrNull
            ?.takeIf { it.isNotBlank() && it.length <= 32 }
        return MessageDto(
            id = uuid("id").toString(), conversationId = conversationId.toString(), senderId = getString("sender_id"),
            senderUsername = strOrNull("sender_username"), senderDisplayName = strOrNull("sender_display_name"),
            senderAvatarUrl = strOrNull("sender_avatar_url"),
            senderNicknameColor = nicknameColor, senderAvatarFrame = avatarFrame,
            content = getString("content"), type = getString("type") ?: "text",
            replyToId = strOrNull("reply_to_id"), attachments = attachments, reactions = parseReactions(strOrNull("reactions")),
            createdAt = instant("created_at").toString(), clientId = strOrNull("client_id"),
        )
    }
}

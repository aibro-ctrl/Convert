package chat.convert.shared.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class ApiError(val error: String = "Ошибка запроса", val code: String? = null)

@Serializable
data class User(
    val id: String,
    val email: String? = null,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val statusText: String? = null,
    val role: String = "user",
    val status: String = "offline",
    val lastSeenAt: String? = null,
    val createdAt: String = "",
    val bannedUntil: String? = null,
    val mutedUntil: String? = null,
    val privacyLastSeen: String = "everyone",
    val privacyReadReceipts: Boolean = true,
    val privacyProfile: String = "everyone",
    val settings: JsonObject? = null,
    val homeServerId: String? = null,
    val serverName: String? = null,
    val address: String? = null,
    val remote: Boolean = false,
    val isBot: Boolean = false,
) {
    val displayNameOrUsername: String get() = displayName?.takeIf { it.isNotBlank() } ?: username
    val isOnline: Boolean get() = status == "online"
    val isBanned: Boolean get() = !bannedUntil.isNullOrBlank() && bannedUntil > "2026"
    val isMuted: Boolean get() = !mutedUntil.isNullOrBlank() && mutedUntil > "2026"
}

@Serializable
data class AuthResponse(
    val user: User,
    val accessToken: String = "",
    val refreshToken: String? = null,
    val expiresIn: Long? = null,
    val emailConfirmationRequired: Boolean = false,
    val homeServerId: String? = null,
)

@Serializable
data class Member(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val role: String = "member",
    val joinedAt: String = "",
    val lastReadAt: String? = null,
    val lastReadMessageId: String? = null,
    val isMuted: Boolean = false,
    val isOnline: Boolean = false,
)

@Serializable
data class Attachment(
    val id: String,
    val fileName: String,
    val contentType: String = "application/octet-stream",
    val sizeBytes: Long = 0,
    val url: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
)

@Serializable
data class PollOption(val id: String, val index: Int, val text: String, val votes: Int = 0, val votedByMe: Boolean = false, val voters: List<String> = emptyList())

@Serializable
data class Poll(val messageId: String, val question: String, val anonymous: Boolean = false, val options: List<PollOption> = emptyList(), val totalVotes: Int = 0)

@Serializable
data class Message(
    val id: String,
    val conversationId: String,
    val senderId: String? = null,
    val senderUsername: String? = null,
    val senderDisplayName: String? = null,
    val senderAvatarUrl: String? = null,
    val senderNicknameColor: String? = null,
    val senderAvatarFrame: String? = null,
    val content: String = "",
    val type: String = "text",
    val replyToId: String? = null,
    val replyToPreview: String? = null,
    val forwardedFromUsername: String? = null,
    val forwardedFromDisplayName: String? = null,
    val forwarded: Boolean = false,
    val mentions: List<String> = emptyList(),
    val reactions: Map<String, List<String>> = emptyMap(),
    val attachments: List<Attachment> = emptyList(),
    val poll: Poll? = null,
    val readBy: List<String> = emptyList(),
    val createdAt: String = "",
    val editedAt: String? = null,
    val clientId: String? = null,
    val deleted: Boolean = false,
) {
    val senderName: String get() = senderDisplayName?.takeIf { it.isNotBlank() } ?: senderUsername ?: "Пользователь"
}

@Serializable
data class RoomFeatures(
    val assistant: Boolean = true,
    val games: Boolean = true,
    val pets: Boolean = false,
    val birthdays: Boolean = true,
    val captcha: Boolean = false,
    val horoscope: Boolean = true,
    val secretSanta: Boolean = false,
)

@Serializable
data class BotProfile(
    val birthday: String? = null,
    val birthdayGreetings: Boolean = true,
    val zodiac: String? = null,
)

@Serializable
data class Conversation(
    val id: String,
    val type: String,
    val name: String? = null,
    val description: String? = null,
    val avatarUrl: String? = null,
    val createdBy: String? = null,
    val createdAt: String = "",
    val updatedAt: String = "",
    val lastMessageAt: String? = null,
    val lastMessage: Message? = null,
    val unreadCount: Int = 0,
    val mentionsCount: Int = 0,
    val members: List<Member> = emptyList(),
    val memberIds: List<String> = emptyList(),
    val pinnedMessageId: String? = null,
    val pinnedMessageIds: List<String> = emptyList(),
    val isFavorites: Boolean = false,
    val isMuted: Boolean = false,
    val isPinned: Boolean = false,
    val isArchived: Boolean = false,
    val pinnedAt: String? = null,
    val archivedAt: String? = null,
    val draft: String? = null,
    val lastReadAt: String? = null,
    val lastReadMessageId: String? = null,
    val otherUser: User? = null,
    val joined: Boolean = true,
    val federated: Boolean = false,
    val features: RoomFeatures = RoomFeatures(),
) {
    // The server names the favorites chat "⭐ Избранное"; the star is shown as an icon, so strip it from the title.
    val title: String get() = name?.trim()?.removePrefix("⭐")?.trim()?.takeIf { it.isNotBlank() } ?: otherUser?.displayNameOrUsername ?: if (type == "direct") "Личный чат" else "Чат"
    val isDirect: Boolean get() = type == "direct"
    val isGroup: Boolean get() = type == "group"
    val preview: String get() = lastMessage?.let { m ->
        if (m.deleted) "Сообщение удалено"
        else when {
            m.type == "voice" || m.type == "audio" -> "Голосовое сообщение"
            m.type == "video_note" -> "Видеосообщение (кружок)"
            m.type == "video" -> "Видео"
            m.type == "image" -> "Изображение"
            m.type == "poll" -> "Опрос"
            m.type == "file" -> m.attachments.firstOrNull()?.fileName?.let { "Файл: $it" } ?: "Файл"
            m.content.isBlank() && m.attachments.isNotEmpty() -> m.attachments.first().fileName
            else -> {
                val first = m.content.lineSequence().firstOrNull().orEmpty().trim()
                val file = Regex("^📎\\s*\\[([^\\]]+)]\\([^)]+\\)$").find(first)
                when {
                    file != null -> "Файл: ${file.groupValues[1]}"
                    first.startsWith("![") && first.contains("](") -> "Изображение"
                    first.startsWith("http://") || first.startsWith("https://") -> "Вложение"
                    else -> first.take(120)
                }
            }
        }
    } ?: "Нет сообщений"
}

@Serializable
data class MessagesPage(val messages: List<Message> = emptyList(), val hasMore: Boolean = false, val nextBefore: String? = null)

@Serializable
data class Notification(
    val id: String,
    val type: String,
    val actorId: String? = null,
    val actorUsername: String? = null,
    val actorDisplayName: String? = null,
    val conversationId: String? = null,
    val conversationName: String? = null,
    val messageId: String? = null,
    val content: String? = null,
    val actionData: JsonObject? = null,
    val read: Boolean = false,
    val createdAt: String = "",
)

@Serializable
data class CallParticipant(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val state: String,
    val joinedAt: String? = null,
)

@Serializable
data class Call(
    val id: String,
    val conversationId: String,
    val conversationName: String? = null,
    val startedBy: String,
    val startedByName: String? = null,
    val kind: String = "audio",
    val status: String = "ringing",
    val startedAt: String = "",
    val answeredAt: String? = null,
    val endedAt: String? = null,
    val endedReason: String? = null,
    val durationSeconds: Long? = null,
    val participants: List<CallParticipant> = emptyList(),
    val livekitUrl: String? = null,
)

@Serializable
data class CallToken(val callId: String, val token: String, val livekitUrl: String, val roomName: String, val expiresInSeconds: Long = 900)

@Serializable
data class CallStartResponse(val call: Call, val token: CallToken)

@Serializable
data class CallAcceptResponse(val call: Call, val token: CallToken)

@Serializable
data class RealtimeEvent(
    val type: String,
    val payload: JsonObject? = null,
    val conversationId: String? = null,
    val createdAt: String = "",
)

@Serializable
data class Achievement(val achievementId: String, val progress: Int = 0, val isUnlocked: Boolean = false, val unlockedAt: String? = null)

@Serializable
data class UploadedFile(
    val id: String,
    val url: String,
    val path: String,
    val fileName: String,
    val contentType: String,
    val sizeBytes: Long,
    val attachment: Attachment? = null,
)

@Serializable
data class SimpleResponse(val success: Boolean = true, val message: String? = null, val requestKey: String? = null)

@Serializable
data class UsersResponse(val users: List<User> = emptyList())
@Serializable
data class UserResponse(val user: User, val homeServerId: String? = null)
@Serializable
data class ConversationsResponse(val conversations: List<Conversation> = emptyList())
@Serializable
data class ConversationResponse(val conversation: Conversation)
@Serializable
data class MessagesResponse(val messages: List<Message> = emptyList(), val hasMore: Boolean = false, val nextBefore: String? = null)
@Serializable
data class NotificationsResponse(val notifications: List<Notification> = emptyList(), val unread: Int = 0)
@Serializable
data class IncomingCallsResponse(val calls: List<Call> = emptyList())
@Serializable
data class CallResponse(val call: Call)
@Serializable
data class HealthResponse(val status: String = "ok", val version: String = "2.0.0", val timestamp: String = "")

@Serializable data class DeviceInfo(
    val id: String = "",
    val platform: String = "",
    val deviceName: String = "",
    val hasPushToken: Boolean = false,
    val lastSeenAt: String? = null,
    val createdAt: String? = null,
)

@Serializable data class DevicesResponse(val devices: List<DeviceInfo> = emptyList())


@Serializable
data class AppUpdateInfo(
    val version: String = "",
    val url: String = "",
    val notes: String = "",
)

@Serializable
data class AppUpdatesResponse(
    val desktop: AppUpdateInfo = AppUpdateInfo(),
    val android: AppUpdateInfo = AppUpdateInfo(),
    val web: AppUpdateInfo = AppUpdateInfo(),
)

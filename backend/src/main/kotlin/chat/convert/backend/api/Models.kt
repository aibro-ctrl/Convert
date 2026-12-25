package chat.convert.backend.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class ErrorResponse(val error: String, val code: String? = null)

@Serializable
data class OkResponse(val success: Boolean = true)

@Serializable
data class UserDto(
    val id: String,
    val email: String? = null,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val statusText: String? = null,
    val role: String = "user",
    val status: String = "offline",
    val lastSeenAt: String? = null,
    val createdAt: String,
    val bannedUntil: String? = null,
    val mutedUntil: String? = null,
    val privacyLastSeen: String = "everyone",
    val privacyReadReceipts: Boolean = true,
    val privacyProfile: String = "everyone",
    val settings: JsonObject? = null,
    val blockedUserIds: List<String> = emptyList(),
    val friendIds: List<String> = emptyList(),
    /** Directory search metadata: home node, display server name and federated address. */
    val homeServerId: String? = null,
    val serverName: String? = null,
    val address: String? = null,
    val remote: Boolean = false,
    val isBot: Boolean = false,
)

@Serializable
data class AuthResponse(
    val user: UserDto,
    val accessToken: String,
    val refreshToken: String? = null,
    val expiresIn: Long? = null,
    val emailConfirmationRequired: Boolean = false,
    /** Stable server id that owns the account; clients route through gateways using this id. */
    val homeServerId: String? = null,
)

@Serializable
data class MemberDto(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val role: String,
    val joinedAt: String,
    val lastReadAt: String? = null,
    val lastReadMessageId: String? = null,
    val isMuted: Boolean = false,
    val isOnline: Boolean = false,
)

@Serializable
data class AttachmentDto(
    val id: String,
    val fileName: String,
    val contentType: String,
    val sizeBytes: Long,
    val url: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val durationMs: Long? = null,
    val metadata: JsonObject? = null,
)

@Serializable
data class PollOptionDto(
    val id: String,
    val index: Int,
    val text: String,
    val votes: Int,
    val votedByMe: Boolean = false,
    val voters: List<String> = emptyList(),
)

@Serializable
data class PollDto(
    val messageId: String,
    val question: String,
    val anonymous: Boolean,
    val options: List<PollOptionDto>,
    val totalVotes: Int,
    val createdBy: String? = null,
)

@Serializable
data class MessageDto(
    val id: String,
    val conversationId: String,
    val senderId: String? = null,
    val senderUsername: String? = null,
    val senderDisplayName: String? = null,
    val senderAvatarUrl: String? = null,
    /** Profile appearance fields copied from the sender's profile settings. */
    val senderNicknameColor: String? = null,
    val senderAvatarFrame: String? = null,
    val content: String,
    val type: String = "text",
    val replyToId: String? = null,
    val replyToPreview: String? = null,
    val forwardedFromId: String? = null,
    val forwardedFromUsername: String? = null,
    val forwardedFromDisplayName: String? = null,
    val forwarded: Boolean = false,
    val mentions: List<String> = emptyList(),
    val reactions: Map<String, List<String>> = emptyMap(),
    val attachments: List<AttachmentDto> = emptyList(),
    val poll: PollDto? = null,
    val readBy: List<String> = emptyList(),
    val createdAt: String,
    val editedAt: String? = null,
    val clientId: String? = null,
    val deleted: Boolean = false,
)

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
data class RoomFeaturesRequest(
    val assistant: Boolean? = null,
    val games: Boolean? = null,
    val pets: Boolean? = null,
    val birthdays: Boolean? = null,
    val captcha: Boolean? = null,
    val horoscope: Boolean? = null,
    val secretSanta: Boolean? = null,
)

@Serializable
data class ConversationDto(
    val id: String,
    val type: String,
    val name: String? = null,
    val description: String? = null,
    val avatarUrl: String? = null,
    val createdBy: String? = null,
    val createdAt: String,
    val updatedAt: String,
    val lastMessageAt: String? = null,
    val lastMessage: MessageDto? = null,
    val unreadCount: Int = 0,
    val mentionsCount: Int = 0,
    val members: List<MemberDto> = emptyList(),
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
    val otherUser: UserDto? = null,
    val joined: Boolean = true,
    /** True for a mirrored direct chat with a user on another Mesh node (no cross-node E2EE yet). */
    val federated: Boolean = false,
    /** Native "Помощник комнаты" modules (games, pets, birthdays, captcha, horoscope, secret santa). */
    val features: RoomFeatures = RoomFeatures(),
)

@Serializable
data class ConversationPrefsRequest(
    val pinned: Boolean? = null,
    val archived: Boolean? = null,
    val draft: String? = null,
)

@Serializable
data class MessagesPageDto(val messages: List<MessageDto>, val hasMore: Boolean = false, val nextBefore: String? = null)

@Serializable
data class NotificationDto(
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
    val createdAt: String,
)

@Serializable
data class CallParticipantDto(
    val userId: String,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val state: String,
    val joinedAt: String? = null,
)

@Serializable
data class CallDto(
    val id: String,
    val conversationId: String,
    val conversationName: String? = null,
    val startedBy: String,
    val startedByName: String? = null,
    val kind: String,
    val status: String,
    val startedAt: String,
    val answeredAt: String? = null,
    val endedAt: String? = null,
    val endedReason: String? = null,
    val durationSeconds: Long? = null,
    val participants: List<CallParticipantDto> = emptyList(),
    val livekitUrl: String? = null,
)

@Serializable
data class CallStartResponse(val call: CallDto, val token: CallTokenDto)
@Serializable
data class CallAcceptResponse(val call: CallDto, val token: CallTokenDto)
@Serializable
data class NotificationsResponse(val notifications: List<NotificationDto>, val unread: Int = 0)

@Serializable
data class CallTokenDto(val callId: String, val token: String, val livekitUrl: String, val roomName: String, val expiresInSeconds: Long = 900)

@Serializable
data class AchievementDto(val achievementId: String, val progress: Int, val isUnlocked: Boolean, val unlockedAt: String? = null)
@Serializable
data class AchievementsDto(val userId: String, val achievements: Map<String, AchievementDto>, val lastUpdated: String)
@Serializable
data class StreakDto(val currentStreak: Int, val longestStreak: Int, val lastActivityDate: String? = null)
@Serializable
data class AchievementStatsDto(
    val totalMessages: Int = 0,
    val voiceMessages: Int = 0,
    val videoMessages: Int = 0,
    val images: Int = 0,
    val files: Int = 0,
    val replies: Int = 0,
)

@Serializable
data class HealthDto(val status: String = "ok", val version: String = "2.0.0", val timestamp: String)

// Requests
@Serializable data class RegisterRequest(val email: String, val password: String, val username: String, val displayName: String? = null, val challenge: String? = null, val nonce: String? = null)
@Serializable data class LoginRequest(val email: String = "", val identifier: String? = null, val password: String, val totpCode: String? = null)
@Serializable data class RefreshRequest(val refreshToken: String? = null, val refresh_token: String? = null) {
    fun token(): String? = refreshToken ?: refresh_token
}
@Serializable data class ConfirmTotpRequest(val code: String = "")
@Serializable data class DisableTotpRequest(val code: String = "")
@Serializable data class QrApproveRequest(val id: String = "", val secret: String = "")
@Serializable data class RecoverRequest(val email: String)
@Serializable data class ResetPasswordRequest(val accessToken: String, val newPassword: String)
@Serializable data class ChangePasswordRequest(val currentPassword: String, val newPassword: String)
@Serializable data class VerifyPasswordRequest(val password: String = "")
@Serializable data class FriendRequestBody(val address: String? = null)
@Serializable data class ChangeEmailRequest(val newEmail: String, val password: String)
@Serializable data class UpdateProfileRequest(
    val displayName: String? = null,
    val statusText: String? = null,
    val avatarUrl: String? = null,
    val privacyLastSeen: String? = null,
    val privacyReadReceipts: Boolean? = null,
    val privacyProfile: String? = null,
    val settings: JsonObject? = null,
)
@Serializable data class UpdateRoleRequest(val role: String, val hours: Int? = null)
@Serializable data class BanRequest(val hours: Int? = null, val reason: String? = null)
@Serializable data class MuteRequest(val hours: Int? = null)
@Serializable data class CreateConversationRequest(
    val type: String,
    val name: String? = null,
    val description: String? = null,
    val memberId: String? = null,
    val memberIds: List<String> = emptyList(),
)
@Serializable data class UpdateConversationRequest(val name: String? = null, val description: String? = null, val avatarUrl: String? = null)
@Serializable data class AddMembersRequest(val userIds: List<String> = emptyList(), val userId: String? = null, val addresses: List<String> = emptyList())
@Serializable data class UpdateMemberRequest(val role: String)
@Serializable data class ReadRequest(val messageId: String? = null)
@Serializable data class MuteConversationRequest(val muted: Boolean)
@Serializable data class SendMessageRequest(
    val clientId: String? = null,
    val content: String = "",
    val type: String = "text",
    val replyToId: String? = null,
    val attachmentIds: List<String> = emptyList(),
    val metadata: JsonObject? = null,
)
@Serializable data class EditMessageRequest(val content: String)
@Serializable data class ReactionRequest(val emoji: String)
@Serializable data class ForwardRequest(val conversationIds: List<String> = emptyList())
@Serializable data class PinRequest(val messageId: String)
@Serializable data class CreatePollRequest(val question: String, val options: List<String>, val anonymous: Boolean = false)
@Serializable data class VoteRequest(val optionIndex: Int)
@Serializable data class DeviceRequest(val platform: String, val deviceName: String? = null, val pushToken: String? = null)
@Serializable data class DeviceDto(
    val id: String,
    val platform: String,
    val deviceName: String? = null,
    val hasPushToken: Boolean = false,
    val lastSeenAt: String,
    val createdAt: String,
)
@Serializable data class StartCallRequest(val kind: String = "audio")
@Serializable data class AchievementProgressRequest(val achievementId: String, val increment: Int = 1)
@Serializable data class AchievementUnlockRequest(val achievementId: String)
@Serializable data class ClearMessagesRequest(val conversationId: String? = null, val confirm: Boolean = false)

// WebSocket events
@Serializable
data class RealtimeEvent(
    val type: String,
    val payload: JsonObject? = null,
    val conversationId: String? = null,
    val createdAt: String,
)

@Serializable
data class AdminMeshServer(
    val serverId: String,
    val name: String,
    val baseUrl: String,
    val region: String,
    val status: String,
    val observedStatus: String,
    val fingerprint: String,
    val latencyMs: Int? = null,
    val lastSeenAt: String? = null,
    val lastError: String? = null,
    val trusted: Boolean = true,
    val self: Boolean = false,
)

@Serializable
data class AdminMeshResponse(
    val serverId: String,
    val name: String,
    val region: String,
    val version: String,
    val fingerprint: String,
    val publicKey: String,
    val status: String,
    val maintenance: Boolean,
    val allowlist: List<String>,
    val trustAnchorsConfigured: Int,
    val servers: List<AdminMeshServer>,
    val outboxPending: Int,
    val outboxDelivered: Int,
    val outboxFailed: Int,
    val inboxCount: Int,
)

@Serializable data class CallE2eeEnvelopeDto(
    val userId: String,
    val deviceId: Int,
    val epk: String,
    val spkId: Int,
    val opkId: Int? = null,
    val iv: String,
    val ct: String,
)
@Serializable data class CallE2eeBody(val envelopes: List<CallE2eeEnvelopeDto> = emptyList())
@Serializable data class CallE2eeResponse(val callId: String, val envelopes: List<CallE2eeEnvelopeDto> = emptyList())


@Serializable data class BotProfileRequest(val birthday: String? = null, val birthdayGreetings: Boolean? = null)
@Serializable data class PetAdoptRequest(val species: String? = null, val name: String? = null)
@Serializable data class PetActionRequest(val action: String)
@Serializable data class PetRenameRequest(val name: String = "")
@Serializable data class PetBattleRequest(val targetUserId: String = "", val target: String = "")
@Serializable data class GameStartRequest(val kind: String, val difficulty: String? = null)
@Serializable data class GameActionRequest(val action: String, val text: String = "")
@Serializable data class SantaActionRequest(val action: String, val wish: String? = null)
@Serializable data class CaptchaSolveRequest(val answer: String)

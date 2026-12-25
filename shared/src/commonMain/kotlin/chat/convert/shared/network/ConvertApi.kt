package chat.convert.shared.network

import chat.convert.shared.model.*
import chat.convert.shared.e2ee.*
import chat.convert.shared.storage.SessionStore
import chat.convert.shared.storage.StoredSession
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.*
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable private data class RegisterBody(
    val email: String,
    val password: String,
    val username: String,
    val displayName: String? = null,
    val challenge: String? = null,
    val nonce: String? = null,
)
@Serializable private data class RegisterChallengeResponse(
    val challenge: String = "",
    val difficulty: Int = 0,
    val expiresIn: Long = 0,
)
@Serializable private data class LoginBody(val email: String = "", val identifier: String? = null, val password: String, val totpCode: String? = null)
@Serializable data class UsernameCheck(val available: Boolean = false, val valid: Boolean = false)
@Serializable private data class RefreshBody(val refreshToken: String? = null, val refresh_token: String? = null)
@Serializable private data class RecoverBody(val email: String)
@Serializable data class TotpSetupResponse(val secret: String = "", val otpauthUri: String = "", val qrPngBase64: String = "")
@Serializable private data class TotpStatusResponse(val enabled: Boolean = false)
@Serializable private data class TotpCodeBody(val code: String)
@Serializable data class QrStartResponse(val id: String = "", val secret: String = "", val payload: String = "", val expiresIn: Long = 0, val qrPngBase64: String = "")
@Serializable data class QrPollResponse(
    val status: String? = null,
    val user: User? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresIn: Long? = null,
    val homeServerId: String? = null,
)
@Serializable private data class QrApproveBody(val id: String, val secret: String)
@Serializable private data class ResetBody(val accessToken: String, val newPassword: String)
@Serializable private data class ChangePasswordBody(val currentPassword: String, val newPassword: String)
@Serializable private data class ChangeEmailBody(val newEmail: String, val password: String)
@Serializable private data class FriendRequestBody(val address: String? = null)
@Serializable private data class UpdateProfileBody(
    val displayName: String? = null,
    val statusText: String? = null,
    val avatarUrl: String? = null,
    val privacyLastSeen: String? = null,
    val privacyReadReceipts: Boolean? = null,
    val privacyProfile: String? = null,
    val settings: JsonObject? = null,
)
@Serializable private data class CreateConversationBody(val type: String, val name: String? = null, val description: String? = null, val memberId: String? = null, val memberIds: List<String> = emptyList())
@Serializable private data class UpdateConversationBody(val name: String? = null, val description: String? = null, val avatarUrl: String? = null)
@Serializable private data class UpdateRoomFeaturesBody(
    val assistant: Boolean? = null,
    val games: Boolean? = null,
    val pets: Boolean? = null,
    val birthdays: Boolean? = null,
    val captcha: Boolean? = null,
    val horoscope: Boolean? = null,
    val secretSanta: Boolean? = null,
)
@Serializable private data class BotProfileBody(val birthday: String? = null, val birthdayGreetings: Boolean? = null)
@Serializable private data class PetAdoptBody(val species: String, val name: String)
@Serializable private data class PetActionBody(val action: String)
@Serializable private data class PetRenameBody(val name: String)
@Serializable private data class PetBattleBody(val target: String)
@Serializable private data class GameStartBody(val kind: String, val difficulty: String? = null)
@Serializable private data class GameActionBody(val action: String, val text: String = "")
@Serializable private data class SantaActionBody(val action: String, val wish: String? = null)
@Serializable private data class AddMembersBody(val userIds: List<String>, val addresses: List<String> = emptyList())
@Serializable private data class UpdateRoleBody(val role: String)
@Serializable private data class MemberRoleBody(val role: String)
@Serializable private data class ReadBody(val messageId: String? = null)
@Serializable private data class MuteBody(val muted: Boolean)
@Serializable data class ConversationPrefsBody(val pinned: Boolean? = null, val archived: Boolean? = null, val draft: String? = null)
@Serializable private data class SendMessageBody(
    val clientId: String,
    val content: String,
    val type: String = "text",
    val replyToId: String? = null,
    val attachmentIds: List<String> = emptyList(),
    val metadata: JsonObject? = null,
)
@Serializable private data class EditMessageBody(val content: String)
@Serializable private data class ReactionBody(val emoji: String)
@Serializable private data class ForwardBody(val conversationIds: List<String>)
@Serializable private data class PinBody(val messageId: String)
@Serializable private data class CreatePollBody(val question: String, val options: List<String>, val anonymous: Boolean = false)
@Serializable private data class VoteBody(val optionIndex: Int)
@Serializable private data class DeviceBody(val platform: String, val deviceName: String? = null, val pushToken: String? = null)
@Serializable private data class StartCallBody(val kind: String = "audio")
@Serializable private data class BanBody(val hours: Int? = null, val reason: String? = null)
@Serializable private data class MuteUserBody(val hours: Int? = null)
@Serializable data class AchievementsResponse(val userId: String = "", val achievements: Map<String, Achievement> = emptyMap(), val lastUpdated: String = "")
@Serializable private data class FederatedStartBody(val address: String = "")
@Serializable private data class FederatedGroupStartBody(
    val type: String = "group",
    val name: String,
    val description: String? = null,
    val memberIds: List<String> = emptyList(),
    val memberAddresses: List<String> = emptyList(),
)

@Serializable private data class ProgressBody(val achievementId: String, val increment: Int = 1)
@Serializable private data class UnlockBody(val achievementId: String)
@Serializable private data class ClearBody(val conversationId: String? = null, val confirm: Boolean = true)
@Serializable private data class FriendsBody(val friends: List<User> = emptyList())

class ConvertApi(
    private val http: HttpClient,
    initialBaseUrl: String,
    private val sessionStore: SessionStore,
) {
    var baseUrl: String = normalizeBaseUrl(initialBaseUrl)
        private set
    var accessToken: String? = sessionStore.load()?.accessToken?.takeIf { it.isNotBlank() }
        private set
    var refreshToken: String? = sessionStore.load()?.refreshToken
        private set
    var userId: String? = sessionStore.load()?.userId
        private set
    /** Authoritative server that owns the current account (returned by the home server on auth). */
    var homeServerId: String? = sessionStore.load()?.homeServerId
        private set
    /** When set, API calls go through `/api/v1/gateway/{homeServerId}/...` on [baseUrl]. */
    var gatewayHomeId: String? = null
        private set
    /** Verified directory base URL of the account's home node (used to rewrite historical media links). */
    var homeBaseUrl: String? = null
        private set
    /** Called on transport errors / gateway 502-504 to reroute through another verified gateway. */
    var onNetworkFailure: (suspend () -> Boolean)? = null
    var onSessionChanged: ((StoredSession?) -> Unit)? = null
    private var refreshMutex: kotlinx.coroutines.sync.Mutex = kotlinx.coroutines.sync.Mutex()

    fun currentAccessToken(): String? = accessToken
    fun currentRefreshToken(): String? = refreshToken
    fun isLoggedIn(): Boolean = !accessToken.isNullOrBlank()

    /** Applies tokens refreshed by a mesh gateway transport without dropping the stored session. */
    fun applyRefreshedTokens(newAccessToken: String, newRefreshToken: String? = null) {
        accessToken = newAccessToken
        if (!newRefreshToken.isNullOrBlank()) refreshToken = newRefreshToken
        val stored = sessionStore.load() ?: return
        sessionStore.save(stored.copy(accessToken = newAccessToken, refreshToken = newRefreshToken ?: stored.refreshToken))
    }

    fun updateBaseUrl(url: String) {
        baseUrl = normalizeBaseUrl(url)
    }

    fun updateHomeBaseUrl(url: String?) {
        homeBaseUrl = url?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
    }

    fun resolveMediaUrl(url: String): String =
        rewriteMediaThroughGateway(url, baseUrl, gatewayHomeId, homeBaseUrl)

    /** Switches API calls to gateway-proxy mode for a remote home server, or back to direct mode with null. */
    fun setGatewayHomeId(homeServerId: String?) {
        gatewayHomeId = homeServerId?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun restoreSession(): StoredSession? = sessionStore.load()?.also {
        accessToken = it.accessToken.takeIf { t -> t.isNotBlank() }
        refreshToken = it.refreshToken
        userId = it.userId
        homeServerId = it.homeServerId
        gatewayHomeId = null
        if (it.baseUrl.isNotBlank()) baseUrl = normalizeBaseUrl(it.baseUrl)
    }

    fun clearSession() {
        accessToken = null
        refreshToken = null
        userId = null
        homeServerId = null
        gatewayHomeId = null
        sessionStore.clear()
        onSessionChanged?.invoke(null)
    }

    private fun applyAuth(response: AuthResponse) {
        accessToken = response.accessToken
        refreshToken = response.refreshToken
        userId = response.user.id
        if (!response.homeServerId.isNullOrBlank()) homeServerId = response.homeServerId
        val stored = StoredSession(baseUrl, response.accessToken, response.refreshToken, response.user.id, response.user.username, homeServerId)
        sessionStore.save(stored)
        onSessionChanged?.invoke(stored)
    }

    private fun apiUrl(path: String): String {
        val gateway = gatewayHomeId?.let { "/gateway/${it.encodeURLParameter()}" } ?: ""
        return baseUrl.trimEnd('/') + "/api/v1" + gateway + path
    }

    private suspend fun parseError(response: HttpResponse): ApiException {
        val text = runCatching { response.bodyAsText() }.getOrDefault("")
        val parsed = runCatching { convertJson.decodeFromString<ApiError>(text) }.getOrNull()
        return ApiException(response.status.value, parsed?.error ?: "Ошибка сервера (${response.status.value})", parsed?.code)
    }

    /** Drops a stale home-server id left from a previous server identity so calls stop hitting a missing gateway. */
    private fun clearStaleGateway() {
        gatewayHomeId = null
        homeServerId = null
        sessionStore.load()?.let { stored -> sessionStore.save(stored.copy(homeServerId = null)) }
    }

    suspend fun refreshAccessToken(): Boolean {
        refreshMutex.lock()
        try {
            val token = refreshToken ?: return false
            suspend fun attempt(): HttpResponse = http.post(apiUrl("/auth/refresh")) {
                contentType(ContentType.Application.Json)
                setBody(RefreshBody(refreshToken = token))
            }
            var response = attempt()
            if (response.status == HttpStatusCode.NotFound && gatewayHomeId != null) {
                clearStaleGateway()
                response = attempt()
            }
            if (!response.status.isSuccess()) return false
            val auth = response.body<AuthResponse>()
            if (auth.accessToken.isBlank()) return false
            applyAuth(auth)
            return true
        } catch (e: Exception) {
            return false
        } finally {
            refreshMutex.unlock()
        }
    }

    private suspend inline fun <reified B, reified T> send(method: HttpMethod, path: String, body: B?, retryOn401: Boolean = true): T {
        var attempt = 0
        var gatewayFallbackTried = false
        var networkFailoverTried = false
        while (true) {
            val viaGateway = gatewayHomeId != null
            val response: HttpResponse = try {
                http.request(apiUrl(path)) {
                    this.method = method
                    accessToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
                    if (body != null) {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!networkFailoverTried && onNetworkFailure != null) {
                    networkFailoverTried = true
                    if (onNetworkFailure!!.invoke()) continue
                }
                throw e
            }
            // A gateway 404 means the stored home-server id no longer exists on the selected node.
            // Fall back to a direct request instead of logging the user out; /auth/me refreshes the id.
            if (response.status == HttpStatusCode.NotFound && viaGateway && !gatewayFallbackTried) {
                gatewayFallbackTried = true
                clearStaleGateway()
                continue
            }
            if ((response.status.value == 502 || response.status.value == 503 || response.status.value == 504) &&
                !networkFailoverTried && onNetworkFailure != null
            ) {
                networkFailoverTried = true
                runCatching { response.bodyAsText() }
                if (onNetworkFailure!!.invoke()) continue
            }
            if (response.status == HttpStatusCode.Unauthorized && retryOn401 && attempt == 0 && refreshToken != null) {
                attempt++
                if (refreshAccessToken()) continue
            }
            if (!response.status.isSuccess()) throw parseError(response)
            return response.body()
        }
    }

    private suspend inline fun <reified T> get(path: String): T = send<Unit, T>(HttpMethod.Get, path, null)
    private suspend inline fun <reified T> post(path: String): T = send<Unit, T>(HttpMethod.Post, path, null)
    private suspend inline fun <reified B, reified T> post(path: String, body: B): T = send(HttpMethod.Post, path, body)
    private suspend inline fun <reified T> patch(path: String): T = send<Unit, T>(HttpMethod.Patch, path, null)
    private suspend inline fun <reified B, reified T> patch(path: String, body: B): T = send(HttpMethod.Patch, path, body)
    private suspend inline fun <reified T> delete(path: String): T = send<Unit, T>(HttpMethod.Delete, path, null)

    // ---- auth ----
    suspend fun register(email: String, password: String, username: String, displayName: String? = null): AuthResponse {
        // Anti-bot proof of work: solve the server-issued single-use challenge before registering.
        val challenge: RegisterChallengeResponse = post("/auth/register/challenge")
        val nonce = solveRegistrationChallenge(challenge.challenge, challenge.difficulty)
        val auth: AuthResponse = send(
            HttpMethod.Post,
            "/auth/register",
            RegisterBody(
                email.trim(), password, username.trim(),
                displayName?.trim()?.takeIf { it.isNotBlank() },
                challenge = challenge.challenge,
                nonce = nonce,
            ),
            retryOn401 = false,
        )
        if (!auth.emailConfirmationRequired) applyAuth(auth)
        return auth
    }

    private suspend fun solveRegistrationChallenge(challenge: String, difficulty: Int): String = withContext(Dispatchers.Default) {
        if (difficulty <= 0 || challenge.isBlank()) return@withContext "0"
        val requiredBytes = difficulty / 2
        val halfNibble = difficulty % 2 == 1
        var nonce = 0L
        while (nonce < 50_000_000L) {
            val digest = E2eeCrypto.sha256("$challenge:$nonce".encodeToByteArray())
            var ok = true
            for (i in 0 until requiredBytes) {
                if (digest[i].toInt() != 0) { ok = false; break }
            }
            if (ok && halfNibble && ((digest[requiredBytes].toInt() ushr 4) and 0xF) != 0) ok = false
            if (ok) return@withContext nonce.toString()
            nonce++
        }
        throw IllegalStateException("Не удалось пройти проверку регистрации. Попробуйте ещё раз.")
    }

    suspend fun checkUsername(username: String): UsernameCheck = get("/auth/check-username?username=${username.trim().encodeURLParameter()}")

    suspend fun login(email: String, password: String, totpCode: String? = null): AuthResponse {
        val auth: AuthResponse = send(
            HttpMethod.Post,
            "/auth/login",
            LoginBody(identifier = email.trim(), password = password, totpCode = totpCode?.trim()?.takeIf { it.isNotEmpty() }),
            retryOn401 = false,
        )
        applyAuth(auth)
        return auth
    }

    suspend fun totpStatus(): Boolean = get<TotpStatusResponse>("/auth/totp/status").enabled
    suspend fun totpSetup(): TotpSetupResponse = post("/auth/totp/setup")
    suspend fun totpConfirm(code: String): Boolean = send<TotpCodeBody, TotpStatusResponse>(HttpMethod.Post, "/auth/totp/confirm", TotpCodeBody(code.trim())).enabled
    suspend fun totpDisable(code: String): Boolean = send<TotpCodeBody, TotpStatusResponse>(HttpMethod.Post, "/auth/totp/disable", TotpCodeBody(code.trim())).enabled
    suspend fun qrStart(): QrStartResponse = send(HttpMethod.Post, "/auth/qr/start", emptyMap<String, String>(), retryOn401 = false)
    suspend fun qrPoll(id: String, secret: String): QrPollResponse {
        val response: QrPollResponse = get("/auth/qr/${id.encodeURLParameter()}?secret=${secret.encodeURLParameter()}")
        if (!response.accessToken.isNullOrBlank() && response.user != null) {
            applyAuth(AuthResponse(
                user = response.user,
                accessToken = response.accessToken,
                refreshToken = response.refreshToken,
                expiresIn = response.expiresIn,
                homeServerId = response.homeServerId,
            ))
        }
        return response
    }
    suspend fun qrApprove(id: String, secret: String): SimpleResponse = send(HttpMethod.Post, "/auth/qr/approve", QrApproveBody(id, secret))

    suspend fun me(): User {
        val response: UserResponse = get("/auth/me")
        if (response.homeServerId != homeServerId) {
            homeServerId = response.homeServerId
            sessionStore.load()?.let { sessionStore.save(it.copy(homeServerId = response.homeServerId)) }
        }
        return response.user
    }
    suspend fun logout() {
        runCatching { post<SimpleResponse>("/auth/logout") }
        clearSession()
    }
    suspend fun activity(): SimpleResponse = post("/auth/activity")
    suspend fun recover(email: String): SimpleResponse = send(HttpMethod.Post, "/auth/recover", RecoverBody(email.trim()), retryOn401 = false)
    suspend fun resetPassword(accessToken: String, newPassword: String): SimpleResponse = send(HttpMethod.Post, "/auth/reset-password", ResetBody(accessToken, newPassword), retryOn401 = false)
    suspend fun changePassword(currentPassword: String, newPassword: String): SimpleResponse = send(HttpMethod.Post, "/auth/change-password", ChangePasswordBody(currentPassword, newPassword))
    suspend fun verifyPassword(password: String): SimpleResponse = send(HttpMethod.Post, "/auth/verify-password", mapOf("password" to password))
    suspend fun changeEmail(newEmail: String, password: String): User = send<ChangeEmailBody, UserResponse>(HttpMethod.Post, "/auth/change-email", ChangeEmailBody(newEmail, password)).user

    // ---- users ----
    suspend fun searchUsers(query: String, localOnly: Boolean = false): List<User> =
        get<UsersResponse>("/users/search?q=${query.encodeURLParameter()}${if (localOnly) "&localOnly=true" else ""}").users
    suspend fun getUser(id: String): User = get<UserResponse>("/users/$id").user
    suspend fun updateProfile(
        displayName: String? = null,
        statusText: String? = null,
        avatarUrl: String? = null,
        privacyLastSeen: String? = null,
        privacyReadReceipts: Boolean? = null,
        privacyProfile: String? = null,
        settings: JsonObject? = null,
    ): User = send<UpdateProfileBody, UserResponse>(HttpMethod.Patch, "/users/me", UpdateProfileBody(displayName, statusText, avatarUrl, privacyLastSeen, privacyReadReceipts, privacyProfile, settings)).user
    suspend fun blockedUsers(): List<User> = get<UsersResponse>("/users/me/blocked").users
    suspend fun blockUser(id: String): SimpleResponse = post("/users/$id/block")
    suspend fun unblockUser(id: String): SimpleResponse = delete("/users/$id/block")
    suspend fun friends(): List<User> = get<FriendsBody>("/users/friends").friends
    suspend fun removeFriend(id: String): SimpleResponse = delete("/users/friends/$id")
    suspend fun sendFriendRequest(id: String, address: String? = null): SimpleResponse =
        if (address.isNullOrBlank()) post("/friends/requests/$id") else post("/friends/requests/$id", FriendRequestBody(address.trim()))
    suspend fun acceptFriendRequest(id: String): SimpleResponse = post("/friends/requests/$id/accept")
    suspend fun rejectFriendRequest(id: String): SimpleResponse = post("/friends/requests/$id/reject")
    suspend fun incomingFriendRequests(): List<User> {
        val response: JsonObject = get("/friends/requests")
        val requests = response["requests"] ?: return emptyList()
        return convertJson.decodeFromJsonElement(kotlinx.serialization.builtins.ListSerializer(User.serializer()), requests)
    }

    suspend fun updateAvatar(bytes: ByteArray, fileName: String, contentType: String): Pair<User, String> {
        val response = uploadBytes("/users/me/avatar", bytes, fileName, contentType)
        val obj = convertJson.parseToJsonElement(response) as JsonObject
        val user = obj["user"]?.let { convertJson.decodeFromJsonElement(User.serializer(), it) }
        val avatarUrl = (obj["avatarUrl"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: user?.avatarUrl ?: ""
        return (user ?: me()) to avatarUrl
    }

    // ---- conversations ----
    suspend fun conversations(type: String? = null): List<Conversation> {
        val suffix = if (type.isNullOrBlank()) "" else "?type=${type.encodeURLParameter()}"
        return get<ConversationsResponse>("/conversations$suffix").conversations
    }
    suspend fun conversation(id: String): Conversation = get<ConversationResponse>("/conversations/$id").conversation
    suspend fun createConversation(type: String, name: String? = null, description: String? = null, memberId: String? = null, memberIds: List<String> = emptyList()): Conversation =
        send<CreateConversationBody, ConversationResponse>(HttpMethod.Post, "/conversations", CreateConversationBody(type, name, description, memberId, memberIds)).conversation
    suspend fun directConversation(userId: String): Conversation = createConversation("direct", memberId = userId)
    suspend fun createFederatedConversation(address: String): Conversation =
        send<FederatedStartBody, ConversationResponse>(HttpMethod.Post, "/conversations/federated", FederatedStartBody(address)).conversation
    suspend fun createFederatedGroup(name: String, description: String? = null, memberIds: List<String> = emptyList(), memberAddresses: List<String> = emptyList()): Conversation =
        send<FederatedGroupStartBody, ConversationResponse>(
            HttpMethod.Post, "/conversations/federated",
            FederatedGroupStartBody(name = name, description = description, memberIds = memberIds, memberAddresses = memberAddresses),
        ).conversation
    suspend fun favorites(): Conversation = post<ConversationResponse>("/conversations/favorites").conversation
    suspend fun updateConversation(id: String, name: String? = null, description: String? = null): Conversation =
        send<UpdateConversationBody, ConversationResponse>(HttpMethod.Patch, "/conversations/$id", UpdateConversationBody(name, description)).conversation
    suspend fun deleteConversation(id: String): SimpleResponse = delete("/conversations/$id")
    suspend fun joinConversation(id: String): Conversation = post<ConversationResponse>("/conversations/$id/join").conversation
    suspend fun leaveConversation(id: String): SimpleResponse = post("/conversations/$id/leave")
    suspend fun addMembers(id: String, userIds: List<String>, addresses: List<String> = emptyList()): Conversation =
        send<AddMembersBody, ConversationResponse>(HttpMethod.Post, "/conversations/$id/members", AddMembersBody(userIds, addresses)).conversation
    suspend fun removeMember(id: String, userId: String): SimpleResponse = delete("/conversations/$id/members/$userId")
    suspend fun changeMemberRole(id: String, userId: String, role: String): SimpleResponse = send(HttpMethod.Patch, "/conversations/$id/members/$userId", MemberRoleBody(role))
    suspend fun updateRoomFeatures(
        id: String,
        assistant: Boolean? = null,
        games: Boolean? = null,
        pets: Boolean? = null,
        birthdays: Boolean? = null,
        captcha: Boolean? = null,
        horoscope: Boolean? = null,
        secretSanta: Boolean? = null,
    ): Conversation {
        val obj: JsonObject = send(HttpMethod.Patch, "/conversations/$id/features", UpdateRoomFeaturesBody(assistant, games, pets, birthdays, captcha, horoscope, secretSanta))
        return convertJson.decodeFromJsonElement(Conversation.serializer(), obj["conversation"]!!)
    }

    // ---- native room helper / bot features ----
    suspend fun appUpdates(): AppUpdatesResponse = get("/app/updates")
    suspend fun userPet(userId: String): JsonObject = get("/users/$userId/pet")
    suspend fun renamePet(name: String): JsonObject = send(HttpMethod.Post, "/bot/pet/rename", PetRenameBody(name))
    suspend fun rankedPetBattle(): JsonObject = post("/bot/pet/ranked")
    suspend fun battlePet(target: String): JsonObject = send(HttpMethod.Post, "/bot/pet/battle", PetBattleBody(target))
    suspend fun petLeaderboard(): JsonObject = get("/bot/pet/leaderboard")
    suspend fun postRoomPet(id: String): JsonObject = post("/conversations/$id/bot/pet")
    suspend fun postRoomPetRating(id: String): JsonObject = post("/conversations/$id/bot/pet/rating")
    suspend fun postRoomPetBattle(id: String, target: String = ""): JsonObject =
        send(HttpMethod.Post, "/conversations/$id/bot/pet/battle", PetBattleBody(target))
    suspend fun roomGameState(id: String): JsonObject = get("/conversations/$id/bot/game")
    suspend fun santaState(id: String): JsonObject = get("/conversations/$id/bot/santa")
    suspend fun botProfile(): BotProfile = get("/bot/profile")
    suspend fun updateBotProfile(birthday: String? = null, birthdayGreetings: Boolean? = null): BotProfile =
        send(HttpMethod.Patch, "/bot/profile", BotProfileBody(birthday, birthdayGreetings))
    suspend fun botHoroscope(sign: String? = null): JsonObject = get("/bot/horoscope" + if (sign.isNullOrBlank()) "" else "?sign=${sign.encodeURLParameter()}")
    suspend fun botPet(): JsonObject = get("/bot/pet")
    suspend fun adoptPet(species: String, name: String): JsonObject = send(HttpMethod.Post, "/bot/pet/adopt", PetAdoptBody(species, name))
    suspend fun petAction(action: String): JsonObject = send(HttpMethod.Post, "/bot/pet/action", PetActionBody(action))
    suspend fun postRoomHoroscope(id: String): JsonObject = post("/conversations/$id/bot/horoscope")
    suspend fun startRoomGame(id: String, kind: String, difficulty: String? = null): JsonObject = send(HttpMethod.Post, "/conversations/$id/bot/game/start", GameStartBody(kind, difficulty))
    suspend fun roomGameAction(id: String, action: String, text: String = ""): JsonObject = send(HttpMethod.Post, "/conversations/$id/bot/game/action", GameActionBody(action, text))
    suspend fun santaAction(id: String, action: String, wish: String? = null): JsonObject = send(HttpMethod.Post, "/conversations/$id/bot/santa", SantaActionBody(action, wish))
    suspend fun markRead(id: String, messageId: String? = null): SimpleResponse = send(HttpMethod.Post, "/conversations/$id/read", ReadBody(messageId))
    suspend fun setMuted(id: String, muted: Boolean): SimpleResponse = send(HttpMethod.Post, "/conversations/$id/mute", MuteBody(muted))
    suspend fun setConversationPrefs(id: String, pinned: Boolean? = null, archived: Boolean? = null, draft: String? = null): Conversation =
        send<ConversationPrefsBody, ConversationResponse>(HttpMethod.Patch, "/conversations/$id/preferences", ConversationPrefsBody(pinned, archived, draft)).conversation
    suspend fun pinnedMessages(id: String): List<Message> = get<MessagesResponse>("/conversations/$id/pins").messages
    suspend fun pinMessage(id: String, messageId: String): Conversation = send<PinBody, ConversationResponse>(HttpMethod.Post, "/conversations/$id/pin", PinBody(messageId)).conversation
    suspend fun unpinMessage(id: String, messageId: String? = null): Conversation = if (messageId == null) delete<ConversationResponse>("/conversations/$id/pin").conversation else delete<ConversationResponse>("/conversations/$id/pin/$messageId").conversation

    // ---- messages ----
    suspend fun messages(conversationId: String, limit: Int = 50, before: String? = null): MessagesPage {
        val query = buildString {
            append("?limit=$limit")
            if (before != null) append("&before=${before.encodeURLParameter()}")
        }
        val r: MessagesResponse = get("/conversations/$conversationId/messages$query")
        return MessagesPage(r.messages, r.hasMore, r.nextBefore)
    }
    suspend fun sendMessage(
        conversationId: String,
        clientId: String,
        content: String,
        type: String = "text",
        replyToId: String? = null,
        attachmentIds: List<String> = emptyList(),
        metadata: JsonObject? = null,
    ): Message = send<SendMessageBody, Message>(HttpMethod.Post, "/conversations/$conversationId/messages", SendMessageBody(clientId, content, type, replyToId, attachmentIds, metadata))
    suspend fun editMessage(messageId: String, content: String): Message = send(HttpMethod.Patch, "/messages/$messageId", EditMessageBody(content))
    suspend fun deleteMessage(messageId: String): SimpleResponse = delete("/messages/$messageId")
    suspend fun addReaction(messageId: String, emoji: String): SimpleResponse = send(HttpMethod.Post, "/messages/$messageId/reactions", ReactionBody(emoji))
    suspend fun removeReaction(messageId: String, emoji: String): SimpleResponse = delete("/messages/$messageId/reactions/${emoji.encodeURLParameter()}")
    suspend fun searchMessages(conversationId: String, query: String): List<Message> = get<MessagesResponse>("/conversations/$conversationId/messages/search?q=${query.encodeURLParameter()}").messages
    suspend fun forwardMessage(messageId: String, conversationIds: List<String>): List<Message> = send<ForwardBody, MessagesResponse>(HttpMethod.Post, "/messages/$messageId/forward", ForwardBody(conversationIds)).messages
    suspend fun createPoll(conversationId: String, question: String, options: List<String>, anonymous: Boolean): Message = send<CreatePollBody, Message>(HttpMethod.Post, "/conversations/$conversationId/polls", CreatePollBody(question, options, anonymous))
    suspend fun poll(messageId: String): Poll {
        val obj: JsonObject = get("/polls/$messageId")
        return convertJson.decodeFromJsonElement(Poll.serializer(), obj["poll"]!!)
    }
    suspend fun votePoll(messageId: String, optionIndex: Int): Poll {
        val obj: JsonObject = send(HttpMethod.Post, "/polls/$messageId/vote", VoteBody(optionIndex))
        return convertJson.decodeFromJsonElement(Poll.serializer(), obj["poll"]!!)
    }

    // ---- E2EE key directory (public keys only; private keys stay on the device) ----
    suspend fun registerE2eeDevice(deviceId: Int, body: E2eeRegisterBody): SimpleResponse =
        send(HttpMethod.Put, "/e2ee/devices/$deviceId", body)
    suspend fun e2eeDevices(): List<E2eeDeviceDto> = get<E2eeDevicesResponse>("/e2ee/devices").devices
    suspend fun addE2eePrekeys(deviceId: Int, keys: List<E2eeOneTimePrekey>): SimpleResponse =
        send(HttpMethod.Post, "/e2ee/devices/$deviceId/prekeys", E2eePrekeysBody(keys))
    suspend fun revokeE2eeDevice(deviceId: Int): SimpleResponse = delete("/e2ee/devices/$deviceId")
    suspend fun e2eeBundles(userId: String): E2eeBundlesResponse = get("/e2ee/users/$userId/bundles")
    suspend fun e2eeBackupGet(): E2eeBackupBody? = get<E2eeBackupResponse>("/e2ee/backup").backup
    suspend fun e2eeBackupPut(body: E2eeBackupBody): E2eeBackupBody? =
        send<E2eeBackupBody, E2eeBackupResponse>(HttpMethod.Put, "/e2ee/backup", body).backup
    suspend fun e2eeBackupDelete(): SimpleResponse = delete("/e2ee/backup")
    suspend fun e2eeCallKey(callId: String): E2eeCallKeyResponse = post("/calls/$callId/e2ee")
    suspend fun publishE2eeCallKey(callId: String, envelopes: List<E2eeDeviceEnvelope>): JsonObject =
        send(HttpMethod.Put, "/calls/$callId/e2ee", E2eeCallKeyBody(envelopes))

    // ---- files ----
    suspend fun uploadFile(bytes: ByteArray, fileName: String, contentType: String): UploadedFile {
        val text = uploadBytes("/files", bytes, fileName, contentType)
        return convertJson.decodeFromString(text)
    }

    private suspend fun uploadBytes(path: String, bytes: ByteArray, fileName: String, contentType: String): String {
        fun build(): MultiPartFormDataContent = MultiPartFormDataContent(formData {
            append("file", bytes, Headers.build {
                append(HttpHeaders.ContentType, contentType)
                append(HttpHeaders.ContentDisposition, "filename=\"${fileName.replace("\"", "_").take(200)}\"")
            })
        })
        suspend fun execute(): HttpResponse = http.post(apiUrl(path)) {
            accessToken?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(build())
        }
        var networkFailoverTried = false
        var response: HttpResponse = try {
            execute()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!networkFailoverTried && onNetworkFailure != null) {
                networkFailoverTried = true
                if (onNetworkFailure!!.invoke()) execute() else throw e
            } else throw e
        }
        if ((response.status.value == 502 || response.status.value == 503 || response.status.value == 504) &&
            !networkFailoverTried && onNetworkFailure != null
        ) {
            networkFailoverTried = true
            runCatching { response.bodyAsText() }
            if (onNetworkFailure!!.invoke()) response = execute()
        }
        if (response.status == HttpStatusCode.Unauthorized && refreshToken != null && refreshAccessToken()) {
            response = execute()
        }
        if (!response.status.isSuccess()) throw parseError(response)
        return response.bodyAsText()
    }

    // ---- notifications / devices ----
    suspend fun notifications(): NotificationsResponse = get("/notifications")
    suspend fun markNotificationRead(id: String): SimpleResponse = post("/notifications/$id/read")
    suspend fun markAllNotificationsRead(): SimpleResponse = post("/notifications/read-all")
    suspend fun deleteNotification(id: String): SimpleResponse = delete("/notifications/$id")
    suspend fun registerDevice(platform: String, deviceName: String? = null, pushToken: String? = null): SimpleResponse = send(HttpMethod.Post, "/devices", DeviceBody(platform, deviceName, pushToken))
    suspend fun devices(): List<DeviceInfo> = get<DevicesResponse>("/devices").devices
    suspend fun deleteDevice(id: String): SimpleResponse = delete("/devices/$id")

    // ---- calls ----
    /** In gateway mode LiveKit signaling is relayed through `/api/v1/gateway/{homeId}/livekit` on the selected node. */
    private fun relayedLivekitUrl(url: String): String {
        val homeId = gatewayHomeId ?: return url
        val wsBase = baseUrl.trimEnd('/').replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        return "$wsBase/api/v1/gateway/$homeId/livekit"
    }
    private fun relayCall(call: Call): Call = call.livekitUrl?.let { call.copy(livekitUrl = relayedLivekitUrl(it)) } ?: call
    private fun relayToken(token: CallToken): CallToken = token.copy(livekitUrl = relayedLivekitUrl(token.livekitUrl))
    suspend fun startCall(conversationId: String, kind: String): CallStartResponse {
        val r: CallStartResponse = send(HttpMethod.Post, "/conversations/$conversationId/calls", StartCallBody(kind))
        return r.copy(call = relayCall(r.call), token = relayToken(r.token))
    }
    suspend fun incomingCalls(): List<Call> = get<IncomingCallsResponse>("/calls/incoming").calls.map { relayCall(it) }
    suspend fun callHistory(conversationId: String): List<Call> = get<IncomingCallsResponse>("/calls/history?conversationId=$conversationId").calls.map { relayCall(it) }
    suspend fun callHistoryAll(): List<Call> = get<IncomingCallsResponse>("/calls/history").calls.map { relayCall(it) }
    suspend fun getCall(callId: String): Call {
        val obj: JsonObject = get("/calls/$callId")
        return relayCall(convertJson.decodeFromJsonElement(Call.serializer(), obj["call"]!!))
    }
    suspend fun acceptCall(callId: String): CallAcceptResponse {
        val r: CallAcceptResponse = post("/calls/$callId/accept")
        return r.copy(call = relayCall(r.call), token = relayToken(r.token))
    }
    suspend fun declineCall(callId: String): CallResponse = post("/calls/$callId/decline")
    suspend fun endCall(callId: String): CallResponse = post("/calls/$callId/end")
    suspend fun leaveCall(callId: String): CallResponse = post("/calls/$callId/leave")
    suspend fun callToken(callId: String): CallToken = relayToken(post("/calls/$callId/token"))

    // ---- achievements ----
    suspend fun achievements(): AchievementsResponse = get("/achievements/me")
    suspend fun achievementStats(): JsonObject = get("/achievements/stats")
    suspend fun achievementActivity(): JsonObject = post("/achievements/activity")
    suspend fun unlockAchievement(achievementId: String): JsonObject = send(HttpMethod.Post, "/achievements/unlock", UnlockBody(achievementId))
    suspend fun achievementProgress(achievementId: String, increment: Int = 1): JsonObject = send(HttpMethod.Post, "/achievements/progress", ProgressBody(achievementId, increment))

    // ---- admin ----
    suspend fun adminListUsers(): List<User> = get<UsersResponse>("/admin/users").users
    suspend fun adminSetRole(userId: String, role: String): User {
        val obj: JsonObject = send(HttpMethod.Patch, "/admin/users/$userId/role", UpdateRoleBody(role))
        return convertJson.decodeFromJsonElement(User.serializer(), obj["user"]!!)
    }
    suspend fun adminBan(userId: String, hours: Int? = null, reason: String? = null): User {
        val obj: JsonObject = send(HttpMethod.Post, "/admin/users/$userId/ban", BanBody(hours, reason))
        return convertJson.decodeFromJsonElement(User.serializer(), obj["user"]!!)
    }
    suspend fun adminUnban(userId: String): User {
        val obj: JsonObject = post<JsonObject>("/admin/users/$userId/unban")
        return convertJson.decodeFromJsonElement(User.serializer(), obj["user"]!!)
    }
    suspend fun adminMute(userId: String, hours: Int? = null): User {
        val obj: JsonObject = send(HttpMethod.Post, "/admin/users/$userId/mute", MuteUserBody(hours))
        return convertJson.decodeFromJsonElement(User.serializer(), obj["user"]!!)
    }
    suspend fun adminUnmute(userId: String): User {
        val obj: JsonObject = post<JsonObject>("/admin/users/$userId/unmute")
        return convertJson.decodeFromJsonElement(User.serializer(), obj["user"]!!)
    }
    suspend fun adminDeleteUser(userId: String): SimpleResponse = delete("/admin/users/$userId")
    suspend fun adminClearMessages(conversationId: String? = null): JsonObject = send(HttpMethod.Post, "/admin/maintenance/clear-messages", ClearBody(conversationId, true))

    suspend fun health(): HealthResponse = http.get(apiUrl("/health")).body()

    companion object {
        fun normalizeBaseUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            return when {
                trimmed.isBlank() -> "http://localhost:8080"
                trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                else -> "https://$trimmed"
            }
        }
    }
}

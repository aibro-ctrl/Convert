package chat.convert.backend.repo

import chat.convert.backend.api.UserDto
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import chat.convert.backend.db.uuidOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.util.UUID

class ServiceException(val status: Int, message: String, val code: String? = null) : RuntimeException(message)

data class Principal(val user: UserDto, val accessToken: String) {
    val id: UUID get() = UUID.fromString(user.id)
    val isAdmin: Boolean get() = user.role == "admin"
    val isModerator: Boolean get() = user.role == "moderator" || user.role == "admin"
    val isVip: Boolean get() = user.role == "vip"
    val canPin: Boolean get() = user.role in setOf("admin", "moderator", "vip")
    fun requireAdmin() { if (!isAdmin) throw ServiceException(403, "Требуются права администратора", "FORBIDDEN") }
    fun requireModerator() { if (!isModerator) throw ServiceException(403, "Требуются права модератора", "FORBIDDEN") }
}

class UsersRepository(
    private val db: Db,
    private val mediaResolver: (String?) -> String? = { it },
    private val superadminUsername: String? = null,
) {
    private fun isSuperAdmin(user: UserDto): Boolean =
        !superadminUsername.isNullOrBlank() && user.username.equals(superadminUsername, ignoreCase = true)

    /**
     * Enforces the environment-configured super-administrator role. The username lives only in the
     * deployment environment; the codebase contains no specific account name. Any attempt to demote
     * the account in the database is repaired on its next authenticated request.
     */
    fun enforceConfiguredSuperAdmin(user: UserDto): UserDto {
        if (!isSuperAdmin(user)) return user
        if (user.role != "admin") {
            db.tx { c -> c.exec("update profiles set role = 'admin', updated_at = now() where id = ? and deleted_at is null", UUID.fromString(user.id)) }
        }
        return if (user.role == "admin") user else user.copy(role = "admin")
    }

    private fun ResultSet.toUser(includeEmail: Boolean): UserDto {
        val lastSeen = instantOrNull("last_seen_at")
        val online = lastSeen != null && Duration.between(lastSeen, Instant.now()).seconds < 180
        return UserDto(
            id = uuid("id").toString(),
            email = if (includeEmail) strOrNull("email") else null,
            username = getString("username"),
            displayName = strOrNull("display_name"),
            avatarUrl = mediaResolver(strOrNull("avatar_url")),
            statusText = strOrNull("status_text"),
            role = getString("role"),
            status = if (online) "online" else "offline",
            lastSeenAt = lastSeen?.toString(),
            createdAt = instant("created_at").toString(),
            bannedUntil = instantOrNull("banned_until")?.toString(),
            mutedUntil = instantOrNull("muted_until")?.toString(),
            privacyLastSeen = getString("privacy_last_seen"),
            privacyReadReceipts = getBoolean("privacy_read_receipts"),
            privacyProfile = getString("privacy_profile"),
            settings = strOrNull("settings")?.let { runCatching { chat.convert.backend.db.appJson.parseToJsonElement(it) as? JsonObject }.getOrNull() },
            isBot = runCatching { getBoolean("is_bot") }.getOrDefault(false),
        )
    }

    private val userColumns = "id, email, username, display_name, avatar_url, status_text, role, last_seen_at, banned_until, muted_until, privacy_last_seen, privacy_read_receipts, privacy_profile, settings, created_at, is_bot"
    private val userColumnsPrefixed = userColumns.split(", ").joinToString(", ") { "p.$it" }

    fun findById(id: UUID, viewerId: UUID? = null, conn: Connection? = null): UserDto? {
        val loader: (Connection) -> UserDto? = { c ->
            c.queryOne("select $userColumns from profiles where id = ? and deleted_at is null", id) { it.toUser(includeEmail = viewerId == id) }
                ?.let { enrich(c, it, viewerId) }
        }
        return if (conn != null) loader(conn) else db.readOnly(loader)
    }

    fun findRawById(id: UUID, conn: Connection, includeEmail: Boolean = true): UserDto? =
        conn.queryOne("select $userColumns from profiles where id = ? and deleted_at is null", id) { it.toUser(includeEmail) }

    fun findByUsername(username: String): UserDto? = db.readOnly { c ->
        c.queryOne("select $userColumns from profiles where lower(username) = lower(?) and deleted_at is null", username) {
            it.toUser(includeEmail = false)
        }?.let { enrich(c, it, null) }
    }

    /** Resolves a username to the account email so sign-in can accept "email or username" without exposing emails to clients. */
    fun findEmailByUsername(conn: Connection, username: String): String? =
        conn.queryOne("select email from profiles where lower(username) = lower(?) and deleted_at is null", username) { it.getString("email") }

    /** Resolves either an email or a username to the local account email (used for cross-node account discovery). */
    fun findEmailByIdentifier(identifier: String): String? = db.readOnly { c ->
        val value = identifier.trim()
        if (value.isEmpty()) return@readOnly null
        if (value.contains('@')) {
            c.queryOne("select email from profiles where lower(email) = lower(?) and deleted_at is null limit 1", value) { it.getString("email") }
        } else {
            findEmailByUsername(c, value)
        }
    }

    /** Resolves an exact username or email to a local profile for signed federation account lookup. */
    fun findByLogin(identifier: String): UserDto? = db.readOnly { c ->
        val value = identifier.trim()
        if (value.isEmpty()) return@readOnly null
        val row = if (value.contains('@')) {
            c.queryOne("select $userColumns from profiles where lower(email) = lower(?) and deleted_at is null limit 1", value) { it.toUser(includeEmail = false) }
        } else {
            c.queryOne("select $userColumns from profiles where lower(username) = lower(?) and deleted_at is null limit 1", value) { it.toUser(includeEmail = false) }
        }
        row?.let { enrich(c, it, null) }
    }

    fun usernameExists(conn: Connection, username: String): Boolean =
        conn.queryOne("select 1 as x from profiles where lower(username) = lower(?)", username) { true } == true

    fun emailExists(conn: Connection, email: String): Boolean =
        conn.queryOne("select 1 as x from profiles where lower(email) = lower(?)", email) { true } == true

    private fun enrich(conn: Connection, user: UserDto, viewerId: UUID?): UserDto {
        if (viewerId == null) return user
        val id = UUID.fromString(user.id)
        val friends = conn.query("select friend_id from (select addressee_id as friend_id from friendships where requester_id = ? and status = 'accepted' union select requester_id from friendships where addressee_id = ? and status = 'accepted') f", id, id) { it.uuid("friend_id").toString() }
        val blocked = conn.query("select blocked_id from blocked_users where blocker_id = ?", id) { it.uuid("blocked_id").toString() }
        return user.copy(friendIds = friends, blockedUserIds = blocked)
    }

    fun touch(id: UUID) {
        db.tx { c -> c.exec("update profiles set last_seen_at = now() where id = ?", id) }
    }

    fun findOrCreateForAuth(conn: Connection, authId: UUID, email: String, preferredUsername: String?, displayName: String?, makeFirstAdmin: Boolean): UserDto {
        findRawById(authId, conn, includeEmail = true)?.let { return it }
        // Serialize first-user bootstrap so two concurrent registrations cannot both become admin.
        conn.queryOne("select pg_advisory_xact_lock(?) as x", 77123456L) { true }
        val count = conn.queryOne("select count(*) as c from profiles") { it.getLong("c") } ?: 0
        val base = sanitizeUsername(preferredUsername ?: email.substringBefore('@'))
        var username = base
        var suffix = 1
        while (usernameExists(conn, username)) {
            username = "${base.take(24)}_${suffix++}"
        }
        val role = if (count == 0L && makeFirstAdmin) "admin" else "user"
        conn.exec(
            "insert into profiles (id, email, username, display_name, role, last_seen_at) values (?, ?, ?, ?, ?, now()) on conflict (id) do nothing",
            authId, email, username, displayName ?: base, role,
        )
        return findRawById(authId, conn, includeEmail = true)!!
    }

    fun createProfile(conn: Connection, id: UUID, email: String, username: String, displayName: String?, role: String = "user"): UserDto {
        conn.exec(
            "insert into profiles (id, email, username, display_name, role, last_seen_at) values (?, lower(?), ?, ?, ?, now())",
            id, email, username, displayName ?: username, role,
        )
        return findRawById(id, conn, includeEmail = true)!!
    }

    fun search(query: String, viewerId: UUID): List<UserDto> = db.readOnly { c ->
        val pattern = "%${query.trim().replace("%", "\\%").replace("_", "\\_")}%"
        c.query(
            """select $userColumnsPrefixed from profiles p
               where p.deleted_at is null and (p.username ilike ? or coalesce(p.display_name, '') ilike ?)
                 and not exists (select 1 from blocked_users b where (b.blocker_id = ? and b.blocked_id = p.id) or (b.blocker_id = p.id and b.blocked_id = ?))
               order by (lower(p.username) = lower(?)) desc, p.username limit 30""",
            pattern, pattern, viewerId, viewerId, query.trim(),
        ) { it.toUser(false).let { u -> u.copy(email = null) } }
            .map { enrich(c, it, viewerId) }
    }

    fun updateProfile(userId: UUID, displayName: String?, statusText: String?, avatarUrl: String?, privacyLastSeen: String?, privacyReadReceipts: Boolean?, privacyProfile: String?, settings: JsonObject?): UserDto {
        privacyLastSeen?.let { if (it !in setOf("everyone", "contacts", "nobody")) throw ServiceException(400, "Недопустимое значение приватности") }
        privacyProfile?.let { if (it !in setOf("everyone", "contacts")) throw ServiceException(400, "Недопустимое значение приватности") }
        displayName?.let { if (it.length > 80) throw ServiceException(400, "Слишком длинное имя") }
        statusText?.let { if (it.length > 140) throw ServiceException(400, "Слишком длинный статус") }
        db.tx { c ->
            c.exec(
                """update profiles set
                    display_name = coalesce(?, display_name),
                    status_text = coalesce(?, status_text),
                    avatar_url = coalesce(?, avatar_url),
                    privacy_last_seen = coalesce(?, privacy_last_seen),
                    privacy_read_receipts = coalesce(?, privacy_read_receipts),
                    privacy_profile = coalesce(?, privacy_profile),
                    settings = coalesce(?, settings),
                    updated_at = now()
                   where id = ? and deleted_at is null""",
                displayName, statusText, avatarUrl, privacyLastSeen, privacyReadReceipts, privacyProfile, settings, userId,
            )
        }
        return findById(userId, userId) ?: throw ServiceException(404, "Пользователь не найден")
    }

    fun updateAvatar(userId: UUID, avatarUrl: String): UserDto {
        db.tx { c -> c.exec("update profiles set avatar_url = ?, updated_at = now() where id = ?", avatarUrl, userId) }
        return findById(userId, userId) ?: throw ServiceException(404, "Пользователь не найден")
    }

    fun setLastSeen(conn: Connection, userId: UUID, seenAt: Instant = Instant.now()) {
        conn.exec("update profiles set last_seen_at = ? where id = ?", seenAt, userId)
    }

    fun friends(userId: UUID): List<UserDto> = db.readOnly { c ->
        c.query(
            """select $userColumnsPrefixed from profiles p where p.deleted_at is null and p.id in (
                 select addressee_id from friendships where requester_id = ? and status = 'accepted'
                 union select requester_id from friendships where addressee_id = ? and status = 'accepted'
               ) order by coalesce(p.display_name, p.username)""",
            userId, userId,
        ) { it.toUser(false) }.map { enrich(c, it, userId) }
    }

    fun incomingRequests(userId: UUID): List<UserDto> = db.readOnly { c ->
        c.query(
            """select $userColumnsPrefixed from profiles p join friendships f on f.requester_id = p.id
               where f.addressee_id = ? and f.status = 'pending' and p.deleted_at is null order by f.created_at desc""",
            userId,
        ) { it.toUser(false) }
    }

    fun outgoingRequest(userId: UUID, targetId: UUID): Boolean = db.readOnly { c ->
        c.queryOne("select 1 as x from friendships where requester_id = ? and addressee_id = ? and status = 'pending'", userId, targetId) { true } == true
    }

    fun sendFriendRequest(fromId: UUID, toId: UUID): String {
        if (fromId == toId) throw ServiceException(400, "Нельзя добавить себя в друзья")
        return db.tx { c ->
            if (findRawById(toId, c) == null) throw ServiceException(404, "Пользователь не найден")
            if (isBlocked(c, fromId, toId)) throw ServiceException(403, "Пользователь недоступен")
            val existing = c.queryOne("select requester_id, addressee_id, status from friendships where (requester_id = ? and addressee_id = ?) or (requester_id = ? and addressee_id = ?)", fromId, toId, toId, fromId) {
                Triple(it.uuid("requester_id"), it.uuid("addressee_id"), it.getString("status"))
            }
            if (existing != null) {
                if (existing.third == "accepted") throw ServiceException(409, "Вы уже друзья")
                if (existing.first == toId) {
                    c.exec("update friendships set status = 'accepted', updated_at = now() where requester_id = ? and addressee_id = ?", toId, fromId)
                    notify(c, toId, "friend_accepted", fromId, null, null)
                    return@tx "$toId:$fromId"
                }
                return@tx "$fromId:$toId"
            }
            c.exec("insert into friendships (requester_id, addressee_id, status) values (?, ?, 'pending')", fromId, toId)
            notify(c, toId, "friend_request", fromId, null, null, buildJsonObject { put("requestKey", "$fromId:$toId") })
            "$fromId:$toId"
        }
    }

    fun acceptFriendRequest(userId: UUID, requesterId: UUID): Boolean = db.tx { c ->
        val updated = c.exec("update friendships set status = 'accepted', updated_at = now() where requester_id = ? and addressee_id = ? and status = 'pending'", requesterId, userId)
        if (updated == 0) throw ServiceException(404, "Заявка не найдена")
        c.exec("update notifications set read_at = now(), deleted_at = now() where user_id = ? and type = 'friend_request' and actor_id = ? and deleted_at is null", userId, requesterId)
        notify(c, requesterId, "friend_accepted", userId, null, null)
        true
    }

    fun rejectFriendRequest(userId: UUID, requesterId: UUID): Boolean = db.tx { c ->
        val deleted = c.exec("delete from friendships where requester_id = ? and addressee_id = ? and status = 'pending'", requesterId, userId)
        if (deleted == 0) throw ServiceException(404, "Заявка не найдена")
        c.exec("update notifications set read_at = now(), deleted_at = now() where user_id = ? and type = 'friend_request' and actor_id = ? and deleted_at is null", userId, requesterId)
        true
    }

    fun removeFriend(userId: UUID, friendId: UUID) {
        db.tx { c ->
            c.exec("delete from friendships where ((requester_id = ? and addressee_id = ?) or (requester_id = ? and addressee_id = ?)) and status = 'accepted'", userId, friendId, friendId, userId)
        }
    }

    fun block(userId: UUID, targetId: UUID) {
        if (userId == targetId) throw ServiceException(400, "Нельзя заблокировать себя")
        db.tx { c ->
            if (findRawById(targetId, c) == null) throw ServiceException(404, "Пользователь не найден")
            c.exec("insert into blocked_users (blocker_id, blocked_id) values (?, ?) on conflict do nothing", userId, targetId)
            c.exec("delete from friendships where (requester_id = ? and addressee_id = ?) or (requester_id = ? and addressee_id = ?)", userId, targetId, targetId, userId)
            c.exec("delete from friendships where (requester_id = ? and addressee_id = ?) or (requester_id = ? and addressee_id = ?)", targetId, userId, userId, targetId)
        }
    }

    fun unblock(userId: UUID, targetId: UUID) {
        db.tx { c -> c.exec("delete from blocked_users where blocker_id = ? and blocked_id = ?", userId, targetId) }
    }

    fun blockedUsers(userId: UUID): List<UserDto> = db.readOnly { c ->
        c.query("select $userColumnsPrefixed from profiles p join blocked_users b on b.blocked_id = p.id where b.blocker_id = ?", userId) { it.toUser(false) }
    }

    fun isBlocked(conn: Connection, a: UUID, b: UUID): Boolean =
        conn.queryOne("select 1 as x from blocked_users where (blocker_id = ? and blocked_id = ?) or (blocker_id = ? and blocked_id = ?)", a, b, b, a) { true } == true

    fun isBlocked(a: UUID, b: UUID): Boolean = db.readOnly { isBlocked(it, a, b) }

    // ---- moderation ----
    fun setRole(actor: Principal, targetId: UUID, role: String) {
        if (role !in setOf("user", "vip", "moderator", "admin")) throw ServiceException(400, "Недопустимая роль")
        db.tx { c ->
            actor.requireAdmin()
            if (actor.id == targetId) throw ServiceException(400, "Нельзя изменить собственную роль")
            val target = findRawById(targetId, c) ?: throw ServiceException(404, "Пользователь не найден")
            if (isSuperAdmin(target)) throw ServiceException(409, "Роль суперадминистратора нельзя изменить", "SUPERADMIN_PROTECTED")
            if (target.role == "admin" && role != "admin") {
                val admins = c.queryOne("select count(*) as c from profiles where role = 'admin' and deleted_at is null") { it.getLong("c") } ?: 0
                if (admins <= 1) throw ServiceException(409, "Нельзя снять роль с последнего администратора")
            }
            c.exec("update profiles set role = ?, updated_at = now() where id = ?", role, targetId)
        }
    }

    private fun checkHierarchy(actor: Principal, target: UserDto) {
        if (actor.id == UUID.fromString(target.id)) throw ServiceException(400, "Нельзя применить действие к себе")
        if (isSuperAdmin(target)) throw ServiceException(403, "Нельзя модерировать суперадминистратора", "SUPERADMIN_PROTECTED")
        if (target.role == "admin" && !isSuperAdmin(actor.user)) throw ServiceException(403, "Нельзя модерировать администратора")
        if (!actor.isAdmin && target.role in setOf("moderator", "vip")) throw ServiceException(403, "Недостаточно прав для этого пользователя")
    }

    fun ban(actor: Principal, targetId: UUID, hours: Int?, reason: String?): UserDto {
        actor.requireModerator()
        val until = if (hours == null) Instant.parse("9999-12-31T23:59:59Z") else Instant.now().plusSeconds(hours.coerceIn(1, 8760) * 3600L)
        db.tx { c ->
            val target = findRawById(targetId, c) ?: throw ServiceException(404, "Пользователь не найден")
            checkHierarchy(actor, target)
            c.exec("update profiles set banned_until = ?, ban_reason = ?, updated_at = now() where id = ?", until, reason?.take(300), targetId)
        }
        return findById(targetId, actor.id)!!
    }

    fun unban(actor: Principal, targetId: UUID): UserDto {
        actor.requireModerator()
        db.tx { c ->
            findRawById(targetId, c) ?: throw ServiceException(404, "Пользователь не найден")
            c.exec("update profiles set banned_until = null, ban_reason = null, updated_at = now() where id = ?", targetId)
        }
        return findById(targetId, actor.id)!!
    }

    fun mute(actor: Principal, targetId: UUID, hours: Int?): UserDto {
        actor.requireModerator()
        val until = Instant.now().plusSeconds((hours ?: 24).coerceIn(1, 720) * 3600L)
        db.tx { c ->
            val target = findRawById(targetId, c) ?: throw ServiceException(404, "Пользователь не найден")
            checkHierarchy(actor, target)
            c.exec("update profiles set muted_until = ?, updated_at = now() where id = ?", until, targetId)
        }
        return findById(targetId, actor.id)!!
    }

    fun unmute(actor: Principal, targetId: UUID): UserDto {
        actor.requireModerator()
        db.tx { c ->
            findRawById(targetId, c) ?: throw ServiceException(404, "Пользователь не найден")
            c.exec("update profiles set muted_until = null, updated_at = now() where id = ?", targetId)
        }
        return findById(targetId, actor.id)!!
    }

    fun adminList(): List<UserDto> = db.readOnly { c ->
        c.query("select $userColumns from profiles order by created_at limit 500") { it.toUser(true) }
    }

    fun deleteProfile(targetId: UUID, actorId: UUID) {
        if (targetId == actorId) throw ServiceException(400, "Нельзя удалить собственный аккаунт через этот endpoint")
        db.tx { c ->
            val target = findRawById(targetId, c) ?: throw ServiceException(404, "Пользователь не найден")
            if (isSuperAdmin(target)) throw ServiceException(403, "Нельзя удалить суперадминистратора", "SUPERADMIN_PROTECTED")
            if (target.role == "admin") {
                val admins = c.queryOne("select count(*) as c from profiles where role = 'admin' and deleted_at is null") { it.getLong("c") } ?: 0
                if (admins <= 1) throw ServiceException(409, "Нельзя удалить последнего администратора")
            }
            c.exec("update profiles set deleted_at = now(), username = username || '_deleted_' || substr(id::text, 1, 8), email = email || '.deleted.' || substr(id::text, 1, 8), updated_at = now() where id = ?", targetId)
        }
    }

    fun hardDeleteProfile(targetId: UUID) {
        db.tx { c -> c.exec("delete from profiles where id = ?", targetId) }
    }

    fun isBanned(conn: Connection, userId: UUID): Boolean {
        val until = conn.queryOne("select banned_until from profiles where id = ?", userId) { it.instantOrNull("banned_until") } ?: return false
        return until.isAfter(Instant.now())
    }

    fun isMuted(conn: Connection, userId: UUID): Boolean {
        val until = conn.queryOne("select muted_until from profiles where id = ?", userId) { it.instantOrNull("muted_until") } ?: return false
        return until.isAfter(Instant.now())
    }

    fun updateEmail(userId: UUID, email: String) {
        db.tx { c ->
            if (c.queryOne("select 1 as x from profiles where lower(email) = lower(?) and id <> ?", email, userId) { true } == true) throw ServiceException(409, "Email уже используется")
            c.exec("update profiles set email = lower(?), updated_at = now() where id = ?", email, userId)
        }
    }

    companion object {
        fun sanitizeUsername(raw: String): String {
            val cleaned = raw.trim().lowercase().replace(Regex("[^a-z0-9_.-]"), "_").trim('_', '.', '-').take(32)
            return cleaned.ifBlank { "user" }
        }
    }

    private fun notify(
        conn: Connection,
        userId: UUID,
        type: String,
        actorId: UUID?,
        conversationId: UUID?,
        messageId: UUID?,
        actionData: JsonObject = JsonObject(emptyMap()),
        content: String? = null,
    ) {
        conn.exec(
            "insert into notifications (user_id, type, actor_id, conversation_id, message_id, content, action_data) values (?, ?, ?, ?, ?, ?, ?)",
            userId, type, actorId, conversationId, messageId, content, actionData,
        )
    }
}

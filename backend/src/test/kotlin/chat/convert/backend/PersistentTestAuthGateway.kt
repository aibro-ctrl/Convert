package chat.convert.backend

import chat.convert.backend.auth.AuthException
import chat.convert.backend.auth.AuthGateway
import chat.convert.backend.auth.AuthSession
import chat.convert.backend.auth.AuthUser
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.queryOne
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * Test-host auth gateway backed by the local PostgreSQL table `local_test_auth_users`.
 * Passwords live only in this test database (never in production); tokens are in-memory so a
 * service restart requires signing in again, while accounts survive.
 */
class PersistentTestAuthGateway(
    private val db: Db,
    seedUsers: String = "",
    bootstrap: Boolean = true,
) : AuthGateway {
    private val log = LoggerFactory.getLogger("TestAuth")

    init {
        if (bootstrap) db.tx { c ->
            c.exec("""create table if not exists local_test_auth_users (
                id uuid primary key, email text not null unique, password text not null,
                created_at timestamptz not null default now())""")
            c.exec("""create table if not exists local_test_auth_sessions (
                access_token text primary key,
                refresh_token text not null unique,
                user_id uuid not null references local_test_auth_users(id) on delete cascade,
                expires_at timestamptz not null,
                created_at timestamptz not null default now())""")
            c.exec("""create table if not exists local_test_password_resets (
                token text primary key,
                user_id uuid not null references local_test_auth_users(id) on delete cascade,
                expires_at timestamptz not null,
                used boolean not null default false,
                created_at timestamptz not null default now())""")
        }
        if (seedUsers.isNotBlank()) seedFromEnv(seedUsers)
    }

    private fun seedFromEnv(raw: String) {
        for (entry in raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val parts = entry.split(':')
            if (parts.size < 3) continue
            val email = parts[0].trim().lowercase()
            val username = parts[1].trim().lowercase()
            val password = parts.subList(2, parts.size).joinToString(":")
            runCatching {
                db.tx { c ->
                    // Never overwrite an existing account or its changed password.
                    val existingAuth = c.queryOne("select id from local_test_auth_users where lower(email) = lower(?)", email) { it.getObject("id") as UUID }
                    if (existingAuth != null) return@tx
                    val profileId = c.queryOne("select id from profiles where lower(username) = lower(?) and deleted_at is null", username) { it.getObject("id") as UUID }
                        ?: c.queryOne("select id from profiles where lower(email) = lower(?) and deleted_at is null", email) { it.getObject("id") as UUID }
                        ?: run {
                            val newId = UUID.randomUUID()
                            c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", newId, email)
                            val count = c.queryOne("select count(*) as c from profiles where deleted_at is null") { it.getLong("c") } ?: 0L
                            val role = if (count == 0L) "admin" else "admin"
                            c.exec(
                                "insert into profiles (id, email, username, display_name, role, last_seen_at) values (?, ?, ?, ?, ?, now())",
                                newId, email, username, username, role,
                            )
                            newId
                        }
                    c.exec("insert into local_test_auth_users (id, email, password) values (?, ?, ?)", profileId, email, password)
                    c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", profileId, email)
                }
            }.onFailure { log.warn("Seed user {} failed: {}", username, it.message) }
        }
    }

    private fun createSession(user: AuthUser): AuthSession {
        // Sessions are persisted in PostgreSQL so backend redeploys/restarts keep users signed in.
        db.tx { c -> c.exec("delete from local_test_auth_sessions where expires_at < now()") }
        val access = "access-${UUID.randomUUID()}"
        val refresh = "refresh-${UUID.randomUUID()}"
        db.tx { c ->
            c.exec(
                "insert into local_test_auth_sessions (access_token, refresh_token, user_id, expires_at) values (?, ?, ?, now() + interval '30 days')",
                access, refresh, user.id,
            )
        }
        return AuthSession(user, access, refresh, 30L * 24 * 3600)
    }

    override suspend fun signUp(email: String, password: String, metadata: JsonObject): AuthSession {
        val normalized = email.trim().lowercase()
        val exists = db.readOnly { c -> c.queryOne("select 1 as x from local_test_auth_users where lower(email) = ?", normalized) { true } } == true
        if (exists) throw AuthException(422, "User already registered")
        val id = UUID.randomUUID()
        db.tx { c ->
            c.exec("insert into local_test_auth_users (id, email, password) values (?, ?, ?)", id, normalized, password)
            c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", id, normalized)
        }
        return createSession(AuthUser(id, normalized, emailConfirmed = true, metadata = metadata))
    }

    override suspend fun signIn(email: String, password: String): AuthSession {
        val normalized = email.trim().lowercase()
        val row = db.readOnly { c ->
            c.queryOne("select id, email from local_test_auth_users where lower(email) = ? and password = ?", normalized, password) {
                AuthUser(it.getObject("id") as UUID, it.getString("email"), true)
            }
        } ?: throw AuthException(400, "Invalid login credentials")
        return createSession(row)
    }

    override suspend fun refresh(refreshToken: String): AuthSession {
        val user = db.tx { c ->
            val row = c.queryOne(
                """select u.id, u.email from local_test_auth_sessions s
                   join local_test_auth_users u on u.id = s.user_id
                   where s.refresh_token = ? and s.expires_at > now()""",
                refreshToken,
            ) { AuthUser(it.getObject("id") as UUID, it.getString("email"), true) }
                ?: throw AuthException(401, "Invalid refresh token")
            c.exec("delete from local_test_auth_sessions where refresh_token = ?", refreshToken)
            row
        }
        return createSession(user)
    }

    override suspend fun getUser(accessToken: String): AuthUser? = db.readOnly { c ->
        c.queryOne(
            """select u.id, u.email from local_test_auth_sessions s
               join local_test_auth_users u on u.id = s.user_id
               where s.access_token = ? and s.expires_at > now()""",
            accessToken,
        ) { AuthUser(it.getObject("id") as UUID, it.getString("email"), true) }
    }

    override suspend fun signOut(accessToken: String) {
        db.tx { c -> c.exec("delete from local_test_auth_sessions where access_token = ?", accessToken) }
    }

    override suspend fun recover(email: String, redirectTo: String) {
        val normalized = email.trim().lowercase()
        val userId = db.readOnly { c ->
            c.queryOne("select id from local_test_auth_users where lower(email) = ?", normalized) { it.getObject("id") as UUID }
        } ?: return
        val token = "reset-" + UUID.randomUUID()
        db.tx { c ->
            c.exec("delete from local_test_password_resets where user_id = ? or expires_at < now()", userId)
            c.exec(
                "insert into local_test_password_resets (token, user_id, expires_at) values (?, ?, now() + interval '15 minutes')",
                token, userId,
            )
        }
        // No SMTP is configured on the lightweight test node, so the one-time reset link is written
        // to the service journal for the administrator; production uses Supabase/GoTrue email delivery.
        log.info("Password recovery link for {}: {}/reset-password?token={}", normalized, redirectTo.trimEnd('/'), token)
    }

    override suspend fun createSessionForUser(userId: UUID): AuthSession {
        val row = db.readOnly { c ->
            c.queryOne("select id, email from local_test_auth_users where id = ?", userId) {
                AuthUser(it.getObject("id") as UUID, it.getString("email"), true)
            }
        } ?: throw AuthException(404, "Пользователь не найден")
        return createSession(row)
    }

    override suspend fun updatePassword(accessToken: String, newPassword: String) {
        val sessionUser = getUser(accessToken)
        if (sessionUser != null) {
            db.tx { c ->
                c.exec("update local_test_auth_users set password = ? where id = ?", newPassword, sessionUser.id)
                c.exec("delete from local_test_auth_sessions where user_id = ? and access_token <> ?", sessionUser.id, accessToken)
            }
            return
        }
        // Password reset link token (one-time, 15 minute TTL).
        val resetUserId = db.tx { c ->
            val userId = c.queryOne(
                "select user_id from local_test_password_resets where token = ? and used = false and expires_at > now()",
                accessToken,
            ) { it.getObject("user_id") as UUID } ?: throw AuthException(401, "Invalid token")
            c.exec("update local_test_password_resets set used = true where token = ?", accessToken)
            c.exec("update local_test_auth_users set password = ? where id = ?", newPassword, userId)
            c.exec("delete from local_test_auth_sessions where user_id = ?", userId)
            userId
        }
    }

    override suspend fun adminUpdateUser(userId: UUID, email: String?, password: String?, metadata: JsonObject?) {
        db.tx { c ->
            c.exec("update local_test_auth_users set email = coalesce(?, email), password = coalesce(?, password) where id = ?", email?.lowercase(), password, userId)
        }
    }

    override suspend fun adminDeleteUser(userId: UUID) {
        db.tx { c ->
            c.exec("delete from local_test_auth_users where id = ?", userId)
            c.exec("delete from auth.users where id = ?", userId)
        }
    }

    override suspend fun adminGetUser(userId: UUID): AuthUser? = db.readOnly { c ->
        c.queryOne("select id, email from local_test_auth_users where id = ?", userId) {
            AuthUser(it.getObject("id") as UUID, it.getString("email"), true)
        }
    }
}

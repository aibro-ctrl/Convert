package chat.convert.backend

import chat.convert.backend.auth.AuthException
import chat.convert.backend.auth.AuthGateway
import chat.convert.backend.auth.AuthSession
import chat.convert.backend.auth.AuthUser
import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.db.queryOne
import kotlinx.serialization.json.JsonObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Test-host auth gateway backed by the local PostgreSQL table `local_test_auth_users`.
 * Passwords live only in this test database (never in production); tokens are in-memory so a
 * service restart requires signing in again, while accounts survive.
 */
class PersistentTestAuthGateway(private val db: Db, seedUsers: String = "") : AuthGateway {
    private val accessTokens = ConcurrentHashMap<String, AuthUser>()
    private val refreshTokens = ConcurrentHashMap<String, AuthUser>()

    init {
        db.tx { c ->
            c.exec("""create table if not exists local_test_auth_users (
                id uuid primary key, email text not null unique, password text not null,
                created_at timestamptz not null default now())""")
        }
        seedFromEnv(seedUsers)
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
                    val existing = c.queryOne("select id from local_test_auth_users where lower(email) = ?", email) { it.getObject("id") as UUID }
                    if (existing != null) return@tx
                    val profileId = c.queryOne("select id from profiles where lower(username) = ? and deleted_at is null", username) { it.getObject("id") as UUID } ?: return@tx
                    c.exec("insert into local_test_auth_users (id, email, password) values (?, ?, ?)", profileId, email, password)
                    c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", profileId, email)
                }
            }
        }
    }

    private fun session(user: AuthUser): AuthSession {
        val access = "access-${UUID.randomUUID()}"
        val refresh = "refresh-${UUID.randomUUID()}"
        accessTokens[access] = user
        refreshTokens[refresh] = user
        return AuthSession(user, access, refresh, 3600)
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
        return session(AuthUser(id, normalized, emailConfirmed = true, metadata = metadata))
    }

    override suspend fun signIn(email: String, password: String): AuthSession {
        val normalized = email.trim().lowercase()
        val row = db.readOnly { c ->
            c.queryOne("select id, email from local_test_auth_users where lower(email) = ? and password = ?", normalized, password) {
                AuthUser(it.getObject("id") as UUID, it.getString("email"), true)
            }
        } ?: throw AuthException(400, "Invalid login credentials")
        return session(row)
    }

    override suspend fun refresh(refreshToken: String): AuthSession {
        val user = refreshTokens[refreshToken] ?: throw AuthException(401, "Invalid refresh token")
        return session(user)
    }

    override suspend fun getUser(accessToken: String): AuthUser? = accessTokens[accessToken]

    override suspend fun signOut(accessToken: String) { accessTokens.remove(accessToken) }

    override suspend fun recover(email: String, redirectTo: String) {}

    override suspend fun updatePassword(accessToken: String, newPassword: String) {
        val user = accessTokens[accessToken] ?: throw AuthException(401, "Invalid token")
        db.tx { c -> c.exec("update local_test_auth_users set password = ? where id = ?", newPassword, user.id) }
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

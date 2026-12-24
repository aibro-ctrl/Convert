package chat.convert.backend

import chat.convert.backend.db.Db
import chat.convert.backend.db.exec
import chat.convert.backend.storage.LocalFileStorage
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.nio.file.Files

/**
 * Local development backend: embedded PostgreSQL + in-memory fake GoTrue.
 * Not for production. Run with: ./gradlew :backend:devServer
 * Listens on 0.0.0.0:8080 so a physical phone on the same LAN can connect.
 */
object DevServer {
    @JvmStatic
    fun main(args: Array<String>) {
        val port = (System.getenv("DEV_SERVER_PORT") ?: "8080").toInt()
        val bindHost = System.getenv("DEV_SERVER_HOST")?.takeIf { it.isNotBlank() } ?: "0.0.0.0"
        val persistentDataDir = System.getenv("DEV_DATA_DIR")?.takeIf { it.isNotBlank() }
        // External PostgreSQL mode keeps the database alive across backend slot restarts (zero-downtime deploys).
        val replicaMode = System.getenv("MESH_REPLICA_MODE")?.lowercase() in setOf("1", "true", "yes")
        val externalJdbcUrl = System.getenv("DEV_PG_JDBC_URL")?.takeIf { it.isNotBlank() }
        val postgres: EmbeddedPostgres?
        val jdbcUrl: String
        val dbUser: String
        val dbPassword: String
        if (externalJdbcUrl != null) {
            postgres = null
            jdbcUrl = externalJdbcUrl
            dbUser = System.getenv("DEV_PG_USER") ?: "postgres"
            dbPassword = System.getenv("DEV_PG_PASSWORD") ?: ""
        } else {
            val postgresBuilder = EmbeddedPostgres.builder()
                .setServerConfig("shared_buffers", System.getenv("DEV_PG_SHARED_BUFFERS") ?: "32MB")
                .setServerConfig("max_connections", "40")
                .setServerConfig("work_mem", "2MB")
                .setServerConfig("maintenance_work_mem", "16MB")
            if (persistentDataDir != null) {
                val dir = java.nio.file.Paths.get(persistentDataDir).toAbsolutePath()
                Files.createDirectories(dir)
                postgresBuilder.setDataDirectory(dir.toFile()).setCleanDataDirectory(false)
            }
            val started = postgresBuilder.start()
            postgres = started
            jdbcUrl = started.getJdbcUrl("postgres", "postgres")
            dbUser = "postgres"
            dbPassword = ""
        }
        if (!replicaMode) {
            val bootstrapConnection = if (postgres != null) postgres.postgresDatabase.connection else java.sql.DriverManager.getConnection(jdbcUrl, dbUser, dbPassword)
            bootstrapConnection.use { c ->
                c.createStatement().use { st ->
                    st.execute("do \$\$ begin if not exists (select 1 from pg_roles where rolname = 'anon') then create role anon nologin; end if; end \$\$")
                    st.execute("do \$\$ begin if not exists (select 1 from pg_roles where rolname = 'authenticated') then create role authenticated nologin; end if; end \$\$")
                    st.execute("create schema if not exists auth")
                    st.execute("create table if not exists auth.users (id uuid primary key, email text, created_at timestamptz default now())")
                    st.execute("""create or replace function auth.uid() returns uuid language sql stable as $$ select nullif(current_setting('request.jwt.claim.sub', true), '')::uuid $$""")
                }
            }
        }
        val uploadDir = System.getenv("DEV_UPLOAD_DIR")?.takeIf { it.isNotBlank() }?.let {
            java.nio.file.Paths.get(it).toAbsolutePath().also { path -> Files.createDirectories(path) }
        } ?: if (persistentDataDir != null) {
            java.nio.file.Paths.get(persistentDataDir).toAbsolutePath().resolveSibling("uploads").also { Files.createDirectories(it) }
        } else Files.createTempDirectory("convert-dev-uploads")
        val advertisedBase = System.getenv("DEV_PUBLIC_URL") ?: chat.convert.backend.LanDiscovery.localBaseUrl(port, "")
        val config = AppConfig(
            port = port,
            databaseUrl = jdbcUrl,
            databaseUser = dbUser,
            databasePassword = dbPassword,
            supabaseUrl = "http://localhost:8000",
            supabaseAnonKey = "dev-anon",
            supabaseServiceKey = "dev-service",
            publicUrl = advertisedBase,
            storageMode = "local",
            localStorageDir = uploadDir,
            livekitUrl = System.getenv("LIVEKIT_URL") ?: "ws://localhost:7880",
            livekitApiKey = System.getenv("LIVEKIT_API_KEY") ?: "devkey",
            livekitApiSecret = System.getenv("LIVEKIT_API_SECRET") ?: "dev-secret-change-me-at-least-32-characters",
            corsOrigins = (System.getenv("CORS_ORIGINS") ?: "http://localhost:3000,http://localhost:5173").split(',').map { it.trim() }.filter { it.isNotEmpty() },
            migrateOnStart = !replicaMode,
            webStaticDir = System.getenv("WEB_STATIC_DIR") ?: "",
            registerPowDifficulty = (System.getenv("REGISTER_POW_DIFFICULTY") ?: "4").toIntOrNull()?.coerceIn(0, 6) ?: 4,
            meshReplicaMode = replicaMode,
            meshFailoverTargets = (System.getenv("MESH_FAILOVER_TARGETS") ?: "").split(',')
                .mapNotNull { raw ->
                    val idx = raw.indexOf('=')
                    if (idx <= 0) null else raw.substring(0, idx).trim() to raw.substring(idx + 1).trim().trimEnd('/')
                }
                .filter { it.first.isNotEmpty() && (it.second.startsWith("http://") || it.second.startsWith("https://")) }
                .toMap(),
            meshAllowlist = (System.getenv("MESH_ALLOWLIST") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            meshTrustAnchors = (System.getenv("MESH_TRUST_ANCHORS") ?: "").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
            meshPublicDiscovery = System.getenv("MESH_PUBLIC_DISCOVERY")?.lowercase() !in setOf("0", "false", "no"),
            meshCapabilities = (System.getenv("MESH_CAPABILITIES") ?: "messaging,media,storage,federation,relay").split(',').map { it.trim() }.filter { it.isNotEmpty() },
            meshServices = (System.getenv("MESH_SERVICES") ?: "api,auth,realtime,storage,media,federation").split(',').map { it.trim() }.filter { it.isNotEmpty() },
            meshName = System.getenv("MESH_NAME") ?: "Convert Dev Node",
            meshRegion = System.getenv("MESH_REGION") ?: "local",
            meshBaseUrl = System.getenv("MESH_BASE_URL") ?: "",
            meshBootstrapUrls = (System.getenv("MESH_BOOTSTRAP_URLS") ?: "").split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() },
            meshIdentityFile = java.nio.file.Paths.get(System.getenv("MESH_IDENTITY_FILE") ?: "var/mesh/node-identity.json").toAbsolutePath(),
        )
        val db = Db.connect(config)
        val auth: chat.convert.backend.auth.AuthGateway = if (System.getenv("DEV_PERSIST_AUTH")?.lowercase() in setOf("1", "true", "yes")) {
            PersistentTestAuthGateway(db, if (replicaMode) "" else (System.getenv("DEV_SEED_USERS") ?: ""), bootstrap = !replicaMode)
        } else {
            val fakeAuth = FakeAuthGateway()
            fakeAuth.onUserCreated = { id, email ->
                db.tx { c -> c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do update set email = excluded.email", id, email) }
            }
            fakeAuth.onUserDeleted = { id -> db.tx { c -> c.exec("delete from auth.users where id = ?", id) } }
            fakeAuth
        }
        val app = ConvertApp(config, db, auth, LocalFileStorage(uploadDir))
        val discovery = chat.convert.backend.LanDiscovery.start(
            port, advertisedBase, config.meshName, app.mesh?.identity?.serverId ?: "dev-node",
        )
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { discovery?.close() }
            runCatching { db.close() }
            runCatching { postgres?.close() }
        })
        println("Convert dev backend listening on http://$bindHost:$port (PostgreSQL: ${if (postgres == null) "external" else "embedded"}, auth: ${if (System.getenv("DEV_PERSIST_AUTH")?.lowercase() in setOf("1", "true", "yes")) "persistent" else "fake"}, local uploads: $uploadDir)")
        embeddedServer(Netty, port = port, host = bindHost) { module(app) }.start(wait = true)
    }
}

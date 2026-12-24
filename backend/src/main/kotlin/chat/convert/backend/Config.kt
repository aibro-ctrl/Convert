package chat.convert.backend

import java.nio.file.Path
import java.nio.file.Paths

data class AppConfig(
    val port: Int = 8080,
    val databaseUrl: String = "jdbc:postgresql://localhost:5432/postgres",
    val databaseUser: String = "postgres",
    val databasePassword: String = "postgres",
    val supabaseUrl: String = "http://localhost:8000",
    val supabaseAnonKey: String = "",
    val supabaseServiceKey: String = "",
    val publicUrl: String = "http://localhost:8080",
    val storageMode: String = "local", // "supabase" in production, "local" for development
    val storageBucket: String = "convert-media",
    val localStorageDir: Path = Paths.get("var/uploads").toAbsolutePath(),
    val livekitUrl: String = "ws://localhost:7880",
    val livekitApiKey: String = "devkey",
    val livekitApiSecret: String = "devsecret-change-me-at-least-32-characters",
    val corsOrigins: List<String> = listOf("http://localhost:3000", "http://localhost:5173"),
    val maxUploadBytes: Long = 50L * 1024 * 1024,
    val firstUserAdmin: Boolean = true,
    /** Proof-of-work difficulty (leading zero hex digits) required by /auth/register. 0 disables it in tests. */
    val registerPowDifficulty: Int = 4,
    val adminEmails: Set<String> = emptySet(),
    val migrateOnStart: Boolean = true,
    /** Optional directory with the built Web SPA (index.html + assets) served from the root URL. */
    val webStaticDir: String = "",
    // ---- Convert Mesh (Stage 1: node identity, directory, health, routing metadata) ----
    val meshEnabled: Boolean = true,
    val meshServerId: String? = null,
    val meshName: String = "Convert Node",
    val meshRegion: String = "default",
    val meshBaseUrl: String = "",
    val meshBootstrapUrls: List<String> = emptyList(),
    val meshIdentityFile: Path = Paths.get("var/mesh/node-identity.json").toAbsolutePath(),
    val meshPublicDiscovery: Boolean = true,
    val meshMaintenance: Boolean = false,
    val meshMaxConnections: Int = 200,
    val meshCapabilities: List<String> = listOf("messaging", "media", "storage", "federation", "relay"),
    val meshServices: List<String> = listOf("api", "auth", "realtime", "storage", "media", "federation"),
    val meshCertificateFingerprint: String = "",
    val meshHealthIntervalSeconds: Long = 15,
    val meshHealthTimeoutSeconds: Long = 3,
    val meshFailureThreshold: Int = 2,
    val meshRecoveryThreshold: Int = 2,
    /** When non-empty, only these server ids may join/be used by this node (private federation allow-list). */
    val meshAllowlist: Set<String> = emptySet(),
    /** When non-empty, only these pinned fingerprints (SHA-256 hex) or base64 public keys are trusted. */
    val meshTrustAnchors: Set<String> = emptySet(),
    /**
     * Hot-standby failover targets: home server id -> local/base URL of a replica serving the same
     * home identity. Used only after the configured home endpoint becomes unreachable.
     */
    val meshFailoverTargets: Map<String, String> = emptyMap(),
    /** This process is a standby replica: skip mesh/federation registration loops. */
    val meshReplicaMode: Boolean = false,
    /**
     * Optional bootstrap super-administrator username supplied only by the deployment environment.
     * The value is never committed to the repository; when set, that account is enforced as admin
     * and protected from demotion, bans, mutes and deletion.
     */
    val superadminUsername: String? = null,
    // ---- Optional native push providers (empty = disabled, app still builds and works without owner keys) ----
    val fcmServiceAccountJson: String = "",
    val fcmProjectId: String = "",
    val apnsKeyId: String = "",
    val apnsTeamId: String = "",
    val apnsPrivateKey: String = "",
    val apnsBundleId: String = "",
    val apnsUseSandbox: Boolean = true,
) {
    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): AppConfig {
            fun value(name: String, default: String = ""): String = env[name]?.takeIf { it.isNotBlank() } ?: default
            return AppConfig(
                port = value("PORT", "8080").toInt(),
                databaseUrl = value("DATABASE_URL", "jdbc:postgresql://localhost:5432/postgres"),
                databaseUser = value("DATABASE_USER", "postgres"),
                databasePassword = value("DATABASE_PASSWORD", "postgres"),
                supabaseUrl = value("SUPABASE_URL", "http://localhost:8000").trimEnd('/'),
                supabaseAnonKey = value("SUPABASE_ANON_KEY"),
                supabaseServiceKey = value("SUPABASE_SERVICE_ROLE_KEY"),
                publicUrl = value("PUBLIC_URL", "http://localhost:8080").trimEnd('/'),
                storageMode = value("STORAGE_MODE", "local"),
                storageBucket = value("STORAGE_BUCKET", "convert-media"),
                localStorageDir = Paths.get(value("LOCAL_STORAGE_DIR", "var/uploads")).toAbsolutePath(),
                livekitUrl = value("LIVEKIT_URL", "ws://localhost:7880"),
                livekitApiKey = value("LIVEKIT_API_KEY", "devkey"),
                livekitApiSecret = value("LIVEKIT_API_SECRET", "devsecret-change-me-at-least-32-characters"),
                corsOrigins = value("CORS_ORIGINS", "http://localhost:3000,http://localhost:5173")
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() },
                maxUploadBytes = value("MAX_UPLOAD_BYTES", (50L * 1024 * 1024).toString()).toLong(),
                firstUserAdmin = value("FIRST_USER_ADMIN", "true").toBoolean(),
                registerPowDifficulty = value("REGISTER_POW_DIFFICULTY", "4").toInt().coerceIn(0, 6),
                adminEmails = value("ADMIN_EMAILS").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
                migrateOnStart = value("MIGRATE_ON_START", "true").toBoolean(),
                webStaticDir = value("WEB_STATIC_DIR"),
                meshEnabled = value("MESH_ENABLED", "true").toBoolean(),
                meshServerId = value("MESH_SERVER_ID").takeIf { it.isNotBlank() },
                meshName = value("MESH_NAME", "Convert Node"),
                meshRegion = value("MESH_REGION", "default"),
                meshBaseUrl = value("MESH_BASE_URL").trimEnd('/'),
                meshBootstrapUrls = value("MESH_BOOTSTRAP_URLS").split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() },
                meshIdentityFile = Paths.get(value("MESH_IDENTITY_FILE", "var/mesh/node-identity.json")).toAbsolutePath(),
                meshPublicDiscovery = value("MESH_PUBLIC_DISCOVERY", "true").toBoolean(),
                meshMaintenance = value("MESH_MAINTENANCE", "false").toBoolean(),
                meshMaxConnections = value("MESH_MAX_CONNECTIONS", "200").toInt().coerceAtLeast(1),
                meshCapabilities = value("MESH_CAPABILITIES", "messaging,media,storage,federation,relay").split(',').map { it.trim() }.filter { it.isNotEmpty() },
                meshServices = value("MESH_SERVICES", "api,auth,realtime,storage,media,federation").split(',').map { it.trim() }.filter { it.isNotEmpty() },
                meshCertificateFingerprint = value("MESH_CERTIFICATE_FINGERPRINT"),
                meshHealthIntervalSeconds = value("MESH_HEALTH_INTERVAL_SECONDS", "15").toLong().coerceAtLeast(1),
                meshHealthTimeoutSeconds = value("MESH_HEALTH_TIMEOUT_SECONDS", "3").toLong().coerceAtLeast(1),
                meshFailureThreshold = value("MESH_FAILURE_THRESHOLD", "2").toInt().coerceAtLeast(1),
                meshRecoveryThreshold = value("MESH_RECOVERY_THRESHOLD", "2").toInt().coerceAtLeast(1),
                meshAllowlist = value("MESH_ALLOWLIST").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
                meshTrustAnchors = value("MESH_TRUST_ANCHORS").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
                meshFailoverTargets = value("MESH_FAILOVER_TARGETS").split(',')
                    .mapNotNull { raw ->
                        val idx = raw.indexOf('=')
                        if (idx <= 0) null else raw.substring(0, idx).trim() to raw.substring(idx + 1).trim().trimEnd('/')
                    }
                    .filter { it.first.isNotEmpty() && (it.second.startsWith("http://") || it.second.startsWith("https://")) }
                    .toMap(),
                meshReplicaMode = value("MESH_REPLICA_MODE", "false").toBoolean(),
                superadminUsername = value("SUPERADMIN_USERNAME").trim().lowercase().takeIf { it.isNotBlank() },
                fcmServiceAccountJson = run {
                    val raw = value("FCM_SERVICE_ACCOUNT_JSON")
                    if (raw.isNotBlank()) raw else value("FCM_SERVICE_ACCOUNT_FILE").takeIf { it.isNotBlank() }?.let { path ->
                        runCatching { java.nio.file.Files.readString(java.nio.file.Paths.get(path)) }.getOrDefault("")
                    }.orEmpty()
                },
                fcmProjectId = value("FCM_PROJECT_ID"),
                apnsKeyId = value("APNS_KEY_ID"),
                apnsTeamId = value("APNS_TEAM_ID"),
                apnsPrivateKey = run {
                    val raw = value("APNS_PRIVATE_KEY").replace("\\n", "\n")
                    if (raw.isNotBlank()) raw else value("APNS_PRIVATE_KEY_FILE").takeIf { it.isNotBlank() }?.let { path ->
                        runCatching { java.nio.file.Files.readString(java.nio.file.Paths.get(path)) }.getOrDefault("")
                    }.orEmpty()
                },
                apnsBundleId = value("APNS_BUNDLE_ID"),
                apnsUseSandbox = value("APNS_USE_SANDBOX", "true").toBoolean(),
            )
        }
    }
}

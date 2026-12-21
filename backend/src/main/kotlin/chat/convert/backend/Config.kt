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
    val adminEmails: Set<String> = emptySet(),
    val migrateOnStart: Boolean = true,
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
                adminEmails = value("ADMIN_EMAILS").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet(),
                migrateOnStart = value("MIGRATE_ON_START", "true").toBoolean(),
            )
        }
    }
}

package chat.convert.backend.storage

import chat.convert.backend.AppConfig
import chat.convert.backend.db.appJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.isSuccess
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class StoredFile(val bucket: String, val path: String, val size: Long, val contentType: String)

interface FileStorage {
    suspend fun upload(userId: UUID, fileName: String, contentType: String, bytes: ByteArray): StoredFile
    suspend fun download(bucket: String, path: String): ByteArray?
    suspend fun delete(bucket: String, path: String)
}

private fun safeExtension(fileName: String): String {
    val ext = fileName.substringAfterLast('.', "").lowercase().filter { it.isLetterOrDigit() }
    return if (ext.length in 1..8) ext else "bin"
}

class LocalFileStorage(private val root: Path) : FileStorage {
    override suspend fun upload(userId: UUID, fileName: String, contentType: String, bytes: ByteArray): StoredFile = withContext(Dispatchers.IO) {
        val bucket = "convert-media"
        val path = "$userId/${UUID.randomUUID()}.${safeExtension(fileName)}"
        val target = root.resolve(bucket).resolve(path).normalize()
        require(target.startsWith(root.normalize())) { "Invalid storage path" }
        Files.createDirectories(target.parent)
        Files.write(target, bytes, StandardOpenOption.CREATE_NEW)
        StoredFile(bucket, path, bytes.size.toLong(), contentType)
    }

    override suspend fun download(bucket: String, path: String): ByteArray? = withContext(Dispatchers.IO) {
        val target = root.resolve(bucket).resolve(path).normalize()
        if (!target.startsWith(root.normalize()) || !Files.isRegularFile(target)) return@withContext null
        Files.readAllBytes(target)
    }

    override suspend fun delete(bucket: String, path: String) {
        withContext(Dispatchers.IO) {
            val target = root.resolve(bucket).resolve(path).normalize()
            if (target.startsWith(root.normalize())) Files.deleteIfExists(target)
        }
    }
}

class SupabaseFileStorage(private val config: AppConfig) : FileStorage {
    private val base = config.supabaseUrl.trimEnd('/')
    private val client = HttpClient(CIO) {
        install(ContentNegotiation) { json(appJson) }
        expectSuccess = false
    }

    private fun authHeaders(): Map<String, String> = mapOf(
        "apikey" to config.supabaseServiceKey,
        "Authorization" to "Bearer ${config.supabaseServiceKey}",
    )

    override suspend fun upload(userId: UUID, fileName: String, contentType: String, bytes: ByteArray): StoredFile = withContext(Dispatchers.IO) {
        val bucket = config.storageBucket
        val path = "$userId/${UUID.randomUUID()}.${safeExtension(fileName)}"
        val response = client.post("$base/storage/v1/object/$bucket/$path") {
            authHeaders().forEach { (k, v) -> header(k, v) }
            header("x-upsert", "false")
            contentType(ContentType.parse(contentType))
            setBody(bytes)
        }
        if (!response.status.isSuccess()) {
            throw IllegalStateException("Storage upload failed: ${response.status.value} ${response.bodyAsText().take(300)}")
        }
        StoredFile(bucket, path, bytes.size.toLong(), contentType)
    }

    override suspend fun download(bucket: String, path: String): ByteArray? = withContext(Dispatchers.IO) {
        val response = client.get("$base/storage/v1/object/$bucket/$path") {
            authHeaders().forEach { (k, v) -> header(k, v) }
        }
        if (!response.status.isSuccess()) null else response.bodyAsBytes()
    }

    override suspend fun delete(bucket: String, path: String) {
        withContext(Dispatchers.IO) {
            client.delete("$base/storage/v1/object/$bucket/$path") {
                authHeaders().forEach { (k, v) -> header(k, v) }
            }
        }
    }
}

/** Stateless HMAC-signed media URLs proxied by the backend. */
class MediaUrlSigner(private val secret: String, private val publicBaseUrl: String, private val ttlSeconds: Long = 21600) {
    private val key = SecretKeySpec(secret.toByteArray(), "HmacSHA256")
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    private fun sign(bucket: String, path: String, expires: Long): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(key)
        return encoder.encodeToString(mac.doFinal("$bucket/$path:$expires".toByteArray()))
    }

    fun url(bucket: String, path: String, ttl: Long = ttlSeconds): String {
        // Quantize the expiry to an hour boundary so the same media object keeps one stable URL
        // between polls. Otherwise every list refresh returns a new signed URL and clients
        // reload (flicker) every avatar and attachment.
        val bucketSeconds = 3600L
        val expires = ((Instant.now().epochSecond + ttl + bucketSeconds - 1) / bucketSeconds) * bucketSeconds
        val signature = sign(bucket, path, expires)
        return "${publicBaseUrl.trimEnd('/')}/api/v1/media/$bucket/$path?expires=$expires&signature=$signature"
    }

    fun verify(bucket: String, path: String, expires: Long?, signature: String?): Boolean {
        if (expires == null || signature == null) return false
        if (expires < Instant.now().epochSecond) return false
        val expected = sign(bucket, path, expires)
        return MessageDigest.isEqual(expected.toByteArray(), signature.toByteArray())
    }

    /** Durable reference stored in the database (e.g. avatars) instead of an expiring URL. */
    fun reference(bucket: String, path: String): String = "media://$bucket/$path"

    fun resolve(value: String?, ttl: Long = ttlSeconds): String? {
        val raw = value ?: return null
        if (!raw.startsWith("media://")) return raw
        val remainder = raw.removePrefix("media://")
        val slash = remainder.indexOf('/')
        if (slash <= 0) return null
        return url(remainder.substring(0, slash), remainder.substring(slash + 1), ttl)
    }

    companion object {
        fun fromConfig(config: AppConfig): MediaUrlSigner = MediaUrlSigner(
            secret = config.livekitApiSecret + ":" + config.databasePassword,
            publicBaseUrl = config.publicUrl,
        )
    }
}

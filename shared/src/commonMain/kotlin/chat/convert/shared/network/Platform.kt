package chat.convert.shared.network

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

val convertJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
}

expect fun createPlatformHttpClient(): HttpClient
expect fun randomUuid(): String

fun HttpClientConfig<*>.configureConvertClient() {
    expectSuccess = false
    install(ContentNegotiation) { json(convertJson) }
    install(WebSockets)
    install(HttpTimeout) {
        requestTimeoutMillis = 45_000
        connectTimeoutMillis = 15_000
        socketTimeoutMillis = 60_000
    }
}

class ApiException(val status: Int, message: String, val code: String? = null) : Exception(message)

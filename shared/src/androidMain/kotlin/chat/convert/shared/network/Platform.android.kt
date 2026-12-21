package chat.convert.shared.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

actual fun createPlatformHttpClient(): HttpClient = HttpClient(OkHttp) {
    configureConvertClient()
}

actual fun randomUuid(): String = java.util.UUID.randomUUID().toString()

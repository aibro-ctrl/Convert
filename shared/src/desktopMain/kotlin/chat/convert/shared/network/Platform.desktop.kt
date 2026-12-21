package chat.convert.shared.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java

actual fun createPlatformHttpClient(): HttpClient = HttpClient(Java) {
    configureConvertClient()
}

actual fun randomUuid(): String = java.util.UUID.randomUUID().toString()

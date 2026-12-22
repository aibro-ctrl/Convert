package chat.convert.shared.e2ee

import chat.convert.shared.network.ConvertApi
import chat.convert.shared.network.configureConvertClient
import chat.convert.shared.storage.InMemorySessionStore
import chat.convert.shared.storage.StoredSession
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.content.TextContent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class E2eeClientTest {
    private class FakeDirectory {
        val devices = mutableMapOf<String, MutableMap<Int, E2eeRegisterBody>>()
        val consumed = mutableMapOf<Pair<String, Int>, MutableSet<Int>>()
    }

    private fun clientFor(userId: String, dir: FakeDirectory): ConvertApi {
        val engine = MockEngine { request ->
            val path = request.url.encodedPath
            val method = request.method
            val json = E2eeProtocol.json
            val headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            when {
                method == HttpMethod.Put && path.startsWith("/api/v1/e2ee/devices/") -> {
                    val deviceId = path.substringAfterLast('/').toInt()
                    val body = json.decodeFromString<E2eeRegisterBody>((request.body as TextContent).text)
                    dir.devices.getOrPut(userId) { mutableMapOf() }[deviceId] = body
                    respond("""{"success":true}""", HttpStatusCode.OK, headers)
                }
                method == HttpMethod.Get && path.endsWith("/bundles") -> {
                    val target = path.split('/')[5]
                    val bundles = dir.devices[target].orEmpty().map { (deviceId, body) ->
                        val used = dir.consumed.getOrPut(target to deviceId) { mutableSetOf() }
                        val otp = body.oneTimePrekeys.firstOrNull { it.keyId !in used }
                        if (otp != null) used.add(otp.keyId)
                        E2eePrekeyBundle(
                            userId = target,
                            deviceId = deviceId,
                            registrationId = body.registrationId,
                            identityKey = body.identityKey,
                            signedPrekey = body.signedPrekey,
                            oneTimePrekey = otp,
                        )
                    }
                    respond(json.encodeToString(E2eeBundlesResponse(target, bundles)), HttpStatusCode.OK, headers)
                }
                else -> respond("""{"error":"unexpected $method $path"}""", HttpStatusCode.NotFound, headers)
            }
        }
        val http = HttpClient(engine) {
            install(ContentNegotiation) { json(E2eeProtocol.json) }
            expectSuccess = false
        }
        val store = InMemorySessionStore(StoredSession(baseUrl = "https://node.test", accessToken = "token", userId = userId))
        val api = ConvertApi(http, "https://node.test", store)
        api.restoreSession()
        return api
    }

    @Test
    fun `messages attachments and call keys are encrypted per device and decrypted by the recipient`() = runTest {
        val dir = FakeDirectory()
        val aliceId = "11111111-1111-1111-1111-111111111111"
        val bobId = "22222222-2222-2222-2222-222222222222"
        val alice = E2eeClient(clientFor(aliceId, dir), InMemoryE2eeStorage())
        val bob = E2eeClient(clientFor(bobId, dir), InMemoryE2eeStorage())
        bob.ensureRegistered()

        val envelope = alice.encryptForMembers(listOf(bobId), E2eePayload(text = "hello encrypted world", type = "text"))
        assertNotNull(envelope)
        assertTrue(envelope.contains(E2eeProtocol.VERSION))
        assertTrue(!envelope.contains("hello encrypted world"), "plaintext must never appear in the wire envelope")
        val decrypted = bob.decryptEnvelope(envelope)
        assertNotNull(decrypted)
        assertEquals("hello encrypted world", decrypted.text)
        // Sender's own device envelope is included and can decrypt too.
        val ownCopy = alice.decryptEnvelope(envelope)
        assertEquals("hello encrypted world", ownCopy?.text)

        // Attachments: random key + IV, AES-GCM round trip, ciphertext differs from plaintext.
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val encryptedAttachment = alice.encryptAttachment(bytes)
        assertTrue(!encryptedAttachment.ciphertext.contentEquals(bytes))
        val ref = E2eeAttachmentRef("att-1", encryptedAttachment.key, encryptedAttachment.iv)
        assertTrue(bob.decryptAttachment(ref, encryptedAttachment.ciphertext).contentEquals(bytes))

        // Call key envelopes are opaque and decryptable only by matching recipient devices.
        val callKey = E2eeB64.encode(E2eeCrypto.randomBytes(32))
        val envelopes = alice.encryptCallKey(listOf(aliceId, bobId), callKey)
        assertTrue(envelopes.isNotEmpty())
        assertEquals(callKey, bob.decryptCallKey(envelopes))
        assertEquals(callKey, alice.decryptCallKey(envelopes))

        // A third device with no matching envelope cannot decrypt.
        val strangerId = "33333333-3333-3333-3333-333333333333"
        val stranger = E2eeClient(clientFor(strangerId, dir), InMemoryE2eeStorage())
        stranger.ensureRegistered()
        assertEquals(null, stranger.decryptCallKey(envelopes))
        // Without registered recipient devices encryption falls back (returns null) instead of silently downgrading.
        assertEquals(null, alice.encryptForMembers(listOf("44444444-4444-4444-4444-444444444444"), E2eePayload(text = "x")))
    }
}

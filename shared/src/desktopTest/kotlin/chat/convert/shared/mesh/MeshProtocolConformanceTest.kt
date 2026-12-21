package chat.convert.shared.mesh

import chat.convert.shared.network.convertJson
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
private data class SelectionFixture(val nowMs: Long, val scenarios: List<SelectionScenario>)

@Serializable
private data class SelectionScenario(
    val name: String,
    val preferredRegion: String? = null,
    val currentServerId: String? = null,
    val connectedSinceMs: Long? = null,
    val candidates: List<CandidateSpec>,
    val expectedSelected: String? = null,
    val expectedReason: String? = null,
    val expectedSwitched: Boolean = false,
)

@Serializable
private data class CandidateSpec(
    val serverId: String,
    val latencyMs: Int,
    val status: String = "ONLINE",
    val healthAgeMs: Long = 1000,
    val load: LoadSpec? = null,
)

@Serializable
private data class LoadSpec(
    val cpuPermille: Int,
    val memoryPermille: Int,
    val diskPermille: Int,
    val activeConnections: Int,
    val maxConnections: Int,
    val queueDepth: Long,
)

@Serializable
data class KeyChangeFixture(val record: MeshServerRecord, val health: MeshHealthReport)

/**
 * Cross-platform conformance: the exact same JSON fixtures are verified by Kotlin (this test) and by
 * TypeScript (`src/services/mesh/__tests__/conformance.test.ts`). Signatures were produced by an
 * independent Ed25519 implementation (@noble/ed25519), not by the code under test.
 */
class MeshProtocolConformanceTest {

    private val fixtureDir = File("../protocol/fixtures").let { if (it.exists()) it else File("protocol/fixtures") }

    private fun validDirectory(): MeshDirectoryResponse = convertJson.decodeFromString(File(fixtureDir, "valid-directory.json").readText())

    @Test
    fun `valid directory fixture verifies with independent Ed25519 signatures`() {
        val directory = validDirectory()
        assertEquals(4, directory.entries.size)
        val pins = InMemoryMeshPinnedServerStore()
        val verifier = ServerIdentityVerifier(pins)
        for (entry in directory.entries) {
            assertEquals(MeshVerification.OK, verifier.verifyEntry(entry), "entry ${entry.record.serverId} must verify")
            assertEquals(MeshVerification.OK, verifier.verifyRecord(entry.record))
            assertEquals(MeshVerification.OK, verifier.verifyHealth(entry.record, assertNotNull(entry.health)))
            assertTrue(entry.record.verifySignature())
        }
        assertEquals(directory.entries.map { it.record.serverId }.toSet(), pins.snapshot().keys)
        // Deterministic canonical list order: generator sorted capabilities/services.
        for (entry in directory.entries) {
            assertEquals(entry.record.capabilities.sorted(), entry.record.capabilities)
            assertEquals(entry.record.services.sorted(), entry.record.services)
        }
    }

    @Test
    fun `tampered directory fixture is rejected field by field`() {
        val directory = convertJson.decodeFromString<MeshDirectoryResponse>(File(fixtureDir, "tampered-directory.json").readText())
        val pins = InMemoryMeshPinnedServerStore()
        val verifier = ServerIdentityVerifier(pins)
        val results = directory.entries.associate { it.record.serverId to verifier.verifyEntry(it) }
        assertEquals("INVALID_HEALTH_SIGNATURE", results.getValue("srv-eu").code)
        assertEquals("INVALID_RECORD_SIGNATURE", results.getValue("srv-us").code)
        assertEquals("OK", results.getValue("srv-apac").code)
        assertEquals("OK", results.getValue("srv-media-only").code)
        // Invalid records must not be pinned.
        assertNull(pins.fingerprintOf("srv-us"))
        assertNotNull(pins.fingerprintOf("srv-eu")) // record signature was valid; health tampering is detected after pinning
    }

    @Test
    fun `a validly signed key change for a pinned server id is rejected`() {
        val directory = validDirectory()
        val original = directory.entries.first { it.record.serverId == "srv-us" }
        val pins = InMemoryMeshPinnedServerStore(mapOf("srv-us" to original.record.fingerprint))
        val verifier = ServerIdentityVerifier(pins)
        assertEquals(MeshVerification.OK, verifier.verifyEntry(original))

        val keyChange = convertJson.decodeFromString<KeyChangeFixture>(File(fixtureDir, "key-change-record.json").readText())
        assertTrue(keyChange.record.verifySignature(), "the impostor record carries a genuinely valid signature by another key")
        assertEquals("srv-us", keyChange.record.serverId)
        val result = verifier.verifyEntry(MeshDirectoryEntry(keyChange.record, keyChange.health))
        assertFalse(result.ok)
        assertEquals("SERVER_IDENTITY_CHANGED", result.code)
        // Pin is unchanged.
        assertEquals(original.record.fingerprint, pins.fingerprintOf("srv-us"))
    }

    @Test
    fun `malformed cryptographic fields never verify`() {
        val record = validDirectory().entries.first().record
        assertFalse(record.copy(signature = "not-base64!").verifySignature())
        assertFalse(record.copy(signature = MeshProtocol.b64(ByteArray(10))).verifySignature())
        assertFalse(record.copy(publicKey = MeshProtocol.b64(ByteArray(31))).verifySignature())
        assertFalse(record.copy(fingerprint = "sha256:" + "0".repeat(64)).verifySignature())
        assertFalse(record.copy(protocolVersion = 2).verifySignature())
        assertFalse(record.copy(baseUrl = "ftp://evil.example").verifySignature())
        val health = assertNotNull(validDirectory().entries.first().health)
        assertFalse(health.copy(serverId = "srv-us").verifyFor(record))
        assertFalse(health.copy(cpuPermille = 0).verifyFor(record))
    }

    @Test
    fun `selection engine matches every shared conformance scenario`() {
        val directory = validDirectory()
        val fixture = convertJson.decodeFromString<SelectionFixture>(File(fixtureDir, "selection-scenarios.json").readText())
        val entriesById = directory.entries.associateBy { it.record.serverId }
        for (scenario in fixture.scenarios) {
            val engine = ServerSelectionEngine(MeshSelectionConfig(preferredRegion = scenario.preferredRegion))
            val candidates = scenario.candidates.map { spec ->
                val entry = assertNotNull(entriesById[spec.serverId], "missing fixture entry for ${spec.serverId}")
                val baseHealth = assertNotNull(entry.health)
                val health = spec.load?.let {
                    baseHealth.copy(
                        cpuPermille = it.cpuPermille,
                        memoryPermille = it.memoryPermille,
                        diskPermille = it.diskPermille,
                        activeConnections = it.activeConnections,
                        maxConnections = it.maxConnections,
                        queueDepth = it.queueDepth,
                    )
                } ?: baseHealth
                MeshCandidate(
                    record = entry.record,
                    health = health,
                    latencyMs = spec.latencyMs,
                    healthAgeMs = spec.healthAgeMs,
                    statusOverride = if (spec.status == "ONLINE") null else spec.status,
                )
            }
            val decision = engine.select(candidates, fixture.nowMs, scenario.currentServerId, scenario.connectedSinceMs)
            if (scenario.expectedSelected == null) {
                assertNull(decision, "scenario '${scenario.name}' should have no eligible server")
                continue
            }
            assertNotNull(decision, "scenario '${scenario.name}' should select ${scenario.expectedSelected}")
            assertEquals(scenario.expectedSelected, decision.selectedServerId, "scenario '${scenario.name}' selected wrong server")
            assertEquals(scenario.expectedReason, decision.reason, "scenario '${scenario.name}' reason mismatch")
            assertEquals(scenario.expectedSwitched, decision.switched, "scenario '${scenario.name}' switched flag mismatch")
        }
    }

    @Test
    fun `degraded servers are usable only when explicitly allowed and are penalized`() {
        val entries = validDirectory().entries.associateBy { it.record.serverId }
        val degraded = entries.getValue("srv-us").let { MeshCandidate(it.record, it.health, latencyMs = 10, healthAgeMs = 1000, statusOverride = "DEGRADED") }
        val online = entries.getValue("srv-eu").let { MeshCandidate(it.record, it.health, latencyMs = 900, healthAgeMs = 1000) }
        val strict = ServerSelectionEngine(MeshSelectionConfig())
        assertEquals("srv-eu", strict.select(listOf(degraded, online), 1_800_000_000_000)?.selectedServerId)
        val relaxed = ServerSelectionEngine(MeshSelectionConfig(allowDegraded = true, degradedPenaltyMs = 100))
        // 10 + 100 degraded penalty + 37 load < 900 + 37 load
        assertEquals("srv-us", relaxed.select(listOf(degraded, online), 1_800_000_000_000)?.selectedServerId)
        val noOnline = strict.select(listOf(degraded), 1_800_000_000_000)
        assertNull(noOnline)
    }

    @Test
    fun `health tracker requires failure and recovery thresholds`() {
        val tracker = ServerHealthTracker(failureThreshold = 2, recoveryThreshold = 2)
        assertFalse(tracker.isHealthy("a"))
        assertTrue(tracker.reportProbe("a", true, 0))
        // One failed probe is counted but does not declare the server dead yet.
        assertTrue(tracker.reportProbe("a", false, 1))
        assertTrue(tracker.isHealthy("a"))
        assertFalse(tracker.reportProbe("a", false, 2))
        assertFalse(tracker.isHealthy("a"))
        // One success is not enough to recover.
        assertFalse(tracker.reportProbe("a", true, 3))
        assertTrue(tracker.reportProbe("a", true, 4))
        assertTrue(tracker.isHealthy("a"))
    }
}

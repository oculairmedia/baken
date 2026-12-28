package ca.oculair.baken.data.node.membership

import ca.oculair.baken.data.node.info.IrohEd25519Verifier
import ca.oculair.baken.data.node.info.NodeCoreBindingVerifier
import ca.oculair.baken.data.node.info.NodeInfo
import ca.oculair.baken.data.transport.identity.TransportPeerId
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal class DeviceJoinContractTest {
    @Test
    fun sharedAdmissionOutcomes() = runTest {
        val vectors = contract("node/device-join-v1").getValue("admission").jsonObject
        assertEquals(14, vectors.size)
        for ((fault, expected) in vectors) {
            val pair = Files.createTempDirectory("join-contract").toFile()
            try {
                val session = syntheticSession(fault)
                val consent = EnrollmentConsent("ab".repeat(32), session.endpoint, MemberRole.DESKTOP)
                val port = SyntheticSlot(pair, fault)
                val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)
                val approved = consent.takeUnless { fault == "noConsent" }
                val result = PairingEnrollment(verifier, port).resume(session, approved)
                assertEquals(expected.jsonPrimitive.content, result.name, fault)
                assertEquals(result == EnrollmentResult.ACTIVE, port.routed, fault)
                if (result == EnrollmentResult.ACTIVE || fault == "routeLost" || fault == "revoked") {
                    val retry = PairingEnrollment(verifier, port).resume(session, approved)
                    assertEquals(result, retry, fault)
                    assertEquals(1, port.adds, fault)
                } else if (fault != "staleCommit" && fault != "changedGenesis") {
                    assertEquals(0, port.adds, fault)
                }
            } finally {
                pair.deleteRecursively()
            }
        }
    }
}

private fun contract(path: String) = generateSequence(File(".").absoluteFile) { it.parentFile }
    .map { it.resolve("docs/reference/contracts/$path.json") }.first(File::isFile)
    .readText().let { Json.parseToJsonElement(it).jsonObject }

private fun syntheticSession(fault: String): EnrollmentSession {
    val proofs = contract("node.info/core-binding-vectors-v1").getValue("cases").jsonArray
    val name = when (fault) {
        "signed_by_another_core", "bound_to_another_session" -> fault
        else -> "real_node"
    }
    val proof = proofs.single { it.jsonObject.getValue("name").jsonPrimitive.content == name }.jsonObject
    return EnrollmentSession(
        endpoint = TransportPeerId(proof.getValue("session_endpoint_id").jsonPrimitive.content),
        info = NodeInfo(coreBinding = Json.decodeFromJsonElement(proof.getValue("core_binding"))),
        version = if (fault == "version2") 2 else 1,
        native = fault != "noNative",
        participating = fault != "disabled",
        unrestricted = fault != "restricted",
        agentScoped = fault == "scoped",
    )
}

private class SyntheticSlot(pair: File, private val fault: String) : EnrollmentPort {
    private val cursorFile = pair.resolve("cursor")
    private var saved: EnrollmentRecord? = null
    var adds = 0
    var routed = false

    override suspend fun previous() = saved

    override suspend fun ensure(key: AdmissionKey, cursor: String?): EnrollmentRecord? {
        if (fault == "noAnswer") return null
        if (cursorFile.createNewFile()) {
            adds++
            cursorFile.writeText("cd".repeat(32))
        }
        val consent = if (fault == "changedGenesis") key.consent.copy(genesis = "ef".repeat(32)) else key.consent
        val state = if (fault == "revoked") MemberState.REVOKED else MemberState.ACTIVE
        return EnrollmentRecord(key.copy(consent = consent), cursorFile.readText(), state)
    }

    override suspend fun commit(previous: EnrollmentRecord?, verified: EnrollmentRecord): Boolean {
        if (fault == "staleCommit" || saved != previous) return false
        saved = verified
        return true
    }

    override suspend fun routeIfCurrent(active: EnrollmentRecord): Boolean {
        routed = fault != "routeLost" && saved == active
        return routed
    }
}

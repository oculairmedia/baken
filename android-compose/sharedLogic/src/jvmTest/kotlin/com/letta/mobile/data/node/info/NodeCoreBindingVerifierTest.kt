package com.letta.mobile.data.node.info

import com.letta.mobile.data.serialization.LettaJson
import com.letta.mobile.data.transport.identity.TransportPeerId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * info-v1 "Core binding": the client's verifier, run over the shared vectors the Rust core signs (core-node
 * `binding.rs` reads the same file). Only a binding the core signed for exactly this session's endpoint yields a core id.
 */
class NodeCoreBindingVerifierTest {
    private val vectors: JsonObject = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("docs/reference/contracts/node.info/core-binding-vectors-v1.json") }
        .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject }
    private val cases: Map<String, JsonObject> = vectors.getValue("cases").jsonArray
        .map { it.jsonObject }
        .associateBy { it.text("name")!! }
    private val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)

    @Test
    fun theMessageIsTheOneTheCoreSigns() {
        val binding = NodeCoreBinding(vectors.text("core_node_id")!!, vectors.text("signature")!!)
        val message = binding.message(TransportPeerId(vectors.text("endpoint_id")!!))
        assertEquals(vectors.text("message_sha256"), message?.toHex())
        assertEquals(vectors.text("domain"), NodeCoreBinding.DOMAIN)
    }

    @Test
    fun theRealNodesBindingVerifiesForItsSession() {
        assertEquals(vectors.text("core_node_id"), verify("real_node"))
    }

    @Test
    fun aSwappedCoreIdFails() = assertNull(verify("swapped_core_id"))

    @Test
    fun aBindingForAnotherSessionFails() = assertNull(verify("bound_to_another_session"))

    @Test
    fun anOldNodeWithoutTheFieldHasNoCoreId() {
        assertNull(verify("old_node_without_binding"))
        val old = LettaJson.adminRpc.decodeFromJsonElement(NodeInfo.serializer(), buildJsonObject { put("schema", 1) })
        assertNull(old.coreBinding)
        assertNull(verifier.verifiedCoreNodeId(TransportPeerId(vectors.text("endpoint_id")!!), old))
    }

    @Test
    fun everyVectorCaseVerifiesAsWritten() {
        assertTrue(cases.size >= 4)
        for ((name, case) in cases) {
            assertEquals(case.text("verified_core_node_id"), verify(name), name)
        }
    }

    @Test
    fun aSessionWithoutAnEndpointIdHasNoCoreId() {
        val info = info(cases.getValue("real_node"))
        assertNull(verifier.verifiedCoreNodeId(null, info))
        assertNull(verifier.verifiedCoreNodeId(TransportPeerId(""), info))
        assertNull(verifier.verifiedCoreNodeId(TransportPeerId("local-shell"), info))
    }

    @Test
    fun theBindingArrivesThroughTheNodeInfoWire() {
        val case = cases.getValue("real_node")
        val wire = buildJsonObject {
            put("schema", 1)
            put("core_binding", case.getValue("core_binding"))
        }
        val info = LettaJson.adminRpc.decodeFromJsonElement(NodeInfo.serializer(), wire)
        assertEquals(vectors.text("core_node_id"), verifier.verifiedCoreNodeId(session(case), info))
    }

    private fun verify(name: String): String? {
        val case = cases.getValue(name)
        return verifier.verifiedCoreNodeId(session(case), info(case))
    }

    private fun session(case: JsonObject): TransportPeerId? = case.text("session_endpoint_id")?.let(::TransportPeerId)

    private fun info(case: JsonObject): NodeInfo {
        val binding = case["core_binding"]?.takeUnless { it is JsonNull }?.jsonObject
        return NodeInfo(coreBinding = binding?.let { NodeCoreBinding(it.text("core_node_id")!!, it.text("signature")!!) })
    }

    private fun JsonObject.text(field: String): String? = this[field]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull

    private fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

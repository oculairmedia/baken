package com.letta.mobile.data.node.placement

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.runtime.delivery.placementForOperation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class PlacementGateFixtureTest {
    private val fixture = Json.parseToJsonElement(runtimeHostContractText).jsonObject

    @Test
    fun eachGateProducesTheExactHostRefusal() {
        val rows = fixture.getValue("gate_decisions").jsonArray
        assertEquals(6, rows.size)
        for (item in rows) verifyRow(item.jsonObject)
        val moving = rows.map { it.jsonObject }.single { it.text("gate") == "moving" }
        val altered = JsonObject(moving + ("refusal" to JsonNull))
        assertFailsWith<AssertionError> { verifyRow(altered) }
    }

    private fun verifyRow(row: JsonObject) {
        val gate = row.text("gate")
        val placement = (row["placement"] as? JsonObject)?.toPlacement()
        val decision = decidePlacement(gate.takeUnless { it == "ungoverned" }, placement)
        assertEquals(row.text("decision"), if (decision == InputAdmission.Admit) "admit" else "refuse", gate)
        assertEquals(row.getValue("refusal"), decision.refusalFields() ?: JsonNull, gate)
    }

    @Test
    fun continuationsNeverConsultTheGateAndUnknownOperationsDo() = runTest {
        val rows = fixture.getValue("continuations").jsonArray
        assertEquals(3, rows.size)
        val moving = fixture.getValue("gate_decisions").jsonArray.map { it.jsonObject }
            .single { it.text("gate") == "moving" }.getValue("refusal").jsonObject
        for (item in rows) {
            val row = item.jsonObject
            assertEquals("moving", row.text("gate"))
            val refusal = placementForOperation(row.text("operation")) { error("gate read for continuation") }
            assertEquals(row.text("decision"), if (refusal == null) "admit" else "refuse")
            assertEquals(row.getValue("refusal"), refusal ?: JsonNull)
        }
        assertEquals(moving, placementForOperation("create_message") { moving })
        assertEquals(moving, placementForOperation("unknown") { moving })
    }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.toPlacement(): AgentPlacement {
        val epoch = getValue("epoch").jsonObject
        return AgentPlacement(
            agentId = AgentId(text("agent_id")),
            holderNodeId = getValue("holder_node_id").jsonPrimitive.contentOrNull,
            epochN = epoch.getValue("n").jsonPrimitive.long,
            epochClaimant = epoch.text("claimant"),
            state = text("state"),
            retryAfterMs = get("retry_after_ms")?.jsonPrimitive?.long,
        )
    }
}

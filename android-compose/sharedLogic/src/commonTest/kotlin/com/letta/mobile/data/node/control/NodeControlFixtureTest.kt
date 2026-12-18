package com.letta.mobile.data.node.control

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

class NodeControlFixtureTest {
    @Test
    fun everyControlMessageRoundTrips() {
        val fixtures = Json.parseToJsonElement(nodeControlContractText).jsonObject
        val methods = setOf("node.agent.move", "node.agent.adopt", "node.agent.takeover", "node.placement.get", "node.move.targets")
        assertEquals(methods, fixtures.keys)
        for ((method, fixture) in fixtures) {
            val cases = fixture.jsonObject
            assertEquals(setOf("request", "response", "errors"), cases.keys)
            checkErrors(method, cases.getValue("errors"))
            val request = cases.getValue("request")
            val response = cases.getValue("response")
            if (method == "node.agent.move") roundTrip(request, MoveRequest.serializer())
            else roundTrip(request, AgentRequest.serializer())
            when (method) {
                "node.agent.move" -> roundTrip(response, MoveResponse.serializer())
                "node.agent.adopt" -> roundTrip(response, AdoptResponse.serializer())
                "node.agent.takeover" -> checkTakeovers(response.jsonArray)
                "node.placement.get" -> checkPlacements(response.jsonArray)
                "node.move.targets" -> checkTargets(roundTrip(response, MoveTargetsResponse.serializer()))
            }
        }
    }

    private fun checkErrors(method: String, errors: JsonElement) {
        val replies = roundTrip(errors, ControlError.serializer())
        val required = setOf(
            ControlError("core_off"),
            ControlError("permission_denied"),
            ControlError("invalid_params"),
            ControlError("forbidden", capability = "admin.full"),
            ControlError("forbidden: agent not in this device's scope"),
            ControlError("Unknown method: $method"),
        )
        assertEquals(emptySet(), required - replies.toSet(), "Missing $method refusals")
    }

    private fun checkTakeovers(response: JsonArray) {
        val replies = roundTrip(response, TakeoverResponse.serializer())
        assertTrue(replies.any { it.uncertain.isEmpty() }, "a takeover with nothing left in doubt")
        assertTrue(replies.any { it.uncertain.isNotEmpty() }, "a takeover that lists what may repeat")
    }

    /** MT-5: `check` is null (unconfirmed), an accept (null reason, no detail) or a refusal with its P-31 code. */
    private fun checkTargets(replies: List<MoveTargetsResponse>) {
        val checks = replies.flatMap { it.targets }.map { it.check }
        assertTrue(null in checks, "an unanswered member")
        assertTrue(checks.any { it?.reason == null && it?.detail?.isEmpty() == true }, "an accepting member")
        assertTrue(checks.any { it?.reason == "missing_profiles" && it.detail.isNotEmpty() }, "a refusing member")
        assertTrue(replies.any { reply -> reply.targets.any { it.online } && reply.targets.any { !it.online } })
        assertTrue(replies.any { it.targets.isEmpty() })
    }

    private fun checkPlacements(response: JsonArray) {
        val replies = roundTrip(response, PlacementResponse.serializer())
        assertTrue(replies.any { it.gate == ControlGate.Unknown && it.placement?.state == ControlState.Unknown })
        assertTrue(replies.any { it.gate == ControlGate.Ungoverned && it.placement == null })
        assertTrue(replies.any { it.gate == ControlGate.Moving && it.placement?.retryAfterMs == 2_000L })
        assertTrue(replies.any { it.gate == ControlGate.Active && it.placement?.state == ControlState.Active })
    }

    private fun <T> roundTrip(cases: JsonElement, serializer: KSerializer<T>): List<T> {
        assertTrue(cases.jsonArray.isNotEmpty())
        return cases.jsonArray.map { wire ->
            val value = Json.decodeFromJsonElement(serializer, wire)
            assertEquals(wire, Json.encodeToJsonElement(serializer, value))
            value
        }
    }
}

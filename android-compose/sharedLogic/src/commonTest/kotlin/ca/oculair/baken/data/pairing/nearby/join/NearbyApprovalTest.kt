package ca.oculair.baken.data.pairing.nearby.join

import ca.oculair.baken.data.pairing.join.JoinAccess
import ca.oculair.baken.data.pairing.join.JoinAdminWire
import ca.oculair.baken.data.pairing.join.JoinFixtures
import ca.oculair.baken.data.pairing.join.NearbyJoinAdminWire
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class NearbyApprovalTest {
    @Test
    fun loadsOnlyEligibleUnclaimedRequestsOnUserAction() = runTest {
        val calls = mutableListOf<String>()
        val approval = NearbyApproval { method, _ ->
            calls += method
            buildJsonObject {
                put(NearbyJoinAdminWire.REQUESTS_KEY, buildJsonArray {
                    add(listed("one", claimed = false))
                    add(listed("two", claimed = true))
                })
            }
        }
        assertEquals(NearbyApprovalState.Idle, approval.state.value)

        approval.load()

        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS), calls)
        val state = assertIs<NearbyApprovalState.Requests>(approval.state.value)
        assertEquals(listOf("one"), state.requests.map { it.id.value })
    }

    @Test
    fun claimShowsComparisonThenExplicitApproveConfirms() = runTest {
        val calls = mutableListOf<String>()
        val approval = NearbyApproval { method, _ ->
            calls += method
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> requestsResult()
                NearbyJoinAdminWire.CLAIM -> claimed("one")
                JoinAdminWire.CONFIRM -> buildJsonObject {
                    put(JoinAdminWire.NODE_ID, JoinFixtures.request.browser.hex)
                }
                else -> error("unexpected $method")
            }
        }
        approval.load()
        approval.claim(id("one"))
        val comparing = assertIs<NearbyApprovalState.Comparing>(approval.state.value)
        assertEquals("Nearby Browser", comparing.claim.name)
        assertEquals("desktop", comparing.claim.access.wire)
        assertEquals("529506", comparing.claim.comparisonCode.digits)

        approval.approve()

        assertEquals(
            listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM, JoinAdminWire.CONFIRM),
            calls,
        )
        assertEquals(NearbyApprovalState.Confirmed("Nearby Browser"), approval.state.value)
    }

    @Test
    fun pickedAgentsThatTheHostDidNotApplyAreNeverReportedAsConfirmed() = runTest {
        val calls = mutableListOf<String>()
        val approval = NearbyApproval { method, _ ->
            calls += method
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> requestsResult()
                NearbyJoinAdminWire.CLAIM -> claimed("one")
                // A host that ignores agent_ids answers without echoing them.
                JoinAdminWire.CONFIRM -> buildJsonObject { put(JoinAdminWire.NODE_ID, JoinFixtures.request.browser.hex) }
                else -> error("unexpected $method")
            }
        }
        approval.load()
        approval.claim(id("one"))
        approval.approve(JoinAccess.DESKTOP, setOf("a1"))

        assertEquals(NearbyApprovalState.PickNotApplied("Nearby Browser"), approval.state.value)
        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM, JoinAdminWire.CONFIRM), calls)
    }

    @Test
    fun mismatchedConfirmResultDoesNotAuthorize() = runTest {
        val calls = mutableListOf<String>()
        val approval = NearbyApproval { method, _ ->
            calls += method
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> requestsResult()
                NearbyJoinAdminWire.CLAIM -> claimed("one")
                JoinAdminWire.CONFIRM -> buildJsonObject { put(JoinAdminWire.NODE_ID, JoinFixtures.host.hex) }
                else -> error("unexpected $method")
            }
        }
        approval.load()
        approval.claim(id("one"))
        approval.approve()

        assertEquals(NearbyApprovalState.Error("Nearby approval is unavailable. Try again."), approval.state.value)
        assertEquals(
            listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM, JoinAdminWire.CONFIRM),
            calls,
        )
    }

    @Test
    fun rejectUsesCancelAndRequiresCancelledResponse() = runTest {
        val approval = NearbyApproval { method, _ ->
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> requestsResult()
                NearbyJoinAdminWire.CLAIM -> claimed("one")
                JoinAdminWire.CANCEL -> buildJsonObject { put(JoinAdminWire.CANCELLED, true) }
                else -> error("unexpected $method")
            }
        }
        approval.load()
        approval.claim(id("one"))
        approval.reject()
        assertEquals(NearbyApprovalState.Rejected("Nearby Browser"), approval.state.value)

        val failedCancel = NearbyApproval { method, _ ->
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> requestsResult()
                NearbyJoinAdminWire.CLAIM -> claimed("one")
                JoinAdminWire.CANCEL -> buildJsonObject { put(JoinAdminWire.CANCELLED, false) }
                else -> error("unexpected $method")
            }
        }
        failedCancel.load()
        failedCancel.claim(id("one"))
        failedCancel.reject()
        assertEquals(
            NearbyApprovalState.Error("Nearby approval is unavailable. Try again."),
            failedCancel.state.value,
        )
    }

    @Test
    fun claimAndTransportErrorsDoNotLeakOrAuthorize() = runTest {
        val calls = mutableListOf<String>()
        val approval = NearbyApproval { method, _ ->
            calls += method
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> requestsResult()
                NearbyJoinAdminWire.CLAIM -> error("request already expired")
                else -> error("must not authorize")
            }
        }
        approval.load()
        approval.claim(id("one"))
        assertEquals(NearbyApprovalState.Error("Nearby approval is unavailable. Try again."), approval.state.value)
        approval.approve()
        approval.reject()
        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM), calls)

        val unavailable = NearbyApproval { _, _ -> error("Not connected to a host") }
        unavailable.load()
        assertEquals(
            NearbyApprovalState.Error("Nearby approval is unavailable. Try again."),
            unavailable.state.value,
        )
    }

    private fun id(value: String): NearbyApprovalId = checkNotNull(NearbyApprovalId.parse(value))

    private fun requestsResult() = buildJsonObject {
        put(NearbyJoinAdminWire.REQUESTS_KEY, buildJsonArray { add(listed("one")) })
    }

    private fun listed(requestId: String, claimed: Boolean = false): JsonElement = buildJsonObject {
        put("requestId", requestId)
        put("requesterNodeId", JoinFixtures.request.browser.hex)
        put("name", "Nearby Browser")
        put("requestedAccess", "desktop")
        put("claimed", claimed)
    }

    private fun claimed(requestId: String): JsonElement = buildJsonObject {
        put("requestId", requestId)
        put("hostNodeId", JoinFixtures.host.hex)
        put("hostNonce", "ERITFBUWFxgZGhscHR4fIA")
        put("requesterNodeId", JoinFixtures.request.browser.hex)
        put("requesterNonce", JoinFixtures.request.nonce.text)
        put("name", "Nearby Browser")
        put("createdAtSec", JoinFixtures.request.createdAtSec)
        put("requestedAccess", "desktop")
    }
}

@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package com.letta.mobile.ui.pairing

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.letta.mobile.data.pairing.join.JoinAdminWire
import com.letta.mobile.data.pairing.join.NearbyJoinAdminWire
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class NearbyApprovalSectionTest {
    @Test
    fun userLoadsClaimsComparesAndExplicitlyApproves() = runComposeUiTest {
        val calls = mutableListOf<String>()
        val rpc = AdminRpcInvoker { method, _ ->
            calls += method
            when (method) {
                NearbyJoinAdminWire.REQUESTS -> buildJsonObject { put("requests", buildJsonArray { add(listed()) }) }
                NearbyJoinAdminWire.CLAIM -> claimed()
                JoinAdminWire.CONFIRM -> buildJsonObject {
                    put(JoinAdminWire.NODE_ID, "11".repeat(32))
                }
                else -> error("unexpected $method")
            }
        }
        setContent { MaterialTheme { NearbyApprovalSection(rpc) } }
        onNodeWithTag("nearby_approval_load").performClick()
        waitForIdle()
        onNodeWithTag("nearby_approval_claim_one").performClick()
        waitForIdle()
        onNodeWithTag("nearby_approval_code").assertExists()
        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM), calls)
        onNodeWithTag("nearby_approval_approve").performClick()
        waitForIdle()
        onNodeWithText("Nearby Browser was approved.").assertExists()
        assertEquals(listOf(NearbyJoinAdminWire.REQUESTS, NearbyJoinAdminWire.CLAIM, JoinAdminWire.CONFIRM), calls)
    }

    @Test
    fun unavailableHostIsShownAndDoesNotPerformActions() = runComposeUiTest {
        val rpc = AdminRpcInvoker { _, _ -> error("Not connected to a host") }
        setContent { MaterialTheme { NearbyApprovalSection(rpc) } }
        onNodeWithTag("nearby_approval_load").performClick()
        waitForIdle()
        onNodeWithText("Nearby approval is unavailable. Try again.").assertExists()
    }

    private fun listed() = buildJsonObject {
        put("requestId", "one")
        put("requesterNodeId", "11".repeat(32))
        put("name", "Nearby Browser")
        put("requestedAccess", "desktop")
        put("claimed", false)
    }

    private fun claimed() = buildJsonObject {
        put("requestId", "one")
        put("hostNodeId", "22".repeat(32))
        put("hostNonce", "ERITFBUWFxgZGhscHR4fIA")
        put("requesterNodeId", "11".repeat(32))
        put("requesterNonce", "AQIDBAUGBwgJCgsMDQ4PEA")
        put("name", "Nearby Browser")
        put("createdAtSec", 1_700_000_000L)
        put("requestedAccess", "desktop")
    }
}

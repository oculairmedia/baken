package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.InMemoryPairedPeerStore
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.pairing.join.InMemoryJoinNetwork
import com.letta.mobile.data.pairing.join.JoinAdminWire
import com.letta.mobile.data.pairing.join.JoinFixtures
import com.letta.mobile.data.pairing.join.JoinRefusalCode
import com.letta.mobile.data.pairing.join.JoinRequestCodec
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The pair.join.* routes take the approver from the serving connection and are gated on devices.approve. */
class JoinAdminHandlersTest {
    private val approverId = "aa".repeat(32)
    private val approver = AdminRpcRequestContext(
        authenticated = true,
        authenticatedEndpointId = approverId,
        pairedDevice = true,
        grantedCapabilities = IrohPeerCapabilities.CHAT_ROLE + IrohPeerCapabilities.DEVICES_APPROVE,
    )

    private class Fixture(scope: TestScope) {
        val network = InMemoryJoinNetwork()
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = { JoinFixtures.NOW_SEC * 1_000 })
        val router = AdminRpcRouter().also {
            val joins = PendingJoins(
                network.dialer(JoinFixtures.host), pairing, { JoinFixtures.host }, scope.backgroundScope,
                { JoinFixtures.NOW_SEC * 1_000 },
            )
            JoinAdminHandlers.register(it, joins)
        }
    }

    private suspend fun AdminRpcRouter.call(method: String, context: AdminRpcRequestContext, params: JsonObject): JsonObject =
        Json.parseToJsonElement(dispatch(AdminRpcInvocation("t", method, params, context))).jsonObject

    @Test
    fun admitThenConfirmSignsTheBrowserInWithTheApproversCeiling() = runTest {
        val fixture = Fixture(this)
        fixture.network.listen(JoinFixtures.browser)
        val admitted = fixture.router.call(
            JoinAdminWire.ADMIT, approver,
            buildJsonObject { put(JoinAdminWire.LINK, JoinRequestCodec.encode(JoinFixtures.request)) },
        )
        assertTrue(admitted.getValue("success").jsonPrimitive.boolean, admitted.toString())
        val result = admitted.getValue("result").jsonObject
        assertEquals(JoinFixtures.host.hex, result.getValue(JoinAdminWire.HOST_NODE_ID).jsonPrimitive.content)
        assertEquals(JoinFixtures.browser.hex, result.getValue(JoinAdminWire.BROWSER_NODE_ID).jsonPrimitive.content)

        val confirmed = fixture.router.call(
            JoinAdminWire.CONFIRM, approver,
            buildJsonObject {
                put(JoinAdminWire.PENDING_ID, result.getValue(JoinAdminWire.PENDING_ID).jsonPrimitive.content)
                put(JoinAdminWire.ACCESS, "desktop")
            },
        )
        val granted = confirmed.getValue("result").jsonObject.getValue(JoinAdminWire.CAPABILITIES).jsonArray
            .map { it.jsonPrimitive.content }.toSet()
        assertEquals(IrohPeerCapabilities.CHAT_ROLE, granted)
    }

    @Test
    fun aSessionWithoutAProvenDeviceCannotApprove() = runTest {
        val fixture = Fixture(this)
        fixture.network.listen(JoinFixtures.browser)
        val response = fixture.router.call(
            JoinAdminWire.ADMIT, AdminRpcRequestContext.Authenticated,
            buildJsonObject { put(JoinAdminWire.LINK, JoinRequestCodec.encode(JoinFixtures.request)) },
        )
        assertFalse(response.getValue("success").jsonPrimitive.boolean)
        assertEquals(JoinRefusalCode.NOT_ALLOWED, JoinRefusalCode.of(response.getValue("error").jsonPrimitive.content))
    }

    @Test
    fun opaqueProvenIdentityRemainsValidAtTheJoinBoundary() = runTest {
        val fixture = Fixture(this)
        val context = approver.copy(authenticatedEndpointId = "opaque-device")
        val response = fixture.router.call(JoinAdminWire.CANCEL, context, buildJsonObject { put(JoinAdminWire.PENDING_ID, "nope") })
        assertFalse(response.getValue("result").jsonObject.getValue(JoinAdminWire.CANCELLED).jsonPrimitive.boolean)
    }

    @Test
    fun cancelAnswersWhetherItEndedAWaitingSignIn() = runTest {
        val fixture = Fixture(this)
        val response = fixture.router.call(JoinAdminWire.CANCEL, approver, buildJsonObject { put(JoinAdminWire.PENDING_ID, "nope") })
        assertFalse(response.getValue("result").jsonObject.getValue(JoinAdminWire.CANCELLED).jsonPrimitive.boolean)
    }

    @Test
    fun theRoutesAreGatedOnDevicesApproveWhichAdminImplies() {
        JoinAdminWire.METHODS.forEach { method ->
            assertEquals(IrohPeerCapabilities.DEVICES_APPROVE, IrohPeerCapabilities.forAdminMethod(method), method)
            assertFalse(
                IrohPeerCapabilities.isAllowed(IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE, IrohPeerCapabilities.forAdminMethod(method)),
            )
            assertTrue(IrohPeerCapabilities.isAllowed(setOf(IrohPeerCapabilities.ADMIN_FULL), IrohPeerCapabilities.forAdminMethod(method)))
        }
        assertTrue(IrohPeerCapabilities.DEVICES_APPROVE in IrohPeerCapabilities.ALL)
        // The host gate keeps its own copies (the join package stays out of the host's import cycle): pin them to the wire.
        assertEquals(JoinAdminWire.APPROVE_CAPABILITY, IrohPeerCapabilities.DEVICES_APPROVE)
        assertTrue(JoinAdminWire.METHODS.all { it.startsWith(IrohPeerCapabilities.JOIN_METHOD_PREFIX) })
        assertEquals(IrohPeerCapabilities.ADMIN_FULL, IrohPeerCapabilities.forAdminMethod("pair.peer.revoke"))
    }
}

package com.letta.mobile.data.controller.node.iroh.join

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.InMemoryPairedPeerStore
import com.letta.mobile.data.controller.node.iroh.IrohPairingService
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.pairing.PairedHost
import com.letta.mobile.data.pairing.PairedHostStore
import com.letta.mobile.data.pairing.join.machine.ApproveFailure
import com.letta.mobile.data.pairing.join.machine.BrowserJoin
import com.letta.mobile.data.pairing.join.machine.BrowserJoinState
import com.letta.mobile.data.pairing.join.InMemoryJoinNetwork
import com.letta.mobile.data.pairing.join.JoinAccess
import com.letta.mobile.data.pairing.join.machine.JoinApproval
import com.letta.mobile.data.pairing.join.JoinFixtures
import com.letta.mobile.data.pairing.join.machine.JoinRefusal
import com.letta.mobile.data.pairing.join.machine.PhoneApproveState
import com.letta.mobile.data.repository.modelcontrol.AdminRpcInvoker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Browser QR login end to end over the in-memory transport: the browser shows its QR, a paired device
 * submits it to its host, both screens show the same six digits, the device approves, the host stores the
 * browser's grant, and the browser saves the host as its backend. The Iroh transport under the same
 * channels is covered by [IrohJoinTransportContractTest].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserQrLoginEndToEndTest {
    private val nowSec = JoinFixtures.NOW_SEC
    private val approverId = "aa".repeat(32)

    private class SavedHosts : PairedHostStore {
        val saved = mutableListOf<PairedHost>()

        override suspend fun saveAndActivate(host: PairedHost) {
            saved += host
        }
    }

    private inner class World(scope: TestScope) {
        val network = InMemoryJoinNetwork()
        val pairing = IrohPairingService(InMemoryPairedPeerStore(), nowMs = { nowSec * 1_000 })
        val router = AdminRpcRouter().also {
            JoinAdminHandlers.register(
                it,
                PendingJoins(network.dialer(JoinFixtures.host), pairing, { JoinFixtures.host }, scope.backgroundScope, { nowSec * 1_000 }),
            )
        }
        val approverContext = AdminRpcRequestContext(
            authenticated = true,
            authenticatedEndpointId = approverId,
            pairedDevice = true,
            grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
        )
        val rpc = AdminRpcInvoker { method, params ->
            val envelope = Json.parseToJsonElement(router.dispatch(AdminRpcInvocation("e2e", method, params, approverContext))).jsonObject
            if (!envelope.getValue("success").jsonPrimitive.boolean) error(envelope.getValue("error").jsonPrimitive.content)
            envelope["result"]
        }
        val hosts = SavedHosts()
        var nextByte = 0
        val browser = BrowserJoin(
            listen = { network.listen(JoinFixtures.browser) },
            onAdmitted = { host -> hosts.saveAndActivate(PairedHost(host.hex, host.hex)) },
            displayName = "Firefox on Linux",
            randomBytes = { size -> ByteArray(size) { (nextByte++).toByte() } },
            nowSec = { nowSec },
        )
        val approval = JoinApproval(rpc::invoke) { nowSec }
    }

    @Test
    fun aPairedDeviceSignsTheBrowserIn() = runTest {
        val world = World(this)
        backgroundScope.launch { world.browser.run() }
        runCurrent()
        val link = checkNotNull(world.browser.link) { "the browser shows a QR" }

        world.approval.submit(link)
        runCurrent()
        val confirming = assertIs<PhoneApproveState.Confirming>(world.approval.state.value)
        val waiting = assertIs<BrowserJoinState.Waiting>(world.browser.state.value)
        assertEquals(confirming.code, waiting.code, "both screens show the same six digits")
        assertEquals("Firefox on Linux", confirming.request.displayName)

        world.approval.approve(JoinAccess.CHAT)
        runCurrent()
        assertIs<PhoneApproveState.Done>(world.approval.state.value)
        assertIs<BrowserJoinState.Admitted>(world.browser.state.value)
        assertEquals(listOf(PairedHost(JoinFixtures.host.hex, JoinFixtures.host.hex)), world.hosts.saved)
        assertEquals("iroh://${JoinFixtures.host.hex}", world.hosts.saved.single().serverUrl)
        val peer = checkNotNull(world.pairing.peer(JoinFixtures.browser.hex))
        assertEquals(IrohPeerCapabilities.CHAT_ROLE, peer.capabilities)
    }

    @Test
    fun theBrowserSayingTheCodesDifferStopsTheSignIn() = runTest {
        val world = World(this)
        backgroundScope.launch { world.browser.run() }
        runCurrent()
        world.approval.submit(checkNotNull(world.browser.link))
        runCurrent()

        world.browser.codesDiffer()
        runCurrent()
        assertEquals(JoinRefusal.CODE_MISMATCH, assertIs<BrowserJoinState.Refused>(world.browser.state.value).reason)

        world.approval.approve(JoinAccess.CHAT)
        runCurrent()
        assertEquals(ApproveFailure.REFUSED_BY_BROWSER, assertIs<PhoneApproveState.Failed>(world.approval.state.value).reason)
        assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
        assertTrue(world.hosts.saved.isEmpty())
    }

    @Test
    fun theApproverCancellingTellsTheBrowserNo() = runTest {
        val world = World(this)
        backgroundScope.launch { world.browser.run() }
        runCurrent()
        world.approval.submit(checkNotNull(world.browser.link))
        runCurrent()

        world.approval.cancel()
        runCurrent()
        assertEquals(ApproveFailure.CANCELLED, assertIs<PhoneApproveState.Failed>(world.approval.state.value).reason)
        assertEquals(JoinRefusal.HOST_REFUSED, assertIs<BrowserJoinState.Refused>(world.browser.state.value).reason)
        assertFalse(world.pairing.isPaired(JoinFixtures.browser.hex))
    }

    @Test
    fun aPairingInviteIsNotMistakenForABrowserCode() {
        assertFalse(JoinApproval.isJoinCode("meridian://pair?q=letta-qr-v1.abc"))
        assertTrue(JoinApproval.isJoinCode("  meridian://join?t=letta-join-v1.x"))
        assertTrue(JoinApproval.isJoinCode("letta-join-v1.x"))
    }
}

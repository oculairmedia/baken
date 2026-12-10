package com.letta.mobile.data.controller.node.iroh.voice.v2.device

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.voice.host.v2.DeviceChangeReason
import com.letta.mobile.data.voice.host.v2.DeviceStanding
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class VoiceV2DeviceRoutesTest {
    @Test
    fun requestPayloadCannotReleaseAnotherPeersOwnership() = runTest {
        val router = AdminRpcRouter().also { VoiceV2DeviceRoutes().register(it) }
        suspend fun invoke(method: String, peer: String, claimedPeer: String = peer): String = router.dispatch(
            AdminRpcInvocation(
                requestId = "device-test",
                method = method,
                params = if (method == HostVoiceV2Wire.DEVICE_RELEASE) {
                    buildJsonObject { put("peer_id", claimedPeer) }
                } else null,
                context = AdminRpcRequestContext(
                    true, authenticatedEndpointId = peer, pairedDevice = true,
                    grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND),
                ),
            ),
        )
        assertTrue(invoke(HostVoiceV2Wire.DEVICE_SELECT, "owner").contains("\"state\":\"active\""))
        assertTrue(invoke(HostVoiceV2Wire.DEVICE_RELEASE, "other", "owner").contains("\"state\":\"standby\""))
        assertTrue(invoke(HostVoiceV2Wire.DEVICE_SELECT, "other").contains("voice.v2.standby"))
        assertTrue(invoke(HostVoiceV2Wire.DEVICE_STATE, "owner").contains("\"state\":\"active\""))
    }

    @Test
    fun aSelectWithTakeoverDisplacesTheOwnerAndTellsIt() = runTest {
        val told = mutableListOf<Triple<String, DeviceStanding, DeviceChangeReason>>()
        val devices = ActiveVoiceDevices({ told += Triple(it.peer, it.standing, it.reason) })
        val router = AdminRpcRouter().also { VoiceV2DeviceRoutes(devices).register(it) }
        suspend fun select(peer: String, takeover: Boolean?): String = router.dispatch(
            AdminRpcInvocation(
                requestId = "device-test", method = HostVoiceV2Wire.DEVICE_SELECT,
                params = takeover?.let { buildJsonObject { put("takeover", it) } },
                context = AdminRpcRequestContext(
                    true, authenticatedEndpointId = peer, pairedDevice = true,
                    grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND),
                ),
            ),
        )
        assertTrue(select("desktop", null).contains("\"state\":\"active\""))
        assertTrue(select("phone", false).contains("voice.v2.standby"))
        assertTrue(select("phone", true).contains("\"state\":\"active\""))
        assertTrue(devices.stand("desktop") is DeviceStand.Standby)
        assertTrue(Triple("desktop", DeviceStanding.STANDBY, DeviceChangeReason.TAKEN_OVER) in told, "$told")
    }
}

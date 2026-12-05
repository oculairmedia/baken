package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.ActiveVoiceDevices
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.InMemoryVoiceConversations
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceReply
import com.letta.mobile.data.controller.node.iroh.voice.v2.turn.VoiceTurns
import com.letta.mobile.data.controller.node.iroh.voice.v2.device.VoiceV2DeviceRoutes
import com.letta.mobile.data.voice.host.v2.HostVoiceV2Settings
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import com.letta.mobile.data.voice.host.v2.base.VoiceSettingsRevision
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.flowOf
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class VoiceV2ConfigurationRoutesTest {
    @Test
    fun capabilityIsOffWithoutAConfiguredVoiceServer(@TempDir directory: Path) = runTest {
        val router = AdminRpcRouter()
        VoiceV2Routes.forHost(directory, backgroundScope, { _, _ -> false }, {}).register(router)
        assertTrue(HostVoiceV2Wire.CAPABILITY !in router.featureCapabilities)
        assertTrue(HostVoiceV2Wire.LIVE_START !in router.registeredMethods)
        assertTrue(HostVoiceV2Wire.TURN_START !in router.registeredMethods)
    }

    @Test
    fun liveStateIsPeerScopedAndEndIsIdempotent() = runTest {
        val devices = ActiveVoiceDevices()
        val router = AdminRpcRouter()
        val conversations = InMemoryVoiceConversations()
        val busy = AtomicBoolean()
        VoiceLiveRoutes("ws://localhost:1234", backgroundScope).register(router, devices, busy, conversations) {
            HostVoiceV2Settings(revision = VoiceSettingsRevision("initial"))
        }
        VoiceTurnCoordinator(devices, backgroundScope, conversations, VoiceTurns { _, _, _, _ ->
            flowOf(VoiceReply.Finished(false))
        }, { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) }, busy).register(router)
        val context = AdminRpcRequestContext(
            authenticated = true,
            authenticatedEndpointId = "peer",
            pairedDevice = true,
            grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ, IrohPeerCapabilities.CHAT_SEND),
        )
        suspend fun call(method: String, key: String? = null, value: String = "") = router.dispatch(
            AdminRpcInvocation("test", method, key?.let { buildJsonObject { put(it, value) } }, context),
        )
        assertTrue(call(HostVoiceV2Wire.LIVE_STATE).contains("\"state\":\"none\""))
        assertTrue(call(HostVoiceV2Wire.LIVE_END, "call_id", "call-test").contains("\"success\":true"))
        assertTrue(call(HostVoiceV2Wire.LIVE_START).contains("voice.v2.standby"))
        assertTrue(call(HostVoiceV2Wire.TURN_CANCEL, "turn_id", "voice-test").contains("voice.v2.unknown_turn"))
    }

    @Test
    fun bootstrapAdminPassesVoicePeerChecks(@TempDir directory: Path) = runTest {
        val devices = ActiveVoiceDevices()
        val router = AdminRpcRouter()
        VoiceV2ConfigurationRoutes(directory).register(router)
        VoiceV2DeviceRoutes(devices).register(router)
        VoiceLiveRoutes("ws://localhost:1234", backgroundScope).register(
            router, devices, AtomicBoolean(), InMemoryVoiceConversations(),
        ) { HostVoiceV2Settings(revision = VoiceSettingsRevision("initial")) }
        val admin = AdminRpcRequestContext(
            authenticated = true,
            authenticatedEndpointId = "bootstrap",
            pairedDevice = false,
            grantedCapabilities = setOf(IrohPeerCapabilities.ADMIN_FULL),
        )
        suspend fun call(method: String, context: AdminRpcRequestContext = admin) = router.dispatch(
            AdminRpcInvocation("auth-test", method, null, context),
        )
        val readMethods = listOf(HostVoiceV2Wire.SETTINGS_GET, HostVoiceV2Wire.WAKE_CATALOG, HostVoiceV2Wire.DEVICE_STATE)
        val sendMethods = listOf(HostVoiceV2Wire.DEVICE_SELECT, HostVoiceV2Wire.DEVICE_RELEASE, HostVoiceV2Wire.LIVE_START)
        val readOnly = admin.copy(pairedDevice = true, grantedCapabilities = setOf(IrohPeerCapabilities.CHAT_READ))
        for (method in readMethods + sendMethods + HostVoiceV2Wire.SETTINGS_SET) {
            assertTrue(call(method, admin.copy(authenticated = false)).contains("forbidden"), method)
            assertTrue(call(method, admin.copy(authenticatedEndpointId = " ")).contains("forbidden"), method)
            assertTrue(call(method, readOnly.copy(pairedDevice = false)).contains("forbidden"), method)
        }
        for (method in sendMethods) assertTrue(call(method, readOnly).contains("forbidden"), method)
        for (method in readMethods) assertTrue(call(method).contains("\"success\":true"), method)
        assertTrue(call(HostVoiceV2Wire.LIVE_START).contains("voice.v2.standby"))
        assertTrue(call(HostVoiceV2Wire.DEVICE_SELECT).contains("\"state\":\"active\""))
        assertTrue(call(HostVoiceV2Wire.LIVE_START).contains("voice.consent_required"))
        assertTrue(call(HostVoiceV2Wire.DEVICE_RELEASE).contains("\"success\":true"))
        assertTrue(call(HostVoiceV2Wire.LIVE_START).contains("voice.v2.standby"))
    }

    @Test
    fun settingsAndCatalogUseTheHostStore(@TempDir directory: Path) = runTest {
        val router = AdminRpcRouter().also { VoiceV2ConfigurationRoutes(directory).register(it) }
        val read = setOf(IrohPeerCapabilities.CHAT_READ)
        suspend fun dispatch(method: String, grants: Set<String>, revision: String? = null): String = router.dispatch(
            AdminRpcInvocation(
                requestId = "configuration-test",
                method = method,
                params = revision?.let { buildJsonObject { put("expected_revision", it) } },
                context = AdminRpcRequestContext(
                    true, authenticatedEndpointId = "paired", pairedDevice = true, grantedCapabilities = grants,
                ),
            ),
        )
        assertTrue(dispatch(HostVoiceV2Wire.SETTINGS_GET, read).contains("\"revision\":\"initial\""))
        assertTrue(dispatch(HostVoiceV2Wire.SETTINGS_SET, read, "initial").contains("\"success\":false"))
        val admin = read + IrohPeerCapabilities.ADMIN_FULL
        assertTrue(dispatch(HostVoiceV2Wire.SETTINGS_SET, admin, "initial").contains("\"success\":true"))
        assertTrue(dispatch(HostVoiceV2Wire.SETTINGS_SET, admin, "initial").contains("voice.revision_conflict"))
        assertTrue(dispatch(HostVoiceV2Wire.WAKE_CATALOG, read).contains("\"success\":true"))
    }
}

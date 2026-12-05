package com.letta.mobile.data.controller.node.iroh.voice.v2.routes

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.IrohPeerCapabilities
import com.letta.mobile.data.voice.host.v2.base.HostVoiceV2Wire
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class VoiceV2ConfigurationRoutesTest {
    @Test
    fun settingsAndCatalogUseTheHostStore(@TempDir directory: Path) = runTest {
        val router = AdminRpcRouter().also { VoiceV2ConfigurationRoutes(directory).register(it) }
        val read = setOf(IrohPeerCapabilities.CHAT_READ)
        suspend fun dispatch(method: String, grants: Set<String>, revision: String? = null): String = router.dispatch(
            AdminRpcInvocation(
                requestId = "configuration-test",
                method = method,
                params = revision?.let { buildJsonObject { put("expected_revision", it) } },
                context = AdminRpcRequestContext(true, grantedCapabilities = grants),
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

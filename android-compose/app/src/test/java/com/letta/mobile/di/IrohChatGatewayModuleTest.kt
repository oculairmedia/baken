package com.letta.mobile.di

import com.letta.mobile.data.runtime.PermissionModeSettings
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.transport.api.NoOpChannelTransport
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** letta-mobile-ckmub.6.5.3: the Android binding resolves and talks through the session's channel transport. */
class IrohChatGatewayModuleTest {
    private class RecordingTransport : NoOpChannelTransport() {
        val rpcMethods = mutableListOf<String>()

        override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
            rpcMethods += method
            return AppServerInboundFrame.AdminRpcResponse(requestId = "req", success = true, result = JsonArray(emptyList()))
        }
    }

    @Test
    fun `bound gateway routes a call through the channel transport`() = runTest {
        val store = InMemorySecureSettingsStore()
        val transport = RecordingTransport()

        val controls = IrohChatGatewayModule.provideIrohApprovalControls(transport, PermissionModeSettings(store), store)
        try {
            val gateway = IrohChatGatewayModule.provideIrohAdminRpcChatGateway(transport, controls)

            assertNotNull(gateway)
            assertEquals(emptyList<Any>(), gateway.listLlmModels())
            assertEquals(listOf("model.list"), transport.rpcMethods)
        } finally {
            controls.close()
        }
    }
}

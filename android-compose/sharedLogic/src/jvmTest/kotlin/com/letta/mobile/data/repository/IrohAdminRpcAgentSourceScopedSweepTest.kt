package com.letta.mobile.data.repository

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AgentAdminHandlers
import com.letta.mobile.data.controller.node.iroh.FakeNativeClient
import com.letta.mobile.data.controller.node.iroh.LocalBackendAdminStore
import com.letta.mobile.data.controller.node.iroh.LocalBackendFixtureStore
import com.letta.mobile.data.controller.node.iroh.NativeReadTiers
import com.letta.mobile.data.objectverbs.binding.withDevicePins
import com.letta.mobile.data.storage.InMemorySecureSettingsStore
import com.letta.mobile.data.storage.MutableSettingsPreferencesEditor
import com.letta.mobile.data.storage.SettingsPreferencesSnapshot
import com.letta.mobile.data.storage.SettingsPreferencesStore
import com.letta.mobile.data.transport.api.NoOpChannelTransport
import com.letta.mobile.data.transport.appserver.AppServerInboundFrame
import com.letta.mobile.data.transport.appserver.appServerAdminRpcParams
import com.letta.mobile.util.Telemetry
import com.letta.mobile.util.TelemetryRecorder
import com.letta.mobile.util.numberOrNull
import com.letta.mobile.util.textOrNull
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The app's roster sweep ([IrohAdminRpcAgentSource.listAgents]) stops on an empty page, so a host that
 * answers a scoped device an empty first page leaves it with no agents. This drives the real sweep
 * against the real admin router (scoped context, host with more than one page of agents) and checks the
 * sweep ends complete: the scoped agent is returned and the completeness probe matches the scoped count.
 */
class IrohAdminRpcAgentSourceScopedSweepTest {
    private var telemetry: AutoCloseable? = null
    private var root: File? = null

    @BeforeTest
    fun installTelemetry() {
        telemetry = Telemetry.installRecorder(TelemetryRecorder())
    }

    @AfterTest
    fun cleanUp() {
        telemetry?.close()
        root?.deleteRecursively()
    }

    private val settings = CachedSettingsRepository(
        object : SettingsPreferencesStore {
            override val snapshots = emptyFlow<SettingsPreferencesSnapshot>()
            override suspend fun edit(block: suspend (MutableSettingsPreferencesEditor) -> Unit) = error("unused")
            override suspend fun clearAll() = Unit
        },
        InMemorySecureSettingsStore().withDevicePins(),
    )

    /** A device's channel transport to a host of [size] agents, paired with [scope] (null = unscoped). */
    private fun source(size: Int, scope: Set<String>?): IrohAdminRpcAgentSource {
        val dir = kotlin.io.path.createTempDirectory("scoped-sweep").toFile().also { root = it }
        (1..size).forEach { LocalBackendFixtureStore.writeAgent(dir, "agent-$it", name = "A$it") }
        val router = AdminRpcRouter()
        AgentAdminHandlers.register(
            router,
            controller = null,
            tiers = NativeReadTiers(
                nativeClient = FakeNativeClient(agentRosterSize = size),
                localBackendStore = LocalBackendAdminStore(dir, lmstudioBaseUrl = "http://e/v1"),
            ),
        )
        val transport = object : NoOpChannelTransport() {
            override suspend fun adminRpc(method: String, path: String, body: String?): AppServerInboundFrame.AdminRpcResponse {
                val reply = Json.parseToJsonElement(
                    router.dispatch(
                        AdminRpcInvocation(
                            requestId = "r",
                            method = method,
                            params = appServerAdminRpcParams(path, body),
                            context = AdminRpcRequestContext(authenticated = true, authorizedAgentIds = scope),
                        ),
                    ),
                ).jsonObject
                return AppServerInboundFrame.AdminRpcResponse(
                    requestId = "r",
                    success = reply.getValue("success").jsonPrimitive.content.toBoolean(),
                    result = reply["result"],
                    error = reply["error"]?.jsonPrimitive?.content,
                )
            }
        }
        return IrohAdminRpcAgentSource(transport, settings)
    }

    private fun event(name: String) = Telemetry.snapshot().last { it.name == name }

    @Test
    fun sweepOfADeviceScopedPastTheFirstPageEndsCompleteWithMatchingCount() = runTest {
        val agents = source(size = 434, scope = setOf("agent-400")).listAgents()

        assertEquals(listOf("agent-400"), agents.map { it.id.value })
        assertEquals("shortPage", event("roster.sweepStopped").attrs["stop"]?.textOrNull)
        val completeness = event("roster.completeness")
        assertEquals("match", completeness.attrs["completeness"]?.textOrNull)
        assertEquals(1, completeness.attrs["sweptSize"]?.numberOrNull)
        assertEquals(1, completeness.attrs["authoritativeCount"]?.numberOrNull)
    }

    @Test
    fun sweepOfAnUnscopedDeviceStillPagesTheWholeRosterAndMatches() = runTest {
        val agents = source(size = 120, scope = null).listAgents()

        assertEquals(120, agents.size)
        val completeness = event("roster.completeness")
        assertEquals("match", completeness.attrs["completeness"]?.textOrNull)
        assertEquals(120, completeness.attrs["authoritativeCount"]?.numberOrNull)
    }
}

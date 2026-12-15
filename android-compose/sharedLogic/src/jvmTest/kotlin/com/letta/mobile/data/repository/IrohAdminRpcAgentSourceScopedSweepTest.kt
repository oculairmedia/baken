package com.letta.mobile.data.repository

import com.letta.mobile.data.controller.node.iroh.AdminRpcInvocation
import com.letta.mobile.data.controller.node.iroh.AdminRpcRequestContext
import com.letta.mobile.data.controller.node.iroh.AdminRpcRouter
import com.letta.mobile.data.controller.node.iroh.AgentAdminHandlers
import com.letta.mobile.data.controller.node.iroh.FakeNativeClient
import com.letta.mobile.data.controller.node.iroh.LocalBackendAdminStore
import com.letta.mobile.data.controller.node.iroh.NativeReadTiers
import com.letta.mobile.data.model.LettaConfig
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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

    private fun row(n: Int, hidden: Boolean): JsonObject = buildJsonObject {
        put("id", "agent-$n")
        put("name", "A$n")
        if (hidden) put("hidden", true)
        // Newest run first: agent-1 ran least recently, so it is last in the App Server's order.
        put("last_run_completion", java.time.Instant.parse("2026-11-01T00:00:00Z").plusSeconds(n * 60L).toString())
    }

    /** A device's channel transport to a host of [size] agent files, of which agents 1..[visible] are listed and the rest hidden. */
    private fun source(
        size: Int,
        visible: Int,
        scope: Set<String>?,
        page: suspend (Int, AppServerInboundFrame.AdminRpcResponse) -> AppServerInboundFrame.AdminRpcResponse = { _, reply -> reply },
    ): IrohAdminRpcAgentSource {
        val dir = kotlin.io.path.createTempDirectory("scoped-sweep").toFile().also { root = it }
        val rows = (1..size).map { row(it, hidden = it > visible) }
        rows.forEach { agent ->
            val id = agent.getValue("id").jsonPrimitive.content
            val hidden = if (agent["hidden"] != null) ""","hidden":true""" else ""
            File(dir, "agents/$id.json").apply { parentFile.mkdirs() }
                .writeText("""{"id":"$id","name":"A","model":"lmstudio/opus-4-7","model_settings":{}$hidden}""")
        }
        val router = AdminRpcRouter()
        AgentAdminHandlers.register(
            router,
            controller = null,
            tiers = NativeReadTiers(
                nativeClient = FakeNativeClient(agentRows = rows),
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
                val response = AppServerInboundFrame.AdminRpcResponse(
                    requestId = "r",
                    success = reply.getValue("success").jsonPrimitive.content.toBoolean(),
                    result = reply["result"],
                    error = reply["error"]?.jsonPrimitive?.content,
                )
                return if (method == "agent.list") page(path.substringAfter("offset=").toInt(), response) else response
            }
        }
        return IrohAdminRpcAgentSource(transport, settings)
    }

    private fun event(name: String) = Telemetry.snapshot().last { it.name == name }

    @Test
    fun sweepOfADeviceScopedPastTheFirstPageEndsCompleteWithMatchingCount() = runTest {
        // The live host: 434 agent files, 147 listed, the rest hidden. agent-1 ran least recently, so it is the
        // 147th listed agent: page 3 of the host's order, and the only agent this device may see.
        val agents = source(size = 434, visible = 147, scope = setOf("agent-1")).listAgents()

        assertEquals(listOf("agent-1"), agents.map { it.id.value })
        assertEquals("shortPage", event("roster.sweepStopped").attrs["stop"]?.textOrNull)
        val completeness = event("roster.completeness")
        assertEquals("match", completeness.attrs["completeness"]?.textOrNull)
        assertEquals(1, completeness.attrs["sweptSize"]?.numberOrNull)
        assertEquals(1, completeness.attrs["authoritativeCount"]?.numberOrNull)
    }

    @Test
    fun sweepOfAnUnscopedDeviceStillPagesTheWholeRosterAndMatches() = runTest {
        val agents = source(size = 120, visible = 120, scope = null).listAgents()

        assertEquals(120, agents.size)
        val completeness = event("roster.completeness")
        assertEquals("match", completeness.attrs["completeness"]?.textOrNull)
        assertEquals(120, completeness.attrs["authoritativeCount"]?.numberOrNull)
    }

    @Test
    fun missingPagesAreFailuresEvenAfterAFullPage() = runTest {
        var missing = 0
        val source = source(size = 51, visible = 51, scope = null) { offset, reply ->
            if (offset == missing) reply.copy(result = null) else reply
        }
        for (offset in listOf(0, 50)) {
            missing = offset
            assertFailsWith<IllegalStateException> { source.listAgents() }
            val stop = Telemetry.snapshot().single {
                it.name == "roster.sweepStopped" && it.attrs["offset"]?.numberOrNull == offset
            }
            assertEquals("noResult", stop.attrs["stop"]?.textOrNull)
            assertEquals(offset, stop.attrs["mergedSize"]?.numberOrNull)
            assertTrue(Telemetry.snapshot().none { it.name == "roster.completeness" })
        }
        missing = -1
        assertEquals(51, source.listAgents().size)
    }

    @Test
    fun anEmptyAuthorizedRosterIsAuthoritative() = runTest {
        val source = source(size = 51, visible = 51, scope = setOf("agent-not-present"))
        assertEquals(emptyList(), source.listAgents())
        assertEquals("emptyPage", event("roster.sweepStopped").attrs["stop"]?.textOrNull)
    }

    @Test
    fun aRefusalDuringPaginationDoesNotReturnEarlierAuthorizedRows() = runTest {
        val source = source(size = 51, visible = 51, scope = null) { offset, reply ->
            if (offset == 0) reply else reply.copy(success = false, result = null, error = "permission_denied")
        }
        val failure = assertFailsWith<IllegalStateException> { source.listAgents() }
        assertEquals("permission_denied", failure.message)
    }

    @Test
    fun aConfigChangeDuringTheSweepInvalidatesTheResult() = runTest {
        val first = LettaConfig("host", LettaConfig.Mode.SELF_HOSTED, "iroh://" + "ab".repeat(32))
        settings.saveConfig(first)
        val source = source(size = 51, visible = 51, scope = null) { offset, reply ->
            if (offset > 0) settings.saveConfig(first.copy(serverUrl = "iroh://" + "cd".repeat(32)))
            reply
        }
        val failure = assertFailsWith<IllegalStateException> { source.listAgents() }
        assertEquals("Backend changed while reading the agent roster", failure.message)
        assertTrue(Telemetry.snapshot().none { it.name == "roster.completeness" })
    }
}

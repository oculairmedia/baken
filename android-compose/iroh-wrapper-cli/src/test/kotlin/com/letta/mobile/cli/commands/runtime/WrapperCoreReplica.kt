package com.letta.mobile.cli.commands.runtime

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.letta.mobile.cli.commands.AppServerServeIrohProductionWiringTest.EmptyClient
import com.letta.mobile.core.ffi.AddMemberRequest
import com.letta.mobile.core.ffi.MemberPreset
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.signAddMemberOp
import com.letta.mobile.data.controller.DefaultAppServerController
import com.letta.mobile.data.controller.node.iroh.FileIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.controller.node.iroh.IrohSecretKeyStores
import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.node.core.BakenCoreNative
import com.letta.mobile.data.node.core.CoreNodeHandle
import com.letta.mobile.data.node.core.CoreNodeSpec
import com.letta.mobile.data.node.core.CorePlatformHooks
import com.letta.mobile.data.node.core.PlatformSignals
import com.letta.mobile.data.node.core.UniffiCoreNode
import com.letta.mobile.data.node.core.runtime.AlwaysOnCore
import com.letta.mobile.data.node.core.runtime.RuntimeModelProfiles
import com.letta.mobile.data.node.placement.InputAdmission
import com.letta.mobile.data.node.placement.refusalFields
import com.letta.mobile.data.runtime.host.LocalAppServerHost
import com.letta.mobile.data.runtime.host.LocalAppServerLaunch
import com.letta.mobile.data.runtime.host.LocalAppServerLauncher
import com.letta.mobile.data.runtime.host.LocalAppServerProcess
import com.letta.mobile.runtime.BackendId
import com.letta.mobile.runtime.ConversationId
import com.letta.mobile.runtime.RuntimeEventPayload
import com.letta.mobile.runtime.RuntimeId
import com.letta.mobile.runtime.RuntimeRunStatus
import com.letta.mobile.runtime.TurnCommand
import com.letta.mobile.runtime.TurnInput
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue

/** A signed, replicated placement survives reopening the same store with the wrapper's actual controller. */
internal class WrapperCoreReplica(private val root: File, private val scope: CoroutineScope) {
    private val library = File(System.getProperty("bakenCoreLibrary")).also { check(it.isFile) }
    private val directory = root.resolve("store")
    private val signals = PlatformSignals(flowOf(true), emptyFlow())
    private val agent = AgentId("agent-wrapper-check")
    private val command = root.resolve("letta.js")
    private val status = root.resolve("explicit.status")
    private val digest = "ab".repeat(32)

    suspend fun verify() {
        val flags = object : CliktCommand(name = "wrapper-options") {
            val core by WrapperCoreOptions()
            override fun run() = Unit
        }
        flags.parse(listOf("--core-node", "--core-node-dir", directory.path))
        assertTrue(flags.core.enabled)
        val network = flags.core.network(null, "0")
        assertNull(network)
        check(command.createNewFile())
        root.resolve("package.json").writeText("""{"name":"@letta-ai/letta-code","version":"0.34.98"}""")
        status.writeText("lcp-patches applied=3 skipped=0 ids_sha256=$digest\n")

        withBindings("replica") { bindings ->
            val holder = replicate(bindings)
            val host = AlwaysOnCore(scope, bindings, directory, library, signals, network)
            val controller = DefaultAppServerController(EmptyClient)
            try {
                host.start(controller)
                assertNull(host.peerText())
                val denied = host.placement.admission(agent) as InputAdmission.Refused
                assertEquals(holder, denied.placement.holderNodeId)
                assertEquals(agent, denied.placement.agentId)
                assertEquals("active", denied.placement.state)
                val event = controller.runTurn(prompt()).toList().single().payload as RuntimeEventPayload.RunLifecycleChanged
                assertEquals(RuntimeRunStatus.Failed, event.status)
                assertEquals(denied.refusalFields(), Json.parseToJsonElement(checkNotNull(event.reason)))
            } finally {
                try {
                    withContext(NonCancellable) { withTimeout(20.seconds) { host.shutdown() } }
                } finally {
                    controller.close()
                }
            }
        }
    }

    private fun prompt() = TurnCommand(
        backendId = BackendId("iroh-node-server"),
        runtimeId = RuntimeId("iroh-node:${agent.value}:conv-1"),
        agentId = agent,
        conversationId = ConversationId("conv-1"),
        input = TurnInput.UserMessage("local-1", "test"),
    )

    private suspend fun replicate(bindings: WrapperCoreBindings): String {
        val spec = CoreNodeSpec(NodeClass.ALWAYS_ON, "headless", 1u, signals, bindings.create())
        val native = BakenCoreNative(spec) { library }
        check(native.load())
        val key = FileIrohSecretKeyStore(directory.resolve("iroh-core.key").path).loadOrCreate()
        val replica = native.create(directory.resolve(native.nodeIdOf(key)), key, scope)
        return replica.running {
            val info = replica.info()
            assertEquals("0.34.98", info.lettaCodeVersion)
            assertEquals(digest, info.runtimePatches.patchIdsSha256)
            val writer = IrohSecretKeyStores.generateKeyBytes()
            val holder = native.nodeIdOf(writer)
            val genesis = replica.membership().constellation
            val grant = AddMemberRequest(genesis, listOf(genesis), holder, MemberPreset.DesktopNode, "writer", 1uL)
            assertTrue(replica.addMembershipOps(listOf(signAddMemberOp(key, grant).envelope)))
            withBindings("writer") { owner ->
                val node = writerNode(owner, writer, replica)
                node.running {
                    val address = node.address()
                    assertEquals(holder, address.nodeId)
                    assertTrue(address.direct.isNotEmpty() && address.direct.all { it.startsWith("127.0.0.1:") })
                    assertNull(address.relay)
                    replica.connect(address)
                    node.createAgent(agent)
                    withTimeout(20.seconds) {
                        while (replica.placement(agent)?.gate != "not_holder") delay(50.milliseconds)
                    }
                    assertEquals(holder, replica.placement(agent)?.holderNodeId)
                }
            }
            holder
        }
    }

    private suspend fun writerNode(bindings: WrapperCoreBindings, key: ByteArray, replica: CoreNodeHandle) =
        UniffiCoreNode.create(
            NodeOptions(
                backendDir = bindings.backendDir().path,
                dataDir = root.resolve("writer-store").path,
                `class` = NodeClass.ALWAYS_ON,
                appVersion = "headless",
                workerThreads = 1u,
                constellation = replica.membership().constellation,
                membershipOps = replica.membershipOps().map { it.envelope },
                tickMs = 200uL,
                watchDebounceMs = 50uL,
            ),
            Transport.Iroh("127.0.0.1:0", listOf("none")),
            bindings.create().host,
            CorePlatformHooks(FixedIrohSecretKeyStore(key), signals, scope),
        )

    private suspend fun <T> CoreNodeHandle.running(block: suspend () -> T): T = use {
        try {
            start()
            block()
        } finally {
            withContext(NonCancellable) { withTimeout(20.seconds) { stop() } }
        }
    }

    private suspend fun withBindings(name: String, block: suspend (WrapperCoreBindings) -> Unit) {
        val backend = root.resolve(name).apply { check(mkdirs()) }
        val environment = mapOf(
            "LETTA_PATCH_STATUS_FILE" to status.path,
            RuntimeModelProfiles.CATALOG_ENV to "",
            RuntimeModelProfiles.BINDINGS_ENV to "",
        )
        LocalAppServerHost(
            launcher = LocalAppServerLauncher { _, _, _ -> ReadyProcess() },
            launch = { LocalAppServerLaunch(listOf(command.path), backend.path, environment) },
            readyz = { true },
            scope = scope,
        ).use { server ->
            server.acquire().use { block(WrapperCoreBindings(server, backend, command.path, status.path)) }
        }
    }

    /** Readiness is reported entirely in memory. No executable or socket backs this process. */
    private class ReadyProcess : LocalAppServerProcess {
        private val exit = CompletableDeferred<Int?>()
        override val stdout = flowOf("Listening on ws://127.0.0.1:40123")
        override val stderr = emptyFlow<String>()
        override val isAlive get() = !exit.isCompleted
        override suspend fun awaitExit() = exit.await()
        override fun kill() {
            exit.complete(0)
        }
    }
}

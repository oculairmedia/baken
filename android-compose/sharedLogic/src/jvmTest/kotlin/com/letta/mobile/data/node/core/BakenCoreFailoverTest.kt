package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.MemberStatus
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.PeerAddress
import com.letta.mobile.core.ffi.PlacementStatus
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.nodeIdOfSecretKey
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.model.AgentId
import java.io.File
import java.nio.file.Path
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

/** Two real core stores and QUIC endpoints. The runtime callback records starts without launching an App Server. */
class BakenCoreFailoverTest {
    @TempDir
    lateinit var directory: Path

    private val agent = AgentId("agent-loopback")
    private val files = mapOf(
        "agents/${encoded(agent.value)}.json" to """{"id":"${agent.value}","name":"Loopback"}""" + "\n",
        "conversations/${encoded("default:${agent.value}")}/messages.jsonl" to
            """{"type":"message","message":{"id":"m1","role":"user","content":"before failover"}}""" + "\n",
    )

    @AfterTest
    fun releaseStoreFiles(): Unit = runBlocking {
        // On Windows, SQLite can hold files briefly after the native runtime shuts down.
        withTimeout(20.seconds) {
            while (directory.toFile().listFiles().orEmpty().any { !it.deleteRecursively() }) delay(50.milliseconds)
        }
    }

    @Test
    fun aDirectReplicaTakesOverAfterHolderShutdownAndTheReturningNodeCatchesUp(): Unit = runBlocking {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to exercise native failover")
        val membership = signedMembership()
        val source = Desktop(directory.resolve("a").toFile(), 1, membership)
        val standby = Desktop(directory.resolve("b").toFile(), 2, membership)
        source.seed(files)
        withTimeout(120.seconds) {
            source.withNode(this) { a ->
                standby.withNode(this) { b ->
                    val first = source.startAndAttach(a)
                    standby.startAndAttach(b)
                    // B must maintain an outbound session so its own failed redial supplies the liveness evidence.
                    b.connect(first)
                    a.createAgent(agent)
                    source.awaitLaunch(agent)
                    val initial = a.activePlacement(source.id)
                    awaitReplica(a, b, initial)
                    assertFalse(standby.started.isCompleted)
                    for (path in files.keys) assertFalse(standby.backend.resolve(path).exists())

                    a.stop()
                    assertFalse(a.isRunning)
                    // A real failed QUIC dial can take longer than the signed fixture's two-second policy.
                    withTimeout(75.seconds) { standby.awaitLaunch(agent) }
                    val promoted = b.activePlacement(standby.id, initial.tipSeq + 2uL)
                    assertEquals(initial.epochN + 1uL, promoted.epochN)
                    for ((path, content) in files) assertEquals(content, standby.backend.resolve(path).readText())

                    // A's ephemeral port may change. Reopen its original store and dial B's still-live endpoint.
                    source.startAndAttach(a)
                    a.connect(standby.directAddress(b))
                    awaitReplica(b, a, promoted)
                }
            }
        }
    }

    private fun signedMembership(): JsonObject {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "scripts/ci/check-wire-contracts.py").isFile }
        val fixture = File(root, "docs/reference/contracts/membership/failover-membership-v1.json")
        return Json.parseToJsonElement(fixture.readText()).jsonObject
    }

    private fun encoded(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(text.encodeToByteArray())

    /** A claim alone advances the tip once. A successful holder also checkpoints after the runtime starts. */
    private suspend fun CoreNodeHandle.activePlacement(owner: CoreNodeId, minimumTip: ULong = 1uL): PlacementStatus =
        withTimeout(20.seconds) {
            var current = assertNotNull(placement(agent))
            while (current.tipSeq < minimumTip) {
                delay(50.milliseconds)
                current = assertNotNull(placement(agent))
            }
            assertEquals(owner.hex, current.holderNodeId)
            assertEquals(owner.hex, current.epochClaimant)
            assertEquals("active", current.state)
            assertEquals("active", current.gate)
            current
        }

    private suspend fun awaitReplica(owner: CoreNodeHandle, replica: CoreNodeHandle, expected: PlacementStatus) {
        withTimeout(20.seconds) {
            while (true) {
                val latest = assertNotNull(owner.placement(agent))
                assertEquals(expected.copy(tipSeq = latest.tipSeq), latest)
                assertTrue(latest.tipSeq >= expected.tipSeq)
                if (replica.placement(agent) == latest.copy(gate = "not_holder")) break
                delay(50.milliseconds)
            }
        }
    }

    private class Desktop(private val root: File, seed: Byte, membership: JsonObject) : RuntimeHost by NoRuntimeHost() {
        val backend = root.resolve("backend")
        val started = CompletableDeferred<AgentRuntimeSpec>()
        private val key = ByteArray(32) { seed }
        val id = CoreNodeId(nodeIdOfSecretKey(key))
        private val options = NodeOptions(
            backendDir = backend.path,
            dataDir = root.resolve("data").path,
            `class` = NodeClass.DESKTOP,
            appVersion = "test",
            workerThreads = 2u,
            constellation = membership.getValue("constellation").jsonPrimitive.content,
            membershipOps = membership.getValue("ops").jsonArray.map { it.jsonPrimitive.content.hexToByteArray() },
            tickMs = 100uL,
            watchDebounceMs = 50uL,
        )

        fun seed(files: Map<String, String>) {
            for ((path, content) in files) {
                val file = backend.resolve(path)
                file.parentFile.mkdirs()
                file.writeText(content)
            }
        }

        suspend fun withNode(scope: CoroutineScope, body: suspend (CoreNodeHandle) -> Unit) {
            val hooks = CorePlatformHooks(FixedIrohSecretKeyStore(key), PlatformSignals(emptyFlow(), emptyFlow()), scope)
            UniffiCoreNode.create(options, Transport.Iroh("127.0.0.1:0", emptyList()), this, hooks).use { node ->
                try {
                    body(node)
                } finally {
                    withContext(NonCancellable) { withTimeout(20.seconds) { node.stop() } }
                }
            }
        }

        suspend fun startAndAttach(node: CoreNodeHandle): PeerAddress {
            assertEquals(id, CoreNodeId(node.start()))
            val view = node.membershipViews().first()
            assertEquals(options.constellation, view.constellation)
            val member = view.members.single { it.nodeId == id.hex }
            assertEquals(MemberStatus.ACTIVE, member.status)
            assertTrue(member.capabilities.containsAll(listOf("node.execute", "node.replicate", "node.takeover", "store")))
            return directAddress(node)
        }

        suspend fun directAddress(node: CoreNodeHandle): PeerAddress {
            val address = node.address()
            assertEquals(id.hex, address.nodeId)
            assertNull(address.relay)
            assertTrue(address.direct.isNotEmpty())
            for (socket in address.direct) {
                assertEquals("127.0.0.1", socket.substringBeforeLast(':'))
                assertTrue(socket.substringAfterLast(':').toInt() in 1..65535)
            }
            return address
        }

        override fun info() = RuntimeInfo("0.34.98", listOf("lcp-memory-lf"), null, null, emptyList(), null)

        override suspend fun start(spec: AgentRuntimeSpec): String {
            started.complete(spec)
            return "ws://127.0.0.1:0"
        }

        suspend fun awaitLaunch(agent: AgentId) {
            val launch = started.await()
            assertEquals(agent.value, launch.agentId)
            assertEquals(backend.canonicalFile, File(launch.backendDir).canonicalFile)
        }
    }
}

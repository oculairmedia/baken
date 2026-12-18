package com.letta.mobile.data.node.core

import com.letta.mobile.core.ffi.AgentRuntimeSpec
import com.letta.mobile.core.ffi.CoreException
import com.letta.mobile.core.ffi.GenesisRequest
import com.letta.mobile.core.ffi.HostException
import com.letta.mobile.core.ffi.InProcessNetwork
import com.letta.mobile.core.ffi.NodeClass
import com.letta.mobile.core.ffi.NodeOptions
import com.letta.mobile.core.ffi.QuiesceOutcome
import com.letta.mobile.core.ffi.RuntimeHost
import com.letta.mobile.core.ffi.RuntimeInfo
import com.letta.mobile.core.ffi.Transport
import com.letta.mobile.core.ffi.signGenesisOp
import com.letta.mobile.data.controller.node.iroh.FixedIrohSecretKeyStore
import com.letta.mobile.data.node.info.IrohEd25519Verifier
import com.letta.mobile.data.node.info.NodeCoreBinding
import com.letta.mobile.data.node.info.NodeCoreBindingVerifier
import com.letta.mobile.data.node.info.NodeInfo
import com.letta.mobile.data.transport.identity.TransportPeerId
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * info-v1 "Core binding" across the real bridge: a `baken_core` node keyed with the shared vectors' core seed signs,
 * through the generated bindings and this package's adapter, exactly the binding `core-binding-vectors-v1.json` holds,
 * and the client verifier accepts it for that endpoint only. Runs where the library is built (see BakenCoreBridgeTest).
 */
class BakenCoreBindingContractTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir: File = Files.createTempDirectory("baken-core-binding").toFile()
    private val vectors: JsonObject = generateSequence(File(".").absoluteFile) { it.parentFile }
        .map { it.resolve("docs/reference/contracts/node.info/core-binding-vectors-v1.json") }
        .first { it.isFile }.readText().let { Json.parseToJsonElement(it).jsonObject }

    @BeforeTest
    fun requireLibrary() {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi with the ffi-release profile to run this")
    }

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun theRealCoreSignsTheVectorsBindingAndTheClientVerifiesIt(): Unit = runBlocking {
        val seed = vectors.text("core_seed_byte").toInt().toByte()
        val key = ByteArray(KEY_BYTES) { seed }
        val endpoint = TransportPeerId(vectors.text("endpoint_id"))
        node(key).use { core ->
            assertFailsWith<CoreException.NotRunning> { core.coreBinding(endpoint) }
            assertEquals(vectors.text("core_node_id"), core.start())

            val signed = core.coreBinding(endpoint)
            assertEquals(vectors.text("core_node_id"), signed.coreNodeId)
            assertEquals(vectors.text("signature"), signed.signature)

            val info = NodeInfo(coreBinding = NodeCoreBinding(signed.coreNodeId, signed.signature))
            val verifier = NodeCoreBindingVerifier(IrohEd25519Verifier)
            assertEquals(vectors.text("core_node_id"), verifier.verifiedCoreNodeId(endpoint, info))
            assertNull(verifier.verifiedCoreNodeId(TransportPeerId("ab".repeat(KEY_BYTES)), info))
            assertFailsWith<CoreException.InvalidArgument> { core.coreBinding(TransportPeerId("local-shell")) }
            core.stop()
        }
    }

    private fun node(key: ByteArray): CoreNodeHandle {
        val genesis = signGenesisOp(key, GenesisRequest("core", "home", ByteArray(CATALOG_ROOT_BYTES), 1uL))
        return UniffiCoreNode.create(
            NodeOptions(
                backendDir = File(dir, "backend").path,
                dataDir = File(dir, "data").path,
                `class` = NodeClass.DESKTOP,
                appVersion = "1.0.0",
                workerThreads = 2u,
                constellation = genesis.opId,
                membershipOps = listOf(genesis.envelope),
                tickMs = 200uL,
                watchDebounceMs = 50uL,
                bindings = null,
            ),
            Transport.InProcess(InProcessNetwork()),
            IdleHost,
            CorePlatformHooks(FixedIrohSecretKeyStore(key), PlatformSignals(emptyFlow(), emptyFlow()), scope),
        )
    }

    private fun JsonObject.text(field: String): String = getValue(field).jsonPrimitive.content

    /** A runtime host with nothing to run. */
    private object IdleHost : RuntimeHost {
        override fun info() = RuntimeInfo("0.34.98", null, null, null, emptyList(), null)

        override suspend fun start(spec: AgentRuntimeSpec): String = throw HostException.NotRunning()

        override suspend fun stop(agent: String) = Unit

        override suspend fun quiesce(agent: String, timeoutMs: ULong) = QuiesceOutcome.IDLE

        override suspend fun checkpoint(agent: String) = Unit

        override suspend fun abortTurn(agent: String) = Unit

        override fun endpoint(): String? = null
    }

    private companion object {
        const val KEY_BYTES = 32
        const val CATALOG_ROOT_BYTES = 16
    }
}

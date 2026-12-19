package ca.oculair.baken.data.controller.node.iroh.shellstate

import ca.oculair.baken.core.ffi.GenesisRequest
import ca.oculair.baken.core.ffi.HostException
import ca.oculair.baken.core.ffi.InProcessNetwork
import ca.oculair.baken.core.ffi.NodeClass
import ca.oculair.baken.core.ffi.NodeOptions
import ca.oculair.baken.core.ffi.QuiesceOutcome
import ca.oculair.baken.core.ffi.RuntimeHost
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.core.ffi.Transport
import ca.oculair.baken.core.ffi.AgentRuntimeSpec
import ca.oculair.baken.core.ffi.signGenesisOp
import ca.oculair.baken.data.controller.node.iroh.AdminRpcInvocation
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRequestContext
import ca.oculair.baken.data.controller.node.iroh.AdminRpcRouter
import ca.oculair.baken.data.controller.node.iroh.FixedIrohSecretKeyStore
import ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsPublisher
import ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsRouteSet
import ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsStore
import ca.oculair.baken.data.controller.node.iroh.pins.CatalogAgentPinsBackend
import ca.oculair.baken.data.controller.node.iroh.pins.InMemoryAgentPinsPersistence
import ca.oculair.baken.data.node.core.CoreNodeHandle
import ca.oculair.baken.data.node.core.CorePlatformHooks
import ca.oculair.baken.data.node.core.PlatformSignals
import ca.oculair.baken.data.node.core.UniffiCoreNode
import ca.oculair.baken.data.pins.wire.AgentPinsWire
import ca.oculair.baken.data.shellstate.wire.ShellStateWire
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * catalog-v1 §6.5: the host's shell-state and pins routes answer the same over both of their backends, the
 * host's own files and the catalog shell document its core writes. The shared script
 * `catalog-v1/shell/v1_wire.json` (also run against the Rust writer) goes through the real routes on each
 * backend, and every answer, push included, must match the script and the other backend.
 *
 * The catalog backend runs on a real core, the genesis node of a one-node constellation, so it runs only where
 * Gradle passes `bakenCore.libraryDir`, like the other bridge tests.
 */
class CatalogShellBackendsTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir: File = Files.createTempDirectory("catalog-shell-backends").toFile()
    private val script = Json.parseToJsonElement(contract("catalog-v1/shell/v1_wire.json")).jsonObject

    @AfterTest
    fun cleanUp() {
        scope.cancel()
        dir.deleteRecursively()
    }

    @Test
    fun theFileStoreAnswersEveryScriptStep() = runBlocking {
        val routes = Routes(ShellStateStore(InMemoryShellStatePersistence()) { CLOCK_MS }, AgentPinsStore(InMemoryAgentPinsPersistence()))
        assertEquals(expected(), routes.replay())
    }

    @Test
    fun theCatalogShellAnswersEveryScriptStepAsTheFileStoreDoes() = runBlocking {
        assumeTrue(System.getProperty("bakenCore.libraryDir") != null, "build core-ffi to run the catalog backend")
        val core = genesisCore()
        try {
            core.start()
            core.catalogShell.create()
            val routes = Routes(CatalogShellStateBackend(core.catalogShell), CatalogAgentPinsBackend(core.catalogShell))
            assertEquals(expected(), routes.replay())
        } finally {
            core.stop()
            core.close()
        }
    }

    /** The script's answers, with the push each accepted change must send. */
    private fun expected(): List<Pair<String, JsonElement>> = steps().map { step ->
        val expect = step.getValue("expect").jsonObject
        val answer = expect["error"] ?: buildJsonObject {
            put("document", expect.getValue("document"))
            put("pushed", expect.getValue("changed"))
        }
        step.getValue("name").jsonPrimitive.content to answer
    }

    private fun steps() = script.getValue("steps").jsonArray.map { it.jsonObject }

    /** Both v1 route sets over one pair of backends, as a host registers them. */
    private inner class Routes(shell: ShellStateBackend, pins: ca.oculair.baken.data.controller.node.iroh.pins.AgentPinsBackend) {
        private val pushes = mutableListOf<String>()
        private val router = AdminRpcRouter().also { router ->
            val shellPush = ShellStatePublisher(CoroutineScope(Dispatchers.Unconfined)) { Instant.EPOCH }.apply { attach { pushes += it } }
            val pinsPush = AgentPinsPublisher(CoroutineScope(Dispatchers.Unconfined)) { Instant.EPOCH }.apply { attach { pushes += it } }
            ShellStateRouteSet(shell, shellPush).register(router)
            AgentPinsRouteSet(pins, pinsPush).register(router)
        }

        suspend fun replay(): List<Pair<String, JsonElement>> = steps().map { step ->
            val method = if (step.getValue("op").jsonPrimitive.content == "propose") ShellStateWire.PROPOSE else AgentPinsWire.SET
            val before = pushes.size
            val client = step["client_id"]?.jsonPrimitive?.content ?: CLIENT
            val reply = call(method, step.getValue("params").jsonObject, client)
            val answer = reply["error"] ?: buildJsonObject {
                put("document", withoutClocks(reply.getValue("result")))
                put("pushed", pushes.size > before)
            }
            step.getValue("name").jsonPrimitive.content to answer
        }

        private suspend fun call(method: String, params: JsonObject, client: String): JsonObject {
            val context = AdminRpcRequestContext(authenticated = true, authenticatedEndpointId = client)
            return Json.parseToJsonElement(router.dispatch(AdminRpcInvocation("contract", method, params, context))).jsonObject
        }
    }

    private fun genesisCore(): CoreNodeHandle {
        val key = ByteArray(KEY_BYTES) { 1 }
        val genesis = signGenesisOp(key, GenesisRequest("host", "home", ByteArray(CATALOG_ROOT_BYTES) { 7 }, 1uL))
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
        const val CLOCK_MS = 1_700_000_000_000
        const val CLIENT = "endpoint-a"
        const val KEY_BYTES = 32
        const val CATALOG_ROOT_BYTES = 16

        /** A v1 document without each entry's clock, which differs by backend. */
        fun withoutClocks(document: JsonElement): JsonElement {
            val fields = document.jsonObject
            val entries = fields["entries"]?.jsonObject ?: return document
            val withoutClock = entries.mapValues { (_, entry) -> JsonObject(entry.jsonObject - "updated_at_ms") }
            return JsonObject(fields + ("entries" to JsonObject(withoutClock)))
        }

        fun contract(path: String): String {
            val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
                .first { File(it, "docs/reference/contracts/$path").isFile }
            return File(root, "docs/reference/contracts/$path").readText()
        }
    }
}

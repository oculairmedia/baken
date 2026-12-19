package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.core.ffi.ModelProfileBinding
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLaunch
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import ca.oculair.baken.data.runtime.host.LocalAppServerProcess
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir

/**
 * runtime-host-v1 RH-1, RH-9: what a platform binds is all a core node's runtime needs. The info
 * comes from the installed package beside the entry point (its version and the shipped patch boot
 * summary) and the profiles the launch environment binds; the runtime starts on the bound backend.
 */
class CoreNodeRuntimeBindingsTest {
    @TempDir
    lateinit var root: Path

    private open class Bindings(
        override val appServer: LocalAppServerHost,
        private val entryPoint: File?,
        private val backend: File,
        private val environment: Map<String, String>,
    ) : CoreNodeRuntimeBindings() {
        override val turns: AppServerTurnLedger = TurnLedgerRegistry()

        override fun backendDir(): File = backend

        override fun lettaEntryPoint(): File? = entryPoint

        override fun launchEnvironment(): Map<String, String> = environment
    }

    /** No process is ever launched: these tests read only what is installed. */
    private fun TestScope.idleAppServer() = LocalAppServerHost(
        launcher = LocalAppServerLauncher { _, _, _ -> error("not launched in this test") },
        launch = { error("not launched in this test") },
        readyz = { false },
        scope = backgroundScope,
    )

    @Test
    fun theInstalledPackageItsBootSummaryAndTheBoundProfilesAreTheRuntimeInfo() = runTest {
        val dir = root.resolve("node_modules/@letta-ai/letta-code").toFile().apply { mkdirs() }
        File(dir, "package.json").writeText("""{"name": "@letta-ai/letta-code", "version": "0.34.70"}""")
        File(dir, "lcp-patches.status").writeText("lcp-patches applied=3 skipped=1 ids_sha256=$DIGEST\n")
        val profiles = root.resolve("profiles.json").toFile().apply { writeText("""{"main": {}, "fast": {}}""") }
        val bound = root.resolve("bindings.json").toFile().apply { writeText("""{"main": {"handle": "lmstudio/x-main"}}""") }
        val environment = mapOf(
            RuntimeModelProfiles.CATALOG_ENV to profiles.path,
            RuntimeModelProfiles.BINDINGS_ENV to bound.path,
        )
        val backend = root.resolve("backend").toFile()

        val bindings = Bindings(idleAppServer(), File(dir, "letta.js"), backend, environment)

        assertEquals(
            RuntimeInfo("0.34.70", null, 3u, 1u, listOf("profile/main"), DIGEST, patchesFromFile = true),
            bindings.info.current(),
        )
        val runtime = bindings.create()
        assertEquals(backend, runtime.backendDir())
        val expected = ModelProfileBinding("profile/main", "lmstudio/x-main")
        assertEquals(listOf(expected), runtime.localBindings?.invoke()?.modelProfiles)
    }

    @Test
    fun relativeProfilesUseTheChildDirectoryAndAbsoluteBindingsStayAbsolute() = runTest {
        val cwd = root.resolve("child").toFile().apply { mkdirs() }
        File(cwd, "profiles.json").writeText("""{"main": {}}""")
        val bound = root.resolve("bindings.json").toFile().apply { writeText("""{"main": {"handle": "local/m"}}""") }
        val environment = mapOf(
            RuntimeModelProfiles.CATALOG_ENV to "profiles.json",
            RuntimeModelProfiles.BINDINGS_ENV to bound.absolutePath,
        )
        val server = idleAppServer()
        val bindings = object : Bindings(server, null, cwd, environment) {
            override fun launchWorkingDirectory(): File = cwd
        }

        assertEquals(listOf("profile/main"), bindings.info.current().models)
        val profiles = bindings.create().localBindings?.invoke()?.modelProfiles
        assertEquals(listOf(ModelProfileBinding("profile/main", "local/m")), profiles)
    }

    @Test
    fun runningChildPathsTakePrecedenceWithoutRewritingOperatorFiles() = runTest {
        val active = root.resolve("active").toFile().apply { mkdirs() }
        val catalog = File(active, "catalog.json").apply {
            writeText("""{"main": {"name":"Main","contextWindow":32768,"input":["text","image"]}}""")
        }
        val bindings = File(active, "local.json").apply {
            writeText("""{"main": {"handle":"local/m","model_settings":{"context_window_limit":4096}}}""")
        }
        val pending = root.resolve("pending").toFile().apply { mkdirs() }
        val nextCatalog = File(pending, "next-catalog.json").apply { writeText("""{"next":{}}""") }
        val nextBindings = File(pending, "next-local.json").apply { writeText("""{"next":{"handle":"local/n"}}""") }
        val originals = listOf(catalog, bindings, nextCatalog, nextBindings).associateWith { it.readBytes() }
        val child = LocalAppServerLaunch(
            command = listOf("fake"),
            backendDir = root.resolve("backend").toString(),
            workingDirectory = active.path,
            environment = mapOf(
                RuntimeModelProfiles.CATALOG_ENV to catalog.name,
                RuntimeModelProfiles.BINDINGS_ENV to bindings.name,
            ),
        )
        val preferences = mapOf(
            RuntimeModelProfiles.CATALOG_ENV to nextCatalog.name,
            RuntimeModelProfiles.BINDINGS_ENV to nextBindings.name,
        )

        fakeAppServer(child).use { server ->
            val configured = object : Bindings(server, null, File(child.backendDir), preferences) {
                override fun launchWorkingDirectory(): File = pending
            }
            val runtime = configured.create()
            assertEquals(listOf("profile/next"), runtime.host.info().models)
            server.acquire().use {
                assertEquals(listOf("profile/main"), runtime.host.info().models)
                val expected = ModelProfileBinding("profile/main", "local/m")
                assertEquals(listOf(expected), runtime.localBindings?.invoke()?.modelProfiles)
            }
        }
        originals.forEach { (file, bytes) -> assertContentEquals(bytes, file.readBytes(), file.name) }
    }

    private fun TestScope.fakeAppServer(child: LocalAppServerLaunch) = LocalAppServerHost(
        launcher = LocalAppServerLauncher { _, _, _ ->
            object : LocalAppServerProcess {
                private val exit = CompletableDeferred<Int?>()
                override val stdout = flowOf("Listening on ws://127.0.0.1:40123")
                override val stderr = emptyFlow<String>()
                override val isAlive: Boolean get() = !exit.isCompleted
                override suspend fun awaitExit(): Int? = exit.await()
                override fun kill() {
                    exit.complete(0)
                }
            }
        },
        launch = { child },
        readyz = { true },
        scope = backgroundScope,
        newToken = { "fixture-token" },
    )

    @Test
    fun aLoaderReadsItsOwnStatusOnEveryQueryEvenWhenThePackageShipsAStaleSummary() = runTest {
        val dir = root.resolve("letta-code").toFile().apply { mkdirs() }
        File(dir, "lcp-patches.status").writeText("lcp-patches applied=1 skipped=0 ids_sha256=$DIGEST")
        val status = root.resolve("runtime.status").toFile()
        val server = idleAppServer()
        val bindings = object : Bindings(server, File(dir, "letta.js"), root.toFile(), emptyMap()) {
            override fun patchStatusFile(): File = status
        }

        assertEquals(null, bindings.info.current().patchesApplied)
        status.writeText("lcp-patches applied=4 skipped=0 ids_sha256=$DIGEST")
        assertEquals(4u, bindings.info.current().patchesApplied)
    }

    @Test
    fun noInstallationReportsNothingItCannotSee() = runTest {
        val bindings = Bindings(idleAppServer(), null, root.toFile(), emptyMap())

        assertEquals(RuntimeInfo(null, null, null, null, emptyList(), null), bindings.info.current())
    }

    @Test
    fun aPackageWithoutAShippedSummaryHasNoPatchSet() = runTest {
        val dir = root.resolve("letta-code").toFile().apply { mkdirs() }
        File(dir, "package.json").writeText("""{"version": "0.34.70"}""")

        val info = Bindings(idleAppServer(), File(dir, "letta.js"), root.toFile(), emptyMap()).info.current()

        assertEquals(RuntimeInfo("0.34.70", null, null, null, emptyList(), null), info)
    }

    private companion object {
        const val DIGEST = "5f0c8f0c4a2bb3b5e9b7c1d2e3f405162738495a6b7c8d9e0f1a2b3c4d5e6f70"
    }
}

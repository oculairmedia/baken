package ca.oculair.baken.data.node.core

import ca.oculair.baken.core.ffi.ModelProfileBinding
import ca.oculair.baken.data.node.core.RuntimeHostFixture.name
import ca.oculair.baken.data.node.core.runtime.CoreNodeRuntimeBindings
import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.RuntimeProfileFiles
import ca.oculair.baken.data.runtime.host.LocalAppServerHost
import ca.oculair.baken.data.runtime.host.LocalAppServerLauncher
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir

/**
 * runtime-host-v1 RH-12a: the profile files a host writes for its one App Server hold this node's
 * model-profile bindings in RH-12's exact format, only the catalog fields the profile mod reads, never
 * a credential, and read back through [RuntimeModelProfiles] as the bindings they came from.
 */
class RuntimeProfileFilesTest {
    @TempDir
    lateinit var root: Path

    private val operatorCatalog = """
        {"main": {"name": "Main", "contextWindow": 200000, "maxTokens": 16000, "reasoning": true, "input": ["text", "image"],
                  "apiKey": "sk-catalog-SECRET", "baseUrl": "https://catalog.invalid"},
         "fast": {"name": "Fast", "contextWindow": "64000", "token": "tok-SECRET"},
         "spare": {}}
    """.trimIndent()

    private val operatorBindings = """
        {"main": {"handle": "lmstudio/x-main", "api_key": "sk-binding-SECRET",
                  "model_settings": {"context_window_limit": 4096, "api_key": "sk-settings-SECRET"}},
         "fast": {"handle": "openai/gpt-5.3-codex", "headers": {"Authorization": "Bearer SECRET"}},
         "loop": {"handle": "profile/main"},
         "stray": {"handle": "lmstudio/not-in-catalog"}}
    """.trimIndent()

    private class Bindings(
        override val appServer: LocalAppServerHost,
        private val environment: Map<String, String>,
        private val profiles: File?,
    ) : CoreNodeRuntimeBindings() {
        override val turns: AppServerTurnLedger = TurnLedgerRegistry()

        override fun backendDir(): File = File("backend")

        override fun lettaEntryPoint(): File? = null

        override fun launchEnvironment(): Map<String, String> = environment

        override fun runtimeProfileDirectory(): File? = profiles
    }

    private fun TestScope.idleAppServer() = LocalAppServerHost(
        launcher = LocalAppServerLauncher { _, _, _ -> error("not launched in this test") },
        launch = { error("not launched in this test") },
        readyz = { false },
        scope = backgroundScope,
    )

    private fun operatorEnvironment(): Map<String, String> {
        val operator = root.resolve("operator").toFile().apply { mkdirs() }
        return mapOf(
            RuntimeModelProfiles.CATALOG_ENV to File(operator, "catalog.json").apply { writeText(operatorCatalog) }.path,
            RuntimeModelProfiles.BINDINGS_ENV to File(operator, "bindings.json").apply { writeText(operatorBindings) }.path,
        )
    }

    @Test
    fun theBindingsFileIsByteForByteTheEnvTheCoreBuildsForEveryFixtureRow() {
        for (row in RuntimeHostFixture.rows("runtime_env")) {
            val profiles = row.getValue("bindings").jsonArray.map { it.jsonObject }
                .mapNotNull { binding ->
                    binding.getValue("key").jsonPrimitive.content.removePrefix("model_profile:")
                        .takeIf { it != binding.getValue("key").jsonPrimitive.content }
                        ?.let { ModelProfileBinding(it, binding.getValue("value").jsonPrimitive.content) }
                }
            val expected = row.getValue("env").jsonObject["BAKEN_MODEL_PROFILE_BINDINGS"]?.jsonPrimitive?.content ?: "{}"
            assertEquals(expected, RuntimeProfileFiles.bindingsJson(profiles), row.name)
        }
    }

    @Test
    fun theRuntimeReadsBackExactlyTheNodesBindings() = runTest {
        val written = root.resolve("runtime").toFile()
        val bindings = Bindings(idleAppServer(), operatorEnvironment(), written)

        val environment = bindings.profileLaunchEnvironment()

        assertEquals(
            mapOf(
                RuntimeModelProfiles.CATALOG_ENV to File(written, RuntimeProfileFiles.CATALOG_FILE).absolutePath,
                RuntimeModelProfiles.BINDINGS_ENV to File(written, RuntimeProfileFiles.BINDINGS_FILE).absolutePath,
            ),
            environment,
        )
        val runtime = bindings.create()
        assertEquals(mapOf("profile/fast" to "Fast", "profile/main" to "Main"), runtime.profileNames())
        val nodeBindings = runtime.localBindings?.invoke()?.modelProfiles
        val expected = listOf(
            ModelProfileBinding("profile/fast", "openai/gpt-5.3-codex"),
            ModelProfileBinding("profile/main", "lmstudio/x-main"),
        )
        assertEquals(expected, nodeBindings)
        val readBack = RuntimeModelProfiles.runnable(environment)
        assertEquals(expected.map { it.profile }, readBack)
        assertEquals(
            """{"fast":{"handle":"openai/gpt-5.3-codex"},"main":{"handle":"lmstudio/x-main"}}""",
            File(written, RuntimeProfileFiles.BINDINGS_FILE).readText(),
        )
        assertEquals(
            """{"fast":{"name":"Fast"},"main":{"contextWindow":200000,"input":["text","image"],"maxTokens":16000,""" +
                """"name":"Main","reasoning":true},"spare":{}}""",
            File(written, RuntimeProfileFiles.CATALOG_FILE).readText(),
        )
    }

    @Test
    fun noSecretOrUnknownFieldIsEverWritten() = runTest {
        val written = root.resolve("runtime").toFile()
        val environment = Bindings(idleAppServer(), operatorEnvironment(), written).profileLaunchEnvironment()

        val files = written.listFiles().orEmpty().filter(File::isFile)
        assertEquals(setOf(RuntimeProfileFiles.CATALOG_FILE, RuntimeProfileFiles.BINDINGS_FILE), files.map { it.name }.toSet())
        for (file in files) {
            val text = file.readText()
            for (leak in listOf("SECRET", "api_key", "apiKey", "token", "baseUrl", "headers", "Authorization", "model_settings")) {
                assertFalse(leak in text, "${file.name} carries $leak: $text")
            }
        }
        for (value in environment.values) assertFalse("SECRET" in value, value)
        val bindingFields = Json.parseToJsonElement(File(written, RuntimeProfileFiles.BINDINGS_FILE).readText()).jsonObject
            .values.flatMap { it.jsonObject.keys }.toSet()
        assertEquals(setOf("handle"), bindingFields)
    }

    /**
     * The real profile-provider mod, activated in node with the written files, registers the catalog's
     * profiles and resolves each bound one to its handle with no settings of the operator's file.
     */
    @Test
    fun theProfileModResolvesTheWrittenBindings() = runTest {
        val written = root.resolve("runtime").toFile()
        val environment = Bindings(idleAppServer(), operatorEnvironment(), written).profileLaunchEnvironment()
        val repo = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .first { File(it, "scripts/ci/check-wire-contracts.py").isFile }
        val mod = File(repo, "scripts/appserver/runtime-patches/mods/profile-provider.mjs").toURI()
        val script = """
            const activate = (await import("$mod")).default;
            let models;
            activate({ capabilities: { providers: true }, providers: { register: (_, p) => { models = p.models.map((m) => m.id); } } });
            const resolve = globalThis.__lcpResolveModelProfile;
            const out = { models, main: resolve("profile/main", {}), fast: resolve("profile/fast", {}) };
            try { resolve("profile/spare", {}); } catch (e) { out.spare = "unbound"; }
            console.log(JSON.stringify(out));
        """.trimIndent()
        assertEquals(
            """{"models":["fast","main","spare"],"main":{"handle":"lmstudio/x-main","modelSettings":{}},""" +
                """"fast":{"handle":"openai/gpt-5.3-codex","modelSettings":{}},"spare":"unbound"}""",
            runModule(script, environment),
        )
    }

    @Test
    fun nodePreservesQuotedImportsAndWindowsPaths() {
        val script = """
            const { win32 } = await import("node:path");
            console.log(win32.basename("C:\\Profile Files\\model bindings.json"));
        """.trimIndent()
        assertEquals("model bindings.json", runModule(script, emptyMap()))
    }

    private fun runModule(script: String, environment: Map<String, String>): String {
        val node = ProcessBuilder("node", "--version").runCatching { start().waitFor() == 0 }.getOrDefault(false)
        assumeTrue(node, "node is not on PATH")
        // Windows command-line parsing strips quotes from inline module source passed with -e.
        val process = ProcessBuilder("node", "--input-type=module", "-").apply {
            environment().putAll(environment)
            redirectErrorStream(true)
        }.start()
        process.outputStream.bufferedWriter().use { it.write(script) }
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(0, process.waitFor(), output)
        return output.lines().last()
    }

    @Test
    fun aHostThatWritesNoFilesLeavesTheLaunchEnvironmentAlone() = runTest {
        assertEquals(emptyMap(), Bindings(idleAppServer(), operatorEnvironment(), null).profileLaunchEnvironment())
    }

    @Test
    fun withoutOperatorFilesTheRuntimeGetsEmptyFilesAndRunsNoProfile() = runTest {
        val written = root.resolve("runtime").toFile()
        val environment = Bindings(idleAppServer(), emptyMap(), written).profileLaunchEnvironment()

        assertEquals("{}", File(written, RuntimeProfileFiles.BINDINGS_FILE).readText())
        assertEquals("{}", File(written, RuntimeProfileFiles.CATALOG_FILE).readText())
        assertEquals(emptyList(), RuntimeModelProfiles.runnable(environment))
    }

    @Test
    fun aRemovedBindingIsGoneFromTheNextSpawnsFile() = runTest {
        val written = root.resolve("runtime").toFile()
        val environment = operatorEnvironment()
        Bindings(idleAppServer(), environment, written).profileLaunchEnvironment()
        File(environment.getValue(RuntimeModelProfiles.BINDINGS_ENV)).writeText("""{"fast": {"handle": "openai/gpt-5.3-codex"}}""")

        val next = Bindings(idleAppServer(), environment, written).profileLaunchEnvironment()

        assertEquals(listOf("profile/fast"), RuntimeModelProfiles.runnable(next))
    }

    @Test
    fun aFailedWriteNamesNoFileRatherThanAStaleOne() = runTest {
        val blocker = root.resolve("not-a-directory").toFile().apply { writeText("x") }

        val environment = Bindings(idleAppServer(), operatorEnvironment(), blocker).profileLaunchEnvironment()

        assertEquals(RuntimeProfileFiles.NONE, environment)
        assertTrue(environment.values.all(String::isEmpty))
        assertEquals(emptyList(), RuntimeModelProfiles.runnable(environment))
    }
}

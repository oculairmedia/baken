package ca.oculair.baken.runtime.local

import ca.oculair.meridian.BuildConfig
import ca.oculair.baken.data.runtime.host.LettaCodeRuntimePatches
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class AndroidEmbeddedLettaCodeLaunchSpecTest {
    @Test
    fun `app server launch puts npm and the git-backed memfs helpers on the device path`() {
        val baseDir = tempDir("letta-launch-tools")
        val project = preparedProject(baseDir, withNpm = true)

        val env = project.androidLocalAppServerLaunch(
            networkBridge = AndroidNetworkBridgeEndpoint("http://127.0.0.1:4567", "android-bridge-token"),
            toolInstaller = FakeToolInstaller(availableCommands = setOf("curl", "node", "npm", "git")),
        ).environment
        val binDir = File(baseDir, "bin")

        assertEquals("pi", env["LETTA_LOCAL_BACKEND_EXECUTOR"])
        assertEquals("/system/bin/sh", env["SHELL"])
        assertTrue(env["PATH"].orEmpty().startsWith("${binDir.absolutePath}:"))
        assertEquals(File(project.projectDir, "node_modules/npm/bin/npm-cli.js").absolutePath, env["LETTA_NPM_CLI_JS"])
        assertEquals(File(binDir, "node").absolutePath, env["LETTA_NODE_BIN"])
        assertEquals(binDir.absolutePath, env["GIT_EXEC_PATH"])
        assertEquals("", env["GIT_TEMPLATE_DIR"])
        assertEquals("1", env["GIT_CONFIG_NOSYSTEM"])
        val disabledHooksPath = File(baseDir, "git-hooks-disabled").absolutePath
        assertTrue(File(project.homeDirectory, ".gitconfig").readText().contains("hooksPath = $disabledHooksPath"))
    }

    @Test
    fun `app server launch skips git setup when packaged git is unavailable`() {
        val baseDir = tempDir("letta-launch-no-git")
        val project = preparedProject(baseDir, withNpm = false)

        val env = project.androidLocalAppServerLaunch(
            networkBridge = AndroidNetworkBridgeEndpoint("http://127.0.0.1:4567", "android-bridge-token"),
            toolInstaller = FakeToolInstaller(availableCommands = setOf("bash", "curl", "node")),
        ).environment

        assertNull(env["GIT_EXEC_PATH"])
        assertFalse(File(project.homeDirectory, ".gitconfig").exists())
        assertNull(env["LETTA_NPM_CLI_JS"])
        assertTrue(env["PATH"].orEmpty().startsWith("${File(baseDir, "bin").absolutePath}:"))
    }

    @Test
    fun `model switches preserve API and OAuth logins`() {
        val backend = tempDir("provider-switch")
        val file = backend.resolve("providers/auth.json")
        file.parentFile.mkdirs()
        val original = """{"providers":{"a":{"auth":{"type":"api","key":"example"}},"b":{"auth":{"type":"oauth","refresh":"test"}}}}"""
        file.writeText(original)
        fun providers(text: String) = kotlinx.serialization.json.Json.parseToJsonElement(text).jsonObject.getValue("providers").jsonObject
        listOf("http://127.0.0.1:1234", "http://127.0.0.1:4567", "https://example.org/v1", "http://127.0.0.1:1234").forEach {
            backend.writeLocalProviderAuth(ProviderEndpoint(it, "test"))
            assertEquals(providers(original), providers(file.readText()) - "lc-lmstudio")
        }
    }

    @Test
    fun `an empty provider store is filled again`() {
        val backend = tempDir("provider-empty")
        val file = backend.resolve("providers/auth.json")
        file.parentFile.mkdirs()
        file.writeText("")
        backend.writeLocalProviderAuth(ProviderEndpoint("https://example.org", "test"))
        assertTrue("lc-lmstudio" in file.readText())
    }

    @Test
    fun `broken provider store is not overwritten`() {
        val backend = tempDir("provider-corrupt")
        val file = backend.resolve("providers/auth.json")
        file.parentFile.mkdirs()
        listOf("{", """{"providers":[]}""").forEach {
            file.writeText(it)
            assertTrue(runCatching { backend.writeLocalProviderAuth(ProviderEndpoint("https://example.org", "test")) }.isFailure)
            assertEquals(it, file.readText())
        }
    }

    @Test
    fun `local provider file points lc-lmstudio at the endpoint without a models list`() {
        val backendDir = tempDir("letta-provider-auth")

        backendDir.writeLocalProviderAuth(ProviderEndpoint("http://127.0.0.1:3456/v1", "loopback-token"))

        val provider = kotlinx.serialization.json.Json.parseToJsonElement(File(backendDir, "providers/auth.json").readText())
            .jsonObject.getValue("providers").jsonObject.getValue("lc-lmstudio").jsonObject
        assertEquals("lmstudio", provider.getValue("provider_type").jsonPrimitive.content)
        assertEquals("http://127.0.0.1:3456/v1", provider.getValue("base_url").jsonPrimitive.content)
        assertEquals("loopback-token", provider.getValue("auth").jsonObject.getValue("key").jsonPrimitive.content)
        assertFalse(provider.containsKey("models"))
    }

    @Test
    fun `app server launch runs letta js behind the compat preloads with the device environment`() {
        val baseDir = tempDir("letta-app-server-launch")
        val project = preparedProject(baseDir, withNpm = false)

        val launch = project.androidLocalAppServerLaunch(
            networkBridge = AndroidNetworkBridgeEndpoint("http://127.0.0.1:4567", "android-bridge-token"),
            toolInstaller = FakeToolInstaller(availableCommands = setOf("curl", "node", "git")),
        )
        val env = launch.environment

        assertEquals(
            "the host appends `server …`; node18-compat first, no device-tools preload",
            listOf("node", "--max-old-space-size=512", "--max-semi-space-size=16") +
                listOf("node18-compat.cjs", "regexp-polyfill.cjs", "android-network-polyfill.cjs", "child-node.cjs")
                    .flatMap { listOf("--require", File(project.projectDir, it).absolutePath) } +
                project.entrypoint.absolutePath,
            launch.command,
        )
        assertEquals(project.storageDirectory.absolutePath, launch.backendDir)
        assertEquals(project.workingDirectory.absolutePath, launch.workingDirectory)
        assertEquals("--max-old-space-size=512 --max-semi-space-size=16", env["NODE_OPTIONS"])
        assertEquals(project.homeDirectory.absolutePath, env["HOME"])
        assertEquals("http://127.0.0.1:4567", env["LETTA_ANDROID_NETWORK_BRIDGE_URL"])
        assertEquals("android-bridge-token", env["LETTA_ANDROID_NETWORK_BRIDGE_TOKEN"])
        assertEquals(File(baseDir, "bin").absolutePath, env["GIT_EXEC_PATH"])
        assertEquals(File(baseDir, "tmp").absolutePath, env["TMPDIR"])
        assertEquals(env["TMPDIR"], env["LETTA_ANDROID_RUNTIME_TMPDIR"])
        assertEquals("helpers run on the node CLI, not app_process", File(baseDir, "bin/node").absolutePath, env[CHILD_NODE_ENV])
        assertTrue(env.keys.none { it.startsWith("LMSTUDIO_") || it.startsWith("LETTA_ANDROID_ON_DEVICE_MODEL") })
        assertNull("the host owns the backend variables", env["LETTA_LOCAL_BACKEND_DIR"])
    }

    @Test
    fun `app server launch installs the shipped profile-provider mod in the config dir of the runtime`() {
        val baseDir = tempDir("letta-launch-profile-provider")
        val project = preparedProject(baseDir, withNpm = false)
        val shipped = File(project.projectDir, LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH).apply {
            parentFile.mkdirs()
            writeText("// profile-provider\n")
        }
        fun launch() = project.androidLocalAppServerLaunch(
            networkBridge = AndroidNetworkBridgeEndpoint("http://127.0.0.1:4567", "android-bridge-token"),
            toolInstaller = FakeToolInstaller(availableCommands = setOf("curl", "node")),
        )

        val env = launch().environment

        val installed = File(project.homeDirectory, ".letta/mods/${LettaCodeRuntimePatches.PROFILE_PROVIDER}")
        assertEquals("letta-code reads mods from \$HOME/.letta/mods", project.homeDirectory.absolutePath, env["HOME"])
        assertEquals("// profile-provider\n", installed.readText())
        assertNull("no mods-dir override moves it elsewhere", env[LettaCodeRuntimePatches.MODS_DIR_ENV])
        assertNull(env[LettaCodeRuntimePatches.CONFIG_DIR_ENV])
        assertEquals(
            "letta.js is patched at build time; no loader is imported",
            "--max-old-space-size=512 --max-semi-space-size=16",
            env["NODE_OPTIONS"],
        )

        // An app update that ships a newer mod replaces the installed copy on the next launch.
        shipped.writeText("// profile-provider v2\n")
        launch()
        assertEquals("// profile-provider v2\n", installed.readText())
        assertEquals(listOf(LettaCodeRuntimePatches.PROFILE_PROVIDER), installed.parentFile.list().orEmpty().toList())
    }

    @Test
    fun `compat trace is off by default so no shim hit reaches the runtime log`() {
        val baseDir = tempDir("letta-launch-no-trace")

        val env = traceLaunch(baseDir).environment

        assertNull(env["LETTA_COMPAT_TRACE"])
    }

    @Test
    fun `debug build turns the compat trace on when the switch file is present`() {
        // letta-mobile-by4vm.110.7.2: `adb shell run-as <pkg> touch files/embedded-lettacode/compat-trace`.
        assumeTrue("the switch exists only in a debug build", BuildConfig.DEBUG)
        val baseDir = tempDir("letta-launch-trace")
        File(baseDir, COMPAT_TRACE_SWITCH).writeText("")

        val env = traceLaunch(baseDir).environment

        assertEquals("node18-compat.cjs logs a shim hit only for exactly 1", "1", env["LETTA_COMPAT_TRACE"])
        assertEquals("the switch adds nothing else", "pi", env["LETTA_LOCAL_BACKEND_EXECUTOR"])
    }

    @Test
    fun `removing the switch file turns the compat trace off again on the next launch`() {
        assumeTrue("the switch exists only in a debug build", BuildConfig.DEBUG)
        val baseDir = tempDir("letta-launch-trace-off")
        val switch = File(baseDir, COMPAT_TRACE_SWITCH).apply { writeText("") }
        assertEquals("1", traceLaunch(baseDir).environment["LETTA_COMPAT_TRACE"])

        switch.delete()

        assertNull(traceLaunch(baseDir).environment["LETTA_COMPAT_TRACE"])
    }

    @Test
    fun `a build that is not a debug build never reads the compat trace switch`() {
        val baseDir = tempDir("letta-launch-trace-release")
        File(baseDir, COMPAT_TRACE_SWITCH).writeText("")

        assertEquals(emptyMap<String, String>(), compatTraceEnvironment(baseDir, debug = false))
        assertEquals(mapOf("LETTA_COMPAT_TRACE" to "1"), compatTraceEnvironment(baseDir, debug = true))
    }

    private fun traceLaunch(baseDir: File) = preparedProject(baseDir, withNpm = false).androidLocalAppServerLaunch(
        networkBridge = AndroidNetworkBridgeEndpoint("http://127.0.0.1:4567", "android-bridge-token"),
        toolInstaller = FakeToolInstaller(availableCommands = setOf("curl", "node")),
    )

    private fun preparedProject(baseDir: File, withNpm: Boolean): PreparedLettaCodeProject {
        val projectDir = File(baseDir, "nodejs-project").apply { mkdirs() }
        val entrypoint = File(projectDir, "letta.js").apply { writeText("") }
        if (withNpm) {
            File(projectDir, "node_modules/npm/bin").mkdirs()
            File(projectDir, "node_modules/npm/bin/npm-cli.js").writeText("")
        }
        return PreparedLettaCodeProject(
            projectDir = projectDir,
            entrypoint = entrypoint,
            workingDirectory = File(baseDir, "workdir"),
            storageDirectory = File(baseDir, "storage"),
            homeDirectory = File(baseDir, "home"),
        )
    }

    private fun tempDir(prefix: String): File =
        File(System.getProperty("java.io.tmpdir"), "$prefix-${System.nanoTime()}").apply { mkdirs() }

    private class FakeToolInstaller(
        private val availableCommands: Set<String>,
    ) : AndroidEmbeddedToolInstaller {
        override fun ensureBashLink(binDirectory: File) {
            File(binDirectory, "bash").apply {
                parentFile?.mkdirs()
                writeText("bash")
                setExecutable(true, false)
            }
        }

        override fun linkPackagedTool(
            binDirectory: File,
            commandName: String,
            libraryName: String,
            label: String,
        ): Boolean {
            if (commandName !in availableCommands) return false
            File(binDirectory, commandName).apply {
                parentFile?.mkdirs()
                writeText(libraryName)
                setExecutable(true, false)
            }
            return true
        }
    }
}

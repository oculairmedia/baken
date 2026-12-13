package com.letta.mobile.desktop.runtime

import com.letta.mobile.data.runtime.host.LettaCodeRuntimePatches
import com.letta.mobile.data.storage.SecureSettingsStore
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** letta-mobile-bzvro.5 (F05): heap, stable instance id and working directory of the child. */
class DesktopRuntimeLaunchSettingsTest {
    private val root = createTempDirectory("desktop-runtime-launch").toFile()

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
        DesktopRuntimeLaunchPreference.instanceId = null
        DesktopRuntimeLaunchPreference.workingDirectory = null
        DesktopRuntimeLaunchPreference.allowWindowsAutoReflection = false
    }

    private fun environmentFor(gigabytes: Long?, inherited: String? = null): Map<String, String> =
        desktopRuntimeLaunchContext(
            DesktopRuntimeLaunchInputs(
                totalMemoryBytes = gigabytes?.let { it * 1024L * 1024L * 1024L },
                instanceId = "install-1",
                workingDirectory = root,
                inheritedNodeOptions = inherited,
            ),
        ).environment

    @Test
    fun `git found off the inherited PATH is prepended to the child's PATH`() {
        val git = File(root, "Git/cmd")
        fun pathFor(extra: File?, inherited: String?) = desktopRuntimeLaunchContext(
            DesktopRuntimeLaunchInputs(
                totalMemoryBytes = null,
                instanceId = "install-1",
                workingDirectory = root,
                extraPathDirectory = extra,
                inheritedPath = inherited,
            ),
        ).environment["PATH"]

        assertNull(pathFor(null, "/usr/bin"), "no extra directory leaves the inherited PATH alone")
        assertEquals(git.absolutePath + File.pathSeparator + "/usr/bin", pathFor(git, "/usr/bin"))
        assertEquals(git.absolutePath, pathFor(git, null))
    }

    @Test
    fun `heap is half of memory with a four gigabyte floor`() {
        assertEquals("--max-old-space-size=4096", environmentFor(8)["NODE_OPTIONS"])
        assertEquals("--max-old-space-size=8192", environmentFor(16)["NODE_OPTIONS"])
        assertEquals("--max-old-space-size=32768", environmentFor(64)["NODE_OPTIONS"])
        assertEquals("--max-old-space-size=4096", environmentFor(4)["NODE_OPTIONS"], "small machines keep the floor")
        assertEquals("--max-old-space-size=4096", environmentFor(null)["NODE_OPTIONS"], "unknown memory keeps the floor")
    }

    @Test
    fun `inherited node options are kept and an explicit heap wins`() {
        assertEquals("--enable-source-maps --max-old-space-size=8192", environmentFor(16, "--enable-source-maps")["NODE_OPTIONS"])
        assertEquals("--max-old-space-size=1024", environmentFor(16, "--max-old-space-size=1024")["NODE_OPTIONS"])
    }

    @Test
    fun `environment carries the instance id and the working directory`() {
        val env = environmentFor(16)

        assertEquals("desktop-local:install-1", env["LETTA_LISTENER_INSTANCE_ID"])
        assertEquals(root.absolutePath, env["USER_CWD"])
        assertEquals("1", env["PERSIST_CWD"])
    }

    @Test
    fun `working directory falls back from preference to documents to home to temp`() {
        val home = File(root, "home").apply { mkdirs() }
        val documents = File(home, "Documents")
        val temp = File(root, "tmp").apply { mkdirs() }
        val preferred = File(root, "projects").apply { mkdirs() }

        assertEquals(preferred, resolveDesktopRuntimeWorkingDirectory(preferred, home, temp))
        assertEquals(home, resolveDesktopRuntimeWorkingDirectory(File(root, "gone"), home, temp), "no Documents yet")
        documents.mkdirs()
        assertEquals(documents, resolveDesktopRuntimeWorkingDirectory(null, home, temp))
        assertEquals(temp, resolveDesktopRuntimeWorkingDirectory(null, null, temp))
    }

    @Test
    fun `automatic dreams on windows are off until the user allows them`() {
        // letta-mobile-iczm7: letta-code skips automatic reflection on win32 without this switch.
        assertNull(environmentFor(16)[WINDOWS_AUTO_REFLECTION_ENV])
        val allowed = desktopRuntimeLaunchContext(
            DesktopRuntimeLaunchInputs(totalMemoryBytes = null, instanceId = "install-1", workingDirectory = root, allowWindowsAutoReflection = true),
        ).environment
        assertEquals("1", allowed[WINDOWS_AUTO_REFLECTION_ENV])

        val store = InMemoryStore()
        assertEquals(false, DesktopRuntimeLaunchSettings.readWindowsAutoReflection(store))
        DesktopRuntimeLaunchSettings.saveWindowsAutoReflection(store, allowed = true)
        assertEquals(true, DesktopRuntimeLaunchSettings.readWindowsAutoReflection(store))
        assertEquals(true, DesktopRuntimeLaunchPreference.allowWindowsAutoReflection)
    }

    @Test
    fun `only windows without the switch blocks automatic dreams`() {
        assertEquals(true, windowsBlocksAutoReflection("Windows 11", emptyMap()))
        assertEquals(false, windowsBlocksAutoReflection("Windows 11", mapOf(WINDOWS_AUTO_REFLECTION_ENV to "1")))
        assertEquals(false, windowsBlocksAutoReflection("Linux", emptyMap()))
        assertEquals(false, windowsBlocksAutoReflection("Mac OS X", emptyMap()))
    }

    @Test
    fun `instance id is minted once and stable across restarts`() {
        val store = InMemoryStore()
        var minted = 0
        val first = DesktopRuntimeLaunchSettings.loadOrCreateInstanceId(store) { "id-${++minted}" }
        val second = DesktopRuntimeLaunchSettings.loadOrCreateInstanceId(store) { "id-${++minted}" }

        assertEquals("id-1", first)
        assertEquals(first, second)
        assertEquals(1, minted)
    }

    @Test
    fun `saving a working directory validates it and applies it live`() {
        val store = InMemoryStore()
        val dir = File(root, "work").apply { mkdirs() }

        assertNotNull(DesktopRuntimeLaunchSettings.saveWorkingDirectory(store, File(root, "missing").path))
        assertNull(DesktopRuntimeLaunchSettings.readWorkingDirectory(store))

        assertNull(DesktopRuntimeLaunchSettings.saveWorkingDirectory(store, dir.path))
        assertEquals(dir.absolutePath, DesktopRuntimeLaunchSettings.readWorkingDirectory(store))
        assertEquals(dir, DesktopRuntimeLaunchPreference.workingDirectory)

        DesktopRuntimeLaunchSettings.resetWorkingDirectory(store)
        assertNull(DesktopRuntimeLaunchPreference.workingDirectory)
    }

    @Test
    fun `the child is spawned in the preferred directory with the launch environment`() {
        val work = File(root, "work").apply { mkdirs() }
        val installation = DesktopLettaCodeInstallation(File(root, "node.exe"), File(root, "letta.js"))

        val launch = desktopLocalAppServerLaunch(
            installation = installation,
            backendDirectory = File(root, "backend"),
            context = desktopRuntimeLaunchContext(DesktopRuntimeLaunchInputs(16L shl 30, "install-1", work)),
            patchStatusFile = File(root, "lcp-patches.status"),
        )

        assertEquals(listOf(installation.nodeExecutable.absolutePath, installation.lettaEntryPoint.absolutePath), launch.command)
        assertEquals(File(root, "backend").absolutePath, launch.backendDir)
        assertEquals(work.absolutePath, launch.workingDirectory)
        assertEquals("--max-old-space-size=8192", launch.environment["NODE_OPTIONS"])
        assertNull(launch.environment[LettaCodeRuntimePatches.CLI_PATH_ENV], "a runtime without the loader runs unpatched")
        assertNull(launch.environment[LettaCodeRuntimePatches.STATUS_FILE_ENV])
    }

    @Test
    fun `the patch loader shipped beside the runtime is registered for its own letta js`() {
        // A path with a space, as under Program Files: the import must stay one NODE_OPTIONS option.
        val resources = File(root, "Program Files/Baken/resources").apply { mkdirs() }
        val runtime = File(resources, "letta-code-runtime")
        val node = File(runtime, "node.exe").apply { touch() }
        val lettaJs = File(runtime, "node_modules/@letta-ai/letta-code/letta.js").apply { touch() }
        val patches = shippedPatches(File(resources, LettaCodeRuntimePatches.DIRECTORY))
        val installation = assertNotNull(
            DesktopLettaCodeRuntimeLocator.locate(
                DesktopRuntimeLocationInputs(
                    property = { null },
                    environment = { null },
                    resourcesRoot = resources,
                    isWindows = true,
                ),
            ),
        )
        assertEquals(DesktopLettaCodeInstallation(node, lettaJs), installation)
        assertEquals(patches, LettaCodeRuntimePatches.shippedBeside(installation.nodeExecutable))
        val status = File(root, "runtime/lcp-patches.status")

        val environment = desktopLocalAppServerLaunch(
            installation = installation,
            backendDirectory = File(root, "backend"),
            context = desktopRuntimeLaunchContext(DesktopRuntimeLaunchInputs(16L shl 30, "install-1", root)),
            patchStatusFile = status,
        ).environment

        val options = environment.getValue(LettaCodeRuntimePatches.NODE_OPTIONS_ENV).split(" ")
        val registerFile = File(patches, LettaCodeRuntimePatches.REGISTER)
        val register = registerFile.absoluteFile.toPath().toUri().toString()
        assertEquals(listOf("--import=$register", "--max-old-space-size=8192"), options)
        assertTrue(register.startsWith("file:///") && " " !in register, register)
        assertEquals(lettaJs.absolutePath, environment[LettaCodeRuntimePatches.CLI_PATH_ENV])
        assertEquals(status.absolutePath, environment[LettaCodeRuntimePatches.STATUS_FILE_ENV])
        assertEquals(
            "--import=$register --max-old-space-size=8192",
            LettaCodeRuntimePatches.loaderEnvironment(registerFile, lettaJs, "--import=$register --max-old-space-size=8192", status)
                .getValue(LettaCodeRuntimePatches.NODE_OPTIONS_ENV),
            "options that already import the loader are kept as they are",
        )

        // A runtime that ships only some of the files runs unpatched.
        File(patches, LettaCodeRuntimePatches.LOADER).delete()
        assertNull(LettaCodeRuntimePatches.shippedBeside(installation.nodeExecutable))
        val unpatched = desktopLocalAppServerLaunch(installation, File(root, "backend"), launchContext(), status).environment
        assertNull(unpatched[LettaCodeRuntimePatches.CLI_PATH_ENV])
        assertEquals("--max-old-space-size=8192", unpatched[LettaCodeRuntimePatches.NODE_OPTIONS_ENV])
    }

    @Test
    fun `the profile-provider mod is installed in the config dir of the runtime`() {
        val runtime = File(root, "resources/letta-code-runtime")
        val node = File(runtime, "node.exe").apply { touch() }
        val patches = shippedPatches(File(root, "resources/${LettaCodeRuntimePatches.DIRECTORY}"))
        val shippedMod = File(patches, LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH)
        val home = File(root, "home")
        val noEnvironment: (String) -> String? = { null }
        val status = File(root, "runtime/lcp-patches.status").apply { touch() }
        val logged = mutableListOf<String>()

        LettaCodeRuntimePatches.prepareLaunch(node, status, noEnvironment, home, logged::add)

        val mods = File(home, ".letta/mods")
        val installed = File(mods, LettaCodeRuntimePatches.PROFILE_PROVIDER)
        assertEquals(mods, LettaCodeRuntimePatches.globalModsDirectory(noEnvironment, home))
        assertContentEquals(shippedMod.readBytes(), installed.readBytes())
        assertEquals(listOf(LettaCodeRuntimePatches.PROFILE_PROVIDER), mods.list().orEmpty().toList(), "no temp file is left")
        assertFalse(status.exists(), "the boot summary of an earlier run is dropped before the spawn")
        assertEquals(emptyList<String>(), logged)

        // A newer shipped mod replaces the installed one on the next launch.
        shippedMod.writeText("// profile-provider v2\n")
        LettaCodeRuntimePatches.prepareLaunch(node, status, noEnvironment, home, logged::add)
        assertEquals("// profile-provider v2\n", installed.readText())

        // A runtime without patches still drops a stale boot summary, and says it runs unpatched.
        File(patches, LettaCodeRuntimePatches.REGISTER).delete()
        status.touch()
        LettaCodeRuntimePatches.prepareLaunch(node, status, noEnvironment, home, logged::add)
        assertFalse(status.exists())
        assertEquals(listOf("runtime patches: none ship with this runtime; letta.js runs unpatched"), logged)

        // The overrides of letta-code decide the directory, as in resolveDefaultGlobalModsDirectory.
        val configured = File(root, "config")
        val withConfigRoot = mapOf(LettaCodeRuntimePatches.CONFIG_DIR_ENV to configured.path)
        assertEquals(File(configured, "mods"), LettaCodeRuntimePatches.globalModsDirectory(withConfigRoot::get, home))
        File(configured, "extensions").mkdirs()
        assertEquals(File(configured, "extensions"), LettaCodeRuntimePatches.globalModsDirectory(withConfigRoot::get, home))
        val explicit = File(root, "explicit-mods")
        val withModsDir = withConfigRoot + (LettaCodeRuntimePatches.MODS_DIR_ENV to explicit.path)
        assertEquals(explicit, LettaCodeRuntimePatches.globalModsDirectory(withModsDir::get, home))
    }

    @Test
    fun `a build without the profile-provider mod is reported and left unpatched`() {
        val home = File(root, "home")
        val logged = mutableListOf<String>()

        LettaCodeRuntimePatches.installShippedProfileProvider(File(root, "absent/profile-provider.mjs"), { null }, home, logged::add)

        assertFalse(File(home, ".letta/mods").exists())
        assertEquals(1, logged.size)
        assertTrue(logged.single().startsWith("runtime patches: profile-provider mod not packaged at "), logged.single())
    }

    @Test
    fun `the repository ships every file the desktop runtime loads`() {
        val shipped = File("../../scripts/appserver/runtime-patches")
        assertTrue(LettaCodeRuntimePatches.isComplete(shipped), "missing under ${shipped.absolutePath}")
    }

    private fun launchContext() = desktopRuntimeLaunchContext(DesktopRuntimeLaunchInputs(16L shl 30, "install-1", root))

    private fun shippedPatches(directory: File): File {
        File(directory, LettaCodeRuntimePatches.REGISTER).apply { touch() }.writeText("import \"./letta-code-patch-loader.mjs\";\n")
        File(directory, LettaCodeRuntimePatches.LOADER).apply { touch() }.writeText("export async function load() {}\n")
        File(directory, LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH).apply { touch() }.writeText("// profile-provider\n")
        return directory
    }

    private fun File.touch() {
        parentFile.mkdirs()
        createNewFile()
    }

    private class InMemoryStore : SecureSettingsStore {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String, defaultValue: String?): String? = values[key] ?: defaultValue
        override fun putString(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
        override fun clear() = values.clear()
    }
}

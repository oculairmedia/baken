package ca.oculair.baken.data.node.managed

import ca.oculair.baken.data.node.core.runtime.RuntimeModelProfiles
import ca.oculair.baken.data.node.core.runtime.RuntimeProfileFiles
import ca.oculair.baken.data.runtime.host.LettaCodeRuntimePatches
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ManagedRuntimeProfilesTest {
    @Test
    fun missingBindingNamesProfile(): Unit = fixture { root, child ->
        root.resolve(RuntimeProfileFiles.CATALOG_FILE).writeText("""{"main":{}}""")
        val error = assertFailsWith<IllegalArgumentException> { stageManagedProfiles(root, child, child) }
        assertTrue(error.message.orEmpty().contains("profile main"))
    }

    @Test
    fun stagesProfilesModAndGateway(): Unit = fixture { root, child ->
        val patches = child.parentFile.parentFile.resolve(LettaCodeRuntimePatches.DIRECTORY)
        listOf(LettaCodeRuntimePatches.REGISTER, LettaCodeRuntimePatches.LOADER, LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH)
            .forEach { name -> patches.resolve(name).apply { parentFile.mkdirs(); writeText(name) } }
        root.resolve(RuntimeProfileFiles.CATALOG_FILE).writeText("""{"main":{"name":"Main"}}""")
        root.resolve(RuntimeProfileFiles.BINDINGS_FILE).writeText("""{"main":{"handle":"openai/test","opaque":"ignored"}}""")
        root.resolve("gateway").writeText("https://example.invalid/v1\nfixture-only\n")
        val env = stageManagedProfiles(root, child, child)
        assertEquals(listOf("profile/main"), RuntimeModelProfiles.runnable(env))
        assertEquals("""{"main":{"handle":"openai/test"}}""", File(env.getValue(RuntimeModelProfiles.BINDINGS_ENV)).readText())
        assertEquals("https://example.invalid/v1", env["OPENAI_BASE_URL"])
        assertEquals("fixture-only", env["OPENAI_API_KEY"])
        assertTrue(env.getValue("NODE_OPTIONS").contains(LettaCodeRuntimePatches.REGISTER))
        assertTrue(File(env.getValue("LETTA_CONFIG_DIR"), LettaCodeRuntimePatches.PROFILE_PROVIDER_PATH).isFile)
    }

    @Test
    fun noFilesLeaveEnvironmentUnchanged(): Unit = fixture { root, child ->
        assertTrue(stageManagedProfiles(root, child, child).isEmpty())
        assertTrue(root.list().orEmpty().isEmpty())
    }

    private fun fixture(block: (File, File) -> Unit) {
        val parent = Files.createTempDirectory("managed-profile-test").toFile()
        try {
            val root = parent.resolve("managed").apply { mkdir() }
            block(root, parent.resolve("runtime/bin/child"))
        } finally {
            parent.deleteRecursively()
        }
    }
}

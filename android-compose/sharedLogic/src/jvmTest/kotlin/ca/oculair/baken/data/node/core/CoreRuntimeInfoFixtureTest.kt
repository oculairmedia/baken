package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.node.core.runtime.CoreRuntimeInfo
import ca.oculair.baken.core.ffi.RuntimeInfo
import ca.oculair.baken.data.node.core.RuntimeHostFixture.countOrNull
import ca.oculair.baken.data.node.core.RuntimeHostFixture.name
import ca.oculair.baken.data.node.core.RuntimeHostFixture.textOrNull
import ca.oculair.baken.data.node.core.RuntimeHostFixture.texts
import ca.oculair.baken.data.node.info.RuntimePatchBootLine
import ca.oculair.baken.data.node.info.RuntimePatchSet
import ca.oculair.baken.data.node.info.RuntimePatchSetSource
import ca.oculair.baken.data.node.info.RuntimePatchStatusFileSource
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.io.TempDir

/**
 * runtime-host-v1 RH-9 from the host's side: what a host's letta-code version, boot summary and
 * model list become in the [RuntimeInfo] the core receives (core-node's fixture test takes it from
 * there to the parity string and node.info).
 */
class CoreRuntimeInfoFixtureTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun everyHostRowGivesItsRuntimeInfo() {
        val rows = RuntimeHostFixture.rows("runtime_info").filter { "host" in it }
        assertTrue(rows.isNotEmpty())
        for (row in rows) {
            val host = row.getValue("host").jsonObject
            val patches = if ("status_file" in host) {
                RuntimePatchStatusFileSource { host.textOrNull("status_file") }
            } else {
                RuntimePatchSetSource {
                    host.textOrNull("boot_summary")?.let(RuntimePatchBootLine::parse) ?: RuntimePatchSet.UNKNOWN
                }
            }
            val info = CoreRuntimeInfo(
                lettaCodeVersion = { host.textOrNull("letta_code_version") },
                patches = patches,
                models = { host.texts("models") },
            ).current()

            val expected = row.getValue("runtime_info").jsonObject
            assertEquals(
                RuntimeInfo(
                    lettaCodeVersion = expected.textOrNull("letta_code_version"),
                    patchIds = null,
                    patchesApplied = expected.countOrNull("patches_applied"),
                    patchesSkipped = expected.countOrNull("patches_skipped"),
                    models = expected.texts("models"),
                    patchIdsSha256 = expected.textOrNull("patch_ids_sha256"),
                    patchesFromFile = expected["patches_from_file"] == JsonPrimitive(true),
                ),
                info,
                row.name,
            )
        }
    }

    @Test
    fun theInstalledPackageNamesTheVersion() {
        val packageDir = directory.resolve("node_modules/@letta-ai/letta-code").createDirectories()
        val packageJson = packageDir.resolve("package.json")
        packageJson.writeText("""{"name": "@letta-ai/letta-code", "version": "0.34.70", "bin": {"letta": "letta.js"}}""")

        assertEquals("0.34.70", CoreRuntimeInfo.packageVersion(packageJson.toFile()))
        assertNull(CoreRuntimeInfo.packageVersion(packageDir.resolve("missing.json").toFile()))
        packageJson.writeText("""{"version": 34}""")
        assertNull(CoreRuntimeInfo.packageVersion(packageJson.toFile()))
        packageJson.writeText("not json")
        assertNull(CoreRuntimeInfo.packageVersion(packageJson.toFile()))
    }
}

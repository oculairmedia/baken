package ca.oculair.baken.desktop.startup

import ca.oculair.baken.data.node.core.policy.EmbeddedNodePolicy
import ca.oculair.baken.data.desktop.lifecycle.DesktopNodeClaim
import java.io.File
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class UpgradeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun legacyDesktopCannotClaimRecognizedManagedBackend() {
        val backend = root.resolve("backend").toFile()
        check(root.resolve("writer-v2").toFile().createNewFile())
        assertFalse(DesktopNodeClaim.acquire(backend))
        assertFalse(backend.exists())
    }

    @Test
    fun desktopNoDoubleStart() {
        val fixture = generateSequence(File(".").canonicalFile, File::getParentFile)
            .map { it.resolve("docs/reference/contracts/node/runtime-host-v3.json") }.first(File::isFile)
        val cases = Json.parseToJsonElement(fixture.readText()).jsonObject.getValue("desktop").jsonArray
        val actual = cases.associate { row ->
            val entry = row.jsonObject
            val case = entry.getValue("name").jsonPrimitive.content
            val setting = (entry["property"] ?: entry["env"])?.jsonPrimitive?.content
            val lifecycleFlag = setting in listOf("identity", "network")
            var lifecycle = 0
            var slices = 0
            val startIdentity = {
                lifecycle++
                check(entry["fails"] == null) { "Core could not start" }
            }
            val failure = runCatching {
                EmbeddedNodePolicy.startDesktopCore(setting, startIdentity.takeIf { lifecycleFlag }) {
                    if (entry.getValue("slice").jsonPrimitive.boolean) slices++
                }
            }.exceptionOrNull()
            assertEquals(entry["fails"] != null, failure != null, case)
            case to listOf(lifecycle, slices)
        }
        val expected = cases.associate { row ->
            val entry = row.jsonObject
            entry.getValue("name").jsonPrimitive.content to
                listOf(entry.getValue("lifecycle").jsonPrimitive.int, entry.getValue("slices").jsonPrimitive.int)
        }
        assertEquals(expected, actual)
    }
}

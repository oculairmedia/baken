package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.core.runtime.RuntimeModelProfiles
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir

/** runtime-host-v1 RH-9: the profile handles a node can run are the catalog's ids its bindings file binds. */
class RuntimeModelProfilesTest {
    @TempDir
    lateinit var root: File

    private val files = mapOf(
        "/cfg/profiles.json" to """{"main": {"name": "Main"}, "fast": {}, "vision": {}, "unbound": {}}""",
        "/cfg/bindings.json" to """
            {"main": {"handle": "lmstudio/x-main"}, "fast": {"handle": "openai/gpt-5.3-codex"},
             "vision": {"handle": "profile/main"}, "stray": {"handle": "lmstudio/stray"}, "unbound": {}}
        """.trimIndent(),
        "/cfg/broken.json" to "[1, 2]",
    )

    private fun read(path: String): JsonObject? = files[path]?.let { Json.parseToJsonElement(it) as? JsonObject }

    @Test
    fun onlyCatalogProfilesBoundToARealHandleRun() {
        val environment = mapOf(
            RuntimeModelProfiles.CATALOG_ENV to "/cfg/profiles.json",
            RuntimeModelProfiles.BINDINGS_ENV to "/cfg/bindings.json",
        )

        assertEquals(listOf("profile/fast", "profile/main"), RuntimeModelProfiles.runnable(environment, ::read))
    }

    @Test
    fun aMissingOrBrokenFileRunsNoProfile() {
        val catalog = RuntimeModelProfiles.CATALOG_ENV to "/cfg/profiles.json"
        assertEquals(emptyList(), RuntimeModelProfiles.runnable(mapOf(catalog), ::read))
        assertEquals(
            emptyList(),
            RuntimeModelProfiles.runnable(mapOf(catalog, RuntimeModelProfiles.BINDINGS_ENV to "/cfg/broken.json"), ::read),
        )
        assertEquals(
            emptyList(),
            RuntimeModelProfiles.runnable(mapOf(catalog, RuntimeModelProfiles.BINDINGS_ENV to "/cfg/none.json"), ::read),
        )
        assertEquals(emptyList(), RuntimeModelProfiles.runnable(emptyMap(), ::read))
    }

    @Test
    fun blankPathsNeverReachTheFileReader() {
        val valid = mapOf(
            RuntimeModelProfiles.CATALOG_ENV to "/cfg/profiles.json",
            RuntimeModelProfiles.BINDINGS_ENV to "/cfg/bindings.json",
        )
        for (key in valid.keys) {
            val profiles = RuntimeModelProfiles.runnable(valid + (key to "  ")) { path ->
                assertTrue(path.isNotBlank())
                read(path)
            }
            assertEquals(emptyList(), profiles, key)
        }
    }

    @Test
    fun malformedOrBlankInputInEitherFileRunsNoProfile() {
        for (invalid in listOf("""{"main":""", "  ")) {
            assertEquals(emptyList(), fromFiles(invalid, BINDINGS))
            assertEquals(emptyList(), fromFiles(CATALOG, invalid))
        }
        assertEquals(emptyList(), fromFiles(CATALOG, """{"main":{"handle":"   "}}"""))
    }

    @Test
    fun eitherFileCanReachOneMiBButNotExceedIt() {
        // Spaces keep each ASCII document valid JSON on both sides of the byte limit.
        val catalog = CATALOG.padEnd(1 shl 20)
        val bindings = BINDINGS.padEnd(1 shl 20)
        assertEquals(listOf("profile/main"), fromFiles(catalog, bindings))
        assertEquals(emptyList(), fromFiles(catalog + " ", BINDINGS))
        assertEquals(emptyList(), fromFiles(CATALOG, bindings + " "))
    }

    private fun fromFiles(catalog: String, bindings: String): List<String> {
        val profiles = File(root, "catalog.json").apply { writeText(catalog) }
        val local = File(root, "bindings.json").apply { writeText(bindings) }
        return RuntimeModelProfiles.runnable(
            mapOf(
                RuntimeModelProfiles.CATALOG_ENV to profiles.path,
                RuntimeModelProfiles.BINDINGS_ENV to local.path,
            ),
        )
    }

    private companion object {
        const val CATALOG = """{"main":{}}"""
        const val BINDINGS = """{"main":{"handle":"local/m"}}"""
    }
}

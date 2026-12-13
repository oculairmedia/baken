package com.letta.mobile.data.node.core

import com.letta.mobile.data.node.core.runtime.RuntimeModelProfiles
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** runtime-host-v1 RH-9: the profile handles a node can run are the catalog's ids its bindings file binds. */
class RuntimeModelProfilesTest {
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
}

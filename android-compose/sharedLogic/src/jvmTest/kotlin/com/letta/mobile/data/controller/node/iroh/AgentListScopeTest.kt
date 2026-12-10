package com.letta.mobile.data.controller.node.iroh

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `agent.list` / `agent.count` for a device paired with an agent scope.
 *
 * The roster order is the App Server's (letta-code 0.34.70 `listAgents`): hidden agents dropped, newest run first
 * (`last_run_completion`), an agent that never ran last. The fake enforces exactly that and, like the local backend,
 * has no offset concept. In these fixtures `agent-N` last ran N minutes after the epoch, so the roster reads
 * `agent-120, agent-119 ... agent-1, then the agents that never ran`: a low-numbered or never-run agent is far past page 1.
 */
class AgentListScopeTest {
    private val roots = mutableListOf<File>()

    @AfterTest
    fun cleanUp() {
        roots.forEach { it.deleteRecursively() }
    }

    private class Host(val router: AdminRpcRouter, val native: FakeNativeClient, val files: Int)

    private fun lastRun(n: Int): String = Instant.parse("2026-11-01T00:00:00Z").plusSeconds(n * 60L).toString()

    private fun row(id: String, lastRun: String?, hidden: Boolean? = null): JsonObject = buildJsonObject {
        put("id", id)
        put("name", "Name of $id")
        put("tags", JsonArray(emptyList()))
        put("model", "anthropic/claude-sonnet-5-5")
        hidden?.let { put("hidden", it) }
        lastRun?.let { put("last_run_completion", it) }
    }

    private fun ran(n: Int, hidden: Boolean? = null) = row("agent-$n", lastRun(n), hidden)

    private fun neverRan(id: String) = row(id, lastRun = null)

    /** A host whose agent files and App Server roster are [rows] (hidden rows are on disk but never listed). */
    private fun host(rows: List<JsonObject>, withStore: Boolean = true, fileName: (String) -> String = { it }): Host {
        val native = FakeNativeClient(agentRows = rows)
        val store = if (withStore) {
            val root = kotlin.io.path.createTempDirectory("agent-list-scope").toFile().also(roots::add)
            rows.forEach { agent ->
                val id = agent.getValue("id").jsonPrimitive.content
                val hidden = if (agent["hidden"]?.jsonPrimitive?.content == "true") ""","hidden":true""" else ""
                File(root, "agents/${fileName(id)}.json").apply { parentFile.mkdirs() }
                    .writeText("""{"id":"$id","name":"Name of $id","model":"lmstudio/opus-4-7","model_settings":{}$hidden}""")
            }
            LocalBackendAdminStore(root, lmstudioBaseUrl = "http://e/v1")
        } else {
            null
        }
        val router = AdminRpcRouter()
        AgentAdminHandlers.register(router, controller = null, tiers = NativeReadTiers(nativeClient = native, localBackendStore = store))
        return Host(router, native, rows.size)
    }

    private fun roster(size: Int) = (1..size).map { ran(it) } + neverRan("agent-never")

    /** [roster] with agents 10 and 11 hidden: on disk, never listed. */
    private fun rosterWithHidden(size: Int) = (1..size).map { ran(it, hidden = "agent-$it" in HIDDEN) } + neverRan("agent-never")

    private suspend fun call(host: Host, method: String, scope: Set<String>?, vararg params: Pair<String, String>): String =
        host.router.dispatch(
            AdminRpcInvocation(
                requestId = "t-1",
                method = method,
                params = buildJsonObject { params.forEach { (k, v) -> put(k, v) } },
                context = AdminRpcRequestContext(authenticated = true, authorizedAgentIds = scope),
            ),
        )

    private fun result(response: String) = Json.parseToJsonElement(response).jsonObject.also {
        assertTrue(it.getValue("success").jsonPrimitive.content.toBoolean(), "not a success: $response")
    }.getValue("result")

    private suspend fun page(host: Host, scope: Set<String>?, limit: Int, offset: Int): List<String> =
        result(call(host, "agent.list", scope, "limit" to "$limit", "offset" to "$offset"))
            .jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content }

    /** The pages a client sweep reads: advance by the page size, stop on a short or empty page. */
    private suspend fun sweep(host: Host, scope: Set<String>?, limit: Int): List<List<String>> {
        val pages = mutableListOf<List<String>>()
        var offset = 0
        while (pages.size < MAX_SWEEP_PAGES) {
            val next = page(host, scope, limit, offset)
            pages += next
            if (next.size < limit) break
            offset += next.size
        }
        return pages
    }

    private suspend fun count(host: Host, scope: Set<String>?) = result(call(host, "agent.count", scope))

    // 4. Characterization, written against origin/main first: an unscoped device keeps these bytes.
    @Test
    fun unscopedDeviceGetsTheSameBytesAsBefore() = runTest {
        for (withStore in listOf(true, false)) {
            val host = host((1..7).map { ran(it) }, withStore)
            fun wire(n: Int) = """{"id":"agent-$n","name":"Name of agent-$n","tags":[],""" +
                """"model":"anthropic/claude-sonnet-5-5","last_run_completion":"${lastRun(n)}"}"""
            suspend fun listed(offset: Int) = result(call(host, "agent.list", null, "limit" to "3", "offset" to "$offset")).toString()
            assertEquals("[${wire(5)},${wire(4)},${wire(3)}]", listed(2), "withStore=$withStore")
            assertEquals("[${wire(1)}]", listed(6), "withStore=$withStore")
            assertEquals("[]", listed(40), "withStore=$withStore")
            // No limit: the default page of 20 covers this roster.
            assertEquals(
                (7 downTo 1).map { "agent-$it" },
                result(call(host, "agent.list", null)).jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content },
            )
        }
    }

    @Test
    fun unscopedPagesOfALargeRosterAreContiguousAndComplete() = runTest {
        val host = host(roster(120))
        val pages = sweep(host, scope = null, limit = 50)
        assertEquals(listOf(50, 50, 21), pages.map { it.size })
        assertEquals((120 downTo 1).map { "agent-$it" } + "agent-never", pages.flatten())
    }

    @Test
    fun unscopedCountIsTheHostsAgentFileCount() = runTest {
        // Unchanged by this fix: the unscoped count is the store's file count (hidden agents included).
        val host = host(roster(120) + ran(200, hidden = true))
        assertEquals(JsonPrimitive(122), count(host, null))
    }

    // 1. Reachability: the scoped agent is past page 1 of the REAL order (newest run first), not of an id or file order.
    @Test
    fun scopedAgentsPastTheFirstPageOfTheAppServerOrderGetThemOnPageOne() = runTest {
        for (withStore in listOf(true, false)) {
            val host = host(roster(120), withStore)
            val unscopedFirstPage = page(host, scope = null, limit = 50, offset = 0)
            for (agent in listOf("agent-5", "agent-never")) {
                assertFalse(agent in unscopedFirstPage, "$agent must be past page 1 of the unscoped order")
                val why = "$agent's device (withStore=$withStore)"
                assertEquals(listOf(agent), page(host, setOf(agent), limit = 50, offset = 0), "page 1 of $why")
                assertEquals(listOf(listOf(agent)), sweep(host, setOf(agent), limit = 50), "a sweep returns it once, $why")
            }
        }
    }

    // 2. Several in-scope agents spread over the unscoped pages.
    @Test
    fun scopedPagesAreFullUntilTheLastAndOffsetsAdvanceOverTheScopedSet() = runTest {
        val expected = listOf(119, 101, 77, 60, 52, 51, 33, 20, 7).map { "agent-$it" } + "agent-never"
        val scope = expected.toSet()
        for (withStore in listOf(true, false)) {
            val host = host(roster(120), withStore)
            assertEquals(
                sweep(host, scope = null, limit = 50).flatten().filter { it in scope },
                expected,
                "the same relative order an unscoped device sees (withStore=$withStore)",
            )
            val pages = sweep(host, scope = scope, limit = 4)
            assertEquals(listOf(4, 4, 2), pages.map { it.size }, "page sizes (withStore=$withStore)")
            assertEquals(expected, pages.flatten(), "no duplicates, no gaps, same order (withStore=$withStore)")
            assertEquals(listOf("agent-51", "agent-33"), page(host, scope, limit = 2, offset = 5), "offset is over the scoped set")
            assertEquals(emptyList(), page(host, scope, limit = 4, offset = 10), "past the scoped set is empty")
        }
    }

    @Test
    fun scopedSweepReadsTheRosterOnceThroughTheHeldCache() = runTest {
        val host = host(roster(120))
        val scope = listOf(7, 20, 33, 51, 52, 60, 77, 101, 119).mapTo(HashSet()) { "agent-$it" }
        sweep(host, scope = scope, limit = 4)
        assertEquals(1, host.native.calls.count { it == "agent_list" }, "one held read for the sweep: ${host.native.calls}")
    }

    @Test
    fun scopedDeviceNeverGetsAnAgentTheHostDoesNotList() = runTest {
        // agent-9 is hidden (the App Server drops it) and agent-ghost does not exist.
        val host = host((1..10).map { ran(it, hidden = it == 9) })
        val scope = setOf("agent-3", "agent-9", "agent-ghost")
        assertEquals(listOf("agent-3"), page(host, scope, limit = 50, offset = 0))
    }

    // 3. agent.count is what agent.list serves this device: in-scope agents that exist and are not hidden.
    @Test
    fun scopedCountIsTheNumberOfVisibleInScopeAgentsThatExist() = runTest {
        val host = host(rosterWithHidden(120))
        val scope = setOf("agent-5", "agent-110", "agent-10", "agent-11", "agent-ghost")
        assertEquals(JsonPrimitive(2), count(host, scope), "agent-10, agent-11 hidden; agent-ghost does not exist")
        assertEquals(JsonPrimitive(0), count(host, emptySet()))
        assertEquals(JsonPrimitive(121), count(host, null), "unscoped is unchanged")
    }

    @Test
    fun scopedCountAgreesWithWhatTheScopedSweepServes() = runTest {
        val host = host(rosterWithHidden(120))
        val scopes = listOf(
            setOf("agent-2", "agent-64", "agent-99"),
            setOf("agent-10", "agent-64", "agent-never"),
            setOf("agent-10", "agent-11"),
        )
        for (scope in scopes) {
            val served = sweep(host, scope = scope, limit = 2).flatten()
            assertEquals(JsonPrimitive(served.size), count(host, scope), "scope $scope served $served")
        }
    }

    @Test
    fun scopeNamingAnotherAgentsEncodedFileNameCountsAndListsNothing() = runTest {
        // lc-local-backend may store an agent as agents/<base64url(id)>.json; that is not a second identity.
        val encoded = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("agent-3".toByteArray())
        val host = host((1..5).map { ran(it) }, fileName = { if (it == "agent-3") encoded else it })
        assertEquals(JsonPrimitive(1), count(host, setOf("agent-3")))
        assertEquals(JsonPrimitive(0), count(host, setOf(encoded)), "the file name is not an agent id")
        assertEquals(emptyList(), page(host, setOf(encoded), limit = 50, offset = 0))
    }

    private companion object {
        const val MAX_SWEEP_PAGES = 50
        val HIDDEN = setOf("agent-10", "agent-11")
    }
}

package com.letta.mobile.data.controller.node.iroh

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `agent.list` / `agent.count` for a device paired with an agent scope. The scope is applied before the
 * page is cut, so offsets and the count are over the agents the device may see, not over the whole roster.
 *
 * The roster fake honours only `limit` and has no offset concept, exactly like the local backend.
 */
class AgentListScopeTest {
    private val roots = mutableListOf<File>()

    @AfterTest
    fun cleanUp() {
        roots.forEach { it.deleteRecursively() }
    }

    private class Host(val router: AdminRpcRouter, val native: FakeNativeClient)

    /** A host holding `agent-1`..`agent-[size]` on disk and in the roster, with the held roster cache on. */
    private fun host(size: Int, withStore: Boolean = true): Host {
        val native = FakeNativeClient(agentRosterSize = size)
        val store = if (withStore) {
            val root = kotlin.io.path.createTempDirectory("agent-list-scope").toFile().also(roots::add)
            (1..size).forEach { LocalBackendFixtureStore.writeAgent(root, "agent-$it", name = "A$it") }
            LocalBackendAdminStore(root, lmstudioBaseUrl = "http://e/v1")
        } else {
            null
        }
        val router = AdminRpcRouter()
        AgentAdminHandlers.register(router, controller = null, tiers = NativeReadTiers(nativeClient = native, localBackendStore = store))
        return Host(router, native)
    }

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

    // 4. Characterization: written against origin/main first; an unscoped device keeps these bytes.
    @Test
    fun unscopedDeviceGetsTheSameBytesAsBefore() = runTest {
        for (withStore in listOf(true, false)) {
            val host = host(size = 7, withStore = withStore)
            assertEquals(
                """[{"id":"agent-3","name":"A3"},{"id":"agent-4","name":"A4"},{"id":"agent-5","name":"A5"}]""",
                result(call(host, "agent.list", null, "limit" to "3", "offset" to "2")).toString(),
                "withStore=$withStore",
            )
            assertEquals(
                """[{"id":"agent-7","name":"A7"}]""",
                result(call(host, "agent.list", null, "limit" to "3", "offset" to "6")).toString(),
                "withStore=$withStore",
            )
            assertEquals(
                "[]",
                result(call(host, "agent.list", null, "limit" to "3", "offset" to "40")).toString(),
                "withStore=$withStore",
            )
            // No limit: the lc-local-backend default page of 20 covers this roster.
            val unpaged = result(call(host, "agent.list", null)).jsonArray
            assertEquals((1..7).map { "agent-$it" }, unpaged.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        }
    }

    @Test
    fun unscopedPagesOfALargeRosterAreContiguousAndComplete() = runTest {
        val host = host(size = 120)
        val pages = sweep(host, scope = null, limit = 50)
        assertEquals(listOf(50, 50, 20), pages.map { it.size })
        assertEquals((1..120).map { "agent-$it" }, pages.flatten())
    }

    @Test
    fun unscopedCountIsTheWholeRoster() = runTest {
        assertEquals(JsonPrimitive(120), result(call(host(size = 120), "agent.count", null)))
    }

    // 1. The live defect: one agent beyond the first page.
    @Test
    fun deviceScopedToOneAgentPastTheFirstPageGetsItOnPageOne() = runTest {
        for (withStore in listOf(true, false)) {
            val host = host(size = 120, withStore = withStore)
            val first = page(host, scope = setOf("agent-100"), limit = 50, offset = 0)
            assertEquals(listOf("agent-100"), first, "page 1 of a scoped device (withStore=$withStore)")
            assertEquals(
                listOf(listOf("agent-100")),
                sweep(host, scope = setOf("agent-100"), limit = 50),
                "a sweep returns exactly the in-scope agent once (withStore=$withStore)",
            )
        }
    }

    // 2. Several in-scope agents spread over the unscoped pages.
    @Test
    fun scopedPagesAreFullUntilTheLastAndOffsetsAdvanceOverTheScopedSet() = runTest {
        val scope = setOf("agent-7", "agent-20", "agent-33", "agent-51", "agent-52", "agent-60", "agent-77", "agent-101", "agent-119")
        for (withStore in listOf(true, false)) {
            val host = host(size = 120, withStore = withStore)
            val unscopedOrder = sweep(host, scope = null, limit = 50).flatten().filter { it in scope }
            val pages = sweep(host, scope = scope, limit = 4)
            assertEquals(listOf(4, 4, 1), pages.map { it.size }, "page sizes (withStore=$withStore)")
            val all = pages.flatten()
            assertEquals(all.toSet().size, all.size, "no duplicates (withStore=$withStore)")
            assertEquals(unscopedOrder, all, "same relative order an unscoped device sees (withStore=$withStore)")
            assertEquals(scope, all.toSet(), "no gaps (withStore=$withStore)")
            assertEquals(listOf("agent-60", "agent-77"), page(host, scope, limit = 2, offset = 5), "offset is over the scoped set")
            assertEquals(emptyList(), page(host, scope, limit = 4, offset = 9), "past the scoped set is empty")
        }
    }

    @Test
    fun scopedSweepReadsTheRosterOnceThroughTheHeldCache() = runTest {
        val host = host(size = 120)
        val scope = setOf("agent-7", "agent-20", "agent-33", "agent-51", "agent-52", "agent-60", "agent-77", "agent-101", "agent-119")
        sweep(host, scope = scope, limit = 4)
        assertEquals(1, host.native.calls.count { it == "agent_list" }, "one held read for the whole scoped sweep: ${host.native.calls}")
    }

    @Test
    fun scopeNamingAnAgentThatDoesNotExistServesNothingForIt() = runTest {
        val host = host(size = 10)
        assertEquals(listOf("agent-3"), page(host, scope = setOf("agent-3", "agent-ghost"), limit = 50, offset = 0))
    }

    // 3. agent.count is what agent.list serves this device.
    @Test
    fun scopedCountIsTheNumberOfInScopeAgentsThatExist() = runTest {
        val host = host(size = 120)
        assertEquals(JsonPrimitive(3), result(call(host, "agent.count", setOf("agent-5", "agent-110", "agent-120", "agent-ghost"))))
        assertEquals(JsonPrimitive(0), result(call(host, "agent.count", emptySet())))
        assertEquals(JsonPrimitive(120), result(call(host, "agent.count", null)))
    }

    @Test
    fun scopedCountAgreesWithWhatTheScopedSweepServes() = runTest {
        val host = host(size = 120)
        val scope = setOf("agent-2", "agent-64", "agent-99")
        val served = sweep(host, scope = scope, limit = 2).flatten()
        assertEquals(JsonPrimitive(served.size), result(call(host, "agent.count", scope)))
    }

    private companion object {
        const val MAX_SWEEP_PAGES = 50
    }
}


package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.controller.node.iroh.records.FileWrapperRecordStore
import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The serving router copies registrations, while placement belongs to the registering node. */
@OptIn(ExperimentalCoroutinesApi::class)
class CronTriggerPlacementTest {
    private val owner = AgentId("agent-owner")
    private val caller = AdminRpcRequestContext(
        authenticated = true,
        authenticatedEndpointId = "peer",
        pairedDevice = true,
        grantedCapabilities = setOf(IrohPeerCapabilities.SCHEDULE_MANAGE),
    )
    private val scoped = caller.copy(authorizedAgentIds = setOf(owner.value))
    private val lookedUp = mutableListOf<String>()
    private val triggered = mutableListOf<String>()
    private val checked = mutableListOf<AgentId>()
    private var record: JsonObject? = task(owner)
    private var onRead: suspend () -> Unit = {}
    private var onTrigger: suspend () -> Unit = {}
    private var staleReply = false
    private val client = object : AppServerClient by FakeNativeClient() {
        override suspend fun cronGet(command: AppServerCommand.CronGet): AppServerInboundFrame.CronGetResponse {
            lookedUp += command.taskId
            onRead()
            return AppServerInboundFrame.CronGetResponse(
                if (staleReply) "previous" else command.requestId, true, found = record != null, task = record,
            )
        }

        override suspend fun cronTrigger(command: AppServerCommand.CronTrigger): AppServerInboundFrame.CronTriggerResponse {
            triggered += command.taskId
            onTrigger()
            return AppServerInboundFrame.CronTriggerResponse(command.requestId, true, found = true, task = record)
        }
    }
    private val host = AdminRpcRouter().also { CronAdminHandlers.register(it, client, FileWrapperRecordStore()) }
    private val serving = AdminRpcRouter().copyHandlersFrom(host)

    private fun task(agent: AgentId) = buildJsonObject {
        put("id", TASK)
        put("agent_id", agent.value)
    }

    private suspend fun trigger(context: AdminRpcRequestContext): JsonObject {
        val params = buildJsonObject {
            put("task_id", TASK)
            put("agent_id", owner.value)
        }
        val invocation = AdminRpcInvocation("request", "cron.trigger", params, context)
        return Json.parseToJsonElement(serving.dispatch(invocation)).jsonObject
    }

    private suspend fun assertDenied(context: AdminRpcRequestContext = caller) {
        val response = trigger(context)
        assertEquals(JsonPrimitive(false), response["success"])
        assertEquals(JsonPrimitive(AgentScopeGuard.DENIED), response["error"])
        assertTrue("result" !in response)
    }

    @Test
    fun withoutPlacementOnlyScopedRequestsLookUpTheOwner() = runTest {
        assertEquals(JsonPrimitive(true), trigger(caller)["success"])
        assertTrue(lookedUp.isEmpty())
        assertEquals(JsonPrimitive(true), trigger(scoped)["success"])
        assertEquals(listOf(TASK), lookedUp)
        assertEquals(listOf(TASK, TASK), triggered)
    }

    @Test
    fun copiedHandlerReadsTheLiveGateAndUsesTheNativeOwnerInsteadOfTheHint() = runTest {
        val other = AgentId("agent-other")
        record = task(other)
        host.triggerRefusal = { checked += it; REFUSAL }
        assertDenied(scoped)
        assertTrue(checked.isEmpty())
        val response = trigger(caller)
        assertEquals(JsonPrimitive(false), response["success"])
        assertEquals(JsonPrimitive(REFUSAL), response["error"])
        assertEquals(listOf(other), checked)
        assertTrue(triggered.isEmpty())

        host.triggerRefusal = { checked += it; null }
        record = task(owner)
        assertEquals(JsonPrimitive(true), trigger(scoped)["success"])
        assertEquals(listOf(other, owner, owner), checked)
        assertEquals(listOf(TASK), triggered)
    }

    @Test
    fun missingMalformedConflictingAndStaleOwnerEvidenceNeverReachesPlacement() = runTest {
        host.triggerRefusal = { checked += it; null }
        for (task in listOf(
            null,
            buildJsonObject { put("id", TASK) },
            buildJsonObject { put("id", TASK); put("agent_id", " ") },
            buildJsonObject { put("id", TASK); put("agent_id", 42) },
            buildJsonObject { put("id", "another-task"); put("agent_id", owner.value) },
            buildJsonObject { put("id", TASK); put("agent_id", owner.value); put("agentId", "someone-else") },
        )) {
            record = task
            assertDenied()
        }
        record = task(owner)
        staleReply = true
        assertDenied()
        assertTrue(checked.isEmpty())
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun bothOwnerReadsHaveTheSameBoundAndAnUnavailableOwnerFailsClosed() = runTest {
        host.triggerRefusal = { checked += it; null }
        onRead = { awaitCancellation() }
        assertDenied()
        assertEquals(OWNER_LOOKUP_TIMEOUT_MS, testScheduler.currentTime)
        assertTrue(checked.isEmpty())
        onRead = { if (checked.isNotEmpty()) awaitCancellation() }
        assertDenied()
        assertEquals(2 * OWNER_LOOKUP_TIMEOUT_MS, testScheduler.currentTime)
        assertEquals(listOf(owner), checked)
        onRead = { error("host read failed") }
        assertDenied()
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun aMoveDuringTheFinalOwnerReadPreventsDispatch() = runTest {
        var moved = false
        onRead = { if (checked.isNotEmpty()) moved = true }
        host.triggerRefusal = {
            checked += it
            if (moved) REFUSAL else null
        }
        val response = trigger(caller)
        assertEquals(JsonPrimitive(false), response["success"])
        assertEquals(JsonPrimitive(REFUSAL), response["error"])
        assertEquals(listOf(owner, owner), checked)
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun lossOfAccessDuringFinalAdmissionHidesAnyHolderAndPreventsDispatch() = runTest {
        for (refusal in listOf(null, REFUSAL)) {
            var live: AdminRpcRequestContext? = caller
            caller.refreshFromConnection = { live }
            var reads = 0
            host.triggerRefusal = {
                if (++reads == 1) null else {
                    yield()
                    live = null
                    refusal
                }
            }
            assertDenied()
            assertEquals(2, reads)
        }
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun reassignmentDuringPlacementHidesTheRefusalAndPreventsTriggering() = runTest {
        for (refusal in listOf(null, REFUSAL)) {
            record = task(owner)
            host.triggerRefusal = {
                yield()
                record = task(AgentId("reassigned"))
                refusal
            }
            assertDenied()
        }
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun aConnectionLostDuringLookupCannotAskAboutPlacement() = runTest {
        var live: AdminRpcRequestContext? = caller
        caller.refreshFromConnection = { live }
        onRead = { yield(); live = null }
        host.triggerRefusal = { checked += it; REFUSAL }
        assertDenied()
        assertTrue(checked.isEmpty())
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun lossOfGrantScopeOrIdentityDuringPlacementNeverLeaksTheHolderOrTriggers() = runTest {
        for (changed in listOf(
            null,
            scoped.copy(authenticated = false),
            scoped.copy(grantedCapabilities = emptySet()),
            scoped.copy(authorizedAgentIds = setOf("other")),
            scoped.copy(authenticatedEndpointId = "replacement"),
            scoped.copy(pairedDevice = false),
        )) {
            var live: AdminRpcRequestContext? = scoped
            scoped.refreshFromConnection = { live }
            host.triggerRefusal = {
                checked += it
                yield()
                live = changed
                REFUSAL
            }
            assertDenied(scoped)
        }
        assertEquals(6, checked.size)
        assertTrue(triggered.isEmpty())
    }

    @Test
    fun revocationOnTheFinalReadPreventsExecutionAndAChangedResultCannotExposeAnotherTask() = runTest {
        var live: AdminRpcRequestContext? = caller
        caller.refreshFromConnection = { live }
        host.triggerRefusal = { checked += it; null }
        onRead = { if (checked.isNotEmpty()) live = null }
        assertDenied()
        assertTrue(triggered.isEmpty())
        live = caller
        onRead = {}
        onTrigger = { record = task(AgentId("replacement")) }
        assertDenied()
        assertEquals(listOf(TASK), triggered)
    }

    private companion object {
        const val TASK = "task-scratch"
        const val REFUSAL = "not_holder: agent lives on holder"
    }
}

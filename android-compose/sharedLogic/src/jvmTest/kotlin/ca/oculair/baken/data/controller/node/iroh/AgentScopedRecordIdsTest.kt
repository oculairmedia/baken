package ca.oculair.baken.data.controller.node.iroh

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * An agent-scoped paired device must not reach another agent's records through a method that names the record by an
 * id of its own instead of by its agent: a memory block (`block.get` takes an id that is a hash of agent and label
 * anyone can compute, `block.list` serves every agent's blocks) or a scheduled task (`cron.*`, `schedule.*` take a
 * task id; `cron.list` serves every agent's tasks). Driven through the real router and the real handlers, with the
 * capabilities the `desktop` invite role grants (it holds memory.read and schedule.manage), scoped to one agent.
 */
class AgentScopedRecordIdsTest {
    private val root: File = Files.createTempDirectory("scoped-record-ids").toFile()

    private val scopedDesktop = AdminRpcRequestContext(
        authenticated = true,
        authorizedConversationIds = IrohPeerCapabilities.conversationScope(IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE, null),
        authorizedAgentIds = setOf(MINE),
        grantedCapabilities = IrohPeerCapabilities.DEFAULT_DESKTOP_ROLE,
    )

    @AfterTest
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun aScopedDeviceCannotReadAnotherAgentsMemoryBlockByItsComputableId() = runTest {
        val router = blockRouter()
        val foreign = router.call("block.get", obj("block_id" to LocalBackendBlockReader.blockIdFor(OTHER, "human")))
        assertEquals(false, foreign.ok, "$foreign")
        assertEquals(AgentScopeGuard.DENIED, foreign.error)

        val unknown = router.call("block.get", obj("block_id" to "block-000000000000000000000000"))
        assertEquals(AgentScopeGuard.DENIED, unknown.error, "an id the host cannot place is denied like a foreign one")

        val own = router.call("block.get", obj("block_id" to LocalBackendBlockReader.blockIdFor(MINE, "human")))
        assertEquals("mine human", own.result.jsonObject.getValue("value").jsonPrimitive.content, "$own")

        val unscoped = router.call("block.get", obj("block_id" to LocalBackendBlockReader.blockIdFor(OTHER, "human")), OWNER)
        assertEquals("other human", unscoped.result.jsonObject.getValue("value").jsonPrimitive.content, "the owner still reads it")
    }

    @Test
    fun aScopedDevicesBlockListIsItsOwnAgentsBlocksWithTheirOwnTotal() = runTest {
        val router = blockRouter()
        val page = router.call("block.list", obj()).result.jsonObject
        val values = page.getValue("blocks").jsonArray.map { it.jsonObject.getValue("value").jsonPrimitive.content }
        assertEquals(listOf("mine human", "mine persona"), values.sorted(), "$page")
        assertEquals(2, page.getValue("total").jsonPrimitive.int)
        assertEquals(false, page.getValue("has_more").jsonPrimitive.boolean)

        val everything = router.call("block.list", obj(), OWNER).result.jsonObject
        assertEquals(4, everything.getValue("total").jsonPrimitive.int, "the owner still lists every agent's blocks")
    }

    @Test
    fun aScopedDeviceCannotReadOrChangeAnotherAgentsScheduledTaskByItsId() = runTest {
        val client = CronClient()
        val router = cronRouter(client)
        val byTaskId = listOf("cron.get", "cron.trigger", "cron.update", "cron.pause", "cron.resume", "cron.delete")
        for (method in byTaskId) {
            val reply = router.call(method, obj("task_id" to "task-other"))
            assertEquals(AgentScopeGuard.DENIED, reply.error, "$method: $reply")
            assertTrue(router.call(method, obj("task_id" to "task-mine")).ok, "$method on its own agent's task")
        }
        for (method in listOf("schedule.get", "schedule.delete")) {
            assertEquals(AgentScopeGuard.DENIED, router.call(method, obj("schedule_id" to "task-other")).error, method)
            assertTrue(router.call(method, obj("schedule_id" to "task-mine")).ok, "$method on its own agent's task")
        }
        assertEquals(AgentScopeGuard.DENIED, router.call("cron.get", obj("task_id" to "task-missing")).error)
        val mutations = client.mutated.filter { it.second == "task-other" }
        assertEquals(emptyList(), mutations, "a denied call never reaches the App Server")

        assertTrue(router.call("cron.delete", obj("task_id" to "task-other"), OWNER).ok, "the owner still manages every task")
    }

    @Test
    fun cronAddAndUpdateKeepTheirOwnDefaultsAndOnlyReturnSuppliedWarnings() = runTest {
        val client = CronClient()
        val router = cronRouter(client)
        assertEquals(AgentScopeGuard.DENIED, router.call("cron.add", addParams(OTHER)).error)
        assertTrue(client.added.isEmpty())

        client.warning = "check timezone"
        val created = router.call("cron.add", addParams(MINE))
        assertEquals(Json.parseToJsonElement("""{"task":null,"warning":"check timezone"}"""), created.result)
        assertEquals(MINE, client.added.single().agentId)
        assertTrue(client.added.single().recurring)
        assertEquals("", client.added.single().description)

        client.warning = null
        val once = JsonObject(addParams(MINE) + ("recurring" to JsonPrimitive(false)))
        val noTask = Json.parseToJsonElement("""{"task":null}""")
        assertEquals(noTask, router.call("cron.add", once).result)
        assertEquals(false, client.added.last().recurring)

        val task = obj("task_id" to "task-mine")
        assertEquals(noTask, router.call("cron.update", task).result)
        assertEquals(null, client.updated.single().recurring)
        val disabled = JsonObject(task + ("recurring" to JsonPrimitive(false)))
        assertEquals(noTask, router.call("cron.update", disabled).result)
        assertEquals(false, client.updated.last().recurring)
    }

    @Test
    fun cronDeleteAllChecksTheAgentAndReportsACountInsteadOfFound() = runTest {
        val client = CronClient()
        val router = cronRouter(client)
        val foreign = router.call("cron.delete_all", obj("agent_id" to OTHER))
        assertEquals(AgentScopeGuard.DENIED, foreign.error)
        assertTrue(client.deletedAgents.isEmpty())

        val single = router.call("cron.delete", obj("task_id" to "task-mine"))
        assertEquals(Json.parseToJsonElement("""{"found":true}"""), single.result)
        val all = router.call("cron.delete_all", obj("agent_id" to MINE))
        assertEquals(Json.parseToJsonElement("""{"deleted":2}"""), all.result)
        assertEquals(listOf(MINE), client.deletedAgents)
    }

    @Test
    fun failedCronMutationsUseNativeErrorsOrTheOperationFallback() = runTest {
        val client = CronClient().apply { success = false }
        val router = cronRouter(client)
        val refused = router.call("cron.delete_all", obj("agent_id" to MINE))
        assertEquals(false, refused.ok)
        assertEquals("cron_delete_all failed", refused.error)
        assertTrue("result" !in refused)

        client.error = "invalid cron expression"
        val invalid = router.call("cron.add", addParams(MINE))
        assertEquals(false, invalid.ok)
        assertEquals("invalid cron expression", invalid.error)
        assertTrue("result" !in invalid)
    }

    @Test
    fun aScopedDevicesTaskListsHoldOnlyItsOwnAgentsTasks() = runTest {
        val client = CronClient()
        val router = cronRouter(client)
        val tasks = router.call("cron.list", obj()).result.jsonObject.getValue("tasks").jsonArray
        assertEquals(listOf(MINE), tasks.map { it.jsonObject.getValue("agent_id").jsonPrimitive.content }, "$tasks")
        val scheduled = router.call("schedule.list", obj()).result.jsonObject.getValue("scheduled_messages").jsonArray
        assertEquals(listOf(MINE), scheduled.map { it.jsonObject.getValue("agent_id").jsonPrimitive.content }, "$scheduled")

        val all = router.call("cron.list", obj(), OWNER).result.jsonObject.getValue("tasks").jsonArray
        assertEquals(2, all.size, "the owner still lists every task")
    }

    @Test
    fun schedulePagingAppliesTheScopeBeforeTheLimitAndCursor() = runTest {
        val router = AdminRpcRouter().also { ScheduleAdminHandlers.register(it, CronClient()) }
        val params = obj("limit" to "1")
        val visible = router.call("schedule.list", params).result.jsonObject
        val row = visible.getValue("scheduled_messages").jsonArray.single().jsonObject
        assertEquals(MINE, row.getValue("agent_id").jsonPrimitive.content)
        assertEquals(JsonPrimitive(false), visible.getValue("has_next_page"))
        val last = obj("after" to row.getValue("id").jsonPrimitive.content, "limit" to "1")
        assertTrue(router.call("schedule.list", last).result.jsonObject.getValue("scheduled_messages").jsonArray.isEmpty())

        val owner = router.call("schedule.list", params, OWNER).result.jsonObject
        val first = owner.getValue("scheduled_messages").jsonArray.single().jsonObject
        assertEquals(OTHER, first.getValue("agent_id").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), owner.getValue("has_next_page"))
    }

    private fun cronRouter(client: CronClient) = AdminRpcRouter().also { router ->
        CronAdminHandlers.register(router, client, ca.oculair.baken.data.controller.node.iroh.records.FileWrapperRecordStore())
        ScheduleAdminHandlers.register(router, client)
    }

    private fun addParams(agent: String) =
        obj("agent_id" to agent, "name" to "daily", "cron" to "0 0 * * *", "prompt" to "hi")

    private fun blockRouter(): AdminRpcRouter {
        for (agent in listOf(MINE, OTHER)) {
            LocalBackendFixtureStore.writeAgent(root, agent, name = agent)
            for (label in listOf("human", "persona")) {
                LocalBackendFixtureStore.writeBlock(root, agent, label, "${agent.removePrefix("agent-")} $label")
            }
        }
        return AdminRpcRouter().also { ToolAdminHandlers.register(it, LocalBackendAdminStore(root), nativeClient = null) }
    }

    private suspend fun AdminRpcRouter.call(
        method: String,
        params: JsonObject,
        context: AdminRpcRequestContext = scopedDesktop,
    ): JsonObject {
        // Each method passes the capability gate of the role it is called with, so a denial is the scope's alone.
        assertTrue(
            context === OWNER || IrohPeerCapabilities.isAllowed(context.grantedCapabilities, IrohPeerCapabilities.forAdminMethod(method)),
            "$method is within the desktop role",
        )
        return Json.parseToJsonElement(dispatch(AdminRpcInvocation("r", method, params, context))).jsonObject
    }

    private val JsonObject.ok: Boolean get() = getValue("success").jsonPrimitive.boolean
    private val JsonObject.error: String? get() = get("error")?.jsonPrimitive?.content
    private val JsonObject.result get() = getValue("result")

    private fun obj(vararg pairs: Pair<String, String>): JsonObject = buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }

    /** The App Server's cron commands over two tasks, one per agent; records which task each mutation touched. */
    private class CronClient : AppServerClient by FakeNativeClient() {
        val mutated = mutableListOf<Pair<String, String>>()
        val added = mutableListOf<AppServerCommand.CronAdd>()
        val updated = mutableListOf<AppServerCommand.CronUpdate>()
        val deletedAgents = mutableListOf<String>()
        var success = true
        var error: String? = null
        var warning: String? = null

        private val tasks = mapOf("task-other" to OTHER, "task-mine" to MINE)

        private fun task(id: String) = tasks[id]?.let { agent ->
            buildJsonObject {
                put("id", id)
                put("agent_id", agent)
                put("name", id)
                put("description", id)
                put("cron", "0 0 * * *")
                put("recurring", true)
                put("prompt", "hi")
            }
        }

        override suspend fun cronList(command: AppServerCommand.CronList) = AppServerInboundFrame.CronListResponse(
            command.requestId, true, buildJsonArray { tasks.keys.forEach { id -> task(id)?.let(::add) } },
        )

        override suspend fun cronGet(command: AppServerCommand.CronGet) =
            AppServerInboundFrame.CronGetResponse(command.requestId, true, found = command.taskId in tasks, task = task(command.taskId))

        override suspend fun cronTrigger(command: AppServerCommand.CronTrigger) =
            AppServerInboundFrame.CronTriggerResponse(command.requestId, true).also { mutated += "trigger" to command.taskId }

        override suspend fun cronAdd(command: AppServerCommand.CronAdd): AppServerInboundFrame.CronAddResponse {
            added += command
            return AppServerInboundFrame.CronAddResponse(command.requestId, success, warning = warning, error = error)
        }

        override suspend fun cronDeleteAll(command: AppServerCommand.CronDeleteAll): AppServerInboundFrame.CronDeleteAllResponse {
            deletedAgents += command.agentId
            return AppServerInboundFrame.CronDeleteAllResponse(command.requestId, success, deleted = 2, error = error)
        }

        override suspend fun cronUpdate(command: AppServerCommand.CronUpdate): AppServerInboundFrame.CronUpdateResponse {
            mutated += "update" to command.taskId
            updated += command
            return AppServerInboundFrame.CronUpdateResponse(command.requestId, true)
        }

        override suspend fun cronPause(command: AppServerCommand.CronPause) =
            AppServerInboundFrame.CronPauseResponse(command.requestId, true).also { mutated += "pause" to command.taskId }

        override suspend fun cronResume(command: AppServerCommand.CronResume) =
            AppServerInboundFrame.CronResumeResponse(command.requestId, true).also { mutated += "resume" to command.taskId }

        override suspend fun cronDelete(command: AppServerCommand.CronDelete) =
            AppServerInboundFrame.CronDeleteResponse(command.requestId, true, found = command.taskId in tasks)
                .also { mutated += "delete" to command.taskId }
    }

    private companion object {
        const val MINE = "agent-mine"
        const val OTHER = "agent-other"

        /** The unscoped owner session (desktop shell, admin token). */
        val OWNER = AdminRpcRequestContext.Authenticated
    }
}

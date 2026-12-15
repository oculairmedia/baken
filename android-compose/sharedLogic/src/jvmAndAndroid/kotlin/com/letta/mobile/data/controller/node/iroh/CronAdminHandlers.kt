package com.letta.mobile.data.controller.node.iroh

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.transport.appserver.AppServerClient
import com.letta.mobile.data.transport.appserver.AppServerCommand
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Native cron scheduling over admin_rpc. These methods are
 * NATIVE-ONLY: the Iroh transport never had a cron surface (the legacy
 * mobile-WS path retires with the shim), so there is no proxy
 * fallback — without a live App Server client they fail with a clear error
 * instead of pretending.
 */
internal object CronAdminHandlers {
    fun register(
        router: AdminRpcRouter,
        nativeClient: AppServerClient?,
        records: com.letta.mobile.data.controller.node.iroh.records.WrapperRecordStore,
    ) {
        registerReads(router, nativeClient, records)
        registerCreate(router, nativeClient)
        registerMutations(router, nativeClient)
        registerPauseAndResume(router, nativeClient)
    }

    private fun AppServerClient?.requireCronClient(): AppServerClient =
        this ?: adminError("cron operations require the native App Server client")

    private const val TASK_ID = "task_id"

    /**
     * The agent that owns the scheduled task named by the [idKey] param, as the App Server's own record of it says
     * (`cron_get`); null when there is no client, no such param or no such task. A task id names no agent, so the
     * router checks this owner against an agent-scoped peer's scope before any task method runs.
     */
    internal fun taskOwner(nativeClient: AppServerClient?, idKey: String): suspend (JsonObject?) -> String? = { params ->
        val taskId = param(params, AdminParamKey(idKey))
        if (nativeClient == null || taskId == null) {
            null
        } else {
            val response = nativeClient.cronGet(AppServerCommand.CronGet(requestId = NativeAdmin.requestId(), taskId = taskId))
            response.task?.takeIf { response.success && response.found }?.get("agent_id")?.let { (it as? JsonPrimitive)?.contentOrNull }
        }
    }

    private fun registerReads(
        router: AdminRpcRouter,
        nativeClient: AppServerClient?,
        records: com.letta.mobile.data.controller.node.iroh.records.WrapperRecordStore,
    ) {
        router.register("cron.list") { params ->
            val response = nativeClient.requireCronClient().cronList(
                AppServerCommand.CronList(
                    requestId = NativeAdmin.requestId(),
                    agentId = param(params, AdminParamKey("agent_id")),
                    conversationId = param(params, AdminParamKey("conversation_id")),
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_list failed")
            buildJsonObject { put("tasks", response.tasks ?: JsonArray(emptyList())) }
        }
        router.registerOwned("cron.get", taskOwner(nativeClient, TASK_ID)) { params ->
            val response = nativeClient.requireCronClient().cronGet(
                AppServerCommand.CronGet(
                    requestId = NativeAdmin.requestId(),
                    taskId = params.requireParam(AdminParamKey("task_id")),
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_get failed")
            buildJsonObject {
                put("found", response.found)
                put("task", response.task ?: JsonNull)
            }
        }
        router.registerScoped("cron.runs") { params, context ->
            mergedCronRuns(nativeClient.requireCronClient(), records, params, context)
        }
    }

    private fun registerCreate(router: AdminRpcRouter, nativeClient: AppServerClient?) {
        router.register("cron.add") { params ->
            val response = nativeClient.requireCronClient().cronAdd(
                AppServerCommand.CronAdd(
                    requestId = NativeAdmin.requestId(),
                    agentId = params.requireParam(AdminParamKey("agent_id")),
                    conversationId = param(params, AdminParamKey("conversation_id")),
                    name = params.requireParam(AdminParamKey("name")),
                    description = param(params, AdminParamKey("description")) ?: "",
                    cron = params.requireParam(AdminParamKey("cron")),
                    timezone = param(params, AdminParamKey("timezone")),
                    recurring = param(params, AdminParamKey("recurring"))?.toBooleanStrictOrNull() ?: true,
                    prompt = params.requireParam(AdminParamKey("prompt")),
                    scheduledFor = param(params, AdminParamKey("scheduled_for")),
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_add failed")
            buildJsonObject {
                put("task", response.task ?: JsonNull)
                response.warning?.let { put("warning", it) }
            }
        }
    }

    private fun registerMutations(router: AdminRpcRouter, nativeClient: AppServerClient?) {
        registerTrigger(router, nativeClient)
        registerUpdate(router, nativeClient)
        registerDeletes(router, nativeClient)
    }

    private fun registerTrigger(router: AdminRpcRouter, nativeClient: AppServerClient?) {
        router.registerOwnedScoped("cron.trigger", taskOwner(nativeClient, TASK_ID)) { params, context ->
            val owner = router.triggerRefusal?.let { gate ->
                val lookup: RecordOwnerLookup = { nativeClient?.triggerOwner(it) }
                context.checkTriggerPlacement(params, lookup, gate)
            }
            val client = nativeClient.requireCronClient()
            val request = AppServerCommand.CronTrigger(NativeAdmin.requestId(), params.requireParam(AdminParamKey(TASK_ID)))
            val response = client.cronTrigger(request)
            if (owner != null) {
                context.requireTriggerAccess(owner)
                response.task?.let { task ->
                    if (task.ownerFor(JsonPrimitive(request.taskId)) != owner.value) adminError(AgentScopeGuard.DENIED)
                }
            }
            if (!response.success) adminError(response.error ?: "cron_trigger failed")
            buildJsonObject {
                put("found", response.found)
                put("task", response.task ?: JsonNull)
            }
        }
    }

    private fun registerUpdate(router: AdminRpcRouter, nativeClient: AppServerClient?) {
        router.registerOwned("cron.update", taskOwner(nativeClient, TASK_ID)) { params ->
            val response = nativeClient.requireCronClient().cronUpdate(
                AppServerCommand.CronUpdate(
                    requestId = NativeAdmin.requestId(),
                    taskId = params.requireParam(AdminParamKey("task_id")),
                    name = param(params, AdminParamKey("name")),
                    description = param(params, AdminParamKey("description")),
                    conversationId = param(params, AdminParamKey("conversation_id")),
                    cron = param(params, AdminParamKey("cron")),
                    timezone = param(params, AdminParamKey("timezone")),
                    recurring = param(params, AdminParamKey("recurring"))?.toBooleanStrictOrNull(),
                    prompt = param(params, AdminParamKey("prompt")),
                    scheduledFor = param(params, AdminParamKey("scheduled_for")),
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_update failed")
            buildJsonObject { put("task", response.task ?: JsonNull) }
        }
    }

    private suspend fun AppServerClient.triggerOwner(params: JsonObject?): String? {
        val id = params?.get(TASK_ID) as? JsonPrimitive ?: return null
        if (!id.isString || id.content.isBlank()) return null
        val request = AppServerCommand.CronGet(NativeAdmin.requestId(), id.content)
        val response = cronGet(request)
        if (response.requestId != request.requestId) return null
        return if (response.success && response.found) response.task?.ownerFor(id) else null
    }

    private fun JsonObject.ownerFor(id: JsonPrimitive): String? {
        val owner = this["agent_id"] as? JsonPrimitive ?: return null
        if (this["id"] != id) return null
        if (getOrElse("agentId") { owner } != owner) return null
        return owner.content.takeIf { owner.isString && it.isNotBlank() }
    }

    /** Placement can suspend. Re-read the native owner before revealing a refusal or dispatching the trigger. */
    private suspend fun AdminRpcRequestContext.checkTriggerPlacement(
        params: JsonObject?,
        lookup: RecordOwnerLookup,
        gate: suspend (AgentId) -> String?,
    ): AgentId {
        requireTriggerAccess()
        val owner = boundedRecordOwner(lookup, params) ?: adminError(AgentScopeGuard.DENIED)
        requireTriggerAccess(owner)
        val refusal = gate(owner)
        requireTriggerAccess(owner)
        if (boundedRecordOwner(lookup, params) != owner) adminError(AgentScopeGuard.DENIED)
        requireTriggerAccess(owner)
        // A refusal stands. A previous admission can expire while the second cron_get is in flight.
        val denied = refusal ?: gate(owner)
        currentCoroutineContext().ensureActive()
        requireTriggerAccess(owner)
        if (denied != null) adminError(denied)
        return owner
    }

    private fun AdminRpcRequestContext.requireTriggerAccess(owner: AgentId? = null) {
        val live = requireSamePairedPeer()
        if (!allowsTrigger(owner) || !live.allowsTrigger(owner)) adminError(AgentScopeGuard.DENIED)
    }

    private fun AdminRpcRequestContext.allowsTrigger(owner: AgentId?): Boolean =
        authenticated && IrohPeerCapabilities.isAllowed(grantedCapabilities, IrohPeerCapabilities.SCHEDULE_MANAGE) &&
            IrohPeerCapabilities.isAgentInScope(authorizedAgentIds, owner?.value)

    private fun AdminRpcRouter.taskAction(
        method: String,
        client: AppServerClient?,
        action: suspend (AppServerClient, String, JsonObject?) -> JsonObject,
    ) {
        registerOwned(method, taskOwner(client, TASK_ID)) { params ->
            action(client.requireCronClient(), params.requireParam(AdminParamKey(TASK_ID)), params)
        }
    }

    private fun registerPauseAndResume(router: AdminRpcRouter, nativeClient: AppServerClient?) {
        router.taskAction("cron.pause", nativeClient) { client, taskId, _ ->
            val response = client.cronPause(
                AppServerCommand.CronPause(
                    requestId = NativeAdmin.requestId(),
                    taskId = taskId,
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_pause failed")
            buildJsonObject { put("task", response.task ?: JsonNull) }
        }
        router.taskAction("cron.resume", nativeClient) { client, taskId, params ->
            val response = client.cronResume(
                AppServerCommand.CronResume(
                    requestId = NativeAdmin.requestId(),
                    taskId = taskId,
                    scheduledFor = param(params, AdminParamKey("scheduled_for")),
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_resume failed")
            buildJsonObject { put("task", response.task ?: JsonNull) }
        }
    }

    private fun registerDeletes(router: AdminRpcRouter, nativeClient: AppServerClient?) {
        router.taskAction("cron.delete", nativeClient) { client, taskId, _ ->
            val response = client.cronDelete(
                AppServerCommand.CronDelete(
                    requestId = NativeAdmin.requestId(),
                    taskId = taskId,
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_delete failed")
            buildJsonObject { put("found", response.found) }
        }
        router.register("cron.delete_all") { params ->
            val response = nativeClient.requireCronClient().cronDeleteAll(
                AppServerCommand.CronDeleteAll(
                    requestId = NativeAdmin.requestId(),
                    agentId = params.requireParam(AdminParamKey("agent_id")),
                ),
            )
            if (!response.success) adminError(response.error ?: "cron_delete_all failed")
            buildJsonObject { put("deleted", response.deleted) }
        }
    }

    val methods: Set<String> = setOf(
        "cron.list", "cron.add", "cron.get", "cron.runs",
        "cron.trigger", "cron.update", "cron.delete", "cron.delete_all",
        "cron.pause", "cron.resume",
    )
}

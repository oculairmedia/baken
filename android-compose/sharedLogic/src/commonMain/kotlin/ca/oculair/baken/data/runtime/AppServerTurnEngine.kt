package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnLeasePhase

import ca.oculair.baken.data.turn.abortEffects
import ca.oculair.baken.data.turn.effect.Effect
import ca.oculair.baken.data.model.MessageId
import ca.oculair.baken.data.runtime.delivery.InputAcceptance
import ca.oculair.baken.data.runtime.delivery.PlacementRetryDenied
import ca.oculair.baken.data.runtime.delivery.PlacementRetryGuard
import ca.oculair.baken.data.runtime.settle.UnsettledTurns
import ca.oculair.baken.data.runtime.delivery.ActiveTurnInputSubmission
import ca.oculair.baken.data.runtime.delivery.ActiveTurnInputTarget
import ca.oculair.baken.data.runtime.delivery.toActiveTurnSubmission
import ca.oculair.baken.util.attr
import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.controller.extras.ExternalToolRegistry
import ca.oculair.baken.data.controller.ApprovalSubmission
import ca.oculair.baken.data.controller.ApprovalSubmitResult
import ca.oculair.baken.data.controller.fanout.AppServerRuntimeEventRouter
import ca.oculair.baken.data.controller.fanout.ApprovalDecisionCache
import ca.oculair.baken.data.controller.fanout.InboundControlRequestRegistry
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.transport.appserver.AppServerPermissionMode
import ca.oculair.baken.data.transport.appserver.AppServerRequestIdFactory
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeScope
import ca.oculair.baken.data.transport.appserver.snapshot
import ca.oculair.baken.data.transport.appserver.AppServerRuntimeStartClientInfo
import ca.oculair.baken.runtime.RuntimeEventDraft
import ca.oculair.baken.runtime.TurnCommand
import ca.oculair.baken.runtime.TurnEngine
import ca.oculair.baken.runtime.TurnInput
import ca.oculair.baken.util.Telemetry
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import ca.oculair.baken.data.transport.appserver.AppServerReceivedFrame
import kotlinx.serialization.json.JsonObject

@Suppress("LongParameterList")
class AppServerTurnEngine(
    internal val client: AppServerClient,
    internal val mapper: AppServerRuntimeEventMapper = AppServerRuntimeEventMapper(),
    internal val clientInfo: AppServerRuntimeStartClientInfo = AppServerRuntimeStartClientInfo(
        name = "letta-mobile",
        version = "0.1",
    ),
    internal val permissionMode: AppServerPermissionMode = RuntimePermissionDefaults.DEFAULT_MODE,
    internal val permissionModeProvider: (TurnCommand) -> AppServerPermissionMode? = { permissionMode },
    internal val onPermissionModeInForce: (AppServerRuntimeScope, AppServerPermissionMode) -> AppServerPermissionMode? = { _, _ -> null },
    internal val requestIdFactory: () -> String = defaultRequestId,
    internal val turnIdleTimeoutMs: Long = DEFAULT_TURN_IDLE_TIMEOUT_MS,
    internal val terminalSettleQuietMs: Long = DEFAULT_TERMINAL_SETTLE_QUIET_MS,
    internal val externalToolRegistry: ExternalToolRegistry? = null,
    internal val eventRouter: AppServerRuntimeEventRouter? = null,
    internal val runtimeScopeResolver: suspend (TurnCommand) -> AppServerRuntimeScope? = { null },
    internal val connectionGenerationProvider: () -> Long = { 0L },
    internal val inboundControlRegistry: InboundControlRequestRegistry =
        eventRouter?.inboundControlRegistry() ?: InboundControlRequestRegistry(),
    internal val onRuntimeInvalidated: suspend () -> Unit = {},
    internal val onRuntimeEnsured: suspend (
        TurnCommand,
        AppServerInboundFrame.RuntimeStartResponse,
        Long,
    ) -> Unit = { _, _, _ -> },
    internal val nowMs: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    internal val queueHygieneScope: CoroutineScope? = null,
    internal val approvalDecisionCache: ApprovalDecisionCache =
        eventRouter?.approvalDecisionCache() ?: ApprovalDecisionCache(),
    internal val autoAllowApprovals: Boolean = true,
    internal val durableDelivery: DurableTurnDelivery = DurableTurnDelivery.OFF,
    internal val agentDefaults: AgentDefaultsRepository? = null,
) : TurnEngine {
    internal suspend fun refreshDisplayedTurn(runtime: AppServerRuntimeScope) {
        val sync = AppServerCommand.Sync(
            runtime, requestIdFactory(), recoverApprovals = false, forceDeviceStatus = false, resumeInterruptedTurn = false,
        )
        check(client.sync(sync).success) { "Turn refresh failed" }
    }
    // Host lifetimes cover detached tool work, including responses after turn release.
    internal var toolHost: CoroutineScope? = queueHygieneScope
    internal val approvalSender = ApprovalResponseSender(client, approvalDecisionCache, requestIdFactory)
    internal val leases = TurnLeaseRegistry()
    internal val leaseTokenSeq = atomic(0L)
    internal val relayListeners = atomic<Map<Long, TurnInputAcknowledgementListener>>(emptyMap())
    internal var beforeRuntimeStart: suspend (String) -> Unit = {}
    internal var placementRefusal: suspend (String) -> JsonObject? = { null }
    internal val hostActivity = ca.oculair.baken.data.transport.appserver.observation.HostActivity()
    internal val inboundSource = TurnInboundSource(client, eventRouter)
    internal val deviceState = DeviceStateChanger(client, inboundSource)
    internal val externalTools = ExternalToolDispatcher(
        client = client,
        externalToolRegistry = externalToolRegistry,
        inboundControlRegistry = inboundControlRegistry,
        connectionGenerationProvider = connectionGenerationProvider,
    )
    internal val approvals = ApprovalRegistry()
    internal val queueHygiene = AppServerQueueHygiene(
        client,
        requestIdFactory,
        queueHygieneScope,
        routed = eventRouter != null,
    )
    internal val inputSender = TurnInputSender(
        client,
        requestIdFactory,
        approvalSender,
        connectionGenerationProvider,
        externalToolRegistry,
        noteSentInput = queueHygiene::noteSentInput,
        durable = DurableInputSending(durableDelivery, InputResumption(inboundSource.sessionLink)),
    )
    internal val terminalAcks = TurnTerminalAcknowledger(client, durableDelivery.consumerId, connectionGenerationProvider)
    internal val keepsDurableTerminals: Boolean get() = durableDelivery.consumerId != null
    internal suspend fun acknowledgeTerminalOutsideTurns(received: AppServerReceivedFrame) {
        val runtime = (received.frame as? AppServerInboundFrame.TurnFinished)?.runtime ?: return
        if (leases.peek(TurnRuntimeKey(runtime.agentId, runtime.conversationId))?.lease != null) return
        terminalAcks.acknowledge(received)
    }
    val queueSnapshots: StateFlow<Map<TurnRuntimeKey, AppServerQueueSnapshot>> get() = queueHygiene.snapshots
    val cancelledQueuedInputs: SharedFlow<CancelledQueuedInput> get() = queueHygiene.cancelledInputs
    internal fun preserveQueuedInput(key: TurnRuntimeKey, identity: String) = queueHygiene.preserveOnStop(key, identity)
    fun observeQueueFrame(frame: AppServerInboundFrame) = queueHygiene.observe(frame)
    internal val busyOwnerReconciler = BusyOwnerReconciler(
        probe = TurnOwnerLivenessProbe(client, eventRouter, requestIdFactory),
        otherBusyKeys = { key -> busyRuntimeKeys().filter { it != key } },
    )
    internal val relayModes = permissionModeProvider as? IrohTurnModes
    internal val unleasedApprovals = UnleasedApprovalAnswerer(
        sender = approvalSender,
        inboundControlRegistry = inboundControlRegistry,
        connectionGenerationProvider = connectionGenerationProvider,
        leaseHeld = { key -> leases.peek(key)?.lease != null },
        runtimeOwned = { key -> relayModes == null && autoAllowApprovals && leases.peek(key) != null },
        permissionModeFor = { key -> approvalMode(unleasedCommandFor(key)) },
        runtimeScopeFor = { key -> leases.peek(key)?.runtimeScope },
        parkLeftPending = { key, parked ->
            approvals.park(key, parked)
            approvals.record(key, ApprovalRegistry.Gate(parked.toolCallId, parked.approvalId))
        },
    )
    internal val unsettled = UnsettledTurns<TurnRuntimeKey>(connectionGenerationProvider)
    internal val orphanAborter = OrphanedTurnAborter(
        abort = { agentId, conversationId, runId -> abort(agentId, conversationId, runId) },
        noteSettled = { key, runId -> leases.peek(key)?.boundaryGate?.noteSettled(runId) },
    )
    internal val queuedInputRemoval = QueuedInputRemoval(queueHygiene::removeQueuedInput)
    internal fun slotFor(command: TurnCommand): TurnLeaseSlot =
        leases.slotFor(TurnRuntimeKey(command.agentId.value, command.conversationId.value))
    fun cancelActiveLeaseForGeneration(failedGeneration: Long, reason: String = "connection generation superseded") {
        externalTools.pruneExpiredResults()
        leases.snapshot().forEach { slot ->
            val lease = slot.lease ?: return@forEach
            if (lease.connectionGeneration > failedGeneration) return@forEach
            lease.ownerJob?.cancel(ConnectionSupersededCancellation(reason))
        }
    }
    suspend fun invalidateRuntime(notifyHost: Boolean = true) {
        leases.snapshot().forEach { it.runtimeScope = null }
        if (notifyHost) onRuntimeInvalidated()
    }
    suspend fun answerUnleasedExternalToolCall(
        request: AppServerInboundFrame.ExternalToolCallRequest,
    ): Boolean {
        val runtime = request.runtime
        val leaseHeld = if (runtime != null) {
            leases.peek(TurnRuntimeKey(runtime.agentId, runtime.conversationId))?.lease != null
        } else {
            leases.snapshot().any { it.lease != null }
        }
        if (leaseHeld) return false
        Telemetry.event(
            "AppServerTurnEngine", "externalTool.unleasedAnswer",
            "requestId" attr request.requestId,
            "toolCallId" attr request.toolCallId,
            "toolName" attr request.toolName,
            "agentId" attr (runtime?.agentId ?: ""),
            "conversationId" attr (runtime?.conversationId ?: ""),
            level = Telemetry.Level.WARN,
        )
        externalTools.answer(
            request,
            leaseToken = UNLEASED_LEASE_TOKEN,
            validatedGeneration = connectionGenerationProvider(),
        )
        return true
    }
    internal suspend fun answerUnleasedControlRequest(
        request: AppServerInboundFrame.ControlRequest,
        connectionGeneration: Long? = null,
    ): UnleasedApprovalOutcome = unleasedApprovals.answer(request, connectionGeneration)
    fun userInputApprovalId(toolCallId: String): String? =
        approvals.approvalIdFor(toolCallId)
    fun clearUserInputApprovalId(request: ApprovalBinding) {
        approvals.clearIfMatches(ApprovalRegistry.Gate(request.toolCallId, request.approvalId))
    }
    fun markInboundControlAnswered(
        requestId: String,
        claimGeneration: Long = connectionGenerationProvider(),
    ) {
        inboundControlRegistry.markAnswered(
            InboundControlRequestRegistry.RequestRef(requestId),
            claimGeneration,
        )
    }
    suspend fun submitApprovalResponse(
        submission: ApprovalSubmission,
        claimGeneration: Long = connectionGenerationProvider(),
    ): ApprovalSubmitResult {
        val result = approvalSender.send(submission)
        if (result !is ApprovalSubmitResult.Rejected) {
            markInboundControlAnswered(submission.approvalRequestId, claimGeneration)
        }
        return result
    }
    fun currentConnectionGeneration(): Long = connectionGenerationProvider()
    fun activeTurnOwnerFor(key: TurnRuntimeKey): ActiveTurnOwner? = leases.peek(key)?.owner
    val activeTurnOwner: ActiveTurnOwner?
        get() = leases.snapshot().mapNotNull { it.owner }.maxByOrNull { it.acquiredAtMs }
    fun isBusy(agentId: String, conversationId: String): Boolean =
        leases.peek(TurnRuntimeKey(agentId, conversationId))?.isBusy == true
    fun isQueued(key: TurnRuntimeKey): Boolean = leases.peek(key)?.lease?.phase == TurnLeasePhase.Queued
    val isAnyBusy: Boolean get() = leases.busySlots().isNotEmpty()
    fun busyRuntimeKeys(): List<TurnRuntimeKey> = leases.busySlots().map { it.key }
    fun unsettledRuntimeKeys(): List<TurnRuntimeKey> = unsettled.keys().toList()
    suspend fun abort(
        agentId: String,
        conversationId: String,
        runId: String?,
    ): AppServerInboundFrame.AbortMessageResponse {
        val key = TurnRuntimeKey(agentId, conversationId)
        val scope = leases.peek(key)?.runtimeScope
            ?: AppServerRuntimeScope(agentId = agentId, conversationId = conversationId)
        return abort(scope, runId)
    }
    suspend fun abort(
        runtime: AppServerRuntimeScope,
        runId: String?,
    ): AppServerInboundFrame.AbortMessageResponse {
        val slot = leases.peek(TurnRuntimeKey(runtime.agentId, runtime.conversationId))
        val owner = slot?.lease
        queueHygiene.noteAbortRequested(runtime)
        val command = AppServerCommand.AbortMessage(runtime, requestId = requestIdFactory(), runId = runId)
        val response = slot?.sendAbort(command, owner?.token) ?: client.abort(command)
        if (owner != null) {
            val relay = relayListeners.value[owner.token]
            if (relay != null && owner.stillOwnsAbort(slot, runId, connectionGenerationProvider())) {
                relay.observeAbort(command, response)
            }
        }
        queueHygiene.onAbortResponse(runtime, response)
        val effects = abortEffects(runId != null, response.success, response.aborted)
        if (Effect.SettleAbort in effects) {
            unsettled.settle(TurnRuntimeKey(runtime.agentId, runtime.conversationId))
        }
        if (Effect.ClearApprovals in effects) approvals.clearKey(TurnRuntimeKey(runtime.agentId, runtime.conversationId))
        return response
    }
    internal suspend fun TurnLeaseSlot.sendAbort(
        command: AppServerCommand.AbortMessage,
        token: Long?,
    ): AppServerInboundFrame.AbortMessageResponse {
        if (token == null || !beginAbort(token)) return client.abort(command)
        var confirmed = false
        return try {
            client.abort(command).also { confirmed = it.success && it.aborted }
        } finally {
            boundaryGate.finishAbort(token, confirmed)
        }
    }
    suspend fun abort(runId: String?): AppServerInboundFrame.AbortMessageResponse? {
        val scope = leases.snapshot().asReversed().firstNotNullOfOrNull { it.runtimeScope } ?: return null
        return abort(scope, runId)
    }
    suspend fun currentWorkingDirectory(agentId: String, conversationId: String): String? {
        val response = client.getCwdMap(AppServerCommand.GetCwdMap(requestId = requestIdFactory()))
        if (!response.success) return null
        val scopeKey = WorkingDirectoryScopeKey.of(agentId, conversationId)
        return response.cwdMap[scopeKey] ?: response.bootWorkingDirectory
    }
    suspend fun setWorkingDirectory(agentId: String, conversationId: String, cwd: String): Boolean =
        deviceState.changeWorkingDirectory(AppServerRuntimeScope(agentId, conversationId), cwd)
    internal fun captureActiveTurnInputTarget(command: TurnCommand, ownerMessage: MessageId): ActiveTurnInputTarget? {
        val key = TurnRuntimeKey(command.agentId.value, command.conversationId.value)
        val slot = leases.peek(key) ?: return null
        val lease = slot.lease?.takeUnless {
            it.phase != TurnLeasePhase.Streaming || it.isBehind(connectionGenerationProvider()) || it.ownerJob?.isActive == false
        } ?: return null
        val scope = slot.runtimeScope?.takeIf { it.agentId == key.agentId && it.conversationId == key.conversationId }
            ?: return null
        return ActiveTurnInputTarget(
            key.agentId, key.conversationId, lease.token, lease.connectionGeneration, scope.actingUserId, ownerMessage.value,
        ).takeIf { slot.runBinding.ownsStartedInput(lease.token, ownerMessage) && !slot.boundaryGate.isAbortRequested() }
    }
    internal suspend fun submitInputToActiveTurn(
        command: TurnCommand,
        target: ActiveTurnInputTarget,
        relay: Boolean = false,
    ): ActiveTurnInputSubmission {
        val message = command.input as? TurnInput.UserMessage
            ?: return ActiveTurnInputSubmission.NotActive("only_user_messages_can_follow_an_active_turn")
        val owner = MessageId(target.ownerMessage)
        val current = captureActiveTurnInputTarget(command, owner)
        val key = TurnRuntimeKey(target.agentId, target.conversationId)
        val slot = leases.peek(key)
        if (current != target || slot == null) {
            val scopeMismatch = current?.hasDifferentScope(target) == true
            val reason = if (scopeMismatch) "active_turn_scope_mismatch" else "active_turn_is_stale"
            return ActiveTurnInputSubmission.NotActive(reason)
        }
        val scope = AppServerRuntimeScope(target.agentId, target.conversationId, target.actingUserId)
        val input = command.toInputCommand(scope, externalToolRegistry)
        val guard = PlacementRetryGuard(slot.retryEnqueue) { captureActiveTurnInputTarget(command, owner) == target }
        if (relay) queueHygiene.preserveOnStop(key, message.localMessageId)
        queueHygiene.noteSentInput(key, message.localMessageId, command)
        val result = try {
            withContext(guard) { client.sendInputAwaitingAcceptance(input, requestIdFactory()) }
        } catch (_: PlacementRetryDenied) {
            return ActiveTurnInputSubmission.NotActive("active_turn_is_stale")
        }
        val acceptance = if (result is InputAcceptance.ConnectionLost) InputAcceptance.Unacknowledged(result.kind) else result
        return acceptance.recordAndFailure(command.conversationId)?.let(ActiveTurnInputSubmission::Rejected)
            ?: acceptance.toActiveTurnSubmission()
    }
    internal fun approvalMode(command: TurnCommand): AppServerPermissionMode =
        permissionModeProvider(command) ?: AppServerPermissionMode.Standard
    override fun runTurn(command: TurnCommand): Flow<RuntimeEventDraft> = TurnShell(this).run(command)

    data class ActiveTurnOwner(
        val runId: String?,
        val runtimeId: String?,
        val agentId: String?,
        val conversationId: String?,
        val acquiredAtMs: Long,
        val lastTerminal: String?,
        val processRole: String? = null,
        val lastTerminalSource: String? = null,
        val lastTerminalAtMs: Long? = null,
        val lastTerminalSeq: Long? = null,
        val lastTerminalScopeMatched: Boolean? = null,
        val settleDeadlineMs: Long? = null,
        val watchdogDeadlineMs: Long? = null,
        val releaseReason: String? = null,
    )
    internal companion object {
        const val DEFAULT_TURN_IDLE_TIMEOUT_MS: Long = 300_000L
        const val DEFAULT_TERMINAL_SETTLE_QUIET_MS: Long = 1_500L
        const val EXTERNAL_TOOL_INVOCATION_TIMEOUT_MS: Long = ExternalToolDispatcher.INVOCATION_TIMEOUT_MS
        internal const val UNLEASED_LEASE_TOKEN: Long = -1L
        const val WATCHDOG_PAUSE_RECHECK_MS: Long = 250L
        val defaultRequestId = AppServerRequestIdFactory("app-server")
    }
}

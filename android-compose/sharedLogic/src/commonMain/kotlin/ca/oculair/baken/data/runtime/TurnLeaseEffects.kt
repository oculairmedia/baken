package ca.oculair.baken.data.runtime

import ca.oculair.baken.data.turn.TurnReleaseReason

import ca.oculair.baken.util.attr
import ca.oculair.baken.util.Telemetry

internal fun AppServerTurnEngine.noteConcurrentLeases(acquired: TurnLeaseSlot) {
    val busy = busyRuntimeKeys()
    if (busy.size < 2) return
    Telemetry.event(
        "AppServerTurnEngine", "activeTurn.concurrentLeases",
        "count" attr busy.size,
        "keys" attr busy.joinToString(",") { it.toString() },
        "acquiredKey" attr acquired.key.toString(),
    )
}
internal suspend fun AppServerTurnEngine.releaseLease(run: TurnRun) {
    val slot = run.lease.slot
    val leaseToken = run.lease.token
    val command = run.command
    val releaseReason = run.release.reasonForRelease(slot.key)
    val releaseCause = run.release.cause
    slot.lease?.takeIf { it.token == leaseToken }?.let { held ->
        val facts = LeaseReleaseFacts(
            key = slot.key,
            leaseToken = leaseToken,
            releaseReason = releaseReason,
            releaseCause = releaseCause,
            phase = held.phase,
            runId = held.runId?.takeIf { it.isNotBlank() },
            lastTerminal = held.lastTerminal,
            lastTerminalSource = held.lastTerminalSource,
            generationSuperseded = held.isBehind(connectionGenerationProvider()),
            abortAlreadyRequested = slot.boundaryGate.isAbortRequested(),
        )
        if (!orphanAborter.abortIfOrphaned(facts)) unsettled.note(slot.key, held.connectionGeneration)
        queuedInputRemoval.removeIfQueued(facts, slot.runtimeScopeOrDefault(), run.lease.queuedInput.clientMessageId)
    }
    val releasedOwner = slot.owner
    val releasedLease = slot.lease
    if (releasedLease?.token == leaseToken) {
        inboundControlRegistry.releaseClaimsForLease(
            leaseToken = leaseToken,
            connectionGeneration = releasedLease.connectionGeneration,
        )
        slot.updateLease { held -> held?.takeUnless { it.token == leaseToken } }
        slot.casOwner(releasedOwner, null)
    }
    if (releasedOwner?.lastTerminal == null || releaseReason != TurnReleaseReason.NORMAL_COMPLETION) {
        Telemetry.event(
            "AppServerTurnEngine", "activeTurn.releasedWithoutTerminal",
            "key" attr slot.key.toString(),
            "leaseToken" attr leaseToken,
            "releaseReason" attr releaseReason,
            "lastTerminal" attr (releasedOwner?.lastTerminal ?: "<none>"),
            "otherBusyKeys" attr busyRuntimeKeys().filter { it != slot.key }
                .joinToString(",") { it.toString() },
            level = Telemetry.Level.WARN,
        )
    }
    Telemetry.event(
        "AppServerTurnEngine", "activeTurn.released",
        "runtimeId" attr command.runtimeId.value,
        "agentId" attr command.agentId.value,
        "conversationId" attr command.conversationId.value,
        "key" attr slot.key.toString(),
        "leaseToken" attr leaseToken,
        "acquiredAtMs" attr (releasedOwner?.acquiredAtMs),
        "heldMs" attr (releasedOwner?.acquiredAtMs?.let { nowMs() - it }),
        "lastTerminal" attr (releasedOwner?.lastTerminal),
        "lastTerminalSource" attr (releasedOwner?.lastTerminalSource),
        "lastTerminalAtMs" attr (releasedOwner?.lastTerminalAtMs),
        "lastTerminalSeq" attr (releasedOwner?.lastTerminalSeq),
        "lastTerminalScopeMatched" attr (releasedOwner?.lastTerminalScopeMatched),
        "settleDeadlineMs" attr (releasedOwner?.settleDeadlineMs),
        "watchdogDeadlineMs" attr (releasedOwner?.watchdogDeadlineMs),
        "processRole" attr (releasedOwner?.processRole),
        "releaseReason" attr releaseReason,
    )
}
internal fun AppServerTurnEngine.noteOwnerTerminal(note: OwnerTerminalNote, lease: LeaseRef) {
    if (lease.current == null) return
    val slot = lease.slot
    val current = slot.owner ?: return
    slot.owner = current.withTerminal(note, nowMs())
    slot.updateLease { held ->
        if (held?.token != lease.token) held else held.withTerminal(note, nowMs())
    }
}

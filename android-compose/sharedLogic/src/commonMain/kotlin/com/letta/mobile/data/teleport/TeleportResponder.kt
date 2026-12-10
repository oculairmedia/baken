package com.letta.mobile.data.teleport

import kotlinx.serialization.json.JsonObject

/** The probe's three guarantees for one conversation (teleport-v1 section 7). */
internal data class TeleportGuarantees(
    val drainsAcceptedInputs: Boolean,
    val idempotentContinuation: Boolean,
    val transfersTerminalConsumers: Boolean,
)

/**
 * A node's teleport machinery: what moves a conversation's home and continues it on the target, and the outcome ledger
 * of the teleports it ran (teleport-v1 section 5.1). The node asks it about every teleport frame: first whether it
 * knows the key, then whether it can teleport the scope.
 */
internal interface TeleportExecutor {
    /**
     * The first outcome of the teleport [key] names (W-5, L-2): awaited while that teleport runs on this node, read from
     * the ledger once it settled. Null when the key is unknown, which is the only case [guaranteesFor] and [teleport]
     * are consulted for.
     */
    suspend fun outcomeOf(key: TeleportKey): TeleportReady?

    /** What this node guarantees if it teleports [scope] now; null when it cannot teleport it. */
    suspend fun guaranteesFor(scope: TeleportRuntimeScope): TeleportGuarantees?

    /**
     * Runs [request] to its outcome. Called only for an unknown key and a scope [guaranteesFor] answered for; a
     * concurrent duplicate of the same key must attach to the same run (L-4), never start a second move.
     */
    suspend fun teleport(request: TeleportRequest): TeleportReady

    /** Fails the teleport [failed] names; null when this node knows no such teleport, and no answer goes out. */
    suspend fun fail(failed: TeleportFailed): TeleportFailedAck?
}

/**
 * Answers the `teleport_*` control frames from the node's [executor], truthfully: with no executor every probe flag is
 * `false`, every request is refused with [UNSUPPORTED], and a `teleport_failed` gets no answer (the node knows no such
 * teleport), exactly as the contract's truth table says. A request whose key the executor knows gets that teleport's
 * outcome before anything else, so a client that resends it after a committed move, or during one, learns how it ended.
 */
internal class TeleportResponder(private val executor: TeleportExecutor?) {
    /** The frame to send back for [command]; null when nothing goes out. */
    suspend fun answer(command: TeleportCommand): TeleportMessage? = when (command) {
        is TeleportProbe -> probe(command)
        is TeleportRequest -> request(command)
        is TeleportFailed -> executor?.fail(command)
    }

    private suspend fun probe(command: TeleportProbe): TeleportProbeResponse {
        val guarantees = executor?.guaranteesFor(command.runtime)
        return TeleportProbeResponse(
            requestId = command.requestId,
            runtime = command.runtime,
            supported = guarantees != null,
            drainsAcceptedInputs = guarantees?.drainsAcceptedInputs == true,
            idempotentContinuation = guarantees?.idempotentContinuation == true,
            transfersTerminalConsumers = guarantees?.transfersTerminalConsumers == true,
        )
    }

    private suspend fun request(command: TeleportRequest): TeleportReady {
        val runner = executor ?: return refusal(command)
        runner.outcomeOf(command.key)?.let { return it }
        if (runner.guaranteesFor(command.runtime) == null) return refusal(command)
        return runner.teleport(command)
    }

    private fun refusal(command: TeleportRequest) = TeleportReady(
        clientPreferences = JsonObject(emptyMap()),
        teleportId = command.teleportId,
        runtime = command.runtime,
        success = false,
        activeTurn = false,
        error = UNSUPPORTED,
    )

    companion object {
        /** The refusal of a request with an unknown key for a scope this node cannot teleport (contract T-1). */
        const val UNSUPPORTED = "Teleport is not supported on this node"
    }
}

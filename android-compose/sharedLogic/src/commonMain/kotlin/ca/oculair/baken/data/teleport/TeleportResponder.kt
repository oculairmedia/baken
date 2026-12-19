package ca.oculair.baken.data.teleport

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

    /** In-flight conversations on this agent, including accepted work without a confirmed terminal. */
    fun activeConversations(scope: TeleportRuntimeScope): Set<TeleportRuntimeScope>

    /** Guarantees for a scope this node holds. The responder checks concurrent turns separately. */
    suspend fun guaranteesFor(scope: TeleportRuntimeScope): TeleportGuarantees?

    /**
     * Runs [request] to its outcome. Called only for an unknown key and a scope [guaranteesFor] answered for; a
     * concurrent duplicate of the same key must attach to the same run (L-4), never start a second move.
     * The preflight snapshot does not fence new inputs. Drain work admitted before the moving gate closes.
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
        val guarantees = executor?.run {
            guaranteesFor(command.runtime)?.takeUnless { anotherConversationBusy(command.runtime) }
        }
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
        val reason = when {
            runner.guaranteesFor(command.runtime) == null -> UNSUPPORTED
            runner.anotherConversationBusy(command.runtime) -> BUSY
            else -> return runner.teleport(command)
        }
        // A concurrent copy may have claimed the key while the scope check suspended.
        return runner.outcomeOf(command.key) ?: refusal(command, reason)
    }

    private fun TeleportExecutor.anotherConversationBusy(scope: TeleportRuntimeScope) =
        activeConversations(scope).any { it.agentId == scope.agentId && it.conversationId != scope.conversationId }

    private fun refusal(command: TeleportRequest, reason: String = UNSUPPORTED) = TeleportReady(
        clientPreferences = JsonObject(emptyMap()),
        teleportId = command.teleportId,
        runtime = command.runtime,
        success = false,
        activeTurn = false,
        error = reason,
    )

    companion object {
        /** The refusal of a request with an unknown key for a scope this node cannot teleport (contract T-1). */
        const val UNSUPPORTED = "Teleport is not supported on this node"

        /** Withhold the identity and content of the other conversation. No move has started. */
        const val BUSY = "Another conversation of this agent has a turn in progress"
    }
}

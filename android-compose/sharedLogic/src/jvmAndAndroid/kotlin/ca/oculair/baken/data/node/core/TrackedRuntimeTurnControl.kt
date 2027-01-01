package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [RuntimeTurnControl] over the App Server turns [ledger] sees in flight.
 *
 * - [quiesce] returns at once when the agent has no turn in flight, and otherwise looks again every
 *   [pollInterval] until none is left or [quiesce]'s timeout passes. It polls because the turn
 *   engine keeps its leases in a plain map with no change stream; a read is one synchronized map
 *   copy, so a short interval costs nothing. A turn whose lease was released without a server
 *   terminal or a confirmed abort still counts as in flight (see [EngineTurnLedger]), so a failed
 *   or timed-out orphan abort keeps the agent busy rather than reporting it idle.
 * - [abortTurn] asks the App Server to abort each of the agent's in-flight turns and fails (an
 *   [IllegalStateException], which the host reports to the core) when any abort is not confirmed.
 * - [checkpoint] issues nothing to letta-code, whose App Server has no checkpoint or flush command
 *   and writes its files while a turn runs (runtime-host-v1 RH-7a). It reads the ledger once more
 *   and fails (an [IllegalStateException], which the host reports to the core) naming every turn
 *   still in flight, so a turn admitted after [quiesce] returned idle stops the core from
 *   checkpointing a half-written turn.
 */
internal class TrackedRuntimeTurnControl(
    private val ledger: AppServerTurnLedger,
    private val pollInterval: Duration = DEFAULT_POLL_INTERVAL,
) : RuntimeTurnControl {
    override suspend fun quiesce(agent: AgentId, timeout: Duration): Boolean {
        val registry = ledger as? TurnLedgerRegistry
        return registry?.moveProbe?.invoke(agent).use { probe ->
            fun idle() = probe?.busy() != true && ledger.inFlight(agent).isEmpty() &&
                registry?.serverBusy(agent) != true && registry?.siblingsIdle(agent) != false
            if (idle()) return true
            withTimeoutOrNull(timeout) {
                while (!idle()) delay(pollInterval)
                true
            } ?: false
        }
    }

    override suspend fun checkpoint(agent: AgentId) {
        // A previously idle child may have started autonomous work since quiesce.
        (ledger as? TurnLedgerRegistry)?.moveProbe?.invoke(agent)?.use { probe ->
            check(withTimeoutOrNull(2_000) {
                while (probe.busy()) delay(pollInterval)
                true
            } == true) { "App Server activity busy or unknown" }
        }
        val inFlight = ledger.inFlight(agent)
        check(inFlight.isEmpty()) { "$TURN_IN_FLIGHT: ${inFlight.map { it.value }.sorted().joinToString(", ")}" }
        val registry = ledger as? TurnLedgerRegistry
        check(registry?.serverBusy(agent) != true) { "App Server activity busy or unknown" }
        registry?.stopBeforeCheckpoint(agent)
    }

    override suspend fun abortTurn(agent: AgentId) {
        val unconfirmed = ledger.inFlight(agent).filterNot { abortConfirmed(agent, it) }
        check(unconfirmed.isEmpty()) {
            "the App Server did not confirm aborting $agent's turn in ${unconfirmed.joinToString { it.value }}"
        }
    }

    private suspend fun abortConfirmed(agent: AgentId, conversation: ConversationId): Boolean = try {
        ledger.abort(agent, conversation)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
        // A transport or protocol failure is an unconfirmed abort; the caller reports which ones.
        false
    }

    private companion object {
        val DEFAULT_POLL_INTERVAL = 50.milliseconds
        const val TURN_IN_FLIGHT = "turn_in_flight"
    }
}

package com.letta.mobile.data.node.core

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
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
 * - [checkpoint] does nothing: the App Server protocol has no checkpoint or flush command, and
 *   letta-code commits each memory write as it makes it, so once [quiesce] has returned idle there
 *   is nothing pending that the host could flush.
 */
class TrackedRuntimeTurnControl(
    private val ledger: AppServerTurnLedger,
    private val pollInterval: Duration = DEFAULT_POLL_INTERVAL,
) : RuntimeTurnControl {
    override suspend fun quiesce(agent: AgentId, timeout: Duration): Boolean {
        if (ledger.inFlight(agent).isEmpty()) return true
        return withTimeoutOrNull(timeout) {
            while (ledger.inFlight(agent).isNotEmpty()) delay(pollInterval)
            true
        } ?: false
    }

    override suspend fun checkpoint(agent: AgentId) = Unit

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
    }
}

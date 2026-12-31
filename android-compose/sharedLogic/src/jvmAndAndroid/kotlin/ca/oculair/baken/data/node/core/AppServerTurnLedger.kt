package ca.oculair.baken.data.node.core

import ca.oculair.baken.data.model.AgentId
import ca.oculair.baken.data.model.ConversationId
import ca.oculair.baken.data.node.placement.refusalFields
import ca.oculair.baken.data.runtime.AppServerTurnEngine
import ca.oculair.baken.data.transport.appserver.observation.MoveActivity
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException

/**
 * The App Server turns a node can see in flight, and how to stop one. The App Server runs at most
 * one turn per {agent, conversation} runtime, so a turn is named by its agent and conversation.
 */
interface AppServerTurnLedger {
    /** The conversations in which [agent] has a turn in flight now. */
    fun inFlight(agent: AgentId): Set<ConversationId>

    /** Asks the App Server to abort [agent]'s turn in [conversation]; true once the server confirmed it. */
    suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean
}

/**
 * [AppServerTurnLedger] over one [AppServerTurnEngine]: a turn is in flight while the engine holds
 * its lease (from preparing through retiring), and after the lease is released for as long as the
 * server turn may still run (no server terminal and no confirmed abort; see
 * [AppServerTurnEngine.unsettledRuntimeKeys]). An abort is the engine's keyed `abort_message`.
 */
internal class EngineTurnLedger(private val engine: AppServerTurnEngine) : AppServerTurnLedger {
    fun serverBusy(agent: AgentId) = engine.hostActivity.busy(agent.value)

    override fun inFlight(agent: AgentId): Set<ConversationId> =
        (engine.busyRuntimeKeys() + engine.unsettledRuntimeKeys())
            .filter { it.agentId == agent.value }
            .mapTo(mutableSetOf()) { ConversationId(it.conversationId) }

    /**
     * Confirmed when the server aborted the active run, or answered that none was active and no
     * lease of this node holds the conversation any more.
     */
    override suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean {
        val response = engine.abort(agent.value, conversation.value, runId = null)
        if (!response.success) return false
        return response.aborted || conversation !in inFlight(agent)
    }
}

/**
 * Every [AppServerTurnLedger] installed in this process, seen as one: each App Server client that
 * runs turns installs its ledger while it is open, so a turn shows here whichever client runs it.
 */
class TurnLedgerRegistry : AppServerTurnLedger {
    @Volatile internal var moveProbe: ((AgentId) -> MoveActivity)? = null

    @Volatile
    internal var placement: CorePlacementGate? = null

    @Volatile private var checkpointFence: ((AgentId) -> Unit)? = null
    @Volatile private var pauseCheck: () -> Boolean = { false }
    @Volatile private var idleCheck: (AgentId) -> Boolean = { true }

    @Synchronized
    internal fun fenceBeforeCheckpoint(paused: () -> Boolean, idle: (AgentId) -> Boolean, stop: (AgentId) -> Unit) {
        check(checkpointFence == null)
        pauseCheck = paused
        idleCheck = idle
        checkpointFence = stop
    }

    private val children = CopyOnWriteArrayList<(AgentId) -> Boolean>()

    internal fun watchChild(busy: (AgentId) -> Boolean): AutoCloseable {
        children.add(busy)
        return AutoCloseable { children.remove(busy) }
    }

    internal fun serverBusy(agent: AgentId) =
        children.any { it(agent) } || ledgers.any { it is EngineTurnLedger && it.serverBusy(agent) }

    internal fun paused() = pauseCheck()
    internal fun siblingsIdle(agent: AgentId) = idleCheck(agent)
    internal fun stopBeforeCheckpoint(agent: AgentId) = checkpointFence?.invoke(agent)

    private val ledgers = CopyOnWriteArrayList<AppServerTurnLedger>()

    /** Adds [ledger] until the returned handle is closed. */
    fun install(ledger: AppServerTurnLedger): AutoCloseable {
        ledgers.add(ledger)
        return AutoCloseable { ledgers.remove(ledger) }
    }

    /** Adds [engine]'s turns ([EngineTurnLedger]) until the returned handle is closed. */
    fun install(engine: AppServerTurnEngine): AutoCloseable {
        engine.placementRefusal = { id -> placement?.admission(AgentId(id))?.refusalFields() }
        return install(EngineTurnLedger(engine))
    }

    override fun inFlight(agent: AgentId): Set<ConversationId> =
        ledgers.flatMapTo(mutableSetOf()) { it.inFlight(agent) }

    /**
     * Aborts the turn through every ledger that has it in flight; true when any of them confirmed.
     * A ledger that throws counts as unconfirmed and does not stop the others, so when every
     * ledger fails this returns false rather than rethrowing. Cancellation still propagates.
     */
    override suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean {
        var confirmed = false
        for (ledger in ledgers) {
            if (conversation in ledger.inFlight(agent) && abortConfirmed(ledger, agent, conversation)) {
                confirmed = true
            }
        }
        return confirmed
    }

    private suspend fun abortConfirmed(
        ledger: AppServerTurnLedger,
        agent: AgentId,
        conversation: ConversationId,
    ): Boolean = try {
        ledger.abort(agent, conversation)
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
        // One failing ledger must not keep the others from aborting; it counts as unconfirmed.
        false
    }
}

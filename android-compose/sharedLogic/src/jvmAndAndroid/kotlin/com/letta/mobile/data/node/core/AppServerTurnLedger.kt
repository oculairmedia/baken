package com.letta.mobile.data.node.core

import com.letta.mobile.data.model.AgentId
import com.letta.mobile.data.model.ConversationId
import com.letta.mobile.data.runtime.AppServerTurnEngine
import java.util.concurrent.CopyOnWriteArrayList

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
 * its lease (from preparing through retiring), and an abort is the engine's keyed `abort_message`.
 */
class EngineTurnLedger(private val engine: AppServerTurnEngine) : AppServerTurnLedger {
    override fun inFlight(agent: AgentId): Set<ConversationId> =
        engine.busyRuntimeKeys()
            .filter { it.agentId == agent.value }
            .mapTo(mutableSetOf()) { ConversationId(it.conversationId) }

    override suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean {
        val response = engine.abort(agent.value, conversation.value, runId = null)
        return response.success && response.aborted
    }
}

/**
 * Every [AppServerTurnLedger] installed in this process, seen as one: each App Server client that
 * runs turns installs its ledger while it is open, so a turn shows here whichever client runs it.
 */
class TurnLedgerRegistry : AppServerTurnLedger {
    private val ledgers = CopyOnWriteArrayList<AppServerTurnLedger>()

    /** Adds [ledger] until the returned handle is closed. */
    fun install(ledger: AppServerTurnLedger): AutoCloseable {
        ledgers.add(ledger)
        return AutoCloseable { ledgers.remove(ledger) }
    }

    /** Adds [engine]'s turns ([EngineTurnLedger]) until the returned handle is closed. */
    fun install(engine: AppServerTurnEngine): AutoCloseable = install(EngineTurnLedger(engine))

    override fun inFlight(agent: AgentId): Set<ConversationId> =
        ledgers.flatMapTo(mutableSetOf()) { it.inFlight(agent) }

    /** Aborts the turn through every ledger that has it in flight; true when any of them confirmed. */
    override suspend fun abort(agent: AgentId, conversation: ConversationId): Boolean {
        var confirmed = false
        for (ledger in ledgers) {
            if (conversation in ledger.inFlight(agent) && ledger.abort(agent, conversation)) confirmed = true
        }
        return confirmed
    }
}

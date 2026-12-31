package ca.oculair.baken.web.data

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
import ca.oculair.baken.data.timeline.TimelineSyncLoop
import ca.oculair.baken.ui.chat.session.TimelineChatSession
import ca.oculair.baken.ui.chat.session.TimelineSyncLoopSession
import kotlinx.coroutines.CompletableDeferred

/** Only the graph's secondary reads wait. History itself uses the session client directly. */
internal class HistoryFirstClient(private val client: AppServerClient) : AppServerClient by client {
    private var opening: CompletableDeferred<Unit>? = null

    fun begin(): () -> Unit {
        val previous = opening
        val ready = CompletableDeferred<Unit>()
        opening = ready
        previous?.complete(Unit)
        return {
            if (opening === ready) opening = null
            ready.complete(Unit)
        }
    }

    override suspend fun adminRpc(command: AppServerCommand.AdminRpc): AppServerInboundFrame.AdminRpcResponse {
        if (command.method in SECONDARY) {
            while (true) {
                val waiting = opening ?: break
                waiting.await()
            }
        }
        return client.adminRpc(command)
    }

    private companion object {
        val SECONDARY = setOf("agent.list", "conversation.list", "conversation.get", "model.list", "agent.context")
    }
}

/** Release the graph on completion of the first hydrate, including failure or cancellation. */
internal fun openingHistory(loop: TimelineSyncLoop, settled: () -> Unit): TimelineChatSession {
    val history = TimelineSyncLoopSession(loop)
    return object : TimelineChatSession by history {
        override suspend fun hydrate() {
            try {
                history.hydrate()
            } finally {
                settled()
            }
        }
    }
}

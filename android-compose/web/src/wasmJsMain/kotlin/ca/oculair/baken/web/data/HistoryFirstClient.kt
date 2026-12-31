package ca.oculair.baken.web.data

import ca.oculair.baken.data.transport.appserver.AppServerClient
import ca.oculair.baken.data.transport.appserver.AppServerCommand
import ca.oculair.baken.data.transport.appserver.AppServerInboundFrame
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

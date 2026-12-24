package ca.oculair.baken.data.transport.appserver

import ca.oculair.baken.data.controller.reconnect.AppServerNotConnectedException
import ca.oculair.baken.data.controller.reconnect.ForwardingAppServerClient
import ca.oculair.baken.data.model.RequestId
import ca.oculair.baken.data.transport.appserver.turn.AppServerStopOutcome
import ca.oculair.baken.data.transport.appserver.turn.AppServerTurnId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Asks the App Server to cancel exactly [turn] in [runtime]. Never retries and never names another turn. */
suspend fun AppServerClient.abortTurn(
    runtime: AppServerRuntimeScope,
    turn: AppServerTurnId,
    requestId: RequestId,
): AppServerStopOutcome = try {
    val client = namedStopConnection()
    if (client is DefaultAppServerClient) client.discoverNamedStop()
    if (client.serverInfo.value?.capability("turn_authority_v1") == true) {
        client.sendNamedStop(runtime, turn, requestId)
    } else {
        AppServerStopOutcome.Unsupported
    }
} catch (_: AppServerNotConnectedException) {
    AppServerStopOutcome.Failed("not_sent")
} catch (_: AppServerGenerationFailedException) {
    AppServerStopOutcome.Failed("not_sent")
}

private tailrec fun AppServerClient.namedStopConnection(): AppServerClient = when (this) {
    is DualLaneAppServerClient -> namedStopTarget().namedStopConnection()
    is ForwardingAppServerClient -> namedStopTarget().namedStopConnection()
    else -> this
}

private suspend fun AppServerClient.sendNamedStop(
    runtime: AppServerRuntimeScope,
    turn: AppServerTurnId,
    requestId: RequestId,
): AppServerStopOutcome = try {
    val response = abort(AppServerCommand.AbortMessage(runtime, requestId.value, turnId = turn))
    when {
        response.requestId != requestId.value || response.runtime != runtime -> AppServerStopOutcome.Pending
        !response.success -> AppServerStopOutcome.Failed(response.error)
        response.aborted -> AppServerStopOutcome.Stopped
        response.reason == "stale_turn" -> AppServerStopOutcome.StaleTurn
        else -> AppServerStopOutcome.NotStopped
    }
} catch (_: AppServerRequestTimeoutException) {
    AppServerStopOutcome.Pending
} catch (_: AppServerRequestFailedException) {
    AppServerStopOutcome.Pending
} catch (_: ClosedSendChannelException) {
    AppServerStopOutcome.Pending
} catch (_: CancellationException) {
    currentCoroutineContext().ensureActive()
    AppServerStopOutcome.Pending
}

/** Asks one connection for its capabilities until it has answered; a successor gets a fresh instance. */
internal class NamedStopDiscovery {
    private val mutex = Mutex()
    private val requestIds = AppServerRequestIdFactory("named-stop-info")

    suspend fun discover(client: AppServerClient) = mutex.withLock {
        // No answer yet: ask again, so one lost reply does not disable Stop for the whole connection.
        if (client.serverInfo.value == null) requestInfo(client)
    }

    private suspend fun requestInfo(client: AppServerClient) {
        try {
            client.appServerInfo(AppServerCommand.AppServerInfo(requestIds()))
        } catch (_: AppServerRequestTimeoutException) {
            // No capability was learned. Fail closed.
        } catch (_: AppServerRequestFailedException) {
            // The discovery request failed, not an abort.
        } catch (_: ClosedSendChannelException) {
            // The discovery request could not be delivered.
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
        }
    }
}
